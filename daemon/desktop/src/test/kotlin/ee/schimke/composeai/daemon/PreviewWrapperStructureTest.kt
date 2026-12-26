package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertTrue

val PreviewWrapperStructureTest by testSuite {
  test("upstream Remote Compose wrapper is structural without connector discovery") {
    assertTrue(
      isStructuralWrapperFqn("androidx.compose.remote.tooling.preview.RemotePreviewWrapper"),
    )
  }
}
