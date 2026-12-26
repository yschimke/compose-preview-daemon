package ee.schimke.composeai.scroll

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the shape of the scripted `ScrollMode.GIF` plan produced by [buildGifScrollScript]. These
 * assertions aren't pixel-exact — they cover the invariants the runtime relies on:
 *
 * - slow ramp frames appear first, at the calibrated slow step size;
 * - fling frames decay geometrically from peak down to min;
 * - the plan respects the per-fling distance cap and emits an inter-fling hold between swipes on
 *   tall content;
 * - total scrolled distance never exceeds the content extent hint.
 *
 * Values are chosen so `density = 1f` and inputs are dp-equivalent, which keeps the arithmetic easy
 * to cross-check by hand.
 */
val GifScrollScriptTest by testSuite {
  test("empty content emits no steps") {
    val script =
      buildGifScrollScript(
        contentExtentPxHint = 0f,
        viewportPx = viewportPx,
        density = density,
        frameIntervalMs = frameIntervalMs,
      )
    assertTrue(script.isEmpty(), "expected no steps, got $script")
  }

  test("short content uses slow ramp only") {
    // 50 dp of scrollable content — fits inside the 4-frame × 30 dp
    // slow ramp (120 dp) with room to spare, so no fling should be
    // emitted at all.
    val script =
      buildGifScrollScript(
        contentExtentPxHint = 50f,
        viewportPx = viewportPx,
        density = density,
        frameIntervalMs = frameIntervalMs,
      )
    // No inter-fling holds (all steps have stepPx > 0).
    assertTrue(script.all { it.scrollPx > 0f }, "expected no holds in $script")
    // All scrolls are slow-ramp-sized (<= 30 dp/frame).
    assertTrue(
      script.all { it.scrollPx <= SLOW_RAMP_STEP_DP * density + 0.01f },
      "some step exceeded slow ramp limit: $script",
    )
    assertEquals(50f, script.sumOf { it.scrollPx.toDouble() }.toFloat(), 0.01f)
  }

  test("medium content ramps then flings once") {
    // 600 dp content ≈ 1.5 viewports. Enough to trigger a fling after
    // the ramp but well under the `FLING_MAX_DISTANCE_VIEWPORTS` cap
    // (1.5 × 400 dp = 600 dp) — so no inter-fling hold, just one
    // continuous decay.
    val script =
      buildGifScrollScript(
        contentExtentPxHint = 600f,
        viewportPx = viewportPx,
        density = density,
        frameIntervalMs = frameIntervalMs,
      )

    val slowStepPx = SLOW_RAMP_STEP_DP * density
    val rampSteps = script.takeWhile { it.scrollPx <= slowStepPx + 0.01f && it.scrollPx > 0f }
    assertEquals(SLOW_RAMP_FRAMES, rampSteps.size)

    val flingSteps = script.drop(rampSteps.size)
    assertFalse(
      flingSteps.any { it.scrollPx == 0f },
      "unexpected hold in single-fling plan: $flingSteps",
    )
    assertTrue(
      flingSteps.first().scrollPx <= FLING_PEAK_DP_PER_FRAME * density + 0.01f,
      "fling peak exceeded expected: ${flingSteps.first()}",
    )
    val total = script.sumOf { it.scrollPx.toDouble() }.toFloat()
    assertEquals(600f, total, 0.1f)
  }

  test("tall content emits multiple flings with holds between") {
    // 2000 dp content ≫ 1 × `flingCap` (600 dp) — should produce
    // several fling bursts with inter-fling holds (scrollPx == 0).
    val script =
      buildGifScrollScript(
        contentExtentPxHint = 2000f,
        viewportPx = viewportPx,
        density = density,
        frameIntervalMs = frameIntervalMs,
      )

    val holds = script.filter { it.scrollPx == 0f }
    assertTrue(holds.isNotEmpty(), "expected at least one inter-fling hold, got $script")
    assertTrue(
      holds.all { it.delayMs == INTER_FLING_HOLD_MS },
      "hold delay should be INTER_FLING_HOLD_MS: $holds",
    )
    // With 2000 dp at a 600 dp cap per fling, expect at least 2 holds
    // (between 3 flings' worth of travel), though the tail fling
    // covers the remainder without reaching the cap.
    assertTrue(holds.size >= 2, "expected at least 2 holds, got ${holds.size}")

    val totalScrolled = script.sumOf { it.scrollPx.toDouble() }.toFloat()
    assertTrue(totalScrolled <= 2000f + 0.1f, "overshot extent: $totalScrolled")
    assertEquals(2000f, totalScrolled, 0.1f)
  }

  test("scroll frames carry the supplied frame interval") {
    val script =
      buildGifScrollScript(
        contentExtentPxHint = 800f,
        viewportPx = viewportPx,
        density = density,
        frameIntervalMs = 120,
      )
    val scrolling = script.filter { it.scrollPx > 0f }
    assertTrue(scrolling.isNotEmpty(), "no scrolling frames emitted")
    assertTrue(
      scrolling.all { it.delayMs == 120 },
      "scroll frames should use supplied cadence: $scrolling",
    )
  }

  test("density scales step sizes") {
    val hi =
      buildGifScrollScript(
        contentExtentPxHint = 600f,
        viewportPx = viewportPx,
        density = 2f,
        frameIntervalMs = frameIntervalMs,
      )
    // First ramp frame should be ~60 px (30 dp × 2), not 30 px.
    val firstRamp = hi.first { it.scrollPx > 0f }
    assertEquals(60f, firstRamp.scrollPx, 0.01f)
  }
}

private val frameIntervalMs = 80

private val viewportPx = 400f

private val density = 1f
