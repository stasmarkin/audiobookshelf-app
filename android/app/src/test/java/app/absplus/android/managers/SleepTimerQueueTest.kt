package app.absplus.android.managers

import app.absplus.android.data.BookChapter
import app.absplus.android.data.PlaybackSession
import app.absplus.android.device.DeviceManager
import app.absplus.android.player.PlayerListener
import app.absplus.android.player.QueueFixture
import app.absplus.android.player.QueueFixture.Companion.entry
import com.google.android.exoplayer2.PlaybackParameters
import com.google.android.exoplayer2.Player
import java.util.Calendar
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SleepTimerQueueTest {
  private lateinit var f: QueueFixture
  private val service get() = f.service
  private val timer get() = f.service.sleepTimerManager
  private val minute = 60_000L

  @Before fun setup() { f = QueueFixture() }
  @After fun teardown() { f.close() }

  private fun load(session: PlaybackSession, positionMs: Long = 0L) {
    service.currentPlaybackSession = session
    f.playbackState = Player.STATE_READY
    f.position = positionMs
  }

  /** What PlayerListener does when the player starts playing. */
  private fun startPlaying() {
    f.playing = true
    timer.handleMediaPlayEvent(service.currentPlaybackSession!!.id)
  }

  private fun remaining() = f.events.last { it.first == "onSleepTimerSet" }.second as Int
  private fun ticks(seconds: Int) = repeat(seconds) { timer.tick() }
  private fun running() = timer.getSleepTimerTime() > 0L || SleepTimerManager::class.java.getDeclaredField("sleepTimerRunning").run { isAccessible = true; getBoolean(timer) }

  @Test fun aTimedTimerRunsOnThroughAQueueAdvanceAndRestartsOnAManualLaunch() {
    load(f.streamed("a"))
    startPlaying()
    assertTrue(timer.setManualSleepTimer(service.currentPlaybackSession!!.id, 30 * minute, false))
    ticks(600)
    service.playlistQueue = listOf(entry("a"), entry("b"))
    service.playlistQueueIndex = 0
    f.advance()
    f.answer(f.streamed("b"))
    startPlaying()
    ticks(1)
    // The running timer's own thread may add a tick of its own
    assertTrue("remaining ${remaining()}", remaining() in 20 * 60 - 5 until 20 * 60)
    assertFalse("consumed by the first play event", service.isQueueAdvance)

    load(f.streamed("c"))
    startPlaying()
    assertTrue("remaining ${remaining()}", remaining() in 30 * 60 - 5..30 * 60)
  }

  @Test fun onlyAnEndOfChapterTimerThatReachesTheDurationIsAtTheItemEnd() {
    load(f.streamed("a"))
    assertTrue(timer.setManualSleepTimer("s", 0L, true))
    assertTrue(timer.isAtItemEnd())

    val chapters = mutableListOf(BookChapter(0, 0.0, 300.0, "one"), BookChapter(1, 300.0, 600.0, "two"))
    load(f.streamed(null).apply { this.chapters = chapters })
    assertTrue(timer.setManualSleepTimer("s", 0L, true))
    assertFalse(timer.isAtItemEnd())
    f.position = 400_000L
    assertTrue(timer.setManualSleepTimer("s", 0L, true))
    assertTrue(timer.isAtItemEnd())
    assertTrue(timer.setManualSleepTimer("s", 30 * minute, false))
    assertFalse(timer.isAtItemEnd())
  }

  private fun autoSleepTimer(autoRewind: Boolean) {
    val settings = DeviceManager.deviceData.deviceSettings!!
    val now = Calendar.getInstance()
    settings.autoSleepTimer = true
    settings.autoSleepTimerStartTime = "%02d:00".format((now.get(Calendar.HOUR_OF_DAY) + 23) % 24)
    settings.autoSleepTimerEndTime = "%02d:00".format((now.get(Calendar.HOUR_OF_DAY) + 2) % 24)
    settings.sleepTimerLength = 0L
    settings.autoSleepTimerAutoRewind = autoRewind
  }

  /** The tick pauses in the last second of episode a, with b queued. */
  private fun pausedByTick() {
    f.ended(f.streamed("a"), entry("a"), entry("b"))
    load(service.currentPlaybackSession!!, 0L)
    startPlaying()
    if (!running()) assertTrue(timer.setManualSleepTimer(service.currentPlaybackSession!!.id, 0L, true))
    f.position = 599_500L
    ticks(1)
    assertFalse(f.playing)
    assertFalse(running())
    assertEquals(0, service.playlistQueueIndex)
  }

  /** Play 90 seconds later: the listener rewinds by the pause length first, then reports the play event. */
  private fun playAfter90Seconds() {
    f.position -= 10_000L
    f.playerCalls.clear()
    startPlaying()
  }

  @Test fun playAfterTheTickPausedAtTheEndDoesNotArmOnThatEndAgain() {
    pausedByTick()
    playAfter90Seconds()
    assertFalse(running())
    timer.checkAutoSleepTimer()
    assertFalse(running())
  }

  @Test fun neitherDoesTheAutoSleepTimerWithOrWithoutItsRewind() {
    for (autoRewind in listOf(false, true)) {
      autoSleepTimer(autoRewind)
      pausedByTick()
      val position = f.position
      playAfter90Seconds()
      timer.checkAutoSleepTimer()
      assertFalse("rewind=$autoRewind", running())
      assertEquals("rewind=$autoRewind", position - 10_000L, f.position)
    }
  }

  @Test fun pauseAndPlayJustBeforeTheEndKeepTheEndOfEpisodeTimer() {
    f.ended(f.streamed("a"), entry("a"), entry("b"))
    load(service.currentPlaybackSession!!)
    startPlaying()
    assertTrue(timer.setManualSleepTimer(service.currentPlaybackSession!!.id, 0L, true))
    f.position = 592_000L
    startPlaying()
    assertTrue(timer.isAtItemEnd())
    f.playing = false
    f.playbackState = Player.STATE_ENDED
    PlayerListener(service).onEvents(service.currentPlayer, stateChanged())
    f.settle()
    f.answer(f.streamed("b"))
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun aShakeAfterTheTickStoppedAtTheEndPlaysOnWithoutATimer() {
    pausedByTick()
    f.playerCalls.clear()
    timer.handleShake()
    assertEquals(listOf("play"), f.playerCalls)
    assertFalse(running())
  }

  @Test fun aShakeWhileTheNextItemStillLoadsStartsItPlaying() {
    f.ended(f.streamed("a"), entry("a"), entry("b"))
    load(service.currentPlaybackSession!!)
    startPlaying()
    assertTrue(timer.setManualSleepTimer(service.currentPlaybackSession!!.id, 0L, true))
    f.playing = false
    f.playbackState = Player.STATE_ENDED
    f.position = 600_000L
    PlayerListener(service).onEvents(service.currentPlayer, stateChanged())
    f.settle()
    timer.handleShake()
    f.answer(f.streamed("b"))
    assertTrue(f.prepared.single().playWhenReady)
    assertFalse(running())
  }

  @Test fun aTickSkippedAtHigherSpeedLoadsTheNextItemPaused() {
    f.ended(f.streamed("a"), entry("a"), entry("b"))
    load(service.currentPlaybackSession!!)
    startPlaying()
    service.currentPlaybackSession!!.let { assertTrue(timer.setManualSleepTimer(it.id, 0L, true)) }
    // At 1.6x the last tick saw more than a second left and the item ended before the next one
    f.playing = false
    f.playbackState = Player.STATE_ENDED
    f.position = 600_000L
    PlayerListener(service).onEvents(service.currentPlayer, stateChanged())
    f.settle()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(f.streamed("b"))
    assertFalse(f.prepared.single().playWhenReady)
    assertFalse(running())

    // The morning Play on the next item is an ordinary one
    f.events.clear()
    startPlaying()
    assertFalse(running())
  }

  @Test fun aSkippedTickWithNothingQueuedIsSilence() {
    f.ended(f.streamed("a"), entry("a"))
    load(service.currentPlaybackSession!!)
    startPlaying()
    assertTrue(timer.setManualSleepTimer(service.currentPlaybackSession!!.id, 0L, true))
    f.playbackState = Player.STATE_ENDED
    PlayerListener(service).onEvents(service.currentPlayer, stateChanged())
    f.settle()
    assertFalse(running())
    assertTrue(service.playlistQueue.isEmpty())
    assertTrue(f.requests.isEmpty())
    assertTrue(f.events.any { it.first == "onSleepTimerEnded" })
  }

  private fun stateChanged() = Player.Events(com.google.android.exoplayer2.util.FlagSet.Builder().add(Player.EVENT_PLAYBACK_STATE_CHANGED).build())

  @Test fun aManualTimerWorksAfterTheEndAndAFailedOneIsNotLeftRunning() {
    pausedByTick()
    f.position = 100_000L
    assertTrue(timer.setManualSleepTimer(service.currentPlaybackSession!!.id, 0L, true))
    assertTrue(timer.isAtItemEnd())

    timer.cancelSleepTimer()
    f.position = 599_000L
    assertFalse(timer.setManualSleepTimer(service.currentPlaybackSession!!.id, 0L, true))
    assertFalse(running())
  }

  @Test fun addedTimeIsNotCutToTheItemWhenSomethingIsQueued() {
    for (queued in listOf(true, false)) {
      load(f.streamed("a"), 420_000L)
      service.playlistQueue = if (queued) listOf(entry("a"), entry("b")) else emptyList()
      service.playlistQueueIndex = if (queued) 0 else -1
      assertTrue(timer.setManualSleepTimer("s", 3 * minute, false))
      timer.increaseSleepTime(5 * minute)
      assertEquals(if (queued) 8 * 60 else 3 * 60, remaining())
    }
    load(f.streamed("a"), 420_000L)
    service.playlistQueue = listOf(entry("a"), entry("b"))
    service.playlistQueueIndex = 0
    assertTrue(timer.setManualSleepTimer("s", 0L, true))
    timer.increaseSleepTime(5 * minute)
    assertEquals(600_000L, timer.getSleepTimerTime())
  }
}
