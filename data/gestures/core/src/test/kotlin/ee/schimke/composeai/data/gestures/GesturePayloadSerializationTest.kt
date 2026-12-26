package ee.schimke.composeai.data.gestures

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/**
 * Pins the wire shape of [GesturePayload] — the JSON returned by
 * `data/fetch?kind=compose/gestures`. MCP clients in other languages (the TypeScript MCP relay, the
 * VS Code data-product viewer) read this shape; a silent rename here would break them.
 */
val GesturePayloadSerializationTest by testSuite {
  test("payload roundtrips through JSON") {
    val payload =
      GesturePayload(
        enabled = true,
        hintsShown = true,
        lastInvoked = "Play",
        registered =
          listOf(
            RegisteredGesture(type = "primary", label = "Play", hintAvailable = true),
            RegisteredGesture(type = "dismiss", label = "Back", hintAvailable = false),
          ),
        detected = listOf("primary", "dismiss"),
      )
    val encoded = json.encodeToString(GesturePayload.serializer(), payload)
    val decoded = json.decodeFromString(GesturePayload.serializer(), encoded)
    assertEquals(payload, decoded)
  }

  test("wire field names match the documented shape") {
    val payload =
      GesturePayload(
        enabled = true,
        hintsShown = false,
        registered = listOf(RegisteredGesture("scroll", "Scroll down", true)),
        detected = listOf("primary"),
      )
    val encoded = json.encodeToString(GesturePayload.serializer(), payload)
    assertTrue(encoded.contains("\"enabled\":true"), "enabled field present: $encoded")
    assertTrue(encoded.contains("\"hintsShown\":false"), "hintsShown field present: $encoded")
    assertTrue(encoded.contains("\"type\":\"scroll\""), "type field present: $encoded")
    assertTrue(encoded.contains("\"label\":\"Scroll down\""), "label field present: $encoded")
    assertTrue(encoded.contains("\"hintAvailable\":true"), "hintAvailable present: $encoded")
    assertTrue(encoded.contains("\"detected\":[\"primary\"]"), "detected field present: $encoded")
  }

  test("product kind is the documented compose gestures string") {
    assertEquals("compose/gestures", Material3GestureProduct.KIND)
    assertEquals(1, Material3GestureProduct.SCHEMA_VERSION)
  }
}

private val json = Json { encodeDefaults = true }
