package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression coverage for previews whose whole content composes into their own window — `Dialog`,
 * `AlertDialog`, `ModalBottomSheet` (issue #3048).
 *
 * These leave the activity's Compose root present but empty. Selecting it — which
 * [selectRenderedSurfaceSemanticsRoot] used to do unconditionally — exports no semantics tree at
 * all, so the preview is reported under `no semantics for: …` and the completeness gate refuses to
 * publish the whole system.
 */
val DialogWindowRenderTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      fun assertDialogWindowIsTheSubject(previewId: String, params: PreviewParamsEntry) {
        assertDialogWindowIsTheSubject(previewId, params, expectedFramePx = 64)
      }

      fun assertDialogWindowIsTheSubject(
        previewId: String,
        params: PreviewParamsEntry,
        expectedFramePx: Int,
      ) {
        val outputDir = tempFolder.resolve("renders-$previewId").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        System.setProperty("roborazzi.test.record", "true")
        val host =
          PreviewManifestRouter(
            manifest =
              PreviewManifest(
                previews =
                  listOf(
                    PreviewManifestEntry(
                      id = previewId,
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = "DialogWindowSurface",
                      params = params,
                    ),
                  ),
              ),
          )

        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(target = RenderTarget.Preview(previewId = "$previewId")),
              timeoutMs = 120_000,
            )
          assertNotNull(result.artifact.pathOrNull(), "PNG path must be populated")
          val png = File(result.artifact.pathOrNull()!!)
          assertTrue(png.isFile, "rendered PNG must exist")

          // The activity window paints an opaque backdrop, so "not fully transparent" is not
          // enough —
          // a blank capture passes that. Assert the dialog's own fill actually reaches the PNG.
          assertTrue(
            png.containsColor(DIALOG_FILL_ARGB),
            "the dialog's fill must reach the PNG; it captured the (empty) activity window instead",
          )

          // …and that the sticker is framed to the dialog subject, not to the activity window it
          // floats
          // in. Fixed-size @Preview annotations still preserve their Studio frame after the
          // dialog
          // crop;
          // wrap-content previews crop to the fixture's 64 dp dialog at density 1.
          val size = ImageIO.read(png)
          assertEquals(
            expectedFramePx,
            size.width,
            "captured width must match the dialog preview frame",
          )
          assertEquals(
            expectedFramePx,
            size.height,
            "captured height must match the dialog preview frame",
          )

          val previewDataDir = outputDir.parentFile!!.resolve("data/$previewId")
          val semantics = previewDataDir.resolve("compose-semantics.json")
          assertTrue(
            semantics.isFile,
            "compose-semantics.json must be written; wrote ${previewDataDir.list()?.toList()}",
          )
          assertTrue(
            "dialog-surface" in semantics.readText(),
            "the selected tree must be the dialog surface: ${semantics.readText()}",
          )
        } finally {
          host.shutdown()
        }
      }
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("renders and exports the dialog window for a fixed size preview") {
        assertDialogWindowIsTheSubject(
          previewId = "dialog-window-fixed",
          params = PreviewParamsEntry(widthDp = 96, heightDp = 96, density = 1.0f),
          expectedFramePx = 96,
        )
      }

      /**
       * The shape real component previews are declared in — no `widthDp` / `heightDp`, so both axes
       * wrap. With the activity root selected the wrap crop measures the *empty* activity content,
       * which is how these previews reached the published bundle as blank stickers.
       */
      test("renders and exports the dialog window for a wrap content preview") {
        assertDialogWindowIsTheSubject(
          previewId = "dialog-window-wrap",
          params = PreviewParamsEntry(density = 1.0f),
        )
      }

      /**
       * A `Popup` over an activity surface that renders content but declares no semantics must not
       * become the subject. Only a *dialog* window displaces the activity preference — "no semantic
       * descendants" is not the same as "nothing rendered", and a popup adds an owner but never a
       * dialog window.
       */
      test("keeps the activity surface when a popup sits over semantics free content") {
        val previewId = "popup-over-visual-only"
        val outputDir = tempFolder.resolve("renders-$previewId").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        System.setProperty("roborazzi.test.record", "true")
        val host =
          PreviewManifestRouter(
            manifest =
              PreviewManifest(
                previews =
                  listOf(
                    PreviewManifestEntry(
                      id = previewId,
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = "VisualOnlySurfaceWithPopup",
                      params = PreviewParamsEntry(widthDp = 96, heightDp = 96, density = 1.0f),
                    ),
                  ),
              ),
          )

        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(target = RenderTarget.Preview(previewId = "$previewId")),
              timeoutMs = 120_000,
            )
          assertNotNull(result.artifact.pathOrNull(), "PNG path must be populated")

          val semantics =
            outputDir.parentFile!!.resolve("data/$previewId").resolve("compose-semantics.json")
          assertTrue(semantics.isFile, "compose-semantics.json must be written")
          assertTrue(
            "popup-surface" !in semantics.readText(),
            "the popup must not displace the activity surface: ${semantics.readText()}",
          )
        } finally {
          host.shutdown()
        }
      }
    }
}

/** The blue [RedFixturePreviews]' `DialogWindowSurface` fills its box with. */
private const val DIALOG_FILL_ARGB = 0xFF42A5F5.toInt()

/** Whether any pixel in [this] PNG is exactly [argb]. */
internal fun File.containsColor(argb: Int): Boolean {
  val image = ImageIO.read(this) ?: return false
  for (y in 0 until image.height) {
    for (x in 0 until image.width) {
      if (image.getRGB(x, y) == argb) return true
    }
  }
  return false
}
