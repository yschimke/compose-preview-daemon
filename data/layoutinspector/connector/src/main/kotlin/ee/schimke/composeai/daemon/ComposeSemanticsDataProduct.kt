package ee.schimke.composeai.daemon

import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import ee.schimke.composeai.daemon.protocol.DataProductCapability
import ee.schimke.composeai.daemon.protocol.DataProductFacet
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.daemon.protocol.RecordingProbeNode
import ee.schimke.composeai.daemon.protocol.SamplingPolicy
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsProduct
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorProduct
import ee.schimke.composeai.data.layoutinspector.SemanticsRefs
import ee.schimke.composeai.data.render.PreviewContext
import ee.schimke.composeai.io.SystemFileSystem
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path.Companion.toPath

/** Producer for `compose/semantics`, a compact SemanticsNode projection for inspector clients. */
object ComposeSemanticsDataProducer {
  const val KIND: String = ComposeSemanticsProduct.KIND
  const val SCHEMA_VERSION: Int = ComposeSemanticsProduct.SCHEMA_VERSION
  const val FILE: String = ComposeSemanticsProduct.FILE

  private val json = Json {
    encodeDefaults = false
    prettyPrint = false
  }

  fun writeArtifacts(
    rootDir: File,
    previewId: String,
    root: SemanticsNode,
    fileSystem: FileSystem = SystemFileSystem,
    density: Float? = null,
  ) {
    writePayload(rootDir, previewId, buildPayload(root, density), fileSystem)
  }

  internal fun writePayload(
    rootDir: File,
    previewId: String,
    payload: ComposeSemanticsPayload,
    fileSystem: FileSystem = SystemFileSystem,
  ) {
    val previewDir = rootDir.resolve(previewId).also { it.mkdirs() }
    fileSystem.write(previewDir.resolve(FILE).path.toPath()) {
      writeUtf8(json.encodeToString(ComposeSemanticsPayload.serializer(), payload))
    }
  }

  /**
   * Projects a captured semantics [root] into the stable wire model. Public so the wireframe
   * producer (and any other derived view) reuses the exact same projection — label precedence,
   * bounds formatting, merge-mode mapping — rather than re-walking the tree with different rules.
   *
   * [density] is the render density (dp = px / density). It expresses a percent-based corner radius
   * (`CircleShape`) as dp, and — since schema v14 — is recorded on the payload so a consumer can
   * put the node's px [ComposeSemanticsNode.boundsInRoot] in the same unit as its dp
   * [ComposeSemanticsNode.tokens]. Null means the caller didn't state one: the projection falls
   * back to `1f` (px-equals-dp, as before issue #1908) but the payload says nothing rather than
   * asserting a factor it doesn't know.
   */
  fun buildPayload(root: SemanticsNode, density: Float? = null): ComposeSemanticsPayload =
    SemanticsRefs.assign(
      ComposeSemanticsPayload(root = root.toWireNode(density ?: 1f), density = density),
    )

  private val probeNodesSerializer = ListSerializer(RecordingProbeNode.serializer())

  /**
   * Flatten a captured semantics [root] into the compact probe-node list `record_preview` attaches
   * to a `recording.probe`'s evidence (issue #1786). Reuses [buildPayload] so the testTag / text /
   * role / clickable projection matches the `compose/semantics` data product and target resolution
   * (issue #1784) exactly.
   * [RecordingTestGenerator][ee.schimke.composeai.daemon.RecordingTestGenerator] diffs consecutive
   * probe snapshots into assertions, so only nodes carrying a stable finder (testTag, rendered
   * text, or content description) are kept — everything else is dropped here rather than leaking a
   * finder-less node the generator can't assert on.
   */
  fun probeNodes(root: SemanticsNode): List<RecordingProbeNode> =
    buildPayload(root).root.toProbeNodes()

  /**
   * [probeNodes] serialised to a JSON string. Android captures the probe snapshot **inside** the
   * Robolectric sandbox, where `RecordingProbeNode` is acquired by the instrumenting classloader; a
   * typed list returned across the bridge would arrive as sandbox-loaded objects that fail the
   * host-side `RecordingProbeNode` cast / JSON serialization (the same reason `RenderResult` is
   * copied across, and why the bridge otherwise only passes `java.lang.String`). Crossing as a
   * String (do-not-acquire) sidesteps the boundary; the host re-parses with [decodeProbeNodes].
   */
  fun probeNodesJson(root: SemanticsNode): String =
    json.encodeToString(probeNodesSerializer, probeNodes(root))

  /** Host-side inverse of [probeNodesJson] — re-parse the bridged payload into host DTOs. */
  fun decodeProbeNodes(payload: String): List<RecordingProbeNode> =
    json.decodeFromString(probeNodesSerializer, payload)

  private fun SemanticsNode.toWireNode(density: Float): ComposeSemanticsNode {
    val cfg = config
    val layout = cfg.layoutDetails(density)
    return ComposeSemanticsNode(
      nodeId = id.toString(),
      boundsInRoot = boundsInRoot.toWireBounds(),
      label = cfg.label(),
      text = cfg.renderedText(),
      layoutText = layout?.text,
      typography = layout?.typography(),
      textColor = layout?.textColor(),
      textOverflow = layout?.textOverflow(),
      editableText = cfg.getOrNull(SemanticsProperties.EditableText)?.text,
      inputText = cfg.getOrNull(SemanticsProperties.InputText)?.text,
      role = cfg.getOrNull(SemanticsProperties.Role)?.toString(),
      testTag = cfg.getOrNull(SemanticsProperties.TestTag),
      mergeMode =
        when {
          cfg.isClearingSemantics -> "clearAndSet"
          cfg.isMergingSemanticsOfDescendants -> "mergeDescendants"
          else -> null
        },
      clickable = cfg.getOrNull(SemanticsActions.OnClick) != null,
      // Measured but never positioned is a state only the layout node knows about, and it is not
      // rare: a `SubcomposeLayout` that measures a trial copy of its content to pick a layout
      // leaves that copy in the semantics tree at the origin. Without this a consumer reads those
      // bounds as the frame's top-left corner. See `ComposeSemanticsNode.placed`.
      placed = layoutInfo.isPlaced,
      tokens = resolvedTokens(density),
      children = children.map { it.toWireNode(density) },
    )
  }

  /**
   * Projects the design-token data carried by this node's Compose modifiers (issue #1897): the
   * resolved container colour (`Modifier.background`, which `Surface`/`Card` apply), the outline
   * colour (`Modifier.border`), the corner radius / shape of its `background` / `clip` / `border`
   * shape, the `Arrangement` gap of its measure policy, and its `Modifier.padding`. Returns null
   * when the node declares none of them — the common case for pure layout / text nodes.
   *
   * The actual modifier → token resolution lives in [ModifierTokenResolver] so it is computed in
   * one place shared with `layout/inspector` (issue #1903) rather than duplicated per product; this
   * just gathers the per-node inputs (modifier chain, measure policy, measured size, density).
   */
  private fun SemanticsNode.resolvedTokens(density: Float): ComposeSemanticsTokens? {
    val modifiers =
      try {
        layoutInfo.getModifierInfo()
      } catch (_: Throwable) {
        return null
      }
    val measurePolicy = runCatching {
      layoutInfo.javaClass.getMethod("getMeasurePolicy").invoke(layoutInfo)
    }
      .getOrNull()
    return ModifierTokenResolver.resolve(
      modifierInfo = modifiers,
      measurePolicy = measurePolicy,
      sizeWidthPx = size.width,
      sizeHeightPx = size.height,
      density = density,
    )
  }

  private fun SemanticsConfiguration.label(): String? {
    getOrNull(SemanticsProperties.ContentDescription)
      ?.joinToString(" ")
      ?.takeIf { it.isNotBlank() }
      ?.let {
        return it
      }
    return getOrNull(SemanticsProperties.Text)
      ?.joinToString(" ") { it.text }
      ?.takeIf { it.isNotBlank() }
  }

  private fun SemanticsConfiguration.renderedText(): String? =
    getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }?.takeIf { it.isNotBlank() }

  private fun SemanticsConfiguration.layoutDetails(density: Float): LayoutTextDetails? {
    val action = getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: return null
    val results = mutableListOf<TextLayoutResult>()
    val ok =
      try {
        action(results)
      } catch (_: Throwable) {
        false
      }
    if (!ok && results.isEmpty()) return null
    val text =
      results
        .mapNotNull { it.layoutInput.text.text.takeIf { text -> text.isNotBlank() } }
        .distinct()
        .joinToString(" ")
        .takeIf { it.isNotBlank() }
    val fontSize =
      results
        .map { it.layoutInput.style.fontSize }
        .filter { it.type == TextUnitType.Sp }
        .map { it.value }
        .distinct()
        .singleOrNull()
        ?.let { "${it}sp" }
    // The same size as the render actually resolved it (issue #3024). `sp` is NOT a linear
    // function of the font scale: on API 34+ Compose resolves it through the platform
    // `FontScaleConverter`, whose curve scales body text fully and flattens toward identity at
    // display sizes. A consumer recomputing `sp × density × fontScale` therefore over-sizes
    // headings on any `fontScale != 1` render (50% on JetNews's 32sp article title, enough to push
    // the captured line breaks past their card). Resolve it here, against the layout's *own*
    // `Density` — that is the object the render measured with, converter included — instead of
    // asking every consumer to re-implement a platform table that moves with the API level.
    val fontSizePx =
      results
        .mapNotNull { it.layoutInput.style.fontSize.resolvePx(it.layoutInput.density) }
        .distinct()
        .singleOrNull()
    // Typography is read per *drawn range*, not just the paragraph style: an `AnnotatedString`
    // carries per-range overrides in `spanStyles`, so — like the colour extraction below — reason
    // over every effective face the node draws (see `effectiveSpanStyles`).
    // `distinct().singleOrNull`
    // keeps the unset/`null` value of a range that doesn't specify the property: a node collapses
    // to
    // a field only when *every* drawn range agrees on one concrete value, so a mix of an unstyled
    // (inherited-default) run and a styled span omits the field rather than reporting the span's
    // value as if the node were uniform.
    // Each effective range paired with the density of the result it came from, so a px resolution
    // reasons over the same ranges as the `sp`/`em` one and against the right `Density`.
    val spansWithDensity = results.flatMap { r ->
      r.effectiveSpanStyles().map { it to r.layoutInput.density }
    }
    val spans = spansWithDensity.map { it.first }
    val uniformFontFamily =
      spans
        .map { LayoutTextFontLabels.fontFamilyLabel(it.fontFamily, it.fontWeight, it.fontStyle) }
        .distinct()
        .singleOrNull()
    // A node with explicit face overrides (for example Jetchat's Karla paragraph plus a monospace
    // code span) is not uniformly one family, but the SVG still needs its paragraph/base face.
    // Keep that base here and carry the effective overrides in `spans` below; returning null made
    // the whole annotated node look unnamed and triggered the global tofu fallback.
    val baseFontFamily =
      results
        .map {
          LayoutTextFontLabels.fontFamilyLabel(
            it.layoutInput.style.fontFamily,
            it.layoutInput.style.fontWeight,
            it.layoutInput.style.fontStyle,
          )
        }
        .distinct()
        .singleOrNull()
    val fontFamily = uniformFontFamily ?: baseFontFamily
    val fontWeight = spans.map { it.fontWeight?.weight }.distinct().singleOrNull()
    val fontStyle =
      spans.map { LayoutTextFontLabels.fontStyleName(it.fontStyle) }.distinct().singleOrNull()
    val fontVariationSettings =
      spans
        .map {
          LayoutTextFontLabels.fontVariationLabel(
            it.fontFamily,
            it.fontWeight,
            it.fontStyle,
            density,
          )
        }
        .distinct()
        .singleOrNull()
    val fontFeatureSettings =
      spans.map { it.fontFeatureSettings?.takeIf(String::isNotBlank) }.distinct().singleOrNull()
    val letterSpacing = spans.map { it.letterSpacing.toWireTextUnit() }.distinct().singleOrNull()
    // Resolved over the *effective ranges*, exactly like the `sp`/`em` value above — not off the
    // paragraph style. `SpanStyle` carries `letterSpacing`, so an `AnnotatedString` can override it
    // per range: reading the paragraph here would let a whole-string span be overruled by the
    // paragraph's tracking (the px value wins in the export), and would report a partial override
    // as uniform where the string value correctly collapses to null. `em` is a multiple of the
    // *resolved* size, so it resolves against the px size above rather than the `sp` nominal.
    val letterSpacingPx =
      spansWithDensity
        .map { (style, spanDensity) -> style.letterSpacing.resolvePx(spanDensity, fontSizePx) }
        .distinct()
        .singleOrNull()
    // Line height is a paragraph-level property (not carried on `SpanStyle`), so read it per
    // result.
    val lineHeight =
      results
        .mapNotNull { it.layoutInput.style.lineHeight.toWireTextUnit() }
        .distinct()
        .singleOrNull()
    val lineHeightPx =
      results
        .mapNotNull { r ->
          r.layoutInput.style.lineHeight.resolvePx(r.layoutInput.density, fontSizePx)
        }
        .distinct()
        .singleOrNull()
    // Paragraph alignment, also paragraph-level (not on `SpanStyle`). The figma-svg export anchors
    // a single-line `<text>` off this (issue #2885); without it `TextAlign.Center` exported
    // left-anchored at the start of the layout bounds, a visible drift on any `fillMaxWidth()`
    // heading.
    val textAlign =
      results.mapNotNull { textAlignName(it.layoutInput.style.textAlign) }.distinct().singleOrNull()
    // Carried alongside it so the export can resolve the *logical* alignments (`start`/`end`),
    // which Compose mirrors under RTL. Read off the layout input rather than inferred from the
    // locale: a composable can flip direction locally via `LocalLayoutDirection`.
    val layoutDirection =
      results
        .mapNotNull { layoutDirectionName(it.layoutInput.layoutDirection) }
        .distinct()
        .singleOrNull()
    val truncated = results.any { it.hasVisualOverflow }
    val didOverflowWidth = results.any { it.didOverflowWidth }
    val didOverflowHeight = results.any { it.didOverflowHeight }
    val lineCount = results.sumOf { it.lineCount }.takeIf { it > 0 }
    val maxLines =
      results
        .map { it.layoutInput.maxLines }
        .filter { it != Int.MAX_VALUE && it > 0 }
        .distinct()
        .singleOrNull()
    val overflow =
      results
        .map { it.layoutInput.overflow.toString() }
        .distinct()
        .singleOrNull()
        ?.takeIf { it.isNotBlank() }
    // Per-line geometry for wrapped or ellipsised text — only for a single [TextLayoutResult] (so
    // line offsets share one origin, the node's top-left). Wrapped text needs its exact break
    // points; a single ellipsised line needs the visible substring rather than the full source
    // string. An ellipsised line gets the "…" the render draws re-appended (the visible end
    // excludes it).
    val lines =
      results
        .singleOrNull()
        ?.takeIf { r -> r.lineCount >= 2 || (r.lineCount == 1 && r.isLineEllipsized(0)) }
        ?.let { r ->
          val str = r.layoutInput.text.text
          (0 until r.lineCount).map { i ->
            val start = r.getLineStart(i).coerceIn(0, str.length)
            val end = r.getLineEnd(i, true).coerceIn(start, str.length)
            val ellipsis = if (r.isLineEllipsized(i)) "…" else ""
            ComposeSemanticsTextLine(
              text = str.substring(start, end) + ellipsis,
              left = r.getLineLeft(i).roundToInt(),
              baseline = r.getLineBaseline(i).roundToInt(),
              start = start,
              end = end,
              // The width the render measured this line at, so a consumer can pin its own
              // rendering to it rather than trusting its text engine to agree (issue #3024).
              width = (r.getLineRight(i) - r.getLineLeft(i)).roundToInt().takeIf { it > 0 },
            )
          }
        }
    val styledSpans =
      results
        .singleOrNull()
        ?.takeIf { it.layoutInput.text.spanStyles.isNotEmpty() }
        ?.let { r -> r.effectiveStyleRanges().map { it to r.layoutInput.density } }
        ?.map { (range, spanDensity) ->
          ComposeSemanticsTextSpan(
            start = range.start,
            end = range.end,
            fontSize = range.style.fontSize.toWireTextUnit(),
            fontSizePx = range.style.fontSize.resolvePx(spanDensity),
            fontFamily =
              LayoutTextFontLabels.fontFamilyLabel(
                range.style.fontFamily,
                range.style.fontWeight,
                range.style.fontStyle,
              ),
            fontWeight = range.style.fontWeight?.weight,
            fontStyle = LayoutTextFontLabels.fontStyleName(range.style.fontStyle),
            foregroundColor =
              range.style.color.takeIf { it != Color.Unspecified }?.let(::colorToWireString),
          )
        }
    return LayoutTextDetails(
      text = text,
      fontSize = fontSize,
      fontSizePx = fontSizePx,
      fontFamily = fontFamily,
      fontWeight = fontWeight,
      fontStyle = fontStyle,
      fontVariationSettings = fontVariationSettings,
      fontFeatureSettings = fontFeatureSettings,
      letterSpacing = letterSpacing,
      letterSpacingPx = letterSpacingPx,
      lineHeight = lineHeight,
      lineHeightPx = lineHeightPx,
      textAlign = textAlign,
      layoutDirection = layoutDirection,
      foregroundColor =
        unambiguousColor(results.flatMap { it.textColors() })?.let(::colorToWireString),
      backgroundColor =
        unambiguousColor(results.flatMap { it.backgroundColors() })?.let(::colorToWireString),
      lineCount = lineCount,
      maxLines = maxLines,
      overflow = overflow,
      truncated = truncated.takeIf { results.isNotEmpty() },
      didOverflowWidth = didOverflowWidth.takeIf { results.isNotEmpty() },
      didOverflowHeight = didOverflowHeight.takeIf { results.isNotEmpty() },
      lines = lines,
      spans = styledSpans,
    )
  }

  /**
   * The effective [SpanStyle]s drawn by this result: each `spanStyle` merged over the paragraph (so
   * a span that sets only, say, `fontWeight` still inherits the paragraph family), plus the bare
   * paragraph style **iff** some of the text is not covered by a span. An uncovered run draws at
   * the (possibly unspecified) paragraph style, which is a distinct face from any span override and
   * must register as ambiguity (issue #1934); but when spans tile the whole string the paragraph
   * base draws nothing, so including it would invent a phantom face and wrongly flag a uniform node
   * as mixed. Lets the typography extraction reason about every face actually drawn.
   */
  private fun TextLayoutResult.effectiveSpanStyles(): List<SpanStyle> {
    return effectiveStyleRanges().map { it.style }
  }

  private data class EffectiveStyleRange(val start: Int, val end: Int, val style: SpanStyle)

  /**
   * Effective style for every drawn UTF-16 interval. Compose spans may overlap: each active style
   * is merged over the paragraph in declaration order, so a colour-only mention keeps the Karla
   * base while a nested code range can explicitly replace it with monospace.
   */
  private fun TextLayoutResult.effectiveStyleRanges(): List<EffectiveStyleRange> {
    val paragraph = layoutInput.style.toSpanStyle()
    val annotated = layoutInput.text
    val length = annotated.text.length
    val spans = annotated.spanStyles
    if (spans.isEmpty() || length <= 0) {
      return listOf(EffectiveStyleRange(0, length, paragraph))
    }
    val boundaries = buildSet {
      add(0)
      add(length)
      spans.forEach {
        add(it.start.coerceIn(0, length))
        add(it.end.coerceIn(0, length))
      }
    }
      .sorted()
    val ranges =
      boundaries.zipWithNext().mapNotNull { (start, end) ->
        if (start >= end) return@mapNotNull null
        val effective =
          spans
            .filter { it.start < end && it.end > start }
            .fold(paragraph) { style, span -> style.merge(span.item) }
        EffectiveStyleRange(start, end, effective)
      }
    // Adjacent source ranges with the same effective style need no separate SVG tspan.
    return ranges.fold(mutableListOf()) { merged, range ->
      val previous = merged.lastOrNull()
      if (previous != null && previous.end == range.start && previous.style == range.style) {
        merged[merged.lastIndex] = previous.copy(end = range.end)
      } else {
        merged += range
      }
      merged
    }
  }

  private fun TextLayoutResult.textColors(): List<Color> = buildList {
    add(layoutInput.style.color)
    layoutInput.text.spanStyles.forEach { add(it.item.color) }
  }

  private fun TextLayoutResult.backgroundColors(): List<Color> = buildList {
    add(layoutInput.style.background)
    layoutInput.text.spanStyles.forEach { add(it.item.background) }
  }

  private fun unambiguousColor(colors: List<Color>): Color? =
    colors.filter { it != Color.Unspecified }.distinct().singleOrNull()

  private fun colorToWireString(color: Color): String =
    "#${String.format(Locale.US, "%08X", color.toArgb())}"

  /** The alignment names the export knows how to act on; anything else is dropped, not guessed. */
  private val WIRE_TEXT_ALIGNS = setOf("left", "right", "center", "justify", "start", "end")

  /**
   * A resolved paragraph [TextAlign][androidx.compose.ui.text.style.TextAlign] as a lowercase wire
   * name (`"center"`, `"end"`, …), or null when the style leaves it unset. Read through
   * `toString()` rather than by comparing against the `TextAlign` constants: the type is an inline
   * value class whose shape moved between Compose versions (nullable, then non-null with an
   * `Unspecified` sentinel), while its string form (`"Center"`, `"Unspecified"`) held steady across
   * both. An unrecognised value — `Unspecified` today, some future addition tomorrow — is dropped
   * rather than guessed at, so the `<text>` keeps its historical left anchor.
   */
  private fun textAlignName(align: Any?): String? {
    val raw = align?.toString()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return raw.takeIf { it in WIRE_TEXT_ALIGNS }
  }

  /**
   * A resolved `LayoutDirection` as `"ltr"` / `"rtl"`, or null for anything unrecognised. Read
   * through `toString()` for the same reason as [textAlignName] — the enum's name (`Ltr`/`Rtl`) is
   * the stable part of its surface.
   */
  private fun layoutDirectionName(direction: Any?): String? =
    when (direction?.toString()?.trim()?.lowercase()) {
      "ltr" -> "ltr"
      "rtl" -> "rtl"
      else -> null
    }

  /** A resolved [TextUnit] as `"<value>sp"` / `"<value>em"`; null for unspecified / other types. */
  private fun TextUnit.toWireTextUnit(): String? =
    when (type) {
      TextUnitType.Sp -> "${value}sp"
      TextUnitType.Em -> "${value}em"
      else -> null
    }

  /**
   * This [TextUnit] in px, as [density] resolves it (issue #3024).
   *
   * [density] must be the layout's own `Density` — `TextLayoutInput.density`, the object the render
   * measured with. On API 34+ that carries the platform `FontScaleConverter`, so `sp` → px follows
   * the **non-linear** font-scale curve: body sizes take the full multiplier, display sizes take
   * almost none. `sp × density × fontScale` is not that curve, which is what over-sized exported
   * headings on `fontScale != 1` renders.
   *
   * `em` is a multiple of the resolved font size rather than a density conversion, so it needs
   * [fontSizePx] and yields null without one. Rounded to 2dp: the extra digits are float noise from
   * the conversion, not measured precision. Null for unspecified/unknown units, and if the
   * conversion throws (an `em` reaching the `Density` path on some Compose version).
   */
  private fun TextUnit.resolvePx(density: Density, fontSizePx: Double? = null): Double? =
    when (type) {
      TextUnitType.Sp ->
        runCatching { with(density) { toPx() } }.getOrNull()?.toDouble()?.let(::roundPx)
      TextUnitType.Em -> fontSizePx?.let { roundPx(value.toDouble() * it) }
      else -> null
    }

  private fun roundPx(v: Double): Double = (v * 100.0).roundToInt() / 100.0

  private data class LayoutTextDetails(
    val text: String?,
    val fontSize: String?,
    val fontSizePx: Double?,
    val fontFamily: String?,
    val fontWeight: Int?,
    val fontStyle: String?,
    val fontVariationSettings: String?,
    val fontFeatureSettings: String?,
    val letterSpacing: String?,
    val letterSpacingPx: Double?,
    val lineHeight: String?,
    val lineHeightPx: Double?,
    val textAlign: String?,
    val layoutDirection: String?,
    val foregroundColor: String?,
    val backgroundColor: String?,
    val lineCount: Int?,
    val maxLines: Int?,
    val overflow: String?,
    val truncated: Boolean?,
    val didOverflowWidth: Boolean?,
    val didOverflowHeight: Boolean?,
    val lines: List<ComposeSemanticsTextLine>?,
    val spans: List<ComposeSemanticsTextSpan>?,
  )

  /**
   * Groups the resolved typographic identity into the wire [ComposeSemanticsTypography] object
   * (issues #1934, #1903), or null when the node declares nothing typographic — so a node omits
   * `typography` entirely rather than carrying an all-null object, mirroring how `tokens` behaves.
   */
  private fun LayoutTextDetails.typography(): ComposeSemanticsTypography? =
    if (
      fontSize == null &&
        fontFamily == null &&
        fontWeight == null &&
        fontStyle == null &&
        fontVariationSettings == null &&
        fontFeatureSettings == null &&
        letterSpacing == null &&
        lineHeight == null &&
        textAlign == null
    )
      null
    else
      ComposeSemanticsTypography(
        fontSize = fontSize,
        fontSizePx = fontSizePx,
        fontFamily = fontFamily,
        fontWeight = fontWeight,
        fontStyle = fontStyle,
        fontVariationSettings = fontVariationSettings,
        fontFeatureSettings = fontFeatureSettings,
        letterSpacing = letterSpacing,
        letterSpacingPx = letterSpacingPx,
        lineHeight = lineHeight,
        lineHeightPx = lineHeightPx,
        textAlign = textAlign,
        layoutDirection = layoutDirection,
        spans = spans,
      )

  /** Groups the resolved text colours (issue #1903), or null when the node resolves none. */
  private fun LayoutTextDetails.textColor(): ComposeSemanticsTextColor? =
    if (foregroundColor == null && backgroundColor == null) null
    else ComposeSemanticsTextColor(foreground = foregroundColor, background = backgroundColor)

  /** Groups the resolved line/overflow metrics (issue #1903), or null when the node has none. */
  private fun LayoutTextDetails.textOverflow(): ComposeSemanticsTextOverflow? =
    if (
      lineCount == null &&
        maxLines == null &&
        overflow == null &&
        truncated == null &&
        didOverflowWidth == null &&
        didOverflowHeight == null
    )
      null
    else
      ComposeSemanticsTextOverflow(
        lineCount = lineCount,
        maxLines = maxLines,
        overflow = overflow,
        truncated = truncated,
        didOverflowWidth = didOverflowWidth,
        didOverflowHeight = didOverflowHeight,
        lines = lines,
      )

  private fun androidx.compose.ui.geometry.Rect.toWireBounds(): String =
    "${left.toInt()},${top.toInt()},${right.toInt()},${bottom.toInt()}"
}

/**
 * Flatten a projected semantics tree into the compact [RecordingProbeNode] list (issue #1786),
 * keeping only nodes with a stable Compose-test finder. `contentDescription` is recovered from
 * [ComposeSemanticsNode.label] when it carries something other than the rendered [text] — the
 * projection collapses content-description-or-text into `label`, so a label that isn't just echoing
 * `text` is the node's content description.
 */
fun ComposeSemanticsNode.toProbeNodes(): List<RecordingProbeNode> = buildList {
  fun visit(node: ComposeSemanticsNode) {
    // A trial-measured subtree is a second copy of content the frame draws once, and it was never
    // placed. Probing it gives the recording backend duplicate matches: `assert.textEquals` fails
    // as ambiguous, and `assert.notVisible` fails for content that was never drawn. See
    // `ComposeSemanticsNode.placed`.
    if (!node.placed) return
    val testTag = node.testTag?.takeIf { it.isNotBlank() }
    val text = node.text?.takeIf { it.isNotBlank() }
    val contentDescription = node.label?.takeIf { it.isNotBlank() && it != text }
    val role = node.role?.takeIf { it.isNotBlank() }
    // Merged text of the descendants (issue #2519): the container's visible text lives on a child
    // in the unmerged tree (`Button { Text("Add") }`), so carry it here — mirroring Compose's
    // merged semantics — so the flat snapshot can resolve `role`+`text` targets and answer
    // `assert.textEquals` without a live tree. Own text wins over this at resolution time.
    val mergedText = node.mergedDescendantText()
    // Keep a node when it has a stable finder (testTag / rendered text / content description) or is
    // a role-bearing container whose merged descendant text makes it a `role`+`text` finder — a
    // bare `Button { Text("Add") }` carries neither testTag nor own text, and dropping it would
    // make a `role`+`text` assertion fail closed on a control that is plainly on screen.
    if (
      testTag != null ||
        text != null ||
        contentDescription != null ||
        (role != null && mergedText != null)
    ) {
      add(
        RecordingProbeNode(
          testTag = testTag,
          text = text,
          contentDescription = contentDescription,
          role = role,
          clickable = node.clickable,
          mergedText = mergedText,
        ),
      )
    }
    node.children.forEach(::visit)
  }
  visit(this@toProbeNodes)
}

/**
 * Merged text of this node's **descendants** (issue #2519), depth-first and newline-joined — the
 * same separator Compose's merged semantics (and the desktop `resolvedNodeText`) use. Excludes the
 * node's own [ComposeSemanticsNode.text] so a resolver can prefer own text and fall back to this;
 * null when no descendant draws text.
 */
private fun ComposeSemanticsNode.mergedDescendantText(): String? {
  val parts = mutableListOf<String>()
  fun collect(n: ComposeSemanticsNode) {
    // Compose's merged semantics announce what is on screen, so an unplaced trial copy must not
    // contribute — it would double the container's text. See `ComposeSemanticsNode.placed`.
    if (!n.placed) return
    n.text?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
    n.children.forEach(::collect)
  }
  children.forEach(::collect)
  return parts.joinToString("\n").ifEmpty { null }
}

/** Producer for `layout/inspector`, backed by Compose's RootForTest/LayoutNode tree. */
object LayoutInspectorDataProducer {
  const val KIND: String = LayoutInspectorProduct.KIND
  const val SCHEMA_VERSION: Int = LayoutInspectorProduct.SCHEMA_VERSION
  const val FILE: String = LayoutInspectorProduct.FILE

  private val json = Json {
    encodeDefaults = false
    prettyPrint = false
  }

  fun writeArtifacts(
    rootDir: File,
    previewId: String,
    previewContext: PreviewContext,
    density: Float = 1f,
    fontScale: Float = 1f,
    fileSystem: FileSystem = SystemFileSystem,
  ) {
    val payload = buildPayload(previewContext, density, fontScale) ?: return
    writePayload(rootDir, previewId, payload, fileSystem)
  }

  /**
   * Desktop / CMP-portable overload (issue #1903): build the inspector tree directly from a
   * captured [root] `SemanticsNode` + composition [slotTables] — the inputs the desktop
   * `RenderEngine` holds after `scene.render()`. The Android path resolves these from a
   * `RootForTest`; desktop has no such handle, so this skips it. [LayoutInspectorExtractor] then
   * walks the `LayoutNode` reachable from the semantics root by reflection, identically on both
   * backends — which is what lets `layout/inspector` finally ship on desktop instead of serving a
   * never-written file.
   */
  fun writeArtifacts(
    rootDir: File,
    previewId: String,
    root: SemanticsNode,
    slotTables: List<CompositionData> = emptyList(),
    density: Float = 1f,
    fontScale: Float = 1f,
    fileSystem: FileSystem = SystemFileSystem,
  ) {
    val payload = buildPayload(root, slotTables, density, fontScale) ?: return
    writePayload(rootDir, previewId, payload, fileSystem)
  }

  /**
   * Builds the [LayoutInspectorPayload] from a captured [root] semantics node + composition
   * [slotTables] without writing it — the in-memory sibling of [writeArtifacts] that lets a
   * downstream producer (the `compose/figma-svg` export) reuse the same walked tree, with its
   * composable [LayoutInspectorNode.component] names and resolved container tokens, that this
   * product serialises to disk. Returns null when the layout tree can't be reached (same guard as
   * [LayoutInspectorExtractor.buildPayload], which this delegates to).
   */
  fun buildPayload(
    root: SemanticsNode,
    slotTables: List<CompositionData> = emptyList(),
    density: Float = 1f,
    fontScale: Float = 1f,
  ): LayoutInspectorPayload? =
    LayoutInspectorExtractor.buildPayload(root, slotTables, density, fontScale)

  /**
   * Android in-memory sibling: build the layout payload from the engine-assembled [PreviewContext]
   * (the same input [writeArtifacts] uses), so the `compose/figma-svg` extension can reuse the
   * walked tree without re-reading the serialized file. Returns null when the layout tree can't be
   * reached.
   */
  fun buildPayload(
    previewContext: PreviewContext,
    density: Float = 1f,
    fontScale: Float = 1f,
  ): LayoutInspectorPayload? {
    val root = previewContext.inspection.rootForTest as? RootForTest ?: return null
    return LayoutInspectorExtractor.buildPayload(
      root = root.semanticsOwner.unmergedRootSemanticsNode,
      slotTables = previewContext.inspection.slotTables.filterIsInstance<CompositionData>(),
      density = density,
      fontScale = fontScale,
    )
  }

  internal fun writePayload(
    rootDir: File,
    previewId: String,
    payload: LayoutInspectorPayload,
    fileSystem: FileSystem = SystemFileSystem,
  ) {
    val previewDir = rootDir.resolve(previewId).also { it.mkdirs() }
    fileSystem.write(previewDir.resolve(FILE).path.toPath()) {
      writeUtf8(json.encodeToString(LayoutInspectorPayload.serializer(), payload))
    }
  }
}

/**
 * Registry for `compose/semantics`. Path-transport by default; the inline-fallback read and
 * missing-file → NotAvailable plumbing come from [FileBackedDataProductRegistry].
 */
class ComposeSemanticsDataProductRegistry(private val rootDir: File) :
  FileBackedDataProductRegistry(
    capabilities =
      listOf(
        DataProductCapability(
          kind = ComposeSemanticsDataProducer.KIND,
          schemaVersion = ComposeSemanticsDataProducer.SCHEMA_VERSION,
          transport = DataProductTransport.PATH,
          attachable = true,
          fetchable = true,
          requiresRerender = false,
          displayName = "Compose semantics",
          facets = listOf(DataProductFacet.STRUCTURED),
          mediaTypes = listOf("application/json"),
          sampling = SamplingPolicy.End,
        ),
      ),
  ) {
  // The producer keys its directory on the render's `outputBaseName`, which is the previewId on the
  // renderNow lane but the manifest stem on the routed one (compose-preview-server#1166). Track the
  // latest concrete output per preview, as the figma-svg registry does, so a fetch finds the file
  // either way.
  private val latestOutputBaseNameByPreviewId =
    java.util.concurrent.ConcurrentHashMap<String, String>()

  override fun onRender(
    previewId: String,
    result: RenderResult,
    overrides: ee.schimke.composeai.daemon.protocol.PreviewOverrides?,
    previewContext: ee.schimke.composeai.data.render.PreviewContext?,
  ) {
    result.outputBaseName?.let { latestOutputBaseNameByPreviewId[previewId] = it }
  }

  override fun fileFor(previewId: String, kind: String): File? =
    if (kind == ComposeSemanticsDataProducer.KIND)
      rootDir
        .resolve(latestOutputBaseNameByPreviewId[previewId] ?: previewId)
        .resolve(ComposeSemanticsDataProducer.FILE)
    else null
}

/**
 * Registry for `layout/inspector`. Path-transport by default with the inline-fallback the base
 * class supplies via `inline=true` upgrade.
 */
class LayoutInspectorDataProductRegistry(private val rootDir: File) :
  FileBackedDataProductRegistry(
    capabilities =
      listOf(
        DataProductCapability(
          kind = LayoutInspectorDataProducer.KIND,
          schemaVersion = LayoutInspectorDataProducer.SCHEMA_VERSION,
          transport = DataProductTransport.PATH,
          attachable = true,
          fetchable = true,
          requiresRerender = false,
        ),
      ),
  ) {
  override fun fileFor(previewId: String, kind: String): File? =
    if (kind == LayoutInspectorDataProducer.KIND)
      rootDir.resolve(previewId).resolve(LayoutInspectorDataProducer.FILE)
    else null
}
