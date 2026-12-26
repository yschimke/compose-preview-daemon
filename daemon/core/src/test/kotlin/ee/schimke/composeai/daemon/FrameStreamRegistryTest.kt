package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.StreamCodec
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies the per-stream state machine that drives `composestream/1` emission. These cover the
 * four buttery-rendering invariants that make the new protocol smoother than the existing `<img
 * src=…>` swap path:
 * - dedup heartbeats save the encode + base64 round-trip when bytes don't change;
 * - the fps gate caps emit cadence so a slider drag doesn't drown the writer queue;
 * - visibility=false downshifts to keyframes-only without tearing down the held session;
 * - flipping visibility back to true marks the next emitted frame as a keyframe so the client's
 *   `requestAnimationFrame` painter has a fresh anchor on scroll-into-view.
 */
val FrameStreamRegistryTest by testSuite {
  testFixture {
    object {
      val readerThatAlwaysWorks: (String) -> ByteArray? = { constantBytes }
    }
  }
    .asContextForEach {
      test("in memory bytes are used without touching the file") {
        // #4283 — the server already holds the frame (it hashes every one for dedup), so the
        // registry
        // base64s those bytes instead of re-reading the PNG it was just handed a hash of. A reader
        // that
        // fails the test if called pins that: before this, a live frame cost three reads of one
        // file.
        var reads = 0
        val registry =
          FrameStreamRegistry(
            clock = { 0L },
            pngBytesReader = {
              reads++
              null
            },
          )
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)

        val frame =
          registry
            .consumeForPreview("preview-A", "/x.png", "hash-1", 320, 480, pngBytes = constantBytes)
            .single()

        assertEquals(0, reads)
        assertEquals(StreamCodec.PNG, frame.codec)
        assertEquals(
          java.util.Base64.getEncoder().encodeToString(constantBytes),
          frame.payloadBase64,
        )
        assertEquals(320, frame.widthPx)
        assertEquals(480, frame.heightPx)
      }

      test("without in memory bytes the file is still read") {
        // The path callers that don't hold the frame (and every pre-#4283 call site) still take.
        var reads = 0
        val registry =
          FrameStreamRegistry(
            clock = { 0L },
            pngBytesReader = {
              reads++
              constantBytes
            },
          )
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)
        registry.register("s2", "preview-A", StreamCodec.PNG, maxFps = null)

        val frames = registry.consumeForPreview("preview-A", "/x.png", "hash-1", 1, 1)

        assertEquals(2, frames.size)
        assertEquals(1, reads, "two streams on one preview share a single read")
      }

      test("negotiate codec downgrades unsupported to png") {
        val registry =
          FrameStreamRegistry(
            pngBytesReader = readerThatAlwaysWorks,
            supportedCodecs = setOf(StreamCodec.PNG),
          )
        assertEquals(StreamCodec.PNG, registry.negotiateCodec(StreamCodec.WEBP))
        assertEquals(StreamCodec.PNG, registry.negotiateCodec(null))
      }

      test("negotiate codec passes through supported") {
        val registry =
          FrameStreamRegistry(
            pngBytesReader = readerThatAlwaysWorks,
            supportedCodecs = setOf(StreamCodec.PNG, StreamCodec.WEBP),
          )
        assertEquals(StreamCodec.WEBP, registry.negotiateCodec(StreamCodec.WEBP))
      }

      test("first frame after register is keyframe with payload") {
        val registry = FrameStreamRegistry(clock = { 0L }, pngBytesReader = readerThatAlwaysWorks)
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)

        val frames = registry.consumeForPreview("preview-A", "/x.png", "hash-1", 320, 480)

        assertEquals(1, frames.size)
        val f = frames.single()
        assertEquals("s1", f.frameStreamId)
        assertEquals(1L, f.seq)
        assertTrue(f.keyframe, "first frame must be flagged as a keyframe")
        assertEquals(StreamCodec.PNG, f.codec)
        assertNotNull(f.payloadBase64, "first frame must carry payload bytes")
      }

      test("byte identical followup emits unchanged heartbeat") {
        val registry = FrameStreamRegistry(clock = { 0L }, pngBytesReader = readerThatAlwaysWorks)
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)
        registry.consumeForPreview("preview-A", "/x.png", "hash-A", 1, 1)

        val frames = registry.consumeForPreview("preview-A", "/x.png", "hash-A", 1, 1)

        assertEquals(1, frames.size)
        val f = frames.single()
        assertEquals(2L, f.seq)
        assertNull(f.codec, "dedup heartbeat must not carry a codec")
        assertNull(f.payloadBase64, "dedup heartbeat must not carry a payload")
        assertFalse(f.keyframe)
        assertFalse(f.final)
      }

      test("fps cap drops frames inside min interval") {
        var now = 1000L
        val registry = FrameStreamRegistry(clock = { now }, pngBytesReader = readerThatAlwaysWorks)
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = 10) // 100ms min interval

        // First frame fires.
        val a = registry.consumeForPreview("preview-A", "/x.png", "hash-1", 1, 1)
        assertEquals(1, a.size)

        // 50ms later — under the cap, must drop entirely.
        now += 50
        val b = registry.consumeForPreview("preview-A", "/x.png", "hash-2", 1, 1)
        assertTrue(b.isEmpty(), "frame inside the fps min-interval must be dropped, got $b")

        // 60ms more — total 110ms since first; over the cap, must emit.
        now += 60
        val c = registry.consumeForPreview("preview-A", "/x.png", "hash-3", 1, 1)
        assertEquals(1, c.size)
        assertEquals(2L, c.single().seq) // seq increments only on emitted frames
      }

      test("visibility off throttles to one fps by default") {
        var now = 0L
        val registry = FrameStreamRegistry(clock = { now }, pngBytesReader = readerThatAlwaysWorks)
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)
        registry.consumeForPreview("preview-A", "/x.png", "h1", 1, 1) // first frame

        registry.setVisibility("s1", visible = false, fps = null)

        // 500ms later — under 1 fps cap, drop.
        now = 500
        val drop = registry.consumeForPreview("preview-A", "/x.png", "h2", 1, 1)
        assertTrue(drop.isEmpty(), "hidden stream must drop sub-1Hz frame, got $drop")

        // 1100ms later — over 1 fps cap, emit.
        now = 1100
        val emit = registry.consumeForPreview("preview-A", "/x.png", "h3", 1, 1)
        assertEquals(1, emit.size)
      }

      test("visibility returning true marks next frame keyframe") {
        var now = 0L
        val registry = FrameStreamRegistry(clock = { now }, pngBytesReader = readerThatAlwaysWorks)
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)
        registry.consumeForPreview("preview-A", "/x.png", "h1", 1, 1) // first keyframe

        now = 100
        val followup = registry.consumeForPreview("preview-A", "/x.png", "h2", 1, 1)
        assertFalse(followup.single().keyframe, "subsequent frame is not a keyframe")

        registry.setVisibility("s1", visible = false, fps = null)
        registry.setVisibility("s1", visible = true, fps = null) // back into viewport

        now = 5000
        val onScrollBack = registry.consumeForPreview("preview-A", "/x.png", "h3", 1, 1)
        assertEquals(1, onScrollBack.size)
        assertTrue(
          onScrollBack.single().keyframe,
          "frame after scroll-back-into-view must be flagged keyframe so the client repaints",
        )
      }

      test("stop emits final frame marker then idempotent") {
        val registry = FrameStreamRegistry(clock = { 0L }, pngBytesReader = readerThatAlwaysWorks)
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)
        registry.consumeForPreview("preview-A", "/x.png", "h1", 1, 1)

        val finalFrame = registry.finalFrameOnStop("s1")
        assertNotNull(finalFrame)
        assertTrue(finalFrame!!.final, "final marker must carry final=true")
        assertNull(finalFrame.codec)
        assertNull(finalFrame.payloadBase64)

        val unregistered = registry.unregister("s1")
        assertNotNull(unregistered)

        // Subsequent stop is a no-op on an unknown id.
        val secondStop = registry.finalFrameOnStop("s1")
        assertNull(secondStop)
        val secondUnregister = registry.unregister("s1")
        assertNull(secondUnregister)
      }

      test("multiple streams on same preview get independent seq and dedup") {
        val registry = FrameStreamRegistry(clock = { 0L }, pngBytesReader = readerThatAlwaysWorks)
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)
        registry.register("s2", "preview-A", StreamCodec.PNG, maxFps = null)

        val frames = registry.consumeForPreview("preview-A", "/x.png", "h1", 1, 1)
        assertEquals(2, frames.size)
        val byStream = frames.associateBy { it.frameStreamId }
        assertEquals(1L, byStream["s1"]!!.seq)
        assertEquals(1L, byStream["s2"]!!.seq)
        // Each stream's first frame is a keyframe.
        assertTrue(byStream["s1"]!!.keyframe)
        assertTrue(byStream["s2"]!!.keyframe)
      }

      test("unreadable png path emits heartbeat not error") {
        val registry =
          FrameStreamRegistry(
            clock = { 0L },
            pngBytesReader = { _ -> null }, // simulates file that vanished or stub host
          )
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)

        val frames = registry.consumeForPreview("preview-A", "/missing.png", "hash-x", 1, 1)
        assertEquals(1, frames.size)
        val f = frames.single()
        // No bytes available → degrade to heartbeat. The legacy renderFinished path still flows.
        assertNull(f.codec)
        assertNull(f.payloadBase64)
      }

      test("has streams for returns false for unrelated preview") {
        val registry = FrameStreamRegistry(pngBytesReader = readerThatAlwaysWorks)
        registry.register("s1", "preview-A", StreamCodec.PNG, maxFps = null)
        assertTrue(registry.hasStreamsFor("preview-A"))
        assertFalse(registry.hasStreamsFor("preview-B"))
        registry.unregister("s1")
        assertFalse(registry.hasStreamsFor("preview-A"))
      }

      // ---- consumeForStream (XR render service: externally-produced base64 frames) ----
      test("consume for stream first frame is keyframe with payload") {
        val registry = FrameStreamRegistry(clock = { 0L })
        registry.register("xr1", "xr-A", StreamCodec.PNG, maxFps = null)

        val f = registry.consumeForStream("xr1", "AAAA", 64, 48)

        assertNotNull(f)
        assertEquals(1L, f!!.seq)
        assertEquals(StreamCodec.PNG, f.codec)
        assertTrue(f.keyframe)
        assertEquals("AAAA", f.payloadBase64)
      }

      test("consume for stream dedups identical payload to heartbeat") {
        val registry = FrameStreamRegistry(clock = { 0L })
        registry.register("xr1", "xr-A", StreamCodec.PNG, maxFps = null)

        registry.consumeForStream("xr1", "SAME", 64, 48)
        val second = registry.consumeForStream("xr1", "SAME", 64, 48)

        assertNotNull(second)
        assertEquals(2L, second!!.seq)
        assertNull(second.codec, "identical payload must downgrade to a heartbeat")
        assertNull(second.payloadBase64)
        assertFalse(second.keyframe)
      }

      test("consume for stream fps gate drops frames within interval") {
        var now = 0L
        val registry = FrameStreamRegistry(clock = { now })
        registry.register("xr1", "xr-A", StreamCodec.PNG, maxFps = 10) // 100ms min interval

        assertNotNull(registry.consumeForStream("xr1", "f1", 64, 48))
        now = 50 // < 100ms
        assertNull(
          registry.consumeForStream("xr1", "f2", 64, 48),
          "within the fps interval the frame is dropped",
        )
        now = 150 // >= 100ms since the last emit
        assertNotNull(registry.consumeForStream("xr1", "f3", 64, 48))
      }

      test("consume for stream unknown stream returns null") {
        val registry = FrameStreamRegistry(clock = { 0L })
        assertNull(registry.consumeForStream("nope", "x", 64, 48))
      }

      test("consume for stream keyframe again after visibility flips back") {
        val registry = FrameStreamRegistry(clock = { 0L })
        registry.register("xr1", "xr-A", StreamCodec.PNG, maxFps = null)
        assertTrue(registry.consumeForStream("xr1", "a", 64, 48)!!.keyframe)
        // A changed frame mid-stream is not a keyframe.
        assertFalse(registry.consumeForStream("xr1", "b", 64, 48)!!.keyframe)

        registry.setVisibility("xr1", visible = false, fps = null)
        registry.setVisibility("xr1", visible = true, fps = null)
        assertTrue(
          registry.consumeForStream("xr1", "c", 64, 48)!!.keyframe,
          "first frame after re-show must be a keyframe",
        )
      }

      test("consume for stream pending keyframe overrides dedup after reshow") {
        val registry = FrameStreamRegistry(clock = { 0L })
        registry.register("xr1", "xr-A", StreamCodec.PNG, maxFps = null)
        registry.consumeForStream("xr1", "SAME", 64, 48) // establishes lastHash

        registry.setVisibility("xr1", visible = false, fps = null)
        registry.setVisibility("xr1", visible = true, fps = null)

        // Identical payload after scroll-back must still deliver the keyframe anchor, not a
        // heartbeat.
        val f = registry.consumeForStream("xr1", "SAME", 64, 48)
        assertNotNull(f)
        assertTrue(f!!.keyframe)
        assertEquals(StreamCodec.PNG, f.codec)
        assertEquals("SAME", f.payloadBase64)
      }
    }
}

private val constantBytes = byteArrayOf(1, 2, 3, 4, 5)
