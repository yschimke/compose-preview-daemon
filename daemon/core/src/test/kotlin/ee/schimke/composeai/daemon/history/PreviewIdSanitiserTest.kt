package ee.schimke.composeai.daemon.history

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse

val PreviewIdSanitiserTest by testSuite {
  test("keeps letters digits dot underscore and dash") {
    assertEquals("com.example_Preview-1", PreviewIdSanitiser.sanitise("com.example_Preview-1"))
    assertEquals("Ångström.预览-1", PreviewIdSanitiser.sanitise("Ångström.预览-1"))
  }

  test("replaces path separators whitespace and shell punctuation") {
    val sanitised = PreviewIdSanitiser.sanitise("../com example/Card:primary?state=on")

    assertEquals(".._com_example_Card_primary_state_on", sanitised)
    assertFalse(sanitised.contains('/'), "sanitised ids must not contain path separators")
  }

  test("empty preview id has stable directory name") {
    assertEquals("_", PreviewIdSanitiser.sanitise(""))
  }
}
