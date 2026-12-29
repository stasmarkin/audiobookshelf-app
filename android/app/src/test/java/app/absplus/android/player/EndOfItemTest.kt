package app.absplus.android.player

import app.absplus.android.data.StreamingUsingCellularSetting.ALWAYS
import app.absplus.android.data.StreamingUsingCellularSetting.ASK
import app.absplus.android.data.StreamingUsingCellularSetting.NEVER
import app.absplus.android.player.EndOfItemAction.*
import org.junit.Assert.*
import org.junit.Test

class EndOfItemTest {
  @Test fun aSleepTimerAtTheItemEndKeepsTheNextItemPaused() {
    assertEquals(ADVANCE_PAUSED, endOfItemAction(3, 0, sleepAtItemEnd = true, isAndroidAuto = false, isPodcastEpisode = true))
    assertEquals(STOP, endOfItemAction(3, 2, sleepAtItemEnd = true, isAndroidAuto = false, isPodcastEpisode = true))
    assertEquals(STOP, endOfItemAction(0, -1, sleepAtItemEnd = true, isAndroidAuto = true, isPodcastEpisode = true))
  }

  @Test fun aQueueAloneDecidesWhatFollows() {
    assertEquals(ADVANCE, endOfItemAction(3, 0, sleepAtItemEnd = false, isAndroidAuto = false, isPodcastEpisode = false))
    assertEquals(ADVANCE, endOfItemAction(3, 0, sleepAtItemEnd = false, isAndroidAuto = true, isPodcastEpisode = true))
    // The last entry too: Android Auto must not start an unrelated episode after the queue
    assertEquals(ADVANCE, endOfItemAction(3, 2, sleepAtItemEnd = false, isAndroidAuto = true, isPodcastEpisode = true))
  }

  @Test fun withoutAQueueOnlyAndroidAutoContinuesAPodcast() {
    assertEquals(ANDROID_AUTO_NEXT, endOfItemAction(0, -1, sleepAtItemEnd = false, isAndroidAuto = true, isPodcastEpisode = true))
    assertEquals(NONE, endOfItemAction(0, -1, sleepAtItemEnd = false, isAndroidAuto = true, isPodcastEpisode = false))
    assertEquals(NONE, endOfItemAction(0, -1, sleepAtItemEnd = false, isAndroidAuto = false, isPodcastEpisode = true))
  }

  @Test fun cellularDataNeedsAStandingPermissionOrAStreamThatWasAlreadyRunning() {
    for (setting in listOf(ALWAYS, ASK, NEVER)) assertTrue(mayStreamNext(false, setting, endedWasStreamed = false))
    assertTrue(mayStreamNext(true, ALWAYS, endedWasStreamed = false))
    assertFalse(mayStreamNext(true, NEVER, endedWasStreamed = true))
    assertTrue(mayStreamNext(true, ASK, endedWasStreamed = true))
    assertFalse(mayStreamNext(true, ASK, endedWasStreamed = false))
  }
}
