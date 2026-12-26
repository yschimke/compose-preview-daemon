package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTokens
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorBounds
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorNode
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorPayload
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorSize
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Producer-level coverage for the **hybrid** `compose/figma-svg` export: given the frame the render
 * already captured, opaque components (`Image`/`Icon`/`Canvas`/charts) must export as `<image>`
 * layers *and* the referenced background-free raster must be cropped out of that frame and written,
 * so the SVG never dangles a reference. Complements the pure model coverage in
 * `FigmaLayeredSvgTest`, which asserts the `<image>` markup but not the on-disk PNG.
 */
val ComposeFigmaSvgRasterTest by testSuite {
  testFixture {
    object {
        lateinit var rootDir: File

        fun setUp() {
          rootDir = Files.createTempDirectory("compose-figma-raster-test").toFile()
        }

        fun tearDown() {
          rootDir.deleteRecursively()
        }

        /**
         * A frame painted red everywhere except a green rectangle over [gl,gt,gr,gb] (the Image
         * region).
         */
        fun writeFrame(gl: Int, gt: Int, gr: Int, gb: Int, w: Int = 200, h: Int = 200): File {
          val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
          val g = img.createGraphics()
          g.color = Color.RED
          g.fillRect(0, 0, w, h)
          g.color = Color.GREEN
          g.fillRect(gl, gt, gr - gl, gb - gt)
          g.dispose()
          val file = File(rootDir, "frame.png")
          ImageIO.write(img, "png", file)
          return file
        }
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("hybrid export crops the opaque node out of the frame") {
        // Screen (vector Surface) wrapping one opaque Image over 20,20..180,120.
        val layout =
          LayoutInspectorPayload(
            node(
              "Screen",
              0,
              0,
              200,
              200,
              tokens = ComposeSemanticsTokens(backgroundColor = "#FFFFFBFE"),
              children = listOf(node("Image", 20, 20, 180, 120)),
            ),
          )
        val frame = writeFrame(gl = 20, gt = 20, gr = 180, gb = 120)

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = rootDir,
          previewId = "preview",
          layout = layout,
          frameImage = frame,
        )

        val previewDir = rootDir.resolve("preview")
        val svg = previewDir.resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        // The SVG emits the opaque node as an <image> layer referencing the raster.
        assertTrue(svg.contains("<image "), "expected an <image> layer")
        assertTrue(svg.contains("""href="figma-raster/Image.png""""), "expected the raster href")
        // The vector part (the Surface fill) is still present.
        assertTrue(svg.contains("""fill="#FFFBFE""""), "vector Surface fill must remain")

        // The referenced PNG exists, is sized to the node bounds, and carries the node's pixels —
        // i.e.
        // the crop landed on the right region of the frame (green), not the surrounding red.
        val raster = previewDir.resolve("figma-raster").resolve("Image.png")
        assertTrue(raster.exists(), "raster PNG must be written: ${raster.absolutePath}")
        val cropped = ImageIO.read(raster)
        assertEquals(160, cropped.width, "crop width = node width")
        assertEquals(100, cropped.height, "crop height = node height")
        val center = Color(cropped.getRGB(cropped.width / 2, cropped.height / 2))
        assertTrue(
          center.green > 200 && center.red < 80,
          "crop must capture the Image region (green), got $center",
        )
      }

      test("no frame keeps the export vector-only with no dangling raster refs") {
        val layout = LayoutInspectorPayload(node("Image", 0, 0, 100, 100))

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = rootDir,
          previewId = "preview",
          layout = layout,
        )

        val previewDir = rootDir.resolve("preview")
        val svg = previewDir.resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        assertFalse(svg.contains("<image "), "no frame → no <image> refs")
        assertFalse(previewDir.resolve("figma-raster").exists(), "no raster dir must be created")
      }

      test(
        "node measured partly off-canvas keeps its own size with the off-frame part transparent",
      ) {
        // Bounds run off the right/bottom edge of the frame. The `<image>` is placed at the node's
        // full
        // box, so the PNG must be that box — clamping it to the frame made the browser stretch a
        // short
        // bitmap up to the declared width (issue #2852). The off-frame region is pixels the render
        // never drew: transparent, not missing.
        val layout = LayoutInspectorPayload(node("Canvas", 150, 150, 320, 320))
        val frame = writeFrame(gl = 150, gt = 150, gr = 200, gb = 200)

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = rootDir,
          previewId = "preview",
          layout = layout,
          frameImage = frame,
        )

        val raster = rootDir.resolve("preview").resolve("figma-raster").resolve("Canvas.png")
        assertTrue(raster.exists(), "clipped raster PNG must be written")
        val cropped = ImageIO.read(raster)
        assertEquals(170, cropped.width, "PNG width = node width")
        assertEquals(170, cropped.height, "PNG height = node height")
        // The in-frame quadrant carries the frame's pixels…
        val onFrame = Color(cropped.getRGB(25, 25), true)
        assertTrue(onFrame.alpha > 200, "in-frame pixels must come from the frame, got $onFrame")
        // …and the off-frame remainder is transparent rather than a stretched copy of them.
        val offFrame = Color(cropped.getRGB(120, 120), true)
        assertEquals(0, offFrame.alpha, "off-frame pixels must be transparent")
      }

      test("an overflowing raster is placed at the size it was written") {
        // The end-to-end invariant behind the stretch: whatever `<image width/height>` the SVG
        // declares
        // must equal the PNG on disk, or the browser rescales the crop and nothing lines up with
        // the
        // render (issue #2852).
        val layout =
          LayoutInspectorPayload(
            node(
              "Screen",
              0,
              0,
              200,
              200,
              tokens = ComposeSemanticsTokens(backgroundColor = "#FFFFFBFE", clipsContent = true),
              children = listOf(node("Image", 120, 40, 340, 160)),
            ),
          )
        val frame = writeFrame(gl = 120, gt = 40, gr = 200, gb = 160)

        ComposeFigmaSvgDataProducer.writeSvg(
          rootDir = rootDir,
          previewId = "preview",
          layout = layout,
          frameImage = frame,
        )

        val previewDir = rootDir.resolve("preview")
        val svg = previewDir.resolve(ComposeFigmaSvgDataProducer.FILE_SVG).readText()
        val image =
          Regex("""<image [^>]*href="figma-raster/Image\.png"[^>]*/>""").find(svg)?.value
            ?: error("expected an <image> for the overflowing node:\n$svg")
        val declaredWidth = Regex("""\bwidth="(\d+)"""").find(image)!!.groupValues[1].toInt()
        val declaredHeight = Regex("""\bheight="(\d+)"""").find(image)!!.groupValues[1].toInt()

        val raster = ImageIO.read(previewDir.resolve("figma-raster").resolve("Image.png"))
        assertEquals(declaredWidth, raster.width, "declared width must match the PNG")
        assertEquals(declaredHeight, raster.height, "declared height must match the PNG")
      }
    }
}

private fun node(
  component: String,
  l: Int,
  t: Int,
  r: Int,
  b: Int,
  tokens: ComposeSemanticsTokens? = null,
  children: List<LayoutInspectorNode> = emptyList(),
) =
  LayoutInspectorNode(
    nodeId = component,
    component = component,
    bounds = LayoutInspectorBounds(l, t, r, b),
    size = LayoutInspectorSize(r - l, b - t),
    tokens = tokens,
    children = children,
  )
