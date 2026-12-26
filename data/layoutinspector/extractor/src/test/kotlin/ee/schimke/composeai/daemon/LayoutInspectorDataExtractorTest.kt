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
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.extractor.DataExtractor
import ee.schimke.composeai.data.extractor.DataExtractorKeys
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorNode
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorPayload
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorProduct
import java.util.ServiceLoader
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.serialization.json.Json

/**
 * The extractor as a host that knows nothing about the layout inspector finds and runs it: by
 * [ServiceLoader], with only [DataExtractorKeys] in the context, and reading JSON back.
 */
val LayoutInspectorDataExtractorTest by testSuite {
  test("is discovered by service loader under its kind") {
    val extractor = discovered()
    assertEquals(LayoutInspectorProduct.SCHEMA_VERSION, extractor.schemaVersion)
  }

  test("returns null without a semantics root") {
    assertNull(discovered().extract(emptyMap()))
    assertNull(discovered().extract(mapOf(DataExtractorKeys.SEMANTICS_ROOT to "not a node")))
  }

  test("extracts the layout tree of a real scene") {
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
    assertNotNull(card, "the red box must be captured")
    assertEquals(80, card!!.size.width)
    assertEquals(40, card.size.height)
  }
}

private fun discovered(): DataExtractor =
  ServiceLoader.load(DataExtractor::class.java).single { it.kind == LayoutInspectorProduct.KIND }

private fun LayoutInspectorNode.find(p: (LayoutInspectorNode) -> Boolean): LayoutInspectorNode? =
  if (p(this)) this else children.firstNotNullOfOrNull { it.find(p) }
