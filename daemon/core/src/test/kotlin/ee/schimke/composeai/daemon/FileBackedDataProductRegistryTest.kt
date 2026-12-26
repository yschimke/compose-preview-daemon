package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataFetchParams
import ee.schimke.composeai.daemon.protocol.DataProductCapability
import ee.schimke.composeai.daemon.protocol.DataProductExtra
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

val FileBackedDataProductRegistryTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      val forceParams: JsonObject =
        JsonObject(mapOf(DataFetchParams.PARAM_FORCE_RERENDER to JsonPrimitive(true)))
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("fetch returns unknown for unregistered kind") {
        val reg = PathRegistry(tempFolder)
        val outcome = reg.fetch("p", "not/registered", params = null, inline = false)
        assertEquals(DataProductRegistry.Outcome.Unknown, outcome)
      }

      test("fetch returns not available when file absent") {
        val reg = PathRegistry(tempFolder)
        val outcome = reg.fetch("p", "demo/path", params = null, inline = false)
        assertEquals(DataProductRegistry.Outcome.NotAvailable, outcome)
      }

      test("fetch path transport returns absolute path") {
        val reg = PathRegistry(tempFolder)
        val written = writeFile(tempFolder, "p", "payload.json", "{\"k\":1}")
        val outcome = reg.fetch("p", "demo/path", params = null, inline = false)
        val ok = outcome as DataProductRegistry.Outcome.Ok
        assertEquals(written.absolutePath, ok.result.path)
        assertNull(ok.result.payload)
        assertEquals(2, ok.result.schemaVersion)
      }

      test("fetch path transport upgrades to inline when requested") {
        val reg = PathRegistry(tempFolder)
        writeFile(tempFolder, "p", "payload.json", "{\"k\":1}")
        val outcome = reg.fetch("p", "demo/path", params = null, inline = true)
        val ok = outcome as DataProductRegistry.Outcome.Ok
        assertNull(ok.result.path)
        val obj = ok.result.payload as JsonObject
        assertEquals(JsonPrimitive(1), obj["k"])
      }

      test("fetch inline transport reads payload regardless of inline flag") {
        val reg = InlineRegistry(tempFolder)
        writeFile(tempFolder, "p", "payload.json", "{\"k\":\"v\"}")
        val outcome = reg.fetch("p", "demo/inline", params = null, inline = false)
        val ok = outcome as DataProductRegistry.Outcome.Ok
        assertEquals(JsonPrimitive("v"), (ok.result.payload as JsonObject)["k"])
      }

      test("fetch inline returns fetch failed on parse error") {
        val reg = InlineRegistry(tempFolder)
        writeFile(tempFolder, "p", "payload.json", "not json")
        val outcome = reg.fetch("p", "demo/inline", params = null, inline = true)
        assertTrue(outcome is DataProductRegistry.Outcome.FetchFailed)
      }

      test("fetch force rerenders existing file for rerender kind") {
        val reg = RerenderRegistry(tempFolder)
        writeFile(tempFolder, "p", "rerender.json", "{\"stale\":true}")
        // File exists, but `force` on a requiresRerender kind must re-render (serve the fresh
        // artefact).
        val outcome = reg.fetch("p", "demo/rerender", params = forceParams, inline = false)
        assertEquals(DataProductRegistry.Outcome.RequiresRerender(mode = "demo"), outcome)
      }

      test("fetch without force serves existing rerender file") {
        val reg = RerenderRegistry(tempFolder)
        val written = writeFile(tempFolder, "p", "rerender.json", "{\"k\":1}")
        val outcome = reg.fetch("p", "demo/rerender", params = null, inline = false)
        assertEquals(written.absolutePath, (outcome as DataProductRegistry.Outcome.Ok).result.path)
      }

      test("fetch force is noop for non rerender kind") {
        val reg = PathRegistry(tempFolder)
        val written = writeFile(tempFolder, "p", "payload.json", "{\"k\":1}")
        // A non-rerender kind has no RequiresRerender outcome; honouring `force` would wrongly hide
        // the
        // existing file, so it must still serve it.
        val outcome = reg.fetch("p", "demo/path", params = forceParams, inline = false)
        assertEquals(written.absolutePath, (outcome as DataProductRegistry.Outcome.Ok).result.path)
      }

      test("fetch uses missing outcome override for requires rerender kinds") {
        val reg = RerenderRegistry(tempFolder)
        val outcome = reg.fetch("p", "demo/rerender", params = null, inline = false)
        val req = outcome as DataProductRegistry.Outcome.RequiresRerender
        assertEquals("demo", req.mode)
      }

      test("attachments for returns path for path transport") {
        val reg = PathRegistry(tempFolder)
        val written = writeFile(tempFolder, "p", "payload.json", "{}")
        val attachments = reg.attachmentsFor("p", setOf("demo/path"))
        assertEquals(1, attachments.size)
        assertEquals(written.absolutePath, attachments[0].path)
        assertNull(attachments[0].payload)
      }

      test("attachments for returns payload for inline transport") {
        val reg = InlineRegistry(tempFolder)
        writeFile(tempFolder, "p", "payload.json", "{\"k\":1}")
        val attachments = reg.attachmentsFor("p", setOf("demo/inline"))
        assertEquals(1, attachments.size)
        assertNull(attachments[0].path)
        assertNotNull(attachments[0].payload)
      }

      test("attachments for skips kinds not in capabilities") {
        val reg = PathRegistry(tempFolder)
        writeFile(tempFolder, "p", "payload.json", "{}")
        val attachments = reg.attachmentsFor("p", setOf("demo/path", "other/kind"))
        assertEquals(1, attachments.size)
        assertEquals("demo/path", attachments[0].kind)
      }

      test("attachments for skips missing files") {
        val reg = PathRegistry(tempFolder)
        val attachments = reg.attachmentsFor("p", setOf("demo/path"))
        assertTrue(attachments.isEmpty())
      }

      test("extras hook is invoked for both path and inline") {
        val reg = ExtrasRegistry(tempFolder)
        writeFile(tempFolder, "p", "manifest.json", "{}")
        val attachments = reg.attachmentsFor("p", setOf("demo/extras"))
        assertEquals(1, attachments.size)
        val extras = attachments[0].extras
        assertNotNull(extras)
        assertEquals("p", extras!!.single().path)
      }

      test("is known uses capabilities table") {
        val reg = PathRegistry(tempFolder)
        assertTrue(reg.isKnown("demo/path"))
        assertTrue(!reg.isKnown("nope"))
      }

      test("fetch path returns path when inline upgrade disallowed") {
        val reg = BinaryPathRegistry(tempFolder)
        val written = writeFile(tempFolder, "p", "payload.png", "not json — these are PNG bytes")
        val outcome = reg.fetch("p", "demo/binary", params = null, inline = true)
        val ok = outcome as DataProductRegistry.Outcome.Ok
        // The disabled upgrade keeps the response on the path branch — without it the JSON parse
        // of binary bytes would explode and we'd return FetchFailed.
        assertEquals(written.absolutePath, ok.result.path)
        assertNull(ok.result.payload)
      }
    }
}

private class PathRegistry(rootDir: File) :
  FileBackedDataProductRegistry(
    capabilities =
      listOf(
        DataProductCapability(
          kind = "demo/path",
          schemaVersion = 2,
          transport = DataProductTransport.PATH,
          attachable = true,
          fetchable = true,
          requiresRerender = false,
        ),
      ),
  ) {
  private val root = rootDir

  override fun fileFor(previewId: String, kind: String): File? =
    if (kind == "demo/path") root.resolve(previewId).resolve("payload.json") else null
}

private class InlineRegistry(rootDir: File) :
  FileBackedDataProductRegistry(
    capabilities =
      listOf(
        DataProductCapability(
          kind = "demo/inline",
          schemaVersion = 1,
          transport = DataProductTransport.INLINE,
          attachable = true,
          fetchable = true,
          requiresRerender = false,
        ),
      ),
  ) {
  private val root = rootDir

  override fun fileFor(previewId: String, kind: String): File? =
    if (kind == "demo/inline") root.resolve(previewId).resolve("payload.json") else null
}

private class RerenderRegistry(rootDir: File) :
  FileBackedDataProductRegistry(
    capabilities =
      listOf(
        DataProductCapability(
          kind = "demo/rerender",
          schemaVersion = 1,
          transport = DataProductTransport.PATH,
          attachable = true,
          fetchable = true,
          requiresRerender = true,
        ),
      ),
  ) {
  private val root = rootDir

  override fun fileFor(previewId: String, kind: String): File? =
    root.resolve(previewId).resolve("rerender.json")

  override fun missingOutcome(previewId: String, kind: String) =
    DataProductRegistry.Outcome.RequiresRerender(mode = "demo")
}

private class ExtrasRegistry(rootDir: File) :
  FileBackedDataProductRegistry(
    capabilities =
      listOf(
        DataProductCapability(
          kind = "demo/extras",
          schemaVersion = 1,
          transport = DataProductTransport.INLINE,
          attachable = true,
          fetchable = true,
          requiresRerender = false,
        ),
      ),
  ) {
  private val root = rootDir

  override fun fileFor(previewId: String, kind: String): File? =
    root.resolve(previewId).resolve("manifest.json")

  override fun extras(
    previewId: String,
    kind: String,
    payload: JsonElement?,
  ): List<DataProductExtra>? =
    listOf(DataProductExtra(name = "extra-of", path = previewId, mediaType = "text/plain"))
}

private class BinaryPathRegistry(rootDir: File) :
  FileBackedDataProductRegistry(
    capabilities =
      listOf(
        DataProductCapability(
          kind = "demo/binary",
          schemaVersion = 1,
          transport = DataProductTransport.PATH,
          attachable = true,
          fetchable = true,
          requiresRerender = false,
        ),
      ),
  ) {
  private val root = rootDir

  override fun fileFor(previewId: String, kind: String): File? =
    if (kind == "demo/binary") root.resolve(previewId).resolve("payload.png") else null

  override fun allowInlineUpgrade(kind: String): Boolean = false
}

private fun writeFile(dir: File, previewId: String, name: String, contents: String): File {
  val file = dir.resolve(previewId).also { it.mkdirs() }.resolve(name)
  file.writeText(contents)
  return file
}
