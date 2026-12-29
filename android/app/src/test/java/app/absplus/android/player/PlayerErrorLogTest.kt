package app.absplus.android.player

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import app.absplus.android.data.*
import app.absplus.android.diagnostics.DiagnosticLog
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Playback errors reach the diagnostic log at the default level, without the server address, token or URL. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerErrorLogTest {
  @get:Rule val playback = PlaybackServiceFixture()
  private val url = "https://abs.example.com:13378/public/session/s1/track/2?token=SECRETTOKEN"

  @Before fun setup() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    DiagnosticLog.init(ctx)
    DiagnosticLog.clear()
  }

  private fun session(playMethod: Int) = PlaybackSession("s1", "user", "item", null, "book", MediaTypeMetadata("Synthetic", false),
          DeviceInfo("d", "m", "x", 35, "0"), emptyList(), "Synthetic", null, null, 200.0, playMethod, 1L, 1L, 0L,
          mutableListOf(track(1, 0.0, "audio/mpeg"), track(2, 100.0, "audio/mp4")), 150.0, null, null, null, null, "https://abs.example.com:13378", null)

  private fun track(index: Int, offset: Double, mime: String) = AudioTrack(index, offset, 100.0, "t$index", "/t$index", mime, null, false, null, index)

  private fun httpError(status: Int): PlaybackException {
    val cause = HttpDataSource.InvalidResponseCodeException(status, null, null, emptyMap(), DataSpec(Uri.parse(url)), ByteArray(0))
    return PlaybackException("Source error", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
  }

  @Test fun describesTheErrorTrackAndSource() {
    assertEquals("onPlayerError: ERROR_CODE_IO_BAD_HTTP_STATUS (2004), cause HttpDataSource\$InvalidResponseCodeException, HTTP 404" +
            ", track index 1 of 2, position 50000 ms, MIME audio/mp4, stream, direct play",
            describePlayerError(httpError(404), session(PLAYMETHOD_DIRECTPLAY), 1, 50_000L))
  }

  @Test fun namesLocalAndTranscodedPlayback() {
    val error = PlaybackException(null, null, PlaybackException.ERROR_CODE_UNSPECIFIED)
    assertTrue(describePlayerError(error, session(PLAYMETHOD_LOCAL), 0, 0L).endsWith("MIME audio/mpeg, local"))
    assertTrue(describePlayerError(error, session(PLAYMETHOD_TRANSCODE), 0, 0L).endsWith("stream, transcode"))
  }

  @Test fun toleratesNoSessionNoCauseAndAnUnknownTrack() {
    val error = PlaybackException(null, null, PlaybackException.ERROR_CODE_UNSPECIFIED)
    assertTrue(describePlayerError(error, null, 0, 0L).contains("cause none, track index 0 of 0, position 0 ms, MIME unknown, no session"))
    assertTrue(describePlayerError(error, session(PLAYMETHOD_LOCAL), 7, 0L).contains("MIME unknown"))
  }

  @Test fun leavesOutMessagesThatNameTheServer() {
    val cause = IOException("Failed to open $url", UnknownHostException("Unable to resolve host \"abs.example.com\""))
    val line = describePlayerError(PlaybackException("Source error at $url", cause, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED), session(PLAYMETHOD_DIRECTPLAY), 0, 0L)
    assertTrue(line, line.contains("cause IOException < UnknownHostException"))
    listOf("abs.example.com", "SECRETTOKEN", "://", "/public/").forEach { assertFalse("$it in $line", line.contains(it)) }
  }

  @Test fun logsOnlyAPlainMimeType() {
    val error = PlaybackException(null, null, PlaybackException.ERROR_CODE_UNSPECIFIED)
    fun line(mime: String) = describePlayerError(error, session(PLAYMETHOD_LOCAL).apply { audioTracks[0].mimeType = mime }, 0, 0L)
    assertTrue(line("audio/mpeg; name=\"abs.example.com\"").endsWith("MIME audio/mpeg, local"))
    assertTrue(line("audio/mpeg\nabs.example.com").endsWith("MIME unknown, local"))
    assertTrue(line("https://abs.example.com/a").endsWith("MIME unknown, local"))
    assertTrue(line("abs.example.com/PrivateBook.mp3").endsWith("MIME unknown, local"))
  }

  @Test fun failedPlaybackIsLoggedAtTheDefaultLevelAndStillReported() {
    assertEquals(DiagnosticLog.Level.NORMAL, DiagnosticLog.level)
    val failures = mutableListOf<String>()
    playback.service.clientEventEmitter = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PlayerNotificationService.ClientEventEmitter::class.java)) { _, method, args ->
      if (method.name == "onPlaybackFailed") failures += args[0] as String
      null
    } as PlayerNotificationService.ClientEventEmitter
    playback.service.preparePlayer(playback.session(PLAYMETHOD_LOCAL, listOf("file:///missing/Private Book 1.mp3", "file:///missing/Private Book 2.mp3"), 102.0), false, null)
    playback.waitUntil { failures.isNotEmpty() }
    assertEquals(listOf("Source error"), failures)

    // The writer thread may already hold the entry, so wait for the file rather than flushing once
    var line: String? = null
    playback.waitUntil {
      DiagnosticLog.flushNow()
      line = DiagnosticLog.readTail(64 * 1024).first.lines().firstOrNull { it.contains("onPlayerError") }
      line != null
    }
    assertNotNull(line)
    assertTrue(line, line!!.contains("ERROR_CODE_IO_FILE_NOT_FOUND (2005), cause FileDataSource\$FileDataSourceException < FileNotFoundException"))
    assertTrue(line, line!!.endsWith("track index 1 of 2, position 2000 ms, MIME audio/mpeg, local"))
    assertFalse(line, line!!.contains("Private"))
  }
}
