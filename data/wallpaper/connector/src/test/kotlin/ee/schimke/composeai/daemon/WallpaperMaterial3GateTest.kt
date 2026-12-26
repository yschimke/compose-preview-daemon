package ee.schimke.composeai.daemon

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.use
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.WallpaperOverride
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The Material 3 wrap in [WallpaperOverrideExtension] is skipped, not fatal, when
 * `androidx.compose.material3` is absent (a Wear-only app, #400).
 */
val WallpaperMaterial3GateTest by testSuite {
  testFixture {
    object {
      val override = WallpaperOverride(seedColor = "#00D775", isDark = false)
    }
  }
    .asContextForEach {
      test("predicate reflects whether material3 resolves") {
        assertTrue(isMaterial3Loadable(WallpaperOverrideExtension::class.java.classLoader))
        // A loader with only the bootstrap classpath stands in for a Wear-only app's.
        assertFalse(isMaterial3Loadable(object : ClassLoader(null) {}))
      }

      test("wraps in the seeded scheme when material3 is present") {
        val seeded = WallpaperColorScheme.from(Color(0xFF00D775), isDark = false).primary.toArgb()
        assertEquals(seeded, primaryUnder(WallpaperOverrideExtension(override) { true }))
        assertEquals(seeded, primaryUnder(WallpaperOverrideExtension(override)))
      }

      test("skips only the material3 wrap when material3 is absent") {
        val seeded = WallpaperColorScheme.from(Color(0xFF00D775), isDark = false).primary.toArgb()
        val primary = primaryUnder(WallpaperOverrideExtension(override) { false })
        assertNotEquals(seeded, primary)
      }
    }
}

private fun primaryUnder(extension: WallpaperOverrideExtension): Int {
  var primary = 0
  var ranContent = false
  ImageComposeScene(width = 10, height = 10).use { scene ->
    scene.setContent {
      extension.AroundComposable {
        ranContent = true
        primary = MaterialTheme.colorScheme.primary.toArgb()
      }
    }
    scene.render()
  }
  assertTrue(ranContent, "content must always compose")
  return primary
}
