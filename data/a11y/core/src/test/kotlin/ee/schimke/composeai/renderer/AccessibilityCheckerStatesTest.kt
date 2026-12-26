package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

/**
 * Pure-JVM coverage of [AccessibilityChecker.buildStates] — the projection from ATF's per-element
 * booleans / strings to the legend chip list. ATF itself can't be exercised here without a real
 * `View` graph, so we test the chip selection rules (and their order) directly.
 */
val AccessibilityCheckerStatesTest by testSuite {
  test("default node emits no chips") {
    assertEquals(
      emptyList<String>(),
      AccessibilityChecker.buildStates(
        isCheckable = false,
        isChecked = false,
        isClickable = false,
        isLongClickable = false,
        isScrollable = false,
        isEditable = false,
        isEnabled = true,
        stateDescription = "",
        hintText = "",
      ),
    )
  }

  test("checkable surfaces checked or unchecked depending on state") {
    val checked =
      AccessibilityChecker.buildStates(
        isCheckable = true,
        isChecked = true,
        isClickable = false,
        isLongClickable = false,
        isScrollable = false,
        isEditable = false,
        isEnabled = true,
        stateDescription = "",
        hintText = "",
      )
    val unchecked =
      AccessibilityChecker.buildStates(
        isCheckable = true,
        isChecked = false,
        isClickable = false,
        isLongClickable = false,
        isScrollable = false,
        isEditable = false,
        isEnabled = true,
        stateDescription = "",
        hintText = "",
      )
    assertEquals(listOf("checked"), checked)
    assertEquals(listOf("unchecked"), unchecked)
  }

  test("non-checkable suppresses checked chip even if isChecked is true") {
    // ATF returns non-null isChecked even when the View isn't a
    // checkable widget; gate strictly on isCheckable so a stray Boolean
    // doesn't surface a meaningless "unchecked" on every label.
    assertEquals(
      emptyList<String>(),
      AccessibilityChecker.buildStates(
        isCheckable = false,
        isChecked = true,
        isClickable = false,
        isLongClickable = false,
        isScrollable = false,
        isEditable = false,
        isEnabled = true,
        stateDescription = "",
        hintText = "",
      ),
    )
  }

  test("clickable button surfaces clickable chip") {
    assertEquals(
      listOf("clickable"),
      AccessibilityChecker.buildStates(
        isCheckable = false,
        isChecked = false,
        isClickable = true,
        isLongClickable = false,
        isScrollable = false,
        isEditable = false,
        isEnabled = true,
        stateDescription = "",
        hintText = "",
      ),
    )
  }

  test("long-clickable scrollable editable disabled all surface independently") {
    assertEquals(
      listOf("long-clickable", "scrollable", "editable", "disabled"),
      AccessibilityChecker.buildStates(
        isCheckable = false,
        isChecked = false,
        isClickable = false,
        isLongClickable = true,
        isScrollable = true,
        isEditable = true,
        isEnabled = false,
        stateDescription = "",
        hintText = "",
      ),
    )
  }

  test("stateDescription and hintText round-trip into the chip list") {
    assertEquals(
      listOf("expanded", "hint: Search"),
      AccessibilityChecker.buildStates(
        isCheckable = false,
        isChecked = false,
        isClickable = false,
        isLongClickable = false,
        isScrollable = false,
        isEditable = false,
        isEnabled = true,
        stateDescription = "expanded",
        hintText = "Search",
      ),
    )
  }

  test("clickable container merges its descendants") {
    // A Button / Card is screen-reader-focusable and folds its inner
    // Text into a single TalkBack stop — it IS a merging boundary.
    assertEquals(
      true,
      AccessibilityChecker.mergesDescendants(isScreenReaderFocusable = true, isScrollable = false),
    )
  }

  test("scrollable container does not merge its descendants") {
    // Regression for #1565: a TransformingLazyColumn / LazyColumn is
    // screen-reader-focusable (so TalkBack can scroll it) but each row
    // stays its own focus stop — it must NOT be treated as a merging
    // boundary, otherwise list items get reported as merged = false.
    assertEquals(
      false,
      AccessibilityChecker.mergesDescendants(isScreenReaderFocusable = true, isScrollable = true),
    )
  }

  test("non-focusable container never merges") {
    assertEquals(
      false,
      AccessibilityChecker.mergesDescendants(isScreenReaderFocusable = false, isScrollable = false),
    )
  }

  test("chip order is stable - structural state, behaviour, disability, descriptive") {
    assertEquals(
      listOf(
        "checked",
        "clickable",
        "long-clickable",
        "scrollable",
        "editable",
        "disabled",
        "selected",
        "hint: Tap",
      ),
      AccessibilityChecker.buildStates(
        isCheckable = true,
        isChecked = true,
        isClickable = true,
        isLongClickable = true,
        isScrollable = true,
        isEditable = true,
        isEnabled = false,
        stateDescription = "selected",
        hintText = "Tap",
      ),
    )
  }
}
