package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Unit-level pins for the virtual clock a `@SettledPreview` desktop still is captured on. The
 * render-level behaviour is covered by `SettledPreviewRenderTest`; this covers the queue mechanics
 * that decide when the auto walk is allowed to stop early.
 */
val DesktopSettleClockTest by testSuite {
  test("a pending delay keeps the clock non-quiescent until its deadline") {
    val clock = DesktopSettleClock()
    val scope = CoroutineScope(clock)
    scope.launch { delay(100) }
    clock.drain()

    assertTrue(clock.hasScheduledWork(), "a delay that has not come due is still outstanding")
    clock.advanceTo(99)
    assertTrue(clock.hasScheduledWork())
    clock.advanceTo(100)
    assertFalse(clock.hasScheduledWork(), "the delay came due, so nothing is scheduled")
  }

  test("chained delays each resume at their own deadline") {
    val clock = DesktopSettleClock()
    val seen = mutableListOf<Long>()
    val scope = CoroutineScope(clock)
    scope.launch {
      delay(50)
      seen += clock.nowMs
      delay(50)
      seen += clock.nowMs
    }
    clock.drain()
    clock.advanceTo(100)

    // A `delay(50)` chained after a `delay(50)` must observe 100ms, not 50.
    assertEquals(listOf(50L, 100L), seen)
  }

  test("a cancelled delay leaves no corpse in the queue") {
    // A `LaunchedEffect { delay(…) }` whose key changes, or whose composable leaves the
    // composition, cancels the continuation. Without a cancellation handler the entry sat in the
    // queue until its original deadline, so `hasScheduledWork` reported live work that no longer
    // existed and the auto walk paid the full `maxMs` bound instead of stopping when the
    // composition actually went quiet (issue #4202 review).
    val clock = DesktopSettleClock()
    val scope = CoroutineScope(clock)
    val job = scope.launch { delay(5_000) }
    clock.drain()
    assertTrue(clock.hasScheduledWork())

    job.cancel()
    clock.drain()

    assertFalse(clock.hasScheduledWork(), "a cancelled delay must not hold the settle open")
  }

  test("work dispatched but not yet run counts against quiescence") {
    // `scene.render(...)` can dispatch a newly-introduced `LaunchedEffect` after the preceding
    // advance already drained. Nothing is scheduled and nothing is invalidated at that instant, so
    // a check that only consulted `hasScheduledWork` would stop and capture the pre-reveal frame.
    val clock = DesktopSettleClock()
    val scope = CoroutineScope(clock)
    scope.launch { /* resumes immediately, but only once drained */ }

    assertFalse(clock.hasScheduledWork(), "no delay is outstanding")
    assertTrue(clock.hasPendingWork(), "but a runnable is still queued")

    clock.drain()
    assertFalse(clock.hasPendingWork(), "drained, so nothing is owed")
  }
}
