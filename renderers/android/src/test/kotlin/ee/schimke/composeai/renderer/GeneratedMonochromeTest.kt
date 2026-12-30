package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

val GeneratedMonochromeTest by testSuite {
  fun alphaOf(vararg rgb: Int) = generatedMonochromeAlpha(rgb).toList()

  test("light artwork is opaque and dark artwork is clear") {
    assertEquals(listOf(0, 255), alphaOf(0x000000, 0xFFFFFF))
  }

  test("a narrow brightness range is stretched to the full one") {
    assertEquals(listOf(0, 255), alphaOf(0x202020, 0x404040))
  }

  test("brightness is the plain average of the channels") {
    // Pure green and pure blue differ in luminance but not in average.
    assertEquals(alphaOf(0x000000, 0x00FF00, 0xFFFFFF), alphaOf(0x000000, 0x0000FF, 0xFFFFFF))
  }

  test("mid tones are pushed away from the middle") {
    // 64 -> 64 * 64/128 = 32; 192 -> 255 - (64/128 * 63) = 224.
    assertEquals(listOf(0, 32, 224, 255), alphaOf(0x000000, 0x404040, 0xC0C0C0, 0xFFFFFF))
  }

  test("a flat icon keeps its brightness") {
    assertEquals(listOf(0x80, 0x80), alphaOf(0x808080, 0x808080))
  }

  test("no pixels is not an error") {
    assertContentEquals(IntArray(0), generatedMonochromeAlpha(IntArray(0)))
  }
}
