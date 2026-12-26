package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Android-backend regression guard for issue #3324 — a **retired** (composed but unplaced)
 * subcomposition slot must not reach the `compose/figma-svg` export.
 *
 * A lazy container does not discard a row the moment it leaves the viewport: the row stays composed
 * with its text attached while Compose stops *placing* it, and an unplaced node reports `(0,0,0,0)`
 * bounds. The export's zero-bounds recovery — meant for a subcomposed field/button whose
 * coordinates were detached — then anchored that row at its **parent's** origin, so retired content
 * came back as a ghost painted over the top of the screen. On JetNews' `Screens/Article` the
 * retired article body reappeared inside the `TopAppBar` group over the hero image; on JetLagged's
 * sleep graph card the retired `1Y` tab reappeared at the card's top-left.
 *
 * [ScrolledLazyColumnPreview] reproduces it on the backend the defect was reported on: the list
 * scrolls to row 9 before capture, so rows 1…8 are retired.
 */
val FigmaSvgRetiredSlotTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("a retired lazy row is not exported over the visible screen") {
        val outputDir = tempFolder.resolve("renders-retired-slot").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        System.setProperty("roborazzi.test.record", "true")
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "retired-slot",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "ScrolledLazyColumnPreview",
                  widthPx = 200,
                  heightPx = 520,
                  density = 1.0f,
                  outputBaseName = "retired-slot",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = "retired-slot")),
            timeoutMs = 120_000,
          )
        } finally {
          host.shutdown()
        }
        val svg =
          outputDir.parentFile!!
            .resolve("data")
            .resolve("retired-slot")
            .resolve("compose-figma.svg")
        assertTrue(svg.exists(), "figma SVG must be produced: ${svg.absolutePath}")
        val text = svg.readText()
        // Every exported row must sit at its own place. A retired row carries no placement of its
        // own,
        // so the ghosts all stacked at the same recovered parent origin — several rows sharing one
        // `y`
        // is exactly the defect, and asserting it this way stays true however many rows Compose
        // happens
        // to retire for a given viewport.
        val rows =
          Regex("<text[^>]*\\by=\"([0-9.]+)\"[^>]*>Row ([0-9]+)</text>")
            .findAll(text)
            .map { it.groupValues[2].toInt() to it.groupValues[1].toDouble() }
            .toList()
        assertTrue(
          rows.any { it.first == 9 },
          "the visible rows must still be exported (got $rows)",
        )
        val stacked = rows.groupBy { it.second }.filterValues { it.size > 1 }
        assertEquals(
          emptyMap<Double, List<Pair<Int, Double>>>(),
          stacked,
          "no two rows may be exported at the same y (retired ghosts):\n$text",
        )
        assertEquals(
          rows.sortedBy { it.first },
          rows.sortedBy { it.second },
          "the exported rows must run down the screen in index order (got $rows)",
        )
      }
    }
}
