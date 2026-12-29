package app.absplus.android.player

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.extractor.DefaultExtractorInput
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.extractor.mp3.Mp3Extractor
import com.google.android.exoplayer2.upstream.ByteArrayDataSource
import com.google.android.exoplayer2.upstream.DataReader
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.util.ParsableByteArray
import java.nio.ByteBuffer
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Variable bitrate MP3s of 26 s: with the big frames first the bitrate of the first frame gives 8 s, with the small ones first 87 s. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AverageBitrateMp3ExtractorTest {
  private val frameUs = 1152 * 1_000_000.0 / 44100
  private val realDurationUs = (1000 * frameUs).toLong()
  private val sampleTimes = mutableListOf<Long>()
  private lateinit var seekMap: SeekMap

  /** Each run is the number of frames and whether they are big (128 kbit/s) or small (32 kbit/s). */
  private fun mp3(vararg runs: Pair<Int, Boolean> = arrayOf(100 to true, 900 to false), withSeekTable: Boolean = false): ByteArray {
    val out = ByteBuffer.allocate(417 + runs.sumOf { (count, big) -> count * if (big) 417 else 104 })
    out.putInt(0, 0xFFFB9000.toInt())
    var position = 417
    for ((count, big) in runs) repeat(count) {
      out.putInt(position, (if (big) 0xFFFB9000 else 0xFFFB1000).toInt())
      position += if (big) 417 else 104
    }
    out.position(4 + 32)
    out.put("Xing".toByteArray()).putInt(if (withSeekTable) 7 else 1).putInt(1000)
    if (withSeekTable) {
      out.putInt(out.capacity())
      for (i in 0 until 100) out.put((i * 256 / 100).toByte())
    }
    return out.array()
  }

  private val output = object : ExtractorOutput, TrackOutput {
    override fun track(id: Int, type: Int) = this
    override fun endTracks() = Unit
    override fun seekMap(seekMap: SeekMap) { this@AverageBitrateMp3ExtractorTest.seekMap = seekMap }
    override fun format(format: Format) = Unit
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = input.read(ByteArray(length), 0, length)
    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)
    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { sampleTimes += timeUs }
  }

  private fun extractor(durationUs: Long, mp3Flags: Int = 0): Extractor =
    KnownDurationExtractorsFactory(DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true).setMp3ExtractorFlags(mp3Flags), durationUs)
      .createExtractors().single { it is Mp3Extractor || it is AverageBitrateMp3Extractor }.apply { init(output) }

  /** Reads to the end from [position], or only until the seek map is known. */
  private fun Extractor.readFrom(bytes: ByteArray, position: Long, timeUs: Long, untilSeekMap: Boolean = false) {
    sampleTimes.clear()
    seek(position, timeUs)
    val source = ByteArrayDataSource(bytes)
    source.open(DataSpec.Builder().setUri(Uri.EMPTY).setPosition(position).build())
    val input = DefaultExtractorInput(source, position, bytes.size.toLong())
    while (read(input, PositionHolder()) == Extractor.RESULT_CONTINUE) if (untilSeekMap && ::seekMap.isInitialized) break
  }

  @Test fun reportsTheRealDuration() {
    extractor(realDurationUs).readFrom(mp3(), 0, 0, untilSeekMap = true)
    assertEquals(realDurationUs, seekMap.durationUs)
    assertTrue(seekMap.isSeekable)
  }

  @Test fun aSeekPastTheEstimatedEndPlaysOnFromThere() {
    val bytes = mp3()
    val extractor = extractor(realDurationUs)
    extractor.readFrom(bytes, 0, 0, untilSeekMap = true)
    val targetUs = 20_000_000L
    val point = seekMap.getSeekPoints(targetUs).first
    assertEquals(targetUs.toDouble() / realDurationUs, point.position.toDouble() / bytes.size, 0.02)

    extractor.readFrom(bytes, point.position, targetUs)
    assertTrue("starts at ${sampleTimes.first()}", abs(sampleTimes.first() - targetUs) < 200_000)
    assertEquals("the frame that really plays", targetUs.toDouble(), realDurationUs - sampleTimes.size * frameUs, 2_000_000.0)
    sampleTimes.zipWithNext { a, b -> assertEquals(frameUs, (b - a).toDouble(), 2.0) }
  }

  @Test fun aLowFirstBitrateIsScaledDown() {
    val bytes = mp3(100 to false, 900 to true)
    val extractor = extractor(realDurationUs)
    extractor.readFrom(bytes, 0, 0, untilSeekMap = true)
    assertEquals(realDurationUs, seekMap.durationUs)
    val targetUs = 13_000_000L
    val point = seekMap.getSeekPoints(targetUs).first
    extractor.readFrom(bytes, point.position, targetUs)
    assertTrue("starts at ${sampleTimes.first()}", abs(sampleTimes.first() - targetUs) < 200_000)
    // The frame that really plays, counted from the end: 26 s minus what is left
    val playedUs = realDurationUs - sampleTimes.size * frameUs
    assertEquals(targetUs.toDouble(), playedUs, 1_500_000.0)
  }

  @Test fun alternatingBitratesLandNextToTheAskedTime() {
    val bytes = mp3(*Array(100) { 10 to (it % 3 == 0) })
    val extractor = extractor(realDurationUs)
    extractor.readFrom(bytes, 0, 0, untilSeekMap = true)
    for (targetUs in listOf(3_000_000L, 13_000_000L, 24_000_000L, 5_000_000L)) {
      extractor.readFrom(bytes, seekMap.getSeekPoints(targetUs).first.position, targetUs)
      assertEquals(targetUs.toDouble(), realDurationUs - sampleTimes.size * frameUs, 500_000.0)
      assertEquals("the end of the track", realDurationUs.toDouble(), sampleTimes.last().toDouble(), 500_000.0)
    }
  }

  @Test fun playingFromTheStartKeepsTheFrameTimes() {
    extractor(realDurationUs).readFrom(mp3(), 0, 0)
    assertEquals(0L, sampleTimes.first())
    assertEquals(1000, sampleTimes.size)
    assertEquals(realDurationUs - frameUs, sampleTimes.last().toDouble(), 2.0)
  }

  @Test fun aSeekTableOrIndexIsKept() {
    val indexed = Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING
    for ((bytes, flags) in listOf(mp3(withSeekTable = true) to 0, mp3() to indexed)) {
      // Duration 0 is the plain extractor
      val (plain, wrapped) = listOf(0L, 999_000_000L).map { durationUs ->
        val extractor = extractor(durationUs, flags)
        extractor.readFrom(bytes, 0, 0)
        val point = seekMap.getSeekPoints(20_000_000).first
        extractor.readFrom(bytes, point.position, 20_000_000)
        Triple(seekMap.durationUs, point.position, sampleTimes.toList())
      }
      assertTrue(plain.third.isNotEmpty())
      assertEquals(plain, wrapped)
    }
  }

  @Test fun anUnknownDurationLeavesTheEstimate() {
    extractor(0).readFrom(mp3(), 0, 0, untilSeekMap = true)
    assertTrue(seekMap.durationUs != C.TIME_UNSET && seekMap.durationUs < 10_000_000)
  }
}
