package ee.schimke.composeai.renderer.uiautomator

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Pure-JVM coverage of the JSON wire format for [Selector]. Exercised standalone (no Robolectric
 * sandbox) because everything here is data-shape conversion.
 */
val SelectorJsonTest by testSuite {
  test("simple selector round-trips") {
    val original = By.text("Submit").enabled(true)
    val json = original.encodeJson()
    val parsed = decodeSelectorJson(json)
    assertEquals(original, parsed)
    // Wire shape is the documented flat object — no nulls, no defaults.
    assertEquals("""{"text":"Submit","enabled":true}""", json)
  }

  test("regex variant uses the parallel textMatches key on the wire") {
    val original = By.textMatches("Item \\d+").clickable()
    val json = original.encodeJson()
    val parsed = decodeSelectorJson(json)
    assertEquals(original, parsed)
    assertTrue(json.contains("\"textMatches\":\"Item \\\\d+\""))
    assertTrue(json.contains("\"clickable\":true"))
  }

  test("tree predicates serialize as nested arrays") {
    val original = By.desc("row-2").hasDescendant(By.text("Bob"))
    val json = original.encodeJson()
    val parsed = decodeSelectorJson(json)
    assertEquals(original, parsed)
    assertEquals("""{"desc":"row-2","hasDescendant":[{"text":"Bob"}]}""", json)
  }

  test("unknown JSON keys are tolerated for forward-compat") {
    val parsed = decodeSelectorJson("""{"text":"Submit","futureField":"ignored"}""")
    assertEquals(By.text("Submit"), parsed)
  }

  test("mutually exclusive text and textMatches are rejected") {
    val ex =
      assertFailsWith<IllegalArgumentException> {
        decodeSelectorJson("""{"text":"a","textMatches":"b"}""")
      }
    assertTrue(ex.message!!.contains("text"), ex.message!!)
  }

  test("every BySelector chain we expose round-trips through JSON") {
    val original =
      Selector()
        .text("Submit")
        .desc("button-row")
        .clazz("android.widget.Button")
        .res("submit-btn")
        .enabled(true)
        .clickable(true)
        .longClickable(false)
        .checkable(true)
        .checked(true)
        .selected(true)
        .focused(false)
        .scrollable(false)
        .hasChild(By.text("Inner"))
        .hasDescendant(By.desc("badge"))
    val parsed = decodeSelectorJson(original.encodeJson())
    assertEquals(original, parsed)
  }
}
