package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val FontsUsedDataProductRegistryTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("capabilities advertise fonts used as default inline product") {
        val registry = FontsUsedDataProductRegistry(tempFolder)
        val cap = registry.capabilities.single()
        assertEquals("fonts/used", cap.kind)
        assertEquals(1, cap.schemaVersion)
        assertEquals(DataProductTransport.INLINE, cap.transport)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertTrue(!cap.requiresRerender)
      }

      test("dropped variation settings reach the served payload") {
        val root = tempFolder.resolve("data").apply { mkdirs() }
        FontsUsedDataProducer.writeArtifacts(
          rootDir = root,
          previewId = "preview-axes",
          payload =
            FontsUsedPayload(
              fonts =
                listOf(
                  // The shape of the weight collapse in compose-preview-daemon#114, and the reason
                  // this
                  // field exists: the FAMILY resolved and nothing fell back, so every other field
                  // here
                  // is legitimately clean. Only `droppedVariationSettings` says the render is
                  // wrong.
                  FontUsedEntry(
                    requestedFamily = "Google Sans Flex",
                    resolvedFamily = "Google Sans Flex",
                    weight = 400,
                    style = "normal",
                    fellBackFrom = null,
                    droppedVariationSettings = "'wght' 750",
                  ),
                ),
            ),
        )

        val outcome =
          FontsUsedDataProductRegistry(root)
            .fetch("preview-axes", "fonts/used", params = null, inline = true)
        val payload = (outcome as DataProductRegistry.Outcome.Ok).result.payload!!.jsonObject
        val font = payload["fonts"]!!.jsonArray.single().jsonObject
        assertEquals("Google Sans Flex", font["resolvedFamily"]!!.jsonPrimitive.content)
        assertEquals("'wght' 750", font["droppedVariationSettings"]!!.jsonPrimitive.content)
      }

      test("a payload predating the field still reads") {
        // The field defaults to null, so a `fonts-used.json` written before it existed — and an
        // entry
        // whose axes all applied — parse and serve unchanged. A required field here would have made
        // every archived bundle unreadable.
        val root = tempFolder.resolve("data").apply { mkdirs() }
        FontsUsedDataProducer.writeArtifacts(
          rootDir = root,
          previewId = "preview-old",
          payload = FontsUsedPayload(fonts = listOf(FontUsedEntry("Lato", "Lato", 400, "normal"))),
        )

        val outcome =
          FontsUsedDataProductRegistry(root)
            .fetch("preview-old", "fonts/used", params = null, inline = true)
        val payload = (outcome as DataProductRegistry.Outcome.Ok).result.payload!!.jsonObject
        val font = payload["fonts"]!!.jsonArray.single().jsonObject
        assertEquals("Lato", font["resolvedFamily"]!!.jsonPrimitive.content)
        assertTrue(
          font["droppedVariationSettings"] == null ||
            font["droppedVariationSettings"]!!.toString() == "null",
        )
      }

      test("fetch reads payload written by render loop") {
        val root = tempFolder.resolve("data").apply { mkdirs() }
        FontsUsedDataProducer.writeArtifacts(
          rootDir = root,
          previewId = "preview-1",
          payload =
            FontsUsedPayload(
              fonts =
                listOf(
                  FontUsedEntry(
                    requestedFamily = "serif",
                    resolvedFamily = "Serif",
                    weight = 400,
                    style = "normal",
                    sourceFile = null,
                    fellBackFrom = listOf("Poppins"),
                    consumerNodeIds = emptyList(),
                  ),
                ),
            ),
        )

        val outcome =
          FontsUsedDataProductRegistry(root)
            .fetch("preview-1", "fonts/used", params = null, inline = true)
        assertTrue(outcome is DataProductRegistry.Outcome.Ok)
        val payload = (outcome as DataProductRegistry.Outcome.Ok).result.payload!!.jsonObject
        val font = payload["fonts"]!!.jsonArray.single().jsonObject
        assertEquals("serif", font["requestedFamily"]!!.jsonPrimitive.content)
        assertEquals("Serif", font["resolvedFamily"]!!.jsonPrimitive.content)
        assertEquals("400", font["weight"]!!.jsonPrimitive.content)
      }

      test("fetch missing payload returns not available") {
        val root = tempFolder.resolve("data-missing").apply { mkdirs() }
        val outcome = FontsUsedDataProductRegistry(root).fetch("missing", "fonts/used", null, true)
        assertEquals(DataProductRegistry.Outcome.NotAvailable, outcome)
      }

      test("attachments return written payload") {
        val root = tempFolder.resolve("data-attachments").apply { mkdirs() }
        FontsUsedDataProducer.writeArtifacts(
          rootDir = root,
          previewId = "preview-1",
          payload = FontsUsedPayload(fonts = emptyList()),
        )

        val attachments =
          FontsUsedDataProductRegistry(root).attachmentsFor("preview-1", setOf("fonts/used"))
        assertEquals(1, attachments.size)
        assertEquals("fonts/used", attachments.single().kind)
      }
    }
}
