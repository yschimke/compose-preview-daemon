package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.data.navigation.NavigationDataProduct
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject

val NavigationDataProductRegistryTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("capabilities advertise path transport for data navigation") {
        val cap = NavigationDataProductRegistry(tempFolder).capabilities.single()
        assertEquals(NavigationDataProduct.KIND, cap.kind)
        assertEquals(NavigationDataProduct.SCHEMA_VERSION, cap.schemaVersion)
        assertEquals(DataProductTransport.PATH, cap.transport)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
      }

      test("fetch returns not available when artefact absent") {
        val outcome =
          NavigationDataProductRegistry(tempFolder)
            .fetch("p1", NavigationDataProduct.KIND, params = null, inline = false)
        assertEquals(DataProductRegistry.Outcome.NotAvailable, outcome)
      }

      test("fetch returns absolute path when artefact present") {
        val previewDir = tempFolder.resolve("p1").apply { mkdirs() }
        val file = previewDir.resolve(NavigationDataProduct.FILE)
        file.writeText("{\"onBackPressed\":{\"hasEnabledCallbacks\":true}}")
        val outcome =
          NavigationDataProductRegistry(tempFolder)
            .fetch("p1", NavigationDataProduct.KIND, params = null, inline = false)
        val ok = outcome as DataProductRegistry.Outcome.Ok
        assertEquals(file.absolutePath, ok.result.path)
        assertNull(ok.result.payload)
      }

      test("fetch inflate inline reads file contents") {
        val previewDir = tempFolder.resolve("p1").apply { mkdirs() }
        previewDir
          .resolve(NavigationDataProduct.FILE)
          .writeText("{\"onBackPressed\":{\"hasEnabledCallbacks\":false}}")
        val outcome =
          NavigationDataProductRegistry(tempFolder)
            .fetch("p1", NavigationDataProduct.KIND, params = null, inline = true)
        val ok = outcome as DataProductRegistry.Outcome.Ok
        val payload = ok.result.payload as JsonObject
        assertNotNull(payload["onBackPressed"])
      }

      test("fetch rejects unknown kind") {
        val outcome =
          NavigationDataProductRegistry(tempFolder).fetch("p1", "other/kind", null, false)
        assertEquals(DataProductRegistry.Outcome.Unknown, outcome)
      }

      test("attachments for emits path attachment when file exists") {
        val previewDir = tempFolder.resolve("p1").apply { mkdirs() }
        val file =
          previewDir.resolve(NavigationDataProduct.FILE).also {
            it.writeText("{\"onBackPressed\":{\"hasEnabledCallbacks\":true}}")
          }
        val attachments =
          NavigationDataProductRegistry(tempFolder)
            .attachmentsFor("p1", setOf(NavigationDataProduct.KIND))
        assertEquals(1, attachments.size)
        assertEquals(file.absolutePath, attachments[0].path)
      }

      test("attachments for empty when artefact absent") {
        val attachments =
          NavigationDataProductRegistry(tempFolder)
            .attachmentsFor("p1", setOf(NavigationDataProduct.KIND))
        assertTrue(attachments.isEmpty())
      }
    }
}
