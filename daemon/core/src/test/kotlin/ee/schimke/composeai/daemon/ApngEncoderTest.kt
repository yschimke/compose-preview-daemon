package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.motion.ApngDecoder
import ee.schimke.composeai.motion.ApngFrameDelay
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.ByteBuffer
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val ApngEncoderTest by testSuite {
  testFixture {
    object {
      val tmp: File = createTempDirectory().toFile()

      fun writeFrame(name: String, color: Color, width: Int = 8, height: Int = 8): File {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = color
        g.fillRect(0, 0, width, height)
        g.dispose()
        return File(tmp, name).also { ImageIO.write(img, "png", it) }
      }
    }
  }
    .closeWith { tmp.deleteRecursively() }
    .asContextForEach {
      test("encodes png frames as apng with expected control chunks") {
        val frames =
          listOf(
            writeFrame("frame-0.png", Color.RED),
            writeFrame("frame-1.png", Color.GREEN),
            writeFrame("frame-2.png", Color.BLUE),
          )
        val out = File(tmp.resolve("out").apply { mkdirs() }, "demo.apng")

        ApngEncoder.encodeFromPngFrames(
          frames = frames,
          delayNumerator = 1,
          delayDenominator = 30,
          loopCount = 0,
          out = out,
        )

        val chunks = chunks(out)
        assertEquals("IHDR", chunks.first().type)
        assertEquals(1, chunks.count { it.type == "acTL" })
        assertEquals(frames.size, chunks.count { it.type == "fcTL" })
        assertEquals(1, chunks.count { it.type == "IDAT" })
        assertEquals(frames.size - 1, chunks.count { it.type == "fdAT" })
        assertEquals("IEND", chunks.last().type)

        val acTl = ByteBuffer.wrap(chunks.single { it.type == "acTL" }.data)
        assertEquals(frames.size, acTl.int)
        assertEquals(0, acTl.int)
        assertTrue(out.length() > 0, "APNG should be non-empty")
      }

      test("recording frames round trip pixel exact and keep their count") {
        val frames =
          listOf(
            writeFrame("a.png", Color(255, 0, 0, 128)),
            writeFrame("b.png", Color(255, 0, 0, 128)), // a held frame — still its own frame
            writeFrame("c.png", Color(0, 0, 255, 255)),
          )
        val out = File(tmp.resolve("rt").apply { mkdirs() }, "rt.apng")

        ApngEncoder.encodeFromPngFrames(frames, 1, 30, 0, out)

        val decoded = ApngDecoder.decode(out)
        assertEquals(frames.size, decoded.frames.size)
        for ((i, frame) in frames.withIndex()) {
          val expected = ImageIO.read(frame)
          val actual = decoded.frames[i].image
          assertEquals(ApngFrameDelay(1, 30), decoded.frames[i].delay)
          for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
              assertEquals(expected.getRGB(x, y), actual.getRGB(x, y), "frame $i ($x,$y)")
            }
          }
        }
      }

      test("rejects empty frame list") {
        assertFailsWith<IllegalArgumentException> {
          ApngEncoder.encodeFromPngFrames(
            frames = emptyList(),
            delayNumerator = 1,
            delayDenominator = 30,
            loopCount = 0,
            out = File(tmp, "empty.apng"),
          )
        }
      }

      test("rejects mismatched frame dimensions") {
        val frames =
          listOf(writeFrame("a.png", Color.RED, 8, 8), writeFrame("b.png", Color.BLUE, 9, 8))

        assertFailsWith<IllegalArgumentException> {
          ApngEncoder.encodeFromPngFrames(
            frames = frames,
            delayNumerator = 1,
            delayDenominator = 30,
            loopCount = 0,
            out = File(tmp, "mismatch.apng"),
          )
        }
      }

      test("rejects non png frame") {
        val bad = File(tmp, "bad.png").apply { writeText("not a png") }

        assertFailsWith<IllegalArgumentException> {
          ApngEncoder.encodeFromPngFrames(
            frames = listOf(bad),
            delayNumerator = 1,
            delayDenominator = 30,
            loopCount = 0,
            out = File(tmp, "bad.apng"),
          )
        }
      }
    }
}

private data class Chunk(val type: String, val data: ByteArray)

private fun chunks(file: File): List<Chunk> {
  val bytes = file.readBytes()
  val buf = ByteBuffer.wrap(bytes)
  val signature = ByteArray(8)
  buf.get(signature)
  val chunks = mutableListOf<Chunk>()
  while (buf.remaining() >= 12) {
    val length = buf.int
    val typeBytes = ByteArray(4).also { buf.get(it) }
    val data = ByteArray(length).also { buf.get(it) }
    buf.int
    chunks += Chunk(String(typeBytes, Charsets.US_ASCII), data)
  }
  return chunks
}
