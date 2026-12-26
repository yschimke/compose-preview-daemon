package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pure-JVM cover for [FramePngReader] — no Robolectric, so it runs as a plain JUnit test. Pins the
 * diagnosis the animated-capture paths emit when a per-frame PNG is empty / not-a-PNG / truncated,
 * the failure mode behind the `composePreviewRenderAll` "render produced no output file" flake on
 * the heavy AGSL animated previews.
 */
val FramePngReaderTest by testSuite {
  test("decodes a well-formed frame") {
    val decoded = FramePngReader.decode(newPng(8, 6), role = "animation")
    assertEquals(8, decoded.width)
    assertEquals(6, decoded.height)
  }

  test("empty frame is reported as a write failure naming the role") {
    val file = tempFile("frame_empty_", ByteArray(0))
    val error = expectError { FramePngReader.decode(file, role = "animation") }
    assertTrue(error.message!!.contains("empty"), error.message)
    assertTrue(error.message!!.contains("animation"), error.message)
  }

  test("truncated frame is reported as a partial write, not a corrupt read") {
    // A signature-valid PNG with its trailing IEND chunk lopped off — what a
    // half-finished captureRoboImage write leaves on disk.
    val full = newPng(16, 16).readBytes()
    val truncated = full.copyOf(full.size - 12)
    val file = tempFile("frame_trunc_", truncated)
    val error = expectError { FramePngReader.decode(file, role = "scroll GIF") }
    assertTrue(error.message!!.contains("truncated"), error.message)
    assertTrue(error.message!!.contains("IEND"), error.message)
    assertTrue(error.message!!.contains("scroll GIF"), error.message)
  }

  test("non-png is reported as a missing signature") {
    val file = tempFile("frame_notpng_", "not a png".toByteArray())
    val error = expectError { FramePngReader.decode(file, role = "focus GIF") }
    assertTrue(error.message!!.contains("not a PNG"), error.message)
  }
}

private fun newPng(width: Int, height: Int): File {
  val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
  val file = File.createTempFile("frame_", ".png")
  file.deleteOnExit()
  ImageIO.write(image, "png", file)
  return file
}

private fun tempFile(prefix: String, bytes: ByteArray): File {
  val file = File.createTempFile(prefix, ".png")
  file.deleteOnExit()
  file.writeBytes(bytes)
  return file
}

private fun expectError(block: () -> Unit): IllegalStateException {
  try {
    block()
  } catch (e: IllegalStateException) {
    return e
  }
  throw AssertionError("expected IllegalStateException, but nothing was thrown")
}
