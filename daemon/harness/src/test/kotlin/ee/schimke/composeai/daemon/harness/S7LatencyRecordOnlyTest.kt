package ee.schimke.composeai.daemon.harness

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RenderTier
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Scenario **S7 — Latency record-only** from
 * [TEST-HARNESS § 3 / § 11](../../../../docs/daemon/TEST-HARNESS.md#11-decisions-made).
 *
 * Per the v1 decision (TEST-HARNESS § 11): every scenario in v1 captures wall-clock from
 * `renderNow` to `renderFinished` per preview, writes
 * `target,scenario,preview,actualMs,baselineMs,deltaPct,notes` rows to
 * `build/reports/daemon-harness/latency.csv`, and surfaces it as a CI artefact. **No assertion on
 * latency values** — humans read trends; no test fails on perf.
 *
 * The other v1 scenarios (S2-S5, S8) each call into [LatencyRecorder] themselves; this test exists
 * to:
 *
 * 1. Sanity-check a cold first-render latency in isolation (5 sequential renderNow calls, all of
 *    the same preview — gives a "cold then warm" picture).
 * 2. Verify the CSV file is correctly created at the expected path with a header row and at least
 *    one data row after the suite runs. (Per the task brief: "Latency CSV exists at
 *    `daemon/harness/build/reports/daemon-harness/latency.csv` after a test run, populated for
 *    every scenario × preview pair.")
 *
 * For fake mode the actual will be ~50ms (FakeHost just reads from disk + replies); the baselineMs
 * in the CSV is the desktop real-render median (~1100ms from
 * [`baseline-latency.csv`](../../../../docs/daemon/baseline-latency.csv)). The delta column
 * documents the cost the daemon is amortising into.
 */
val S7LatencyRecordOnlyTest by testSuite {
  test("s7 latency record only") {
    val paths = HarnessTestSupport.scenario("s7")
    val previewId = "preview-latency"
    File(paths.fixtureDir, "$previewId.png")
      .writeBytes(TestPatterns.alignmentGrid(64, 64, cellPx = 16))
    writePreviewsManifest(paths.fixtureDir, listOf(previewId))

    val client = HarnessClient.start(fixtureDir = paths.fixtureDir, classpath = paths.classpath)
    try {
      assertEquals(2, client.initialize().protocolVersion)
      client.sendInitialized()

      // 5 cold/warm renders. The first one carries the daemon's spawn + classloader + first-render
      // overhead; subsequent ones should land at FakeHost's "just read a PNG" cost.
      repeat(5) { i ->
        val tag = if (i == 0) "cold" else "warm-$i"
        val start = System.currentTimeMillis()
        val rn = client.renderNow(previews = listOf(previewId), tier = RenderTier.FAST)
        assertEquals(listOf(previewId), rn.queued)
        client.pollRenderFinishedFor(previewId, timeout = 15.seconds)
        val took = System.currentTimeMillis() - start
        paths.latency.record(scenario = paths.name, preview = "$previewId@$tag", actualMs = took)
      }

      val exitCode = client.shutdownAndExit()
      assertEquals(0, exitCode, "Daemon must exit cleanly. Stderr=\n${client.dumpStderr()}")

      // CSV sanity. The latency.csv must exist + start with the header + carry our rows.
      assertTrue(
        HarnessTestSupport.LATENCY_CSV.exists(),
        "latency.csv must exist at ${HarnessTestSupport.LATENCY_CSV.absolutePath}",
      )
      val lines = HarnessTestSupport.LATENCY_CSV.readLines()
      assertEquals(
        "target,scenario,preview,actualMs,baselineMs,deltaPct,notes",
        lines.first(),
        "first line must be the CSV header",
      )
      val s7Rows = lines.filter { it.contains(",${paths.name},") }
      assertTrue(s7Rows.size >= 5, "S7 must have written ≥ 5 rows; saw=${s7Rows.size}")
    } finally {
      try {
        client.close()
      } catch (_: Throwable) {}
    }
  }
}
