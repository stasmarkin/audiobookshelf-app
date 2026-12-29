package app.absplus.android.player

import android.net.Uri
import app.absplus.android.data.PlaybackSession
import app.absplus.android.data.ServerConnectionConfig
import app.absplus.android.device.DeviceManager
import com.google.android.exoplayer2.Timeline
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * preparePlayer gives every track of a book the same source settings. An MP3 with a Xing header but no seek table is
 * only seekable with constant bitrate seeking enabled, so the real player shows whether a later track has it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrackMediaSourcesTest {
  @get:Rule val tmp = TemporaryFolder()
  @get:Rule val playback = PlaybackServiceFixture()

  /** 200 frames of 128 kbit/s 44.1 kHz MPEG-1 Layer III (5.2 s); the first holds a Xing header with a frame count only. */
  private fun mp3WithoutSeekTable(): ByteArray {
    val frameSize = 417
    val out = ByteBuffer.allocate(frameSize * 200)
    for (i in 0 until 200) out.putInt(i * frameSize, 0xFFFB9000.toInt())
    out.position(4 + 32)
    out.put("Xing".toByteArray()).putInt(1).putInt(199)
    return out.array()
  }

  /** 100 s of 32 kbit/s after ten frames of 128 kbit/s, by whose bitrate it would last 25 s. */
  private fun variableBitrateMp3(): ByteArray {
    val out = ByteBuffer.allocate(10 * 417 + 3818 * 104)
    for (i in 0 until 10) out.putInt(i * 417, 0xFFFB9000.toInt())
    for (i in 0 until 3818) out.putInt(10 * 417 + i * 104, 0xFFFB1000.toInt())
    return out.array()
  }

  private fun assertSeekableAt(session: PlaybackSession, track: Int, positionMs: Long) {
    val player = playback.service.mPlayer
    playback.service.preparePlayer(session, false, null)
    val window = Timeline.Window()
    playback.waitUntil { player.playerError != null || !player.currentTimeline.getWindow(track, window).isPlaceholder }
    assertNull(player.playerError)
    assertEquals(session.audioTracks.size, player.mediaItemCount)
    assertFalse("track $track was not prepared", window.isPlaceholder)
    assertTrue("track $track is not seekable", window.isSeekable)
    assertEquals(track, player.currentMediaItemIndex)
    assertEquals(positionMs, player.currentPosition)
  }

  /** Answers every request with [body], or 404 without one, and records the request headers by path. */
  private fun withServer(body: ByteArray?, block: (address: String, requests: Map<String, List<String>>) -> Unit) {
    val requests = ConcurrentHashMap<String, List<String>>()
    ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
      thread(isDaemon = true) {
        while (!server.isClosed) {
          try {
            server.accept().use { socket ->
              val lines = generateSequence(socket.getInputStream().bufferedReader()::readLine).takeWhile { it.isNotEmpty() }.toList()
              if (lines.isNotEmpty()) requests[lines[0].split(' ')[1].substringBefore('?')] = lines.drop(1)
              val status = if (body == null) "404 Not Found" else "200 OK"
              socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: audio/mpeg\r\nContent-Length: ${body?.size ?: 0}\r\nConnection: close\r\n\r\n".toByteArray())
                body?.let { write(it) }
                flush()
              }
            }
          } catch (_: IOException) {
            // The player closes connections it no longer needs
          }
        }
      }
      block("http://127.0.0.1:${server.localPort}", requests)
    }
  }

  private fun localFiles(bytes: ByteArray = mp3WithoutSeekTable()) =
          (0..1).map { i -> Uri.fromFile(File(tmp.root, "t$i.mp3").apply { writeBytes(bytes) }).toString() }

  @Test fun firstLocalTrackIsSeekable() = assertSeekableAt(playback.session(PLAYMETHOD_LOCAL, localFiles(), 2.0), 0, 2_000L)

  @Test fun laterLocalTrackIsSeekable() = assertSeekableAt(playback.session(PLAYMETHOD_LOCAL, localFiles(), 102.0), 1, 2_000L)

  @Test fun startsNearTheEndOfATrackLongerThanItsBitrateSuggests() =
          assertSeekableAt(playback.session(PLAYMETHOD_LOCAL, localFiles(variableBitrateMp3()), 190.0), 1, 90_000L)

  @Test fun laterDirectPlayTrackIsSeekable() = withServer(mp3WithoutSeekTable()) { address, _ ->
    assertSeekableAt(playback.session(PLAYMETHOD_DIRECTPLAY, listOf("/t0.mp3", "/t1.mp3"), 102.0, address), 1, 2_000L)
  }

  @Test fun laterTranscodedTrackIsRequestedWithTheToken() = withServer(null) { address, requests ->
    DeviceManager.serverConnectionConfig = ServerConnectionConfig("A", 0, "Synthetic", address, null, "user", "synthetic", "synthetic-token", null)
    val session = playback.session(PLAYMETHOD_TRANSCODE, listOf("/hls/a.m3u8", "/hls/b.m3u8"), 102.0, address, "application/vnd.apple.mpegurl")
    playback.service.preparePlayer(session, false, null)
    playback.waitUntil { requests.containsKey("/hls/b.m3u8") }
    val headers = requests["/hls/b.m3u8"]
    assertNotNull("requested: ${requests.keys}", headers)
    assertTrue("$headers", headers!!.contains("Authorization: Bearer synthetic-token"))
  }
}
