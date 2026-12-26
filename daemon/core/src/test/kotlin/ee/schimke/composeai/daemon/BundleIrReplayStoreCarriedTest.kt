package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RemoteComposeOverride
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val BundleIrReplayStoreCarriedTest by testSuite {
  test("a carried document decodes to a remote compose entry") {
    val entry = BundleIrReplayStore.carried(override("AQIDBA=="))!!
    assertEquals(BundleIrReplayStore.FORMAT_REMOTECOMPOSE, entry.format)
    assertContentEquals(byteArrayOf(1, 2, 3, 4), entry.bytes)
    assertNull(entry.resourcesBytes)
  }

  test("no override or no document carries nothing") {
    assertNull(BundleIrReplayStore.carried(null))
    assertNull(BundleIrReplayStore.carried(override(null)))
  }

  test("malformed base64 fails rather than falling back to the previews own document") {
    assertFailsWith<IllegalArgumentException> {
      BundleIrReplayStore.carried(override("not*b64"))
    }
  }
}

private fun override(documentBase64: String?) =
  RemoteComposeOverride.Builder().also { it.documentBase64 = documentBase64 }.build()
