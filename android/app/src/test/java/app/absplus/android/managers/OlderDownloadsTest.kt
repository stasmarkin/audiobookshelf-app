package app.absplus.android.managers

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import app.absplus.android.data.AudioFile
import app.absplus.android.data.AudioTrack
import app.absplus.android.data.DeviceData
import app.absplus.android.data.DeviceInfo
import app.absplus.android.data.DeviceSettings
import app.absplus.android.data.FileMetadata
import app.absplus.android.data.LibraryItem
import app.absplus.android.data.LocalFile
import app.absplus.android.data.LocalFolder
import app.absplus.android.data.LocalLibraryItem
import app.absplus.android.data.LocalMediaProgress
import app.absplus.android.data.MediaProgress
import app.absplus.android.data.MediaType
import app.absplus.android.data.MediaTypeMetadata
import app.absplus.android.data.PlaybackSession
import app.absplus.android.data.Podcast
import app.absplus.android.data.PodcastAutoDownloadEntry
import app.absplus.android.data.PodcastEpisode
import app.absplus.android.data.PodcastMetadata
import app.absplus.android.data.ServerConnectionConfig
import app.absplus.android.device.AppVolume
import app.absplus.android.device.DeviceManager
import app.absplus.android.device.VolumeProbe
import app.absplus.android.models.DownloadItem
import app.absplus.android.models.DownloadItemPart
import app.absplus.android.models.User
import app.absplus.android.player.PlayerNotificationService
import app.absplus.android.player.PlayerNotificationService.PlaylistQueueItem
import app.absplus.android.player.SeekProgressPersistenceTest
import app.absplus.android.services.DownloadServiceHost
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.paperdb.Paper
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.Provider
import java.security.Security
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** The cleanup of downloads nobody is recorded for; it deletes files for good, so every guard has a case. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OlderDownloadsTest {
  private lateinit var ctx: Context
  private lateinit var previousData: DeviceData
  private var previousActive: ServerConnectionConfig? = null
  private val previousSource = OlderDownloads.source
  private val previousTimeout = OlderDownloads.lockTimeoutMs
  private val previousJournal = AutoDownloadRetention.journal
  private val previousVolumes = AutoDownloadRetention.volumes
  private var previousDeleted: (() -> Unit)? = null
  private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  private val requests = CopyOnWriteArrayList<String>()
  private val responses = HashMap<String, String>()
  private val server = ServerConnectionConfig("cfg", 0, "srv", "http://127.0.0.1:${socket.localPort}", null, "u", "user", "token", null)
  private val pod = "li_pod"
  private var deletedCalls = 0

  private class FakeSource : OlderDownloads.Source {
    var user: User? = User("u", "user", emptyList())
    val items = HashMap<String, LibraryItem>()
    var onUser: () -> Unit = {}
    var onItem: (String) -> Unit = {}
    override suspend fun user(): User? = user.also { onUser() }
    override suspend fun item(id: String): LibraryItem? = items[id].also { onItem(id) }
  }

  private val source = FakeSource()

  @Before
  fun setUp() {
    Security.addProvider(object : Provider("OlderFixture", 1.0, "Empty test-only keystore") {
      init { put("KeyStore.AndroidKeyStore", SeekProgressPersistenceTest.EmptyKeyStore::class.java.name) }
    })
    ctx = ApplicationProvider.getApplicationContext()
    DbManager.initialize(ctx)
    previousData = DeviceManager.deviceData
    previousActive = DeviceManager.serverConnectionConfig
    previousDeleted = AutoDeleteManager.onDeleted
    AutoDeleteManager.onDeleted = { deletedCalls++ }
    reset()
    OlderDownloads.source = { source }
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = ShadowNetworkCapabilities.newInstance()
    shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    responses["/api/me"] = """{"id":"u","username":"user","mediaProgress":[]}"""
    serve()
  }

  @After
  fun tearDown() {
    idle()
    PlayerNotificationService.live = null
    PlaybackRestoreStore.saveQueue(ctx, emptyList(), -1)
    PlaybackRestoreStore.setResumable(ctx, false)
    socket.close()
    Security.removeProvider("OlderFixture")
    OlderDownloads.source = previousSource
    OlderDownloads.lockTimeoutMs = previousTimeout
    AutoDownloadRetention.journal = previousJournal
    AutoDownloadRetention.volumes = previousVolumes
    AutoDeleteManager.onDeleted = previousDeleted
    DeviceManager.deviceData = previousData
    DeviceManager.serverConnectionConfig = previousActive
    AutoDownloadStore.clearCacheForTests()
  }

  private fun reset() {
    listOf("downloadItems", "localLibraryItems", "localMediaProgress", "autoDownload").forEach { Paper.book(it).destroy() }
    AutoDownloadStore.clearCacheForTests()
    ctx.getSharedPreferences("absplus_auto_delete", Context.MODE_PRIVATE).edit().clear().commit()
    PlayerNotificationService.live = null
    PlaybackRestoreStore.saveQueue(ctx, emptyList(), -1)
    PlaybackRestoreStore.setResumable(ctx, false)
    File(ctx.filesDir, "downloads").apply { walk().forEach { it.setWritable(true) }; deleteRecursively() }
    DeviceManager.deviceData = DeviceData(mutableListOf(server), "cfg", settings(), null)
    DeviceManager.serverConnectionConfig = server
    AutoDownloadRetention.journal = previousJournal
    AutoDownloadRetention.volumes = previousVolumes
    source.items.clear()
  }

  private fun settings(autoDownload: Boolean = true) = DeviceSettings.default().apply {
    autoDownloadEnabled = autoDownload
    autoDeleteFinishedBooks = false
    downloadsLimitGb = 1
  }

  private fun serve() = thread(isDaemon = true) {
    while (!socket.isClosed) {
      val client = runCatching { socket.accept() }.getOrNull() ?: break
      thread(isDaemon = true) {
        client.use {
          val reader = it.getInputStream().bufferedReader()
          val path = reader.readLine()?.split(" ")?.getOrNull(1)?.substringBefore('?') ?: return@use
          while (!reader.readLine().isNullOrEmpty()) Unit
          requests.add(path)
          val body = responses[path]
          val bytes = (body ?: "").toByteArray()
          val status = if (body == null) "404 Not Found" else "200 OK"
          it.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
          it.getOutputStream().flush()
        }
      }
    }
  }

  private fun idle() = runBlocking { assertNotNull(AutoDownloadManager.withCheckLock(20_000) { }) }

  private fun file(episode: String, pod: String = this.pod) = File(ctx.filesDir, "downloads/$pod/$episode.mp3")

  private fun localId(pod: String) = "local_$pod"

  /** A local copy of a podcast; each episode is a 16 byte file nobody is recorded for. */
  private fun download(
          vararg ids: String,
          pod: String = this.pod,
          folderId: String = "internal-podcast",
          serverConfigId: String = "cfg",
          itemId: String = localId(pod),
          size: Int = 16
  ) {
    val episodes = ids.mapIndexed { i, id ->
      val file = file(id, pod).apply { parentFile?.mkdirs(); writeBytes(ByteArray(size) { 1 }) }
      val track = AudioTrack(i + 1, 0.0, 20.0, file.name, file.toURI().toString(), "audio/mpeg", null, true, "lf_$id", null)
      PodcastEpisode("local_ep_$id", i + 1, null, null, id, null, null, null, 1L, null, track, null, 20.0, size.toLong(), id, "local_ep_$id")
    }.toMutableList()
    val files = ids.map { id -> file(id, pod).let { LocalFile("lf_$id", it.name, it.toURI().toString(), it.parent!!, it.absolutePath, "audio/mpeg", size.toLong()) } }.toMutableList()
    val media = Podcast(PodcastMetadata("Synthetic", null, null, mutableListOf(), false), null, mutableListOf(), episodes, false, ids.size)
    DeviceManager.dbManager.saveLocalLibraryItem(
            LocalLibraryItem(itemId, folderId, "", "", "", false, "podcast", media, files, null, null, true, serverConfigId, server.address, "u", pod))
    AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_ON, 2)
  }

  /** The server's listing; an episode's number is its age, a larger one being newer. */
  private fun item(vararg ids: String, pod: String = this.pod): LibraryItem {
    val episodes = ids.map { id ->
      val published = id.removePrefix("e").toLong()
      val meta = FileMetadata("$id.mp3", ".mp3", "/p/$id.mp3", "$id.mp3", 16)
      val track = AudioTrack(1, 0.0, 20.0, meta.filename, "/api/items/x/file/1", "audio/mpeg", meta, false, null, null)
      PodcastEpisode(id, 1, null, null, id, null, null, null, published, AudioFile(1, "1$published", meta), track, null, 20.0, 16, null, null)
    }.toMutableList()
    val podcast = Podcast(PodcastMetadata("Synthetic", null, null, mutableListOf(), false), null, mutableListOf(), episodes, false, ids.size)
    return LibraryItem(pod, "1", "lib", "folder", "/p", "p", 0, 0, 0, 0, 0, null, null, false, false, "podcast", podcast, mutableListOf(), null, null, null, null)
  }

  private fun lists(vararg ids: String, pod: String = this.pod) {
    source.items[pod] = item(*ids, pod = pod)
  }

  private fun entry(pod: String = this.pod) = AutoDownloadStore.get("cfg", pod)

  private fun owned(pod: String = this.pod) = entry(pod).autoDownloadedEpisodeIds.toSet()

  private fun preview(): OlderDownloads.Preview =
          (runBlocking { OlderDownloads.preview(ctx) } as OlderDownloads.PreviewResult.Ready).preview

  private fun run(preview: OlderDownloads.Preview) = runBlocking { OlderDownloads.run(ctx, preview) }

  private fun listen(episode: String, finished: Boolean = false, at: Long = 5L) = DeviceManager.dbManager.saveLocalMediaProgress(
          LocalMediaProgress("${localId(pod)}-local_ep_$episode", localId(pod), "local_ep_$episode", 20.0, 0.25, 5.0,
                  finished, null, null, at, 1L, null, "cfg", server.address, "u", pod, episode))

  private fun remote(episode: String, currentTime: Double, finished: Boolean, at: Long = 1L) =
          MediaProgress("p_$episode", pod, episode, 20.0, currentTime / 20.0, currentTime, finished, null, null, at, 1L, null)

  private fun sessionOf(episode: String) = PlaybackSession("s", "u", pod, episode, "podcast",
          PodcastMetadata("Synthetic", null, null, mutableListOf(), false), DeviceInfo("d", "m", "b", 35, "v"), emptyList(),
          null, null, null, 20.0, 3, 1L, 1L, 0L, mutableListOf(), 0.0, null, null, null, "cfg", null, null)

  private fun play(episode: String) {
    DeviceManager.deviceData.lastPlaybackSession = sessionOf(episode)
  }

  private val sdProbe = object : VolumeProbe {
    override fun volumes() = emptyList<AppVolume>()
    override fun internalFilesDir(): File = ctx.filesDir
  }

  private fun movePending(itemId: String) = object : MoveJournal {
    override fun all() = listOf(StorageMoveJournalEntry(itemId = itemId))
    override fun get(itemId: String) = all().find { it.itemId == itemId }
    override fun put(entry: StorageMoveJournalEntry) = Unit
    override fun remove(itemId: String) = Unit
  }

  // ---- what counts as an older download ----

  private fun countsWithout(what: String, expected: Int = 1, change: () -> Unit) {
    reset()
    download("e1", "e2")
    assertEquals(OlderDownloads.Summary(2, 32), OlderDownloads.count(ctx))
    change()
    assertEquals(what, OlderDownloads.Summary(expected, 16L * expected), OlderDownloads.count(ctx))
  }

  @Test
  fun anEpisodeCountsOnlyWhenNobodyIsRecordedForItAndItHasAFile() {
    countsWithout("automatic") { AutoDownloadStore.markAutoQueued("cfg", pod, "e1") }
    countsWithout("manual") { AutoDownloadStore.claimManual("cfg", pod, "e1") }
    countsWithout("empty file") { file("e1").writeBytes(ByteArray(0)) }
    countsWithout("no file") { file("e1").delete() }
    countsWithout("no server episode") {
      val local = DeviceManager.dbManager.getLocalLibraryItem(localId(pod))!!
      (local.media as Podcast).episodes!!.first().serverEpisodeId = null
      DeviceManager.dbManager.saveLocalLibraryItem(local)
    }
  }

  @Test
  fun aPodcastRetentionDoesNotManageHasNoOlderDownloads() {
    countsWithout("keep all", 0) { AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_ON, 2, PodcastAutoDownloadEntry.RETENTION_KEEP_ALL) }
    countsWithout("podcast off", 0) { AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_OFF, 2) }
    countsWithout("by default, not all podcasts", 0) { AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_DEFAULT, 2) }
    countsWithout("auto download off", 0) { DeviceManager.deviceData.deviceSettings = settings(autoDownload = false) }
    countsWithout("no latest episodes", 0) { AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_ON, 0) }
  }

  @Test
  fun aCopyOutsideUsableAppStorageOfThisServerDoesNotCount() {
    countsWithout("device folder", 0) { download("e3", folderId = "ZGV2aWNl", itemId = "local_device") }
    countsWithout("another server", 0) { download("e1", "e2", serverConfigId = "other") }
    countsWithout("card out", 0) {
      download("e1", "e2", folderId = "appsd-1234-5678-podcast")
      AutoDownloadRetention.volumes = { sdProbe }
    }
    countsWithout("being moved", 0) { AutoDownloadRetention.journal = movePending(localId(pod)) }
    countsWithout("no connection", 0) { DeviceManager.serverConnectionConfig = null }
  }

  // ---- the plan ----

  private fun sixOlderDownloads() {
    download("e1", "e2", "e3", "e4", "e5", "e6")
    lists("e1", "e2", "e3", "e4", "e6")
    source.user = User("u", "user", listOf(remote("e2", 20.0, true)))
    listen("e3")
  }

  @Test
  fun thePlanRemovesWhatRetentionWouldAndWritesNothing() {
    sixOlderDownloads()

    val preview = preview()

    val plan = preview.podcasts.single()
    assertEquals(setOf("e1", "e2", "e3", "e4", "e6"), plan.adopt)
    assertEquals(setOf("e1", "e2"), plan.remove)
    assertEquals(setOf("e3"), plan.started)
    assertEquals(setOf("e5"), plan.missing)
    assertEquals(emptySet<String>(), owned())
    assertTrue((1..6).all { file("e$it").exists() })
    assertEquals(OlderDownloads.Summary(6, 96), OlderDownloads.count(ctx))
  }

  @Test
  fun aRunAdoptsAndRemovesWhatWasShownAndASecondOneRemovesNothing() {
    sixOlderDownloads()
    val preview = preview()

    assertEquals(OlderDownloads.Result(2, 32, 0, adopted = 5), run(preview))

    assertFalse(file("e1").exists() || file("e2").exists())
    assertTrue((3..6).all { file("e$it").exists() })
    assertEquals(setOf("e3", "e4", "e6"), owned() - setOf("e1", "e2"))
    assertEquals(OlderDownloads.Summary(0, 0), OlderDownloads.count(ctx))
    assertEquals(OlderDownloads.Result(0, 0, 0), run(preview))
    assertEquals(OlderDownloads.Result(0, 0, 0), run(preview()))
    assertEquals(1, deletedCalls)
  }

  @Test
  fun anAutomaticDownloadOutsideTheWindowIsLeftToTheCheck() {
    download("e1", "e2")
    AutoDownloadStore.markAutoQueued("cfg", pod, "e1")
    lists("e1", "e2", "e8", "e9")

    val preview = preview()

    assertEquals(setOf("e2"), preview.podcasts.single().remove)
    assertEquals(1, run(preview).removed)
    assertTrue(file("e1").exists())
  }

  private fun fourToRemove() {
    download("e1", "e2", "e3", "e4")
    lists("e1", "e2", "e3", "e4", "e8", "e9")
  }

  private fun assertKept(episode: String) {
    assertTrue("$episode file", file(episode).exists())
    assertFalse("$episode owned", episode in owned())
  }

  @Test
  fun whatWasListenedToOrClaimedAfterThePreviewIsLeftAlone() {
    download("e1", "e2", "e3", "e4", "e5", "e6")
    lists("e1", "e2", "e3", "e4", "e5", "e6", "e8", "e9")
    source.user = User("u", "user", listOf(remote("e4", 20.0, true)))
    val preview = preview()
    assertEquals(6, preview.podcasts.single().remove.size)

    listen("e1")
    play("e2")
    AutoDownloadStore.claimManual("cfg", pod, "e3")
    // listened to again on another device, finished both times
    source.user = User("u", "user", listOf(remote("e4", 20.0, true, at = 9L), remote("e5", 4.0, false)))

    assertEquals(OlderDownloads.Result(1, 16, 0, adopted = 1), run(preview))

    (1..5).forEach { assertKept("e$it") }
    assertFalse(file("e6").exists())
  }

  @Test
  fun anEpisodeFinishedAfterThePreviewIsLeftAlone() {
    fourToRemove()
    val preview = preview()

    listen("e1", finished = true)

    assertEquals(3, run(preview).removed)
    assertKept("e1")
  }

  @Test
  fun aDownloadThatWasNotPreviewedIsNotTouched() {
    fourToRemove()
    val preview = preview()

    download("e1", "e2", "e3", "e4", "e5")
    lists("e1", "e2", "e3", "e4", "e5", "e8", "e9")

    assertEquals(4, run(preview).removed)
    assertKept("e5")
  }

  @Test
  fun anEpisodeShownOnlyForAdoptionIsNotRemovedEvenWhenItLeftTheWindow() {
    download("e1", "e2")
    lists("e1", "e2")
    val preview = preview()
    assertEquals(emptySet<String>(), preview.podcasts.single().remove)
    lists("e1", "e2", "e8", "e9")

    assertEquals(OlderDownloads.Result(0, 0, 0, adopted = 2), run(preview))

    assertEquals(setOf("e1", "e2"), owned())
    assertTrue(file("e1").exists() && file("e2").exists())
    assertEquals(0, deletedCalls)
  }

  @Test
  fun anEpisodeThatIsInTheWindowByTheTimeOfTheRunIsKept() {
    fourToRemove()
    val preview = preview()
    lists("e1", "e2", "e3", "e4")

    assertEquals(2, run(preview).removed)

    assertTrue(file("e3").exists() && file("e4").exists())
  }

  @Test
  fun thePlayersLastEpisodeAndAQueuedOneStay() {
    fourToRemove()
    play("e1")
    // Removing a queued download cancels its cleanup work
    try {
      WorkManager.initialize(ctx, Configuration.Builder().setExecutor { it.run() }.build())
    } catch (e: IllegalStateException) {
      // Already initialized by an earlier test in this process
    }
    val part = DownloadItemPart(
            id = "part", downloadItemId = "queued", filename = "e2.mp3", fileSize = 10,
            destinationPath = File(ctx.cacheDir, "older/e2.part").path, finalDestinationPath = File(ctx.cacheDir, "older/e2.mp3").path,
            serverPath = "/x", localFolderName = "Internal App Storage", localFolderUrl = "", localFolderId = "internal-podcast",
            ebookFile = null, audioTrack = null, episode = null, completed = false, moved = false, isMoving = false,
            failed = true, uri = Uri.parse("${server.address}/x"), destinationUri = Uri.parse("file:///s/e2"),
            finalDestinationUri = Uri.parse("file:///f/e2"), completedDestinationUri = null,
            finalDestinationSubfolder = "Synthetic", downloadId = null, lastUpdateTime = null, progress = 0, bytesDownloaded = 0)
    DownloadServiceHost.ensure(ctx).addDownloadItem(DownloadItem(
            id = "$pod-e2", libraryItemId = pod, episodeId = "e2", userMediaProgress = null, serverConnectionConfigId = "cfg",
            serverAddress = server.address, serverUserId = "u", mediaType = "podcast", itemFolderPath = File(ctx.cacheDir, "older").path,
            localFolder = LocalFolder("internal-podcast", "Internal App Storage", "", "", "", "internal", "podcast"),
            itemTitle = "Synthetic", itemSubfolder = "Synthetic",
            media = MediaType(MediaTypeMetadata("Synthetic", false), null), downloadItemParts = mutableListOf(part)))
    try {
      val preview = preview()
      assertEquals(setOf("e3", "e4"), preview.podcasts.single().remove)

      assertEquals(2, run(preview).removed)

      assertTrue(file("e1").exists() && file("e2").exists())
    } finally {
      val removed = CountDownLatch(1)
      var result: DownloadItemManager.RemoveResult? = null
      DownloadServiceHost.remove(ctx, "$pod-e2", "test cleanup") { result = it; removed.countDown() }
      removed.await(10, TimeUnit.SECONDS)
      assertEquals(DownloadItemManager.RemoveResult.REMOVED, result)
      assertTrue(DownloadServiceHost.queueSnapshot().none { it.libraryItemId == pod })
    }
  }

  // ---- the playback queue ----

  private fun localItem(episode: String, pod: String = this.pod) = PlaylistQueueItem(localId(pod), "local_ep_$episode")

  private fun saveQueue(vararg items: PlaylistQueueItem) {
    PlaybackRestoreStore.saveQueue(ctx, items.toList(), 0)
    PlaybackRestoreStore.setResumable(ctx, true)
  }

  @Test
  fun anEpisodeInTheSavedQueueStaysNobodysAndIsOfferedAgain() {
    fourToRemove()
    // one entry by its local ids, one by the server's
    saveQueue(localItem("e1"), PlaylistQueueItem(pod, "e2"))

    val preview = preview()

    assertEquals(setOf("e3", "e4"), preview.podcasts.single().adopt)
    assertEquals(setOf("e3", "e4"), preview.podcasts.single().remove)
    assertEquals(setOf("e1", "e2"), preview.podcasts.single().inPlayback)
    assertEquals(OlderDownloads.Result(2, 32, 0, adopted = 2), run(preview))
    assertKept("e1")
    assertKept("e2")

    // out of the queue, they are offered and cleaned up
    saveQueue()
    assertEquals(OlderDownloads.Summary(2, 32), OlderDownloads.count(ctx))
    assertEquals(setOf("e1", "e2"), preview().podcasts.single().remove)
  }

  @Test
  fun aSavedQueueThatCannotBeResumedProtectsNothing() {
    fourToRemove()
    saveQueue(localItem("e1"))
    PlaybackRestoreStore.setResumable(ctx, false)

    assertEquals(setOf("e1", "e2", "e3", "e4"), preview().podcasts.single().remove)
  }

  @Test
  fun theRunningPlayersQueueAndSessionKeepTheirEpisodes() {
    fourToRemove()
    val service = Robolectric.buildService(PlayerNotificationService::class.java).get()
    service.playlistQueue = listOf(localItem("e1"))
    service.currentPlaybackSession = sessionOf("e2")
    // only the live player holds them
    PlaybackRestoreStore.saveQueue(ctx, emptyList(), -1)
    PlayerNotificationService.live = service

    val plan = preview().podcasts.single()
    assertEquals(setOf("e3", "e4"), plan.adopt)
    assertEquals(setOf("e3", "e4"), plan.remove)
  }

  @Test
  fun anEpisodeQueuedAfterThePreviewIsLeftAlone() {
    fourToRemove()
    val preview = preview()

    saveQueue(localItem("e1"))

    assertEquals(OlderDownloads.Result(3, 48, 0, adopted = 3), run(preview))
    assertKept("e1")
  }

  @Test
  fun anEpisodeQueuedBetweenThePlanAndItsRemovalIsKept() {
    fourToRemove()
    val preview = preview()
    AutoDownloadRetention.journal = object : MoveJournal {
      override fun all() = emptyList<StorageMoveJournalEntry>()
      override fun get(itemId: String): StorageMoveJournalEntry? {
        // Ownership is recorded after the plan, so this call comes from the removal itself
        if (owned().isNotEmpty()) saveQueue(localItem("e1"), PlaylistQueueItem(pod, "e2"))
        return null
      }
      override fun put(entry: StorageMoveJournalEntry) = Unit
      override fun remove(itemId: String) = Unit
    }

    assertEquals(OlderDownloads.Result(2, 32, 0, adopted = 4, notRemoved = 2), run(preview))

    assertTrue(file("e1").exists() && file("e2").exists())
  }

  @Test
  fun theSameEpisodeIdInAnotherPodcastProtectsNothing() {
    fourToRemove()
    saveQueue(localItem("e1", "li_other"), PlaylistQueueItem("li_other", "e2"))

    assertEquals(4, run(preview()).removed)
  }

  // ---- failures ----

  @Test
  fun withoutTheServerNothingIsPlannedOrDone() {
    fourToRemove()
    val preview = preview()
    source.user = null

    assertEquals(OlderDownloads.PreviewResult.Offline, runBlocking { OlderDownloads.preview(ctx) })
    assertEquals(OlderDownloads.Result(0, 0, 0, OlderDownloads.OFFLINE), run(preview))

    assertEquals(emptySet<String>(), owned())
    assertTrue(file("e1").exists())
  }

  private fun twoPodcasts() {
    listOf("li_one", "li_two").forEach {
      download("e1", "e2", pod = it)
      lists("e1", "e2", "e8", "e9", pod = it)
    }
  }

  @Test
  fun aPodcastThatFailsToLoadIsCountedAndTheOtherOneCleanedUp() {
    twoPodcasts()
    val shown = preview()
    source.items.remove("li_one")

    assertEquals(1, preview().failedPodcasts)
    assertEquals(listOf("li_two"), preview().podcasts.map { it.libraryItemId })
    assertEquals(OlderDownloads.Result(2, 32, 1, adopted = 2), run(shown))

    assertTrue(file("e1", "li_one").exists() && file("e2", "li_one").exists())
    assertFalse(file("e1", "li_two").exists() || file("e2", "li_two").exists())
    assertEquals(OlderDownloads.Summary(2, 32), OlderDownloads.count(ctx))
  }

  @Test
  fun anAnswerForAnotherPodcastFailsThatPodcast() {
    fourToRemove()
    source.items[pod] = item("e8", "e9", pod = "li_other")

    val preview = preview()

    assertEquals(1, preview.failedPodcasts)
    assertTrue(preview.podcasts.isEmpty())
  }

  private fun untouchedAfter(change: () -> Unit) {
    reset()
    fourToRemove()
    val preview = preview()
    change()

    assertEquals(OlderDownloads.Result(0, 0, 0), run(preview))

    assertEquals(emptySet<String>(), owned())
    assertTrue((1..4).all { file("e$it").exists() })
  }

  @Test
  fun aPodcastThatNoLongerQualifiesAtTheRunIsSkippedWhole() {
    untouchedAfter { AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_ON, 2, PodcastAutoDownloadEntry.RETENTION_KEEP_ALL) }
    untouchedAfter { DeviceManager.deviceData.deviceSettings = settings(autoDownload = false) }
    untouchedAfter { AutoDownloadRetention.journal = movePending(localId(pod)) }
  }

  @Test
  fun aSwitchToKeepAllDuringTheRequestStopsThatPodcast() {
    fourToRemove()
    val preview = preview()
    source.onItem = { AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_ON, 2, PodcastAutoDownloadEntry.RETENTION_KEEP_ALL) }

    assertEquals(0, run(preview).removed)

    assertEquals(emptySet<String>(), owned())
  }

  @Test
  fun keepAllAdoptsNothing() {
    download("e1")
    AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_ON, 2, PodcastAutoDownloadEntry.RETENTION_KEEP_ALL)

    assertEquals(emptySet<String>(), AutoDownloadStore.adopt("cfg", pod, setOf("e1")))

    assertEquals(emptySet<String>(), owned())
  }

  @Test
  fun adoptingLeavesManualClaims() {
    download("e1", "e2")
    AutoDownloadStore.claimManual("cfg", pod, "e1")

    assertEquals(setOf("e2"), AutoDownloadStore.adopt("cfg", pod, setOf("e1", "e2")))

    assertEquals(setOf("e2"), owned())
  }

  @Test
  fun aFileThatCannotBeDeletedStaysAutomaticAndIsNotReportedAsRemoved() {
    fourToRemove()
    val preview = preview()
    val folder = file("e1").parentFile!!
    folder.setWritable(false)
    try {
      assertEquals(OlderDownloads.Result(0, 0, 0, adopted = 4, notRemoved = 4), run(preview))
    } finally {
      folder.setWritable(true)
    }

    assertTrue(file("e1").exists())
    assertEquals(setOf("e1", "e2", "e3", "e4"), owned())
    assertEquals(0, deletedCalls)
  }

  // ---- what changes while a run goes on ----

  @Test
  fun anEpisodeWithoutAnAudioFileOnTheServerStaysNobodys() {
    fourToRemove()
    source.items[pod]!!.withoutAudio("e1")

    val plan = preview().podcasts.single()

    assertEquals(setOf("e2", "e3", "e4"), plan.adopt)
    assertEquals(setOf("e2", "e3", "e4"), plan.remove)
    assertEquals(setOf("e1"), plan.missing)
  }

  @Test
  fun anEpisodeADownloadWouldRefuseIsNeitherTakenOverNorRemoved() {
    fourToRemove()
    source.items[pod]!!.withoutTrack("e1")

    val plan = preview().podcasts.single()

    assertEquals(setOf("e2", "e3", "e4"), plan.adopt)
    assertEquals(setOf("e2", "e3", "e4"), plan.remove)
    assertEquals(setOf("e1"), plan.missing)
  }

  @Test
  fun aTrackThatDisappearsBeforeTheConfirmationKeepsTheEpisode() {
    fourToRemove()
    val preview = preview()
    source.items[pod]!!.withoutTrack("e1")

    assertEquals(3, run(preview).removed)

    assertKept("e1")
    // Not shown as gone, so it is offered again
    assertEquals(OlderDownloads.Summary(1, 16), OlderDownloads.count(ctx))
  }

  private fun LibraryItem.withoutTrack(episode: String) {
    (media as Podcast).episodes!!.first { it.id == episode }.audioTrack = null
  }

  @Test
  fun anEpisodeThatCannotBeDownloadedIsSetAsideUntilItCanBeAgain() {
    download("e1")
    lists("e1", "e8", "e9")
    source.items[pod]!!.withoutAudio("e1")
    assertEquals(OlderDownloads.Summary(1, 16), OlderDownloads.count(ctx))
    val preview = preview()

    assertEquals(OlderDownloads.Result(0, 0, 0), run(preview))

    assertTrue(file("e1").exists())
    assertEquals(OlderDownloads.Summary(0, 0), OlderDownloads.count(ctx))
    DeviceManager.deviceData.deviceSettings = settings().apply { downloadsLimitGb = 0 }
    // Still listed without audio: a check does not bring it back
    val listed = item("e1")
    listed.withoutAudio("e1")
    responses["/api/items/$pod"] = jacksonObjectMapper().writeValueAsString(listed)
    runBlocking { AutoDownloadManager.check(ctx, AutoDownloadManager.Trigger.SETTINGS) }
    assertEquals(OlderDownloads.Summary(0, 0), OlderDownloads.count(ctx))

    responses["/api/items/$pod"] = jacksonObjectMapper().writeValueAsString(item("e1"))
    runBlocking { AutoDownloadManager.check(ctx, AutoDownloadManager.Trigger.SETTINGS) }
    assertEquals(OlderDownloads.Summary(1, 16), OlderDownloads.count(ctx))
  }

  @Test
  fun anAudioFileThatDisappearsAfterThePreviewKeepsTheEpisode() {
    fourToRemove()
    val preview = preview()
    source.items[pod]!!.withoutAudio("e1")

    assertEquals(3, run(preview).removed)

    assertKept("e1")
  }

  private fun LibraryItem.withoutAudio(episode: String) {
    (media as Podcast).episodes!!.first { it.id == episode }.audioFile = null
  }

  @Test
  fun listeningElsewhereDuringTheRunIsSeenBeforeThatPodcast() {
    twoPodcasts()
    val preview = preview()
    val second = preview.podcasts[1].libraryItemId
    var items = 0
    source.onItem = {
      if (++items == 2) source.user = User("u", "user", listOf(MediaProgress("p", second, "e1", 20.0, 0.25, 5.0, false, null, null, 9L, 1L, null)))
    }

    assertEquals(3, run(preview).removed)

    assertTrue(file("e1", second).exists())
    assertFalse(file("e2", second).exists())
  }

  @Test
  fun aPodcastWhoseProgressCannotBeReadAgainIsSkippedAsFailed() {
    twoPodcasts()
    val preview = preview()
    var items = 0
    var users = 0
    source.onItem = { items++ }
    // The answer is taken before onUser runs, so this fails the read after the second podcast
    source.onUser = { if (++users == 2) source.user = null }

    assertEquals(OlderDownloads.Result(2, 32, 1, adopted = 2), run(preview))

    assertTrue(file("e1", preview.podcasts[1].libraryItemId).exists())
  }

  private fun threePodcasts() {
    listOf("li_one", "li_two", "li_three").forEach {
      download("e1", "e2", pod = it)
      lists("e1", "e2", "e8", "e9", pod = it)
    }
  }

  @Test
  fun aRequestThatThrowsFailsOnlyItsPodcast() {
    threePodcasts()
    val preview = preview()
    val second = preview.podcasts[1].libraryItemId
    source.onItem = { if (it == second) throw IllegalStateException("synthetic") }

    assertEquals(OlderDownloads.Result(4, 64, 1, adopted = 4), run(preview))
    assertEquals(1, preview().failedPodcasts)

    assertTrue(file("e1", second).exists())
  }

  @Test
  fun aRemovalThatThrowsHalfWayStillReportsWhatIsGone() {
    threePodcasts()
    // The second podcast has two local copies: the removal dies between them
    val preview = preview()
    val second = preview.podcasts[1].libraryItemId
    download("e2", pod = second, itemId = "second_copy")
    val local = DeviceManager.dbManager.getLocalLibraryItem(localId(second))!!
    (local.media as Podcast).episodes!!.removeAll { it.serverEpisodeId == "e2" }
    DeviceManager.dbManager.saveLocalLibraryItem(local)
    val copy = DeviceManager.dbManager.getLocalLibraryItem("second_copy")!!
    val moved = File(ctx.filesDir, "downloads/$second/copy/e2.mp3").apply { parentFile?.mkdirs(); writeBytes(ByteArray(16) { 1 }) }
    copy.localFiles.single().absolutePath = moved.absolutePath
    DeviceManager.dbManager.saveLocalLibraryItem(copy)
    val both = listOf(file("e1", second), moved)
    AutoDownloadRetention.journal = object : MoveJournal {
      override fun all() = emptyList<StorageMoveJournalEntry>()
      override fun get(itemId: String): StorageMoveJournalEntry? {
        val inSecond = itemId == localId(second) || itemId == "second_copy"
        check(!inSecond || both.count { it.exists() } != 1) { "synthetic" }
        return null
      }
      override fun put(entry: StorageMoveJournalEntry) = Unit
      override fun remove(itemId: String) = Unit
    }

    val result = run(preview)

    assertEquals(OlderDownloads.Result(5, 80, 1, adopted = 6, notRemoved = 1), result)
    assertEquals(1, both.count { it.exists() })
    assertEquals(1, deletedCalls)
  }

  // ---- the account ----

  private val changed = OlderDownloads.Result(0, 0, 0, OlderDownloads.CHANGED)

  private fun otherUser() = ServerConnectionConfig("cfg", 0, "srv", server.address, null, "v", "other", "token", null)
  private fun otherServer() = ServerConnectionConfig("cfg2", 0, "srv", server.address, null, "u", "user", "token", null)

  private fun stopsUnchanged(change: (OlderDownloads.Preview) -> OlderDownloads.Result) {
    reset()
    source.user = User("u", "user", emptyList())
    source.onUser = {}
    source.onItem = {}
    fourToRemove()
    val preview = preview()

    assertEquals(changed, change(preview))

    assertEquals(emptySet<String>(), owned())
    assertTrue((1..4).all { file("e$it").exists() })
  }

  @Test
  fun anotherAccountBeforeTheFirstChangeStopsTheRun() {
    for (other in listOf(otherUser(), otherServer())) {
      stopsUnchanged { DeviceManager.serverConnectionConfig = other; run(it) }
      stopsUnchanged { source.onUser = { DeviceManager.serverConnectionConfig = other }; run(it) }
      stopsUnchanged { source.onItem = { DeviceManager.serverConnectionConfig = other }; run(it) }
    }
    stopsUnchanged { source.user = User("v", "other", emptyList()); run(it) }
    stopsUnchanged { source.onItem = { source.user = User("v", "other", emptyList()) }; run(it) }
  }

  @Test
  fun anotherAccountAfterTheFirstPodcastReportsWhatWasRemoved() {
    twoPodcasts()
    AutoDeleteManager.setSkippedForLimit(ctx, 0)
    val preview = preview()
    var items = 0
    source.onItem = { if (++items == 2) DeviceManager.serverConnectionConfig = otherServer() }

    assertEquals(OlderDownloads.Result(2, 32, 0, OlderDownloads.INTERRUPTED, adopted = 2), run(preview))

    val second = preview.podcasts[1].libraryItemId
    assertTrue(file("e1", second).exists() && file("e2", second).exists())
    assertEquals(emptySet<String>(), owned(second))
    assertEquals(1, deletedCalls)
  }

  @Test
  fun aCheckThatDoesNotEndMakesTheRunGiveUp() {
    fourToRemove()
    val preview = preview()
    OlderDownloads.lockTimeoutMs = 50
    runBlocking {
      val entered = CompletableDeferred<Unit>()
      val done = CompletableDeferred<Unit>()
      val holder = launch(Dispatchers.IO) { AutoDownloadManager.withCheckLock(20_000) { entered.complete(Unit); done.await() } }
      entered.await()
      try {
        assertEquals(OlderDownloads.Result(0, 0, 0, OlderDownloads.BUSY), OlderDownloads.run(ctx, preview))
      } finally {
        done.complete(Unit)
        holder.join()
      }
    }
    assertTrue(file("e1").exists())
  }

  // ---- the check after a run ----

  private fun checksAfterARun(skipped: Int): Int {
    fourToRemove()
    val preview = preview()
    AutoDeleteManager.setSkippedForLimit(ctx, skipped)
    requests.clear()

    assertEquals(4, run(preview).removed)

    val deadline = System.currentTimeMillis() + 5_000
    while (skipped > 0 && "/api/me" !in requests && System.currentTimeMillis() < deadline) Thread.sleep(10)
    Thread.sleep(300)
    idle()
    return requests.count { it == "/api/me" }
  }

  @Test
  fun roomFreedWhileEpisodesDidNotFitStartsOneCheck() {
    assertEquals(1, checksAfterARun(52))
  }

  @Test
  fun aRunStartsNoCheckWhenNothingWasSkipped() {
    assertEquals(0, checksAfterARun(0))
  }

  // ---- episodes gone from the server ----

  @Test
  fun episodesGoneFromTheServerAreSetAsideUntilACheckSeesThemAgain() {
    download("e1", "e2")
    lists("e9")
    val preview = preview()
    assertEquals(setOf("e1", "e2"), preview.podcasts.single().missing)

    assertEquals(OlderDownloads.Result(0, 0, 0), run(preview))

    assertTrue(file("e1").exists() && file("e2").exists())
    assertEquals(OlderDownloads.Summary(0, 0), OlderDownloads.count(ctx))

    responses["/api/items/$pod"] = jacksonObjectMapper().writeValueAsString(item("e1"))
    DeviceManager.deviceData.deviceSettings = settings().apply { downloadsLimitGb = 0 }
    runBlocking { AutoDownloadManager.check(ctx, AutoDownloadManager.Trigger.SETTINGS) }

    assertEquals(OlderDownloads.Summary(1, 16), OlderDownloads.count(ctx))
  }

  @Test
  fun theServerIsAskedForTheUserAndEachPodcast() {
    OlderDownloads.source = previousSource
    download("e1", "e2")
    responses["/api/items/$pod"] = jacksonObjectMapper().writeValueAsString(item("e1", "e2", "e8", "e9"))

    assertEquals(setOf("e1", "e2"), preview().podcasts.single().remove)

    assertEquals(listOf("/api/me", "/api/items/$pod"), requests.toList())
  }
}
