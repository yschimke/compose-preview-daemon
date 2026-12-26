package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Covers the still SVG capture: [renderSvgAsset] inflates a discovered `.svg` off the render
 * classpath via Skia's `loadSvgPainter` and encodes a single PNG. The fixture `svg/badge.svg` is a
 * gradient-filled rounded square with a white ring + triangle, so a correct render is opaque and
 * multi-coloured (not a blank/transparent frame).
 */
val DesktopSvgRendererTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("renders a non-empty multi-colour png from a classpath svg") {
        val outputFile = File(tempFolder.resolve("renders").apply { mkdirs() }, "badge.png")
        renderSvgAsset(
          assetPath = "svg/badge.svg",
          widthPx = 120,
          heightPx = 120,
          density = 1.0f,
          showBackground = false,
          backgroundColor = 0L,
          outputFile = outputFile,
        )

        assertTrue(
          outputFile.exists() && outputFile.length() > 0,
          "rendered PNG must exist and be non-empty",
        )

        val image = ImageIO.read(ByteArrayInputStream(outputFile.readBytes()))
        assertTrue(image != null, "PNG must decode")
        // The badge fills the frame with a gradient plus white/dark accents — a correct render has
        // many
        // distinct colours. A blank or single-fill frame (a decode/draw failure) would have ≤ 2.
        val distinct = buildSet {
          for (y in 0 until image.height) for (x in 0 until image.width) add(image.getRGB(x, y))
        }
        assertTrue(
          distinct.size > 100,
          "expected a multi-colour render, got ${distinct.size} colour(s)",
        )
      }

      test("missing classpath svg fails with a clear error") {
        assertFailsWith<IllegalArgumentException> {
          renderSvgAsset(
            assetPath = "svg/does-not-exist.svg",
            widthPx = 32,
            heightPx = 32,
            density = 1.0f,
            showBackground = false,
            backgroundColor = 0L,
            outputFile = File(tempFolder.resolve("out").apply { mkdirs() }, "x.png"),
          )
        }
      }
    }
}
