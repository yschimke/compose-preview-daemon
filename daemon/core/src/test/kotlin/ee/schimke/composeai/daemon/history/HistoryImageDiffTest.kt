package ee.schimke.composeai.daemon.history

import de.infix.testBalloon.framework.core.testSuite
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val HistoryImageDiffTest by testSuite {
  test("identical images have zero pixel diff and perfect ssim") {
    val png = png(2, 2) { _, _ -> Color.BLUE.rgb }

    val diff = HistoryImageDiff.diff(png, png)

    assertEquals(0L, diff.diffPx)
    assertEquals(1.0, diff.ssim, 0.0)
    assertNotNull(diff.markedPng)
  }

  test("alpha only changes count as different pixels") {
    val from = png(1, 1) { _, _ -> 0x00FF0000 }
    val to = png(1, 1) { _, _ -> 0xFFFF0000.toInt() }

    val diff = HistoryImageDiff.diff(from, to)

    assertEquals(1L, diff.diffPx)
    assertTrue(diff.ssim < 1.0, "SSIM should move when alpha changes")
  }

  test("mismatched dimensions return everything changed without overlay") {
    val diff = HistoryImageDiff.diff(png(2, 2), png(3, 1))

    assertEquals(4L, diff.diffPx)
    assertEquals(0.0, diff.ssim, 0.0)
    assertNull(diff.markedPng)
  }

  test("result uses structural byte array equality") {
    val a = HistoryImageDiff.Result(1, 0.5, byteArrayOf(1, 2, 3))
    val b = HistoryImageDiff.Result(1, 0.5, byteArrayOf(1, 2, 3))

    assertEquals(a, b)
    assertEquals(a.hashCode(), b.hashCode())
    assertContentEquals(a.markedPng, b.markedPng)
  }

  test("undecodable bytes throw typed exception") {
    assertFailsWith<HistoryImageDiff.UndecodableImageException> {
      HistoryImageDiff.diff("nope".toByteArray(), png(1, 1))
    }
  }
}

private fun png(
  width: Int,
  height: Int,
  argb: (Int, Int) -> Int = { _, _ -> Color.RED.rgb },
): ByteArray {
  val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
  for (y in 0 until height) {
    for (x in 0 until width) {
      img.setRGB(x, y, argb(x, y))
    }
  }
  return ByteArrayOutputStream().use { out ->
    ImageIO.write(img, "png", out)
    out.toByteArray()
  }
}
