package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsNode
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsPayload
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTextSpan
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTypography
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorBounds
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorNode
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorPayload
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorSize
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The export must tell two identical-looking situations apart:
 * - a preview that genuinely uses the platform default (no captured family, nothing branded drawn)
 *   — which correctly exports as the Material default, quietly;
 * - a preview whose branded family was lost somewhere between the render and the capture — which
 *   used to export as the Material default *too*, and is how a whole sticker sheet shipped in the
 *   wrong typeface without anyone noticing.
 *
 * The render's own record of what it drew ([FigmaSvgRenderedFonts]) is the only thing separating
 * them, so these tests drive that directly.
 */
val FigmaSvgTofuFallbackTest by testSuite {
  testFixture {
    object {
        val tempFolder: File = createTempDirectory().toFile()

        val dir
          get() = tempFolder

        fun reset() = FigmaSvgRenderedFonts.begin()

        fun cleanup() = FigmaSvgRenderedFonts.begin()

        fun writeSvg(previewId: String): String {
          ComposeFigmaSvgDataProducer.writeSvg(
            rootDir = dir,
            previewId = previewId,
            layout = layout(),
            semantics = payload(),
          )
          return dir.resolve(previewId).resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        }

        fun warnings(previewId: String) =
          dir.resolve(previewId).resolve(ComposeFigmaSvgDataProducer.FILE_FONT_WARNINGS)
      }
      .apply { reset() }
  }
    .closeWith {
      cleanup()
      tempFolder.deleteRecursively()
    }
    .asContextForEach {
      test("text whose rendered family the export cannot name is exported as boxes") {
        // The render drew Orbitron; the capture lost it, so the export has nothing to name.
        FigmaSvgRenderedFonts.record("Orbitron")

        val svg = writeSvg("lost-family")

        assertTrue(svg.contains(TofuFont.FAMILY), "must name the tofu family")
        assertTrue(svg.contains("@font-face"), "must embed the tofu face")
        assertFalse(
          svg.contains("font-family=\"${ComposeFigmaSvgDataProducer.DEFAULT_EMBED_FAMILY}"),
          "must not silently substitute the Material default",
        )
      }

      test("the degraded export records which face it could not reproduce") {
        FigmaSvgRenderedFonts.record("Orbitron")

        writeSvg("lost-family")

        val sidecar = warnings("lost-family")
        assertTrue(sidecar.exists(), "a degraded export must leave a warning")
        val json = sidecar.readText()
        assertTrue(json.contains("Orbitron"), "must name the unreproducible face, got $json")
        assertTrue(json.contains(TofuFont.FAMILY), "must say what it substituted, got $json")
      }

      test("an export that draws no text does not degrade") {
        // The render drew a face the recorder tracks, but this preview emits no glyphs at all — the
        // shape `ScreenEdgeButton` exports (yschimke/wear-m3-catalog#401). There is no visible text
        // to
        // put in the wrong typeface, so there is nothing to warn about and nothing to box:
        // degrading
        // here fails `bundle pack` over a picture that contains no text.
        FigmaSvgRenderedFonts.record("Roboto Flex")

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "textless",
          layout = layout(),
          semantics =
            ComposeSemanticsPayload(
              ComposeSemanticsNode(nodeId = "root", boundsInRoot = "0,0,200,100"),
            ),
        )

        val svg = dir.resolve("textless").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertFalse(svg.contains(TofuFont.FAMILY), "a textless export has nothing to box")
        assertFalse(warnings("textless").exists(), "and nothing to warn about")
      }

      test("a preview that legitimately uses the platform default stays quiet") {
        // Nothing branded was drawn, so an absent captured family is the truth, not a defect.
        val svg = writeSvg("stock-material")

        assertFalse(svg.contains(TofuFont.FAMILY), "must not tofu ordinary default-font text")
        assertFalse(warnings("stock-material").exists(), "must not warn")
      }

      test("a face the export does name does not trigger the fallback") {
        FigmaSvgRenderedFonts.record("Orbitron")

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "named",
          layout = layout(),
          semantics = payload(family = "Orbitron"),
        )

        val svg = dir.resolve("named").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("Orbitron"), "the real family must survive")
        assertFalse(svg.contains(TofuFont.FAMILY), "nothing was lost, so no boxes")
        assertFalse(warnings("named").exists(), "nothing was lost, so no warning")
      }

      test("annotated base and explicit span families are both named without tofu") {
        FigmaSvgRenderedFonts.record("Karla")
        FigmaSvgRenderedFonts.record("monospace")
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
                    text = "body code",
                    typography =
                      ComposeSemanticsTypography(
                        fontSize = "16.0sp",
                        fontFamily = "Karla",
                        spans =
                          listOf(
                            ComposeSemanticsTextSpan(
                              start = 0,
                              end = 5,
                              fontSize = "16.0sp",
                              fontFamily = "Karla",
                              fontWeight = 400,
                            ),
                            ComposeSemanticsTextSpan(
                              start = 5,
                              end = 9,
                              fontSize = "12.0sp",
                              fontFamily = "monospace",
                              fontWeight = 400,
                            ),
                          ),
                      ),
                  ),
                ),
            ),
          )

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "annotated",
          layout = layout(),
          semantics = semantics,
        )

        val svg = dir.resolve("annotated").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("""font-family="Karla, sans-serif""""))
        assertTrue(svg.contains("""font-family="monospace""""))
        assertFalse(
          svg.contains(TofuFont.FAMILY),
          "known annotated faces must not poison the whole node",
        )
        assertFalse(warnings("annotated").exists(), "known annotated faces must not warn")
      }

      test("the cross-check ignores case so the two naming routes agree") {
        // A family reaches the recorder as a declared GoogleFont name and the export as a name read
        // out
        // of font bytes; casing between those is not guaranteed to match.
        FigmaSvgRenderedFonts.record("orbitron")

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "case",
          layout = layout(),
          semantics = payload(family = "Orbitron"),
        )

        assertFalse(
          dir
            .resolve("case")
            .resolve(ComposeFigmaSvgDataProducer.FILE_SVG)
            .readText()
            .contains(TofuFont.FAMILY),
          "a case difference must not read as a lost family",
        )
      }

      test("a family-less run is named the one family the render recorded") {
        // The `remote-m3` shape: the document declares `google:Roboto Flex`, the embedded player
        // resolves it to a file, the capture cannot name that file's face — and the export used to
        // fill the gap with its own hardcoded default, then box the document for disagreeing with
        // the
        // record it had in hand all along.
        FigmaSvgRenderedFonts.record("Roboto Flex")
        val resolver = FigmaFontResolver { family, weight, italic ->
          if (family == "Roboto Flex" && weight == 500 && !italic) byteArrayOf(1, 2, 3) else null
        }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "recorded-default",
          layout = layout(),
          semantics = payload(),
          fontResolver = resolver,
        )

        val svg =
          dir.resolve("recorded-default").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains("Roboto Flex"), "the recorded face must be named, got:\n$svg")
        assertFalse(svg.contains(TofuFont.FAMILY), "nothing was lost, so no boxes")
        assertFalse(
          svg.contains("font-family=\"${ComposeFigmaSvgDataProducer.DEFAULT_EMBED_FAMILY},"),
          "the hardcoded default must not stand in for a face the render named",
        )
        assertFalse(warnings("recorded-default").exists(), "nothing was lost, so no warning")
      }

      test("two recorded families leave a family-less run to the guard") {
        // Ambiguous by construction: some run drew Karla and some drew Orbitron, and a node
        // carrying
        // no family cannot say which. Guessing either would be the original defect with a new
        // default,
        // so the export must keep boxing rather than pick.
        FigmaSvgRenderedFonts.record("Karla")
        FigmaSvgRenderedFonts.record("Orbitron")
        val resolver = FigmaFontResolver { _, _, _ -> byteArrayOf(1, 2, 3) }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "ambiguous",
          layout = layout(),
          semantics = payload(),
          fontResolver = resolver,
        )

        val svg = dir.resolve("ambiguous").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains(TofuFont.FAMILY), "an unresolvable family-less run must still box")
        assertTrue(warnings("ambiguous").exists(), "and must still say what it lost")
      }

      test("a recorded face the resolver cannot supply still boxes") {
        // Naming a face the SVG carries no `@font-face` for is the wrong-and-plausible failure the
        // guard exists to prevent, so the default only applies when the face can actually be
        // embedded.
        FigmaSvgRenderedFonts.record("Orbitron")
        val resolver = FigmaFontResolver { _, _, _ -> null }

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "unembeddable",
          layout = layout(),
          semantics = payload(),
          fontResolver = resolver,
        )

        val svg =
          dir.resolve("unembeddable").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertTrue(svg.contains(TofuFont.FAMILY), "a face that cannot be embedded must still box")
      }

      test("an unused resolved face does not degrade visible text whose own face is embedded") {
        val face = dir.resolve("roboto-flex.ttf")
        face.writeBytes(
          requireNotNull(object {}.javaClass.getResourceAsStream("/fonts/roboto-flex-latin.ttf"))
            .use {
              it.readBytes()
            },
        )
        FigmaSvgRenderedFonts.record("Roboto Flex")
        FigmaSvgRenderedFonts.record(
          "Space Grotesk",
        ) // an offscreen section or invisible spacing Text
        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "unused-face",
          layout = layout(),
          semantics = payload(family = face.absolutePath),
          fontResolver = FigmaFontResolver { _, _, _ -> null },
        )
        val svg =
          dir.resolve("unused-face").resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        System.getProperty("fontAuditEvidenceFile")?.let {
          java.io.File(it).apply {
            parentFile.mkdirs()
            writeText(svg)
          }
        }
        assertTrue(svg.contains("Roboto Flex"), "the visible face is still embedded")
        assertFalse(
          svg.contains(TofuFont.FAMILY),
          "resolving a face outside the emitted text must not box the visible text",
        )
        assertFalse(
          warnings("unused-face").exists(),
          "the unused face is not a publication failure",
        )
      }

      test("an unknown explicit font identity still degrades even when another face is named") {
        FigmaSvgRenderedFonts.record("Orbitron")
        FigmaSvgRenderedFonts.record("Space Grotesk")
        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "lost-identity",
          layout = layout(),
          semantics = payload(family = "/missing/font.ttf"),
        )
        assertTrue(warnings("lost-identity").exists())
      }

      test("a named paragraph with an unresolved visible span still degrades") {
        FigmaSvgRenderedFonts.record("Orbitron")
        FigmaSvgRenderedFonts.record("Space Grotesk")
        val captured = payload(family = "Orbitron")
        val text = captured.root.children.single()
        val mixed =
          captured.copy(
            root =
              captured.root.copy(
                children =
                  listOf(
                    text.copy(
                      typography =
                        text.typography!!.copy(
                          spans =
                            listOf(
                              ComposeSemanticsTextSpan(start = 0, end = 4, fontFamily = "Orbitron"),
                              ComposeSemanticsTextSpan(
                                start = 4,
                                end = 8,
                                fontFamily = "/missing/font.ttf",
                              ),
                            ),
                        ),
                    ),
                  ),
              ),
          )
        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "lost-span",
          layout = layout(),
          semantics = mixed,
        )
        assertTrue(warnings("lost-span").exists(), "a visible unresolved span must still warn")
      }

      test("an uncovered family-less text range keeps the global audit") {
        FigmaSvgRenderedFonts.record("Orbitron")
        FigmaSvgRenderedFonts.record("Space Grotesk")
        val captured = payload()
        val text = captured.root.children.single()
        val mixed =
          captured.copy(
            root =
              captured.root.copy(
                children =
                  listOf(
                    text.copy(
                      typography =
                        text.typography!!.copy(
                          spans =
                            listOf(
                              ComposeSemanticsTextSpan(start = 0, end = 4, fontFamily = "Orbitron"),
                            ),
                        ),
                    ),
                  ),
              ),
          )
        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = dir,
          previewId = "lost-gap",
          layout = layout(),
          semantics = mixed,
        )
        assertTrue(warnings("lost-gap").exists(), "the uncovered range still has no named face")
      }
    }
}

/** A one-text tree whose typography carries no family — the shape a lost family produces. */
private fun payload(family: String? = null) =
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
                fontFamily = family,
              ),
          ),
        ),
    ),
  )

/** Mirrors `FigmaFontEmbedTest.textNode()` — a Screen wrapping one Text at the same bounds. */
private fun layout() =
  LayoutInspectorPayload(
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
    ),
  )
