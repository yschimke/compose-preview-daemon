package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.LottieOverride
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies the interactive Lottie timeline scrub: `overrides.lottie.progress` lands the captured
 * frame at the requested timeline position for a `kind=LOTTIE` preview, winning over the default
 * (frame 0), and that the scrub **persists** across a later render that carries no override (a save
 * / warmup re-render) via [LottieProgressController]. The fixture `lottie/spin.json` rotates
 * 0°→360° over its timeline, so two distinct progress positions produce visibly different frames.
 *
 * Kept to a small number of renders (small canvas) so the shared-JVM Skiko render budget stays low;
 * the null-is-a-no-op decode contract is covered without rendering in [LottieOverrideDecodeTest].
 */
val RenderEngineLottieScrubTest by testSuite {
  testFixture {
    object {
        val tempFolder: File = createTempDirectory().toFile()

        fun resetController() {
          // Process-static sticky-scrub state — clear it so each test starts from a clean slate.
          LottieProgressController.resetForTest()
        }

        /**
         * Render `lottie/spin.json` for [previewId] at [progress] (null = no override), return the
         * PNG.
         */
        fun render(previewId: String, progress: Float?, name: String): File {
          val engine = RenderEngine(outputDir = tempFolder.resolve(name).apply { mkdirs() })
          val spec =
            RenderSpec(
              previewId = previewId,
              className = "",
              functionName = "spin.json",
              kind = "LOTTIE",
              assetPath = "lottie/spin.json",
              widthPx = 48,
              heightPx = 48,
              density = 1.0f,
              showBackground = true,
              outputBaseName = "spin",
              overrides =
                progress?.let { PreviewOverrides(lottie = LottieOverride(progress = it)) },
            )
          val result =
            engine.render(spec, requestId = 1L, classLoader = object {}.javaClass.classLoader)
          return File(result.artifact.pathOrNull()!!)
        }
      }
      .apply { resetController() }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("scrub progress changes rendered frame") {
        val early = render("lottie__spin", 0.0f, "early")
        val mid = render("lottie__spin", 0.25f, "mid")

        assertTrue(early.exists() && early.length() > 0, "early frame should exist")
        assertTrue(mid.exists() && mid.length() > 0, "mid frame should exist")
        assertFalse(
          pixelsEqual(early, mid),
          "scrubbing progress 0.0 → 0.25 must change the rotated frame",
        )
      }

      test("live scrub recomposes held scene in place") {
        // The held-session live-scrub path: set up the scene once, then mutate the snapshot
        // progress
        // state (exactly what DesktopInteractiveSession.dispatchLottieProgress does) and render
        // again
        // WITHOUT a fresh setUp. The second frame must differ — proof `LocalLottieProgress` reads
        // the
        // snapshot state reactively so the held scene recomposes to the new timeline position.
        val engine = RenderEngine(outputDir = tempFolder.resolve("held").apply { mkdirs() })
        val spec =
          RenderSpec(
            previewId = "lottie__held",
            className = "",
            functionName = "spin.json",
            kind = "LOTTIE",
            assetPath = "lottie/spin.json",
            widthPx = 48,
            heightPx = 48,
            density = 1.0f,
            showBackground = true,
            outputBaseName = "spin",
            overrides = null,
          )
        val state =
          engine.setUp(spec, classLoader = object {}.javaClass.classLoader, inspectionMode = false)
        try {
          engine.renderOnce(state, requestId = 1L)
          val atZero = state.outputFile.readBytes()

          state.lottieProgressState.value = 0.25f
          engine.renderOnce(state, requestId = 2L)
          val atQuarter = state.outputFile.readBytes()

          assertFalse(
            atZero.contentEquals(atQuarter),
            "mutating the held scene's progress state must recompose to a different frame",
          )
        } finally {
          engine.tearDown(state)
        }
      }

      test("scrub persists across render without override") {
        // Scrub to 0.25, then re-render the SAME preview with no override — the controller
        // re-applies
        // the last scrub, so the frame stays at 0.25 rather than snapping back to frame 0.
        val scrubbed = render("lottie__persist", 0.25f, "persist-scrub")
        val reRendered = render("lottie__persist", null, "persist-rerender")

        assertTrue(
          pixelsEqual(scrubbed, reRendered),
          "a no-override re-render of a scrubbed preview must keep the scrubbed frame",
        )
      }
    }
}

private fun pixelsEqual(a: File, b: File): Boolean {
  val imgA = ByteArrayInputStream(a.readBytes()).use { ImageIO.read(it) }
  val imgB = ByteArrayInputStream(b.readBytes()).use { ImageIO.read(it) }
  if (imgA.width != imgB.width || imgA.height != imgB.height) return false
  for (y in 0 until imgA.height) for (x in 0 until imgA.width) {
    if (imgA.getRGB(x, y) != imgB.getRGB(x, y)) return false
  }
  return true
}
