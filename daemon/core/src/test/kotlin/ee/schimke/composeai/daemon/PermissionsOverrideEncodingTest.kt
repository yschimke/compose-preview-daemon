package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.PermissionGrantStateOverride
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Regression test for the wire-side leg of issue #1400's permissions override pipeline.
 *
 * [JsonRpcServer.renderTargetFor] builds a base64-encoded [PreviewOverrides] bag for the
 * extension-driven fields the renderer's planners consume (material3-theme, wallpaper, permissions,
 * ...). Before this fix the encoder only included `material3Theme` + `wallpaper`, so a client that
 * sent `renderNow.overrides.permissions = …` saw the field silently dropped: the planner read
 * `request.permissions == null` and `PermissionsOverrideExtension` seeded the controller with
 * `null`, leaving Robolectric's manifest baseline in place. The panel's `setPermissionsOverride` →
 * host → daemon path would have looked like it worked end-to-end (pixels round-tripped, no error)
 * but `ContextCompat.checkSelfPermission` would never have observed the requested grant.
 *
 * Drives a full JSON-RPC `initialize` → `renderNow` round-trip against a [PayloadCapturingHost] and
 * asserts the encoded payload carries the permissions field inside the `overrides=<base64>` token.
 * Sibling to [DeviceOverrideEncodingTest] — same plumbing, different override field.
 */
val PermissionsOverrideEncodingTest by testSuite {
  test(
    "permissions override is encoded into the extension bag",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    val captured =
      renderAndCaptureTarget(
        overrides =
          """{"permissions":{"grants":{
                  "android.permission.CAMERA":"granted",
                  "android.permission.RECORD_AUDIO":"denied"
                }}}""",
      )
    val bag = requireNotNull(captured.overrides)
    assertNotNull(bag.permissions, "permissions bag must be present in the encoded payload")
    val grants = bag.permissions!!.grants
    assertEquals(PermissionGrantStateOverride.GRANTED, grants["android.permission.CAMERA"])
    assertEquals(PermissionGrantStateOverride.DENIED, grants["android.permission.RECORD_AUDIO"])
  }

  test(
    "permissions override arrives alongside theme and wallpaper",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    // Sanity: the three extension-driven fields reach the host together, on the one object.
    val captured =
      renderAndCaptureTarget(
        overrides =
          """{
                "material3Theme":{"sourceColor":"#FF3366FF"},
                "wallpaper":{"seedColor":"#FF884422"},
                "permissions":{"grants":{"android.permission.CAMERA":"granted"}}
              }""",
      )
    val bag = requireNotNull(captured.overrides)
    assertNotNull(bag.material3Theme, "material3Theme must round-trip")
    assertNotNull(bag.wallpaper, "wallpaper must round-trip")
    assertNotNull(bag.permissions, "permissions must round-trip")
  }

  test(
    "an unset permissions override arrives unset",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    // An override the caller did not send must not materialize on the way through: the renderer
    // distinguishes "no grants pinned" from "an empty grant map" and seeds Robolectric differently.
    val captured = renderAndCaptureTarget(overrides = """{"uiMode":"dark"}""")
    assertNull(captured.overrides?.permissions, "permissions must not be set")
  }
}

private val json = Json { ignoreUnknownKeys = true }

/**
 * Spins up a [JsonRpcServer] backed by a [PayloadCapturingHost] with a single-preview index, runs
 * `initialize` → `renderNow` with the supplied overrides JSON, and returns the
 * `RenderRequest.payload` string the host received. Mirrors
 * [DeviceOverrideEncodingTest.renderAndCapturePayload] verbatim — kept here as a private helper
 * rather than promoted to a shared utility because both tests are the only callers and the plumbing
 * is mechanical.
 */
private fun renderAndCaptureTarget(overrides: String): RenderTarget.Preview {
  val sourceKt = java.nio.file.Files.createTempFile("permissions-override-test", ".kt")
  java.nio.file.Files.writeString(sourceKt, "@Preview fun A() {}\n")
  val previewDto =
    PreviewInfoDto(
      id = "preview-A",
      className = "com.example.AKt",
      methodName = "A",
      sourceFile = sourceKt.toAbsolutePath().toString(),
    )
  val index = PreviewIndex.fromMap(path = sourceKt, byId = mapOf("preview-A" to previewDto))

  val clientToServerOut = PipedOutputStream()
  val clientToServerIn = PipedInputStream(clientToServerOut, 64 * 1024)
  val serverToClientOut = PipedOutputStream()
  val serverToClientIn = PipedInputStream(serverToClientOut, 64 * 1024)

  val host = PayloadCapturingPermissionsHost()
  val exitLatch = CountDownLatch(1)
  val server =
    JsonRpcServer(
      input = clientToServerIn,
      output = serverToClientOut,
      host = host,
      daemonVersion = "test",
      previewIndex = index,
      onExit = { _ -> exitLatch.countDown() },
    )
  val serverThread =
    Thread({ server.run() }, "permissions-override-encoding-test").apply { isDaemon = true }
  serverThread.start()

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
      "permissions-override-encoding-test-reader",
    )
    .apply { isDaemon = true }
    .start()

  try {
    writeFrame(
      clientToServerOut,
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{
              "protocolVersion":2,"clientVersion":"test","workspaceRoot":"/tmp",
              "moduleId":":t","moduleProjectDir":"/tmp",
              "capabilities":{"visibility":true,"metrics":false}}}""",
    )
    assertNotNull(pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 1 })
    writeFrame(clientToServerOut, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
    writeFrame(
      clientToServerOut,
      """{"jsonrpc":"2.0","id":2,"method":"renderNow","params":{
              "previews":["preview-A"],"tier":"fast","overrides":$overrides}}""",
    )
    val finished =
      pollUntil(received) { it["method"]?.jsonPrimitive?.contentOrNull == "renderFinished" }
    assertNotNull(finished, "renderFinished must arrive within timeout")

    writeFrame(clientToServerOut, """{"jsonrpc":"2.0","id":99,"method":"shutdown"}""")
    assertNotNull(pollUntil(received) { it["id"]?.jsonPrimitive?.intOrNull == 99 })
    writeFrame(clientToServerOut, """{"jsonrpc":"2.0","method":"exit"}""")
    assertTrue(exitLatch.await(5, TimeUnit.SECONDS))
    return (host.lastTarget.get() as? RenderTarget.Preview)
      ?: error("host never received a Preview render target")
  } finally {
    try {
      clientToServerOut.close()
    } catch (_: Throwable) {}
    try {
      serverToClientIn.close()
    } catch (_: Throwable) {}
    try {
      java.nio.file.Files.deleteIfExists(sourceKt)
    } catch (_: Throwable) {}
    serverThread.join(5_000)
  }
}

private fun writeFrame(out: PipedOutputStream, jsonStr: String) {
  val payload = jsonStr.toByteArray(Charsets.UTF_8)
  out.write("Content-Length: ${payload.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
  out.write(payload)
  out.flush()
}

private fun pollUntil(
  queue: LinkedBlockingQueue<JsonObject>,
  timeoutMs: Long = 10_000,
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

/**
 * Captures the [RenderRequest.Render.payload] string the daemon submits, then completes the render
 * synchronously with a stub success result. Mirrors `DeviceOverrideEncodingTest`'s
 * `PayloadCapturingHost` shape — separate file-local copy so the two tests don't take a cross-file
 * dependency on a private helper.
 */
private class PayloadCapturingPermissionsHost : RenderHost {
  val lastTarget: AtomicReference<RenderTarget?> = AtomicReference(null)
  private val queue = LinkedBlockingQueue<RenderRequest>()
  private val results = LinkedBlockingQueue<RenderResult>()

  @Volatile private var stopped = false

  private val worker: Thread =
    Thread(
        {
          while (!stopped) {
            when (val req = queue.poll(50, TimeUnit.MILLISECONDS)) {
              null -> continue
              is RenderRequest.Render -> {
                lastTarget.set(req.target)
                results.put(
                  RenderResult(
                    id = req.id,
                    classLoaderHashCode = 0,
                    classLoaderName = "permissions-override-encoding-test",
                  ),
                )
              }
              // Never enqueued here: `submit` only accepts a Render. Present so the `when` stays
              // exhaustive over `RenderRequest` (issue #3749 added ParameterRows).
              is RenderRequest.ParameterRows -> {}
              RenderRequest.Shutdown -> return@Thread
            }
          }
        },
        "payload-capturing-permissions-host",
      )
      .apply { isDaemon = true }

  override fun start() {
    worker.start()
  }

  override fun submit(request: RenderRequest, timeoutMs: Long): RenderResult {
    require(request is RenderRequest.Render)
    queue.put(request)
    return results.poll(timeoutMs, TimeUnit.MILLISECONDS)
      ?: error("PayloadCapturingPermissionsHost.submit timed out")
  }

  override fun shutdown(timeoutMs: Long) {
    stopped = true
    queue.put(RenderRequest.Shutdown)
    worker.join(timeoutMs)
  }
}
