package ee.schimke.composeai.renderer.xr.client

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val XrCompositeBinaryTest by testSuite {
  test("resolves explicit env binary") {
    val bin = File.createTempFile("xr-composite", "").apply { deleteOnExit() }
    val env = mapOf("XR_COMPOSITE_BIN" to bin.path)
    assertEquals(bin, XrCompositeBinary.resolve(env = env::get))
  }

  test("returns null when nothing resolves") {
    assertNull(XrCompositeBinary.resolve(env = { null }, version = "0.0.0"))
  }

  test("ignores env binary that does not exist") {
    val env = mapOf("XR_COMPOSITE_BIN" to "/no/such/xr-composite")
    assertNull(XrCompositeBinary.resolve(env = env::get))
  }

  test("materials fall back to sibling dir") {
    val dir = kotlin.io.path.createTempDirectory("xr").toFile().apply { deleteOnExit() }
    val bin = File(dir, "xr-composite").apply { createNewFile() }
    val materials = File(dir, "materials").apply { mkdirs() }
    assertEquals(materials, XrCompositeBinary.resolveMaterials(bin, env = { null }))
  }

  test("platform key has os and arch") {
    val key = XrCompositeBinary.currentPlatform()
    assertTrue(key.matches(Regex("(linux|macos|windows)-(x86_64|arm64)")), "unexpected key: $key")
  }
}
