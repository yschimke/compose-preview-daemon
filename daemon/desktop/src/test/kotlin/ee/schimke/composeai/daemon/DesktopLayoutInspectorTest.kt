@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package ee.schimke.composeai.daemon

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.paint
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorBounds
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorNode
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorPayload
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/**
 * Pins the desktop `layout/inspector` producer (issue #1903). Before this the desktop backend
 * registered [LayoutInspectorDataProductRegistry] but never wrote `layout-inspector.json`, so the
 * kind degraded to `NotAvailable` on `data/fetch` — `layout/inspector` was Android-only. This
 * drives the CMP-portable [LayoutInspectorDataProducer.writeArtifacts] overload against a real
 * [ImageComposeScene] and asserts the produced tree carries the structural facts (a non-empty
 * subtree with bounds + size) and the resolved design `tokens` the shared [ModifierTokenResolver]
 * now mirrors across both products. Companion to [DesktopSemanticsTokensTest].
 */
val DesktopLayoutInspectorTest by testSuite {
  testFixture {
    object {
        lateinit var rootDir: File

        fun setUp() {
          rootDir = Files.createTempDirectory("desktop-layout-inspector").toFile()
        }

        fun tearDown() {
          rootDir.deleteRecursively()
        }

        fun writeAndRead(
          previewId: String = "preview",
          density: Float = 1.0f,
          content: @Composable () -> Unit,
        ): LayoutInspectorNode {
          val scene =
            ImageComposeScene(
              width = 400,
              height = 400,
              density = Density(density),
              content = content,
            )
          try {
            scene.render()
            val root: SemanticsNode = scene.semanticsOwners.first().unmergedRootSemanticsNode
            LayoutInspectorDataProducer.writeArtifacts(
              rootDir = rootDir,
              previewId = previewId,
              root = root,
              density = density,
            )
          } finally {
            scene.close()
          }
          val file = rootDir.resolve(previewId).resolve(LayoutInspectorDataProducer.FILE)
          assertTrue(file.exists(), "expected $file to be written")
          return Json.decodeFromString(LayoutInspectorPayload.serializer(), file.readText()).root
        }

        /**
         * Tier 1 capture: an `Icon` backed by an `ImageVector` paints through a `VectorPainter`;
         * the inspector must reflect its path tree into `vectorGraphic` (in the vector's 24×24
         * viewport) so the figma-svg export can emit `<path>`s instead of a raster crop. Exercises
         * the reflection against the real androidx
         * VectorPainter/VectorComponent/PathComponent/PathNode classes.
         *
         * Shared by the geometry and fill-colour tests below: this `ImageComposeScene` →
         * `LayoutInspectorDataProducer` path has no other end-to-end coverage (the sibling vector
         * tests drive synthetic models or lower-level extraction), and losing it would let a
         * vector-capture regression through CI.
         */
        fun captureStarIconNode(tint: Color = Color.Unspecified): LayoutInspectorNode {
          val star =
            ImageVector.Builder(
                defaultWidth = 24.dp,
                defaultHeight = 24.dp,
                viewportWidth = 24f,
                viewportHeight = 24f,
              )
              .apply {
                path(fill = SolidColor(Color(0xFF112233))) {
                  moveTo(12f, 0f)
                  lineTo(15f, 9f)
                  lineTo(24f, 9f)
                  lineTo(17f, 14f)
                  lineTo(20f, 24f)
                  lineTo(12f, 18f)
                  lineTo(4f, 24f)
                  lineTo(7f, 14f)
                  lineTo(0f, 9f)
                  lineTo(9f, 9f)
                  close()
                }
              }
              .build()

          val root = writeAndRead { Icon(star, "star", Modifier.size(48.dp), tint = tint) }

          val node = root.firstWhere { it.vectorGraphic != null }
          assertNotNull(node, "an ImageVector-backed Icon must carry a captured vectorGraphic")
          return node!!
        }
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("writes a non empty layout tree on desktop") {
        val root = writeAndRead {
          Box(Modifier.testTag("card").size(120.dp, 60.dp).background(Color.White)) {
            Text("hello")
          }
        }

        // The root is produced and carries a real measured size + a populated subtree — proving the
        // reflection walk reaches `LayoutNode` children after `scene.render()` Z-sorts the tree.
        assertTrue(root.size.width > 0, "root must have a measured width")
        assertTrue(root.children.isNotEmpty(), "root must have a non-empty subtree")
      }

      test("captures effective graphics layer alpha") {
        val root = writeAndRead {
          Box(
            Modifier.testTag("layer")
              .size(80.dp, 40.dp)
              .graphicsLayer {
                alpha = 0.25f
                scaleX = 0.5f
                scaleY = 0.75f
                translationX = 7f
                translationY = 9f
              }
              .background(Color.Red),
          )
        }

        val layer = root.firstWhere { it.tokens?.backgroundColor == "#FFFF0000" }
        assertNotNull(layer, "the transformed layer must be captured")
        assertEquals(0.25, layer!!.tokens!!.opacity!!, 0.001, "effective graphicsLayer alpha")
        val graphicsLayer =
          layer.modifiers.firstOrNull {
            it.name == "graphicsLayer" || it.name.contains("GraphicsLayer")
          }
        assertEquals("0.25", graphicsLayer?.properties?.get("alpha"), "ordered graphicsLayer alpha")
        // Translation and scale are already applied by LayoutCoordinates.boundsIn(root), so the
        // exporter must not apply them a second time.
        assertEquals(
          LayoutInspectorBounds(left = 27, top = 14, right = 67, bottom = 44),
          layer.bounds,
        )
      }

      test("captures an imagevector icon as editable vector paths") {
        val graphic = captureStarIconNode().vectorGraphic!!
        assertEquals(24f, graphic.viewportWidth, 0.01f)
        assertEquals(24f, graphic.viewportHeight, 0.01f)
        assertEquals(1, graphic.paths.size, "one path captured")
        val path = graphic.paths.first()
        assertTrue(path.pathData.startsWith("M12 0"), "path starts at the star tip")
        assertTrue(path.pathData.trimEnd().endsWith("Z"), "path is closed")
      }

      test("resolves the solid fill on a captured vector path") {
        val path = captureStarIconNode().vectorGraphic!!.paths.first()
        assertEquals("#FF112233", path.fillArgb, "solid fill resolved")
      }

      test("resolves an external tint on a captured vector path") {
        val path = captureStarIconNode(tint = Color(0xFFAABBCC)).vectorGraphic!!.paths.first()
        assertEquals("#FFAABBCC", path.fillArgb, "external tint resolved")
      }

      test("resolves container tokens onto layout inspector nodes") {
        val root = writeAndRead {
          Box(
            Modifier.testTag("card")
              .background(Color(0xFF006A60), RoundedCornerShape(12.dp))
              .padding(16.dp),
          ) {
            Text("Card body")
          }
        }

        val card = root.firstWhere { it.tokens?.backgroundColor == "#FF006A60" }
        assertNotNull(card, "a node must carry the resolved background token")
        val tokens = card!!.tokens!!
        assertEquals("12.0dp", tokens.cornerRadius)
        assertEquals("16.0dp", tokens.padding?.start)
        assertEquals("16.0dp", tokens.padding?.bottom)
      }

      test("resolves a solid painter fill as the background token") {
        // Wear M3's `Button`/`Card`/`FilledTonalButton` fill their container via `Modifier.paint`
        // with
        // a `ColorPainter(containerColor)` (through the wear `surface()` helper), NOT via
        // `Modifier.background` — so the resolver must read a solid `ColorPainter` painter fill as
        // the
        // background, otherwise every wear container fill drops out of the figma-svg export
        // (#1985).
        val root = writeAndRead {
          Box(
            Modifier.testTag("surface").size(120.dp, 52.dp).paint(ColorPainter(Color(0xFFE9DDFF))),
          ) {
            Text("Filled")
          }
        }

        val filled = root.firstWhere { it.tokens?.backgroundColor == "#FFE9DDFF" }
        assertNotNull(
          filled,
          "a `Modifier.paint(ColorPainter)` fill must resolve as the background",
        )
      }

      test("leaves a bitmap painter fill unresolved for the raster path") {
        // A non-solid painter (an `Image`/`Icon`'s bitmap or vector art) has no single fill colour,
        // so
        // the painter branch must NOT invent a flat background for it — those nodes stay on the
        // raster
        // path. Only a `ColorPainter` yields a token.
        val root = writeAndRead {
          Box(Modifier.testTag("art").size(40.dp, 40.dp).paint(BitmapPainter(ImageBitmap(4, 4))))
        }

        val anyBackground = root.firstWhere { it.tokens?.backgroundColor != null }
        assertTrue(anyBackground == null, "a bitmap painter must not resolve to a background token")
      }

      test("folds paint alpha into the resolved background token") {
        // `Modifier.paint(painter, alpha = …)` scales the painter's opacity at draw time, so a
        // half-alpha fill must export as a half-alpha colour rather than an opaque rectangle.
        val root = writeAndRead {
          Box(
            Modifier.testTag("faded")
              .size(40.dp, 40.dp)
              .paint(ColorPainter(Color(0xFFFF0000)), alpha = 0.5f),
          )
        }

        // 0xFF * 0.5 = 127.5 → 0x80 alpha over the opaque red.
        val faded = root.firstWhere { it.tokens?.backgroundColor == "#80FF0000" }
        assertNotNull(faded, "Modifier.paint alpha must fold into the resolved background alpha")
      }

      test("carries brush background identity when inspector properties are absent") {
        val root = writeAndRead {
          Box(
            Modifier.testTag("gradient")
              .size(120.dp, 40.dp)
              .background(Brush.horizontalGradient(listOf(Color.Red, Color.Blue))),
          )
        }

        val gradient = root.firstWhere { node ->
          node.modifiers.any {
            it.name == "BackgroundElement" && it.properties["brush"]?.contains("Gradient") == true
          }
        }
        assertNotNull(
          gradient,
          "a brush background must remain identifiable in layout-inspector data",
        )
      }

      test("skips a color filtered paint fill") {
        // A `colorFilter` re-tints the painter at draw time; a flat `#AARRGGBB` token can't
        // reproduce
        // that, so a filtered paint stays unresolved rather than exporting the wrong, unfiltered
        // colour.
        val root = writeAndRead {
          Box(
            Modifier.testTag("tinted")
              .size(40.dp, 40.dp)
              .paint(
                ColorPainter(Color(0xFFFF0000)),
                colorFilter = ColorFilter.tint(Color(0xFF00FF00)),
              ),
          )
        }

        val anyBackground = root.firstWhere { it.tokens?.backgroundColor != null }
        assertTrue(
          anyBackground == null,
          "a colour-filtered paint must not resolve to a flat background",
        )
      }

      test("a touch target inflated fill draws at its visual bounds not its measured size") {
        // A real M3 `Button` fills via a `BackgroundElement` on a node that also carries
        // `Modifier.minimumInteractiveComponentSize()`: the modifier inflates the measured `size`
        // up to
        // the 48dp touch target (96px @ density 2) while the background still paints at the 40dp
        // visual
        // pill (80px). The figma-svg fill-growth heuristic grows a fill from its
        // (Android-under-reported)
        // `bounds` toward its measured `size`; it MUST NOT do so here, or the coloured pill
        // balloons
        // into
        // its invisible touch margin. This pins the desktop compose-m3 catalog against that
        // regression.
        val root =
          writeAndRead(density = 2f) {
            androidx.compose.material3.Button(onClick = {}) { Text("Filled") }
          }

        val fill = root.firstWhere { n ->
          n.tokens?.backgroundColor != null &&
            n.modifiers.any { it.name.equals("minimumInteractiveComponentSize", ignoreCase = true) }
        }
        assertNotNull(fill, "the touch-target-inflated M3 button fill node must be present")
        // The measured size is inflated past the visual bounds — the exact condition the heuristic
        // keys
        // off — so this is a genuine test of the suppression, not a case where size already equals
        // bounds.
        assertTrue(
          fill!!.size.height > (fill.bounds.bottom - fill.bounds.top),
          "precondition: the fill node's measured size must exceed its visual bounds",
        )

        val model =
          ee.schimke.composeai.data.layoutinspector.FigmaSvgModel.from(
            layout = LayoutInspectorPayload(root),
            density = 2f,
          )
        val fillLayer = model.root.firstLayerWhere { it.fill != null }
        assertNotNull(fillLayer, "the fill must survive to a figma-svg layer")
        assertEquals(
          fill.bounds.bottom - fill.bounds.top,
          fillLayer!!.bottom - fillLayer.top,
          "touch-inflated fill height must stay at the visual bounds, not grow to the measured size",
        )
        assertEquals(
          fill.bounds.top,
          fillLayer.top,
          "touch-inflated fill top must stay at the visual bounds",
        )
      }

      test("a standard background fill stays vector and never hits the paint raster fallback") {
        // The paint-raster fallback (an unvectorizable `Modifier.paint` painter → frame `<image>`)
        // must
        // fire ONLY for wear's `Modifier.paint(painter)` surfaces. A desktop compose-m3 component
        // fills
        // via `Modifier.background` / `BackgroundElement`, which resolves to a flat colour, so even
        // in
        // hybrid mode (`captureCanvasDraws = true`) it must stay a vector fill and produce NO
        // raster
        // target — this pins the compose-m3 catalog against the fallback ever cropping a
        // button/card.
        val root =
          writeAndRead(density = 2f) {
            androidx.compose.material3.Button(onClick = {}) { Text("Filled") }
          }
        val model =
          ee.schimke.composeai.data.layoutinspector.FigmaSvgModel.from(
            layout = LayoutInspectorPayload(root),
            density = 2f,
            captureCanvasDraws = true,
          )
        assertTrue(
          model.rasterTargets.isEmpty(),
          "a standard background-filled button must not raster (rasterTargets must be empty)",
        )
        assertNotNull(
          model.root.firstLayerWhere { it.fill != null },
          "the button fill must survive as a vector layer",
        )
      }
    }
}

private fun LayoutInspectorNode.firstWhere(
  predicate: (LayoutInspectorNode) -> Boolean,
): LayoutInspectorNode? {
  if (predicate(this)) return this
  return children.firstNotNullOfOrNull { it.firstWhere(predicate) }
}

private fun ee.schimke.composeai.data.layoutinspector.FigmaSvgLayer.firstLayerWhere(
  predicate: (ee.schimke.composeai.data.layoutinspector.FigmaSvgLayer) -> Boolean,
): ee.schimke.composeai.data.layoutinspector.FigmaSvgLayer? {
  if (predicate(this)) return this
  return children.firstNotNullOfOrNull { it.firstLayerWhere(predicate) }
}
