package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.Orientation
import ee.schimke.composeai.daemon.protocol.PreviewOverrideValue
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.UiMode
import ee.schimke.composeai.daemon.protocol.WallpaperOverride
import ee.schimke.composeai.data.overrides.OverrideSeed
import ee.schimke.composeai.data.overrides.OverrideSeedKind
import ee.schimke.composeai.data.overrides.OverrideVariantInteraction
import ee.schimke.composeai.data.overrides.OverrideVariantSpec
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Desktop counterpart of `:daemon:android`'s `OverrideIntegrationTest`. Drives
 * [PreviewManifestRouter] directly with override-bearing payloads to prove the desktop renderer
 * actually applies `widthPx`, `uiMode`, `fontScale`, and `orientation` (PROTOCOL.md § 5,
 * INTERACTIVE.md § 8a).
 *
 * `localeTag` is applied only when the Compose UI runtime exposes a providable locale list;
 * `orientation = landscape` reduces to a `widthPx ↔ heightPx` swap before `ImageComposeScene`
 * construction since issue #1208 — see [orientationOverrideSwapsDimensions].
 */
val OverrideIntegrationTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      fun renderFocusedSvg(
        id: String,
        functionName: String,
        widthPx: Int,
        heightPx: Int,
      ): String {
        val outputDir = tempFolder.resolve("renders-$id").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val host =
          PreviewManifestRouter(
            manifest =
              PreviewManifest(
                previews =
                  listOf(
                    PreviewManifestEntry(
                      id = id,
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = functionName,
                      widthPx = widthPx,
                      heightPx = heightPx,
                      density = 1.0f,
                      outputBaseName = id,
                      overrides =
                        OverrideVariantSpec(
                          name = "focused",
                          interaction = OverrideVariantInteraction.Focused,
                        ),
                    ),
                  ),
              ),
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(FocusPreviewOverrideExtension())),
              ),
          )
        host.start()
        return try {
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = "$id")),
            timeoutMs = 60_000,
          )
          outputDir.parentFile!!.resolve("data").resolve(id).resolve("compose-figma.svg").readText()
        } finally {
          host.shutdown()
        }
      }
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("discovered override variant keeps its own figma svg and state") {
        val outputDir = tempFolder.resolve("renders-discovered-override-variant").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseId = "FilledButton_Light"
        val variantId = "FilledButton_Light_VARIANT_disabled"
        fun info(id: String, overrides: OverrideVariantSpec? = null) =
          PreviewInfoDto(
            id = id,
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            methodName = "OverridableSquare",
            params = PreviewParamsDto(widthDp = 32, heightDp = 32, density = 1.0f),
            overrides = overrides,
          )
        val byId =
          listOf(
              info(baseId),
              info(
                variantId,
                OverrideVariantSpec(
                  name = "disabled",
                  seeds =
                    listOf(
                      OverrideSeed(key = "fill", kind = OverrideSeedKind.COLOR, raw = "#FF42A5F5"),
                    ),
                ),
              ),
            )
            .associate { it.id to renderSpecFromInfo(it) }
        val host =
          DesktopHost(
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
            previewSpecResolver = byId::get,
          )
        host.start()
        try {
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = "$baseId")),
            timeoutMs = 30_000,
          )
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = "$variantId")),
            timeoutMs = 30_000,
          )

          val dataDir = outputDir.parentFile!!.resolve("data")
          val baseSvg = dataDir.resolve(baseId).resolve("compose-figma.svg").readText()
          val variantSvg = dataDir.resolve(variantId).resolve("compose-figma.svg").readText()
          assertTrue(
            baseSvg.contains("#EF5350"),
            "base SVG must retain the author-default red fill",
          )
          assertTrue(variantSvg.contains("#42A5F5"), "variant SVG must carry its baked blue fill")
          assertNotEquals(baseSvg, variantSvg, "base and variant SVGs must not collide")
        } finally {
          host.shutdown()
        }
      }

      /**
       * The same guarantee as [discoveredOverrideVariantKeepsItsOwnFigmaSvgAndState], through the
       * lane a **production** desktop daemon actually takes.
       *
       * The gradle plugin sets `composeai.harness.previewsManifest` unconditionally for CMP /
       * desktop modules (the "harness" prefix is historical — see `ComposePreviewTasks.kt`), so
       * `DaemonMain` mounts [PreviewManifestRouter] rather than the
       * `previewIndexBackedSpecResolver` the sibling test drives. The router forwards a
       * `previewId=<id>` payload and nothing else, so until it learned to carry the manifest
       * entry's `@OverrideVariant` seed, every variant of every desktop-rendered catalog exported
       * its BASE state — a disabled button drawn as the enabled container, a `size=l` cell drawn
       * small — beside a correct PNG, because the PNG comes from the standalone renderer, which
       * seeds the controller itself (issue #3616's desktop half; yschimke/m3-catalog#201).
       */
      test("routed override variant keeps its own figma svg and state") {
        val outputDir = tempFolder.resolve("renders-routed-override-variant").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseId = "FilledButton_Light"
        val variantId = "FilledButton_Light_VARIANT_disabled"
        fun entry(id: String, overrides: OverrideVariantSpec? = null) =
          PreviewManifestEntry(
            id = id,
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            functionName = "OverridableSquare",
            widthPx = 32,
            heightPx = 32,
            density = 1.0f,
            outputBaseName = id,
            overrides = overrides,
          )
        val host =
          PreviewManifestRouter(
            manifest =
              PreviewManifest(
                previews =
                  listOf(
                    entry(baseId),
                    entry(
                      variantId,
                      OverrideVariantSpec(
                        name = "disabled",
                        seeds =
                          listOf(
                            OverrideSeed(
                              key = "fill",
                              kind = OverrideSeedKind.COLOR,
                              raw = "#FF42A5F5",
                            ),
                          ),
                      ),
                    ),
                  ),
              ),
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
          )
        host.start()
        try {
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = "$baseId")),
            timeoutMs = 30_000,
          )
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = "$variantId")),
            timeoutMs = 30_000,
          )
          val dataDir = outputDir.parentFile!!.resolve("data")
          val baseSvg = dataDir.resolve(baseId).resolve("compose-figma.svg").readText()
          val variantSvg = dataDir.resolve(variantId).resolve("compose-figma.svg").readText()
          assertTrue(
            baseSvg.contains("#EF5350"),
            "base SVG must retain the author-default red fill",
          )
          assertTrue(variantSvg.contains("#42A5F5"), "variant SVG must carry its baked blue fill")
          assertNotEquals(baseSvg, variantSvg, "base and variant SVGs must not collide")
        } finally {
          host.shutdown()
        }
      }

      /**
       * Issue #4639 — a `_VARIANT_hovered` / `_VARIANT_pressed` preview must export the state it
       * names, not the resting one.
       *
       * The seed half of an `@OverrideVariant` reaches the composition as data (#4638). An
       * interaction does not: it is something the render **host** has to do to the scene, and the
       * daemon's one-frame-per-id path did nothing at all — so every published catalog's hovered /
       * focused / pressed vectors were byte-identical to their base beside a correct PNG.
       *
       * [InteractionStateSquare] paints red / blue / green off the interaction source it hands
       * `Modifier.clickable`, so these assertions fail unless a real pointer event reached that
       * source. Driven through [PreviewManifestRouter] — the production lane on this backend — so
       * the whole chain is under test: manifest entry → `toPreviewOverrides` → routed payload →
       * engine drive.
       */
      test("interaction variants export the state they name") {
        val outputDir = tempFolder.resolve("renders-interaction-variants").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val previewsJson = tempFolder.resolve("previews-interaction.json").apply { createNewFile() }
        val baseId = "InteractionSquare_Light"
        val hoveredId = "InteractionSquare_Light_VARIANT_hovered"
        val focusedId = "InteractionSquare_Light_VARIANT_focused"
        val pressedId = "InteractionSquare_Light_VARIANT_pressed"
        val draggedId = "InteractionSquare_Light_VARIANT_dragged"
        // `staticHoverFor` reads the hover intent off the preview index, so the engine needs one on
        // disk — the same sysprop the gradle plugin sets on a production daemon JVM.
        previewsJson.writeText(
          """
      {"previews":[
        {"id":"$baseId","functionName":"InteractionStateSquare",
         "className":"ee.schimke.composeai.daemon.RedFixturePreviewsKt"},
        {"id":"$hoveredId","functionName":"InteractionStateSquare",
         "className":"ee.schimke.composeai.daemon.RedFixturePreviewsKt",
         "overrides":{"name":"hovered","seeds":[],"interaction":"Hovered"}},
        {"id":"$focusedId","functionName":"InteractionStateSquare",
         "className":"ee.schimke.composeai.daemon.RedFixturePreviewsKt",
         "overrides":{"name":"focused","seeds":[],"interaction":"Focused"}},
        {"id":"$pressedId","functionName":"InteractionStateSquare",
         "className":"ee.schimke.composeai.daemon.RedFixturePreviewsKt",
         "overrides":{"name":"pressed","seeds":[],"interaction":"Pressed"}},
        {"id":"$draggedId","functionName":"InteractionStateSquare",
         "className":"ee.schimke.composeai.daemon.RedFixturePreviewsKt",
         "overrides":{"name":"dragged","seeds":[],"interaction":"Dragged"},
         "captures":[{"drag":{"targetIndex":0}}]}
      ]}
      """
            .trimIndent(),
        )
        val previousPreviewsJson = System.getProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP)
        System.setProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP, previewsJson.absolutePath)
        fun entry(id: String, interaction: OverrideVariantInteraction? = null) =
          PreviewManifestEntry(
            id = id,
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            functionName = "InteractionStateSquare",
            widthPx = 32,
            heightPx = 32,
            density = 1.0f,
            outputBaseName = id,
            overrides =
              interaction?.let {
                OverrideVariantSpec(name = it.name.lowercase(), interaction = it)
              },
          )
        val host =
          PreviewManifestRouter(
            manifest =
              PreviewManifest(
                previews =
                  listOf(
                    entry(baseId),
                    entry(hoveredId, OverrideVariantInteraction.Hovered),
                    entry(focusedId, OverrideVariantInteraction.Focused),
                    entry(pressedId, OverrideVariantInteraction.Pressed),
                    entry(draggedId),
                  ),
              ),
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(
                    listOf(
                      PreviewOverridesPreviewOverrideExtension(),
                      FocusPreviewOverrideExtension(),
                    ),
                  ),
              ),
          )
        host.start()
        try {
          for (id in listOf(baseId, hoveredId, focusedId, pressedId, draggedId)) {
            host.submit(
              RenderRequest.Render(target = RenderTarget.Preview(previewId = "$id")),
              timeoutMs = 60_000,
            )
          }
          val dataDir = outputDir.parentFile!!.resolve("data")
          fun svg(id: String) = dataDir.resolve(id).resolve("compose-figma.svg").readText()
          assertTrue(svg(baseId).contains("#EF5350"), "resting export must stay red")
          assertTrue(svg(hoveredId).contains("#42A5F5"), "hovered export must be blue")
          assertTrue(svg(focusedId).contains("#FFA726"), "focused export must be orange")
          assertTrue(svg(pressedId).contains("#66BB6A"), "pressed export must be green")
          assertTrue(svg(draggedId).contains("#AB47BC"), "dragged export must be purple")
          assertNotEquals(
            svg(baseId),
            svg(draggedId),
            "dragged SVG must not publish resting vectors",
          )
          val evidenceDir = File("build/dragged-interaction-evidence").apply { mkdirs() }
          outputDir
            .resolve("$baseId.png")
            .copyTo(evidenceDir.resolve("resting.png"), overwrite = true)
          outputDir
            .resolve("$draggedId.png")
            .copyTo(evidenceDir.resolve("dragged.png"), overwrite = true)
        } finally {
          host.shutdown()
          if (previousPreviewsJson == null) {
            System.clearProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP)
          } else {
            System.setProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP, previousPreviewsJson)
          }
        }
      }

      /**
       * Issue #4639 — the generic fixture must not hide a failure in Material's indication path.
       */
      test("material button interaction variants export the state they name") {
        val outputDir =
          tempFolder.resolve("renders-material-button-interactions").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseId = "MaterialButton_Light"
        val focusedId = "MaterialButton_Light_VARIANT_focused"
        val pressedId = "MaterialButton_Light_VARIANT_pressed"
        fun entry(id: String, interaction: OverrideVariantInteraction? = null) =
          PreviewManifestEntry(
            id = id,
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            functionName = "MaterialButtonInteractionState",
            widthPx = 96,
            heightPx = 48,
            density = 1.0f,
            outputBaseName = id,
            overrides =
              interaction?.let {
                OverrideVariantSpec(name = it.name.lowercase(), interaction = it)
              },
          )
        val host =
          PreviewManifestRouter(
            manifest =
              PreviewManifest(
                previews =
                  listOf(
                    entry(baseId),
                    entry(focusedId, OverrideVariantInteraction.Focused),
                    entry(pressedId, OverrideVariantInteraction.Pressed),
                  ),
              ),
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(FocusPreviewOverrideExtension())),
              ),
          )
        host.start()
        try {
          for (id in listOf(baseId, focusedId, pressedId)) {
            host.submit(
              RenderRequest.Render(target = RenderTarget.Preview(previewId = "$id")),
              timeoutMs = 60_000,
            )
          }
          val dataDir = outputDir.parentFile!!.resolve("data")
          fun svg(id: String) = dataDir.resolve(id).resolve("compose-figma.svg").readText()
          fun png(id: String) = outputDir.resolve("$id.png").readBytes()
          fun containerPixel(id: String) = ImageIO.read(outputDir.resolve("$id.png")).getRGB(10, 24)
          fun composite(destination: Int, source: Int, alpha: Float): Int {
            fun channel(shift: Int): Int {
              val dst = destination shr shift and 0xFF
              val src = source shr shift and 0xFF
              return (src * alpha + dst * (1f - alpha)).toInt()
            }
            return channel(16).shl(16) or channel(8).shl(8) or channel(0)
          }
          fun assertPixelNear(message: String, expected: Int, actual: Int) {
            val close =
              listOf(16, 8, 0).all { shift ->
                abs((expected shr shift and 0xFF) - (actual shr shift and 0xFF)) <= 1
              }
            assertTrue(
              close,
              "$message: expected #%06X, actual #%06X".format(expected, actual and 0xFFFFFF),
            )
          }
          assertNotEquals(
            png(baseId).contentHashCode(),
            png(focusedId).contentHashCode(),
            "focused Material button PNG must not stay resting",
          )
          assertNotEquals(
            png(baseId).contentHashCode(),
            png(pressedId).contentHashCode(),
            "pressed Material button PNG must not stay resting",
          )
          assertNotEquals(
            svg(baseId),
            svg(focusedId),
            "focused Material button SVG must not stay resting",
          )
          assertNotEquals(
            svg(baseId),
            svg(pressedId),
            "pressed Material button SVG must not stay resting",
          )
          assertTrue(svg(focusedId).contains("#6750A4"), "focused SVG keeps the editable base fill")
          assertTrue(
            svg(focusedId).contains("id=\"Material State Layer\""),
            "focused SVG emits the indication after content",
          )
          assertTrue(
            svg(pressedId).contains("id=\"Material Press Ripple\""),
            "pressed SVG emits the press ripple after content",
          )
          val focusedExpected = composite(0x6750A4, 0xFFFFFF, 0.1f)
          val pressedExpected = composite(focusedExpected, 0xFFFFFF, 0.1f)
          assertPixelNear(
            "focused overlay must match the captured Material state-layer pixel",
            focusedExpected,
            containerPixel(focusedId),
          )
          assertPixelNear(
            "pressed overlays must match the captured Material ripple pixel",
            pressedExpected,
            containerPixel(pressedId),
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * Follow-up coverage for the geometry, compositing, ordering and tokenless review findings.
       */
      test("custom indication preserves its overlay geometry and draw order") {
        val outputDir = tempFolder.resolve("renders-custom-indication").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val id = "CustomIndication_Focused"
        val host =
          PreviewManifestRouter(
            manifest =
              PreviewManifest(
                previews =
                  listOf(
                    PreviewManifestEntry(
                      id = id,
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = "CustomIndicationInteractionState",
                      widthPx = 96,
                      heightPx = 48,
                      density = 1.0f,
                      outputBaseName = id,
                      overrides =
                        OverrideVariantSpec(
                          name = "focused",
                          interaction = OverrideVariantInteraction.Focused,
                        ),
                    ),
                  ),
              ),
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(FocusPreviewOverrideExtension())),
              ),
          )
        host.start()
        try {
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = "$id")),
            timeoutMs = 60_000,
          )
          val svg =
            outputDir.parentFile!!
              .resolve("data")
              .resolve(id)
              .resolve("compose-figma.svg")
              .readText()
          assertTrue(svg.contains("<linearGradient"), "gradient ancestor must remain editable")
          assertTrue(
            svg.contains("Material State Layer"),
            "tokenless clickable must emit its state layer",
          )
          assertTrue(
            svg.contains("width=\"40\" height=\"40\""),
            "explicit 20dp ripple radius must export as a 40px circle",
          )
          assertFalse(
            svg
              .substringAfter("id=\"Material Indication\"")
              .substringBefore("</g>")
              .contains("clip-path"),
            "unbounded indication must not gain a clip path",
          )
          assertTrue(
            svg.lastIndexOf("Material State Layer") > svg.lastIndexOf("#00FF00"),
            "state layer must be emitted after the clickable's green child",
          )
        } finally {
          host.shutdown()
        }
      }

      test("captured vector leaf retains its indication overlay") {
        val svg = renderFocusedSvg("VectorIndication", "VectorIndicationInteractionState", 96, 48)
        assertTrue(svg.contains("<path"), "captured vector path must remain editable")
        assertTrue(
          svg.contains("Material State Layer"),
          "vector leaf must retain its final indication child",
        )
        assertTrue(
          svg.lastIndexOf("Material State Layer") > svg.lastIndexOf("<path"),
          "indication must paint after the captured vector",
        )
      }

      test("outer draw with content foreground remains above indication") {
        val svg =
          renderFocusedSvg(
            "ForegroundIndication",
            "ForegroundIndicationInteractionState",
            96,
            48,
          )
        assertTrue(svg.contains("Material State Layer"), "focused state layer must be exported")
        assertTrue(svg.contains("Foreground"), "outer foreground must be exported")
        assertTrue(
          svg.lastIndexOf("Foreground") > svg.lastIndexOf("Material State Layer"),
          "outer drawWithContent foreground must paint after the inner indication",
        )
      }

      test("inner draw with content foreground remains below indication") {
        val svg =
          renderFocusedSvg(
            "InnerForegroundIndication",
            "InnerForegroundIndicationInteractionState",
            96,
            48,
          )
        assertTrue(svg.contains("Material State Layer"), "focused state layer must be exported")
        assertTrue(svg.contains("Foreground"), "inner foreground must be exported")
        assertTrue(
          svg.lastIndexOf("Material State Layer") > svg.lastIndexOf("Foreground"),
          "outer indication must paint after the inner drawWithContent foreground",
        )
      }

      test("non uniform scale transforms ripple into an ellipse") {
        val svg = renderFocusedSvg("ScaledIndication", "ScaledIndicationInteractionState", 128, 64)
        val stateLayer = svg.substringAfter("id=\"Material State Layer\"").substringBefore("</g>")
        val points =
          Regex("""[ML](-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)""")
            .findAll(stateLayer)
            .map { it.groupValues[1].toDouble() to it.groupValues[2].toDouble() }
            .toList()
        assertTrue(
          abs(points.maxOf { it.first } - points.minOf { it.first } - 80.0) < 0.01,
          "20px radius at scaleX=2 must become 80px wide: $stateLayer",
        )
        assertTrue(
          abs(points.maxOf { it.second } - points.minOf { it.second } - 20.0) < 0.01,
          "20px radius at scaleY=0.5 must become 20px high: $stateLayer",
        )
        assertTrue(
          stateLayer.contains("<path"),
          "non-uniformly scaled circle must export an ellipse contour",
        )
      }

      test("width px override changes rendered dimensions") {
        val outputDir = tempFolder.resolve("renders-width").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "red-square",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "RedSquare",
                  widthPx = 64,
                  heightPx = 64,
                  density = 1.0f,
                  outputBaseName = "red-square-default",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          val small = renderAndDecode(host, preview("red-square"), "small")
          assertEquals(64, small.width, "manifest default width should be honoured")

          val large =
            renderAndDecode(
              host,
              preview("red-square", PreviewOverrides(widthPx = 128, heightPx = 128)),
              "large",
            )
          assertEquals(128, large.width, "widthPx override should reach the RenderSpec")
          assertEquals(128, large.height, "heightPx override should reach the RenderSpec")
        } finally {
          host.shutdown()
        }
      }

      /**
       * Issue #1208 — `orientation = landscape` reduces to a `widthPx ↔ heightPx` swap on the
       * desktop backend because `ImageComposeScene` has no display-rotation concept. The test
       * exercises the swap on a manifest whose base shape is taller-than-wide; landscape should
       * flip the rendered PNG to wider-than-tall, and explicit `widthPx`/`heightPx` overrides on
       * the same call should win over the hint (orientation is a hint, not a forced rotation).
       */
      test("orientation override swaps dimensions") {
        val outputDir = tempFolder.resolve("renders-orientation").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "portrait-rect",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "RedSquare",
                  widthPx = 60,
                  heightPx = 120,
                  density = 1.0f,
                  outputBaseName = "portrait-rect",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          val portrait = renderAndDecode(host, preview("portrait-rect"), "portrait-default")
          assertEquals(60, portrait.width, "manifest default width should be honoured")
          assertEquals(120, portrait.height, "manifest default height should be honoured")
          assertTrue(
            portrait.height > portrait.width,
            "default orientation should be taller-than-wide; got ${portrait.width}x${portrait.height}",
          )

          val landscape =
            renderAndDecode(
              host,
              preview("portrait-rect", PreviewOverrides(orientation = Orientation.LANDSCAPE)),
              "landscape",
            )
          assertEquals(120, landscape.width, "orientation=landscape should swap widthPx")
          assertEquals(60, landscape.height, "orientation=landscape should swap heightPx")
          assertTrue(
            landscape.width > landscape.height,
            "orientation=landscape should produce wider-than-tall; got ${landscape.width}x${landscape.height}",
          )

          // Re-asserting portrait keeps the spec at base dims — a no-op swap.
          val explicitPortrait =
            renderAndDecode(
              host,
              preview("portrait-rect", PreviewOverrides(orientation = Orientation.PORTRAIT)),
              "portrait-explicit",
            )
          assertEquals(
            60,
            explicitPortrait.width,
            "orientation=portrait should leave widthPx alone",
          )
          assertEquals(
            120,
            explicitPortrait.height,
            "orientation=portrait should leave heightPx alone",
          )

          // Precedence: explicit widthPx/heightPx win over the orientation hint. The caller asked
          // for 200x80 AND landscape; the explicit dims are taken as-is.
          val explicitLandscape =
            renderAndDecode(
              host,
              preview(
                "portrait-rect",
                PreviewOverrides(widthPx = 200, heightPx = 80, orientation = Orientation.LANDSCAPE),
              ),
              "explicit-landscape",
            )
          assertEquals(
            200,
            explicitLandscape.width,
            "explicit widthPx should win over orientation hint",
          )
          assertEquals(
            80,
            explicitLandscape.height,
            "explicit heightPx should win over orientation hint",
          )

          // Precedence in the opposite direction: explicit taller-than-wide pixels with
          // orientation=landscape — the explicit dims still win, no swap fires.
          val explicitTaller =
            renderAndDecode(
              host,
              preview(
                "portrait-rect",
                PreviewOverrides(widthPx = 40, heightPx = 100, orientation = Orientation.LANDSCAPE),
              ),
              "explicit-taller",
            )
          assertEquals(
            40,
            explicitTaller.width,
            "explicit widthPx should win over orientation hint even when taller-than-wide",
          )
          assertEquals(
            100,
            explicitTaller.height,
            "explicit heightPx should win over orientation hint even when taller-than-wide",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * Issue #3547 — the orientation hint must apply to a **device-derived** frame too. It used to
       * be suppressed whenever `device=` was present (the swap was gated on `deviceOverride ==
       * null`), which killed the commonest spelling of the request: pick a tablet in the viewer,
       * then pick Portrait. `?device=id:pixel_tablet&orientation=portrait` rendered the tablet's
       * natural 2560×1600 landscape frame and the Portrait control looked broken.
       *
       * A device supplies the frame's *natural* geometry, so rotating it is the point of asking;
       * only explicit `widthPx`/`heightPx` — the caller naming exact pixels — outrank the hint.
       */
      test("orientation override rotates a device derived frame") {
        val outputDir = tempFolder.resolve("renders-orientation-device").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "red-square",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "RedSquare",
                  widthPx = 64,
                  heightPx = 64,
                  density = 1.0f,
                  outputBaseName = "red-square-device-orientation",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          // `id:desktop_small` is 1366×768dp at density 1.0 — landscape by nature.
          val natural =
            renderAndDecode(
              host,
              preview("red-square", PreviewOverrides(device = "id:desktop_small")),
              "natural",
            )
          assertEquals(1366, natural.width, "device width should be honoured")
          assertEquals(768, natural.height, "device height should be honoured")

          val portrait =
            renderAndDecode(
              host,
              preview(
                "red-square",
                PreviewOverrides(device = "id:desktop_small", orientation = Orientation.PORTRAIT),
              ),
              "device-portrait",
            )
          assertEquals(768, portrait.width, "portrait should swap the device frame's width")
          assertEquals(1366, portrait.height, "portrait should swap the device frame's height")

          // Idempotent against the device's own orientation: landscape on a landscape device is a
          // no-op, so the routers can re-apply the same rule without rotating it back.
          val landscape =
            renderAndDecode(
              host,
              preview(
                "red-square",
                PreviewOverrides(device = "id:desktop_small", orientation = Orientation.LANDSCAPE),
              ),
              "device-landscape",
            )
          assertEquals(1366, landscape.width, "landscape should leave a landscape device alone")
          assertEquals(768, landscape.height, "landscape should leave a landscape device alone")

          // Explicit pixels still outrank the rotation, device or no device.
          val explicit =
            renderAndDecode(
              host,
              preview(
                "red-square",
                PreviewOverrides(
                  device = "id:desktop_small",
                  orientation = Orientation.PORTRAIT,
                  widthPx = 300,
                ),
              ),
              "device-explicit",
            )
          assertEquals(300, explicit.width, "explicit widthPx should win over the orientation hint")
          assertEquals(768, explicit.height, "height stays the device's own")
        } finally {
          host.shutdown()
        }
      }

      /**
       * Issue #1208 — the orientation hint must be idempotent: a request that already matches the
       * base aspect ratio should be a no-op, never a blind swap. Otherwise a landscape-shaped base
       * (e.g. 120×60) plus `orientation = landscape` would flip to portrait (60×120), and the same
       * payload sent twice would oscillate. Mirrors the LANDSCAPE → LANDSCAPE branch in
       * `applyOverrides`, `specFromPreviewIdPayload`, and `PreviewManifestRouter.submit`.
       */
      test("orientation override is idempotent for matching base") {
        val outputDir = tempFolder.resolve("renders-orientation-idempotent").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "landscape-rect",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "RedSquare",
                  widthPx = 120,
                  heightPx = 60,
                  density = 1.0f,
                  outputBaseName = "landscape-rect",
                ),
                PreviewManifestEntry(
                  id = "portrait-rect",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "RedSquare",
                  widthPx = 60,
                  heightPx = 120,
                  density = 1.0f,
                  outputBaseName = "portrait-rect",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          // Landscape base + orientation=landscape => no swap, stays 120×60.
          val landscapeNoOp =
            renderAndDecode(
              host,
              preview("landscape-rect", PreviewOverrides(orientation = Orientation.LANDSCAPE)),
              "landscape-noop",
            )
          assertEquals(
            120,
            landscapeNoOp.width,
            "orientation=landscape on landscape base should not swap widthPx",
          )
          assertEquals(
            60,
            landscapeNoOp.height,
            "orientation=landscape on landscape base should not swap heightPx",
          )

          // Sending the same payload again must produce identical dims (idempotent).
          val landscapeRepeat =
            renderAndDecode(
              host,
              preview("landscape-rect", PreviewOverrides(orientation = Orientation.LANDSCAPE)),
              "landscape-repeat",
            )
          assertEquals(
            120,
            landscapeRepeat.width,
            "repeated orientation=landscape must be idempotent on width",
          )
          assertEquals(
            60,
            landscapeRepeat.height,
            "repeated orientation=landscape must be idempotent on height",
          )

          // Portrait base + orientation=portrait => no swap, stays 60×120 (symmetric branch).
          val portraitNoOp =
            renderAndDecode(
              host,
              preview("portrait-rect", PreviewOverrides(orientation = Orientation.PORTRAIT)),
              "portrait-noop",
            )
          assertEquals(
            60,
            portraitNoOp.width,
            "orientation=portrait on portrait base should not swap widthPx",
          )
          assertEquals(
            120,
            portraitNoOp.height,
            "orientation=portrait on portrait base should not swap heightPx",
          )

          // Landscape base + orientation=portrait => swap to 60×120 (PORTRAIT branch).
          val landscapeToPortrait =
            renderAndDecode(
              host,
              preview("landscape-rect", PreviewOverrides(orientation = Orientation.PORTRAIT)),
              "landscape-to-portrait",
            )
          assertEquals(
            60,
            landscapeToPortrait.width,
            "orientation=portrait on landscape base should swap widthPx",
          )
          assertEquals(
            120,
            landscapeToPortrait.height,
            "orientation=portrait on landscape base should swap heightPx",
          )
        } finally {
          host.shutdown()
        }
      }

      test("ui mode override flips dark aware composable") {
        val outputDir = tempFolder.resolve("renders-uimode").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "dark-aware",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "DarkAwareSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "dark-aware",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          val light =
            renderAndDecode(
              host,
              preview("dark-aware", PreviewOverrides(uiMode = UiMode.LIGHT)),
              "uimode-light",
            )
          val dark =
            renderAndDecode(
              host,
              preview("dark-aware", PreviewOverrides(uiMode = UiMode.DARK)),
              "uimode-dark",
            )

          // `LocalSystemTheme provides SystemTheme.Light/Dark` is what flips
          // `isSystemInDarkTheme()` on Compose Desktop. Without the override reaching the
          // CompositionLocalProvider both renders would fall through to `SystemTheme.Unknown` and
          // pick the same colour.
          val lightWhitePct = pixelMatchPct(light, expectedRgb = 0xFFFFFF, perChannelTolerance = 8)
          val darkBlackPct = pixelMatchPct(dark, expectedRgb = 0x000000, perChannelTolerance = 8)
          assertTrue(
            lightWhitePct >= 0.95,
            "light render should be mostly white; got ${"%.2f".format(lightWhitePct * 100)}%",
          )
          assertTrue(
            darkBlackPct >= 0.95,
            "dark render should be mostly black; got ${"%.2f".format(darkBlackPct * 100)}%",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * **Regression guard for the pseudolocale drop on every daemon lane (#4371).**
       *
       * A pseudolocale override is two halves: the renderer folds `ar-XB` to its base locale for
       * the `LocaleList` / JVM-default-`Locale` state, and `PseudolocaleOverrideExtensionDesktop` —
       * planned from the **extension bag** — installs the around-composable that flips
       * `LocalLayoutDirection` and pseudolocalises `stringResource(...)`. But `localeTag` travels
       * as a typed wire token, and `JsonRpcServer.renderTargetFor` nulls tokenised fields out of
       * the bag, so the planner was handed `localeTag = null` on every payload-driven render and
       * abstained: `?localeTag=ar-XB` on the preview server came back plain LTR English, looking
       * exactly like the feature was off. The Gradle path plans from `params.locale` instead, which
       * is why the baked catalog PNGs were right and only the live daemon lane was wrong.
       *
       * [LayoutDirectionAwareSquare] paints `Rtl` blue and `Ltr` red, and the base locale `ar-XB`
       * folds to is `en` (LTR) — so the flip can only come from the around-composable. Before the
       * fix this rendered red.
       *
       * Driven through a **gated** [ExtensionRegistry] (see below), which covers the second half of
       * the same deployed failure: `serve` never enables extensions, so the planner also had to
       * stop being gated on one.
       */
      test("pseudolocale tag reaches the around composable on the payload path") {
        val outputDir = tempFolder.resolve("renders-pseudolocale").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "direction-aware",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "LayoutDirectionAwareSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "direction-aware",
                ),
              ),
          )
        // The production seam, as `namedOverrideAppliesThroughGatedRegistryWithoutEnable` uses it:
        // a
        // real registry whose `data/pseudolocale` extension is registered but never enabled —
        // exactly
        // what `serve` builds, since only the MCP supervisor calls `extensions/enable`. The planner
        // is
        // marked `AlwaysOnPreviewOverrideExtension`, so it must plan despite the gate; without the
        // marker this render is the deployed bug a second time over.
        val registry =
          ExtensionRegistry(
            listOf(
              Extension(
                id = "data/pseudolocale",
                previewOverrideExtensions = listOf(PseudolocalePreviewOverrideExtensionDesktop()),
              ),
            ),
          )
        assertFalse(
          registry.isActive("data/pseudolocale"),
          "the pseudolocale extension must be inactive — half of what this regression covers",
        )
        val host =
          PreviewManifestRouter(
            manifest = manifest,
            engine = RenderEngine(previewOverrideExtensions = registry.activeOverrideExtensions()),
          )
        host.start()
        try {
          val base = renderAndDecode(host, preview("direction-aware"), "pseudo-base")
          val baseRedPct = pixelMatchPct(base, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            baseRedPct >= 0.95,
            "no override must stay LTR (red); got ${"%.2f".format(baseRedPct * 100)}%",
          )

          val bidi =
            renderAndDecode(
              host,
              preview("direction-aware", PreviewOverrides(localeTag = "ar-XB")),
              "pseudo-bidi",
            )
          val bidiBluePct = pixelMatchPct(bidi, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          assertTrue(
            bidiBluePct >= 0.95,
            "localeTag=ar-XB must plan PseudolocaleOverrideExtensionDesktop so the composition flips " +
              "to RTL; got ${"%.2f".format(bidiBluePct * 100)}% blue — the pseudolocale bag drop is " +
              "back (#4371)",
          )

          // The accent pseudolocale is LTR: it plans the same extension (pseudolocalising
          // `stringResource`) without touching layout direction, so this render must stay red. A
          // blue
          // one would mean the wrap flips direction for every pseudolocale, not just the bidi one.
          val accent =
            renderAndDecode(
              host,
              preview("direction-aware", PreviewOverrides(localeTag = "en-XA")),
              "pseudo-accent",
            )
          val accentRedPct = pixelMatchPct(accent, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            accentRedPct >= 0.95,
            "localeTag=en-XA must stay LTR; got ${"%.2f".format(accentRedPct * 100)}% red",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * `localeTag` must reach `androidx.compose.ui.text.intl.Locale.current` — the locale CMP
       * string resources (`components-resources`) resolve from via `rememberResourceEnvironment()`.
       * On Skiko/desktop that reads the JVM default `Locale`, **not** the
       * `LocalProvidableLocaleList` composition local `localeProviders` sets, so before the fix a
       * `@Preview(locale = "de")` override flipped layout direction but `stringResource(...)` still
       * rendered the base (English) copy — every locale render came out pixel-identical to English.
       * [LocaleAwareSquare] paints its language subtag (green = `de`, blue = `ar`, red = base), so
       * this proves the override now reaches the locale `stringResource` reads. The trailing base
       * render proves [RenderEngine.tearDown] restores the process-global default `Locale` — the
       * switch never leaks past a render.
       */
      test("locale tag override reaches compose resource locale") {
        val outputDir = tempFolder.resolve("renders-locale").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "locale-aware",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "LocaleAwareSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "locale-aware",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          val base = renderAndDecode(host, preview("locale-aware"), "locale-base")
          val german =
            renderAndDecode(
              host,
              preview("locale-aware", PreviewOverrides(localeTag = "de")),
              "locale-de",
            )
          val arabic =
            renderAndDecode(
              host,
              preview("locale-aware", PreviewOverrides(localeTag = "ar")),
              "locale-ar",
            )

          val baseRedPct = pixelMatchPct(base, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            baseRedPct >= 0.95,
            "no override should read the base locale (red); got ${"%.2f".format(baseRedPct * 100)}%",
          )
          val germanGreenPct =
            pixelMatchPct(german, expectedRgb = 0x66BB6A, perChannelTolerance = 8)
          assertTrue(
            germanGreenPct >= 0.95,
            "localeTag=de must reach androidx.compose.ui.text.intl.Locale.current so CMP " +
              "stringResource localizes; got ${"%.2f".format(germanGreenPct * 100)}% green — the " +
              "locale axis is back to rendering English",
          )
          val arabicBluePct = pixelMatchPct(arabic, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          assertTrue(
            arabicBluePct >= 0.95,
            "localeTag=ar must reach Locale.current too; got ${"%.2f".format(arabicBluePct * 100)}% blue",
          )

          // The JVM default Locale switch must not outlive the render: an un-overridden render
          // after
          // two
          // overridden ones reads the base locale (red) again.
          val baseAfter = renderAndDecode(host, preview("locale-aware"), "locale-base-after")
          val baseAfterRedPct =
            pixelMatchPct(baseAfter, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            baseAfterRedPct >= 0.95,
            "the JVM default Locale must be restored after an override render; got " +
              "${"%.2f".format(baseAfterRedPct * 100)}% red",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * Regression guard for the held-session locale leak: `setUp` applies the `localeTag`
       * JVM-default `Locale` override only for the *composition* window, not for the lifetime of
       * the returned `SceneState`. A held interactive/recording session can keep its `SceneState`
       * alive (idle) between renders, and `Locale.setDefault` is process-global — so if the
       * override persisted on the held state, any *other* render in the same daemon during that
       * idle window would inherit the wrong locale and mis-resolve CMP `stringResource(...)`. This
       * asserts the JVM default is already restored by the time `setUp` returns the held scene.
       */
      test("locale override does not outlive the held scene") {
        val outputDir = tempFolder.resolve("renders-locale-held").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val original = java.util.Locale.getDefault()
        val engine = RenderEngine()
        val state =
          engine.setUp(
            RenderSpec(
              previewId = "locale-held",
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "LocaleAwareSquare",
              widthPx = 32,
              heightPx = 32,
              density = 1.0f,
              localeTag = "de",
            ),
          )
        try {
          assertEquals(
            original.language,
            java.util.Locale.getDefault().language,
            "the held scene must not keep the process-global JVM default Locale switched to the " +
              "override — that would leak `de` onto every other render in the daemon until it closed",
          )
        } finally {
          engine.tearDown(state)
          java.util.Locale.setDefault(original)
        }
      }

      test("wallpaper override drives ambient primary color") {
        val outputDir = tempFolder.resolve("renders-wallpaper").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "wallpaper-aware",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "WallpaperAwareSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "wallpaper-aware",
                ),
              ),
          )
        val host =
          PreviewManifestRouter(
            manifest = manifest,
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(WallpaperPreviewOverrideExtension())),
              ),
          )
        host.start()
        try {
          val baseline = renderAndDecode(host, preview("wallpaper-aware"), "wallpaper-baseline")
          val red =
            renderAndDecode(
              host,
              preview("wallpaper-aware", wallpaperBag("#FFFF0000")),
              "wallpaper-red",
            )
          val blue =
            renderAndDecode(
              host,
              preview("wallpaper-aware", wallpaperBag("#FF0000FF")),
              "wallpaper-blue",
            )

          // The ambient primary should differ from the seedless baseline AND between two distinct
          // seeds. The exact derived primary depends on `WallpaperColorScheme`; sampling a single
          // pixel is enough — the fixture paints a solid fill.
          val basePrimary = baseline.getRGB(baseline.width / 2, baseline.height / 2) and 0xFFFFFF
          val redPrimary = red.getRGB(red.width / 2, red.height / 2) and 0xFFFFFF
          val bluePrimary = blue.getRGB(blue.width / 2, blue.height / 2) and 0xFFFFFF
          assertNotEquals(
            basePrimary,
            redPrimary,
            "wallpaper override should change primary vs the seedless baseline",
          )
          assertNotEquals(
            redPrimary,
            bluePrimary,
            "different seeds should yield different primaries",
          )
          // The derived primary for a pure-red seed should still be predominantly red.
          assertTrue(
            ((redPrimary shr 16) and 0xFF) > ((redPrimary shr 8) and 0xFF) &&
              ((redPrimary shr 16) and 0xFF) > (redPrimary and 0xFF),
            "red-seed primary expected red-dominant, got 0x%06X".format(redPrimary),
          )
        } finally {
          host.shutdown()
        }
      }

      test("font scale override reaches local density") {
        val outputDir = tempFolder.resolve("renders-fontscale").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "font-scale",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "FontScaleAwareSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "font-scale",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          val unscaled =
            renderAndDecode(
              host,
              preview("font-scale", PreviewOverrides(fontScale = 1.0f)),
              "fontscale-1",
            )
          val scaled =
            renderAndDecode(
              host,
              preview("font-scale", PreviewOverrides(fontScale = 2.0f)),
              "fontscale-2",
            )

          // FontScaleAwareSquare paints black at fontScale<1.5, white at fontScale>=1.5. The
          // override
          // reaches the composition iff `LocalDensity.current.fontScale` reflects the spec's value.
          val unscaledBlackPct =
            pixelMatchPct(unscaled, expectedRgb = 0x000000, perChannelTolerance = 8)
          val scaledWhitePct =
            pixelMatchPct(scaled, expectedRgb = 0xFFFFFF, perChannelTolerance = 8)
          assertTrue(
            unscaledBlackPct >= 0.95,
            "fontScale=1.0 render should be mostly black; got ${"%.2f".format(unscaledBlackPct * 100)}%",
          )
          assertTrue(
            scaledWhitePct >= 0.95,
            "fontScale=2.0 render should be mostly white; got ${"%.2f".format(scaledWhitePct * 100)}%",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * End-to-end proof that a **named override** (`knob.<key>`) reaches the composition and
       * changes the rendered pixels — the render side of the `/render?knob.<key>=…` serve URL.
       * Renders [OverridableSquare] with no seed (its `fill` knob returns the author-default red)
       * and with a `namedOverrides` seed of blue (the same map the serve layer builds from a knob
       * URL), then asserts the fill actually repainted. Requires the
       * `PreviewOverridesPreviewOverrideExtension` planner registered on the engine — without it
       * the seed never reaches `previewOverrideColor`.
       */
      test("named override changes rendered fill") {
        val outputDir = tempFolder.resolve("renders-named-override").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "overridable",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "OverridableSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "overridable",
                ),
              ),
          )
        val host =
          PreviewManifestRouter(
            manifest = manifest,
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
          )
        host.start()
        try {
          // No seed: the `fill` knob returns its author default (red).
          val default = renderAndDecode(host, preview("overridable"), "named-default")
          val defaultRedPct =
            pixelMatchPct(default, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            defaultRedPct >= 0.95,
            "unseeded fill should be the author-default red; got ${"%.2f".format(defaultRedPct * 100)}%",
          )

          // Seed `fill = #FF42A5F5` (blue) via the namedOverrides bag — the same map a
          // `/render?knob.fill=…` URL builds. It must reach `previewOverrideColor` and repaint the
          // fill.
          val seeded =
            renderAndDecode(
              host,
              preview("overridable", namedBag("fill", "#FF42A5F5")),
              "named-seeded",
            )
          val seededBluePct = pixelMatchPct(seeded, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          assertTrue(
            seededBluePct >= 0.95,
            "seeded fill should repaint blue; got ${"%.2f".format(seededBluePct * 100)}%",
          )
          // The crux of the "does knob.label=Ground actually change anything?" question: the seed
          // must
          // change pixels vs the author default, not silently fall back to it.
          assertNotEquals(
            default.getRGB(default.width / 2, default.height / 2),
            seeded.getRGB(seeded.width / 2, seeded.height / 2),
            "a named override must change the render vs the author default",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * Regression for #4210 — the seed has to be in the controller **before the first composition
       * pass**, not one pass late.
       *
       * [namedOverrideChangesRenderedFill] above cannot catch this: it reads the knob straight into
       * the composition, so a seed applied after the first pass still lands, via the recomposition
       * the snapshot write triggers. A knob captured by a **keyless `remember`** has no second
       * chance — the initializer runs once, on the first pass, and every androidx `remember*State`
       * factory (`rememberTimePickerState`, `rememberDatePickerState`, …) is exactly that shape.
       * When the seed arrived late, a `@OverrideVariant` cell seeding one of those quietly
       * published its unseeded sibling's pixels, with no error and no diff.
       *
       * The baked `:renderer-desktop` lane never had the bug (`DesktopRendererMain` calls
       * `PreviewOverrideController.set` before it composes anything), which is why "baked is right,
       * live is wrong" was the reported shape.
       */
      test("named override reaches a keyless remember on the first composition") {
        val outputDir = tempFolder.resolve("renders-remembered-override").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "remembered",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "RememberedOverridableSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "remembered",
                ),
              ),
          )
        val host =
          PreviewManifestRouter(
            manifest = manifest,
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
          )
        host.start()
        try {
          val seeded =
            renderAndDecode(
              host,
              preview("remembered", namedBag("fill", "#FF42A5F5")),
              "remembered-seeded",
            )
          val bluePct = pixelMatchPct(seeded, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          assertTrue(
            bluePct >= 0.95,
            "a seed captured by a keyless remember must be the seeded blue, not the author default; " +
              "got ${"%.2f".format(bluePct * 100)}% blue",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * Regression for #4209 — the sibling symptom of the same late seed.
       *
       * An animation captures its initial value on the first composition pass. Seeding after that
       * pass doesn't set the value, it *retargets* an animation already sitting on the unseeded one
       * — and a render captures the first frame or two, so the PNG shows the value the seed was
       * supposed to replace. On the live lane that drew `ToggleButton`'s unchecked container with
       * its checked shape (and, at `xs`, a bare rectangle), for exactly the cells whose resting
       * shape differs from their checked shape.
       *
       * Asserted on a colour animation rather than a shape one: the property under test is *when*
       * the seed lands, and both animations take their initial value from the first pass.
       */
      test("named override settles an animated value without animating from the default") {
        val outputDir = tempFolder.resolve("renders-animated-override").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "animated",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "AnimatedOverridableSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "animated",
                ),
              ),
          )
        val host =
          PreviewManifestRouter(
            manifest = manifest,
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
          )
        host.start()
        try {
          val seeded =
            renderAndDecode(
              host,
              preview("animated", namedBag("fill", "#FF42A5F5")),
              "animated-seeded",
            )
          val bluePct = pixelMatchPct(seeded, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          assertTrue(
            bluePct >= 0.95,
            "an animated value must start settled on the seed, not animate to it from the author " +
              "default; got ${"%.2f".format(bluePct * 100)}% blue",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * The `previewId=` one-shot lane — the same bundle-backed live-daemon path as
       * [namedOverrideAppliesOnPreviewIdPayloadPath] — rotates the frame but used to leave the wrap
       * flags on their old axis, so a fixed-width / wrapped-height preview turned portrait kept
       * wrapping height and the measure-and-crop pass sized the axis that was no longer free (#3552
       * review). Asserted on the resolved spec rather than through a render, since the wrap intent
       * is what the crop pass consumes.
       */
      test("preview id payload trades wrap axis with a rotated frame") {
        val baseSpec =
          RenderSpec(
            previewId = "wrapped",
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            functionName = "RedSquare",
            widthPx = 800,
            heightPx = 400,
            wrapHeight = true,
          )
        val host = DesktopHost(previewSpecResolver = { id -> baseSpec.takeIf { id == "wrapped" } })

        val rotated =
          host.specFromPreviewTarget(
            RenderTarget.Preview(
              previewId = "wrapped",
              overrides = PreviewOverrides(orientation = Orientation.PORTRAIT),
            ),
          )

        assertNotNull(rotated)
        assertEquals(400, rotated!!.widthPx)
        assertEquals(800, rotated.heightPx)
        assertTrue(rotated.wrapWidth, "a rotated frame must wrap width instead")
        assertFalse(rotated.wrapHeight, "...and no longer wrap height")

        // Explicit pixels suppress the swap — and pin both axes, so neither is free to wrap.
        //
        // That second half is a **fix**, not a restatement. This lane used to carry the base's wrap
        // intent through untouched, so a caller asking for exactly 400×800 got a render cropped to
        // the
        // composable's intrinsic height instead: the axis it had just pinned wrap-contented anyway.
        // The router and the held-session lane both cleared the flag already (see the shared
        // `RenderSpec.mergedWith`); this lane — the bundle-backed live daemon's — was the one that
        // never was.
        val untouched =
          host.specFromPreviewTarget(
            RenderTarget.Preview(
              previewId = "wrapped",
              overrides =
                PreviewOverrides(
                  widthPx = 400,
                  heightPx = 800,
                  orientation = Orientation.PORTRAIT,
                ),
            ),
          )
        assertEquals(400, untouched!!.widthPx, "explicit pixels suppress the swap")
        assertEquals(800, untouched.heightPx)
        assertFalse(untouched.wrapWidth, "an explicitly sized axis must not wrap")
        assertFalse(untouched.wrapHeight, "...on either axis")
      }

      /**
       * **Regression guard for the `serve` / preview.coo.ee named-override drop.**
       * [namedOverrideChangesRenderedFill] above wires the planner with the *ungated*
       * `PreviewOverrideExtensions(listOf(...))` (its `isActive` defaults to `{ true }`), so it
       * never exercised the `extensions/enable` gate the real bundle-backed live daemon runs under
       * — and a `?knob.label=…` edit silently no-op'd on the deployed preview server while every
       * unit test stayed green.
       *
       * This renders the same seeded `fill` knob through the **production seam**: a real
       * [ExtensionRegistry] whose `compose/overrides` extension is registered but **never enabled**
       * (exactly what `serve` does — only the MCP supervisor enables an allowlist), threading its
       * [ExtensionRegistry.activeOverrideExtensions] into the engine. The named-override host is
       * marked [AlwaysOnPreviewOverrideExtension], so the seed must still apply despite the
       * extension being inactive. Before the fix the gate skipped the planner and the fill fell
       * back to author-default red; the assertion below would fail — which is the deployed bug, now
       * caught in CI.
       */
      test("named override applies through gated registry without enable") {
        val outputDir = tempFolder.resolve("renders-named-override-gated").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "overridable",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "OverridableSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "overridable",
                ),
              ),
          )
        // A real registry with the named-override extension registered but NOT enabled — the exact
        // shape `serve` builds (it never calls extensions/enable). activeOverrideExtensions()
        // returns
        // the gated `isActive` predicate the deployed daemon uses.
        val registry =
          ExtensionRegistry(
            listOf(
              Extension(
                id = "compose/overrides",
                previewOverrideExtensions = listOf(PreviewOverridesPreviewOverrideExtension()),
              ),
            ),
          )
        assertFalse(
          registry.isActive("compose/overrides"),
          "the override extension must be inactive — the whole point of this regression",
        )
        val host =
          PreviewManifestRouter(
            manifest = manifest,
            engine = RenderEngine(previewOverrideExtensions = registry.activeOverrideExtensions()),
          )
        host.start()
        try {
          val seeded =
            renderAndDecode(
              host,
              preview("overridable", namedBag("fill", "#FF42A5F5")),
              "named-seeded-gated",
            )
          val seededBluePct = pixelMatchPct(seeded, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          assertTrue(
            seededBluePct >= 0.95,
            "a named override must apply on the un-enabled (serve) path too; got " +
              "${"%.2f".format(seededBluePct * 100)}% blue — the label/knob drop is back",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * **Regression guard for the `serve` / preview.coo.ee named-override drop.** The
       * bundle-backed live daemon renders via a `previewId=<id>` payload
       * (`JsonRpcServer.renderTargetFor`), which [DesktopHost.dispatchRender] routes through
       * [DesktopHost.specFromPreviewIdPayload] — NOT the `className=`-based [RenderSpec] that every
       * other test here exercises via [PreviewManifestRouter] (the router rewrites `previewId` →
       * `className=…`). That previewId path rebuilt the spec with `base.copy(...)` and **dropped
       * the `overrides=<b64>` extension bag**, so a `?knob.<key>=…` edit silently no-op'd on the
       * deployed server while display axes (fontScale / uiMode / …) still applied — the exact
       * deployed bug. Drive [DesktopHost] directly with a bare previewId payload carrying a seeded
       * `fill` knob and assert the fill actually repaints; before the fix the bag never reached the
       * render and it stayed author-default red.
       */
      test("named override applies on preview id payload path") {
        val outputDir = tempFolder.resolve("renders-previewid-override").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseSpec =
          RenderSpec(
            previewId = "overridable",
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            functionName = "OverridableSquare",
            widthPx = 32,
            heightPx = 32,
            density = 1.0f,
          )
        // A real DesktopHost (not the PreviewManifestRouter subclass), so a `previewId=…` payload
        // with
        // NO `className=` takes the specFromPreviewIdPayload branch — the serve/bundle-daemon path.
        val host =
          DesktopHost(
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
            previewSpecResolver = { id -> baseSpec.takeIf { id == "overridable" } },
          )
        host.start()
        try {
          val request =
            RenderRequest.Render(target = preview("overridable", namedBag("fill", "#FF42A5F5")))
          val result = host.submit(request, timeoutMs = 30_000)
          assertNotNull(result.artifact.pathOrNull(), "pngPath must be populated")
          val png =
            ByteArrayInputStream(File(result.artifact.pathOrNull()!!).readBytes()).use {
              ImageIO.read(it)
            }
          val bluePct = pixelMatchPct(png, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          assertTrue(
            bluePct >= 0.95,
            "a named override on the previewId payload path must repaint blue; got " +
              "${"%.2f".format(bluePct * 100)}% — the serve knob-drop is back",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * End-to-end proof for the **parameter-knob** override format: a seed in
       * `renderNow.overrides.namedOverrides` reaches a preview's own defaulted value parameter and
       * changes the rendered pixels. Same wire as the `previewOverride*` test above — one seed map
       * serves both formats — but the value arrives as an ordinary argument rather than through the
       * process-static controller, so nothing in [KnobbedSquare]'s body knows a harness exists.
       *
       * Only `topArgb` is seeded, and the assertion checks **both** bands. The top proves the seed
       * bound; the bottom proves the unseeded position still ran its compiled default expression
       * rather than being passed a zero — that is Kotlin's synthetic `$default` mask doing its job,
       * and it is the whole reason a client can edit one knob of a preview that declares five
       * without having to send the other four.
       */
      test("parameter knob seeds one parameter") {
        val outputDir = tempFolder.resolve("renders-parameter-knob").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseSpec =
          RenderSpec(
            previewId = "knobbed",
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            functionName = "KnobbedSquare",
            widthPx = 32,
            heightPx = 32,
            density = 1.0f,
            knobs =
              listOf(
                PreviewKnobDto("topArgb", 0, "LONG"),
                PreviewKnobDto("bottomArgb", 1, "LONG"),
                PreviewKnobDto("label", 2, "STRING"),
              ),
          )
        val host =
          DesktopHost(
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
            previewSpecResolver = { id -> baseSpec.takeIf { id == "knobbed" } },
          )
        host.start()
        try {
          val blue = 0xFF42A5F5L
          val request =
            RenderRequest.Render(target = preview("knobbed", textBag("topArgb" to blue.toString())))
          val result = host.submit(request, timeoutMs = 30_000)
          assertNotNull(result.artifact.pathOrNull(), "pngPath must be populated")
          val png =
            ByteArrayInputStream(File(result.artifact.pathOrNull()!!).readBytes()).use {
              ImageIO.read(it)
            }
          val bluePct = pixelMatchPct(png, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          val greenPct = pixelMatchPct(png, expectedRgb = 0x66BB6A, perChannelTolerance = 8)
          assertTrue(
            bluePct >= 0.4,
            "the seeded `topArgb` knob must repaint the top band blue; got " +
              "${"%.2f".format(bluePct * 100)}% blue",
          )
          assertTrue(
            greenPct >= 0.4,
            "the unseeded `bottomArgb` knob must keep its compiled default green; got " +
              "${"%.2f".format(greenPct * 100)}% green — the \$default mask dropped the default",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * The other half of the format, and the last thing between a `previewOverride*` preview and a
       * parameter-knob one: after the render, the preview's knobs are **declared** — through the
       * same `PreviewOverrideController` channel `previewOverride*` records into, so the bundle
       * sidecar, `data/fetch?kind=compose/overrides` and a viewer's control list all pick them up
       * with no change of their own.
       *
       * Reading the controller rather than a fetch result is deliberate: it is the point where the
       * two formats converge, and on this backend it is also what the registry reads (there is no
       * sandbox, so the in-classloader controller IS the source of truth — see
       * `PreviewOverridesDataProductRegistry.readDeclarationsAcrossClassloaders`).
       *
       * The assertion covers the pair a control needs and a render cannot supply on its own:
       * `default` is what the author wrote, so a viewer can offer "reset"; `current` is what is in
       * force, so the field agrees with the pixels beside it.
       */
      test("parameter knobs are declared for the viewer after the render") {
        val outputDir = tempFolder.resolve("renders-parameter-knob-declared").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseSpec =
          RenderSpec(
            previewId = "knobbed",
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            functionName = "KnobbedSquare",
            widthPx = 32,
            heightPx = 32,
            density = 1.0f,
            // Exactly what `renderSpecFromInfo` reads out of `previews.json`, defaults included.
            knobs =
              listOf(
                PreviewKnobDto("topArgb", 0, "LONG", "4293874512"),
                PreviewKnobDto("bottomArgb", 1, "LONG", "4284922730"),
                PreviewKnobDto("label", 2, "STRING", "hi"),
              ),
          )
        val host =
          DesktopHost(
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
            previewSpecResolver = { id -> baseSpec.takeIf { id == "knobbed" } },
          )
        host.start()
        try {
          val blue = 0xFF42A5F5L
          host.submit(
            RenderRequest.Render(
              target = preview("knobbed", textBag("topArgb" to blue.toString())),
            ),
            timeoutMs = 30_000,
          )

          val declared =
            ee.schimke.composeai.overrides.PreviewOverrideController.declarations().associateBy {
              it.key
            }
          assertEquals(
            setOf("topArgb", "bottomArgb", "label"),
            declared.keys,
            "every knob with a recoverable default must be declared",
          )
          // `Long` has no declaration type of its own, so it rides as text — the control is a text
          // field rather than a number field, and nothing else changes.
          assertEquals(
            PreviewOverrideValue.StringValue("4293874512"),
            declared.getValue("topArgb").default,
          )
          assertEquals(
            PreviewOverrideValue.StringValue(blue.toString()),
            declared.getValue("topArgb").current,
            "the seeded knob's `current` must be the value actually rendered",
          )
          assertEquals(
            PreviewOverrideValue.StringValue("4284922730"),
            declared.getValue("bottomArgb").current,
            "an unseeded knob's `current` is its author default",
          )
          assertEquals(PreviewOverrideValue.StringValue("hi"), declared.getValue("label").current)
        } finally {
          host.shutdown()
        }
      }

      /**
       * The unseeded baseline for [parameterKnobSeedsOneParameter]: with no override bag at all,
       * [KnobbedSquare] renders both compiled defaults. Without this the test above could pass on a
       * renderer that ignored the seed entirely and happened to paint blue for some other reason.
       */
      test("parameter knob preview renders its defaults unseeded") {
        val outputDir = tempFolder.resolve("renders-parameter-knob-default").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseSpec =
          RenderSpec(
            previewId = "knobbed",
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            functionName = "KnobbedSquare",
            widthPx = 32,
            heightPx = 32,
            density = 1.0f,
            knobs = listOf(PreviewKnobDto("topArgb", 0, "LONG")),
          )
        val host =
          DesktopHost(
            engine =
              RenderEngine(
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
            previewSpecResolver = { id -> baseSpec.takeIf { id == "knobbed" } },
          )
        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(target = RenderTarget.Preview(previewId = "knobbed")),
              30_000,
            )
          assertNotNull(result.artifact.pathOrNull(), "pngPath must be populated")
          val png =
            ByteArrayInputStream(File(result.artifact.pathOrNull()!!).readBytes()).use {
              ImageIO.read(it)
            }
          assertTrue(
            pixelMatchPct(png, expectedRgb = 0xEF5350, perChannelTolerance = 8) >= 0.4,
            "an unseeded parameter-knob preview must render its author defaults (red top band)",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * End-to-end proof that a `themeProvider` override wraps an arbitrary preview in an
       * app-declared `@ThemeCatalog` theme (the render side of the serve viewer's declared-theme
       * selector). Renders [WallpaperAwareSquare] — which paints the *ambient*
       * `MaterialTheme.colorScheme.primary` with no inner theme of its own — with no override (the
       * M3 default primary) and with `themeProvider = <BluePrimaryThemeProvider FQN>`, then asserts
       * the fill actually repainted to that theme's blue primary. The wrapper resolves off the
       * render classloader through the same `loadPreviewWrapperClass` → `Wrap` path
       * `@PreviewWrapper` uses, so no manifest wrapper is needed.
       */
      test("theme provider override wraps preview in declared theme") {
        val outputDir = tempFolder.resolve("renders-theme-provider").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "ambient-primary",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "WallpaperAwareSquare",
                  widthPx = 200,
                  heightPx = 120,
                  density = 1.0f,
                  outputBaseName = "ambient-primary",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          val default = renderAndDecode(host, preview("ambient-primary"), "theme-default")
          val themed =
            renderAndDecode(
              host,
              preview(
                "ambient-primary",
                themeProviderBag("ee.schimke.composeai.daemon.BluePrimaryThemeProvider"),
              ),
              "theme-blue",
            )

          // The declared theme's primary (0xFF1565C0) should dominate the themed render...
          val themedBluePct = pixelMatchPct(themed, expectedRgb = 0x1565C0, perChannelTolerance = 8)
          assertTrue(
            themedBluePct >= 0.95,
            "themeProvider render should paint the declared theme's blue primary; got ${"%.2f".format(themedBluePct * 100)}%",
          )
          // ...and the render must differ from the un-themed M3 default, not silently fall back to
          // it.
          assertNotEquals(
            default.getRGB(default.width / 2, default.height / 2),
            themed.getRGB(themed.width / 2, themed.height / 2),
            "a themeProvider override must change the render vs the default theme",
          )

          // Emit before/after PNGs for the PR's visual evidence (mirrors
          // RenderEngineClearBackgroundTest's `build/clearbg-evidence/`): the default M3 primary vs
          // the
          // declared theme's blue primary, proving `themeProvider` re-renders under the chosen
          // theme.
          val evidenceDir = File("build/theme-evidence").apply { mkdirs() }
          ImageIO.write(default, "png", File(evidenceDir, "ambient-primary-default.png"))
          ImageIO.write(themed, "png", File(evidenceDir, "ambient-primary-themed.png"))
        } finally {
          host.shutdown()
        }
      }

      /**
       * A `themeProvider` override must NEST around a **structural** `@PreviewWrapper` rather than
       * replace it.
       *
       * Replacing is right for the ordinary case — a declared wrapper is nearly always the
       * preview's own theme, and swapping it is exactly what the viewer's theme selector is for
       * ([themeProviderOverrideWrapsPreviewInDeclaredTheme] above). It is wrong when the wrapper
       * installs the surface the body composes against: dropping
       * `@PreviewWrapper(RemotePreviewWrapper::class)` leaves a `RemoteBox` / `RemoteColumn` /
       * `RemoteRow` body on the plain UI applier and the render dies with `IllegalStateException:
       * Invalid applier`. That is what took out every `meshcore-mobile` widget preview once the
       * serve theme optimiser began pre-rendering each preview under each declared `@ThemeCatalog`
       * theme.
       *
       * [RequiredEnvironmentWrapper] stands in for the RemoteCompose wrapper — declared structural
       * on this classpath by [FixtureStructuralWrapperProvider], and its [WrapperRequiredSquare]
       * body `check`s the local it installs, so a replaced wrapper fails the render the same way
       * the applier mismatch does. The body then paints the ambient primary, so the blue fill
       * proves the theme is the OUTER wrapper of the two.
       */
      test("theme provider override nests around structural wrapper") {
        val outputDir = tempFolder.resolve("renders-structural-theme").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "structural",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "WrapperRequiredSquare",
                  widthPx = 200,
                  heightPx = 120,
                  density = 1.0f,
                  outputBaseName = "structural",
                  // The wrapper FQN only travels nested, exactly as the gradle plugin writes it.
                  params =
                    PreviewParamsEntry(
                      wrapperClassName = "ee.schimke.composeai.daemon.RequiredEnvironmentWrapper",
                    ),
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          // Renders at all → the structural wrapper survived the override (before the fix this
          // threw
          // "Required app preview environment was not installed" and produced no PNG)...
          val themed =
            renderAndDecode(
              host,
              preview(
                "structural",
                themeProviderBag("ee.schimke.composeai.daemon.BluePrimaryThemeProvider"),
              ),
              "structural-themed",
            )
          // ...and the theme composed OUTSIDE it, so the body reads the declared theme's primary.
          val bluePct = pixelMatchPct(themed, expectedRgb = 0x1565C0, perChannelTolerance = 8)
          assertTrue(
            bluePct >= 0.95,
            "a themeProvider override must still apply around a structural wrapper; got " +
              "${"%.2f".format(bluePct * 100)}% of the declared theme's blue primary",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * A stale / misspelled `themeProvider` must fall back to the preview's declared
       * `@PreviewWrapper`, not strip it (which would drop a required wrapper and misrender — the
       * case a shared URL with a removed provider hits). The manifest pins `wrapperClassName =
       * BluePrimaryThemeProvider` (blue), and the request supplies a bogus `themeProvider` FQN; the
       * render must still be blue (declared wrapper applied), not the un-wrapped M3 default.
       */
      test("bad theme provider falls back to declared wrapper") {
        val outputDir = tempFolder.resolve("renders-theme-fallback").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "wrapped-ambient",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "WallpaperAwareSquare",
                  widthPx = 48,
                  heightPx = 48,
                  density = 1.0f,
                  outputBaseName = "wrapped-ambient",
                  // The preview's own declared @PreviewWrapper (blue), threaded into the render
                  // spec
                  // via
                  // the resolver — so a bad themeProvider must fall back to THIS, not strip it.
                  params =
                    PreviewParamsEntry(
                      wrapperClassName = "ee.schimke.composeai.daemon.BluePrimaryThemeProvider",
                    ),
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          val bogus =
            renderAndDecode(
              host,
              preview(
                "wrapped-ambient",
                themeProviderBag("ee.schimke.composeai.daemon.NoSuchThemeProvider"),
              ),
              "bad-theme",
            )
          // Declared wrapper (blue) still applied — the bogus override didn't strip it.
          val bluePct = pixelMatchPct(bogus, expectedRgb = 0x1565C0, perChannelTolerance = 8)
          assertTrue(
            bluePct >= 0.95,
            "a bad themeProvider must fall back to the declared @PreviewWrapper (blue); got ${"%.2f".format(bluePct * 100)}%",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * Regression for yschimke/wear-m3-catalog#33 — the **held** (Live stream) lane has to seed a
       * variant too, not only the one-shot `renderNow` lane.
       *
       * `renderSpecFromInfo` resolves a synthetic `@OverrideVariant` preview's `previews.json` seed
       * into `RenderSpec.overrides.namedOverrides`, and `specFromPreviewIdPayload` layers a
       * per-render bag over it — that is the path
       * [discoveredOverrideVariantKeepsItsOwnFigmaSvgAndState] covers. `interactive/start` (what
       * the viewer's **Live (stream)** toggle opens) goes through `applyOverrides` instead, which
       * adapted the spec into a [PreviewOverrideBaseSpec] naming only a couple of the bag's fields.
       * The seed was not among them, so the held scene composed the variant's *base* state while
       * the baked PNG beside it showed the variant: `switchbutton__ideal__split` drew the un-split
       * switch the moment a reader ticked Live.
       *
       * Renders both ids through a held session and asserts the pixels differ the way the seed says
       * they should — the base red, the variant its seeded blue.
       */
      test("held session seeds an override variant with no per render bag") {
        val outputDir = tempFolder.resolve("renders-held-override-variant").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseId = "OverridableSquare_Light"
        val variantId = "OverridableSquare_Light_VARIANT_blue"
        fun info(id: String, overrides: OverrideVariantSpec? = null) =
          PreviewInfoDto(
            id = id,
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            methodName = "OverridableSquare",
            params = PreviewParamsDto(widthDp = 32, heightDp = 32, density = 1.0f),
            overrides = overrides,
          )
        val byId =
          listOf(
              info(baseId),
              info(
                variantId,
                OverrideVariantSpec(
                  name = "blue",
                  seeds =
                    listOf(
                      OverrideSeed(key = "fill", kind = OverrideSeedKind.COLOR, raw = "#FF42A5F5"),
                    ),
                ),
              ),
            )
            .associate { it.id to renderSpecFromInfo(it) }
        val host =
          DesktopHost(
            engine =
              RenderEngine(
                outputDir = outputDir,
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
            previewSpecResolver = byId::get,
          )
        host.start()
        try {
          // The viewer opens Live with the display fields only — no `knob.*` in the bag at all,
          // which
          // is precisely the case the dropped seed made indistinguishable from the primary.
          val base = heldRender(host, baseId, "held-base")
          val variant = heldRender(host, variantId, "held-variant")

          val basePct = pixelMatchPct(base, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            basePct >= 0.95,
            "the un-seeded base must hold its author-default red; got ${"%.2f".format(basePct * 100)}%",
          )
          val variantPct = pixelMatchPct(variant, expectedRgb = 0x42A5F5, perChannelTolerance = 8)
          assertTrue(
            variantPct >= 0.95,
            "the held variant must compose its baked seed (blue), not the base state; got " +
              "${"%.2f".format(variantPct * 100)}%",
          )
          assertNotEquals(
            base.getRGB(base.width / 2, base.height / 2),
            variant.getRGB(variant.width / 2, variant.height / 2),
            "a variant browsed live must not render identically to its primary",
          )
        } finally {
          host.shutdown()
        }
      }

      /** Regression for #4937: opening a focused variant in Live must keep its focus ring/state. */
      test("held session drives focused override variant") {
        val outputDir = tempFolder.resolve("renders-held-focused-variant").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseId = "InteractionSquare_Light"
        val focusedId = "InteractionSquare_Light_VARIANT_focused"
        fun info(id: String, overrides: OverrideVariantSpec? = null) =
          PreviewInfoDto(
            id = id,
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            methodName = "InteractionStateSquare",
            params = PreviewParamsDto(widthDp = 32, heightDp = 32, density = 1.0f),
            overrides = overrides,
          )
        val infos =
          listOf(
            info(baseId),
            info(
              focusedId,
              OverrideVariantSpec(
                name = "focused",
                interaction = OverrideVariantInteraction.Focused,
              ),
            ),
          )
        val previewsJson =
          tempFolder.resolve("previews-held-focused.json").apply { createNewFile() }
        previewsJson.writeText(
          """
      {"previews":[
        {"id":"$baseId","functionName":"InteractionStateSquare",
         "className":"ee.schimke.composeai.daemon.RedFixturePreviewsKt"},
        {"id":"$focusedId","functionName":"InteractionStateSquare",
         "className":"ee.schimke.composeai.daemon.RedFixturePreviewsKt",
         "overrides":{"name":"focused","seeds":[],"interaction":"Focused"}}
      ]}
      """
            .trimIndent(),
        )
        val previousPreviewsJson = System.getProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP)
        System.setProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP, previewsJson.absolutePath)
        val byId = infos.associate { it.id to renderSpecFromInfo(it) }
        val host =
          DesktopHost(
            engine =
              RenderEngine(
                outputDir = outputDir,
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(FocusPreviewOverrideExtension())),
              ),
            previewSpecResolver = byId::get,
          )
        host.start()
        try {
          val base = heldRender(host, baseId, "held-focus-base")
          val focused = heldRender(host, focusedId, "held-focus-variant")

          System.getenv("HELD_FOCUS_DEMO_DIR")
            ?.takeIf { it.isNotBlank() }
            ?.let { dir ->
              val target = File(dir).also { it.mkdirs() }
              ImageIO.write(base, "png", target.resolve("before.png"))
              ImageIO.write(focused, "png", target.resolve("after.png"))
            }

          val basePct = pixelMatchPct(base, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(basePct >= 0.95, "the base must remain unfocused red")
          val focusedPct = pixelMatchPct(focused, expectedRgb = 0xFFA726, perChannelTolerance = 8)
          assertTrue(
            focusedPct >= 0.95,
            "the held focused variant must receive real focus; got " +
              "${"%.2f".format(focusedPct * 100)}% focused pixels",
          )
        } finally {
          host.shutdown()
          if (previousPreviewsJson == null) {
            System.clearProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP)
          } else {
            System.setProperty(PreviewIndex.PREVIEWS_JSON_PATH_PROP, previousPreviewsJson)
          }
        }
      }

      /**
       * The reported shape of yschimke/wear-m3-catalog#33, on a fixture whose two states differ
       * *structurally*: [SplittableSwitchRow] draws one tap target unseeded and two when `split` is
       * seeded true.
       *
       * [heldSessionSeedsAnOverrideVariantWithNoPerRenderBag] above is the rigorous assertion (a
       * flat fill, matched per-pixel); this one is the legible one — the frames a reader compares.
       * With the seed dropped, the variant's held frame was **byte-identical** to its primary's,
       * which is why the bug read as "in Live mode the split switch becomes the normal one" rather
       * than as an error.
       *
       * Set `HELD_VARIANT_DEMO_DIR` to write both frames out; that is how
       * `docs/evidence/live-variant-seed/` is regenerated.
       */
      test("held session seeds the split variant the issue reported") {
        val outputDir = tempFolder.resolve("renders-held-split-variant").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        val baseId = "SplittableSwitchRow_Light"
        val variantId = "SplittableSwitchRow_Light_VARIANT_split"
        fun info(id: String, overrides: OverrideVariantSpec? = null) =
          PreviewInfoDto(
            id = id,
            className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            methodName = "SplittableSwitchRow",
            params = PreviewParamsDto(widthDp = 200, heightDp = 64, density = 2.0f),
            overrides = overrides,
          )
        val byId =
          listOf(
              info(baseId),
              info(
                variantId,
                OverrideVariantSpec(
                  name = "split",
                  seeds =
                    listOf(
                      OverrideSeed(key = "split", kind = OverrideSeedKind.BOOLEAN, raw = "true"),
                    ),
                ),
              ),
            )
            .associate { it.id to renderSpecFromInfo(it) }
        val host =
          DesktopHost(
            engine =
              RenderEngine(
                outputDir = outputDir,
                previewOverrideExtensions =
                  PreviewOverrideExtensions(listOf(PreviewOverridesPreviewOverrideExtension())),
              ),
            previewSpecResolver = byId::get,
          )
        host.start()
        try {
          val primary = heldRender(host, baseId, "held-split-primary")
          val variant = heldRender(host, variantId, "held-split-variant")

          System.getenv("HELD_VARIANT_DEMO_DIR")
            ?.takeIf { it.isNotBlank() }
            ?.let { dir ->
              val target = File(dir).also { it.mkdirs() }
              ImageIO.write(primary, "png", File(target, "primary.png"))
              ImageIO.write(variant, "png", File(target, "variant.png"))
            }

          assertNotEquals(
            pixelSignature(primary),
            pixelSignature(variant),
            "a variant whose seed changes the component's structure must not render as its primary",
          )
        } finally {
          host.shutdown()
        }
      }
    }
}

/** Cheap whole-frame identity — enough to say "these two renders are the same picture". */
private fun pixelSignature(img: java.awt.image.BufferedImage): String {
  val digest = java.security.MessageDigest.getInstance("SHA-256")
  for (y in 0 until img.height) {
    for (x in 0 until img.width) {
      val rgb = img.getRGB(x, y)
      digest.update(byteArrayOf((rgb shr 16).toByte(), (rgb shr 8).toByte(), rgb.toByte()))
    }
  }
  return digest.digest().joinToString("") { "%02x".format(it) }
}

/** One frame off a held ([DesktopHost.acquireInteractiveSession]) session — the Live lane. */
private fun heldRender(
  host: DesktopHost,
  previewId: String,
  label: String,
): java.awt.image.BufferedImage {
  val session =
    host.acquireInteractiveSession(
      previewId = previewId,
      classLoader = object {}.javaClass.classLoader ?: ClassLoader.getSystemClassLoader(),
    )
  try {
    val result = session.render(requestId = RenderHost.nextRequestId())
    assertNotNull(result.artifact.pathOrNull(), "$label: pngPath must be populated")
    val pngFile = File(result.artifact.pathOrNull()!!)
    assertTrue(pngFile.exists(), "$label: rendered PNG must exist")
    return ByteArrayInputStream(pngFile.readBytes()).use { ImageIO.read(it) }
      ?: error("$label: PNG failed to decode")
  } finally {
    session.close()
  }
}

private fun renderAndDecode(
  host: PreviewManifestRouter,
  target: RenderTarget,
  label: String,
): java.awt.image.BufferedImage {
  val request = RenderRequest.Render(target = target)
  val result = host.submit(request, timeoutMs = 30_000)
  assertNotNull(result.artifact.pathOrNull(), "$label: pngPath must be populated")
  val pngFile = File(result.artifact.pathOrNull()!!)
  assertTrue(pngFile.exists(), "$label: rendered PNG must exist")
  return ByteArrayInputStream(pngFile.readBytes()).use { ImageIO.read(it) }
    ?: error("$label: PNG failed to decode")
}

/**
 * Returns the fraction of pixels in [img] whose RGB channels are within [perChannelTolerance] of
 * the expected `0xRRGGBB` colour. Inlined here rather than imported from the harness's `PixelDiff`
 * to avoid the same circular dep that [RenderEngineTest]'s helper sidesteps.
 */
private fun wallpaperBag(seedColor: String): PreviewOverrides =
  PreviewOverrides(wallpaper = WallpaperOverride(seedColor = seedColor))

/** A base64 `overrides=` bag carrying a single `themeProvider` FQN. */
private fun themeProviderBag(fqn: String): PreviewOverrides = PreviewOverrides(themeProvider = fqn)

/** A base64 `overrides=` bag carrying a single named colour knob (`key = argb`). */
private fun namedBag(key: String, argb: String): PreviewOverrides =
  PreviewOverrides(namedOverrides = mapOf(key to PreviewOverrideValue.ColorValue(argb)))

/**
 * A `namedOverrides` bag of plain **text** values — the shape a parameter-knob seed takes.
 * [encodeNamedBag]'s `ColorValue` has no parameter-knob equivalent (`Color` is not a seedable
 * kind), so a colour seed is deliberately dropped by `PreviewKnobSeeds` and cannot drive one.
 */
private fun textBag(vararg entries: Pair<String, String>): PreviewOverrides =
  PreviewOverrides(
    namedOverrides = entries.associate { (k, v) -> k to PreviewOverrideValue.StringValue(v) },
  )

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
