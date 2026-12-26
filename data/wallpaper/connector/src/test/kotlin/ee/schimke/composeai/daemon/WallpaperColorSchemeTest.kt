package ee.schimke.composeai.daemon

import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.WallpaperPaletteStyle
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Smoke tests for the wallpaper-seed → ColorScheme derivation. The heavy lifting (HCT, tonal
 * palettes) lives in `com.materialkolor:material-kolor`; these tests pin our connector's
 * style/contrast plumbing and the `WallpaperPaletteStyle` ↔ upstream-enum mapping rather than
 * re-asserting Google's algorithm.
 */
val WallpaperColorSchemeTest by testSuite {
  test("light and dark variants differ for the same seed") {
    val seed = Color(0xFF3366FF)
    val light = WallpaperColorScheme.from(seed, isDark = false)
    val dark = WallpaperColorScheme.from(seed, isDark = true)
    assertNotEquals(light.primary, dark.primary)
    assertNotEquals(light.background, dark.background)
  }

  test("different palette styles produce different schemes") {
    val seed = Color(0xFF3366FF)
    val tonal =
      WallpaperColorScheme.from(seed, isDark = false, style = WallpaperPaletteStyle.TONAL_SPOT)
    val vibrant =
      WallpaperColorScheme.from(seed, isDark = false, style = WallpaperPaletteStyle.VIBRANT)
    val mono =
      WallpaperColorScheme.from(seed, isDark = false, style = WallpaperPaletteStyle.MONOCHROME)
    assertNotEquals(
      tonal.primary,
      vibrant.primary,
      "tonalSpot vs vibrant should differ on at least one role",
    )
    assertNotEquals(
      tonal.primary,
      mono.primary,
      "tonalSpot vs monochrome should differ on at least one role",
    )
  }

  test("high contrast changes role luminance") {
    val seed = Color(0xFF3366FF)
    val standard = WallpaperColorScheme.from(seed, isDark = false, contrastLevel = 0.0)
    val high = WallpaperColorScheme.from(seed, isDark = false, contrastLevel = 1.0)
    val standardRoles =
      listOf(
        standard.primary,
        standard.onSurface,
        standard.onSurfaceVariant,
        standard.outline,
        standard.surfaceVariant,
      )
    val highRoles =
      listOf(high.primary, high.onSurface, high.onSurfaceVariant, high.outline, high.surfaceVariant)
    assertNotEquals(
      standardRoles,
      highRoles,
      "high-contrast scheme should differ from the default on at least one role",
    )
  }

  test("palette style enum maps to upstream one to one") {
    assertEquals(PaletteStyle.TonalSpot, WallpaperPaletteStyle.TONAL_SPOT.toMaterialKolor())
    assertEquals(PaletteStyle.Neutral, WallpaperPaletteStyle.NEUTRAL.toMaterialKolor())
    assertEquals(PaletteStyle.Vibrant, WallpaperPaletteStyle.VIBRANT.toMaterialKolor())
    assertEquals(PaletteStyle.Expressive, WallpaperPaletteStyle.EXPRESSIVE.toMaterialKolor())
    assertEquals(PaletteStyle.Rainbow, WallpaperPaletteStyle.RAINBOW.toMaterialKolor())
    assertEquals(PaletteStyle.FruitSalad, WallpaperPaletteStyle.FRUIT_SALAD.toMaterialKolor())
    assertEquals(PaletteStyle.Monochrome, WallpaperPaletteStyle.MONOCHROME.toMaterialKolor())
    assertEquals(PaletteStyle.Fidelity, WallpaperPaletteStyle.FIDELITY.toMaterialKolor())
    assertEquals(PaletteStyle.Content, WallpaperPaletteStyle.CONTENT.toMaterialKolor())
    assertEquals(
      WallpaperPaletteStyle.entries.size,
      PaletteStyle.entries.size,
      "every protocol enum entry must map to an upstream value",
    )
  }
}
