package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsNode
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsPayload
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTypography
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorBounds
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorCurvedText
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorNode
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorPayload
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorSize
import java.io.File
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Google-font embedding for the `compose/figma-svg` export: URL/CSS parsing, cache, and wiring. */
val FigmaFontEmbedTest by testSuite {
  testFixture {
    object {
        lateinit var dir: File

        fun setUp() {
          dir = Files.createTempDirectory("figma-font-embed").toFile()
        }

        fun tearDown() {
          dir.deleteRecursively()
          // The resource-font registry is process-wide by design (a resId maps to the same bytes
          // for the
          // life of the render JVM), so a test that seeds it must not leak into its siblings.
          FigmaResourceFonts.clear()
        }
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("css url encodes family and axis") {
        assertTrue(
          GoogleFontsWoff2Resolver.cssUrl("Roboto", 700, false).contains("family=Roboto:wght@700"),
        )
        assertTrue(
          GoogleFontsWoff2Resolver.cssUrl("Roboto", 400, true)
            .contains("family=Roboto:ital,wght@1,400"),
        )
        assertTrue(GoogleFontsWoff2Resolver.cssUrl("Noto Sans", 400, false).contains("Noto%20Sans"))
      }

      test("css url rounds compose intermediate weights to a font instance") {
        assertTrue(
          GoogleFontsWoff2Resolver.cssUrl("Roboto", 599, false).contains("family=Roboto:wght@600"),
        )
        assertTrue(
          GoogleFontsWoff2Resolver.cssUrl("Roboto", 550, true)
            .contains("family=Roboto:ital,wght@1,600"),
        )
      }

      test("first woff2 url prefers latin subset") {
        val css =
          """
          /* cyrillic */
          @font-face { src: url(https://fonts.gstatic.com/cyr.woff2) format('woff2'); }
          /* latin */
          @font-face { src: url(https://fonts.gstatic.com/lat.woff2) format('woff2'); }
          """
            .trimIndent()
        assertEquals(
          "https://fonts.gstatic.com/lat.woff2",
          GoogleFontsWoff2Resolver.firstWoff2Url(css),
        )
      }

      test("first woff2 url falls back to any subset") {
        val css = "@font-face { src: url(https://fonts.gstatic.com/only.woff2) format('woff2'); }"
        assertEquals(
          "https://fonts.gstatic.com/only.woff2",
          GoogleFontsWoff2Resolver.firstWoff2Url(css),
        )
      }

      test("resolver fetches then serves from cache") {
        val calls = mutableListOf<String>()
        val css = "/* latin */ src: url(https://fonts.gstatic.com/lat.woff2) format('woff2');"
        val http: (String, String) -> ByteArray? = { url, _ ->
          calls.add(url)
          when {
            url.contains("css2") -> css.toByteArray()
            url.endsWith("lat.woff2") -> byteArrayOf(1, 2, 3, 4)
            else -> null
          }
        }
        val resolver = GoogleFontsWoff2Resolver(cacheDir = dir, offline = false, httpGet = http)

        assertContentEquals(byteArrayOf(1, 2, 3, 4), resolver.woff2("Roboto", 400, false))
        assertTrue(
          File(dir, "roboto-400.woff2").exists(),
          "caches under the renderer's slug scheme",
        )
        val afterFirst = calls.size
        // Second call is served from disk — no further HTTP.
        assertContentEquals(byteArrayOf(1, 2, 3, 4), resolver.woff2("Roboto", 400, false))
        assertEquals(afterFirst, calls.size)
      }

      test("resolver retries transient failure then succeeds") {
        // The first CSS fetch fails (a cold DNS/TLS path on a fresh daemon subprocess); the retry
        // succeeds. The face must embed rather than be permanently stranded on one transient miss.
        val css = "/* latin */ src: url(https://fonts.gstatic.com/lat.woff2) format('woff2');"
        var cssAttempts = 0
        val http: (String, String) -> ByteArray? = { url, _ ->
          when {
            url.contains("css2") -> if (++cssAttempts >= 2) css.toByteArray() else null
            url.endsWith("lat.woff2") -> byteArrayOf(1, 2, 3, 4)
            else -> null
          }
        }
        val slept = mutableListOf<Long>()
        val resolver =
          GoogleFontsWoff2Resolver(
            cacheDir = dir,
            offline = false,
            httpGet = http,
            sleep = { slept.add(it) },
          )

        assertContentEquals(byteArrayOf(1, 2, 3, 4), resolver.woff2("Roboto Flex", 500, false))
        assertEquals(2, cssAttempts, "retried the failed CSS fetch once")
        assertEquals(listOf(300L), slept, "backed off once between the two attempts")
      }

      test("resolver gives up after max attempts") {
        // A genuinely unresolvable family exhausts the bounded attempts and returns null (the same
        // degradation as before, just after a bounded wait) — it never loops forever.
        var attempts = 0
        val http: (String, String) -> ByteArray? = { _, _ ->
          attempts++
          null
        }
        val slept = mutableListOf<Long>()
        val resolver =
          GoogleFontsWoff2Resolver(
            cacheDir = dir,
            offline = false,
            httpGet = http,
            maxAttempts = 3,
            sleep = { slept.add(it) },
          )

        assertEquals(null, resolver.woff2("No Such Family", 400, false))
        assertEquals(3, attempts, "one CSS fetch per attempt")
        assertEquals(listOf(300L, 600L), slept, "exponential backoff between attempts")
      }

      test("offline resolver returns null on cache miss") {
        val http: (String, String) -> ByteArray? = { _, _ ->
          error("must not hit network when offline")
        }
        val resolver = GoogleFontsWoff2Resolver(cacheDir = dir, offline = true, httpGet = http)
        assertEquals(null, resolver.woff2("Roboto", 400, false))
      }

      test("write svg embeds resolved faces for text nodes") {
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "Hi",
                    typography = ComposeSemanticsTypography(fontSize = "16.0sp", fontWeight = 400),
                  ),
                ),
            ),
          )
        val resolver = FigmaFontResolver { family, weight, italic ->
          if (family == "Roboto" && weight == 400 && !italic) byteArrayOf(9, 9, 9) else null
        }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
          fontResolver = resolver,
        )

        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("@font-face"), "embeds the resolved face")
        assertTrue(svg.contains("font-family:'Roboto'"), "names the default Material family")
        assertTrue(svg.contains("data:font/woff2;base64,CQkJ"), "base64 of {9,9,9}")
        assertFalse(
          svg.contains("""font-family="sans-serif""""),
          "no bare sans-serif default when embedding",
        )
      }

      /**
       * compose-preview-server#201: a Wear clock's face is drawn text like any other, but the
       * export only looked at `<text>` nodes — so a curved run's family reached neither the
       * "everything the export can name" set nor the embedder, and the `<textPath>` fell back to
       * the document default.
       */
      test("write svg embeds the face a curved clock names") {
        val clock =
          LayoutInspectorNode(
            nodeId = "TimeText",
            component = "CurvedLayoutKt",
            bounds = LayoutInspectorBounds(0, 0, 200, 100),
            size = LayoutInspectorSize(200, 100),
            curvedTexts =
              listOf(
                LayoutInspectorCurvedText(
                  text = "10:10",
                  centerXPx = 100.0,
                  centerYPx = 100.0,
                  radiusPx = 80.0,
                  startAngleRadians = 4.4652,
                  sweepRadians = 0.4944,
                  clockwise = true,
                  fontSizePx = 15.0,
                  fontWeight = 600,
                  fontFamily = "Roboto Flex",
                ),
              ),
          )
        val resolver = FigmaFontResolver { family, weight, italic ->
          if (family == "Roboto Flex" && weight == 600 && !italic) byteArrayOf(7, 7, 7) else null
        }

        ComposeFigmaSvgDataProducer.writeSvg(
          dir,
          previewId = "clock",
          layout = LayoutInspectorPayload(clock),
          fontResolver = resolver,
        )

        val svg = dir.resolve("clock").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("data:font/woff2;base64,BwcH"), "the clock's face is embedded")
        assertTrue(svg.contains("font-weight:600"), "at the weight the run draws")
        assertTrue(svg.contains("""font-family="Roboto Flex""""), "and the run names it")
        assertFalse(
          dir.resolve("clock").resolve(ComposeFigmaSvgDataProducer.FILE_FONT_WARNINGS).exists(),
          "so nothing is reported as unnameable",
        )
      }

      test("write svg embeds and names a downloadable branded family") {
        // Regression: a branded downloadable face (`Font(GoogleFont("Orbitron"), …)`) now captures
        // its
        // family name (see `googleFontFamilyName`) instead of null, so the export fetches + embeds
        // the
        // real Orbitron face and names the `<text>` by it — rather than collapsing to the Roboto
        // default
        // that made the published meshcore sticker render in Roboto (incl. `?mode=web`, whose
        // @import
        // is
        // derived from these @font-face blocks).
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "MeshCore",
                    typography =
                      ComposeSemanticsTypography(
                        fontSize = "16.0sp",
                        fontWeight = 500,
                        fontFamily = "Orbitron",
                      ),
                  ),
                ),
            ),
          )
        val resolver = FigmaFontResolver { family, weight, italic ->
          if (family == "Orbitron" && weight == 500 && !italic) byteArrayOf(4, 2) else null
        }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
          fontResolver = resolver,
        )

        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("font-family:'Orbitron'"), "embeds the branded downloadable face")
        assertTrue(svg.contains("""font-family="Orbitron"""), "text names the branded family")
        assertFalse(svg.contains("'Roboto'"), "branded family must not collapse to Roboto")
      }

      test("write svg embeds a concrete serif for a generic serif specimen") {
        // A `FontFamily.Serif` specimen captures the generic name "serif" (Compose resolves the
        // real
        // face out of reach). The export must embed a concrete *serif* (Noto Serif) and name the
        // text
        // by it — not collapse to the sans default, which erased serif/monospace specimens'
        // identity.
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "Hi",
                    typography =
                      ComposeSemanticsTypography(
                        fontSize = "16.0sp",
                        fontWeight = 400,
                        fontFamily = "serif",
                      ),
                  ),
                ),
            ),
          )
        val resolver = FigmaFontResolver { family, weight, italic ->
          if (family == "Noto Serif" && weight == 400 && !italic) byteArrayOf(7, 7, 7) else null
        }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
          fontResolver = resolver,
        )

        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("font-family:'Noto Serif'"), "embeds a concrete serif face")
        assertTrue(svg.contains("""font-family="Noto Serif""""), "text names the embedded serif")
        assertFalse(svg.contains("'Roboto'"), "serif must not collapse to the Roboto sans default")
      }

      test("write svg vector only keeps serif generic for the viewer") {
        // Without embedding, a serif specimen keeps `font-family="serif"` so the viewer renders a
        // real
        // serif — the previous default swallowed it into `sans-serif`.
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "Hi",
                    typography =
                      ComposeSemanticsTypography(fontSize = "16.0sp", fontFamily = "serif"),
                  ),
                ),
            ),
          )
        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
        )
        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertFalse(svg.contains("@font-face"), "vector-only, no embedding")
        assertTrue(svg.contains("""font-family="serif""""), "keeps the serif generic")
      }

      test("write svg treats a default family sentinel capture as the default face") {
        // Issue #3209: a payload baked before the capture-side fix carries the `FontFamily.Default`
        // sentinel as if it were a family. The export must resolve it to the default face — embed
        // Roboto and name the `<text>` by it — not emit the sentinel verbatim (which resolved
        // nowhere
        // and was saved only by the appended `, sans-serif`) nor ask the resolver for the
        // camel-split
        // "Font Family.Default".
        val requested = mutableListOf<String>()
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "Morning run",
                    typography =
                      ComposeSemanticsTypography(
                        fontSize = "16.0sp",
                        fontWeight = 400,
                        fontFamily = "FontFamily.Default",
                      ),
                  ),
                ),
            ),
          )
        val resolver = FigmaFontResolver { family, weight, italic ->
          requested += family
          if (family == "Roboto" && weight == 400 && !italic) byteArrayOf(9, 9, 9) else null
        }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
          fontResolver = resolver,
        )

        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertEquals(listOf("Roboto"), requested, "resolver asked for the default face")
        assertTrue(svg.contains("font-family:'Roboto'"), "embeds the default Material family")
        assertTrue(svg.contains("""font-family="Roboto""""), "text names the embedded default")
        assertFalse(svg.contains("FontFamily.Default"), "the sentinel never reaches the SVG")
      }

      test("write svg vector only maps the default family sentinel to the sans default") {
        // Same sentinel, no resolver: the vector-only export emits the plain sans default rather
        // than
        // `font-family="FontFamily.Default, sans-serif"`.
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "Morning run",
                    typography =
                      ComposeSemanticsTypography(
                        fontSize = "16.0sp",
                        fontFamily = "FontFamily.Default",
                      ),
                  ),
                ),
            ),
          )
        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
        )
        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertFalse(svg.contains("FontFamily.Default"), "the sentinel never reaches the SVG")
        assertTrue(svg.contains("""font-family="sans-serif""""), "plain sans default")
      }

      test("write svg embeds the actual font file the render loaded") {
        // The capture records the *path* of the font the render loaded (a downloaded/bundled/custom
        // face). The export must embed that file's bytes directly — no name-based Google fetch —
        // and
        // name the `<text>` by the font's family so it matches the `@font-face`.
        val fontFile = File(dir, "MyFont.ttf").apply { writeBytes(byteArrayOf(10, 20, 30)) }
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "Hi",
                    typography =
                      ComposeSemanticsTypography(
                        fontSize = "16.0sp",
                        fontFamily = fontFile.absolutePath,
                      ),
                  ),
                ),
            ),
          )
        // Resolver returns nothing — the file path must NOT go through the Google fetch.
        val resolver = FigmaFontResolver { _, _, _ -> null }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
          fontResolver = resolver,
        )

        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("format('truetype')"), "embeds a truetype @font-face")
        assertTrue(
          svg.contains("data:font/ttf;base64,ChQe"),
          "uses the ttf mime + the file's bytes",
        )
        // Garbage bytes → AWT can't read a family, so we fall back to the file stem, and the text
        // names
        // it so it matches the embedded face.
        assertTrue(
          svg.contains("font-family:'MyFont'"),
          "face named by the font (stem fallback here)",
        )
        assertTrue(svg.contains("""font-family="MyFont""""), "text uses the embedded family")
      }

      test("write svg embeds an android resource font recovered by the render") {
        // Issue #2886. An Android resource-backed family
        // (`FontFamily(Font(R.font.montserrat_regular,
        // …))`) reaches the capture as the bare `res/font/<resId>` handle — a numeric id that names
        // nothing a browser or Figma can resolve, and that used to be emitted verbatim as the CSS
        // family with no matching `@font-face`, so text silently fell back to sans-serif and its
        // glyph
        // widths / line wrapping / ellipsis positions drifted from the PNG. The render side now
        // extracts the resource's bytes and publishes the file here; the export must embed *that*
        // file
        // and name the `<text>` after it, never after the id.
        val fontFile =
          File(dir, "Montserrat-Regular.ttf").apply { writeBytes(byteArrayOf(10, 20, 30)) }
        val identity = FigmaResourceFonts.identityFor(2131230721)
        FigmaResourceFonts.register(identity, fontFile.absolutePath)
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "Hi",
                    typography =
                      ComposeSemanticsTypography(fontSize = "16.0sp", fontFamily = identity),
                  ),
                ),
            ),
          )
        // The resolver returns nothing: a recovered resource face must never take the Google fetch.
        val resolver = FigmaFontResolver { _, _, _ -> null }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
          fontResolver = resolver,
        )

        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("format('truetype')"), "embeds the recovered resource face")
        assertTrue(svg.contains("data:font/ttf;base64,ChQe"), "uses the resource's own bytes")
        assertTrue(svg.contains("font-family:'Montserrat-Regular'"), "the face is named")
        assertTrue(
          svg.contains("""font-family="Montserrat-Regular"""),
          "the text names the embedded family",
        )
        assertFalse(svg.contains("2131230721"), "the numeric resource id must never reach the SVG")
      }

      test("write svg embeds the downloadable face the render resolved rather than refetching it") {
        // Issue #2906. A downloadable `Font(GoogleFont("Lato"), …)` reaches the capture as the bare
        // family name. The export used to hand that to the Google-Fonts WOFF2 resolver — a second
        // network round-trip, independent of the TTF the render had already resolved — so a catalog
        // whose font cache was warm but whose egress was closed produced an SVG with NO
        // `@font-face`
        // while its PNG carried the real face. The render now publishes the resolved file and the
        // export embeds those exact bytes, with no resolver involvement at all.
        val lato = File(dir, "lato-600.ttf").apply { writeBytes(byteArrayOf(11, 22, 33)) }
        FigmaResourceFonts.register("Lato", 600, false, lato.absolutePath)
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "AVE TIME IN BED",
                    typography =
                      ComposeSemanticsTypography(
                        fontSize = "16.0sp",
                        fontWeight = 600,
                        fontFamily = "Lato",
                      ),
                  ),
                ),
            ),
          )
        // The resolver must never be consulted for a face the render already resolved.
        val resolver = FigmaFontResolver { _, _, _ -> error("must not re-fetch a resolved face") }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
          fontResolver = resolver,
        )

        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("format('truetype')"), "embeds the resolved face")
        assertTrue(svg.contains("data:font/ttf;base64,CxYh"), "uses the render's own bytes")
        assertTrue(svg.contains("""font-family="lato-600"""), "text names the embedded family")
      }

      test("a family registration is scoped to its weight") {
        // One family spans several files: Lato 400 and Lato 600 have different metrics. A
        // bare-family
        // registration would hand whichever resolved last to every weight, so the registry is
        // weight/style-qualified and a lookup for an unregistered weight must miss rather than
        // reuse.
        val lato600 = File(dir, "lato-600.ttf").apply { writeBytes(byteArrayOf(1)) }
        FigmaResourceFonts.register("Lato", 600, false, lato600.absolutePath)

        assertEquals(lato600.absolutePath, FigmaResourceFonts.pathFor("Lato", 600, false))
        assertEquals(null, FigmaResourceFonts.pathFor("Lato", 400, false))
        assertEquals(null, FigmaResourceFonts.pathFor("Lato", 600, true))
        // The face-agnostic form still resolves for a per-face identity like `res/font/<resId>`.
        FigmaResourceFonts.register("res/font/42", lato600.absolutePath)
        assertEquals(lato600.absolutePath, FigmaResourceFonts.pathFor("res/font/42", 700, false))
      }

      test("write svg skips ttc collections rather than embed them as truetype") {
        // A `.ttc` collection can't be embedded as a bare `format('truetype')` src (it needs
        // `format('collection')` + a face selection we don't emit), so the file path is not treated
        // as
        // an embeddable font — it falls through to the name path (which here resolves nothing).
        val ttc = File(dir, "SomeCollection.ttc").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val semantics =
          ComposeSemanticsPayload(
            ComposeSemanticsNode(
              nodeId = "root",
              boundsInRoot = "0,0,200,100",
              children =
                listOf(
                  ComposeSemanticsNode(
                    nodeId = "Text",
                    boundsInRoot = "8,8,192,40",
                    text = "Hi",
                    typography =
                      ComposeSemanticsTypography(
                        fontSize = "16.0sp",
                        fontFamily = ttc.absolutePath,
                      ),
                  ),
                ),
            ),
          )
        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
          semantics = semantics,
          fontResolver = FigmaFontResolver { _, _, _ -> null },
        )
        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertFalse(svg.contains("@font-face"), "a .ttc must not be embedded as truetype")
      }

      test("write svg without resolver stays vector only") {
        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "p",
          layout = LayoutInspectorPayload(textNode()),
        )
        val svg = dir.resolve("p").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertFalse(svg.contains("@font-face"))
        assertTrue(svg.contains("""font-family="sans-serif""""))
      }
    }
}

private fun textNode() =
  LayoutInspectorNode(
    nodeId = "Screen",
    component = "Screen",
    bounds = LayoutInspectorBounds(0, 0, 200, 100),
    size = LayoutInspectorSize(200, 100),
    children =
      listOf(
        LayoutInspectorNode(
          nodeId = "Text",
          component = "Text",
          bounds = LayoutInspectorBounds(8, 8, 192, 40),
          size = LayoutInspectorSize(184, 32),
        ),
      ),
  )
