package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Pins the contract that [DaemonVersion.value] resolves to whatever version `daemon/core`'s build
 * baked into `daemon-version.properties`, not the `0.0.0-dev` literal that was the only thing
 * showing up in `[daemon] ready ...` lines on released installs because [DaemonMain] never threaded
 * the version through to [JsonRpcServer].
 */
val DaemonVersionTest by testSuite {
  test("baked value is not the fallback") {
    val v = DaemonVersion.value
    assertNotEquals(
      "0.0.0-dev",
      v,
      "DaemonVersion.value resolved to the fallback — `daemon-version.properties` missing or empty",
    )
    assertTrue(v.isNotBlank(), "expected non-blank version, got '$v'")
  }
}
