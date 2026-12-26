package ee.schimke.composeai.daemon.bridge

import de.infix.testBalloon.framework.core.testSuite
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Wire-shape coverage for the v3 Android-interactive bridge primitives (INTERACTIVE-ANDROID.md § 3,
 * PR A scope). The held-rule loop and host-side `AndroidInteractiveSession` land in PR B — here we
 * only verify that the cross-classloader handoff surface itself is wired correctly:
 *
 * * [InteractiveCommand] is a sealed family carrying only `java.*` types and bridge-package types,
 *   so it crosses the Robolectric do-not-acquire boundary unchanged.
 * * [SandboxSlot.interactiveCommands] enqueues and dequeues each variant in FIFO order.
 * * [DaemonHostBridge.reset] drains every slot's interactive queue and re-points slot 0 at a fresh
 *   `LinkedBlockingQueue`-equivalent (i.e. a leftover command from a previous host lifecycle cannot
 *   leak into the next `start`).
 * * [DaemonHostBridge.configureSlotCount] allocates `interactiveCommands` for every standalone
 *   slot, so a v3-capable `sandboxCount=2` configuration has a queue on slot 1.
 *
 * Plain JUnit (no `@RunWith(SandboxHoldingRunner::class)`) — the bridge is host-side state, not
 * sandboxed; the do-not-acquire rule only applies inside Robolectric's `InstrumentingClassLoader`.
 */
val InteractiveCommandTest by testSuite {
  testFixture {
    object {
      fun tearDown() {
        // Subsequent tests in the suite (e.g. `RobolectricHostTest`) start from
        // `DaemonHostBridge.reset()` themselves, but resetting here too keeps the per-test
        // isolation
        // explicit and makes `slotsRef` shrink back to slot 0 between cases in this file.
        DaemonHostBridge.reset()
      }
    }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("queue round trips every variant in fifo order") {
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        val startLatch = CountDownLatch(1)
        val startError = AtomicReference<Throwable?>(null)
        val dispatchLatch = CountDownLatch(1)
        val dispatchError = AtomicReference<Throwable?>(null)
        val closeLatch = CountDownLatch(1)

        val start =
          InteractiveCommand.Start(
            streamId = "stream-A",
            previewClassName = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
            previewFunctionName = "RedSquare",
            widthPx = 320,
            heightPx = 320,
            density = 2.0f,
            backgroundColor = 0L,
            showBackground = true,
            device = null,
            outputBaseName = "stream-A-frame",
            replyLatch = startLatch,
            replyError = startError,
            wrapperClassName = "com.example.SharedTransitionPreviewWrapper",
            themeProviderFqn = "com.example.DarkThemePreviewWrapper",
          )
        val dispatch =
          InteractiveCommand.Dispatch(
            streamId = "stream-A",
            kind = "click",
            pixelX = 160,
            pixelY = 160,
            replyLatch = dispatchLatch,
            replyError = dispatchError,
          )
        val render = InteractiveCommand.Render(streamId = "stream-A", requestId = 42L)
        val close = InteractiveCommand.Close(streamId = "stream-A", replyLatch = closeLatch)

        slot.interactiveCommands.put(start)
        slot.interactiveCommands.put(dispatch)
        slot.interactiveCommands.put(render)
        slot.interactiveCommands.put(close)

        val drained = mutableListOf<InteractiveCommand>()
        while (true) {
          val next = slot.interactiveCommands.poll(1, TimeUnit.SECONDS) ?: break
          drained.add(next)
          if (drained.size == 4) break
        }

        assertEquals(listOf<InteractiveCommand>(start, dispatch, render, close), drained)
        assertTrue(
          slot.interactiveCommands.isEmpty(),
          "queue should be empty after draining all four commands",
        )
        // Reply scaffolding round-trips — i.e. the same latch / AtomicReference instances we put in
        // come back out by reference, not via copy. PR B's session class relies on this for the
        // host-side await semantics.
        val drainedStart = drained[0] as InteractiveCommand.Start
        assertSame(startLatch, drainedStart.replyLatch)
        assertSame(startError, drainedStart.replyError)
        assertNull(drainedStart.replyError.get(), "replyError defaults to null")
        assertEquals("com.example.SharedTransitionPreviewWrapper", drainedStart.wrapperClassName)
        assertEquals("com.example.DarkThemePreviewWrapper", drainedStart.themeProviderFqn)
      }

      test("reset clears leftover interactive commands") {
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        slot.interactiveCommands.put(
          InteractiveCommand.Render(streamId = "stream-leftover", requestId = 1L),
        )
        assertEquals(1, slot.interactiveCommands.size)

        DaemonHostBridge.reset()

        val slotAfterReset = DaemonHostBridge.slot(0)
        assertSame(
          slot,
          slotAfterReset,
          "slot 0's instance is stable across reset (legacy aliasing contract)",
        )
        assertTrue(
          slotAfterReset.interactiveCommands.isEmpty(),
          "reset must drain leftover interactive commands so a previous host lifecycle does not " +
            "leak Start/Dispatch/Close into the next session",
        )
      }

      test("configure slot count allocates interactive queue per slot") {
        DaemonHostBridge.reset()

        DaemonHostBridge.configureSlotCount(2)
        val slot0 = DaemonHostBridge.slot(0)
        val slot1 = DaemonHostBridge.slot(1)

        assertNotSame(
          slot0.interactiveCommands,
          slot1.interactiveCommands,
          "standalone slot 1 must have its own interactive queue distinct from slot 0's",
        )
        val cmd = InteractiveCommand.Render(streamId = "stream-pinned-to-slot-1", requestId = 99L)
        slot1.interactiveCommands.put(cmd)
        assertTrue(
          slot0.interactiveCommands.isEmpty(),
          "enqueue on slot 1 must not appear on slot 0 — sandbox-pool isolation",
        )
        assertEquals(cmd, slot1.interactiveCommands.poll(1, TimeUnit.SECONDS))
      }

      test("dispatch state save round trips through the bridge") {
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        val replyLatch = CountDownLatch(1)
        val replyError = AtomicReference<Throwable?>(null)
        val replyApplied = AtomicBoolean(false)
        val cmd =
          InteractiveCommand.DispatchStateSave(
            streamId = "stream-A",
            checkpointId = "before",
            replyLatch = replyLatch,
            replyError = replyError,
            replyApplied = replyApplied,
          )
        slot.interactiveCommands.put(cmd)

        val drained = slot.interactiveCommands.poll(1, TimeUnit.SECONDS)
        assertSame(cmd, drained, "queue must round-trip the same instance, not a copy")
        val asSave = drained as InteractiveCommand.DispatchStateSave
        assertEquals("before", asSave.checkpointId)
        assertSame(replyLatch, asSave.replyLatch)
        assertSame(replyApplied, asSave.replyApplied)
      }

      test("dispatch state restore round trips through the bridge") {
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        val replyLatch = CountDownLatch(1)
        val replyError = AtomicReference<Throwable?>(null)
        val replyApplied = AtomicBoolean(false)
        val cmd =
          InteractiveCommand.DispatchStateRestore(
            streamId = "stream-A",
            checkpointId = "before",
            replyLatch = replyLatch,
            replyError = replyError,
            replyApplied = replyApplied,
          )
        slot.interactiveCommands.put(cmd)

        val drained = slot.interactiveCommands.poll(1, TimeUnit.SECONDS)
        assertSame(cmd, drained, "queue must round-trip the same instance, not a copy")
        val asRestore = drained as InteractiveCommand.DispatchStateRestore
        assertEquals("before", asRestore.checkpointId)
        assertSame(replyLatch, asRestore.replyLatch)
        assertSame(replyApplied, asRestore.replyApplied)
      }

      test("dispatch state recreate round trips through the bridge") {
        // Pin the cross-classloader contract for the new variant: only `java.*` types in the
        // payload, round-trips through `interactiveCommands` by reference. Parameterless — the
        // recreate target is the held composition this stream is driving.
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        val replyLatch = CountDownLatch(1)
        val replyError = AtomicReference<Throwable?>(null)
        val replyApplied = AtomicBoolean(false)
        val cmd =
          InteractiveCommand.DispatchStateRecreate(
            streamId = "stream-A",
            replyLatch = replyLatch,
            replyError = replyError,
            replyApplied = replyApplied,
          )
        slot.interactiveCommands.put(cmd)

        val drained = slot.interactiveCommands.poll(1, TimeUnit.SECONDS)
        assertSame(cmd, drained, "queue must round-trip the same instance, not a copy")
        val asRecreate = drained as InteractiveCommand.DispatchStateRecreate
        assertSame(replyLatch, asRecreate.replyLatch)
        assertSame(replyError, asRecreate.replyError)
        assertSame(replyApplied, asRecreate.replyApplied)
        assertNull(asRecreate.replyError.get(), "replyError defaults to null")
        assertFalse(asRecreate.replyApplied.get(), "replyApplied defaults to false")
      }

      test("dispatch preview reload round trips through the bridge") {
        // Pin the cross-classloader contract for the new variant: only `java.*` types in the
        // payload, round-trips through `interactiveCommands` by reference. No event-specific fields
        // — reload is parameterless; the held composition is implicit.
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        val replyLatch = CountDownLatch(1)
        val replyError = AtomicReference<Throwable?>(null)
        val replyApplied = AtomicBoolean(false)
        val cmd =
          InteractiveCommand.DispatchPreviewReload(
            streamId = "stream-A",
            replyLatch = replyLatch,
            replyError = replyError,
            replyApplied = replyApplied,
          )
        slot.interactiveCommands.put(cmd)

        val drained = slot.interactiveCommands.poll(1, TimeUnit.SECONDS)
        assertSame(cmd, drained, "queue must round-trip the same instance, not a copy")
        val asReload = drained as InteractiveCommand.DispatchPreviewReload
        assertSame(replyLatch, asReload.replyLatch)
        assertSame(replyError, asReload.replyError)
        assertSame(replyApplied, asReload.replyApplied)
        assertNull(asReload.replyError.get(), "replyError defaults to null")
        assertFalse(asReload.replyApplied.get(), "replyApplied defaults to false")
      }

      test("dispatch lifecycle round trips through the bridge") {
        // Pin the cross-classloader contract for the new variant: only `java.*` types in the
        // payload, round-trips through `interactiveCommands` by reference (so the host's latch /
        // atomic refs come back out unchanged for the await pattern). Mirrors
        // `dispatchSemanticsActionRoundTripsThroughTheBridge` for the lifecycle variant.
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        val replyLatch = CountDownLatch(1)
        val replyError = AtomicReference<Throwable?>(null)
        val replyApplied = AtomicBoolean(false)
        val cmd =
          InteractiveCommand.DispatchLifecycle(
            streamId = "stream-A",
            lifecycleEvent = "pause",
            replyLatch = replyLatch,
            replyError = replyError,
            replyApplied = replyApplied,
          )
        slot.interactiveCommands.put(cmd)

        val drained = slot.interactiveCommands.poll(1, TimeUnit.SECONDS)
        assertSame(cmd, drained, "queue must round-trip the same instance, not a copy")
        val asLifecycle = drained as InteractiveCommand.DispatchLifecycle
        assertSame(replyLatch, asLifecycle.replyLatch)
        assertSame(replyError, asLifecycle.replyError)
        assertSame(replyApplied, asLifecycle.replyApplied)
        assertNull(asLifecycle.replyError.get(), "replyError defaults to null")
        assertFalse(asLifecycle.replyApplied.get(), "replyApplied defaults to false")
      }

      test("dispatch navigation round trips through the bridge") {
        // Pin the cross-classloader contract for the new variant: only `java.*` / primitive types
        // in
        // the payload, round-trips through `interactiveCommands` by reference (so the host's latch
        // /
        // atomic refs come back out unchanged for the await pattern).
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        val replyLatch = CountDownLatch(1)
        val replyError = AtomicReference<Throwable?>(null)
        val replyApplied = AtomicBoolean(false)
        val cmd =
          InteractiveCommand.DispatchNavigation(
            streamId = "stream-A",
            actionKind = "deepLink",
            deepLinkUri = "app://route/home",
            backProgress = null,
            backEdge = null,
            replyLatch = replyLatch,
            replyError = replyError,
            replyApplied = replyApplied,
          )
        slot.interactiveCommands.put(cmd)

        val drained = slot.interactiveCommands.poll(1, TimeUnit.SECONDS)
        assertSame(cmd, drained, "queue must round-trip the same instance, not a copy")
        val asNav = drained as InteractiveCommand.DispatchNavigation
        assertSame(replyLatch, asNav.replyLatch)
        assertSame(replyError, asNav.replyError)
        assertSame(replyApplied, asNav.replyApplied)
        assertEquals("deepLink", asNav.actionKind)
        assertEquals("app://route/home", asNav.deepLinkUri)
        assertNull(asNav.replyError.get(), "replyError defaults to null")
        assertFalse(asNav.replyApplied.get(), "replyApplied defaults to false")
      }

      test("dispatch semantics action round trips through the bridge") {
        // Pin the cross-classloader contract for the new variant: only `java.*` types in the
        // payload,
        // round-trips through `interactiveCommands` by reference (so the host's latch / atomic refs
        // come back out unchanged for the await pattern). Mirrors the assertion shape the input
        // `Dispatch` variant gets in `queueRoundTripsEveryVariantInFifoOrder`.
        DaemonHostBridge.reset()
        val slot = DaemonHostBridge.slot(0)
        val replyLatch = CountDownLatch(1)
        val replyError = AtomicReference<Throwable?>(null)
        val replyMatched = AtomicBoolean(false)
        val cmd =
          InteractiveCommand.DispatchSemanticsAction(
            streamId = "stream-A",
            actionKind = "click",
            nodeContentDescription = "Save",
            replyLatch = replyLatch,
            replyError = replyError,
            replyMatched = replyMatched,
          )
        slot.interactiveCommands.put(cmd)

        val drained = slot.interactiveCommands.poll(1, TimeUnit.SECONDS)
        assertSame(cmd, drained, "queue must round-trip the same instance, not a copy")
        val asAction = drained as InteractiveCommand.DispatchSemanticsAction
        assertSame(replyLatch, asAction.replyLatch)
        assertSame(replyError, asAction.replyError)
        assertSame(replyMatched, asAction.replyMatched)
        assertNull(asAction.replyError.get(), "replyError defaults to null")
        assertFalse(asAction.replyMatched.get(), "replyMatched defaults to false")
      }
    }
}
