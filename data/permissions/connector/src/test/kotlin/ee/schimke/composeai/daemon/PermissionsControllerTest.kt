package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.PermissionGrantStateOverride
import ee.schimke.composeai.daemon.protocol.PermissionsOverride
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * State-only checks for [PermissionsController]. The Robolectric grant-sync path is exercised by
 * `:daemon:android`'s in-sandbox tests where `ShadowApplication` actually exists; here we cover the
 * snapshot-state behaviour the around-composable + data-product registry rely on.
 */
val PermissionsControllerTest by testSuite {
  testFixture {
    object {
      fun tearDown() = PermissionsController.resetForNewSession()
    }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("controller starts with empty grant map and queried list") {
        PermissionsController.resetForNewSession()
        assertTrue(PermissionsController.grants.value.isEmpty())
        assertTrue(PermissionsController.queried.value.isEmpty())
      }

      test("set replaces the grant map") {
        PermissionsController.set(
          PermissionsOverride(
            grants = mapOf("android.permission.CAMERA" to PermissionGrantStateOverride.GRANTED),
          ),
        )
        assertEquals(
          PermissionGrantStateOverride.GRANTED,
          PermissionsController.grantFor("android.permission.CAMERA"),
        )

        // A subsequent override that drops CAMERA revokes it — no merge with previous state.
        PermissionsController.set(
          PermissionsOverride(
            grants =
              mapOf("android.permission.RECORD_AUDIO" to PermissionGrantStateOverride.DENIED),
          ),
        )
        assertNull(PermissionsController.grantFor("android.permission.CAMERA"))
        assertEquals(
          PermissionGrantStateOverride.DENIED,
          PermissionsController.grantFor("android.permission.RECORD_AUDIO"),
        )
      }

      test("set with null clears the override") {
        PermissionsController.set(
          PermissionsOverride(
            grants = mapOf("android.permission.CAMERA" to PermissionGrantStateOverride.GRANTED),
          ),
        )
        PermissionsController.set(null)
        assertTrue(PermissionsController.grants.value.isEmpty())
      }

      test("recordQuery preserves insertion order and de-duplicates") {
        PermissionsController.recordQuery("android.permission.CAMERA")
        PermissionsController.recordQuery("android.permission.RECORD_AUDIO")
        PermissionsController.recordQuery("android.permission.CAMERA") // duplicate

        assertEquals(
          listOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO"),
          PermissionsController.queried.value,
        )
      }

      test("addChangeListener fires on every set transition") {
        var fires = 0
        val unregister = PermissionsController.addChangeListener { fires += 1 }
        try {
          PermissionsController.set(
            PermissionsOverride(
              grants = mapOf("android.permission.CAMERA" to PermissionGrantStateOverride.GRANTED),
            ),
          )
          PermissionsController.set(null)
          assertEquals(2, fires)
        } finally {
          unregister()
        }
      }

      test("resetForNewSession drops grants and queried") {
        PermissionsController.set(
          PermissionsOverride(
            grants = mapOf("android.permission.CAMERA" to PermissionGrantStateOverride.GRANTED),
          ),
        )
        PermissionsController.recordQuery("android.permission.CAMERA")
        PermissionsController.resetForNewSession()
        assertTrue(PermissionsController.grants.value.isEmpty())
        assertTrue(PermissionsController.queried.value.isEmpty())
      }
    }
}
