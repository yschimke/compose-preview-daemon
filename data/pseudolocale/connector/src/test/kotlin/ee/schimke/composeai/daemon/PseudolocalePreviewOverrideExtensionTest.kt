package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val PseudolocalePreviewOverrideExtensionTest by testSuite {
  testFixture {
    object {
      val extension = PseudolocalePreviewOverrideExtension()
    }
  }
    .asContextForEach {
      test("plan returns null for non-pseudo locales") {
        assertNull(extension.plan(PreviewOverrides(localeTag = "en-US")))
        assertNull(extension.plan(PreviewOverrides(localeTag = "fr")))
        assertNull(extension.plan(PreviewOverrides(localeTag = null)))
      }

      test("plan returns extension for accent pseudolocale") {
        val planned = extension.plan(PreviewOverrides(localeTag = "en-XA"))
        assertNotNull(planned)
        assertEquals(PseudolocaleOverrideExtension.ID, planned!!.id)
      }

      test("plan returns extension for bidi pseudolocale") {
        val planned = extension.plan(PreviewOverrides(localeTag = "ar-XB"))
        assertNotNull(planned)
        assertEquals(PseudolocaleOverrideExtension.ID, planned!!.id)
      }

      test("plan accepts underscore form") {
        assertNotNull(extension.plan(PreviewOverrides(localeTag = "en_XA")))
        assertNotNull(extension.plan(PreviewOverrides(localeTag = "ar_XB")))
      }
    }
}
