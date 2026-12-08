package ee.schimke.composeai.daemon

import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.ModifierInfo
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorCurvedText
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorTransform
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorVectorGraphic
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorVectorPath
import java.lang.reflect.Method
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What one layout walk reads: an owner's unmerged root `SemanticsNode` (the walk climbs from it to
 * the `LayoutNode` tree) and the owner's compositions, which name each node's composable.
 */
internal data class LayoutInspectorCaptureContext(
  val rootSemanticsNode: Any,
  val slotTables: List<CompositionData> = emptyList(),
)

/**
 * Domain facade for turning Compose's runtime layout tree into the stable layout-inspector wire
 * model.
 *
 * Callers should not know whether the implementation uses public APIs, internal Compose APIs, or
 * reflection. The public surface is the model we want: inspect a root semantics node and slot table
 * context, get a [LayoutInspectorNode].
 */
internal object ComposeLayoutInspector {
  /**
   * [density] (dp = px / density) is threaded only to resolve percent-based corner radii
   * (`CircleShape`) into dp on the per-node [LayoutInspectorNode.tokens]; the default of `1f`
   * leaves px-equals-dp captures unchanged, matching [ComposeSemanticsDataProducer.buildPayload].
   */
  fun inspect(
    context: LayoutInspectorCaptureContext,
    density: Float = 1f,
    fontScale: Float = 1f,
  ): LayoutInspectorNode? {
    val root = LayoutTreeAccess.rootLayoutNode(context.rootSemanticsNode) ?: return null
    val sources = LayoutSourceIndex(context.slotTables)
    return root.toWireNode(
      rootCoordinates = null,
      sources = sources,
      density = density,
      fontScale = fontScale,
      glimmerContentColor = null,
    )
  }

  private fun LayoutNodeFacade.toWireNode(
    rootCoordinates: LayoutCoordinates?,
    sources: LayoutSourceIndex,
    density: Float,
    fontScale: Float,
    // The Glimmer content colour in force at this node: what the nearest `Modifier.surface` /
    // `Modifier.contentColorProvider` **above** it provides. Glimmer's `Icon` tints itself with
    // `currentContentColor()`, an ancestor traversal, and its tint rides on an element that
    // publishes no inspectable properties at all — so the colour has to be threaded down the walk
    // rather than read off the icon's own chain. Null means "no Glimmer provider above", which is
    // every non-Glimmer tree.
    glimmerContentColor: Color?,
  ): LayoutInspectorNode {
    val rootCoords = rootCoordinates ?: coordinates
    val source = sources.sourceFor(raw)
    // The node's own identity (own `C(...)` or measure-policy class) drives raster/curved matching;
    // the friendly, possibly-inherited label rides separately in `displayName`. Keying matching off
    // the own identity keeps an inherited label like `IconButton` (⊃ `Icon`) from wrongly
    // rasterising a non-opaque wrapper's subtree (#2469 follow-up).
    val ownComponent = source?.ownComponent ?: componentFallback
    val displayComponent = source?.component ?: componentFallback
    // A Wear `CurvedLayout`/`TimeText` draws text along an arc via a `CurvedTextChild` that no
    // LayoutNode represents; pull those runs (string + baseline arc + font) so the export can
    // reproduce them as an SVG `<textPath>` instead of dropping the clock.
    val curvedTexts =
      if (ownComponent.contains("Curved")) CurvedTextExtractor.extract(this) else emptyList()
    // An `Icon`/`Image` backed by an `ImageVector` paints through a `VectorPainter`; pull its path
    // tree (Tier 1) so the figma-svg export emits editable `<path>`s instead of a raster crop.
    // Reflective + best-effort: any failure (or a bitmap/gradient/transformed painter) yields null
    // and the node simply rasters as before.
    val modifiers = modifierInfo
    // A provider on *this* node's chain covers its descendants, not itself, so it is resolved
    // before the children are walked and after this node's own tint is read from
    // [glimmerContentColor]. Compose modifier order is outer→inner, so the last provider on the
    // chain is the nearest one to the content.
    val providedContentColor =
      modifiers.asReversed().firstNotNullOfOrNull { info ->
        GlimmerSurface.providedContentColor(info.modifier, info.coordinates)
      } ?: glimmerContentColor
    val children = children.map {
      it.toWireNode(rootCoords, sources, density, fontScale, providedContentColor)
    }
    // An `Icon`/`Image`'s `ImageVector` (Tier 1). Failing that, a *leaf* node that paints its
    // chrome
    // via an imperative draw modifier (`Slider`/progress/`Checkbox`/`RadioButton` draw into a bare
    // `Spacer`/`Canvas`) — re-invoke its draw lambda against a recording DrawScope and capture the
    // primitives as editable `<path>`s instead of rasterising. Both land on the same
    // `vectorGraphic`
    // and ride the same export path; anything the recorder can't represent yields null and the node
    // rasters as before. Restricted to childless nodes: a captured `vectorGraphic` makes the export
    // return a leaf (dropping children), so capturing a `Box(Modifier.drawBehind{…}){ Text(…) }`
    // container would delete its content — matching the leaf-only rule the raster-crop path uses.
    // Size the draw capture to the node's *placed* bounds, not its measured `size`. The export
    // scales the captured viewport onto the layer's `bounds` box, so the two must match; a node
    // with
    // `Modifier.minimumInteractiveComponentSize()` (every `RadioButton`/`Checkbox`/`IconButton`)
    // measures to the 48dp touch target while it paints at the smaller visual `bounds`, so sizing
    // the capture to `size` would place the drawn chrome in a 48dp viewport that the export then
    // shrinks onto the ~20dp box — the radio ring came out ~0.4× too small.
    val placedBounds = coordinates.boundsIn(rootCoords)
    val boundsW = placedBounds.right - placedBounds.left
    val boundsH = placedBounds.bottom - placedBounds.top
    // A detached / not-yet-placed node reports `(0,0,0,0)` bounds; `FigmaSvgModel.toLayer` recovers
    // those from the measured `size` (and places the vector against the recovered box), so fall
    // back
    // to `size` here when bounds are zero-area — otherwise a zero-sized viewport drops the chrome.
    val captureW = if (boundsW > 0) boundsW else width
    val captureH = if (boundsH > 0) boundsH else height
    val vectorGraphic =
      VectorGraphicExtractor.extract(this, glimmerContentColor)
        ?: if (children.isEmpty())
          DrawCaptureExtractor.extract(modifiers, captureW, captureH, density, fontScale)
        else null
    // Whatever the two vector captures above couldn't read, re-drawn in isolation as pixels
    // (issue #2937). Tier 3, deliberately last: an `ImageVector` or a recorded draw is editable
    // vector and always wins, so this only fires for a draw with no flat-paint form at all — a
    // transform, a shader, a bitmap, a native-canvas blit. Unlike the frame crop it holds no
    // descendant pixels, so it is *not* restricted to childless nodes: a container that draws
    // (every component the Remote Compose embedded player interprets) keeps its editable children
    // over its own captured chrome.
    // Curved runs are skipped for the same reason the export refuses to lay a capture under them: a
    // `CurvedLayout`/`TimeText` paints through a draw modifier, and `curvedTexts` above already
    // carries those runs as editable `<textPath>` geometry. Capturing here would spend an offscreen
    // render on pixels the export must then discard.
    val drawRaster =
      if (vectorGraphic == null && curvedTexts.isEmpty()) {
        DrawRasterCapture.capture(modifiers, density, fontScale) { info ->
          info.coordinates.boundsIn(rootCoords)
        }
      } else null
    val ownerId = semanticsId?.toString() ?: identityId
    val ripple = LayoutTreeAccess.rippleLayers(modifiers, rootCoords, density)
    val indications = ripple.indications
    // A drawWithContent outside clickable paints its foreground after the ripple; one inside it
    // paints before the ripple. Capture each after-content pass separately so it can be interleaved
    // with indications by modifier position instead of flattening every indication to the end.
    val indicationForegrounds =
      if (ripple.isEmpty()) emptyList()
      else
        modifiers.mapIndexedNotNull { modifierIndex, info ->
          DrawRasterCapture.captureForeground(listOf(info), density, fontScale) { candidate ->
              candidate.coordinates.boundsIn(rootCoords)
            }
            ?.let { raster ->
              val rasterBounds =
                LayoutInspectorBounds(raster.left, raster.top, raster.right, raster.bottom)
              modifierIndex to
                LayoutInspectorNode(
                  nodeId = "$ownerId-indication-foreground-$modifierIndex",
                  component = "$ownComponent Foreground",
                  bounds = rasterBounds,
                  size =
                    LayoutInspectorSize(
                      width = rasterBounds.right - rasterBounds.left,
                      height = rasterBounds.bottom - rasterBounds.top,
                    ),
                  drawRaster = raster,
                )
            }
        }
    val ownerTransform = coordinates.scaleIn(rootCoords)
    val wireModifiers = modifiers.mapNotNull { info ->
      info.toWireModifier(rootCoords, density, fontScale)
    }
    val resolvedTokens =
      ModifierTokenResolver.resolve(
          modifierInfo = modifiers,
          measurePolicy = measurePolicy,
          sizeWidthPx = width,
          sizeHeightPx = height,
          density = density,
        )
        // The box the fill/ring modifier drew into, measured off its own coordinator in the same
        // root space as `placedBounds` — the direct answer to the question `paintInset` and the
        // measured-size growth heuristic can only estimate (issue #3572).
        //
        // The FILL's modifier is preferred over a ring's, matching the precedence the resolver
        // itself uses: one box cannot describe both when a chain pads between them, and the fill
        // is the layer's dominant paint (a ring that resolves fully transparent is dropped by the
        // renderer outright, so taking its outer box would stretch a visible background over a
        // region nothing painted). A ring-only node — an `OutlinedCard`, a divider — still gets
        // its own box from the `border`.
        ?.let { resolved ->
          val hasVisibleFill =
            resolved.backgroundGradient != null ||
              resolved.backgroundColor?.let { color ->
                color.length >= 3 && !color.substring(1, 3).equals("00", ignoreCase = true)
              } == true
          val paint =
            modifiers.firstOrNull {
              hasVisibleFill && ModifierTokenResolver.fillsContainer(it.modifier)
            } ?: modifiers.firstOrNull { ModifierTokenResolver.ringsContainer(it.modifier) }
          paint
            ?.coordinates
            ?.boundsIn(rootCoords)
            ?.takeIf { it.right > it.left && it.bottom > it.top }
            ?.let { resolved.copy(paintBox = it) } ?: resolved
        }
    return LayoutInspectorNode(
      nodeId = ownerId,
      component = ownComponent,
      displayName = displayComponent.takeIf { it != ownComponent },
      source = source?.source,
      sourceInfo = source?.sourceInfo,
      bounds = placedBounds,
      size = LayoutInspectorSize(width = width, height = height),
      constraints = constraints,
      placed = placed,
      attached = attached,
      zIndex = zIndex,
      modifiers = wireModifiers,
      // Resolved tokens are computed by the shared resolver (issue #1903) from the same modifier
      // chain + measure policy + measured size this node already carries — `layout/inspector` is
      // the
      // canonical home for the modifier-derived token projection.
      tokens = resolvedTokens,
      curvedTexts = curvedTexts,
      // A captured vector is normally a leaf in FigmaSvgModel. When an indication is active, move
      // the vector into a synthetic first child so the model's leaf return cannot discard the
      // overlay that must paint after it.
      vectorGraphic = vectorGraphic.takeIf { ripple.isEmpty() },
      // The content-loading placeholder this chain declares, plus whether it is currently visible
      // (issue #2646). Resolved from the same modifier chain + measured size as `tokens`, by the
      // same resolver — the placeholder's own shape/colour, which `tokens` deliberately refuses as
      // *container* tokens, are meaningful here because they describe the placeholder block.
      placeholder =
        ModifierTokenResolver.resolvePlaceholder(
          modifierInfo = modifiers,
          sizeWidthPx = width,
          sizeHeightPx = height,
          density = density,
        ),
      drawRaster = drawRaster,
      // Capability from the live modifier-node chain, not the serialized element name. A custom
      // NodeElement may delegate its entire draw to a CacheDrawModifierNode while exposing no
      // `onDraw` lambda for the vector/raster replay tiers (Material 3 wavy progress indicators).
      drawsContent = drawsContent,
      modifiesDrawnContent =
        DrawContentEffectProbe.modifiesContent(modifiers, captureW, captureH, density),
      transform = ownerTransform,
      // A Material indication draws after its inner content but before the foreground of any outer
      // drawWithContent modifier. ModifierInfo is outer-to-inner, so sorting descending
      // reconstructs
      // the unwind order: deepest foreground/indication first, outermost last.
      children =
        children +
          vectorGraphic
            ?.takeIf { ripple.isNotEmpty() }
            ?.let {
              LayoutInspectorNode(
                nodeId = "$ownerId-indication-content",
                component = "$ownComponent Graphic",
                bounds = placedBounds,
                size = LayoutInspectorSize(width = width, height = height),
                vectorGraphic = it,
                transform = ownerTransform,
              )
            }
            .let(::listOfNotNull) +
          buildList<Pair<Int, LayoutInspectorNode>> {
              indications.forEachIndexed { index, indication ->
                add(indication.modifierIndex to indication.toWireNode(ownerId, index))
              }
              // After the state layer, exactly as `RippleNode.draw` paints it: the ring is the
              // last thing on top of a focused component.
              ripple.focusRings.forEachIndexed { index, ring ->
                ring.toWireNodes(ownerId, index).forEach { add(ring.modifierIndex to it) }
              }
              addAll(indicationForegrounds)
            }
            .sortedByDescending { it.first }
            .map { it.second },
    )
  }

  /**
   * The node's draw-time scale relative to the root — the product of every `graphicsLayer` scale
   * between it and the root — or null for the identity (the overwhelmingly common case). The sign
   * is retained for an axis-aligned mirror such as Material 3's vertical slider track (`scaleY =
   * -1`); the previous distance-only measurement erased it and exported the active track at the
   * opposite end.
   *
   * Measured, not reflected: two of the node's own corner offsets are mapped into root space and
   * compared against their un-transformed span. That reads the *composed* transform through the
   * public [LayoutCoordinates] API, so it is backend-agnostic (Android and skiko alike) and —
   * unlike reading a `GraphicsLayerScope` off the coordinator — can't be confused by Compose
   * reusing one scope instance across every layer it updates.
   *
   * A zero-area node has no measurable scale and yields null rather than a divide-by-zero.
   */
  private fun LayoutCoordinates?.scaleIn(
    rootCoordinates: LayoutCoordinates?,
  ): LayoutInspectorTransform? {
    if (this == null || rootCoordinates == null || !isAttached) return null
    val w = size.width
    val h = size.height
    if (w <= 0 || h <= 0) return null
    val transform =
      try {
        val origin = rootCoordinates.localPositionOf(this, Offset.Zero)
        val right = rootCoordinates.localPositionOf(this, Offset(w.toFloat(), 0f))
        val down = rootCoordinates.localPositionOf(this, Offset(0f, h.toFloat()))
        val xAxis = right - origin
        val yAxis = down - origin

        fun signedAxisScale(delta: Offset, localExtent: Int, horizontal: Boolean): Float {
          val magnitude = delta.getDistance() / localExtent
          // A rotated axis cannot be represented by LayoutInspectorTransform's scale-only model;
          // preserve its old positive magnitude. For an axis-aligned vector, however, the dominant
          // component's sign is the mirror information SVG placement needs.
          val along = if (horizontal) delta.x else delta.y
          val across = if (horizontal) delta.y else delta.x
          return if (kotlin.math.abs(along) >= kotlin.math.abs(across) && along < 0f) {
            -magnitude
          } else {
            magnitude
          }
        }

        LayoutInspectorTransform(
          scaleX = signedAxisScale(xAxis, w, horizontal = true),
          scaleY = signedAxisScale(yAxis, h, horizontal = false),
          // The same two mapped axes already give the in-plane rotation: the angle the node's
          // local x-axis makes in root space. Degrees clockwise, matching SVG's y-down sense, so a
          // consumer can hand it straight to `rotate(…)`.
          rotationDegrees =
            Math.toDegrees(kotlin.math.atan2(xAxis.y.toDouble(), xAxis.x.toDouble())).toFloat(),
        )
      } catch (_: Throwable) {
        return null
      }
    return transform.takeIf { it.scaled || it.rotated }
  }

  /** Turns one live Material opacity indication into an editable, correctly ordered SVG subtree. */
  private fun LayoutTreeAccess.Indication.toWireNode(
    ownerId: String,
    index: Int,
  ): LayoutInspectorNode {
    val centerX = (bounds.left + bounds.right) / 2.0
    val centerY = (bounds.top + bounds.bottom) / 2.0
    val scaleX = abs(transform?.scaleX?.toDouble() ?: 1.0)
    val scaleY = abs(transform?.scaleY?.toDouble() ?: 1.0)
    val angle = Math.toRadians((transform?.rotationDegrees ?: 0f).toDouble())
    // The circle is measured in the ripple node's local pixels. Map its two axes into root space
    // before constructing the captured AABB; FigmaSvgModel uses the local size + transform below
    // to recover and rotate the actual ellipse from this box.
    val halfWidth =
      radiusPx.toDouble() *
        sqrt((scaleX * cos(angle)).let { it * it } + (scaleY * sin(angle)).let { it * it })
    val halfHeight =
      radiusPx.toDouble() *
        sqrt((scaleX * sin(angle)).let { it * it } + (scaleY * cos(angle)).let { it * it })
    val circleBounds =
      LayoutInspectorBounds(
        left = (centerX - halfWidth).roundToInt(),
        top = (centerY - halfHeight).roundToInt(),
        right = (centerX + halfWidth).roundToInt(),
        bottom = (centerY + halfHeight).roundToInt(),
      )
    val nonUniformScale = abs(scaleX - scaleY) > 0.001
    val circle =
      LayoutInspectorNode(
        nodeId = "$ownerId-indication-$index-circle",
        component = if (pressed) "Material Press Ripple" else "Material State Layer",
        bounds = circleBounds,
        size =
          LayoutInspectorSize(
            width = (radiusPx * 2f).roundToInt(),
            height = (radiusPx * 2f).roundToInt(),
          ),
        tokens =
          ComposeSemanticsTokens(
            backgroundColor = colorWithOpacity(argb, alpha),
            shape = "circle".takeUnless { nonUniformScale },
            // A non-uniformly scaled circle is an ellipse, not the capsule produced by applying
            // CircleShape to a rectangular box. The unit contour scales with the recovered box.
            shapePath = UNIT_CIRCLE_PATH.takeIf { nonUniformScale },
          ),
        transform = transform,
      )
    return LayoutInspectorNode(
      nodeId = "$ownerId-indication-$index",
      component = "Material Indication",
      bounds = bounds,
      size =
        LayoutInspectorSize(
          width = localWidthPx,
          height = localHeightPx,
        ),
      tokens = ComposeSemanticsTokens(clipsContent = true).takeIf { bounded },
      children = listOf(circle),
      transform = transform,
    )
  }

  /**
   * Turns Material's inset focus ring into editable stroked layers — one per band, in paint order.
   *
   * Each band is a `borderColor` + `borderWidth` layer on the box the stroke runs inwards from,
   * which is the shape the SVG emitter already draws a `Modifier.border` as: it centres the stroke
   * half a width inside the box so the band's outer edge lands on the bound, exactly as Compose's
   * own border does. So the ring needs no bespoke emitter — it is a border, drawn where Material
   * drew it.
   */
  private fun LayoutTreeAccess.FocusRing.toWireNodes(
    ownerId: String,
    index: Int,
  ): List<LayoutInspectorNode> = strokes.mapIndexed { strokeIndex, stroke ->
    LayoutInspectorNode(
      nodeId = "$ownerId-focus-ring-$index-$strokeIndex",
      component = "Material Focus Ring",
      bounds = stroke.bounds,
      size = LayoutInspectorSize(width = stroke.localWidthPx, height = stroke.localHeightPx),
      tokens =
        ComposeSemanticsTokens(
          borderColor = "#%08X".format(stroke.argb),
          borderWidth = "${stroke.widthDp}dp",
          cornerRadiusPx = stroke.cornerRadiusPx,
          shapePath = stroke.shapePath,
        ),
      transform = transform,
    )
  }

  private val UNIT_CIRCLE_PATH: String =
    (0 until 48)
      .joinToString(" ") { index ->
        val angle = 2.0 * PI * index / 48.0
        val x = (0.5 + 0.5 * cos(angle)).roundedPathCoordinate()
        val y = (0.5 + 0.5 * sin(angle)).roundedPathCoordinate()
        "${if (index == 0) 'M' else 'L'}$x,$y"
      }
      .plus(" Z")

  private fun Double.roundedPathCoordinate(): Double =
    kotlin.math.round(this * 1_000_000.0) / 1_000_000.0

  private fun colorWithOpacity(argb: Int, opacity: Float): String {
    val sourceAlpha = (argb ushr 24 and 0xFF) / 255f
    val alpha = (sourceAlpha * opacity.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
    return "#%08X".format(alpha.shl(24) or (argb and 0x00FFFFFF))
  }

  private fun ModifierInfo.toWireModifier(
    rootCoordinates: LayoutCoordinates?,
    density: Float,
    fontScale: Float,
  ): LayoutInspectorModifier? {
    val inspectable = modifier as? InspectableValue
    val name =
      inspectable?.nameFallback?.takeIf { it.isNotBlank() } ?: modifier.javaClass.simpleName
    val value = inspectable?.valueOverride?.wireValue()
    val properties =
      inspectable
        ?.inspectableElements
        ?.associate { it.name to it.value.wireValue() }
        .orEmpty()
        .toMutableMap()
    // The Text modifier is the canonical owner of the visible string and authored TextStyle, so
    // retain its compact projection for every Text node. The measured TextLayoutResult still wins
    // when available because it carries resolved px, wrapping, baselines and spans; this projection
    // covers a cleared layout-result hook and prevents accessibility semantics from replacing the
    // visible glyphs.
    val modifierClass = modifier.javaClass.simpleName
    if (
      modifierClass == "TextAnnotatedStringElement" || modifierClass == "TextStringSimpleElement"
    ) {
      val text = reflectedDeclaredField(modifier, "text")?.toString()?.takeIf { it.isNotBlank() }
      val style = reflectedDeclaredField(modifier, "style") as? TextStyle
      text?.let { properties["layoutText"] = it }
      style?.let {
        val fontSizePx = it.fontSize.resolveLayoutTextPx(density, fontScale)
        it.fontSize.toLayoutTextUnit()?.let { value -> properties["layoutTextFontSize"] = value }
        fontSizePx?.let { value -> properties["layoutTextFontSizePx"] = value.toString() }
        layoutTextFontFamilyLabel(it.fontFamily, it.fontWeight, it.fontStyle)?.let { family ->
          properties["layoutTextFontFamily"] = family
        }
        it.fontWeight?.weight?.let { weight ->
          properties["layoutTextFontWeight"] = weight.toString()
        }
        it.fontStyle?.toString()?.let { fontStyle -> properties["layoutTextFontStyle"] = fontStyle }
        if (it.color != Color.Unspecified) {
          properties["layoutTextColor"] = "#%08X".format(it.color.toArgb())
        }
        it.lineHeight.toLayoutTextUnit()?.let { value ->
          properties["layoutTextLineHeight"] = value
        }
        it.lineHeight.resolveLayoutTextPx(density, fontScale, fontSizePx)?.let { value ->
          properties["layoutTextLineHeightPx"] = value.toString()
        }
        it.letterSpacing.toLayoutTextUnit()?.let { value ->
          properties["layoutTextLetterSpacing"] = value
        }
        it.letterSpacing.resolveLayoutTextPx(density, fontScale, fontSizePx)?.let { value ->
          properties["layoutTextLetterSpacingPx"] = value.toString()
        }
      }
    }
    // Desktop/release Compose commonly compiles `BackgroundElement` inspector properties out, so
    // a `Modifier.background(Brush…)` otherwise serialises as an empty modifier and the figma-svg
    // model cannot distinguish a real gradient from an unpainted node. Carry only the presence /
    // identity string of the brush; hybrid export uses it as the signal to crop the complete layer
    // from the rendered frame rather than silently dropping the paint.
    if (
      "brush" !in properties &&
        (name == "background" || modifier.javaClass.simpleName == "BackgroundElement")
    ) {
      runCatching {
        modifier.javaClass.getDeclaredField("brush").apply { isAccessible = true }.get(modifier)
      }
        .getOrNull()
        ?.let { properties["brush"] = it.wireValue() }
    }
    if (
      "alpha" !in properties &&
        (name == "graphicsLayer" || modifier.javaClass.simpleName.contains("GraphicsLayer"))
    ) {
      ModifierTokenResolver.graphicsLayerAlpha(this)?.let { properties["alpha"] = it.toString() }
    }
    // Mark the coordinator that actually clipped the captured frame. This catches both a static
    // `Modifier.clip(shape)` graphics layer and Foundation's runtime scroll clip, whose element has
    // no `clip` field. The latter owns the final viewport under lookahead (#3056).
    if ("clip" !in properties && ModifierTokenResolver.appliedClipsContent(coordinates)) {
      properties["clip"] = "true"
    } else if (
      "clip" !in properties &&
        (name == "graphicsLayer" || modifier.javaClass.simpleName.contains("GraphicsLayer"))
    ) {
      // Compatibility fallback for Compose versions that do not expose `isClipping` on the
      // coordinator: retain the element-field path used for a static graphics-layer clip.
      runCatching {
        modifier.javaClass
          .getDeclaredField("clip")
          .apply { isAccessible = true }
          .getBoolean(modifier)
      }
        .getOrNull()
        ?.let { if (it) properties["clip"] = "true" }
    }
    return LayoutInspectorModifier(
      name = name,
      value = value,
      properties = properties,
      bounds = coordinates.boundsIn(rootCoordinates),
      // Marks the entries that ARE the placeholder (issue #2646) — the shimmer's element, or the
      // anonymous `drawWithContent`/`graphicsLayer` pair `Modifier.placeholder` lowers to. The
      // export drops only these when ignoring an inactive placeholder, so a real
      // `Modifier.drawBehind {…}` on the same chain keeps its raster.
      placeholder = ModifierTokenResolver.isPlaceholderElement(modifier),
    )
  }

  private fun reflectedDeclaredField(instance: Any, name: String): Any? = runCatching {
    instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)
  }
    .getOrNull()

  private fun TextUnit.toLayoutTextUnit(): String? =
    when (type) {
      TextUnitType.Sp -> "${value}sp"
      TextUnitType.Em -> "${value}em"
      else -> null
    }

  /**
   * Resolves modifier-backed text with the nonlinear font-scale table Android Compose uses on API
   * 34+. Desktop and older Android runtimes retain the legacy linear conversion. Reflection keeps
   * this connector portable: its published JVM artifact cannot link Android's ui-unit variant, but
   * that variant is present when the Android renderer invokes this path.
   */
  private fun TextUnit.resolveLayoutTextPx(
    density: Float,
    fontScale: Float,
    fontSizePx: Double? = null,
  ): Double? =
    when (type) {
      TextUnitType.Sp -> {
        val dp = nonlinearSpToDp(value, fontScale) ?: (value * fontScale)
        roundLayoutTextPx(dp.toDouble() * density)
      }
      TextUnitType.Em -> fontSizePx?.let { roundLayoutTextPx(value.toDouble() * it) }
      else -> null
    }

  private fun nonlinearSpToDp(sp: Float, fontScale: Float): Float? {
    if (fontScale == 1f || androidSdkInt()?.let { it < 34 } != false) return null
    return runCatching {
      val factoryClass =
        Class.forName("androidx.compose.ui.unit.fontscaling.FontScaleConverterFactory")
      val factory = factoryClass.getField("INSTANCE").get(null)
      val converter =
        factoryClass
          .getMethod("forScale", Float::class.javaPrimitiveType)
          .invoke(factory, fontScale) ?: return null
      (converter.javaClass
          .getMethod("convertSpToDp", Float::class.javaPrimitiveType)
          .invoke(converter, sp) as Number)
        .toFloat()
    }
      .getOrNull()
  }

  private fun androidSdkInt(): Int? = runCatching {
    Class.forName("android.os.Build\$VERSION").getField("SDK_INT").getInt(null)
  }
    .getOrNull()

  private fun roundLayoutTextPx(value: Double): Double = (value * 100.0).roundToInt() / 100.0

  private fun LayoutCoordinates?.boundsIn(
    rootCoordinates: LayoutCoordinates?,
  ): LayoutInspectorBounds =
    if (this == null || rootCoordinates == null) {
      LayoutInspectorBounds(0, 0, 0, 0)
    } else {
      val rect =
        try {
          rootCoordinates.localBoundingBoxOf(this, clipBounds = false)
        } catch (_: Throwable) {
          null
        }
      LayoutInspectorBounds(
        left = rect?.left?.roundToInt() ?: 0,
        top = rect?.top?.roundToInt() ?: 0,
        right = rect?.right?.roundToInt() ?: 0,
        bottom = rect?.bottom?.roundToInt() ?: 0,
      )
    }

  private fun Any?.wireValue(): String =
    when (this) {
      null -> "null"
      is String -> this
      is Number,
      is Boolean -> toString()
      // SemanticsConfiguration.toString() delegates to an internal hash-based property map. Its
      // iteration order can change between otherwise identical renderer processes, which made the
      // published layout sidecar (and therefore its containing bundle) differ byte-for-byte. Keep
      // the established map-like wire shape, but order entries by canonical key/value content.
      is SemanticsConfiguration -> canonicalWireValue(this)
      // Compose's inspector frequently exposes lambdas and runtime objects. Their default
      // `toString()` includes a JVM identity hash (and generated lambdas also carry a VM address),
      // making an otherwise identical layout-inspector capture differ on every renderer process.
      else -> toString().canonicalizeJvmRuntimeIdentity()
    }

  internal fun canonicalWireValue(configuration: SemanticsConfiguration): String =
    configuration
      .map { entry ->
        entry.key.name.canonicalizeJvmRuntimeIdentity(wholeValueOnly = true) to
          entry.value.wireValue()
      }
      .sortedWith(compareBy<Pair<String, String>>({ it.first }, { it.second }))
      .joinToString(prefix = "{", postfix = "}") { (key, value) -> "$key=$value" }

  private fun String.canonicalizeJvmRuntimeIdentity(wholeValueOnly: Boolean = false): String {
    val hasLambdaAddress = contains("\$\$Lambda/0x")
    if (!hasLambdaAddress && '@' !in this) return this
    val patterns =
      if (wholeValueOnly) RuntimeIdentityPatterns.whole else RuntimeIdentityPatterns.embedded
    var result = this
    if (hasLambdaAddress) {
      result =
        result
          .replace(patterns.lambdaWithIdentity, "${'$'}1/<address>@<identity>")
          .replace(patterns.lambdaAddress, "${'$'}1/<address>")
    }
    return if ('@' in result) result.replace(patterns.objectIdentity, "${'$'}1@<identity>")
    else result
  }

  // Patterns contain no application objects/classes. Reuse compilation without retaining a
  // rendered value or a reloadable classloader. Preserve the established matching rules exactly.
  private class RuntimeIdentityPatternSet(wholeValueOnly: Boolean) {
    private val start = if (wholeValueOnly) "^" else ""
    private val end = if (wholeValueOnly) "\$" else ""
    val lambdaWithIdentity =
      Regex("""${start}(.+\${'$'}\${'$'}Lambda)/0x[0-9a-fA-F]+@[0-9a-fA-F]{1,16}${end}""")
    val lambdaAddress = Regex("""${start}(.+\${'$'}\${'$'}Lambda)/0x[0-9a-fA-F]+${end}""")
    val objectIdentity =
      Regex("""${start}([A-Za-z_][\w$]*(?:\.[A-Za-z_][\w$]*)+)@[0-9a-fA-F]{1,16}${end}""")
  }

  private object RuntimeIdentityPatterns {
    val whole = RuntimeIdentityPatternSet(wholeValueOnly = true)
    val embedded = RuntimeIdentityPatternSet(wholeValueOnly = false)
  }

  /**
   * Extracts Wear curved text (a `CurvedLayout`/`TimeText` clock) from a layout node. Curved text
   * is drawn by a `CurvedTextChild` living in the `CurvedLayout`'s internal child tree — invisible
   * to a plain `LayoutNode` walk — so this reflects the tree out of the node's measure policy /
   * draw modifiers and reads each text run's string, baseline arc (`CurvedLayoutInfo`) and font, in
   * root-pixel space, so the export can reproduce it as an SVG `<textPath>`. All reflective and
   * best-effort: any failure yields an empty list and the node simply carries no curved text.
   */
  private object CurvedTextExtractor {
    private const val CURVED_CHILD = "androidx.wear.compose.foundation.CurvedChild"

    fun extract(node: LayoutNodeFacade): List<LayoutInspectorCurvedText> {
      val candidates = ArrayList<Any?>()
      candidates.add(node.measurePolicy)
      node.modifierInfo.forEach { candidates.add(it.modifier) }
      val roots = LinkedHashSet<Any>()
      candidates.filterNotNull().forEach { scan(it, 0, roots, HashSet()) }
      val runs = ArrayList<LayoutInspectorCurvedText>()
      roots.forEach { collect(it, runs) }
      return runs
    }

    private fun isCurvedChild(o: Any): Boolean {
      var c: Class<*>? = o.javaClass
      while (c != null) {
        if (c.name == CURVED_CHILD) return true
        c = c.superclass
      }
      return false
    }

    /**
     * Depth-limited field scan for the root `CurvedChild` held by a measure policy / draw lambda.
     */
    private fun scan(o: Any, depth: Int, out: MutableSet<Any>, seen: MutableSet<Any>) {
      if (depth > 4 || o is String || o is Number || o is Boolean || !seen.add(o)) return
      if (isCurvedChild(o)) {
        out.add(o)
        return
      }
      if (!o.javaClass.name.startsWith("androidx")) return
      o.javaClass.declaredFields.forEach { f ->
        runCatching {
          f.isAccessible = true
          f.get(o)
        }
          .getOrNull()
          ?.let { v -> scan(v, depth + 1, out, seen) }
      }
    }

    /**
     * Walk the curved-child tree (container children + single-child wrappers), emitting text runs.
     */
    private fun collect(child: Any, out: MutableList<LayoutInspectorCurvedText>) {
      if (child.javaClass.simpleName == "CurvedTextChild") toRun(child)?.let(out::add)
      (call(child, "getChildrenInLayoutOrder\$compose_foundation") as? List<*>)?.forEach {
        it?.let { c -> collect(c, out) }
      }
      call(child, "getWrapped")?.let { collect(it, out) }
    }

    private fun toRun(child: Any): LayoutInspectorCurvedText? {
      val text = call(child, "getText") as? String ?: return null
      val info = call(child, "getLayoutInfo\$compose_foundation") ?: return null
      val start = floatCall(info, "getStartAngleRadians") ?: return null
      val sweep = floatCall(info, "getSweepRadians") ?: return null
      val radius = floatCall(info, "getMeasureRadius") ?: return null
      val center = call(info, "getCenterOffset-F1C5BW0") as? Long ?: return null
      val cx = Float.fromBits((center shr 32).toInt()).toDouble()
      val cy = Float.fromBits((center and 0xFFFFFFFFL).toInt()).toDouble()
      val delegate = runCatching {
        child.javaClass.getDeclaredField("delegate").apply { isAccessible = true }.get(child)
      }
        .getOrNull()
      val fontSize = delegate?.let { floatField(it, "fontSizePx") } ?: 0.0
      val clockwise = (call(child, "getClockwise") as? Boolean) ?: true
      val paint = delegate?.let { runCatching { field(it, "paint") }.getOrNull() }
      val color = paint?.let { (call(it, "getColor") as? Int)?.let { c -> "#%08X".format(c) } }
      // The resolved weight rides on the paint's Typeface (Android API 28+); TimeText's clock is a
      // medium weight, so without it the `<text>` renders too thin against the render.
      val weight =
        paint
          ?.let { runCatching { call(it, "getTypeface") }.getOrNull() }
          ?.let { tf -> call(tf, "getWeight") as? Int }
          ?.takeIf { it in 1..1000 }
      // The family the run resolved to. `CurvedTextChild` keeps the *merged* style on its private
      // `actualStyle` (`DefaultCurvedTextStyles + style()`); the `style` lambda alone reports only
      // the caller's overrides, so a clock that inherits the theme's face would report nothing.
      // Labelled through the same `fontFamilyLabel` the straight-text paths use, so the export
      // can't end up with two spellings of one face (compose-preview-server#201: without a family
      // the `<textPath>` inherited the document default while every straight run named the
      // theme's).
      val style = runCatching { field(child, "actualStyle") }.getOrNull()
      val family = style?.let {
        layoutTextFontFamilyLabel(
          call(it, "getFontFamily") as? FontFamily,
          call(it, "getFontWeight") as? FontWeight,
          call(it, "getFontStyle") as? FontStyle,
        )
      }
      return LayoutInspectorCurvedText(
        text = text,
        centerXPx = cx,
        centerYPx = cy,
        radiusPx = radius.toDouble(),
        startAngleRadians = start.toDouble(),
        sweepRadians = sweep.toDouble(),
        clockwise = clockwise,
        fontSizePx = fontSize,
        fontWeight = weight,
        colorArgb = color,
        fontFamily = family,
      )
    }

    private fun call(o: Any, method: String): Any? = runCatching {
      o.javaClass.getMethod(method).invoke(o)
    }
      .getOrNull()

    private fun floatCall(o: Any, method: String): Float? = call(o, method) as? Float

    private fun field(o: Any, name: String): Any? =
      o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)

    private fun floatField(o: Any, name: String): Double? = runCatching {
      (field(o, name) as? Float)?.toDouble()
    }
      .getOrNull()
  }

  /**
   * Extracts an editable [LayoutInspectorVectorGraphic] from a node whose `Icon`/`Image` paints an
   * `ImageVector` through a `Modifier.paint(VectorPainter)`. Reflects the painter's live vector
   * tree (`VectorComponent` → `GroupComponent`/`PathComponent`) into SVG path data + solid paints,
   * in the vector's own viewport coordinates. All reflective and best-effort — any failure yields
   * null and the node keeps its raster fallback:
   * - a `BitmapPainter`/`ColorPainter`/other painter (not a `VectorPainter`) → null,
   * - a path with a gradient/brush paint (no resolvable solid colour) is dropped, and a graphic
   *   left with no paintable path → null (matching the vector-vs-raster rule the export already
   *   follows),
   * - a group carrying a *clip* → null, so an icon that masks its own geometry rasters rather than
   *   emitting the parts it hides. A group's translate/scale/rotate is kept: it composes onto the
   *   paths beneath it as an SVG `transform`, so a transformed icon stays a vector
   *   (yschimke/m3-catalog#200).
   *
   * Why reflection here rather than the [DrawCaptureExtractor] recorder that vectorises imperative
   * chrome (`Slider`/`Checkbox`/progress): those controls issue `drawPath`/`drawCircle`/… straight
   * to the `DrawScope`, so re-invoking their draw lambda against a recording scope captures the
   * primitives directly. A `VectorPainter` does NOT — its `onDraw` records the vector into a cached
   * `GraphicsLayer` and then `drawLayer`s it, so a recording scope would only see the opaque layer
   * blit (which the recorder rejects) and never the underlying paths, aborting every icon to
   * raster. Reflecting the live `VectorComponent` tree is the mechanism that actually reaches an
   * `ImageVector`'s geometry; the two extractors are deliberately separate, not a duplication to
   * fold together.
   */
  private object VectorGraphicExtractor {
    fun extract(
      node: LayoutNodeFacade,
      glimmerContentColor: Color?,
    ): LayoutInspectorVectorGraphic? = runCatching {
      extractOrNull(node, glimmerContentColor)
    }
      .getOrNull()

    private fun extractOrNull(
      node: LayoutNodeFacade,
      glimmerContentColor: Color?,
    ): LayoutInspectorVectorGraphic? {
      // The `VectorPainter` an `Icon`/`Image` paints with rides in the node's draw modifier — as a
      // `Modifier.paint(painter)` `PainterElement` field, or (depending on the Compose version /
      // wrapping) nested a level inside it. Scan each modifier element's fields shallowly for the
      // painter rather than assume a single exact field name, so the capture survives those shapes.
      val match =
        (node.modifierInfo.asSequence().map { it.modifier } + sequenceOf(node.measurePolicy))
          .mapNotNull { candidate ->
            if (candidate == null) return@mapNotNull null
            val seen =
              java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
            findVectorPainter(candidate, candidate, 0, seen)
          }
          .firstOrNull() ?: return null
      val painter = match.painter
      // An `Icon` recolours its vector with a tint `colorFilter` (Material's `LocalContentColor`
      // default) applied at draw time — the painter tree still holds the *source* path colours.
      // Read
      // that tint so we recolour the paths to what actually renders; a colour filter we can't
      // represent as a flat SrcIn tint (a colour-matrix filter, an unusual blend mode) declines
      // vectorisation so the node rasters at full fidelity rather than emitting the wrong colour.
      val tint =
        when (
          val t =
            resolveTint(painter, match.externalColorFilter, match.glimmerTint(glimmerContentColor))
        ) {
          UnsupportedTint -> return null
          NoTint -> null
          is SolidTint -> t.argb
        }
      val vector = field(painter, "vector") ?: return null // VectorComponent
      val (vw, vh) = viewport(vector) ?: return null
      if (vw <= 0f || vh <= 0f) return null
      val root = field(vector, "root") ?: return null // GroupComponent
      val paths = ArrayList<LayoutInspectorVectorPath>()
      if (!collect(root, paths) || paths.isEmpty()) return null
      val painted = if (tint != null) paths.map { it.recoloured(tint) } else paths
      // `VectorPainter.name` writes straight through to the `VectorComponent`, and the Material
      // icon generator bakes `"Filled.Menu"` & co. in there — the only signal that separates a
      // stock Material icon from an app's own artwork (see `MaterialIconRef`). Best-effort like
      // everything else here: an unreadable name just leaves the graphic unannotated.
      val name = runCatching {
        field(vector, "name") as? String
      }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
      return LayoutInspectorVectorGraphic(vw, vh, painted, vectorName = name)
    }

    /**
     * `androidx.xr.glimmer.IconColorFilterElement` — the element Glimmer's `Icon` tints through.
     * Matched by simple name like every other library-specific read here; the class is private to
     * Glimmer, so there is nothing to reference.
     */
    private const val GLIMMER_ICON_COLOR_FILTER_ELEMENT = "IconColorFilterElement"

    /**
     * A `ColorProducer`'s value. Its single accessor carries the inline-class name mangle, so it is
     * found by prefix rather than by name — the same read `LayoutTreeAccess` makes for a ripple
     * node's colour producer.
     */
    private fun colorProducerColor(producer: Any): Color? =
      producer.javaClass.methods
        .firstOrNull { it.name.startsWith("invoke-") && it.parameterCount == 0 }
        ?.let { method ->
          runCatching {
            method.isAccessible = true
            (method.invoke(producer) as? Long)?.let { Color(it.toULong()) }
          }
            .getOrNull()
        }

    private sealed interface TintResult

    private object NoTint : TintResult

    private object UnsupportedTint : TintResult

    private data class SolidTint(val argb: String) : TintResult

    /** `BlendMode.SrcIn` as it reads back off a `BlendModeColorFilter` (the mode `tint()` uses). */
    private const val BLEND_SRC_IN = 5

    /**
     * The tint an `Icon`/`Image` recolours its vector with. `null` filter ⇒ [NoTint] (keep source
     * colours). A `BlendModeColorFilter` with a `SrcIn` tint ⇒ [SolidTint] (recolour every painted
     * path). Anything else — a different blend mode, a colour-matrix filter, an unreadable colour ⇒
     * [UnsupportedTint], so the caller declines vectorisation and the node rasters instead.
     *
     * The filter can arrive several ways: [externalColorFilter] from the `Modifier.paint` that the
     * `Icon`/`Image` built, or — when a vector carries its own `tintColor` and no external filter
     * is passed — the intrinsic filter. `VectorPainter.intrinsicColorFilter` is a forwarding
     * property backed on the `VectorComponent`, so its `intrinsicColorFilter$delegate` state lives
     * on the vector (older layouts kept it on the painter); probe both so an intrinsically-tinted
     * vector isn't vectorised in its source colours. Deliberately skip `currentColorFilter`: it is
     * a painter draw-cache detail, and on desktop captures it can retain an ambient/default black
     * filter even when the owning paint modifier has no filter, recolouring source-painted vectors
     * to black (#3080).
     */
    private fun resolveTint(
      painter: Any,
      externalColorFilter: Any?,
      glimmerTint: Color?,
    ): TintResult {
      // Glimmer resolves its icon tint into a layer `colorFilter` at draw time, so there is no
      // filter object to read — the resolved colour arrives here directly and, being a plain
      // `SrcIn` tint by construction, recolours the paths exactly as a Material filter would.
      glimmerTint?.let { tint ->
        if (!tint.isSpecified) return NoTint
        return colorArgb(tint.value.toLong())?.let(::SolidTint) ?: UnsupportedTint
      }
      val vector = runCatching { field(painter, "vector") }.getOrNull()
      val filter =
        externalColorFilter
          ?: currentStateValue(
            runCatching { field(painter, "intrinsicColorFilter\$delegate") }.getOrNull(),
          )
          ?: currentStateValue(
            runCatching { vector?.let { field(it, "intrinsicColorFilter\$delegate") } }.getOrNull(),
          )
          ?: return NoTint
      if (filter.javaClass.simpleName != "BlendModeColorFilter") return UnsupportedTint
      val blend =
        runCatching { field(filter, "blendMode") }.getOrNull() as? Int ?: return UnsupportedTint
      if (blend != BLEND_SRC_IN) return UnsupportedTint
      val argb =
        colorArgb(runCatching { field(filter, "color") }.getOrNull()) ?: return UnsupportedTint
      return SolidTint(argb)
    }

    /**
     * A `Color` value (a packed sRGB Long, or a boxed `Color`) as `#AARRGGBB`; null if unreadable.
     */
    private fun colorArgb(value: Any?): String? {
      val packed =
        (value as? Long ?: longField(value ?: return null, "value") ?: return null).toULong()
      if (packed and 0xFFFFFFFFuL != 0uL) return null // non-sRGB packing we can't read as flat ARGB
      val argb = (packed shr 32).toInt()
      return if (argb == 0) null else "#%08X".format(argb)
    }

    /**
     * Recolours a path's solid fill/stroke to [argb] (the icon tint), leaving unpainted sides bare.
     */
    private fun LayoutInspectorVectorPath.recoloured(argb: String) =
      copy(
        fillArgb = if (fillArgb != null) argb else null,
        strokeArgb = if (strokeArgb != null) argb else null,
      )

    /**
     * Depth-limited search of a modifier element for the `VectorPainter` it draws with. The painter
     * is usually a direct `painter` field on a `Modifier.paint(...)` `PainterElement`, but a
     * version bump or a wrapping node can bury it one level down, so scan declared fields (across
     * the class hierarchy) up to a shallow depth rather than hard-code the path. Identity-tracked
     * to avoid cycles; confined to `androidx` objects so it never wanders into unrelated graphs.
     */
    private data class VectorPainterMatch(
      val painter: Any,
      val externalColorFilter: Any?,
      /**
       * The `androidx.xr.glimmer` element that carries this icon's tint, when the painter was found
       * on one.
       *
       * Glimmer's `Icon` does not hand `Modifier.paint` a `colorFilter` the way Material's does: it
       * puts an `IconColorFilterElement` earlier in the chain, whose node records the content into
       * a `GraphicsLayer` and sets the layer's `colorFilter` at draw time. The element is annotated
       * `@Suppress("ModifierNodeInspectableProperties")` and publishes nothing, so there is no
       * filter for [resolveTint] to read and every Glimmer icon vectorised in its *source* colours
       * — black, for a Material `ImageVector`, on a surface that renders it white.
       */
      val glimmerTintElement: Any? = null,
    ) {
      /**
       * The tint Glimmer's `Icon` resolves for this painter: its explicit `tint` `ColorProducer`
       * when one was passed, else the content colour the nearest ancestor provider supplies — which
       * is `Color.White` when nothing does, exactly as `currentContentColor()` defaults.
       */
      fun glimmerTint(glimmerContentColor: Color?): Color? {
        val element = glimmerTintElement ?: return null
        runCatching { field(element, "tint") }
          .getOrNull()
          ?.let { producer ->
            return colorProducerColor(producer)
          }
        if (runCatching { field(element, "useContentColor") }.getOrNull() != true) return null
        return glimmerContentColor ?: Color.White
      }
    }

    private fun findVectorPainter(
      o: Any?,
      paintModifier: Any,
      depth: Int,
      seen: MutableSet<Any>,
    ): VectorPainterMatch? {
      if (o == null || depth > 2 || o is String || o is Number || o is Boolean) return null
      if (!seen.add(o)) return null
      if (o.javaClass.simpleName == "VectorPainter") {
        return VectorPainterMatch(
          painter = o,
          externalColorFilter = runCatching { field(paintModifier, "colorFilter") }.getOrNull(),
          // The chain is scanned outer→inner and Glimmer puts `IconColorFilterElement` before the
          // `Modifier.paint` it tints, so the painter is reached *through* that element and it is
          // the modifier this match was found on.
          glimmerTintElement =
            paintModifier.takeIf { it.javaClass.simpleName == GLIMMER_ICON_COLOR_FILTER_ELEMENT },
        )
      }
      if (!o.javaClass.name.startsWith("androidx")) return null
      var c: Class<*>? = o.javaClass
      while (c != null) {
        for (f in c.declaredFields) {
          val v = runCatching {
            f.isAccessible = true
            f.get(o)
          }
            .getOrNull()
          findVectorPainter(v, paintModifier, depth + 1, seen)?.let {
            return it
          }
        }
        c = c.superclass
      }
      return null
    }

    /**
     * The vector's viewport in its own units. Older Compose exposed plain `viewportWidth` /
     * `viewportHeight` floats (or a raw `viewportSize` Long); current Compose keeps it as a
     * `MutableState<Size>` behind `viewportSize$delegate`, so read the delegate's current value and
     * unpack the `Size`. A `Size` value class packs two floats into a Long (width high, height
     * low).
     */
    private fun viewport(vector: Any): Pair<Float, Float>? {
      floatField(vector, "viewportWidth")?.let { w ->
        floatField(vector, "viewportHeight")?.let { h ->
          return w.toFloat() to h.toFloat()
        }
      }
      val packed =
        sizePackedValue(runCatching { field(vector, "viewportSize") }.getOrNull())
          ?: sizePackedValue(
            currentStateValue(runCatching { field(vector, "viewportSize\$delegate") }.getOrNull()),
          )
          ?: return null
      val w = Float.fromBits((packed shr 32).toInt())
      val h = Float.fromBits((packed and 0xFFFFFFFFL).toInt())
      return if (w > 0f && h > 0f) w to h else null
    }

    /**
     * The current value held by a Compose `MutableState`, via its value getter or newest record.
     */
    private fun currentStateValue(state: Any?): Any? {
      if (state == null) return null
      runCatching { state.javaClass.getMethod("getValue").invoke(state) }
        .getOrNull()
        ?.let {
          return it
        }
      // Fall back to the newest state record's `value` when reading outside a live snapshot.
      val record = runCatching { field(state, "next") }.getOrNull() ?: return null
      return runCatching { field(record, "value") }.getOrNull()
    }

    /** A packed `Size` Long from a boxed `Size` value class (its `packedValue`) or a raw Long. */
    private fun sizePackedValue(v: Any?): Long? =
      when (v) {
        null -> null
        is Long -> v
        else -> longField(v, "packedValue")
      }

    /**
     * Walks a `VNode` tree collecting `PathComponent`s, carrying the composed SVG transform of the
     * groups above each one. Returns false when a group clips — a clip has no transform form, and
     * emitting the unclipped geometry would draw what the icon hides — and the caller then drops to
     * raster.
     *
     * [transform] is the enclosing groups' transform list, or null at the root. Group transforms
     * concatenate in document order, which is exactly how SVG composes a transform list, so a
     * nested group appends to its parent's rather than replacing it.
     */
    private fun collect(
      vnode: Any,
      out: MutableList<LayoutInspectorVectorPath>,
      transform: String? = null,
    ): Boolean {
      when (vnode.javaClass.simpleName) {
        "GroupComponent" -> {
          if (isClippingGroup(vnode)) return false
          val nested = concatTransforms(transform, groupTransform(vnode))
          val children = field(vnode, "children") as? List<*> ?: return true
          for (child in children) if (child != null && !collect(child, out, nested)) return false
          return true
        }
        "PathComponent" -> {
          // A path with geometry filled or stroked by a brush we can't represent (a
          // gradient/shader,
          // on the fill OR the stroke) fails the whole icon to raster. Gating before `pathOf` also
          // covers a *mixed*-paint path (e.g. a solid fill with a gradient stroke): `pathOf` would
          // otherwise return a partial vector for the solid side and silently drop the gradient
          // one.
          // A path that draws nothing (blank geometry / no paint) is skipped. (#2504 / #2505
          // review.)
          if (hasUnrepresentablePaint(vnode)) return false
          pathOf(vnode)?.let {
            out.add(if (transform == null) it else it.copy(transform = transform))
          }
          return true
        }
        else -> return true
      }
    }

    /**
     * True when a path has real geometry painted by a brush we can't lower to a flat colour — a
     * gradient/shader `Brush` (anything that isn't a `SolidColor`). A `SolidColor` we merely can't
     * read (transparent, non-sRGB) is treated as invisible, not unrepresentable.
     */
    private fun hasUnrepresentablePaint(p: Any): Boolean {
      val nodes = runCatching { field(p, "pathData") as? List<*> }.getOrNull()
      if (nodes.isNullOrEmpty()) return false
      fun unrepresentable(name: String): Boolean {
        val brush = runCatching { field(p, name) }.getOrNull() ?: return false
        return brush.javaClass.simpleName != "SolidColor"
      }
      return unrepresentable("fill") || unrepresentable("stroke")
    }

    /**
     * True when a group masks its children with `clipPathData`. Unlike the placement transform
     * below there is no attribute to carry that onto the paths, so a clipping group still fails the
     * whole icon to raster rather than emit geometry the render never showed.
     */
    private fun isClippingGroup(g: Any): Boolean {
      val clip = runCatching { field(g, "clipPathData") as? List<*> }.getOrNull()
      return clip != null && clip.isNotEmpty()
    }

    /**
     * A `GroupComponent`'s placement as an SVG transform list, or null when it places its children
     * where they already are.
     *
     * The order mirrors the matrix `GroupComponent` builds — translate by the offset *and* the
     * pivot, turn, scale, then translate the pivot back — so the emitted list is the same mapping
     * Compose applied, not an approximation of it. Identity steps are dropped so the common
     * `addGroup(translationX = 2f, translationY = 2f)` reads as a plain `translate(2 2)`.
     */
    private fun groupTransform(g: Any): String? {
      fun v(name: String, identity: Float) = floatField(g, name)?.toFloat() ?: identity
      val translationX = v("translationX", 0f)
      val translationY = v("translationY", 0f)
      val scaleX = v("scaleX", 1f)
      val scaleY = v("scaleY", 1f)
      val rotation = v("rotation", 0f)
      val pivotX = v("pivotX", 0f)
      val pivotY = v("pivotY", 0f)
      val steps = buildList {
        val originX = translationX + pivotX
        val originY = translationY + pivotY
        if (originX != 0f || originY != 0f) add("translate(${num(originX)} ${num(originY)})")
        if (rotation != 0f) add("rotate(${num(rotation)})")
        if (scaleX != 1f || scaleY != 1f) add("scale(${num(scaleX)} ${num(scaleY)})")
        if (pivotX != 0f || pivotY != 0f) add("translate(${num(-pivotX)} ${num(-pivotY)})")
      }
      return steps.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** The two transform lists applied in order (outer first), or whichever one is present. */
    private fun concatTransforms(outer: String?, inner: String?): String? =
      when {
        outer == null -> inner
        inner == null -> outer
        else -> "$outer $inner"
      }

    private fun pathOf(p: Any): LayoutInspectorVectorPath? {
      val nodes = field(p, "pathData") as? List<*> ?: return null
      val d = pathData(nodes)
      if (d.isBlank()) return null
      val fill = brushArgb(runCatching { field(p, "fill") }.getOrNull())
      val stroke = brushArgb(runCatching { field(p, "stroke") }.getOrNull())
      if (fill == null && stroke == null) return null
      val strokeWidth =
        if (stroke != null) (floatField(p, "strokeLineWidth")?.toFloat() ?: 0f) else 0f
      // `PathFillType` is a value class over Int (NonZero = 0, EvenOdd = 1), so the backing field
      // reads back as an Int; fall back to a name match for any boxed representation.
      val fillType = runCatching { field(p, "pathFillType") }.getOrNull()
      val evenOdd =
        when (fillType) {
          is Int -> fillType == 1
          else -> fillType?.toString()?.contains("EvenOdd", ignoreCase = true) == true
        }
      return LayoutInspectorVectorPath(
        pathData = d,
        fillArgb = fill,
        fillAlpha = floatField(p, "fillAlpha")?.toFloat() ?: 1f,
        strokeArgb = stroke,
        strokeWidth = strokeWidth,
        strokeAlpha = floatField(p, "strokeAlpha")?.toFloat() ?: 1f,
        evenOdd = evenOdd,
      )
    }

    /**
     * A `SolidColor` brush's colour as `#AARRGGBB`; null for gradient/none or a non-sRGB packing.
     */
    private fun brushArgb(brush: Any?): String? {
      if (brush == null || brush.javaClass.simpleName != "SolidColor") return null
      val packed = (longField(brush, "value") ?: return null).toULong()
      if (packed and 0xFFFFFFFFuL != 0uL) return null // non-sRGB packing we can't read as flat ARGB
      val argb = (packed shr 32).toInt()
      return if (argb == 0) null else "#%08X".format(argb)
    }

    /** Serialises a `List<PathNode>` (SVG-shaped commands) into an SVG path `d` string. */
    private fun pathData(nodes: List<*>): String {
      val sb = StringBuilder()
      for (n in nodes) {
        if (n == null) continue
        fun g(name: String) = num(floatField(n, name)?.toFloat() ?: 0f)
        fun b(name: String) =
          if (runCatching { field(n, name) as? Boolean }.getOrNull() == true) "1" else "0"
        when (n.javaClass.simpleName) {
          "MoveTo" -> sb.append("M").append(g("x")).append(" ").append(g("y"))
          "RelativeMoveTo" -> sb.append("m").append(g("dx")).append(" ").append(g("dy"))
          "LineTo" -> sb.append("L").append(g("x")).append(" ").append(g("y"))
          "RelativeLineTo" -> sb.append("l").append(g("dx")).append(" ").append(g("dy"))
          "HorizontalTo" -> sb.append("H").append(g("x"))
          "RelativeHorizontalTo" -> sb.append("h").append(g("dx"))
          "VerticalTo" -> sb.append("V").append(g("y"))
          "RelativeVerticalTo" -> sb.append("v").append(g("dy"))
          "CurveTo" ->
            sb.append("C ${g("x1")} ${g("y1")} ${g("x2")} ${g("y2")} ${g("x3")} ${g("y3")}")
          "RelativeCurveTo" ->
            sb.append("c ${g("dx1")} ${g("dy1")} ${g("dx2")} ${g("dy2")} ${g("dx3")} ${g("dy3")}")
          "ReflectiveCurveTo" -> sb.append("S ${g("x1")} ${g("y1")} ${g("x2")} ${g("y2")}")
          "RelativeReflectiveCurveTo" ->
            sb.append("s ${g("dx1")} ${g("dy1")} ${g("dx2")} ${g("dy2")}")
          "QuadTo" -> sb.append("Q ${g("x1")} ${g("y1")} ${g("x2")} ${g("y2")}")
          "RelativeQuadTo" -> sb.append("q ${g("dx1")} ${g("dy1")} ${g("dx2")} ${g("dy2")}")
          "ReflectiveQuadTo" -> sb.append("T ${g("x1")} ${g("y1")}")
          "RelativeReflectiveQuadTo" -> sb.append("t ${g("dx1")} ${g("dy1")}")
          "ArcTo" ->
            sb.append(
              "A ${g("horizontalEllipseRadius")} ${g("verticalEllipseRadius")} ${g("theta")} " +
                "${b("isMoreThanHalf")} ${b("isPositiveArc")} ${g("arcStartX")} ${g("arcStartY")}",
            )
          "RelativeArcTo" ->
            sb.append(
              "a ${g("horizontalEllipseRadius")} ${g("verticalEllipseRadius")} ${g("theta")} " +
                "${b("isMoreThanHalf")} ${b("isPositiveArc")} ${g("arcStartDx")} ${g("arcStartDy")}",
            )
          "Close" -> sb.append("Z")
          else -> return "" // an unknown node type means we can't faithfully serialise — bail
        }
        sb.append(" ")
      }
      return sb.toString().trim()
    }

    /** Compact number: drop a trailing `.0` so `12.0` → `12`, keeping the path string small. */
    private fun num(v: Float): String =
      if (v == v.toLong().toFloat()) v.toLong().toString() else v.toString()

    private fun field(o: Any, name: String): Any? = findField(o.javaClass, name)?.get(o)

    private fun floatField(o: Any, name: String): Double? = runCatching {
      (field(o, name) as? Float)?.toDouble()
    }
      .getOrNull()

    private fun longField(o: Any, name: String): Long? = runCatching {
      findField(o.javaClass, name)?.getLong(o)
    }
      .getOrNull()

    private fun findField(cls: Class<*>, name: String): java.lang.reflect.Field? {
      var c: Class<*>? = cls
      while (c != null) {
        runCatching {
          return c.getDeclaredField(name).apply { isAccessible = true }
        }
        c = c.superclass
      }
      return null
    }
  }

  private data class LayoutSource(
    /**
     * Friendly display label — the node's own `C(...)` name, or the nearest enclosing one. Null
     * when the group carries source info (a `file:line` link worth keeping) but no name at all; the
     * caller then falls back to the measure-policy class for the label.
     */
    val component: String?,
    /**
     * The node's **own** composable identity (its own `C(...)`, or its LayoutNode class when the
     * group carried source info) — never an inherited name. Null when only an enclosing name was
     * available, so the caller falls back to the measure-policy class for identity matching exactly
     * as it did before name inheritance existed.
     */
    val ownComponent: String?,
    val source: String?,
    val sourceInfo: String?,
  )

  private class LayoutSourceIndex(slotTables: List<CompositionData>) {
    private val byNode = java.util.IdentityHashMap<Any, LayoutSource>()

    init {
      slotTables.forEach { data ->
        data.compositionGroups.forEach { index(it, enclosingName = null) }
      }
    }

    /**
     * Walk the composition-group tree depth-first, carrying the nearest enclosing composable name.
     * A LayoutNode whose own group has no `C(Composable)` marker — a library-internal
     * `Box`/`Row`/`Layout` that a `Button`/`Card`/… builds itself from, which otherwise falls back
     * to its measure-policy class name — inherits the name of the composable that encloses it, so
     * the export layer reads `Button` rather than an anonymous `Box`. A group's own `C(...)` still
     * wins for its own subtree; the inherited name only fills the gaps.
     */
    private fun index(group: CompositionGroup, enclosingName: String?) {
      val sourceInfo = group.sourceInfo
      // The node's own composable name — its own `C(...)`, or null. The raw LayoutNode class
      // (`LayoutNode`) is deliberately NOT used as a fallback: it names nothing a developer wrote
      // and is the same string for every node, so leaving `ownComponent` null lets `toWireNode`
      // fall through to the node's *measure-policy* class instead — a real layout identity
      // (`Column`, `OutlinedTextFieldMeasurePolicy`, …) that both reads like the code and keeps
      // opaque-component raster matching working for controls the token export can't vectorise.
      val ownName = sourceInfo?.componentName()
      // Display label: own `C(...)`, else the nearest enclosing composable. Only a real `C(...)`
      // propagates as the enclosing name to descendants — the label tracks the composable the
      // developer wrote, not Compose's internal layout classes.
      val currentName = ownName ?: enclosingName
      val node = group.node
      // Record an entry when there's a name to carry OR source info to preserve. Skipping a
      // source-info-bearing group would drop its `file:line` source link (the layout-inspector /
      // source-link UI reads it) even though it has no `C(...)` name — so keep the entry and let
      // only `component`/`ownComponent` be null.
      if (node != null && (currentName != null || sourceInfo != null)) {
        byNode[node] =
          LayoutSource(
            component = currentName,
            ownComponent = ownName,
            source = sourceInfo?.sourceLocation(),
            sourceInfo = sourceInfo,
          )
      }
      group.compositionGroups.forEach { index(it, currentName) }
    }

    fun sourceFor(node: Any): LayoutSource? = byNode[node]
  }

  /**
   * The composable a group's source information names, unless it is one of the primitives every
   * layout is built from: with the runtime recording inline calls too, each node's innermost groups
   * are `Layout` and the `ReusableComposeNode` (or `ComposeNode`) it calls, and naming the node
   * after them would hide the composable that wrote it (`Box`, `Text`, a custom `Layout`'s caller).
   */
  internal fun String.componentName(): String? =
    Regex("""C\(([^)]+)\)""").find(this)?.groupValues?.getOrNull(1)?.takeIf {
      it.isNotBlank() && it !in NODE_PRIMITIVES
    }

  private val NODE_PRIMITIVES = setOf("Layout", "ReusableComposeNode", "ComposeNode")

  private fun String.sourceLocation(): String? {
    val file = Regex("""([A-Za-z0-9_./-]+\.kt)""").find(this)?.groupValues?.getOrNull(1)
    val line =
      Regex("""@(?:\d+)?L(\d+)""").find(this)?.groupValues?.getOrNull(1)
        ?: Regex("""(?::|@)(\d+)""").find(this)?.groupValues?.getOrNull(1)
    return when {
      file != null && line != null -> "${file.substringAfterLast('/')}:$line"
      file != null -> file.substringAfterLast('/')
      else -> null
    }
  }

  internal class LayoutNodeFacade(val raw: Any) {
    val coordinates: LayoutCoordinates?
      get() = LayoutTreeAccess.coordinates(raw)

    val semanticsId: Int?
      get() = LayoutTreeAccess.semanticsId(raw)

    val identityId: String = "${raw.javaClass.name}@${System.identityHashCode(raw).toString(16)}"

    val componentFallback: String
      get() = LayoutTreeAccess.measurePolicyName(raw) ?: raw.javaClass.simpleName

    val measurePolicy: Any?
      get() = LayoutTreeAccess.measurePolicy(raw)

    val width: Int
      get() = LayoutTreeAccess.width(raw)

    val height: Int
      get() = LayoutTreeAccess.height(raw)

    val constraints: LayoutInspectorConstraints?
      get() = LayoutTreeAccess.constraints(raw)

    val placed: Boolean
      get() = LayoutTreeAccess.isPlaced(raw)

    val attached: Boolean
      get() = LayoutTreeAccess.isAttached(raw)

    val zIndex: Float?
      get() = LayoutTreeAccess.zIndex(raw)?.takeIf { it != 0f }

    val modifierInfo: List<ModifierInfo>
      get() = LayoutTreeAccess.modifierInfo(raw)

    val drawsContent: Boolean
      get() = LayoutTreeAccess.hasDrawModifierNode(raw)

    val children: List<LayoutNodeFacade>
      get() = LayoutTreeAccess.children(raw).map(::LayoutNodeFacade)
  }

  /**
   * Adapter over Compose UI implementation details.
   *
   * `internal` rather than private only so the Material-ripple reads below — the ones with no
   * compiled API to check them against, and the ones that silently stopped matching when material3
   * forked its ripple node (issue #4980) — can be exercised directly by `MaterialFocusRingTest`
   * instead of only through a live composition.
   */
  internal object LayoutTreeAccess {
    fun rootLayoutNode(semanticsNode: Any): LayoutNodeFacade? =
      (callUiInternal(semanticsNode, "getLayoutNode") ?: call(semanticsNode, "getLayoutInfo"))?.let(
        ::LayoutNodeFacade,
      )

    fun coordinates(node: Any): LayoutCoordinates? =
      call(node, "getCoordinates") as? LayoutCoordinates

    fun semanticsId(node: Any): Int? = call(node, "getSemanticsId") as? Int

    fun width(node: Any): Int = call(node, "getWidth") as? Int ?: 0

    fun height(node: Any): Int = call(node, "getHeight") as? Int ?: 0

    fun isPlaced(node: Any): Boolean = call(node, "isPlaced") as? Boolean ?: true

    fun isAttached(node: Any): Boolean = call(node, "isAttached") as? Boolean ?: true

    fun modifierInfo(node: Any): List<ModifierInfo> =
      (call(node, "getModifierInfo") as? Iterable<*>)?.filterIsInstance<ModifierInfo>()
        ?: emptyList()

    data class Indication(
      val argb: Int,
      val alpha: Float,
      val bounds: LayoutInspectorBounds,
      val radiusPx: Float,
      val bounded: Boolean,
      val pressed: Boolean,
      val localWidthPx: Int,
      val localHeightPx: Int,
      val transform: LayoutInspectorTransform?,
      val modifierIndex: Int,
    )

    /**
     * One of the concentric strokes a [FocusRing] is drawn from, already reduced to the box it runs
     * *inwards* from — which is exactly how the SVG emitter draws a `Modifier.border`, so the
     * stroke needs no geometry of its own beyond a width.
     *
     * [bounds] is that box in root pixels (the node's own box, moved in by the stroke's inset);
     * [localWidthPx] / [localHeightPx] are the same box in the node's local pixels, the space
     * [cornerRadiusPx] and [shapePath] are measured in.
     */
    data class FocusRingStroke(
      val argb: Int,
      val widthDp: Float,
      val bounds: LayoutInspectorBounds,
      val localWidthPx: Int,
      val localHeightPx: Int,
      val cornerRadiusPx: String?,
      val shapePath: String?,
    )

    /**
     * Material's **keyboard focus indicator** — `RippleThemeConfiguration.Focus.InsetRing`, the
     * ring a Tab draws around whatever now holds focus.
     *
     * Two strokes, not one: an inner band in the container colour and an outer band in `secondary`
     * over it, which is what produces the gap between the ring and the component it surrounds.
     * [strokes] is in paint order — inner first — the order the render draws them in and the order
     * their overlap resolves in.
     */
    data class FocusRing(
      val strokes: List<FocusRingStroke>,
      val transform: LayoutInspectorTransform?,
      val modifierIndex: Int,
    )

    /** Everything one node's ripple chain contributes to the export, in one walk. */
    data class RippleLayers(
      val indications: List<Indication>,
      val focusRings: List<FocusRing>,
    ) {
      fun isEmpty(): Boolean = indications.isEmpty() && focusRings.isEmpty()

      fun isNotEmpty(): Boolean = !isEmpty()
    }

    /**
     * Every class name Material's ripple node ships under.
     *
     * There are three, and they are the same node forked into three homes: `material-ripple`'s
     * original, the copy material3 1.5.0-alpha took into its own `ripple` package, and the copy
     * Compose Multiplatform's material3 1.12 took into `material3.internal.ripple`. Matching only
     * the first is what left every interaction state — the focus ring, the hover/focus state layer
     * *and* the press ripple — out of the `compose/figma-svg` export of any catalog on the newer
     * material3 lines: the walk below simply never recognised the node, so a `focus-ring` sticker
     * exported identical to its resting one (issue #4980).
     */
    val RIPPLE_NODE_CLASSES: Set<String> =
      setOf(
        "androidx.compose.material.ripple.RippleNode",
        "androidx.compose.material3.ripple.RippleNode",
        "androidx.compose.material3.internal.ripple.RippleNode",
      )

    /**
     * The Android ripple nodes that keep the active press in a platform `RippleDrawable` on a
     * `RippleHostView` (`rippleHostView.ripple`). material3 1.5.0 builds its ripple from its own
     * `material3-ripple` artifact, whose `AndroidRippleNode` has the same shape as
     * `material.ripple`'s; matching only the latter dropped the press ripple from the export.
     */
    val ANDROID_RIPPLE_NODE_CLASSES: Set<String> =
      setOf(
        "androidx.compose.material.ripple.AndroidRippleNode",
        "androidx.compose.material3.ripple.AndroidRippleNode",
      )

    /**
     * Reads settled opacity state from Material's delegated ripple node on both backends.
     *
     * `ModifierInfo` exposes the `ClickableElement`, but the active state lives on a delegate of
     * the coordinator's modifier-node chain. Reflection keeps this compatible across Compose
     * versions and makes an unavailable node a no-op. `CommonRippleNode` owns its press animations
     * directly; `AndroidRippleNode` delegates the active press to a `RippleHostView`. Both inherit
     * the focus/hover state layer, target radius and boundedness from `RippleNode`.
     *
     * The result retains the indication coordinator's own box, radius and boundedness. The SVG
     * projection can therefore draw the real circle at the correct z-order and clip it at the same
     * box instead of recolouring an unrelated container fill.
     *
     * The three [RIPPLE_NODE_CLASSES] disagree on where the state lives, so every read below has
     * two spellings: the original keeps `bounded` / the colour / a `stateLayer` holder on the node,
     * while the material3 forks moved boundedness, colour and the per-interaction alphas onto the
     * `RippleNodeConfiguration` their `rippleNodeConfig(uration)` lambda resolves, and inlined the
     * state layer's `animatedAlpha` onto the node itself. Both are read duck-typed rather than
     * against a compiled API, because this module compiles against neither material line.
     */
    fun rippleLayers(
      modifiers: List<ModifierInfo>,
      rootCoordinates: LayoutCoordinates?,
      density: Float,
    ): RippleLayers {
      val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
      val layers = mutableListOf<Indication>()
      val rings = mutableListOf<FocusRing>()
      fun visit(candidate: Any?, fallbackCoordinates: LayoutCoordinates, fallbackIndex: Int) {
        if (candidate == null || !seen.add(candidate)) return
        val rippleClass =
          generateSequence(candidate.javaClass as Class<*>?) { it.superclass }
            .firstOrNull { it.name in RIPPLE_NODE_CLASSES }
        if (rippleClass != null) {
          val coordinates =
            callUiInternal(candidate, "getCoordinator") as? LayoutCoordinates ?: fallbackCoordinates
          val modifierIndex =
            modifiers.indexOfFirst { it.coordinates === coordinates }.takeIf { it >= 0 }
              ?: fallbackIndex
          val bounds = coordinates.boundsIn(rootCoordinates)
          val transform = coordinates.scaleIn(rootCoordinates)
          val targetRadius = reflectedField(candidate, "targetRadius") as? Float
          // The material3 forks resolve boundedness, colour and the per-interaction alphas out of
          // a `RippleNodeConfiguration` instead of holding them on the node.
          val config = rippleNodeConfiguration(candidate)
          val bounded =
            reflectedField(candidate, "bounded") as? Boolean
              ?: config?.let { call(it, "isBounded") as? Boolean }
              ?: true
          // `material.ripple` keeps the state layer in a holder object; the forks inlined its
          // `animatedAlpha` straight onto the node. Same field name either way, so the only
          // question is which object owns it.
          val stateLayer = reflectedField(candidate, "stateLayer") ?: candidate
          val color =
            (call(candidate, "getRippleColor-0d7_KjU") as? Long
                ?: config?.let { call(it, "getColor") }?.let { colorProducerValue(it) })
              ?.let(::packedColorToArgb)
          val stateAlpha =
            reflectedField(stateLayer, "animatedAlpha")?.let { call(it, "getValue") as? Float }
          focusRing(
              node = candidate,
              config = config,
              bounds = bounds,
              localWidth = coordinates.size.width,
              localHeight = coordinates.size.height,
              transform = transform,
              modifierIndex = modifierIndex,
              density = density,
            )
            ?.let { rings += it }
          if (
            color != null &&
              stateAlpha != null &&
              stateAlpha > 0f &&
              targetRadius != null &&
              targetRadius > 0f &&
              bounds.right > bounds.left &&
              bounds.bottom > bounds.top
          ) {
            layers +=
              Indication(
                color,
                stateAlpha,
                bounds,
                targetRadius,
                bounded,
                pressed = false,
                coordinates.size.width,
                coordinates.size.height,
                transform,
                modifierIndex,
              )
          }

          val rippleAlphaConfig =
            reflectedField(candidate, "rippleAlpha")?.let { call(it, "invoke") }
          val pressedAlpha =
            rippleAlphaConfig?.let { call(it, "getPressedAlpha") as? Float }
              ?: config
                ?.let { call(it, "getPress") ?: call(it, "getPressConfiguration") }
                ?.let { call(it, "getAlpha") as? Float }
              ?: 0f
          val ripples = reflectedField(candidate, "ripples")
          val animations = ripples?.let { call(it, "asMutableMap") as? Map<*, *> }?.values.orEmpty()
          for (animation in animations) {
            val animationAlpha =
              reflectedField(animation ?: continue, "animatedAlpha")?.let {
                call(it, "getValue") as? Float
              } ?: continue
            val radiusPercent =
              reflectedField(animation, "animatedRadiusPercent")?.let {
                call(it, "getValue") as? Float
              } ?: continue
            // Static interaction capture settles the radius and centre to their targets. Decline a
            // mid-flight animation rather than claiming its target geometry describes this frame.
            if (
              color != null &&
                radiusPercent >= 0.999f &&
                animationAlpha > 0f &&
                pressedAlpha > 0f &&
                targetRadius != null
            ) {
              if (targetRadius > 0f && bounds.right > bounds.left && bounds.bottom > bounds.top) {
                layers +=
                  Indication(
                    color,
                    animationAlpha * pressedAlpha,
                    bounds,
                    targetRadius,
                    bounded,
                    pressed = true,
                    coordinates.size.width,
                    coordinates.size.height,
                    transform,
                    modifierIndex,
                  )
              }
            }
          }

          // Android keeps the active press in a platform RippleDrawable rather than the common
          // animation map. The host survives release for the exit animation and reuse, so gate on
          // the drawable's actual pressed state rather than host allocation.
          val androidHost =
            if (candidate.javaClass.name in ANDROID_RIPPLE_NODE_CLASSES)
              reflectedField(candidate, "rippleHostView")
            else null
          val androidRipple = androidHost?.let { reflectedField(it, "ripple") }
          val androidPressed =
            (androidRipple?.let { call(it, "getState") } as? IntArray)?.contains(16842919) == true
          if (
            androidPressed &&
              color != null &&
              pressedAlpha > 0f &&
              targetRadius != null &&
              targetRadius > 0f &&
              bounds.right > bounds.left &&
              bounds.bottom > bounds.top
          ) {
            layers +=
              Indication(
                color,
                pressedAlpha,
                bounds,
                targetRadius,
                bounded,
                pressed = true,
                coordinates.size.width,
                coordinates.size.height,
                transform,
                modifierIndex,
              )
          }
        }
        callUiInternal(candidate, "getDelegate")?.let {
          visit(it, fallbackCoordinates, fallbackIndex)
        }
        callUiInternal(candidate, "getParent")?.let {
          visit(it, fallbackCoordinates, fallbackIndex)
        }
        callUiInternal(candidate, "getChild")?.let { visit(it, fallbackCoordinates, fallbackIndex) }
      }
      modifiers.forEachIndexed { index, info ->
        val tail = call(info.coordinates, "getTail")
        tail?.let { visit(it, info.coordinates, index) }
      }
      return RippleLayers(layers, rings)
    }

    /**
     * The `RippleNodeConfiguration` a material3 ripple node resolves its interaction styling from,
     * or null on `material.ripple`'s original node (which has none — it keeps that state itself).
     *
     * Prefers the node's own cached instance over invoking the producing lambda: the lambda reads
     * composition locals, and a capture walk is not a composition. Invoking it is the fallback for
     * the CMP fork, which caches on the delegating node rather than here; it is the same call the
     * node's own `draw` makes, so it is safe, and any failure yields null and the node simply
     * reports what it holds directly.
     */
    internal fun rippleNodeConfiguration(node: Any): Any? =
      reflectedField(node, "_rippleNodeConfiguration")
        ?: sequenceOf("rippleNodeConfiguration", "rippleNodeConfig")
          .mapNotNull { reflectedField(node, it) }
          .mapNotNull { call(it, "invoke") }
          .firstOrNull()

    /** Invokes a `ColorProducer`, whose single accessor carries an inline-class name mangle. */
    private fun colorProducerValue(producer: Any): Long? =
      producer.javaClass.methods
        .firstOrNull { it.name.startsWith("invoke-") && it.parameterCount == 0 }
        ?.let { method ->
          runCatching {
            method.isAccessible = true
            method.invoke(producer) as? Long
          }
            .getOrNull()
        }

    /**
     * Material's inset focus ring, read off a settled ripple node.
     *
     * The ring is `RippleNodeConfiguration.Focus.InsetRing`: a shape plus two `(inset, width,
     * colour)` stroke bands, both scaled by the node's `animatedFocusRingInterpolation` — 0 when
     * the node is not focused, 1 once the focus animation has settled, which is what every still
     * capture sees. Reading the interpolation rather than the focused flag means a *mid-animation*
     * capture exports the ring at the width it was actually drawn at, and an unfocused node exports
     * nothing at all.
     *
     * Returns null for the `Opacity` focus style (the state layer above already carries it), for
     * `material.ripple`'s original node, and for any shape/colour that cannot be read — in every
     * case the export is exactly what it was before the ring existed.
     */
    internal fun focusRing(
      node: Any,
      config: Any?,
      bounds: LayoutInspectorBounds,
      localWidth: Int,
      localHeight: Int,
      transform: LayoutInspectorTransform?,
      modifierIndex: Int,
      density: Float,
    ): FocusRing? {
      if (config == null) return null
      if (bounds.right <= bounds.left || bounds.bottom <= bounds.top) return null
      val interpolation =
        reflectedField(node, "animatedFocusRingInterpolation")
          ?.let { call(it, "getValue") as? Float }
          ?.takeIf { it > 0f } ?: return null
      val focus =
        (call(config, "getFocus") ?: call(config, "getFocusConfiguration"))?.takeIf {
          it.javaClass.simpleName == "InsetRing"
        } ?: return null
      if (localWidth <= 0 || localHeight <= 0) return null
      // The ring's own shape, not the container's: a component whose focus ring is squarer than
      // its fill must export the ring it drew, not the pill underneath it.
      val shape = reflectedField(focus, "shape") as? Shape
      // Local px → root px. A ripple node under a scaled `graphicsLayer` reports a root box larger
      // or smaller than its own; the insets below are authored in dp against the local one.
      val scaleX = (bounds.right - bounds.left).toFloat() / localWidth
      val scaleY = (bounds.bottom - bounds.top).toFloat() / localHeight

      fun stroke(insetField: String, widthField: String, colorField: String): FocusRingStroke? {
        val strokeWidthDp =
          (reflectedField(focus, widthField) as? Float)?.takeIf { it > 0f }?.times(interpolation)
            ?: return null
        val argb =
          reflectedField(focus, colorField)
            ?.let { colorProducerValue(it) }
            ?.let(::packedColorToArgb) ?: return null
        val insetPx =
          ((reflectedField(focus, insetField) as? Float) ?: 0f) * interpolation * density
        val insetWidth = localWidth - 2 * insetPx
        val insetHeight = localHeight - 2 * insetPx
        if (insetWidth <= 0f || insetHeight <= 0f) return null
        val cornerRadiusPx = shape?.let {
          with(ModifierTokenResolver) {
            it.outlineCornerRadiusPxWire(insetWidth.roundToInt(), insetHeight.roundToInt(), density)
          }
        }
        return FocusRingStroke(
          argb = argb,
          widthDp = strokeWidthDp,
          bounds =
            LayoutInspectorBounds(
              left = bounds.left + (insetPx * scaleX).roundToInt(),
              top = bounds.top + (insetPx * scaleY).roundToInt(),
              right = bounds.right - (insetPx * scaleX).roundToInt(),
              bottom = bounds.bottom - (insetPx * scaleY).roundToInt(),
            ),
          localWidthPx = insetWidth.roundToInt(),
          localHeightPx = insetHeight.roundToInt(),
          cornerRadiusPx = cornerRadiusPx,
          // Only when the corners came up empty, matching the same last-resort rule the container
          // tokens use: an understood shape keeps its editable rounded rect.
          shapePath =
            if (cornerRadiusPx != null) null
            else
              shape?.let {
                with(ModifierTokenResolver) {
                  it.outlineShapePathWire(
                    insetWidth.roundToInt(),
                    insetHeight.roundToInt(),
                    density,
                  )
                }
              },
        )
      }

      val strokes =
        listOfNotNull(
          stroke("innerStrokeInset", "innerStrokeWidth", "innerStrokeColor"),
          stroke("outerStrokeInset", "outerStrokeWidth", "outerStrokeColor"),
        )
      if (strokes.isEmpty()) return null
      return FocusRing(strokes = strokes, transform = transform, modifierIndex = modifierIndex)
    }

    /** Converts a raw Compose [Color] packed value without routing it through `Color(Long)`. */
    private fun packedColorToArgb(value: Long): Int = runCatching {
      val method =
        Class.forName("androidx.compose.ui.graphics.ColorKt", false, javaClass.classLoader)
          .declaredMethods
          .first { it.name.startsWith("toArgb-") && it.parameterCount == 1 }
      method.isAccessible = true
      method.invoke(null, value) as Int
    }
    // sRGB colours occupy the high 32 bits; this is the representation Material theme colours
    // use and a safe fallback when a future Compose build renames the mangled helper.
    .getOrElse { (value ushr 32).toInt() }

    /**
     * Whether this layout node's live modifier-node chain draws content.
     *
     * Looking only at [ModifierInfo.modifier] misses modern custom `Modifier.NodeElement`s whose
     * element is merely configuration while their node delegates to a `CacheDrawModifierNode`.
     * Material 3's wavy progress indicators take exactly that path: the element exposes no
     * replayable `onDraw`, but its immediate delegate implements `DrawModifierNode`. Walk both the
     * ordinary node chain and each delegating node's delegate ring, using reflection so the capture
     * remains compatible with Compose versions whose internal accessor suffix is `$ui` or
     * `$ui_release`.
     */
    fun hasDrawModifierNode(node: Any): Boolean {
      val nodes = callUiInternal(node, "getNodes") ?: return false
      val head = callUiInternal(nodes, "getHead") ?: return false
      val drawType =
        runCatching {
          Class.forName(
            "androidx.compose.ui.node.DrawModifierNode",
            false,
            node.javaClass.classLoader,
          )
        }
          .getOrNull() ?: return false
      val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())

      fun visitsDraw(candidate: Any?): Boolean {
        if (candidate == null || !seen.add(candidate)) return false
        if (drawType.isInstance(candidate)) return true
        val delegate = callUiInternal(candidate, "getDelegate")
        return visitsDraw(delegate)
      }

      var current: Any? = head
      while (current != null && seen.add(current)) {
        val chainNode = current
        if (drawType.isInstance(chainNode)) return true
        val delegate = callUiInternal(chainNode, "getDelegate")
        if (visitsDraw(delegate)) return true
        current = callUiInternal(chainNode, "getChild")
      }
      return false
    }

    private fun reflectedField(receiver: Any, name: String): Any? {
      var current: Class<*>? = receiver.javaClass
      while (current != null) {
        val field = current.declaredFields.firstOrNull { it.name == name }
        if (field != null) {
          field.isAccessible = true
          return field.get(receiver)
        }
        current = current.superclass
      }
      return null
    }

    fun children(node: Any): List<Any> =
      // The child accessors carry an internal-visibility suffix that differs by build: Android
      // (`compose.ui` aar) mangles to `$ui_release`, desktop/skiko 1.11/1.12 to `$ui`, and
      // Compose Multiplatform 1.13+ to `$org_jetbrains_compose_ui_ui` — and the z-sorted accessor
      // has no suffix at all. Try every variant, in draw order first, and coerce the result (a
      // `MutableVector` on desktop, a `List` on Android) to a `List`. Without this the desktop walk
      // silently returned an empty subtree — `layout/inspector` was a lone root node (#1903).
      sequenceOf("getZSortedChildren", "getChildren", "getFoldedChildren")
        .mapNotNull { coerceNodeList(callUiInternal(node, it)) }
        .firstOrNull { it.isNotEmpty() } ?: emptyList()

    /**
     * Coerce a reflected children accessor's return value to a `List`. Compose returns either a
     * plain `Iterable` or a `MutableVector` (not `Iterable`); the latter exposes `asMutableList()`.
     */
    private fun coerceNodeList(value: Any?): List<Any>? =
      when (value) {
        null -> null
        is Iterable<*> -> value.filterNotNull()
        else -> (call(value, "asMutableList") as? Iterable<*>)?.filterNotNull()
      }

    fun constraints(node: Any): LayoutInspectorConstraints? {
      val delegate = callUiInternal(node, "getLayoutDelegate") ?: return null
      val constraints = call(delegate, "getLastConstraints-DWUhwKw") ?: return null
      val raw = constraintsLong(constraints) ?: return null
      val minWidth = constraintsValue("getMinWidth-impl", raw) ?: return null
      val minHeight = constraintsValue("getMinHeight-impl", raw) ?: return null
      val maxWidth = constraintsValue("getMaxWidth-impl", raw)
      val maxHeight = constraintsValue("getMaxHeight-impl", raw)
      val infinity = constraintsInfinity()
      return LayoutInspectorConstraints(
        minWidth = minWidth,
        maxWidth = maxWidth?.takeIf { it != infinity },
        minHeight = minHeight,
        maxHeight = maxHeight?.takeIf { it != infinity },
      )
    }

    fun zIndex(node: Any): Float? {
      val delegate = callUiInternal(node, "getLayoutDelegate") ?: return null
      val measure = callUiInternal(delegate, "getMeasurePassDelegate") ?: return null
      return callUiInternal(measure, "getZIndex") as? Float
    }

    fun measurePolicyName(node: Any): String? =
      call(node, "getMeasurePolicy")?.javaClass?.name?.substringAfterLast('.')?.substringBefore('$')

    fun measurePolicy(node: Any): Any? = call(node, "getMeasurePolicy")

    private fun constraintsLong(value: Any): Long? =
      when (value) {
        is Long -> value
        else -> call(value, "unbox-impl") as? Long
      }

    private fun constraintsValue(name: String, raw: Long): Int? = runCatching {
      Class.forName("androidx.compose.ui.unit.Constraints")
        .getMethod(name, java.lang.Long.TYPE)
        .invoke(null, raw) as Int
    }
      .getOrNull()

    private fun constraintsInfinity(): Int =
      Class.forName("androidx.compose.ui.unit.Constraints").getField("Infinity").getInt(null)

    private fun callUiInternal(receiver: Any, baseName: String): Any? =
      UI_INTERNAL_SUFFIXES.firstNotNullOfOrNull { suffix ->
        call(receiver, "$baseName$suffix")
      }

    private val UI_INTERNAL_SUFFIXES =
      listOf("\$ui_release", "\$ui", "\$org_jetbrains_compose_ui_ui", "")

    private fun call(receiver: Any, name: String): Any? = runCatching {
      val method = receiver.javaClass.findZeroArgMethod(name) ?: return null
      method.isAccessible = true
      method.invoke(receiver)
    }
      .getOrNull()

    private val zeroArgMethods = ZeroArgMethodCache()

    private fun Class<*>.findZeroArgMethod(name: String): Method? = zeroArgMethods.find(this, name)
  }
}
