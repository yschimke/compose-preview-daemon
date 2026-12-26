package ee.schimke.composeai.daemon

import androidx.compose.ui.text.font.Font as ComposeFont
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Issue #3209 — `FontFamily.Default` is a sentinel, not a face name. Both capture paths (the
 * `TextLayoutResult`/semantics one and the compact `TextStyle` projection on the text layout
 * modifier) must report it as *unstated*, or its `toString()` reaches the `compose/figma-svg`
 * export as a concrete family (`font-family="FontFamily.Default, sans-serif"`) and the font-embed
 * path goes looking for a face called `Font Family.Default`.
 */
val FontFamilyLabelTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("default family sentinel is never captured as a face name") {
        assertNull(LayoutTextFontLabels.fontFamilyLabel(FontFamily.Default, null, null))
        assertNull(layoutTextFontFamilyLabel(FontFamily.Default))
      }

      test("inherited family stays unstated") {
        assertNull(LayoutTextFontLabels.fontFamilyLabel(null, null, null))
        assertNull(layoutTextFontFamilyLabel(null))
      }

      test("generic families keep their css names") {
        assertEquals(
          "sans-serif",
          LayoutTextFontLabels.fontFamilyLabel(FontFamily.SansSerif, null, null),
        )
        assertEquals("serif", LayoutTextFontLabels.fontFamilyLabel(FontFamily.Serif, null, null))
        assertEquals(
          "monospace",
          LayoutTextFontLabels.fontFamilyLabel(FontFamily.Monospace, null, null),
        )
        assertEquals("sans-serif", layoutTextFontFamilyLabel(FontFamily.SansSerif))
        assertEquals("monospace", layoutTextFontFamilyLabel(FontFamily.Monospace))
      }

      test("modifier projection resolves font lists to the selected face") {
        val bytes =
          checkNotNull(object {}.javaClass.getResourceAsStream("/fonts/DroidSansMono.ttf"))
            .readBytes()
        val family = FontFamily(Font("DroidSansMono", bytes, FontWeight.Normal, FontStyle.Normal))

        val label = layoutTextFontFamilyLabel(family, FontWeight.Normal, FontStyle.Normal)

        assertEquals("DroidSansMono", label)
        assertFalse(label.orEmpty().contains("FontListFontFamily"))
      }

      test("file backed faces report their file rather than nothing") {
        val file =
          tempFolder
            .resolve("7fbd4d8a-cache-entry.ttf")
            .apply { createNewFile() }
            .apply { writeBytes(byteArrayOf(0)) }

        val label =
          LayoutTextFontLabels.fontFamilyLabel(
            FontFamily(FileBackedFont(file)),
            FontWeight.Normal,
            FontStyle.Normal,
          )

        assertEquals(file.absolutePath, label)
      }

      test("a swept cache entry stays unstated rather than naming a missing path") {
        val missing = File(tempFolder, "swept-by-the-cache.ttf")

        assertNull(
          LayoutTextFontLabels.fontFamilyLabel(
            FontFamily(FileBackedFont(missing)),
            FontWeight.Normal,
            FontStyle.Normal,
          ),
        )
      }
    }
}

/**
 * A face built from a **file** and exposing nothing else — the shape `Font(File, …)` resolves to on
 * Android (`AndroidFileFont` declares `getFile()` and `getCacheKey()`, and no `identity` /
 * `resId`). Written as a stand-in rather than the real class because this module is JVM: the
 * capture reads all of these getters reflectively, so what is under test is the getter contract,
 * which this reproduces exactly.
 */
private class FileBackedFont(
  val file: File,
  override val weight: FontWeight = FontWeight.Normal,
  override val style: FontStyle = FontStyle.Normal,
) : ComposeFont
