package app.absplus.android.managers

import android.content.Context
import android.util.Log
import app.absplus.android.data.DeviceSettings
import app.absplus.android.data.LocalLibraryItem
import app.absplus.android.data.MediaProgress
import app.absplus.android.data.Podcast
import app.absplus.android.data.PodcastAutoDownloadEntry
import app.absplus.android.device.AppStorage
import app.absplus.android.device.DeviceManager
import app.absplus.android.models.User
import app.absplus.android.plugins.AbsLogger
import app.absplus.android.server.ApiHandler
import app.absplus.android.services.DownloadServiceHost
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps the newest unfinished episodes of opted-in podcasts downloaded. */
object AutoDownloadManager {
  enum class Status(val jsValue: String) {
    STARTED("started"),
    // Only the cleanup ran; auto download did not, so the app throttles this separately and does not hold back the next download attempt
    CLEANED("cleaned"),
    DISABLED("disabled"),
    CONSTRAINTS("constraints"),
    BUSY("busy"),
    DEFERRED("deferred"),
    FAILED("failed"),
    NO_SERVER("no-server")
  }

  /**
   * APP: app open/foreground; WORKER: periodic background work; SETTINGS: right after a podcast's auto download settings
   * were saved. A SETTINGS check only queues new episodes; retention waits for the next APP or WORKER check, so changing
   * a setting never removes downloads by itself. CLEANUP: the periodic auto delete work, which only cleans up (the
   * auto download work does not clean up and keeps its own network and charging limits).
   */
  enum class Trigger { APP, WORKER, SETTINGS, CLEANUP }

  private const val TAG = "AutoDownloadManager"
  private const val PAGE_LIMIT = 100
  private const val MAX_PAGES = 1000
  private const val DEFAULT_TIMEOUT_MS = 120_000L
  // WorkManager stops a worker after 10 minutes; unfinished transfers resume on the next run or app open
  private const val WORKER_TRANSFER_BUDGET_MS = 8 * 60_000L

  private val mutex = Mutex()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  // The app context of a requested check that has not started yet; requests made meanwhile merge into one
  private val requested = AtomicReference<Context?>()

  private class StartResult(val error: String?)

  private class RetryCheck(val refusal: DownloadServiceHost.ExistingDownloadResult?)

  // What a started pass does: the cleanup does not depend on auto download or its network/charging limits
  private class Plan(val status: Status, val settings: DeviceSettings? = null, val cleanup: Boolean = false, val download: Boolean = false) {
    // On a started plan the mutex is held and the caller must unlock it
    val runs get() = status == Status.STARTED || status == Status.CLEANED
  }

  /** Worker entry point: runs preflight and, if STARTED, the whole check before returning. */
  suspend fun check(context: Context, trigger: Trigger): Status {
    val appContext = context.applicationContext
    val plan = preflight(appContext, trigger)
    if (!plan.runs || plan.settings == null) return plan.status
    val outcome = try {
      runCheck(appContext, trigger, plan)
    } finally {
      release()
    }
    if (trigger == Trigger.WORKER && plan.download) DownloadServiceHost.runQueueWhileWorking(appContext, WORKER_TRANSFER_BUDGET_MS)
    return outcome
  }

  /** Plugin entry point: runs preflight; on STARTED the check continues in the background. Blocking (Paper I/O) — call off the main thread. */
  fun startCheck(context: Context, trigger: Trigger, skipCleanup: Boolean = false): Status {
    val appContext = context.applicationContext
    val plan = preflight(appContext, trigger, skipCleanup)
    if (!plan.runs || plan.settings == null) return plan.status
    scope.launch {
      try {
        runCheck(appContext, trigger, plan)
      } finally {
        release()
      }
    }
    return plan.status
  }

  /** Runs a SETTINGS check now, or as soon as the running one ends. */
  fun requestCheck(context: Context) {
    requested.set(context.applicationContext)
    scope.launch { runRequested() }
  }

  /** Runs [block] while no check runs; null when the running one did not end within [timeoutMs]. */
  suspend fun <T> withCheckLock(timeoutMs: Long, block: suspend () -> T): T? {
    var locked = false
    try {
      // A flag, not the result: a timeout that hits right as the lock is taken would otherwise leave it held
      withTimeoutOrNull(timeoutMs) {
        mutex.lock()
        locked = true
      }
      return if (locked) block() else null
    } finally {
      if (locked) release()
    }
  }

  // Every unlock goes through here, so a check requested while the lock was held is not lost
  private fun release() {
    mutex.unlock()
    if (requested.get() != null) scope.launch { runRequested() }
  }

  private suspend fun runRequested() {
    // Whoever holds the lock starts the request when releasing it
    if (!mutex.tryLock()) return
    try {
      val appContext = requested.getAndSet(null) ?: return
      val plan = preflight(appContext, Trigger.SETTINGS, lockHeld = true)
      if (plan.runs) runCheck(appContext, Trigger.SETTINGS, plan)
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
      AbsLogger.error(TAG, "Requested check failed: ${e.message}")
    } finally {
      release()
    }
  }

  // On STARTED the mutex is held and the caller must unlock it
  private fun preflight(appContext: Context, trigger: Trigger, skipCleanup: Boolean = false, lockHeld: Boolean = false): Plan {
    DbManager.initialize(appContext)

    if (DeviceManager.serverConnectionConfig == null && (trigger == Trigger.WORKER || trigger == Trigger.CLEANUP)) {
      DeviceManager.serverConnectionConfig = DeviceManager.deviceData.getLastServerConnectionConfig()
    }
    if (DeviceManager.serverConnectionConfig == null) return Plan(Status.NO_SERVER)

    val settings = DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default()
    val cleanup = AutoDeleteManager.isCleanupEnabled(settings) && !skipCleanup && (trigger == Trigger.APP || trigger == Trigger.CLEANUP)
    val autoDownload = settings.autoDownloadEnabled && trigger != Trigger.CLEANUP
    if (!autoDownload && !cleanup) return Plan(Status.DISABLED)

    val download = autoDownload && (trigger == Trigger.WORKER || constraintsMet(appContext, settings))
    if (!download && !cleanup) return Plan(Status.CONSTRAINTS)

    if (!lockHeld && !mutex.tryLock()) return Plan(Status.BUSY)
    return Plan(if (download) Status.STARTED else Status.CLEANED, settings, cleanup, download)
  }

  // Same rule as the download queue's gate for auto-owned transfers (offline, metered, charger)
  private fun constraintsMet(appContext: Context, settings: DeviceSettings): Boolean =
          AutoDownloadPolicy.transfersAllowed(settings, AutoDownloadConditions.current(appContext))

  private enum class Recheck { OK, SKIP_PODCAST, ABORT_CHECK }

  // Settings and server can change while the check awaits network or queue responses
  private fun recheck(serverConfigId: String, libraryItemId: String): Recheck {
    if (DeviceManager.serverConnectionConfig?.id != serverConfigId) return Recheck.ABORT_CHECK
    val current = DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default()
    if (!current.autoDownloadEnabled) return Recheck.ABORT_CHECK
    val entry = AutoDownloadStore.get(serverConfigId, libraryItemId)
    return if (AutoDownloadPolicy.isEnabledFor(entry, current)) Recheck.OK else Recheck.SKIP_PODCAST
  }

  private suspend fun <T> await(timeoutMs: Long = DEFAULT_TIMEOUT_MS, block: ((T) -> Unit) -> Unit): T? {
    return withTimeoutOrNull(timeoutMs) {
      suspendCancellableCoroutine<T> { cont ->
        block { result -> if (cont.isActive) cont.resume(result) }
      }
    }
  }

  /** The best local copy of an episode across the given local items (any server: storage is per library item). */
  private fun localCopy(locals: List<LocalLibraryItem>, libraryItemId: String, episodeId: String): AutoDownloadPolicy.LocalCopy {
    var result = AutoDownloadPolicy.LocalCopy.NONE
    locals.filter { it.libraryItemId == libraryItemId }.forEach { local ->
      (local.media as? Podcast)?.episodes?.filter { it.serverEpisodeId == episodeId }?.forEach { ep ->
        val path = ep.audioTrack?.localFileId?.let { id -> local.localFiles.find { it.id == id } }?.absolutePath
        // A content URI (device folder) has no file length here; such a copy counts as present
        val length = when {
          path == null -> 0L
          path.startsWith("content://") -> 1L
          else -> File(path).let { if (it.isFile) it.length() else 0L }
        }
        if (AutoDownloadPolicy.localCopyOf(length) == AutoDownloadPolicy.LocalCopy.VALID) return AutoDownloadPolicy.LocalCopy.VALID
        result = AutoDownloadPolicy.LocalCopy.EMPTY
      }
    }
    return result
  }

  private suspend fun runCheck(appContext: Context, trigger: Trigger, plan: Plan): Status {
    return try {
      val serverConfigId = DeviceManager.serverConnectionConfig?.id ?: return Status.DEFERRED
      val api = ApiHandler(appContext)
      val user = await<User?> { api.getCurrentUser(it) }
      var deferred = false
      if (plan.cleanup) {
        val ownerProgress = user?.takeIf { DeviceManager.serverConnectionConfig?.id == serverConfigId && AutoDeleteManager.isUserCurrent(it) }
        try { AutoDeleteManager.runCleanup(appContext, ownerProgress, requireComplete = true) }
        catch (_: AutoDeleteManager.CleanupDeferredException) { deferred = true }
      }
      if (plan.download && plan.settings != null) {
        if (user == null) return Status.DEFERRED
        try { doCheck(appContext, trigger, serverConfigId, plan.settings, api, user) }
        catch (_: AutoDeleteManager.CleanupDeferredException) { deferred = true }
      }
      if (deferred) Status.DEFERRED else plan.status
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
      AbsLogger.error(TAG, "Automatic check failed: "+e.message)
      Status.FAILED
    }
  }

  private suspend fun doCheck(
          appContext: Context,
          trigger: Trigger,
          serverConfigId: String,
          settings: DeviceSettings,
          api: ApiHandler,
          user: User
  ) {
    val limitVersionAtStart = AutoDeleteManager.limitVersion
    val finished = HashSet<String>()
    val progressByKey = HashMap<String, MediaProgress>()
    user.mediaProgress.forEach { progress ->
      val episodeId = progress.episodeId ?: return@forEach
      val key = "${progress.libraryItemId}/$episodeId"
      progressByKey[key] = progress
      if (progress.isFinished) finished.add(key)
    }

    val entries = AutoDownloadStore.getEntriesForServer(serverConfigId)
    val targets = LinkedHashSet<String>()
    entries.forEach { (id, entry) -> if (entry.enabled == PodcastAutoDownloadEntry.ENABLED_ON) targets.add(id) }
    if (settings.autoDownloadAllPodcasts) {
      val libraries = await<List<app.absplus.android.data.Library>> { api.getLibraries(it) }
      if (libraries == null) {
        AbsLogger.error(TAG, "Could not load libraries, ending check")
        throw AutoDeleteManager.CleanupDeferredException()
      }
      libraries.filter { it.mediaType == "podcast" }.forEach { library ->
        var page = 0
        while (page < MAX_PAGES) {
          val result = await<app.absplus.android.data.LibraryItemsPage?> { api.getLibraryItemsPage(library.id, page, PAGE_LIMIT, it) }
          if (result == null) {
            AbsLogger.error(TAG, "Could not load page $page of library ${library.id}, skipping the rest of it")
            throw AutoDeleteManager.CleanupDeferredException()
          }
          result.results.forEach { targets.add(it.id) }
          if (result.isLastPage) break
          page++
        }
        if (page >= MAX_PAGES) throw AutoDeleteManager.CleanupDeferredException()
      }
      entries.forEach { (id, entry) -> if (entry.enabled == PodcastAutoDownloadEntry.ENABLED_OFF) targets.remove(id) }
    }

    AbsLogger.info(TAG, "Auto download check started (${trigger.name}), ${targets.size} podcasts")

    val localItems = DeviceManager.dbManager.getLocalLibraryItems()
    var queued = 0
    var retried = 0
    var skipped = 0
    var removed = 0
    // Room freed before the first episode that did not fit was already counted for it
    var removedAfterSkip = 0
    var skippedForLimit = 0
    val failedIds = HashSet<String>()
    // Of the failed ones, those where it is unknown whether everything fits
    val uncheckedIds = HashSet<String>()
    val skippedByPodcast = HashMap<String, Int>()
    fun limitOn() = currentLimit() != null

    // Makes room for the download under the limit; false (and the reason logged) when it does not fit
    fun fitsLimit(downloadId: String, expected: Long): Boolean {
      val limit = currentLimit() ?: return true
      // Counted afresh each time: retention, finished or failed downloads and manual deletes change it while the pass runs
      val used = DownloadBudget.add(AutoDeleteManager.usedBytes(appContext), AutoDeleteManager.queuedBytes(appContext))
      if (DownloadBudget.add(used, expected) <= limit) return true
      val freed = AutoDeleteManager.freeSpaceFor(appContext, expected, user)
      if (freed.enough) return true
      val remaining = used - freed.freedBytes
      // Part of the pass's skipped count; Settings shows the limit-specific share
      skipped++
      skippedForLimit++
      AbsLogger.info(TAG, "Auto download skipped: $downloadId does not fit the limit (needs $expected bytes, room ${maxOf(0L, limit - remaining)} bytes)")
      return false
    }

    fun expectedSize(downloadId: String, episode: app.absplus.android.data.PodcastEpisode): Long {
      if (!limitOn()) return 0L
      val size = episode.audioFile?.metadata?.size
      // Explicit policy (R32-M01): the budget is best-effort. An episode whose size the server does not report (or
      // reports as negative) is admitted and counted as 0 until it is downloaded; it is then counted with its real size.
      if (size == null || size < 0) AbsLogger.info(TAG, "No size known for $downloadId, counting it as 0 for the downloads limit")
      return (size ?: 0L).coerceAtLeast(0L)
    }

    for (id in targets) {
      if (DeviceManager.serverConnectionConfig?.id != serverConfigId) {
        AbsLogger.info(TAG, "Server connection changed, aborting auto download check")
        throw AutoDeleteManager.CleanupDeferredException()
      }
      // Settings may change while a long check runs
      val current = DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default()
      if (!current.autoDownloadEnabled) {
        AbsLogger.info(TAG, "Auto download was disabled, aborting check")
        return
      }
      val entry = AutoDownloadStore.get(serverConfigId, id)
      if (!AutoDownloadPolicy.isEnabledFor(entry, current)) continue
      val keepCount = AutoDownloadPolicy.keepCountFor(entry, current)
      if (keepCount <= 0) continue

      // Stored and listed ids reach URLs, queue lookups and folder paths below
      if (!DownloadIdentifiers.isSafe(id)) {
        AbsLogger.error(TAG, "Invalid podcast id, skipping")
        failedIds.add(id)
        uncheckedIds.add(id)
        continue
      }
      val item = await<app.absplus.android.data.LibraryItem?> { api.getLibraryItemWithProgress(id, null, it) }
      if (item == null) {
        AbsLogger.error(TAG, "Could not load podcast $id, skipping")
        failedIds.add(id)
        uncheckedIds.add(id)
        continue
      }
      if (!DownloadIdentifiers.matchesRequest(id, item.id)) {
        AbsLogger.error(TAG, "Server returned an invalid id for podcast $id, skipping")
        failedIds.add(id)
        uncheckedIds.add(id)
        continue
      }
      if (DeviceManager.serverConnectionConfig?.id != serverConfigId) {
        AbsLogger.info(TAG, "Server connection changed, aborting auto download check")
        throw AutoDeleteManager.CleanupDeferredException()
      }
      val podcast = item.media as? Podcast ?: continue

      OlderDownloads.forgetKept(appContext, serverConfigId, id, podcast.episodes.orEmpty())

      val window = AutoDownloadPolicy.windowFor(id, podcast.episodes.orEmpty(), keepCount, finished)

      // Local copies are stored per library item (one folder, one local item), whichever saved server downloaded
      // them, so any copy counts as on the device; retention, by contrast, only ever touches this server's own copy
      val podcastLocals = localItems.filter { it.libraryItemId == id }
      // Auto download writes to app storage (internal or the SD card setting); a podcast kept in a device folder is left to the user
      if (podcastLocals.any { !AppStorage.isAppStorage(it.folderId) }) {
        AbsLogger.info(TAG, "Podcast $id is downloaded to a device folder; auto download skips it")
        continue
      }
      var podcastFailed = false
      var fitUnchecked = false
      val skippedBefore = skippedForLimit

      for (episode in window) {
        if (!DownloadIdentifiers.isSafe(episode.id)) {
          AbsLogger.error(TAG, "Invalid episode id in podcast $id, skipping")
          podcastFailed = true
          fitUnchecked = true
          continue
        }
        val downloadId = "$id-${episode.id}"
        val state = await<DownloadItemManager.QueuedState> { DownloadServiceHost.queuedState(appContext, downloadId, it) }
        if (state == null) {
          AbsLogger.error(TAG, "Timed out reading queue state for $downloadId")
          podcastFailed = true
          fitUnchecked = true
          continue
        }
        when (recheck(serverConfigId, id)) {
          Recheck.ABORT_CHECK -> {
            AbsLogger.info(TAG, "Server changed or auto download disabled, aborting check")
            return
          }
          Recheck.SKIP_PODCAST -> break
          Recheck.OK -> Unit
        }
        // The local snapshot is taken before network calls; a manual download may have finished since
        val copy = localCopy(podcastLocals, id, episode.id).takeIf { it == AutoDownloadPolicy.LocalCopy.VALID }
                ?: localCopy(DeviceManager.dbManager.getLocalLibraryItems(), id, episode.id)
        if (copy == AutoDownloadPolicy.LocalCopy.EMPTY) {
          AbsLogger.error(TAG, "Episode ${episode.id} of $id has an empty file on the device; not counted as downloaded and left for the user to delete")
        }
        // Fresh entry: a manual request may have claimed the episode while this check was waiting
        when (AutoDownloadPolicy.windowAction(AutoDownloadStore.get(serverConfigId, id), episode.id, state, copy)) {
          AutoDownloadPolicy.WindowAction.SKIP -> Unit
          AutoDownloadPolicy.WindowAction.RETRY -> {
            // With a limit, room may be freed first, so a retry that cannot start must not cost finished downloads
            var expected = 0L
            if (limitOn()) {
              val check = await<RetryCheck> { cb -> DownloadServiceHost.retryRefusal(appContext, downloadId) { cb(RetryCheck(it)) } }
              if (check == null || check.refusal != null) {
                Log.d(TAG, "Retry of $downloadId not applied: ${check?.refusal ?: "timed out"}")
                if (check?.refusal != DownloadServiceHost.ExistingDownloadResult.ACTIVE) {
                  podcastFailed = true
                  fitUnchecked = true
                }
                continue
              }
              val queuedItem = DownloadServiceHost.queueSnapshot().firstOrNull { it.id == downloadId }
              expected = if (queuedItem == null) 0L else AutoDeleteManager.retryExtraBytes(queuedItem)
              if (!fitsLimit(downloadId, expected)) continue
            }
            val result = await<DownloadServiceHost.ExistingDownloadResult> { DownloadServiceHost.retryExisting(appContext, downloadId, it) }
            if (result == DownloadServiceHost.ExistingDownloadResult.RETRIED) {
              retried++
            } else {
              Log.d(TAG, "Retry of $downloadId not applied: $result")
              if (result != DownloadServiceHost.ExistingDownloadResult.ACTIVE) podcastFailed = true
            }
          }
          AutoDownloadPolicy.WindowAction.ENQUEUE -> {
            // With a limit, the destination is checked before room is freed: a refused start would cost finished books for nothing
            if (limitOn()) {
              val refusal = LibraryItemDownloadStarter.destinationRefusal(appContext, item, episode)
              if (refusal != null) {
                skipped++
                podcastFailed = true
                fitUnchecked = true
                AbsLogger.info(TAG, "Skipped $downloadId: $refusal")
                continue
              }
            }
            // Before ownership is recorded: an episode skipped for the limit must stay a plain new episode
            val expected = expectedSize(downloadId, episode)
            if (!fitsLimit(downloadId, expected)) continue
            // Ownership is recorded before the item exists, so the queue never sees it as a manual download
            if (!AutoDownloadStore.markAutoQueued(serverConfigId, id, episode.id)) continue
            item.userMediaProgress = progressByKey["$id/${episode.id}"]
            val result = await<StartResult> { cb ->
              LibraryItemDownloadStarter.startPodcastEpisodeDownload(appContext, item, episode) { cb(StartResult(it)) }
            }
            when {
              result == null -> {
                AbsLogger.error(TAG, "Timed out starting download $downloadId")
                AutoDownloadStore.recordAutoFailure(serverConfigId, id, episode.id)
                podcastFailed = true
              }
              result.error == null -> queued++
              // The item is already persisted in the queue and resumes when the app opens
              result.error == DownloadServiceHost.SERVICE_START_FAILED_MESSAGE -> queued++
              // Its SD card is away: not a failed attempt, the episode is tried again once the card is back
              result.error == LibraryItemDownloadStarter.STORAGE_UNAVAILABLE_MESSAGE -> {
                skipped++
                podcastFailed = true
                AbsLogger.info(TAG, "Skipped $downloadId: ${result.error}")
              }
              else -> {
                AbsLogger.error(TAG, "Could not start download $downloadId: ${result.error}")
                AutoDownloadStore.recordAutoFailure(serverConfigId, id, episode.id)
                podcastFailed = true
              }
            }
          }
        }
      }
      if (podcastFailed) failedIds.add(id)
      if (fitUnchecked) uncheckedIds.add(id)
      if (skippedForLimit > skippedBefore) skippedByPodcast[id] = skippedForLimit - skippedBefore

      // Retention: only with this podcast's current server metadata and progress in hand (both loaded above)
      if (recheck(serverConfigId, id) != Recheck.OK) continue
      val atStart = entries[id] ?: AutoDownloadStore.get(serverConfigId, id)
      if (!AutoDownloadPolicy.retentionRuns(trigger, atStart, AutoDownloadStore.get(serverConfigId, id))) continue
      val serverEpisodeIds = (podcast.episodes ?: mutableListOf()).map { it.id }.toSet()
      val queuedIds = (await<List<app.absplus.android.models.DownloadItem>> { DownloadServiceHost.snapshot(appContext, it) } ?: continue)
        .filter { it.libraryItemId == id && it.serverConnectionConfigId == serverConfigId }
        .mapNotNull { it.episodeId }.toSet()
      val owned = AutoDownloadStore.get(serverConfigId, id)
      val progressById = progressByKey.filterKeys { it.startsWith("$id/") }.mapKeys { it.key.removePrefix("$id/") }
      val deleted = AutoDownloadRetention.apply(appContext, serverConfigId, id, owned, window.map { it.id }.toSet(), serverEpisodeIds, progressById, queuedIds).size
      removed += deleted
      if (skippedForLimit > 0) removedAfterSkip += deleted
      AutoDownloadStore.forgetEpisodes(serverConfigId, id, owned.autoDownloadedEpisodeIds.filter { it !in serverEpisodeIds })
    }

    publishLimit(appContext, limitVersionAtStart, skippedByPodcast, uncheckedIds)
    val failedPodcasts = failedIds.size
    AbsLogger.info(TAG, "Auto download check finished: queued $queued, retried $retried, skipped $skipped (for the limit $skippedForLimit), removed $removed, failed podcasts $failedPodcasts")
    if (AutoDownloadPolicy.shouldRepeat(failedPodcasts, removedAfterSkip)) throw AutoDeleteManager.CleanupDeferredException()
  }

  private fun currentLimit(): Long? = AutoDeletePolicy.limitBytes(DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default())

  /** The end of a check: what did not fit is published under the same lock that limit changes are saved under. */
  internal fun publishLimit(ctx: Context, limitVersionAtStart: Long, skippedByPodcast: Map<String, Int>, uncheckedIds: Set<String>) {
    val repeat = synchronized(AutoDeleteManager.limitLock) {
      val settings = DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default()
      val previous = AutoDeleteManager.limitState(ctx)
      val limit = AutoDeletePolicy.limitBytes(settings)
      when (AutoDownloadPolicy.limitOutcome(AutoDeleteManager.limitVersion != limitVersionAtStart, limit, settings.autoDownloadEnabled,
              skippedByPodcast.values.sum(), uncheckedIds, previous.count, previous.podcastIds, previous.limitBytes)) {
        AutoDownloadPolicy.LimitOutcome.CLEAR -> false.also { AutoDeleteManager.setSkippedForLimit(ctx, 0) }
        AutoDownloadPolicy.LimitOutcome.KEEP, AutoDownloadPolicy.LimitOutcome.PUBLISH -> false.also {
          // The last known count stands for a podcast whose fit could not be checked now; nothing known leaves all as is
          val merged = HashMap(skippedByPodcast)
          AutoDownloadPolicy.unchecked(previous.podcastIds, uncheckedIds, limit!!, previous.limitBytes).forEach {
            merged[it] = maxOf(merged[it] ?: 0, previous.podcasts.getValue(it))
          }
          if (merged.isNotEmpty()) AutoDeleteManager.setSkippedForLimit(ctx, merged.values.sum(), merged)
        }
        AutoDownloadPolicy.LimitOutcome.KEEP_AND_REPEAT -> true
        AutoDownloadPolicy.LimitOutcome.CLEAR_AND_REPEAT -> true.also { AutoDeleteManager.setSkippedForLimit(ctx, 0) }
      }
    }
    if (repeat) requestCheck(ctx)
  }
}
