package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.fonts.google.GoogleFontKey
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** End-to-end regression for the embedded Remote Compose font-family loss in issue #4935. */
val FigmaSvgRemoteComposeFontEmbedTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("embedded remote compose svg keeps the resolved file font family") {
        val outputDir = tempFolder.resolve("renders").apply { mkdirs() }
        val cacheDir = tempFolder.resolve("font-cache").apply { mkdirs() }
        val faceBytes = readFixtureFont()
        val embeddedFamily = checkNotNull(FigmaResourceFonts.familyName(faceBytes))
        for (weight in listOf(400, 450, 500)) {
          File(cacheDir, GoogleFontKey("Roboto Flex", weight, false).fileName())
            .writeBytes(faceBytes)
        }

        val properties =
          mapOf(
            RenderEngine.OUTPUT_DIR_PROP to outputDir.absolutePath,
            "roborazzi.test.record" to "true",
            "composeai.fonts.cacheDir" to cacheDir.absolutePath,
            "composeai.fonts.offline" to "true",
            "composeai.fonts.failOnFallback" to "false",
            "composeai.svg.embedFonts" to "true",
          )
        val restore = properties.keys.associateWith(System::getProperty)
        properties.forEach(System::setProperty)
        FigmaResourceFonts.clear()

        val previewId = "remote-compose-roboto-flex"
        val host =
          PreviewManifestRouter(
            PreviewManifest(
              previews =
                listOf(
                  PreviewManifestEntry(
                    id = previewId,
                    className = "ee.schimke.composeai.daemon.RemoteComposeFontPreviewKt",
                    functionName = "RemoteComposeRobotoFlexCard",
                    widthPx = 240,
                    heightPx = 180,
                    density = 1.0f,
                    outputBaseName = previewId,
                  ),
                ),
            ),
          )
        host.start()
        try {
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = "$previewId")),
            timeoutMs = 120_000,
          )

          val dataDir = outputDir.parentFile!!.resolve("data").resolve(previewId)
          val svgFile = dataDir.resolve(ComposeFigmaSvgDataProducer.FILE_SVG)
          assertTrue(svgFile.exists(), "figma SVG must be produced: ${svgFile.absolutePath}")
          val svg = svgFile.readText()
          val fontLines =
            svg
              .lines()
              .filter { it.contains("<text") || it.contains("font-face") }
              .joinToString("\n")

          assertTrue(
            svg.contains("@font-face"),
            "the resolved file face must be embedded:\n$fontLines",
          )
          assertTrue(
            svg.contains("font-family:'$embeddedFamily'"),
            "the @font-face must use '$embeddedFamily':\n$fontLines",
          )
          assertTrue(
            svg.contains("font-family=\"$embeddedFamily"),
            "RemoteText must use '$embeddedFamily':\n$fontLines",
          )
          assertFalse(svg.contains("ComposeAI Missing Font"), "the export must not switch to tofu")
          assertFalse(
            dataDir.resolve(ComposeFigmaSvgDataProducer.FILE_FONT_WARNINGS).exists(),
            "a fully resolved Remote Compose export must not write font warnings",
          )
        } finally {
          host.shutdown()
          FigmaResourceFonts.clear()
          restore.forEach { (key, value) ->
            if (value == null) System.clearProperty(key) else System.setProperty(key, value)
          }
        }
      }
    }
}

private fun readFixtureFont(): ByteArray =
  checkNotNull(object {}.javaClass.getResourceAsStream("/composeai-test-fonts/warm-cache-face.ttf"))
    .use {
      it.readBytes()
    }
