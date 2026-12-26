package ee.schimke.composeai.daemon

import androidx.compose.ui.input.key.Key
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Issue #1230 — pinning test for the desktop wire-format keycode → Compose [Key] table. The
 * end-to-end `key_down_input_flips_state_and_repaints` test in [DesktopInteractiveSessionTest]
 * covers the dispatch path for a single keycode; this fixture cheaply pins the larger surface area
 * (F-keys, numpad, punctuation, locks) so a drift between [InteractiveKeyCodes] /
 * [ANDROID_KEYCODE_TO_COMPOSE_KEY] and the Skiko `Key.*` constants trips here, not on a render.
 */
val DesktopKeyDispatchTest by testSuite {
  test("translates letters and digits") {
    assertEquals(Key.A, androidKeycodeToComposeKey("29"))
    assertEquals(Key.Z, androidKeycodeToComposeKey("54"))
    assertEquals(Key.Zero, androidKeycodeToComposeKey("7"))
    assertEquals(Key.Nine, androidKeycodeToComposeKey("16"))
  }

  test("translates function keys") {
    assertEquals(Key.F1, androidKeycodeToComposeKey("131"))
    assertEquals(Key.F12, androidKeycodeToComposeKey("142"))
  }

  test("translates numpad keys") {
    assertEquals(Key.NumPad0, androidKeycodeToComposeKey("144"))
    assertEquals(Key.NumPad9, androidKeycodeToComposeKey("153"))
    assertEquals(Key.NumPadDivide, androidKeycodeToComposeKey("154"))
    assertEquals(Key.NumPadMultiply, androidKeycodeToComposeKey("155"))
    assertEquals(Key.NumPadSubtract, androidKeycodeToComposeKey("156"))
    assertEquals(Key.NumPadAdd, androidKeycodeToComposeKey("157"))
    assertEquals(Key.NumPadDot, androidKeycodeToComposeKey("158"))
    assertEquals(Key.NumPadComma, androidKeycodeToComposeKey("159"))
    assertEquals(Key.NumPadEnter, androidKeycodeToComposeKey("160"))
    assertEquals(Key.NumPadEquals, androidKeycodeToComposeKey("161"))
  }

  test("translates punctuation") {
    assertEquals(Key.Minus, androidKeycodeToComposeKey("69"))
    assertEquals(Key.Equals, androidKeycodeToComposeKey("70"))
    assertEquals(Key.LeftBracket, androidKeycodeToComposeKey("71"))
    assertEquals(Key.RightBracket, androidKeycodeToComposeKey("72"))
    assertEquals(Key.Backslash, androidKeycodeToComposeKey("73"))
    assertEquals(Key.Semicolon, androidKeycodeToComposeKey("74"))
    assertEquals(Key.Apostrophe, androidKeycodeToComposeKey("75"))
    assertEquals(Key.Comma, androidKeycodeToComposeKey("55"))
    assertEquals(Key.Period, androidKeycodeToComposeKey("56"))
    assertEquals(Key.Slash, androidKeycodeToComposeKey("76"))
    assertEquals(Key.Grave, androidKeycodeToComposeKey("68"))
  }

  test("translates locks") {
    assertEquals(Key.CapsLock, androidKeycodeToComposeKey("115"))
    assertEquals(Key.NumLock, androidKeycodeToComposeKey("143"))
    assertEquals(Key.ScrollLock, androidKeycodeToComposeKey("116"))
  }

  test("null or unmapped input returns null") {
    assertNull(androidKeycodeToComposeKey(null))
    assertNull(androidKeycodeToComposeKey(""))
    assertNull(androidKeycodeToComposeKey("not-a-number"))
    // KEYCODE_F13 = 183 — the issue caps the table at F1–F12 so F13+ stays unmapped.
    assertNull(androidKeycodeToComposeKey("183"))
  }
}
