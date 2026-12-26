package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsNode
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsPayload
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val DesktopSemanticsWireframeTest by testSuite {
  testFixture {
    object {
      val tmp: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tmp.deleteRecursively() }
    .asContextForEach {
      test("bakes png at twice the model extent") {
        val payload =
          ComposeSemanticsPayload(
            root =
              node(
                "root",
                "0,0,360,640",
                children =
                  listOf(
                    node("btn", "16,24,344,84", label = "Save", clickable = true),
                    node("lyrics", "16,100,344,300", mergeMode = "clearAndSet", label = "Lyrics"),
                  ),
              ),
          )
        val dest = File(tmp, "out/wireframe.png")
        val written = DesktopSemanticsWireframe.generate(payload, dest, padding = 16)

        assertNotNull(written)
        assertTrue(dest.exists())
        val img = ImageIO.read(dest)
        assertNotNull(img)
        // Model extent = 360+32 × 640+32 = 392 × 672, baked at 2×.
        assertEquals(392 * 2, img.width)
        assertEquals(672 * 2, img.height)
      }

      test("empty tree still bakes a minimal png") {
        val payload = ComposeSemanticsPayload(root = node("root", "garbage"))
        val dest = File(tmp, "empty.png")
        val written = DesktopSemanticsWireframe.generate(payload, dest, padding = 16)
        assertNotNull(written)
        val img = ImageIO.read(dest)
        assertEquals(32 * 2, img.width)
        assertEquals(32 * 2, img.height)
      }

      test("parent dirs are created") {
        val payload = ComposeSemanticsPayload(root = node("root", "0,0,100,100"))
        val dest = File(tmp, "deeply/nested/dir/wireframe.png")
        assertNull(dest.parentFile.takeIf { it.exists() })
        DesktopSemanticsWireframe.generate(payload, dest)
        assertTrue(dest.exists())
      }
    }
}

private fun node(
  id: String,
  bounds: String,
  label: String? = null,
  clickable: Boolean = false,
  mergeMode: String? = null,
  children: List<ComposeSemanticsNode> = emptyList(),
) =
  ComposeSemanticsNode(
    nodeId = id,
    boundsInRoot = bounds,
    label = label,
    clickable = clickable,
    mergeMode = mergeMode,
    children = children,
  )
