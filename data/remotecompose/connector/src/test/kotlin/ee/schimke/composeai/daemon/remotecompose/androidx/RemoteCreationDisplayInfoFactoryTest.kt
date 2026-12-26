@file:Suppress("RestrictedApiAndroidX")

package ee.schimke.composeai.daemon.remotecompose.androidx

import androidx.compose.remote.creation.compose.capture.RemoteCreationDisplayInfo
import androidx.compose.remote.creation.compose.capture.RemoteDensityBehavior
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.remotecompose.androidx.capture.remoteCreationDisplayInfo
import kotlin.test.assertEquals

/**
 * [remoteCreationDisplayInfo] resolves the `RemoteCreationDisplayInfo(...)` factory reflectively,
 * because alpha25 made `RemoteDensityBehavior` a value class and so renamed and re-typed it. This
 * pins that, on the line this module builds with, it builds the same value as the direct call with
 * `densityBehavior = Legacy` that the capture used to make.
 */
val RemoteCreationDisplayInfoFactoryTest by testSuite {
  test("builds the Legacy display info a direct call builds") {
    assertEquals(
      RemoteCreationDisplayInfo(
        400,
        800,
        320,
        1.3f,
        densityBehavior = RemoteDensityBehavior.Legacy,
      ),
      remoteCreationDisplayInfo(400, 800, 320, 1.3f),
    )
  }
}
