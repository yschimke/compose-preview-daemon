package ee.schimke.composeai.data.recomposition.extractor

import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.tooling.CompositionData
import ee.schimke.composeai.data.extractor.DataExtractor
import ee.schimke.composeai.data.extractor.DataExtractorKeys
import ee.schimke.composeai.data.extractor.DataRecording
import ee.schimke.composeai.data.recomposition.RecompositionPayload
import ee.schimke.composeai.data.recomposition.RecompositionProduct
import kotlinx.serialization.json.Json

/**
 * `compose/recomposition` as a [DataExtractor], found through `ServiceLoader`. A product of a span
 * of time, not an instant: [extract] has nothing to say, and a host [record]s instead, from the
 * recomposers in its context ([DataExtractorKeys.RECOMPOSERS]), then reads the counts since.
 */
class RecompositionDataExtractor : DataExtractor {
  override val kind: String = RecompositionProduct.KIND
  override val schemaVersion: Int = RecompositionProduct.SCHEMA_VERSION

  override fun extract(context: Map<String, Any?>): String? = null

  override fun record(context: Map<String, Any?>): DataRecording? {
    val recomposers =
      (context[DataExtractorKeys.RECOMPOSERS] as? List<*>)?.filterIsInstance<Recomposer>().orEmpty()
    if (recomposers.isEmpty()) return null
    return Recording(RecompositionRecorder.start(recomposers))
  }

  private class Recording(private val recorder: RecompositionRecorder) : DataRecording {
    override fun extract(context: Map<String, Any?>): String {
      val slotTables =
        (context[DataExtractorKeys.SLOT_TABLES] as? List<*>)
          ?.filterIsInstance<CompositionData>()
          .orEmpty()
      val reset = context[DataExtractorKeys.RESET] == true
      val payload =
        RecompositionPayload(
          mode = RecompositionProduct.MODE_RECORDING,
          nodes = recorder.nodes(slotTables, reset),
        )
      return json.encodeToString(RecompositionPayload.serializer(), payload)
    }

    override fun close() = recorder.close()
  }

  private companion object {
    // Every node carries its count and reason; a name, file or bounds it lacks is left out.
    val json = Json {
      encodeDefaults = true
      explicitNulls = false
    }
  }
}
