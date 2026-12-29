package app.absplus.android.managers

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.absplus.android.data.DeviceData
import app.absplus.android.data.DeviceSettings
import app.absplus.android.device.DeviceManager
import app.absplus.android.managers.AutoDownloadPolicy.LimitOutcome
import app.absplus.android.services.DownloadServiceHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The count of episodes that did not fit the limit and its one notification. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LimitNoticeTest {
  private lateinit var ctx: Context
  private lateinit var previousData: DeviceData
  private val notifications get() = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
  private val notice get() = shadowOf(notifications).getNotification(14)
  private val prefs get() = ctx.getSharedPreferences("absplus_auto_delete", Context.MODE_PRIVATE)
  private val gb = 1024L * 1024 * 1024

  @Before
  fun setUp() {
    ctx = ApplicationProvider.getApplicationContext()
    DbManager.initialize(ctx)
    previousData = DeviceManager.deviceData
    prefs.edit().clear().commit()
    ctx.getSharedPreferences("download_notification_strings", Context.MODE_PRIVATE).edit().clear().commit()
    limit(20)
  }

  @After
  fun tearDown() {
    DeviceManager.deviceData = previousData
  }

  private fun limit(gb: Int) {
    val settings = DeviceSettings.default().apply { downloadsLimitGb = gb; autoDownloadEnabled = true }
    DeviceManager.deviceData = DeviceData(mutableListOf(), null, settings, null)
  }

  private fun outcome(
          changed: Boolean = false, now: Long? = 20 * gb, autoOn: Boolean = true, skipped: Int = 0, failed: Set<String> = emptySet(),
          previousCount: Int = 3, previous: Set<String> = emptySet(), previousLimit: Long? = now
  ) = AutoDownloadPolicy.limitOutcome(changed, now, autoOn, skipped, failed, previousCount, previous, previousLimit)

  private fun publish(vararg skipped: Pair<String, Int>, unchecked: Set<String> = emptySet()) =
          AutoDownloadManager.publishLimit(ctx, AutoDeleteManager.limitVersion, skipped.toMap(), unchecked)

  @Test
  fun whatACheckDoesWithItsCount() {
    assertEquals(LimitOutcome.CLEAR, outcome(autoOn = false, skipped = 3, changed = true))
    assertEquals(LimitOutcome.CLEAR, outcome(now = null, skipped = 3))
    assertEquals(LimitOutcome.CLEAR_AND_REPEAT, outcome(changed = true, now = null, skipped = 3))
    assertEquals(LimitOutcome.KEEP_AND_REPEAT, outcome(changed = true, skipped = 3))
    assertEquals(LimitOutcome.KEEP, outcome(failed = setOf("a"), previous = setOf("a")))
    assertEquals(LimitOutcome.CLEAR, outcome(failed = setOf("b"), previous = setOf("a")))
    assertEquals(LimitOutcome.CLEAR, outcome(failed = setOf("a"), previous = setOf("a"), previousLimit = 10 * gb))
    assertEquals(LimitOutcome.PUBLISH, outcome(skipped = 3))
    assertEquals(LimitOutcome.KEEP, outcome(failed = setOf("a"), previousLimit = null))
    assertEquals(LimitOutcome.CLEAR, outcome(previousLimit = null))
    assertEquals(LimitOutcome.CLEAR, outcome(failed = setOf("a"), previousCount = 0, previousLimit = null))
  }

  @Test
  fun oneNotificationPerExhaustion() {
    AutoDeleteManager.setSkippedForLimit(ctx, 0)
    assertNull(notice)
    AutoDeleteManager.setSkippedForLimit(ctx, 52)
    assertEquals(
            "Some new episodes don't fit the 20 GB auto download budget. Open Settings to change the budget or free up space.",
            notice.extras.getString("android.text"))
    assertNotNull(notifications.getNotificationChannel("downloads"))
    // Dismissed by the user: the same result does not bring it back
    notifications.cancel(14)
    AutoDeleteManager.setSkippedForLimit(ctx, 52)
    assertNull(notice)

    AutoDeleteManager.setSkippedForLimit(ctx, 0)
    AutoDeleteManager.setSkippedForLimit(ctx, 5)
    assertNotNull(notice)
    AutoDeleteManager.setSkippedForLimit(ctx, 0)
    assertNull(notice)
  }

  @Test
  fun aCountSavedByThePreviousVersionStillNotifiesOnce() {
    prefs.edit().putInt("skippedForLimit", 52).commit()

    publish("a" to 52)
    assertNotNull(notice)
    notifications.cancel(14)
    publish("a" to 52)
    assertNull(notice)
  }

  @Test
  fun anotherLimitThatIsExhaustedNotifiesAgainWithItsNumber() {
    limit(10)
    publish("a" to 52)
    notifications.cancel(14)

    limit(20)
    publish("a" to 30)

    assertEquals(
            "Some new episodes don't fit the 20 GB auto download budget. Open Settings to change the budget or free up space.",
            notice.extras.getString("android.text"))
    notifications.cancel(14)
    publish("a" to 30)
    assertNull(notice)
  }

  @Test
  fun aPodcastThatCouldNotBeCheckedStaysAmongThoseThatDidNotFit() {
    publish("a" to 1, "b" to 1)
    publish("a" to 1, unchecked = setOf("b"))
    assertEquals(setOf("a", "b"), AutoDeleteManager.limitState(ctx).podcastIds)
    val shown = notice

    publish(unchecked = setOf("b"))

    assertEquals(1, AutoDeleteManager.getSkippedForLimit(ctx))
    assertSame(shown, notice)
  }

  @Test
  fun aCountOfThePreviousVersionSurvivesACheckWithAFailure() {
    prefs.edit().putInt("skippedForLimit", 52).commit()

    publish(unchecked = setOf("a"))
    assertEquals(52, AutoDeleteManager.getSkippedForLimit(ctx))

    publish()
    assertEquals(0, AutoDeleteManager.getSkippedForLimit(ctx))
  }

  @Test
  fun theTranslatedTextIsUsed() {
    DownloadServiceHost.setNotificationStrings(ctx, "p", "d", "w", "Downloads", "c", "sd", "in", "paused", "Budget {0} GB reached")

    AutoDeleteManager.setSkippedForLimit(ctx, 1)

    assertEquals("Budget 20 GB reached", notice.extras.getString("android.text"))
  }

  @Test
  fun aPodcastThatDidNotFitAndFailedToLoadKeepsTheNotice() {
    publish("a" to 52)
    val first = notice

    publish(unchecked = setOf("a"))
    assertEquals(52, AutoDeleteManager.getSkippedForLimit(ctx))
    publish("a" to 52)

    assertSame(first, notice)
    assertEquals(AutoDeleteManager.LimitState(52, mapOf("a" to 52), 20 * gb, true), AutoDeleteManager.limitState(ctx))
  }

  @Test
  fun anUnrelatedFailureDoesNotKeepTheNotice() {
    publish("a" to 52)

    publish(unchecked = setOf("b"))
    assertEquals(0, AutoDeleteManager.getSkippedForLimit(ctx))
    assertNull(notice)

    publish("a" to 5)
    assertNotNull(notice)
  }

  @Test
  fun eachPodcastKeepsItsOwnLastKnownNumber() {
    publish("b" to 1)
    publish("a" to 20, unchecked = setOf("b"))
    assertEquals(21, AutoDeleteManager.getSkippedForLimit(ctx))

    publish(unchecked = setOf("b"))

    assertEquals(AutoDeleteManager.LimitState(1, mapOf("b" to 1), 20 * gb, true), AutoDeleteManager.limitState(ctx))
  }

  @Test
  fun aPodcastPartlyCheckedIsNotCountedTwice() {
    publish("a" to 5)

    publish("a" to 2, unchecked = setOf("a"))

    assertEquals(5, AutoDeleteManager.getSkippedForLimit(ctx))
  }
}
