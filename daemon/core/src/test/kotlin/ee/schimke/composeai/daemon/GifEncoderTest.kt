package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Unit tests for [GifEncoder] — the pure-JVM `javax.imageio` animated-GIF encoder promoted from the
 * touch-overlay test helper. Pins the always-available property the recording surface relies on:
 * given a directory of contiguous `frame-NNNNN.png` files it produces a single readable,
 * multi-frame GIF with no native dependency.
 */
val GifEncoderTest by testSuite {
  testFixture {
    object {
      val tmp: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tmp.deleteRecursively() }
    .asContextForEach {
      test("encodes contiguous frames into a readable multi frame gif") {
        val framesDir = tmp.resolve("frames").apply { mkdirs() }
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
        val frames = colors.mapIndexed { i, c -> writeFrame(framesDir, i, c) }
        val out = File(tmp.resolve("out").apply { mkdirs() }, "demo.gif")

        GifEncoder.encodeFromPngFrames(frames = frames, fps = 30, out = out)

        assertTrue(out.isFile, "GIF file should exist")
        assertTrue(out.length() > 0, "GIF should be non-empty")

        // Re-read the GIF and count the frames the imageio reader sees back out.
        val reader = ImageIO.getImageReadersByFormatName("gif").next()
        ImageIO.createImageInputStream(out).use { iis ->
          reader.input = iis
          assertEquals(colors.size, reader.getNumImages(true), "GIF should round-trip every frame")
        }
        reader.dispose()
      }

      test("single frame is valid") {
        val framesDir = tmp.resolve("frames").apply { mkdirs() }
        val frames = listOf(writeFrame(framesDir, 0, Color.MAGENTA))
        val out = File(tmp.resolve("out").apply { mkdirs() }, "single.gif")

        GifEncoder.encodeFromPngFrames(frames = frames, fps = 24, out = out)

        assertTrue(out.isFile)
        assertTrue(out.length() > 0)
      }

      test("empty frame list is rejected") {
        val out = File(tmp.resolve("out").apply { mkdirs() }, "empty.gif")
        assertFailsWith<IllegalArgumentException> {
          GifEncoder.encodeFromPngFrames(frames = emptyList(), fps = 30, out = out)
        }
      }

      test("out of range fps is rejected") {
        val framesDir = tmp.resolve("frames").apply { mkdirs() }
        val frames = listOf(writeFrame(framesDir, 0, Color.CYAN))
        val out = File(tmp.resolve("out").apply { mkdirs() }, "badfps.gif")
        assertFailsWith<IllegalArgumentException> {
          GifEncoder.encodeFromPngFrames(frames = frames, fps = 0, out = out)
        }
      }

      for (fps in listOf(30, 24, 20, 15, 10, 12, 25, 50, 1)) {
        test("recording delays track the frame rate within one centisecond: $fps") {
          for (frameCount in 1..120) {
            val delays = GifEncoder.centisecondDelays(fps, frameCount)
            val totalMs = delays.sum() * 10.0
            val expectedMs = frameCount * 1000.0 / fps
            assertTrue(
              kotlin.math.abs(totalMs - expectedMs) <= 10.0,
              "$fps fps × $frameCount frames: GIF total $totalMs ms vs captured $expectedMs ms",
            )
            assertTrue(delays.all { it >= 2 }, "$fps fps: ${delays.toList()}")
          }
        }
      }

      test("thirty fps alternates three and four centiseconds") {
        // Truncating 1000 / 30 = 33 ms wrote 3 cs every frame: 30 frames played in 900 ms.
        val delays = GifEncoder.centisecondDelays(fps = 30, frameCount = 30)
        assertEquals(listOf(3, 4, 3), delays.take(3))
        assertEquals(100, delays.sum())
      }

      for (fps in listOf(51, 60, 120)) {
        test("above fifty fps every frame is floored at two centiseconds: $fps") {
          assertEquals(List(10) { 2 }, GifEncoder.centisecondDelays(fps, 10).toList())
        }
      }

      test("encoded file carries the distributed delays") {
        val framesDir = tmp.resolve("frames").apply { mkdirs() }
        val frames = (0 until 6).map { writeFrame(framesDir, it, Color(it * 40, 0, 0)) }
        val out = File(tmp.resolve("out").apply { mkdirs() }, "timed.gif")
        GifEncoder.encodeFromPngFrames(frames = frames, fps = 30, out = out)

        val bytes = out.readBytes()
        val delays =
          bytes.indices
            .filter { i ->
              i + 5 < bytes.size &&
                bytes[i] == 0x21.toByte() &&
                bytes[i + 1] == 0xF9.toByte() &&
                bytes[i + 2] == 0x04.toByte()
            }
            .map { i -> (bytes[i + 4].toInt() and 0xFF) or ((bytes[i + 5].toInt() and 0xFF) shl 8) }
        assertEquals(listOf(3, 4, 3, 3, 4, 3), delays)
      }

      test("translucent frames clear between frames and opaque frames do not") {
        val framesDir = tmp.resolve("frames").apply { mkdirs() }
        val translucent =
          (0 until 3).map { i ->
            val img = BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)
            img.setRGB(i, 0, Color.RED.rgb)
            File(framesDir, "frame-${"%05d".format(i)}.png").also { ImageIO.write(img, "png", it) }
          }
        val translucentOut = File(tmp.resolve("translucent").apply { mkdirs() }, "t.gif")
        GifEncoder.encodeFromPngFrames(frames = translucent, fps = 10, out = translucentOut)
        assertEquals(List(3) { RESTORE_TO_BACKGROUND }, disposalMethods(translucentOut))

        val opaqueDir = tmp.resolve("opaque-frames").apply { mkdirs() }
        val opaque = (0 until 3).map { writeFrame(opaqueDir, it, Color.BLUE) }
        val opaqueOut = File(tmp.resolve("opaque").apply { mkdirs() }, "o.gif")
        GifEncoder.encodeFromPngFrames(frames = opaque, fps = 10, out = opaqueOut)
        assertEquals(List(3) { NO_DISPOSAL }, disposalMethods(opaqueOut))
      }
    }
}

private const val NO_DISPOSAL = 0

private const val RESTORE_TO_BACKGROUND = 2

private fun writeFrame(dir: File, index: Int, color: Color, w: Int = 8, h: Int = 8): File {
  val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
  val g = img.createGraphics()
  g.color = color
  g.fillRect(0, 0, w, h)
  g.dispose()
  val file = File(dir, "frame-${"%05d".format(index)}.png")
  ImageIO.write(img, "png", file)
  return file
}

/** The disposal field of every Graphic Control Extension in [gif], as encoded. */
private fun disposalMethods(gif: File): List<Int> {
  val bytes = gif.readBytes()
  return bytes.indices
    .filter { i ->
      i + 3 < bytes.size &&
        bytes[i] == 0x21.toByte() &&
        bytes[i + 1] == 0xF9.toByte() &&
        bytes[i + 2] == 0x04.toByte()
    }
    .map { i -> (bytes[i + 3].toInt() shr 2) and 0x07 }
}
