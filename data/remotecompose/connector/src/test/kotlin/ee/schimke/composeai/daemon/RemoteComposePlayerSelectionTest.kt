package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RemoteComposePlayerKind
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pins the build-wide player selection every Remote Compose preview falls back to.
 *
 * The default is the load-bearing case: it is what issue #5259 changed, so a silent flip back to
 * the View-backed player would restore an unlabelled `RemoteComposePlayer` on every Remote Compose
 * preview at once.
 */
val RemoteComposePlayerSelectionTest by testSuite {
  test("nothing selected draws with the embedded player") {
    assertEquals(RemoteComposePlayerKind.EMBEDDED, RemoteComposePlayerSelection.DEFAULT)
    assertEquals(RemoteComposePlayerKind.EMBEDDED, RemoteComposePlayerSelection.resolve(null))
    assertEquals(RemoteComposePlayerKind.EMBEDDED, RemoteComposePlayerSelection.resolve(""))
    assertEquals(RemoteComposePlayerKind.EMBEDDED, RemoteComposePlayerSelection.resolve("  "))
  }

  test("the canonical implementation names are accepted") {
    // `androidx-embedded` says which codebase draws; `cmp-android` does not, and actively misleads
    // — it names the vendored AndroidX embedded player, not the CMP player (`rc-player-compose`),
    // whose lane is `cmp-wasm`/`rcplayer-wasm`. Both spellings resolve, forever.
    assertEquals(
      RemoteComposePlayerKind.EMBEDDED,
      RemoteComposePlayerSelection.fromWire("androidx-embedded"),
    )
    assertEquals(
      RemoteComposePlayerKind.VIEW,
      RemoteComposePlayerSelection.fromWire("androidx-view"),
    )
    assertEquals(
      RemoteComposePlayerKind.EMBEDDED,
      RemoteComposePlayerSelection.fromWire(" AndroidX-Embedded "),
    )
  }

  for (lane in
    listOf(
      "rcplayer-wasm",
      "cmp-wasm",
      "camaelon-js",
      "js",
      "androidx-embedded-jvm",
      "cmp-jvm",
    )) {
    test("the viewer-only lanes stay unaccepted under their new names too: $lane") {
      assertNull(RemoteComposePlayerSelection.fromWire(lane), lane)
    }
  }

  test("every spelling the pipeline uses for these two players is accepted") {
    // The canonical id and the daemon player-kind spelling for each, plus `java` / `view`, which
    // are on the wire in published links — a value copied from any of them must select what it
    // looks like it selects.
    for (cmp in listOf("androidx-embedded", "embedded", "AndroidX-Embedded", " Embedded ")) {
      assertEquals(
        RemoteComposePlayerKind.EMBEDDED,
        RemoteComposePlayerSelection.fromWire(cmp),
        "'$cmp' should select the embedded player",
      )
    }
    for (view in listOf("androidx-view", "view", "java", "JAVA", " View ")) {
      assertEquals(
        RemoteComposePlayerKind.VIEW,
        RemoteComposePlayerSelection.fromWire(view),
        "'$view' should select the view player",
      )
    }
  }

  for (name in listOf("cmp-android", "cmp", "CMP-Android")) {
    test("cmp-android names the CMP player, so it selects no capture player: $name") {
      assertNull(RemoteComposePlayerSelection.fromWire(name), name)
    }
  }

  test("the viewer-only lanes are not render-time players") {
    // `js` and `cmp-wasm` replay in the browser; `cmp-jvm` renders in its own subprocess. None of
    // them is something this property can hand a Robolectric render, so they name no player rather
    // than quietly resolving to one.
    for (lane in listOf("js", "cmp-wasm", "cmp-jvm")) {
      assertNull(RemoteComposePlayerSelection.fromWire(lane), lane)
      assertEquals(RemoteComposePlayerSelection.DEFAULT, RemoteComposePlayerSelection.resolve(lane))
    }
    assertNull(RemoteComposePlayerSelection.fromWire("nonsense"))
  }

  test("the property is the shared one the Gradle plugin forwards") {
    // `:wear-preview-runtime` cannot depend on this module and spells the same literal in
    // `WearWidgetPreviewPlayer.PROPERTY`, pinned by its own test: one
    // `-PcomposePreview.rcPlayer=view` has to move widget previews and ordinary Remote Compose
    // previews together.
    assertEquals("composeai.render.rcPlayer", RemoteComposePlayerSelection.PROPERTY)
  }
}
