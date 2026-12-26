package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RemoteComposeOverride
import ee.schimke.composeai.daemon.protocol.RemoteComposePlayerKind
import ee.schimke.composeai.daemon.protocol.RemoteNamedValue
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** [HeldRemoteCompose] carries a document's whole override across the sandbox, and nothing else. */
val HeldRemoteComposeTest by testSuite {
  test("a carried document round trips with its player and seeds") {
    val override =
      RemoteComposeOverride.Builder()
        .also {
          it.player = RemoteComposePlayerKind.entries.first()
          it.playerId = "androidx-embedded"
          it.documentBase64 = "AQIDBA=="
          it.namedValues = mapOf("count" to RemoteNamedValue.IntValue(3))
          it.acceptedHostActions = listOf("tap")
        }
        .build()

    assertEquals(override, HeldRemoteCompose.decode(HeldRemoteCompose.encode(override)))
  }

  test("an override without a document does not cross") {
    val override = RemoteComposeOverride.Builder().also { it.playerId = "androidx-view" }.build()

    assertNull(HeldRemoteCompose.encode(override))
    assertNull(HeldRemoteCompose.encode(null))
    assertNull(HeldRemoteCompose.decode(null))
  }
}
