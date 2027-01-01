package ee.schimke.composeai.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import androidx.core.graphics.PathParser
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * One picture of an adaptive icon in every [LauncherIconShape], full colour and then themed, with
 * the artwork each shape cuts off drawn in red and its share of the artwork in the label.
 *
 * "Artwork" is the foreground, or the `<monochrome>` layer for the themed half; the background is
 * there to be cropped. Nothing is measured where artwork can't be told from backdrop: a layer that
 * reaches the edge of its canvas, or a themed icon whose layer is generated from both.
 */
internal object LauncherShapeSheet {
  /** Below this share of the artwork, a cut is anti-aliasing along the edge of the shape. */
  const val MIN_CUT = 0.005f

  private const val COLUMNS = 6
  private const val SHEET_COLOR = 0xFFB8BCC0.toInt()
  private const val TEXT_COLOR = 0xFF1F1F1F.toInt()
  private const val CUT_COLOR = 0xFFD50000.toInt()
  private const val CUT_TEXT_COLOR = 0xFF9B0000.toInt()

  /** One half of the sheet. [artwork] is null when cropping isn't measured. */
  class Section(val title: String, val icon: Bitmap, val artwork: Artwork?)

  /** The alpha (0..255) of a layer over its whole [size] x [size] canvas. */
  class Artwork(val size: Int, val alpha: IntArray) {
    /** Artwork drawn right up to the canvas edge is meant to be cropped. */
    val reachesEdge: Boolean
      get() =
        (0 until size).any { i ->
          alpha[i] > 127 ||
            alpha[(size - 1) * size + i] > 127 ||
            alpha[i * size] > 127 ||
            alpha[i * size + size - 1] > 127
        }

    /** The share (0..1) of this artwork outside [mask], which is the alpha of a shape. */
    fun cutBy(mask: IntArray): Float {
      var total = 0L
      var cut = 0L
      for (i in alpha.indices) {
        total += alpha[i] * 255L
        cut += alpha[i] * (255L - mask[i])
      }
      return if (total == 0L) 0f else cut.toFloat() / total
    }
  }

  /** [layer] over its whole canvas, which is half as wide again as the [viewport] it shows. */
  fun artworkOf(layer: Drawable, viewport: Int): Artwork {
    val size = canvasSize(viewport)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    layer.setBounds(0, 0, size, size)
    layer.draw(Canvas(bitmap))
    return Artwork(size, alphaOf(bitmap)).also { bitmap.recycle() }
  }

  /** The alpha of [shape] over the same canvas as [artworkOf]. */
  fun maskOf(shape: LauncherIconShape, viewport: Int): IntArray {
    val size = canvasSize(viewport)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val inset = (size - viewport) / 2f
    val canvas = Canvas(bitmap)
    canvas.translate(inset, inset)
    drawShape(canvas, shape, viewport, Paint(Paint.ANTI_ALIAS_FLAG))
    return alphaOf(bitmap).also { bitmap.recycle() }
  }

  /** [renderSquare] draws the unmasked icon at its intrinsic size in a given style. */
  fun render(
    drawable: AdaptiveIconDrawable,
    renderSquare: (RenderAdaptiveStyle) -> Bitmap,
  ): Bitmap {
    val color = renderSquare(RenderAdaptiveStyle.FULL_COLOR)
    val themed = renderSquare(RenderAdaptiveStyle.THEMED_LIGHT)
    val viewport = color.width
    val monochrome = drawable.monochrome
    val sections =
      listOf(
        section("Full colour", color, drawable.foreground, viewport),
        if (monochrome != null) section("Themed", themed, monochrome, viewport)
        else Section("Themed, no monochrome layer: generated, cuts not measured", themed, null),
      )
    return try {
      draw(sections, viewport)
    } finally {
      sections.forEach { it.icon.recycle() }
    }
  }

  private fun section(title: String, icon: Bitmap, layer: Drawable?, viewport: Int): Section {
    val artwork = layer?.let { artworkOf(it, viewport) } ?: return Section(title, icon, null)
    return if (artwork.reachesEdge) {
      Section("$title, artwork reaches the canvas edge: cuts not measured", icon, null)
    } else {
      Section(title, icon, artwork)
    }
  }

  private fun draw(sections: List<Section>, viewport: Int): Bitmap {
    val textSize = viewport * 0.1f
    val line = (textSize * 1.6f).roundToInt()
    // Room round each icon for the artwork that falls outside it.
    val margin = viewport / 8
    val cellWidth = viewport + 2 * margin
    val cellHeight = cellWidth + line
    val rows = ceil(LauncherIconShape.entries.size / COLUMNS.toFloat()).toInt()
    val sectionHeight = line * 3 / 2 + rows * cellHeight

    val sheet =
      Bitmap.createBitmap(
        COLUMNS * cellWidth,
        sections.size * sectionHeight,
        Bitmap.Config.ARGB_8888,
      )
    val canvas = Canvas(sheet)
    canvas.drawColor(SHEET_COLOR)
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.textSize = textSize }

    sections.forEachIndexed { s, section ->
      val top = s * sectionHeight
      text.color = TEXT_COLOR
      text.textAlign = Paint.Align.LEFT
      canvas.drawText(section.title, margin.toFloat(), top + line.toFloat(), text)
      text.textAlign = Paint.Align.CENTER

      LauncherIconShape.entries.forEachIndexed { i, shape ->
        val left = (i % COLUMNS) * cellWidth
        val cellTop = top + line * 3 / 2 + (i / COLUMNS) * cellHeight
        canvas.save()
        canvas.translate((left + margin).toFloat(), (cellTop + margin).toFloat())
        drawMasked(canvas, section.icon, shape, viewport)
        canvas.restore()

        val mask = maskOf(shape, viewport)
        val cut = section.artwork?.cutBy(mask) ?: 0f
        val isCut = cut >= MIN_CUT
        if (isCut) {
          canvas.save()
          canvas.clipRect(left, cellTop, left + cellWidth, cellTop + cellWidth)
          val inset = (canvasSize(viewport) - viewport) / 2
          drawCut(canvas, section.artwork!!, mask, left + margin - inset, cellTop + margin - inset)
          canvas.restore()
        }
        text.color = if (isCut) CUT_TEXT_COLOR else TEXT_COLOR
        canvas.drawText(
          if (isCut) String.format(Locale.ROOT, "%s, %.1f%% cut", shape.label, cut * 100)
          else shape.label,
          left + cellWidth / 2f,
          cellTop + cellWidth + textSize * 0.7f,
          text,
        )
      }
    }
    return sheet
  }

  private fun drawMasked(canvas: Canvas, icon: Bitmap, shape: LauncherIconShape, viewport: Int) {
    val masked = Bitmap.createBitmap(viewport, viewport, Bitmap.Config.ARGB_8888)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val maskedCanvas = Canvas(masked)
    drawShape(maskedCanvas, shape, viewport, paint)
    paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
    maskedCanvas.drawBitmap(icon, 0f, 0f, paint)
    canvas.drawBitmap(masked, 0f, 0f, null)
    masked.recycle()
  }

  private fun drawCut(canvas: Canvas, artwork: Artwork, mask: IntArray, left: Int, top: Int) {
    val size = artwork.size
    val rgb = CUT_COLOR and 0xFFFFFF
    val pixels =
      IntArray(size * size) { i ->
        ((artwork.alpha[i] * (255 - mask[i]) / 255) shl 24) or rgb
      }
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
    canvas.drawBitmap(bitmap, null, Rect(left, top, left + size, top + size), null)
    bitmap.recycle()
  }

  private fun drawShape(canvas: Canvas, shape: LauncherIconShape, viewport: Int, paint: Paint) {
    val path = PathParser.createPathFromPathData(shape.pathData)
    val scale = viewport / 100f
    path.transform(Matrix().apply { setScale(scale, scale) })
    canvas.drawPath(path, paint)
  }

  private fun canvasSize(viewport: Int): Int =
    ResourcePreviewRenderTest.adaptiveIconLayerBounds(viewport, viewport).width()

  private fun alphaOf(bitmap: Bitmap): IntArray {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    for (i in pixels.indices) pixels[i] = pixels[i] ushr 24
    return pixels
  }
}
