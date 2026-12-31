package ee.schimke.composeai.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * An adaptive icon's layers are 108 units across, of which a launcher shows the middle 72. A mark
 * filling exactly those 72 must fill the preview.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptiveIconViewportTest {

  /** 108 units: [inner] over the middle 72, [outer] round it. */
  private class Layer(private val outer: Int, private val inner: Int) : Drawable() {
    private val paint = Paint()

    override fun getIntrinsicWidth() = 108

    override fun getIntrinsicHeight() = 108

    override fun draw(canvas: Canvas) {
      val b = bounds
      val unit = b.width() / 108f
      paint.color = outer
      canvas.drawRect(b, paint)
      paint.color = inner
      canvas.drawRect(
        b.left + 18 * unit,
        b.top + 18 * unit,
        b.right - 18 * unit,
        b.bottom - 18 * unit,
        paint,
      )
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) {
      paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
  }

  private fun render(style: RenderAdaptiveStyle, icon: AdaptiveIconDrawable): Bitmap =
    ResourcePreviewRenderTest().renderAdaptiveIcon(icon, RenderAdaptiveShape.SQUARE, style)

  private fun assertAllPixels(expected: Int, bitmap: Bitmap) {
    assertEquals("width", 72, bitmap.width)
    assertEquals("height", 72, bitmap.height)
    for (y in 0 until 72) for (x in 0 until 72) {
      assertEquals(
        "($x, $y)",
        Integer.toHexString(expected),
        Integer.toHexString(bitmap.getPixel(x, y)),
      )
    }
  }

  @Test
  fun `the full colour icon shows only the viewport`() {
    val icon = AdaptiveIconDrawable(Layer(Color.RED, Color.GREEN), null)
    assertAllPixels(Color.GREEN, render(RenderAdaptiveStyle.FULL_COLOR, icon))
  }

  @Test
  fun `the legacy icon shows only the viewport`() {
    val icon = AdaptiveIconDrawable(null, Layer(Color.RED, Color.GREEN))
    assertAllPixels(Color.GREEN, render(RenderAdaptiveStyle.LEGACY, icon))
  }

  @Test
  fun `a generated monochrome layer is cropped but keeps the whole canvas's contrast`() {
    // Grey on black: the black is outside the viewport, and still what makes the grey the
    // brightest.
    val icon = AdaptiveIconDrawable(Layer(Color.BLACK, Color.GRAY), null)
    assertAllPixels(0xFF49454F.toInt(), render(RenderAdaptiveStyle.THEMED_LIGHT, icon))
  }

  @Test
  fun `a declared monochrome layer shows only the viewport`() {
    val mono = Layer(Color.TRANSPARENT, Color.BLACK)
    val icon = AdaptiveIconDrawable(Layer(Color.RED, Color.RED), null, mono)
    // Layer is not tintable, so its own black stands in for the tint.
    assertAllPixels(Color.BLACK, render(RenderAdaptiveStyle.THEMED_LIGHT, icon))
  }
}
