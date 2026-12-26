package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.render.extensions.RecordingScriptDataExtensions
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins [PreviewReloadRecordingScriptEvents] — the host-owned descriptor that
 * `RobolectricHost.recordingScriptEventDescriptors()` advertises as `supported = true` for the
 * `preview.reload` script event.
 */
val PreviewReloadRecordingScriptEventsTest by testSuite {
  test("descriptor advertises preview reload with supported = true") {
    val descriptor = PreviewReloadRecordingScriptEvents.descriptor
    assertEquals("preview", descriptor.id.value)
    val events = descriptor.recordingScriptEvents
    assertEquals(1, events.size)
    val reload = events.single()
    assertEquals(PreviewReloadRecordingScriptEvents.PREVIEW_RELOAD_EVENT, reload.id)
    assertTrue(
      reload.supported,
      "preview.reload must advertise supported = true so record_preview accepts it on Android",
    )
  }

  test("wire-name id matches the renderer-agnostic constant") {
    // The wire-name string is shared with `RecordingScriptDataExtensions.PREVIEW_RELOAD_EVENT`
    // so older clients (pre-this-PR) and newer clients hit the same id. Drift would silently
    // route to the registry's "no handler" branch.
    assertEquals(
      RecordingScriptDataExtensions.PREVIEW_RELOAD_EVENT,
      PreviewReloadRecordingScriptEvents.PREVIEW_RELOAD_EVENT,
    )
  }

  test("descriptors convenience list wraps the single descriptor") {
    assertEquals(
      listOf(PreviewReloadRecordingScriptEvents.descriptor),
      PreviewReloadRecordingScriptEvents.descriptors,
    )
  }
}
