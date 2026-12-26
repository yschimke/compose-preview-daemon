package ee.schimke.composeai.data.deviceframe

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

val DeviceArtCatalogTest by testSuite {
  for (device in
    listOf(
      "id:wearos_small_round",
      "id:wearos_large_round",
      "spec:width=227dp,height=227dp,isround=true",
      "wear",
    )) {
    test("round wear devices resolve to round frame: $device") {
      assertSame(DeviceArtCatalog.WEAR_ROUND, DeviceArtCatalog.forDeviceString(device), device)
    }
  }

  test("square wear resolves to square frame") {
    assertSame(DeviceArtCatalog.WEAR_SQUARE, DeviceArtCatalog.forDeviceString("id:wearos_square"))
  }

  for (device in
    listOf("id:pixel_5", "id:medium_phone", "spec:width=411dp,height=914dp", "id:pixel_9")) {
    test("phone and spec devices resolve to phone frame: $device") {
      assertSame(DeviceArtCatalog.PHONE, DeviceArtCatalog.forDeviceString(device), device)
    }
  }

  for (device in
    listOf(
      "id:pixel_tablet",
      "id:tv_1080p",
      "id:automotive_portrait",
      "id:xr_headset_device",
      "id:desktop_large",
    )) {
    test("unframed device classes return null: $device") {
      assertNull(DeviceArtCatalog.forDeviceString(device), device)
    }
  }

  test("null device returns null") {
    assertNull(DeviceArtCatalog.forDeviceString(null))
  }

  test("explicit art id lookup") {
    assertSame(DeviceArtCatalog.WEAR_ROUND, DeviceArtCatalog.byArtId("wear_round"))
    assertSame(DeviceArtCatalog.PHONE, DeviceArtCatalog.byArtId("pixel_5"))
    assertNull(DeviceArtCatalog.byArtId("nope"))
  }

  test("round watch clip is a full circle") {
    // cornerRadius * 2 == screenWidth is the signal the compositor treats as a circular screen.
    assertEquals(
      DeviceArtCatalog.WEAR_ROUND.screenWidth,
      DeviceArtCatalog.WEAR_ROUND.cornerRadius * 2,
    )
  }

  test("every frame declares back layer") {
    assertTrue(DeviceArtCatalog.ALL.all { DeviceArtCatalog.BACK in it.resources })
  }
}
