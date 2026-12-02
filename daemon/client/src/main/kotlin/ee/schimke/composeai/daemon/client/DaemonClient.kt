package ee.schimke.composeai.daemon.client

import ee.schimke.composeai.daemon.protocol.BootPhase
import ee.schimke.composeai.daemon.protocol.BootProgressParams
import ee.schimke.composeai.daemon.protocol.ChangeType
import ee.schimke.composeai.daemon.protocol.ClientCapabilities
import ee.schimke.composeai.daemon.protocol.CompileSourcesParams
import ee.schimke.composeai.daemon.protocol.CompileSourcesResult
import ee.schimke.composeai.daemon.protocol.CompileWarmUpParams
import ee.schimke.composeai.daemon.protocol.CompileWarmUpResult
import ee.schimke.composeai.daemon.protocol.DataFetchParams
import ee.schimke.composeai.daemon.protocol.DataFetchResult
import ee.schimke.composeai.daemon.protocol.DataSubscribeParams
import ee.schimke.composeai.daemon.protocol.DataSubscribeResult
import ee.schimke.composeai.daemon.protocol.ExtensionsDisableParams
import ee.schimke.composeai.daemon.protocol.ExtensionsDisableResult
import ee.schimke.composeai.daemon.protocol.ExtensionsEnableParams
import ee.schimke.composeai.daemon.protocol.ExtensionsEnableResult
import ee.schimke.composeai.daemon.protocol.ExtensionsListResult
import ee.schimke.composeai.daemon.protocol.FileChangedParams
import ee.schimke.composeai.daemon.protocol.FileKind
import ee.schimke.composeai.daemon.protocol.HistoryDiffMode
import ee.schimke.composeai.daemon.protocol.HistoryDiffParams
import ee.schimke.composeai.daemon.protocol.HistoryDiffResult
import ee.schimke.composeai.daemon.protocol.HistoryListParams
import ee.schimke.composeai.daemon.protocol.HistoryListResult
import ee.schimke.composeai.daemon.protocol.HistoryReadParams
import ee.schimke.composeai.daemon.protocol.HistoryReadResultDto
import ee.schimke.composeai.daemon.protocol.InitializeParams
import ee.schimke.composeai.daemon.protocol.InitializeResult
import ee.schimke.composeai.daemon.protocol.InteractiveInputKind
import ee.schimke.composeai.daemon.protocol.InteractiveInputParams
import ee.schimke.composeai.daemon.protocol.JsonRpcNotification
import ee.schimke.composeai.daemon.protocol.JsonRpcRequest
import ee.schimke.composeai.daemon.protocol.Options
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.PreviewRowsParams
import ee.schimke.composeai.daemon.protocol.PreviewRowsResult
import ee.schimke.composeai.daemon.protocol.RecordingEncodeParams
import ee.schimke.composeai.daemon.protocol.RecordingEncodeResult
import ee.schimke.composeai.daemon.protocol.RecordingFormat
import ee.schimke.composeai.daemon.protocol.RecordingScriptEvent
import ee.schimke.composeai.daemon.protocol.RecordingScriptParams
import ee.schimke.composeai.daemon.protocol.RecordingStartParams
import ee.schimke.composeai.daemon.protocol.RecordingStartResult
import ee.schimke.composeai.daemon.protocol.RecordingStopParams
import ee.schimke.composeai.daemon.protocol.RecordingStopResult
import ee.schimke.composeai.daemon.protocol.RenderNowParams
import ee.schimke.composeai.daemon.protocol.RenderNowResult
import ee.schimke.composeai.daemon.protocol.RenderTier
import ee.schimke.composeai.daemon.protocol.SetFocusParams
import ee.schimke.composeai.daemon.protocol.SetVisibleParams
import ee.schimke.composeai.daemon.protocol.StreamCodec
import ee.schimke.composeai.daemon.protocol.StreamStartParams
import ee.schimke.composeai.daemon.protocol.StreamStartResult
import ee.schimke.composeai.daemon.protocol.StreamStopParams
import ee.schimke.composeai.daemon.protocol.StreamVisibilityParams
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * A JSON-RPC client over `Content-Length`-framed stdio against a single daemon JVM, paired with a
 * callback-driven notification stream. The structure mirrors
 * [`HarnessClient`][ee.schimke.composeai.daemon.harness.HarnessClient] from `:daemon:harness`, with
 * two changes:
 *
 * 1. The transport is taken as `(InputStream, OutputStream)` rather than wrapping a [Process], so
 *    tests can drive the client over an in-memory pipe without a subprocess.
 * 2. Notifications are dispatched via [onNotification] rather than queued for caller polling — the
 *    MCP supervisor consumes every notification (`renderFinished` → push update; `discoveryUpdated`
 *    → list_changed; `classpathDirty` → respawn) so we don't need the predicate-poll API the
 *    harness uses for assertions.
 */
public class DaemonClient(
  private val input: InputStream,
  private val output: OutputStream,
  /** Notification sink. Called from the reader thread; handlers must not block. */
  private val onNotification: (method: String, params: JsonObject?) -> Unit,
  /** Optional: invoked when the read thread observes EOF. Supervisor uses this for respawn. */
  private val onClose: () -> Unit = {},
  threadName: String = "mcp-daemon-client-reader",
) : DaemonSession, Closeable {

  private val json = Json { ignoreUnknownKeys = true }
  private val nextId = AtomicLong(1)
  private val responseSlots = ConcurrentHashMap<Long, LinkedBlockingQueue<JsonObject>>()
  private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
  /**
   * Set once the reader has stopped (EOF: the daemon process exited, or [close]). Requests waiting
   * for a reply, and any sent after, then fail at once instead of waiting out their timeout: a
   * daemon that died on startup (a stale classpath, `ClassNotFoundException`) left `initialize`
   * blocked for its whole two minutes.
   */
  @Volatile private var readerStopped = false
  private val readerThread =
    Thread({ runReader() }, threadName).apply {
      isDaemon = true
      start()
    }

  /** Drives `initialize` + `initialized`. Returns the daemon's [InitializeResult]. */
  override fun initialize(
    workspaceRoot: String,
    moduleId: String,
    moduleProjectDir: String,
    capabilities: ClientCapabilities,
    attachDataProducts: List<String>?,
    maxRenderMs: Long?,
    timeout: Duration,
  ): InitializeResult =
    sendInitialize(
      workspaceRoot,
      moduleId,
      moduleProjectDir,
      capabilities,
      attachDataProducts,
      maxRenderMs,
      timeout,
    )

  /**
   * [initialize], asking the daemon to answer before its host is up and to report the boot as it
   * goes (compose-ai-tools#6114). Each `bootProgress` reaches [onBootProgress] on the reader thread
   * (it must not block), so a caller can show "booting sandbox 0…" rather than nothing for the ten
   * or more seconds a cold Robolectric start takes, and can tell a slow boot from a hung one.
   *
   * Returns once the daemon can render — exactly when [initialize] would — so a caller needs no
   * other change. A daemon that predates the capability, or whose host was already up, simply
   * answers late and reports nothing. [timeout] bounds the whole wait, answer and boot together.
   * Throws [DaemonBootFailedException] when the daemon reports that its host failed to start.
   */
  override fun initializeWithBootProgress(
    workspaceRoot: String,
    moduleId: String,
    moduleProjectDir: String,
    capabilities: ClientCapabilities,
    attachDataProducts: List<String>?,
    maxRenderMs: Long?,
    timeout: Duration,
    onBootProgress: (BootProgressParams) -> Unit,
  ): InitializeResult {
    val deadlineNs = System.nanoTime() + timeout.inWholeNanoseconds
    val terminal = LinkedBlockingQueue<BootProgressParams>()
    bootProgressListener = { progress ->
      runCatching { onBootProgress(progress) }
      if (progress.phase in TERMINAL_BOOT_PHASES) terminal.offer(progress)
    }
    try {
      val result =
        sendInitialize(
          workspaceRoot,
          moduleId,
          moduleProjectDir,
          capabilities.newBuilder().also { it.bootProgress = true }.build(),
          attachDataProducts,
          maxRenderMs,
          timeout,
        )
      if (!result.booting) return result
      val leftMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0)
      val end =
        terminal.poll(leftMs, TimeUnit.MILLISECONDS)
          ?: error(
            "DaemonClient: daemon answered initialize but did not finish booting in $timeout",
          )
      if (end.phase == BootPhase.FAILED) {
        throw DaemonBootFailedException(end.message ?: "the daemon's host failed to start")
      }
      return result
    } finally {
      bootProgressListener = null
    }
  }

  /** compose-ai-tools#6114 — set only inside [initializeWithBootProgress]. */
  @Volatile private var bootProgressListener: ((BootProgressParams) -> Unit)? = null

  private fun sendInitialize(
    workspaceRoot: String,
    moduleId: String,
    moduleProjectDir: String,
    capabilities: ClientCapabilities,
    attachDataProducts: List<String>?,
    maxRenderMs: Long?,
    timeout: Duration,
  ): InitializeResult {
    val id = nextId.getAndIncrement()
    val params =
      InitializeParams(
        protocolVersion = 2,
        clientVersion = "compose-preview-mcp/v0",
        workspaceRoot = workspaceRoot,
        moduleId = moduleId,
        moduleProjectDir = moduleProjectDir,
        capabilities = capabilities,
        // Keep options absent when the caller has no overrides. `encodeDefaults = false` then
        // preserves the pre-options wire shape for ordinary interactive clients.
        options =
          if (attachDataProducts.isNullOrEmpty() && maxRenderMs == null) null
          else
            Options(
              attachDataProducts = attachDataProducts?.takeIf { it.isNotEmpty() },
              maxRenderMs = maxRenderMs,
            ),
      )
    val request =
      JsonRpcRequest(
        id = id,
        method = "initialize",
        params = json.encodeToJsonElement(InitializeParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val resultElem =
      response["result"]
        ?: error("initialize: no result — error=${response["error"]}, full=$response")
    val result = json.decodeFromJsonElement(InitializeResult.serializer(), resultElem)
    sendNotification("initialized", JsonObject(emptyMap()))
    return result
  }

  override fun setVisible(ids: List<String>): Unit =
    sendNotification(
      "setVisible",
      json.encodeToJsonElement(SetVisibleParams.serializer(), SetVisibleParams(ids = ids)),
    )

  override fun setFocus(ids: List<String>): Unit =
    sendNotification(
      "setFocus",
      json.encodeToJsonElement(SetFocusParams.serializer(), SetFocusParams(ids = ids)),
    )

  override fun fileChanged(
    path: String,
    kind: FileKind,
    changeType: ChangeType,
  ): Unit =
    sendNotification(
      "fileChanged",
      json.encodeToJsonElement(
        FileChangedParams.serializer(),
        FileChangedParams(path = path, kind = kind, changeType = changeType),
      ),
    )

  /** Drives `renderNow` for the given preview ids at the given [tier]. */
  override fun renderNow(
    previews: List<String>,
    tier: RenderTier,
    reason: String?,
    overrides: PreviewOverrides?,
    timeout: Duration,
  ): RenderNowResult {
    val id = nextId.getAndIncrement()
    val params =
      RenderNowParams(previews = previews, tier = tier, reason = reason, overrides = overrides)
    val request =
      JsonRpcRequest(
        id = id,
        method = "renderNow",
        params = json.encodeToJsonElement(RenderNowParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val resultElem =
      response["result"]
        ?: error("renderNow: no result — error=${response["error"]}, full=$response")
    return json.decodeFromJsonElement(RenderNowResult.serializer(), resultElem)
  }

  /** Drives `preview/rows` — see [DaemonSession.previewRows]. */
  override fun previewRows(previewId: String, timeout: Duration): PreviewRowsResult? {
    val id = nextId.getAndIncrement()
    val request =
      JsonRpcRequest(
        id = id,
        method = "preview/rows",
        params =
          json.encodeToJsonElement(PreviewRowsParams.serializer(), PreviewRowsParams(previewId)),
      )
    val response = sendAndAwait(id, request, timeout)
    val error = response["error"]
    if (error is JsonObject && error["code"]?.jsonPrimitive?.intOrNull == METHOD_NOT_FOUND) {
      return null
    }
    val resultElem =
      response["result"] ?: error("preview/rows: no result — error=$error, full=$response")
    return json.decodeFromJsonElement(PreviewRowsResult.serializer(), resultElem)
  }

  // ---------------------------------------------------------------------------
  // History (H2 / H3) — see PROTOCOL.md § 5 (`history/list` / `history/read` /
  // `history/diff`). The MCP server's history mapping (H6) calls these.
  // ---------------------------------------------------------------------------

  /** Drives `history/list`. Default no-filter call returns recent entries across all previews. */
  override fun historyList(
    params: HistoryListParams,
    timeout: Duration,
  ): HistoryListResult {
    val id = nextId.getAndIncrement()
    val request =
      JsonRpcRequest(
        id = id,
        method = "history/list",
        params = json.encodeToJsonElement(HistoryListParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val resultElem =
      response["result"]
        ?: error("history/list: no result — error=${response["error"]}, full=$response")
    return json.decodeFromJsonElement(HistoryListResult.serializer(), resultElem)
  }

  /** Drives `compileSources` — see [DaemonSession.compileSources]. */
  override fun compileSources(
    params: CompileSourcesParams,
    timeout: Duration,
  ): CompileSourcesResult {
    val id = nextId.getAndIncrement()
    val request =
      JsonRpcRequest(
        id = id,
        method = "compileSources",
        params = json.encodeToJsonElement(CompileSourcesParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val resultElem =
      response["result"]
        ?: error("compileSources: no result — error=${response["error"]}, full=$response")
    return json.decodeFromJsonElement(CompileSourcesResult.serializer(), resultElem)
  }

  /** Drives `compileWarmUp` — see [DaemonSession.compileWarmUp]. */
  override fun compileWarmUp(sources: List<String>, timeout: Duration): CompileWarmUpResult? {
    val id = nextId.getAndIncrement()
    val params =
      json.encodeToJsonElement(
        CompileWarmUpParams.serializer(),
        CompileWarmUpParams.Builder().also { it.sources = sources }.build(),
      )
    val request = JsonRpcRequest(id = id, method = CompileWarmUpResult.METHOD, params = params)
    val response = sendAndAwait(id, request, timeout)
    val error = response["error"]
    if (error is JsonObject && error["code"]?.jsonPrimitive?.intOrNull == METHOD_NOT_FOUND) {
      return null
    }
    val resultElem =
      response["result"] ?: error("compileWarmUp: no result — error=$error, full=$response")
    return json.decodeFromJsonElement(CompileWarmUpResult.serializer(), resultElem)
  }

  /** Drives `history/read`. With [inline] = true the daemon returns base64 PNG bytes inline. */
  override fun historyRead(
    entryId: String,
    inline: Boolean,
    timeout: Duration,
  ): HistoryReadResultDto {
    val id = nextId.getAndIncrement()
    val params = HistoryReadParams(id = entryId, inline = inline)
    val request =
      JsonRpcRequest(
        id = id,
        method = "history/read",
        params = json.encodeToJsonElement(HistoryReadParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val resultElem =
      response["result"]
        ?: error("history/read: no result — error=${response["error"]}, full=$response")
    return json.decodeFromJsonElement(HistoryReadResultDto.serializer(), resultElem)
  }

  /** Drives `history/diff` (metadata mode by default). */
  override fun historyDiff(
    fromId: String,
    toId: String,
    mode: HistoryDiffMode,
    timeout: Duration,
  ): HistoryDiffResult {
    val id = nextId.getAndIncrement()
    val params = HistoryDiffParams(from = fromId, to = toId, mode = mode)
    val request =
      JsonRpcRequest(
        id = id,
        method = "history/diff",
        params = json.encodeToJsonElement(HistoryDiffParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val resultElem =
      response["result"]
        ?: error("history/diff: no result — error=${response["error"]}, full=$response")
    return json.decodeFromJsonElement(HistoryDiffResult.serializer(), resultElem)
  }

  // ---------------------------------------------------------------------------
  // D1 — data products. See docs/daemon/DATA-PRODUCTS.md § "Wire surface".
  // ---------------------------------------------------------------------------

  /**
   * Drives `data/fetch` for one `(previewId, kind)` pair against the latest render. The daemon
   * resolves to one of:
   *
   * - already-computed payload from the last render (cheap),
   * - a re-projection against the cached state (bounded cost),
   * - a re-render in the right mode then the payload (subject to the daemon's per-request budget).
   *
   * Errors are surfaced as exceptions rather than swallowed: the MCP-side caller wraps them into
   * the tool result so the agent sees the exact wire-error name (`DataProductUnknown`,
   * `DataProductNotAvailable`, `DataProductFetchFailed`, `DataProductBudgetExceeded`).
   */
  override fun dataFetch(
    previewId: String,
    kind: String,
    params: kotlinx.serialization.json.JsonElement?,
    inline: Boolean,
    timeout: Duration,
  ): DataFetchResult {
    val id = nextId.getAndIncrement()
    val request =
      JsonRpcRequest(
        id = id,
        method = "data/fetch",
        params =
          json.encodeToJsonElement(
            DataFetchParams.serializer(),
            DataFetchParams(previewId = previewId, kind = kind, params = params, inline = inline),
          ),
      )
    val response = sendAndAwait(id, request, timeout)
    val errorElem = response["error"] as? JsonObject
    if (errorElem != null) throw DataProductWireException.from(errorElem)
    val resultElem = response["result"] ?: error("data/fetch: no result — full=$response")
    return json.decodeFromJsonElement(DataFetchResult.serializer(), resultElem)
  }

  /**
   * Drives `data/subscribe`. Idempotent on the daemon side; subscriptions are sticky-while-visible
   * — the daemon drops them automatically when the preview leaves the most recent `setVisible` set
   * (see DATA-PRODUCTS.md). Re-subscribe when the preview returns to view.
   */
  override fun dataSubscribe(
    previewId: String,
    kind: String,
    timeout: Duration,
  ): DataSubscribeResult = dataSubOrUnsub("data/subscribe", previewId, kind, timeout)

  /** Drives `data/unsubscribe`. See [dataSubscribe]. */
  override fun dataUnsubscribe(
    previewId: String,
    kind: String,
    timeout: Duration,
  ): DataSubscribeResult = dataSubOrUnsub("data/unsubscribe", previewId, kind, timeout)

  // ---------------------------------------------------------------------------
  // extensions/{list,enable,disable} — see PROTOCOL.md § 3a.
  //
  // The MCP supervisor calls `extensionsEnable` right after `initialize` to opt the daemon into
  // the contributions this MCP session needs (today: nothing by default; future: per-tool
  // requirements). Disabling them on shutdown is unnecessary — the daemon dies with the spawn.
  // ---------------------------------------------------------------------------

  override fun extensionsList(timeout: Duration): ExtensionsListResult {
    val id = nextId.getAndIncrement()
    val request =
      JsonRpcRequest(id = id, method = "extensions/list", params = JsonObject(emptyMap()))
    val response = sendAndAwait(id, request, timeout)
    val resultElem = response["result"] ?: error("extensions/list: no result — full=$response")
    return json.decodeFromJsonElement(ExtensionsListResult.serializer(), resultElem)
  }

  override fun extensionsEnable(
    ids: List<String>,
    timeout: Duration,
  ): ExtensionsEnableResult {
    val id = nextId.getAndIncrement()
    val params = ExtensionsEnableParams(ids = ids)
    val request =
      JsonRpcRequest(
        id = id,
        method = "extensions/enable",
        params = json.encodeToJsonElement(ExtensionsEnableParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val resultElem = response["result"] ?: error("extensions/enable: no result — full=$response")
    return json.decodeFromJsonElement(ExtensionsEnableResult.serializer(), resultElem)
  }

  override fun extensionsDisable(
    ids: List<String>,
    timeout: Duration,
  ): ExtensionsDisableResult {
    val id = nextId.getAndIncrement()
    val params = ExtensionsDisableParams(ids = ids)
    val request =
      JsonRpcRequest(
        id = id,
        method = "extensions/disable",
        params = json.encodeToJsonElement(ExtensionsDisableParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val resultElem = response["result"] ?: error("extensions/disable: no result — full=$response")
    return json.decodeFromJsonElement(ExtensionsDisableResult.serializer(), resultElem)
  }

  private fun dataSubOrUnsub(
    method: String,
    previewId: String,
    kind: String,
    timeout: Duration,
  ): DataSubscribeResult {
    val id = nextId.getAndIncrement()
    val request =
      JsonRpcRequest(
        id = id,
        method = method,
        params =
          json.encodeToJsonElement(
            DataSubscribeParams.serializer(),
            DataSubscribeParams(previewId = previewId, kind = kind),
          ),
      )
    val response = sendAndAwait(id, request, timeout)
    val errorElem = response["error"]
    if (errorElem != null) error("$method failed: $errorElem")
    val resultElem = response["result"] ?: error("$method: no result — full=$response")
    return json.decodeFromJsonElement(DataSubscribeResult.serializer(), resultElem)
  }

  // ---------------------------------------------------------------------------
  // Recording (scripted screen-record) — see RECORDING.md / Messages.kt § 5c.
  //
  // The MCP `record_preview` tool drives the four calls below in sequence:
  // start → script → stop → encode. `script` is a notification (fire-and-forget); the others
  // round-trip through `sendAndAwait` and surface daemon-side errors as exceptions so the
  // tool wrapper can format them for the agent.
  // ---------------------------------------------------------------------------

  /** Drives `recording/start`. Returns the daemon-allocated `recordingId`. */
  override fun recordingStart(
    previewId: String,
    fps: Int?,
    scale: Float?,
    overrides: PreviewOverrides?,
    timeout: Duration,
  ): RecordingStartResult {
    val id = nextId.getAndIncrement()
    val params =
      RecordingStartParams(previewId = previewId, fps = fps, scale = scale, overrides = overrides)
    val request =
      JsonRpcRequest(
        id = id,
        method = "recording/start",
        params = json.encodeToJsonElement(RecordingStartParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val errorElem = response["error"] as? JsonObject
    if (errorElem != null) {
      val message = errorElem["message"]?.jsonPrimitive?.contentOrNull ?: "recording/start failed"
      error(message)
    }
    val resultElem = response["result"] ?: error("recording/start: no result — full=$response")
    return json.decodeFromJsonElement(RecordingStartResult.serializer(), resultElem)
  }

  /** Drives `recording/script` (notification — no response). */
  override fun recordingScript(recordingId: String, events: List<RecordingScriptEvent>): Unit =
    sendNotification(
      "recording/script",
      json.encodeToJsonElement(
        RecordingScriptParams.serializer(),
        RecordingScriptParams(recordingId = recordingId, events = events),
      ),
    )

  /** Drives `recording/stop`. Blocks until the daemon's playback loop finishes writing frames. */
  override fun recordingStop(
    recordingId: String,
    timeout: Duration,
  ): RecordingStopResult {
    val id = nextId.getAndIncrement()
    val params = RecordingStopParams(recordingId = recordingId)
    val request =
      JsonRpcRequest(
        id = id,
        method = "recording/stop",
        params = json.encodeToJsonElement(RecordingStopParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val errorElem = response["error"] as? JsonObject
    if (errorElem != null) {
      val message = errorElem["message"]?.jsonPrimitive?.contentOrNull ?: "recording/stop failed"
      error(message)
    }
    val resultElem = response["result"] ?: error("recording/stop: no result — full=$response")
    return json.decodeFromJsonElement(RecordingStopResult.serializer(), resultElem)
  }

  /** Drives `recording/encode`. Returns `{ videoPath, mimeType, sizeBytes }`. */
  override fun recordingEncode(
    recordingId: String,
    format: RecordingFormat,
    timeout: Duration,
  ): RecordingEncodeResult {
    val id = nextId.getAndIncrement()
    val params = RecordingEncodeParams(recordingId = recordingId, format = format)
    val request =
      JsonRpcRequest(
        id = id,
        method = "recording/encode",
        params = json.encodeToJsonElement(RecordingEncodeParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val errorElem = response["error"] as? JsonObject
    if (errorElem != null) {
      val message = errorElem["message"]?.jsonPrimitive?.contentOrNull ?: "recording/encode failed"
      error(message)
    }
    val resultElem = response["result"] ?: error("recording/encode: no result — full=$response")
    return json.decodeFromJsonElement(RecordingEncodeResult.serializer(), resultElem)
  }

  /**
   * Drives `stream/start`: opens a held interactive session and attaches a frame-stream consumer.
   * The daemon then pushes `streamFrame` notifications (observed via [onNotification]) carrying
   * inline base64 frames keyed by the returned [StreamStartResult.frameStreamId]. Throws (via
   * [sendAndAwait] / the error branch) when the daemon doesn't implement streaming — callers fall
   * back to per-frame renders.
   */
  override fun streamStart(
    previewId: String,
    codec: StreamCodec?,
    maxFps: Int?,
    overrides: PreviewOverrides?,
    timeout: Duration,
  ): StreamStartResult {
    val id = nextId.getAndIncrement()
    val params =
      StreamStartParams(
        previewId = previewId,
        codec = codec,
        maxFps = maxFps,
        overrides = overrides,
      )
    val request =
      JsonRpcRequest(
        id = id,
        method = "stream/start",
        params = json.encodeToJsonElement(StreamStartParams.serializer(), params),
      )
    val response = sendAndAwait(id, request, timeout)
    val errorElem = response["error"] as? JsonObject
    if (errorElem != null) {
      val message = errorElem["message"]?.jsonPrimitive?.contentOrNull ?: "stream/start failed"
      error(message)
    }
    val resultElem = response["result"] ?: error("stream/start: no result — full=$response")
    return json.decodeFromJsonElement(StreamStartResult.serializer(), resultElem)
  }

  /** Drives `stream/stop` (notification — no response). Tears down the held stream. */
  override fun streamStop(frameStreamId: String): Unit =
    sendNotification(
      "stream/stop",
      json.encodeToJsonElement(StreamStopParams.serializer(), StreamStopParams(frameStreamId)),
    )

  /**
   * Drives `stream/visibility` (notification — no response). Tells the daemon the client stopped
   * looking at this stream (hidden tab, card scrolled out of view) so it throttles both the emit
   * rate and — since the daemon's frame loop reads the same gate — the render rate behind it. [fps]
   * overrides the throttled rate; the daemon's default is 1 fps.
   */
  override fun streamVisibility(frameStreamId: String, visible: Boolean, fps: Int?): Unit =
    sendNotification(
      "stream/visibility",
      json.encodeToJsonElement(
        StreamVisibilityParams.serializer(),
        StreamVisibilityParams(frameStreamId = frameStreamId, visible = visible, fps = fps),
      ),
    )

  /**
   * Drives `interactive/input` (notification — fire-and-forget) against a held stream's
   * [frameStreamId]; the daemon dispatches the input into the live composition and emits the
   * resulting `streamFrame`.
   */
  override fun interactiveInput(
    frameStreamId: String,
    kind: InteractiveInputKind,
    pixelX: Int?,
    pixelY: Int?,
    pointerId: Int?,
    scrollDeltaY: Float?,
    keyCode: String?,
    text: String?,
    pointerType: String?,
  ): Unit =
    sendNotification(
      "interactive/input",
      json.encodeToJsonElement(
        InteractiveInputParams.serializer(),
        InteractiveInputParams(
          frameStreamId = frameStreamId,
          kind = kind,
          pixelX = pixelX,
          pixelY = pixelY,
          pointerId = pointerId,
          scrollDeltaY = scrollDeltaY,
          keyCode = keyCode,
          text = text,
          pointerType = pointerType,
        ),
      ),
    )

  /**
   * Sends `shutdown` (drains in-flight renders) then `exit`. Does not wait for process exit — the
   * [DaemonSpawn] owner does that.
   */
  override fun shutdownAndExit(timeout: Duration) {
    if (closed.get()) return
    runCatching {
      val id = nextId.getAndIncrement()
      val request = JsonRpcRequest(id = id, method = "shutdown", params = JsonNull)
      sendAndAwait(id, request, timeout)
    }
    runCatching { sendNotification("exit", JsonNull) }
  }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    runCatching { input.close() }
    runCatching { output.close() }
    readerThread.join(2_000)
  }

  // -------------------------------------------------------------------------
  // Internals — framing + reader
  // -------------------------------------------------------------------------

  private fun sendAndAwait(id: Long, request: JsonRpcRequest, timeout: Duration): JsonObject {
    val slot = responseSlots.computeIfAbsent(id) { LinkedBlockingQueue() }
    try {
      // After registering the slot, so a reader stopping now either sees the slot or is seen here.
      if (readerStopped) throw connectionClosed(request.method)
      sendFrame(json.encodeToString(JsonRpcRequest.serializer(), request))
      val reply =
        slot.poll(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
          ?: error(
            "DaemonClient: response for id=$id (method=${request.method}) timed out after $timeout",
          )
      if (reply === CONNECTION_CLOSED) throw connectionClosed(request.method)
      return reply
    } finally {
      responseSlots.remove(id, slot)
    }
  }

  private fun sendNotification(method: String, params: kotlinx.serialization.json.JsonElement) {
    val n = JsonRpcNotification(method = method, params = params)
    sendFrame(json.encodeToString(JsonRpcNotification.serializer(), n))
  }

  private fun sendFrame(jsonText: String) {
    val payload = jsonText.toByteArray(Charsets.UTF_8)
    val header = "Content-Length: ${payload.size}\r\n\r\n".toByteArray(Charsets.US_ASCII)
    synchronized(output) {
      output.write(header)
      output.write(payload)
      output.flush()
    }
  }

  private fun runReader() {
    try {
      while (!closed.get()) {
        val frame = readFrame(input) ?: break
        val obj = json.parseToJsonElement(frame.toString(Charsets.UTF_8)).jsonObject
        val responseId = obj["id"]?.jsonPrimitive?.long
        if (responseId != null) {
          // A timed-out request no longer owns a slot. Late or unsolicited replies must not
          // create queues that no caller will ever remove.
          responseSlots[responseId]?.offer(obj)
        } else {
          val method = obj["method"]?.jsonPrimitive?.contentOrNull
          if (method != null) {
            val params = obj["params"]?.jsonObject
            if (method == BootPhase.METHOD && params != null) {
              bootProgressListener?.let { listener ->
                runCatching {
                  listener(json.decodeFromJsonElement(BootProgressParams.serializer(), params))
                }
              }
            }
            runCatching { onNotification(method, params) }
          }
        }
      }
    } catch (_: IOException) {
      // EOF — fall through to onClose.
    } catch (e: Throwable) {
      System.err.println("DaemonClient reader: ${e.message}")
      e.printStackTrace(System.err)
    } finally {
      // Wake every request still waiting for a reply that can no longer come.
      readerStopped = true
      responseSlots.values.forEach { it.offer(CONNECTION_CLOSED) }
      runCatching { onClose() }
    }
  }

  private fun connectionClosed(method: String) =
    IOException(
      "DaemonClient: the daemon closed its connection before answering $method " +
        "(the process exited; its stderr says why)",
    )

  private fun readFrame(input: InputStream): ByteArray? {
    var contentLength = -1
    val headerBuf = ByteArrayOutputStream(64)
    var sawAny = false
    while (true) {
      val line = readHeaderLine(input, headerBuf) ?: return if (sawAny) null else null
      sawAny = true
      if (line.isEmpty()) break
      val colon = line.indexOf(':')
      if (colon <= 0) error("malformed daemon header line: '$line'")
      val name = line.substring(0, colon).trim()
      val value = line.substring(colon + 1).trim()
      if (name.equals("Content-Length", ignoreCase = true)) {
        contentLength = value.toIntOrNull() ?: error("non-integer Content-Length: '$value'")
      }
    }
    if (contentLength < 0) error("missing Content-Length header")
    // The daemon may be running code this host did not write, so its length is not trusted: one
    // header asking for 2 GB would otherwise be allocated here, and a host started with
    // -XX:+ExitOnOutOfMemoryError would exit. Too long ends the session like any framing error.
    if (contentLength > MAX_FRAME_BYTES) {
      error("daemon frame of $contentLength bytes is over the $MAX_FRAME_BYTES-byte limit")
    }
    val payload = ByteArray(contentLength)
    var off = 0
    while (off < contentLength) {
      val n = input.read(payload, off, contentLength - off)
      if (n < 0) return null
      off += n
    }
    return payload
  }

  private fun readHeaderLine(input: InputStream, buf: ByteArrayOutputStream): String? {
    buf.reset()
    while (true) {
      val b = input.read()
      if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.US_ASCII.name())
      if (b == '\n'.code) {
        val bytes = buf.toByteArray()
        val end =
          if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1
          else bytes.size
        return String(bytes, 0, end, Charsets.US_ASCII)
      }
      // A header line never needs more than a few dozen bytes; one without an end would otherwise
      // grow this buffer until the heap is gone.
      if (buf.size() >= MAX_HEADER_LINE_BYTES) {
        error("daemon header line over $MAX_HEADER_LINE_BYTES bytes")
      }
      buf.write(b)
    }
  }
}

/**
 * The largest frame body a daemon may send. Far above any reply or notification (renders and data
 * products travel as files; inline payloads and stream frames are a few megabytes at most), and far
 * below what would strain a host's heap.
 */
private const val MAX_FRAME_BYTES: Int = 256 * 1024 * 1024

/** The longest header line a daemon may send. */
private const val MAX_HEADER_LINE_BYTES: Int = 8 * 1024

/**
 * Typed wire-error from `data/fetch`. The daemon error codes are reserved by DATA-PRODUCTS.md:
 * `-32020` DataProductUnknown, `-32021` DataProductNotAvailable, `-32022` DataProductFetchFailed,
 * `-32023` DataProductBudgetExceeded. Callers (notably `DaemonMcpServer.toolGetPreviewData`) use
 * [code] to decide whether to retry — `DataProductNotAvailable` is the auto-render trigger.
 */
public class DataProductWireException(
  public val code: Int,
  public val wireMessage: String,
  public val data: JsonObject?,
) : RuntimeException("data/fetch wire error $code: $wireMessage") {
  public companion object {
    public const val UNKNOWN: Int = -32020
    public const val NOT_AVAILABLE: Int = -32021
    public const val FETCH_FAILED: Int = -32022
    public const val BUDGET_EXCEEDED: Int = -32023

    /** Extracts the JSON-RPC error payload into a [DataProductWireException]. */
    public fun from(errorElem: JsonObject): DataProductWireException =
      DataProductWireException(
        code = errorElem["code"]?.jsonPrimitive?.long?.toInt() ?: 0,
        wireMessage = errorElem["message"]?.jsonPrimitive?.contentOrNull ?: errorElem.toString(),
        data = errorElem["data"] as? JsonObject,
      )
  }
}

/** The daemon reported (`bootProgress` phase `failed`) that its host could not start. */
public class DaemonBootFailedException(message: String) : IllegalStateException(message)

/** The `bootProgress` phases after which nothing more is coming for the boot that answered. */
private val TERMINAL_BOOT_PHASES = setOf(BootPhase.READY, BootPhase.FAILED)

/** Offered to waiting response slots when the reader stops; compared by identity. */
private val CONNECTION_CLOSED: JsonObject = JsonObject(emptyMap())

/** JSON-RPC "method not found": what a daemon that predates a request answers it with. */
private const val METHOD_NOT_FOUND: Int = -32601
