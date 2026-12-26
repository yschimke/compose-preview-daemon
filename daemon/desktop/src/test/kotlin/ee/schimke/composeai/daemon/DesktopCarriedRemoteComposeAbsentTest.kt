package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.RemoteComposeOverride
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The desktop daemon **without** the CMP Remote Compose player on its classpath — the default
 * `test` task's runtime, and any host that does not supply `rc-player-compose-jvm`.
 *
 * It must neither advertise the carried-document lanes nor draw anything else in their place: a
 * carried document is refused by name (so `stream/start` refuses rather than streaming the bare
 * preview id), while a render without one is exactly what it was. The player-present half is
 * [DesktopCarriedRemoteComposeTest], in `carriedRemoteComposeTest`.
 */
val DesktopCarriedRemoteComposeAbsentTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("without the player nothing is advertised and a carried document is refused") {
        assertFalse(CarriedRemoteCompose.isAvailable(), "the player is not on this classpath")
        val host =
          DesktopHost(
            engine = RenderEngine(outputDir = tempFolder.resolve("renders").apply { mkdirs() }),
            previewSpecResolver = { previewId ->
              if (previewId == RED_PREVIEW_ID) {
                RenderSpec(
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "RedSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "carried-absent-red",
                )
              } else null
            },
          )
        assertFalse("remoteCompose" in host.supportedOverrides)
        assertFalse(CarriedRemoteCompose.LIVE_CAPABILITY in host.supportedOverrides)
        host.start()
        try {
          val carried =
            PreviewOverrides(
              remoteCompose =
                RemoteComposeOverride.Builder()
                  .also {
                    it.documentBase64 = Base64.getEncoder().encodeToString(byteArrayOf(0, 1, 2))
                  }
                  .build(),
            )
          for (previewId in listOf(RED_PREVIEW_ID, "com.example.NotInTheManifestKt.Nothing")) {
            try {
              host.submit(
                RenderRequest.Render(
                  target = RenderTarget.Preview(previewId = previewId, overrides = carried),
                ),
                timeoutMs = 60_000,
              )
              fail("a carried document must not render without the player ($previewId)")
            } catch (e: IllegalStateException) {
              assertTrue(
                e.message.orEmpty().contains("rc-player-compose-jvm"),
                "the refusal names the missing player: ${e.message}",
              )
            }
          }
          // A held session is refused the same way, so `stream/start` errors instead of falling
          // back.
          try {
            host
              .acquireInteractiveSession(
                RED_PREVIEW_ID,
                object {}.javaClass.classLoader!!,
                overrides = carried,
              )
              .close()
            fail("a held session must not play a carried document without the player")
          } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("rc-player-compose-jvm"))
          }
          // Without a document, nothing changed.
          val plain =
            host.submit(
              RenderRequest.Render(target = RenderTarget.Preview(previewId = RED_PREVIEW_ID)),
              timeoutMs = 60_000,
            )
          val png = plain.artifact.pathOrNull()
          assertNotNull(png, "a plain render still writes its PNG")
          val image = ImageIO.read(File(png!!))
          assertTrue((image.getRGB(16, 16) and 0xFFFFFF) == 0xEF5350, "RedSquare still renders")
        } finally {
          host.shutdown()
        }
      }
    }
}

private const val RED_PREVIEW_ID: String = "ee.schimke.composeai.daemon.RedFixturePreviewsKt.Red"
