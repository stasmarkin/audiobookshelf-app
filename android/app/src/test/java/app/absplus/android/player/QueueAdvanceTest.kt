package app.absplus.android.player

import app.absplus.android.data.StreamingUsingCellularSetting.ALWAYS
import app.absplus.android.data.StreamingUsingCellularSetting.ASK
import app.absplus.android.data.StreamingUsingCellularSetting.NEVER
import app.absplus.android.device.DeviceManager
import app.absplus.android.player.QueueFixture.Companion.entry
import app.absplus.android.player.QueueFixture.Companion.local
import com.google.android.exoplayer2.Player
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueAdvanceTest {
  private lateinit var f: QueueFixture
  private val service get() = f.service

  @Before fun setup() { f = QueueFixture() }
  @After fun teardown() { f.close() }

  private val a get() = f.streamed("a", currentTime = 600.0)
  private val b get() = f.streamed("b")
  private fun queueAB() = f.ended(a, entry("a"), entry("b"))
  private fun logged(text: String) = ShadowLog.getLogs().any { it.tag == "AbsLogger" && it.msg.contains(text) }
  private fun failTimes(count: Int) = repeat(count) { f.answer(null); f.idle(10) }

  @Test fun forbiddenCellularDataLeavesTheIndexAndAsksNothingOfTheServer() {
    queueAB()
    f.onCellular(NEVER)
    service.advancePlaylistQueue()
    assertEquals(0, service.playlistQueueIndex)
    assertTrue(f.requests.isEmpty())
    assertEquals(listOf("cellular"), f.stops)
    assertTrue(logged("Queue advance stopped: cellular"))
    // Allowed now: the same Play moves on
    DeviceManager.deviceData.deviceSettings!!.streamingUsingCellular = ALWAYS
    service.play()
    assertEquals(1, service.playlistQueueIndex)
    assertEquals(1, f.requests.size)
  }

  @Test fun thePlayerButtonDoesNotShowAsPlayingWhenTheQueueStaysStopped() {
    f.onCellular(NEVER)
    queueAB()
    assertFalse(service.playPause())
    DeviceManager.deviceData.deviceSettings!!.streamingUsingCellular = ALWAYS
    assertTrue(service.playPause())
  }

  @Test fun askAllowsCellularOnlyAfterAStreamedItem() {
    f.onCellular(ASK)
    queueAB()
    service.advancePlaylistQueue()
    assertEquals(1, f.requests.size)
    f.answer(b)

    f.requests.clear()
    val downloaded = f.download("a").let { it.getPlaybackSession((it.media as app.absplus.android.data.Podcast).episodes!![0], service.getDeviceInfo()) }
    f.ended(downloaded, local("a"), entry("b"))
    service.advancePlaylistQueue()
    assertTrue(f.requests.isEmpty())
    assertEquals(listOf("cellular"), f.stops)
  }

  @Test fun theIndexGoesBackOnlyAfterTheThirdRetryFails() {
    queueAB()
    service.advancePlaylistQueue()
    failTimes(3)
    assertEquals(4, f.requests.size)
    assertEquals(1, service.playlistQueueIndex)
    assertTrue(f.stops.isEmpty())
    f.answer(null)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("server"), f.stops)
    assertTrue(logged("Queue advance stopped: server"))

    service.play()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(b)
    assertEquals("b", f.prepared.single().session.episodeId)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun theLastRetryCanStillSucceed() {
    queueAB()
    service.advancePlaylistQueue()
    failTimes(3)
    f.answer(b)
    assertEquals(1, f.prepared.size)
    assertEquals(1, service.playlistQueueIndex)
  }

  @Test fun aFailedAdvanceLeavesTheEndedEpisodesProgressAlone() {
    val show = f.download("a")
    val ended = show.getPlaybackSession((show.media as app.absplus.android.data.Podcast).episodes!![0], service.getDeviceInfo()).apply { currentTime = 600.0 }
    val finished = ended.getNewLocalMediaProgress().apply { currentTime = 600.0; progress = 1.0; isFinished = true; lastUpdate = 5L }
    DeviceManager.dbManager.saveLocalMediaProgress(finished)
    service.mediaProgressSyncer.currentPlaybackSession = ended.clone()
    f.ended(ended, local("a"), entry("b"))
    service.advancePlaylistQueue()
    f.position = 0L
    failTimes(4)
    val after = DeviceManager.dbManager.getLocalMediaProgress(finished.id)!!
    assertTrue(after.isFinished)
    assertEquals(600.0, after.currentTime, 0.0)
    assertNull(service.mediaProgressSyncer.currentPlaybackSession)
  }

  @Test fun aRemovedDownloadIsSkipped() {
    f.download("a", "c")
    f.ended(a, entry("a"), local("b"), local("c"))
    service.advancePlaylistQueue()
    assertEquals("c", f.prepared.single().session.localEpisodeId)
    assertEquals(2, service.playlistQueueIndex)
    assertTrue(f.stops.isEmpty())
  }

  @Test fun aRemovedPodcastRecordIsSkippedToo() {
    f.ended(a, entry("a"), local("b"), entry("c"))
    service.advancePlaylistQueue()
    assertEquals("c", f.requests.single().first.episodeId)
    assertEquals(2, service.playlistQueueIndex)
  }

  @Test fun skippingIntoForbiddenDataReturnsToTheEndedItem() {
    f.onCellular(NEVER)
    f.ended(a, entry("a"), local("b"), entry("c"))
    service.advancePlaylistQueue()
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("cellular"), f.stops)
  }

  @Test fun anUnavailableSdCardStopsAndClearsTheQueue() {
    f.download("b", folderId = "appsd-ABCD-1234-podcast")
    f.ended(a, entry("a"), local("b"), entry("c"))
    service.advancePlaylistQueue()
    assertTrue(service.playlistQueue.isEmpty())
    assertTrue(f.requests.isEmpty())
    assertEquals(listOf("missing"), f.stops)
  }

  @Test fun aBookWithoutItsDownloadStillClearsTheQueue() {
    f.ended(f.streamed(null), entry(null), entry(null, "local_book"), entry(null, "next"))
    service.advancePlaylistQueue()
    assertTrue(service.playlistQueue.isEmpty())
    assertEquals(listOf("missing"), f.stops)
  }

  @Test fun theLastEntryOfASeriesEndsTheQueueAndPlayStaysAsBefore() {
    f.ended(f.streamed(null), entry(null, "first"), entry(null), index = 1)
    service.advancePlaylistQueue()
    assertTrue(service.playlistQueue.isEmpty())
    assertTrue(f.requests.isEmpty() && f.stops.isEmpty())
    service.play()
    assertEquals("a finished book is not rewound", listOf("play"), f.playerCalls)
  }

  @Test fun playOnAnEndedItemMovesOnAndDoesNothingWhileRetriesRun() {
    queueAB()
    service.play()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(null)
    service.play()
    service.advancePlaylistQueue()
    assertEquals(1, service.playlistQueueIndex)
    assertEquals(1, f.requests.size)
    assertTrue(f.playerCalls.isEmpty())
  }

  @Test fun playReplaysAnEndedEpisodeWithNothingAfterIt() {
    f.ended(a)
    service.play()
    assertEquals(listOf("seekTo 0", "play"), f.playerCalls)
  }

  @Test fun choosingTheEndedEpisodeReplaysItWhateverIsQueued() {
    f.onCellular(NEVER)
    queueAB()
    service.play(restartIfEnded = true)
    assertEquals(listOf("seekTo 0", "play"), f.playerCalls)
    assertEquals(0, service.playlistQueueIndex)
    assertTrue(f.stops.isEmpty())
  }

  @Test fun choosingTheEndedEpisodeDuringRetriesEndsThemAndReturnsTheIndex() {
    queueAB()
    service.advancePlaylistQueue()
    service.play(restartIfEnded = true)
    assertEquals(0, service.playlistQueueIndex)
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
  }

  @Test fun theNotificationPlayMovesOnWithoutRewinding() {
    queueAB()
    val notification = service.notificationControls(service.currentPlayer)
    notification.seekToDefaultPosition()
    notification.play()
    assertTrue(f.playerCalls.isEmpty())
    assertEquals(1, f.requests.size)
    notification.seekToDefaultPosition()
    assertTrue("not rewound while the next item is loading", f.playerCalls.isEmpty())
  }

  @Test fun theNotificationStillRewindsAFinishedBookWithNothingQueued() {
    f.ended(f.streamed(null))
    val notification = service.notificationControls(service.currentPlayer)
    notification.seekToDefaultPosition()
    notification.play()
    assertEquals(listOf("rewind", "play"), f.playerCalls)
  }

  @Test fun anUpNextEditThatKeepsTheCurrentEntryLetsTheAdvanceFinish() {
    queueAB()
    service.advancePlaylistQueue()
    f.answer(null)
    service.playlistQueue = listOf(entry("a"), entry("b"), entry("x"))
    f.idle(10)
    f.answer(b)
    assertEquals(1, f.prepared.size)
  }

  @Test fun removingTheTargetEndsTheAttemptAndPlayWorksAgain() {
    queueAB()
    service.advancePlaylistQueue()
    service.playlistQueue = listOf(entry("a"), entry("x"))
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("missing"), f.stops)
    service.play()
    assertEquals("x", f.requests.last().first.episodeId)
  }

  @Test fun aStaleAnswerLeavesANewerAttemptAlone() {
    queueAB()
    service.advancePlaylistQueue()
    val old = f.requests.last().second
    service.play(restartIfEnded = true)
    f.playbackState = Player.STATE_ENDED
    service.advancePlaylistQueue()
    old(b)
    f.idle()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(b)
    assertEquals(1, f.prepared.size)
  }

  @Test fun playDuringAPausedAdvanceStartsTheNextEpisodePlaying() {
    queueAB()
    service.advancePlaylistQueue(playWhenReady = false)
    f.answer(null)
    service.play()
    f.idle(10)
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
    assertFalse("an explicit Play treats the timer as usual", service.isQueueAdvance)
  }

  @Test fun pauseDuringAnAdvanceLoadsTheNextEpisodePaused() {
    queueAB()
    service.advancePlaylistQueue()
    service.pause()
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
    assertFalse(service.isQueueAdvance)

    f.prepared.clear()
    queueAB()
    service.advancePlaylistQueue()
    service.pause()
    service.play()
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun aSessionThatArrivesAfterTheAdvanceWasCanceledIsClosed() {
    val closed = mutableListOf<String>()
    service.closeUnusedSession = { closed += it }
    queueAB()
    service.advancePlaylistQueue()
    service.seekPlayer(100_000L)
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
    assertEquals(listOf(b.id), closed)
  }

  @Test fun aToggleAfterPlayWhileLoadingPausesAgain() {
    queueAB()
    service.advancePlaylistQueue(playWhenReady = false)
    assertTrue(service.playPause())
    assertFalse(service.playPause())
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun aToggleAfterPlayOnAStoppedQueuePausesAgain() {
    queueAB()
    service.advancePlaylistQueue()
    failTimes(4)
    assertTrue(service.playPause())
    f.answer(null)
    assertFalse(service.playPause())
    f.idle(10)
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun aPendingPlayThatIsPausedFromOutsideIsReportedToTheUi() {
    val unplug = {
      f.ctx.sendBroadcast(android.content.Intent(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
      f.idle()
    }
    for (pause in listOf({ service.pause() }, unplug)) {
      queueAB()
      service.advancePlaylistQueue(playWhenReady = false)
      service.play()
      f.events.clear()
      pause()
      assertEquals(listOf<Any?>(false), f.events.filter { it.first == "onPlayingUpdate" }.map { it.second })
      service.playlistQueue = emptyList()
    }
  }

  @Test fun unpluggedHeadphonesWhileLoadingLeaveTheNextEpisodePaused() {
    queueAB()
    service.advancePlaylistQueue()
    f.ctx.sendBroadcast(android.content.Intent(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    f.idle()
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun aLateAnswerForTheSessionInUseDoesNotCloseIt() {
    val closed = mutableListOf<String>()
    service.closeUnusedSession = { closed += it }
    queueAB()
    service.advancePlaylistQueue()
    service.seekPlayer(100_000L)
    service.currentPlaybackSession = b
    f.answer(b)
    assertTrue(closed.isEmpty())
    assertTrue(f.prepared.isEmpty())
  }

  @Test fun cellularDataIsCheckedBeforeEveryRetry() {
    queueAB()
    service.advancePlaylistQueue()
    f.answer(null)
    f.onCellular(NEVER)
    f.idle(10)
    assertEquals(1, f.requests.size)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("cellular"), f.stops)
  }

  @Test fun aSessionThatArrivesOverForbiddenDataIsClosedUnused() {
    val closed = mutableListOf<String>()
    service.closeUnusedSession = { closed += it }
    queueAB()
    service.advancePlaylistQueue()
    f.onCellular(NEVER)
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
    assertEquals(listOf(b.id), closed)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("cellular"), f.stops)
  }

  @Test fun aStoppedAdvancePausesTheEndedPlayerAndPlayStillMovesOn() {
    queueAB()
    service.advancePlaylistQueue()
    failTimes(4)
    assertEquals(listOf("pause"), f.playerCalls)
    service.play()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(b)
    assertEquals("b", f.prepared.single().session.episodeId)
  }

  @Test fun theEndOfTheQueueLeavesThePlayerAlone() {
    f.ended(f.streamed(null), entry(null, "first"), entry(null), index = 1)
    service.advancePlaylistQueue()
    assertTrue(f.playerCalls.isEmpty())
  }

  @Test fun seekingBackDuringRetriesKeepsTheEndedEpisode() {
    queueAB()
    service.advancePlaylistQueue()
    f.answer(null)
    service.seekPlayer(100_000L)
    f.playbackState = Player.STATE_READY
    f.idle(10)
    assertEquals(1, f.requests.size)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("seek"), f.stops)
    service.play()
    assertEquals(listOf("seekTo 100000", "play"), f.playerCalls)
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
  }

  @Test fun clearingClosingOrANewLaunchMakesTheAnswerStale() {
    val interruptions: List<Pair<String, () -> Unit>> = listOf(
      // The same entry again afterwards: only the attempt number tells the old answer apart
      "clear" to { service.playlistQueue = emptyList(); service.playlistQueue = listOf(entry("a"), entry("b")); service.playlistQueueIndex = 1 },
      "close" to { service.closePlayback(); service.playlistQueue = listOf(entry("a"), entry("b")); service.playlistQueueIndex = 1 },
      "new launch of the same episode" to { service.preparePlayer(b, false, 1f) }
    )
    for ((name, interrupt) in interruptions) {
      f.prepared.clear()
      queueAB()
      service.advancePlaylistQueue()
      interrupt()
      f.answer(b)
      assertTrue(name, f.prepared.isEmpty())
    }
  }

  @Test fun aPausedAdvancePreparesTheNextItemPaused() {
    f.download("b")
    f.ended(a, entry("a"), local("b"))
    service.advancePlaylistQueue(playWhenReady = false)
    assertFalse(f.prepared.last().playWhenReady)
    assertFalse(service.isQueueAdvance)

    queueAB()
    service.advancePlaylistQueue(playWhenReady = false)
    f.answer(null)
    f.idle(10)
    f.answer(b)
    assertFalse(f.prepared.last().playWhenReady)
    assertFalse(service.isQueueAdvance)
  }
}
