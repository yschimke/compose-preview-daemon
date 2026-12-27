package ee.schimke.composeai.daemon

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * Replays a captured document the way a bundle's `.rc` is replayed. The document is one
 * `RemoteText` captured at density 2 in a 400×800dp viewport: its string sits at the document root,
 * which makes the embedded player fill whatever it is given.
 */
@Composable
fun RemoteComposeWrapTextReplay() {
  val bytes = remember {
    checkNotNull(
        RemoteComposeWrapRenderTest::class
          .java
          .getResourceAsStream("/rc-fixtures/wrap-content-text.rc"),
      )
      .use { it.readBytes() }
  }
  RemoteComposeIrReplay().Replay(bytes)
}
