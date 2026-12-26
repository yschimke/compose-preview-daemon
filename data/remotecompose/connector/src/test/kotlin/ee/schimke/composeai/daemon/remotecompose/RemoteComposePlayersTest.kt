package ee.schimke.composeai.daemon.remotecompose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RemoteComposePlayerKind
import ee.schimke.composeai.daemon.remotecompose.androidx.capture.AndroidxRemoteCapture
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The player seam against the Remote Compose line this module is built with.
 *
 * The linkage cases are the build-time half of the runtime check: a dependency bump that moves an
 * API a backend or the capture calls fails here, naming the reference, instead of reaching a
 * consumer as a refused render. `classes > 0` keeps them honest — a check that found nothing to
 * read would pass vacuously, which is what a package rename would otherwise do silently.
 */
val RemoteComposePlayersTest by testSuite {
  for (kind in RemoteComposePlayerKind.entries) {
    test("every built-in player links against the line this module builds with: $kind") {
      val report = RemoteComposePlayers.linkage(kind)
      assertTrue(report.classes > 0, "$kind read no classes")
      assertTrue(report.references > 0, "$kind made no library references")
      assertTrue(report.isLinked, "$kind: $report")
    }
  }

  test("the CMP player links against the line this module builds with") {
    val backend = checkNotNull(RemoteComposePlayers.forId("cmp-android"))
    val report = RemoteComposePlayers.linkage(backend)
    assertTrue(report.classes > 0, "cmp-android read no classes")
    assertTrue(report.references > 0, "cmp-android made no library references")
    assertTrue(report.isLinked, "cmp-android: $report")
  }

  test("the capture links against the line this module builds with") {
    val report = AndroidxRemoteCapture.linkage
    assertTrue(report.classes > 0, "capture read no classes")
    assertTrue(report.isLinked, "capture: $report")
  }

  test("each built-in answers to its canonical name and every historical spelling") {
    val expected =
      mapOf(
        "androidx-embedded" to listOf("androidx-embedded", "embedded"),
        "androidx-view" to listOf("androidx-view", "java", "view", "  VIEW "),
        "cmp-android" to listOf("cmp-android", "CMP-Android"),
      )
    for ((id, names) in expected) {
      for (name in names) assertEquals(id, RemoteComposePlayers.forId(name)?.id, name)
    }
    // The bare `cmp` used to be the embedded player's short name; it is ambiguous now (three hosts
    // run the CMP player), so it names nothing.
    assertNull(RemoteComposePlayers.forId("cmp"))
    assertNull(RemoteComposePlayers.forId("cmp-wasm"))
  }

  test("a capture records the player by its canonical id") {
    assertEquals(
      "androidx-embedded",
      RemoteComposePlayers.forKind(RemoteComposePlayerKind.EMBEDDED).capturePlayerName,
    )
    assertEquals(
      "androidx-view",
      RemoteComposePlayers.forKind(RemoteComposePlayerKind.VIEW).capturePlayerName,
    )
  }
}
