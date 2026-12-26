package ee.schimke.composeai.data.ambient

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/**
 * Pins the wire shape of [AmbientPayload] — the JSON returned by `data/fetch?kind=compose/ambient`.
 * MCP clients in other languages (the TypeScript MCP relay, the VS Code data-product viewer) read
 * this shape; a silent rename here would break them.
 */
val AmbientPayloadSerializationTest by testSuite {
  test("payload roundtrips through JSON") {
    val payload =
      AmbientPayload(
        state = "ambient",
        burnInProtectionRequired = true,
        deviceHasLowBitAmbient = false,
        updateTimeMillis = 1_234_567L,
      )
    val encoded = json.encodeToString(AmbientPayload.serializer(), payload)
    val decoded = json.decodeFromString(AmbientPayload.serializer(), encoded)
    assertEquals(payload, decoded)
  }

  test("wire field names match the documented shape") {
    val payload =
      AmbientPayload(
        state = "ambient",
        burnInProtectionRequired = true,
        deviceHasLowBitAmbient = true,
        updateTimeMillis = 0L,
      )
    val encoded = json.encodeToString(AmbientPayload.serializer(), payload)
    assertTrue(encoded.contains("\"state\":\"ambient\""), "state field present: $encoded")
    assertTrue(
      encoded.contains("\"burnInProtectionRequired\":true"),
      "burnIn flag present: $encoded",
    )
    assertTrue(
      encoded.contains("\"deviceHasLowBitAmbient\":true"),
      "low-bit flag present: $encoded",
    )
    assertTrue(
      encoded.contains("\"updateTimeMillis\":0"),
      "updateTimeMillis present (encodeDefaults=true): $encoded",
    )
  }

  test("product kind is the documented compose ambient string") {
    assertEquals("compose/ambient", Material3AmbientProduct.KIND)
    assertEquals(1, Material3AmbientProduct.SCHEMA_VERSION)
  }
}

private val json = Json { encodeDefaults = true }
