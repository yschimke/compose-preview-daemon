package ee.schimke.composeai.daemon

import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.semantics.SemanticsNode
import ee.schimke.composeai.data.extractor.DataExtractor
import ee.schimke.composeai.data.extractor.DataExtractorKeys
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorPayload
import ee.schimke.composeai.data.layoutinspector.LayoutInspectorProduct
import kotlinx.serialization.json.Json

/**
 * The `layout/inspector` walk, for any host: the daemon's connector after a capture, the Android
 * simulator against a running app. Walks the `LayoutNode` tree under an owner's root semantics
 * node, naming each node's composable from [slotTables][buildPayload].
 */
object LayoutInspectorExtractor {
  /**
   * The layout tree under [root], an owner's unmerged root semantics node, or null when its layout
   * tree cannot be reached. [density] resolves percent corner radii to dp; [fontScale] text sizes.
   */
  fun buildPayload(
    root: SemanticsNode,
    slotTables: List<CompositionData> = emptyList(),
    density: Float = 1f,
    fontScale: Float = 1f,
  ): LayoutInspectorPayload? {
    val capture = LayoutInspectorCaptureContext(rootSemanticsNode = root, slotTables = slotTables)
    val layoutRoot = ComposeLayoutInspector.inspect(capture, density, fontScale) ?: return null
    return LayoutInspectorPayload(root = layoutRoot)
  }
}

/** `layout/inspector` as a [DataExtractor], found through `ServiceLoader`. */
class LayoutInspectorDataExtractor : DataExtractor {
  override val kind: String = LayoutInspectorProduct.KIND
  override val schemaVersion: Int = LayoutInspectorProduct.SCHEMA_VERSION

  override fun extract(context: Map<String, Any?>): String? {
    val root = context[DataExtractorKeys.SEMANTICS_ROOT] as? SemanticsNode ?: return null
    val slotTables =
      (context[DataExtractorKeys.SLOT_TABLES] as? List<*>)
        ?.filterIsInstance<CompositionData>()
        .orEmpty()
    val density = (context[DataExtractorKeys.DENSITY] as? Number)?.toFloat() ?: 1f
    val fontScale = (context[DataExtractorKeys.FONT_SCALE] as? Number)?.toFloat() ?: 1f
    val payload =
      LayoutInspectorExtractor.buildPayload(root, slotTables, density, fontScale) ?: return null
    return json.encodeToString(LayoutInspectorPayload.serializer(), payload)
  }

  private companion object {
    val json = Json {
      encodeDefaults = false
      prettyPrint = false
    }
  }
}
