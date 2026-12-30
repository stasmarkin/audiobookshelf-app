package app.absplus.android.player

import app.absplus.android.diagnostics.DLog
import android.annotation.SuppressLint
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.*
import android.net.wifi.WifiManager
import android.os.*
import android.os.PowerManager
import android.provider.Settings
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import androidx.media.VolumeProviderCompat
import android.media.AudioManager
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.utils.MediaConstants
import app.absplus.android.BuildConfig
import app.absplus.android.R
import app.absplus.android.data.*
import app.absplus.android.data.DeviceInfo
import app.absplus.android.device.DeviceManager
import app.absplus.android.device.AndroidVolumeProbe
import app.absplus.android.managers.DbManager
import app.absplus.android.sync.SyncRuntime
import app.absplus.android.sync.ActiveServer
import app.absplus.android.sync.LocalCopyReady
import app.absplus.android.sync.ServerReachability
import app.absplus.android.sync.ServerState
import app.absplus.android.managers.LocalItemLocks
import app.absplus.android.managers.LibraryItemDownloadStarter
import app.absplus.android.device.AppStorage
import app.absplus.android.managers.PlaybackRestoreStore
import app.absplus.android.managers.PlaybackRestoreStore.LOG_TAG as RESTORE_TAG
import app.absplus.android.managers.SleepTimerManager
import android.content.pm.ServiceInfo
import androidx.media.session.MediaButtonReceiver
import app.absplus.android.media.AutoRefresh
import app.absplus.android.media.AutoSnapshot
import app.absplus.android.media.CoverCache
import app.absplus.android.media.MediaManager
import app.absplus.android.media.MediaProgressSyncer
import app.absplus.android.media.getUriToAbsIconDrawable
import app.absplus.android.media.getUriToDrawable
import app.absplus.android.plugins.AbsLogger
import app.absplus.android.server.ApiHandler
import app.absplus.android.services.StorageMoveService
import com.google.android.exoplayer2.*
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.ext.mediasession.MediaSessionConnector
import com.google.android.exoplayer2.ext.mediasession.MediaSessionConnector.CustomActionProvider
import com.google.android.exoplayer2.ext.mediasession.TimelineQueueNavigator
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.mp3.Mp3Extractor
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.ui.PlayerNotificationManager
import com.google.android.exoplayer2.upstream.*
import java.util.*
import kotlin.concurrent.schedule
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs
import app.absplus.android.db.userdata.MediaProgressEntity
import app.absplus.android.db.replica.ReplicaDatabase
import app.absplus.android.sync.CatalogJson
import app.absplus.android.sync.SyncEngine

const val SLEEP_TIMER_WAKE_UP_EXPIRATION = 120000L // 2m
const val PLAYER_CAST = "cast-player"
const val PLAYER_EXO = "exo-player"
const val NO_AUDIO_FILES_MESSAGE = "No audio files found on device. Download book again to fix."
private const val PROGRESS_ROW_TIMEOUT_MS = 3_000L
private const val SERVER_PROGRESS_TIMEOUT_MS = 10_000L
// A queue start waits this long at most for the awaited item's display; a later one is shown when it arrives
private const val AWAITING_READ_TIMEOUT_MS = 1_000L
// Within that read: a busy write queue then only loses the awaited item's position
private const val AWAITING_PROGRESS_BUDGET_MS = 500L

class PlayerNotificationService : MediaBrowserServiceCompat() {

  companion object {
    var isStarted = false
    var isClosed = false
    var isUnmeteredNetwork = false
    var hasNetworkConnectivity = false // Not 100% reliable has internet
    var isSwitchingPlayer = false // Used when switching between cast player and exoplayer
    private const val RESUME_WAKE_MS = 60_000L

    // The running service, for background work (auto delete) that must not remove what is playing or queued
    @Volatile var live: PlayerNotificationService? = null
  }

  private val tag = "PlayerNotificationServ"
  private var keepPlaybackPin = false

  interface ClientEventEmitter {
    fun onPlaybackSession(playbackSession: PlaybackSession)
    fun onPlaybackClosed()
    fun onPlayingUpdate(isPlaying: Boolean)
    fun onMetadata(metadata: PlaybackMetadata)
    fun onSleepTimerEnded(currentPosition: Long)
    fun onSleepTimerSet(sleepTimeRemaining: Int, isAutoSleepTimer: Boolean)
    fun onLocalMediaProgressUpdate(localMediaProgress: LocalMediaProgress)
    fun onPlaybackFailed(errorMessage: String)
    fun onQueueAdvanceStopped(reason: String)
    fun onMediaPlayerChanged(mediaPlayer: String)
    fun onProgressSyncFailing()
    fun onProgressSyncSuccess()
    fun onNetworkMeteredChanged(isUnmetered: Boolean)
    fun onMediaItemHistoryUpdated(mediaItemHistory: MediaItemHistory)
    fun onPlaybackSpeedChanged(playbackSpeed: Float)
    fun onAwaitingServer(awaiting: Boolean, display: AwaitingDisplay?)
  }
  private val binder = LocalBinder()

  var clientEventEmitter: ClientEventEmitter? = null

  private lateinit var ctx: Context
  internal lateinit var mediaSessionConnector: MediaSessionConnector
  private lateinit var playerNotificationManager: PlayerNotificationManager
  lateinit var mediaSession: MediaSessionCompat
  private var remoteVolumeProvider: VolumeProviderCompat? = null
  private lateinit var transportControls: MediaControllerCompat.TransportControls

  lateinit var mediaManager: MediaManager
  lateinit var apiHandler: ApiHandler

  lateinit var mPlayer: ExoPlayer
  lateinit var currentPlayer: Player
  var castPlayer: CastPlayer? = null

  // Defense-in-depth receiver for Bluetooth disconnect / headphone unplug.
  // ExoPlayer's setHandleAudioBecomingNoisy(true) registers its own receiver,
  // but on some devices (Samsung One UI, Android 12+) the foreground service
  // re-assertion can interfere.  This explicit receiver ensures pause sticks.
  private var audioNoisyReceiver: BroadcastReceiver? = null

  lateinit var sleepTimerManager: SleepTimerManager
  lateinit var mediaProgressSyncer: MediaProgressSyncer

  private var notificationId = 10
  private var channelId = "audiobookshelf_channel"
  // Display name only: the id stays, so Android renames the existing channel and keeps its settings
  private var channelName = "Audiobookshelf+ Playback"

  @Volatile var currentPlaybackSession: PlaybackSession? = null
  private var initialPlaybackRate: Float? = null

  private val metadataScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
  private var metadataArtJob: Job? = null
  // Item starts that read media_progress before preparing, and the server watch of the wait below
  private val startScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

  // A stream that lost its server, or a queue stopped at an item it can only stream, waits here instead of closing
  val awaiting = AwaitingServer(onWaitChanged = { keepAwakeForWait() })
  private var waitWakeLock: PowerManager.WakeLock? = null
  internal val awaitingPresentation = AwaitingPresentation { shown, display -> onAwaitingPresentationChanged(shown, display) }
  /** The book a waiting queue is on, shown instead of the open session (or of nothing). */
  val awaitingDisplay: AwaitingDisplay? get() = awaitingPresentation.display
  private var awaitingCovers: Pair<AwaitingDisplay, AwaitingCover>? = null
  /** The cover of [awaitingDisplay], resolved off the main thread when it was read. */
  val awaitingCover: AwaitingCover? get() = awaitingCovers?.takeIf { it.first == awaitingDisplay }?.second
  // The start that resumes the awaited item, while its display stays on screen
  private var resumingTicket: StartGate.Ticket? = null
  // The connector would publish the open session's state and positions under the awaited item's title
  private var sessionDetachedForAwaiting = false
  // The notification of a wait with no session to draw one (same id: a prepared session's notification replaces it)
  private var awaitingNotificationShown = false
  private var lastStreamError = ""
  // Only the latest start that waits on something prepares the player
  private val startGate = StartGate()
  private val pauseOrigin = PauseOrigin()

  internal var isAndroidAuto = false
    private set

  // Playlist queue for native background advancement (bypasses WebView/JS layer)
  data class PlaylistQueueItem(
          val libraryItemId: String,
          val episodeId: String?,
          val ino: String? = null,
          val serverConnectionConfigId: String? = null,
          /** The server's track count of a book; a downloaded copy with fewer tracks streams. */
          val expectedTracks: Int? = null
  )
  // Persisted on every change so a widget/headset Play can rebuild the queue after process death
  @Volatile var playlistQueue: List<PlaylistQueueItem> = emptyList()
    set(value) {
      field = value
      if (value.isEmpty()) cancelQueueAdvance()
      PlaybackRestoreStore.saveQueue(this, field, playlistQueueIndex)
    }
  var playlistQueueIndex: Int = -1
    set(value) {
      field = value
      PlaybackRestoreStore.saveQueue(this, playlistQueue, field)
    }

  // A move to the next queued item, including the server retries. A response applies only to the latest attempt.
  private var advanceAttempt = 0
  private var isAdvancing = false
  private var advanceOrigin: PlaylistQueueItem? = null
  // Play or Pause pressed while the next item is still loading; the last one wins
  private var playRequestDuringAdvance: Boolean? = null
  private var isPreparingQueuedItem = false
  /** The item being prepared follows the previous one by itself, so a running sleep timer carries on. */
  var isQueueAdvance = false
    private set

  // Replaced by tests: the server request and the player preparation of a queue advance
  internal var requestQueueSession: (PlaylistQueueItem, (PlaybackSession?) -> Unit) -> Unit = { item, done ->
    apiHandler.playLibraryItem(item.libraryItemId, item.episodeId ?: "", getPlayItemRequestPayload(false), done)
  }
  internal var isQueueServerReady: () -> Boolean = { isServerReady }
  internal var closeUnusedSession: (PlaybackSession, ServerConnectionConfig?) -> Unit = { session, server ->
    apiHandler.closePlaybackSession(session.id, server) {}
  }
  /** The work of the latest queue start that runs off the main thread; tests wait for it. */
  internal var queueStartJob: Job? = null
    private set
  // The item a queue advance waits on: once the server is back its start goes on as that same advance
  private var awaitedAdvance: PlaylistQueueItem? = null
  // What sounded (this player included) when the service paused an item left for good (endCurrentItem) and the next one is
  // to play by itself. A paused player is not told about a focus loss, so a sound that is new since then is another app
  // the user turned to. Null once the user presses Play
  private var soundsBeforeOwnPause: Set<Any>? = null
  internal var mediaSounds: () -> Set<Any> = {
    // Android 7 cannot list them: there the next item always plays
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) emptySet()
    else getSystemService(AudioManager::class.java)?.activePlaybackConfigurations.orEmpty()
            .filter { it.audioAttributes.usage == android.media.AudioAttributes.USAGE_MEDIA }.toSet()
  }
  // The session left for good (endCurrentItem) while the next item was loading or awaited
  private var leftSessionId: String? = null
  internal var prepareQueuedSession: (PlaybackSession, Boolean, Float) -> Unit = { session, playWhenReady, playbackRate ->
    preparePlayer(session, playWhenReady, playbackRate)
  }

  // Session restoration (widget/headset/system Play when no media is prepared)
  private var isRestoringPlayback = false
  private var isServiceDestroyed = false
  // True while the service is foreground only because of a media-button start, before any media is prepared
  private var isMediaButtonPlaceholderForeground = false
  // Stops name the latest start id, so a queued start (a key's UP) keeps the service (see ServiceStopper)
  private val serviceStopper = ServiceStopper { startId -> stopSelfResult(startId) }
  // Foreground only for a queue that waits with nothing prepared (see holdForegroundForWait)
  private var waitHoldsForeground = false
  // Android refused a start from the background: the wait's notification asks for a Play (see onBackgroundStartRefused)
  private var startRefusedNoticeShown = false
    set(value) {
      field = value
      keepAwakeForWait()
    }
  // That start was of a download: the user's Play starts it again, with or without the server
  private var refusedLocalStart = false
  // Tests replace it with a refusal
  internal var startSelfInForeground: () -> Unit = { ContextCompat.startForegroundService(this, Intent(this, PlayerNotificationService::class.java)) }
  private val mainHandler = Handler(Looper.getMainLooper())
  // Releases a placeholder whose key-up never arrived (see MediaButtonLifecycle.KEY_UP_GRACE_MS)
  private val missingKeyUpRelease = Runnable {
    if (currentPlaybackSession == null && !isRestoringPlayback) releaseMediaButtonPlaceholderForeground("no key-up received")
  }

  // The following are used for the shake detection
  private var isShakeSensorRegistered: Boolean = false
  private var mSensorManager: SensorManager? = null
  private var mAccelerometer: Sensor? = null
  private var mShakeDetector: ShakeDetector? = null
  private var shakeSensorUnregisterTask: TimerTask? = null

  // These are used to trigger reloading if
  @Volatile private var forceReloadingAndroidAuto: Boolean = false
  @Volatile private var firstLoadDone: Boolean = false
  // The media browser answers here: the replica, the device database and Paper are not read on the main thread
  private val autoIOScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
  private val autoRefresh = AutoRefresh(System::currentTimeMillis)
  private val autoRefreshStarted = AtomicBoolean(false)
  private var autoRefreshTicker: Job? = null

  fun isBrowseTreeInitialized(): Boolean {
    return this::browseTree.isInitialized
  }

  // Cache latest search so it wont trigger again when returning from series for example
  @Volatile private var cachedSearch: String = ""
  @Volatile private var cachedSearchResults: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()

  /*
     Service related stuff
  */
  override fun onBind(intent: Intent): IBinder? {
    DLog.d(tag, "onBind")

    // Android Auto Media Browser Service
    if (SERVICE_INTERFACE == intent.action) {
      DLog.d(tag, "Is Media Browser Service")
      return super.onBind(intent)
    }
    return binder
  }

  inner class LocalBinder : Binder() {
    // Return this instance of LocalService so clients can call public methods
    fun getService(): PlayerNotificationService = this@PlayerNotificationService
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    isStarted = true
    serviceStopper.onStartCommand(startId)
    DLog.d(tag, "onStartCommand $startId action=${intent?.action}")

    if (StickyRestart.isEmptyRestart(intent, currentPlaybackSession != null, isRestoringPlayback)) {
      stopEmptyStickyRestart()
      return START_NOT_STICKY
    }

    if (MediaButtonLifecycle.isOrphanForegroundStart(intent, currentPlaybackSession != null, isRestoringPlayback, PlayerNotificationListener.isForegroundService)) {
      // Android requires startForeground() for this start even though nothing is prepared any more
      DLog.w(RESTORE_TAG, "Foreground start with nothing prepared - satisfying it and stopping")
      startMediaButtonPlaceholderForeground()
      releaseMediaButtonPlaceholderForeground("orphan foreground start")
      return START_NOT_STICKY
    }

    if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
      // MediaButtonReceiver started us with startForegroundService, so we must be foreground
      // promptly even if nothing is prepared yet (e.g. widget Play after the service was destroyed)
      DLog.i(RESTORE_TAG, "Media button start command | sessionPrepared=${currentPlaybackSession != null} | foreground=${PlayerNotificationListener.isForegroundService}")
      if (!PlayerNotificationListener.isForegroundService) startMediaButtonPlaceholderForeground()
      // null = no key event, so the session callback (which normally releases the placeholder) won't run
      if (MediaButtonReceiver.handleIntent(mediaSession, intent) == null) onMediaButtonHandled()
    }

    return START_STICKY
  }

  // System restart after process death with nothing prepared (see StickyRestart): remove the dead
  // notification and stop. Resumable state is untouched; onDestroy redraws the widget as not playing.
  private fun stopEmptyStickyRestart() {
    DLog.i(RESTORE_TAG, "Sticky restart with no prepared session - removing stale notification and stopping | resumable=${PlaybackRestoreStore.isResumable(this)}")
    stopForeground(Service.STOP_FOREGROUND_REMOVE)
    NotificationManagerCompat.from(this).cancel(notificationId)
    PlayerNotificationListener.isForegroundService = false
    isStarted = false
    stopSelf()
  }

  private fun startMediaButtonPlaceholderForeground() {
    val title = awaitingDisplay?.title ?: DeviceManager.deviceData.lastPlaybackSession?.displayTitle ?: getString(R.string.app_name)
    val notification = NotificationCompat.Builder(this, channelId)
      .setSmallIcon(R.drawable.icon_monochrome)
      .setContentTitle(title)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .setSilent(true)
      .build()
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
      } else {
        startForeground(notificationId, notification)
      }
      PlayerNotificationListener.isForegroundService = true
      isMediaButtonPlaceholderForeground = true
      DLog.i(RESTORE_TAG, "Started placeholder foreground for media button")
    } catch (e: Exception) {
      DLog.e(RESTORE_TAG, "Could not start placeholder foreground: $e")
    }
  }

  // Called once a media button command has finished; drops the placeholder if nothing ended up playing
  fun onMediaButtonHandled() {
    mainHandler.removeCallbacks(missingKeyUpRelease)
    if (!isMediaButtonPlaceholderForeground || isRestoringPlayback) return
    if (currentPlaybackSession == null) {
      releaseMediaButtonPlaceholderForeground("nothing to play")
    } else {
      // A session already existed: put the real player notification back over the placeholder
      isMediaButtonPlaceholderForeground = false
      playerNotificationManager.invalidate()
    }
  }

  // Called for the DOWN of a key that acts at UP: keep the placeholder for the UP, but not forever
  fun onMediaButtonPending() {
    if (!isMediaButtonPlaceholderForeground) return
    mainHandler.removeCallbacks(missingKeyUpRelease)
    mainHandler.postDelayed(missingKeyUpRelease, MediaButtonLifecycle.KEY_UP_GRACE_MS)
  }

  private fun releaseMediaButtonPlaceholderForeground(reason: String) {
    if (!isMediaButtonPlaceholderForeground) return
    mainHandler.removeCallbacks(missingKeyUpRelease)
    isMediaButtonPlaceholderForeground = false
    PlayerNotificationListener.isForegroundService = false
    stopForeground(Service.STOP_FOREGROUND_REMOVE)
    // The placeholder took the waiting queue's notification id
    awaitingDisplay?.takeIf { currentPlaybackSession == null }?.let { showAwaitingNotification(it) }
    // A newer start (another key event) may already be queued: it keeps the service, and re-enters foreground
    val stopped = serviceStopper.stop()
    if (stopped) isStarted = false
    DLog.i(RESTORE_TAG, "Releasing placeholder foreground ($reason) | stopped=$stopped startId=${serviceStopper.lastStartId}")
  }

  @Deprecated("Deprecated in Java")
  override fun onStart(intent: Intent?, startId: Int) {
    DLog.d(tag, "onStart $startId")
  }

  @RequiresApi(Build.VERSION_CODES.O)
  private fun createNotificationChannel(channelId: String, channelName: String): String {
    val chan = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_LOW)
    chan.lightColor = Color.DKGRAY
    chan.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
    val service = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    service.createNotificationChannel(chan)
    return channelId
  }

  // detach player
  override fun onDestroy() {
    try {
      val connectivityManager =
              getSystemService(ConnectivityManager::class.java) as ConnectivityManager
      connectivityManager.unregisterNetworkCallback(networkCallback)
    } catch (error: Exception) {
      DLog.e(tag, "Error unregistering network listening callback $error")
    }

    // Unregister the defense-in-depth AUDIO_BECOMING_NOISY receiver
    audioNoisyReceiver?.let {
      try { unregisterReceiver(it) } catch (_: Exception) {}
      audioNoisyReceiver = null
    }

    if (live === this) live = null
    DLog.d(tag, "onDestroy")
    DLog.marker("Playback service destroyed")
    DLog.i(RESTORE_TAG, "Player service destroyed | hadSession=${currentPlaybackSession != null} | resumable=${PlaybackRestoreStore.isResumable(this)} | queue=${playlistQueue.size}")
    isServiceDestroyed = true
    keepAwakeForWait()
    mainHandler.removeCallbacks(missingKeyUpRelease)
    isStarted = false
    isClosed = true
    isMediaButtonPlaceholderForeground = false
    PlayerNotificationListener.isForegroundService = false
    waitHoldsForeground = false
    DeviceManager.widgetUpdater?.onPlayerChanged(this)
    if (awaitingNotificationShown) NotificationManagerCompat.from(this).cancel(notificationId)

    playerNotificationManager.setPlayer(null)
    mPlayer.release()
    castPlayer?.release()
    mediaSession.release()
    mediaProgressSyncer.reset()
    metadataScope.cancel()
    startScope.cancel()
    autoIOScope.cancel()
    // The player is released without closePlayback
    LocalItemLocks.clearPlaybackPin()

    super.onDestroy()
  }

  // removing service when user swipe out our app
  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)

    val playerWantsToPlay = try { currentPlayer.playWhenReady } catch (e: Exception) { false }
    // isPlaying is false while buffering (e.g. a stream just after Play), which is still intent to play
    val isBuffering = try { currentPlayer.playbackState == Player.STATE_BUFFERING } catch (e: Exception) { false }
    val isActuallyPlaying = try { currentPlayer.isPlaying } catch (e: Exception) { false }
    val isPlaying = isActuallyPlaying || (playerWantsToPlay && isBuffering)
    // Only keep the service alive if the player is actively playing or if it
    // intends to continue (playWhenReady == true with a playlist queue, i.e.
    // between episodes).  When paused by Bluetooth disconnect or user action,
    // playWhenReady is false and the service should be allowed to stop.
    if (isPlaying || (playlistQueue.isNotEmpty() && playerWantsToPlay)) {
      DLog.d(tag, "onTaskRemoved: keeping service alive (playlistQueue=${playlistQueue.size}, isPlaying=$isPlaying, playWhenReady=$playerWantsToPlay)")
      DLog.marker("UI task removed (playing - service kept)")
      DLog.i(RESTORE_TAG, "Task removed while playing - existing player/session kept alive")
      return
    }

    // Not playing: let the service stop. The session stays resumable (lastPlaybackSession +
    // PlaybackRestoreStore), so a later widget/headset Play rebuilds it via restoreLastPlaybackSession().
    DLog.d(tag, "onTaskRemoved: stopping service (playlistQueue=${playlistQueue.size}, isPlaying=$isPlaying, playWhenReady=$playerWantsToPlay)")
    DLog.marker("UI task removed (not playing - service stopping)")
    DLog.i(RESTORE_TAG, "Task removed while not playing - stopping service, session left resumable=${PlaybackRestoreStore.isResumable(this)}")
    stopSelf()
  }

  override fun onCreate() {
    super.onCreate()
    ctx = this
    live = this

    // Initialize Paper (also starts persistent diagnostics in a fresh process)
    DbManager.initialize(ctx)
    SyncRuntime.ensureInit(ctx)
    DLog.d(tag, "onCreate")
    DLog.marker("Playback service created")
    DLog.i(RESTORE_TAG, "Player service created (new instance - any previous player/session is gone)")

    // Initialize widget
    DeviceManager.initializeWidgetUpdater(ctx)

    // To listen for network change from metered to unmetered
    val networkRequest =
            NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .build()
    val connectivityManager =
            getSystemService(ConnectivityManager::class.java) as ConnectivityManager
    connectivityManager.registerNetworkCallback(networkRequest, networkCallback)

    DbManager.initialize(ctx)

    // Initialize API
    apiHandler = ApiHandler(ctx)

    // Initialize sleep timer
    sleepTimerManager = SleepTimerManager(this)

    // Initialize Media Progress Syncer
    mediaProgressSyncer = MediaProgressSyncer(this) { apiHandler }

    // Initialize shake sensor
    DLog.d(tag, "onCreate Register sensor listener ${mAccelerometer?.isWakeUpSensor}")
    initSensor()

    // Initialize media manager
    mediaManager = MediaManager(apiHandler, ctx)

    channelId =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
              createNotificationChannel(channelId, channelName)
            } else ""

    val sessionActivityPendingIntent =
            packageManager?.getLaunchIntentForPackage(packageName)?.let { sessionIntent ->
              PendingIntent.getActivity(this, 0, sessionIntent, PendingIntent.FLAG_IMMUTABLE)
            }

    mediaSession =
            MediaSessionCompat(this, tag).apply {
              setSessionActivity(sessionActivityPendingIntent)
              isActive = true
            }

    val mediaController = MediaControllerCompat(ctx, mediaSession.sessionToken)

    // This is for Media Browser
    sessionToken = mediaSession.sessionToken

    val builder = PlayerNotificationManager.Builder(ctx, notificationId, channelId)

    builder.setMediaDescriptionAdapter(AbMediaDescriptionAdapter(mediaController, this))
    builder.setNotificationListener(PlayerNotificationListener(this))

    playerNotificationManager = builder.build()
    playerNotificationManager.setMediaSessionToken(mediaSession.sessionToken)
    playerNotificationManager.setUsePlayPauseActions(true)
    playerNotificationManager.setUseNextAction(false)
    playerNotificationManager.setUsePreviousAction(false)
    playerNotificationManager.setUseChronometer(false)
    playerNotificationManager.setUseStopAction(false)
    playerNotificationManager.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    playerNotificationManager.setPriority(NotificationCompat.PRIORITY_MAX)
    playerNotificationManager.setUseFastForwardActionInCompactView(true)
    playerNotificationManager.setUseRewindActionInCompactView(true)
    playerNotificationManager.setSmallIcon(R.drawable.icon_monochrome)

    // Unknown action
    playerNotificationManager.setBadgeIconType(NotificationCompat.BADGE_ICON_LARGE)

    transportControls = mediaController.transportControls

    mediaSessionConnector = MediaSessionConnector(mediaSession)
    mediaManager.onPlaybackError = { msg ->
      mainHandler.post {
        mainHandler.removeCallbacks(clearPlaybackError)
        mediaSessionConnector.setCustomErrorMessage(msg)
        republishAwaitingSession()
        // The error state would freeze the controls of a session that plays on (an Auto choice it refused)
        if (currentPlaybackSession != null) mainHandler.postDelayed(clearPlaybackError, PLAYBACK_ERROR_SHOWN_MS)
      }
    }
    // Without this, the connector's default metadata provider rebuilds metadata from the
    // player's own state on media item transitions/timeline changes, dropping the cover art
    // bitmap that PlaybackSession.resolveCoverBitmapAsync resolves separately.
    mediaSessionConnector.setMediaMetadataProvider { _ ->
      nowPlayingMetadata(ctx, currentPlaybackSession, awaitingDisplay, getString(R.string.waiting_for_server))
    }
    val queueNavigator: TimelineQueueNavigator =
            object : TimelineQueueNavigator(mediaSession) {
              override fun getSupportedQueueNavigatorActions(player: Player): Long {
                return PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
              }

              override fun getMediaDescription(
                      player: Player,
                      windowIndex: Int
              ): MediaDescriptionCompat {
                if (currentPlaybackSession == null) {
                  DLog.e(tag, "Playback session is not set - returning blank MediaDescriptionCompat")
                  return MediaDescriptionCompat.Builder().build()
                }

                var bitmap: Bitmap? = null
                // Local covers get bitmap
                // Note: In Android Auto for local cover images, setting the icon uri to a local path does not work (cover is blank)
                // so we create and set the bitmap here instead of AbMediaDescriptionAdapter
                val sessionCover = currentPlaybackSession!!.getCoverUri(ctx)
                // On the main thread: the bitmap the session already resolved, else a downscaled decode
                if (CoverArt.isLocal(sessionCover)) {
                  bitmap = currentPlaybackSession!!.resolvedCoverBitmapOrNull()
                          ?: CoverArt.decodeLocal(ctx, sessionCover, "media session", CoverArt.DESCRIPTION_COVER_PX)
                }
                // The default artwork when a local cover can't be decoded
                val coverUri = currentPlaybackSession!!.getDisplayCoverUri(ctx)

                // Fix for local images crashing on Android 11 for specific devices
                // https://stackoverflow.com/questions/64186578/android-11-mediastyle-notification-crash/64232958#64232958
                try {
                  ctx.grantUriPermission(
                          "com.android.systemui",
                          coverUri,
                          Intent.FLAG_GRANT_READ_URI_PERMISSION
                  )
                } catch (error: Exception) {
                  DLog.e(tag, "Grant uri permission error $error")
                }

                val extra = Bundle()
                extra.putString(
                        MediaMetadataCompat.METADATA_KEY_ARTIST,
                        currentPlaybackSession!!.displayAuthor
                )

                val mediaDescriptionBuilder =
                        MediaDescriptionCompat.Builder()
                                .setExtras(extra)
                                .setTitle(currentPlaybackSession!!.displayTitle)

                bitmap?.let { mediaDescriptionBuilder.setIconBitmap(it) }
                  ?: mediaDescriptionBuilder.setIconUri(coverUri)

                return mediaDescriptionBuilder.build()
              }
            }

    setMediaSessionConnectorPlaybackActions()
    mediaSessionConnector.setQueueNavigator(queueNavigator)
    mediaSessionConnector.setPlaybackPreparer(MediaSessionPlaybackPreparer(this))

    mediaSession.setCallback(MediaSessionCallback(this))

    initializeMPlayer()
    currentPlayer = mPlayer

    watchServerForAwaiting()
    // Download callbacks come from a worker thread; the collector runs on main
    startScope.launch { SyncRuntime.localCopyReady.collect { onLocalCopyReady(it) } }
    startScope.launch {
      var previous: String? = null
      ServerReachability.serverConfigId.collect { id ->
        onActiveServerChanged(previous, id)
        previous = id
      }
    }
  }

  private fun initializeMPlayer() {
    val customLoadControl: LoadControl =
            DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                            1000 * 20, // 20s min buffer
                            1000 * 45, // 45s max buffer
                            1000 * 5, // 5s playback start
                            1000 * 20 // 20s playback rebuffer
                    )
                    .build()

    mPlayer =
            ExoPlayer.Builder(this)
                    .setLoadControl(customLoadControl)
                    .setSeekBackIncrementMs(deviceSettings.jumpBackwardsTimeMs)
                    .setSeekForwardIncrementMs(deviceSettings.jumpForwardTimeMs)
                    .build()
    mPlayer.setWakeMode(C.WAKE_MODE_NETWORK)
    mPlayer.setHandleAudioBecomingNoisy(true)
    mPlayer.addListener(PlayerListener(this))
    val audioAttributes: AudioAttributes =
            AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build()
    mPlayer.setAudioAttributes(audioAttributes, true)

    // Defense-in-depth: register an explicit receiver for audio route changes
    // (Bluetooth disconnect, headphone unplug).  ExoPlayer's built-in handler
    // should pause the player, but on some devices the foreground service
    // lifecycle can interfere.  This receiver ensures the pause is authoritative.
    audioNoisyReceiver?.let {
      try { unregisterReceiver(it) } catch (_: Exception) {}
    }
    audioNoisyReceiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
          DLog.d(tag, "ACTION_AUDIO_BECOMING_NOISY received — ensuring player is paused")
          // The next item may still be loading: it must not start on the speaker
          pauseAdvance()
          onPauseRequested()
          try {
            if (mPlayer.playWhenReady) {
              mPlayer.playWhenReady = false
              DLog.d(tag, "Forced playWhenReady=false on AUDIO_BECOMING_NOISY")
            }
          } catch (e: Exception) {
            DLog.e(tag, "Error handling AUDIO_BECOMING_NOISY: $e")
          }
        }
      }
    }
    val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
    registerReceiver(audioNoisyReceiver, noisyFilter)

    // attach player to playerNotificationManager
    playerNotificationManager.setPlayer(notificationControls(mPlayer))

    mediaSessionConnector.setPlayer(mPlayer)
  }

  /*
    User callable methods
  */
  fun preparePlayer(
          playbackSession: PlaybackSession,
          playWhenReady: Boolean,
          playbackRate: Float?
  ) {
    if (!isStarted && !startAsForegroundService()) return onBackgroundStartRefused(playbackSession, playWhenReady)
    // The player's notification takes the id of a waiting queue's one, and the foreground it held: ending the wait
    // below must not drop it
    val heldForWait = waitHoldsForeground
    val refusedNotice = startRefusedNoticeShown
    waitHoldsForeground = false
    startRefusedNoticeShown = false
    // A resume hands out its action (and ends the wait) before it prepares; anything else replaces what waited. The
    // awaited item's display goes once this session is out, so the app's player never closes in between
    if (awaiting.isAwaiting) {
      DLog.i(tag, "Stopped waiting for the server (${CancelReason.OTHER_ITEM_STARTED})")
      awaiting.cancel(CancelReason.OTHER_ITEM_STARTED)
    }
    mediaSessionConnector.setCustomErrorMessage(null)
    if (!isPreparingQueuedItem) {
      leftSessionId = null
      soundsBeforeOwnPause = null
      cancelQueueAdvance()
      isQueueAdvance = false
    }
    // Native playback entry points (for example Android Auto) can bypass the JS queue setup.
    val queuedItem = playlistQueue.getOrNull(playlistQueueIndex)
    if (queuedItem != null && !queuedItem.matches(playbackSession)) {
      playlistQueue = emptyList()
      playlistQueueIndex = -1
    }

    // Before the finished-item reset below: this is the position the server gave the session
    mediaProgressSyncer.noteServerSessionStart(playbackSession)

    // TODO: When an item isFinished the currentTime should be reset to 0
    //        will reset the time if currentTime is within 5s of duration (for android auto)
    DLog.d(
            tag,
            "Prepare Player Session Current Time=${playbackSession.currentTime}, Duration=${playbackSession.duration}"
    )
    if (playbackSession.duration - playbackSession.currentTime < 5) {
      DLog.d(tag, "Prepare Player Session is finished, so restart it")
      playbackSession.currentTime = 0.0
    }

    isClosed = false

    val mediaItems = playbackSession.getMediaItems(ctx)
    val playbackRateToUse = playbackRate ?: initialPlaybackRate ?: 1f
    initialPlaybackRate = playbackRate

    // Set actions on Android Auto like jump forward/backward
    setMediaSessionConnectorCustomActions(playbackSession)

    playbackSession.mediaPlayer = getMediaPlayer()

    if (playbackSession.mediaPlayer == PLAYER_CAST && playbackSession.isLocal) {
      DLog.w(tag, "Cannot cast local media item - switching player")
      currentPlaybackSession = null
      // The nested preparePlayer may replay an older session; the pin belongs to this local item
      keepPlaybackPin = true
      try {
        switchToPlayer(false)
      } finally {
        keepPlaybackPin = false
      }
      playbackSession.mediaPlayer = getMediaPlayer()
    }

    if (playbackSession.mediaPlayer == PLAYER_CAST) {
      // If cast-player is the first player to be used
      mediaSessionConnector.setPlayer(castPlayer)
      playerNotificationManager.setPlayer(castPlayer?.let(::notificationControls))
    }

    currentPlaybackSession = playbackSession
    DeviceManager.setLastPlaybackSession(
            playbackSession
    ) // Save playback session to use when app is closed

    metadataArtJob?.cancel()
    metadataArtJob =
            playbackSession.resolveCoverBitmapAsync(ctx, metadataScope) {
              mediaSessionConnector.invalidateMediaSessionMetadata()
              republishAwaitingSession()
            }
    mediaSessionConnector.invalidateMediaSessionMetadata()

    AbsLogger.info("PlayerNotificationService", "preparePlayer: Started playback session for item ${currentPlaybackSession?.mediaItemId}. MediaPlayer ${currentPlaybackSession?.mediaPlayer}")
    // Notify client
    clientEventEmitter?.onPlaybackSession(playbackSession)
    resumingTicket = null
    awaitingPresentation.end()

    // Update widget
    DeviceManager.widgetUpdater?.onPlayerChanged(this)

    if (mediaItems.isEmpty()) {
      DLog.e(tag, "Invalid playback session no media items to play")
      currentPlaybackSession = null
      if (!keepPlaybackPin) LocalItemLocks.clearPlaybackPin()
      // Nothing took the wait's notification over
      waitHoldsForeground = heldForWait
      startRefusedNoticeShown = refusedNotice
      dropWaitNotice()
      return
    }
    if (playbackSession.localLibraryItem == null && !keepPlaybackPin) {
      pinOwner = null
      if (LocalItemLocks.clearPlaybackPin()) StorageMoveService.requestReconcile(this)
    }

    PlaybackRestoreStore.setResumable(this, true)
    // PlayerNotificationManager posts its notification under the same id, replacing any placeholder
    isMediaButtonPlaceholderForeground = false

    if (mPlayer == currentPlayer) {
      val mediaSource: MediaSource

      if (playbackSession.isLocal) {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Playing local item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultDataSource.Factory(ctx)

        val extractorsFactory = DefaultExtractorsFactory()
        extractorsFactory.setConstantBitrateSeekingEnabled(true)

        if (DeviceManager.deviceData.deviceSettings?.enableMp3IndexSeeking == true) {
          // @see
          // https://exoplayer.dev/troubleshooting.html#why-is-seeking-inaccurate-in-some-mp3-files
          extractorsFactory.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        }

        mediaSource =
                ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
                        .createMediaSource(mediaItems[0])
      } else if (!playbackSession.isHLS) {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Direct playing item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultHttpDataSource.Factory()

        val extractorsFactory = DefaultExtractorsFactory()
        extractorsFactory.setConstantBitrateSeekingEnabled(true)

        if (DeviceManager.deviceData.deviceSettings?.enableMp3IndexSeeking == true) {
          // @see
          // https://exoplayer.dev/troubleshooting.html#why-is-seeking-inaccurate-in-some-mp3-files
          extractorsFactory.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        }

        dataSourceFactory.setUserAgent(channelId)
        mediaSource =
                ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
                        .createMediaSource(mediaItems[0])
      } else {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Playing HLS stream of item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultHttpDataSource.Factory()
        dataSourceFactory.setUserAgent(channelId)
        dataSourceFactory.setDefaultRequestProperties(
                hashMapOf("Authorization" to "Bearer ${DeviceManager.token}")
        )
        mediaSource = HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItems[0])
      }
      mPlayer.setMediaSource(mediaSource)

      // Add remaining media items if multi-track
      if (mediaItems.size > 1) {
        currentPlayer.addMediaItems(mediaItems.subList(1, mediaItems.size))
        DLog.d(tag, "currentPlayer total media items ${currentPlayer.mediaItemCount}")

        val currentTrackIndex = playbackSession.getCurrentTrackIndex()
        val currentTrackTime = playbackSession.getCurrentTrackTimeMs()
        DLog.d(
                tag,
                "currentPlayer current track index $currentTrackIndex & current track time $currentTrackTime"
        )
        currentPlayer.seekTo(currentTrackIndex, currentTrackTime)
      } else {
        currentPlayer.seekTo(playbackSession.currentTimeMs)
      }

      DLog.d(
              tag,
              "Prepare complete for session ${currentPlaybackSession?.displayTitle} | ${currentPlayer.mediaItemCount}"
      )
      currentPlayer.playWhenReady = playWhenReady
      currentPlayer.setPlaybackSpeed(playbackRateToUse)

      currentPlayer.prepare()
    } else if (castPlayer != null) {
      val currentTrackIndex = playbackSession.getCurrentTrackIndex()
      val currentTrackTime = playbackSession.getCurrentTrackTimeMs()
      val mediaType = playbackSession.mediaType
      DLog.d(tag, "Loading cast player $currentTrackIndex $currentTrackTime $mediaType")

      castPlayer?.load(
              mediaItems,
              currentTrackIndex,
              currentTrackTime,
              playWhenReady,
              playbackRateToUse,
              mediaType
      )
    }
  }

  private fun setMediaSessionConnectorCustomActions(playbackSession: PlaybackSession) {
    val customActionProviders =
            mutableListOf(
                    JumpBackwardCustomActionProvider(),
                    JumpForwardCustomActionProvider(),
                    ChangePlaybackSpeedCustomActionProvider() // Will be pushed to far left
            )
    if (playbackSession.mediaPlayer != PLAYER_CAST) {
      customActionProviders.addAll(
              listOf(
                      SkipBackwardCustomActionProvider(),
                      SkipForwardCustomActionProvider(),
              )
      )
    }
    mediaSessionConnector.setCustomActionProviders(*customActionProviders.toTypedArray())
    republishAwaitingSession()
  }

  fun setMediaSessionConnectorPlaybackActions() {
    var playbackActions =
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_FAST_FORWARD or
                    PlaybackStateCompat.ACTION_REWIND or
                    PlaybackStateCompat.ACTION_STOP

    if (deviceSettings.allowSeekingOnMediaControls) {
      playbackActions = playbackActions or PlaybackStateCompat.ACTION_SEEK_TO
    }
    mediaSessionConnector.setEnabledPlaybackActions(playbackActions)
    republishAwaitingSession()
  }

  fun handlePlayerPlaybackError(error: PlaybackException) {
    val errorMessage = error.message ?: "Unknown Error"
    val playbackSession = currentPlaybackSession ?: return
    // Before the transcode fallback (and for HLS too): a transcode would hit the same unreachable server
    if (!playbackSession.isLocal && isServerLoss(error.errorCode, httpStatusOf(error))) {
      lastStreamError = errorMessage
      enterStreamLoss(playbackSession, getCurrentTimeSeconds(), currentPlayer.playWhenReady)
      return
    }
    if (playbackSession.isDirectPlay) {
      // On error and was attempting to direct play - fallback to transcode
      val playItemRequestPayload = getPlayItemRequestPayload(true)
      DLog.d(tag, "Fallback to transcode $playItemRequestPayload.mediaPlayer")
      val position = getCurrentTimeSeconds()
      val wasPlaying = currentPlayer.playWhenReady

      val libraryItemId = playbackSession.libraryItemId ?: "" // Must be true since direct play
      val episodeId = playbackSession.episodeId
      mediaProgressSyncer.stop(false) {
        apiHandler.playLibraryItem(libraryItemId, episodeId, playItemRequestPayload) {
          if (it == null) { // Play request failed
            // Posted: the request's reachability report lands first
            mainHandler.post {
              if (ServerReachability.state.value != ServerState.ONLINE && currentPlaybackSession === playbackSession) {
                lastStreamError = errorMessage
                enterStreamLoss(playbackSession, position, wasPlaying)
              } else {
                clientEventEmitter?.onPlaybackFailed(errorMessage)
                closePlayback(true)
              }
            }
          } else {
            mainHandler.post { preparePlayer(it, true, null) }
          }
        }
      }
    } else {
      clientEventEmitter?.onPlaybackFailed(errorMessage)
      closePlayback(true)
    }
  }

  /** The stream lost its server: pause and wait for it instead of closing; the session, queue and notification stay. */
  private fun enterStreamLoss(session: PlaybackSession, position: Double, wasPlaying: Boolean) {
    val libraryItemId = session.libraryItemId
    val serverConfigId = session.serverConnectionConfigId ?: ActiveServer.current()?.id
    if (libraryItemId == null || serverConfigId == null) {
      clientEventEmitter?.onPlaybackFailed(lastStreamError)
      closePlayback(true)
      return
    }
    DLog.w(tag, "Stream of $libraryItemId lost its server at ${position}s (playWhenReady=$wasPlaying) - waiting for the server")
    // This pause is not the user's: its event, delivered after the wait is set, must not cancel the intent to play
    pauseOrigin.beforeSelfPause(currentPlayer.playWhenReady)
    currentPlayer.pause()
    mainHandler.post { pauseOrigin.settle() }
    // Saves the position to media_progress, and unsent listening time to its offline segment
    if (mediaProgressSyncer.listeningTimerRunning) mediaProgressSyncer.pause {}
    PlayerListener.lazyIsPlaying = false
    clientEventEmitter?.onPlayingUpdate(false)
    // Also for a 5xx the reachability machine does not count as a loss: it goes offline and probes
    ActiveServer.current()?.address?.let { ServerReachability.reportUnreachable(it) }
    val action = awaiting.onStreamLost(libraryItemId, session.episodeId, position, wasPlaying, serverConfigId, expectedTracksOf(session))
    if (action != null) return perform(action)
    awaitingPresentation.begin(null, null)
    DeviceManager.widgetUpdater?.onPlayerChanged(this)
  }

  /**
   * The queue waits on [item]; false when it could not. [display]: read before (a start from the app); with
   * [readDisplay] it is read now and shown once it arrives.
   */
  private fun blockQueue(item: PlaylistQueueItem, playWhenReady: Boolean, display: AwaitingDisplay? = null, readDisplay: Boolean = true): Boolean {
    // A stream always comes from the active server
    val serverConfigId = ActiveServer.current()?.id
    if (serverConfigId == null) {
      DLog.e(tag, "advancePlaylistQueue: no server to stream ${item.libraryItemId} from, giving up")
      return false
    }
    DLog.i(tag, "advancePlaylistQueue: ${item.libraryItemId} is not downloaded and the server is away - waiting on it")
    val action = awaiting.onQueueBlocked(item, serverConfigId, playWhenReady)
    if (action != null) {
      perform(action)
      return false
    }
    resumingTicket = null
    awaitingPresentation.begin(item, display)
    holdForegroundForWait()
    if (readDisplay) startScope.launch { publishAwaitingDisplay(item, readAwaitingDisplay(item, serverConfigId)) }
    // Checks the server at once instead of at the next backoff step (when there is a network)
    ServerReachability.retryNow()
    return true
  }

  /** A display read after the wait on [item] began: shown if the queue still waits on it. */
  internal fun publishAwaitingDisplay(item: PlaylistQueueItem, display: AwaitingDisplay?) {
    awaitingPresentation.onRead(item, display, awaiting.blockedItem)
  }

  /** What the replica knows of [item] for the player while the queue waits on it; null without a row. */
  private suspend fun readAwaitingDisplay(item: PlaylistQueueItem, serverConfigId: String): AwaitingDisplay? = try {
    readAwaitingDisplayRow(AWAITING_PROGRESS_BUDGET_MS, { progressRow(serverConfigId, item.libraryItemId, item.episodeId) }) { progress ->
      withContext(Dispatchers.IO) {
        val replica = ReplicaDatabase.get(ctx)
        val row = replica.items().get(serverConfigId, item.libraryItemId) ?: return@withContext null
        val episode = item.episodeId?.let { replica.episodes().byIds(serverConfigId, listOf(it)).firstOrNull() }
        // An incomplete copy streams too; its cover is the only one there is offline
        val copy = DeviceManager.dbManager.getLocalLibraryItemByLId(item.libraryItemId)?.takeIf { it.serverConnectionConfigId == serverConfigId }
        awaitingDisplayOf(CatalogJson.mapper.readTree(row.json), episode?.let { CatalogJson.mapper.readTree(it.json) }, progress,
                awaitingCoverOf(copy?.coverContentUrl, CoverCache.instance?.latestFile(item.libraryItemId)), serverConfigId, item.episodeId)
      }
    }
  } catch (e: Exception) {
    DLog.w(tag, "Could not read the replica for ${item.libraryItemId}: $e")
    null
  }

  // Resolving a cover on an SD card may copy it: off the main thread, after the item is already shown
  private fun loadCoverOf(display: AwaitingDisplay) {
    val coverUri = display.coverUri ?: return
    if (awaitingCovers?.first == display) return
    startScope.launch {
      loadAwaitingCover(display, {
        withContext(Dispatchers.IO) { CoverArt.localCoverUri(this@PlayerNotificationService, coverUri).let { AwaitingCover(it, CoverArt.decodeLocal(this@PlayerNotificationService, it, "awaiting item")) } }
      }, { awaitingDisplay }) { cover ->
        awaitingCovers = display to cover
        refreshNowPlaying(display)
        DeviceManager.widgetUpdater?.onPlayerChanged(this@PlayerNotificationService)
      }
    }
  }

  private fun onAwaitingPresentationChanged(shown: Boolean, display: AwaitingDisplay?) {
    clientEventEmitter?.onAwaitingServer(shown, display)
    refreshNowPlaying(display)
    DeviceManager.widgetUpdater?.onPlayerChanged(this)
    display?.let { loadCoverOf(it) }
  }

  /**
   * The media session and the notification. While an item is awaited the connector is detached: it would publish the
   * open session's state, whose seeks would move that session under the awaited item's title.
   */
  private fun refreshNowPlaying(display: AwaitingDisplay?) {
    // Not created yet (a bare instance in tests)
    if (::mediaSessionConnector.isInitialized) {
      if (display != null) {
        sessionDetachedForAwaiting = true
        republishAwaitingSession()
      } else {
        if (sessionDetachedForAwaiting) {
          mediaSessionConnector.setPlayer(currentPlayer)
          sessionDetachedForAwaiting = false
        }
        mediaSessionConnector.invalidateMediaSessionMetadata()
        mediaSessionConnector.invalidateMediaSessionPlaybackState()
      }
      if (currentPlaybackSession != null) {
        awaitingNotificationShown = false
        playerNotificationManager.invalidate()
        return
      }
    }
    if (currentPlaybackSession != null) return
    if (display != null || showsWaitNotice) {
      showAwaitingNotification(display)
    } else if (awaitingNotificationShown) {
      awaitingNotificationShown = false
      if (!isMediaButtonPlaceholderForeground) NotificationManagerCompat.from(this).cancel(notificationId)
    }
  }

  // Any connector call publishes the detached connector's empty state: the awaited item is published again after it
  private val clearPlaybackError = Runnable {
    mediaSessionConnector.setCustomErrorMessage(null)
    republishAwaitingSession()
  }

  private fun republishAwaitingSession() {
    if (!sessionDetachedForAwaiting) return
    val display = awaitingDisplay ?: return
    mediaSessionConnector.setPlayer(null)
    mediaSession.setMetadata(nowPlayingMetadata(this, currentPlaybackSession, display, getString(R.string.waiting_for_server), awaitingCover?.bitmap))
    mediaSession.setPlaybackState(awaitingPlaybackState(display))
  }

  // A wait the notification shows without its item's display: one that holds the foreground, or a refused start
  private val showsWaitNotice get() = awaiting.isAwaiting && (waitHoldsForeground || startRefusedNoticeShown)

  // With nothing prepared the player draws no notification: this one names the awaited item (or only the wait), paused
  private fun showAwaitingNotification(display: AwaitingDisplay?) {
    if (isMediaButtonPlaceholderForeground) return
    try {
      NotificationManagerCompat.from(this).notify(notificationId, awaitingNotification(display))
      awaitingNotificationShown = true
    } catch (e: SecurityException) {
      DLog.w(tag, "Cannot post the waiting notification: $e")
    }
  }

  // Its Play is a media button, which may start the service; Play/Pause because that key acts on its DOWN, the only
  // event such an intent carries
  private fun awaitingNotification(display: AwaitingDisplay?): Notification {
    val play = MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY_PAUSE)
    val text = getString(if (startRefusedNoticeShown) R.string.tap_play_to_continue else R.string.waiting_for_server)
    val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.icon_monochrome)
            .setContentTitle(display?.title ?: getString(R.string.app_name))
            .setContentText(text)
            .setLargeIcon(display?.let { awaitingCover?.bitmap })
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSilent(true)
            .addAction(androidx.mediarouter.R.drawable.ic_media_play_dark, getString(R.string.widget_play_pause), play)
    // Not created yet in a bare instance (tests)
    if (::mediaSession.isInitialized) {
      builder.setContentIntent(mediaSession.controller.sessionActivity)
              .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setMediaSession(mediaSession.sessionToken).setShowActionsInCompactView(0))
    }
    return builder.build()
  }

  // The resume start [ticket] ended without preparing its item (replaced, failed, the queue moved on): nothing shows it
  private fun dropResumingDisplay(ticket: StartGate.Ticket) {
    if (ticket !== resumingTicket) return
    resumingTicket = null
    if (awaitingPresentation.isResuming) awaitingPresentation.end()
    // Nor does anything keep the wait's foreground for it, unless a newer start is on its way and takes it over
    if (startGate.admit(ticket) != null) dropWaitNotice()
  }

  internal fun onActiveServerChanged(previous: String?, id: String?) {
    if (previous != null && previous != id) {
      startGate.invalidate()
      // The resume of the old server's item went with its start
      if (awaitingPresentation.isResuming) {
        resumingTicket = null
        awaitingPresentation.end()
      }
      dropWaitNotice()
    }
    val waitingFor = awaiting.serverConfigId
    if (waitingFor != null && waitingFor != id) onServerSwitchedWhileAwaiting()
  }

  /**
   * A queue that waits with the service in the background could not start its item there once the server is back:
   * Android 12+ lets only an app in the foreground start a foreground service. So the wait keeps the service in the
   * foreground from the start the user made (the app's Play, or a media button that already made it foreground).
   */
  internal fun holdForegroundForWait() {
    // With a session the player's notification keeps the foreground (a placeholder gives it back)
    if (currentPlaybackSession != null) return
    if (PlayerNotificationListener.isForegroundService && !isMediaButtonPlaceholderForeground) return
    if (!PlayerNotificationListener.isForegroundService && !isStarted && !startAsForegroundService()) return
    try {
      val notification = awaitingNotification(awaitingDisplay)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
      } else {
        startForeground(notificationId, notification)
      }
      PlayerNotificationListener.isForegroundService = true
      isMediaButtonPlaceholderForeground = false
      waitHoldsForeground = true
      awaitingNotificationShown = true
    } catch (e: IllegalStateException) {
      DLog.w(tag, "Cannot keep the player service foreground while the queue waits: $e")
    }
  }

  /** False when Android refuses: on 12+ from the background (ForegroundServiceStartNotAllowedException is an IllegalStateException). */
  private fun startAsForegroundService(): Boolean = try {
    startSelfInForeground()
    true
  } catch (e: IllegalStateException) {
    DLog.w(tag, "Cannot start the player service in the foreground: $e")
    false
  }

  /**
   * Android refused [session] the service from the background, so nothing is prepared: the queue waits on its item
   * again, and the notification's Play (a notification action may start the service) or the app's starts it again.
   */
  private fun onBackgroundStartRefused(session: PlaybackSession, playWhenReady: Boolean) {
    DLog.w(tag, "preparePlayer: ${session.mediaItemId} cannot start from the background - waiting for a Play")
    // A start opens its server session and pins its copy; the Play that continues it makes its own
    if (!session.isLocal && ::apiHandler.isInitialized) {
      apiHandler.closePlaybackSession(session.id, DeviceManager.getServerConnectionConfig(session.serverConnectionConfigId)) {}
    }
    if (!keepPlaybackPin) LocalItemLocks.clearPlaybackPin()
    val item = playlistQueue.getOrNull(playlistQueueIndex)?.takeIf { it.matches(session) }
    val serverConfigId = session.serverConnectionConfigId ?: ActiveServer.current()?.id
    if (item == null || serverConfigId == null) {
      clientEventEmitter?.onPlaybackFailed("Playback cannot start in the background")
      dropWaitNotice()
      return
    }
    awaiting.onStartRefused(item, serverConfigId, playWhenReady)
    refusedLocalStart = session.isLocal
    startRefusedNoticeShown = true
    resumingTicket = null
    awaitingPresentation.begin(item, null)
    // The same item stays on display, so begin may not redraw: the notification's text changed
    refreshNowPlaying(awaitingDisplay)
    DeviceManager.widgetUpdater?.onPlayerChanged(this)
  }

  /** A wait ended with nothing prepared (no-op otherwise): its notification goes, and the foreground it held. */
  private fun dropWaitNotice() {
    if (currentPlaybackSession != null || awaiting.isAwaiting) return
    // The notification itself goes with the awaited item's display (refreshNowPlaying)
    startRefusedNoticeShown = false
    if (!waitHoldsForeground) return
    waitHoldsForeground = false
    PlayerNotificationListener.isForegroundService = false
    stopForeground(Service.STOP_FOREGROUND_REMOVE)
    awaitingNotificationShown = false
    // An awaited item still shown (its start is on its way) keeps a plain notification
    awaitingDisplay?.let { showAwaitingNotification(it) }
    if (serviceStopper.stop()) isStarted = false
  }

  private fun onServerSwitchedWhileAwaiting() {
    if (awaiting.isStreamLost) {
      // The player holds a dead stream of the other server: nothing will resume it
      DLog.i(tag, "Active server changed while a lost stream waited - closing it")
      stopAwaiting(CancelReason.SERVER_SWITCHED)
      clientEventEmitter?.onPlaybackFailed(lastStreamError.ifEmpty { "Server changed" })
      closePlayback(true)
    } else {
      stopAwaiting(CancelReason.SERVER_SWITCHED)
    }
  }

  // onlineEntries, not state: state is conflated and can miss a quick OFFLINE -> ONLINE; the live session can come after it
  internal fun watchServerForAwaiting() {
    startScope.launch { merge(ServerReachability.onlineEntries, DeviceManager.liveSessionChanges).collect { resumeAwaitingIfReady() } }
  }

  private fun readyServer(): String? = readyServerConfigId(ServerReachability.serverConfigId.value, DeviceManager.serverConnectionConfig?.id)

  private val isServerReady get() = ServerReachability.state.value == ServerState.ONLINE && readyServer() != null

  private fun resumeAwaitingIfReady() {
    // After a refused start a resume from here is refused again: it waits for the user's Play
    if (startRefusedNoticeShown) return
    useSavedServerForWait()
    perform(awaiting.onServerState(ServerReachability.state.value, readyServer(), streamPermission()))
  }

  // The play request needs a live session: without one (a cold start offline) the wait signs in with the saved server,
  // as a restore does, rather than waiting for the app's own sign-in, which needs a running WebView
  private fun useSavedServerForWait() {
    val id = savedServerForWait(awaiting.serverConfigId, DeviceManager.serverConnectionConfig?.id,
            DeviceManager.deviceData.lastServerConnectionConfigId, ServerReachability.serverConfigId.value, ServerReachability.state.value) ?: return
    val config = DeviceManager.getServerConnectionConfig(id) ?: return
    DLog.i(tag, "Server is back before the app signed in - the wait uses the saved connection of $id")
    DeviceManager.serverConnectionConfig = config
    ActiveServer.remember(id)
  }

  // A wait that will play by itself keeps the CPU up and the server probed often, until it goes stale: with the screen off
  // a sleeping CPU stretches the probe backoff to minutes, and no network change may come to wake it (a VPN keeps the
  // default network up). A refused start waits for the user's Play and needs neither
  private fun keepAwakeForWait() {
    // Before onCreate (a service built by a test) there is nothing to keep awake
    if (!::ctx.isInitialized) return
    mainHandler.removeCallbacks(waitWentStale)
    val untilStale = awaiting.msUntilStale()
    val wants = awaiting.wantsToPlay && !startRefusedNoticeShown && untilStale > 0 && !isServiceDestroyed
    ServerReachability.setUrgent(wants)
    when {
      wants -> {
        holdWaitWakeLock(untilStale)
        mainHandler.postDelayed(waitWentStale, untilStale)
      }
      // The wait ended in a play request: the CPU stays up until the player takes over (it holds its own lock)
      awaiting.isResuming && !isServiceDestroyed -> holdWaitWakeLock(RESUME_WAKE_MS)
      else -> {
        waitWakeLock?.let { if (it.isHeld) it.release() }
        waitWakeLock = null
      }
    }
  }

  private val waitWentStale = Runnable { keepAwakeForWait() }

  private fun holdWaitWakeLock(timeoutMs: Long) {
    val lock = waitWakeLock ?: getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audiobookshelf:awaitingServer")?.apply { setReferenceCounted(false) }
            ?: return
    waitWakeLock = lock
    // Not reference counted: acquiring again only moves the timeout
    lock.acquire(timeoutMs)
  }

  private fun streamPermission(): StreamPermission {
    val metered = getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
    return StreamPermission(metered, deviceSettings.streamingUsingCellular)
  }

  /** The player's playWhenReady went false: a pause from outside unless the service made it itself. */
  fun onPlayWhenReadyOff() {
    if (pauseOrigin.isUserPause()) onPauseRequested()
  }

  /** Any pause: the app, a headset, the notification, audio becoming noisy, focus loss. */
  fun onPauseRequested() {
    if (awaiting.isAwaiting) awaiting.onUserPause()
    if (isAdvancing || isEndingCurrent) pauseAdvance()
    // A start that is still preparing then prepares paused
    startGate.pause()
  }

  private fun perform(action: AwaitingAction?) {
    when (action) {
      null -> return
      AwaitingAction.GiveUp -> {
        DLog.w(tag, "The server answers but resuming keeps failing - closing")
        awaitingPresentation.end()
        clientEventEmitter?.onPlaybackFailed(lastStreamError.ifEmpty { "Server play request failed" })
        closePlayback(true)
      }
      is AwaitingAction.ResumeStream -> {
        if (action.queueItem != null) awaitingPresentation.resuming() else awaitingPresentation.end()
        resume(action)
      }
      is AwaitingAction.SwitchToLocal -> {
        awaitingPresentation.end()
        switchToLocal(action)
      }
    }
  }

  private fun resumeAdvance(): Int {
    awaitedAdvance = null
    isAdvancing = true
    playRequestDuringAdvance = null
    return ++advanceAttempt
  }

  private fun resume(action: AwaitingAction.ResumeStream) {
    val queued = action.queueItem
    if (queued != null) {
      val current = playlistQueue.getOrNull(playlistQueueIndex)
      if (current != queued) {
        DLog.i(tag, "Server is back but the queue moved on from ${queued.libraryItemId} - not resuming it")
        awaitingPresentation.end()
        dropWaitNotice()
        return
      }
      DLog.i(tag, "Server is back - continuing the queue with ${current.libraryItemId}")
      val attempt = if (awaitedAdvance == current) resumeAdvance() else null
      resumingTicket = startQueueItem(current, action.playWhenReady, attempt, resumed = true)
      return
    }
    DLog.i(tag, "Server is back - resuming ${action.libraryItemId} at ${action.position}s (playWhenReady=${action.playWhenReady})")
    val rate = currentPlayer.playbackParameters.speed
    val ticket = startItem(StartRequest(action.libraryItemId, action.episodeId, serverConfigId = action.serverConfigId, startTime = action.position,
            playWhenReady = action.playWhenReady, playbackRate = rate, expectedTracks = action.expectedTracks)) { result ->
      if (result is StartResult.Failed) mainHandler.post { onResumeFailed(action, result) }
    }
    resumeTicket = ticket
  }

  private var resumeTicket: StartGate.Ticket? = null

  // Posted after the play request: its reachability report has landed
  private fun onResumeFailed(action: AwaitingAction.ResumeStream, failure: StartResult.Failed) {
    val ticket = resumeTicket ?: return
    // Null: something else started or closed meanwhile; false: paused during the request
    val intent = startGate.admit(ticket) ?: return
    val state = ServerReachability.state.value
    DLog.w(tag, "Resuming ${action.libraryItemId} failed (${failure.message}, HTTP ${failure.httpStatus}, server $state)")
    if (isServerGoneStatus(failure.httpStatus)) {
      // A proxy answered for a server that is down: the reachability check probes it
      ActiveServer.current()?.address?.let { ServerReachability.reportUnreachable(it) }
    } else if (state == ServerState.ONLINE) {
      lastStreamError = failure.message
    }
    val next = awaiting.onResumeFailed(action.copy(playWhenReady = intent), ServerReachability.state.value, failure.httpStatus)
    if (next != null) perform(next) else awaitingPresentation.begin(awaiting.blockedItem, null)
  }

  private fun onLocalCopyReady(ready: LocalCopyReady) {
    val session = currentPlaybackSession
    val stream = session?.takeIf { !it.isLocal }?.libraryItemId?.let { libraryItemId ->
      CurrentStream(libraryItemId, session.episodeId, session.serverConnectionConfigId, getCurrentTimeSeconds(), currentPlayer.playWhenReady,
              getMediaPlayer() == PLAYER_CAST)
    }
    perform(awaiting.onLocalCopyReady(ready, stream))
  }

  internal fun localSwitchRequest(action: AwaitingAction.SwitchToLocal) =
          StartRequest(action.libraryItemId, action.episodeId, serverConfigId = currentPlaybackSession?.serverConnectionConfigId,
                  startTime = action.position, playWhenReady = action.playWhenReady && !otherAppTookSound(),
                  playbackRate = currentPlayer.playbackParameters.speed, followPlayer = action.fromPlayer)

  /** Plays the finished download instead of the stream (or the item a wait was for), without closing the player. */
  private fun switchToLocal(action: AwaitingAction.SwitchToLocal) {
    DLog.i(tag, "Download of ${action.libraryItemId} finished - switching to the file at ${action.position}s")
    val session = currentPlaybackSession
    val replacedStream = session?.takeIf { !it.isLocal && it.libraryItemId == action.libraryItemId }
    val config = DeviceManager.getServerConnectionConfig(session?.serverConnectionConfigId)
    val request = localSwitchRequest(action)
    // The stream's listened time and position are taken now (the sync takes its snapshot before sending); the answer
    // and the close of the server session come in the background, the file does not wait for them
    mediaProgressSyncer.stop(true) {
      replacedStream?.let { stream -> apiHandler.closePlaybackSession(stream.id, config) { DLog.d(tag, "Closed streamed session ${stream.id}") } }
    }
    startItem(request) {
      if (it is StartResult.Failed) {
        DLog.e(tag, "Switch to the download of ${action.libraryItemId} failed: ${it.message}")
        mainHandler.post { dropWaitNotice() }
      }
    }
  }

  internal fun stopAwaiting(reason: CancelReason) {
    DLog.i(tag, "Stopped waiting for the server ($reason)")
    awaiting.cancel(reason)
    awaitingPresentation.end()
    dropWaitNotice()
  }

  /** The app replaced or cleared the queue: a queue that waited on an item no longer current stops waiting. */
  fun onQueueReplaced() {
    val current = playlistQueue.getOrNull(playlistQueueIndex)
    val blocked = awaiting.blockedItem
    if (blocked != null) {
      if (current != blocked) stopAwaiting(CancelReason.OTHER_ITEM_STARTED)
    } else if (awaitingPresentation.isResuming && awaitingPresentation.item != current) {
      resumingTicket = null
      awaitingPresentation.end()
      // The resume on its way started an entry of the old queue: it goes
      dropWaitNotice()
    }
  }

  fun onPlaybackReady() = awaiting.onPlaybackReady()

  fun handlePlaybackEnded() {
    DLog.d(tag, "handlePlaybackEnded")
    if (isAndroidAuto && currentPlaybackSession?.isPodcastEpisode == true) {
      DLog.d(tag, "Podcast playback ended on android auto")
      val libraryItem = currentPlaybackSession?.libraryItem ?: return

      // Need to sync with server to set as finished
      mediaProgressSyncer.finished {
        // Need to reload media progress
        mediaManager.loadServerUserMediaProgress {
          val podcast = libraryItem.media as Podcast
          val nextEpisode = podcast.getNextUnfinishedEpisode(libraryItem.id, mediaManager)
          DLog.d(tag, "handlePlaybackEnded nextEpisode=$nextEpisode")
          nextEpisode?.let { podcastEpisode ->
            val playbackRate = mediaManager.getSavedPlaybackRate()
            mainHandler.post { startWrapper(libraryItem, podcastEpisode, true, playbackRate) }
          }
        }
      }
    }
  }

  sealed interface StartResult {
    data class Started(val session: PlaybackSession) : StartResult
    data class Failed(val message: String, val httpStatus: Int? = null) : StartResult
    /** A newer start, Close or a server switch came first: nothing was prepared. */
    object Replaced : StartResult
    /**
     * The queue's item can only stream and the server is away: the queue waits on it ([queueItemToAwait]). [display]:
     * what the player shows meanwhile, null when the replica has no row for it.
     */
    data class AwaitingServer(val display: AwaitingDisplay?) : StartResult
  }

  fun sourceResolver() = PlaybackSourceResolver({ DeviceManager.dbManager.getLocalLibraryItems() }, { DeviceManager.dbManager.getLocalLibraryItem(it) },
          { !AppStorage.isAppStorage(it.folderId) || AppStorage.isAvailable(it.folderId, AndroidVolumeProbe(ctx)) }) { item, episode ->
    item.hasTracks(ctx, episode)
  }

  /**
   * What [request] would play from now; a cast session streams (it cannot play a file on the phone). The copies and
   * their files are read off the main thread; call from main.
   */
  suspend fun planFor(request: StartRequest): PlaybackSource {
    val effective = if (getMediaPlayer() == PLAYER_CAST) request.copy(forceStream = true) else request
    val active = ActiveServer.current()?.id
    return withContext(Dispatchers.IO) { planStart(effective, active, sourceResolver()) }
  }

  // Which start holds the playback pin: a replaced start gives back only its own pin, never a newer start's
  private val pinOwnerLock = Any()
  @Volatile private var pinOwner: Any? = null

  /** Re-reads [plan]'s copy under its item lock and pins it for [owner], so a storage move cannot commit under it. */
  private suspend fun pinLocal(plan: PlaybackSource.Local, owner: Any): PlaybackSource = withContext(Dispatchers.IO) {
    synchronized(pinOwnerLock) {
      pinLocalSource(plan, { DeviceManager.dbManager.getLocalLibraryItem(it) }) { item, episode ->
        LocalPlaybackAvailability.check(item, AndroidVolumeProbe(ctx)) { !item.isInvalid && item.hasTracks(ctx, episode) }
      }.also { if (it is PlaybackSource.Local) pinOwner = owner }
    }
  }

  private fun failureMessage(source: PlaybackSource): String = when (source) {
    is PlaybackSource.NotFound -> source.message
    is PlaybackSource.StorageUnavailable -> LibraryItemDownloadStarter.STORAGE_UNAVAILABLE_MESSAGE
    else -> NO_AUDIO_FILES_MESSAGE
  }

  // A start replaced after it pinned its copy gives the pin back to what plays now. Off main: a pin may wait on an item lock
  private fun releaseStalePin(owner: Any) {
    startScope.launch(Dispatchers.IO) {
      synchronized(pinOwnerLock) {
        // Close and a stream start drop the owner with the pin, so nothing is pinned again after them
        if (pinOwner !== owner) return@synchronized
        pinOwner = null
        val playing = currentPlaybackSession?.localLibraryItem?.id
        if (playing != null) {
          LocalItemLocks.pinForPlayback(playing)
        } else if (LocalItemLocks.clearPlaybackPin()) {
          StorageMoveService.requestReconcile(this@PlayerNotificationService)
        }
      }
    }
  }

  /** [planFor] for a caller without a coroutine; [onSource] runs on main. */
  fun resolveSource(request: StartRequest, onSource: (PlaybackSource) -> Unit) {
    mainHandler.post { startScope.launch { onSource(planFor(request)) } }
  }

  /**
   * The one start of an item for the app's Play, Android Auto, a resume after the server came back and a switch to a
   * finished download: a downloaded copy always plays, the stream is the fallback. Main thread. [onResult] gets the
   * session before it is prepared, or why nothing starts. A newer start, Close or a server switch before the session is
   * ready replaces this one; a Pause makes it prepare paused.
   */
  fun startItem(request: StartRequest, onResult: (StartResult) -> Unit = {}): StartGate.Ticket {
    val ticket = startGate.begin(request.playWhenReady)
    if (Looper.myLooper() != Looper.getMainLooper()) {
      mainHandler.post { runStart(request, ticket, onResult) }
    } else {
      runStart(request, ticket, onResult)
    }
    return ticket
  }

  private fun runStart(request: StartRequest, ticket: StartGate.Ticket, onResult: (StartResult) -> Unit) = startScope.launch {
    // Every wait below may outlive this start: a replaced one ends without touching the session that plays now
    fun replaced(): Boolean {
      if (startGate.admit(ticket) != null) return false
      DLog.i(tag, "Start of ${request.libraryItemId} was replaced (another start, Close or a server switch)")
      onResult(StartResult.Replaced)
      return true
    }
    val plan = planFor(request)
    if (replaced()) return@launch
    when (plan) {
      is PlaybackSource.NotFound -> onResult(StartResult.Failed(plan.message))
      is PlaybackSource.LocalBroken -> onResult(StartResult.Failed(NO_AUDIO_FILES_MESSAGE))
      is PlaybackSource.StorageUnavailable -> onResult(StartResult.Failed(LibraryItemDownloadStarter.STORAGE_UNAVAILABLE_MESSAGE))
      is PlaybackSource.Local -> {
        val startTime = request.startTime ?: localStartTime(plan.item, plan.episode, request.libraryItemId)
        if (replaced()) return@launch
        val pinned = pinLocal(plan, ticket)
        if (replaced()) {
          releaseStalePin(ticket)
          return@launch
        }
        if (pinned !is PlaybackSource.Local) {
          onResult(StartResult.Failed(failureMessage(pinned)))
          return@launch
        }
        val session = pinned.item.getPlaybackSession(pinned.episode, getDeviceInfo(), startTime)
        // Concise on purpose: the serialized item contains file paths, SAF URIs and the server connection id
        DLog.d(tag, "startItem: downloaded item ${pinned.item.id} (server item ${pinned.item.libraryItemId ?: "none"}${pinned.episode?.let { e -> ", episode " + e.id } ?: ""}) for ${request.libraryItemId} start=${session.currentTime}s playWhenReady=${request.playWhenReady}")
        onResult(StartResult.Started(session))
        stopSyncerThen { prepareAdmitted(ticket, session, request) }
      }
      is PlaybackSource.Stream -> {
        // Without an active server there is nothing to wait for: the start fails as before
        val queued = ActiveServer.current()?.let { queueItemToAwait(request, plan, playlistQueue, playlistQueueIndex, ServerReachability.state.value, isServerReady) }
        if (queued != null) {
          awaitQueueStart(ticket, queued, onResult)
          return@launch
        }
        val refuse = autoStreamRefusal(request, plan, ServerReachability.state.value, queued, hasActiveServer = ActiveServer.current() != null)
        streamStart(refuse, getString(R.string.not_available_offline), play = { streamFromServer(request, plan, ticket, ::replaced, onResult) }, onResult)
      }
    }
  }

  private fun streamFromServer(request: StartRequest, plan: PlaybackSource.Stream, ticket: StartGate.Ticket, replaced: () -> Boolean,
                               onResult: (StartResult) -> Unit) {
    val payload = getPlayItemRequestPayload(false)
    stopSyncerThen {
      apiHandler.playLibraryItemWithStatus(plan.libraryItemId, plan.episodeId ?: "", payload) { session, httpStatus ->
        if (session == null) {
          // A replaced start's late failure must not show over what plays now
          startScope.launch { if (!replaced()) onResult(StartResult.Failed("Server play request failed", httpStatus)) }
          return@playLibraryItemWithStatus
        }
        startScope.launch {
          if (replaced()) return@launch
          applyStreamStart(session, request.startTime)
          if (replaced()) return@launch
          DLog.d(tag, "startItem: streamed session ${session.id} for item ${session.libraryItemId}${session.episodeId?.let { e -> ", episode $e" } ?: ""} playMethod=${session.playMethod} start=${session.currentTime}s playWhenReady=${request.playWhenReady}")
          onResult(StartResult.Started(session))
          prepareAdmitted(ticket, session, request)
        }
      }
    }
  }

  /**
   * The app started the queue on an item it cannot stream now: what plays stops, the queue waits on the item, shown
   * from the replica. [onResult] gets Replaced when another start, Close, a server switch or a queue change came first.
   */
  private suspend fun awaitQueueStart(ticket: StartGate.Ticket, item: PlaylistQueueItem, onResult: (StartResult) -> Unit) {
    // Read before the pause below, which would turn the intent of this start into a paused one
    val playWhenReady = startGate.admit(ticket) ?: return onResult(StartResult.Replaced)
    if (currentPlayer.playWhenReady) {
      pauseOrigin.beforeSelfPause(true)
      currentPlayer.pause()
      mainHandler.post { pauseOrigin.settle() }
    }
    if (mediaProgressSyncer.listeningTimerRunning) mediaProgressSyncer.pause {}
    PlayerListener.lazyIsPlaying = false
    clientEventEmitter?.onPlayingUpdate(false)
    val serverConfigId = ActiveServer.current()?.id
    startAwaiting(
            read = {
              serverConfigId?.let { sc ->
                readWithin(startScope, AWAITING_READ_TIMEOUT_MS, { readAwaitingDisplay(item, sc) }) { publishAwaitingDisplay(item, it) }
              }
            },
            stillCurrent = { startGate.admit(ticket) != null && playlistQueue.getOrNull(playlistQueueIndex) == item },
            // A Pause during the read is kept
            block = { display -> blockQueue(item, startGate.admitAgain(ticket, playWhenReady) == true, display, readDisplay = false) },
            answer = { started -> onResult(if (started != null) StartResult.AwaitingServer(started.display) else StartResult.Replaced) },
            resumeIfOnline = { resumeAwaitingIfReady() })
  }

  private fun prepareAdmitted(ticket: StartGate.Ticket, session: PlaybackSession, request: StartRequest) {
    val playWhenReady = startGate.admit(ticket)
    if (playWhenReady == null) {
      DLog.i(tag, "Start of ${request.libraryItemId} was replaced (another start, Close or a server switch) - not preparing")
      releaseStalePin(ticket)
      return
    }
    if (request.followPlayer) {
      // Read just before the file replaces the stream, which kept playing meanwhile
      val stream = currentPlaybackSession
      if (stream != null && !stream.isLocal && stream.libraryItemId == request.libraryItemId) session.currentTime = getCurrentTimeSeconds()
    }
    sessionExpectedTracks = session.id to request.expectedTracks
    PlayerListener.lazyIsPlaying = false
    preparePlayer(session, playWhenReady, request.playbackRate)
  }

  // The server's track count the playing session was started with; a resume keeps it (see PlaybackSourceResolver)
  private var sessionExpectedTracks: Pair<String, Int?>? = null

  private fun expectedTracksOf(session: PlaybackSession): Int? =
          sessionExpectedTracks?.takeIf { it.first == session.id }?.second ?: session.libraryItem?.serverTrackCount()

  /** Android Auto's browse-tree item (server item or device copy) through [startItem]. */
  fun startWrapper(wrapper: LibraryItemWrapper, episode: PodcastEpisode?, playWhenReady: Boolean, playbackRate: Float?) {
    startItem(StartRequest.forWrapper(wrapper, episode, playWhenReady, playbackRate)) {
      if (it !is StartResult.Failed) return@startItem
      DLog.e(tag, "Failed to play library item ${wrapper.id}: ${it.message}")
      // Android Auto shows the text; otherwise the driver sees nothing happen
      mediaManager.onPlaybackError?.invoke(it.message)
    }
  }

  /** Android Auto asked to play an id that resolves to nothing. */
  fun reportUnknownItem(mediaId: String) {
    DLog.e(tag, "Media item not found $mediaId")
    mediaManager.onPlaybackError?.invoke(unknownItemMessage(ServerReachability.state.value, getString(R.string.not_available_offline),
            getString(R.string.item_not_found)))
  }

  // Stops the progress syncer of what is playing before another session is prepared
  private fun stopSyncerThen(block: () -> Unit) {
    if (mediaProgressSyncer.listeningTimerRunning) {
      mediaProgressSyncer.stop { mainHandler.post(block) }
    } else {
      mediaProgressSyncer.reset()
      block()
    }
  }

  /** [requestedId]: the server id the start asked for, which may be another item than the copy's (found by ino). */
  private suspend fun localStartTime(item: LocalLibraryItem, episode: PodcastEpisode?, requestedId: String? = null): Double? {
    val row = progressRow(item.serverConnectionConfigId, item.libraryItemId, episode?.serverEpisodeId)
    val requestedRow = requestedId?.takeIf { !it.startsWith("local") && it != item.libraryItemId }
            ?.let { progressRow(item.serverConnectionConfigId, it, episode?.serverEpisodeId) }
    val paper = DeviceManager.dbManager.getLocalMediaProgress(item.localMediaProgressId(episode))
            ?.let { ProgressPoint(it.currentTime, it.lastUpdate, it.isFinished) }
    return chooseLocalStartTime(row, requestedRow, paper)
  }

  /**
   * The position a new stream session starts at: [explicit], else the device's `media_progress` row when it is newer
   * than the server's progress (a seek while paused offline is only there). The server is asked only when they differ.
   */
  private suspend fun applyStreamStart(session: PlaybackSession, explicit: Double?) {
    if (explicit != null) {
      session.currentTime = explicit
      return
    }
    val libraryItemId = session.libraryItemId ?: return
    val row = progressRow(session.serverConnectionConfigId, libraryItemId, session.episodeId) ?: return
    if (abs(row.currentTime - session.currentTime) <= 1.0) return
    val config = DeviceManager.getServerConnectionConfig(session.serverConnectionConfigId)
    val server = withTimeoutOrNull(SERVER_PROGRESS_TIMEOUT_MS) {
      suspendCancellableCoroutine<MediaProgress?> { cont -> apiHandler.getMediaProgress(libraryItemId, session.episodeId, config) { cont.resume(it) } }
    } ?: return // Not answered: the server's position of the session stands
    chooseStartTime(row, ProgressPoint(server.currentTime, server.lastUpdate, server.isFinished))?.let { session.currentTime = it }
  }

  private suspend fun progressRow(serverConfigId: String?, libraryItemId: String?, episodeId: String?): MediaProgressEntity? {
    if (serverConfigId == null || libraryItemId == null) return null
    return try {
      // In the write queue, so a position written just before (a pause, a seek) is read back
      withTimeoutOrNull(PROGRESS_ROW_TIMEOUT_MS) { SyncEngine.write { it.progressRow(serverConfigId, libraryItemId, episodeId) } }
    } catch (e: Exception) {
      DLog.w(tag, "Could not read media_progress for $libraryItemId: $e")
      null
    }
  }

  // Session id and callbacks of an endCurrentItem() that waits for the ended item's final sync
  private var endingItem: Pair<String?, MutableList<() -> Unit>>? = null
  // Play or Pause pressed during that sync: it is for the next item
  private var playRequestDuringEnding: Boolean? = null
  // The left item was chosen again during that sync: it stays
  private var stayOnEnding = false
  private val isEndingCurrent get() = !stayOnEnding && endingItem?.first?.let { it == currentPlaybackSession?.id } == true

  /** [onFailed] runs when there is no next item to move on to, or it could not be loaded. */
  fun advancePlaylistQueue(playWhenReady: Boolean = true, onFailed: (() -> Unit)? = null) {
    DLog.d(tag, "advancePlaylistQueue: called with queueSize=${playlistQueue.size}, currentIndex=$playlistQueueIndex")
    if (isAdvancing) {
      DLog.d(tag, "advancePlaylistQueue: already advancing")
      return
    }
    if (playlistQueue.isEmpty()) {
      DLog.d(tag, "advancePlaylistQueue: queue is empty, nothing to do")
      onFailed?.invoke()
      return
    }
    isAdvancing = true
    playRequestDuringAdvance = null
    advanceOrigin = playlistQueue.getOrNull(playlistQueueIndex)
    advanceToNext(++advanceAttempt, playWhenReady, onFailed)
  }

  private fun advanceToNext(attempt: Int, playWhenReady: Boolean, onFailed: (() -> Unit)?) {
    val nextIndex = playlistQueueIndex + 1
    if (nextIndex >= playlistQueue.size) {
      DLog.d(tag, "advancePlaylistQueue: end of queue (nextIndex=$nextIndex >= size=${playlistQueue.size})")
      val skipped = playlistQueue.getOrNull(playlistQueueIndex) != advanceOrigin
      val pending = isPlayPending()
      playlistQueue = emptyList()
      playlistQueueIndex = -1
      // Nothing will start: a UI that shows Play as pressed, or a queue that is gone, has to be told
      if (skipped) clientEventEmitter?.onQueueAdvanceStopped("missing") else if (pending) clientEventEmitter?.onPlayingUpdate(false)
      onFailed?.invoke()
      closeLeftSession()
      return
    }
    val nextItem = playlistQueue[nextIndex]
    playlistQueueIndex = nextIndex
    DLog.d(tag, "advancePlaylistQueue: advancing to index $nextIndex, libraryItemId=${nextItem.libraryItemId}, episodeId=${nextItem.episodeId}")
    startQueueItem(nextItem, playWhenReady, attempt, onFailed = onFailed)
  }

  /**
   * One start of a queue item. [attempt]: the queue advance it belongs to, null when no item played before it.
   * [resumed]: it waited for the server. [locks] keep the device awake for it and are released when it ends either way.
   */
  private class QueueStart(val item: PlaylistQueueItem, val ticket: StartGate.Ticket, val attempt: Int?, val resumed: Boolean,
                           val playbackRate: Float, val onFailed: (() -> Unit)?) {
    val locks = mutableListOf<() -> Unit>()
    fun releaseLocks() {
      locks.forEach { it() }
      locks.clear()
    }
  }

  /** [onFailed]: as for [advancePlaylistQueue]; not called when the queue waits on the server for the item. */
  private fun startQueueItem(nextItem: PlaylistQueueItem, playWhenReady: Boolean, attempt: Int? = null, resumed: Boolean = false,
                             onFailed: (() -> Unit)? = null): StartGate.Ticket {
    val playbackRate = initialPlaybackRate ?: 1f
    val ticket = startGate.begin(playWhenReady)
    val start = QueueStart(nextItem, ticket, attempt, resumed, playbackRate, onFailed)

    // Acquire a temporary WakeLock to keep the CPU alive during playlist advancement
    val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
    val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audiobookshelf:playlistAdvance")
    wakeLock.acquire(60_000L) // 60 second timeout
    start.locks.add { if (wakeLock.isHeld) wakeLock.release() }

    launchQueueStart(start) {
      val plan = planFor(StartRequest.forQueueItem(nextItem, playWhenReady, playbackRate))
      if (!isCurrent(start)) return@launchQueueStart leaveQueueStart(start)
      when (plan) {
        is PlaybackSource.NotFound, is PlaybackSource.LocalBroken, is PlaybackSource.StorageUnavailable -> onNoDownload(start, plan)
        is PlaybackSource.Local -> {
          val startTime = localStartTime(plan.item, plan.episode, nextItem.libraryItemId)
          if (!isCurrent(start)) return@launchQueueStart leaveQueueStart(start)
          val pinned = pinLocal(plan, ticket)
          if (!isCurrent(start)) return@launchQueueStart leaveQueueStart(start)
          if (pinned !is PlaybackSource.Local) return@launchQueueStart onNoDownload(start, pinned)
          val playbackSession = pinned.item.getPlaybackSession(pinned.episode, getDeviceInfo(), startTime)
          DLog.d(tag, "advancePlaylistQueue: local session ready for ${pinned.item.id}")

          // No progress anywhere on the device: this item may still have progress recorded on the server only (e.g.
          // listened to elsewhere before downloading)
          val serverLibraryItemId = pinned.item.libraryItemId
          val serverConnectionConfig = pinned.item.serverConnectionConfigId?.let { DeviceManager.getServerConnectionConfig(it) }
          if (playbackSession.currentTime == 0.0 && !serverLibraryItemId.isNullOrEmpty() && serverConnectionConfig != null && DeviceManager.checkConnectivity(ctx)) {
            DLog.d(tag, "advancePlaylistQueue: no local progress, checking server progress for $serverLibraryItemId")
            apiHandler.getMediaProgress(serverLibraryItemId, pinned.episode?.serverEpisodeId, serverConnectionConfig) { mediaProgress ->
              if (mediaProgress != null && !mediaProgress.isFinished && mediaProgress.currentTime > 0.0) {
                DLog.d(tag, "advancePlaylistQueue: found server progress, resuming from ${mediaProgress.currentTime}")
                playbackSession.currentTime = mediaProgress.currentTime
              }
              mainHandler.post { prepareQueued(start, playbackSession) }
            }
          } else {
            prepareQueued(start, playbackSession)
          }
        }
        is PlaybackSource.Stream -> {
          if (!isQueueServerReady()) return@launchQueueStart blockQueueFor(start)
          if (!mayStream(start)) return@launchQueueStart refuseCellular(start)
          DLog.d(tag, "advancePlaylistQueue: requesting server item ${plan.libraryItemId}")
          // Acquire WiFi lock for server items to keep network alive during API call
          val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
          @Suppress("DEPRECATION")
          val wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "audiobookshelf:playlistAdvance")
          wifiLock.acquire()
          start.locks.add { if (wifiLock.isHeld) wifiLock.release() }

          // Stop progress syncer fire-and-forget (don't block on callback)
          mediaProgressSyncer.stop {
            DLog.d(tag, "advancePlaylistQueue: mediaProgressSyncer stopped (fire-and-forget)")
          }

          // Immediately request next item from server without waiting for sync to complete
          requestQueued(start, plan, 0)
        }
      }
    }
    return ticket
  }

  /** Runs [block] on main; whatever it throws ends the start, so neither its locks nor the advance outlive it. */
  private fun launchQueueStart(start: QueueStart, block: suspend CoroutineScope.() -> Unit) {
    queueStartJob = startScope.launch {
      try {
        block()
      } catch (e: CancellationException) {
        start.releaseLocks()
        throw e
      } catch (e: Exception) {
        DLog.e(tag, "advancePlaylistQueue: starting ${start.item.libraryItemId} failed: ${e.javaClass.simpleName}")
        if (isCurrent(start)) failQueueStart(start, "missing") else leaveQueueStart(start)
      }
    }
  }

  private fun requestQueued(start: QueueStart, plan: PlaybackSource.Stream, retryCount: Int) {
    if (!isCurrent(start)) return leaveQueueStart(start)
    if (retryCount > 0 && !isQueueServerReady()) return blockQueueFor(start)
    // Checked for every request: the network may have changed while waiting to retry
    if (!mayStream(start)) return refuseCellular(start)
    val server = DeviceManager.serverConnectionConfig
    DLog.d(tag, "advancePlaylistQueue: play request libraryItemId=${plan.libraryItemId}, episodeId=${plan.episodeId}, retry=$retryCount")
    requestQueueSession(start.item.copy(libraryItemId = plan.libraryItemId, episodeId = plan.episodeId)) { session ->
      mainHandler.post {
        when {
          !isCurrent(start) -> {
            closeUnused(session, server)
            leaveQueueStart(start)
          }
          session != null && !mayStream(start) -> {
            closeUnused(session, server)
            refuseCellular(start)
          }
          session != null -> launchQueueStart(start) {
            applyStreamStart(session, null)
            prepareQueued(start, session, server)
          }
          retryCount < 3 -> {
            val delay = (retryCount + 1) * 2000L
            DLog.w(tag, "advancePlaylistQueue: Server play request failed for ${plan.libraryItemId}, retrying in ${delay}ms (attempt ${retryCount + 1}/3)")
            mainHandler.postDelayed({ requestQueued(start, plan, retryCount + 1) }, delay)
          }
          !isQueueServerReady() -> blockQueueFor(start)
          else -> {
            // The server answered with an error: nothing to wait for
            DLog.e(tag, "advancePlaylistQueue: Server play request failed for ${plan.libraryItemId} after ${retryCount + 1} attempts, giving up")
            failQueueStart(start, "server")
          }
        }
      }
    }
  }

  // [server]: the one the request went to; another may be active by the time it answers
  private fun closeUnused(session: PlaybackSession?, server: ServerConnectionConfig?) {
    if (session != null && session.id != currentPlaybackSession?.id) closeUnusedSession(session, server)
  }

  // By ids, not by reference: an Up Next edit rebuilds every entry
  private fun isCurrent(start: QueueStart) = startGate.admit(start.ticket) != null &&
          (start.attempt == null || start.attempt == advanceAttempt) && playlistQueue.getOrNull(playlistQueueIndex) == start.item

  // After a wait StreamPermission has settled "Ask" (it continues paused); only "Never" still forbids
  private fun mayStream(start: QueueStart) =
          if (start.resumed) mayStreamNext(isOnCellular(), deviceSettings.streamingUsingCellular, endedWasStreamed = true)
          else start.attempt == null || mayStreamQueued()

  // A queue that waited goes on waiting, now for an allowed network, as in StreamPermission
  private fun refuseCellular(start: QueueStart) = if (start.resumed) blockQueueFor(start) else failQueueStart(start, "cellular")

  /** Something came before this start was ready: another start, Close, a server switch, a seek or a queue edit. */
  private fun leaveQueueStart(start: QueueStart) {
    releaseStalePin(start.ticket)
    dropResumingDisplay(start.ticket)
    if (start.attempt == advanceAttempt && isAdvancing) {
      if (startGate.admit(start.ticket) == null) {
        // Whatever replaced it owns the player now
        if (isPlayPending() && !currentPlayer.isPlaying) clientEventEmitter?.onPlayingUpdate(false)
        restoreAdvanceOrigin()
        cancelQueueAdvance()
      } else {
        // The target left the queue while loading
        stopQueueAdvance("missing")
        start.onFailed?.invoke()
        closeLeftSession()
      }
    }
    start.releaseLocks()
  }

  /** The item cannot start: the queue goes back to the item that ended, so that Play can try again. */
  private fun failQueueStart(start: QueueStart, reason: String) {
    dropResumingDisplay(start.ticket)
    dropWaitNotice()
    if (start.attempt != null) stopQueueAdvance(reason)
    start.releaseLocks()
    start.onFailed?.invoke()
    closeLeftSession()
  }

  // Staying on an item left for good would let its next Play sync it back to unfinished
  private fun closeLeftSession() {
    val left = leftSessionId ?: return
    leftSessionId = null
    if (currentPlaybackSession?.id == left) closePlayback()
  }

  // Downloads can be removed after queue setup. Never fall back to streaming.
  private fun onNoDownload(start: QueueStart, source: PlaybackSource) {
    if (start.attempt != null && !start.item.episodeId.isNullOrEmpty() && (source is PlaybackSource.NotFound || source is PlaybackSource.LocalBroken)) {
      AbsLogger.info("PlayerNotificationService", "Queue advance skipped a removed download (${start.item.libraryItemId} ${start.item.episodeId})")
      releaseStalePin(start.ticket)
      start.releaseLocks()
      advanceToNext(start.attempt, startGate.admit(start.ticket) ?: start.ticket.playWhenReady, start.onFailed)
      return
    }
    DLog.e(tag, "advancePlaylistQueue: ${start.item.libraryItemId} has no playable download ($source)")
    playlistQueue = emptyList()
    playlistQueueIndex = -1
    failQueueStart(start, "missing")
  }

  /** Whether another app started to play since the service's own pause ([soundsBeforeOwnPause]). */
  private fun otherAppTookSound(): Boolean {
    val before = soundsBeforeOwnPause ?: return false
    // A cast device does not compete with the phone's sound
    return getMediaPlayer() != PLAYER_CAST && (mediaSounds() - before).isNotEmpty()
  }

  /** [server]: the one that gave a streamed [session]. */
  private fun prepareQueued(start: QueueStart, session: PlaybackSession, server: ServerConnectionConfig? = null) {
    if (!isCurrent(start)) {
      DLog.i(tag, "advancePlaylistQueue: replaced or removed - not preparing")
      if (!session.isLocal) closeUnused(session, server)
      return leaveQueueStart(start)
    }
    val yields = otherAppTookSound()
    if (yields) DLog.i(tag, "advancePlaylistQueue: another app plays - preparing ${start.item.libraryItemId} paused")
    val startPlaying = queueStartIntent(start) && !yields
    soundsBeforeOwnPause = null
    isAdvancing = false
    leftSessionId = null
    // A paused item starts later by an ordinary Play, which treats the timer as usual
    isQueueAdvance = start.attempt != null && start.ticket.playWhenReady && startPlaying
    sessionExpectedTracks = session.id to start.item.expectedTracks
    PlayerListener.lazyIsPlaying = false
    isPreparingQueuedItem = true
    try {
      prepareQueuedSession(session, startPlaying, start.playbackRate)
    } finally {
      isPreparingQueuedItem = false
      start.releaseLocks()
    }
  }

  // The last Play or Pause pressed while the item loads wins
  private fun queueStartIntent(start: QueueStart): Boolean =
          (if (start.attempt != null) playRequestDuringAdvance else null) ?: startGate.admit(start.ticket) ?: false

  // The queue waits on the item instead of moving back: from here on Play and Pause belong to the wait
  private fun blockQueueFor(start: QueueStart) {
    if (!isCurrent(start)) return leaveQueueStart(start)
    if (ActiveServer.current() == null) return failQueueStart(start, "server")
    val playWhenReady = queueStartIntent(start)
    isAdvancing = false
    awaitedAdvance = start.item.takeIf { start.attempt != null }
    blockQueue(start.item, playWhenReady)
    start.releaseLocks()
  }

  /**
   * Leaves the current item for good: moves on to the next queue item, or closes the player when there is none.
   * [onFinalSync] runs once the left item's last progress sync is done, so its progress can be written safely after.
   */
  fun endCurrentItem(onFinalSync: () -> Unit) {
    val endedSessionId = currentPlaybackSession?.id
    // A repeated call for the same item while the first still waits must not skip one more item
    endingItem?.let { (id, waiting) -> if (id == endedSessionId) { waiting.add(onFinalSync); stayOnEnding = false; return } }
    // The queue already moved on from this item (its next one loads or waits for the server): only its last sync is left
    if (endedSessionId != null && (isAdvancing || awaitedAdvance != null && awaitedAdvance == playlistQueue.getOrNull(playlistQueueIndex))) {
      leftSessionId = endedSessionId
      mediaProgressSyncer.stop { mainHandler.post(onFinalSync) }
      return
    }
    if (playlistQueueIndex < 0 || playlistQueueIndex + 1 >= playlistQueue.size) {
      closePlayback(onFinalSync = onFinalSync)
      return
    }
    val callbacks = mutableListOf(onFinalSync)
    endingItem = endedSessionId to callbacks
    playRequestDuringEnding = null
    stayOnEnding = false
    // A paused item moves on to a paused next one
    val wasPlaying = currentPlayer.playWhenReady
    soundsBeforeOwnPause = if (wasPlaying) mediaSounds() else null
    // Stopped before the pause, so the pause does not start a sync of its own
    mediaProgressSyncer.stop {
      mainHandler.post {
        if (endingItem?.second === callbacks) endingItem = null
        callbacks.forEach { it() }
        // Another play request took over while the sync ran
        if (stayOnEnding || currentPlaybackSession?.id != endedSessionId) return@post
        // Staying on the ended item would let its next Play sync it back to unfinished
        advancePlaylistQueue(wasPlaying) { if (currentPlaybackSession?.id == endedSessionId) closePlayback() }
        if (isAdvancing) playRequestDuringAdvance = playRequestDuringEnding
      }
    }
    // The service's own pause: as a user's it would make the next item's start prepare paused
    pauseOrigin.beforeSelfPause(wasPlaying)
    currentPlayer.pause()
    mainHandler.post { pauseOrigin.settle() }
  }

  private fun mayStreamQueued() = mayStreamNext(isOnCellular(), deviceSettings.streamingUsingCellular, currentPlaybackSession?.isLocal == false)

  private fun cancelQueueAdvance() {
    advanceAttempt++
    isAdvancing = false
    awaitedAdvance = null
  }

  private fun restoreAdvanceOrigin() {
    val origin = advanceOrigin ?: return
    val index = playlistQueue.take(playlistQueueIndex + 1).lastIndexOf(origin).takeIf { it >= 0 } ?: playlistQueue.indexOf(origin)
    if (index >= 0) playlistQueueIndex = index
  }

  private fun stopQueueAdvance(reason: String) {
    restoreAdvanceOrigin()
    isAdvancing = false
    // The ended player would otherwise still want to play, which keeps the service alive after a swipe
    currentPlayer.pause()
    AbsLogger.info("PlayerNotificationService", "Queue advance stopped: $reason")
    clientEventEmitter?.onQueueAdvanceStopped(reason)
  }

  fun hasQueuedNext() = playlistQueueIndex >= 0 && playlistQueueIndex + 1 < playlistQueue.size

  fun consumeQueueAdvance(): Boolean = isQueueAdvance.also { isQueueAdvance = false }

  private fun isOnCellular(): Boolean {
    val connectivityManager = getSystemService(ConnectivityManager::class.java) ?: return false
    return connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
  }

  fun startNewPlaybackSession() {
    currentPlaybackSession?.let { playbackSession ->
      DLog.i(tag, "Starting new playback session for ${playbackSession.displayTitle}")

      val forceTranscode = playbackSession.isHLS // If already HLS then force
      val playItemRequestPayload = getPlayItemRequestPayload(forceTranscode)

      val libraryItemId = playbackSession.libraryItemId ?: "" // Must be true since direct play
      val episodeId = playbackSession.episodeId
      mediaProgressSyncer.stop(false) {
        apiHandler.playLibraryItem(libraryItemId, episodeId, playItemRequestPayload) {
          if (it == null) {
            DLog.e(tag, "Failed to start new playback session")
          } else {
            DLog.d(
                    tag,
                    "New playback session response from server with session id ${it.id} for \"${it.displayTitle}\""
            )
            Handler(Looper.getMainLooper()).post { preparePlayer(it, true, null) }
          }
        }
      }
    }
  }

  fun switchToPlayer(useCastPlayer: Boolean) {
    val wasPlaying = currentPlayer.isPlaying
    if (useCastPlayer) {
      if (currentPlayer == castPlayer) {
        DLog.d(tag, "switchToPlayer: Already using Cast Player " + castPlayer?.deviceInfo)
        return
      } else {
        DLog.d(tag, "switchToPlayer: Switching to cast player from exo player stop exo player")
        mPlayer.stop()
      }
    } else {
      if (currentPlayer == mPlayer) {
        DLog.d(tag, "switchToPlayer: Already using Exo Player " + mPlayer.deviceInfo)
        return
      } else if (castPlayer != null) {
        DLog.d(tag, "switchToPlayer: Switching to exo player from cast player stop cast player")
        castPlayer?.stop()
      }
    }

    if (currentPlaybackSession == null) {
      DLog.e(tag, "switchToPlayer: No Current playback session")
    } else {
      isSwitchingPlayer = true
    }

    // Playback session in progress syncer is a copy that is up-to-date so replace current here with
    // that
    //  TODO: bad design here implemented to prevent the session in MediaProgressSyncer from
    // changing while syncing
    if (mediaProgressSyncer.currentPlaybackSession != null) {
      currentPlaybackSession = mediaProgressSyncer.currentPlaybackSession?.clone()
    }

    currentPlayer =
            if (useCastPlayer) {
              DLog.d(tag, "switchToPlayer: Using Cast Player " + castPlayer?.deviceInfo)
              mediaSessionConnector.setPlayer(castPlayer)
              playerNotificationManager.setPlayer(castPlayer?.let(::notificationControls))
              setMediaSessionToCastVolume()
              castPlayer as CastPlayer
            } else {
              DLog.d(tag, "switchToPlayer: Using ExoPlayer")
              mediaSessionConnector.setPlayer(mPlayer)
              playerNotificationManager.setPlayer(notificationControls(mPlayer))
              setMediaSessionToLocalVolume()
              mPlayer
            }

    republishAwaitingSession()
    clientEventEmitter?.onMediaPlayerChanged(getMediaPlayer())

    currentPlaybackSession?.let {
      DLog.d(tag, "switchToPlayer: Starting new playback session ${it.displayTitle}")
      if (wasPlaying) { // media is paused when switching players
        clientEventEmitter?.onPlayingUpdate(false)
      }

      // TODO: Start a new playback session here instead of using the existing
      preparePlayer(it, false, null)
    }
  }

  private fun setMediaSessionToCastVolume() {
    val currentVol = try { castPlayer?.getDeviceVolume() ?: 0 } catch (_: Exception) { 0 }
    val provider = object : VolumeProviderCompat(VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE, 100, currentVol) {
      override fun onSetVolumeTo(volume: Int) {
        // Clamp, update UI immediately, then send to device
        val clamped = volume.coerceIn(0, 100)
        setCurrentVolume(clamped)
        try { castPlayer?.setDeviceVolume(clamped) } catch (_: Exception) {}
      }

      override fun onAdjustVolume(direction: Int) {
        // Use Android-provided step (−1, 0, +1). Clamp, update UI immediately, then send.
        val current = currentVolume
        val target = (current + direction).coerceIn(0, 100)
        setCurrentVolume(target)
        try { castPlayer?.setDeviceVolume(target) } catch (_: Exception) {}
      }
    }
    remoteVolumeProvider = provider
    mediaSession.setPlaybackToRemote(provider)
  }

  private fun setMediaSessionToLocalVolume() {
    mediaSession.setPlaybackToLocal(AudioManager.STREAM_MUSIC)
    remoteVolumeProvider = null
  }

  fun getCurrentTrackStartOffsetMs(): Long {
    return if (currentPlayer.mediaItemCount > 1) {
      val windowIndex = currentPlayer.currentMediaItemIndex
      val currentTrackStartOffset = currentPlaybackSession?.getTrackStartOffsetMs(windowIndex) ?: 0L
      currentTrackStartOffset
    } else {
      0
    }
  }

  fun getCurrentTime(): Long {
    return currentPlayer.currentPosition + getCurrentTrackStartOffsetMs()
  }

  fun getCurrentTimeSeconds(): Double {
    return getCurrentTime() / 1000.0
  }

  private fun getBufferedTime(): Long {
    return if (currentPlayer.mediaItemCount > 1) {
      val windowIndex = currentPlayer.currentMediaItemIndex
      val currentTrackStartOffset = currentPlaybackSession?.getTrackStartOffsetMs(windowIndex) ?: 0L
      currentPlayer.bufferedPosition + currentTrackStartOffset
    } else {
      currentPlayer.bufferedPosition
    }
  }

  fun getBufferedTimeSeconds(): Double {
    return getBufferedTime() / 1000.0
  }

  fun getDuration(): Long {
    return currentPlaybackSession?.totalDurationMs ?: 0L
  }

  /**
   * Keeps the widget's last-known position current: this session's currentTime (read once the player
   * is gone in this process) and the persisted last session (read after a process restart). Called
   * with the position the progress syncer samples (sync ticks, pause, stop). Display only.
   */
  fun rememberPlaybackPosition(sessionId: String?, currentTime: Double) {
    val session = currentPlaybackSession ?: return
    if (sessionId == null || session.id != sessionId) return
    session.currentTime = currentTime
    DeviceManager.updateLastPlaybackPosition(sessionId, currentTime)
    // While playing, the same sample keeps the widget's time and progress moving (about every sync
    // tick). A pause is drawn by the play-state change, so a paused clock is never redrawn.
    if (currentPlayer.isPlaying) showWidgetPosition(sessionId, currentTime)
  }

  /** Shows an already-sampled position of this session on the widget. Presentation only. */
  fun showWidgetPosition(sessionId: String?, currentTime: Double?) {
    val session = currentPlaybackSession ?: return
    if (sessionId == null || currentTime == null || session.id != sessionId) return
    DeviceManager.widgetUpdater?.onPlaybackPosition(this, (currentTime * 1000).toLong())
  }

  fun getCurrentPlaybackSessionCopy(): PlaybackSession? {
    return currentPlaybackSession?.clone()
  }

  fun getCurrentBookChapter(): BookChapter? {
    return currentPlaybackSession?.getChapterForTime(this.getCurrentTime())
  }

  fun getEndTimeOfChapterOrTrack(): Long? {
    return getCurrentBookChapter()?.endMs ?: currentPlaybackSession?.getCurrentTrackEndTime()
  }

  private fun getNextBookChapter(): BookChapter? {
    return currentPlaybackSession?.getNextChapterForTime(this.getCurrentTime())
  }

  fun getEndTimeOfNextChapterOrTrack(): Long? {
    return getNextBookChapter()?.endMs ?: currentPlaybackSession?.getNextTrackEndTime()
  }

  // Called from PlayerListener play event
  // check with server if progress has updated since last play and sync progress update
  fun checkCurrentSessionProgress(seekBackTime: Long): Boolean {
    if (currentPlaybackSession == null) return true

    mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
      if (!DeviceManager.checkConnectivity(ctx)) {
        return true // carry on
      }

      if (playbackSession.isLocal) {

        // Make sure this connection config exists
        val serverConnectionConfig =
                DeviceManager.getServerConnectionConfig(playbackSession.serverConnectionConfigId)
        if (serverConnectionConfig == null) {
          DLog.d(
                  tag,
                  "checkCurrentSessionProgress: Local library item server connection config is not saved ${playbackSession.serverConnectionConfigId}"
          )
          return true // carry on
        }

        // Local playback session check if server has updated media progress
        DLog.d(
                tag,
                "checkCurrentSessionProgress: Checking if local media progress was updated on server"
        )
        apiHandler.getMediaProgress(
                playbackSession.libraryItemId!!,
                playbackSession.episodeId,
                serverConnectionConfig
        ) { mediaProgress ->
          if (mediaProgress != null &&
                          mediaProgress.lastUpdate > playbackSession.updatedAt &&
                          mediaProgress.currentTime != playbackSession.currentTime
          ) {
            DLog.d(
                    tag,
                    "checkCurrentSessionProgress: Media progress was updated since last play time updating from ${playbackSession.currentTime} to ${mediaProgress.currentTime}"
            )
            mediaProgressSyncer.syncFromServerProgress(mediaProgress)

            // Update current playback session stored in PNS since MediaProgressSyncer version is a
            // copy
            mediaProgressSyncer.currentPlaybackSession?.let { updatedPlaybackSession ->
              currentPlaybackSession = updatedPlaybackSession
            }

            Handler(Looper.getMainLooper()).post {
              seekPlayer(playbackSession.currentTimeMs)
              // Should already be playing
              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              currentPlaybackSession?.let { mediaProgressSyncer.play(it) }
              clientEventEmitter?.onPlayingUpdate(true)
            }
          } else {
            Handler(Looper.getMainLooper()).post {
              if (seekBackTime > 0L) {
                seekBackward(seekBackTime)
              }

              // Should already be playing
              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
                mediaProgressSyncer.play(playbackSession)
              }
              clientEventEmitter?.onPlayingUpdate(true)
            }
          }
        }
      } else {
        // Streaming from server so check if playback session still exists on server
        DLog.d(
                tag,
                "checkCurrentSessionProgress: Checking if playback session ${playbackSession.id} for server stream is still available"
        )
        apiHandler.getPlaybackSession(playbackSession.id) {
          if (it == null) {
            DLog.d(
                    tag,
                    "checkCurrentSessionProgress: Playback session does not exist on server - start new playback session"
            )

            Handler(Looper.getMainLooper()).post {
              currentPlayer.pause()
              startNewPlaybackSession()
            }
          } else {
            DLog.d(tag, "checkCurrentSessionProgress: Playback session still available on server")
            Handler(Looper.getMainLooper()).post {
              if (seekBackTime > 0L) {
                seekBackward(seekBackTime)
              }

              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
                mediaProgressSyncer.play(playbackSession)
              }

              clientEventEmitter?.onPlayingUpdate(true)
            }
          }
        }
      }
    }
    return false
  }

  /**
   * [restartIfEnded]: replay an ended item instead of moving on in the queue. [nothingToRestore]: what a Play with
   * nothing prepared and no last session to restore does instead.
   */
  fun play(restartIfEnded: Boolean = false, nothingToRestore: (() -> Unit)? = null) {
    soundsBeforeOwnPause = null
    if (awaiting.isAwaiting) {
      // The user's Play may make the service foreground (from the app, or a media button that already did): the wait
      // keeps that, so its item may start later from the background
      holdForegroundForWait()
      if (startRefusedNoticeShown) {
        // The wait goes on as any other (the server's return starts it again)
        startRefusedNoticeShown = false
        val download = awaiting.blockedItem?.takeIf { refusedLocalStart && it == playlistQueue.getOrNull(playlistQueueIndex) }
        refusedLocalStart = false
        if (download != null) {
          // A download needs no server: it starts again from the queue
          DLog.i(tag, "Play after a refused start - starting the download of ${download.libraryItemId} again")
          awaiting.cancel(CancelReason.OTHER_ITEM_STARTED)
          // Shown until its session replaces it, as for a resume
          awaitingPresentation.resuming()
          resumingTicket = startQueueItem(download, true)
          return
        }
        refreshNowPlaying(awaitingDisplay)
      }
      // The player has nothing to play while waiting: start again now if the server is back, else probe it. Before the
      // restore below: a queue may wait with no session, and the last session is not what it waits on
      useSavedServerForWait()
      val action = awaiting.onUserPlay(ServerReachability.state.value, readyServer(), streamPermission())
      // A Play renews a stale wait without changing its intent: it is kept awake again
      keepAwakeForWait()
      if (action == null) ServerReachability.retryNow() else perform(action)
      return
    }
    if (awaitingPresentation.isResuming) {
      // The awaited item is starting: Play is for it, not for the session still open under its title
      startGate.play()
      if (isAdvancing) playRequestDuringAdvance = true
      return
    }
    if (currentPlaybackSession == null) {
      // Widget/headset/notification/system Play reached a service with nothing prepared
      // (service or process was recreated). Rebuild the last session instead of no-op'ing.
      DLog.marker("Playback restoration requested")
      DLog.i(RESTORE_TAG, "Play received with no prepared session - attempting restore")
      if (!restoreLastPlaybackSession(true)) nothingToRestore?.invoke() ?: onMediaButtonHandled()
      return
    }
    DLog.i(RESTORE_TAG, "Play received - using existing player/session ${currentPlaybackSession?.mediaItemId}")
    if (currentPlayer.isPlaying) {
      DLog.d(tag, "Already playing")
      return
    }
    if (isEndingCurrent && restartIfEnded) {
      stayOnEnding = true
    } else if (isEndingCurrent) {
      DLog.d(tag, "Play received during the last sync of an item left for good")
      playRequestDuringEnding = true
      return
    }
    if (isAdvancing && !restartIfEnded) {
      // Also for an item left before its end (endCurrentItem): Play is for the next one
      DLog.d(tag, "Play received while the next item is being prepared")
      playRequestDuringAdvance = true
      startGate.play()
      return
    }
    if (currentPlayer.playbackState == Player.STATE_ENDED) {
      if (restartIfEnded) {
        // Choosing the ended episode again replays it, whatever is queued after it
        if (isAdvancing) restoreAdvanceOrigin()
        cancelQueueAdvance()
        seekPlayer(0L)
      } else if (hasQueuedNext()) {
        // The queue stopped here (cellular data, server, sleep timer): Play moves on
        advancePlaylistQueue()
        if (isAdvancing) playRequestDuringAdvance = true
        return
      } else if (currentPlaybackSession?.isPodcastEpisode == true) {
        seekPlayer(0L)
      }
    }
    currentPlayer.volume = 1F
    currentPlayer.play()
  }

  /**
   * Rebuilds the last playback session (identity from DeviceData.lastPlaybackSession, position from
   * local/server progress, rate from saved user settings, queue from PlaybackRestoreStore).
   * Only runs for an explicit play command; never at app launch.
   * @return true if a restore was started
   */
  fun restoreLastPlaybackSession(playWhenReady: Boolean): Boolean {
    if (isRestoringPlayback) {
      DLog.i(RESTORE_TAG, "Restore already in progress")
      return true
    }
    val saved = DeviceManager.deviceData.lastPlaybackSession
    if (saved == null || !PlaybackRestoreStore.isResumable(this)) {
      DLog.i(RESTORE_TAG, "Nothing to restore (hasLastSession=${saved != null}, resumable=${PlaybackRestoreStore.isResumable(this)})")
      return false
    }

    isRestoringPlayback = true
    val playbackRate = mediaManager.getSavedPlaybackRate()
    DLog.i(RESTORE_TAG, "Restoring ${if (saved.isLocal) "downloaded" else "streamed"} item ${saved.mediaItemId} | rate=$playbackRate")

    // A stream downloaded since plays the copy; a copy that is gone is not streamed instead. Read off the main thread
    startScope.launch {
      val resolved = withContext(Dispatchers.IO) { sourceResolver().restoreSource(saved) }
      when (val source = if (resolved is PlaybackSource.Local) pinLocal(resolved, Any()) else resolved) {
        is PlaybackSource.NotFound -> failRestore("downloaded item no longer exists (${source.message})", permanent = true)
        is PlaybackSource.LocalBroken -> failRestore("downloaded item has no playable files", permanent = true)
        is PlaybackSource.StorageUnavailable -> failRestore("sd card not available", permanent = false)
        is PlaybackSource.Local -> {
          val session = source.item.getPlaybackSession(source.episode, getDeviceInfo(), localStartTime(source.item, source.episode))
          finishRestore(session, playWhenReady, playbackRate)
        }
        is PlaybackSource.Stream -> restoreStream(saved, source, playWhenReady, playbackRate)
      }
    }
    return true
  }

  private fun restoreStream(saved: PlaybackSession, stream: PlaybackSource.Stream, playWhenReady: Boolean, playbackRate: Float) {
    val config = DeviceManager.getServerConnectionConfig(saved.serverConnectionConfigId)
    val libraryItemId = stream.libraryItemId
    if (config == null || libraryItemId.isEmpty()) {
      failRestore("server connection for streamed item no longer saved", permanent = true)
      return
    }
    val activeConfigId = DeviceManager.serverConnectionConfig?.id ?: DeviceManager.deviceData.lastServerConnectionConfigId
    if (activeConfigId != config.id) {
      failRestore("streamed item belongs to a server that is not the current one", permanent = false)
      return
    }
    if (!DeviceManager.checkConnectivity(this)) {
      failRestore("no network for streamed item", permanent = false)
      return
    }
    val connectivityManager = getSystemService(ConnectivityManager::class.java)
    val streamingSetting = deviceSettings.streamingUsingCellular
    if (connectivityManager?.isActiveNetworkMetered == true && streamingSetting != StreamingUsingCellularSetting.ALWAYS) {
      failRestore("streaming on cellular is not allowed without confirmation ($streamingSetting)", permanent = false)
      return
    }
    if (DeviceManager.serverConnectionConfig == null) {
      DLog.i(RESTORE_TAG, "Using saved server connection for restore")
      DeviceManager.serverConnectionConfig = config
      ActiveServer.remember(config.id)
    }

    // A new server session returns the server's current progress for this item
    apiHandler.playLibraryItem(libraryItemId, stream.episodeId, getPlayItemRequestPayload(false)) { session ->
      startScope.launch {
        if (session == null) {
          failRestore("server did not return a playback session", permanent = false)
        } else {
          applyStreamStart(session, null)
          finishRestore(session, playWhenReady, playbackRate)
        }
      }
    }
  }

  private fun finishRestore(session: PlaybackSession, playWhenReady: Boolean, playbackRate: Float) {
    isRestoringPlayback = false
    if (isServiceDestroyed || serviceStopper.isStopPending) {
      // Preparing here would start a new service instance that nothing makes foreground
      DLog.w(RESTORE_TAG, "Service destroyed or stopping before restore finished - dropping")
      return
    }
    if (currentPlaybackSession != null) {
      DLog.i(RESTORE_TAG, "Another session started while restoring - keeping it")
      return
    }

    val savedQueue = PlaybackRestoreStore.loadQueue(this)
    if (PlaybackRestoreStore.queueForRestoredItem(savedQueue, session) != null) {
      playlistQueue = savedQueue.items
      playlistQueueIndex = savedQueue.index
      DLog.i(RESTORE_TAG, "Queue restored (${savedQueue.items.size} items, index ${savedQueue.index})")
    } else if (savedQueue.items.isNotEmpty()) {
      DLog.i(RESTORE_TAG, "Saved queue does not match restored item - not restoring queue")
    }

    DLog.i(RESTORE_TAG, "Session rebuilt for ${session.mediaItemId} | position=${session.currentTime}s | rate=$playbackRate | playWhenReady=$playWhenReady")
    preparePlayer(session, playWhenReady, playbackRate)
  }

  private fun failRestore(reason: String, permanent: Boolean) {
    isRestoringPlayback = false
    DLog.w(RESTORE_TAG, "Restore failed: $reason (permanent=$permanent)")
    if (permanent) {
      PlaybackRestoreStore.setResumable(this, false)
      DeviceManager.widgetUpdater?.onPlayerClosed()
    }
    onMediaButtonHandled()
  }

  // The player never started, so it reports no change: a UI already showing Play as pressed has to be told
  private fun pauseAdvance() {
    val wasPending = isPlayPending()
    playRequestDuringAdvance = false
    if (isEndingCurrent) playRequestDuringEnding = false
    if (wasPending) clientEventEmitter?.onPlayingUpdate(false)
  }

  fun pause() {
    pauseAdvance()
    onPauseRequested()
    currentPlayer.pause()
  }

  /** Play was pressed while the next item loads: nothing sounds yet, but a toggle now means Pause. */
  fun isPlayPending() = isAdvancing && playRequestDuringAdvance == true || isEndingCurrent && playRequestDuringEnding == true

  fun playPause(): Boolean {
    return if (currentPlayer.isPlaying || isPlayPending()) {
      pause()
      false
    } else {
      play()
      // Not if the queue stayed where it stopped: the player would otherwise show as playing
      currentPlayer.playbackState != Player.STATE_ENDED || isAdvancing || !hasQueuedNext()
    }
  }

  fun seekPlayer(time: Long) {
    // Seeking in the ended item means staying with it: a late answer must not replace it
    if (isAdvancing) {
      restoreAdvanceOrigin()
      cancelQueueAdvance()
      clientEventEmitter?.onQueueAdvanceStopped("seek")
    }
    var timeToSeek = time
    DLog.d(tag, "seekPlayer mediaCount = ${currentPlayer.mediaItemCount} | $timeToSeek")
    if (timeToSeek < 0) {
      DLog.w(tag, "seekPlayer invalid time $timeToSeek - setting to 0")
      timeToSeek = 0L
    } else if (timeToSeek >= getDuration()) {
      DLog.w(tag, "seekPlayer invalid time $timeToSeek - setting to MAX - 2000")
      timeToSeek = (getDuration() - 2000L).coerceAtLeast(0L)
    }
    if (awaiting.isAwaiting) awaiting.onUserSeek(timeToSeek / 1000.0)

    if (currentPlayer.mediaItemCount > 1) {
      currentPlaybackSession?.currentTime = timeToSeek / 1000.0
      val newWindowIndex = currentPlaybackSession?.getCurrentTrackIndex() ?: 0
      val newTimeOffset = currentPlaybackSession?.getCurrentTrackTimeMs() ?: 0
      DLog.d(tag, "seekPlayer seekTo $newWindowIndex | $newTimeOffset")
      currentPlayer.seekTo(newWindowIndex, newTimeOffset)
    } else {
      currentPlayer.seekTo(timeToSeek)
    }
  }

  fun skipToPrevious() {
    navigateExternal(false)
  }

  fun skipToNext() {
    navigateExternal(true)
  }

  private fun navigateExternal(forward: Boolean, mode: String? = deviceSettings.externalMediaNavigation) {
    val session = currentPlaybackSession ?: return
    if (!this::currentPlayer.isInitialized || currentPlayer.mediaItemCount == 0) return
    val target = ExternalNavigation.target(mode, forward, session, getCurrentTime(),
      currentPlayer.currentMediaItemIndex, currentPlayer.mediaItemCount,
      listeningToMediaMs(deviceSettings.jumpForwardTimeMs), listeningToMediaMs(deviceSettings.jumpBackwardsTimeMs)) ?: return
    DLog.d(tag, "External navigation mode=${ExternalNavigation.normalize(mode)} forward=$forward target=$target")
    // Use the established absolute-time seek, including its multi-file mapping and progress callbacks.
    // Never use seekToNext(): at the end it can leave the current book/episode.
    seekPlayer(target)
  }

  fun jumpForward() {
    navigateExternal(true, "time")
  }

  fun jumpBackward() {
    navigateExternal(false, "time")
  }

  /** Notification FF/RW must use current settings, rather than the increments captured at player creation. */
  internal fun notificationControls(player: Player): Player = object : ForwardingPlayer(player) {
    // While an item is awaited its notification shows it: the keys must not move or play the open session
    override fun seekForward() { if (awaitingDisplay == null) jumpForward() }
    override fun seekBack() { if (awaitingDisplay == null) jumpBackward() }
    override fun play() = this@PlayerNotificationService.play()
    // The notification rewinds an ended item before Play, which would replay it instead of moving on
    override fun seekToDefaultPosition() {
      if (awaitingDisplay == null && (playbackState != Player.STATE_ENDED || !(isAdvancing || hasQueuedNext()))) super.seekToDefaultPosition()
    }
    override fun getSeekForwardIncrement(): Long = deviceSettings.jumpForwardTimeMs
    override fun getSeekBackIncrement(): Long = deviceSettings.jumpBackwardsTimeMs
  }

  /** Book milliseconds for a user step given in listening time, at the current playback speed. */
  fun listeningToMediaMs(ms: Long): Long {
    if (!this::currentPlayer.isInitialized) return ms
    return ExternalNavigation.scaleStep(ms, currentPlayer.playbackParameters.speed)
  }

  fun seekForward(amount: Long) {
    seekPlayer(getCurrentTime() + amount)
  }

  fun seekBackward(amount: Long) {
    seekPlayer(getCurrentTime() - amount)
  }

  fun setPlaybackSpeed(speed: Float) {
    mediaManager.userSettingsPlaybackRate = speed
    // The next playlist item starts at this speed, not the one this item was prepared with
    initialPlaybackRate = speed
    currentPlayer.setPlaybackSpeed(speed)
    // The widget's elapsed and remaining times are drawn at this speed
    DeviceManager.widgetUpdater?.onPlayerChanged(this)

    // Refresh Android Auto actions
    mediaProgressSyncer.currentPlaybackSession?.let { setMediaSessionConnectorCustomActions(it) }
  }

  /** [onFinalSync] runs once the last progress sync of the closed session has completed (or was not needed). */
  fun closePlayback(calledOnError: Boolean? = false, onFinalSync: (() -> Unit)? = null) {
    if (awaiting.isAwaiting) stopAwaiting(CancelReason.CLOSED) else awaitingPresentation.end()
    startGate.invalidate()
    soundsBeforeOwnPause = null
    playlistQueue = emptyList()
    playlistQueueIndex = -1
    pinOwner = null
    if (LocalItemLocks.clearPlaybackPin()) StorageMoveService.requestReconcile(this)
    DLog.d(tag, "closePlayback")
    val config = DeviceManager.serverConnectionConfig

    val isLocal = mediaProgressSyncer.currentIsLocal
    val currentSessionId = mediaProgressSyncer.currentSessionId
    val syncPending = mediaProgressSyncer.listeningTimerRunning
    if (syncPending) {
      DLog.i(tag, "About to close playback so stopping media progress syncer first")

      mediaProgressSyncer.stop(
              calledOnError == false
      ) { // If closing on error then do not sync progress (causes exception)
        DLog.d(tag, "Media Progress syncer stopped")
        onFinalSync?.invoke()
        // If not local session then close on server
        if (!isLocal && currentSessionId != "") {
          apiHandler.closePlaybackSession(currentSessionId, config) {
            DLog.d(tag, "Closed playback session $currentSessionId")
          }
        }
      }
    } else {
      // If not local session then close on server
      if (!isLocal && currentSessionId != "") {
        apiHandler.closePlaybackSession(currentSessionId, config) {
          DLog.d(tag, "Closed playback session $currentSessionId")
        }
      }
    }

    try {
      currentPlayer.stop()
      currentPlayer.clearMediaItems()
    } catch (e: Exception) {
      DLog.e(tag, "Exception clearing exoplayer $e")
    }

    currentPlaybackSession = null
    dropWaitNotice()
    mediaProgressSyncer.reset()
    clientEventEmitter?.onPlaybackClosed()

    // An explicit close (or fatal playback error) must not be revived by a later widget/headset Play
    PlaybackRestoreStore.setResumable(this, false)

    PlayerListener.lastPauseTime = 0
    isClosed = true
    DeviceManager.widgetUpdater?.onPlayerClosed()
    stopForeground(Service.STOP_FOREGROUND_REMOVE)
    stopSelf()
    if (!syncPending) onFinalSync?.invoke()
  }

  fun sendClientMetadata(playerState: PlayerState) {
    val duration = currentPlaybackSession?.getTotalDuration() ?: 0.0
    clientEventEmitter?.onMetadata(PlaybackMetadata(duration, getCurrentTimeSeconds(), playerState))
  }

  fun getMediaPlayer(): String {
    return if (currentPlayer == castPlayer) PLAYER_CAST else PLAYER_EXO
  }

  @SuppressLint("HardwareIds")
  fun getDeviceInfo(): DeviceInfo {
    /* EXAMPLE
     manufacturer: Google
     model: Pixel 6
     brand: google
     sdkVersion: 32
     appVersion: 0.9.46-beta
    */
    val deviceId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
    return DeviceInfo(
            deviceId,
            Build.MANUFACTURER,
            Build.MODEL,
            Build.VERSION.SDK_INT,
            BuildConfig.VERSION_NAME
    )
  }

  private val deviceSettings
    get() = DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default()

  fun getPlayItemRequestPayload(forceTranscode: Boolean): PlayItemRequestPayload {
    return PlayItemRequestPayload(
            getMediaPlayer(),
            !forceTranscode,
            forceTranscode,
            getDeviceInfo()
    )
  }

  fun getContext(): Context {
    return ctx
  }

  fun alertSyncFailing() {
    clientEventEmitter?.onProgressSyncFailing()
  }

  fun alertSyncSuccess() {
    clientEventEmitter?.onProgressSyncSuccess()
  }

  //
  // MEDIA BROWSER STUFF (ANDROID AUTO)
  //
  private val VALID_MEDIA_BROWSERS =
          mutableListOf(
                  "app.absplus.android",
                  "app.absplus.android.debug",
                  "app.absplus.android.contributor",
                  ANDROID_AUTO_PKG_NAME,
                  ANDROID_AUTO_SIMULATOR_PKG_NAME,
                  ANDROID_WEARABLE_PKG_NAME,
                  ANDROID_GSEARCH_PKG_NAME,
                  ANDROID_AUTOMOTIVE_PKG_NAME
          )

  private val AUTO_MEDIA_ROOT = "/"
  private val MAX_GRANTED_AUTO_ICONS = 2_000
  private val PLAYBACK_ERROR_SHOWN_MS = 5_000L
  private val LIBRARIES_ROOT = "__LIBRARIES__"
  private val RECENTLY_ROOT = "__RECENTLY__"
  private val DOWNLOADS_ROOT = "__DOWNLOADS__"
  private val CONTINUE_ROOT = "__CONTINUE__"
  @Volatile private lateinit var browseTree: BrowseTree
  private val browseTreeInitListeners = mutableListOf<() -> Unit>()

  private fun waitForBrowseTree(cb: () -> Unit)
  {
    val ready = synchronized(browseTreeInitListeners) {
      this::browseTree.isInitialized.also { if (!it) browseTreeInitListeners += cb }
    }
    if (ready) cb()
  }

  private fun onBrowseTreeInitialized()
  {
    // Called after browseTree is assigned for the first time
    val listeners = synchronized(browseTreeInitListeners) { browseTreeInitListeners.toList().also { browseTreeInitListeners.clear() } }
    listeners.forEach { it.invoke() }
  }

  /**
   * The Android Auto tree: Continue and the libraries from the replica snapshot, then the server's libraries the
   * replica lacks. Before the server load it offers only what [servableWithoutServer] serves: the reconciled libraries,
   * and Continue once one is; without a snapshot that is Downloads only.
   */
  internal fun buildAutoTree(snapshot: AutoSnapshot?): BrowseTree {
    val manager = if (this::mediaManager.isInitialized) mediaManager else null
    val ready = snapshot?.readyLibraryIds.orEmpty()
    val fromReplica = snapshot?.libraries.orEmpty().filter { firstLoadDone || it.id in ready }
    val ids = fromReplica.mapTo(HashSet()) { it.id }
    val libraries = fromReplica + manager?.serverLibraries.orEmpty().filter { it.id !in ids }
    val continueItems = when {
      firstLoadDone -> manager?.continueItems(snapshot) ?: snapshot?.continueItems.orEmpty()
      ready.isNotEmpty() -> snapshot?.continueItems.orEmpty()
      else -> emptyList()
    }
    val recentsLoaded = ready.isNotEmpty() || manager?.allLibraryPersonalizationsDone == true
    return BrowseTree(this, continueItems, libraries, recentsLoaded)
  }

  /** The Android Auto root answered at once: what [buildAutoTree] has without waiting for the server load. */
  internal fun provisionalAutoRootItems(snapshot: AutoSnapshot? = null): MutableList<MediaBrowserCompat.MediaItem> =
    buildAutoTree(snapshot)[AUTO_MEDIA_ROOT].orEmpty().map { item ->
      MediaBrowserCompat.MediaItem(item.description, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE)
    }.toMutableList()

  /**
   * What a media browser ([requester]) gets for a node or a search: playable items it cannot stream now are marked,
   * and it may read the `content://` icons.
   */
  private fun autoAnswer(items: List<MediaBrowserCompat.MediaItem>?, requester: String?): MutableList<MediaBrowserCompat.MediaItem>? {
    if (items == null) return null
    val state = ServerReachability.state.value
    val label = getString(R.string.not_available_offline)
    grantAutoIcons(items, requester)
    return items.map { withOfflineMark(it, state, label) }.toMutableList()
  }

  // A grant lasts beyond this process's requests: each icon is granted once
  private val grantedAutoIcons: MutableSet<String> = Collections.synchronizedSet(Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>() {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > MAX_GRANTED_AUTO_ICONS
  }))
  private val autoGrantFailures: MutableSet<String> = Collections.synchronizedSet(HashSet())

  /** A browser reads a cached cover or a download's cover (`content://`) only with a grant; Auto's hosts get them too. */
  private fun grantAutoIcons(items: List<MediaBrowserCompat.MediaItem>, requester: String?) {
    val packages = (AUTO_HOST_PACKAGES + listOfNotNull(requester)).distinct()
    items.mapNotNull { it.description.iconUri }.filter { it.scheme == "content" }.forEach { uri ->
      packages.filter { grantedAutoIcons.add("$it|$uri") }.forEach { pkg ->
        try {
          grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
          // A host that is not installed fails every time: logged once
          if (autoGrantFailures.add(pkg)) DLog.e(tag, "Grant uri permission to $pkg error $e")
        }
      }
    }
  }

  // Only valid inside a browse call (onLoadChildren, onSearch)
  private fun browserPackage(): String? = try {
    currentBrowserInfo.packageName
  } catch (e: IllegalStateException) {
    null
  }

  /** A request of Android Auto keeps the catalog reconciling while it is in use. */
  private fun noteAutoActivity(packageName: String?) {
    if (opensReconcileLease(packageName)) SyncRuntime.onAutoActivity()
  }

  /** Android Auto's open lists follow the data, the server's state and the active server ([AutoRefresh]). */
  private fun startAutoRefresh() {
    if (!autoRefreshStarted.compareAndSet(false, true)) return
    // From MediaManager's own subscription, after it marked the snapshot stale
    mediaManager.onDataChange = { notifyAuto(autoRefresh.onData(it)) }
    autoIOScope.launch { ServerReachability.state.collect { notifyAuto(autoRefresh.onServerState(it)) } }
    autoIOScope.launch { SyncRuntime.localCopyReady.collect { notifyAuto(autoRefresh.onLocalCopy()) } }
    autoIOScope.launch {
      var previous = ServerReachability.serverConfigId.value
      ServerReachability.serverConfigId.collect { id ->
        if (id != previous) {
          mediaManager.dropServerLibraries()
          forceReloadingAndroidAuto = true
          notifyAuto(autoRefresh.onServerSwitched())
        }
        previous = id
      }
    }
  }

  private fun notifyAuto(ids: Set<String>) {
    sendAutoNotifications(ids)
    // Changes held back by their interval go out on a 1 s tick, which runs only while there are some
    synchronized(autoRefresh) {
      if (!autoRefresh.hasPending || autoRefreshTicker != null) return
      autoRefreshTicker = autoIOScope.launch {
        var ticking = true
        while (ticking) {
          delay(1_000)
          val due = synchronized(autoRefresh) {
            autoRefresh.due().also { if (!autoRefresh.hasPending) { autoRefreshTicker = null; ticking = false } }
          }
          sendAutoNotifications(due)
        }
      }
    }
  }

  private fun sendAutoNotifications(ids: Set<String>) {
    if (ids.isEmpty()) return
    autoIOScope.launch {
      // A deep node takes the current snapshot without waiting: it must already know the change
      mediaManager.refreshSnapshot()
      ids.forEach { notifyChildrenChanged(it) }
    }
  }

  /** Called by [autoRootLoader] on the load's thread once the server checks and libraries have finished. */
  private fun onAndroidAutoItemsLoaded() {
    AbsLogger.info(tag, "onLoadChildren: Loaded Android Auto data, initializing browseTree")
    firstLoadDone = true
    browseTree = buildAutoTree(mediaManager.snapshot)
    onBrowseTreeInitialized()
    if (mediaManager.serverLibraries.isNotEmpty()) {
      AbsLogger.info(tag, "onLoadChildren: Android Auto fetching personalized data for all libraries")
      mediaManager.populatePersonalizedDataForAllLibraries {
        AbsLogger.info(tag, "onLoadChildren: Android Auto loaded personalized data for all libraries")
        notifyChildrenChanged("/")
      }

      AbsLogger.info(tag, "onLoadChildren: Android Auto fetching in progress items")
      mediaManager.initializeInProgressItems {
        AbsLogger.info(tag, "onLoadChildren: Android Auto loaded in progress items")
        notifyChildrenChanged("/")
      }
    }
  }

  private val autoRootLoader = AutoRootLoader(
    load = { onDone -> mediaManager.loadAndroidAutoItems(onDone) },
    onLoaded = { onAndroidAutoItemsLoaded() },
    notifyRootChanged = { notifyChildrenChanged(AUTO_MEDIA_ROOT) }
  )

  // Only allowing android auto or similar to access media browser service
  //  normal loading of audiobooks is handled in webview (not natively)
  private fun isValid(packageName: String, uid: Int): Boolean {
    DLog.d(tag, "onGetRoot: Checking package $packageName with uid $uid")
    if (!VALID_MEDIA_BROWSERS.contains(packageName)) {
      DLog.d(tag, "onGetRoot: package $packageName not valid for the media browser service")
      return false
    }
    return true
  }

  override fun onGetRoot(
          clientPackageName: String,
          clientUid: Int,
          rootHints: Bundle?
  ): BrowserRoot? {
    // Verify that the specified package is allowed to access your content
    return if (!isValid(clientPackageName, clientUid)) {
      // No further calls will be made to other media browsing methods.
      null
    } else {
      AbsLogger.info(tag, "onGetRoot: clientPackageName: $clientPackageName, clientUid: $clientUid")
      isStarted = true

      // Reset cache if no longer connected to server or server changed
      if (mediaManager.checkResetServerItems()) {
        AbsLogger.info(tag, "onGetRoot: Reset Android Auto server items cache (${DeviceManager.serverConnectionConfigString})")
        forceReloadingAndroidAuto = true
      }

      isAndroidAuto = true
      noteAutoActivity(clientPackageName)
      startAutoRefresh()
      autoIOScope.launch { mediaManager.refreshSnapshot() }

      val extras = Bundle()
      extras.putBoolean(MediaConstants.BROWSER_SERVICE_EXTRAS_KEY_SEARCH_SUPPORTED, true)
      extras.putInt(
              MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
              MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
      )
      extras.putInt(
              MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
              MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
      )

      BrowserRoot(AUTO_MEDIA_ROOT, extras)
    }
  }

  override fun onLoadChildren(
          parentMediaId: String,
          result: Result<MutableList<MediaBrowserCompat.MediaItem>>
  ) {
    AbsLogger.info(tag, "onLoadChildren: parentMediaId: $parentMediaId (${DeviceManager.serverConnectionConfigString})")

    result.detach()
    val requester = browserPackage()
    noteAutoActivity(requester)
    autoIOScope.launch { loadAutoChildren(parentMediaId, result, requester) }
  }

  private suspend fun loadAutoChildren(parentMediaId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>, requester: String?) {
    autoRefresh.served(parentMediaId)
    val send = { items: List<MediaBrowserCompat.MediaItem>? -> result.sendResult(autoAnswer(items, requester)) }
    // The root and Continue wait for a stale snapshot; a deep node takes the current one of the same server (after a
    // restart the host may ask a deep node first, which then waits for the first one)
    val snap = if (parentMediaId == AUTO_MEDIA_ROOT || parentMediaId == CONTINUE_ROOT) mediaManager.refreshSnapshot() else mediaManager.snapshotForNode()
    // Prevent crashing if app is restarted while browsing (nodes the replica or the device can answer are served)
    if (!servableWithoutServer(parentMediaId, snap?.readyLibraryIds.orEmpty()) && !firstLoadDone) {
      send(null)
      return
    }

    if (parentMediaId == DOWNLOADS_ROOT) { // Load downloads
      val localBooks = DeviceManager.dbManager.getLocalLibraryItems("book")
      val localPodcasts = DeviceManager.dbManager.getLocalLibraryItems("podcast")
      val localBrowseItems: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()

      localBooks.forEach { localLibraryItem ->
        if (localLibraryItem.media.getAudioTracks().isNotEmpty()) {
          val progress = DeviceManager.dbManager.getLocalMediaProgress(localLibraryItem.id)
          val description = localLibraryItem.getMediaDescription(progress, ctx)

          localBrowseItems +=
                  MediaBrowserCompat.MediaItem(
                          description,
                          MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                  )
        }
      }

      localPodcasts.forEach { localLibraryItem ->
        val mediaDescription = localLibraryItem.getMediaDescription(null, ctx)
        localBrowseItems +=
                MediaBrowserCompat.MediaItem(
                        mediaDescription,
                        MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                )
      }

      send(localBrowseItems)
    } else if (parentMediaId == CONTINUE_ROOT) {
      val localBrowseItems: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
      val continueItems = mediaManager.continueItems(snap)
      prefetchAutoCovers(continueItems.map { it.libraryItemWrapper })
      continueItems.forEach { itemInProgress ->
        val progress: MediaProgressWrapper?
        val mediaDescription: MediaDescriptionCompat
        if (itemInProgress.episode != null) {
          progress = if (itemInProgress.isLocal) {
            DeviceManager.dbManager.getLocalMediaProgress("${itemInProgress.libraryItemWrapper.id}-${itemInProgress.episode.id}")
          } else {
            mediaManager.progressOf(itemInProgress.libraryItemWrapper.id, itemInProgress.episode.id)
          }
          mediaDescription = itemInProgress.episode.getMediaDescription(itemInProgress.libraryItemWrapper, progress, ctx)
        } else {
          progress = if (itemInProgress.isLocal) {
            DeviceManager.dbManager.getLocalMediaProgress(itemInProgress.libraryItemWrapper.id)
          } else {
            mediaManager.progressOf(itemInProgress.libraryItemWrapper.id, null)
          }
          mediaDescription = itemInProgress.libraryItemWrapper.getMediaDescription(progress, ctx)
        }
        localBrowseItems +=
                MediaBrowserCompat.MediaItem(
                        mediaDescription,
                        MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                )
      }
      send(localBrowseItems)
    } else if (parentMediaId == AUTO_MEDIA_ROOT) {
      // The root comes from the replica at once; the server load (stream, never reconciled libraries) runs behind it
      // and refreshes the root through notifyChildrenChanged("/") when it finishes; a load already running is reused
      val needsLoad = !this::browseTree.isInitialized || forceReloadingAndroidAuto || autoRootLoader.isLoading
      browseTree = buildAutoTree(snap)
      onBrowseTreeInitialized()
      send(browseTree[parentMediaId]?.map { item ->
        MediaBrowserCompat.MediaItem(item.description, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE)
      }?.toMutableList())
      if (needsLoad) {
        forceReloadingAndroidAuto = false
        AbsLogger.info(tag, "onLoadChildren: Loading Android Auto items (replica root sent)")
        autoRootLoader.reload()
      }
    } else if (parentMediaId == LIBRARIES_ROOT || parentMediaId == RECENTLY_ROOT)
    {
      if (!this::browseTree.isInitialized)
      {
        browseTree = buildAutoTree(snap)
        onBrowseTreeInitialized()
      }

      waitForBrowseTree {
        val children = browseTree[parentMediaId]?.map { item ->
          DLog.d(tag, "[MENU: $parentMediaId] Showing list item ${item.description.title}")
          MediaBrowserCompat.MediaItem(
            item.description,
            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
          )
        }
        send(children as MutableList<MediaBrowserCompat.MediaItem>?)
      }
    } else if (mediaManager.getIsLibrary(parentMediaId)) { // Load library items for library
      DLog.d(tag, "Loading items for library $parentMediaId")
      val selectedLibrary = mediaManager.getLibrary(parentMediaId)
      if (selectedLibrary?.mediaType == "podcast") { // Podcasts are browseable
        mediaManager.loadLibraryPodcasts(parentMediaId) { libraryItems ->
          prefetchAutoCovers(libraryItems)
          val children =
                  libraryItems?.map { libraryItem ->
                    val mediaDescription = libraryItem.getMediaDescription(null, ctx)
                    MediaBrowserCompat.MediaItem(
                            mediaDescription,
                            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                    )
                  }
          send(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else {
        val children =
                mutableListOf(
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Authors")
                                        .setMediaId("__LIBRARY__${parentMediaId}__AUTHORS")
                                        .setIconUri(getUriToAbsIconDrawable(ctx, "authors"))
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        ),
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Series")
                                        .setMediaId("__LIBRARY__${parentMediaId}__SERIES_LIST")
                                        .setIconUri(getUriToAbsIconDrawable(ctx, "columns"))
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        ),
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Collections")
                                        .setMediaId("__LIBRARY__${parentMediaId}__COLLECTIONS")
                                        .setIconUri(
                                                getUriToDrawable(
                                                        ctx,
                                                        R.drawable.md_book_multiple_outline
                                                )
                                        )
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                )
        if (mediaManager.getHasDiscovery(parentMediaId)) {
          children.add(
                  MediaBrowserCompat.MediaItem(
                          MediaDescriptionCompat.Builder()
                                  .setTitle("Discovery")
                                  .setMediaId("__LIBRARY__${parentMediaId}__DISCOVERY")
                                  .setIconUri(getUriToDrawable(ctx, R.drawable.md_telescope))
                                  .build(),
                          MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                  )
          )
        }
        send(children as MutableList<MediaBrowserCompat.MediaItem>?)
      }
    } else if (parentMediaId.startsWith(RECENTLY_ROOT)) {
      DLog.d(tag, "Browsing recently $parentMediaId")
      val mediaIdParts = parentMediaId.split("__")
      if (!mediaManager.getIsLibrary(mediaIdParts[2])) {
        DLog.d(tag, "${mediaIdParts[2]} is not library")
        send(null)
        return
      }
      DLog.d(tag, "Mediaparts: ${mediaIdParts.size} | $mediaIdParts")
      if (mediaIdParts.size == 3) {
        mediaManager.getLibraryRecentShelfs(mediaIdParts[2]) { availableShelfs ->
          DLog.d(tag, "Found ${availableShelfs.size} shelfs")
          val children: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
          for (shelf in availableShelfs) {
            if (shelf.type == "book") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Books")
                                      .setMediaId("${parentMediaId}__BOOK")
                                      .setIconUri(
                                              getUriToDrawable(
                                                      ctx,
                                                      R.drawable.md_book_open_blank_variant_outline
                                              )
                                      )
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "series") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Series")
                                      .setMediaId("${parentMediaId}__SERIES")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "columns"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "episode") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Episodes")
                                      .setMediaId("${parentMediaId}__EPISODE")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "microphone_2"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "podcast") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Podcast")
                                      .setMediaId("${parentMediaId}__PODCAST")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "podcast"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "authors") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Authors")
                                      .setMediaId("${parentMediaId}__AUTHORS")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "authors"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            }
          }
          send(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts.size == 4) {
        mediaManager.getLibraryRecentShelfByType(mediaIdParts[2], mediaIdParts[3]) { shelf ->
          if (shelf === null) {
            send(mutableListOf())
          } else {
            if (shelf.type == "book") {
              prefetchAutoCovers((shelf as LibraryShelfBookEntity).entities)
              val children =
                      shelf.entities?.map { libraryItem ->
                        val progress = mediaManager.progressOf(libraryItem.id, null)
                        val description =
                                libraryItem.getMediaDescription(progress, ctx, null, false)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                        )
                      }
              send(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "episode") {
              prefetchAutoCovers((shelf as LibraryShelfEpisodeEntity).entities)
              val episodesWithRecentEpisode =
                      shelf.entities?.filter { libraryItem ->
                        libraryItem.recentEpisode !== null
                      }
              val children =
                      episodesWithRecentEpisode?.map { libraryItem ->
                        val podcast = libraryItem.media as Podcast
                        val progress = mediaManager.progressOf(libraryItem.id, libraryItem.recentEpisode!!.id)

                        val description =
                                libraryItem.recentEpisode.getMediaDescription(
                                        libraryItem,
                                        progress,
                                        ctx
                                )
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                        )
                      }
              send(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "podcast") {
              prefetchAutoCovers((shelf as LibraryShelfPodcastEntity).entities)
              val children =
                      shelf.entities?.map { libraryItem ->
                        val mediaDescription = libraryItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                mediaDescription,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              send(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "series") {
              val children =
                      (shelf as LibraryShelfSeriesEntity).entities?.map { librarySeriesItem ->
                        val description = librarySeriesItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              send(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "authors") {
              val children =
                      (shelf as LibraryShelfAuthorEntity).entities?.map { authorItem ->
                        val description = authorItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              send(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else {
              send(mutableListOf())
            }
          }
        }
      }
    } else if (parentMediaId.startsWith("__LIBRARY__")) {
      DLog.d(tag, "Browsing library $parentMediaId")
      val mediaIdParts = parentMediaId.split("__")
      /*
       MediaIdParts for Library
       1: LIBRARY
       2: mediaId for library
       3: Browsing style (AUTHORS, AUTHOR, AUTHOR_SERIES, SERIES_LIST, SERIES, COLLECTION, COLLECTIONS, DISCOVERY)
       4:
         - Paging: SERIES_LIST, AUTHORS
         - SeriesId: SERIES
         - AuthorId: AUTHOR, AUTHOR_SERIES
         - CollectionId: COLLECTIONS
       5: SeriesId: AUTHOR_SERIES
      */
      if (!mediaManager.getIsLibrary(mediaIdParts[2])) {
        DLog.d(tag, "${mediaIdParts[2]} is not library")
        send(null)
        return
      }
      DLog.d(tag, "$mediaIdParts")
      if (mediaIdParts[3] == "SERIES_LIST" && mediaIdParts.size == 5) {
        DLog.d(tag, "Loading series from library ${mediaIdParts[2]} with paging ${mediaIdParts[4]}")
        mediaManager.loadLibrarySeriesWithAudio(mediaIdParts[2], mediaIdParts[4]) { seriesItems ->
          DLog.d(tag, "Received ${seriesItems.size} series")

          val seriesLetters =
                  seriesItems
                          .groupingBy { iwb ->
                            iwb.title.substring(0, mediaIdParts[4].length + 1).uppercase()
                          }
                          .eachCount()
          if (seriesItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping &&
                          seriesItems.size > 1 &&
                          seriesLetters.size > 1
          ) {
            val children =
                    seriesLetters.map { (seriesLetter, seriesCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(seriesLetter)
                                      .setMediaId("${parentMediaId}${seriesLetter.last()}")
                                      .setSubtitle("$seriesCount series")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            send(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    seriesItems.map { seriesItem ->
                      val description = seriesItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            send(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "SERIES_LIST") {
        DLog.d(tag, "Loading series from library ${mediaIdParts[2]}")
        mediaManager.loadLibrarySeriesWithAudio(mediaIdParts[2]) { seriesItems ->
          DLog.d(tag, "Received ${seriesItems.size} series")
          if (seriesItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping && seriesItems.size > 1
          ) {
            val seriesLetters =
                    seriesItems.groupingBy { iwb -> iwb.title.first().uppercaseChar() }.eachCount()
            val children =
                    seriesLetters.map { (seriesLetter, seriesCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(seriesLetter.toString())
                                      .setSubtitle("$seriesCount series")
                                      .setMediaId("${parentMediaId}__${seriesLetter}")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            send(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    seriesItems.map { seriesItem ->
                      val description = seriesItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            send(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "SERIES") {
        DLog.d(tag, "Loading items for serie ${mediaIdParts[4]} from library ${mediaIdParts[2]}")
        mediaManager.loadLibrarySeriesItemsWithAudio(mediaIdParts[2], mediaIdParts[4]) {
                libraryItems ->
          DLog.d(tag, "Received ${libraryItems.size} library items")
          prefetchAutoCovers(libraryItems)
          var items = libraryItems
          if (DeviceManager.deviceData.deviceSettings!!.androidAutoBrowseSeriesSequenceOrder ===
                          AndroidAutoBrowseSeriesSequenceOrderSetting.DESC
          ) {
            items = libraryItems.reversed()
          }
          val children =
                  items.map { libraryItem ->
                    val progress = mediaManager.progressOf(libraryItem.id, null)
                    val description = libraryItem.getMediaDescription(progress, ctx, null, true)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          send(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "AUTHORS" && mediaIdParts.size == 5) {
        DLog.d(tag, "Loading authors from library ${mediaIdParts[2]} with paging ${mediaIdParts[4]}")
        mediaManager.loadAuthorsWithBooks(mediaIdParts[2], mediaIdParts[4]) { authorItems ->
          DLog.d(tag, "Received ${authorItems.size} authors")

          val authorLetters =
                  authorItems
                          .groupingBy { iwb ->
                            iwb.name.substring(0, mediaIdParts[4].length + 1).uppercase()
                          }
                          .eachCount()
          if (authorItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping &&
                          authorItems.size > 1 &&
                          authorLetters.size > 1
          ) {
            val children =
                    authorLetters.map { (authorLetter, authorCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(authorLetter)
                                      .setMediaId("${parentMediaId}${authorLetter.last()}")
                                      .setSubtitle("$authorCount authors")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            send(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    authorItems.map { authorItem ->
                      val description = authorItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            send(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "AUTHORS") {
        DLog.d(tag, "Loading authors from library ${mediaIdParts[2]}")
        mediaManager.loadAuthorsWithBooks(mediaIdParts[2]) { authorItems ->
          DLog.d(tag, "Received ${authorItems.size} authors")
          if (authorItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping && authorItems.size > 1
          ) {
            val authorLetters =
                    authorItems.groupingBy { iwb -> iwb.name.first().uppercaseChar() }.eachCount()
            val children =
                    authorLetters.map { (authorLetter, authorCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(authorLetter.toString())
                                      .setSubtitle("$authorCount authors")
                                      .setMediaId("${parentMediaId}__${authorLetter}")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            send(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    authorItems.map { authorItem ->
                      val description = authorItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            send(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "AUTHOR") {
        mediaManager.loadAuthorBooksWithAudio(mediaIdParts[2], mediaIdParts[4]) { libraryItems ->
          prefetchAutoCovers(libraryItems)
          val children =
                  libraryItems.map { libraryItem ->
                    val progress = mediaManager.progressOf(libraryItem.id, null)
                    if (libraryItem.collapsedSeries != null) {
                      val description =
                              libraryItem.getMediaDescription(progress, ctx, mediaIdParts[4])
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    } else {
                      val description = libraryItem.getMediaDescription(progress, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                      )
                    }
                  }
          send(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "AUTHOR_SERIES") {
        mediaManager.loadAuthorSeriesBooksWithAudio(
                mediaIdParts[2],
                mediaIdParts[4],
                mediaIdParts[5]
        ) { libraryItems ->
          prefetchAutoCovers(libraryItems)
          var items = libraryItems
          if (DeviceManager.deviceData.deviceSettings!!.androidAutoBrowseSeriesSequenceOrder ===
                          AndroidAutoBrowseSeriesSequenceOrderSetting.DESC
          ) {
            items = libraryItems.reversed()
          }
          val children =
                  items.map { libraryItem ->
                    val progress = mediaManager.progressOf(libraryItem.id, null)
                    val description = libraryItem.getMediaDescription(progress, ctx, null, true)
                    if (libraryItem.collapsedSeries != null) {
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    } else {
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                      )
                    }
                  }
          send(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "COLLECTIONS") {
        DLog.d(tag, "Loading collections from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryCollectionsWithAudio(mediaIdParts[2]) { collectionItems ->
          DLog.d(tag, "Received ${collectionItems.size} collections")
          val children =
                  collectionItems.map { collectionItem ->
                    val description = collectionItem.getMediaDescription(null, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                    )
                  }
          send(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "COLLECTION") {
        DLog.d(tag, "Loading collection ${mediaIdParts[4]} books from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryCollectionBooksWithAudio(mediaIdParts[2], mediaIdParts[4]) {
                libraryItems ->
          DLog.d(tag, "Received ${libraryItems.size} collections")
          prefetchAutoCovers(libraryItems)
          val children =
                  libraryItems.map { libraryItem ->
                    val progress = mediaManager.progressOf(libraryItem.id, null)
                    val description = libraryItem.getMediaDescription(progress, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          send(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "DISCOVERY") {
        DLog.d(tag, "Loading discovery from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryDiscoveryBooksWithAudio(mediaIdParts[2]) { libraryItems ->
          DLog.d(tag, "Received ${libraryItems.size} libraryItems for discovery")
          prefetchAutoCovers(libraryItems)
          val children =
                  libraryItems.map { libraryItem ->
                    val progress = mediaManager.progressOf(libraryItem.id, null)
                    val description = libraryItem.getMediaDescription(progress, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          send(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else {
        send(null)
      }
    } else {
      DLog.d(tag, "Loading podcast episodes for podcast $parentMediaId")
      mediaManager.loadPodcastEpisodeMediaBrowserItems(parentMediaId, ctx) { send(it) }
    }
  }

  override fun onSearch(
          query: String,
          extras: Bundle?,
          result: Result<MutableList<MediaBrowserCompat.MediaItem>>
  ) {
    result.detach()
    val requester = browserPackage()
    noteAutoActivity(requester)
    autoIOScope.launch {
      // A reconcile or another server since the last search makes the cached results stale
      val snap = mediaManager.refreshSnapshot()
      val key = autoSearchCacheKey(query, snap?.serverConfigId, snap?.generation, firstLoadDone, DbManager.localLibraryItemsVersion)
      if (cachedSearch != key) {
        DLog.d(tag, "Search bundle: $extras")
        val found = mediaManager.searchAll(query)
        cachedSearchResults = listOf("book", "podcast", "series", "authors").flatMap { found[it].orEmpty() }.toMutableList()
        cachedSearch = key
      }
      result.sendResult(autoAnswer(cachedSearchResults, requester))
      DLog.d(tag, "onSearch: Done")
    }
  }

  //
  // SHAKE SENSOR
  //
  private fun initSensor() {
    // ShakeDetector initialization
    mSensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
    mAccelerometer = mSensorManager!!.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    mShakeDetector = ShakeDetector()
    mShakeDetector!!.setOnShakeListener(
            object : ShakeDetector.OnShakeListener {
              override fun onShake(count: Int) {
                DLog.d(tag, "PHONE SHAKE! $count")
                sleepTimerManager.handleShake()
              }
            }
    )
  }

  // Shake sensor used for sleep timer
  fun registerSensor() {
    if (isShakeSensorRegistered) {
      DLog.i(tag, "Shake sensor already registered")
      return
    }
    shakeSensorUnregisterTask?.cancel()

    DLog.d(tag, "Registering shake SENSOR ${mAccelerometer?.isWakeUpSensor}")
    val success =
            mSensorManager!!.registerListener(
                    mShakeDetector,
                    mAccelerometer,
                    SensorManager.SENSOR_DELAY_UI
            )
    if (success) isShakeSensorRegistered = true
  }

  fun unregisterSensor() {
    if (!isShakeSensorRegistered) return

    // Unregister shake sensor after wake up expiration
    shakeSensorUnregisterTask?.cancel()
    shakeSensorUnregisterTask =
            Timer("ShakeUnregisterTimer", false).schedule(SLEEP_TIMER_WAKE_UP_EXPIRATION) {
              Handler(Looper.getMainLooper()).post {
                DLog.d(tag, "wake time expired: Unregistering shake sensor")
                mSensorManager!!.unregisterListener(mShakeDetector)
                isShakeSensorRegistered = false
              }
            }
  }

  private val networkCallback =
          object : ConnectivityManager.NetworkCallback() {
            // Network capabilities have changed for the network
            override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
            ) {
              super.onCapabilitiesChanged(network, networkCapabilities)

              isUnmeteredNetwork =
                      networkCapabilities.hasCapability(
                              NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                      )
              hasNetworkConnectivity =
                      networkCapabilities.hasCapability(
                              NetworkCapabilities.NET_CAPABILITY_VALIDATED
                      ) &&
                              networkCapabilities.hasCapability(
                                      NetworkCapabilities.NET_CAPABILITY_INTERNET
                              )
              DLog.i(
                      tag,
                      "Network capabilities changed. hasNetworkConnectivity=$hasNetworkConnectivity | isUnmeteredNetwork=$isUnmeteredNetwork"
              )
              clientEventEmitter?.onNetworkMeteredChanged(isUnmeteredNetwork)
              // A wait held back by the cellular setting may go on now
              if (isUnmeteredNetwork) mainHandler.post {
                resumeAwaitingIfReady()
              }
              if (hasNetworkConnectivity) {
                // Force android auto loading if libraries are empty.
                // Lack of network connectivity is most likely reason for libraries being empty
                if (isBrowseTreeInitialized() &&
                                firstLoadDone &&
                                mediaManager.serverLibraries.isEmpty()
                ) {
                  forceReloadingAndroidAuto = true
                  notifyChildrenChanged("/")
                }
              }
            }
          }

  inner class JumpBackwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_JUMP_BACKWARD,
                      getContext().getString(R.string.action_jump_backward),
                      R.drawable.exo_icon_rewind
              )
              .build()
    }
  }

  inner class JumpForwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_JUMP_FORWARD,
                      getContext().getString(R.string.action_jump_forward),
                      R.drawable.exo_icon_fastforward
              )
              .build()
    }
  }

  inner class SkipForwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_SKIP_FORWARD,
                      getContext().getString(R.string.action_skip_forward),
                      R.drawable.skip_next_24
              )
              .build()
    }
  }

  inner class SkipBackwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_SKIP_BACKWARD,
                      getContext().getString(R.string.action_skip_backward),
                      R.drawable.skip_previous_24
              )
              .build()
    }
  }

  inner class ChangePlaybackSpeedCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      val playbackRate = mediaManager.getSavedPlaybackRate()

      // Rounding values in the event a non preset value (.5, 1, 1.2, 1.5, 2, 3) is selected in the
      // phone app
      val drawable: Int =
              when (playbackRate) {
                in 0.5f..0.7f -> R.drawable.ic_play_speed_0_5x
                in 0.8f..1.0f -> R.drawable.ic_play_speed_1_0x
                in 1.1f..1.3f -> R.drawable.ic_play_speed_1_2x
                in 1.4f..1.7f -> R.drawable.ic_play_speed_1_5x
                in 1.8f..2.4f -> R.drawable.ic_play_speed_2_0x
                in 2.5f..3.0f -> R.drawable.ic_play_speed_3_0x
                // anything set above 3 will be show the 3x to save from creating 100 icons
                else -> R.drawable.ic_play_speed_3_0x
              }
      val customActionExtras = Bundle()
      customActionExtras.putFloat("speed", playbackRate)
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_CHANGE_SPEED,
                      getContext().getString(R.string.action_change_speed),
                      drawable
              )
              .setExtras(customActionExtras)
              .build()
    }
  }
}
