package ee.schimke.composeai.daemon.harness

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite

/**
 * B2.3 desktop real-mode soak placeholder. Disabled — pulling this in is a follow-up; the B2.3 task
 * brief says "Do NOT run real-mode tests in verification."
 *
 * Intent when enabled:
 * - Spawn a real `DesktopHost` daemon via the `realModeScenario` helper.
 * - Run 50 sequential renders against a small fixture composable.
 * - Capture two `tookMs` series:
 *     1. With measurement enabled (the production path).
 *     2. With measurement disabled (a hypothetical `composeai.daemon.skipMeasurement=true` toggle
 *        on the engine — to be added when this test is enabled).
 * - Assert `mean(withMeasurement) - mean(withoutMeasurement) < 10ms` per render. This is the B2.3
 *   DoD's "measurement adds < 10ms to render time" threshold, averaged over 50 renders to absorb
 *   single-render jitter.
 *
 * The "skip measurement" toggle does not exist yet — adding it is part of enabling this test. Until
 * then, the unit + fake-mode harness covers B2.3's wire-format contract end-to-end.
 *
 * Disabled: B2.3 real-mode soak — enable with the measurement-disable toggle (B2.4 follow-up).
 */
val B23SoakDesktopRealModeTest by
  testSuite(testConfig = TestConfig.disable()) {
    test("b23 soak real mode desktop measurement overhead under 10ms") {
      // Placeholder. See class KDoc.
    }
  }
