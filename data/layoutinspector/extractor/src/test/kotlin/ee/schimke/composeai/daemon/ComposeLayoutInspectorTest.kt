package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val ComposeLayoutInspectorTest by testSuite {
  test("inspects layout tree through domain api") {
    val child = LayoutNodeLike(id = 7, width = 12, height = 8)
    val root = LayoutNodeLike(id = 42, width = 100, height = 50, children = listOf(child))
    val semanticsRoot = SemanticsNodeLike(layoutNode = root)

    val node =
      ComposeLayoutInspector.inspect(
        LayoutInspectorCaptureContext(rootSemanticsNode = semanticsRoot),
      )

    requireNotNull(node)
    assertEquals("42", node.nodeId)
    assertEquals("LayoutNodeLike", node.component)
    assertEquals(100, node.size.width)
    assertEquals(50, node.size.height)
    assertTrue(node.placed)
    assertTrue(node.attached)
    assertEquals(listOf("7"), node.children.map { it.nodeId })
  }

  test("supports layout info fallback through domain api") {
    val layout = LayoutNodeLike(id = 9, width = 24, height = 16)
    val semanticsRoot = SemanticsInfoLike(layoutInfo = layout)

    val node =
      ComposeLayoutInspector.inspect(
        LayoutInspectorCaptureContext(rootSemanticsNode = semanticsRoot),
      )

    assertEquals("9", node?.nodeId)
  }

  test("returns null when no layout root is available") {
    val node =
      ComposeLayoutInspector.inspect(LayoutInspectorCaptureContext(rootSemanticsNode = Any()))

    assertNull(node)
  }
}

@Suppress("unused")
private class SemanticsNodeLike(private val layoutNode: LayoutNodeLike) {
  fun `getLayoutNode$ui_release`(): LayoutNodeLike = layoutNode
}

@Suppress("unused")
private class SemanticsInfoLike(private val layoutInfo: LayoutNodeLike) {
  fun getLayoutInfo(): LayoutNodeLike = layoutInfo
}

@Suppress("unused")
private class LayoutNodeLike(
  private val id: Int,
  private val width: Int,
  private val height: Int,
  private val children: List<LayoutNodeLike> = emptyList(),
) {
  fun getSemanticsId(): Int = id

  fun getWidth(): Int = width

  fun getHeight(): Int = height

  fun isPlaced(): Boolean = true

  fun isAttached(): Boolean = true

  fun getZSortedChildren(): List<LayoutNodeLike> = children
}
