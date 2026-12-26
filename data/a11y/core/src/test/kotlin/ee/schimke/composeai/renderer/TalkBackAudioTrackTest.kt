package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Coverage for the spoken-cue scheduling that backs the optional TTS track (issue #1956 Phase 4).
 */
val TalkBackAudioTrackTest by testSuite {
  test("one cue per focus stop in traversal order, spoken text matches the utterance") {
    val cues = TalkBackAudioTrack.plan(nodes, dwellMs = 900L)
    assertEquals(2, cues.size)
    assertEquals(TalkBackSpokenCue(0, 0L, "Settings, heading"), cues[0])
    assertEquals(TalkBackSpokenCue(1, 900L, "Buy now, button, double-tap to activate"), cues[1])
  }

  test("cue start times lock-step with the overlay dwell") {
    val dwell = 900L
    val cues = TalkBackAudioTrack.plan(nodes, dwellMs = dwell)
    // Each cue starts exactly when the silent overlay first focuses its stop.
    cues.forEach { cue ->
      val fps = 30
      val firstFrameOnStop = ((cue.startMs * fps) / 1000L).toInt()
      assertEquals(
        cue.stopIndex,
        TalkBackOverlayFrames.focusedStopForFrame(
          firstFrameOnStop,
          fps,
          stopCount = 2,
          dwellMs = dwell,
        ),
        "cue ${cue.stopIndex} must start as the overlay focuses that stop",
      )
    }
  }

  test("total duration is one dwell window per stop") {
    assertEquals(1800L, TalkBackAudioTrack.totalDurationMs(nodes, dwellMs = 900L))
  }

  test("no focus stops yields no cues") {
    val onlyChild =
      listOf(AccessibilityNode(label = "x", merged = false, boundsInScreen = "0,0,1,1"))
    assertTrue(TalkBackAudioTrack.plan(onlyChild).isEmpty())
    assertEquals(0L, TalkBackAudioTrack.totalDurationMs(onlyChild))
  }
}

private val nodes =
  listOf(
    AccessibilityNode(
      label = "Settings",
      role = "Heading",
      merged = true,
      boundsInScreen = "0,0,10,10",
    ),
    AccessibilityNode(
      label = "Buy now",
      role = "Button",
      states = listOf("clickable"),
      merged = true,
      boundsInScreen = "0,20,10,30",
    ),
    // Unmerged child — not a focus stop, never spoken.
    AccessibilityNode(label = "inner", merged = false, boundsInScreen = "0,21,5,29"),
  )
