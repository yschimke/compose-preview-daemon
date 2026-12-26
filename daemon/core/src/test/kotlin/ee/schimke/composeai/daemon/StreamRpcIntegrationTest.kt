package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * End-to-end RPC tests for the `composestream/1` surface — `stream/start`, `stream/stop`,
 * `stream/visibility`, `streamFrame`. Mirrors the [InteractiveRpcIntegrationTest] harness structure
 * (piped streams, deterministic byte-aware FakeHost) so we cover the same regressions the live UI
 * hits in production.
 *
 * Covers:
 * 1. `stream/start` returns a `frameStreamId` plus a chosen codec; the first input pushes a
 *    `streamFrame` carrying the bytes inline (base64) with seq=1, codec=png, keyframe=true.
 * 2. Byte-identical follow-up frames downgrade to a heartbeat (`codec` and `payloadBase64` both
 *    null on the wire).
 * 3. `stream/stop` is idempotent and emits a `final=true` marker so the client can release decoder
 *    state.
 * 4. `stream/visibility` flipping to `visible:false` throttles emission; flipping back to
 *    `visible:true` marks the next emitted frame as a `keyframe`.
 * 5. Multi-stream: two concurrent `stream/start`s targeting the same preview both receive
 *    independently-sequenced frames per render.
 */
val StreamRpcIntegrationTest by testSuite {
  testFixture {
    object {
      val resourcesToClose = mutableListOf<AutoCloseable>()

      fun teardown() {
        resourcesToClose.reversed().forEach { runCatching { it.close() } }
      }
    }
  }
    .closeWith { teardown() }
    .asContextForEach {
      test(
        "start then input emits stream frame with payload seq and keyframe",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":10,"method":"stream/start","params":{"previewId":"preview-A"}}""",
        )
        val resp = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 10 }!!
        val streamId = resp["result"]!!.jsonObject["frameStreamId"]!!.jsonPrimitive.contentOrNull!!
        assertEquals(
          "png",
          resp["result"]!!.jsonObject["codec"]?.jsonPrimitive?.contentOrNull,
          "default-negotiated codec must be png since the daemon's only encoder is PNG",
        )

        // Drive a frame via interactive/input — the streaming layer rides on top of the same held
        // session, so a single input produces one renderFinished + one streamFrame.
        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":1,"pixelY":1}}""",
        )
        val frame =
          pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }
        assertNotNull(frame, "first input must produce a streamFrame")
        val params = frame!!["params"]!!.jsonObject
        assertEquals(streamId, params["frameStreamId"]?.jsonPrimitive?.contentOrNull)
        assertEquals(1L, params["seq"]?.jsonPrimitive?.longOrNull)
        assertEquals("png", params["codec"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, params["keyframe"]?.jsonPrimitive?.boolean)
        assertNotNull(
          params["payloadBase64"]?.jsonPrimitive?.contentOrNull,
          "first frame must carry inline payload (no on-disk path reuse)",
        )

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "stream frame carries the frames pixel size",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        // #4281 — `widthPx` / `heightPx` were hard-coded to 0 at the `consumeForPreview` call site,
        // so
        // every live frame went out claiming to be 0 × 0 while the field sat on the wire looking
        // meaningful. The size now comes off the IHDR of the bytes the server already hashed.
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(sizedPngBytes(499, 226)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":10,"method":"stream/start","params":{"previewId":"preview-A"}}""",
        )
        val streamId =
          pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 10 }!!["result"]!!
            .jsonObject["frameStreamId"]!!
            .jsonPrimitive
            .contentOrNull!!

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":1,"pixelY":1}}""",
        )
        val params =
          pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }!![
              "params"]!!
            .jsonObject

        assertEquals(499, params["widthPx"]?.jsonPrimitive?.intOrNull)
        assertEquals(226, params["heightPx"]?.jsonPrimitive?.intOrNull)

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "byte identical followup emits unchanged heartbeat",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":1,"method":"stream/start","params":{"previewId":"preview-A"}}""",
        )
        val streamId =
          pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 1 }!!["result"]!!
            .jsonObject["frameStreamId"]!!
            .jsonPrimitive
            .contentOrNull!!

        // First input — fresh frame.
        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":1,"pixelY":1}}""",
        )
        val first =
          pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }!!
        assertNotNull(first["params"]!!.jsonObject["payloadBase64"]?.jsonPrimitive?.contentOrNull)

        // Same bytes on disk → heartbeat.
        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":2,"pixelY":2}}""",
        )
        val second =
          pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }!!
        val secondParams = second["params"]!!.jsonObject
        assertEquals(2L, secondParams["seq"]?.jsonPrimitive?.longOrNull)
        assertNull(
          secondParams["codec"]?.jsonPrimitive?.contentOrNull,
          "byte-identical followup must downgrade to heartbeat (codec=null)",
        )
        assertNull(
          secondParams["payloadBase64"]?.jsonPrimitive?.contentOrNull,
          "byte-identical followup must drop the payload",
        )

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "stop emits final marker and drops followups",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":1,"method":"stream/start","params":{"previewId":"preview-A"}}""",
        )
        val streamId =
          pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 1 }!!["result"]!!
            .jsonObject["frameStreamId"]!!
            .jsonPrimitive
            .contentOrNull!!

        // Drive one frame to make the registry non-trivial before stop.
        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":1,"pixelY":1}}""",
        )
        pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"stream/stop","params":{"frameStreamId":"$streamId"}}""",
        )
        val finalFrame =
          pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }!!
        val finalParams = finalFrame["params"]!!.jsonObject
        assertEquals(true, finalParams["final"]?.jsonPrimitive?.boolean)
        assertEquals(streamId, finalParams["frameStreamId"]?.jsonPrimitive?.contentOrNull)

        // Settle so the stop is processed before the stale input arrives.
        Thread.sleep(50)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":2,"pixelY":2}}""",
        )
        val stale =
          pollUntil(received, timeoutMs = 800) {
            it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame"
          }
        assertNull(stale, "stale input against stopped stream must not produce a streamFrame")

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "visibility returning true marks next frame keyframe",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":1,"method":"stream/start","params":{"previewId":"preview-A"}}""",
        )
        val streamId =
          pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 1 }!!["result"]!!
            .jsonObject["frameStreamId"]!!
            .jsonPrimitive
            .contentOrNull!!

        // First frame: keyframe=true (start anchor).
        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":1,"pixelY":1}}""",
        )
        val first =
          pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }!!
        assertEquals(true, first["params"]!!.jsonObject["keyframe"]?.jsonPrimitive?.boolean)

        // Toggle visibility off → on, mutate bytes, then drive another input. The next emitted
        // frame
        // must be flagged keyframe=true (scroll-back-into-view anchor).
        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"stream/visibility","params":{"frameStreamId":"$streamId","visible":false}}""",
        )
        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"stream/visibility","params":{"frameStreamId":"$streamId","visible":true}}""",
        )
        Thread.sleep(50)
        pngFile.writeBytes(testPngBytes(seed = 7))

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":2,"pixelY":2}}""",
        )
        val onScrollBack =
          pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }!!
        val params = onScrollBack["params"]!!.jsonObject
        assertEquals(true, params["keyframe"]?.jsonPrimitive?.boolean)
        assertNotNull(
          params["payloadBase64"]?.jsonPrimitive?.contentOrNull,
          "scroll-back-into-view frame must carry payload bytes",
        )

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "multi stream same preview emits per stream frames",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":1,"method":"stream/start","params":{"previewId":"preview-A"}}""",
        )
        val s1 =
          pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 1 }!!["result"]!!
            .jsonObject["frameStreamId"]!!
            .jsonPrimitive
            .contentOrNull!!
        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":2,"method":"stream/start","params":{"previewId":"preview-A"}}""",
        )
        val s2 =
          pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 2 }!!["result"]!!
            .jsonObject["frameStreamId"]!!
            .jsonPrimitive
            .contentOrNull!!
        assertFalse(s1 == s2)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$s1","kind":"click","pixelX":1,"pixelY":1}}""",
        )

        // Collect two streamFrame notifications (one per stream) for this single render.
        val collected = mutableMapOf<String, JsonObject>()
        val deadline = System.currentTimeMillis() + 5_000
        while (collected.size < 2 && System.currentTimeMillis() < deadline) {
          val msg =
            received.poll(
              (deadline - System.currentTimeMillis()).coerceAtLeast(0),
              TimeUnit.MILLISECONDS,
            ) ?: break
          if (msg["method"]?.jsonPrimitive?.contentOrNull != "streamFrame") continue
          val params = msg["params"]!!.jsonObject
          val sid = params["frameStreamId"]?.jsonPrimitive?.contentOrNull ?: continue
          if (sid in collected) continue
          collected[sid] = params
        }
        assertEquals(2, collected.size, "both streams must emit one frame each")
        assertNotNull(collected[s1])
        assertNotNull(collected[s2])
        // Each first frame is a keyframe with payload.
        assertEquals(true, collected[s1]!!["keyframe"]?.jsonPrimitive?.boolean)
        assertEquals(true, collected[s2]!!["keyframe"]?.jsonPrimitive?.boolean)
        assertNotNull(collected[s1]!!["payloadBase64"]?.jsonPrimitive?.contentOrNull)
        assertNotNull(collected[s2]!!["payloadBase64"]?.jsonPrimitive?.contentOrNull)

        teardownServer(out, received, serverThread, exitLatch)
      }

      /**
       * Regression for PR #847 reviewer P2 — `handleStreamStart` always populates
       * `interactiveTargets` (so the v1 fallback path can route inputs), but `handleStreamStop`
       * previously only cleared it inside `if (session != null)`. On the v1-fallback path that left
       * a stale target entry behind, so a stale `interactive/input` after `stream/stop` would still
       * trigger a fresh render. We assert that no `renderFinished` (and no `streamFrame`) arrives
       * for the stale input — the routing entry must be gone.
       */
      test(
        "stop drops routing entry on v1 fallback path",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        // StreamRpcFakeHost doesn't override acquireInteractiveSession → the daemon falls
        // back to the v1 stateless path. That's the case the bug hit.
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":1,"method":"stream/start","params":{"previewId":"preview-A"}}""",
        )
        val startResp = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 1 }!!
        val streamId =
          startResp["result"]!!.jsonObject["frameStreamId"]!!.jsonPrimitive.contentOrNull!!
        assertEquals(
          false,
          startResp["result"]!!.jsonObject["heldSession"]?.jsonPrimitive?.boolean,
          "this regression test depends on the v1 fallback being exercised",
        )

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"stream/stop","params":{"frameStreamId":"$streamId"}}""",
        )
        // Settle so the stop is processed before the stale input.
        Thread.sleep(50)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"interactive/input","params":{
              "frameStreamId":"$streamId","kind":"click","pixelX":1,"pixelY":1}}""",
        )

        // Without the fix, the v1-fallback path would mint a fresh hostId and emit
        // `renderFinished` for the stale input. With the fix, `interactiveTargets` was
        // cleared in handleStreamStop, so handleInteractiveInput drops the input on
        // the floor.
        val staleRender =
          pollUntil(received, timeoutMs = 800) {
            it["method"]?.jsonPrimitive?.contentOrNull == "renderFinished"
          }
        assertNull(
          staleRender,
          "stale input after stream/stop on v1 fallback path must not trigger a fresh render",
        )

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "carried remote compose document refuses the v1 fallback",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        // A stream opened for a carried document (`overrides.remoteCompose.documentBase64`) can
        // only be
        // drawn by a held session. The v1 fallback re-renders the bare preview id, which would
        // stream
        // the preview's own content under the caller's stream — so the start is refused instead,
        // and
        // nothing is registered for the id. StreamRpcFakeHost holds no sessions, so every start
        // here
        // takes the fallback.
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":7,"method":"stream/start","params":{"previewId":"preview-A",
            "overrides":{"remoteCompose":{"playerId":"androidx-view","documentBase64":"AQIDBA=="}}}}""",
        )
        val refused = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 7 }!!
        val err = refused["error"]?.jsonObject
        assertNotNull(err, "a carried document without a held session must be refused")
        assertTrue(
          err!!["message"]?.jsonPrimitive?.contentOrNull.orEmpty().contains("documentBase64"),
          "the refusal must name the carried document, got: $err",
        )

        // The same start without a document keeps the long-standing v1 fallback.
        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":8,"method":"stream/start","params":{"previewId":"preview-A",
            "overrides":{"remoteCompose":{"playerId":"androidx-view"}}}}""",
        )
        val accepted = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 8 }!!
        assertNull(accepted["error"], "no document, no refusal")
        assertEquals(false, accepted["result"]!!.jsonObject["heldSession"]?.jsonPrimitive?.boolean)

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "start with blank preview id yields invalid params",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":42,"method":"stream/start","params":{"previewId":""}}""",
        )
        val resp = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 42 }!!
        val err = resp["error"]?.jsonObject
        assertNotNull(err, "blank previewId should yield an error response")
        assertEquals(-32602, err!!["code"]?.jsonPrimitive?.intOrNull)

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "start with non positive max fps yields invalid params",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("stream-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val host = StreamRpcFakeHost(pngFile)

        val (_, serverThread, out, received, exitLatch) = bringUpServer(host)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":7,"method":"stream/start","params":{"previewId":"preview-A","maxFps":0}}""",
        )
        val resp = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 7 }!!
        val err = resp["error"]?.jsonObject
        assertNotNull(err)
        assertEquals(-32602, err!!["code"]?.jsonPrimitive?.intOrNull)

        teardownServer(out, received, serverThread, exitLatch)
      }

      // ---- XR render service (xr/start, xr/updatePanels, xr/stop) -------------------------------
      test(
        "xr start then update panels emit stream frames and stop closes",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("xr-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val sessions = FakeXrSessions()
        val (_, serverThread, out, received, exitLatch) =
          bringUpServer(StreamRpcFakeHost(pngFile), sessions)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":20,"method":"xr/start","params":{
            "previewId":"p","sceneDir":".",
            "scene":{"version":1,"units":"dp","camera":{"kind":"orbit"},"panels":[]}}}""",
        )
        val resp = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 20 }
        assertNotNull(resp, "xr/start must respond")
        val streamId =
          resp!!["result"]!!.jsonObject["frameStreamId"]!!.jsonPrimitive.contentOrNull!!

        val f1 = pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }
        assertNotNull(f1, "xr/start must push the first frame")
        assertEquals(
          streamId,
          f1!!["params"]!!.jsonObject["frameStreamId"]?.jsonPrimitive?.contentOrNull,
        )
        assertEquals(1L, f1["params"]!!.jsonObject["seq"]?.jsonPrimitive?.longOrNull)
        assertNotNull(f1["params"]!!.jsonObject["payloadBase64"]?.jsonPrimitive?.contentOrNull)

        // xr/structure returns the held scene (panel tree + poses), mirroring a11y/hierarchy.
        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":22,"method":"xr/structure","params":{"frameStreamId":"$streamId"}}""",
        )
        val structResp = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 22 }
        assertNotNull(structResp, "xr/structure must respond")
        val structure = structResp!!["result"]!!.jsonObject["structure"]!!.jsonObject
        assertEquals("dp", structure["units"]?.jsonPrimitive?.contentOrNull)
        assertEquals(
          "orbit",
          structure["camera"]!!.jsonObject["kind"]?.jsonPrimitive?.contentOrNull,
        )

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"xr/updatePanels","params":{
            "frameStreamId":"$streamId","panels":[{"id":"top"}]}}""",
        )
        val f2 =
          pollUntil(received) {
            it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" &&
              it["params"]!!.jsonObject["seq"]?.jsonPrimitive?.longOrNull == 2L
          }
        assertNotNull(f2, "xr/updatePanels must push a fresh frame (seq=2)")

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"xr/stop","params":{"frameStreamId":"$streamId"}}""",
        )
        teardownServer(out, received, serverThread, exitLatch)
        assertTrue(sessions.closed, "the XR sessions must be closed")
      }

      test(
        "xr port that throws on close still lets the daemon exit",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        // `XrSessions` is an interface, so the daemon cannot assume the renderer's close() is
        // well-behaved — and it is called on every teardown path, twice on some. Unguarded, a throw
        // would escape from the middle of cleanShutdown: before host.shutdown(), before the writer
        // sentinel and thread joins, and before onExit. The daemon would hang instead of exiting.
        val tmp = Files.createTempDirectory("xr-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val sessions = ThrowingCloseXrSessions()
        val (_, serverThread, out, received, exitLatch) =
          bringUpServer(StreamRpcFakeHost(pngFile), sessions)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":30,"method":"xr/start","params":{
            "previewId":"p","sceneDir":".",
            "scene":{"version":1,"units":"dp","camera":{"kind":"orbit"},"panels":[]}}}""",
        )
        assertNotNull(
          pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 30 },
          "xr/start must respond",
        )

        // The assertion is teardownServer's own: the exit latch must fire within 5s.
        teardownServer(out, received, serverThread, exitLatch)
        assertTrue(
          sessions.closeAttempts.get() > 0,
          "the failing close must still have been attempted",
        )
      }

      test(
        "xr structure answers the request when the port throws",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        // `structure()` is reached from a REQUEST handler, so a throw that only hits the outer
        // dispatch log leaves this id unanswered and the client blocked until its own timeout.
        val tmp = Files.createTempDirectory("xr-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val sessions = FakeXrSessions(throwFrom = "structure")
        val (_, serverThread, out, received, exitLatch) =
          bringUpServer(StreamRpcFakeHost(pngFile), sessions)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":40,"method":"xr/start","params":{
            "previewId":"p","sceneDir":".",
            "scene":{"version":1,"units":"dp","camera":{"kind":"orbit"},"panels":[]}}}""",
        )
        val started = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 40 }!!
        val streamId =
          started["result"]!!.jsonObject["frameStreamId"]!!.jsonPrimitive.contentOrNull!!

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":41,"method":"xr/structure","params":{"frameStreamId":"$streamId"}}""",
        )
        val resp = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 41 }
        assertNotNull(resp, "xr/structure must answer even when the port throws")
        assertEquals(
          JsonRpcServer.ERR_INTERNAL,
          resp!!["error"]!!.jsonObject["code"]?.jsonPrimitive?.intOrNull,
        )

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "xr stop still emits the final frame when the port throws",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        // The final `final=true` marker is what lets the client release decoder state. An unguarded
        // close(id) that threw would take the marker with it.
        val tmp = Files.createTempDirectory("xr-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        val sessions = FakeXrSessions(throwFrom = "closeSession")
        val (_, serverThread, out, received, exitLatch) =
          bringUpServer(StreamRpcFakeHost(pngFile), sessions)
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":50,"method":"xr/start","params":{
            "previewId":"p","sceneDir":".",
            "scene":{"version":1,"units":"dp","camera":{"kind":"orbit"},"panels":[]}}}""",
        )
        val started = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 50 }!!
        val streamId =
          started["result"]!!.jsonObject["frameStreamId"]!!.jsonPrimitive.contentOrNull!!
        pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" }

        writeFrame(
          out,
          """{"jsonrpc":"2.0","method":"xr/stop","params":{"frameStreamId":"$streamId"}}""",
        )
        val finalFrame =
          pollUntil(received) {
            it["method"]?.jsonPrimitive?.contentOrNull == "streamFrame" &&
              it["params"]!!.jsonObject["final"]?.jsonPrimitive?.boolean == true
          }
        assertNotNull(finalFrame, "xr/stop must still emit the final marker when the port throws")

        teardownServer(out, received, serverThread, exitLatch)
      }

      test(
        "xr start replies method not found when xr unavailable",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
      ) {
        val tmp = Files.createTempDirectory("xr-rpc-test").toFile()
        val pngFile = File(tmp, "preview-A.png").apply { writeBytes(testPngBytes(seed = 0)) }
        // No xrSessions port → capability off, methods rejected.
        val (_, serverThread, out, received, exitLatch) = bringUpServer(StreamRpcFakeHost(pngFile))
        resourcesToClose.add(AutoCloseable { runCatching { out.close() } })
        handshake(out, received)

        writeFrame(
          out,
          """{"jsonrpc":"2.0","id":21,"method":"xr/start","params":{
            "previewId":"p","scene":{"version":1,"units":"dp","camera":{"kind":"orbit"},"panels":[]}}}""",
        )
        val resp = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 21 }
        assertNotNull(resp, "xr/start must respond")
        assertNotNull(resp!!["error"], "xr/start must error when XR is unavailable")
        teardownServer(out, received, serverThread, exitLatch)
      }
    }
}

// ----- helpers (deliberately copy-paste from InteractiveRpcIntegrationTest so this file
//       can stand alone — the helper code is small and shared shapes drift more often than
//       you'd think when one half evolves.) -----
private data class StreamRpcIntegrationServerHarness(
  val server: JsonRpcServer,
  val thread: Thread,
  val clientToServerOut: PipedOutputStream,
  val received: LinkedBlockingQueue<JsonObject>,
  val exitLatch: CountDownLatch,
)

private val json = Json { ignoreUnknownKeys = true }

private fun bringUpServer(
  host: RenderHost,
  xrSessions: XrSessions? = null,
): StreamRpcIntegrationServerHarness {
  val clientToServerOut = PipedOutputStream()
  val clientToServerIn = PipedInputStream(clientToServerOut, 64 * 1024)
  val serverToClientOut = PipedOutputStream()
  val serverToClientIn = PipedInputStream(serverToClientOut, 64 * 1024)

  val exitLatch = CountDownLatch(1)
  val server =
    JsonRpcServer(
      input = clientToServerIn,
      output = serverToClientOut,
      host = host,
      daemonVersion = "test",
      interactiveFrameIntervalMs = 0,
      onExit = { _ -> exitLatch.countDown() },
      xrSessions = xrSessions,
    )
  val thread = Thread({ server.run() }, "stream-rpc-server").apply { isDaemon = true }
  thread.start()

  val reader = ContentLengthFramer(serverToClientIn)
  val received = LinkedBlockingQueue<JsonObject>()
  Thread(
      {
        try {
          while (true) {
            val frame = reader.readFrame() ?: break
            val obj = json.parseToJsonElement(frame.toString(Charsets.UTF_8)).jsonObject
            received.put(obj)
          }
        } catch (_: Throwable) {}
      },
      "stream-rpc-reader",
    )
    .apply { isDaemon = true }
    .start()

  return StreamRpcIntegrationServerHarness(server, thread, clientToServerOut, received, exitLatch)
}

private fun handshake(out: PipedOutputStream, received: LinkedBlockingQueue<JsonObject>) {
  writeFrame(
    out,
    """{"jsonrpc":"2.0","id":1000,"method":"initialize","params":{
            "protocolVersion":2,"clientVersion":"test","workspaceRoot":"/tmp",
            "moduleId":":test","moduleProjectDir":"/tmp",
            "capabilities":{"visibility":true,"metrics":false}}}""",
  )
  val init = pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 1000 }
  assertNotNull(init, "initialize response should arrive")
  writeFrame(out, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
}

private fun teardownServer(
  out: PipedOutputStream,
  received: LinkedBlockingQueue<JsonObject>,
  thread: Thread,
  exitLatch: CountDownLatch,
) {
  writeFrame(out, """{"jsonrpc":"2.0","id":9999,"method":"shutdown"}""")
  pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 9999 }
  writeFrame(out, """{"jsonrpc":"2.0","method":"exit"}""")
  assertTrue(exitLatch.await(5, TimeUnit.SECONDS), "server should exit cleanly")
  thread.join(5_000)
}

private fun writeFrame(out: PipedOutputStream, json: String) {
  val payload = json.toByteArray(Charsets.UTF_8)
  out.write("Content-Length: ${payload.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
  out.write(payload)
  out.flush()
}

private fun pollUntil(
  queue: LinkedBlockingQueue<JsonObject>,
  timeoutMs: Long = 5_000,
  matcher: (JsonObject) -> Boolean,
): JsonObject? {
  val deadline = System.currentTimeMillis() + timeoutMs
  while (System.currentTimeMillis() < deadline) {
    val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0)
    val msg = queue.poll(remaining, TimeUnit.MILLISECONDS) ?: return null
    if (matcher(msg)) return msg
  }
  return null
}

/** A PNG header declaring [width] × [height], enough for the size probe (never decoded). */
private fun sizedPngBytes(width: Int, height: Int): ByteArray {
  fun be(value: Int) =
    byteArrayOf(
      ((value ushr 24) and 0xFF).toByte(),
      ((value ushr 16) and 0xFF).toByte(),
      ((value ushr 8) and 0xFF).toByte(),
      (value and 0xFF).toByte(),
    )
  return byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) +
    be(13) +
    "IHDR".toByteArray(Charsets.US_ASCII) +
    be(width) +
    be(height) +
    byteArrayOf(8, 6, 0, 0, 0)
}

private fun testPngBytes(seed: Int): ByteArray {
  val sig = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
  val payload = ByteArray(16) { i -> ((i + seed * 13) and 0xFF).toByte() }
  return sig + payload
}

/**
 * An [XrSessions] whose `close()` always throws — the shape the daemon must survive, since the port
 * is an interface and an implementation can fail to tear its renderer down.
 */
private class ThrowingCloseXrSessions : XrSessions {
  val closeAttempts = AtomicInteger(0)

  override fun open(
    id: String,
    scene: JsonElement,
    sceneDir: String?,
    environment: String?,
    width: Int?,
    height: Int?,
  ): XrFrame = XrFrame(1L, 64, 48, "png", "data-1")

  override fun isOpen(id: String): Boolean = true

  override fun updatePanels(id: String, panels: JsonArray): XrFrame =
    XrFrame(2L, 64, 48, "png", "data-2")

  override fun structure(id: String): JsonElement? = null

  override fun close(id: String) = Unit

  override fun close() {
    closeAttempts.incrementAndGet()
    throw IllegalStateException("renderer refused to close")
  }
}

/**
 * Fake [XrSessions] port — monotonically-sequenced frames, holds the scene, tracks stop/close.
 *
 * A fake of the port, not of the native server: what this file tests is that `JsonRpcServer` serves
 * the `xr/…` methods correctly against whatever renderer it is given — routing frames through the
 * stream registry, gating the capability, closing on shutdown. The real multiplexer's own behaviour
 * (one shared process, scene merging on `updatePanels`, respawn after a death) belongs to
 * `XrSessionManagerTest` in `:renderer-xr-client`, which covers it directly, and the mapping
 * between the two lives in `:daemon:desktop`'s `XrManagerSessionsTest`.
 */
private class FakeXrSessions(private val throwFrom: String? = null) : XrSessions {
  private val seq = AtomicInteger(0)
  @Volatile var closed = false
  val stopped = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
  private val scenes = java.util.concurrent.ConcurrentHashMap<String, JsonElement>()

  // Distinct payload per frame so the registry doesn't dedup them to heartbeats.
  private fun frame() =
    seq.incrementAndGet().let { n -> XrFrame(n.toLong(), 64, 48, "png", "data-$n") }

  override fun open(
    id: String,
    scene: JsonElement,
    sceneDir: String?,
    environment: String?,
    width: Int?,
    height: Int?,
  ): XrFrame {
    scenes[id] = scene
    return frame()
  }

  private fun failIf(point: String) {
    if (throwFrom == point) throw IllegalStateException("renderer failed at $point")
  }

  override fun isOpen(id: String): Boolean {
    failIf("isOpen")
    return scenes.containsKey(id)
  }

  override fun updatePanels(id: String, panels: JsonArray): XrFrame = frame()

  override fun structure(id: String): JsonElement? {
    failIf("structure")
    return scenes[id]
  }

  override fun close(id: String) {
    failIf("closeSession")
    scenes.remove(id)
    stopped.add(id)
  }

  override fun close() {
    closed = true
  }
}

/** Mirror of the test-only host in InteractiveRpcIntegrationTest. */
private class StreamRpcFakeHost(
  private val defaultPng: File,
  private val perPreview: Map<String, File> = emptyMap(),
) : RenderHost {

  private val queue = LinkedBlockingQueue<RenderRequest>()

  @Volatile private var stopped = false
  val interruptCount = AtomicInteger(0)

  private val results = ConcurrentHashMap<Long, LinkedBlockingQueue<RenderResult>>()

  private val worker =
    Thread(
        {
          while (!stopped) {
            val req =
              try {
                queue.poll(100, TimeUnit.MILLISECONDS)
              } catch (_: InterruptedException) {
                interruptCount.incrementAndGet()
                Thread.currentThread().interrupt()
                return@Thread
              } ?: continue
            when (req) {
              is RenderRequest.Render -> {
                val previewId = req.target.previewIdOrNull() ?: ""
                val pngFile = perPreview[previewId] ?: defaultPng
                val result =
                  RenderResult(
                    id = req.id,
                    classLoaderHashCode = 0,
                    classLoaderName = "fake",
                    artifact = RenderArtifact(pngFile.absolutePath),
                    metrics = mapOf("tookMs" to 1L),
                  )
                results.computeIfAbsent(req.id) { LinkedBlockingQueue() }.put(result)
              }
              // Never enqueued here: `submit` only accepts a Render. Present so the `when` stays
              // exhaustive over `RenderRequest` (issue #3749 added ParameterRows).
              is RenderRequest.ParameterRows -> {}
              RenderRequest.Shutdown -> return@Thread
            }
          }
        },
        "bytes-aware-fake-host",
      )
      .apply { isDaemon = true }

  override fun start() {
    worker.start()
  }

  override fun submit(request: RenderRequest, timeoutMs: Long): RenderResult {
    require(request is RenderRequest.Render)
    queue.put(request)
    val q = results.computeIfAbsent(request.id) { LinkedBlockingQueue() }
    return q.poll(timeoutMs, TimeUnit.MILLISECONDS)
      ?: error("StreamRpcFakeHost.submit($request) timed out")
  }

  override fun shutdown(timeoutMs: Long) {
    stopped = true
    queue.put(RenderRequest.Shutdown)
    worker.join(timeoutMs)
  }
}
