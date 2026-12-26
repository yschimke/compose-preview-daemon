package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.motion.ApngDecoder
import ee.schimke.composeai.preview.lottie.lottieIntrinsicDurationMillis
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Covers the animated Lottie capture: [renderLottieApng] sweeps a discovered asset's intrinsic
 * timeline into a looping APNG. The fixture `lottie/spin.json` is a rounded rectangle rotating
 * 0°→360° over 60 frames at 30fps, so its intrinsic duration is 2000ms.
 */
val DesktopLottieRendererTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("intrinsic duration is durationFrames over frameRate") {
        // 60 frames at 30fps → 2000ms.
        assertEquals(2000, lottieIntrinsicDurationMillis("lottie/spin.json"))
      }

      test("intrinsic duration falls back when the asset is unreadable") {
        assertEquals(
          1234,
          lottieIntrinsicDurationMillis("lottie/does-not-exist.json", default = 1234),
        )
      }

      test("renders a transparent anti-aliased apng for a discovered asset") {
        // The discovered-asset path renders with no background (showBackground=false).
        // renderLottieApng
        // keeps the transparent surface and encodes to APNG, whose 8-bit alpha carries the
        // anti-aliased
        // edge — unlike GIF's 1-bit alpha, which crushed it into a churn-prone hard boundary.
        val outputFile = File(tempFolder.resolve("renders").apply { mkdirs() }, "spin_animated.png")
        val written =
          renderLottieApng(
            assetPath = "lottie/spin.json",
            widthPx = 96,
            heightPx = 96,
            density = 1.0f,
            showBackground = false,
            backgroundColor = 0L,
            outputFile = outputFile,
            frameIntervalMs = 100,
          )

        assertTrue(written != null, "encoder should report a written file")
        assertTrue(
          outputFile.exists() && outputFile.length() > 0,
          "rendered APNG must exist and be non-empty",
        )
        // 2000ms intrinsic / 100ms interval → 20 frames, recorded in the APNG acTL chunk.
        assertEquals(20, apngNumFrames(outputFile))

        // The default (frame 0 = base IDAT) decodes with alpha, and the corners are fully
        // transparent —
        // proof the transparent background survived (GIF would have thresholded it to
        // opaque/black).
        val firstFrame = ImageIO.read(ByteArrayInputStream(outputFile.readBytes()))
        assertTrue(firstFrame.colorModel.hasAlpha(), "APNG must carry an alpha channel")
        assertEquals(
          0,
          firstFrame.getRGB(0, 0) ushr 24,
          "top-left corner must be fully transparent",
        )
        // The spinner edge keeps anti-aliased blends — many more than the two colours the
        // transparent
        // GIF path collapsed to.
        val colors = HashSet<Int>()
        for (y in 0 until firstFrame.height) for (x in 0 until firstFrame.width) {
          colors.add(firstFrame.getRGB(x, y))
        }
        assertTrue(
          colors.size > 2,
          "expected anti-aliased edge blends (>2 colours), got ${colors.size}",
        )
      }

      test("caps the captured window at the max duration") {
        val outputFile =
          File(tempFolder.resolve("renders").apply { mkdirs() }, "spin-capped_animated.png")
        renderLottieApng(
          assetPath = "lottie/spin.json",
          widthPx = 32,
          heightPx = 32,
          density = 1.0f,
          showBackground = true,
          backgroundColor = 0L,
          outputFile = outputFile,
          durationMillisOverride = 60_000,
          frameIntervalMs = 100,
          maxDurationMillis = 1000,
        )
        // 1000ms cap / 100ms interval → 10 frames, not the 600 a 60s window would imply.
        assertEquals(10, apngNumFrames(outputFile))
      }

      test("sweeps a distinct frame per step and renders byte-identically twice") {
        // Regression guard for the flapping baseline: Compottie's progress handoff lands *after*
        // the
        // pass that applied the snapshot, and how many passes it needs races another thread — so
        // any
        // fixed number of render passes per step now and then captured the previous step's pixels.
        // The
        // duplicated frames fell on a different index each run (frame 35 in the CI render that
        // prompted
        // issue #2868), so the committed APNG's bytes flipped between two states push after push
        // and
        // the preview diff bot reported `lottie/spin.json` as changed on PRs that never touched it.
        // `renderSettledFrame` converges on the pixels instead. The spinner rotates continuously,
        // so no
        // two adjacent steps may share pixels, and two renders of the same asset must agree byte
        // for
        // byte.
        val renders = tempFolder.resolve("renders").apply { mkdirs() }
        val first = File(renders, "spin-a_animated.png")
        val second = File(renders, "spin-b_animated.png")
        for (out in listOf(first, second)) {
          renderLottieApng(
            assetPath = "lottie/spin.json",
            widthPx = 96,
            heightPx = 96,
            density = 1.0f,
            showBackground = false,
            backgroundColor = 0L,
            outputFile = out,
            frameIntervalMs = 40,
          )
        }

        val frames = apngFramePixels(first)
        assertEquals(50, frames.size)
        for (i in 1 until frames.size) {
          assertTrue(
            !frames[i].contentEquals(frames[i - 1]),
            "frame $i is a stale duplicate of frame ${i - 1} — the progress step did not reach the " +
              "painter before the capture",
          )
        }

        assertTrue(
          first.readBytes().contentEquals(second.readBytes()),
          "two renders of the same asset must produce identical bytes",
        )
      }
    }
}

/**
 * Each composited frame's pixels, in order. Frames after the first are stored as only the rectangle
 * that changed, so a stale duplicate is found by comparing what [ApngDecoder] composes, not the
 * stored payloads.
 */
private fun apngFramePixels(file: File): List<IntArray> =
  ApngDecoder.decode(file).frames.map {
    it.image.getRGB(0, 0, it.image.width, it.image.height, null, 0, it.image.width)
  }

/** Read an APNG's `acTL` chunk and return its `numFrames` field. */
private fun apngNumFrames(file: File): Int {
  val bytes = file.readBytes()
  val marker = "acTL".toByteArray(Charsets.US_ASCII)
  for (i in 8 until bytes.size - 8) {
    if (
      bytes[i] == marker[0] &&
        bytes[i + 1] == marker[1] &&
        bytes[i + 2] == marker[2] &&
        bytes[i + 3] == marker[3]
    ) {
      return ByteBuffer.wrap(bytes, i + 4, 4).int
    }
  }
  error("APNG has no acTL chunk: ${file.absolutePath}")
}
