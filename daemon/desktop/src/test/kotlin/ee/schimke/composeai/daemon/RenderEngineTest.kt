package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * B-desktop.1.4 verification — exercises the real Compose Desktop render body.
 *
 * Two tests:
 * * **redSquareRendersToValidPng** — submit one render through a [DesktopHost] backed by a real
 *   [RenderEngine]; assert the PNG file exists, decodes, and is mostly red. Mirrors the "is this
 *   mostly red?" assertion pattern from `samples/android/.../ScrollPreviewPixelTest.kt`.
 * * **tenSequentialRendersExposeWarmRuntime** — log per-render wall-clock for 10 sequential renders
 *   so we can see whether the warm-runtime amortisation is working (first render pays JIT warmup;
 *   subsequent renders should be faster). The test only fails if a render itself fails — the timing
 *   data is for the agent to report back, not a CI assertion.
 *
 * Pixel-diff helper is inlined here rather than imported from `:daemon:harness`'s `PixelDiff` to
 * avoid a circular dep (`:daemon:desktop` ← `:daemon:harness` would invert the dependency graph the
 * harness was built around). v2 reconciles by hoisting `PixelDiff` into a shared utilities module
 * if a third call-site needs it.
 */
val RenderEngineTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      fun assertFidelityScored(
        functionName: String,
        widthPx: Int,
        heightPx: Int,
        baseName: String,
      ) {
        System.setProperty("composeai.figma.fidelity", "true")
        val outputDir = tempFolder.resolve("renders-$baseName").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-$baseName").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          host.submit(
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "$functionName",
                    widthPx = widthPx,
                    heightPx = heightPx,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "$baseName",
                  ),
                ),
            ),
            timeoutMs = 60_000,
          )

          val previewDir = File(dataDir, baseName)
          val composite = File(previewDir, FigmaSvgFidelity.FILE_COMPOSITE)
          val scoreFile = File(previewDir, FigmaSvgFidelity.FILE_SCORE)
          assertTrue(
            composite.exists(),
            "fidelity composite must be produced: ${composite.absolutePath}",
          )
          assertTrue(
            scoreFile.exists(),
            "fidelity score sidecar must be produced: ${scoreFile.absolutePath}",
          )

          val scoreJson = scoreFile.readText()
          val score = Regex("\"score\":([0-9.]+)").find(scoreJson)?.groupValues?.get(1)?.toDouble()
          assertNotNull(score, "score must parse: $scoreJson")
          assertTrue(
            score!! > 0.0 && score <= 1.0,
            "score must be a real fraction in (0,1], was $score",
          )
        } finally {
          host.shutdown()
          System.clearProperty("composeai.figma.fidelity")
        }
      }
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("render result carries the encoded frame not just its path") {
        val outputDir = tempFolder.resolve("renders").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val request =
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "RedSquare",
                    widthPx = 64,
                    heightPx = 64,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "carried-bytes",
                  ),
                ),
            )
          val result = host.submit(request, timeoutMs = 60_000)

          val pngFile = File(result.artifact.pathOrNull()!!)
          val onDisk = pngFile.readBytes()
          assertTrue(onDisk.isNotEmpty(), "the engine must hand back the encoded frame")
          assertContentEquals(
            onDisk,
            result.artifact?.bytes,
            "the carried bytes must be the same frame that was written to disk",
          )

          // The point of carrying them: `bytesOrNull` answers from memory, so the live-frame lane
          // stops re-reading the PNG the engine wrote moments earlier. Deleting the file is how the
          // test tells "answered from memory" apart from "read it back off disk again" — the old
          // `pngPath` string could not have survived this.
          assertTrue(pngFile.delete(), "precondition: the render wrote a file")
          assertContentEquals(
            onDisk,
            result.artifact.bytesOrNull(),
            "bytesOrNull must answer from the carried bytes without touching the filesystem",
          )
        } finally {
          host.shutdown()
        }
      }

      test("red square renders to valid png") {
        val outputDir = tempFolder.resolve("renders").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val request =
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "RedSquare",
                    widthPx = 64,
                    heightPx = 64,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "red-square",
                  ),
                ),
            )
          val result = host.submit(request, timeoutMs = 60_000)

          // pngPath populated and the file actually exists.
          assertNotNull(
            result.artifact.pathOrNull(),
            "pngPath must be populated by the real render body",
          )
          val pngFile = File(result.artifact.pathOrNull()!!)
          assertTrue(pngFile.exists(), "rendered PNG must exist on disk: ${pngFile.absolutePath}")
          assertTrue(pngFile.length() > 0, "rendered PNG must be non-empty")

          // tookMs metric is populated.
          val metrics = result.metrics
          assertNotNull(metrics, "metrics must be populated")
          assertTrue(metrics!!.containsKey("tookMs"), "metrics must contain tookMs")
          assertTrue(
            metrics["tookMs"]!! in 0..60_000,
            "tookMs should be a sane wall-clock value (was ${metrics["tookMs"]})",
          )

          // PNG decodes and is mostly red. Use a wide channel tolerance because Compose's @Preview
          // surface composition + Skia's PNG encoder can introduce a few LSB of channel drift; the
          // assertion is "the rendered fill is the colour we asked for", not a pixel-perfect
          // compare.
          val bytes = pngFile.readBytes()
          val img = ByteArrayInputStream(bytes).use { ImageIO.read(it) }
          assertNotNull(img, "PNG must decode via javax.imageio")
          assertEquals(64, img!!.width)
          assertEquals(64, img.height)
          val expectedRgb = 0xEF5350
          val matchPct = pixelMatchPct(img, expectedRgb, perChannelTolerance = 8)
          assertTrue(
            matchPct >= 0.95,
            "expected ≥ 95% of pixels close to #EF5350; got ${"%.2f".format(matchPct * 100)}%",
          )
        } finally {
          host.shutdown()
        }
        assertFalse(
          host.renderThreadInterrupted,
          "render thread must not observe an InterruptedException",
        )
      }

      test("render also produces semantics artifacts") {
        // End-to-end: a real desktop render must drop the always-on `compose/semantics` JSON
        // sidecar
        // AND the `compose/semantics-wireframe` artefacts (SVG + baked PNG) into the data dir,
        // keyed by
        // the preview id, alongside the PNG. The plain JSON sidecar (compose-semantics.json) is
        // what
        // `bundle pack --with-semantics` and design-parity read — the desktop backend previously
        // wrote
        // only the wireframe and omitted it, so semantics never reached the bundle (issue #1885
        // follow-up).
        val outputDir = tempFolder.resolve("renders-wireframe").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-wireframe").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val request =
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "RedSquare",
                    widthPx = 64,
                    heightPx = 64,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "wireframe-red",
                  ),
                ),
            )
          host.submit(request, timeoutMs = 60_000)

          val previewDir = File(dataDir, "wireframe-red")
          val semantics = File(previewDir, "compose-semantics.json")
          assertTrue(
            semantics.exists(),
            "compose-semantics.json sidecar must be produced: ${semantics.absolutePath}",
          )
          assertTrue(
            semantics.readText().contains("\"root\""),
            "compose-semantics.json must carry a node tree",
          )
          val svg = File(previewDir, "compose-semantics-wireframe.svg")
          val png = File(previewDir, "compose-semantics-wireframe.png")
          assertTrue(svg.exists(), "wireframe SVG must be produced: ${svg.absolutePath}")
          assertTrue(svg.readText().trimStart().startsWith("<svg"), "wireframe SVG must be valid")
          assertTrue(png.exists(), "wireframe PNG must be produced: ${png.absolutePath}")
          assertTrue(png.length() > 0, "wireframe PNG must be non-empty")
          // The layered `compose/figma-svg` export rides the same captured trees as the wireframe.
          val figma = File(previewDir, "compose-figma.svg")
          assertTrue(figma.exists(), "figma layered SVG must be produced: ${figma.absolutePath}")
          val figmaSvg = figma.readText()
          assertTrue(figmaSvg.trimStart().startsWith("<svg"), "figma SVG must be valid")
          // The export is layered: at least the root composable is emitted as a named `<g id=…>`
          // group.
          assertTrue(figmaSvg.contains("<g id="), "figma SVG must carry named layer groups")
        } finally {
          host.shutdown()
        }
      }

      test("figma svg variants with one preview id remain isolated") {
        val outputDir = tempFolder.resolve("renders-figma-variants").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-figma-variants").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val baseSpec =
            RenderSpec(
              previewId = "dark-aware",
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "DarkAwareSquare",
              widthPx = 48,
              heightPx = 48,
              density = 1.0f,
              showBackground = false,
            )
          val lightResult =
            host.submit(
              RenderRequest.Render(
                target =
                  RenderTarget.Spec(
                    baseSpec.copy(
                      uiMode = RenderSpec.SpecUiMode.LIGHT,
                      outputBaseName = "dark-aware-light",
                    ),
                  ),
              ),
              timeoutMs = 60_000,
            )
          val darkResult =
            host.submit(
              RenderRequest.Render(
                target =
                  RenderTarget.Spec(
                    baseSpec.copy(
                      uiMode = RenderSpec.SpecUiMode.DARK,
                      outputBaseName = "dark-aware-dark",
                    ),
                  ),
              ),
              timeoutMs = 60_000,
            )

          assertEquals("dark-aware-light", lightResult.outputBaseName)
          assertEquals("dark-aware-dark", darkResult.outputBaseName)
          val lightFile = dataDir.resolve("dark-aware-light/compose-figma.svg")
          val darkFile = dataDir.resolve("dark-aware-dark/compose-figma.svg")
          assertTrue(
            lightFile.exists(),
            "light variant SVG must be produced: ${lightFile.absolutePath}",
          )
          assertTrue(
            darkFile.exists(),
            "dark variant SVG must be produced: ${darkFile.absolutePath}",
          )
          val lightSvg = lightFile.readText()
          val darkSvg = darkFile.readText()
          assertTrue(lightSvg.contains("fill=\"#FFFFFF\""), "light SVG must carry the light render")
          assertTrue(darkSvg.contains("fill=\"#000000\""), "dark SVG must carry the dark render")
          assertNotEquals(lightSvg, darkSvg, "desktop variants must not replay one captured tree")
        } finally {
          host.shutdown()
        }
      }

      test("figma svg export rasters opaque image") {
        // End-to-end hybrid export: a real render of a screen containing an opaque `Image` must
        // emit
        // the
        // Image as an `<image>` layer in `compose-figma.svg` AND crop the referenced
        // background-free
        // raster out of the captured frame into `figma-raster/` — so the SVG never dangles a
        // reference
        // (the reason the hybrid was previously opt-in). The crop must land on the Image's pixels
        // (green)
        // rather than the surrounding screen (red), proving the node bounds map onto the frame 1:1.
        val outputDir = tempFolder.resolve("renders-figma-raster").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-figma-raster").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val request =
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "OpaqueImageSquare",
                    widthPx = 64,
                    heightPx = 64,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "figma-raster",
                  ),
                ),
            )
          host.submit(request, timeoutMs = 60_000)

          val previewDir = File(dataDir, "figma-raster")
          val figma = File(previewDir, "compose-figma.svg")
          assertTrue(figma.exists(), "figma layered SVG must be produced: ${figma.absolutePath}")
          val figmaSvg = figma.readText()
          assertTrue(
            figmaSvg.contains("<image "),
            "figma SVG must emit the opaque Image as an <image> layer",
          )
          assertTrue(
            figmaSvg.contains("""href="figma-raster/"""),
            "figma SVG must reference a figma-raster PNG",
          )

          val rasterDir = File(previewDir, "figma-raster")
          val pngs = rasterDir.listFiles { f -> f.extension == "png" }?.toList().orEmpty()
          assertTrue(pngs.isNotEmpty(), "hybrid export must write the referenced raster PNG(s)")
          // The cropped raster must carry the Image's pixels (green), not the red screen behind it.
          val cropped = javax.imageio.ImageIO.read(pngs.first())
          assertNotNull(cropped, "raster PNG must decode")
          val center = java.awt.Color(cropped.getRGB(cropped.width / 2, cropped.height / 2))
          assertTrue(
            center.green > center.red && center.green > center.blue,
            "raster crop must land on the Image (green-dominant), got $center",
          )
        } finally {
          host.shutdown()
        }
      }

      test("figma svg export rounds raw pixel corner") {
        // End-to-end raw-pixel corner: a real render of a box clipped with
        // `RoundedCornerShape(20f)`
        // (a PxCornerSize, which the dp `cornerRadius` token can't express) must export a *rounded*
        // rect, not a sharp one. Exercises the whole chain —
        // ModifierTokenResolver.cornerRadiusPxWire
        // reflecting the PxCornerSize → the `cornerRadiusPx` token → FigmaSvgModel → the rounded
        // SVG.
        val outputDir = tempFolder.resolve("renders-px-corner").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-px-corner").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val request =
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "PxCornerSquare",
                    widthPx = 100,
                    heightPx = 100,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "px-corner",
                  ),
                ),
            )
          host.submit(request, timeoutMs = 60_000)

          val figma = File(File(dataDir, "px-corner"), "compose-figma.svg")
          assertTrue(figma.exists(), "figma layered SVG must be produced: ${figma.absolutePath}")
          val figmaSvg = figma.readText()
          // The 20px corner is uniform, so the renderer emits a rounded `<rect rx ry>` — its
          // presence
          // proves the raw-px corner survived instead of dropping to a sharp rectangle.
          assertTrue(
            figmaSvg.contains("""rx="20""""),
            "figma SVG must round the RoundedCornerShape(20f) corner (rx=20), got:\n$figmaSvg",
          )
        } finally {
          host.shutdown()
        }
      }

      test("figma svg export unwraps animated morph shape") {
        // End-to-end Wear-M3 button corner: a real render of a box filled through an
        // `AnimatedMorphShape`-shaped wrapper must export the wrapper's *resting* corner, not a
        // sharp
        // rect. Exercises the whole chain — ModifierTokenResolver.effectiveCornerShape unwrapping
        // the
        // resting `shape` field → the dp `cornerRadius` token → FigmaSvgModel → the rounded SVG.
        //
        // This is the Horologist `VolumeScreen` bug (issue #3254): `Stepper` always routes its
        // increase/decrease buttons through `animateButtonShape`, so the volume buttons were always
        // wrapped, always missed every corner path, and always exported as blue squares painted
        // over
        // their correctly-rounded raster.
        val outputDir = tempFolder.resolve("renders-morph-corner").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-morph-corner").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          host.submit(
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "AnimatedMorphShapeButton",
                    widthPx = 200,
                    heightPx = 200,
                    density = 2.0f,
                    showBackground = true,
                    outputBaseName = "morph-corner",
                  ),
                ),
            ),
            timeoutMs = 60_000,
          )

          val figma = File(File(dataDir, "morph-corner"), "compose-figma.svg")
          assertTrue(figma.exists(), "figma layered SVG must be produced: ${figma.absolutePath}")
          val figmaSvg = figma.readText()
          // The resting shape is a full pill on a 120×96px box → a uniform 48px corner.
          assertTrue(
            figmaSvg.contains("""rx="48""""),
            "figma SVG must round the wrapped resting corner (rx=48), got:\n$figmaSvg",
          )
          // And it must stay an editable rounded rect rather than degrading to the sampled polyline
          // fallback — that path is only for shapes no corner can describe.
          assertFalse(
            figmaSvg.contains("<path d=\"M0.5,0"),
            "a resolvable corner must not fall through to the outline sampler, got:\n$figmaSvg",
          )
        } finally {
          host.shutdown()
        }
      }

      test("figma svg export vectorises unreducible shape") {
        // The general guard behind the unwrap above: a shape that reduces to no corners at all must
        // export its actual sampled outline, not a sharp rectangle standing in for geometry the
        // exporter never established (issue #3254). The fixture's shape is a triangle, so the apex
        // point (half width, top) has to appear in the emitted path.
        val outputDir = tempFolder.resolve("renders-generic-outline").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-generic-outline").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          host.submit(
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "GenericOutlineTriangle",
                    widthPx = 200,
                    heightPx = 200,
                    density = 2.0f,
                    showBackground = true,
                    outputBaseName = "generic-outline",
                  ),
                ),
            ),
            timeoutMs = 60_000,
          )

          val figma = File(File(dataDir, "generic-outline"), "compose-figma.svg")
          assertTrue(figma.exists(), "figma layered SVG must be produced: ${figma.absolutePath}")
          val figmaSvg = figma.readText()
          // The 120×96 box is centred on the 200×200 canvas, so the triangle spans x 40..160, y
          // 52..148
          // with its apex at x=100. A `<path>` carrying that apex proves the real outline survived.
          val path =
            Regex("""<path d="(M[^"]+)"[^>]*fill="#04409F"""").find(figmaSvg)?.groupValues?.get(1)
          assertNotNull(path, "an unreducible shape must export as a sampled path, got:\n$figmaSvg")
          assertTrue(path!!.endsWith("Z"), "the outline must be closed, got: $path")
          val points =
            path.removeSuffix(" Z").split(" ").mapNotNull { token ->
              token.drop(1).split(",").let { xy ->
                if (xy.size == 2)
                  (xy[0].toDoubleOrNull() ?: return@mapNotNull null) to
                    (xy[1].toDoubleOrNull() ?: return@mapNotNull null)
                else null
              }
            }
          assertTrue(points.size > 8, "expected a sampled polyline, got: $path")
          assertTrue(
            points.any { (x, y) ->
              kotlin.math.abs(x - 100.0) < 2.0 && kotlin.math.abs(y - 52.0) < 2.0
            },
            "the triangle apex (~100, ~52) must be present, got: $path",
          )
          // The base corners pin the other two vertices, so the shape is a triangle and not a
          // bounding
          // box drawn as a path.
          assertTrue(
            points.any { (x, y) ->
              kotlin.math.abs(x - 40.0) < 2.0 && kotlin.math.abs(y - 148.0) < 2.0
            },
            "the bottom-left vertex (~40, ~148) must be present, got: $path",
          )
        } finally {
          host.shutdown()
        }
      }

      test("figma svg export chamfers cut corner") {
        // End-to-end cut corner: a real render of a box clipped with `CutCornerShape(20.dp)` must
        // export
        // a bevelled path (straight `L` segments), not a rounded one (`A` arcs). Exercises the
        // whole
        // chain — ModifierTokenResolver emits `shape="cut"`, FigmaSvgModel sets `cut`, the renderer
        // draws chamfers.
        val outputDir = tempFolder.resolve("renders-cut-corner").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-cut-corner").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val request =
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "CutCornerSquare",
                    widthPx = 100,
                    heightPx = 100,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "cut-corner",
                  ),
                ),
            )
          host.submit(request, timeoutMs = 60_000)

          val figma = File(File(dataDir, "cut-corner"), "compose-figma.svg")
          assertTrue(figma.exists(), "figma layered SVG must be produced: ${figma.absolutePath}")
          val figmaSvg = figma.readText()
          assertTrue(figmaSvg.contains("<path"), "cut corner must be a <path>, got:\n$figmaSvg")
          assertTrue(figmaSvg.contains(" L"), "cut corner must chamfer (straight L segments)")
          assertFalse(figmaSvg.contains(" A"), "cut corner must not round (no arc A commands)")
        } finally {
          host.shutdown()
        }
      }

      test("figma svg fidelity scores a render") {
        // End-to-end fidelity harness: with -Dcomposeai.figma.fidelity=true, a real render of a
        // composite themed card must, alongside the SVG, drop a `figma-svg | diff | render`
        // composite
        // and
        // a score sidecar — the SVG rasterised (Skia), aligned to the render, and scored by
        // FigmaFidelity.
        // The score must be a real fraction in (0,1] (the card reproduces well but not
        // pixel-perfectly),
        // and the composite must be the three side-by-side panels.
        System.setProperty("composeai.figma.fidelity", "true")
        val outputDir = tempFolder.resolve("renders-fidelity").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-fidelity").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val request =
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "FidelityCardPreview",
                    widthPx = 120,
                    heightPx = 120,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "fidelity-card",
                  ),
                ),
            )
          host.submit(request, timeoutMs = 60_000)

          val previewDir = File(dataDir, "fidelity-card")
          val composite = File(previewDir, FigmaSvgFidelity.FILE_COMPOSITE)
          val scoreFile = File(previewDir, FigmaSvgFidelity.FILE_SCORE)
          assertTrue(
            composite.exists(),
            "fidelity composite must be produced: ${composite.absolutePath}",
          )
          assertTrue(
            scoreFile.exists(),
            "fidelity score sidecar must be produced: ${scoreFile.absolutePath}",
          )

          val scoreJson = scoreFile.readText()
          assertTrue(
            scoreJson.contains("\"score\""),
            "score json must carry a score field: $scoreJson",
          )
          val score = Regex("\"score\":([0-9.]+)").find(scoreJson)?.groupValues?.get(1)?.toDouble()
          assertNotNull(score, "score must parse: $scoreJson")
          assertTrue(
            score!! > 0.0 && score <= 1.0,
            "score must be a real fraction in (0,1], was $score",
          )

          // The composite is three render-width panels wide (figma-svg | diff | render) + gutters.
          val img = javax.imageio.ImageIO.read(composite)
          assertNotNull(img, "composite must decode")
          assertTrue(
            img.width >= 120 * 3,
            "composite must be at least 3x render width wide, was ${img!!.width}",
          )
        } finally {
          host.shutdown()
          System.clearProperty("composeai.figma.fidelity")
        }
      }

      test("figma svg fidelity scores alpha zero record button") {
        // Issue #2853 end-to-end: a real render of the alpha-zero record button (a recording circle
        // faded to alpha 0 over a mic, in an input-bar row) must produce a fidelity composite +
        // score.
        // The score guards the whole render→SVG→raster path for the alpha-zero clipped background —
        // a
        // leaked opaque circle would drag it down.
        assertFidelityScored(
          functionName = "AlphaZeroRecordButton",
          widthPx = 200,
          heightPx = 56,
          baseName = "fidelity-record-button",
        )
      }

      test("figma svg fidelity scores animated layout vector") {
        // Issue #2853 end-to-end: a square create icon scaled through a graphics layer (Jetchat's
        // animating FAB). The score guards the render→SVG→raster path for a scaled vector — the
        // double-counted `scale(6.54)` blow-up would misplace the icon and drag it down.
        assertFidelityScored(
          functionName = "VectorIconInAnimatedLayout",
          widthPx = 96,
          heightPx = 96,
          baseName = "fidelity-animated-fab",
        )
      }

      test("figma svg draws a padded icon at its painted size") {
        // Issue #2853 end-to-end, the padded icon: Jetchat's `InputSelectorButton`
        // (`IconButton { Icon(Modifier.padding(8.dp).size(56.dp)) }`) and its `RecordButton`
        // (`Icon(Modifier.sizeIn(minWidth = 56.dp).padding(18.dp))`). The padding ahead of the
        // painter
        // insets the box the glyph is drawn into, so fitting the vector to the node's own box drew
        // each
        // glyph at its *button's* size — the oversized action icons and microphone of
        // `Conversation/Input`.
        //
        // Asserted against the render itself rather than a golden string: every glyph the SVG emits
        // must land on the pixels the PNG actually painted. That is the fidelity the issue asks
        // for,
        // and
        // it fails loudly whichever way the geometry drifts.
        val outputDir = tempFolder.resolve("renders-padded-icon").apply { mkdirs() }
        val dataDir = tempFolder.resolve("data-padded-icon").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir, dataDir = dataDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(
                target =
                  RenderTarget.Spec(
                    RenderSpec(
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = "IconButtonRowInputBar",
                      widthPx = 240,
                      heightPx = 64,
                      density = 1.0f,
                      showBackground = true,
                      outputBaseName = "padded-icon",
                    ),
                  ),
              ),
              timeoutMs = 60_000,
            )

          val svg = File(dataDir, "padded-icon/compose-figma.svg").readText()
          // Each glyph rides in `translate(x y) scale(s s)` and paints the viewport's 2..22 square,
          // so
          // the SVG says the white block covers [x + 2s, x + 20s] on each axis.
          val groups =
            Regex("""translate\(([-0-9.]+) ([-0-9.]+)\) scale\(([0-9.]+) ([0-9.]+)\)""")
              .findAll(svg)
              .map { m -> m.groupValues.drop(1).map { it.toDouble() } }
              .toList()
          assertTrue(
            groups.size >= 3,
            "all three icons must emit a vector group, got ${groups.size}:\n$svg",
          )

          val png = javax.imageio.ImageIO.read(File(result.artifact.pathOrNull()!!))
          for ((x, y, sx, sy) in groups.map { listOf(it[0], it[1], it[2], it[3]) }) {
            assertEquals(sx, sy, 0.01, "a square glyph must stay square")
            val left = x + 2 * sx
            val top = y + 2 * sy
            val side = 20 * sx
            // The white glyph the SVG claims is here must be white in the render too — centre, and
            // just
            // inside each edge. An oversized fit (the bug) puts the SVG's block over the dark
            // background instead.
            val probes =
              listOf(
                left + side / 2 to top + side / 2,
                left + 2 to top + 2,
                left + side - 2 to top + side - 2,
              )
            for ((px, py) in probes) {
              assertTrue(
                px >= 0 && py >= 0 && px < png.width && py < png.height,
                "the SVG places a glyph outside the render entirely ($px,$py in " +
                  "${png.width}×${png.height})",
              )
              val rgb = png.getRGB(px.toInt(), py.toInt())
              val bright = ((rgb shr 16 and 0xFF) + (rgb shr 8 and 0xFF) + (rgb and 0xFF)) / 3
              assertTrue(
                bright > 128,
                "the render must paint the glyph where the SVG places it " +
                  "(probe $px,$py in a ${side}px glyph at $left,$top was $bright/255)",
              )
            }
          }
        } finally {
          host.shutdown()
        }
      }

      test("private composable renders to valid png") {
        // Regression: Kotlin `private fun` previews compile to JVM-private static methods. The
        // daemon
        // resolves them via `getDeclaredComposableMethod` but the reflective `invoke` threw
        // `IllegalAccessException: … cannot access a member … with modifiers "private static
        // final"`
        // until [RenderEngine] started calling `asMethod().isAccessible = true` after resolution.
        // The
        // `samples/android/.../Previews.kt`'s `RedBoxPreview` ships such a preview on purpose.
        val outputDir = tempFolder.resolve("renders-private").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val host = DesktopHost(engine = engine)
        host.start()
        try {
          val request =
            RenderRequest.Render(
              target =
                RenderTarget.Spec(
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "PrivateRedSquare",
                    widthPx = 64,
                    heightPx = 64,
                    density = 1.0f,
                    showBackground = true,
                    outputBaseName = "private-red-square",
                  ),
                ),
            )
          val result = host.submit(request, timeoutMs = 60_000)

          assertNotNull(
            result.artifact.pathOrNull(),
            "private @Composable must render a PNG, not blank",
          )
          val pngFile = File(result.artifact.pathOrNull()!!)
          assertTrue(pngFile.exists(), "rendered PNG must exist on disk: ${pngFile.absolutePath}")
          assertTrue(pngFile.length() > 0, "rendered PNG must be non-empty")

          val img = ByteArrayInputStream(pngFile.readBytes()).use { ImageIO.read(it) }
          assertNotNull(img, "PNG must decode via javax.imageio")
          val matchPct = pixelMatchPct(img!!, 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            matchPct >= 0.95,
            "expected ≥ 95% of pixels close to #EF5350; got ${"%.2f".format(matchPct * 100)}%",
          )
        } finally {
          host.shutdown()
        }
        assertFalse(
          host.renderThreadInterrupted,
          "render thread must not observe an InterruptedException",
        )
      }

      test("preview parameter row renders the addressed provider value") {
        // Issue #3749: the manifest carries base ids only (discovery reads bytecode and can't
        // instantiate a provider), so every row past 0 was unreachable — `serve` and
        // `render_preview`
        // showed one state for a screen whose states come from a provider. A `previewParameterRow`
        // token now selects which value binds. Desktop twin of `:daemon:android`'s test of the same
        // name; SquareTintProvider yields green (#43A047) then blue (#1E88E5), so row 1 must be
        // blue.
        val outputDir = tempFolder.resolve("renders-preview-parameter-row").apply { mkdirs() }
        val host = DesktopHost(engine = RenderEngine(outputDir = outputDir))
        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(
                target =
                  RenderTarget.Spec(
                    RenderSpec(
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = "ThemedTintedSquare",
                      previewParameterProviderClassName =
                        "ee.schimke.composeai.daemon.SquareTintProvider",
                      previewParameterRow = "PARAM_1",
                      widthPx = 64,
                      heightPx = 64,
                      density = 1.0f,
                      showBackground = true,
                      outputBaseName = "preview-parameter-square_PARAM_1",
                    ),
                  ),
              ),
              timeoutMs = 60_000,
            )

          assertNotNull(
            result.artifact.pathOrNull(),
            "a row-addressed @PreviewParameter render must produce a PNG",
          )
          val img =
            ByteArrayInputStream(File(result.artifact.pathOrNull()!!).readBytes()).use {
              ImageIO.read(it)
            }
          assertNotNull(img, "PNG must decode via javax.imageio")
          val matchPct = pixelMatchPct(img!!, 0x1E88E5, perChannelTolerance = 8)
          assertTrue(
            matchPct >= 0.95,
            "expected ≥ 95% of pixels close to the provider's SECOND value #1E88E5; got " +
              "${"%.2f".format(matchPct * 100)}%",
          )
        } finally {
          host.shutdown()
        }
      }

      test("preview parameter row prefers an exact label over case folding") {
        // Review follow-up on issue #3749: `PreviewParameterLabels` treats `Dark` and `dark` as
        // DISTINCT labels, so a provider yielding both emits two fan-out files on a case-sensitive
        // filesystem. Folding case unconditionally mapped both ids onto the first value, silently
        // rendering the wrong state for the second. CaseTintProvider yields ("Dark" → green,
        // "dark" → blue), so the lower-case id must reach the blue one.
        val outputDir = tempFolder.resolve("renders-preview-parameter-case").apply { mkdirs() }
        val host = DesktopHost(engine = RenderEngine(outputDir = outputDir))
        host.start()
        try {
          fun renderRow(row: String): Int {
            val result =
              host.submit(
                RenderRequest.Render(
                  target =
                    RenderTarget.Spec(
                      RenderSpec(
                        className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                        functionName = "CaseLabelledSquare",
                        previewParameterProviderClassName =
                          "ee.schimke.composeai.daemon.CaseTintProvider",
                        previewParameterRow = "$row",
                        widthPx = 64,
                        heightPx = 64,
                        density = 1.0f,
                        showBackground = true,
                        outputBaseName = "case-square_$row",
                      ),
                    ),
                ),
                timeoutMs = 60_000,
              )
            val img =
              ByteArrayInputStream(File(result.artifact.pathOrNull()!!).readBytes()).use {
                ImageIO.read(it)
              }
            return img!!.getRGB(32, 32) and 0xFFFFFF
          }

          assertEquals(0x43A047, renderRow("Dark"), "exact 'Dark' must bind the first value")
          assertEquals(0x1E88E5, renderRow("dark"), "exact 'dark' must bind the second value")
        } finally {
          host.shutdown()
        }
      }

      test("preview parameter row rejects an ambiguous case folded label") {
        // With two rows differing only by case, a request that matches neither exactly is genuinely
        // ambiguous — answer with the row list rather than picking one.
        val outputDir = tempFolder.resolve("renders-preview-parameter-ambiguous").apply { mkdirs() }
        val host = DesktopHost(engine = RenderEngine(outputDir = outputDir))
        host.start()
        try {
          val failure = runCatching {
            host.submit(
              RenderRequest.Render(
                target =
                  RenderTarget.Spec(
                    RenderSpec(
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = "CaseLabelledSquare",
                      previewParameterProviderClassName =
                        "ee.schimke.composeai.daemon.CaseTintProvider",
                      previewParameterRow = "DARK",
                      widthPx = 64,
                      heightPx = 64,
                      density = 1.0f,
                      outputBaseName = "case-square_DARK",
                    ),
                  ),
              ),
              timeoutMs = 60_000,
            )
          }
            .exceptionOrNull()
          val message =
            generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" ")
          assertTrue(
            message.contains("has no row named 'DARK'") && message.contains("Dark"),
            "an ambiguous case-folded row must fail with the row list; got: $message",
          )
        } finally {
          host.shutdown()
        }
      }

      test("preview parameter without a row still renders value zero") {
        // The unaddressed contract is unchanged, and it stays cheap: with no row token the provider
        // is
        // enumerated with `take(1)`, so an infinite `generateSequence` provider is still safe.
        val outputDir = tempFolder.resolve("renders-preview-parameter-base").apply { mkdirs() }
        val host = DesktopHost(engine = RenderEngine(outputDir = outputDir))
        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(
                target =
                  RenderTarget.Spec(
                    RenderSpec(
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = "ThemedTintedSquare",
                      previewParameterProviderClassName =
                        "ee.schimke.composeai.daemon.SquareTintProvider",
                      widthPx = 64,
                      heightPx = 64,
                      density = 1.0f,
                      showBackground = true,
                      outputBaseName = "preview-parameter-square",
                    ),
                  ),
              ),
              timeoutMs = 60_000,
            )

          val img =
            ByteArrayInputStream(File(result.artifact.pathOrNull()!!).readBytes()).use {
              ImageIO.read(it)
            }
          val matchPct = pixelMatchPct(img!!, 0x43A047, perChannelTolerance = 8)
          assertTrue(
            matchPct >= 0.95,
            "expected ≥ 95% of pixels close to the provider's FIRST value #43A047; got " +
              "${"%.2f".format(matchPct * 100)}%",
          )
        } finally {
          host.shutdown()
        }
      }

      test("ten sequential renders expose warm runtime") {
        val outputDir = tempFolder.resolve("renders-warmup").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val host = DesktopHost(engine = engine)
        host.start()
        val perRenderMs = mutableListOf<Long>()
        val totalStartNs = System.nanoTime()
        try {
          for (i in 1..10) {
            val request =
              RenderRequest.Render(
                target =
                  RenderTarget.Spec(
                    RenderSpec(
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = if (i % 2 == 0) "BlueSquare" else "RedSquare",
                      widthPx = 64,
                      heightPx = 64,
                      density = 1.0f,
                      showBackground = true,
                      outputBaseName = "warmup-$i",
                    ),
                  ),
              )
            val startNs = System.nanoTime()
            val result = host.submit(request, timeoutMs = 60_000)
            val tookMs = (System.nanoTime() - startNs) / 1_000_000L
            perRenderMs.add(tookMs)
            assertNotNull(result.artifact.pathOrNull(), "render $i pngPath must be populated")
            assertTrue(File(result.artifact.pathOrNull()!!).exists(), "render $i PNG must exist")
          }
          val totalMs = (System.nanoTime() - totalStartNs) / 1_000_000L
          val firstMs = perRenderMs.first()
          val warmMedianMs = perRenderMs.drop(1).sorted().let { it[it.size / 2] }
          val ratio = if (warmMedianMs == 0L) Double.NaN else firstMs.toDouble() / warmMedianMs
          // Free-form report so the agent can copy it into the task summary. Tests don't assert on
          // these numbers — perf assertions are intentionally not gated in unit tests (D2.x /
          // D-harness
          // own that). We just want them visible in `gradle test --info` output.
          println(
            "RenderEngineTest 10-render warm-up: total=${totalMs}ms first=${firstMs}ms " +
              "warm-median=${warmMedianMs}ms ratio=${"%.2f".format(ratio)} per-render=$perRenderMs",
          )
        } finally {
          host.shutdown()
        }
        assertFalse(
          host.renderThreadInterrupted,
          "render thread must not observe an InterruptedException",
        )
      }
    }
}

/**
 * Returns the fraction of pixels in [img] whose RGB channels are within [perChannelTolerance] of
 * the expected `0xRRGGBB` colour. Inlined here rather than imported from the harness's `PixelDiff`
 * to avoid the circular dep noted in the file KDoc.
 */
private fun pixelMatchPct(
  img: java.awt.image.BufferedImage,
  expectedRgb: Int,
  perChannelTolerance: Int,
): Double {
  val expR = (expectedRgb shr 16) and 0xFF
  val expG = (expectedRgb shr 8) and 0xFF
  val expB = expectedRgb and 0xFF
  var matches = 0L
  for (y in 0 until img.height) {
    for (x in 0 until img.width) {
      val rgb = img.getRGB(x, y)
      val r = (rgb shr 16) and 0xFF
      val g = (rgb shr 8) and 0xFF
      val b = rgb and 0xFF
      if (
        abs(r - expR) <= perChannelTolerance &&
          abs(g - expG) <= perChannelTolerance &&
          abs(b - expB) <= perChannelTolerance
      ) {
        matches++
      }
    }
  }
  val total = img.width.toLong() * img.height.toLong()
  return matches.toDouble() / total.toDouble()
}
