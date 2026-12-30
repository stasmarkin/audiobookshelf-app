package app.absplus.android.managers

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class PendingCleanupTest {
  private fun preview(user: String = "u", failed: Int = 0, vararg plans: OlderDownloads.PodcastPlan) =
          OlderDownloads.Preview("cfg", user, plans.toList(), failed)

  @Test
  fun aPreviewIsGivenOutOnceAndOnlyForItsOwnToken() {
    val preview = preview()
    val token = PendingCleanup.put(preview)

    assertNull(PendingCleanup.take("unknown"))
    assertNull(PendingCleanup.take(null))
    assertSame(preview, PendingCleanup.take(token))
    assertNull(PendingCleanup.take(token))
  }

  @Test
  fun aNewPreviewReplacesTheOldOne() {
    val old = PendingCleanup.put(preview("old"))
    val new = PendingCleanup.put(preview("new"))

    assertNotEquals(old, new)
    assertNull(PendingCleanup.take(old))
    assertEquals("new", PendingCleanup.take(new)?.userId)
  }

  @Test
  fun ofTwoConfirmationsAtOnceOneGetsThePreview() {
    repeat(100) {
      val token = PendingCleanup.put(preview())
      val start = CountDownLatch(1)
      val got = AtomicInteger()
      val threads = List(2) { thread { start.await(); if (PendingCleanup.take(token) != null) got.incrementAndGet() } }
      start.countDown()
      threads.forEach { it.join() }
      assertEquals(1, got.get())
    }
  }

  @Test
  fun thePreviewAnswerCountsWhatIsAdoptedRemovedAndGone() {
    val one = OlderDownloads.PodcastPlan("a", setOf("1", "2"), setOf("1"), emptySet(), setOf("3"), mapOf("1" to 10L, "2" to 100L, "3" to 1000L), inPlayback = setOf("5", "6"))
    val two = OlderDownloads.PodcastPlan("b", setOf("4"), setOf("4"), emptySet(), emptySet(), mapOf("4" to 5L))

    val answer = PendingCleanup.previewResponse(OlderDownloads.PreviewResult.Ready(preview(failed = 2, plans = arrayOf(one, two))))

    assertEquals(
            mapOf<String, Any>("episodes" to 3, "removeCount" to 2, "removeBytes" to 15L, "missingOnServer" to 1, "inPlayback" to 2, "failedPodcasts" to 2),
            answer - "token")
    assertEquals(listOf(one, two), PendingCleanup.take(answer["token"] as String)?.podcasts)
    assertEquals(mapOf("errorCode" to "offline"), PendingCleanup.previewResponse(OlderDownloads.PreviewResult.Offline))
  }

  @Test
  fun anInterruptedRunKeepsItsNumbersAndAnUnknownTokenReadsAsChanged() {
    assertEquals(
            mapOf("removed" to 3, "removedBytes" to 30L, "failedPodcasts" to 1, "adopted" to 7, "notRemoved" to 2, "errorCode" to "interrupted"),
            PendingCleanup.response(OlderDownloads.Result(3, 30, 1, OlderDownloads.INTERRUPTED, 7, 2)))
    assertEquals(
            mapOf("removed" to 0, "removedBytes" to 0L, "failedPodcasts" to 0, "adopted" to 0, "notRemoved" to 0, "errorCode" to "changed"),
            PendingCleanup.response(null))
    assertEquals(
            mapOf<String, Any>("removed" to 2, "removedBytes" to 20L, "failedPodcasts" to 0, "adopted" to 4, "notRemoved" to 0),
            PendingCleanup.response(OlderDownloads.Result(2, 20, 0, adopted = 4)))
  }
}
