package ee.schimke.composeai.data.displayfilter

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.render.extensions.CommonDataProducts
import ee.schimke.composeai.data.render.extensions.ExtensionContextData
import ee.schimke.composeai.data.render.extensions.ExtensionPostCaptureContext
import ee.schimke.composeai.data.render.extensions.RecordingDataProductStore
import ee.schimke.composeai.data.render.extensions.RenderImageArtifact
import ee.schimke.composeai.data.render.extensions.provides
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val DisplayFilterExtensionTest by testSuite {
  testFixture {
    object {
      val temp: File = createTempDirectory().toFile()

      fun writeSolidPng(width: Int, height: Int, argb: Int): File {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until height) {
          for (x in 0 until width) {
            image.setRGB(x, y, argb)
          }
        }
        val file = temp.resolve("base-${System.nanoTime()}.png").apply { createNewFile() }
        ImageIO.write(image, "png", file)
        return file
      }
    }
  }
    .closeWith { temp.deleteRecursively() }
    .asContextForEach {
      test("emits one png per enabled filter under the configured output directory") {
        val source = writeSolidPng(width = 4, height = 4, argb = 0xFFFF0000.toInt())
        val outputDir = temp.resolve("renders").apply { mkdirs() }
        val store = RecordingDataProductStore()
        store.put(CommonDataProducts.ImageArtifact, RenderImageArtifact(path = source.absolutePath))

        val context =
          ExtensionPostCaptureContext(
            extensionId = DisplayFilterExtension().id,
            previewId = "demo.SomePreview",
            renderMode = "default",
            products = store.scopedFor(DisplayFilterExtension()),
            data =
              ExtensionContextData.of(
                DisplayFilterContextKeys.OutputDirectory provides outputDir,
                DisplayFilterContextKeys.Filters provides
                  listOf(DisplayFilter.Grayscale, DisplayFilter.Invert),
              ),
          )

        DisplayFilterExtension().process(context)

        val emitted = store.require(DisplayFilterDataProducts.Variants).artifacts
        assertEquals(2, emitted.size)
        assertEquals(
          setOf(DisplayFilter.Grayscale, DisplayFilter.Invert),
          emitted.map { it.filter }.toSet(),
        )
        for (artifact in emitted) {
          val file = File(artifact.path)
          assertTrue(file.isFile, "missing ${file.absolutePath}")
          assertEquals(outputDir, file.parentFile)
        }

        // Pure red (255,0,0) under grayscale -> 54,54,54; under invert -> 0,255,255.
        val grayPixel = readFirstPixel(emitted.first { it.filter == DisplayFilter.Grayscale }.path)
        assertEquals(0xFF363636.toInt(), grayPixel)
        val invertPixel = readFirstPixel(emitted.first { it.filter == DisplayFilter.Invert }.path)
        assertEquals(0xFF00FFFF.toInt(), invertPixel)
      }

      test("empty filter list emits empty artifacts and does not require output directory") {
        val source = writeSolidPng(width = 2, height = 2, argb = 0xFF112233.toInt())
        val store = RecordingDataProductStore()
        store.put(CommonDataProducts.ImageArtifact, RenderImageArtifact(path = source.absolutePath))

        val context =
          ExtensionPostCaptureContext(
            extensionId = DisplayFilterExtension().id,
            previewId = null,
            renderMode = null,
            products = store.scopedFor(DisplayFilterExtension()),
            data = ExtensionContextData.Empty,
          )

        DisplayFilterExtension().process(context)
        val variants = store.require(DisplayFilterDataProducts.Variants)
        assertTrue(variants.artifacts.isEmpty())
      }
    }
}

private fun readFirstPixel(path: String): Int = ImageIO.read(File(path)).getRGB(0, 0)
