package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonObject

val ComposeSemanticsDataProductRegistryTest by testSuite {
  testFixture {
    object {
        lateinit var rootDir: File

        fun setUp() {
          rootDir = Files.createTempDirectory("compose-semantics-product-test").toFile()
        }

        fun tearDown() {
          rootDir.deleteRecursively()
        }
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("capability advertises compose semantics as path transport") {
        val registry = ComposeSemanticsDataProductRegistry(rootDir)
        val cap = registry.capabilities.single()
        assertEquals("compose/semantics", cap.kind)
        assertEquals(ComposeSemanticsDataProducer.SCHEMA_VERSION, cap.schemaVersion)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertTrue(!cap.requiresRerender)
      }

      /**
       * compose-preview-server#1166 — the routed lane writes under the manifest stem, not the id.
       */
      test("fetch follows the latest render's output base name") {
        val previewId = "com.example.WearPreview"
        val file =
          rootDir
            .resolve("MainActivityKt.WearPreview_round")
            .also { it.mkdirs() }
            .resolve(ComposeSemanticsDataProducer.FILE)
        file.writeText("""{"root":{"nodeId":"1","boundsInRoot":"0,0,64,64","label":"Hi"}}""")
        val registry = ComposeSemanticsDataProductRegistry(rootDir)
        registry.onRender(
          previewId,
          RenderResult(
            id = 1,
            classLoaderHashCode = 0,
            classLoaderName = "test",
            outputBaseName = "MainActivityKt.WearPreview_round",
          ),
        )

        val outcome = registry.fetch(previewId, "compose/semantics", params = null, inline = false)
        assertTrue(outcome is DataProductRegistry.Outcome.Ok)
        assertEquals(file.absolutePath, (outcome as DataProductRegistry.Outcome.Ok).result.path)
      }

      test("fetch returns path by default and payload when inline requested") {
        val previewId = "com.example.SemanticsPreview"
        val file =
          rootDir.resolve(previewId).also { it.mkdirs() }.resolve(ComposeSemanticsDataProducer.FILE)
        file.writeText(
          """{"root":{"nodeId":"1","boundsInRoot":"0,0,64,64","label":"Submit","role":"Button","clickable":true}}""",
        )
        val registry = ComposeSemanticsDataProductRegistry(rootDir)

        val pathOutcome =
          registry.fetch(
            previewId = previewId,
            kind = "compose/semantics",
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
            kind = "compose/semantics",
            params = null,
            inline = true,
          )
        assertTrue(inlineOutcome is DataProductRegistry.Outcome.Ok)
        val inlineResult = (inlineOutcome as DataProductRegistry.Outcome.Ok).result
        assertNull(inlineResult.path)
        assertNotNull(inlineResult.payload)
        assertEquals(
          "Submit",
          inlineResult.payload!!.jsonObject["root"]!!.jsonObject["label"].toString().trim('"'),
        )
      }

      test("attachmentsFor emits path only after render wrote semantics file") {
        val previewId = "com.example.SemanticsPreview"
        val registry = ComposeSemanticsDataProductRegistry(rootDir)
        assertEquals(
          emptyList<Any>(),
          registry.attachmentsFor(previewId, setOf("compose/semantics")),
        )

        val file =
          rootDir.resolve(previewId).also { it.mkdirs() }.resolve(ComposeSemanticsDataProducer.FILE)
        file.writeText("""{"root":{"nodeId":"1","boundsInRoot":"0,0,1,1"}}""")

        val attachment = registry.attachmentsFor(previewId, setOf("compose/semantics")).single()
        assertEquals("compose/semantics", attachment.kind)
        assertEquals(file.absolutePath, attachment.path)
        assertNull(attachment.payload)
      }

      test("layout inspector capability advertises path transport") {
        val registry = LayoutInspectorDataProductRegistry(rootDir)
        val cap = registry.capabilities.single()
        assertEquals("layout/inspector", cap.kind)
        // Assert against the producer's constant rather than a literal so an additive schema bump
        // (tokens, cornerRadiusPx, curvedTexts, displayName, …) updates the contract in one place.
        assertEquals(LayoutInspectorDataProducer.SCHEMA_VERSION, cap.schemaVersion)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertTrue(!cap.requiresRerender)
      }

      test("layout inspector fetch returns path by default and payload when inline requested") {
        val previewId = "com.example.LayoutPreview"
        val file =
          rootDir.resolve(previewId).also { it.mkdirs() }.resolve(LayoutInspectorDataProducer.FILE)
        file.writeText(
          """{"root":{"nodeId":"1","component":"SettingsRow","bounds":{"left":0,"top":80,"right":360,"bottom":136},"size":{"width":360,"height":56},"modifiers":[{"name":"padding","properties":{"top":"2.dp"}}]}}""",
        )
        val registry = LayoutInspectorDataProductRegistry(rootDir)

        val pathOutcome =
          registry.fetch(
            previewId = previewId,
            kind = "layout/inspector",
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
            kind = "layout/inspector",
            params = null,
            inline = true,
          )
        assertTrue(inlineOutcome is DataProductRegistry.Outcome.Ok)
        val inlineResult = (inlineOutcome as DataProductRegistry.Outcome.Ok).result
        assertNull(inlineResult.path)
        assertNotNull(inlineResult.payload)
        assertEquals(
          "SettingsRow",
          inlineResult.payload!!.jsonObject["root"]!!.jsonObject["component"].toString().trim('"'),
        )
      }

      test("layout inspector attachments emit path only after render wrote file") {
        val previewId = "com.example.LayoutPreview"
        val registry = LayoutInspectorDataProductRegistry(rootDir)
        assertEquals(
          emptyList<Any>(),
          registry.attachmentsFor(previewId, setOf("layout/inspector")),
        )

        val file =
          rootDir.resolve(previewId).also { it.mkdirs() }.resolve(LayoutInspectorDataProducer.FILE)
        file.writeText(
          """{"root":{"nodeId":"1","component":"Box","bounds":{"left":0,"top":0,"right":1,"bottom":1},"size":{"width":1,"height":1}}}""",
        )

        val attachment = registry.attachmentsFor(previewId, setOf("layout/inspector")).single()
        assertEquals("layout/inspector", attachment.kind)
        assertEquals(file.absolutePath, attachment.path)
        assertNull(attachment.payload)
      }
    }
}
