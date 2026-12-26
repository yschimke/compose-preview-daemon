package ee.schimke.composeai.overrides

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val PreviewClockTest by testSuite {
  test("fixedPreviewClock reports its pinned instant") {
    val clock = fixedPreviewClock(1_700_000_000_000)
    assertEquals(1_700_000_000_000, clock.nowEpochMillis())
    // Stable across reads — a pinned clock never advances.
    assertEquals(1_700_000_000_000, clock.nowEpochMillis())
  }

  test("SystemPreviewClock tracks real wall-clock time") {
    val before = System.currentTimeMillis()
    val now = SystemPreviewClock.nowEpochMillis()
    val after = System.currentTimeMillis()
    assertTrue(now in before..after, "system clock reads within the sampling window")
  }

  test("PreviewClock is a functional interface") {
    val clock = PreviewClock { 42 }
    assertEquals(42, clock.nowEpochMillis())
  }
}
