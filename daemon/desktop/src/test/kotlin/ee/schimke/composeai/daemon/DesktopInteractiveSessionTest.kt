package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.InteractiveInputKind
import ee.schimke.composeai.daemon.protocol.InteractiveInputParams
import ee.schimke.composeai.daemon.protocol.SemanticsInputTarget
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * v2 click-into-composition end-to-end test — see
 * [INTERACTIVE.md § 9](../../../../../../docs/daemon/INTERACTIVE.md#9-v2--click-dispatch-into-composition).
 *
 * Drives the desktop host's interactive surface against a stateful composable ([ClickToggleSquare])
 * that paints red on first composition and green after one click. The test verifies:
 *
 * 1. **Bootstrap render is red** — the initial frame, with no input dispatched, paints the
 *    `mutableStateOf(false)` branch.
 * 2. **Click dispatch flips state and re-renders green** — `interactive/input` with kind=CLICK,
 *    routed through [DesktopInteractiveSession.dispatch] → `ImageComposeScene.sendPointerEvent` →
 *    `Modifier.clickable {}` → `clicked = true`, then [DesktopInteractiveSession.render] encodes
 *    the post-click composition.
 * 3. **`remember` state survives across renders** — implicit in (2). Without v2's held scene the
 *    second `setUp` would reset the `mutableStateOf` and the second render would paint red, so a
 *    green second render is the load-bearing assertion.
 *
 * Pixel-match helper inlined to avoid a circular dep on the harness's `PixelDiff` (same reasoning
 * as `RenderEngineTest`).
 */
val DesktopInteractiveSessionTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("click input flips state and repaints") {
        val outputDir = tempFolder.resolve("interactive-renders").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        // The host needs a previewSpecResolver to enable v2 sessions; for the test we resolve the
        // single fixture previewId we use into a hard-coded RenderSpec.
        val host =
          DesktopHost(
            engine = engine,
            previewSpecResolver = { previewId ->
              if (previewId == FIXTURE_PREVIEW_ID) {
                RenderSpec(
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "ClickToggleSquare",
                  widthPx = 64,
                  heightPx = 64,
                  density = 1.0f,
                  outputBaseName = "click-toggle-square",
                )
              } else null
            },
          )
        host.start()
        try {
          // Acquire the session — engine.setUp runs, the scene is held warm, classloader installed.
          val session =
            host.acquireInteractiveSession(
              previewId = FIXTURE_PREVIEW_ID,
              classLoader = object {}.javaClass.classLoader ?: ClassLoader.getSystemClassLoader(),
            )
          try {
            // 1. Bootstrap render — no input dispatched yet, scene paints the `clicked = false`
            //    branch (red).
            val first = session.render(requestId = RenderHost.nextRequestId())
            assertNotNull(first.artifact.pathOrNull(), "first render must produce a pngPath")
            val firstImage = readPng(File(first.artifact.pathOrNull()!!))
            val redMatch =
              pixelMatchPct(firstImage, expectedRgb = 0xEF5350, perChannelTolerance = 8)
            assertTrue(
              redMatch >= 0.95,
              "expected ≥ 95% red pixels on bootstrap render; got ${"%.2f".format(redMatch * 100)}%",
            )

            // 2. Dispatch a click in the centre of the scene. The whole-card `Modifier.clickable
            // {}`
            //    catches it; the held scene's `mutableStateOf` flips to true.
            session.dispatch(
              InteractiveInputParams(
                frameStreamId = "test-stream-1",
                kind = InteractiveInputKind.CLICK,
                pixelX = 32,
                pixelY = 32,
              ),
            )

            // 3. Re-render — the second frame should now paint the `clicked = true` branch (green).
            val second = session.render(requestId = RenderHost.nextRequestId())
            assertNotNull(second.artifact.pathOrNull(), "second render must produce a pngPath")
            val secondImage = readPng(File(second.artifact.pathOrNull()!!))
            val greenMatch =
              pixelMatchPct(secondImage, expectedRgb = 0x66BB6A, perChannelTolerance = 8)
            assertTrue(
              greenMatch >= 0.95,
              "expected ≥ 95% green pixels after click; got ${"%.2f".format(greenMatch * 100)}% — " +
                "this is the load-bearing v2 assertion (remember{} state must survive across renders)",
            )
          } finally {
            session.close()
          }
        } finally {
          host.shutdown()
        }
        assertFalse(
          host.renderThreadInterrupted,
          "render thread must not observe an InterruptedException",
        )
      }

      /** Issue #3646 — hosted live input is expressed in the rendered frame's natural pixels. */
      test("high density click uses natural pixels without rescaling") {
        val outputDir = tempFolder.resolve("interactive-high-density-renders").apply { mkdirs() }
        val host =
          DesktopHost(
            engine = RenderEngine(outputDir = outputDir),
            previewSpecResolver = { previewId ->
              if (previewId == HIGH_DENSITY_TARGET_PREVIEW_ID) {
                RenderSpec(
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "HighDensityClickTargetSquare",
                  widthPx = 168,
                  heightPx = 168,
                  density = 2.625f,
                  outputBaseName = "high-density-click-target-square",
                )
              } else null
            },
          )
        host.start()
        try {
          val session =
            host.acquireInteractiveSession(
              previewId = HIGH_DENSITY_TARGET_PREVIEW_ID,
              classLoader = object {}.javaClass.classLoader!!,
            )
          try {
            val first = session.render(requestId = RenderHost.nextRequestId())
            assertTrue(
              pixelMatchPct(readPng(File(first.artifact.pathOrNull()!!)), 0xEF5350, 8) >= 0.95,
              "fixture must start red",
            )

            // The target occupies x=115.5..168 and y=0..52.5 natural pixels. Its centre is well
            // outside the target if incorrectly divided by density (142 / 2.625 ≈ 54).
            session.dispatch(
              InteractiveInputParams(
                frameStreamId = "test-high-density-target",
                kind = InteractiveInputKind.CLICK,
                pixelX = 142,
                pixelY = 26,
              ),
            )

            val second = session.render(requestId = RenderHost.nextRequestId())
            val greenMatch =
              pixelMatchPct(
                readPng(File(second.artifact.pathOrNull()!!)),
                0x66BB6A,
                perChannelTolerance = 8,
              )
            assertTrue(
              greenMatch >= 0.95,
              "expected the natural-pixel click to hit at density 2.625; got " +
                "${"%.2f".format(greenMatch * 100)}% green",
            )
          } finally {
            session.close()
          }
        } finally {
          host.shutdown()
        }
      }

      /**
       * The press-settling render (#3697) is a real frame and composes whatever the press
       * invalidated, so it has to run inside the `localeTag` JVM-default-`Locale` scope every other
       * frame runs in — `rememberResourceEnvironment` caches what it resolves, and a
       * `stringResource(...)` first resolved at the host default on a press is not re-resolved by
       * the capture that follows.
       */
      test("press settling frame composes under the preview locale") {
        val outputDir = tempFolder.resolve("interactive-press-locale-renders").apply { mkdirs() }
        val host =
          DesktopHost(
            engine = RenderEngine(outputDir = outputDir),
            previewSpecResolver = { previewId ->
              if (previewId == PRESS_LOCALE_PREVIEW_ID) {
                RenderSpec(
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "PressLocaleProbeSquare",
                  widthPx = 64,
                  heightPx = 64,
                  localeTag = "de",
                  outputBaseName = "press-locale-probe-square",
                )
              } else null
            },
          )
        val hostDefault = java.util.Locale.getDefault()
        host.start()
        try {
          // A host default that is emphatically not the override, so "composed under de" can't be
          // an
          // accident of the machine the test runs on.
          java.util.Locale.setDefault(java.util.Locale.forLanguageTag("en-US"))
          val session =
            host.acquireInteractiveSession(
              previewId = PRESS_LOCALE_PREVIEW_ID,
              classLoader = object {}.javaClass.classLoader!!,
            )
          try {
            session.render(requestId = RenderHost.nextRequestId())

            // Read the probe straight after the dispatch and *before* any capture render: what it
            // holds
            // is what the settling frame composed under, not what a later frame corrected it to.
            PressLocaleProbe.reset()
            session.dispatch(
              InteractiveInputParams(
                frameStreamId = "test-press-locale",
                kind = InteractiveInputKind.POINTER_DOWN,
                pixelX = 32,
                pixelY = 32,
                pointerId = 0,
              ),
            )

            assertEquals(
              true,
              PressLocaleProbe.composedUnder != null,
              "the press must have recomposed the fixture — without that there is no settling frame " +
                "to make a claim about",
            )
            assertEquals(
              "de",
              PressLocaleProbe.composedUnder,
              "the settling frame must compose under the preview's localeTag, not the host default",
            )
          } finally {
            session.close()
          }
        } finally {
          java.util.Locale.setDefault(hostDefault)
          host.shutdown()
        }
      }

      /**
       * Issue #3721 — a localized session must not lend its locale to a concurrent unlocalized one.
       *
       * `localeTag` is applied by moving the *process-global* JVM default `Locale` for the duration
       * of a composition. One-shot renders are safe because [DesktopHost] serialises them onto a
       * single render thread, but every held session composes on its own
       * `compose-ai-daemon-interactive-scene-<previewId>` executor — so two sessions can be inside
       * `RenderEngine`'s locale-scoped regions at the same time, and the unlocalized one resolves
       * `stringResource(...)` under the other's language. `rememberResourceEnvironment` caches what
       * it resolves, so a later frame does not reliably correct it.
       *
       * The leak is a window rather than a state, so the test opens it deliberately: the German
       * session parks *inside* its composition (holding the override), and only then is the
       * unlocalized session pressed. Waiting on the parked session first is what makes the failing
       * direction reliable — under the bug the unlocalized press is unblocked and composes within
       * milliseconds of being asked, well inside [LEAK_WINDOW_MS]. The passing direction needs no
       * timing at all: the fix blocks that press until the German frame finishes.
       */
      test("a localized session does not leak its locale to a concurrent session") {
        val outputDir =
          tempFolder.resolve("interactive-concurrent-locale-renders").apply { mkdirs() }
        val host =
          DesktopHost(
            engine = RenderEngine(outputDir = outputDir),
            previewSpecResolver = { previewId ->
              when (previewId) {
                LOCALIZED_PREVIEW_ID -> localeProbeSpec(previewId, localeTag = "de")
                UNLOCALIZED_PREVIEW_ID -> localeProbeSpec(previewId, localeTag = null)
                else -> null
              }
            },
          )
        val hostDefault = java.util.Locale.getDefault()
        host.start()
        try {
          java.util.Locale.setDefault(java.util.Locale.forLanguageTag("en-US"))
          val classLoader = object {}.javaClass.classLoader!!
          val localized =
            host.acquireInteractiveSession(
              previewId = LOCALIZED_PREVIEW_ID,
              classLoader = classLoader,
            )
          val unlocalized =
            host.acquireInteractiveSession(
              previewId = UNLOCALIZED_PREVIEW_ID,
              classLoader = classLoader,
            )
          try {
            localized.render(requestId = RenderHost.nextRequestId())
            unlocalized.render(requestId = RenderHost.nextRequestId())

            // Arm the gate only for the German session's scene thread, then reset so the bootstrap
            // renders above don't count toward what either session observed.
            PressLocaleProbe.reset()
            val gate = java.util.concurrent.CountDownLatch(1)
            val reached = java.util.concurrent.CountDownLatch(1)
            PressLocaleProbe.gate = gate
            PressLocaleProbe.gateReached = reached
            PressLocaleProbe.gateThreadMarker = LOCALIZED_PREVIEW_ID

            val localizedPress = thread { localized.dispatch(press(LOCALIZED_PREVIEW_ID)) }
            try {
              assertTrue(
                reached.await(60, java.util.concurrent.TimeUnit.SECONDS),
                "the localized session must reach its gated composition, or the window this test " +
                  "needs was never opened",
              )

              // The German override is live right now. Press the *other* session from another
              // thread —
              // under the fix this blocks until the gate opens, so it cannot be awaited here.
              val unlocalizedPress = thread { unlocalized.dispatch(press(UNLOCALIZED_PREVIEW_ID)) }
              Thread.sleep(LEAK_WINDOW_MS)
              gate.countDown()
              unlocalizedPress.join(60_000)
            } finally {
              gate.countDown()
              localizedPress.join(60_000)
            }

            val leaked = PressLocaleProbe.observedOn(UNLOCALIZED_PREVIEW_ID)
            assertTrue(
              leaked.isNotEmpty(),
              "the unlocalized session must have composed at all, or this asserts nothing",
            )
            assertEquals(
              emptyList<String>(),
              leaked.filter { it.startsWith("de") },
              "an unlocalized session composed under the concurrent session's locale; saw $leaked",
            )
          } finally {
            unlocalized.close()
            localized.close()
          }
        } finally {
          PressLocaleProbe.reset()
          java.util.Locale.setDefault(hostDefault)
          host.shutdown()
        }
      }

      test("live render advances frame clock with monotonic wall time") {
        val outputDir = tempFolder.resolve("interactive-frame-clock-renders").apply { mkdirs() }
        val frameTimes =
          java.util.ArrayDeque(
            listOf(1_000_000_000L, 1_000_000_000L, 1_300_000_000L, 1_300_000_000L),
          )
        val engine =
          RenderEngine(outputDir = outputDir, frameNanoTime = { frameTimes.removeFirst() })
        val host =
          DesktopHost(
            engine = engine,
            previewSpecResolver = { previewId ->
              if (previewId == FRAME_CLOCK_PREVIEW_ID) {
                RenderSpec(
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "FrameClockSquare",
                  widthPx = 64,
                  heightPx = 64,
                  density = 1.0f,
                  outputBaseName = "frame-clock-square",
                )
              } else null
            },
          )
        host.start()
        try {
          val session =
            host.acquireInteractiveSession(
              previewId = FRAME_CLOCK_PREVIEW_ID,
              classLoader = object {}.javaClass.classLoader ?: ClassLoader.getSystemClassLoader(),
            )
          try {
            val first = session.render(requestId = RenderHost.nextRequestId())
            val firstImage = readPng(File(first.artifact.pathOrNull()!!))
            val redMatch =
              pixelMatchPct(firstImage, expectedRgb = 0xEF5350, perChannelTolerance = 8)
            assertTrue(
              redMatch >= 0.95,
              "expected frame-clock fixture to start red; got ${"%.2f".format(redMatch * 100)}%",
            )

            val second = session.render(requestId = RenderHost.nextRequestId())
            val secondImage = readPng(File(second.artifact.pathOrNull()!!))
            val greenMatch =
              pixelMatchPct(secondImage, expectedRgb = 0x66BB6A, perChannelTolerance = 8)
            assertTrue(
              greenMatch >= 0.95,
              "expected frame-clock fixture to turn green after 300ms of render time; got " +
                "${"%.2f".format(greenMatch * 100)}%",
            )
          } finally {
            session.close()
          }
        } finally {
          host.shutdown()
        }
        assertTrue(frameTimes.isEmpty(), "all injected frame times should be consumed")
      }

      test("acquire throws unsupported when resolver unwired") {
        // No previewSpecResolver passed — host advertises no v2 support and throws
        // UnsupportedOperationException, which `JsonRpcServer.handleInteractiveStart` translates
        // into
        // a clean fall-back to the v1 stateless dispatch path.
        val host =
          DesktopHost(
            engine = RenderEngine(outputDir = tempFolder.resolve("ignored").apply { mkdirs() }),
          )
        host.start()
        try {
          val thrown = runCatching {
            host.acquireInteractiveSession(
              previewId = FIXTURE_PREVIEW_ID,
              classLoader = object {}.javaClass.classLoader!!,
            )
          }
            .exceptionOrNull()
          assertNotNull(
            thrown,
            "DesktopHost without a resolver must throw on acquireInteractiveSession",
          )
          assertTrue(
            thrown is UnsupportedOperationException,
            "expected UnsupportedOperationException; got ${thrown?.javaClass}",
          )
        } finally {
          host.shutdown()
        }
      }

      test("acquire throws unsupported when resolver returns null") {
        val host =
          DesktopHost(
            engine = RenderEngine(outputDir = tempFolder.resolve("ignored").apply { mkdirs() }),
            previewSpecResolver = { _ -> null },
          )
        host.start()
        try {
          val thrown = runCatching {
            host.acquireInteractiveSession(
              previewId = "unknown-preview",
              classLoader = object {}.javaClass.classLoader!!,
            )
          }
            .exceptionOrNull()
          assertTrue(
            thrown is UnsupportedOperationException,
            "expected UnsupportedOperationException for null resolver result; got ${thrown?.javaClass}",
          )
        } finally {
          host.shutdown()
        }
      }

      /**
       * Issue #1784 — a click that carries only a semantic `target` (testTag, no pixel coordinates)
       * is resolved server-side to the target node's centre and dispatched there, flipping the
       * fixture green. The negative control proves the resolution is real: the `target-box` node
       * sits in the top-left corner, so a plain centre click (32,32) misses it and the card stays
       * red — only the resolved centroid (~10,10) hits.
       */
      test("target test tag click resolves to node centre and flips state") {
        val outputDir = tempFolder.resolve("interactive-target-renders").apply { mkdirs() }
        val host = taggedTargetHost(RenderEngine(outputDir = outputDir))
        host.start()
        try {
          val session =
            host.acquireInteractiveSession(
              previewId = TAGGED_TARGET_PREVIEW_ID,
              classLoader = object {}.javaClass.classLoader ?: ClassLoader.getSystemClassLoader(),
            )
          try {
            // Bootstrap render — red.
            val first = session.render(requestId = RenderHost.nextRequestId())
            assertTrue(
              pixelMatchPct(readPng(File(first.artifact.pathOrNull()!!)), 0xEF5350, 8) >= 0.95,
              "fixture must start red",
            )

            // Negative control: a bottom-right corner pixel click misses the top-left target →
            // still
            // red. (Coords stay clear of the target at any render density — the scene renders at
            // ~2×,
            // so the 20dp target spans roughly the top-left 40px; 62,62 is well outside it.)
            session.dispatch(
              InteractiveInputParams(
                frameStreamId = "test-target-corner-miss",
                kind = InteractiveInputKind.CLICK,
                pixelX = 62,
                pixelY = 62,
              ),
            )
            val afterMiss = session.render(requestId = RenderHost.nextRequestId())
            assertTrue(
              pixelMatchPct(readPng(File(afterMiss.artifact.pathOrNull()!!)), 0xEF5350, 8) >= 0.95,
              "opposite-corner click must miss the top-left target-box; card should still be red",
            )

            // The payload: a CLICK with NO pixel coords, only a testTag target.
            session.dispatch(
              InteractiveInputParams(
                frameStreamId = "test-target-tag-hit",
                kind = InteractiveInputKind.CLICK,
                target = SemanticsInputTarget(testTag = "target-box"),
              ),
            )
            val afterHit = session.render(requestId = RenderHost.nextRequestId())
            val greenMatch =
              pixelMatchPct(readPng(File(afterHit.artifact.pathOrNull()!!)), 0x66BB6A, 8)
            assertTrue(
              greenMatch >= 0.95,
              "testTag target must resolve to the corner node's centre and flip green; got " +
                "${"%.2f".format(greenMatch * 100)}% — load-bearing #1784 assertion (resolution ran, " +
                "not a whole-card click).",
            )
          } finally {
            session.close()
          }
        } finally {
          host.shutdown()
        }
      }

      /**
       * Issue #1203 — end-to-end coverage for the desktop `KEY_DOWN` / `KEY_UP` wire shape into a
       * held composition. Mirrors [click_input_flips_state_and_repaints]:
       *
       * 1. **Bootstrap render is red** — `KeyPressColorSquare` paints its `pressed = false` branch.
       * 2. **`KEY_DOWN` with `keyCode = "29"` (Android `KEYCODE_A`) reaches the composition** —
       *    routed through [DesktopInteractiveSession.dispatch] → `BaseComposeScene.sendKeyEvent` →
       *    the focused node's `Modifier.onKeyEvent` lambda flips `pressed = true`.
       * 3. **`remember` state survives across renders** — the second render paints green, which is
       *    only true if the held scene persisted the mutation. Same load-bearing assertion as the
       *    click test, applied to the keyboard surface.
       *
       * Counterpart to the harness scenario `SInteractiveKeyDispatch` from the issue's acceptance
       * criteria, run in-process here so we exercise the Skiko `sendKeyEvent` translation table
       * without paying the subprocess + baseline-PNG cost of real-mode harness tests.
       */
      test("key down input flips state and repaints") {
        val outputDir = tempFolder.resolve("interactive-key-renders").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val host =
          DesktopHost(
            engine = engine,
            previewSpecResolver = { previewId ->
              if (previewId == KEY_PRESS_PREVIEW_ID) {
                RenderSpec(
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "KeyPressColorSquare",
                  widthPx = 64,
                  heightPx = 64,
                  density = 1.0f,
                  outputBaseName = "key-press-color-square",
                )
              } else null
            },
          )
        host.start()
        try {
          val session =
            host.acquireInteractiveSession(
              previewId = KEY_PRESS_PREVIEW_ID,
              classLoader = object {}.javaClass.classLoader ?: ClassLoader.getSystemClassLoader(),
            )
          try {
            // Bootstrap render — no key dispatched yet, `pressed = false` so the box is red.
            val first = session.render(requestId = RenderHost.nextRequestId())
            assertNotNull(first.artifact.pathOrNull(), "first render must produce a pngPath")
            val firstImage = readPng(File(first.artifact.pathOrNull()!!))
            val redMatch =
              pixelMatchPct(firstImage, expectedRgb = 0xEF5350, perChannelTolerance = 8)
            assertTrue(
              redMatch >= 0.95,
              "expected ≥ 95% red pixels on bootstrap render; got ${"%.2f".format(redMatch * 100)}%",
            )

            // Dispatch KEY_DOWN(KEYCODE_A) — wire format is the Android `KEYCODE_*` int as a
            // decimal string; the desktop session translates through `androidKeycodeToComposeKey`
            // to the Skiko `Key.A` constant. `KEYCODE_A == 29` per `InteractiveKeyCodes`.
            session.dispatch(
              InteractiveInputParams(
                frameStreamId = "test-stream-key-1",
                kind = InteractiveInputKind.KEY_DOWN,
                keyCode = "29",
              ),
            )

            // Re-render — `Modifier.onKeyEvent` should have flipped `pressed = true` and the box
            // should paint green. Load-bearing for the issue #1203 contract: without the new
            // dispatch wiring this would still be red (the old no-op branch).
            val second = session.render(requestId = RenderHost.nextRequestId())
            assertNotNull(second.artifact.pathOrNull(), "second render must produce a pngPath")
            val secondImage = readPng(File(second.artifact.pathOrNull()!!))
            val greenMatch =
              pixelMatchPct(secondImage, expectedRgb = 0x66BB6A, perChannelTolerance = 8)
            assertTrue(
              greenMatch >= 0.95,
              "expected ≥ 95% green pixels after KEY_DOWN(KEYCODE_A); got " +
                "${"%.2f".format(greenMatch * 100)}% — this is the load-bearing #1203 assertion " +
                "(daemon side wire shape went from no-op to real Skiko sendKeyEvent).",
            )
          } finally {
            session.close()
          }
        } finally {
          host.shutdown()
        }
        assertFalse(
          host.renderThreadInterrupted,
          "render thread must not observe an InterruptedException",
        )
      }

      /**
       * Issue #1203 — unmapped keycodes drop silently. A forward-looking client that sends a key
       * outside the translation table (e.g. `F13`) shouldn't crash the dispatch loop or flip the
       * fixture state; the second render must still be red.
       */
      test("key down with unmapped keycode is a silent no op") {
        val outputDir = tempFolder.resolve("interactive-key-unmapped-renders").apply { mkdirs() }
        val engine = RenderEngine(outputDir = outputDir)
        val host =
          DesktopHost(
            engine = engine,
            previewSpecResolver = { previewId ->
              if (previewId == KEY_PRESS_PREVIEW_ID) {
                RenderSpec(
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "KeyPressColorSquare",
                  widthPx = 64,
                  heightPx = 64,
                  density = 1.0f,
                  outputBaseName = "key-press-unmapped",
                )
              } else null
            },
          )
        host.start()
        try {
          val session =
            host.acquireInteractiveSession(
              previewId = KEY_PRESS_PREVIEW_ID,
              classLoader = object {}.javaClass.classLoader ?: ClassLoader.getSystemClassLoader(),
            )
          try {
            // Bootstrap.
            val first = session.render(requestId = RenderHost.nextRequestId())
            assertNotNull(first.artifact.pathOrNull())

            // Dispatch a wire keycode that the desktop translation table doesn't cover (Android
            // `KEYCODE_F13 == 183`; intentionally outside `InteractiveKeyCodes`). Must NOT throw,
            // must NOT mutate composition state.
            session.dispatch(
              InteractiveInputParams(
                frameStreamId = "test-stream-key-unmapped",
                kind = InteractiveInputKind.KEY_DOWN,
                keyCode = "183",
              ),
            )

            val second = session.render(requestId = RenderHost.nextRequestId())
            assertNotNull(second.artifact.pathOrNull())
            val secondImage = readPng(File(second.artifact.pathOrNull()!!))
            val redMatch =
              pixelMatchPct(secondImage, expectedRgb = 0xEF5350, perChannelTolerance = 8)
            assertTrue(
              redMatch >= 0.95,
              "unmapped keycode must not flip state; expected ≥ 95% red; got " +
                "${"%.2f".format(redMatch * 100)}%",
            )
          } finally {
            session.close()
          }
        } finally {
          host.shutdown()
        }
      }
    }
}

private const val FIXTURE_PREVIEW_ID = "click-toggle-square"

private const val FRAME_CLOCK_PREVIEW_ID = "frame-clock-square"

private const val HIGH_DENSITY_TARGET_PREVIEW_ID = "high-density-click-target-square"

private const val KEY_PRESS_PREVIEW_ID = "key-press-color-square"

private const val PRESS_LOCALE_PREVIEW_ID = "press-locale-probe-square"

private const val LOCALIZED_PREVIEW_ID = "locale-probe-localized"

private const val UNLOCALIZED_PREVIEW_ID = "locale-probe-unlocalized"

/**
 * How long the unlocalized press is left running while the localized session holds the override.
 * Only the *failing* direction depends on it: an unblocked press composes within milliseconds, so
 * this is orders of magnitude more than a real leak needs.
 */
private const val LEAK_WINDOW_MS = 2_000L

private const val TAGGED_TARGET_PREVIEW_ID = "tagged-click-target-square"

private fun localeProbeSpec(previewId: String, localeTag: String?) =
  RenderSpec(
    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
    functionName = "PressLocaleProbeSquare",
    widthPx = 64,
    heightPx = 64,
    localeTag = localeTag,
    outputBaseName = previewId,
  )

private fun press(streamId: String) =
  InteractiveInputParams(
    frameStreamId = streamId,
    kind = InteractiveInputKind.POINTER_DOWN,
    pixelX = 32,
    pixelY = 32,
    pointerId = 0,
  )

private fun taggedTargetHost(engine: RenderEngine): DesktopHost =
  DesktopHost(
    engine = engine,
    previewSpecResolver = { previewId ->
      if (previewId == TAGGED_TARGET_PREVIEW_ID) {
        RenderSpec(
          className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
          functionName = "TaggedClickTargetSquare",
          widthPx = 64,
          heightPx = 64,
          density = 1.0f,
          outputBaseName = "tagged-click-target-square",
        )
      } else null
    },
  )

private fun readPng(file: File): java.awt.image.BufferedImage {
  assertTrue(file.exists(), "rendered PNG must exist on disk: ${file.absolutePath}")
  assertTrue(file.length() > 0, "rendered PNG must be non-empty")
  val bytes = file.readBytes()
  val img =
    ByteArrayInputStream(bytes).use { ImageIO.read(it) }
      ?: error("PNG must decode via javax.imageio: ${file.absolutePath}")
  return img
}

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
