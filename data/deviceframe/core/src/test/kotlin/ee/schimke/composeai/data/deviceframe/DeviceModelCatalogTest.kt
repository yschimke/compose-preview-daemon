package ee.schimke.composeai.data.deviceframe

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

val DeviceModelCatalogTest by testSuite {
  test("lookup by id") {
    assertSame(DeviceModelCatalog.IPHONE, DeviceModelCatalog.byId("iphone"))
    assertNull(DeviceModelCatalog.byId("nope"))
  }

  test("ids are unique") {
    val ids = DeviceModelCatalog.ALL.map { it.id }
    assertEquals(ids.size, ids.toSet().size)
  }

  for (spec in DeviceModelCatalog.ALL) {
    test("every model is an https glb url: ${spec.id}") {
      assertTrue(spec.url.startsWith("https://"), spec.url)
      assertTrue(spec.url.endsWith(".glb"), spec.url)
    }
  }

  for (spec in DeviceModelCatalog.ALL) {
    test("every model carries attribution and license: ${spec.id}") {
      assertTrue(spec.attribution.isNotBlank(), spec.id)
      assertTrue(spec.license.isNotBlank(), spec.id)
    }
  }

  test("iphone attribution credits author and license") {
    // CC BY-NC-SA requires crediting the author and naming the licence on any rendered output.
    assertEquals("CC-BY-NC-SA-4.0", DeviceModelCatalog.IPHONE.license)
    assertTrue(DeviceModelCatalog.IPHONE.attribution.contains("OneSteven"))
    assertTrue(DeviceModelCatalog.IPHONE.attribution.contains("CC BY-NC-SA 4.0"))
  }
}
