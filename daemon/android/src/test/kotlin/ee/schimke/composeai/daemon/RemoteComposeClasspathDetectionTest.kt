package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.net.URLClassLoader
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Guards [isRemoteComposeAvailable] against the same regression class
 * [AmbientClasspathDetectionTest] catches for Wear ambient: the `:data-remotecompose-connector`
 * keeps `androidx.compose.remote:*` as `compileOnly`, so the daemon's main runtime classpath
 * doesn't ship the alpha AAR. The host-side classloader probe has to return `false` for that case
 * so DaemonMain skips registering `data/remotecompose` on plain-Android consumers
 * (`:samples:android`) — the Robolectric sandbox classloader for a Remote-Compose-shipping consumer
 * (`:samples:remotecompose`) gets a separate `true` answer when `RobolectricHost`'s lazy engine
 * init asks the question via the sandbox loader. The remote-compose-positive direction is covered
 * end-to-end on `:samples:remotecompose` — exercising it from a unit test would need the alpha AAR
 * on the test classpath (it isn't) or a hand-rolled bytecode stub, neither of which adds meaningful
 * coverage over the integration path.
 */
val RemoteComposeClasspathDetectionTest by testSuite {
  test("returns false when remote compose missing from loader") {
    val emptyLoader = URLClassLoader(emptyArray(), ClassLoader.getSystemClassLoader().parent)
    assertFalse(
      isRemoteComposeAvailable(emptyLoader),
      "HostAction must be reported absent on a classloader that does not ship it",
    )
  }

  test("null loader uses system classpath") {
    // The daemon's test runtime intentionally includes Remote Compose player artifacts, while
    // published consumers only receive them when their own runtime requests them. Keep this test
    // focused on the null-loader contract instead of assuming which optional artifacts happen to
    // be present on the evolving test classpath.
    assertEquals(
      isRemoteComposeAvailable(ClassLoader.getSystemClassLoader()),
      isRemoteComposeAvailable(null),
      "A null loader must delegate Remote Compose detection to the system classloader",
    )
  }

  test("remote content preview is absent when remote compose missing from loader") {
    // Gates the `RemoteContentPreview` instrumentation + shadow in `SandboxHoldingRunner`: a
    // plain-Android consumer must get neither, so its sandbox config is unchanged.
    val emptyLoader = URLClassLoader(emptyArray(), ClassLoader.getSystemClassLoader().parent)
    assertFalse(
      isRemoteContentPreviewAvailable(emptyLoader),
      "RemoteContentPreviewKt must be reported absent on a classloader that does not ship it",
    )
  }

  test("remote content preview requires the rest of remote compose") {
    // The shadow's replacement captures through remote-creation, so the tooling class alone is
    // not enough: whenever HostAction is absent the answer is false, whatever else is present.
    val loader = ClassLoader.getSystemClassLoader()
    if (!isRemoteComposeAvailable(loader)) {
      assertFalse(isRemoteContentPreviewAvailable(loader))
    }
    assertEquals(
      isRemoteContentPreviewAvailable(loader),
      isRemoteContentPreviewAvailable(null),
      "A null loader must delegate RemoteContentPreview detection to the system classloader",
    )
  }
}
