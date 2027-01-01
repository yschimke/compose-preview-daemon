package ee.schimke.composeai.renderer

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LauncherShapeSheetTest {

  /** A centred square, [side] units wide on the 108-unit canvas. */
  private class Mark(private val side: Float) : Drawable() {
    private val paint = Paint().apply { color = Color.BLACK }

    override fun getIntrinsicWidth() = 108

    override fun getIntrinsicHeight() = 108

    override fun draw(canvas: Canvas) {
      val unit = bounds.width() / 108f
      val half = side / 2 * unit
      val centre = bounds.exactCenterX()
      canvas.drawRect(centre - half, centre - half, centre + half, centre + half, paint)
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
  }

  private fun cut(side: Float, shape: LauncherIconShape): Float =
    LauncherShapeSheet.artworkOf(Mark(side), VIEWPORT)
      .cutBy(LauncherShapeSheet.maskOf(shape, VIEWPORT))

  private fun redPixels(foreground: Drawable, monochrome: Drawable?): Int {
    val icon = AdaptiveIconDrawable(ColorDrawable(Color.WHITE), foreground, monochrome)
    val sheet =
      LauncherShapeSheet.render(icon) { style ->
        ResourcePreviewRenderTest().renderAdaptiveIcon(icon, RenderAdaptiveShape.SQUARE, style)
      }
    val pixels = IntArray(sheet.width * sheet.height)
    sheet.getPixels(pixels, 0, sheet.width, 0, 0, sheet.width, sheet.height)
    return pixels.count { it == 0xFFD50000.toInt() }
  }

  @Test
  fun `a mark inside the safe zone is cut by no shape`() {
    for (shape in LauncherIconShape.entries) assertEquals(shape.name, 0f, cut(40f, shape), 0f)
  }

  @Test
  fun `a square filling the viewport loses its corners to the circle`() {
    assertEquals(0f, cut(72f, LauncherIconShape.PURE_SQUARE), 0.001f)
    assertEquals(1 - Math.PI.toFloat() / 4, cut(72f, LauncherIconShape.CIRCLE), 0.005f)
  }

  @Test
  fun `artwork outside the viewport counts as cut`() {
    val outside = 1 - (72f * 72f) / (90f * 90f)
    assertEquals(outside, cut(90f, LauncherIconShape.PURE_SQUARE), 0.005f)
  }

  @Test
  fun `only artwork that stops short of the canvas edge is measured`() {
    assertTrue(LauncherShapeSheet.artworkOf(Mark(108f), VIEWPORT).reachesEdge)
    assertFalse(LauncherShapeSheet.artworkOf(Mark(100f), VIEWPORT).reachesEdge)
  }

  @Test
  fun `the sheet marks cut artwork in red`() {
    assertEquals(0, redPixels(Mark(40f), Mark(40f)))
    assertTrue(redPixels(Mark(68f), Mark(40f)) > 0)
    assertTrue("a cut in the monochrome layer alone", redPixels(Mark(40f), Mark(68f)) > 0)
  }

  @Test
  fun `a full bleed foreground is not marked`() {
    assertEquals(0, redPixels(Mark(108f), null))
  }

  private companion object {
    const val VIEWPORT = 144
  }
}
