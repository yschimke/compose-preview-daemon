package ee.schimke.composeai.renderer.uiautomator

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Suppress("DEPRECATION")
val UiAutomatorHierarchyModelsTest by testSuite {
  test("schema v2 writes canonical bounds and compatibility alias") {
    val node =
      UiAutomatorHierarchyNode(
        testTag = "submit",
        testTagAncestors = emptyList(),
        text = "Submit",
        contentDescription = null,
        role = "Button",
        actions = listOf("click"),
        boundsInScreen = "10,20,30,40",
        merged = true,
      )

    val json = Json.encodeToString(node)

    assertTrue(json.contains("\"boundsInScreen\":\"10,20,30,40\""), json)
    assertTrue(json.contains("\"boundsInRoot\":\"10,20,30,40\""), json)
  }
}
