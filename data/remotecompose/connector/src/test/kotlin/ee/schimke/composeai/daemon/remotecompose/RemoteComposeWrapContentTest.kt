@file:Suppress("RestrictedApiAndroidX")

package ee.schimke.composeai.daemon.remotecompose

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.remote.creation.compose.layout.RemoteBox
import androidx.compose.remote.creation.compose.layout.RemoteComposable
import androidx.compose.remote.creation.compose.layout.RemoteText
import androidx.compose.remote.creation.compose.modifier.RemoteModifier
import androidx.compose.remote.creation.compose.modifier.background
import androidx.compose.remote.creation.compose.modifier.fillMaxSize
import androidx.compose.remote.creation.compose.modifier.fillMaxWidth
import androidx.compose.remote.creation.compose.modifier.height
import androidx.compose.remote.creation.compose.modifier.size
import androidx.compose.remote.creation.compose.state.rc
import androidx.compose.remote.creation.compose.state.rdp
import androidx.compose.remote.creation.compose.state.rs
import androidx.compose.remote.creation.profile.RcPlatformProfiles
import androidx.compose.remote.tooling.preview.RemoteDocumentPreview
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import ee.schimke.composeai.daemon.RemoteDensitySelection
import ee.schimke.composeai.daemon.ShadowRemoteDocumentPreview
import ee.schimke.composeai.daemon.remotecompose.androidx.capture.captureAndroidxRemoteDocument
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What every player reports as its size for the constraints a render host derives from `@Preview`
 * (compose-preview-daemon#342): loose on an axis the annotation leaves unset, tight on one that
 * `device`, `widthDp` or `heightDp` fixes. The window is the host's 400×800dp wrap sandbox.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
  sdk = [35],
  qualifiers = "w400dp-h800dp-420dpi",
  shadows = [ShadowRemoteDocumentPreview::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RemoteComposeWrapContentTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun `a component wraps to its own size`() {
    val document = capture {
      RemoteBox(modifier = RemoteModifier.size(100.rdp, 50.rdp).background(Color.Red.rc))
    }
    assertPlayers(IntSize(263, 131), document, wrap)
  }

  @Test
  fun `text wraps, although its string makes the embedded player fill`() {
    val sizes = playerSizes(capture { RemoteText("Hello".rs) }, wrap)
    for ((player, size) in sizes) {
      assertTrue("$player reported $size", size.width in 20..200 && size.height in 20..80)
    }
  }

  @Test
  fun `every component at the root fits, not only the first`() {
    val document = capture {
      RemoteText("Hi".rs)
      RemoteBox(modifier = RemoteModifier.size(100.rdp, 50.rdp).background(Color.Red.rc))
    }
    assertPlayers(IntSize(263, 131), document, wrap)
  }

  @Test
  fun `content that fills an axis is capped at the viewport`() {
    val document = capture {
      RemoteBox(modifier = RemoteModifier.fillMaxWidth().height(50.rdp).background(Color.Red.rc))
    }
    assertPlayers(IntSize(1050, 131), document, wrap)
  }

  @Test
  fun `content that fills both axes keeps the viewport`() {
    val document = capture {
      RemoteBox(modifier = RemoteModifier.fillMaxSize().background(Color.Red.rc))
    }
    assertPlayers(IntSize(1050, 2100), document, wrap)
  }

  @Test
  fun `a size the annotation fixes is kept`() {
    val document = capture { RemoteText("Hello".rs) }
    assertPlayers(IntSize(600, 400), document, { Constraints.fixed(600, 400) })
  }

  @Test
  fun `fixing only the width still wraps the height`() {
    val sizes =
      playerSizes(
        capture { RemoteText("Hello".rs) },
        { it.copy(minWidth = 600, maxWidth = 600, minHeight = 0) },
      )
    for ((player, size) in sizes) {
      assertEquals("$player width", 600, size.width)
      assertTrue("$player reported $size", size.height in 20..80)
    }
  }

  @Test
  fun `a caller's own fillMaxSize is honoured`() {
    val document = capture { RemoteText("Hello".rs) }
    assertPlayers(IntSize(1050, 2100), document, wrap, Modifier.fillMaxSize())
  }

  @Test
  fun `RemoteDocumentPreview wraps too`() {
    val bytes = capture {
      RemoteBox(modifier = RemoteModifier.size(100.rdp, 50.rdp).background(Color.Red.rc))
    }
    var size = IntSize.Zero
    rule.setContent { Measured(wrap, { size = it }) { RemoteDocumentPreview(bytes) } }
    rule.waitForIdle()
    assertEquals(IntSize(263, 131), size)
  }

  private val wrap: (Constraints) -> Constraints = { it.copy(minWidth = 0, minHeight = 0) }

  private fun assertPlayers(
    expected: IntSize,
    document: ByteArray,
    constraints: (Constraints) -> Constraints,
    modifier: Modifier = Modifier,
  ) = assertEquals(PLAYERS.associateWith { expected }, playerSizes(document, constraints, modifier))

  private fun playerSizes(
    document: ByteArray,
    constraints: (Constraints) -> Constraints,
    modifier: Modifier = Modifier,
  ): Map<String, IntSize> {
    val sizes = mutableMapOf<String, IntSize>()
    rule.setContent {
      Box(Modifier.fillMaxSize()) {
        for (id in PLAYERS) {
          Measured(constraints, { sizes[id] = it }) {
            checkNotNull(RemoteComposePlayers.forId(id))
              .Play(RemoteComposeDocumentSource(document), emptyMap(), modifier)
          }
        }
      }
    }
    rule.waitForIdle()
    return sizes
  }

  @Composable
  private fun Measured(
    constraints: (Constraints) -> Constraints,
    onSize: (IntSize) -> Unit,
    content: @Composable () -> Unit,
  ) {
    Box(
      Modifier.layout { measurable, incoming ->
        val placeable = measurable.measure(constraints(incoming))
        onSize(IntSize(placeable.width, placeable.height))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
      },
      propagateMinConstraints = true,
    ) {
      content()
    }
  }

  private fun capture(content: @Composable @RemoteComposable () -> Unit): ByteArray = runBlocking {
    val metrics = rule.activity.resources.displayMetrics
    captureAndroidxRemoteDocument(
      rule.activity,
      metrics.widthPixels,
      metrics.heightPixels,
      metrics.densityDpi,
      1f,
      RemoteDensitySelection.configured,
      RcPlatformProfiles.ANDROIDX,
      content,
    )
  }

  private companion object {
    val PLAYERS = listOf("androidx-embedded", "androidx-view", "cmp-android")
  }
}
