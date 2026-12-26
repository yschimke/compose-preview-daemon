package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertTrue

/**
 * A `scroll-long` render must compose inside a locale scope (#4384 / #4385 review).
 *
 * `RenderEngine.render` dispatches the scroll / long-SVG / Lottie modes **before** `setUp` and
 * returns from there, so they used to compose outside the locale gate entirely — no
 * JVM-default-`Locale` override for a `localeTag` request, no serialisation against a held
 * session's frames, and no bound on the pseudolocalised string items such a render leaves in CMP's
 * process-wide `stringItemsCache`. A stitched PNG or GIF rendered afterwards could be served that
 * transformed text at no locale at all.
 *
 * `RenderEngine.pseudolocaleCacheClears` is the observable: a scope entered with a pseudolocale tag
 * clears on its way out, so driving a real `scroll-long` render at `en-XA` and watching the counter
 * move proves the lane went through `withPreviewLocale`. Dispatched outside the gate, as before,
 * the counter does not move.
 *
 * Uses [DarkAwareLongScrollPreview] — the cheapest scrolling fixture in the suite — since what is
 * being asserted is which code ran, not what it drew.
 */
val RenderEngineScrollPseudolocaleCacheTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      var previousIndexProp: String? = null

      fun restoreState() {
        if (previousIndexProp == null) System.clearProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP)
        else System.setProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP, previousIndexProp!!)
      }

      /**
       * Drives one `scroll-long` render through the daemon host and asserts it produced its PNG.
       */
      fun renderScrollLong(previewId: String, localeTag: String? = null) {
        val functionName = "DarkAwareLongScrollPreview"
        installPreviewIndex(previewId, functionName)
        val outputDir = tempFolder.resolve("renders-$previewId").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-$previewId").apply { mkdirs() }
        val host = DesktopHost(engine = RenderEngine(outputDir = outputDir, dataDir = dataDir))
        host.start()
        try {
          host.submit(
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = functionName,
                    widthPx = 200,
                    heightPx = 200,
                    density = 1.0f,
                    showBackground = true,
                    localeTag = localeTag,
                    previewId = previewId,
                    outputBaseName = previewId,
                    renderMode = "scroll-long",
                  ),
                ),
            ),
            timeoutMs = 240_000,
          )
        } finally {
          host.shutdown()
        }
        val stitched = File(File(dataDir, "render-scroll-long"), "$previewId.png")
        assertTrue(
          stitched.exists(),
          "the scroll render must actually have run: ${stitched.absolutePath}",
        )
      }

      /** A `previews.json` advertising the `render/scroll/long` product the daemon resolves. */
      fun installPreviewIndex(previewId: String, functionName: String) {
        val json =
          """
      {
        "previews": [
          {
            "id": "$previewId",
            "className": "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            "functionName": "$functionName",
            "sourceFile": "RedFixturePreviews.kt",
            "captures": [{"renderOutput": "renders/$previewId.png"}],
            "dataProducts": [
              {
                "kind": "render/scroll/long",
                "scroll": {"mode":"LONG","axis":"VERTICAL","reduceMotion":true,"maxScrollPx":400}
              }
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
    }
  }
    .closeWith {
      restoreState()
      tempFolder.deleteRecursively()
    }
    .asContextForEach {
      test("scroll mode renders compose inside a locale scope") {
        val before = RenderEngine.pseudolocaleCacheClears

        renderScrollLong("scroll-cache-guard", localeTag = "en-XA")

        assertTrue(
          RenderEngine.pseudolocaleCacheClears > before,
          "a pseudolocale scroll-long render must go through withPreviewLocale, so it holds the gate " +
            "and drops its transformed string items on the way out — dispatched outside the gate the " +
            "counter never moves (#4384 / #4385 review)",
        )
      }
    }
}
