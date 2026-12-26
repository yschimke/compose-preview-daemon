package ee.schimke.composeai.daemon.harness

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RenderTier
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Regression scenario for issue #3027 — a `@PreviewParameter` preview must render through the real
 * Android daemon.
 *
 * Before the fix the daemon resolved every preview with the parameterless
 * `getDeclaredComposableMethod(functionName)` lookup, which matches only `foo(Composer, int)`. A
 * preview declaring `@PreviewParameter` compiles to `foo(<T>, Composer, int)`, so resolution threw
 * `NoSuchMethodException` *before composition started*: no PNG, none of the composition-derived
 * data products, just an `.error.json`. 27 previews in one real consumer module were lost that way.
 *
 * This lives in `:daemon:harness` rather than `:daemon:android`'s own unit tests because the
 * harness is the Android-daemon surface CI actually runs (`daemon-harness.yml`,
 * `-Pharness.host=real -Ptarget=android`); `:daemon:android:testDebugUnitTest` is not wired into
 * any workflow, so an assertion left there would never execute on a PR.
 *
 * The fixture provider yields **two** values (green then blue) on purpose: the daemon renders one
 * frame per preview id, so the contract is the *first* value, not "any value". A regression that
 * binds the wrong one fails the pixel assertion instead of passing on "something rendered".
 *
 * **Skipped under fake mode and under `-Ptarget=desktop`** — same gating as the other
 * `*AndroidRealModeTest` scenarios. Timeouts mirror [S1LifecycleAndroidRealModeTest]'s, which
 * absorb Robolectric's sandbox bootstrap.
 */
val PreviewParameterAndroidRealModeTest by testSuite {
  test("preview parameter preview renders first provider value") {
    assumeTrue(
      HarnessTestSupport.harnessHost() == "real",
      "Skipping PreviewParameterAndroidRealModeTest — set -Pharness.host=real to enable.",
    )
    assumeTrue(
      HarnessTestSupport.harnessTarget() == "android",
      "Skipping PreviewParameterAndroidRealModeTest — android variant; set -Ptarget=android.",
    )

    val previewId = "tinted-square"
    val paths =
      realAndroidModeScenario(
        name = "preview-parameter-android",
        previews =
          listOf(
            RealModePreview(
              id = previewId,
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "ThemedTintedSquare",
              previewParameterProvider = "ee.schimke.composeai.daemon.SquareTintProvider",
            ),
          ),
      )

    val client = HarnessClient.start(paths.launcher)
    try {
      assertEquals(2, client.initialize().protocolVersion)
      client.sendInitialized()

      val renderNowResult = client.renderNow(previews = listOf(previewId), tier = RenderTier.FAST)
      assertEquals(listOf(previewId), renderNowResult.queued)
      assertTrue(
        renderNowResult.rejected.isEmpty(),
        "renderNow.rejected must be empty: ${renderNowResult.rejected}",
      )

      client.pollNotification("renderStarted", 180.seconds)
      val finished = client.pollNotification("renderFinished", 30.seconds)
      val finishedParams = finished["params"]?.jsonObject
      assertNotNull(finishedParams, "renderFinished must carry params")
      // Pre-fix this is where the scenario died: resolution threw, so no pngPath was ever reported.
      val reportedPath = finishedParams!!["pngPath"]?.jsonPrimitive?.contentOrNull
      assertNotNull(
        reportedPath,
        "renderFinished.pngPath must be present — a @PreviewParameter preview must render",
      )
      val reportedPng = File(reportedPath!!)
      assertTrue(reportedPng.exists(), "rendered PNG must exist: $reportedPath")
      assertTrue(reportedPng.length() > 0, "rendered PNG must be non-empty: $reportedPath")

      val img = ImageIO.read(reportedPng)
      assertNotNull(img, "rendered PNG must decode")
      // SquareTintProvider's FIRST value is 0xFF43A047 (green); its second is 0xFF1E88E5 (blue).
      val green = dominantGreenFraction(img!!)
      assertTrue(
        green > 0.9,
        "render must carry the provider's first value (green #43A047), not its second (blue) — " +
          "dominantGreen=$green",
      )

      assertEquals(
        0,
        client.shutdownAndExit(timeout = 60.seconds),
        "Daemon must exit cleanly. Stderr=\n${client.dumpStderr()}",
      )
    } catch (t: Throwable) {
      System.err.println(
        "PreviewParameterAndroidRealModeTest failed; stderr from daemon:\n" + client.dumpStderr(),
      )
      throw t
    } finally {
      try {
        client.close()
      } catch (_: Throwable) {}
    }
  }

  /**
   * Issue #3749 — `preview/rows` end to end on Android, where the answer can only come from
   * **inside** the Robolectric sandbox: the provider class lives on the slot's child classloader,
   * and provider values routinely touch Android APIs that are only real in there. So unlike the
   * desktop twin, this exercises a real request/reply round-trip across the sandbox boundary
   * (`RenderRequest.ParameterRows` out, a `java.util.List<String>` of labels back — the only shape
   * that crosses that boundary intact).
   *
   * Deliberately the **first** call after the handshake, with no warm-up render: `start()` boots
   * slot 0 eagerly, so a client that enumerates before it renders anything — which is what a viewer
   * listing rows would do — must not hang waiting for a sandbox that only wakes on a render.
   *
   * The row ids are then fed straight back into `renderNow` and checked at the pixel level, so a
   * disagreement between the enumerating side and the rendering side about how a row is spelled
   * fails here rather than shipping as "the viewer lists four states and shows one".
   */
  test("preview rows enumerates inside the sandbox and the ids it returns render") {
    assumeTrue(
      HarnessTestSupport.harnessHost() == "real",
      "Skipping PreviewParameterAndroidRealModeTest — set -Pharness.host=real to enable.",
    )
    assumeTrue(
      HarnessTestSupport.harnessTarget() == "android",
      "Skipping PreviewParameterAndroidRealModeTest — android variant; set -Ptarget=android.",
    )

    val paths =
      realAndroidModeScenario(
        name = "preview-parameter-rows-android",
        previews =
          listOf(
            RealModePreview(
              id = "tinted-square",
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "ThemedTintedSquare",
              previewParameterProvider = "ee.schimke.composeai.daemon.SquareTintProvider",
            ),
            RealModePreview(
              id = "plain-square",
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "RedSquare",
            ),
          ),
      )

    val client = HarnessClient.start(paths.launcher)
    try {
      assertEquals(2, client.initialize().protocolVersion)
      client.sendInitialized()

      val rows = client.previewRows("tinted-square")
      assertEquals("tinted-square", rows.previewId)
      assertEquals(
        2,
        rows.rows.size,
        "SquareTintProvider yields exactly two values; got ${rows.rows}",
      )
      assertEquals(listOf(0, 1), rows.rows.map { it.index })
      assertEquals(rows.rows.map { "tinted-square_${it.label}" }, rows.rows.map { it.id })

      // The gate: no provider, so the host answers from discovery metadata and never wakes the
      // sandbox at all.
      assertTrue(
        client.previewRows("plain-square").rows.isEmpty(),
        "a preview with no provider must enumerate to nothing",
      )

      val rowId = rows.rows[1].id
      val renderNowResult = client.renderNow(previews = listOf(rowId), tier = RenderTier.FAST)
      assertEquals(listOf(rowId), renderNowResult.queued)
      client.pollRenderStartedFor(rowId, timeout = 180.seconds)
      val finished = client.pollRenderFinishedFor(rowId, timeout = 180.seconds)
      val reportedPath =
        finished["params"]?.jsonObject?.get("pngPath")?.jsonPrimitive?.contentOrNull
      assertNotNull(reportedPath, "an enumerated row id must render")
      val img = ImageIO.read(File(reportedPath!!))
      assertNotNull(img, "rendered PNG must decode")
      // Row 1 is SquareTintProvider's blue (#1E88E5); row 0 is green.
      val green = dominantGreenFraction(img!!)
      assertTrue(
        green < 0.1,
        "row 1 must render the provider's SECOND value (blue #1E88E5) — dominantGreen=$green",
      )

      assertEquals(
        0,
        client.shutdownAndExit(timeout = 60.seconds),
        "Daemon must exit cleanly. Stderr=\n${client.dumpStderr()}",
      )
    } catch (t: Throwable) {
      System.err.println(
        "PreviewParameterAndroidRealModeTest failed; stderr from daemon:\n" + client.dumpStderr(),
      )
      throw t
    } finally {
      try {
        client.close()
      } catch (_: Throwable) {}
    }
  }
}

/**
 * Fraction of pixels whose green channel is dominant — the shape of
 * [S1LifecycleAndroidRealModeTest.dominantRedFraction], keyed on green so it separates the
 * provider's first value (`0xFF43A047`) from its second (`0xFF1E88E5`, blue-dominant).
 */
private fun dominantGreenFraction(img: BufferedImage): Double {
  var matching = 0
  val total = img.width * img.height
  for (y in 0 until img.height) {
    for (x in 0 until img.width) {
      val argb = img.getRGB(x, y)
      val r = (argb shr 16) and 0xFF
      val g = (argb shr 8) and 0xFF
      val b = argb and 0xFF
      if (g > 100 && (g - r) > 30 && (g - b) > 30) matching++
    }
  }
  return matching.toDouble() / total.toDouble()
}
