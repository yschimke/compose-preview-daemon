package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val ResourcesUsedDataProductRegistryTest by testSuite {
  testFixture {
    object {
        lateinit var rootDir: File

        fun setUp() {
          rootDir = Files.createTempDirectory("resources-used-product-test").toFile()
        }

        fun tearDown() {
          rootDir.deleteRecursively()
        }
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("capability advertises resources used as path transport") {
        val registry = ResourcesUsedDataProductRegistry(rootDir)
        val cap = registry.capabilities.single()
        assertEquals("resources/used", cap.kind)
        assertEquals(1, cap.schemaVersion)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertTrue(!cap.requiresRerender)
      }

      test("fetch returns path by default and payload when inline requested") {
        val previewId = "com.example.ResourcePreview"
        val file =
          rootDir.resolve(previewId).also { it.mkdirs() }.resolve(ResourcesUsedDataProducer.FILE)
        file.writeText(
          """{"references":[{"resourceType":"string","resourceName":"app_name","packageName":"com.example","resolvedValue":"Demo","consumers":[]}]}""",
        )
        val registry = ResourcesUsedDataProductRegistry(rootDir)

        val pathOutcome =
          registry.fetch(
            previewId = previewId,
            kind = "resources/used",
            params = null,
            inline = false,
          )
        assertTrue(pathOutcome is DataProductRegistry.Outcome.Ok)
        val pathResult = (pathOutcome as DataProductRegistry.Outcome.Ok).result
        assertEquals(file.absolutePath, pathResult.path)
        assertNull(pathResult.payload)

        val inlineOutcome =
          registry.fetch(
            previewId = previewId,
            kind = "resources/used",
            params = null,
            inline = true,
          )
        assertTrue(inlineOutcome is DataProductRegistry.Outcome.Ok)
        val inlineResult = (inlineOutcome as DataProductRegistry.Outcome.Ok).result
        assertNull(inlineResult.path)
        assertNotNull(inlineResult.payload)
        assertEquals(
          "app_name",
          inlineResult.payload!!
            .jsonObject["references"]!!
            .jsonArray
            .single()
            .jsonObject["resourceName"]!!
            .jsonPrimitive
            .content,
        )
      }

      test("attachmentsFor emits path only after render wrote resources file") {
        val previewId = "com.example.ResourcePreview"
        val registry = ResourcesUsedDataProductRegistry(rootDir)
        assertEquals(emptyList<Any>(), registry.attachmentsFor(previewId, setOf("resources/used")))

        val file =
          rootDir.resolve(previewId).also { it.mkdirs() }.resolve(ResourcesUsedDataProducer.FILE)
        file.writeText("""{"references":[]}""")

        val attachment = registry.attachmentsFor(previewId, setOf("resources/used")).single()
        assertEquals("resources/used", attachment.kind)
        assertEquals(file.absolutePath, attachment.path)
        assertNull(attachment.payload)
      }
    }
}
