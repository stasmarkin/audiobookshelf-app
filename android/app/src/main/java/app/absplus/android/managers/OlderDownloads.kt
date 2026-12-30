package app.absplus.android.managers

import android.content.Context
import app.absplus.android.data.DeviceSettings
import app.absplus.android.data.LibraryItem
import app.absplus.android.data.LocalLibraryItem
import app.absplus.android.data.MediaProgress
import app.absplus.android.data.Podcast
import app.absplus.android.data.PodcastEpisode
import app.absplus.android.device.AppStorage
import app.absplus.android.device.DeviceManager
import app.absplus.android.models.DownloadItem
import app.absplus.android.models.User
import app.absplus.android.player.PlayerNotificationService
import app.absplus.android.plugins.AbsLogger
import app.absplus.android.server.ApiHandler
import app.absplus.android.services.DownloadServiceHost
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Episode downloads nobody is recorded for (neither auto download nor the user). After a confirmed preview they become
 * automatic downloads, and the podcast's own retention rule removes what it would remove.
 */
object OlderDownloads {
  private const val TAG = "OlderDownloads"
  private const val PREFS = "absplus_auto_delete"
  private const val KEY_KEPT = "keptOlderEpisodes"
  private const val TIMEOUT_MS = 120_000L

  const val OFFLINE = "offline"
  const val BUSY = "busy"
  const val CHANGED = "changed"
  const val INTERRUPTED = "interrupted"

  data class Summary(val episodes: Int, val bytes: Long)

  /**
   * One podcast of a preview. [adopt] can still be downloaded from the server, [remove] is the part of it retention deletes now,
   * [missing] no longer can. [started] and [listenedAt] tell a later run what was listened to meanwhile. [inPlayback]
   * stays nobody's while playback holds it: taken over, the next check would remove it.
   */
  data class PodcastPlan(
          val libraryItemId: String,
          val adopt: Set<String>,
          val remove: Set<String>,
          val started: Set<String>,
          val missing: Set<String>,
          val bytesById: Map<String, Long>,
          val listenedAt: Map<String, Long> = emptyMap(),
          val inPlayback: Set<String> = emptySet()
  )

  data class Preview(val serverConfigId: String, val userId: String, val podcasts: List<PodcastPlan>, val failedPodcasts: Int)

  sealed class PreviewResult {
    data class Ready(val preview: Preview) : PreviewResult()
    object Offline : PreviewResult()
  }

  /** [adopted] became automatic downloads; [notRemoved] of them were confirmed for removal and are still there. */
  data class Result(
          val removed: Int,
          val bytes: Long,
          val failedPodcasts: Int,
          val error: String? = null,
          val adopted: Int = 0,
          val notRemoved: Int = 0
  )

  /** The server as the cleanup sees it; null when a request failed. */
  internal interface Source {
    suspend fun user(): User?
    suspend fun item(id: String): LibraryItem?
  }

  /** Replaceable in tests. */
  @Volatile internal var source: (Context) -> Source = { ServerSource(it) }
  @Volatile internal var lockTimeoutMs = 3 * 60_000L

  private class ServerSource(context: Context) : Source {
    private val api = ApiHandler(context)
    override suspend fun user(): User? = await<User?> { api.getCurrentUser(it) }
    override suspend fun item(id: String): LibraryItem? = await<LibraryItem?> { api.getLibraryItemWithProgress(id, null, it) }
  }

  private suspend fun <T> await(block: ((T) -> Unit) -> Unit): T? = withTimeoutOrNull(TIMEOUT_MS) {
    suspendCancellableCoroutine<T> { cont -> block { if (cont.isActive) cont.resume(it) } }
  }

  private class Candidates(val copies: List<LocalLibraryItem>, val bytesById: Map<String, Long>)

  private class Planned(
          val plan: PodcastPlan,
          val windowIds: Set<String>,
          val serverEpisodeIds: Set<String>,
          val progress: Map<String, MediaProgress>,
          val queuedIds: Set<String>
  )

  /** Without the network, so episodes the server can no longer provide are counted until a run sets them aside. */
  fun count(context: Context): Summary {
    DbManager.initialize(context)
    val serverConfigId = DeviceManager.serverConnectionConfig?.id ?: return Summary(0, 0)
    val found = scan(context, serverConfigId).values
    return Summary(found.sumOf { it.bytesById.size }, found.sumOf { it.bytesById.values.sum() })
  }

  /** What a cleanup would do now. Writes nothing. */
  suspend fun preview(context: Context): PreviewResult {
    DbManager.initialize(context)
    val serverConfigId = DeviceManager.serverConnectionConfig?.id ?: return PreviewResult.Offline
    val server = source(context)
    val user = server.user() ?: return PreviewResult.Offline
    if (!sameAccount(serverConfigId, user.id)) return PreviewResult.Offline
    val podcasts = mutableListOf<PodcastPlan>()
    var failed = 0
    for (id in scan(context, serverConfigId).keys) {
      try {
        val item = server.item(id)
        if (!sameAccount(serverConfigId, user.id)) return PreviewResult.Offline
        val candidates = scan(context, serverConfigId, id)[id] ?: continue
        val planned = item?.let { plan(context, serverConfigId, id, candidates, it, user) }
        if (planned == null) failed++ else podcasts.add(planned.plan)
      } catch (e: CancellationException) { throw e }
      catch (e: Exception) {
        AbsLogger.error(TAG, "Could not preview podcast $id: ${e.javaClass.simpleName}: ${e.message}")
        failed++
      }
    }
    return PreviewResult.Ready(Preview(serverConfigId, user.id, podcasts, failed))
  }

  /** Carries out a confirmed preview: only what was shown and still holds on fresh data. */
  suspend fun run(context: Context, preview: Preview): Result {
    val appContext = context.applicationContext
    DbManager.initialize(appContext)
    val result = AutoDownloadManager.withCheckLock(lockTimeoutMs) { runLocked(appContext, preview) }
            ?: return Result(0, 0, 0, BUSY)
    // The room just freed may be what auto download was waiting for
    if (result.removed > 0 && AutoDeleteManager.getSkippedForLimit(appContext) > 0) AutoDownloadManager.requestCheck(appContext)
    return result
  }

  private suspend fun runLocked(context: Context, preview: Preview): Result {
    var removed = 0
    var bytes = 0L
    var failed = 0
    var adoptedCount = 0
    var notRemoved = 0
    var changed = false
    val serverConfigId = preview.serverConfigId
    fun same() = sameAccount(serverConfigId, preview.userId)
    fun sameUser(user: User?) = same() && (user == null || user.id == preview.userId)
    fun done(error: String? = null) = Result(removed, bytes, failed, error, adoptedCount, notRemoved)
    fun stopped() = if (changed) done(INTERRUPTED) else Result(0, 0, 0, CHANGED)

    try {
      if (!same()) return stopped()
      val server = source(context)
      val first = server.user()
      if (!sameUser(first)) return stopped()
      if (first == null) return Result(0, 0, 0, OFFLINE)

      for (shown in preview.podcasts) {
        val id = shown.libraryItemId
        if (!same()) return stopped()
        try {
          val item = server.item(id)
          if (!same()) return stopped()
          // Read again right before planning: the episode may have been listened to elsewhere while the run went on
          val user = item?.let { server.user() }
          if (!sameUser(user)) return stopped()
          // Settings, ownership, files and storage as they are now; a podcast that no longer qualifies is left whole
          val candidates = scan(context, serverConfigId, id)[id] ?: continue
          val fresh = if (item == null || user == null) null else plan(context, serverConfigId, id, candidates, item, user)
          if (fresh == null) {
            failed++
            continue
          }
          if (!same()) return stopped()
          val confirmed = fresh.plan.adopt.filter { it in shown.adopt && !listenedSince(shown, fresh.plan, it) }.toSet()
          val adopted = AutoDownloadStore.adopt(serverConfigId, id, confirmed)
          adoptedCount += adopted.size
          val missing = fresh.plan.missing.intersect(shown.missing)
          keep(context, missing.map { keptKey(serverConfigId, id, it) })
          if (adopted.isNotEmpty() || missing.isNotEmpty()) changed = true
          val onlyIds = adopted.filter { it in shown.remove && it in fresh.plan.remove }.toSet()
          if (onlyIds.isEmpty()) continue
          val deleted = mutableListOf<String>()
          try {
            AutoDownloadRetention.apply(context, serverConfigId, id, AutoDownloadStore.get(serverConfigId, id),
                    fresh.windowIds, fresh.serverEpisodeIds, fresh.progress, fresh.queuedIds, onlyIds, deleted) { localItemId, localEpisodeId, episodeId ->
              inPlayback(playbackRefs(context), localItemId, localEpisodeId, id, episodeId)
            }
          } finally {
            // Counted also when the removal threw half way: those files are gone
            val gone = deleted.toSet()
            removed += gone.size
            bytes += gone.sumOf { fresh.plan.bytesById[it] ?: 0L }
            notRemoved += onlyIds.size - gone.size
            gone.forEach { AbsLogger.info(TAG, "Removed older download $it of $id (${fresh.plan.bytesById[it]} bytes)") }
          }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
          AbsLogger.error(TAG, "Could not clean up podcast $id: ${e.javaClass.simpleName}: ${e.message}")
          failed++
        }
      }
      return done()
    } finally {
      if (removed > 0) AutoDeleteManager.onDeleted?.invoke()
    }
  }

  private fun listenedSince(shown: PodcastPlan, fresh: PodcastPlan, episodeId: String): Boolean =
          fresh.listenedAt[episodeId] != shown.listenedAt[episodeId] || (episodeId in fresh.started && episodeId !in shown.started)

  private fun sameAccount(serverConfigId: String, userId: String): Boolean {
    val config = DeviceManager.serverConnectionConfig ?: return false
    return config.id == serverConfigId && config.userId == userId
  }

  private fun settings(): DeviceSettings = DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default()

  /** The older downloads of this server, per podcast that retention manages. */
  private fun scan(context: Context, serverConfigId: String, onlyId: String? = null): Map<String, Candidates> {
    val settings = settings()
    if (!settings.autoDownloadEnabled) return emptyMap()
    val probe = AutoDownloadRetention.volumes(context)
    val kept = kept(context)
    val result = LinkedHashMap<String, Candidates>()
    val items = DeviceManager.dbManager.getLocalLibraryItems().filter { onlyId == null || it.libraryItemId == onlyId }
    items.groupBy { it.libraryItemId }.forEach { (id, copies) ->
      // As in a check: a podcast with a copy in a device folder is left to the user
      if (id == null || !DownloadIdentifiers.isSafe(id) || copies.any { !AppStorage.isAppStorage(it.folderId) }) return@forEach
      val entry = AutoDownloadStore.get(serverConfigId, id)
      if (!AutoDownloadPolicy.isEnabledFor(entry, settings) || !AutoDownloadPolicy.cleansUp(entry) ||
              AutoDownloadPolicy.keepCountFor(entry, settings) <= 0) return@forEach
      val usable = copies.filter {
        it.serverConnectionConfigId == serverConfigId && AutoDownloadRetention.journal.get(it.id) == null &&
                AppStorage.isVerified(it.folderId, probe)
      }
      val bytesById = HashMap<String, Long>()
      usable.forEach { local ->
        (local.media as? Podcast)?.episodes?.forEach episode@{ ep ->
          val episodeId = ep.serverEpisodeId ?: return@episode
          if (!DownloadIdentifiers.isSafe(episodeId) || episodeId in entry.autoDownloadedEpisodeIds ||
                  episodeId in entry.manualEpisodeIds || keptKey(serverConfigId, id, episodeId) in kept) return@episode
          val length = AutoDownloadRetention.fileLength(local, ep)
          if (AutoDownloadPolicy.localCopyOf(length) != AutoDownloadPolicy.LocalCopy.VALID) return@episode
          bytesById[episodeId] = (bytesById[episodeId] ?: 0L) + length
        }
      }
      if (bytesById.isNotEmpty()) result[id] = Candidates(usable, bytesById)
    }
    return result
  }

  /** Null when the server's answer or the download queue cannot be used: then nothing is decided for the podcast. */
  private suspend fun plan(
          context: Context,
          serverConfigId: String,
          libraryItemId: String,
          candidates: Candidates,
          item: LibraryItem,
          user: User
  ): Planned? {
    if (!DownloadIdentifiers.matchesRequest(libraryItemId, item.id)) return null
    val episodes = (item.media as? Podcast)?.episodes ?: return null
    val queued = await<List<DownloadItem>> { DownloadServiceHost.snapshot(context, it) } ?: return null
    val queuedIds = queued.filter { it.libraryItemId == libraryItemId && it.serverConnectionConfigId == serverConfigId }
            .mapNotNull { it.episodeId }.toSet()
    val entry = AutoDownloadStore.get(serverConfigId, libraryItemId)
    val progress = user.mediaProgress.filter { it.libraryItemId == libraryItemId && it.episodeId != null }.associateBy { it.episodeId!! }
    val finished = progress.filterValues { it.isFinished }.keys.map { "$libraryItemId/$it" }.toSet()
    val windowIds = AutoDownloadPolicy.windowFor(libraryItemId, episodes, AutoDownloadPolicy.keepCountFor(entry, settings()), finished)
            .map { it.id }.toSet()
    val serverEpisodeIds = episodes.map { it.id }.toSet()
    // Only what could be downloaded again is ever taken over or removed
    val available = downloadableIds(episodes)
    val older = candidates.bytesById.keys

    val view = mutableListOf<AutoDownloadPolicy.LocalEpisode>()
    val listenedAt = HashMap<String, Long>()
    candidates.copies.forEach { local ->
      val localEpisodes = (local.media as? Podcast)?.episodes?.filter { it.serverEpisodeId in older } ?: return@forEach
      view.addAll(AutoDownloadRetention.view(local, localEpisodes, libraryItemId, progress, queuedIds))
      localEpisodes.forEach { ep ->
        val episodeId = ep.serverEpisodeId!!
        val times = listOfNotNull(listenedAt[episodeId], progress[episodeId]?.lastUpdate,
                DeviceManager.dbManager.getLocalMediaProgress("${local.id}-${ep.id}")?.lastUpdate)
        times.maxOrNull()?.let { listenedAt[episodeId] = it }
      }
    }
    val refs = playbackRefs(context)
    val inPlayback = candidates.copies.flatMap { local ->
      (local.media as? Podcast)?.episodes.orEmpty().mapNotNull { ep ->
        ep.serverEpisodeId?.takeIf { inPlayback(refs, local.id, ep.id, libraryItemId, it) }
      }
    }.toSet()
    // The same rule retention applies, to the record as it would be once these were taken over
    val adopted = entry.copy(autoDownloadedEpisodeIds = (entry.autoDownloadedEpisodeIds + older).toMutableList())
    val plan = PodcastPlan(
            libraryItemId,
            adopt = older.filter { it in available && it !in inPlayback }.toSet(),
            remove = AutoDownloadPolicy.retentionDeletions(adopted, windowIds, available, view)
                    .filter { it in older && it !in inPlayback }.toSet(),
            started = view.filter { it.inProgress || it.isLastPlayed }.map { it.serverEpisodeId }.toSet(),
            missing = older.filter { it !in available }.toSet(),
            bytesById = candidates.bytesById,
            listenedAt = listenedAt,
            inPlayback = older.filter { it in available && it in inPlayback }.toSet())
    return Planned(plan, windowIds, serverEpisodeIds, progress, queuedIds)
  }

  /**
   * What playback holds, as (item, episode) pairs of local or server ids: the running player's queue and session, and
   * the saved queue a widget or headset Play would resume.
   */
  private fun playbackRefs(context: Context): Set<Pair<String, String>> {
    val refs = HashSet<Pair<String, String>>()
    fun add(itemId: String?, episodeId: String?) {
      if (itemId != null && episodeId != null) refs.add(itemId to episodeId)
    }
    PlayerNotificationService.live?.let { live ->
      live.playlistQueue.forEach { add(it.libraryItemId, it.episodeId) }
      live.currentPlaybackSession?.let {
        add(it.libraryItemId, it.episodeId)
        add(it.localLibraryItem?.id, it.localEpisodeId)
      }
    }
    if (PlaybackRestoreStore.isResumable(context)) {
      PlaybackRestoreStore.loadQueue(context).items.forEach { add(it.libraryItemId, it.episodeId) }
    }
    return refs
  }

  private fun inPlayback(refs: Set<Pair<String, String>>, localItemId: String, localEpisodeId: String, libraryItemId: String, serverEpisodeId: String) =
          (localItemId to localEpisodeId) in refs || (libraryItemId to serverEpisodeId) in refs

  private fun downloadableIds(episodes: List<PodcastEpisode>): Set<String> =
          episodes.filter { LibraryItemDownloadStarter.episodeRefusal(it) == null }.map { it.id }.toSet()

  private fun keptKey(serverConfigId: String, libraryItemId: String, episodeId: String) = "$serverConfigId:$libraryItemId:$episodeId"

  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  @Synchronized
  private fun kept(context: Context): Set<String> = prefs(context).getStringSet(KEY_KEPT, null)?.toSet() ?: emptySet()

  @Synchronized
  private fun keep(context: Context, keys: List<String>) {
    if (keys.isNotEmpty()) prefs(context).edit().putStringSet(KEY_KEPT, kept(context) + keys).apply()
  }

  /** An episode that can be downloaded from the server again can be offered for cleanup again. */
  @Synchronized
  fun forgetKept(context: Context, serverConfigId: String, libraryItemId: String, episodes: List<PodcastEpisode>) {
    val kept = kept(context)
    val back = downloadableIds(episodes).map { keptKey(serverConfigId, libraryItemId, it) }.filter { it in kept }
    if (back.isNotEmpty()) prefs(context).edit().putStringSet(KEY_KEPT, kept - back.toSet()).apply()
  }
}
