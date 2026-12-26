package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The crop runs on every frame of a wrap-content live preview, so what it does when there is
 * *nothing to crop* matters as much as what it does when there is (#4283): a `fillMax*` composable
 * measures the full window on both axes, and the old shape still decoded and inspected the whole
 * image to discover that. Now it asks the PNG header first.
 *
 * Byte-identity is the assertion for the no-op cases rather than a size comparison — a re-encode
 * that happened to round-trip the same pixels would pass the latter and still have cost the decode.
 */
val WrappedFrameCropTest by testSuite {
  test("crops a wrapped axis to the measured size") {
    val file = pngFile(400, 300)
    WrappedFrameCrop.cropTopLeft(file, wrapWidth = true, wrapHeight = true, 165, 136)
    assertEquals(165 to 136, sizeOf(file))
  }

  test("crops only the wrapped axis") {
    val file = pngFile(400, 300)
    WrappedFrameCrop.cropTopLeft(file, wrapWidth = false, wrapHeight = true, 165, 136)
    assertEquals(400 to 136, sizeOf(file))
  }

  test("leaves a full window frame byte identical") {
    // The `fillMax*` case: measured == captured on both axes, so there is nothing to do and the
    // file must not be rewritten.
    val file = pngFile(400, 300)
    val before = file.readBytes()
    WrappedFrameCrop.cropTopLeft(file, wrapWidth = true, wrapHeight = true, 400, 300)
    assertContentEquals(before, file.readBytes())
  }

  test("leaves a frame with no measured size byte identical") {
    // Nothing recorded the measurement (`<= 0`): the captured frame is all we have.
    val file = pngFile(400, 300)
    val before = file.readBytes()
    WrappedFrameCrop.cropTopLeft(file, wrapWidth = true, wrapHeight = true, 0, 0)
    assertContentEquals(before, file.readBytes())
  }

  test("leaves an unwrapped frame and a missing file alone") {
    val file = pngFile(400, 300)
    val before = file.readBytes()
    WrappedFrameCrop.cropTopLeft(file, wrapWidth = false, wrapHeight = false, 10, 10)
    assertContentEquals(before, file.readBytes())

    val missing = File(file.parentFile, "gone.png")
    WrappedFrameCrop.cropTopLeft(missing, wrapWidth = true, wrapHeight = true, 10, 10)
    assertEquals(false, missing.exists())
  }

  test("an unreadable file falls back to the decode path and survives it") {
    // Not a PNG at all: the header probe can't answer, the decode returns null, and the crop is a
    // no-op instead of an exception on the live frame loop.
    val file = File.createTempFile("frame", ".png").also { it.deleteOnExit() }
    file.writeText("not an image")
    WrappedFrameCrop.cropTopLeft(file, wrapWidth = true, wrapHeight = true, 10, 10)
    assertEquals("not an image", file.readText())
  }
}

private fun sizeOf(file: File): Pair<Int, Int> =
  javax.imageio.ImageIO.read(file).let { it.width to it.height }

private fun pngFile(width: Int, height: Int): File {
  val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
  for (x in 0 until width) for (y in 0 until height) image.setRGB(x, y, 0xFF00FF00.toInt())
  return File.createTempFile("frame", ".png").also {
    it.deleteOnExit()
    javax.imageio.ImageIO.write(image, "PNG", it)
  }
}
