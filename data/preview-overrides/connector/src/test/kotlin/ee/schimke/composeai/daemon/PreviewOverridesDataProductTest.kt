package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.daemon.protocol.PreviewOverrideValue
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.data.overrides.PreviewOverrideDeclaration
import ee.schimke.composeai.data.overrides.PreviewOverrideType
import ee.schimke.composeai.data.render.PreviewContext
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.compose.AroundComposableHook
import ee.schimke.composeai.data.render.extensions.compose.hasAroundComposableHook
import ee.schimke.composeai.overrides.PreviewOverrideController
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val PreviewOverridesDataProductTest by testSuite {
  testFixture {
    object {
      fun reset() {
        PreviewOverrideController.resetForNewSession()
      }
    }
  }
    .closeWith { reset() }
    .asContextForEach {
      test("extension declares around composable hook in outer environment") {
        val extension = PreviewOverridesOverrideExtension()
        val hook: AroundComposableHook = extension

        assertEquals(DataExtensionId("compose/overrides"), extension.id)
        assertEquals(setOf(DataExtensionHookKind.AroundComposable), extension.hooks)
        assertEquals(DataExtensionPhase.OuterEnvironment, extension.constraints.phase)
        assertTrue(extension.hasAroundComposableHook)
        assertEquals(extension, hook)
      }

      test("planner always returns extension even without override") {
        val planned = PreviewOverridesPreviewOverrideExtension().plan(PreviewOverrides())
        assertTrue(planned is AroundComposableHook, "expected planner to always produce a hook")
        assertEquals(DataExtensionId("compose/overrides"), planned.id)
      }

      test("planner threads named overrides through to extension") {
        val overrides =
          PreviewOverrides(
            namedOverrides = mapOf("label" to PreviewOverrideValue.StringValue("Tap me")),
          )
        val planned = PreviewOverridesPreviewOverrideExtension().plan(overrides)
        assertTrue(planned is PreviewOverridesOverrideExtension)
      }

      test("capabilities advertise compose overrides as inline no rerender product") {
        val cap = PreviewOverridesDataProductRegistry().capabilities.single()
        assertEquals("compose/overrides", cap.kind)
        assertEquals(1, cap.schemaVersion)
        assertEquals(DataProductTransport.INLINE, cap.transport)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertEquals(false, cap.requiresRerender)
      }

      test("fetch before any render returns not available") {
        val registry = PreviewOverridesDataProductRegistry()
        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/overrides", params = null, inline = true),
        )
      }

      test("fetch unknown kind returns unknown") {
        val registry = PreviewOverridesDataProductRegistry()
        assertEquals(
          DataProductRegistry.Outcome.Unknown,
          registry.fetch("preview-1", "compose/theme", params = null, inline = true),
        )
      }

      test("controller set replaces seeded values") {
        val c = PreviewOverrideController
        c.set(
          mapOf(
            "label" to PreviewOverrideValue.StringValue("hi"),
            "rowCount" to PreviewOverrideValue.IntValue(4),
          ),
        )
        assertEquals(PreviewOverrideValue.StringValue("hi"), c.valueOf("label"))
        assertEquals(PreviewOverrideValue.IntValue(4), c.valueOf("rowCount"))

        c.set(mapOf("rowCount" to PreviewOverrideValue.IntValue(2)))
        assertNull(c.valueOf("label"), "dropped key must not linger")
        assertEquals(PreviewOverrideValue.IntValue(2), c.valueOf("rowCount"))
      }

      test("controller record dedupes by seed key and preserves order") {
        val c = PreviewOverrideController
        c.record(decl("rowCount", PreviewOverrideType.INT, PreviewOverrideValue.IntValue(3)))
        c.record(
          decl(
            "rowLabel",
            PreviewOverrideType.STRING,
            PreviewOverrideValue.StringValue("a"),
            index = 0,
          ),
        )
        c.record(
          decl(
            "rowLabel",
            PreviewOverrideType.STRING,
            PreviewOverrideValue.StringValue("b"),
            index = 1,
          ),
        )
        // Re-declare rowCount (a recomposition): replaces in place, no duplicate, order kept.
        c.record(decl("rowCount", PreviewOverrideType.INT, PreviewOverrideValue.IntValue(3)))

        val keys = c.declarations().map { it.seedKey }
        assertEquals(listOf("rowCount", "rowLabel[0]", "rowLabel[1]"), keys)
      }

      test("controller clear declarations keeps seeds") {
        val c = PreviewOverrideController
        c.set(mapOf("label" to PreviewOverrideValue.StringValue("seed")))
        c.record(decl("label", PreviewOverrideType.STRING, PreviewOverrideValue.StringValue("def")))
        c.clearDeclarations()
        assertTrue(c.declarations().isEmpty())
        assertEquals(PreviewOverrideValue.StringValue("seed"), c.valueOf("label"))
      }

      test("on render captures declarations then clears when empty") {
        val registry = PreviewOverridesDataProductRegistry()
        PreviewOverrideController.record(
          decl("label", PreviewOverrideType.STRING, PreviewOverrideValue.StringValue("Tap me")),
        )

        registry.onRender(
          "preview-1",
          stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )
        assertTrue(
          registry.fetch("preview-1", "compose/overrides", params = null, inline = true)
            is DataProductRegistry.Outcome.Ok,
        )

        // A subsequent render that declared nothing must drop the stale payload.
        PreviewOverrideController.clearDeclarations()
        registry.onRender(
          "preview-1",
          stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )
        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/overrides", params = null, inline = true),
        )
      }
    }
}

private fun decl(
  key: String,
  type: String,
  default: PreviewOverrideValue,
  index: Int? = null,
): PreviewOverrideDeclaration =
  PreviewOverrideDeclaration(
    key = key,
    type = type,
    default = default,
    current = default,
    index = index,
  )

private fun stubRenderResult(): RenderResult =
  RenderResult(
    id = 1L,
    classLoaderHashCode = 0,
    classLoaderName = "test",
    previewContext = stubContext(),
  )

private fun stubContext(): PreviewContext =
  PreviewContext(
    previewId = "preview-1",
    backend = "test",
    renderMode = null,
    outputBaseName = null,
  )
