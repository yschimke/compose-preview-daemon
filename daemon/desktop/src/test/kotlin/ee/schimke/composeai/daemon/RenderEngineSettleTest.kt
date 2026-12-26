package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.renderer.DesktopRenderWarningsSidecar
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `@SettledPreview` through the **desktop daemon** — the `compose-preview serve` path
 * (issue #4238).
 *
 * Both batch renderers honoured the annotation, and so did the Android daemon, so a live
 * Robolectric frame already agreed with its published PNG. The desktop daemon did not: a settled
 * CMP preview served live showed its first frame while the PNG beside it showed the settled one —
 * the same disagreement #4202 was about, moved one lane over.
 *
 * [TimedRevealPreview] is black until its `delay` fires and then paints a green square in the
 * middle, so each assertion here is about one pixel rather than about a heuristic. `delay` is the
 * load-bearing part: `scene.render(nanoTime)` drives Compose's frame clock but not
 * `kotlinx.coroutines.delay`, so raising the frame timestamp alone leaves the fixture black — only
 * a scene built on a `DesktopSettleClock` reveals it.
 */
val RenderEngineSettleTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      var previousIndexProp: String? = null

      fun restoreIndexProperty() {
        if (previousIndexProp == null) System.clearProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP)
        else System.setProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP, previousIndexProp!!)
      }

      /**
       * A `previews.json` whose single preview carries [settleJson] as its capture's settle block —
       * the shape discovery writes for `@SettledPreview`, and the only thing `staticSettleFor`
       * consults.
       */
      fun installPreviewIndex(previewId: String, settleJson: String?) {
        val settle = if (settleJson == null) "" else ""","settle":$settleJson"""
        val json =
          """
      {
        "previews": [
          {
            "id": "$previewId",
            "className": "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            "functionName": "TimedRevealPreview",
            "sourceFile": "RedFixturePreviews.kt",
            "captures": [
              {"renderOutput": "renders/$previewId.png"$settle}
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

      fun render(previewId: String): Pair<BufferedImage, File> {
        val outputDir = tempFolder.resolve("renders-$previewId").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val result =
          engine.render(
            RenderSpec(
              previewId = previewId,
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "TimedRevealPreview",
              widthPx = 100,
              heightPx = 100,
              density = 1.0f,
              showBackground = true,
              outputBaseName = previewId,
            ),
            requestId = 1L,
            classLoader = object {}.javaClass.classLoader,
          )
        val png = File(result.artifact.pathOrNull()!!)
        assertTrue(png.exists(), "PNG must be produced: ${png.absolutePath}")
        // Best-effort: keep a copy outside the auto-cleaned TemporaryFolder so the frames can be
        // inspected — and embedded as evidence — after the run. Never fails the test.
        runCatching {
          val keep = File("build/settle-daemon-evidence").also { it.mkdirs() }
          png.copyTo(File(keep, "$previewId.png"), overwrite = true)
        }
        return ImageIO.read(png) to png
      }
    }
  }
    .closeWith {
      restoreIndexProperty()
      tempFolder.deleteRecursively()
    }
    .asContextForEach {
      test("an auto settle reveals a time-driven component") {
        installPreviewIndex("AutoSettled", """{"afterMs":0,"maxMs":1000}""")
        assertTrue(
          revealed(render("AutoSettled").first),
          "the auto walk must run the fixture's 200ms delay out before capturing",
        )
      }

      test("an exact settle past the reveal captures the revealed component") {
        installPreviewIndex("ExactSettled", """{"afterMs":400,"maxMs":1000}""")
        val (image, png) = render("ExactSettled")
        assertTrue(revealed(image))
        val sidecar = DesktopRenderWarningsSidecar.pathFor(png)
        assertTrue(sidecar.exists(), "daemon exact settle must publish a phase pin")
        val json = sidecar.readText()
        assertTrue(json.contains("\"outcome\":\"phase_pinned\""))
        assertTrue(json.contains("\"atMs\":400"))
        assertTrue(json.contains("\"unsettledCaptures\":[]"))
      }

      /**
       * The other half of "exact means exact": a coordinate *before* the reveal has to capture the
       * frame before it, not walk on to a lull. If this passed for the same reason the auto case
       * does, the exact mode would be a bound rather than a coordinate.
       */
      test("an exact settle short of the reveal captures the frame before it") {
        installPreviewIndex("ExactEarly", """{"afterMs":100,"maxMs":1000}""")
        assertFalse(revealed(render("ExactEarly").first))
      }

      test("an exact settle advanced by a later drive does not claim the original phase") {
        val previewId = "ExactThenDriven"
        installPreviewIndex(previewId, """{"afterMs":400,"maxMs":1000}""")
        val outputDir = tempFolder.resolve("renders-$previewId").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val state =
          engine.setUp(
            RenderSpec(
              previewId = previewId,
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "TimedRevealPreview",
              widthPx = 100,
              heightPx = 100,
              density = 1.0f,
              showBackground = true,
              outputBaseName = previewId,
            ),
            classLoader = object {}.javaClass.classLoader,
          )
        try {
          engine.applyStaticSettle(state)
          // END-scroll and static interaction drives advance through this same cursor helper.
          state.nextVirtualFrameNanos()
          val result = engine.renderOnce(state, requestId = 1L)
          val png = File(result.artifact.pathOrNull()!!)
          assertTrue(png.exists())
          assertFalse(DesktopRenderWarningsSidecar.pathFor(png).exists())
        } finally {
          engine.tearDown(state)
        }
      }

      /** The control, and the regression the fix is measured against: no settle, no reveal. */
      test("a preview with no settle keeps its first frame") {
        installPreviewIndex("Unsettled", settleJson = null)
        val (image, png) = render("Unsettled")
        assertFalse(
          revealed(image),
          "without a settle the daemon must capture the pre-reveal frame",
        )
        assertFalse(DesktopRenderWarningsSidecar.pathFor(png).exists())
        // …and that frame is the fixture's black container, not an empty or transparent one — proof
        // the render itself is sound and only the reveal is missing.
        assertEquals(0x000000, image.getRGB(image.width / 2, image.height / 2) and 0xFFFFFF)
      }
    }
}

/** Whether the fixture's green reveal square is painted at the centre of [image]. */
private fun revealed(image: BufferedImage): Boolean =
  (image.getRGB(image.width / 2, image.height / 2) and 0xFFFFFF) == 0x00C853
