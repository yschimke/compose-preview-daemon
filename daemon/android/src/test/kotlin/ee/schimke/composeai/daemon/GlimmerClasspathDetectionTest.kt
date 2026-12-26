package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.net.URLClassLoader
import kotlin.test.assertFalse

val GlimmerClasspathDetectionTest by testSuite {
  test("returns false for a consumer without glimmer") {
    val emptyLoader = URLClassLoader(emptyArray(), ClassLoader.getSystemClassLoader().parent)
    assertFalse(isGlimmerAvailable(emptyLoader))
  }
}
