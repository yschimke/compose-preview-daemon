package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataFetchResult
import ee.schimke.composeai.daemon.protocol.DataProductCapability
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.UiMode
import java.io.PipedInputStream
import java.io.PipedOutputStream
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * D3 — `data/fetch` re-render-on-demand behaviour. See
 * [docs/daemon/DATA-PRODUCTS.md](../../../../../../../docs/daemon/DATA-PRODUCTS.md) § "Re-render
 * semantics" + § "Wire surface > data/fetch".
 *
 * The tests drive the JSON-RPC surface end-to-end against a [FakeProducer] [DataProductRegistry]
 * that swings between "needs a re-render" and "Ok with the payload" depending on whether a render
 * has been observed for the requested preview. That lets us pin every documented branch (happy-path
 * re-render -> payload, post-render-no-payload -> fetch-failed, budget-exceeded) without standing
 * up a real renderer-side producer (D2 / `renderer-android` lands on a separate branch).
 */
val DataFetchRerenderTest by testSuite {

  /**
   * Happy path. Producer reports "needs a11y mode re-render" on the first fetch, the daemon kicks a
   * re-render off the regular render-queue path, the watcher emits `renderStarted` /
   * `renderFinished`, the producer returns `Ok` on re-call, and the `data/fetch` response resolves
   * with the payload.
   */
  test(
    "rerender happy path emits render notifications then payload response",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    val producer = FakeProducer(modeForKind = mapOf("a11y/hierarchy" to "a11y"))
    runWithServer(producer = producer) { rpc ->
      rpc.initialize()
      rpc.send(
        """
        {"jsonrpc":"2.0","id":42,"method":"data/fetch","params":{
          "previewId":"com.example.Foo_bar","kind":"a11y/hierarchy"
        }}
        """
          .trimIndent(),
      )

      // Renderer-side notifications fire as for a regular renderNow - UI panel updates the PNG.
      val started = rpc.pollUntil { it["method"]?.jsonPrimitive?.contentOrNull == "renderStarted" }
      assertNotNull(started, "renderStarted should fire for the fetch-driven re-render")
      assertEquals(
        "com.example.Foo_bar",
        started!!["params"]!!.jsonObject["id"]?.jsonPrimitive?.contentOrNull,
      )

      val finished = rpc.pollUntil {
        it["method"]?.jsonPrimitive?.contentOrNull == "renderFinished"
      }
      assertNotNull(finished, "renderFinished should fire for the fetch-driven re-render")
      assertEquals(
        "com.example.Foo_bar",
        finished!!["params"]!!.jsonObject["id"]?.jsonPrimitive?.contentOrNull,
      )

      // Then the data/fetch response - payload from the post-rerender producer call.
      val response = rpc.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 42 }
      assertNotNull(response, "data/fetch should resolve once the re-render produces the payload")
      val result = response!!["result"]!!.jsonObject
      assertEquals("a11y/hierarchy", result["kind"]?.jsonPrimitive?.contentOrNull)
      assertEquals(1, result["schemaVersion"]?.jsonPrimitive?.intOrNull)
      assertNotNull(result["payload"], "payload must be present on Ok")

      // The producer's render submit observed the propagated mode tag. Renderer-agnostic seam
      // stays string-typed: payload carries `mode=a11y` so D2's renderer-side producer can pick
      // the right pipeline.
      val target = producer.lastRenderTarget as? RenderTarget.Preview
      assertNotNull(target, "producer should observe the host target")
      assertEquals(
        "a11y",
        target!!.renderMode,
        "render target should propagate the a11y render mode",
      )
      assertEquals("com.example.Foo_bar", target.previewId)
      assertEquals(1, producer.onRenderCalls.get(), "producer should observe the completed render")
      assertEquals("com.example.Foo_bar", producer.lastOnRenderPreviewId)
      assertEquals(3L, producer.lastOnRenderMetrics?.get("tookMs"))
    }
  }

  /**
   * Overrides carried in the fetch's `params` bag are threaded into the re-render payload (so a
   * `?scroll=long`-style themed fetch re-renders at those overrides), and the `force` flag is
   * stripped before the post-rerender re-ask (so it doesn't re-trigger `RequiresRerender`).
   */
  test(
    "rerender threads overrides into payload and strips force on reask",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    val producer = FakeProducer(modeForKind = mapOf("a11y/hierarchy" to "a11y"))
    runWithServer(producer = producer) { rpc ->
      rpc.initialize()
      // uiMode rides a typed token; maxWidthPx rides the base64 `overrides=` extension bag — assert
      // both channels thread through, matching what the normal render lane's encoder carries.
      val overridesJson =
        Json.encodeToString(
          PreviewOverrides.serializer(),
          PreviewOverrides(uiMode = UiMode.DARK, maxWidthPx = 480),
        )
      rpc.send(
        """
        {"jsonrpc":"2.0","id":51,"method":"data/fetch","params":{
          "previewId":"com.example.Foo_bar","kind":"a11y/hierarchy",
          "params":{"force":true,"overrides":$overridesJson}
        }}
        """
          .trimIndent(),
      )

      val response = rpc.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 51 }
      assertNotNull(response, "data/fetch should resolve once the re-render produces the payload")
      assertNotNull(
        response!!["result"]?.jsonObject?.get("payload"),
        "payload must be present on Ok",
      )

      val target = producer.lastRenderTarget as? RenderTarget.Preview
      assertNotNull(target, "producer should observe the host target")
      assertEquals("a11y", target!!.renderMode, "render target should carry the mode")
      // The fetched kind rides on the target so an on-demand post-capture processor producing it
      // (`PostCaptureGate`) runs on this re-render.
      assertEquals(
        setOf("a11y/hierarchy"),
        target.dataKinds,
        "render target should request the fetched kind",
      )
      assertEquals(
        UiMode.DARK,
        target.overrides?.uiMode,
        "the caller's overrides must thread into the re-render",
      )
      // The post-rerender re-ask must not carry `force` (else it would loop on RequiresRerender).
      val reaskParams = producer.lastFetchParams as? JsonObject
      assertNull(
        reaskParams?.get("force"),
        "force must be stripped before the post-rerender re-ask",
      )
      // The overrides must also reach `onRender` (registered against the hostId) so per-render
      // metadata (locale / font-scale) isn't recorded as the default preview's.
      assertEquals(
        UiMode.DARK,
        producer.lastOnRenderOverrides?.uiMode,
        "onRender should observe the fetch overrides",
      )
    }
  }

  /**
   * `renderNow(overrides)` then `data/fetch` of an on-demand kind that render skipped: the
   * same-mode re-render the fetch drives must run at that render's overrides, not the preview's
   * defaults. Without them the UI builder's revision-pinned SVG export came back as the export of
   * the packaged preview's empty default document (compose-preview-server#1795).
   */
  test(
    "rerender for a skipped on demand kind reuses the latest render overrides",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    val producer =
      FakeProducer(modeForKind = mapOf("compose/figma-svg" to ""), producedOnlyWhenRequested = true)
    runWithServer(producer = producer) { rpc ->
      rpc.initialize()
      rpc.send(
        """{"jsonrpc":"2.0","id":2,"method":"renderNow","params":{
            "previews":["preview-D"],"tier":"fast","overrides":{"widthPx":321,"heightPx":123}}}""",
      )
      assertNotNull(
        rpc.pollUntil { it["method"]?.jsonPrimitive?.contentOrNull == "renderFinished" },
      )
      assertFalse(producer.renderObserved, "the plain render skipped the on-demand kind")

      rpc.send(
        """
        {"jsonrpc":"2.0","id":61,"method":"data/fetch","params":{
          "previewId":"preview-D","kind":"compose/figma-svg"
        }}
        """
          .trimIndent(),
      )
      val response = rpc.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 61 }
      assertNotNull(response, "data/fetch should resolve once the re-render produces the payload")
      assertNotNull(
        response!!["result"]?.jsonObject?.get("payload"),
        "payload must be present on Ok",
      )

      val target = producer.lastRenderTarget as? RenderTarget.Preview
      assertNotNull(target)
      assertEquals(setOf("compose/figma-svg"), target!!.dataKinds)
      assertEquals(
        321 to 123,
        target.overrides?.widthPx to target.overrides?.heightPx,
        "the re-render must run at the latest render's overrides",
      )
      assertEquals(2, producer.renderSubmits.get())
    }
  }

  /**
   * A fetch-driven re-render in another mode is a different artefact the caller describes itself,
   * so the latest render's overrides are not borrowed there.
   */
  test(
    "rerender in another mode does not borrow the latest render overrides",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    val producer =
      FakeProducer(
        modeForKind = mapOf("a11y/hierarchy" to "a11y"),
        producedOnlyWhenRequested = true,
      )
    runWithServer(producer = producer) { rpc ->
      rpc.initialize()
      rpc.send(
        """{"jsonrpc":"2.0","id":2,"method":"renderNow","params":{
            "previews":["preview-E"],"tier":"fast","overrides":{"widthPx":321}}}""",
      )
      assertNotNull(
        rpc.pollUntil { it["method"]?.jsonPrimitive?.contentOrNull == "renderFinished" },
      )
      rpc.send(
        """{"jsonrpc":"2.0","id":62,"method":"data/fetch","params":{
            "previewId":"preview-E","kind":"a11y/hierarchy"}}""",
      )
      assertNotNull(rpc.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 62 })
      val target = producer.lastRenderTarget as? RenderTarget.Preview
      assertEquals("a11y", target!!.renderMode)
      assertNull(target.overrides)
    }
  }

  /**
   * Budget exceeded. The producer never resolves its render (host blocks indefinitely), so the
   * fetch worker hits its budget timer. Per spec: budget tripped -> `DataProductBudgetExceeded`
   * (-32023); the render is not cancelled, the fetch just stops waiting.
   */
  test(
    "rerender budget exceeded returns minus 32023 and does not cancel render",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    val producer = FakeProducer(modeForKind = mapOf("a11y/hierarchy" to "a11y"))
    runWithServer(
      producer = producer,
      // Block forever - anything past the budget below trips the timeout branch.
      blockHostSubmits = true,
      // Pin tiny so the test takes ~75ms in the timeout branch rather than the default 30s.
      dataFetchRerenderBudgetMs = 75,
    ) { rpc ->
      rpc.initialize()
      rpc.send(
        """
        {"jsonrpc":"2.0","id":7,"method":"data/fetch","params":{
          "previewId":"preview-X","kind":"a11y/hierarchy"
        }}
        """
          .trimIndent(),
      )
      val response = rpc.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 7 }
      assertNotNull(response, "data/fetch should resolve via the budget-timeout branch")
      assertNull(response!!["result"], "budget-timeout response carries no result")
      val error = response["error"]?.jsonObject
      assertNotNull(error, "budget-timeout response must carry a JSON-RPC error")
      assertEquals(
        -32023,
        error!!["code"]?.jsonPrimitive?.intOrNull,
        "must surface DataProductBudgetExceeded (-32023)",
      )
      // No `renderFailed` notification - the render is blocked, not cancelled. This confirms
      // we honour the no-mid-render-cancellation invariant from PROTOCOL.md section 8.
      val sawRenderFailed =
        rpc.history.toList().any { it["method"]?.jsonPrimitive?.contentOrNull == "renderFailed" }
      assertFalse(
        sawRenderFailed,
        "budget timeout must not surface as a renderFailed notification - render is in-flight",
      )
    }
  }

  /**
   * Producer raises `FetchFailed` *after* the re-render lands (e.g. its projection step blew up).
   * Dispatcher must surface `DataProductFetchFailed` (-32022) to the client, not silently retry.
   */
  test(
    "rerender then producer failure returns minus 32022",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    val producer =
      FakeProducer(
        modeForKind = mapOf("a11y/hierarchy" to "a11y"),
        postRerenderOutcome =
          DataProductRegistry.Outcome.FetchFailed(
            message = "projection blew up",
            errorKind = "projection",
          ),
      )
    runWithServer(producer = producer) { rpc ->
      rpc.initialize()
      rpc.send(
        """
        {"jsonrpc":"2.0","id":11,"method":"data/fetch","params":{
          "previewId":"preview-Y","kind":"a11y/hierarchy"
        }}
        """
          .trimIndent(),
      )
      val response = rpc.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 11 }
      assertNotNull(response)
      val error = response!!["error"]?.jsonObject
      assertNotNull(error, "post-rerender producer failure must surface as JSON-RPC error")
      assertEquals(
        -32022,
        error!!["code"]?.jsonPrimitive?.intOrNull,
        "must surface DataProductFetchFailed (-32022)",
      )
    }
  }

  /**
   * Producer returns `RequiresRerender` *again* after the re-render lands. The dispatcher must NOT
   * recurse infinitely - surface a `DataProductFetchFailed` once and stop.
   */
  test(
    "rerender then second requires rerender does not loop",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 30_000.milliseconds),
  ) {
    val producer =
      FakeProducer(
        modeForKind = mapOf("a11y/hierarchy" to "a11y"),
        postRerenderOutcome = DataProductRegistry.Outcome.RequiresRerender("a11y"),
      )
    runWithServer(producer = producer) { rpc ->
      rpc.initialize()
      rpc.send(
        """
        {"jsonrpc":"2.0","id":31,"method":"data/fetch","params":{
          "previewId":"preview-Z","kind":"a11y/hierarchy"
        }}
        """
          .trimIndent(),
      )
      val response = rpc.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 31 }
      assertNotNull(response)
      val error = response!!["error"]?.jsonObject
      assertNotNull(error)
      assertEquals(-32022, error!!["code"]?.jsonPrimitive?.intOrNull)
    }
  }

  /**
   * Pre-render-on-demand fast paths still work - `Outcome.Ok` returned directly skips the worker
   * entirely. Pins that we haven't accidentally regressed the D1 "kind already produced" path by
   * routing it through the new D3 worker.
   */
  test(
    "ok outcome short circuits without a rerender",
    testConfig = TestConfig.testScope(isEnabled = true, timeout = 15_000.milliseconds),
  ) {
    val producer =
      FakeProducer(
        // No re-render mode configured - first fetch returns Ok directly.
        modeForKind = emptyMap(),
        immediateOk =
          DataFetchResult(
            kind = "a11y/atf",
            schemaVersion = 1,
            payload = buildJsonObject { /* empty payload is fine for the test */ },
          ),
      )
    runWithServer(producer = producer) { rpc ->
      rpc.initialize()
      rpc.send(
        """
        {"jsonrpc":"2.0","id":99,"method":"data/fetch","params":{
          "previewId":"preview-Q","kind":"a11y/atf"
        }}
        """
          .trimIndent(),
      )
      val response = rpc.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 99 }
      assertNotNull(response)
      val result = response!!["result"]!!.jsonObject
      assertEquals("a11y/atf", result["kind"]?.jsonPrimitive?.contentOrNull)

      // Critically: no render notifications were emitted - D1 fast path bypasses the queue.
      val sawRender =
        rpc.history.toList().any {
          val method = it["method"]?.jsonPrimitive?.contentOrNull
          method == "renderStarted" || method == "renderFinished"
        }
      assertFalse(sawRender, "Ok-shortcut must not trigger a render - only RequiresRerender does")
      assertEquals(0, producer.renderSubmits.get(), "Ok shortcut must not call the host")
    }
  }
}

// -------------------------------------------------------------------------
// Test infrastructure
// -------------------------------------------------------------------------
/**
 * In-memory [DataProductRegistry] driven by per-test config:
 * - [modeForKind] tells the first fetch for a given kind to return `RequiresRerender(<mode>)`.
 * - After the dispatcher's re-render lands ([renderObserved] is set), subsequent fetches for that
 *   kind return [postRerenderOutcome] (defaults to a synthetic `Ok` payload).
 * - [immediateOk] lets a test inject "Ok on first call, no re-render needed" for the D1 fast-path
 *   regression coverage.
 */
private class FakeProducer(
  private val modeForKind: Map<String, String>,
  private val postRerenderOutcome: DataProductRegistry.Outcome? = null,
  private val immediateOk: DataFetchResult? = null,
  /**
   * Only a render that asked for one of [modeForKind]'s kinds produces it — the shape of an
   * on-demand kind (`compose/figma-svg`, [PostCaptureGate]) that an unsubscribed render skips.
   */
  private val producedOnlyWhenRequested: Boolean = false,
) : DataProductRegistry {

  val renderSubmits = AtomicInteger(0)
  @Volatile var lastRenderTarget: RenderTarget? = null
  @Volatile var lastFetchParams: JsonElement? = null
  @Volatile var renderObserved: Boolean = false
  val onRenderCalls = AtomicInteger(0)
  @Volatile var lastOnRenderPreviewId: String? = null
  @Volatile var lastOnRenderMetrics: Map<String, Long>? = null

  override val capabilities: List<DataProductCapability> =
    modeForKind.keys
      .map { kind ->
        DataProductCapability(
          kind = kind,
          schemaVersion = 1,
          transport = DataProductTransport.INLINE,
          attachable = true,
          fetchable = true,
          requiresRerender = true,
        )
      }
      .ifEmpty {
        immediateOk?.let { ok ->
          listOf(
            DataProductCapability(
              kind = ok.kind,
              schemaVersion = ok.schemaVersion,
              transport = DataProductTransport.INLINE,
              attachable = false,
              fetchable = true,
              requiresRerender = false,
            ),
          )
        } ?: emptyList()
      }

  override fun fetch(
    previewId: String,
    kind: String,
    params: JsonElement?,
    inline: Boolean,
  ): DataProductRegistry.Outcome {
    lastFetchParams = params
    if (immediateOk != null && kind == immediateOk.kind) {
      return DataProductRegistry.Outcome.Ok(immediateOk)
    }
    val mode = modeForKind[kind] ?: return DataProductRegistry.Outcome.Unknown
    if (!renderObserved) {
      return DataProductRegistry.Outcome.RequiresRerender(mode)
    }
    return postRerenderOutcome
      ?: DataProductRegistry.Outcome.Ok(
        DataFetchResult(
          kind = kind,
          schemaVersion = 1,
          payload = buildJsonObject { /* deterministic empty payload */ },
        ),
      )
  }

  override fun attachmentsFor(previewId: String, kinds: Set<String>) =
    emptyList<ee.schimke.composeai.daemon.protocol.DataProductAttachment>()

  @Volatile var lastOnRenderOverrides: PreviewOverrides? = null

  override fun onRender(
    previewId: String,
    result: RenderResult,
    overrides: PreviewOverrides?,
    previewContext: ee.schimke.composeai.data.render.PreviewContext?,
  ) {
    onRenderCalls.incrementAndGet()
    lastOnRenderPreviewId = previewId
    lastOnRenderMetrics = result.metrics
    lastOnRenderOverrides = overrides
  }

  /** Called by [TestRenderHost] when the dispatcher submits a render. */
  fun observeRenderSubmit(target: RenderTarget) {
    renderSubmits.incrementAndGet()
    lastRenderTarget = target
    if (
      !producedOnlyWhenRequested ||
        (target as? RenderTarget.Preview)?.dataKinds.orEmpty().any { it in modeForKind }
    ) {
      renderObserved = true
    }
  }
}

/**
 * [RenderHost] for the data-fetch tests. Either completes renders instantly (writing the payload
 * back through the producer so the next `fetch` returns `Ok`) or blocks forever (driving the
 * budget-timeout branch).
 */
private class TestRenderHost(
  private val producer: FakeProducer,
  private val blockSubmits: Boolean,
) : RenderHost {
  private val queue = LinkedBlockingQueue<RenderRequest>()
  private val results =
    java.util.concurrent.ConcurrentHashMap<Long, LinkedBlockingQueue<RenderResult>>()
  @Volatile private var stopped = false
  val interruptCount = AtomicInteger(0)
  private val worker =
    Thread(
        {
          while (!stopped) {
            val req =
              try {
                queue.poll(50, TimeUnit.MILLISECONDS)
              } catch (_: InterruptedException) {
                interruptCount.incrementAndGet()
                Thread.currentThread().interrupt()
                return@Thread
              } ?: continue
            when (req) {
              is RenderRequest.Render -> {
                producer.observeRenderSubmit(req.target)
                if (blockSubmits) {
                  // Hold the render forever - the dispatcher's budget timer is what trips
                  // the test's data/fetch response, and we want to confirm the render is
                  // not cancelled out from under us.
                  continue
                }
                val result =
                  RenderResult(
                    id = req.id,
                    classLoaderHashCode = 0,
                    classLoaderName = "test",
                    metrics = mapOf("tookMs" to 3L),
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
        "data-fetch-test-render-host",
      )
      .apply { isDaemon = true }

  override fun start() {
    worker.start()
  }

  override fun submit(request: RenderRequest, timeoutMs: Long): RenderResult {
    require(request is RenderRequest.Render)
    queue.put(request)
    val q = results.computeIfAbsent(request.id) { LinkedBlockingQueue() }
    val result = q.poll(timeoutMs, TimeUnit.MILLISECONDS)
    return result ?: error("TestRenderHost.submit($request) timed out")
  }

  override fun shutdown(timeoutMs: Long) {
    stopped = true
    queue.put(RenderRequest.Shutdown)
    worker.join(timeoutMs)
  }
}

private class RpcDriver(
  private val clientToServerOut: PipedOutputStream,
  val received: LinkedBlockingQueue<JsonObject>,
  /**
   * Append-only snapshot of every message the reader has parsed. `pollUntil` drains [received] but
   * [history] retains the full timeline for "did we ever see X" assertions.
   */
  val history: List<JsonObject>,
) {
  fun send(text: String) {
    val payload = text.toByteArray(Charsets.UTF_8)
    clientToServerOut.write(
      "Content-Length: ${payload.size}\r\n\r\n".toByteArray(Charsets.US_ASCII),
    )
    clientToServerOut.write(payload)
    clientToServerOut.flush()
  }

  fun initialize() {
    send(
      """
      {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
        "protocolVersion":2,
        "clientVersion":"test",
        "workspaceRoot":"/tmp",
        "moduleId":":test",
        "moduleProjectDir":"/tmp",
        "capabilities":{"visibility":true,"metrics":false}
      }}
      """
        .trimIndent(),
    )
    pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 1 }
      ?: error("initialize response should arrive")
    send("""{"jsonrpc":"2.0","method":"initialized","params":{}}""")
  }

  fun pollUntil(timeoutMs: Long = 10_000, matcher: (JsonObject) -> Boolean): JsonObject? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0)
      val msg = received.poll(remaining, TimeUnit.MILLISECONDS) ?: return null
      if (matcher(msg)) return msg
    }
    return null
  }
}

private val json = Json { ignoreUnknownKeys = true }

private fun runWithServer(
  producer: FakeProducer,
  blockHostSubmits: Boolean = false,
  dataFetchRerenderBudgetMs: Long = JsonRpcServer.DEFAULT_DATA_FETCH_RERENDER_BUDGET_MS,
  block: (RpcDriver) -> Unit,
) {
  val clientToServerOut = PipedOutputStream()
  val clientToServerIn = PipedInputStream(clientToServerOut, 64 * 1024)
  val serverToClientOut = PipedOutputStream()
  val serverToClientIn = PipedInputStream(serverToClientOut, 64 * 1024)

  val host = TestRenderHost(producer, blockSubmits = blockHostSubmits)
  val exitCode = AtomicInteger(-1)
  val exitLatch = CountDownLatch(1)
  val server =
    JsonRpcServer(
      input = clientToServerIn,
      output = serverToClientOut,
      host = host,
      daemonVersion = "test",
      idleTimeoutMs = 100L,
      extensions =
        ExtensionRegistry(listOf(Extension(id = "test/producer", dataProductRegistry = producer)))
          .also { it.enable(listOf("test/producer")) },
      dataFetchRerenderBudgetMs = dataFetchRerenderBudgetMs,
      onExit = { code ->
        exitCode.set(code)
        exitLatch.countDown()
      },
    )
  val serverThread =
    Thread({ server.run() }, "data-fetch-rerender-server").apply { isDaemon = true }
  serverThread.start()

  val received = LinkedBlockingQueue<JsonObject>()
  val history = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
  val readerThread =
    Thread(
        {
          try {
            val reader = ContentLengthFramer(serverToClientIn)
            while (true) {
              val frame = reader.readFrame() ?: break
              val obj = json.parseToJsonElement(frame.toString(Charsets.UTF_8)).jsonObject
              history.add(obj)
              received.put(obj)
            }
          } catch (_: Throwable) {}
        },
        "data-fetch-rerender-reader",
      )
      .apply { isDaemon = true }
  readerThread.start()

  val driver =
    RpcDriver(clientToServerOut = clientToServerOut, received = received, history = history)
  try {
    block(driver)
    // Tear down - drop subscriptions / let renders drain. Skip shutdown for the
    // budget-blocked test (the host worker would block forever); fall back to closing pipes.
    if (!blockHostSubmits) {
      driver.send("""{"jsonrpc":"2.0","id":9999,"method":"shutdown"}""")
      driver.pollUntil { it["id"]?.jsonPrimitive?.intOrNull == 9999 }
      driver.send("""{"jsonrpc":"2.0","method":"exit"}""")
      assertTrue(exitLatch.await(10, TimeUnit.SECONDS), "server should exit cleanly within 10s")
    }
    // Render thread interrupt invariant - fetch-driven re-renders must not interrupt the host.
    assertEquals(
      0,
      host.interruptCount.get(),
      "fetch-driven re-renders must not interrupt the render thread",
    )
  } finally {
    try {
      clientToServerOut.close()
    } catch (_: Throwable) {}
    try {
      serverToClientIn.close()
    } catch (_: Throwable) {}
    serverThread.join(5_000)
  }
}
