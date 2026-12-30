package app.absplus.android.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import app.absplus.android.data.*
import app.absplus.android.device.DeviceManager
import app.absplus.android.managers.DbManager
import app.absplus.android.player.PlayerNotificationService.PlaylistQueueItem
import app.absplus.android.sync.ActiveServer
import app.absplus.android.sync.ServerState
import app.absplus.android.sync.SyncEngine
import com.google.android.exoplayer2.PlaybackParameters
import com.google.android.exoplayer2.Player
import io.paperdb.Paper
import java.lang.reflect.Proxy
import java.security.Provider
import java.security.Security
import java.time.Duration
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * A created player service whose player, server request and player preparation are stand-ins: the queue advance,
 * Play and sleep timer decisions are the real ones. Synthetic data only.
 */
class QueueFixture {
  data class Prepared(val session: PlaybackSession, val playWhenReady: Boolean)

  val ctx: Context = ApplicationProvider.getApplicationContext()
  var playbackState = Player.STATE_READY
  var playing = false
  var position = 0L
  val playerCalls = mutableListOf<String>()
  /** What AudioManager reports as playing media. */
  val sounds = mutableSetOf<Any>()
  val requests = mutableListOf<Pair<PlaylistQueueItem, (PlaybackSession?) -> Unit>>()
  val prepared = mutableListOf<Prepared>()
  val events = mutableListOf<Pair<String, Any?>>()
  val service: PlayerNotificationService

  init {
    Security.addProvider(object : Provider(PROVIDER, 1.0, "Empty test-only keystore") {
      init { put("KeyStore.AndroidKeyStore", SeekProgressPersistenceTest.EmptyKeyStore::class.java.name) }
    })
    Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ANDROID_ID, "synthetic-device")
    DbManager.initialize(ctx)
    listOf("localLibraryItems", "localMediaProgress", "playbackSession", "mediaItemHistory", "device").forEach { Paper.book(it).destroy() }
    DeviceManager.deviceData = DeviceData(mutableListOf(), null, DeviceSettings.default(), null)
    DeviceManager.serverConnectionConfig = null
    DeviceManager.widgetUpdater = null
    service = Robolectric.buildService(PlayerNotificationService::class.java).create().get()
    DeviceManager.widgetUpdater = null
    service.currentPlayer = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
      when (method.name) {
        "getPlaybackState" -> playbackState
        "isPlaying" -> playing
        "getPlayWhenReady" -> playing
        "getCurrentPosition" -> position
        "getMediaItemCount" -> 1
        "getPlaybackParameters" -> PlaybackParameters.DEFAULT
        "play" -> { playerCalls += "play"; null }
        "pause" -> { playerCalls += "pause"; playing = false; null }
        "seekTo" -> { position = args!!.last() as Long; playerCalls += "seekTo $position"; null }
        "seekToDefaultPosition" -> { playerCalls += "rewind"; null }
        else -> when (method.returnType) {
          Boolean::class.javaPrimitiveType -> false
          Int::class.javaPrimitiveType -> 0
          Long::class.javaPrimitiveType -> 0L
          Float::class.javaPrimitiveType -> 1f
          else -> null
        }
      }
    } as Player
    service.clientEventEmitter = Proxy.newProxyInstance(
      PlayerNotificationService.ClientEventEmitter::class.java.classLoader, arrayOf(PlayerNotificationService.ClientEventEmitter::class.java)
    ) { _, method, args -> events += method.name to args?.firstOrNull(); null } as PlayerNotificationService.ClientEventEmitter
    service.isQueueServerReady = { true }
    service.mediaSounds = { sounds.toSet() }
    service.requestQueueSession = { item, done -> requests += item to done }
    service.prepareQueuedSession = { session, playWhenReady, _ ->
      prepared += Prepared(session, playWhenReady)
      service.currentPlaybackSession = session
      playbackState = Player.STATE_READY
    }
  }

  fun close() {
    service.sleepTimerManager.cancelSleepTimer()
    // The created service starts the process-wide engine, which would write into the next tests' Paper
    SyncEngine.resetForTest()
    Security.removeProvider(PROVIDER)
  }

  val stops get() = events.filter { it.first == "onQueueAdvanceStopped" }.map { it.second }

  fun idle(seconds: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))

  /** The start of a queue item reads its copies and progress off the main thread. */
  fun settle() {
    val deadline = System.nanoTime() + 5_000_000_000L
    // An answer starts another job on the main looper, so the last one is looked up again each round
    do { idle(); if (service.queueStartJob?.isActive == true) Thread.sleep(2) } while (service.queueStartJob?.isActive == true && System.nanoTime() < deadline)
    check(service.queueStartJob?.isActive != true) { "the queue start did not finish" }
    idle()
  }

  /** The server goes away before the next item is requested: the queue waits on it. */
  fun serverAway() {
    val config = ServerConnectionConfig("cfg", 0, "srv", "https://abs.test.invalid", null, "u", "user", "synthetic", null)
    DeviceManager.deviceData.serverConnectionConfigs.add(config)
    ActiveServer.init(ctx)
    ActiveServer.remember("cfg")
    service.isQueueServerReady = { false }
  }

  fun serverBack() {
    service.isQueueServerReady = { true }
    val action = service.awaiting.onServerState(ServerState.ONLINE, "cfg")
    service.javaClass.declaredMethods.single { it.name == "perform" }.apply { isAccessible = true }.invoke(service, action)
    settle()
  }

  fun advance(playWhenReady: Boolean = true) {
    service.advancePlaylistQueue(playWhenReady)
    settle()
  }

  fun play(restartIfEnded: Boolean = false) {
    service.play(restartIfEnded)
    settle()
  }

  fun playPause(): Boolean = service.playPause().also { settle() }

  /** Answers the latest server request; a null session is a failed request. */
  fun answer(session: PlaybackSession?) {
    requests.last().second(session)
    settle()
  }

  fun onCellular(setting: StreamingUsingCellularSetting) {
    DeviceManager.deviceData.deviceSettings!!.streamingUsingCellular = setting
    val connectivityManager = ctx.getSystemService(ConnectivityManager::class.java)
    val capabilities = ShadowNetworkCapabilities.newInstance()
    shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
    shadowOf(connectivityManager).setNetworkCapabilities(connectivityManager.activeNetwork, capabilities)
  }

  private val media by lazy { java.io.File(ctx.filesDir, "synthetic.wav").apply { writeText("synthetic") }.path }

  private fun track(duration: Double) = AudioTrack(1, 0.0, duration, "Synthetic", media, "audio/wav",
    FileMetadata("synthetic.wav", "wav", media, "synthetic.wav", 9), true, "file", 1)

  fun streamed(episodeId: String?, duration: Double = 600.0, currentTime: Double = 0.0, itemId: String = "server-item") =
    PlaybackSession("session-$itemId-$episodeId", "user", itemId, episodeId, if (episodeId == null) "book" else "podcast",
      MediaTypeMetadata("Synthetic", false), DeviceInfo("d", "m", "x", 35, "0"), mutableListOf(), "Synthetic", null, null,
      duration, PLAYMETHOD_DIRECTPLAY, 1L, 1L, 0L, mutableListOf(track(duration)), currentTime, null, null, null, null, null, null)

  private fun episode(id: String) = PodcastEpisode(id, 1, null, null, "Episode $id", null, null, null, null, null, track(600.0), null, 600.0, null, null, null)

  /** A downloaded podcast holding these episodes (app storage, or a folder id of the caller's). */
  fun download(vararg episodeIds: String, folderId: String = "internal-podcast"): LocalLibraryItem {
    val item = LocalLibraryItem("local_show", folderId, "", "", "", false, "podcast",
      Podcast(PodcastMetadata("Show", null, null, mutableListOf(), false), null, mutableListOf(), episodeIds.map { episode(it) }.toMutableList(), false, null),
      mutableListOf(), null, null, true, null, null, null, "server-item")
    DeviceManager.dbManager.saveLocalLibraryItem(item)
    return item
  }

  /** The service as it is when the current entry has just played to its end. */
  fun ended(session: PlaybackSession, vararg queue: PlaylistQueueItem, index: Int = 0) {
    service.currentPlaybackSession = session
    service.playlistQueue = queue.toList()
    service.playlistQueueIndex = if (queue.isEmpty()) -1 else index
    playbackState = Player.STATE_ENDED
    position = (session.duration * 1000).toLong()
  }

  companion object {
    private const val PROVIDER = "QueueFixture"
    fun entry(episodeId: String?, itemId: String = "server-item") = PlaylistQueueItem(itemId, episodeId)
    fun local(episodeId: String) = PlaylistQueueItem("local_show", episodeId)
  }
}
