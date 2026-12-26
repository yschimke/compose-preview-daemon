package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

val AccessibilityRefsTest by testSuite {
  test("stamps role anchored ref disambiguated by index") {
    val refs =
      AccessibilityRefs.assign(
          listOf(
            node("Submit", role = "Button"),
            node("Cancel", role = "Button"),
            node("Heading", role = "TextView"),
          ),
        )
        .map { it.ref }

    assertEquals(listOf("a/role:Button[0]", "a/role:Button[1]", "a/role:TextView[0]"), refs)
  }

  test("roleless nodes fall back to generic anchor") {
    val refs = AccessibilityRefs.assign(listOf(node("one"), node("two"))).map { it.ref }
    assertEquals(listOf("a/node[0]", "a/node[1]"), refs)
  }

  test("ref is content independent label edit does not move ref") {
    val before = AccessibilityRefs.assign(listOf(node("Submit", role = "Button")))
    val after = AccessibilityRefs.assign(listOf(node("SUBMIT NOW", role = "Button")))
    assertEquals(before.single().ref, after.single().ref)
  }

  test("role change moves ref") {
    val asButton = AccessibilityRefs.assign(listOf(node("x", role = "Button"))).single().ref
    val asImage = AccessibilityRefs.assign(listOf(node("x", role = "Image"))).single().ref
    assertNotEquals(asButton, asImage)
  }

  test("assignment is idempotent") {
    val once = AccessibilityRefs.assign(listOf(node("a", role = "Button"), node("b")))
    val twice = AccessibilityRefs.assign(once)
    assertEquals(once.map { it.ref }, twice.map { it.ref })
  }

  test("sanitizes anchor characters that collide with ref grammar") {
    val ref = AccessibilityRefs.assign(listOf(node("x", role = "Tab [2]/main"))).single().ref
    assertEquals("a/role:Tab_2_main[0]", ref)
  }
}

private fun node(
  label: String,
  role: String? = null,
  boundsInScreen: String = "0,0,1,1",
): AccessibilityNode =
  AccessibilityNode(label = label, role = role, boundsInScreen = boundsInScreen)
