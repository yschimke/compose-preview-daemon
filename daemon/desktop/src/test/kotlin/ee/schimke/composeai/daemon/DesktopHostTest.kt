package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B-desktop.1.3 DoD: submit 10 dummy renders to a single host instance; assert all complete and the
 * render-thread classloader is reused across all of them.
 *
 * Reuse is the load-bearing property — without it the daemon's value proposition collapses (every
 * render would re-bootstrap the Compose runtime, which is the cost we are trying to amortise; see
 * DESIGN.md § 13). On desktop the classloader is just the JVM's app classloader (no Robolectric
 * `InstrumentingClassLoader` to verify against), but the assertion still proves invariance — if
 * `DesktopHost` were spawning a new render thread per submission, or otherwise recycling the
 * runtime per request, this test would catch it.
 */
val DesktopHostTest by testSuite {
  test("desktop does not advertise android sdk") {
    assertNull(DesktopHost().androidSdk)
  }

  test("ten renders share one render thread classloader") {
    val host = DesktopHost()
    host.start()
    try {
      val results =
        (1..10).map { i ->
          host.submit(RenderRequest.Render(target = RenderTarget.Stub("render-$i")))
        }

      // Sanity: 10 distinct results came back.
      assertEquals(10, results.size)
      assertEquals(10, results.map { it.id }.toSet().size)

      // The load-bearing assertion: every render observed the same classloader identity. Use
      // System.identityHashCode (captured into the result) so we are comparing object identity
      // rather than any classloader's overridden hashCode().
      val classLoaderHashes = results.map { it.classLoaderHashCode }.toSet()
      assertEquals(
        1,
        classLoaderHashes.size,
        "expected exactly one classloader across 10 renders, saw $classLoaderHashes " +
          "(per-render names: ${results.map { it.classLoaderName }.toSet()})",
      )

      // Sanity-check the classloader name is non-null and resembles a JVM app classloader. We
      // intentionally do NOT assert it differs from the host classloader (as the Android test
      // does) — on desktop they are the same, by design.
      val name = results.first().classLoaderName
      assertNotNull(name)
    } finally {
      host.shutdown()
    }

    // Post-shutdown: the render thread must not have observed an InterruptedException. The
    // no-mid-render-cancellation invariant (DESIGN § 9) requires the daemon never interrupt the
    // render thread; this assertion catches a future regression that introduces a stray
    // `interrupt()` call.
    assertFalse(
      host.renderThreadInterrupted,
      "render thread observed an InterruptedException — DESIGN § 9 invariant violated",
    )
  }

  /**
   * Capability-bit contract — `supportsInteractive` reflects whether a `previewSpecResolver` was
   * wired at construction. Clients consume this verbatim as
   * `InitializeResult.capabilities.interactive`; advertising `true` while
   * `acquireInteractiveSession` would throw is a contract violation that misleads the panel into
   * showing a v2 affordance the daemon can't honour.
   */
  test("supports interactive reflects resolver presence") {
    val withoutResolver = DesktopHost()
    assertFalse(
      withoutResolver.supportsInteractive,
      "DesktopHost without a previewSpecResolver must advertise interactive=false",
    )

    val withResolver = DesktopHost(previewSpecResolver = { null })
    assertTrue(
      withResolver.supportsInteractive,
      "DesktopHost with a previewSpecResolver must advertise interactive=true",
    )
  }

  test("supported overrides reflect runtime locale capability") {
    val supported = DesktopHost().supportedOverrides

    assertEquals(RenderEngine.supportsLocaleTagOverride(), "localeTag" in supported)
    // Issue #1208 — desktop now models `orientation = landscape` as a `widthPx ↔ heightPx` swap
    // before scene construction, so the capability is advertised on both backends.
    assertTrue("orientation" in supported, "orientation should be advertised on desktop")
  }

  /**
   * `recordingScriptEventDescriptors()` is the seam DaemonMain reads to assemble the daemon's
   * `dataExtensions` capability. Without a resolver the host can't allocate a recording session, so
   * it must NOT advertise `recording.probe` as `supported = true` — otherwise an agent trusting
   * `list_data_products` would see a green probe and watch its `record_preview` calls fail with
   * `MethodNotFound`.
   */
  test("recording script event descriptors are empty without resolver") {
    assertEquals(emptyList<Any>(), DesktopHost().recordingScriptEventDescriptors())
  }

  /**
   * With a resolver wired, `recordingScriptEventDescriptors()` advertises four extensions:
   * `recording` (probe, supported), `assertion` (golden-image / visibility asserts the desktop
   * `DesktopRecordingSession` dispatches, issue #1967), `input.touch` (4 pointer events,
   * supported), and `input.keyboard` (2 key events, roadmap). The Wear-only `input.rsb` lives on
   * the Android host; desktop daemons skip it.
   */
  test("recording script event descriptors advertise supported extensions") {
    val descriptors = DesktopHost(previewSpecResolver = { null }).recordingScriptEventDescriptors()
    val advertisedExtensionIds = descriptors.map { it.id.value }.toSet()
    assertEquals(
      setOf("recording", "assertion", "input.touch", "input.keyboard"),
      advertisedExtensionIds,
    )
    assertTrue(
      "input.rsb" !in advertisedExtensionIds,
      "input.rsb is Wear-only and must NOT appear on the desktop host",
    )
  }
}
