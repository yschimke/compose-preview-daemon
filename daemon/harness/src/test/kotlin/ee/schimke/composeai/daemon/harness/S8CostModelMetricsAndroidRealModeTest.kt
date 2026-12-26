package ee.schimke.composeai.daemon.harness

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RenderMetrics
import ee.schimke.composeai.daemon.protocol.RenderTier
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * D-harness.v2 Android counterpart of [S8CostModelMetricsRealModeTest] — verifies that the Android
 * daemon's wire-level `renderFinished.tookMs` carries the timing the engine measured, and that the
 * four post-B2.3 cost-model fields populate `renderFinished.metrics`.
 *
 * **Same wire shape as desktop.** Both backends populate `RenderResult.metrics` from
 * `SandboxMeasurement.collect`; `JsonRpcServer.renderFinishedFromResult` (in `:daemon:core`)
 * translates the flat map into the structured [RenderMetrics] for the wire. On Android the
 * `SandboxLifecycleStats` lives inside the Robolectric sandbox (per-sandbox lifetime), so the first
 * render's `sandboxAgeRenders` is 1.
 *
 * **No baseline PNG.** Test asserts on the wire shape only.
 */
val S8CostModelMetricsAndroidRealModeTest by testSuite {
  test("s8 cost model metrics real mode android") {
    assumeTrue(
      HarnessTestSupport.harnessHost() == "real",
      "Skipping S8CostModelMetricsAndroidRealModeTest — set -Pharness.host=real to enable.",
    )
    assumeTrue(
      HarnessTestSupport.harnessTarget() == "android",
      "Skipping S8CostModelMetricsAndroidRealModeTest — android variant; set -Ptarget=android.",
    )

    val previewId = "red-square"
    val paths =
      realAndroidModeScenario(
        name = "s8-android",
        previews =
          listOf(
            RealModePreview(
              id = previewId,
              className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
              functionName = "RedSquare",
            ),
          ),
      )

    val client = HarnessClient.start(paths.launcher)
    try {
      assertEquals(2, client.initialize().protocolVersion)
      client.sendInitialized()

      val start = System.currentTimeMillis()
      val rn = client.renderNow(previews = listOf(previewId), tier = RenderTier.FAST)
      assertEquals(listOf(previewId), rn.queued)
      val finished = client.pollRenderFinishedFor(previewId, timeout = 120.seconds)
      val wallClockMs = System.currentTimeMillis() - start
      val params =
        finished["params"]?.jsonObject ?: error("renderFinished missing params: $finished")

      // 1. Wire-level tookMs must be present + non-null + reflect the engine's measured render
      //    body wall-clock. JsonRpcServer.emitRenderFinished pulls `tookMs` out of
      //    `RenderResult.metrics["tookMs"]`, which RenderEngine populates from `System.nanoTime()`
      //    deltas around its render-body invocation. A real Android render of a single
      //    solid-colour Box takes >0ms; the upper bound is generous to absorb cold-start jitter
      //    on slow CI machines (Robolectric sandbox bootstrap is ~3-10s, but happens *before*
      //    the engine starts measuring).
      val tookMsField = params["tookMs"]
      assertNotNull(tookMsField, "renderFinished.tookMs must be present")
      val tookMs = tookMsField!!.jsonPrimitive.contentOrNull?.toLongOrNull()
      assertNotNull(tookMs, "renderFinished.tookMs must parse as Long: $tookMsField")
      assertTrue(
        tookMs!! in 1L..60_000L,
        "renderFinished.tookMs must be in [1, 60000] now that the wire path is plumbed: " +
          "got $tookMs (wall-clock the harness measured: $wallClockMs ms)",
      )

      // 2. Wire-level metrics: B2.3 — the four cost-model fields must populate
      //    `renderFinished.metrics` on the Android target too.
      val wireMetrics = params["metrics"]
      assertNotNull(wireMetrics, "renderFinished.metrics must be populated post-B2.3 (android)")
      assertNotEquals(
        JsonNull,
        wireMetrics,
        "renderFinished.metrics must not be JsonNull (android)",
      )
      val metricsObj = wireMetrics!!.jsonObject
      val heapAfterGcMb =
        metricsObj[RenderMetrics.KEY_HEAP_AFTER_GC_MB]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
      val nativeHeapMb =
        metricsObj[RenderMetrics.KEY_NATIVE_HEAP_MB]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
      val sandboxAgeRenders =
        metricsObj[RenderMetrics.KEY_SANDBOX_AGE_RENDERS]
          ?.jsonPrimitive
          ?.contentOrNull
          ?.toLongOrNull()
      val sandboxAgeMs =
        metricsObj[RenderMetrics.KEY_SANDBOX_AGE_MS]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
      assertNotNull(heapAfterGcMb, "metrics.heapAfterGcMb must be a Long")
      assertNotNull(nativeHeapMb, "metrics.nativeHeapMb must be a Long")
      assertNotNull(sandboxAgeRenders, "metrics.sandboxAgeRenders must be a Long")
      assertNotNull(sandboxAgeMs, "metrics.sandboxAgeMs must be a Long")
      assertTrue(
        heapAfterGcMb!! in 1L..8192L,
        "metrics.heapAfterGcMb in [1, 8192] for a real android render: got $heapAfterGcMb",
      )
      assertTrue(
        nativeHeapMb!! >= 0L,
        "metrics.nativeHeapMb >= 0 (0 if non-HotSpot fallback): got $nativeHeapMb",
      )
      assertEquals(1L, sandboxAgeRenders, "first render's sandboxAgeRenders must be 1")
      assertTrue(
        sandboxAgeMs!! >= 0L,
        "metrics.sandboxAgeMs must be non-negative: got $sandboxAgeMs",
      )

      val recorder = LatencyRecorder(csvFile = HarnessTestSupport.LATENCY_CSV)
      recorder.record(
        scenario = "s8-android",
        preview = previewId,
        actualMs = wallClockMs,
        notes =
          "S8 android: wire tookMs=$tookMs (engine-measured); B2.3 metrics " +
            "heapAfterGcMb=$heapAfterGcMb nativeHeapMb=$nativeHeapMb " +
            "sandboxAgeRenders=$sandboxAgeRenders sandboxAgeMs=$sandboxAgeMs",
      )

      val exitCode = client.shutdownAndExit(timeout = 60.seconds)
      assertEquals(0, exitCode, "Daemon must exit cleanly. Stderr=\n${client.dumpStderr()}")
    } catch (t: Throwable) {
      System.err.println(
        "S8CostModelMetricsAndroidRealModeTest failed; daemon stderr:\n${client.dumpStderr()}",
      )
      throw t
    } finally {
      try {
        client.close()
      } catch (_: Throwable) {}
    }
  }
}
