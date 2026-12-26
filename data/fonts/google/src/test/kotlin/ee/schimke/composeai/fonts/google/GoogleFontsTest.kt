package ee.schimke.composeai.fonts.google

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Google Fonts resolution surface: CSS-API query shapes, TTF extraction, and cache behaviour.
 *
 * These moved here with the code when it was extracted from `:renderers-android`, because two lanes
 * now resolve through it — the Robolectric downloadable-font shadow and the Remote Compose typeface
 * resolver — and a regression in the query shape or the cache would silently give one of them the
 * wrong typeface.
 */
val GoogleFontsTest by testSuite {
  testFixture {
    object {
      val tempDir: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempDir.deleteRecursively() }
    .asContextForEach {
      test("slugify lowercases and replaces non-alphanumerics with hyphens") {
        assertEquals("roboto-mono", GoogleFontKey.slugify("Roboto Mono"))
        assertEquals("ibm-plex-sans", GoogleFontKey.slugify("IBM Plex Sans"))
        assertEquals("noto-serif", GoogleFontKey.slugify("  Noto--Serif  "))
        assertEquals("font", GoogleFontKey.slugify("!!!"))
      }

      test("fileName encodes weight and italic axis") {
        assertEquals(
          "roboto-mono-400.ttf",
          GoogleFontKey("Roboto Mono", 400, italic = false).fileName(),
        )
        assertEquals(
          "roboto-mono-700-italic.ttf",
          GoogleFontKey("Roboto Mono", 700, italic = true).fileName(),
        )
      }

      test("buildCssUrl encodes family name with spaces and weight axis") {
        val url = buildCssUrl(GoogleFontKey("Roboto Mono", 500, italic = false))
        assertEquals(
          "https://fonts.googleapis.com/css2?family=Roboto%20Mono:wght@500&display=swap",
          url,
        )
      }

      test("buildCssUrl encodes italic axis") {
        val url = buildCssUrl(GoogleFontKey("Inter", 400, italic = true))
        assertEquals(
          "https://fonts.googleapis.com/css2?family=Inter:ital,wght@1,400&display=swap",
          url,
        )
      }

      test("extractFirstTruetypeUrl picks the truetype-formatted entry only") {
        val css =
          """
          @font-face {
            font-family: 'Inter';
            src: url(https://fonts.gstatic.com/foo.woff2) format('woff2');
          }
          @font-face {
            font-family: 'Inter';
            src: url(https://fonts.gstatic.com/foo.ttf) format('truetype');
          }
          """
            .trimIndent()
        assertEquals("https://fonts.gstatic.com/foo.ttf", extractFirstTruetypeUrl(css))
      }

      test("extractFirstTruetypeUrl returns null when no truetype source is present") {
        val css =
          """
          @font-face {
            src: url(https://fonts.gstatic.com/foo.woff2) format('woff2');
          }
          """
            .trimIndent()
        assertNull(extractFirstTruetypeUrl(css))
      }

      test("buildRangeCssUrl spans the conventional 100-1000 variable-axis range") {
        val url = buildRangeCssUrl(GoogleFontKey("Roboto Flex", 100, italic = false))
        assertEquals(
          "https://fonts.googleapis.com/css2?family=Roboto%20Flex:wght@100..1000&display=swap",
          url,
        )
      }

      test("pickClosestTruetypeUrl returns the single URL for a variable-font response") {
        // Range query on a purely-variable family like Roboto Flex returns
        // one @font-face block whose font-weight says "400" but whose TTF is
        // the axis-range-covering variable font.
        val css =
          """
          @font-face {
            font-family: 'Roboto Flex';
            font-weight: 400;
            src: url(https://fonts.gstatic.com/flex.ttf) format('truetype');
          }
          """
            .trimIndent()
        assertEquals(
          "https://fonts.gstatic.com/flex.ttf",
          pickClosestTruetypeUrl(css, requestedWeight = 100),
        )
      }

      test("pickClosestTruetypeUrl picks the nearest declared weight from a static family") {
        val css =
          """
          @font-face { font-family: 'X'; font-weight: 300;
            src: url(https://fonts.gstatic.com/x-300.ttf) format('truetype'); }
          @font-face { font-family: 'X'; font-weight: 500;
            src: url(https://fonts.gstatic.com/x-500.ttf) format('truetype'); }
          @font-face { font-family: 'X'; font-weight: 700;
            src: url(https://fonts.gstatic.com/x-700.ttf) format('truetype'); }
          """
            .trimIndent()
        // 550 is strictly closer to 500 than 300 or 700.
        assertEquals(
          "https://fonts.gstatic.com/x-500.ttf",
          pickClosestTruetypeUrl(css, requestedWeight = 550),
        )
        // 900 pulls to 700, the heaviest declared static sub-font.
        assertEquals(
          "https://fonts.gstatic.com/x-700.ttf",
          pickClosestTruetypeUrl(css, requestedWeight = 900),
        )
      }

      test("GoogleFontCache returns cached file when it already exists") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val key = GoogleFontKey("Roboto Mono", 400, italic = false)
        val existing = File(dir, key.fileName())
        existing.writeBytes(FAKE_TTF_BYTES)
        var downloaderCalls = 0
        val cache =
          GoogleFontCache(
            dir,
            offline = false,
            downloader = { _, _ ->
              downloaderCalls++
              true
            },
          )
        val file = cache.load(key)
        assertEquals(existing, file)
        assertEquals(0, downloaderCalls)
      }

      test("GoogleFontCache invokes downloader on miss and caches the result") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val key = GoogleFontKey("Inter", 400, italic = false)
        var downloaderCalls = 0
        val cache =
          GoogleFontCache(
            dir,
            offline = false,
            downloader = { _, dest ->
              downloaderCalls++
              dest.writeBytes(FAKE_TTF_BYTES)
              true
            },
          )
        val file1 = cache.load(key)
        assertNotNull(file1)
        assertTrue(FAKE_TTF_BYTES.contentEquals(file1!!.readBytes()))
        assertEquals(1, downloaderCalls)

        // Second call hits cache — downloader not invoked again.
        val file2 = cache.load(key)
        assertEquals(file1, file2)
        assertEquals(1, downloaderCalls)
      }

      test("GoogleFontCache returns null on miss when offline is true") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val key = GoogleFontKey("Inter", 400, italic = false)
        val cache =
          GoogleFontCache(
            dir,
            offline = true,
            downloader = { _, _ -> error("offline mode must not invoke the downloader") },
          )
        assertNull(cache.load(key))
      }

      test(
        "offline GoogleFontCache serves the family's variable file when the exact weight is absent",
      ) {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val variable = File(dir, "inter-variable.ttf").apply { writeBytes(FAKE_TTF_BYTES) }
        File(dir, "inter-700.ttf").writeBytes(FAKE_TTF_BYTES)
        val cache = offlineCache(dir)
        assertEquals(variable, cache.load(GoogleFontKey("Inter", 400, italic = false)))
      }

      test("offline GoogleFontCache prefers the italic variable file for an italic request") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        File(dir, "inter-variable.ttf").writeBytes(FAKE_TTF_BYTES)
        val italic = File(dir, "inter-variable-italic.ttf").apply { writeBytes(FAKE_TTF_BYTES) }
        assertEquals(italic, offlineCache(dir).load(GoogleFontKey("Inter", 400, italic = true)))
      }

      test("offline GoogleFontCache serves the nearest cached static weight of the same style") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        File(dir, "inter-300.ttf").writeBytes(FAKE_TTF_BYTES)
        val medium = File(dir, "inter-500.ttf").apply { writeBytes(FAKE_TTF_BYTES) }
        File(dir, "inter-600-italic.ttf").writeBytes(FAKE_TTF_BYTES)
        // A different family whose slug starts with this one's must not be read as a weight of it.
        File(dir, "inter-tight-600.ttf").writeBytes(FAKE_TTF_BYTES)
        // Truncated or empty files are never served.
        File(dir, "inter-600.ttf").writeBytes(ByteArray(0))
        assertEquals(medium, offlineCache(dir).load(GoogleFontKey("Inter", 600, italic = false)))
      }

      test("offline GoogleFontCache never serves an italic face for an upright request") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        File(dir, "inter-400-italic.ttf").writeBytes(FAKE_TTF_BYTES)
        File(dir, "inter-variable-italic.ttf").writeBytes(FAKE_TTF_BYTES)
        assertNull(offlineCache(dir).load(GoogleFontKey("Inter", 400, italic = false)))
      }

      test("offline GoogleFontCache lets an upright face stand in for a missing italic") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val upright = File(dir, "inter-400.ttf").apply { writeBytes(FAKE_TTF_BYTES) }
        assertEquals(upright, offlineCache(dir).load(GoogleFontKey("Inter", 400, italic = true)))
      }

      test("offline GoogleFontCache still prefers the exact file") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        File(dir, "inter-variable.ttf").writeBytes(FAKE_TTF_BYTES)
        val exact = File(dir, "inter-400.ttf").apply { writeBytes(FAKE_TTF_BYTES) }
        assertEquals(exact, offlineCache(dir).load(GoogleFontKey("Inter", 400, italic = false)))
      }

      test("online GoogleFontCache does not substitute a nearby weight when the download fails") {
        // Reproducibility: a transient failure must not resolve a key to a differently-metricked
        // face
        // (see downloadFromGoogleFonts). Online, the exact weight is the only answer.
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        File(dir, "inter-variable.ttf").writeBytes(FAKE_TTF_BYTES)
        File(dir, "inter-500.ttf").writeBytes(FAKE_TTF_BYTES)
        val cache = GoogleFontCache(dir, offline = false, downloader = { _, _ -> false })
        assertNull(cache.load(GoogleFontKey("Inter", 400, italic = false)))
      }

      test(
        "online GoogleFontCache downloads the exact weight even when a variable file is cached",
      ) {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        File(dir, "inter-variable.ttf").writeBytes(FAKE_TTF_BYTES)
        var downloads = 0
        val cache =
          GoogleFontCache(
            dir,
            offline = false,
            downloader = { _, dest ->
              downloads++
              dest.writeBytes(FAKE_TTF_BYTES)
              true
            },
          )
        assertEquals(File(dir, "inter-400.ttf"), cache.load(GoogleFontKey("Inter", 400, false)))
        assertEquals(1, downloads)
      }

      test("nearestWeight picks the minimal distance and breaks ties the CSS way") {
        assertNull(nearestWeight(400, emptyList()))
        assertEquals(500, nearestWeight(600, listOf(100, 500, 900)))
        // Ties: from 400 up, the heavier face; below 400, the lighter one.
        assertEquals(500, nearestWeight(400, listOf(300, 500)))
        assertEquals(500, nearestWeight(450, listOf(400, 500)))
        assertEquals(200, nearestWeight(300, listOf(200, 400)))
        assertEquals(900, nearestWeight(1000, listOf(100, 900)))
      }

      test("GoogleFontCache returns null and leaves no file when downloader fails") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val key = GoogleFontKey("Ghost", 400, italic = false)
        val cache = GoogleFontCache(dir, offline = false, downloader = { _, _ -> false })
        assertNull(cache.load(key))
        assertFalse(File(dir, key.fileName()).exists())
      }

      test("googleFontsRepoSlug strips separators rather than hyphenating them") {
        // Not the same rule as `GoogleFontKey.slugify` (which produces `roboto-flex` for readable
        // cache
        // filenames) — the repository's directories carry no separators at all, and a hyphen here
        // is a
        // 404 rather than a wrong file.
        assertEquals("robotoflex", googleFontsRepoSlug("Roboto Flex"))
        assertEquals("jetbrainsmono", googleFontsRepoSlug("JetBrains Mono"))
        assertEquals("robotoflex", GoogleFontKey.slugify("Roboto Flex").replace("-", ""))
      }

      test("googleFontsRepoFileUrl percent-encodes the axis brackets") {
        assertEquals(
          "https://raw.githubusercontent.com/google/fonts/main/ofl/robotoflex/" +
            "RobotoFlex%5Bwdth,wght%5D.ttf",
          googleFontsRepoFileUrl("ofl", "robotoflex", "RobotoFlex[wdth,wght].ttf"),
        )
      }

      test("pickVariableFileName takes the bracketed filename and honours the italic split") {
        val metadata =
          """
          fonts {
            filename: "Family-Regular.ttf"
          }
          fonts {
            filename: "Family[wdth,wght].ttf"
          }
          fonts {
            filename: "Family-Italic[wdth,wght].ttf"
          }
          """
            .trimIndent()
        assertEquals("Family[wdth,wght].ttf", pickVariableFileName(metadata, italic = false))
        assertEquals("Family-Italic[wdth,wght].ttf", pickVariableFileName(metadata, italic = true))
      }

      test("pickVariableFileName returns null for a family that ships only static files") {
        // Lobster Two is the real case: catalogued, resolvable at a weight, no variable file
        // anywhere.
        val metadata =
          """
          fonts {
            filename: "LobsterTwo-Regular.ttf"
          }
          fonts {
            filename: "LobsterTwo-Bold.ttf"
          }
          """
            .trimIndent()
        assertNull(pickVariableFileName(metadata, italic = false))
        assertNull(pickVariableFileName(metadata, italic = true))
      }

      test(
        "pickVariableFileName falls back to the upright file when a family has no italic variable",
      ) {
        val metadata = """fonts { filename: "Family[wght].ttf" }"""
        assertEquals("Family[wght].ttf", pickVariableFileName(metadata, italic = true))
      }

      test("hasFvarTable reads the table directory") {
        assertTrue(hasFvarTable(sfntWithTables("glyf", "fvar", "head")))
        // The shape the CSS API actually serves for a variable family: a baked static instance.
        // Caching
        // that as "the variable file" is the failure this guard exists to prevent.
        assertFalse(hasFvarTable(sfntWithTables("glyf", "head", "STAT")))
        assertFalse(hasFvarTable(byteArrayOf(0, 1, 0)))
        // A header claiming more tables than the buffer holds is a truncated download, not a font.
        assertFalse(hasFvarTable(byteArrayOf(0, 1, 0, 0, 0, 9, 0, 0, 0, 0, 0, 0)))
      }

      test("loadVariable caches under a weight-free name and asks the source once") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        var calls = 0
        val cache =
          GoogleFontCache(
            dir,
            false,
            { _, _ -> error("the static downloader must not serve a variable request") },
            { _, _, dest ->
              calls++
              dest.writeBytes(FAKE_TTF_BYTES)
              true
            },
          )
        val file = cache.loadVariable("Roboto Flex")
        assertNotNull(file)
        assertEquals("roboto-flex-variable.ttf", file!!.name)
        // One file serves every weight — a second ask must not re-download 1.7 MB.
        assertEquals(file, cache.loadVariable("Roboto Flex"))
        assertEquals(1, calls)
      }

      test("loadVariable keeps upright and italic as separate files") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val cache =
          GoogleFontCache(
            dir,
            false,
            { _, _ -> error("the static downloader must not serve a variable request") },
            { _, _, dest ->
              dest.writeBytes(FAKE_TTF_BYTES)
              true
            },
          )
        assertEquals(
          "roboto-flex-variable.ttf",
          cache.loadVariable("Roboto Flex", italic = false)?.name,
        )
        assertEquals(
          "roboto-flex-variable-italic.ttf",
          cache.loadVariable("Roboto Flex", italic = true)?.name,
        )
      }

      test("loadVariable leaves no file behind when the family has no variable font") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val cache =
          GoogleFontCache(dir, false, { _, _ -> error("static path") }, { _, _, _ -> false })
        assertNull(cache.loadVariable("Lobster Two"))
        assertFalse(File(dir, variableFileName("Lobster Two", italic = false)).exists())
      }

      test("loadVariable returns null on miss when offline") {
        val dir = tempDir.resolve("fonts").apply { mkdirs() }
        val cache =
          GoogleFontCache(
            dir,
            true,
            { _, _ -> error("offline mode must not invoke the downloader") },
            { _, _, _ -> error("offline mode must not invoke the downloader") },
          )
        assertNull(cache.loadVariable("Roboto Flex"))
      }

      test("a source that serves only static faces reports no variable file") {
        // The interface default: every existing fake keeps compiling, and says "no axes here".
        val staticOnly =
          object : GoogleFontSource {
            override fun load(key: GoogleFontKey): File? = null
          }
        assertNull(staticOnly.loadVariable("Roboto Flex"))
      }
    }
}

// Minimum byte sequence the cache round-trips. No need to be a valid
// TTF — the unit tests never parse the file, only the
// shadow/end-to-end path hands it to `Typeface.createFromFile`.
private val FAKE_TTF_BYTES = byteArrayOf(0, 1, 0, 0, 0, 0)

/** An sfnt header + table directory naming [tags]; the tables themselves are not written. */
private fun sfntWithTables(vararg tags: String): ByteArray {
  val out = ByteArray(12 + tags.size * 16)
  // sfnt version 1.0, then numTables.
  out[1] = 1
  out[4] = (tags.size shr 8).toByte()
  out[5] = tags.size.toByte()
  tags.forEachIndexed { i, tag ->
    tag.forEachIndexed { c, ch -> out[12 + i * 16 + c] = ch.code.toByte() }
  }
  return out
}

private fun offlineCache(dir: File) =
  GoogleFontCache(
    dir,
    offline = true,
    downloader = { _, _ -> error("offline mode must not invoke the downloader") },
  )
