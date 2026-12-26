package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.displayfilter.DisplayFilter
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val DisplayFilterDataProducerTest by testSuite {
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
      test("writes one png per filter and manifest enumerating them") {
        val rootDir = temp.resolve("data").apply { mkdirs() }
        val pngFile = writeSolidPng(width = 4, height = 4, argb = 0xFFFF0000.toInt())

        val records =
          DisplayFilterDataProducer.writeArtifacts(
            rootDir = rootDir,
            previewId = "demo.SomePreview",
            pngFile = pngFile,
            filters = listOf(DisplayFilter.Grayscale, DisplayFilter.Invert),
          )

        val previewDir = rootDir.resolve("demo.SomePreview")
        assertEquals(2, records.size)
        val grayscaleRecord = records.first { it.filter == DisplayFilter.Grayscale }
        assertTrue(File(grayscaleRecord.path).isFile)
        assertEquals(previewDir, File(grayscaleRecord.path).parentFile)

        val manifest = previewDir.resolve(DisplayFilterDataProducer.FILE_VARIANTS)
        assertTrue(manifest.isFile, "manifest at ${manifest.absolutePath}")
        val text = manifest.readText()
        assertTrue(text.contains("\"grayscale\""), "manifest mentions grayscale: $text")
        assertTrue(text.contains("\"invert\""), "manifest mentions invert: $text")
      }

      test("empty filter list skips manifest and pngs entirely") {
        val rootDir = temp.resolve("data").apply { mkdirs() }
        val pngFile = writeSolidPng(width = 2, height = 2, argb = 0xFF000000.toInt())

        val records =
          DisplayFilterDataProducer.writeArtifacts(
            rootDir = rootDir,
            previewId = "demo.Empty",
            pngFile = pngFile,
            filters = emptyList(),
          )

        assertEquals(emptyList<DisplayFilterArtifactRecord>(), records)
        assertTrue(rootDir.listFiles()?.toList().orEmpty().none { it.name == "demo.Empty" })
      }

      test("filter failure falls back to an empty manifest without throwing") {
        val rootDir = temp.resolve("data").apply { mkdirs() }
        val nonExistent = temp.resolve("missing.png").apply { createNewFile() }.also { it.delete() }
        // Pipeline logs + skips; producer still writes an empty manifest.
        val records =
          DisplayFilterDataProducer.writeArtifacts(
            rootDir = rootDir,
            previewId = "demo.Broken",
            pngFile = nonExistent,
            filters = listOf(DisplayFilter.Grayscale),
          )
        assertEquals(emptyList<DisplayFilterArtifactRecord>(), records)
        val manifest =
          rootDir.resolve("demo.Broken").resolve(DisplayFilterDataProducer.FILE_VARIANTS)
        assertTrue(manifest.isFile)
        assertNotNull(manifest.readText())
      }
    }
}
