package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

val KeyboardBandLabelsTest by testSuite {
  test("maps every letter to its lowercase band label") {
    val labels = ('a'..'z').map(Char::toString)

    labels.forEachIndexed { offset, label ->
      assertEquals(
        label,
        KeyboardBandLabels.fromAndroidKeycode((InteractiveKeyCodes.A + offset).toString()),
      )
    }
  }

  for ((keycode, label) in
    mapOf(
      InteractiveKeyCodes.COMMA to ",",
      InteractiveKeyCodes.PERIOD to ".",
      InteractiveKeyCodes.SPACE to "space",
      InteractiveKeyCodes.ENTER to "enter",
      InteractiveKeyCodes.BACKSPACE to "backspace",
      InteractiveKeyCodes.SHIFT_LEFT to "shift",
      InteractiveKeyCodes.SHIFT_RIGHT to "shift",
    )) {
    test("maps punctuation and special keys to band tokens: $keycode") {
      assertEquals(label, KeyboardBandLabels.fromAndroidKeycode(keycode.toString()))
    }
  }

  test("accepts whitespace around wire keycode") {
    assertEquals("a", KeyboardBandLabels.fromAndroidKeycode("  ${InteractiveKeyCodes.A}  "))
  }

  test("returns null for absent invalid or unmapped keycodes") {
    assertNull(KeyboardBandLabels.fromAndroidKeycode(null))
    assertNull(KeyboardBandLabels.fromAndroidKeycode(""))
    assertNull(KeyboardBandLabels.fromAndroidKeycode("KEYCODE_A"))
    assertNull(KeyboardBandLabels.fromAndroidKeycode(InteractiveKeyCodes.DIGIT_0.toString()))
  }
}
