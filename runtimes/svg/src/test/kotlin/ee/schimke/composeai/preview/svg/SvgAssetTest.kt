package ee.schimke.composeai.preview.svg

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val SvgAssetTest by testSuite {
  test("loads asset from classpath") {
    val bytes = loadSvgAsset("svg/test-badge.svg")
    assertTrue(bytes.decodeToString().contains("<svg"), "expected SVG content")
  }

  test("tolerates leading slash") {
    assertContentEquals(loadSvgAsset("svg/test-badge.svg"), loadSvgAsset("/svg/test-badge.svg"))
  }

  test("missing asset throws helpfully") {
    val ex = assertFailsWith<IllegalArgumentException> { loadSvgAsset("svg/does-not-exist.svg") }
    assertTrue(
      ex.message!!.contains("src/main/resources"),
      "message should point at src/main/resources",
    )
  }
}
