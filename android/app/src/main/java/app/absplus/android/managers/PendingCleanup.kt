package app.absplus.android.managers

import java.util.UUID

/** Holds the preview the user is looking at, and shapes what the plugin answers about it. */
object PendingCleanup {
  private var pending: Pair<String, OlderDownloads.Preview>? = null

  @Synchronized
  fun put(preview: OlderDownloads.Preview): String = UUID.randomUUID().toString().also { pending = it to preview }

  /** One confirmation per preview: a second one, or one for a replaced preview, gets nothing. */
  @Synchronized
  fun take(token: String?): OlderDownloads.Preview? {
    val preview = pending?.takeIf { it.first == token }?.second ?: return null
    pending = null
    return preview
  }

  fun previewResponse(result: OlderDownloads.PreviewResult): Map<String, Any?> {
    val preview = (result as? OlderDownloads.PreviewResult.Ready)?.preview
            ?: return mapOf("errorCode" to OlderDownloads.OFFLINE)
    val podcasts = preview.podcasts
    return mapOf(
            "token" to put(preview),
            "episodes" to podcasts.sumOf { it.adopt.size },
            "removeCount" to podcasts.sumOf { it.remove.size },
            "removeBytes" to podcasts.sumOf { plan -> plan.remove.sumOf { plan.bytesById[it] ?: 0L } },
            "missingOnServer" to podcasts.sumOf { it.missing.size },
            "inPlayback" to podcasts.sumOf { it.inPlayback.size },
            "failedPodcasts" to preview.failedPodcasts)
  }

  /** A null result is an unknown or used token: what was shown can no longer be told. */
  fun response(result: OlderDownloads.Result?): Map<String, Any?> {
    val done = result ?: OlderDownloads.Result(0, 0, 0, OlderDownloads.CHANGED)
    return mapOf(
            "removed" to done.removed,
            "removedBytes" to done.bytes,
            "failedPodcasts" to done.failedPodcasts,
            "adopted" to done.adopted,
            "notRemoved" to done.notRemoved) + (done.error?.let { mapOf("errorCode" to it) } ?: emptyMap())
  }
}
