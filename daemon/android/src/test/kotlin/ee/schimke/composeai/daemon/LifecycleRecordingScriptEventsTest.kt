package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins [LifecycleRecordingScriptEvents] — the Android-only lifecycle-driven script-event descriptor
 * that `RobolectricHost` advertises from `recordingScriptEventDescriptors()`.
 *
 * Each supported transition has its own event id (`lifecycle.pause` / `lifecycle.resume` /
 * `lifecycle.stop`) so the MCP validator can reject unknown transitions at the kind level. The
 * dispatch routing is pinned in [AndroidRecordingSessionTest]; this test keeps the descriptor side
 * honest.
 */
val LifecycleRecordingScriptEventsTest by testSuite {
  test("descriptor advertises one lifecycle event id per wired transition") {
    val descriptor = LifecycleRecordingScriptEvents.descriptor
    assertEquals("lifecycle", descriptor.id.value)
    val ids = descriptor.recordingScriptEvents.map { it.id }.toSet()
    assertEquals(
      setOf(
        LifecycleRecordingScriptEvents.LIFECYCLE_PAUSE_EVENT,
        LifecycleRecordingScriptEvents.LIFECYCLE_RESUME_EVENT,
        LifecycleRecordingScriptEvents.LIFECYCLE_STOP_EVENT,
      ),
      ids,
    )
    val allSupported = descriptor.recordingScriptEvents.all { it.supported }
    assertTrue(allSupported, "every wired lifecycle event id must advertise supported = true")
  }

  test("wired event set covers pause resume stop without destroy") {
    assertEquals(
      setOf("lifecycle.pause", "lifecycle.resume", "lifecycle.stop"),
      LifecycleRecordingScriptEvents.WIRED_EVENTS,
    )
    assertTrue(
      "lifecycle.destroy" !in LifecycleRecordingScriptEvents.WIRED_EVENTS,
      "destroy must stay out of v1 — moving the scenario to DESTROYED breaks subsequent renders",
    )
  }

  test("descriptors convenience list wraps the single descriptor") {
    assertEquals(
      listOf(LifecycleRecordingScriptEvents.descriptor),
      LifecycleRecordingScriptEvents.descriptors,
    )
  }
}
