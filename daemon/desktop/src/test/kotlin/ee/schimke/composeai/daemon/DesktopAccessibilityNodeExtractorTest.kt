@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package ee.schimke.composeai.daemon

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.previewdata.AccessibilityNode
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pins the desktop Compose-semantics → [AccessibilityNode] extraction against a real
 * [ImageComposeScene], so the overlay-only a11y path's node list (label / role / states / merged)
 * matches what the AWT overlay groups and draws.
 *
 * Three scenarios mirror the Android `AccessibilityChecker` contract:
 * - a `Button { Text(...) }` produces a merged parent (role `Button`, `clickable`) whose inner
 *   `Text` is dropped (shadowed by the labelled merging ancestor);
 * - a `Checkbox` produces a `checked` / `unchecked` state chip from its `ToggleableState`;
 * - an unlabelled `Modifier.clickable` box with a role is kept (label empty, `clickable` state).
 */
val DesktopAccessibilityNodeExtractorTest by testSuite {
  test("button with text is merged parent and inner text dropped") {
    val nodes = extract { Button(onClick = {}) { Text("Go") } }

    // The merging Button surfaces as a labelled, clickable parent with role Button; its inner Text
    // merges into it and is dropped (a screen reader reads only the button's announcement).
    val button = nodes.singleOrNull { it.label == "Go" }
    assertNotNull(button, "expected a single merged Button node labelled 'Go', got $nodes")
    assertEquals("Button", button!!.role)
    assertTrue("clickable" in button.states, "Button must carry the clickable chip")
    assertTrue(button.merged, "Button must be a merged focus stop")
    assertEquals(1, nodes.size, "inner Text must be dropped — only the merged parent remains")
  }

  test("checkbox emits checked or unchecked state") {
    val checked = extract { Checkbox(checked = true, onCheckedChange = {}) }
    val unchecked = extract { Checkbox(checked = false, onCheckedChange = {}) }

    assertTrue(
      checked.any { "checked" in it.states },
      "a checked Checkbox must carry the 'checked' chip, got $checked",
    )
    assertTrue(
      unchecked.any { "unchecked" in it.states },
      "an unchecked Checkbox must carry the 'unchecked' chip, got $unchecked",
    )
  }

  test("unlabelled clickable is kept with clickable state") {
    // A sized, clickable Box with no text/contentDescription — kept because it's actionable, even
    // though its label is empty. (The overlay renders the role / "(unlabelled)" placeholder.)
    val nodes = extract { Box(modifier = Modifier.size(80.dp).clickable {}) }

    val clickable = nodes.firstOrNull { "clickable" in it.states }
    assertNotNull(clickable, "an unlabelled clickable must still be kept, got $nodes")
    assertEquals("", clickable!!.label, "its label is empty")
  }
}

private fun extract(
  content: @androidx.compose.runtime.Composable () -> Unit,
): List<AccessibilityNode> {
  val scene =
    ImageComposeScene(width = 300, height = 300, density = Density(1.0f), content = content)
  try {
    scene.render()
    val root: SemanticsNode = scene.semanticsOwners.first().unmergedRootSemanticsNode
    return DesktopAccessibilityNodeExtractor.extractNodes(root)
  } finally {
    scene.close()
  }
}
