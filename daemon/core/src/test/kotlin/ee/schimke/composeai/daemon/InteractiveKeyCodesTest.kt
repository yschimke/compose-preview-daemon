package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

val InteractiveKeyCodesTest by testSuite {
  test("parse accepts decimal wire spelling with whitespace") {
    assertEquals(InteractiveKeyCodes.A, InteractiveKeyCodes.parse(" 29 "))
    assertEquals(InteractiveKeyCodes.F12, InteractiveKeyCodes.parse("142"))
  }

  test("parse returns null for missing blank or non numeric wire values") {
    assertNull(InteractiveKeyCodes.parse(null))
    assertNull(InteractiveKeyCodes.parse(" "))
    assertNull(InteractiveKeyCodes.parse("KEYCODE_A"))
  }

  test("constants pin android keycode ranges used by clients") {
    assertEquals(29, InteractiveKeyCodes.A)
    assertEquals(54, InteractiveKeyCodes.Z)
    assertEquals(7, InteractiveKeyCodes.DIGIT_0)
    assertEquals(16, InteractiveKeyCodes.DIGIT_9)
    assertEquals(131, InteractiveKeyCodes.F1)
    assertEquals(142, InteractiveKeyCodes.F12)
    assertEquals(144, InteractiveKeyCodes.NUMPAD_0)
    assertEquals(161, InteractiveKeyCodes.NUMPAD_EQUALS)
    assertEquals(62, InteractiveKeyCodes.SPACE)
    assertEquals(67, InteractiveKeyCodes.BACKSPACE)
  }
}
