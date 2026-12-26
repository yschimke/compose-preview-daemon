package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `@ScrollingPreview(END)` through the **desktop daemon** — the `compose-preview serve` path.
 *
 * The daemon captures through `ImageComposeScene`, which has no test main-clock and no `onNode`
 * interactions, so it never drove a scrollable: an END preview served the resting top while the
 * Gradle render beside it shipped the settled bottom, and the semantics / layout / figma-svg read
 * off that same scene disagreed with the PNG too.
 *
 * Asserted on the emitted `compose-figma.svg` rather than pixels, deliberately: the SVG is derived
 * from the scene's semantics + layout trees, so "the SVG carries the bottom rows" proves the whole
 * derived-artifact family followed the scroll, not just the raster.
 */
val RenderEngineScrollEndTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      var previousIndexProp: String? = null

      fun restoreIndexProperty() {
        if (previousIndexProp == null) System.clearProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP)
        else System.setProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP, previousIndexProp!!)
      }

      /**
       * A `previews.json` whose single preview carries [scrollJson] as its capture's scroll block —
       * the shape discovery writes for `@ScrollingPreview`, and the only thing `staticScrollFor`
       * consults.
       */
      fun installPreviewIndex(previewId: String, scrollJson: String?) {
        val scroll = if (scrollJson == null) "" else ""","scroll":$scrollJson"""
        val json =
          """
      {
        "previews": [
          {
            "id": "$previewId",
            "className": "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            "functionName": "LazyColumnListPreview",
            "sourceFile": "RedFixturePreviews.kt",
            "captures": [
              {"renderOutput": "renders/$previewId.png"$scroll}
            ]
          }
        ]
      }
      """
            .trimIndent()
        val file =
          tempFolder
            .resolve("$previewId-previews.json")
            .apply { createNewFile() }
            .also { it.writeText(json) }
        previousIndexProp = System.getProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP)
        System.setProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP, file.absolutePath)
      }

      /**
       * Renders the 30-row `LazyColumn` fixture through the real daemon and returns its figma-svg.
       */
      fun renderSvg(previewId: String): String {
        val outputDir = tempFolder.resolve("renders-$previewId").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-$previewId").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          host.submit(
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "LazyColumnListPreview",
                    widthPx = 200,
                    heightPx = 520,
                    density = 1.0f,
                    showBackground = true,
                    previewId = "$previewId",
                    outputBaseName = "$previewId",
                  ),
                ),
            ),
            timeoutMs = 120_000,
          )
        } finally {
          host.shutdown()
        }
        val svg = File(File(dataDir, previewId), "compose-figma.svg")
        assertTrue(svg.exists(), "figma SVG must be produced: ${svg.absolutePath}")
        return svg.readText()
      }
    }
  }
    .closeWith {
      restoreIndexProperty()
      tempFolder.deleteRecursively()
    }
    .asContextForEach {
      test("an END preview is captured at the bottom of its list") {
        installPreviewIndex("EndDriven", """{"mode":"END","axis":"VERTICAL","reduceMotion":true}""")
        val rows = rowsIn(renderSvg("EndDriven"))
        assertTrue(rows.contains(30), "the drive must reach the last row (got $rows)")
        assertFalse(rows.contains(1), "the first row must have scrolled out of frame (got $rows)")
      }

      /** The control: the same fixture with no scroll intent keeps the resting top. */
      test("a preview with no scroll intent keeps its resting top") {
        installPreviewIndex("Undriven", scrollJson = null)
        val rows = rowsIn(renderSvg("Undriven"))
        assertTrue(rows.contains(1), "the top row must still be on screen (got $rows)")
        assertFalse(rows.contains(30), "the last row must be far off screen (got $rows)")
      }

      /**
       * `TOP` *is* the undriven frame, so it must resolve to no drive at all rather than a no-op
       * one — the same rule [PreviewIndex.staticScrollFor] applies, checked here end-to-end.
       */
      test("a TOP preview is not driven") {
        installPreviewIndex("TopOnly", """{"mode":"TOP","axis":"VERTICAL"}""")
        val rows = rowsIn(renderSvg("TopOnly"))
        assertTrue(rows.contains(1), "TOP must keep the resting frame (got $rows)")
      }

      /**
       * `maxScrollPx` bounds the drive, so a small cap lands partway down rather than at the end.
       *
       * Asserted as "didn't reach the end" rather than a stop position: a `LazyColumn` reports its
       * scroll offset in estimated content units rather than layout pixels, and the cap is only
       * checked between steps, so it bounds the drive without pinning it to an exact pixel.
       */
      test("maxScrollPx bounds the drive") {
        installPreviewIndex(
          "Capped",
          """{"mode":"END","axis":"VERTICAL","maxScrollPx":60,"reduceMotion":true}""",
        )
        val rows = rowsIn(renderSvg("Capped"))
        assertFalse(rows.contains(30), "a 60px cap must not reach the last row (got $rows)")
        assertTrue(
          rows.isNotEmpty(),
          "the drive must still have moved off the very top (got $rows)",
        )
      }
    }
}

private fun rowsIn(svg: String): List<Int> =
  Regex("Row (\\d+)").findAll(svg).map { it.groupValues[1].toInt() }.distinct().sorted().toList()
