package app.absplus.android.player

import android.content.Context
import app.absplus.android.data.PlaybackSession
import app.absplus.android.device.DeviceManager
import app.absplus.android.plugins.AbsLogger
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.mp3.Mp3Extractor
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.upstream.DefaultDataSource
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource

private const val LOG_TAG = "PlayerNotificationService"

/** One source per track, all from the same factory: Player.addMediaItems would use ExoPlayer's default extractor settings. */
internal fun trackMediaSources(ctx: Context, session: PlaybackSession, mediaItems: List<MediaItem>, userAgent: String): List<MediaSource> {
  val factory: MediaSource.Factory = when {
    session.isLocal -> {
      AbsLogger.info(LOG_TAG, "preparePlayer: Playing local item ${session.mediaItemId}.")
      ProgressiveMediaSource.Factory(DefaultDataSource.Factory(ctx), seekableExtractors())
    }
    !session.isHLS -> {
      AbsLogger.info(LOG_TAG, "preparePlayer: Direct playing item ${session.mediaItemId}.")
      ProgressiveMediaSource.Factory(DefaultHttpDataSource.Factory().setUserAgent(userAgent), seekableExtractors())
    }
    else -> {
      AbsLogger.info(LOG_TAG, "preparePlayer: Playing HLS stream of item ${session.mediaItemId}.")
      val dataSourceFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(userAgent)
        .setDefaultRequestProperties(hashMapOf("Authorization" to "Bearer ${DeviceManager.token}"))
      HlsMediaSource.Factory(dataSourceFactory)
    }
  }
  return mediaItems.map { factory.createMediaSource(it) }
}

private fun seekableExtractors(): DefaultExtractorsFactory {
  val extractorsFactory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
  if (DeviceManager.deviceData.deviceSettings?.enableMp3IndexSeeking == true) {
    // https://exoplayer.dev/troubleshooting.html#why-is-seeking-inaccurate-in-some-mp3-files
    extractorsFactory.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
  }
  return extractorsFactory
}
