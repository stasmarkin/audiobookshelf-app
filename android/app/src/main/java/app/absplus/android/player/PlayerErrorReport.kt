package app.absplus.android.player

import app.absplus.android.data.PlaybackSession
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.upstream.HttpDataSource

/**
 * One log line for a playback error. Causes are given by class name only: their messages can carry the
 * server host, a full URL or a file name, and a bare host name is not caught by DiagnosticSanitizer.
 */
internal fun describePlayerError(error: PlaybackException, session: PlaybackSession?, trackIndex: Int, positionMs: Long): String {
  val causes = generateSequence(error.cause) { it.cause }.take(5).toList()
  val httpStatus = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
  val source = when {
    session == null -> "no session"
    session.isLocal -> "local"
    session.isDirectPlay -> "stream, direct play"
    session.isHLS -> "stream, transcode"
    else -> "stream, play method ${session.playMethod}"
  }
  return "onPlayerError: ${error.errorCodeName} (${error.errorCode})" +
    ", cause ${causes.joinToString(" < ") { it.javaClass.name.substringAfterLast('.') }.ifEmpty { "none" }}" +
    (httpStatus?.let { ", HTTP $it" } ?: "") +
    ", track index $trackIndex of ${session?.audioTracks?.size ?: 0}, position $positionMs ms" +
    ", MIME ${baseMimeType(session?.audioTracks?.getOrNull(trackIndex)?.mimeType)}, $source"
}

private val mimeType = Regex("(audio|video|application)/[A-Za-z0-9.+-]+")

/** The type comes from the server or the file: only a plain media type is logged, never parameters, a host or a file name. */
private fun baseMimeType(raw: String?): String = raw?.substringBefore(';')?.trim()?.takeIf { it.length <= 64 && mimeType.matches(it) } ?: "unknown"
