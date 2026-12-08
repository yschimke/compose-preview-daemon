@file:OptIn(ExperimentalComposeApi::class, ExperimentalComposeRuntimeApi::class)

package ee.schimke.composeai.data.recomposition.extractor

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.ExperimentalComposeApi
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.use
import ee.schimke.composeai.data.extractor.DataExtractor
import ee.schimke.composeai.data.extractor.DataExtractorKeys
import ee.schimke.composeai.data.recomposition.InvalidationReason
import ee.schimke.composeai.data.recomposition.RecompositionBounds
import ee.schimke.composeai.data.recomposition.RecompositionPayload
import ee.schimke.composeai.data.recomposition.RecompositionProduct
import java.util.ServiceLoader
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecompositionDataExtractorTest {
  @Test
  fun foundThroughServiceLoader() {
    val kinds = ServiceLoader.load(DataExtractor::class.java).map { it.kind }
    assertTrue(kinds.toString(), RecompositionProduct.KIND in kinds)
  }

  @Test
  fun recordsNothingWithoutARecomposer() {
    val extractor = RecompositionDataExtractor()
    assertNull(extractor.record(emptyMap()))
    assertNull(extractor.extract(emptyMap()))
  }

  @Test
  fun countsEachScopeSinceTheRecordingStarted() {
    // Composables' names are recorded in the slot table only when asked, as hosts do.
    Composer.setDiagnosticStackTraceEnabled(true)
    val state = mutableStateOf(0)
    ImageComposeScene(width = 100, height = 100) { Reader(state) }
      .use { scene ->
        scene.render()
        val recording =
          RecompositionDataExtractor()
            .record(mapOf(DataExtractorKeys.RECOMPOSERS to listOf(recomposerOf(scene))))
        assertNotNull(recording)
        recording!!.use {
          state.value = 1
          scene.render(1_000_000L)
          state.value = 2
          scene.render(2_000_000L)

          val nodes = payload(recording.extract(emptyMap())).nodes.associateBy { it.functionName }
          val reader = nodes.getValue("Reader")
          assertEquals(2, reader.count)
          assertEquals(InvalidationReason.STATE_READ, reader.reason)
          assertEquals("RecompositionDataExtractorTest.kt", reader.sourceFile)
          val leaf = nodes.getValue("Leaf")
          assertEquals(2, leaf.count)
          // Re-run because Reader passed it a new value, not because of a state it read.
          assertEquals(InvalidationReason.PARAMETER_CHANGE, leaf.reason)
          assertEquals(RecompositionBounds(0, 0, 12, 10), leaf.bounds)

          // A reset read returns the same counts, then starts from zero.
          val reset = mapOf(DataExtractorKeys.RESET to true)
          assertEquals(2, payload(recording.extract(reset)).nodes.first().count)
          assertTrue(payload(recording.extract(emptyMap())).nodes.isEmpty())
        }
      }
  }

  private fun payload(json: String?): RecompositionPayload {
    assertNotNull(json)
    val payload = Json.decodeFromString(RecompositionPayload.serializer(), json!!)
    assertEquals(RecompositionProduct.MODE_RECORDING, payload.mode)
    return payload
  }

  /** The [Recomposer] an [ImageComposeScene] holds, as the daemon's desktop connector reads it. */
  private fun recomposerOf(scene: ImageComposeScene): Recomposer {
    val composeScene = field(scene, "scene")
    val sceneRecomposer = runCatching {
      field(composeScene, "frameRecomposer")
    }
      .getOrElse { field(composeScene, "recomposer") }
    return field(sceneRecomposer, "recomposer") as Recomposer
  }

  private fun field(receiver: Any, name: String): Any {
    var type: Class<*>? = receiver.javaClass
    while (type != null) {
      try {
        return type.getDeclaredField(name).apply { isAccessible = true }.get(receiver)!!
      } catch (_: NoSuchFieldException) {
        type = type.superclass
      }
    }
    throw NoSuchFieldException(name)
  }
}

@Composable
private fun Reader(state: MutableState<Int>) {
  Leaf(state.value)
}

@Composable
private fun Leaf(value: Int) {
  Layout(content = {}) { _, _ -> layout(10 + value, 10) {} }
}
