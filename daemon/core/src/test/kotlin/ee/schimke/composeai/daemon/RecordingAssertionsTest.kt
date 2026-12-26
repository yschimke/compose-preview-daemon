package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsNode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit tests for the pure [evaluateVisibilityAssertion] verdict logic — the part of the
 * `assert.visible` / `assert.notVisible` recording handlers that doesn't need a held scene. The
 * wired handler (target resolution against the live semantics tree) is covered by the integration
 * test in `DesktopRecordingSessionTest`.
 */
val RecordingAssertionsTest by testSuite {
  testFixture {
    object {
      var nodeCounter = 0

      fun node(
        testTag: String? = null,
        text: String? = null,
        placed: Boolean = true,
        children: List<ComposeSemanticsNode> = emptyList(),
      ): ComposeSemanticsNode =
        ComposeSemanticsNode(
          nodeId = "n${nodeCounter++}",
          boundsInRoot = "",
          testTag = testTag,
          text = text,
          placed = placed,
          children = children,
        )
    }
  }
    .asContextForEach {
      test("assert visible passes when a node matches") {
        assertEquals(
          AssertionVerdict.Passed,
          evaluateVisibilityAssertion(true, matchCount = 1, "tag=ok"),
        )
      }

      test("assert visible passes when multiple nodes match") {
        // Maestro semantics: an existence check is satisfied by ≥ 1 match, even if ambiguous.
        assertEquals(
          AssertionVerdict.Passed,
          evaluateVisibilityAssertion(true, matchCount = 3, "tag=ok"),
        )
      }

      test("assert visible fails when no node matches") {
        val verdict = evaluateVisibilityAssertion(true, matchCount = 0, "text=Submit")
        assertTrue(verdict is AssertionVerdict.Failed)
        assertTrue((verdict as AssertionVerdict.Failed).reason.contains("text=Submit"))
        assertTrue(verdict.reason.contains("assert.visible"))
      }

      test("assert not visible passes when no node matches") {
        assertEquals(
          AssertionVerdict.Passed,
          evaluateVisibilityAssertion(false, matchCount = 0, "text=Error"),
        )
      }

      test("assert not visible fails when a node matches") {
        val verdict = evaluateVisibilityAssertion(false, matchCount = 1, "text=Error")
        assertTrue(verdict is AssertionVerdict.Failed)
        assertTrue((verdict as AssertionVerdict.Failed).reason.contains("assert.notVisible"))
        assertTrue(verdict.reason.contains("text=Error"))
      }

      test("assert text equals passes on exact match") {
        assertEquals(
          AssertionVerdict.Passed,
          evaluateTextEqualsAssertion(expected = "Hello", actual = "Hello", "tag=greeting"),
        )
      }

      test("assert text equals fails on mismatch and reports both") {
        val verdict =
          evaluateTextEqualsAssertion(expected = "Hello", actual = "Goodbye", "tag=greeting")
        assertTrue(verdict is AssertionVerdict.Failed)
        val reason = (verdict as AssertionVerdict.Failed).reason
        assertTrue(reason.contains("Goodbye"), "reports actual")
        assertTrue(reason.contains("Hello"), "reports expected")
      }

      test("assert text equals fails when node has no text") {
        val verdict = evaluateTextEqualsAssertion(expected = "Hello", actual = null, "tag=greeting")
        assertTrue(verdict is AssertionVerdict.Failed)
        assertTrue((verdict as AssertionVerdict.Failed).reason.contains("<none>"))
      }

      test("resolved node text uses own text when present") {
        val node = node(testTag = "greeting", text = "Hello")
        assertEquals("Hello", resolvedNodeText(node))
      }

      test("resolved node text falls back to descendant text") {
        // `Button(Modifier.testTag("submit")) { Text("Submit") }`: the tag-bearing container has no
        // text
        // of its own in the unmerged tree; the visible text lives on a child node.
        val container =
          node(testTag = "submit", text = null, children = listOf(node(text = "Submit")))
        assertEquals("Submit", resolvedNodeText(container))
      }

      test("resolved node text joins multiple descendant texts") {
        val container =
          node(
            testTag = "row",
            text = null,
            children = listOf(node(text = "Hello"), node(text = "World")),
          )
        assertEquals("Hello\nWorld", resolvedNodeText(container))
      }

      test("resolved node text ignores an unplaced trial copy") {
        // The assertion compares against what the user sees. A `SubcomposeLayout` trial measure
        // (Wear
        // `AlertDialogContent`) leaves a second copy of the container's text in the tree that was
        // measured and never drawn; merging it in would assert against "Submit\nSubmit".
        val container =
          node(
            testTag = "submit",
            text = null,
            children =
              listOf(
                node(text = "Submit"),
                node(placed = false, children = listOf(node(text = "Submit"))),
              ),
          )
        assertEquals("Submit", resolvedNodeText(container))
      }

      test("resolved node text is null when nothing has text") {
        assertEquals(null, resolvedNodeText(node(testTag = "empty", text = null)))
      }

      // assert.a11y (issue #1966) — threshold parsing + verdict evaluation.
      test("a11y threshold parses errors by default") {
        assertEquals(A11yAssertThreshold.ERRORS, A11yAssertThreshold.parseOrDefault(null))
        assertEquals(A11yAssertThreshold.ERRORS, A11yAssertThreshold.parseOrDefault("errors"))
        assertEquals(A11yAssertThreshold.ERRORS, A11yAssertThreshold.parseOrDefault("nonsense"))
        assertEquals(A11yAssertThreshold.WARNINGS, A11yAssertThreshold.parseOrDefault(" WARNINGS "))
        assertEquals(A11yAssertThreshold.WARNINGS, A11yAssertThreshold.parseOrDefault("warning"))
      }

      test("a11y passes when no findings") {
        assertEquals(
          AssertionVerdict.Passed,
          evaluateA11yAssertion(emptyList(), A11yAssertThreshold.WARNINGS),
        )
      }

      test("a11y errors threshold ignores warnings and info") {
        val findings = listOf(a11y("WARNING"), a11y("INFO"))
        assertEquals(
          AssertionVerdict.Passed,
          evaluateA11yAssertion(findings, A11yAssertThreshold.ERRORS),
        )
      }

      test("a11y errors threshold fails on an error") {
        val verdict = evaluateA11yAssertion(listOf(a11y("ERROR")), A11yAssertThreshold.ERRORS)
        assertTrue(verdict is AssertionVerdict.Failed)
        val reason = (verdict as AssertionVerdict.Failed).reason
        assertTrue(reason.contains("1 error"))
        assertTrue(reason.contains("TouchTargetSizeCheck"))
      }

      test("a11y warnings threshold fails on a warning") {
        val verdict = evaluateA11yAssertion(listOf(a11y("WARNING")), A11yAssertThreshold.WARNINGS)
        assertTrue(verdict is AssertionVerdict.Failed)
        assertTrue((verdict as AssertionVerdict.Failed).reason.contains("1 warning"))
      }

      test("a11y failure detail caps at five violations") {
        val findings = List(8) { a11y("ERROR", message = "v$it") }
        val reason =
          (evaluateA11yAssertion(findings, A11yAssertThreshold.ERRORS) as AssertionVerdict.Failed)
            .reason
        // Detail lists at most 5 of the breaching findings; the count still reports all 8.
        assertEquals(5, reason.split("TouchTargetSizeCheck:").size - 1)
        assertTrue(reason.contains("8 error"))
      }
    }
}

private fun a11y(level: String, message: String = "too small") =
  ee.schimke.composeai.daemon.protocol.RecordingA11yFinding(
    level = level,
    type = "TouchTargetSizeCheck",
    message = message,
  )
