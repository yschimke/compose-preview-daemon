package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

/** Coverage for the pure frame → focus-stop mapping that drives the TalkBack walk (issue #1956). */
val TalkBackOverlayFramesTest by testSuite {
  test("dwells on each stop then advances") {
    val fps = 30
    val dwell = 900L
    // First ~0.9s on stop 0, next on stop 1, etc.
    assertEquals(
      0,
      TalkBackOverlayFrames.focusedStopForFrame(0, fps, stopCount = 3, dwellMs = dwell),
    )
    assertEquals(
      0,
      TalkBackOverlayFrames.focusedStopForFrame(26, fps, stopCount = 3, dwellMs = dwell),
    )
    // frame 27 → 900ms → stop 1
    assertEquals(
      1,
      TalkBackOverlayFrames.focusedStopForFrame(27, fps, stopCount = 3, dwellMs = dwell),
    )
    assertEquals(
      2,
      TalkBackOverlayFrames.focusedStopForFrame(54, fps, stopCount = 3, dwellMs = dwell),
    )
  }

  test("holds on last stop past end of walk") {
    // Way past the walk's end: clamp to the final stop, never out of range.
    assertEquals(2, TalkBackOverlayFrames.focusedStopForFrame(10_000, 30, stopCount = 3))
  }

  test("no stops yields no focus") {
    assertEquals(-1, TalkBackOverlayFrames.focusedStopForFrame(0, 30, stopCount = 0))
    assertEquals(0, TalkBackOverlayFrames.totalFrames(30, stopCount = 0))
  }

  test("total frames covers every stop plus final hold") {
    // 3 stops × 900ms = 2700ms; at 30fps → 81 frames + 1 final = 82.
    assertEquals(82, TalkBackOverlayFrames.totalFrames(30, stopCount = 3, dwellMs = 900L))
  }

  test("degenerate fps or dwell falls back to first stop") {
    assertEquals(0, TalkBackOverlayFrames.focusedStopForFrame(5, fps = 0, stopCount = 3))
    assertEquals(
      0,
      TalkBackOverlayFrames.focusedStopForFrame(5, fps = 30, stopCount = 3, dwellMs = 0L),
    )
  }
}
