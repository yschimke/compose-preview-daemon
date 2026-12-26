package ee.schimke.composeai.daemon.remotecompose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RemoteComposePlayerKind
import ee.schimke.composeai.data.remotecompose.RemoteComposeLinkageReport
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail

/**
 * The build-wide player's fallback (compose-preview-daemon#341): an unpinned build whose default,
 * the embedded player, cannot link draws with the view player; a pinned one is refused by name.
 */
val RemoteComposeDefaultPlayerTest by testSuite {
  testFixture {
    object {
      val view = RemoteComposePlayers.forKind(RemoteComposePlayerKind.VIEW)

      val unlinked =
        RemoteComposeLinkageException(
          "Remote Compose player 'androidx-embedded'",
          RemoteComposeLinkageReport(
            1,
            1,
            listOf("ee/schimke/composeai/rcembedded/RcPlayerKt (class not found)"),
          ),
        )

      fun load(kind: RemoteComposePlayerKind): RemoteComposePlayerBackend =
        if (kind == RemoteComposePlayerKind.EMBEDDED) throw unlinked else view
    }
  }
    .asContextForEach {
      test("an unpinned default that cannot link falls back to the view player, and says so") {
        var reported: Pair<RemoteComposePlayerKind, RemoteComposePlayerKind>? = null
        val backend =
          RemoteComposePlayers.chooseDefault(
            RemoteComposePlayerKind.EMBEDDED,
            pinned = false,
            ::load,
          ) { kind, fallback, _ ->
            reported = kind to fallback
          }
        assertSame(view, backend)
        assertEquals(RemoteComposePlayerKind.EMBEDDED to RemoteComposePlayerKind.VIEW, reported)
      }

      test("a pinned player that cannot link is refused, never swapped") {
        try {
          RemoteComposePlayers.chooseDefault(
            RemoteComposePlayerKind.EMBEDDED,
            pinned = true,
            ::load,
          ) { _, _, _ ->
            fail("a pinned player must not fall back")
          }
          fail("expected the linkage refusal")
        } catch (e: RemoteComposeLinkageException) {
          assertSame(unlinked, e)
        }
      }

      test("a default that links is used as is") {
        var reported: RemoteComposePlayerKind? = null
        val backend =
          RemoteComposePlayers.chooseDefault(
            RemoteComposePlayerKind.VIEW,
            pinned = false,
            ::load,
          ) { kind, _, _ ->
            reported = kind
          }
        assertSame(view, backend)
        assertNull(reported)
      }

      test("when the fallback cannot link either, the default's own refusal is what surfaces") {
        try {
          RemoteComposePlayers.chooseDefault(
            RemoteComposePlayerKind.EMBEDDED,
            pinned = false,
            {
              throw if (it == RemoteComposePlayerKind.EMBEDDED) unlinked
              else NoClassDefFoundError("view")
            },
          ) { _, _, _ ->
            fail("nothing was drawn with the fallback")
          }
          fail("expected the linkage refusal")
        } catch (e: RemoteComposeLinkageException) {
          assertSame(unlinked, e)
        }
      }
    }
}
