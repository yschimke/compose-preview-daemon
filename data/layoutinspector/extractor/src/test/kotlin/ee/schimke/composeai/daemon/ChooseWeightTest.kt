package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pins the CSS / Compose font-weight matching rule used to pick the resolved face for a
 * `FontListFontFamily` (issue #1934) — so the typography projection reports the face Compose
 * actually draws, not the first one declared.
 */
val ChooseWeightTest by testSuite {
  test("exact weight wins") {
    assertEquals(700, chooseWeight(listOf(300, 700), 700))
    assertEquals(400, chooseWeight(listOf(400, 700), 400))
  }

  test("above 500 prefers nearest heavier then lighter") {
    // The regression Codex flagged: weights 300/700, requesting SemiBold (600) must resolve to 700
    // (the nearest heavier face Compose picks), not 300 (declaration order).
    assertEquals(700, chooseWeight(listOf(300, 700), 600))
    // No heavier face available → fall back to the nearest lighter one.
    assertEquals(300, chooseWeight(listOf(100, 300), 600))
  }

  test("below 400 prefers nearest lighter then heavier") {
    assertEquals(300, chooseWeight(listOf(300, 700), 350))
    assertEquals(700, chooseWeight(listOf(700, 900), 350))
  }

  test("in 400 to 500 prefers range then lighter then heavier") {
    // [target, 500] ascending first.
    assertEquals(500, chooseWeight(listOf(300, 500, 700), 450))
    // Nothing in [target, 500] → nearest lighter.
    assertEquals(300, chooseWeight(listOf(300, 700), 450))
    // Nothing in [target, 500] and nothing lighter → nearest heavier (> 500).
    assertEquals(700, chooseWeight(listOf(700, 900), 450))
  }

  test("empty list resolves to null") {
    assertNull(chooseWeight(emptyList(), 400))
  }
}
