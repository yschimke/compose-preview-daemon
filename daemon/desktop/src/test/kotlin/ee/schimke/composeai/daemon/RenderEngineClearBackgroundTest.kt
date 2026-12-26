package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end proof for the `clearBackground` ("crisp outline") override on the desktop backend.
 *
 * Renders [SurfaceCardSquare] — a Material 3 `Surface` that reads `LocalPreviewBackgroundCleared`,
 * mirroring the design-catalog `CatalogSticker` — twice through the real [RenderEngine] /
 * [DesktopHost] path:
 *
 * * **default** (no override): the harness paints a background AND the `Surface` paints its opaque
 *   `colorScheme.surface` fill, so the corner pixels are fully opaque.
 * * **cleared** (`clearBackground=true`): the harness background is forced transparent (Layer 1)
 *   and the `Surface` drops its own fill (Layer 2, via the provided local), so the corner pixels
 *   are fully transparent — a component silhouette on transparency.
 *
 * The centre purple box is opaque in both, so it's the stable landmark; only the corners move. Both
 * PNGs are copied to `build/clearbg-evidence/` for the PR's before/after visual evidence.
 */
val RenderEngineClearBackgroundTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("clear background makes the surface transparent") {
        val outputDir = tempFolder.resolve("renders").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val host = DesktopHost(engine = engine)
        host.start()
        val evidenceDir = File("build/clearbg-evidence").apply { mkdirs() }
        try {
          val defaultPng = render(host, clearBackground = false, baseName = "surface-card-default")
          val clearedPng = render(host, clearBackground = true, baseName = "surface-card-clear")

          defaultPng.copyTo(File(evidenceDir, "surface-card-default.png"), overwrite = true)
          clearedPng.copyTo(File(evidenceDir, "surface-card-clear.png"), overwrite = true)

          val defaultAlpha = (cornerArgb(defaultPng) ushr 24) and 0xFF
          val clearedAlpha = (cornerArgb(clearedPng) ushr 24) and 0xFF

          assertEquals(0xFF, defaultAlpha, "default render corner must be fully opaque")
          assertEquals(0x00, clearedAlpha, "cleared render corner must be fully transparent")

          // The outlined button itself survives clearing — its border stroke + label are still
          // opaque,
          // so the cleared render is a crisp floating outline, not an empty PNG. But it paints far
          // less
          // than the default render, whose whole surface card is filled: clearing removes the
          // background,
          // not the component.
          val defaultOpaque = opaquePixelCount(defaultPng)
          val clearedOpaque = opaquePixelCount(clearedPng)
          assertTrue(
            clearedOpaque > 50,
            "cleared render must still contain the outlined component (some opaque pixels), got $clearedOpaque",
          )
          assertTrue(
            clearedOpaque < defaultOpaque / 2,
            "cleared render ($clearedOpaque opaque px) must paint far less than the filled default " +
              "($defaultOpaque opaque px) — the surface fill is gone",
          )
        } finally {
          host.shutdown()
        }
      }
    }
}

private fun render(host: DesktopHost, clearBackground: Boolean, baseName: String): File {
  val spec =
    RenderSpec(
      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
      functionName = "SurfaceCardSquare",
      widthPx = 220,
      heightPx = 96,
      density = 1.0f,
      clearBackground = clearBackground,
      outputBaseName = baseName,
    )
  val result =
    host.submit(RenderRequest.Render(target = RenderTarget.Spec(spec)), timeoutMs = 60_000)
  assertNotNull(result.artifact.pathOrNull(), "pngPath must be populated")
  val png = File(result.artifact.pathOrNull()!!)
  assertTrue(png.exists(), "rendered PNG must exist: ${png.absolutePath}")
  return png
}

/** ARGB of the top-left corner pixel — the background signal. */
private fun cornerArgb(png: File): Int {
  val img = ByteArrayInputStream(png.readBytes()).use { ImageIO.read(it) }
  assertNotNull(img, "PNG must decode")
  return img.getRGB(2, 2)
}

/** Count of fully-opaque pixels — the amount of "painted" surface in the render. */
private fun opaquePixelCount(png: File): Int {
  val img = ByteArrayInputStream(png.readBytes()).use { ImageIO.read(it) }
  var n = 0
  for (y in 0 until img.height) for (x in 0 until img.width) {
    if (((img.getRGB(x, y) ushr 24) and 0xFF) == 0xFF) n++
  }
  return n
}
