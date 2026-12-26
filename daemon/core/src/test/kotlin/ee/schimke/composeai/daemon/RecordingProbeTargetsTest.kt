package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RecordingProbeNode
import ee.schimke.composeai.daemon.protocol.SemanticsInputTarget
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Unit coverage for the pure Android probe-target resolver (issue #2519). */
val RecordingProbeTargetsTest by testSuite {
  test("effective text prefers own text then merged") {
    assertEquals("Thanks!", RecordingProbeNode(text = "Thanks!").effectiveText())
    assertEquals("Add", RecordingProbeNode(mergedText = "Add").effectiveText())
    assertEquals("own", RecordingProbeNode(text = "own", mergedText = "child").effectiveText())
    assertEquals(null, RecordingProbeNode(role = "Button").effectiveText())
  }

  test("test tag matches the tagged node") {
    assertEquals(listOf(snapshot[2]), matched(SemanticsInputTarget(testTag = "submit")))
  }

  test("test tag wins when role and text also ride along") {
    // The most specific finder resolves even when role/text are also set (desktop precedence).
    assertEquals(
      listOf(snapshot[2]),
      matched(SemanticsInputTarget(testTag = "submit", role = "Button", text = "wrong")),
    )
  }

  test("role and text match the container via merged text") {
    // `Button { Text("Add") }`: role on the button, text on the child — resolved via merged text.
    // Only the container matches; the child text node has no role.
    assertEquals(listOf(snapshot[0]), matched(SemanticsInputTarget(role = "Button", text = "Add")))
  }

  test("text alone matches own text and content description not merged text") {
    assertEquals(listOf(snapshot[3]), matched(SemanticsInputTarget(text = "Thanks!")))
    // `text: "Add"` resolves to the child text node (own text) only — NOT the role-bearing
    // container that merged it — so assert.textEquals stays unambiguous.
    assertEquals(listOf(snapshot[1]), matched(SemanticsInputTarget(text = "Add")))
    assertEquals(listOf(snapshot[4]), matched(SemanticsInputTarget(text = "Settings")))
  }

  test("no match is an empty matched list") {
    assertEquals(emptyList<RecordingProbeNode>(), matched(SemanticsInputTarget(testTag = "absent")))
    assertEquals(
      emptyList<RecordingProbeNode>(),
      matched(SemanticsInputTarget(role = "Button", text = "Nope")),
    )
  }

  test("ref target is unsupported rather than a false miss") {
    val res = resolveProbeTarget(snapshot, SemanticsInputTarget(ref = "n42"))
    assertTrue(res is ProbeTargetResolution.Unsupported)
    assertTrue((res as ProbeTargetResolution.Unsupported).reason.contains("ref"))
  }

  test("empty target is unsupported") {
    val res = resolveProbeTarget(snapshot, SemanticsInputTarget())
    assertTrue(res is ProbeTargetResolution.Unsupported)
  }
}

// A realistic flat snapshot of `Button { Text("Add") }` (the role-bearing container with merged
// text [0] *and* the child text node it merged [1] — both are retained), a test-tagged submit
// button carrying its child's merged text [2], a standalone label [3], and an icon-only control
// with just a content description [4].
private val snapshot =
  listOf(
    RecordingProbeNode(role = "Button", clickable = true, mergedText = "Add"),
    RecordingProbeNode(text = "Add"),
    RecordingProbeNode(testTag = "submit", role = "Button", mergedText = "Submit"),
    RecordingProbeNode(text = "Thanks!"),
    RecordingProbeNode(contentDescription = "Settings", role = "Button"),
  )

private fun matched(target: SemanticsInputTarget): List<RecordingProbeNode> {
  val res = resolveProbeTarget(snapshot, target)
  assertTrue(res is ProbeTargetResolution.Matched, "expected Matched but got $res")
  return (res as ProbeTargetResolution.Matched).nodes
}
