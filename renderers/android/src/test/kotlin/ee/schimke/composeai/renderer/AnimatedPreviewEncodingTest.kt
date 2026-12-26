package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.motion.ApngDecoder
import ee.schimke.composeai.motion.ApngFrameDelay
import ee.schimke.composeai.scroll.ScrollGifEncoder
import java.awt.image.BufferedImage
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json

/**
 * The container step of an Android `@AnimatedPreview` capture, without Robolectric: what
 * `previews.json` asks for, and what [encodeAnimatedFrames] writes for each format.
 * `AndroidAnimatedFrameTimingTest` drives the whole capture path for both containers.
 */
val AnimatedPreviewEncodingTest by testSuite {
  testFixture {
    object {
      val tmp: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tmp.deleteRecursively() }
    .asContextForEach {
      test("a manifest without a format keeps the GIF it always rendered") {
        val legacy =
          json.decodeFromString<AnimationCapture>("""{"durationMs":600,"frameIntervalMs":33}""")
        assertEquals(MotionFormat.GIF, legacy.format)

        val apng =
          json.decodeFromString<AnimationCapture>(
            """{"durationMs":600,"frameIntervalMs":33,"format":"APNG","caption":"x"}""",
          )
        assertEquals(MotionFormat.APNG, apng.format)
      }

      test("the GIF path is byte-for-byte the historical encode") {
        val frames = frames(count = 6)
        val viaHelper = File(tmp, "helper.gif")
        val historical = File(tmp, "historical.gif")

        encodeAnimatedFrames(frames, viaHelper, MotionFormat.GIF, frameIntervalMs = 33)
        // Exactly what `handleAnimatedCapture` called before the format existed.
        ScrollGifEncoder.encode(
          frames = frames,
          outputFile = historical,
          frameDelaysMs = intArrayOf(500, 33, 33, 33, 33, 1000),
        )

        assertContentEquals(historical.readBytes(), viaHelper.readBytes())
      }

      test("the APNG path keeps every frame, its pixels and its exact delay") {
        val frames = frames(count = 6).toMutableList()
        frames[3] = frames[2] // a held frame must still be a frame
        val out = File(tmp, "anim.apng")

        encodeAnimatedFrames(frames, out, MotionFormat.APNG, frameIntervalMs = 16)

        val decoded = ApngDecoder.decode(out)
        assertEquals(frames.size, decoded.frames.size)
        assertEquals(
          listOf(ApngFrameDelay(1, 2)) + List(4) { ApngFrameDelay(1, 60) } + ApngFrameDelay(1, 1),
          decoded.frames.map { it.delay },
        )
        for (i in frames.indices) {
          assertContentEquals(pixels(frames[i]), pixels(decoded.frames[i].image), "frame $i")
        }
      }

      test("a single-frame capture is one held image in either container") {
        assertContentEquals(intArrayOf(500), animatedFrameDelaysMs(1, 33))
        val out = File(tmp, "one.apng")
        encodeAnimatedFrames(frames(count = 1), out, MotionFormat.APNG, frameIntervalMs = 33)
        assertEquals(listOf(ApngFrameDelay(1, 2)), ApngDecoder.decode(out).frames.map { it.delay })
      }
    }
}

private val json = Json { ignoreUnknownKeys = true }

private fun frames(count: Int): List<BufferedImage> {
  val random = Random(42)
  return List(count) { i ->
    BufferedImage(24, 16, BufferedImage.TYPE_INT_ARGB).apply {
      for (y in 0 until height) {
        for (x in 0 until width) {
          setRGB(x, y, if (x == i * 3) random.nextInt() else 0xFF336699.toInt())
        }
      }
    }
  }
}

private fun pixels(image: BufferedImage): IntArray =
  image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
