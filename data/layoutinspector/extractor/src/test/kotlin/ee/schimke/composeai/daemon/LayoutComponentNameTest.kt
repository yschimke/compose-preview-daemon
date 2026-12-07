package ee.schimke.composeai.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A node is named after the composable that wrote it, not the primitives every layout is built
 * from: with inline calls recorded (a runtime asked for diagnostic stack traces, as the Android
 * simulator asks), each node's innermost groups are `Layout` and `ReusableComposeNode`.
 */
class LayoutComponentNameTest {
  private fun name(sourceInfo: String) = with(ComposeLayoutInspector) { sourceInfo.componentName() }

  @Test
  fun aComposableNamesItsGroup() {
    assertEquals("Box", name("CC(Box)P(2,1,3)71@3291L70,72@3366L130:Box.kt#2w3rfo"))
    assertEquals("Greeting", name("C(Greeting)12@345L6:Main.kt#abc"))
  }

  @Test
  fun theLayoutPrimitivesNameNothing() {
    assertNull(name("CC(Layout)P(!1,2)79@3208L23,82@3359L411:Layout.kt#80mrfh"))
    assertNull(name("CC(ReusableComposeNode):Composables.kt#9igjgp"))
    assertNull(name("CC(ComposeNode):Composables.kt#9igjgp"))
  }
}
