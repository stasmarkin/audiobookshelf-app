package app.absplus.android.player

import app.absplus.android.data.StreamingUsingCellularSetting.ALWAYS
import app.absplus.android.data.StreamingUsingCellularSetting.ASK
import app.absplus.android.data.StreamingUsingCellularSetting.NEVER
import app.absplus.android.device.DeviceManager
import app.absplus.android.media.SyncResult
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
    f.advance()
    assertEquals(0, service.playlistQueueIndex)
    assertTrue(f.requests.isEmpty())
    assertEquals(listOf("cellular"), f.stops)
    assertTrue(logged("Queue advance stopped: cellular"))
    // Allowed now: the same Play moves on
    DeviceManager.deviceData.deviceSettings!!.streamingUsingCellular = ALWAYS
    f.play()
    assertEquals(1, service.playlistQueueIndex)
    assertEquals(1, f.requests.size)
  }

  @Test fun thePlayerButtonDoesNotShowAsPlayingWhenTheQueueStaysStopped() {
    f.onCellular(NEVER)
    queueAB()
    // The source is only known once the copies are read: the UI is told by the stop event
    f.playPause()
    assertEquals(listOf("cellular"), f.stops)
    assertFalse(service.isPlayPending())
    DeviceManager.deviceData.deviceSettings!!.streamingUsingCellular = ALWAYS
    assertTrue(f.playPause())
  }

  @Test fun askAllowsCellularOnlyAfterAStreamedItem() {
    f.onCellular(ASK)
    queueAB()
    f.advance()
    assertEquals(1, f.requests.size)
    f.answer(b)

    f.requests.clear()
    val downloaded = f.download("a").let { it.getPlaybackSession((it.media as app.absplus.android.data.Podcast).episodes!![0], service.getDeviceInfo()) }
    f.ended(downloaded, local("a"), entry("b"))
    f.advance()
    assertTrue(f.requests.isEmpty())
    assertEquals(listOf("cellular"), f.stops)
  }

  @Test fun theIndexGoesBackOnlyAfterTheThirdRetryFails() {
    queueAB()
    f.advance()
    failTimes(3)
    assertEquals(4, f.requests.size)
    assertEquals(1, service.playlistQueueIndex)
    assertTrue(f.stops.isEmpty())
    f.answer(null)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("server"), f.stops)
    assertTrue(logged("Queue advance stopped: server"))

    f.play()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(b)
    assertEquals("b", f.prepared.single().session.episodeId)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun theLastRetryCanStillSucceed() {
    queueAB()
    f.advance()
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
    f.advance()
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
    f.advance()
    assertEquals("c", f.prepared.single().session.localEpisodeId)
    assertEquals(2, service.playlistQueueIndex)
    assertTrue(f.stops.isEmpty())
  }

  @Test fun aRemovedPodcastRecordIsSkippedToo() {
    f.ended(a, entry("a"), local("b"), entry("c"))
    f.advance()
    assertEquals("c", f.requests.single().first.episodeId)
    assertEquals(2, service.playlistQueueIndex)
  }

  @Test fun skippingIntoForbiddenDataReturnsToTheEndedItem() {
    f.onCellular(NEVER)
    f.ended(a, entry("a"), local("b"), entry("c"))
    f.advance()
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("cellular"), f.stops)
  }

  @Test fun anUnavailableSdCardStopsAndClearsTheQueue() {
    f.download("b", folderId = "appsd-ABCD-1234-podcast")
    f.ended(a, entry("a"), local("b"), entry("c"))
    f.advance()
    assertTrue(service.playlistQueue.isEmpty())
    assertTrue(f.requests.isEmpty())
    assertEquals(listOf("missing"), f.stops)
  }

  @Test fun aBookWithoutItsDownloadStillClearsTheQueue() {
    f.ended(f.streamed(null), entry(null), entry(null, "local_book"), entry(null, "next"))
    f.advance()
    assertTrue(service.playlistQueue.isEmpty())
    assertEquals(listOf("missing"), f.stops)
  }

  @Test fun theLastEntryOfASeriesEndsTheQueueAndPlayStaysAsBefore() {
    f.ended(f.streamed(null), entry(null, "first"), entry(null), index = 1)
    f.advance()
    assertTrue(service.playlistQueue.isEmpty())
    assertTrue(f.requests.isEmpty() && f.stops.isEmpty())
    f.play()
    assertEquals("a finished book is not rewound", listOf("play"), f.playerCalls)
  }

  @Test fun playOnAnEndedItemMovesOnAndDoesNothingWhileRetriesRun() {
    queueAB()
    f.play()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(null)
    f.play()
    f.advance()
    assertEquals(1, service.playlistQueueIndex)
    assertEquals(1, f.requests.size)
    assertTrue(f.playerCalls.isEmpty())
  }

  @Test fun playReplaysAnEndedEpisodeWithNothingAfterIt() {
    f.ended(a)
    f.play()
    assertEquals(listOf("seekTo 0", "play"), f.playerCalls)
  }

  @Test fun choosingTheEndedEpisodeReplaysItWhateverIsQueued() {
    f.onCellular(NEVER)
    queueAB()
    f.play(restartIfEnded = true)
    assertEquals(listOf("seekTo 0", "play"), f.playerCalls)
    assertEquals(0, service.playlistQueueIndex)
    assertTrue(f.stops.isEmpty())
  }

  @Test fun choosingTheEndedEpisodeDuringRetriesEndsThemAndReturnsTheIndex() {
    queueAB()
    f.advance()
    f.play(restartIfEnded = true)
    assertEquals(0, service.playlistQueueIndex)
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
  }

  @Test fun theNotificationPlayMovesOnWithoutRewinding() {
    queueAB()
    val notification = service.notificationControls(service.currentPlayer)
    notification.seekToDefaultPosition()
    notification.play()
    f.settle()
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
    f.advance()
    f.answer(null)
    service.playlistQueue = listOf(entry("a"), entry("b"), entry("x"))
    f.idle(10)
    f.answer(b)
    assertEquals(1, f.prepared.size)
  }

  @Test fun removingTheTargetEndsTheAttemptAndPlayWorksAgain() {
    queueAB()
    f.advance()
    service.playlistQueue = listOf(entry("a"), entry("x"))
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("missing"), f.stops)
    f.play()
    assertEquals("x", f.requests.last().first.episodeId)
  }

  @Test fun aStaleAnswerLeavesANewerAttemptAlone() {
    queueAB()
    f.advance()
    val old = f.requests.last().second
    f.play(restartIfEnded = true)
    f.playbackState = Player.STATE_ENDED
    f.advance()
    old(b)
    f.idle()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(b)
    assertEquals(1, f.prepared.size)
  }

  @Test fun playDuringAPausedAdvanceStartsTheNextEpisodePlaying() {
    queueAB()
    f.advance(playWhenReady = false)
    f.answer(null)
    f.play()
    f.idle(10)
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
    assertFalse("an explicit Play treats the timer as usual", service.isQueueAdvance)
  }

  @Test fun pauseDuringAnAdvanceLoadsTheNextEpisodePaused() {
    queueAB()
    f.advance()
    service.pause()
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
    assertFalse(service.isQueueAdvance)

    f.prepared.clear()
    queueAB()
    f.advance()
    service.pause()
    f.play()
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun aSessionThatArrivesAfterTheAdvanceWasCanceledIsClosed() {
    val closed = mutableListOf<String>()
    service.closeUnusedSession = { session, _ -> closed += session.id }
    queueAB()
    f.advance()
    service.seekPlayer(100_000L)
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
    assertEquals(listOf(b.id), closed)
  }

  @Test fun aToggleAfterPlayWhileLoadingPausesAgain() {
    queueAB()
    f.advance(playWhenReady = false)
    assertTrue(f.playPause())
    assertFalse(f.playPause())
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun aToggleAfterPlayOnAStoppedQueuePausesAgain() {
    queueAB()
    f.advance()
    failTimes(4)
    assertTrue(f.playPause())
    f.answer(null)
    assertFalse(f.playPause())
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
      f.advance(playWhenReady = false)
      f.play()
      f.events.clear()
      pause()
      assertEquals(listOf<Any?>(false), f.events.filter { it.first == "onPlayingUpdate" }.map { it.second })
      service.playlistQueue = emptyList()
    }
  }

  @Test fun unpluggedHeadphonesWhileLoadingLeaveTheNextEpisodePaused() {
    queueAB()
    f.advance()
    f.ctx.sendBroadcast(android.content.Intent(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    f.idle()
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun aLateAnswerForTheSessionInUseDoesNotCloseIt() {
    val closed = mutableListOf<String>()
    service.closeUnusedSession = { session, _ -> closed += session.id }
    queueAB()
    f.advance()
    service.seekPlayer(100_000L)
    service.currentPlaybackSession = b
    f.answer(b)
    assertTrue(closed.isEmpty())
    assertTrue(f.prepared.isEmpty())
  }

  @Test fun cellularDataIsCheckedBeforeEveryRetry() {
    queueAB()
    f.advance()
    f.answer(null)
    f.onCellular(NEVER)
    f.idle(10)
    assertEquals(1, f.requests.size)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("cellular"), f.stops)
  }

  @Test fun aSessionThatArrivesOverForbiddenDataIsClosedUnused() {
    val closed = mutableListOf<String>()
    service.closeUnusedSession = { session, _ -> closed += session.id }
    queueAB()
    f.advance()
    f.onCellular(NEVER)
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
    assertEquals(listOf(b.id), closed)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("cellular"), f.stops)
  }

  @Test fun aStoppedAdvancePausesTheEndedPlayerAndPlayStillMovesOn() {
    queueAB()
    f.advance()
    failTimes(4)
    assertEquals(listOf("pause"), f.playerCalls)
    f.play()
    assertEquals(1, service.playlistQueueIndex)
    f.answer(b)
    assertEquals("b", f.prepared.single().session.episodeId)
  }

  @Test fun theEndOfTheQueueLeavesThePlayerAlone() {
    f.ended(f.streamed(null), entry(null, "first"), entry(null), index = 1)
    f.advance()
    assertTrue(f.playerCalls.isEmpty())
  }

  @Test fun seekingBackDuringRetriesKeepsTheEndedEpisode() {
    queueAB()
    f.advance()
    f.answer(null)
    service.seekPlayer(100_000L)
    f.playbackState = Player.STATE_READY
    f.idle(10)
    assertEquals(1, f.requests.size)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("seek"), f.stops)
    f.play()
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
      f.advance()
      interrupt()
      f.answer(b)
      assertTrue(name, f.prepared.isEmpty())
    }
  }

  @Test fun aPausedAdvancePreparesTheNextItemPaused() {
    f.download("b")
    f.ended(a, entry("a"), local("b"))
    f.advance(playWhenReady = false)
    assertFalse(f.prepared.last().playWhenReady)
    assertFalse(service.isQueueAdvance)

    queueAB()
    f.advance(playWhenReady = false)
    f.answer(null)
    f.idle(10)
    f.answer(b)
    assertFalse(f.prepared.last().playWhenReady)
    assertFalse(service.isQueueAdvance)
  }

  // --- waiting for the server between two items ---

  @Test fun aServerThatRefusesAfterTheWaitReturnsToTheEndedItemInsteadOfSkipping() {
    f.serverAway()
    f.ended(a, entry("a"), entry("b"), entry("c"))
    f.advance()
    assertEquals(1, service.playlistQueueIndex)
    assertTrue(service.awaiting.isAwaiting)
    f.serverBack()
    failTimes(4)
    assertEquals(0, service.playlistQueueIndex)
    assertEquals(listOf("server"), f.stops)
    f.play()
    assertEquals("b", f.requests.last().first.episodeId)
  }

  @Test fun anAdvanceThatWaitedIsStillAnAdvanceForTheSleepTimer() {
    f.serverAway()
    queueAB()
    f.advance()
    f.serverBack()
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
    assertTrue(service.isQueueAdvance)
  }

  @Test fun aPauseDuringTheWaitLoadsTheNextItemPaused() {
    f.serverAway()
    queueAB()
    f.advance()
    service.pause()
    f.serverBack()
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun cellularDataForbiddenAfterTheWaitKeepsWaiting() {
    f.serverAway()
    queueAB()
    f.advance()
    f.serverBack()
    f.onCellular(NEVER)
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
    assertTrue(service.awaiting.isAwaiting)
    assertEquals(1, service.playlistQueueIndex)
  }

  // --- an item left before its end (marked finished) ---

  private fun leaveA() {
    queueAB()
    f.playbackState = Player.STATE_READY
    f.playing = true
    service.endCurrentItem {}
    f.settle()
    f.playing = false
  }

  @Test fun playWhileTheNextItemLoadsNeverResumesTheItemThatWasLeft() {
    leaveA()
    f.playerCalls.clear()
    service.pause()
    f.play()
    assertFalse("play" in f.playerCalls)
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun removingTheNextItemWhileItLoadsClosesTheItemThatWasLeft() {
    leaveA()
    service.playlistQueue = listOf(entry("a"))
    f.answer(b)
    assertTrue(f.prepared.isEmpty())
    assertNull(service.currentPlaybackSession)
  }

  @Test fun leavingTheEndedItemWhileTheNextLoadsKeepsTheNextAndClosesOnlyOnFailure() {
    f.ended(a, entry("a"), entry("b"), entry("c"))
    f.advance()
    var synced = 0
    service.endCurrentItem { synced++ }
    f.settle()
    assertEquals(1, synced)
    assertEquals("nothing is skipped", 1, service.playlistQueueIndex)
    f.answer(b)
    assertEquals("b", f.prepared.single().session.episodeId)

    f.ended(a, entry("a"), entry("b"))
    f.advance()
    service.endCurrentItem {}
    failTimes(4)
    assertNull(service.currentPlaybackSession)
  }

  // --- the UI is told, and the last request wins ---

  @Test fun anAdvanceThatRunsOutOfItemsIsReported() {
    f.ended(a, entry("a"), local("b"))
    f.advance()
    assertTrue(service.playlistQueue.isEmpty())
    assertEquals(listOf("missing"), f.stops)
  }

  @Test fun losingAudioFocusAfterPlayWhileLoadingLeavesTheNextItemPaused() {
    queueAB()
    f.advance(playWhenReady = false)
    f.play()
    service.onPlayWhenReadyOff()
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  // --- another app starts playing after the service paused the item that was left ---

  private fun otherAppStarts() { f.sounds.add("music app") }

  @Test fun aSlowlyLoadedItemDoesNotTakeTheSoundFromAnotherApp() {
    leaveA()
    otherAppStarts()
    f.idle(1)
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
    assertFalse("a later Play treats the timer as usual", service.isQueueAdvance)
  }

  @Test fun anItemThatWaitedForTheServerDoesNotTakeTheSoundFromAnotherApp() {
    f.serverAway()
    leaveA()
    assertTrue(service.awaiting.isAwaiting)
    otherAppStarts()
    f.idle(30)
    f.serverBack()
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun withNoOtherSoundTheNextItemPlaysAfterBothASlowLoadAndAWait() {
    leaveA()
    f.idle(1)
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)

    f.prepared.clear()
    f.serverAway()
    leaveA()
    f.idle(30)
    f.serverBack()
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun soundsFromBeforeThePauseDoNotCountAsAnotherApp() {
    // The left item's own sound still fades out, and a game goes on as it did under the podcast
    f.sounds.addAll(listOf("own player", "game"))
    leaveA()
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun aDownloadThatEndsTheWaitDoesNotTakeTheSoundFromAnotherApp() {
    f.serverAway()
    leaveA()
    val action = AwaitingAction.SwitchToLocal("server-item", "b", null, playWhenReady = true)
    assertTrue(service.localSwitchRequest(action).playWhenReady)
    otherAppStarts()
    assertFalse(service.localSwitchRequest(action).playWhenReady)
  }

  @Test fun playPressedWhileItLoadsTakesTheSoundBack() {
    leaveA()
    otherAppStarts()
    f.idle(1)
    f.play()
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun anItemThatEndedByItselfIsNotHeldBack() {
    queueAB()
    otherAppStarts()
    f.advance()
    f.idle(1)
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
  }

  // --- Play and Pause during the last sync of the item that was left ---

  /** Marks the playing a as finished; its last sync stays unanswered until the returned function is called. */
  private fun leaveAWithSlowSync(playing: Boolean = true): () -> Unit {
    val held = mutableListOf<(SyncResult?) -> Unit>()
    queueAB()
    f.playbackState = Player.STATE_READY
    f.position = 100_000L
    service.mediaProgressSyncer.syncRunner = { _, _, _, cb -> held += cb }
    service.mediaProgressSyncer.start(service.currentPlaybackSession!!)
    f.playing = playing
    service.endCurrentItem {}
    f.playing = false
    f.settle()
    f.playerCalls.clear()
    f.events.clear()
    assertEquals(1, held.size)
    return { held.single()(null); f.settle() }
  }

  @Test fun playDuringTheLastSyncIsForTheNextItem() {
    for (wasPlaying in listOf(true, false)) {
      f.prepared.clear()
      val synced = leaveAWithSlowSync(wasPlaying)
      f.play()
      assertTrue("the left item stays silent", f.playerCalls.isEmpty())
      assertTrue(service.isPlayPending())
      synced()
      f.answer(b)
      assertEquals("b", f.prepared.single().session.episodeId)
      assertTrue("was playing: $wasPlaying", f.prepared.single().playWhenReady)
    }
  }

  @Test fun pauseDuringTheLastSyncLeavesTheNextItemPaused() {
    val synced = leaveAWithSlowSync()
    f.play()
    assertFalse(service.playPause())
    assertEquals(listOf<Any?>(false), f.events.filter { it.first == "onPlayingUpdate" }.map { it.second })
    synced()
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun playDuringTheLastSyncAlsoHoldsThroughAWaitForTheServer() {
    f.serverAway()
    val synced = leaveAWithSlowSync(playing = false)
    f.play()
    assertTrue(f.playerCalls.isEmpty())
    synced()
    assertTrue(service.awaiting.isAwaiting)
    f.serverBack()
    f.answer(b)
    assertTrue(f.prepared.single().playWhenReady)
  }

  @Test fun aToggleAfterThatPlayStillPausesWhileTheNextItemLoads() {
    val synced = leaveAWithSlowSync()
    f.play()
    synced()
    assertTrue(service.isPlayPending())
    assertFalse(f.playPause())
    f.answer(b)
    assertFalse(f.prepared.single().playWhenReady)
  }

  @Test fun choosingTheLeftItemAgainDuringItsLastSyncStaysOnIt() {
    val synced = leaveAWithSlowSync()
    f.play(restartIfEnded = true)
    assertEquals(listOf("play"), f.playerCalls)
    synced()
    assertEquals(0, service.playlistQueueIndex)
    assertTrue(f.requests.isEmpty())
    // Pause is for it again
    service.pause()
    assertEquals(listOf("play", "pause"), f.playerCalls)
  }
}
