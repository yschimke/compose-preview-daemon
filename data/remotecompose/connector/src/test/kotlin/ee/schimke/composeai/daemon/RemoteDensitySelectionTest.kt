package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pins the build-wide capture-density selection every Remote Compose capture falls back to.
 *
 * The default is the load-bearing case, and it points the *opposite* way to its `rcPlayer`
 * neighbour: flipping it to HOST rewrites the bytes of every captured document in every consuming
 * build and turns the replay density into a correctness input, so it stays opt-in until a catalog
 * re-bakes deliberately. A silent flip would move geometry on catalogs nobody touched.
 */
val RemoteDensitySelectionTest by testSuite {
  test("nothing selected captures against the fixed density") {
    assertEquals(RemoteCaptureDensity.FIXED, RemoteDensitySelection.DEFAULT)
    assertEquals(RemoteCaptureDensity.FIXED, RemoteDensitySelection.resolve(null))
    assertEquals(RemoteCaptureDensity.FIXED, RemoteDensitySelection.resolve(""))
    assertEquals(RemoteCaptureDensity.FIXED, RemoteDensitySelection.resolve("  "))
  }

  for (host in listOf("host", "deferred", "variable", "HOST", " Host ")) {
    test("host is opt-in and reachable by every spelling: $host") {
      assertEquals(RemoteCaptureDensity.HOST, RemoteDensitySelection.fromWire(host), host)
    }
  }

  for (fixed in listOf("fixed", "capture", "literal", "baked", "FIXED", " Baked ")) {
    test(
      "fixed is nameable explicitly, so a build can pin the default rather than inherit it: $fixed",
    ) {
      assertEquals(RemoteCaptureDensity.FIXED, RemoteDensitySelection.fromWire(fixed), fixed)
    }
  }

  test("an unrecognised value names nothing and falls back rather than throwing") {
    // `fromWire` reports "named nothing" so `resolve` can tell a typo from an unset property and
    // warn about the first; a render must not die over a capture setting either way.
    assertNull(RemoteDensitySelection.fromWire("hsot"))
    assertNull(RemoteDensitySelection.fromWire("2.0"))
    assertEquals(RemoteCaptureDensity.FIXED, RemoteDensitySelection.resolve("hsot"))
  }

  test("the property name matches what the Gradle plugin forwards") {
    // `composeAiRcDensity` puts the value on the render / daemon JVM under this exact key. The two
    // spellings live in different modules and nothing links them, so pin it here — a rename on
    // either side silently stops the opt-in reaching the JVM that captures, which surfaces only as
    // a `?fontScale=` that quietly does nothing.
    assertEquals("composeai.render.rcDensity", RemoteDensitySelection.PROPERTY)
  }
}
