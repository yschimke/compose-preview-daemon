package ee.schimke.composeai.daemon.bridge

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Per-preview scoping + ordering coverage for [SandboxRemoteComposeBridge], the Remote Compose
 * sibling of [SandboxPermissionsBridge].
 *
 * The bridge is a single JVM-wide singleton shared across every Robolectric sandbox (it lives in
 * the do-not-acquire `ee.schimke.composeai.daemon.bridge` package). Keying its map by previewId
 * keeps two concurrent previews — each in its own sandbox, each writing into the same singleton —
 * from cross-polluting each other's host-side declaration snapshot. Declarations cross as JSON
 * strings, so these tests use opaque strings as stand-ins for the serialised
 * `RemoteComposeKnobDeclaration`.
 *
 * Plain JUnit (no `@RunWith(SandboxHoldingRunner::class)`) — the bridge is plain host-side state;
 * its cross-classloader visibility is exercised end-to-end by the Remote Compose Robolectric render
 * path.
 */
val SandboxRemoteComposeBridgeTest by testSuite {
  testFixture {
    object {
      fun tearDown() = SandboxRemoteComposeBridge.resetAll()
    }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("two concurrent previews see only their own declarations") {
        SandboxRemoteComposeBridge.record("preview-a", "label", "{a-label}")
        SandboxRemoteComposeBridge.record("preview-b", "shaderColor", "{b-color}")
        SandboxRemoteComposeBridge.record("preview-a", "score", "{a-score}")

        assertEquals(
          listOf("{a-label}", "{a-score}"),
          SandboxRemoteComposeBridge.snapshot("preview-a").toList(),
          "preview-a must see only its own declarations",
        )
        assertEquals(
          listOf("{b-color}"),
          SandboxRemoteComposeBridge.snapshot("preview-b").toList(),
          "preview-b must see only its own declarations",
        )
      }

      test("snapshot preserves insertion order and replaces a re-declared name in place") {
        SandboxRemoteComposeBridge.record("preview-a", "label", "{v1}")
        SandboxRemoteComposeBridge.record("preview-a", "score", "{score}")
        // A recomposition re-declares "label" with a fresh JSON — replaces in place, keeps
        // position.
        SandboxRemoteComposeBridge.record("preview-a", "label", "{v2}")

        assertEquals(
          listOf("{v2}", "{score}"),
          SandboxRemoteComposeBridge.snapshot("preview-a").toList(),
        )
      }

      test("snapshot of an unseen preview is empty") {
        SandboxRemoteComposeBridge.record("preview-a", "label", "{a}")

        assertEquals(
          emptyList<String>(),
          SandboxRemoteComposeBridge.snapshot("never-rendered").toList(),
        )
      }

      test("reset clears only the named preview, leaving concurrent previews intact") {
        SandboxRemoteComposeBridge.record("preview-a", "label", "{a}")
        SandboxRemoteComposeBridge.record("preview-b", "color", "{b}")

        SandboxRemoteComposeBridge.reset("preview-a")

        assertEquals(
          emptyList<String>(),
          SandboxRemoteComposeBridge.snapshot("preview-a").toList(),
          "preview-a's scope is cleared",
        )
        assertEquals(
          listOf("{b}"),
          SandboxRemoteComposeBridge.snapshot("preview-b").toList(),
          "closing preview-a's session must not wipe a concurrently-held preview-b",
        )
      }

      test("resetAll clears every preview scope") {
        SandboxRemoteComposeBridge.record("preview-a", "label", "{a}")
        SandboxRemoteComposeBridge.record("preview-b", "color", "{b}")

        SandboxRemoteComposeBridge.resetAll()

        assertEquals(emptyList<String>(), SandboxRemoteComposeBridge.snapshot("preview-a").toList())
        assertEquals(emptyList<String>(), SandboxRemoteComposeBridge.snapshot("preview-b").toList())
      }

      test("no-preview renders share the dedicated sentinel scope") {
        SandboxRemoteComposeBridge.record(
          SandboxRemoteComposeBridge.NO_PREVIEW_SCOPE,
          "label",
          "{s}",
        )

        assertEquals(
          listOf("{s}"),
          SandboxRemoteComposeBridge.snapshot(SandboxRemoteComposeBridge.NO_PREVIEW_SCOPE).toList(),
        )
        // A real previewId must not pick up the sentinel scope's declarations.
        assertEquals(emptyList<String>(), SandboxRemoteComposeBridge.snapshot("preview-a").toList())
      }

      test("named-value consumption is scoped per preview and cleared by reset") {
        assertFalse(SandboxRemoteComposeBridge.namedValuesConsumed("preview-a"))

        SandboxRemoteComposeBridge.markNamedValuesConsumed("preview-a")

        assertTrue(SandboxRemoteComposeBridge.namedValuesConsumed("preview-a"))
        assertFalse(
          SandboxRemoteComposeBridge.namedValuesConsumed("preview-b"),
          "a concurrent preview must not inherit preview-a's consumption",
        )

        SandboxRemoteComposeBridge.reset("preview-a")
        assertFalse(
          SandboxRemoteComposeBridge.namedValuesConsumed("preview-a"),
          "the next render's start resets consumption",
        )
      }

      test("individually consumed names are scoped per preview and cleared by reset") {
        SandboxRemoteComposeBridge.markNamedValueConsumed("preview-a", "progress")

        assertEquals(
          listOf("progress"),
          SandboxRemoteComposeBridge.consumedNamedValues("preview-a").toList(),
        )
        assertEquals(0, SandboxRemoteComposeBridge.consumedNamedValues("preview-b").size)
        assertFalse(
          SandboxRemoteComposeBridge.namedValuesConsumed("preview-a"),
          "a single read does not mark the whole map consumed",
        )

        SandboxRemoteComposeBridge.reset("preview-a")
        assertEquals(0, SandboxRemoteComposeBridge.consumedNamedValues("preview-a").size)
      }
    }
}
