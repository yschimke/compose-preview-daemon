package ee.schimke.composeai.daemon

import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The frame a Remote Compose preview comes out at for each way `@Preview` can size it
 * (compose-preview-daemon#342), through the real render engine.
 */
class RemoteComposeWrapRenderTest {

  @get:Rule val tempFolder: TemporaryFolder = TemporaryFolder()

  @Test
  fun `a remote document is sized by the Preview annotation`() {
    val outputDir = tempFolder.newFolder("renders")
    val restore =
      listOf(RenderEngine.OUTPUT_DIR_PROP, "roborazzi.test.record")
        .associateWith(
          System::getProperty,
        )
    System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
    System.setProperty("roborazzi.test.record", "true")
    val host =
      PreviewManifestRouter(
        PreviewManifest(
          previews =
            listOf(
              entry("unset", PreviewParamsEntry(density = 2f)),
              entry("width", PreviewParamsEntry(widthDp = 300, density = 2f)),
              entry("both", PreviewParamsEntry(widthDp = 300, heightDp = 200, density = 2f)),
              entry("device", PreviewParamsEntry(device = "id:wearos_small_round", density = 2f)),
            ),
        ),
      )
    host.start()
    try {
      val sizes =
        listOf("unset", "width", "both", "device").associateWith { id ->
          host.submit(
            RenderRequest.Render(target = RenderTarget.Preview(previewId = id)),
            timeoutMs = 120_000,
          )
          val image = ImageIO.read(File(outputDir, "$id.png"))
          image.width to image.height
        }
      // `device` and explicit dp fix the frame; an unset axis wraps to the one line of text.
      assertEquals(384 to 384, sizes["device"])
      assertEquals(600 to 400, sizes["both"])
      val (fixedWidth, wrappedHeight) = sizes.getValue("width")
      assertEquals(600, fixedWidth)
      assertTrue("height wraps: $sizes", wrappedHeight in 30..70)
      val (wrappedWidth, sameHeight) = sizes.getValue("unset")
      assertTrue("width wraps: $sizes", wrappedWidth in 300..600)
      assertEquals(wrappedHeight, sameHeight)
    } finally {
      host.shutdown()
      restore.forEach { (key, value) ->
        if (value == null) System.clearProperty(key) else System.setProperty(key, value)
      }
    }
  }

  private fun entry(id: String, params: PreviewParamsEntry) =
    PreviewManifestEntry(
      id = id,
      className = "ee.schimke.composeai.daemon.RemoteComposeWrapPreviewKt",
      functionName = "RemoteComposeWrapTextReplay",
      outputBaseName = id,
      params = params,
    )
}
