package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val DeviceFrameConfigTest by testSuite {
  test("blank or null device disables feature") {
    assertNull(DeviceFrameConfig.parse(null))
    assertNull(DeviceFrameConfig.parse(""))
    assertNull(DeviceFrameConfig.parse("   "))
  }

  test("auto selection") {
    val settings = DeviceFrameConfig.parse("auto")!!
    assertEquals(DeviceFrameConfig.Selection.Auto, settings.selection)
    assertEquals(DeviceFrameConfig.DEFAULT_BASE_URL, settings.baseUrl)
    assertTrue(settings.includeShadow)
    assertTrue(settings.includeGlare)
  }

  test("auto is case insensitive") {
    assertEquals(DeviceFrameConfig.Selection.Auto, DeviceFrameConfig.parse("AUTO")!!.selection)
  }

  test("forced art id") {
    assertEquals(
      DeviceFrameConfig.Selection.Forced("wear_round"),
      DeviceFrameConfig.parse("wear_round")!!.selection,
    )
  }

  test("base url and cache dir overrides") {
    val settings =
      DeviceFrameConfig.parse("auto", baseUrl = "https://mirror/art", cacheDir = "/tmp/c")
    assertEquals("https://mirror/art", settings!!.baseUrl)
    assertEquals("/tmp/c", settings.cacheDir)
  }

  test("blank overrides fall back to defaults") {
    val settings = DeviceFrameConfig.parse("auto", baseUrl = "  ", cacheDir = "  ")
    assertEquals(DeviceFrameConfig.DEFAULT_BASE_URL, settings!!.baseUrl)
    assertNull(settings.cacheDir)
  }

  test("shadow and glare toggles") {
    val settings = DeviceFrameConfig.parse("pixel_5", shadow = "false", glare = "false")!!
    assertFalse(settings.includeShadow)
    assertFalse(settings.includeGlare)
  }
}
