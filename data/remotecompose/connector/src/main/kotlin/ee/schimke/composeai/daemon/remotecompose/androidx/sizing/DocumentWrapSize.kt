@file:Suppress("RestrictedApiAndroidX")

package ee.schimke.composeai.daemon.remotecompose.androidx.sizing

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.remote.core.CoreDocument
import androidx.compose.remote.core.RemoteContext
import androidx.compose.remote.core.operations.RootContentBehavior
import androidx.compose.remote.core.operations.layout.LayoutComponent
import androidx.compose.remote.player.core.platform.AndroidRemoteContext
import androidx.compose.remote.player.core.state.StateUpdaterImpl
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.IntSize
import ee.schimke.composeai.daemon.protocol.RemoteNamedValue
import ee.schimke.composeai.daemon.remotecompose.RemoteComposeDocumentSource
import ee.schimke.composeai.daemon.remotecompose.androidx.toAndroidxDocument
import ee.schimke.composeai.daemon.remotecompose.androidx.view.applyConnectorOverrides
import ee.schimke.composeai.daemon.remotecompose.androidx.view.daemonGoogleFontSource
import ee.schimke.composeai.daemon.remotecompose.androidx.view.rcGoogleFontTypefaceResolver
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Reports the document's own size on an axis the preview wraps, where the AndroidX players report
 * the whole viewport (compose-preview-daemon#342).
 *
 * The render host already turns `@Preview` into constraints: `device`, `widthDp` and `heightDp` fix
 * an axis (`min == max`), and an unset one is loose, up to the sandbox. Compose content honours
 * that, but the View player always takes the size it is given, and the embedded player fills
 * whenever the document has root-level data operations such as a text string. So on a loose axis
 * the player filled, this asks [documentSize] instead. A fixed axis, an unbounded one, one the
 * caller's own modifier filled, and one the player wrapped itself are all left alone.
 *
 * The player is still laid out at the full viewport and placed at the origin: only the size it
 * *reports* shrinks. The document therefore draws exactly what it drew before, and a pixel of
 * difference between two text measurers cannot re-wrap a line.
 */
internal fun Modifier.wrapToDocument(
  documentSize: (viewport: IntSize, wrapWidth: Boolean, wrapHeight: Boolean) -> IntSize?,
): Modifier = layout { measurable, constraints ->
  val player = measurable.measure(constraints)
  val wrapWidth =
    !constraints.hasFixedWidth &&
      constraints.hasBoundedWidth &&
      player.width >= constraints.maxWidth
  val wrapHeight =
    !constraints.hasFixedHeight &&
      constraints.hasBoundedHeight &&
      player.height >= constraints.maxHeight
  val document =
    if (wrapWidth || wrapHeight) {
      documentSize(IntSize(player.width, player.height), wrapWidth, wrapHeight)
    } else {
      null
    }
  val width =
    if (wrapWidth && document != null) document.width.coerceIn(constraints.minWidth, player.width)
    else player.width
  val height =
    if (wrapHeight && document != null) {
      document.height.coerceIn(constraints.minHeight, player.height)
    } else {
      player.height
    }
  layout(width, height) { player.place(0, 0) }
}

/**
 * Measures [document] inside [viewport] the way `RemoteComposeView.onMeasure` does, with [context]
 * already initialised for it. Null when the document has no size of its own to report: a raw
 * drawing with no layout tree, or one declared to scale to its container.
 *
 * `onMeasure` cannot answer this on its own first pass, because the paint context its text
 * measurement needs only exists after the first draw. A scratch canvas supplies one; the player's
 * own canvas replaces it when it draws.
 */
internal fun measuredDocumentSize(
  document: CoreDocument,
  context: AndroidRemoteContext,
  viewport: IntSize,
  wrapWidth: Boolean,
  wrapHeight: Boolean,
): IntSize? = orUnwrapped {
  val root = document.rootLayoutComponent ?: return@orUnwrapped null
  if (document.contentSizing == RootContentBehavior.SIZING_SCALE) return@orUnwrapped null
  if (context.paintContext == null) context.useCanvas(scratchCanvas())
  val maxWidth = viewport.width.toFloat()
  val maxHeight = viewport.height.toFloat()
  document.measure(
    context,
    if (wrapWidth) 0f else maxWidth,
    maxWidth,
    if (wrapHeight) 0f else maxHeight,
    maxHeight,
  )
  // Not `document.width`: under `FEATURE_PAINT_MEASURE`, which captures set, that is the header's
  // size, and the header records the viewport the document was captured in. Nor the root's own
  // size,
  // which is its first child's: the players stack every root child, so the frame has to hold all.
  val children = root.list.filterIsInstance<LayoutComponent>()
  if (children.isEmpty()) return@orUnwrapped null
  IntSize(
      width = children.maxOf { it.x + it.width }.roundToInt(),
      height = children.maxOf { it.y + it.height }.roundToInt(),
    )
    .takeIf { it.width > 0 && it.height > 0 }
}

/**
 * The size of a document drawn by a player that keeps its own runtime state on the `CoreDocument`,
 * so measuring that instance would disturb it. Parses a second copy, seeds it with the same named
 * values, and remembers the answer per viewport.
 *
 * The answer is for the document as it opens: one that resizes itself later, on a click or over
 * time, keeps the frame it started with.
 */
internal class DocumentCopySizer(
  private val source: RemoteComposeDocumentSource,
  private val namedValues: Map<String, RemoteNamedValue>,
  private val density: Float,
  private val fontScale: Float,
) {
  private val answers = HashMap<Triple<IntSize, Boolean, Boolean>, IntSize?>()

  fun size(viewport: IntSize, wrapWidth: Boolean, wrapHeight: Boolean): IntSize? {
    val key = Triple(viewport, wrapWidth, wrapHeight)
    if (key !in answers) answers[key] = measure(viewport, wrapWidth, wrapHeight)
    return answers[key]
  }

  private fun measure(viewport: IntSize, wrapWidth: Boolean, wrapHeight: Boolean): IntSize? =
    orUnwrapped {
      val copy = source.toAndroidxDocument()
      val context = AndroidRemoteContext(copy.clock)
      copy.initializeContext(context)
      context.density = density
      context.loadFloat(RemoteContext.ID_FONT_SIZE, DEFAULT_TEXT_SP * density * fontScale)
      copy.applyDataOperations(context)
      applyConnectorOverrides(StateUpdaterImpl(context), namedValues)
      daemonGoogleFontSource()?.let {
        context.setTypefaceResolver(rcGoogleFontTypefaceResolver(context, it))
      }
      measuredDocumentSize(copy.document, context, viewport, wrapWidth, wrapHeight)
    }
}

/**
 * Sizing is an extra on top of a player that draws, so a consumer whose Remote Compose line lacks
 * one of these calls keeps the full-viewport frame it always had. That is why this package is not
 * in any backend's `linkedPackages`. Said once, or a catalog would repeat it per sticker.
 */
private inline fun orUnwrapped(measure: () -> IntSize?): IntSize? =
  try {
    measure()
  } catch (e: Exception) {
    reportUnwrapped(e)
    null
  } catch (e: LinkageError) {
    reportUnwrapped(e)
    null
  }

private fun reportUnwrapped(cause: Throwable) {
  if (unwrappedReported.compareAndSet(false, true)) {
    System.err.println(
      "compose-preview: could not measure a Remote Compose document, so a preview with no size " +
        "of its own keeps the full viewport: $cause",
    )
  }
}

private val unwrappedReported = AtomicBoolean(false)

private fun scratchCanvas(): Canvas = Canvas(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))

/** The base text size every player derives `ID_FONT_SIZE` from. */
private const val DEFAULT_TEXT_SP = 14f
