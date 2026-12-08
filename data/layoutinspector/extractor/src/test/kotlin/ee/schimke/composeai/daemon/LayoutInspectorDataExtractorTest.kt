@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package ee.schimke.composeai.daemon

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.data.extractor.DataExtractor
import ee.schimke.composeai.data.extractor.DataExtractorKeys
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorNode
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorPayload
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorProduct
import java.util.ServiceLoader
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The extractor as a host that knows nothing about the layout inspector finds and runs it: by
 * [ServiceLoader], with only [DataExtractorKeys] in the context, and reading JSON back.
 */
class LayoutInspectorDataExtractorTest {

  private fun discovered(): DataExtractor =
    ServiceLoader.load(DataExtractor::class.java).single { it.kind == LayoutInspectorProduct.KIND }

  @Test
  fun isDiscoveredByServiceLoaderUnderItsKind() {
    val extractor = discovered()
    assertEquals(LayoutInspectorProduct.SCHEMA_VERSION, extractor.schemaVersion)
  }

  @Test
  fun returnsNullWithoutASemanticsRoot() {
    assertNull(discovered().extract(emptyMap()))
    assertNull(discovered().extract(mapOf(DataExtractorKeys.SEMANTICS_ROOT to "not a node")))
  }

  @Test
  fun extractsTheLayoutTreeOfARealScene() {
    val scene =
      ImageComposeScene(width = 200, height = 200, density = Density(2f)) {
        Box(Modifier.testTag("card").size(40.dp, 20.dp).background(Color.Red))
      }
    val json =
      try {
        scene.render()
        discovered()
          .extract(
            mapOf(
              DataExtractorKeys.SEMANTICS_ROOT to
                scene.semanticsOwners.first().unmergedRootSemanticsNode,
              DataExtractorKeys.DENSITY to 2f,
            ),
          )
      } finally {
        scene.close()
      }
    assertNotNull(json)
    val root = Json.decodeFromString(LayoutInspectorPayload.serializer(), json!!).root
    val card = root.find { it.tokens?.backgroundColor == "#FFFF0000" }
    assertNotNull("the red box must be captured", card)
    assertEquals(80, card!!.size.width)
    assertEquals(40, card.size.height)
  }

  private fun LayoutInspectorNode.find(p: (LayoutInspectorNode) -> Boolean): LayoutInspectorNode? =
    if (p(this)) this else children.firstNotNullOfOrNull { it.find(p) }
}
