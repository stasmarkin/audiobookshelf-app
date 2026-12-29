package app.absplus.android.managers

import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import app.absplus.android.data.AudioFile
import app.absplus.android.data.AudioTrack
import app.absplus.android.data.DeviceData
import app.absplus.android.data.DeviceSettings
import app.absplus.android.data.FileMetadata
import app.absplus.android.data.LibraryItem
import app.absplus.android.data.LocalFile
import app.absplus.android.data.LocalLibraryItem
import app.absplus.android.data.Podcast
import app.absplus.android.data.PodcastAutoDownloadEntry
import app.absplus.android.data.PodcastEpisode
import app.absplus.android.data.PodcastMetadata
import app.absplus.android.data.ServerConnectionConfig
import app.absplus.android.device.DeviceManager
import app.absplus.android.player.SeekProgressPersistenceTest
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.paperdb.Paper
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.Provider
import java.security.Security
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** When a check runs again, against real checks of a local fake server; every check asks it for /api/me once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoDownloadRepeatTest {
  private lateinit var ctx: Context
  private lateinit var previousData: DeviceData
  private var previousActive: ServerConnectionConfig? = null
  private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  private val requests = CopyOnWriteArrayList<String>()
  private val responses = HashMap<String, String>()
  private val mapper = jacksonObjectMapper()
  private val server = ServerConnectionConfig("cfg", 0, "srv", "http://127.0.0.1:${socket.localPort}", null, "u", "user", "token", null)
  private val pod = "li_pod"
  private val gb = 1024L * 1024 * 1024

  @Before
  fun setUp() {
    // ApiHandler opens the Android keystore in its constructor; Robolectric has none
    Security.addProvider(object : Provider("RepeatFixture", 1.0, "Empty test-only keystore") {
      init { put("KeyStore.AndroidKeyStore", SeekProgressPersistenceTest.EmptyKeyStore::class.java.name) }
    })
    ctx = ApplicationProvider.getApplicationContext()
    DbManager.initialize(ctx)
    listOf("downloadItems", "localLibraryItems", "localMediaProgress", "autoDownload").forEach { Paper.book(it).destroy() }
    AutoDownloadStore.clearCacheForTests()
    ctx.getSharedPreferences("absplus_auto_delete", Context.MODE_PRIVATE).edit().clear().commit()
    previousData = DeviceManager.deviceData
    previousActive = DeviceManager.serverConnectionConfig
    DeviceManager.deviceData = DeviceData(mutableListOf(server), "cfg", settings(limitGb = 1), null)
    DeviceManager.serverConnectionConfig = server
    online(true)
    responses["/api/me"] = """{"id":"u","username":"user","mediaProgress":[]}"""
    serve()
  }

  @After
  fun tearDown() {
    // A requested check may still be running; it must not leak into the next test
    idle()
    socket.close()
    Security.removeProvider("RepeatFixture")
    DeviceManager.deviceData = previousData
    DeviceManager.serverConnectionConfig = previousActive
    AutoDownloadStore.clearCacheForTests()
  }

  private fun settings(limitGb: Int, autoDownload: Boolean = true) = DeviceSettings.default().apply {
    autoDownloadEnabled = autoDownload
    autoDeleteFinishedBooks = false
    downloadsLimitGb = limitGb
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

  private fun online(connected: Boolean) {
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = ShadowNetworkCapabilities.newInstance()
    if (connected) {
      shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
    shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
  }

  private val checks get() = requests.count { it == "/api/me" }

  private fun idle() = runBlocking { assertNotNull(AutoDownloadManager.withCheckLock(20_000) { }) }

  private fun awaitChecks(count: Int) {
    val deadline = System.currentTimeMillis() + 20_000
    while (checks < count && System.currentTimeMillis() < deadline) Thread.sleep(10)
    idle()
    // Time for one check too many to show up
    Thread.sleep(300)
    idle()
    assertEquals(count, checks)
  }

  /** Runs [block] while a check holds the lock. */
  private fun whileBusy(block: () -> Unit) = runBlocking {
    val entered = CompletableDeferred<Unit>()
    val done = CompletableDeferred<Unit>()
    val holder: Job = CoroutineScope(Dispatchers.IO).launch {
      val held = AutoDownloadManager.withCheckLock(20_000) {
        entered.complete(Unit)
        done.await()
      }
      if (held == null) entered.completeExceptionally(AssertionError("the check lock was never released"))
    }
    withTimeout(25_000) { entered.await() }
    try {
      block()
    } finally {
      done.complete(Unit)
      holder.join()
    }
  }

  private fun publish(versionAtStart: Long, skipped: Int) =
          AutoDownloadManager.publishLimit(ctx, versionAtStart, if (skipped > 0) mapOf(pod to skipped) else emptyMap(), emptySet())

  private fun storedCount(count: Int) =
          ctx.getSharedPreferences("absplus_auto_delete", Context.MODE_PRIVATE).edit().putInt("skippedForLimit", count).commit()

  private fun episode(id: String, publishedAt: Long, size: Long) = FileMetadata("$id.mp3", ".mp3", "/p/$id.mp3", "$id.mp3", size).let { meta ->
    val track = AudioTrack(1, 0.0, 20.0, meta.filename, "/api/items/x/file/1", "audio/mpeg", meta, false, null, null)
    PodcastEpisode(id, 1, null, null, id, null, null, null, publishedAt, AudioFile(1, "1$publishedAt", meta), track, null, 20.0, size, null, null)
  }

  private fun servePodcast(vararg episodes: PodcastEpisode, pod: String = this.pod) {
    val podcast = Podcast(PodcastMetadata("Synthetic", null, null, mutableListOf(), false), null, mutableListOf(), mutableListOf(*episodes), false, episodes.size)
    val item = LibraryItem(pod, "1", "lib", "folder", "/p", "p", 0, 0, 0, 0, 0, null, null, false, false, "podcast", podcast, mutableListOf(), null, null, null, null)
    responses["/api/items/$pod"] = mapper.writeValueAsString(item)
    AutoDownloadStore.setSettings("cfg", pod, PodcastAutoDownloadEntry.ENABLED_ON, 1)
  }

  /** An automatically downloaded episode on the device, older than the one the window wants. */
  private fun downloadedOldEpisode(pod: String = this.pod, newestToo: Boolean = false): File {
    val ids = if (newestToo) listOf("old", "new") else listOf("old")
    val downloads = ids.map { File(ctx.filesDir, "downloads/$pod/$it.mp3").apply { parentFile?.mkdirs(); writeBytes(ByteArray(16) { 1 }) } }
    val episodes = ids.zip(downloads).map { (id, file) ->
      val track = AudioTrack(1, 0.0, 20.0, file.name, file.toURI().toString(), "audio/mpeg", null, true, "lf_$id", null)
      PodcastEpisode("local_ep_$id", 1, null, null, id, null, null, null, 1L, null, track, null, 20.0, 16L, id, "local_ep_$id")
    }.toMutableList()
    val media = Podcast(PodcastMetadata("Synthetic", null, null, mutableListOf(), false), null, mutableListOf(), episodes, false, ids.size)
    val files = ids.zip(downloads).map { (id, file) -> LocalFile("lf_$id", file.name, file.toURI().toString(), file.parent!!, file.absolutePath, "audio/mpeg", 16L) }.toMutableList()
    DeviceManager.dbManager.saveLocalLibraryItem(
            LocalLibraryItem("local_$pod", "internal-podcast", "", "", "", false, "podcast", media, files, null, null, true, "cfg", server.address, "u", pod))
    ids.forEach { AutoDownloadStore.markAutoQueued("cfg", pod, it) }
    return downloads.first()
  }

  private fun check() = runBlocking { AutoDownloadManager.check(ctx, AutoDownloadManager.Trigger.WORKER) }

  @Test
  fun aCheckIsRepeatedAfterAFailureOrWhenItFreedRoom() {
    assertFalse(AutoDownloadPolicy.shouldRepeat(0, 0))
    assertTrue(AutoDownloadPolicy.shouldRepeat(0, 1))
    assertTrue(AutoDownloadPolicy.shouldRepeat(1, 0))
  }

  @Test
  fun aCheckPublishesWhatDidNotFitAndIsRepeatedOnlyAfterFreeingRoom() {
    servePodcast(episode("new", 2, 2 * gb), episode("old", 1, 16))
    val old = downloadedOldEpisode()

    assertEquals(AutoDownloadManager.Status.DEFERRED, check())
    assertFalse(old.exists())
    assertEquals(AutoDeleteManager.LimitState(1, mapOf(pod to 1), gb, true), AutoDeleteManager.limitState(ctx))

    assertEquals(AutoDownloadManager.Status.STARTED, check())
  }

  /** One podcast only has an old episode to remove, the other one a new episode that does not fit. */
  private fun checkTwoPodcasts(removingFirst: Boolean): AutoDownloadManager.Status {
    val pods = listOf("li_one", "li_two")
    pods.forEach { AutoDownloadStore.setSettings("cfg", it, PodcastAutoDownloadEntry.ENABLED_ON, 1) }
    // The order a check goes through them
    val order = AutoDownloadStore.getEntriesForServer("cfg").keys.toList()
    val (removing, tooBig) = if (removingFirst) order else order.reversed()
    servePodcast(episode("new", 2, 16), episode("old", 1, 16), pod = removing)
    servePodcast(episode("new", 2, 2 * gb), pod = tooBig)
    val old = downloadedOldEpisode(removing, newestToo = true)

    val status = check()

    assertFalse(old.exists())
    assertEquals(1, AutoDeleteManager.getSkippedForLimit(ctx))
    assertEquals(order.map { "/api/items/$it" }, requests.filter { it.startsWith("/api/items/") })
    return status
  }

  @Test
  fun roomFreedAfterAnEpisodeDidNotFitRepeatsTheCheck() {
    assertEquals(AutoDownloadManager.Status.DEFERRED, checkTwoPodcasts(removingFirst = false))
  }

  @Test
  fun roomFreedBeforeAnEpisodeDidNotFitDoesNotRepeatTheCheck() {
    assertEquals(AutoDownloadManager.Status.STARTED, checkTwoPodcasts(removingFirst = true))
  }

  @Test
  fun aPodcastThatFailedToLoadKeepsItsPublishedCountAndIsRetried() {
    servePodcast(episode("new", 2, 2 * gb))
    check()
    responses.remove("/api/items/$pod")

    assertEquals(AutoDownloadManager.Status.DEFERRED, check())

    assertEquals(1, AutoDeleteManager.getSkippedForLimit(ctx))
  }

  @Test
  fun anEpisodeThatFitsButFailsToStartDoesNotKeepTheOldCount() {
    servePodcast(episode("new", 2, 2 * gb))
    check()
    assertEquals(1, AutoDeleteManager.getSkippedForLimit(ctx))
    // Fits, but its queue record cannot be written: the file name would be too long
    servePodcast(episode("n".repeat(250), 3, 16))

    assertEquals(AutoDownloadManager.Status.DEFERRED, check())

    assertEquals(1, AutoDownloadStore.get("cfg", pod).failedAttempts.size)
    assertEquals(0, AutoDeleteManager.getSkippedForLimit(ctx))
  }

  @Test
  fun anEpisodeRefusedBeforeItsSizeWasComparedKeepsTheOldCount() {
    servePodcast(episode("new", 2, 2 * gb))
    check()
    // No audio track, so the download is refused before the limit is looked at
    servePodcast(episode("next", 3, 16).apply { audioTrack = null })

    assertEquals(AutoDownloadManager.Status.DEFERRED, check())

    assertEquals(1, AutoDeleteManager.getSkippedForLimit(ctx))
  }

  @Test
  fun requestsMadeWhileACheckRunsStartOneCheckAfterIt() {
    whileBusy {
      AutoDownloadManager.requestCheck(ctx)
      AutoDownloadManager.requestCheck(ctx)
      Thread.sleep(200)
      assertEquals(0, checks)
    }
    awaitChecks(1)
  }

  @Test
  fun aRequestWithoutARunningCheckStartsAtOnce() {
    AutoDownloadManager.requestCheck(ctx)
    awaitChecks(1)
  }

  @Test
  fun aRequestRacingTheEndOfACheckIsNotLost() {
    repeat(50) { round ->
      whileBusy { AutoDownloadManager.requestCheck(ctx) }
      val deadline = System.currentTimeMillis() + 20_000
      while (checks <= round && System.currentTimeMillis() < deadline) Thread.sleep(1)
      assertTrue("round $round", checks > round)
      idle()
    }
  }

  @Test
  fun aRequestedCheckRemovesNoEpisodes() {
    servePodcast(episode("new", 2, 2 * gb), episode("old", 1, 16))
    val old = downloadedOldEpisode()

    AutoDownloadManager.requestCheck(ctx)
    awaitChecks(1)

    assertTrue("/api/items/$pod" in requests)
    assertTrue(old.exists())
  }

  @Test
  fun aRequestedCheckKeepsTheNetworkCondition() {
    online(false)

    AutoDownloadManager.requestCheck(ctx)

    Thread.sleep(500)
    idle()
    assertEquals(0, checks)
  }

  @Test
  fun aLimitRaisedOrSwitchedOffDuringACheckRepeatsItOnce() {
    for (previous in listOf(0, 52)) {
      for (newLimit in listOf(20, 0)) {
        AutoDeleteManager.applySettings(ctx, settings(limitGb = 10))
        storedCount(previous)
        requests.clear()

        whileBusy {
          val version = AutoDeleteManager.limitVersion
          AutoDeleteManager.applySettings(ctx, settings(limitGb = newLimit))
          publish(version, 7)
        }

        awaitChecks(1)
        // The requested check found no podcasts, so only a stale count could be left
        assertEquals("previous $previous, limit $newLimit", 0, AutoDeleteManager.getSkippedForLimit(ctx))
      }
    }
  }

  @Test
  fun theStaleCountOfACheckIsNotWritten() {
    AutoDeleteManager.applySettings(ctx, settings(limitGb = 10))
    storedCount(52)

    whileBusy {
      val version = AutoDeleteManager.limitVersion
      AutoDeleteManager.applySettings(ctx, settings(limitGb = 20))
      publish(version, 7)
      assertEquals(52, AutoDeleteManager.getSkippedForLimit(ctx))
    }
    awaitChecks(1)
  }

  @Test
  fun aLimitChangedAndChangedBackDuringACheckDropsItsCount() {
    AutoDeleteManager.applySettings(ctx, settings(limitGb = 20))

    whileBusy {
      val version = AutoDeleteManager.limitVersion
      AutoDeleteManager.applySettings(ctx, settings(limitGb = 10))
      AutoDeleteManager.applySettings(ctx, settings(limitGb = 20))
      publish(version, 7)
      assertEquals(0, AutoDeleteManager.getSkippedForLimit(ctx))
    }
    awaitChecks(1)
  }

  private fun checksAfterSaving(from: Int, to: DeviceSettings): Int {
    AutoDeleteManager.applySettings(ctx, settings(limitGb = from))
    storedCount(52)
    requests.clear()
    AutoDeleteManager.applySettings(ctx, to)
    Thread.sleep(500)
    idle()
    return checks
  }

  @Test
  fun savingAHigherOrNoLimitStartsACheck() {
    assertEquals(1, checksAfterSaving(10, settings(limitGb = 20)))
    assertEquals(1, checksAfterSaving(10, settings(limitGb = 0)))
  }

  @Test
  fun savingALowerLimitStartsNoCheck() {
    assertEquals(0, checksAfterSaving(20, settings(limitGb = 10)))
    assertEquals(52, AutoDeleteManager.getSkippedForLimit(ctx))
  }

  @Test
  fun switchingAutoDownloadOffClearsTheNoticeAndStartsNoCheck() {
    AutoDeleteManager.setSkippedForLimit(ctx, 52, mapOf(pod to 52))

    AutoDeleteManager.applySettings(ctx, settings(limitGb = 20, autoDownload = false))

    assertEquals(0, AutoDeleteManager.getSkippedForLimit(ctx))
    assertNull(shadowOf(ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).getNotification(14))
    Thread.sleep(500)
    idle()
    assertEquals(0, checks)
  }

  @Test
  fun savingSettingsKeepsTheDownloadStorage() {
    DeviceManager.deviceData.deviceSettings!!.downloadStorage = "sd:1234-5678"

    AutoDeleteManager.applySettings(ctx, settings(limitGb = 5))

    assertEquals("sd:1234-5678", DeviceManager.deviceData.deviceSettings!!.downloadStorage)
  }

  @Test
  fun waitingForABusyCheckGivesUp() = whileBusy {
    assertNull(runBlocking { AutoDownloadManager.withCheckLock(50) { } })
  }
}
