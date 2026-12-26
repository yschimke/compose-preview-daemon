package ee.schimke.composeai.data.render.extensions.compose

import androidx.compose.ui.graphics.Color
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val ComposeColorSpecTest by testSuite {
  test("resolves rgb hex as opaque color") {
    assertEquals(Color(0xFF112233), ComposeColorSpec.resolve("#112233"))
  }

  test("resolves argb hex") {
    assertEquals(Color(0x80112233), ComposeColorSpec.resolve("#80112233"))
  }

  test("resolves known compose color constants") {
    assertEquals(Color.Black, ComposeColorSpec.resolve("Black"))
    assertEquals(Color.White, ComposeColorSpec.resolve("Color.White"))
    assertEquals(Color.Transparent, ComposeColorSpec.resolve("transparent"))
  }
}
