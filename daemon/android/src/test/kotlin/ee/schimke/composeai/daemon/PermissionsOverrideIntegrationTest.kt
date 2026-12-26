package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.PermissionGrantStateOverride
import ee.schimke.composeai.daemon.protocol.PermissionsOverride
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/**
 * End-to-end verification that `renderNow.overrides.permissions` actually drives a permission-gated
 * composable to its granted branch. Mirrors the
 * [OverrideIntegrationTest.uiModeOverrideFlipsDarkAwareComposable] shape — render the same fixture
 * twice with different overrides and assert the bytes differ in the expected way — but targets the
 * runtime-permissions surface added in #1370 / #1374 / #1381 / #1395 and unblocks the panel-side
 * override-toggle UI from #1400 part 2.
 *
 * The override is built panel-side as a [PreviewOverrides] bag, base64-serialised by the caller's
 * `PreviewOverrides` onto the render target, and round-tripped on the renderer side via
 * [RenderEngine]'s `decodePreviewOverrides`. The planner ([PermissionsPreviewOverrideExtension])
 * lifts the override into a [PermissionsOverrideExtension], whose around-composable seeds
 * Robolectric's `ShadowApplication.grantPermissions/denyPermissions`. From there the standard
 * Android path (`Context.checkSelfPermission(...)` → `ContextWrapper.checkPermission(String, int,
 * int)`) returns the requested value — including through the
 * [ShadowContextWrapperPermissionTracker] shadow, which forwards to the real implementation before
 * recording the query. Without all five rungs the pixels never flip.
 *
 * Encoding the bag directly (rather than going through [JsonRpcServer]'s renderNow path) keeps the
 * test focused on the renderer-side leg and avoids the JSON-RPC plumbing — the encoder leg is
 * covered separately by [PermissionsOverrideEncodingTest] in `:daemon:core`. Together the two tests
 * pin the full panel → daemon → renderer → shadow chain.
 *
 * The data-fetch read-back leg — proving that the queries the shadow caught surface through
 * `data/fetch?kind=compose/permissions` — lives in [PermissionsDataFetchE2ETest]; it uses the
 * cross-classloader
 * [bridge.SandboxPermissionsBridge][ee.schimke.composeai.daemon.bridge.SandboxPermissionsBridge]
 * seam the host-side registry reads. Pixel correctness here remains the strongest single signal
 * that the override-application chain works: it can only succeed if every rung wired up.
 */
val PermissionsOverrideIntegrationTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("permissions override grants camera and flips the composition to the granted branch") {
        val outputDir = tempFolder.resolve("renders-permissions").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        System.setProperty("roborazzi.test.record", "true")
        val manifest =
          PreviewManifest(
            previews =
              listOf(
                PreviewManifestEntry(
                  id = "permission-gated",
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "PermissionGatedSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "permission-gated",
                ),
              ),
          )
        val host = PreviewManifestRouter(manifest = manifest)
        host.start()
        try {
          // Default render — no override sent. Robolectric's manifest baseline denies CAMERA,
          // so the fixture lands on the red branch.
          val denied = renderAndDecode(host, preview("permission-gated"), "denied")
          val deniedRedPct = pixelMatchPct(denied, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            deniedRedPct >= 0.95,
            "default render should be mostly red (denied branch); got" +
              " ${"%.2f".format(deniedRedPct * 100)}% red",
          )

          // Override pushes CAMERA = GRANTED through the same wire shape the panel produces.
          // The around-composable's `init` seeds the controller (which pushes the grant into
          // `ShadowApplication.grantPermissions(...)`) BEFORE the first composition starts, so the
          // very first `checkSelfPermission` read in the composition returns GRANTED and the
          // composition lands on the green branch on this render — no warm-up second render needed.
          val grantedTarget =
            preview(
              "permission-gated",
              PreviewOverrides(
                permissions =
                  PermissionsOverride(
                    grants =
                      mapOf("android.permission.CAMERA" to PermissionGrantStateOverride.GRANTED),
                  ),
              ),
            )
          val granted = renderAndDecode(host, grantedTarget, "granted")
          val grantedGreenPct =
            pixelMatchPct(granted, expectedRgb = 0x66BB6A, perChannelTolerance = 8)
          assertTrue(
            grantedGreenPct >= 0.95,
            "override-applied render should be mostly green (granted branch); got" +
              " ${"%.2f".format(grantedGreenPct * 100)}% green. If this dropped, the wire bag may" +
              " no longer carry `permissions`, the planner may be skipping its always-on contract," +
              " or the shadow tracker may be intercepting without forwarding to the real" +
              " ShadowApplication grant state.",
          )

          // Override flipped back to DENIED → red again. Proves the round-trip is symmetric;
          // a stuck "always grants" wiring would still produce green here and the test would fail.
          val deniedTarget =
            preview(
              "permission-gated",
              PreviewOverrides(
                permissions =
                  PermissionsOverride(
                    grants =
                      mapOf("android.permission.CAMERA" to PermissionGrantStateOverride.DENIED),
                  ),
              ),
            )
          val deniedAgain = renderAndDecode(host, deniedTarget, "denied-after-grant")
          val deniedAgainRedPct =
            pixelMatchPct(deniedAgain, expectedRgb = 0xEF5350, perChannelTolerance = 8)
          assertTrue(
            deniedAgainRedPct >= 0.95,
            "explicit DENIED override should land on the red branch; got" +
              " ${"%.2f".format(deniedAgainRedPct * 100)}% red",
          )
        } finally {
          host.shutdown()
        }
      }
    }
}

private val json = Json {
  ignoreUnknownKeys = true
  encodeDefaults = false
}

/**
 * Encodes a [PreviewOverrides] bag the way [JsonRpcServer.renderTargetFor] does — UTF-8 JSON →
 * URL-safe base64 (no padding). The renderer's `decodePreviewOverrides` mirror in `RenderEngine.kt`
 * reverses this; the round-trip is what production daemons use.
 */
private fun encodeOverridesBag(bag: PreviewOverrides): String {
  val bytes = json.encodeToString(PreviewOverrides.serializer(), bag).toByteArray(Charsets.UTF_8)
  return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

private fun renderAndDecode(
  host: PreviewManifestRouter,
  target: RenderTarget,
  label: String,
): java.awt.image.BufferedImage {
  val request = RenderRequest.Render(target = target)
  val result = host.submit(request, timeoutMs = 120_000)
  assertNotNull(result.artifact.pathOrNull(), "$label: pngPath must be populated")
  val pngFile = File(result.artifact.pathOrNull()!!)
  assertTrue(pngFile.exists(), "$label: rendered PNG must exist")
  return ByteArrayInputStream(pngFile.readBytes()).use { ImageIO.read(it) }
    ?: error("$label: PNG failed to decode")
}

/**
 * Fraction of pixels matching [expectedRgb] within [perChannelTolerance] per channel. Mirrors the
 * helper in [OverrideIntegrationTest] verbatim; kept private here rather than promoted so the two
 * tests stay independent.
 */
private fun pixelMatchPct(
  img: java.awt.image.BufferedImage,
  expectedRgb: Int,
  perChannelTolerance: Int,
): Double {
  val expR = (expectedRgb shr 16) and 0xFF
  val expG = (expectedRgb shr 8) and 0xFF
  val expB = expectedRgb and 0xFF
  var matches = 0L
  for (y in 0 until img.height) {
    for (x in 0 until img.width) {
      val rgb = img.getRGB(x, y)
      val r = (rgb shr 16) and 0xFF
      val g = (rgb shr 8) and 0xFF
      val b = rgb and 0xFF
      if (
        abs(r - expR) <= perChannelTolerance &&
          abs(g - expG) <= perChannelTolerance &&
          abs(b - expB) <= perChannelTolerance
      ) {
        matches++
      }
    }
  }
  val total = img.width.toLong() * img.height.toLong()
  return matches.toDouble() / total.toDouble()
}
