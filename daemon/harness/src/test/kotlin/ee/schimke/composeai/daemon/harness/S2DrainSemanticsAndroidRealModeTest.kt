package ee.schimke.composeai.daemon.harness

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RenderTier
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * D-harness.v2 Android counterpart of [S2DrainSemanticsRealModeTest] — verifies the daemon's drain
 * semantics (`shutdown` does not resolve until the in-flight `renderFinished` arrives) against the
 * real `:daemon:android` rather than `:daemon:desktop`.
 *
 * Uses [`SlowSquare`][ee.schimke.composeai.daemon.SlowSquare] from the android testFixtures source
 * set (D-harness.v2 promoted them from `src/test/...`); the composable calls `Thread.sleep(500)`
 * inside the composition so the harness can race `shutdown` against the in-flight render.
 *
 * Real-mode wall-clock is bounded below by the 500ms sleep + Robolectric sandbox bootstrap on cold
 * + capture pipeline; expect 4-12s on the dev box. Pixel-diff baseline lands at
 *   `daemon/harness/baselines/android/s2/slow-square.png`.
 */
val S2DrainSemanticsAndroidRealModeTest by testSuite {
  test("s2 drain semantics real mode android") {
    assumeTrue(
      HarnessTestSupport.harnessHost() == "real",
      "Skipping S2DrainSemanticsAndroidRealModeTest — set -Pharness.host=real to enable.",
    )
    assumeTrue(
      HarnessTestSupport.harnessTarget() == "android",
      "Skipping S2DrainSemanticsAndroidRealModeTest — android variant; set -Ptarget=android.",
    )

    val previewId = "slow-square"
    val paths =
      realAndroidModeScenario(
        name = "s2-android",
        previews =
          listOf(
            RealModePreview(
              id = previewId,
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "SlowSquare",
            ),
          ),
      )

    val client = HarnessClient.start(paths.launcher)
    try {
      assertEquals(2, client.initialize().protocolVersion)
      client.sendInitialized()

      // 1. renderNow + measure latency.
      val renderNowStartMs = System.currentTimeMillis()
      val rn = client.renderNow(previews = listOf(previewId), tier = RenderTier.FAST)
      assertEquals(listOf(previewId), rn.queued)

      // 2. Send shutdown without waiting — the whole point of the scenario.
      val shutdownId = client.sendShutdownAsync()

      // 3. renderFinished must arrive *before* the shutdown response. 120s timeout for cold-start
      //    + 500ms sleep + capture.
      val finished = client.pollRenderFinishedFor(previewId, timeout = 120.seconds)
      val finishedReceivedAtMs = System.currentTimeMillis()

      // 4. Now the shutdown response is allowed to arrive — and must.
      val shutdownResponse = client.awaitResponse(shutdownId, timeout = 60.seconds)
      val shutdownReceivedAtMs = System.currentTimeMillis()
      assertNotNull(shutdownResponse, "shutdown must return a response object")
      assertTrue(
        shutdownReceivedAtMs >= finishedReceivedAtMs,
        "shutdown response must NOT precede renderFinished " +
          "(finished=${finishedReceivedAtMs}, shutdown=${shutdownReceivedAtMs})",
      )

      // 5. The reported PNG must exist and pixel-diff against the baseline (or be captured).
      val reportedPath =
        finished["params"]?.jsonObject?.get("pngPath")?.jsonPrimitive?.contentOrNull
      assertNotNull(reportedPath, "renderFinished.pngPath must be present")
      val reportedPng = File(reportedPath!!)
      assertTrue(reportedPng.exists(), "renderFinished.pngPath must exist: $reportedPath")
      assertTrue(reportedPng.length() > 0, "rendered PNG must be non-empty")

      diffOrCaptureBaseline(
        actualBytes = reportedPng.readBytes(),
        baseline = HarnessTestSupport.baselineFile("s2", "slow-square.png"),
        reportsDir = paths.reportsDir,
        scenario = "S2DrainSemanticsAndroidRealModeTest",
        stderrSupplier = { client.dumpStderr() },
      )

      // 6. exit + clean process exit.
      val exitCode = client.sendExitAndWait(timeout = 60.seconds)
      assertEquals(0, exitCode, "Daemon must exit cleanly. Stderr=\n${client.dumpStderr()}")

      val tookMs = finishedReceivedAtMs - renderNowStartMs
      System.err.println(
        "S2DrainSemanticsAndroidRealModeTest: renderNow → renderFinished in ${tookMs}ms",
      )
      val recorder = LatencyRecorder(csvFile = HarnessTestSupport.LATENCY_CSV)
      recorder.record(
        scenario = "s2-android",
        preview = previewId,
        actualMs = tookMs,
        notes = "S2 android: includes 500ms SlowSquare sleep + Robolectric sandbox bootstrap",
      )
    } catch (t: Throwable) {
      System.err.println(
        "S2DrainSemanticsAndroidRealModeTest failed; daemon stderr:\n${client.dumpStderr()}",
      )
      throw t
    } finally {
      try {
        client.close()
      } catch (_: Throwable) {}
    }
  }
}
