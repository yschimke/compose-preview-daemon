package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.AmbientOverride
import ee.schimke.composeai.daemon.protocol.AmbientStateOverride
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.daemon.protocol.FocusDirection
import ee.schimke.composeai.daemon.protocol.FocusOverride
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.data.focus.Material3FocusProduct
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.compose.AroundComposableHook
import ee.schimke.composeai.data.render.extensions.compose.hasAroundComposableHook
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the contract of `:data-focus-connector-desktop`'s extension surface. Mirrors
 * `FocusDataProductTest` in `:data-focus-connector` (Android) — issue #1205.
 */
val FocusDataProductDesktopTest by testSuite {
  testFixture {
    object {
      fun tearDown() = FocusController.resetForNewSession()
    }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("focus override extension declares around-composable hook in OuterEnvironment phase") {
        val extension =
          FocusOverrideExtension(FocusOverride.Builder().also { it.tabIndex = 0 }.build())
        val hook: AroundComposableHook = extension

        assertEquals(DataExtensionId(Material3FocusProduct.KIND), extension.id)
        assertEquals(setOf(DataExtensionHookKind.AroundComposable), extension.hooks)
        assertEquals(DataExtensionPhase.OuterEnvironment, extension.constraints.phase)
        assertTrue(extension.hasAroundComposableHook)
        assertEquals(extension, hook)
      }

      test("planner returns extension when focus override present") {
        val planner = FocusPreviewOverrideExtension()
        val planned =
          planner.plan(
            PreviewOverrides(
              focus = FocusOverride.Builder().also { it.direction = FocusDirection.Next }.build(),
            ),
          )
        assertTrue(planned is AroundComposableHook, "expected planner to produce a hook")
        assertEquals(DataExtensionId(Material3FocusProduct.KIND), planned!!.id)
      }

      test("planner abstains when focus override absent") {
        val planner = FocusPreviewOverrideExtension()
        assertNull(planner.plan(PreviewOverrides()))
        assertNull(planner.plan(PreviewOverrides(widthPx = 320)))
        // Sibling overrides (e.g. ambient) shouldn't trigger the focus planner.
        assertNull(
          planner.plan(
            PreviewOverrides(ambient = AmbientOverride(state = AmbientStateOverride.AMBIENT)),
          ),
        )
      }

      test("controller starts inactive") {
        FocusController.resetForNewSession()
        assertNull(FocusController.current())
      }

      test("controller set propagates state and clear resets it") {
        FocusController.set(
          FocusOverride.Builder()
            .also {
              it.tabIndex = 2
              it.overlay = true
            }
            .build(),
        )
        assertEquals(
          FocusOverride.Builder()
            .also {
              it.tabIndex = 2
              it.overlay = true
            }
            .build(),
          FocusController.current(),
        )

        FocusController.set(null)
        assertNull(FocusController.current())
      }

      test("controller settle window matches the Android connector for parity") {
        // Sentinel: the Android connector exposes the same constant for the renderer's per-capture
        // clock advance. Bump in lockstep to keep behaviour aligned across backends.
        assertEquals(250L, FocusController.SETTLE_MS)
      }
    }
}
