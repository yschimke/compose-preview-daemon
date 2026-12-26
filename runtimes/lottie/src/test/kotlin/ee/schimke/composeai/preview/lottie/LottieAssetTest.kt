package ee.schimke.composeai.preview.lottie

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val LottieAssetTest by testSuite {
  test("loads asset from classpath") {
    val json = loadLottieAsset("lottie/test-anim.json")
    assertTrue(json.contains("\"v\""), "expected Lottie JSON content")
  }

  test("tolerates leading slash") {
    assertEquals(
      loadLottieAsset("lottie/test-anim.json"),
      loadLottieAsset("/lottie/test-anim.json"),
    )
  }

  test("missing asset throws helpfully") {
    val ex =
      assertFailsWith<IllegalArgumentException> {
        loadLottieAsset("lottie/does-not-exist.json")
      }
    assertTrue(
      ex.message!!.contains("src/main/resources"),
      "message should point at src/main/resources",
    )
  }
}
