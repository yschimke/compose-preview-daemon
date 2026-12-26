package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.awt.image.ColorModel
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame

val ArgbSnapshotTest by testSuite {
  test("canonical ARGB preserves alpha and hidden transparent colors") {
    val image = BufferedImage(4, 2, BufferedImage.TYPE_INT_ARGB)
    assertSame(ColorModel.getRGBdefault(), image.colorModel)
    image.setRGB(0, 0, 4, 2, colors + colors.reversedArray(), 0, 4)
    assertContentEquals(colors + colors.reversedArray(), snapshotArgb(image))
  }

  test("cropped raster honors offset stride and independent ownership") {
    val parent = BufferedImage(11, 9, BufferedImage.TYPE_INT_ARGB)
    parent.setRGB(3, 4, 4, 1, colors, 0, 4)
    val child = parent.getSubimage(3, 4, 4, 2)
    val snapshot = snapshotArgb(child)
    assertContentEquals(expected(child), snapshot)
    parent.setRGB(3, 4, 0xff000000.toInt())
    assertEquals(colors[0], snapshot[0])
  }

  for (type in 1..13) {
    test("other standard formats retain getRGB conversion: type $type") {
      val image = BufferedImage(4, 2, type)
      image.setRGB(0, 0, 4, 2, colors + colors.reversedArray(), 0, 4)
      assertContentEquals(expected(image), snapshotArgb(image), "image type $type")
      val reused = IntArray(8) { 0x55667788 }
      assertSame(reused, snapshotArgb(image, reused))
      assertContentEquals(expected(image), reused, "reused image type $type")
    }
  }

  test("premultiplication after construction retains conversion") {
    val image = BufferedImage(4, 1, BufferedImage.TYPE_INT_ARGB)
    image.setRGB(0, 0, 4, 1, colors, 0, 4)
    image.coerceData(true)
    assertContentEquals(expected(image), snapshotArgb(image))
  }

  test("subclass getRGB override is honored") {
    val image =
      object : BufferedImage(4, 1, TYPE_INT_ARGB) {
        override fun getRGB(
          x: Int,
          y: Int,
          w: Int,
          h: Int,
          array: IntArray?,
          offset: Int,
          stride: Int,
        ): IntArray {
          val target = array ?: IntArray(w * h)
          colors.copyInto(target, offset)
          return target
        }
      }
    assertContentEquals(colors, snapshotArgb(image))
    val reusable = IntArray(4) { 123 }
    assertContentEquals(colors, snapshotArgb(image, reusable))
    assertContentEquals(IntArray(4) { 123 }, reusable)
  }

  test("wrong sized reuse buffer stays untouched") {
    val image = BufferedImage(4, 1, BufferedImage.TYPE_INT_ARGB)
    image.setRGB(0, 0, 4, 1, colors, 0, 4)
    val wrongSize = intArrayOf(123, 456)
    assertContentEquals(colors, snapshotArgb(image, wrongSize))
    assertContentEquals(intArrayOf(123, 456), wrongSize)
  }
}

private val colors = intArrayOf(0x00123456, 0x01335577, 0x7fabcdef, 0xff987654.toInt())

private fun expected(image: BufferedImage) =
  image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
