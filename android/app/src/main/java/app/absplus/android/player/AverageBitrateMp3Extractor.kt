package app.absplus.android.player

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.extractor.ConstantBitrateSeekMap
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.ExtractorsFactory
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.extractor.SeekPoint
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.extractor.mp3.Mp3Extractor

/**
 * An MP3 without a seek table is seeked by the bitrate of its first frame. With a variable bitrate that puts the end
 * of the file at a wrong time, and a start past it ends the track at once. The real duration is known from the
 * library, so times are scaled to it, which amounts to seeking by the average bitrate. On speech that lands within
 * seconds of the asked time, but the miss grows with long stretches of different bitrates; being exact takes reading
 * the whole file up to that time (the MP3 index seeking setting).
 */
internal class AverageBitrateMp3Extractor(private val mp3: Mp3Extractor, private val durationUs: Long) : Extractor by mp3 {
  /** Real time per estimated time; 1 when the file has its own seek table or index. */
  private var scale = 1.0
  private var offsetUs = 0L
  private var afterSeek = false

  override fun init(output: ExtractorOutput) = mp3.init(object : ExtractorOutput by output {
    override fun track(id: Int, type: Int): TrackOutput = ShiftedTrackOutput(output.track(id, type))

    override fun seekMap(seekMap: SeekMap) {
      val estimateUs = seekMap.durationUs
      if (seekMap !is ConstantBitrateSeekMap || estimateUs == C.TIME_UNSET || estimateUs <= 0) return output.seekMap(seekMap)
      scale = durationUs.toDouble() / estimateUs
      output.seekMap(ScaledSeekMap(seekMap))
    }
  })

  override fun seek(position: Long, timeUs: Long) {
    afterSeek = true
    mp3.seek(position, timeUs)
  }

  private inner class ScaledSeekMap(private val estimate: SeekMap) : SeekMap {
    override fun isSeekable() = estimate.isSeekable
    override fun getDurationUs() = this@AverageBitrateMp3Extractor.durationUs
    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
      val points = estimate.getSeekPoints((timeUs / scale).toLong())
      return SeekMap.SeekPoints(scaled(points.first), scaled(points.second))
    }

    private fun scaled(point: SeekPoint) = SeekPoint((point.timeUs * scale).toLong(), point.position)
  }

  private inner class ShiftedTrackOutput(private val output: TrackOutput) : TrackOutput by output {
    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
      // The extractor takes the first time after a seek from its estimate and counts real frame lengths from there
      if (afterSeek) {
        afterSeek = false
        offsetUs = (timeUs * scale).toLong() - timeUs
      }
      output.sampleMetadata(timeUs + offsetUs, flags, size, offset, cryptoData)
    }
  }
}

/** Gives the MP3 extractors of [factory] the real duration of the track they read. */
internal class KnownDurationExtractorsFactory(private val factory: ExtractorsFactory, private val durationUs: Long) : ExtractorsFactory {
  override fun createExtractors(): Array<Extractor> = withDuration(factory.createExtractors())

  override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
    withDuration(factory.createExtractors(uri, responseHeaders))

  private fun withDuration(extractors: Array<Extractor>): Array<Extractor> {
    if (durationUs <= 0) return extractors
    return Array(extractors.size) { i -> extractors[i].let { if (it is Mp3Extractor) AverageBitrateMp3Extractor(it, durationUs) else it } }
  }
}
