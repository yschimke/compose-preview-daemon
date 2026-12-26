package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val PseudolocalePreviewOverrideExtensionDesktopTest by testSuite {
  testFixture {
    object {
      val extension = PseudolocalePreviewOverrideExtensionDesktop()
    }
  }
    .asContextForEach {
      test("plan returns null for non-pseudo locales") {
        assertNull(extension.plan(PreviewOverrides(localeTag = "en-US")))
        assertNull(extension.plan(PreviewOverrides(localeTag = null)))
      }

      test("plan returns extension for both pseudolocales") {
        val accent = extension.plan(PreviewOverrides(localeTag = "en-XA"))
        val bidi = extension.plan(PreviewOverrides(localeTag = "ar-XB"))
        assertNotNull(accent)
        assertNotNull(bidi)
        assertEquals(PseudolocaleOverrideExtensionDesktop.ID, accent!!.id)
        assertEquals(PseudolocaleOverrideExtensionDesktop.ID, bidi!!.id)
      }
    }
}
