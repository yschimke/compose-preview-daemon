package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins [InputRsbRecordingScriptEvents] — the Wear-only rotary side-button descriptor that
 * `RobolectricHost` advertises (and `DesktopHost` doesn't). The matching wire-name id is also
 * advertised through `INTERACTIVE_INPUT_KIND_BY_WIRE_NAME` so the typed live-mode dispatch path
 * resolves to the same string.
 */
val InputRsbRecordingScriptEventsTest by testSuite {
  test("descriptor advertises rotary scroll as supported") {
    val descriptor = InputRsbRecordingScriptEvents.descriptor
    assertEquals("input.rsb", descriptor.id.value)
    assertEquals(1, descriptor.recordingScriptEvents.size)
    val rotary = descriptor.recordingScriptEvents.single()
    assertEquals(InputRsbRecordingScriptEvents.ROTARY_SCROLL_EVENT, rotary.id)
    assertTrue(
      rotary.supported,
      "input.rotaryScroll must advertise supported = true on the Wear-capable host",
    )
  }

  test("descriptors convenience list wraps the single descriptor") {
    assertEquals(
      listOf(InputRsbRecordingScriptEvents.descriptor),
      InputRsbRecordingScriptEvents.descriptors,
    )
  }
}
