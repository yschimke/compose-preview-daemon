package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.AmbientOverride
import ee.schimke.composeai.daemon.protocol.AmbientStateOverride
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.daemon.protocol.KeyboardOverride
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.data.keyboard.Material3KeyboardProduct
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.compose.AroundComposableHook
import ee.schimke.composeai.data.render.extensions.compose.hasAroundComposableHook
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the contract of `:data-keyboard-connector`'s extension surface. Mirrors
 * [FocusDataProductTest] in shape, with the planner difference called out: the keyboard planner
 * always returns a non-null extension so the around-composable's observer is in place for every
 * render — without that, a `BasicTextField.show()` from app code wouldn't have anyone listening.
 */
val KeyboardDataProductTest by testSuite {
  testFixture {
    object {
      fun tearDown() = KeyboardController.resetForNewSession()
    }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test(
        "keyboard override extension declares around-composable hook in OuterEnvironment phase",
      ) {
        val extension = KeyboardOverrideExtension(KeyboardOverride(visible = true))
        val hook: AroundComposableHook = extension

        assertEquals(DataExtensionId(Material3KeyboardProduct.KIND), extension.id)
        assertEquals(setOf(DataExtensionHookKind.AroundComposable), extension.hooks)
        assertEquals(DataExtensionPhase.OuterEnvironment, extension.constraints.phase)
        assertTrue(extension.hasAroundComposableHook)
        assertEquals(extension, hook)
      }

      test("planner returns extension even when keyboard override absent") {
        val planner = KeyboardPreviewOverrideExtension()
        val planned = planner.plan(PreviewOverrides())
        assertNotNull(
          planned,
          "planner must always emit the extension so the observer can react to natural app-side IME " +
            "state, not just to explicit overrides",
        )
        assertEquals(DataExtensionId(Material3KeyboardProduct.KIND), planned.id)
        // Sibling overrides shouldn't change the always-on shape.
        assertNotNull(
          planner.plan(
            PreviewOverrides(ambient = AmbientOverride(state = AmbientStateOverride.AMBIENT)),
          ),
        )
        assertNotNull(planner.plan(PreviewOverrides(keyboard = KeyboardOverride(visible = false))))
      }

      test("planner marks a device-scoped render so the band survives a short device") {
        val planner = KeyboardPreviewOverrideExtension()

        // Issue #3491 — the band is gated to screens so a component preview isn't buried under a
        // 240dp keyboard, and the surface's height is the fallback signal for "is this a screen".
        // Height alone would strand every *short* device: a phone in landscape and a wearable are
        // both screens and both shorter than any such rule can allow. `device` is the render saying
        // so outright, so it must reach the extension.
        val onDevice = planner.plan(PreviewOverrides(device = "id:wearos_small_round"))
        assertTrue(
          (onDevice as KeyboardOverrideExtension).isDeviceScoped,
          "a device-scoped render must be marked as one",
        )
        assertFalse(
          (planner.plan(PreviewOverrides(widthPx = 360, heightPx = 120))
              as KeyboardOverrideExtension)
            .isDeviceScoped,
          "a render that names no device leaves the decision to the surface size",
        )
        assertFalse(
          (planner.plan(PreviewOverrides(device = "  ")) as KeyboardOverrideExtension)
            .isDeviceScoped,
          "a blank device string is not a device",
        )
      }

      test("an explicitly requested band is not second-guessed by any gate") {
        // `KeyboardOverride(visible = …)` is a caller pinning the band. Whatever the size / device
        // rules would infer, an explicit request has to be what the composition reads — otherwise
        // "render this screen with its keyboard up" silently renders it down (issue #3491).
        KeyboardController.seed(KeyboardOverride(visible = true))
        assertEquals(true, KeyboardController.requestedVisible.value)

        KeyboardController.seed(KeyboardOverride(visible = false))
        assertEquals(false, KeyboardController.requestedVisible.value)

        // Nothing pinned ⇒ null, and the gate is free to infer from the surface.
        KeyboardController.clearOverride()
        assertNull(KeyboardController.requestedVisible.value)
        KeyboardController.notifyImeVisibility(true)
        assertNull(
          KeyboardController.requestedVisible.value,
          "app-side IME state is not an explicit request — it stays inferrable",
        )
      }

      test("controller starts hidden with no key pressed") {
        KeyboardController.resetForNewSession()
        assertFalse(KeyboardController.softInputVisible.value)
        assertNull(KeyboardController.pressedKey.value)
      }

      test("notifyImeVisibility flips the natural state") {
        KeyboardController.notifyImeVisibility(true)
        assertTrue(KeyboardController.softInputVisible.value)

        KeyboardController.notifyImeVisibility(false)
        assertFalse(KeyboardController.softInputVisible.value)
      }

      test("seed with visible true forces band visible regardless of natural state") {
        KeyboardController.notifyImeVisibility(false)
        KeyboardController.seed(KeyboardOverride(visible = true))
        assertTrue(
          KeyboardController.softInputVisible.value,
          "forced visibility wins over natural=false",
        )

        KeyboardController.clearOverride()
        assertFalse(
          KeyboardController.softInputVisible.value,
          "clearing the override falls back to the natural false state",
        )
      }

      test("seed with visible false forces band hidden regardless of natural state") {
        KeyboardController.notifyImeVisibility(true)
        KeyboardController.seed(KeyboardOverride(visible = false))
        assertFalse(
          KeyboardController.softInputVisible.value,
          "forced hidden wins over natural=true",
        )
      }

      test("key press implies band visible without explicit show") {
        KeyboardController.notifyImeVisibility(false)
        assertFalse(KeyboardController.softInputVisible.value)

        // Interactive `KEY_DOWN` from a daemon client without an app `show()` first — the band
        // still
        // raises so the agent's typing isn't shown against a hidden keyboard.
        KeyboardController.notifyKeyDown("h")
        assertTrue(
          KeyboardController.softInputVisible.value,
          "pressing a key without explicit show() should raise the band",
        )
        assertEquals("h", KeyboardController.pressedKey.value)

        KeyboardController.notifyKeyUp("h")
        assertNull(KeyboardController.pressedKey.value)
        assertFalse(
          KeyboardController.softInputVisible.value,
          "releasing the only held key should lower the band when there's no natural visibility",
        )
      }

      test("notifyKeyUp with mismatched label leaves the press intact") {
        KeyboardController.notifyKeyDown("a")
        KeyboardController.notifyKeyUp("z")
        assertEquals(
          "a",
          KeyboardController.pressedKey.value,
          "an out-of-order release for a different key shouldn't clear the held cap",
        )

        KeyboardController.notifyKeyUp()
        assertNull(
          KeyboardController.pressedKey.value,
          "explicit null release force-clears the held cap",
        )
      }
    }
}
