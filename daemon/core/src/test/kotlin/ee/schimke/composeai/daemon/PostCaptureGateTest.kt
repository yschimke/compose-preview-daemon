package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.config.DaemonProperties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val PostCaptureGateTest by testSuite {
  test("on demand kind runs only when requested") {
    assertFalse(PostCaptureGate.shouldRun(figma, emptySet()))
    assertFalse(PostCaptureGate.shouldRun(figma, setOf("a11y/hierarchy")))
    assertTrue(PostCaptureGate.shouldRun(figma, setOf(figma)))
  }

  test("unknown request set runs everything") {
    // A caller that predates the gate (null) keeps the full artefact set.
    assertTrue(PostCaptureGate.shouldRun(figma, null))
  }

  test("always on kinds ignore the request set") {
    assertTrue(PostCaptureGate.shouldRun("fonts/used", emptySet()))
    assertTrue(PostCaptureGate.shouldRun("compose/semantics", emptySet()))
  }

  test("skipped marker is read from metrics") {
    val skipped = mapOf(PostCaptureGate.skippedMetricKey(figma) to 0L)
    assertTrue(PostCaptureGate.wasSkipped(skipped, figma))
    assertFalse(PostCaptureGate.wasSkipped(mapOf(PostCaptureGate.ranMetricKey(figma) to 9L), figma))
    assertFalse(PostCaptureGate.wasSkipped(null, figma))
  }

  test("allowlist makes every processor on demand") {
    val allow = setOf("compose/semantics", "layout/inspector")
    fun run(kind: String, requested: Set<String>?) =
      PostCaptureGate.shouldRun(kind, requested, PostCaptureGate.ON_DEMAND_KINDS, allow)

    assertTrue(run("compose/semantics", emptySet()))
    assertTrue(run("layout/inspector", null))
    assertFalse(run("compose/semantics-wireframe", emptySet()))
    // A null request set no longer means "everything" once the operator named the kinds.
    assertFalse(run(figma, null))
    // A subscription / fetch still reaches its processor.
    assertTrue(run(figma, setOf(figma)))
  }

  test("a sidecar kind runs the processor that writes it") {
    // The wireframe processor also writes compose/spatial-semantics.
    assertTrue(
      PostCaptureGate.shouldRun(
        "compose/semantics-wireframe",
        requested = setOf("compose/spatial-semantics"),
        onDemandKinds = emptySet(),
        allowlist = setOf("compose/semantics"),
      ),
    )
  }

  test("no allowlist keeps each engine default") {
    // Desktop's default (no on-demand kinds) runs everything, requested or not.
    assertTrue(PostCaptureGate.shouldRun(figma, emptySet(), emptySet(), null))
    // Android's default matches the two-argument overload.
    assertFalse(PostCaptureGate.shouldRun(figma, emptySet(), PostCaptureGate.ON_DEMAND_KINDS, null))
  }

  test("allowlist is read from the system property") {
    val name = DaemonProperties.Names.POST_CAPTURE_KINDS
    val previous = System.getProperty(name)
    try {
      System.clearProperty(name)
      assertNull(PostCaptureGate.allowlistFromSystemProperties())
      System.setProperty(name, "")
      assertNull(PostCaptureGate.allowlistFromSystemProperties())
      System.setProperty(name, "compose/semantics, layout/inspector")
      assertEquals(
        setOf("compose/semantics", "layout/inspector"),
        PostCaptureGate.allowlistFromSystemProperties(),
      )
    } finally {
      if (previous == null) System.clearProperty(name) else System.setProperty(name, previous)
    }
  }
}

private val figma = "compose/figma-svg"
