package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import org.robolectric.annotation.Implements

val ShadowAmbientModeManagerImplAnnotationTest by testSuite {
  test("shadow targets the private Wear Compose implementation by name") {
    val annotation = ShadowAmbientModeManagerImpl::class.java.getAnnotation(Implements::class.java)
    assertNotNull(annotation, "ShadowAmbientModeManagerImpl must carry @Implements")
    assertEquals("androidx.wear.compose.foundation.AmbientModeManagerImpl", annotation.className)
    assertFalse(annotation.isInAndroidSdk)
  }
}
