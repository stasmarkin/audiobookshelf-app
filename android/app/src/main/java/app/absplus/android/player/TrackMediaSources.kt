package app.absplus.android.player

import android.content.Context
import app.absplus.android.data.PlaybackSession
import app.absplus.android.device.DeviceManager
import app.absplus.android.plugins.AbsLogger
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.mp3.Mp3Extractor
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DefaultDataSource
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource

private const val LOG_TAG = "PlayerNotificationService"

/** One source per track, all with the same settings: Player.addMediaItems would use ExoPlayer's default extractor settings. */
internal fun trackMediaSources(ctx: Context, session: PlaybackSession, mediaItems: List<MediaItem>, userAgent: String): List<MediaSource> {
  return when {
    session.isLocal -> {
      AbsLogger.info(LOG_TAG, "preparePlayer: Playing local item ${session.mediaItemId}.")
      progressiveSources(DefaultDataSource.Factory(ctx), session, mediaItems)
    }
    !session.isHLS -> {
      AbsLogger.info(LOG_TAG, "preparePlayer: Direct playing item ${session.mediaItemId}.")
      progressiveSources(DefaultHttpDataSource.Factory().setUserAgent(userAgent), session, mediaItems)
    }
    else -> {
      AbsLogger.info(LOG_TAG, "preparePlayer: Playing HLS stream of item ${session.mediaItemId}.")
      val dataSourceFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(userAgent)
        .setDefaultRequestProperties(hashMapOf("Authorization" to "Bearer ${DeviceManager.token}"))
      val factory = HlsMediaSource.Factory(dataSourceFactory)
      mediaItems.map { factory.createMediaSource(it) }
    }
  }
}

/** [mediaItems] are the session's tracks in the same order. */
private fun progressiveSources(dataSourceFactory: DataSource.Factory, session: PlaybackSession, mediaItems: List<MediaItem>): List<MediaSource> {
  val extractors = seekableExtractors()
  return mediaItems.mapIndexed { i, item ->
    val durationUs = (session.audioTracks[i].duration * C.MICROS_PER_SECOND).toLong()
    ProgressiveMediaSource.Factory(dataSourceFactory, KnownDurationExtractorsFactory(extractors, durationUs)).createMediaSource(item)
  }
}

private fun seekableExtractors(): DefaultExtractorsFactory {
  val extractorsFactory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
  if (DeviceManager.deviceData.deviceSettings?.enableMp3IndexSeeking == true) {
    // https://exoplayer.dev/troubleshooting.html#why-is-seeking-inaccurate-in-some-mp3-files
    extractorsFactory.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
  }
  return extractorsFactory
}
