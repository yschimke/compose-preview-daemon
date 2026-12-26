package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.daemon.protocol.GestureKindOverride
import ee.schimke.composeai.daemon.protocol.GestureOverride
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.data.gestures.Material3GestureProduct
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.compose.AroundComposableHook
import ee.schimke.composeai.data.render.extensions.compose.hasAroundComposableHook
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Mirror of `AmbientDataProductTest` for the `compose/gestures` data product. Covers the
 * extension's hook shape, the planner's plan/abstain semantics, the registry capabilities + fetch
 * outcomes, and the on-render capture path that snapshots [GestureStateController].
 */
val GestureDataProductTest by testSuite {
  testFixture {
    object {
        fun reset() = GestureStateController.resetForNewSession()

        fun tearDown() = GestureStateController.resetForNewSession()
      }
      .apply { reset() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("gesture override extension declares around-composable hook") {
        val extension =
          GestureOverrideExtension(GestureOverride.Builder().also { it.showHints = true }.build())
        val hook: AroundComposableHook = extension

        assertEquals(DataExtensionId(Material3GestureProduct.KIND), extension.id)
        assertEquals(setOf(DataExtensionHookKind.AroundComposable), extension.hooks)
        assertEquals(DataExtensionPhase.OuterEnvironment, extension.constraints.phase)
        assertTrue(extension.hasAroundComposableHook)
        assertEquals(extension, hook)
      }

      test("planner returns extension when gestures override present") {
        val planner = GesturePreviewOverrideExtension()
        val planned =
          planner.plan(
            PreviewOverrides(
              gestures = GestureOverride.Builder().also { it.showHints = true }.build(),
            ),
          )
        assertTrue(planned is AroundComposableHook, "expected planner to produce a hook")
        assertEquals(DataExtensionId(Material3GestureProduct.KIND), planned!!.id)
      }

      test("planner abstains when gestures override absent") {
        val planner = GesturePreviewOverrideExtension()
        assertNull(planner.plan(PreviewOverrides()))
        assertNull(planner.plan(PreviewOverrides(widthPx = 64)))
      }

      test("capabilities advertise compose gestures as inline no-rerender product") {
        val cap = GestureDataProductRegistry().capabilities.single()
        assertEquals("compose/gestures", cap.kind)
        assertEquals(1, cap.schemaVersion)
        assertEquals(DataProductTransport.INLINE, cap.transport)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertEquals(false, cap.requiresRerender)
      }

      test("fetch before any render returns NotAvailable") {
        val registry = GestureDataProductRegistry()
        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/gestures", params = null, inline = true),
        )
      }

      test("fetch unknown kind returns Unknown") {
        val registry = GestureDataProductRegistry()
        assertEquals(
          DataProductRegistry.Outcome.Unknown,
          registry.fetch("preview-1", "compose/ambient", params = null, inline = true),
        )
      }

      test("onRender with gestures override snapshots the controller registry") {
        GestureStateController.register(
          GestureKindOverride.PRIMARY,
          "Play",
          hintAvailable = true,
          enabled = true,
        ) {}
        GestureStateController.register(
          GestureKindOverride.DISMISS,
          "Back",
          hintAvailable = false,
          enabled = true,
        ) {}
        GestureStateController.set(GestureOverride.Builder().also { it.showHints = true }.build())

        val registry = GestureDataProductRegistry()
        val overrides =
          PreviewOverrides(
            gestures = GestureOverride.Builder().also { it.showHints = true }.build(),
          )
        val stubResult = RenderResult(id = 1L, classLoaderHashCode = 0, classLoaderName = "test")
        registry.onRender("preview-1", stubResult, overrides, null)

        val ok =
          registry.fetch("preview-1", "compose/gestures", null, true)
            as DataProductRegistry.Outcome.Ok
        val obj = ok.result.payload!!.jsonObject
        assertEquals(true, obj["enabled"]?.jsonPrimitive?.boolean)
        assertEquals(true, obj["hintsShown"]?.jsonPrimitive?.boolean)
        val registered = obj["registered"]!!.jsonArray
        assertEquals(2, registered.size)
        assertEquals("primary", registered[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("Play", registered[0].jsonObject["label"]?.jsonPrimitive?.content)

        val attachments = registry.attachmentsFor("preview-1", setOf("compose/gestures"))
        assertEquals(1, attachments.size)
        assertEquals("compose/gestures", attachments.single().kind)
      }

      test("onRender without gestures override clears the payload") {
        val registry = GestureDataProductRegistry()
        GestureStateController.register(
          GestureKindOverride.PRIMARY,
          "Play",
          hintAvailable = true,
          enabled = true,
        ) {}
        registry.onRender(
          "preview-1",
          RenderResult(id = 1L, classLoaderHashCode = 0, classLoaderName = "test"),
          PreviewOverrides(
            gestures = GestureOverride.Builder().also { it.showHints = true }.build(),
          ),
          null,
        )
        // A later render with no gesture override drops the captured payload.
        registry.onRender(
          "preview-1",
          RenderResult(id = 2L, classLoaderHashCode = 0, classLoaderName = "test"),
          PreviewOverrides(),
          null,
        )
        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/gestures", null, true),
        )
      }
    }
}
