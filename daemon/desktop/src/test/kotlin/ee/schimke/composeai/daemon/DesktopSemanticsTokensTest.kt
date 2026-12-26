@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package ee.schimke.composeai.daemon

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsNode
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsPayload
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Pins the resolved design-token extraction (issue #1897) against a real desktop
 * [ImageComposeScene]: `Modifier.background` → container colour, the background/clip shape → corner
 * radius, and `Modifier.padding` → per-edge insets. These are the tokens design-parity's
 * token-compliance check compares against — before this the desktop sidecar carried only the text
 * foreground colour + bounds, so colour/spacing/radius tokens degraded to "missing from candidate".
 */
val DesktopSemanticsTokensTest by testSuite {
  test("resolves background colour corner radius and uniform padding") {
    val root = buildTree {
      Box(
        Modifier.testTag("card")
          .background(Color(0xFF006A60), RoundedCornerShape(12.dp))
          .padding(16.dp),
      ) {
        Text("Card body")
      }
    }

    val card = root.find("card")
    assertNotNull(card, "expected a node tagged 'card'")
    val tokens = card!!.tokens
    assertNotNull(tokens, "card must carry resolved tokens")
    assertEquals("#FF006A60", tokens!!.backgroundColor)
    assertEquals("12.0dp", tokens.cornerRadius)
    assertEquals("16.0dp", tokens.padding?.start)
    assertEquals("16.0dp", tokens.padding?.top)
    assertEquals("16.0dp", tokens.padding?.end)
    assertEquals("16.0dp", tokens.padding?.bottom)
  }

  test("resolves per edge padding") {
    val root = buildTree {
      Box(Modifier.testTag("row").padding(start = 8.dp, top = 4.dp, end = 8.dp, bottom = 4.dp))
    }

    val padding = root.find("row")?.tokens?.padding
    assertNotNull(padding, "row must carry resolved padding")
    assertEquals("8.0dp", padding!!.start)
    assertEquals("4.0dp", padding.top)
    assertEquals("8.0dp", padding.end)
    assertEquals("4.0dp", padding.bottom)
  }

  test("pixel corner radius is not reported as dp") {
    // `RoundedCornerShape(Float)` is a pixel corner (PxCornerSize); it can't be expressed as a
    // fixed dp radius, so cornerRadius must stay null rather than mislabel pixels as dp (#1901).
    val root = buildTree {
      Box(Modifier.testTag("px").background(Color(0xFF006A60), RoundedCornerShape(12f)))
    }

    val tokens = root.find("px")?.tokens
    assertNotNull(tokens, "background colour should still resolve")
    assertEquals("#FF006A60", tokens!!.backgroundColor)
    assertNull(tokens.cornerRadius, "pixel corner radius must not be emitted as dp")
  }

  test("circle shape corner radius resolves to density independent dp") {
    // A `CircleShape` is a *percent* (50%) corner: its radius is a fraction of the measured **px**
    // size, so expressing it as dp needs the render density (dp = px / density). A 48dp box is 96px
    // at density 2 and 48px at density 1 — the circle radius differs in px but must resolve to the
    // *same* dp. Without density (Android's former `densityAware = false`, i.e. density = 1f) the
    // density-2 capture would mislabel the raw px radius as dp. This is the shared
    // `buildPayload(root, density)` path the Android wireframe / spatial payload now uses via
    // `RobolectricHost`'s `densityAware = true` (#1908).
    fun radiusAt(density: Float): String? =
      buildTree(density = density) {
          Box(Modifier.testTag("pill").size(48.dp).background(Color(0xFF006A60), CircleShape))
        }
        .find("pill")
        ?.tokens
        ?.cornerRadius

    val atOne = radiusAt(1f)
    val atTwo = radiusAt(2f)
    assertNotNull(atOne, "a CircleShape must resolve a dp corner radius")
    assertEquals(atOne, atTwo, "the resolved dp radius must be density-independent")
  }

  test("payload states the density separating px bounds from dp tokens") {
    // A node's `boundsInRoot` is px and its `tokens` are dp, and nothing on the wire said which
    // factor separates them. A consumer measuring one against the other — design-parity asking
    // "is this 24dp corner already at the clamp of its box?" — read 24 against half of a 96px box
    // and called a fully-rounded corner un-clamped. Stating the density is what lets it divide the
    // box through first. The assertions below are the whole gap in one place: same dp radius, box
    // twice the size, and a density that reconciles them.
    fun capture(density: Float): Pair<Float?, ComposeSemanticsNode> {
      val payload =
        buildPayload(density = density) {
          Box(Modifier.testTag("pill").size(48.dp).background(Color(0xFF006A60), CircleShape))
        }
      return payload.density to payload.root.find("pill")!!
    }

    val (densityOne, atOne) = capture(1f)
    val (densityTwo, atTwo) = capture(2f)
    assertEquals(1f, densityOne)
    assertEquals(2f, densityTwo)
    assertEquals(atOne.tokens?.cornerRadius, atTwo.tokens?.cornerRadius)
    fun width(node: ComposeSemanticsNode): Int =
      node.boundsInRoot
        .split(",")
        .map { it.trim().toFloat() }
        .let { (l, _, r, _) -> (r - l).toInt() }
    assertEquals(width(atOne) * 2, width(atTwo), "the density-2 capture's box is twice as wide")
  }

  test("node without container tokens emits null") {
    // Plain text carries text-layout fields (layoutForegroundColor etc.) but no container tokens.
    val root = buildTree { Text("just text", modifier = Modifier.testTag("label")) }

    val label = root.find("label")
    assertNotNull(label)
    assertNull(label!!.tokens, "a node with no background / shape / padding must omit tokens")
  }

  test("resolves row arrangement spacing as gap") {
    // #1908 ask 1: `Arrangement.spacedBy` is a measure-policy property, not a `Modifier.padding`;
    // it must surface as `gap` so spacing tokens (`cardGap` / `rowGap`) evaluate.
    val root = buildTree {
      Row(Modifier.testTag("row"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("a")
        Text("b")
      }
    }

    assertEquals("8.0dp", root.find("row")?.tokens?.gap)
  }

  test("resolves column arrangement spacing as gap") {
    val root = buildTree {
      Column(Modifier.testTag("col"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("a")
        Text("b")
      }
    }

    assertEquals("12.0dp", root.find("col")?.tokens?.gap)
  }

  test("layout without arrangement spacing omits gap") {
    val root = buildTree {
      Column(Modifier.testTag("col")) {
        Text("a")
        Text("b")
      }
    }

    assertNull(root.find("col")?.tokens?.gap, "a layout with no arrangement spacing must omit gap")
  }

  test("resolves circle shape descriptor and effective radius") {
    // #1908 ask 3: `CircleShape` is a percent (`CornerSize(50%)`) shape — no dp corner — so the
    // radius was silently dropped. It now emits a `"circle"` descriptor and the effective dp radius
    // resolved against the node's measured size (36dp square → 18dp).
    val root = buildTree {
      Box(Modifier.testTag("avatar").size(36.dp).clip(CircleShape).background(Color(0xFF006A60)))
    }

    val tokens = root.find("avatar")?.tokens
    assertNotNull(tokens, "avatar must carry resolved tokens")
    assertEquals("circle", tokens!!.shape)
    assertEquals("18.0dp", tokens.cornerRadius)
  }

  test("resolves circle radius against render density") {
    // The percent → dp resolution must divide out the render density: a 36dp circle at density 2.5
    // measures 90px, whose 50% corner (45px) is still 18dp.
    val root =
      buildTree(density = 2.5f) { Box(Modifier.testTag("avatar").size(36.dp).clip(CircleShape)) }

    assertEquals("18.0dp", root.find("avatar")?.tokens?.cornerRadius)
  }

  test("resolves effective corner shape from animated shape state") {
    // Material 3 expressive ToggleButton wraps its current CornerBasedShape in an anonymous Shape
    // whose `$state.getMorphedShape()` supplies the actual outline. Pin that structure without
    // taking a Material 3 internal dependency: the exported button must keep the live 15dp corner
    // instead of becoming a sharp rectangle (#2852).
    val animatedShape = AnimatedShapeWrapper(AnimatedShapeState(RoundedCornerShape(15.dp)))
    val root = buildTree {
      Box(
        Modifier.testTag("animated")
          .size(width = 76.dp, height = 56.dp)
          .background(Color(0xFFFFE523), animatedShape),
      )
    }

    assertEquals("15.0dp", root.find("animated")?.tokens?.cornerRadius)
  }

  test("resolves text typography identity") {
    // #1934: a text node must surface *which face* it's drawn in — size, family, weight, style,
    // letter spacing, line height — all under the `typography` object (size folded in by #1903).
    // `FontFamily.Monospace` is a GenericFontFamily, so its stable declared name is what's emitted.
    val root = buildTree {
      Text(
        "Heading",
        modifier = Modifier.testTag("h"),
        style =
          TextStyle(
            fontSize = 18.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontStyle = FontStyle.Italic,
            letterSpacing = 0.5.sp,
            lineHeight = 24.sp,
          ),
      )
    }

    val node = root.find("h")
    assertNotNull(node, "expected a node tagged 'h'")
    val typography = node!!.typography
    assertNotNull(typography, "text node must carry a typography object")
    assertEquals("18.0sp", typography!!.fontSize)
    assertEquals("monospace", typography.fontFamily)
    assertEquals(700, typography.fontWeight)
    assertEquals("italic", typography.fontStyle)
    assertEquals("0.5sp", typography.letterSpacing)
    assertEquals("24.0sp", typography.lineHeight)
  }

  test("mixed span weights omit the ambiguous value") {
    // #1934 (review): per-range typography lives in `AnnotatedString.spanStyles`. When the ranges
    // disagree — a normal run and a bold run — the node isn't uniform, so the weight must be
    // omitted
    // rather than reporting the paragraph style as if it were the whole node.
    val root = buildTree {
      Text(
        buildAnnotatedString {
          withStyle(SpanStyle(fontWeight = FontWeight.Normal)) { append("normal ") }
          withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("bold") }
        },
        modifier = Modifier.testTag("mixed"),
      )
    }

    val node = root.find("mixed")
    assertNotNull(node)
    assertNull(node!!.typography?.fontWeight, "disagreeing span weights must omit the weight")
  }

  test("span only typography is captured") {
    // The other half of the review: when the whole run's weight comes from a span (not the
    // paragraph
    // style), it must still be read — folding span styles in is what surfaces it.
    val root = buildTree {
      Text(
        buildAnnotatedString {
          withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("all bold") }
        },
        modifier = Modifier.testTag("span"),
      )
    }

    assertEquals(700, root.find("span")?.typography?.fontWeight)
  }

  test("annotated text keeps base family and effective span overrides") {
    val root = buildTree {
      Text(
        buildAnnotatedString {
          append("base ")
          withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append("code") }
        },
        modifier = Modifier.testTag("annotated"),
        style = TextStyle(fontFamily = FontFamily.Monospace),
      )
    }

    val typography = root.find("annotated")?.typography
    assertNotNull(typography, "annotated text must retain typography")
    assertEquals("monospace", typography!!.fontFamily)
    val spans = typography.spans
    assertNotNull(spans, "effective annotated ranges must be captured")
    assertEquals(2, spans!!.size)
    assertEquals("monospace", spans[0].fontFamily)
    assertEquals(0, spans[0].start)
    assertEquals(5, spans[0].end)
    assertEquals("serif", spans[1].fontFamily)
    assertEquals(5, spans[1].start)
    assertEquals(9, spans[1].end)
  }

  test("unstyled run plus styled span omits weight") {
    // #1935 (review): when a run is left *unstyled* (drawing at the inherited default weight) and a
    // span overrides only part to bold, the node draws mixed weights. The unstyled run must count
    // as
    // ambiguity, so the weight is omitted rather than reporting the span's 700 as uniform.
    val root = buildTree {
      Text(
        buildAnnotatedString {
          append("normal ")
          withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("bold") }
        },
        modifier = Modifier.testTag("partial"),
      )
    }

    val node = root.find("partial")
    assertNotNull(node)
    assertNull(
      node!!.typography?.fontWeight,
      "an unstyled run + a bold span draws mixed weights, so weight must be omitted",
    )
  }

  test("text omits typographic identity when inherited") {
    // Plain text with no explicit typography inherits an empty TextStyle — the identity fields must
    // stay null rather than emit defaults, so the projection carries signal only (#1934).
    val root = buildTree { Text("plain", modifier = Modifier.testTag("p")) }

    val node = root.find("p")
    assertNotNull(node)
    assertNull(
      node!!.typography,
      "a node that declares nothing typographic must omit the typography object",
    )
  }

  test("resolves border outline colour") {
    // #1908 ask 2: outline / role colours come from `Modifier.border`, not `Modifier.background`,
    // so `backgroundColor` never saw them. They now surface as `borderColor`.
    val root = buildTree {
      Box(
        Modifier.testTag("chip")
          .border(BorderStroke(1.dp, Color(0xFFCAC4D0)), CircleShape)
          .size(24.dp),
      )
    }

    val tokens = root.find("chip")?.tokens
    assertNotNull(tokens, "chip must carry resolved tokens")
    assertEquals("#FFCAC4D0", tokens!!.borderColor)
  }
}

private fun buildTree(
  density: Float = 1.0f,
  content: @Composable () -> Unit,
): ComposeSemanticsNode = buildPayload(density, content).root

private fun buildPayload(
  density: Float = 1.0f,
  content: @Composable () -> Unit,
): ComposeSemanticsPayload {
  val scene =
    ImageComposeScene(width = 400, height = 400, density = Density(density), content = content)
  try {
    scene.render()
    val root: SemanticsNode = scene.semanticsOwners.first().unmergedRootSemanticsNode
    return ComposeSemanticsDataProducer.buildPayload(root, density)
  } finally {
    scene.close()
  }
}

private fun ComposeSemanticsNode.find(tag: String): ComposeSemanticsNode? {
  if (testTag == tag) return this
  return children.firstNotNullOfOrNull { it.find(tag) }
}

private class AnimatedShapeState(val morphedShape: Shape)

private class AnimatedShapeWrapper(private val state: AnimatedShapeState) : Shape {
  override fun createOutline(
    size: Size,
    layoutDirection: LayoutDirection,
    density: Density,
  ): Outline = state.morphedShape.createOutline(size, layoutDirection, density)
}
