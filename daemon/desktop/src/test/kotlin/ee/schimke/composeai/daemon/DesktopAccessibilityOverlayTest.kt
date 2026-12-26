package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.previewdata.AccessibilityNode
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the AWT overlay composer: synthetic nodes + a tiny source PNG compose into an image whose
 * width is the (upscaled) screenshot width plus the 540px legend panel, and whose left-hand
 * screenshot region carries a translucent palette-coloured fill over a node's bounds.
 */
val DesktopAccessibilityOverlayTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("composes screenshot plus 540px legend and paints node fill") {
        // A 600x400 white source (>= MIN_SCREENSHOT_DIM so no upscale — width math is exact).
        val src = BufferedImage(600, 400, BufferedImage.TYPE_INT_RGB)
        val sg = src.createGraphics()
        sg.color = Color.WHITE
        sg.fillRect(0, 0, 600, 400)
        sg.dispose()
        val srcFile = tempFolder.resolve("source.png").apply { createNewFile() }
        ImageIO.write(src, "png", srcFile)

        val nodes =
          listOf(
            AccessibilityNode(
              label = "Submit",
              role = "Button",
              states = listOf("clickable"),
              merged = true,
              boundsInScreen = "40,40,200,120",
            ),
            AccessibilityNode(
              label = "Submit",
              role = null,
              states = emptyList(),
              merged = false,
              boundsInScreen = "60,60,180,100",
            ),
          )

        val dest = tempFolder.resolve("overlay.png").apply { createNewFile() }
        val out = DesktopAccessibilityOverlay.generate(srcFile, nodes, dest)
        assertNotNull(out, "overlay must be produced for non-empty nodes")

        val composite = ImageIO.read(dest)
        assertEquals(
          1140,
          composite.width,
          "composite width = source width (600) + LEGEND_WIDTH (540)",
        )
        assertEquals(400, composite.height, "composite height >= source height")

        // The merged node's fill is a translucent pastel over [40,40 .. 200,120]; sample a pixel
        // well
        // inside it (and inside the white source) — it must read as a tinted, non-white colour.
        val argb = composite.getRGB(100, 80)
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        assertTrue(
          !(r == 255 && g == 255 && b == 255),
          "node fill must tint the white screenshot (got #${Integer.toHexString(argb)})",
        )
        // First palette colour is pink (0xF8, 0xBB, 0xD0) at ~9% over white → reddest channel
        // highest.
        assertTrue(r >= g && r >= b, "pink-ish fill: red channel should dominate blue/green")
      }

      test("empty nodes produces no overlay") {
        val src = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
        val srcFile = tempFolder.resolve("empty-source.png").apply { createNewFile() }
        ImageIO.write(src, "png", srcFile)
        val dest = tempFolder.resolve("empty-overlay.png").apply { createNewFile() }
        dest.delete()

        val out = DesktopAccessibilityOverlay.generate(srcFile, emptyList(), dest)
        assertNull(out, "no overlay when there are no nodes")
        assertTrue(!dest.exists(), "dest file must not be written for empty nodes")
      }
    }
}
