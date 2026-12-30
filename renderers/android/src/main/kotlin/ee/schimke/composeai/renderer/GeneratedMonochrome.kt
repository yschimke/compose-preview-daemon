package ee.schimke.composeai.renderer

import kotlin.math.roundToInt

/**
 * The monochrome layer a launcher generates for an adaptive icon that declares no `<monochrome>`,
 * as per-pixel alpha (0..255) to tint with the theme's icon colour over its background colour.
 *
 * [argb] is the background and foreground flattened over black. Brightness becomes alpha, so light
 * artwork takes the icon colour and dark artwork the background colour. The range is stretched to
 * use all of 0..255, then pushed away from the middle for contrast.
 *
 * Follows AOSP's `MonochromeIconFactory` (frameworks/libs/systemui, iconloaderlib), which Launcher3
 * uses from Android 16 QPR2. A flat icon has no range to stretch and keeps its brightness.
 */
internal fun generatedMonochromeAlpha(argb: IntArray): IntArray {
  val alpha =
    IntArray(argb.size) { i ->
      val p = argb[i]
      (((p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)) / 3f).roundToInt()
    }
  val min = alpha.minOrNull() ?: return alpha
  val max = alpha.max()
  if (min == max) return alpha

  val range = (max - min).toFloat()
  for (i in alpha.indices) {
    val p = ((alpha[i] - min) * 0xFF / range).roundToInt()
    alpha[i] =
      if (p > 128) 255 - ((1 - (p - 128) / 128.0) * (255 - p)).toInt()
      else ((1 - (128 - p) / 128.0) * p).toInt()
  }
  return alpha
}
