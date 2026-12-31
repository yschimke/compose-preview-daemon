package ee.schimke.composeai.daemon

import ee.schimke.composeai.daemon.config.DaemonProperties
import ee.schimke.composeai.daemon.devices.DeviceDimensions
import ee.schimke.composeai.daemon.devices.FrameOrientation
import ee.schimke.composeai.daemon.history.HistoryManager
import ee.schimke.composeai.daemon.history.HistoryPruneConfig
import ee.schimke.composeai.daemon.history.HistoryRpcHandlers
import ee.schimke.composeai.daemon.history.PreviewMetadataSnapshot
import ee.schimke.composeai.daemon.history.PruneReason
import ee.schimke.composeai.daemon.history.encodeHistoryEntry
import ee.schimke.composeai.daemon.protocol.BootPhase
import ee.schimke.composeai.daemon.protocol.BootProgressParams
import ee.schimke.composeai.daemon.protocol.ClasspathDirtyParams
import ee.schimke.composeai.daemon.protocol.ClasspathDirtyReason
import ee.schimke.composeai.daemon.protocol.CompileResultKind
import ee.schimke.composeai.daemon.protocol.CompileSourcesParams
import ee.schimke.composeai.daemon.protocol.CompileSourcesResult
import ee.schimke.composeai.daemon.protocol.CompileWarmUpParams
import ee.schimke.composeai.daemon.protocol.CompileWarmUpResult
import ee.schimke.composeai.daemon.protocol.DataFetchParams
import ee.schimke.composeai.daemon.protocol.DataFetchResult
import ee.schimke.composeai.daemon.protocol.DataProductAttachment
import ee.schimke.composeai.daemon.protocol.DataSubscribeParams
import ee.schimke.composeai.daemon.protocol.DataSubscribeResult
import ee.schimke.composeai.daemon.protocol.DiscoveryUpdatedParams
import ee.schimke.composeai.daemon.protocol.ExtensionInfoDto
import ee.schimke.composeai.daemon.protocol.ExtensionsDisableParams
import ee.schimke.composeai.daemon.protocol.ExtensionsDisableResult
import ee.schimke.composeai.daemon.protocol.ExtensionsEnableParams
import ee.schimke.composeai.daemon.protocol.ExtensionsEnableResult
import ee.schimke.composeai.daemon.protocol.ExtensionsListResult
import ee.schimke.composeai.daemon.protocol.FileChangedParams
import ee.schimke.composeai.daemon.protocol.FileKind
import ee.schimke.composeai.daemon.protocol.HistoryAddedParams
import ee.schimke.composeai.daemon.protocol.HistoryPruneOptions
import ee.schimke.composeai.daemon.protocol.HistoryPrunedParams
import ee.schimke.composeai.daemon.protocol.InitializeParams
import ee.schimke.composeai.daemon.protocol.InitializeResult
import ee.schimke.composeai.daemon.protocol.JsonRpcNotification
import ee.schimke.composeai.daemon.protocol.JsonRpcRequest
import ee.schimke.composeai.daemon.protocol.JsonRpcResponse
import ee.schimke.composeai.daemon.protocol.KnownDevice
import ee.schimke.composeai.daemon.protocol.LeakDetectionMode
import ee.schimke.composeai.daemon.protocol.Manifest
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.PreviewRowDto
import ee.schimke.composeai.daemon.protocol.PreviewRowsParams
import ee.schimke.composeai.daemon.protocol.PreviewRowsResult
import ee.schimke.composeai.daemon.protocol.PruneReasonWire
import ee.schimke.composeai.daemon.protocol.RejectedRender
import ee.schimke.composeai.daemon.protocol.RenderError
import ee.schimke.composeai.daemon.protocol.RenderFinishedParams
import ee.schimke.composeai.daemon.protocol.RenderMetrics
import ee.schimke.composeai.daemon.protocol.RenderNowParams
import ee.schimke.composeai.daemon.protocol.RenderNowResult
import ee.schimke.composeai.daemon.protocol.RenderStartedParams
import ee.schimke.composeai.daemon.protocol.ServerCapabilities
import ee.schimke.composeai.daemon.protocol.SetFocusParams
import ee.schimke.composeai.daemon.protocol.SetVisibleParams
import ee.schimke.composeai.daemon.protocol.StreamFrameParams
import ee.schimke.composeai.daemon.protocol.StreamStartParams
import ee.schimke.composeai.daemon.protocol.StreamStartResult
import ee.schimke.composeai.daemon.protocol.XrStartParams
import ee.schimke.composeai.daemon.protocol.XrStartResult
import ee.schimke.composeai.daemon.protocol.XrStopParams
import ee.schimke.composeai.daemon.protocol.XrStructureParams
import ee.schimke.composeai.daemon.protocol.XrStructureResult
import ee.schimke.composeai.daemon.protocol.XrUpdatePanelsParams
import ee.schimke.composeai.daemon.rpc.RpcMethodRegistry
import ee.schimke.composeai.daemon.rpc.RpcPeer
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsProduct
import ee.schimke.composeai.io.SystemFileSystem
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * JSON-RPC 2.0 server over stdio for the preview daemon (docs/daemon/PROTOCOL.md).
 *
 * **Threading.** The thread calling [run] reads and dispatches envelopes and runs the inline
 * handlers. A single writer thread serialises every reply and notification so framing stays intact.
 * Renders run only on the [RenderHost]'s render thread; a render-watcher thread turns completed
 * results into `renderStarted` / `renderFinished`.
 *
 * **No mid-render cancellation** (DESIGN.md § 9). Shutdown stops accepting work and waits for every
 * accepted render; the render thread is never interrupted.
 *
 * A stub host's `pngPath` (`daemon-stub-<id>.png`) is never written: a path is not a promise that
 * the file exists.
 */
public class JsonRpcServer(
  private val input: InputStream,
  private val output: OutputStream,
  private val host: RenderHost,
  private val daemonVersion: String = DEFAULT_DAEMON_VERSION,
  private val historyDir: String = DEFAULT_HISTORY_DIR,
  private val idleTimeoutMs: Long = DaemonProperties.idleTimeoutMs.read(),
  /**
   * Tier-1 detector, snapshotted at construction and re-checked on `fileChanged(kind=classpath)`; a
   * mismatch sends `classpathDirty` and exits after [classpathDirtyGraceMs]. Null disables it.
   */
  private val classpathFingerprint: ClasspathFingerprint? = null,
  /** Delay between `classpathDirty` and [onExit] (PROTOCOL.md § 6). */
  private val classpathDirtyGraceMs: Long = DaemonProperties.classpathDirtyGraceMs.read(),
  /**
   * The preview index from `previews.json`, surfaced as `initialize.manifest` and updated in place
   * by [incrementalDiscovery].
   */
  private val previewIndex: PreviewIndex = PreviewIndex.empty(),
  /**
   * When set, `fileChanged(kind=source)` rescans the changed classes, applies the diff to
   * [previewIndex] and emits `discoveryUpdated`. Null only swaps the classloader.
   */
  private val incrementalDiscovery: IncrementalDiscovery? = null,
  /**
   * Upper bound on holding a source change's `discoveryUpdated` back until the next
   * `renderFinished`, so the new PNG arrives first ([queueDiscoveryAfterRender]).
   */
  private val discoveryWatchdogMs: Long = DaemonProperties.discoveryWatchdogMs.read(),
  /**
   * Records each successful render (HISTORY.md) and serves `history/…`. Null disables history:
   * listings are empty and `historyAdded` never fires.
   */
  private val historyManager: HistoryManager? = null,
  /** Initial delay of the history auto-prune scheduler. */
  private val autoPruneInitialDelayMs: Long = HistoryManager.DEFAULT_INITIAL_DELAY_MS,
  /**
   * Registered extensions, all inactive until a client calls `extensions/enable`; until then data
   * kinds are reported as unknown.
   */
  internal val extensions: ExtensionRegistry = ExtensionRegistry.Empty,
  /**
   * How long a `data/fetch` waits for a [DataProductRegistry.Outcome.RequiresRerender] render
   * before failing with `DataProductBudgetExceeded`. The render itself is not cancelled.
   */
  private val dataFetchRerenderBudgetMs: Long = DaemonProperties.dataFetchRerenderBudgetMs.read(),
  private val interactiveFrameIntervalMs: Long = INTERACTIVE_FRAME_INTERVAL_MS,
  private val interactiveBurstIntervalMs: Long = INTERACTIVE_BURST_INTERVAL_MS,
  private val interactiveBurstMs: Long = INTERACTIVE_BURST_MS,
  /**
   * The idle backoff, injectable so tests can drive the curve in milliseconds rather than the tens
   * of seconds the shipped values need. See [interactiveIdleCadenceMs].
   */
  private val interactiveIdleMaxIntervalMs: Long = INTERACTIVE_IDLE_MAX_INTERVAL_MS,
  private val interactiveQuiescentAfter: Int = INTERACTIVE_QUIESCENT_AFTER,
  /**
   * In-process compiler for `compileSources`; success swaps the user classloader. Null answers
   * `result=fallback` so the editor uses its slower path.
   */
  private val btaCompileService: ee.schimke.composeai.daemon.compile.BtaCompileService? = null,
  private val fileSystem: FileSystem = SystemFileSystem,
  /**
   * Called on `exit`, idle timeout or `classpathDirty` expiry. No default on purpose: a defaulted
   * `System.exit` silently killed test JVMs (#3087). Real daemons pass [EXIT_PROCESS].
   */
  private val onExit: (Int) -> Unit,
  /**
   * The XR render service; when set, `capabilities.xr` is advertised and `xr/…` is served,
   * otherwise those methods reply `MethodNotFound`. A port so this module's ABI does not carry
   * `:renderer-xr-client`.
   */
  private val xrSessions: XrSessions? = null,
) {

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
  }

  /** Reply port for handlers outside this class; an adapter so the helpers stay private. */
  private val rpcPeer: RpcPeer =
    object : RpcPeer {
      override val json: Json
        get() = this@JsonRpcServer.json

      override fun sendResponse(id: Long, result: JsonElement) {
        this@JsonRpcServer.sendResponse(id, result)
      }

      override fun sendErrorResponse(id: Long?, code: Int, message: String) {
        this@JsonRpcServer.sendErrorResponse(id, code, message)
      }

      override fun <T> decodeParams(params: JsonElement?, serializer: KSerializer<T>): T =
        this@JsonRpcServer.decodeParams(params, serializer)

      override fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement =
        this@JsonRpcServer.encode(serializer, value)
    }

  /** The `history/…` method handlers — see [HistoryRpcHandlers]. */
  private val historyRpcHandlers = HistoryRpcHandlers(rpcPeer, historyManager)

  init {
    // Non-empty prune passes emit `historyPruned`, from whichever thread pruned.
    historyManager?.setPruneListener { notif ->
      val wireReason =
        when (notif.reason) {
          PruneReason.AUTO -> PruneReasonWire.AUTO
          PruneReason.MANUAL -> PruneReasonWire.MANUAL
        }
      sendNotification(
        "historyPruned",
        encode(
          HistoryPrunedParams.serializer(),
          HistoryPrunedParams(
            removedIds = notif.removedIds,
            freedBytes = notif.freedBytes,
            reason = wireReason,
          ),
        ),
      )
    }
  }

  private val initialized = AtomicBoolean(false)
  private val shutdownRequested = AtomicBoolean(false)
  private val running = AtomicBoolean(true)

  /**
   * Whether [readLoop] reads another frame. Only the read thread clears it — on `exit` and on a
   * protocol mismatch — so a stop decided elsewhere cannot cut the loop off between two frames. The
   * classpath-dirty exit thread clears [running] from its own thread; were the loop gated on that,
   * a `renderNow` already on the wire would be dropped unanswered whenever that thread won the race
   * to the loop condition, instead of being refused with [ERR_CLASSPATH_DIRTY] as PROTOCOL.md § 6
   * promises.
   */
  private val readLoopOpen = AtomicBoolean(true)
  private val exitInvoked = AtomicBoolean(false)

  /**
   * Fingerprint reference snapshot — captured once at construction (so it reflects the disk state
   * the daemon was launched against). Null when [classpathFingerprint] is null.
   */
  private val classpathSnapshot: ClasspathFingerprint.Snapshot? = classpathFingerprint?.snapshot()

  /**
   * One-shot guard so a flurry of `fileChanged({ kind: "classpath" })` notifications doesn't emit
   * `classpathDirty` repeatedly. PROTOCOL.md § 6: "Sent at most once per daemon lifetime."
   */
  private val classpathDirtyEmitted = AtomicBoolean(false)

  /** Startup-timeline guards so the "first renderNow / first renderFinished" marks fire once. */
  private val firstRenderNowSeen = AtomicBoolean(false)
  private val firstRenderFinishedSeen = AtomicBoolean(false)

  /** Outbound frame queue. SHUTDOWN_SENTINEL is the writer's poison pill. */
  private val outbound = LinkedBlockingQueue<ByteArray>()

  /** In-flight render IDs the host is currently working on. */
  private val inFlightRenders = ConcurrentHashMap.newKeySet<Long>()

  /** Per-protocol-id → enqueue wall-clock millis, for `renderStarted.queuedMs`. */
  private val acceptedAtMs = ConcurrentHashMap<Long, Long>()

  /** Mapping host-side internal request id → caller's preview id string. */
  private val hostIdToPreviewId = ConcurrentHashMap<Long, String>()

  /** Non-null per-call overrides keyed by host-side internal request id. */
  private val hostIdToOverrides = ConcurrentHashMap<Long, PreviewOverrides>()

  /**
   * The overrides of each preview's latest finished render, absent when it rendered at its
   * defaults. A same-mode `data/fetch` re-render that carries no overrides of its own renders at
   * these, so it produces the artefact for the render the client last asked for: an on-demand kind
   * (`compose/figma-svg`, see [PostCaptureGate]) skipped by an override-bearing `renderNow` must
   * not come back as the export of the preview's defaults.
   */
  private val latestRenderOverrides = ConcurrentHashMap<String, PreviewOverrides>()

  /**
   * D1 — kinds the client wants attached to *every* render of *every* preview, supplied via
   * `initialize.options.attachDataProducts`. Pre-filtered against [DataProductRegistry.isKnown] +
   * each kind's `attachable` flag at handshake time so the per-render path doesn't re-check.
   */
  @Volatile private var globalAttachKinds: Set<String> = emptySet()

  /**
   * Per-render timeout (ms) the daemon enforces on `host.submit(...)`. Defaults to
   * [DEFAULT_RENDER_TIMEOUT_MS] (5 minutes — generous enough for Robolectric cold-sandbox bootstrap
   * plus a heavy render). Overridden at handshake time by `initialize.options.maxRenderMs` if
   * positive; values ≤ 0 are ignored and the default applies. See PROTOCOL.md § 3
   * (`initialize.options.maxRenderMs`).
   *
   * The constructor honours the `composeai.daemon.renderTimeoutMs` sysprop as the initial value
   * before the handshake — useful for ad-hoc debugging when a render hangs and you want a fast
   * failure (e.g. `-Dcomposeai.daemon.renderTimeoutMs=30000` for 30s).
   */
  @Volatile
  private var renderTimeoutMs: Long =
    DaemonProperties.renderTimeoutMs.read().takeIf { it > 0 } ?: DEFAULT_RENDER_TIMEOUT_MS

  /**
   * D1 — sticky `(previewId, kind)` subscriptions installed by `data/subscribe`. All read / write /
   * prune access goes through [SubscriptionStore]; the three teardown paths (sticky- while-visible
   * prune from `setVisible`, explicit `data/unsubscribe`, extension-disable kind sweep) hand back
   * the dropped pairs so this file routes the producer `onUnsubscribe` notifications with the right
   * registry surface.
   */
  private val subscriptions = SubscriptionStore()

  /**
   * D3 — per-render `data/fetch` waiters. When `data/fetch` triggers a re-render via
   * [DataProductRegistry.Outcome.RequiresRerender], the dispatcher registers a future against the
   * host-side render id; [emitRenderFinished] / [emitRenderFailed] complete it as soon as the
   * watcher loop processes the result. The waiter then re-invokes `dataProducts.fetch` to get the
   * payload. On budget timeout the waiter abandons the entry — but does NOT cancel the render
   * (PROTOCOL.md § 8 — no mid-render cancellation), so a stale entry may linger; the watcher cleans
   * it up when the render eventually finishes.
   */
  private val dataFetchWaiters =
    ConcurrentHashMap<Long, java.util.concurrent.CompletableFuture<RerenderOutcome>>()

  // ----------------------------------------------------------------------
  // Interactive (live-stream) mode state — see docs/daemon/INTERACTIVE.md.
  //
  // [interactiveTargets] is the set of currently-active interactive streams, keyed by
  // [InteractiveTarget.frameStreamId]. The wire shape is multi-target by design: each
  // `interactive/start` registers a fresh slot and returns a unique stream id; concurrent
  // streams targeting different (or even the same) preview ids coexist. Inputs route by
  // stream id, so a stale id from a `stop`'d or never-started stream is dropped without
  // touching live targets.
  //
  // The current panel UI is single-target — only one card carries `.live` at a time —
  // but the protocol does not require that. Lifting it on the wire keeps the daemon
  // useful for hypothetical programmatic clients (side-by-side comparison views, CI
  // agents driving multiple previews over one stdio pair) without any contract change.
  //
  // [lastFrameHashes] is a per-previewId cache of the SHA-256 of the most recently
  // notified PNG bytes. Populated on every `renderFinished` that the watcher actually
  // emits; consulted to set `unchanged: true` (and skip history) when the next render
  // produces byte-identical output. Always tracked, not just when interactive mode is
  // on — the dedup is generally useful (a save that doesn't move pixels shouldn't burn
  // IPC + a panel repaint). Per-preview key, not per-stream: two streams targeting the
  // same preview share dedup state, which is what we want — the bytes are the same
  // bytes regardless of which stream's input triggered the render.
  // ----------------------------------------------------------------------

  private data class InteractiveTarget(val previewId: String, val frameStreamId: String)

  private val interactiveTargets = ConcurrentHashMap<String, InteractiveTarget>()

  /**
   * v2 — held [InteractiveSession] per `frameStreamId` for hosts that support
   * [RenderHost.acquireInteractiveSession]. When present, [handleInteractiveInput] dispatches the
   * event into the session and renders through it (state survives across inputs). When absent (host
   * doesn't override the default no-op throw — `FakeHost`, the v1-era hosts), the v1 fall- back
   * path stays in force: each input enqueues a stateless `submitRenderAsync` that recomposes from
   * scratch. Per-stream key, not per-preview: the host decides whether to share state across
   * streams targeting the same preview (design § 9.7).
   *
   * See
   * [INTERACTIVE.md § 9](../../../../../../docs/daemon/INTERACTIVE.md#9-v2--click-dispatch-into-composition).
   */
  private val interactiveSessions = ConcurrentHashMap<String, InteractiveSession>()

  /**
   * v2 phase 3 — per-stream coalescing queue. Inputs arriving while a render is already in flight
   * for the same stream get appended here; the render-finishing path drains the whole queue and
   * dispatches it as a batch followed by a single render. See INTERACTIVE.md § 9.6.
   *
   * Caps the per-stream render rate at the renderer's natural cadence (typically 60 Hz on Skiko)
   * without dropping events — important when we wire pointer-move bursts in v3, modest payoff for
   * click-only v2 since clicks rarely arrive faster than renders complete. The coalescing path
   * still exists for v2 so the implementation is exercised end-to-end before move/drag work starts
   * asking it for more.
   *
   * Concurrent reads are safe because each stream's queue is only ever drained by the worker thread
   * that owns the in-flight render slot for that stream.
   */
  private val pendingInteractiveInputs =
    ConcurrentHashMap<
      String,
      java.util.concurrent.ConcurrentLinkedQueue<
        ee.schimke.composeai.daemon.protocol.InteractiveInputParams,
      >,
    >()

  /**
   * v2 phase 3 — claim flag for "this stream has an interactive render in flight". Inputs that find
   * this flag already set queue themselves rather than spawning another worker; the worker that
   * holds the flag drains the queue at the start of each render iteration. The flag is cleared in
   * `finally` after the render finishes; if more inputs arrived in the meantime, the worker
   * re-claims and re-iterates.
   */
  private val interactiveRenderInFlight = ConcurrentHashMap<String, Boolean>()

  /**
   * Latest pending Lottie scrub position per `frameStreamId`, set by `interactive/setLottie`.
   * Unlike [pendingInteractiveInputs] this is a single value, not a queue: a slider drag fires many
   * ticks but only the most recent one matters, so each tick overwrites the last. The in-flight
   * render worker dispatches it into the held session right before rendering (and the `finally`
   * re-claim treats a non-empty entry as pending work), so the final drag position always paints
   * even if it arrived while an earlier tick's render was in flight.
   */
  private val pendingLottieScrub = ConcurrentHashMap<String, Float>()

  /** Per-held-session frame loops for live previews with time-based animations. */
  private val interactiveFrameLoops = ConcurrentHashMap<String, Thread>()

  /**
   * Per-stream wall-clock deadline (epoch ms) until which the frame loop runs at
   * [interactiveBurstIntervalMs] instead of the idle [interactiveFrameIntervalMs]. Set by
   * [handleInteractiveInput] every time an input reaches a held session; absent or in the past
   * means "idle cadence".
   *
   * The idle cadence exists to keep a *resting* preview cheap, and at 250ms it samples four frames
   * a second. Press feedback is shorter than that gap end to end — a Material ripple fades in over
   * ~75ms and back out over ~150ms — so a tap's entire animation used to fall between two idle
   * frames and the click looked like it had done nothing (wear-m3-catalog#32). Bursting for
   * [interactiveBurstMs] after each input samples the animation the input started; the frame
   * registry's dedup turns the frames that end up identical into heartbeats, so a burst over a
   * component that does not animate costs renders but almost no wire.
   */
  private val interactiveBurstUntilMs = ConcurrentHashMap<String, Long>()

  /**
   * Consecutive renders of a preview that came back byte-identical — the quiescence signal
   * [interactiveIdleCadenceMs] backs the live frame loop off on.
   *
   * Keyed by previewId, alongside [lastFrameHashes] and updated from the same comparison, because
   * that is where the hash is already computed and because two streams watching one preview are
   * watching the same composition settle. Reset by any changed frame, by any input (via
   * [startInteractiveBurst]), and when a stream starts.
   */
  private val interactiveIdleRun = ConcurrentHashMap<String, Int>()

  /**
   * Per-stream wake channel for the frame loop, so an input that starts a burst does not wait out
   * an idle sleep it is already inside. The loop parks on `poll(interval)`;
   * [handleInteractiveInput] offers a token to cut that park short. Capacity 1 with a dropping
   * `offer` — the token means "re-evaluate now", so a second one adds nothing.
   */
  private val interactiveFrameWakes = ConcurrentHashMap<String, BlockingQueue<Unit>>()

  private val lastFrameHashes = ConcurrentHashMap<String, String>()

  private val nextStreamIdCounter = java.util.concurrent.atomic.AtomicLong(1)

  /**
   * Live-frame streaming registry — keyed by `frameStreamId`, tracks per-stream codec / fps gate /
   * visibility / dedup. Populated by `stream/start`, drained by `stream/stop`. See
   * `docs/daemon/STREAMING.md` and [FrameStreamRegistry] for the full state machine.
   *
   * Streams are layered on top of held interactive sessions: `stream/start` acquires a session via
   * the same `host.acquireInteractiveSession` path `interactive/start` uses, so the same
   * `interactive/input` notifications drive frame production. The streaming layer is a *consumer*
   * of `renderFinished` — it does not gate the existing renderFinished notification.
   */
  /**
   * Internal rather than private so the cadence tests can register a stream and flip its visibility
   * without a socket — [interactiveFrameCadenceMs] reads its emit gate.
   */
  internal val streamRegistry = FrameStreamRegistry()

  /**
   * Held interactive sessions allocated specifically through `stream/start`. Distinct from
   * [interactiveSessions] so a `stream/stop` doesn't tear down a session a concurrent
   * `interactive/start` is also using; each surface owns its own lifecycle.
   */
  private val streamSessions = ConcurrentHashMap<String, InteractiveSession>()

  // ----------------------------------------------------------------------
  // Recording (scripted screen-record) state — see docs/daemon/RECORDING.md.
  //
  // [recordings] is the set of allocated [RecordingSession]s keyed by `recordingId`. Each entry
  // is a held-scene driver for one scripted timeline. Lifecycle: insert at `recording/start`,
  // mutate via `recording/script`, drive via `recording/stop`, encode via `recording/encode`,
  // remove on session close (which happens at daemon shutdown via [closeAllRecordingSessions] or
  // explicit close — there's no per-session idle watchdog in v1; the daemon's overall idle-
  // timeout exit closes everything when the agent disconnects). The map lookup is concurrent so
  // a `recording/encode` can safely race a daemon-shutdown drain.
  // ----------------------------------------------------------------------

  private val recordings = ConcurrentHashMap<String, RecordingSession>()

  private val nextRecordingIdCounter = java.util.concurrent.atomic.AtomicLong(1)

  /**
   * Preview ids currently in-flight for an override-bearing render. PROTOCOL.md § 5
   * (`renderNow.overrides`) — when a second override-bearing `renderNow` arrives for a previewId
   * already in this set, we reject with `coalesced` rather than queue it. This is the daemon-side
   * half of "don't drown the queue when the user is dragging a slider"; the panel / MCP client is
   * responsible for retrying on the next `renderFinished` if the latest override values still
   * differ from what was rendered (see docs/daemon/INTERACTIVE.md § "Display overrides").
   */
  private val previewIdsWithOverridesInFlight = ConcurrentHashMap.newKeySet<String>()

  /**
   * Preview ids whose override-bearing render has sent `renderFinished` but is still recording
   * history, so [previewIdsWithOverridesInFlight] is still set. A client that resubmits on
   * `renderFinished`, as the coalescing contract tells it to, lands in this window; rejecting it
   * there with `coalesced` would tell the client to wait for a `renderFinished` that never comes.
   * Instead the request is parked in [overridesAfterFinish] and submitted when the window closes.
   */
  private val previewIdsFinishing = HashSet<String>()

  /** The latest override-bearing request parked per preview id; see [previewIdsFinishing]. */
  private val overridesAfterFinish = HashMap<String, PreviewOverrides>()

  /**
   * Guards [previewIdsFinishing], [overridesAfterFinish] and their hand-off to the in-flight set.
   */
  private val overridesFinishLock = Any()

  /**
   * The host id of the plain (no-overrides) `renderNow` render running per preview id.
   *
   * A plain `renderNow` queues its previews in [plainRendersQueued]; at most [maxPlainRenders] run
   * at once, and the next to start is the most urgent: one the client focused (`setFocus`), then
   * one on screen (`setVisible`), then any other, oldest first within each. Nothing less urgent
   * starts while a focused render runs, so the preview being edited does not share the CPU with
   * renders nobody is looking at: on a 4-core machine, seven previews rendered at once each took
   * 3-4 times as long as one alone.
   *
   * A `renderNow` for a preview already running marks it in [plainRendersAgain] and it is queued
   * again when the running render finishes. A burst of saves then costs one render running and one
   * after it per preview, not one per save. The one after renders the latest classes, since a
   * sandbox swaps its user classloader before the render that follows a swap. Guarded by
   * [plainRenderLock].
   */
  private val plainRendersInFlight = HashMap<String, Long>()

  /** Plain renders accepted but not started, with the time each was accepted, oldest first. */
  private val plainRendersQueued = LinkedHashMap<String, Long>()

  /** Previews asked for again while running, with the time of the first such `renderNow`. */
  private val plainRendersAgain = HashMap<String, Long>()

  private val plainRenderLock = Any()

  /** The latest `setFocus` and `setVisible` ids, which order [plainRendersQueued]. */
  @Volatile private var focusedIds: Set<String> = emptySet()
  @Volatile private var visibleIds: Set<String> = emptySet()

  private val maxPlainRenders: Int =
    DaemonProperties.maxConcurrentRenders.read().takeIf { it > 0 }
      ?: (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)

  private val writerThread =
    Thread({ writerLoop() }, "compose-ai-daemon-writer").apply { isDaemon = false }

  private val renderWatcherThread =
    Thread({ renderWatcherLoop() }, "compose-ai-daemon-render-watcher").apply { isDaemon = false }

  /**
   * Reads from [input] until EOF, dispatches messages inline (or onto the host), and writes replies
   * via the writer thread. Blocks until either:
   *
   * 1. `exit` notification arrives → returns and calls [onExit] (0 if `shutdown` preceded it, else
   *    1).
   * 2. stdin EOF without `shutdown`+`exit` → waits up to [idleTimeoutMs], then exits with code 1.
   */
  public fun run() {
    StartupTimings.mark("JsonRpcServer.run() entered")
    // compose-ai-tools#6114 — the host boots on this thread while one reader thread reads the
    // client from the start, so a client that opted in (`capabilities.bootProgress`) can be
    // answered before the host is up. For every other client nothing is dispatched until the host
    // has started — the old order — and a boot failure leaves here by the same exception.
    host.setBootProgressListener(::onHostBootProgress)
    writerThread.start()
    var loopFailure: Throwable? = null
    val readerThread =
      Thread(
          {
            try {
              readLoop(ContentLengthFramer(input))
            } catch (t: Throwable) {
              loopFailure = t
            }
          },
          "compose-ai-daemon-reader",
        )
        .apply {
          // A daemon thread, so a failed host start is not held open by a read that never ends.
          isDaemon = true
          start()
        }
    try {
      host.start()
    } catch (t: Throwable) {
      sendBootProgress(BootPhase.FAILED, message = "${t.javaClass.simpleName}: ${t.message}")
      awaitOutboundFlushed()
      outbound.put(SHUTDOWN_SENTINEL)
      throw t
    }
    StartupTimings.mark("host.start() returned (sandbox ready)")
    // H4 — auto-prune starts after initialize so `initialize.options.historyPrune` can override
    // sysprop/default config before the scheduler captures its interval.
    renderWatcherThread.start()
    synchronized(bootLock) {
      sendBootProgress(BootPhase.READY)
      val held = heldFrames.toList()
      heldFrames.clear()
      if (held.isNotEmpty()) {
        StartupTimings.mark("dispatching ${held.size} frame(s) that arrived while the host booted")
      }
      // Dispatched under the lock so the reader, which takes it to decide whether to hold, cannot
      // overtake them with a newer frame.
      for (frame in held) dispatchFrameSafely(frame)
      hostReady = true
    }
    StartupTimings.mark("read loop entering")
    serveUntilClosed {
      readerThread.join()
      loopFailure?.let { throw it }
    }
  }

  /** The read loop's aftermath, shared by both start orders; see [run]. */
  private fun serveUntilClosed(serve: () -> Unit) {
    try {
      serve()
      // The read loop exited — either an EOF on the input stream (client transport closed,
      // typically because the panel crashed or the websocket dropped) or a recoverable error
      // we couldn't continue past. Close any held interactive sessions IMMEDIATELY before the
      // post-EOF idle-timeout grace window. Without this, an interactive slot stays pinned for
      // up to [idleTimeoutMs] (default 5s) until [cleanShutdown] runs — which on backends that
      // support multiple held sessions (or in v3 Android where slot 1 is single-tenant) means a
      // visible "ghost" pin that survives the client disappearing. The lease watchdog on
      // AndroidInteractiveSession would catch this within 60s, but we have a definitive signal
      // here (transport EOF means the client is gone) so close now and let the slot recycle.
      // [closeAllInteractiveSessions] is idempotent, so the second call inside [cleanShutdown]
      // is a safe no-op on this path.
      closeAllInteractiveSessions()
      closeXrSessions()
      // EOF without exit notification — PROTOCOL.md § 3 idle-timeout exit.
      if (!shutdownRequested.get()) {
        try {
          Thread.sleep(idleTimeoutMs)
        } catch (_: InterruptedException) {
          // Restore interrupt status; we're exiting anyway.
          Thread.currentThread().interrupt()
        }
        cleanShutdown()
        invokeExit(1)
      } else {
        // Saw shutdown but stdin closed before `exit`; treat as graceful.
        cleanShutdown()
        invokeExit(0)
      }
    } catch (e: Throwable) {
      System.err.println("compose-ai-daemon: fatal in JsonRpcServer.run: ${e.message}")
      e.printStackTrace(System.err)
      cleanShutdown()
      invokeExit(1)
    }
  }

  // --------------------------------------------------------------------------
  // Early initialize (compose-ai-tools#6114)
  // --------------------------------------------------------------------------

  /** Whether [bytes] is an `initialize` whose client opted in to `bootProgress`. */
  private fun wantsBootProgress(bytes: ByteArray): Boolean = runCatching {
    val obj = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
    if (obj["method"]?.jsonPrimitive?.contentOrNull != "initialize") return@runCatching false
    val params = obj["params"]?.jsonObject ?: return@runCatching false
    params["protocolVersion"]?.jsonPrimitive?.intOrNull == PROTOCOL_VERSION &&
      params["capabilities"]?.jsonObject?.get("bootProgress")?.jsonPrimitive?.booleanOrNull == true
  }
    .getOrDefault(false)

  /**
   * Decides, while the host boots, whether [bytes] waits for it. The first frame of a client that
   * opted in (`capabilities.bootProgress`) is answered now and switches to the early order:
   * everything but the handshake and the way out is held — `renderNow` included: queued, not
   * refused — and the rest dispatches. Otherwise every frame is held, which is the old order, in
   * which nothing was read until the host had started.
   */
  private fun holdWhileBooting(bytes: ByteArray): Boolean =
    synchronized(bootLock) {
      if (hostReady) return@synchronized false
      val first = !sawFirstFrame
      sawFirstFrame = true
      val hold =
        when {
          answeringEarly -> methodOf(bytes) !in PASSES_WHILE_BOOTING
          first && wantsBootProgress(bytes) -> {
            answeringEarly = true
            StartupTimings.mark("initialize received before host ready (client opted in)")
            false
          }
          else -> true
        }
      if (hold) heldFrames += bytes
      hold
    }

  private fun methodOf(bytes: ByteArray): String? = runCatching {
    json
      .parseToJsonElement(bytes.toString(Charsets.UTF_8))
      .jsonObject["method"]
      ?.jsonPrimitive
      ?.contentOrNull
  }
    .getOrNull()

  private fun onHostBootProgress(phase: String, slot: Int?, readySlots: Int, totalSlots: Int) {
    lastHostBoot = HostBoot(phase, slot, readySlots, totalSlots)
    sendBootProgress(phase, slot)
  }

  /**
   * Sends one `bootProgress` — only to a client that was answered early, and never after the
   * terminal phase but for slots still booting in the background. Bypasses the `initialized` gate
   * in [sendNotification]: the client asked for these, and the first goes out with the answer.
   */
  private fun sendBootProgress(phase: String, slot: Int? = null, message: String? = null) {
    // [progressLock], not [bootLock]: a host thread reporting a background slot must never wait
    // behind held frames being dispatched under [bootLock].
    synchronized(progressLock) {
      if (!bootProgressClient) return
      val boot = lastHostBoot
      val params =
        BootProgressParams.Builder(phase)
          .also {
            it.slot = slot
            it.readySlots = boot.readySlots
            it.totalSlots = boot.totalSlots
            it.elapsedMs = StartupTimings.elapsedMs()
            it.message = message
          }
          .build()
      val n =
        JsonRpcNotification(
          method = BootPhase.METHOD,
          params = encode(BootProgressParams.serializer(), params),
        )
      enqueueFrame(json.encodeToString(JsonRpcNotification.serializer(), n))
    }
  }

  /** Lets a `failed` reach the client before the exception ends the process. */
  private fun awaitOutboundFlushed() {
    val deadline = System.currentTimeMillis() + 2_000
    while (outbound.isNotEmpty() && System.currentTimeMillis() < deadline) {
      try {
        Thread.sleep(20)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return
      }
    }
  }

  private fun dispatchFrameSafely(bytes: ByteArray) {
    try {
      dispatchFrame(bytes)
    } catch (e: Throwable) {
      // Don't let one malformed message kill the read loop — surface to
      // stderr (free-form log per PROTOCOL.md § 1) and continue.
      System.err.println("compose-ai-daemon: dispatch error: ${e.message}")
      e.printStackTrace(System.err)
    }
  }

  private data class HostBoot(
    val phase: String?,
    val slot: Int?,
    val readySlots: Int,
    val totalSlots: Int,
  )

  /** Guards [hostReady], [answeringEarly], [bootProgressClient] and [heldFrames]. */
  private val bootLock = Any()

  /** Whether the host has started and frames dispatch as they arrive. */
  @Volatile private var hostReady = false

  /** Set once the client's first frame opted in; `initialize` then answers `booting = true`. */
  private var answeringEarly = false

  /** Whether [holdWhileBooting] has seen the client's first frame. */
  private var sawFirstFrame = false

  /** Whether `initialize` was answered with `booting = true`; gates [sendBootProgress]. */
  @Volatile private var bootProgressClient = false

  /** Orders `bootProgress` against the early answer; never held while taking [bootLock]. */
  private val progressLock = Any()

  /** Frames that arrived while the host booted behind an early answer, in arrival order. */
  private val heldFrames = ArrayList<ByteArray>()

  /** The host's latest milestone, for the slot counts on every `bootProgress`. */
  @Volatile private var lastHostBoot = HostBoot(null, null, 0, 0)

  // --------------------------------------------------------------------------
  // Read loop
  // --------------------------------------------------------------------------

  private fun readLoop(reader: ContentLengthFramer) {
    while (readLoopOpen.get()) {
      val bytes =
        try {
          reader.readFrame() ?: break // EOF
        } catch (e: FramingException) {
          // Per JSON-RPC § 4.2: a parse error is reported with id=null.
          sendErrorResponse(id = null, code = ERR_PARSE, message = e.message ?: "parse error")
          continue
        } catch (_: EOFException) {
          break
        } catch (_: IOException) {
          break
        }
      if (!hostReady && holdWhileBooting(bytes)) continue
      dispatchFrameSafely(bytes)
    }
  }

  private fun dispatchFrame(bytes: ByteArray) {
    val text = bytes.toString(Charsets.UTF_8)
    val element =
      try {
        json.parseToJsonElement(text)
      } catch (e: Throwable) {
        sendErrorResponse(id = null, code = ERR_PARSE, message = "invalid JSON: ${e.message}")
        return
      }
    if (element !is JsonObject) {
      sendErrorResponse(id = null, code = ERR_INVALID_REQUEST, message = "envelope must be object")
      return
    }
    val hasId = element.containsKey("id") && element["id"] !is JsonNull
    if (hasId) {
      val request =
        try {
          json.decodeFromString(JsonRpcRequest.serializer(), text)
        } catch (e: Throwable) {
          val rawId = (element["id"] as? JsonPrimitive)?.long
          sendErrorResponse(
            id = rawId,
            code = ERR_INVALID_REQUEST,
            message = "invalid request: ${e.message}",
          )
          return
        }
      handleRequest(request)
    } else {
      val notification =
        try {
          json.decodeFromString(JsonRpcNotification.serializer(), text)
        } catch (e: Throwable) {
          // Notifications have no response per JSON-RPC; log and drop.
          System.err.println("compose-ai-daemon: invalid notification: ${e.message}")
          return
        }
      handleNotification(notification)
    }
  }

  // --------------------------------------------------------------------------
  // Request handlers
  // --------------------------------------------------------------------------

  private fun handleRequest(req: JsonRpcRequest) {
    if (req.method != "initialize" && !initialized.get()) {
      sendErrorResponse(
        id = req.id,
        code = ERR_NOT_INITIALIZED,
        message = "received '${req.method}' before 'initialized' notification",
      )
      return
    }
    val handler = methodHandlers.handler(req.method)
    if (handler == null) {
      sendErrorResponse(
        id = req.id,
        code = ERR_METHOD_NOT_FOUND,
        message = "method not found: ${req.method}",
      )
      return
    }
    handler.handle(req)
  }

  /**
   * The daemon's request surface, built once at construction (issue #5166). Replaces the
   * ever-growing `when (req.method)` this class used to dispatch from: a feature registers the
   * methods it serves, and a method whose handler lives beside its feature — `history/…` in
   * [HistoryRpcHandlers] — is registered from there rather than pulled back into this file.
   *
   * A method absent from the registry is `method not found`. Methods that exist but are gated
   * (history's 1.1 feature flag, the `history/diff` experiment) register a handler that replies
   * with the gate's error, so the absent case stays unambiguous.
   */
  private val methodHandlers: RpcMethodRegistry = RpcMethodRegistry.build {
    register("initialize") { handleInitialize(it) }
    register("renderNow") { handleRenderNow(it) }
    register("preview/rows") { handlePreviewRows(it) }
    register("compileSources") { handleCompileSources(it) }
    register(CompileWarmUpResult.METHOD) { handleCompileWarmUp(it) }
    register("shutdown") { handleShutdown(it) }
    historyRpcHandlers.registerInto(this)
    register("data/fetch") { handleDataFetch(it) }
    register("data/subscribe") { handleDataSubscribe(it, subscribe = true) }
    register("data/unsubscribe") { handleDataSubscribe(it, subscribe = false) }
    register("extensions/list") { handleExtensionsList(it) }
    register("extensions/enable") { handleExtensionsEnable(it) }
    register("extensions/disable") { handleExtensionsDisable(it) }
    register("interactive/start") { handleInteractiveStart(it) }
    register("stream/start") { handleStreamStart(it) }
    register("xr/start") { handleXrStart(it) }
    register("xr/structure") { handleXrStructure(it) }
    register("recording/start") { handleRecordingStart(it) }
    register("recording/stop") { handleRecordingStop(it) }
    register("recording/encode") { handleRecordingEncode(it) }
    register("recording/generateTest") { handleRecordingGenerateTest(it) }
  }

  private fun handleInitialize(req: JsonRpcRequest) {
    StartupTimings.mark("initialize received")
    val params =
      try {
        decodeParams(req.params, InitializeParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid initialize params: ${e.message}",
        )
        return
      }
    if (params.protocolVersion != PROTOCOL_VERSION) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_REQUEST,
        message =
          "protocolVersion mismatch: client=${params.protocolVersion}, daemon=$PROTOCOL_VERSION",
      )
      // Per PROTOCOL.md § 3: daemon errors out on mismatch.
      shutdownRequested.set(true)
      running.set(false)
      readLoopOpen.set(false)
      return
    }
    // Unknown or non-attachable kinds are dropped silently rather than failing every render.
    val attachableKinds =
      extensions.publicDataProductCapabilities().filter { it.attachable }.map { it.kind }.toSet()
    globalAttachKinds =
      (params.options?.attachDataProducts ?: emptyList()).toSet().intersect(attachableKinds)
    // PROTOCOL.md § 3: a positive value overrides the default render timeout for the session.
    params.options?.maxRenderMs?.takeIf { it > 0 }?.let { renderTimeoutMs = it }
    params.options?.historyPrune?.let { options ->
      historyManager?.configurePruneConfig(historyManager.pruneConfig.withOptions(options))
    }
    // After the prune options above have been applied.
    historyManager?.startAutoPrune(initialDelayMs = autoPruneInitialDelayMs)
    val result =
      InitializeResult.Builder(
        protocolVersion = PROTOCOL_VERSION,
        daemonVersion = daemonVersion,
        pid = currentPid(),
        capabilities =
          ServerCapabilities(
            incrementalDiscovery = incrementalDiscovery != null,
            sandboxRecycle = true,
            // Leak detection is not implemented; empty means unavailable.
            leakDetection = emptyList<LeakDetectionMode>(),
            dataProducts = extensions.publicDataProductCapabilities(),
            dataExtensions = extensions.publicDataExtensionDescriptors(),
            previewExtensions = extensions.publicPreviewExtensionDescriptors(),
            interactive = host.supportsInteractive,
            recording = host.supportsRecording,
            xr = xrSessions != null,
            // Sets are sorted for stable wire ordering.
            recordingFormats = host.supportedRecordingFormats.sorted(),
            knownDevices = buildKnownDevices(),
            supportedOverrides = host.supportedOverrides.sorted(),
            backend = host.backendKind,
            androidSdk = host.androidSdk,
            interactiveControlKinds = host.supportedInteractiveControlKinds.sorted(),
          ),
        // Lets clients correlate a later `classpathDirty`; empty when no fingerprint is wired.
        classpathFingerprint = classpathSnapshot?.classpathHash ?: "",
        manifest =
          Manifest(
            // "" when no `previews.json` was loaded.
            path = previewIndex.path?.toAbsolutePath()?.toString() ?: "",
            previewCount = previewIndex.size,
          ),
      )
    // compose-ai-tools#6114 — decided, answered and followed by `starting` under one lock, so the
    // host finishing meanwhile cannot slip a `ready` in ahead of the answer, or be missed.
    synchronized(bootLock) {
      synchronized(progressLock) {
        val booting = params.capabilities.bootProgress && answeringEarly && !hostReady
        bootProgressClient = booting
        result.booting = booting
        sendResponse(req.id, encode(InitializeResult.serializer(), result.build()))
        if (booting) {
          sendBootProgress(BootPhase.STARTING)
          // Milestones the host passed before the client was there to hear them.
          lastHostBoot.let { last -> last.phase?.let { sendBootProgress(it, last.slot) } }
        }
      }
    }
    StartupTimings.mark(
      if (result.booting) "initialize responded (host still booting)" else "initialize responded",
    )
  }

  private fun HistoryPruneConfig.withOptions(options: HistoryPruneOptions): HistoryPruneConfig =
    HistoryPruneConfig(
      maxEntriesPerPreview = options.maxEntriesPerPreview ?: maxEntriesPerPreview,
      maxAgeDays = options.maxAgeDays ?: maxAgeDays,
      maxTotalSizeBytes = options.maxTotalSizeBytes ?: maxTotalSizeBytes,
      autoPruneIntervalMs = options.autoIntervalMs ?: autoPruneIntervalMs,
    )

  /**
   * `preview/rows` — the rows of a `@PreviewParameter` preview (issue #3749).
   *
   * Synchronous on the reader thread rather than queued like `renderNow`, because the answer is
   * metadata: for an ordinary preview the host resolves it from discovery alone and returns
   * immediately, and only a preview that actually declares a provider pays for enumeration. That
   * gate is the reason this can't cost every client a round-trip per preview.
   *
   * Error mapping follows the host's contract: an unknown previewId is the caller's mistake
   * ([ERR_INVALID_PARAMS]); a host with no enumeration at all is a missing capability
   * ([ERR_METHOD_NOT_FOUND]), which clients already handle by falling back to the bare id.
   */
  private fun handlePreviewRows(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(req.params, PreviewRowsParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid preview/rows params: ${e.message}",
        )
        return
      }
    val rows =
      try {
        host.previewParameterRows(params.previewId)
      } catch (e: UnsupportedOperationException) {
        sendErrorResponse(req.id, ERR_METHOD_NOT_FOUND, "preview/rows unsupported: ${e.message}")
        return
      } catch (e: IllegalArgumentException) {
        sendErrorResponse(req.id, ERR_INVALID_PARAMS, "invalid preview/rows params: ${e.message}")
        return
      } catch (e: Throwable) {
        sendErrorResponse(
          req.id,
          ERR_INTERNAL,
          "preview/rows failed for '${params.previewId}': ${e.message}",
        )
        return
      }
    val result =
      PreviewRowsResult(
        previewId = params.previewId,
        rows = rows.map { PreviewRowDto(index = it.index, label = it.label, id = it.id) },
      )
    sendResponse(req.id, encode(PreviewRowsResult.serializer(), result))
  }

  private fun handleRenderNow(req: JsonRpcRequest) {
    if (firstRenderNowSeen.compareAndSet(false, true)) {
      StartupTimings.mark("first renderNow received")
    }
    val params =
      try {
        decodeParams(req.params, RenderNowParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid renderNow params: ${e.message}",
        )
        return
      }
    if (classpathDirtyEmitted.get()) {
      // PROTOCOL.md § 5: after `classpathDirty` we refuse all further `renderNow` with the
      // documented error code, and the daemon proceeds toward exit.
      sendErrorResponse(
        id = req.id,
        code = ERR_CLASSPATH_DIRTY,
        message = "classpath fingerprint changed; daemon is exiting — re-bootstrap required",
      )
      return
    }
    if (shutdownRequested.get()) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INTERNAL,
        message = "daemon is shutting down; not accepting new renderNow",
      )
      return
    }
    val queued = mutableListOf<String>()
    val rejected = mutableListOf<RejectedRender>()
    // Renders admitted below start only after the reply is enqueued (see the end of this
    // function). Override-bearing admission itself is decided here, so coalescing within one
    // request is unchanged.
    val admittedOverrideRenders = mutableListOf<String>()
    val admittedPlainRenders = mutableListOf<String>()
    val now = System.currentTimeMillis()
    val overrides = params.overrides
    for (previewId in params.previews) {
      // Any non-blank id is queued; `UnknownPreview` (-32004) is not enforced here.
      if (previewId.isBlank()) {
        rejected.add(RejectedRender(id = previewId, reason = "blank preview id"))
        continue
      }
      // App-level synthetic previews (kind=ACTIVITY / kind=APP_TOUR) launch real activities and
      // drive multi-step navigation — only the Gradle Robolectric renderer implements that today.
      // Reject them cleanly here rather than falling through to the composable-method reflection
      // path, which would throw NoSuchMethodException (the "method" is the activity class itself)
      // and surface as renderFailed. Interactive daemon support is tracked as a follow-up.
      val kind = previewIndex.rowResolved(previewId)?.info?.params?.kind
      if (kind == "ACTIVITY" || kind == "APP_TOUR") {
        rejected.add(
          RejectedRender(
            id = previewId,
            reason =
              "kind=$kind is not renderable by the daemon yet; " +
                "the Gradle composePreviewRender pipeline produces its captures",
          ),
        )
        continue
      }
      // Coalesce a slider-drag burst: if an override-bearing render is still in-flight for this
      // previewId, drop the new one and let the client resubmit on `renderFinished`. Without this
      // a fast drag fans out to N parallel sandbox renders that all serialise on the same slot.
      // No coalescing on plain (no-overrides) `renderNow` so the existing save-debounce loop is
      // unaffected.
      if (overrides != null) {
        val admission =
          synchronized(overridesFinishLock) {
            when {
              previewIdsWithOverridesInFlight.add(previewId) -> OverrideAdmission.SUBMIT
              previewId in previewIdsFinishing -> {
                // The in-flight render already sent renderFinished: run this one after it, with
                // the latest overrides winning, rather than reject a correctly-timed resubmit.
                overridesAfterFinish[previewId] = overrides
                OverrideAdmission.AFTER_FINISH
              }
              else -> OverrideAdmission.COALESCED
            }
          }
        when (admission) {
          OverrideAdmission.SUBMIT -> {}
          OverrideAdmission.AFTER_FINISH -> {
            queued.add(previewId)
            continue
          }
          OverrideAdmission.COALESCED -> {
            rejected.add(
              RejectedRender(
                id = previewId,
                reason = "coalesced: override-bearing render already in flight for this previewId",
              ),
            )
            continue
          }
        }
      }
      if (overrides == null) admittedPlainRenders.add(previewId)
      else admittedOverrideRenders.add(previewId)
      queued.add(previewId)
    }
    // Reply first, then start the renders. Started first, a fast render's `renderFinished` could
    // reach the client ahead of the reply that says the render was queued, since the render
    // watcher thread enqueues it independently of this one.
    val result = RenderNowResult(queued = queued, rejected = rejected)
    // Plain renders are queued after the reply too, and under the same lock: the watcher thread
    // finishing an earlier render starts whatever is queued, so one queued before the reply could
    // still overtake it.
    synchronized(plainRenderLock) {
      sendResponse(req.id, encode(RenderNowResult.serializer(), result))
      for (previewId in admittedPlainRenders) {
        when (previewId) {
          in plainRendersInFlight -> plainRendersAgain.putIfAbsent(previewId, now)
          in plainRendersQueued -> Unit
          else -> plainRendersQueued[previewId] = now
        }
      }
    }
    for (previewId in admittedOverrideRenders) submitRender(previewId, overrides, acceptedAt = now)
    startPlainRenders()
  }

  private enum class OverrideAdmission {
    SUBMIT,
    AFTER_FINISH,
    COALESCED,
  }

  /** Submits a render of [previewId] and returns its host request id. */
  private fun submitRender(
    previewId: String,
    overrides: PreviewOverrides?,
    acceptedAt: Long,
  ): Long {
    val hostId = RenderHost.nextRequestId()
    hostIdToPreviewId[hostId] = previewId
    overrides?.let { hostIdToOverrides[hostId] = it }
    acceptedAtMs[hostId] = acceptedAt
    inFlightRenders.add(hostId)
    // Submit to host on a worker thread so we don't block the read loop.
    // submit() returns when the host returns a result; the watcher thread
    // demuxes the result back into renderFinished.
    submitRenderAsync(hostId, overrides)
    return hostId
  }

  /**
   * Starts queued plain renders, most urgent first, while fewer than [maxPlainRenders] run (see
   * [plainRendersInFlight]). Runs on shutdown too: queued renders are `renderNow`s already
   * accepted, and shutdown drains accepted work (PROTOCOL.md § 3).
   */
  private fun startPlainRenders() {
    synchronized(plainRenderLock) {
      val focus = focusedIds
      val visible = visibleIds
      fun rank(previewId: String) =
        when (previewId) {
          in focus -> 0
          in visible -> 1
          else -> 2
        }
      while (plainRendersInFlight.size < maxPlainRenders && plainRendersQueued.isNotEmpty()) {
        // By acceptance time within a rank, not queue order: a preview asked for again while it
        // ran is queued only when it finishes, but keeps the time of the request that asked.
        val (next, acceptedAt) =
          plainRendersQueued.entries
            .minWith(compareBy<Map.Entry<String, Long>>({ rank(it.key) }, { it.value }))
            .toPair()
        if (rank(next) > 0 && plainRendersInFlight.keys.any { rank(it) == 0 }) break
        plainRendersQueued.remove(next)
        plainRendersInFlight[next] = submitRender(next, null, acceptedAt)
      }
    }
  }

  /**
   * The render with host id [hostId] finished or failed. When it was a plain render
   * [plainRendersInFlight] tracks, frees its slot, queues the render a `renderNow` asked for
   * meanwhile, and starts the next.
   */
  private fun plainRenderDone(hostId: Long) {
    synchronized(plainRenderLock) {
      val previewId = plainRendersInFlight.entries.firstOrNull { it.value == hostId }?.key ?: return
      plainRendersInFlight.remove(previewId)
      plainRendersAgain.remove(previewId)?.let { plainRendersQueued.putIfAbsent(previewId, it) }
    }
    startPlainRenders()
  }

  /**
   * Whether an accepted render has not finished: one in flight, or a plain `renderNow` still
   * queued. The latter matters between a render leaving [inFlightRenders] and [plainRenderDone]
   * starting the next, when the first is empty.
   *
   * All of it is read under [plainRenderLock], which [startPlainRenders] holds while it moves a
   * render from queued to in flight. Read apart, that render can be missed in both places.
   */
  private fun rendersOutstanding(): Boolean =
    synchronized(plainRenderLock) {
      plainRendersAgain.isNotEmpty() ||
        plainRendersQueued.isNotEmpty() ||
        inFlightRenders.isNotEmpty()
    }

  private fun submitRenderAsync(hostId: Long, overrides: PreviewOverrides? = null) {
    // Fire-and-forget on a fresh thread (only O(visible) renders are queued at once); the watcher
    // thread emits the notification.
    val previewId = hostIdToPreviewId[hostId] ?: ""
    val target = renderTargetFor(previewId, overrides)
    Thread(
        {
          try {
            // Longer than the host's 60 s default: the first render waits on the sandbox boot.
            val raw =
              host.submit(
                RenderRequest.Render(id = hostId, target = target),
                timeoutMs = renderTimeoutMs,
              )
            renderResultsQueue.put(raw)
          } catch (e: Throwable) {
            System.err.println("compose-ai-daemon: host.submit($hostId) failed: ${e.message}")
            e.printStackTrace(System.err)
            renderResultsQueue.put(RenderResultOrFailure.Failure(hostId, e))
          }
        },
        "compose-ai-daemon-render-submit-$hostId",
      )
      .apply { isDaemon = true }
      .start()
  }

  /**
   * Builds the [RenderTarget] for a `renderNow`, with the render mode the preview's subscriptions
   * imply.
   *
   * **`device` is resolved here and nowhere else**, into `widthPx` / `heightPx` / `density`, with
   * PROTOCOL.md § 5 precedence: explicit size, then device geometry, then the preview's frame.
   * `orientation` rotates a device-derived frame but never an explicitly sized one, and is
   * idempotent ("make it portrait", not "flip"). The raw token is kept for Android's round-device
   * detection.
   */
  private fun renderTargetFor(
    previewId: String,
    overrides: PreviewOverrides?,
    mode: String? = null,
    fetchedKind: String? = null,
  ): RenderTarget {
    val renderMode = mode?.takeIf { it.isNotEmpty() } ?: subscriptionDrivenRenderMode(previewId)
    // What this render must produce: the preview's subscriptions, the global attach set, and the
    // kind a fetch-driven re-render is after. Gates on-demand post-capture work
    // (`PostCaptureGate`) — an unsubscribed edit-loop render skips the figma-svg export.
    val dataKinds: Set<String> =
      subscriptions.kindsFor(previewId) + globalAttachKinds + listOfNotNull(fetchedKind)
    if (overrides == null) {
      return RenderTarget.Preview(
        previewId = previewId,
        renderMode = renderMode,
        dataKinds = dataKinds,
      )
    }
    val deviceToken = overrides.device?.takeIf { it.isNotBlank() }
    val deviceSpec = deviceToken?.let { DeviceDimensions.resolve(it) }
    val naturalWidthPx = deviceSpec?.let { (it.widthDp * it.density).toInt().coerceAtLeast(1) }
    val naturalHeightPx = deviceSpec?.let { (it.heightDp * it.density).toInt().coerceAtLeast(1) }
    // Skipped when the caller set either axis explicitly: those outrank both the device geometry
    // and the rotation.
    val orientationCanSwap = overrides.widthPx == null && overrides.heightPx == null
    val (deviceWidthPx, deviceHeightPx) =
      if (orientationCanSwap && naturalWidthPx != null && naturalHeightPx != null)
        FrameOrientation.orientedPx(naturalWidthPx, naturalHeightPx, overrides.orientation)
      else naturalWidthPx to naturalHeightPx
    return RenderTarget.Preview(
      previewId = previewId,
      overrides =
        overrides.copy(
          widthPx = overrides.widthPx ?: deviceWidthPx,
          heightPx = overrides.heightPx ?: deviceHeightPx,
          density = overrides.density ?: deviceSpec?.density,
        ),
      renderMode = renderMode,
      dataKinds = dataKinds,
    )
  }

  /**
   * D2.2 — pick the renderer-mode tag implied by [previewId]'s active subscriptions, or `null` if
   * no subscription demands a mode. The dispatcher asks each subscribed kind's owning registry via
   * [DataProductRegistry.renderModeFor] — producers declare which kinds need a mode switch next to
   * the artefacts they produce, so adding a new mode-driving family (e.g. layout inspector) means
   * an override on the contributing producer, not a new branch here. Returns the first non-null
   * mode encountered; multi-mode reconciliation isn't a real scenario yet (a11y is the only mode in
   * flight) so first-wins keeps the contract simple.
   */
  private fun subscriptionDrivenRenderMode(previewId: String): String? {
    val kinds = subscriptions.kindsFor(previewId)
    if (kinds.isEmpty()) return null
    val products = extensions.publicDataProducts()
    return kinds.firstNotNullOfOrNull { kind -> products.renderModeFor(kind) }
  }

  private val renderResultsQueue = LinkedBlockingQueue<Any>()

  private fun renderWatcherLoop() {
    while (true) {
      val item =
        try {
          renderResultsQueue.poll(200, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
          // We do not expect the watcher to be interrupted; treat as exit.
          Thread.currentThread().interrupt()
          return
        }
      if (item == null) {
        if (!running.get() && !rendersOutstanding()) return
        continue
      }
      when (item) {
        // In a finally: a render whose notification failed must still hand its slot on, or the
        // preview would never render again.
        is RenderResult ->
          try {
            emitRenderFinished(item)
          } finally {
            plainRenderDone(item.id)
          }
        is RenderResultOrFailure.Failure ->
          try {
            emitRenderFailed(item)
          } finally {
            plainRenderDone(item.hostId)
          }
        else -> System.err.println("compose-ai-daemon: unexpected render result type: $item")
      }
    }
  }

  private fun emitRenderFinished(result: RenderResult) {
    val previewId = hostIdToPreviewId.remove(result.id) ?: result.id.toString()
    val acceptedAt = acceptedAtMs.remove(result.id) ?: System.currentTimeMillis()
    val now = System.currentTimeMillis()
    // Tier "fast" stub timing — actual wall-clock between accept and finish.
    sendNotification(
      "renderStarted",
      encode(
        RenderStartedParams.serializer(),
        RenderStartedParams(id = previewId, queuedMs = (now - acceptedAt).coerceAtLeast(0)),
      ),
    )
    // Pull `tookMs` from the host-supplied free-form metrics map. Hosts that actually time their
    // render bodies (DesktopHost via RenderEngine; the harness's FakeHost when its
    // `<previewId>.metrics.json` carries a `tookMs` entry) populate this; stub hosts return null
    // and we emit `tookMs = 0`. Other RenderMetrics fields (heap / native / sandbox-age) stay
    // null until B2.3 wires the cost-model collection path.
    val renderOverrides = hostIdToOverrides.remove(result.id)
    if (renderOverrides != null) latestRenderOverrides[previewId] = renderOverrides
    else latestRenderOverrides.remove(previewId)
    try {
      extensions
        .activeDataProducts()
        .onRender(previewId, result, renderOverrides, result.previewContext)
    } catch (t: Throwable) {
      System.err.println(
        "compose-ai-daemon: data product onRender failed for $previewId " +
          "(${describeThrowable(t)})",
      )
    }
    val tookMs = result.metrics?.get("tookMs") ?: 0L
    val finished = renderFinishedFromResult(previewId, result, tookMs = tookMs)

    // INTERACTIVE.md § 5 / live-stream dedup: hash the rendered PNG bytes and compare against
    // the prior frame this preview emitted. On match, swap in `unchanged: true`, skip history,
    // and let the client short-circuit the file-read + base64 + repaint hop. Track always (not
    // just under interactive mode): a save that doesn't move pixels is just as redundant as an
    // input that doesn't change state.
    // ONE read of the frame's PNG, carried in memory from here to the wire. The dedup hash below,
    // the `streamFrame` payload's base64, and the frame's declared pixel size are all derived from
    // these bytes; before #4283 each of those re-read the same file (three reads per live frame at
    // the interactive loop's cadence, on top of the capture's write).
    val frameBytes = result.artifact.bytesOrNull(fileSystem)
    val frameHash = frameBytes?.let(::sha256Hex)
    val isUnchanged =
      frameHash != null && lastFrameHashes[previewId] == frameHash && firstRenderFinishedSeen.get()
    // Feed the idle backoff's quiescence signal from the comparison that already happened. Tracked
    // for every render, not just interactive ones: an unchanged render is an unchanged render.
    if (isUnchanged) interactiveIdleRun.merge(previewId, 1, Int::plus)
    else interactiveIdleRun.remove(previewId)
    val outboundFinished =
      if (isUnchanged) finished.newBuilder().also { it.unchanged = true }.build() else finished
    // A client can enqueue another save as soon as it receives this frame. That save must not
    // be drained by this render's later history/cleanup work.
    val discoveryBoundary = deferredDiscovery.currentSequence()
    if (renderOverrides != null)
      synchronized(overridesFinishLock) { previewIdsFinishing.add(previewId) }
    sendNotification("renderFinished", encode(RenderFinishedParams.serializer(), outboundFinished))
    // Live-frame streaming (`composestream/1`). The streaming layer is a *consumer* of the
    // renderFinished above, not a replacement for it: legacy clients keep painting via
    // `<img src=…>` from `pngPath`; new clients subscribe with `stream/start` and get
    // sequenced binary-bytes notifications instead. See docs/daemon/STREAMING.md for the
    // wire contract and the rationale for landing this on top of `interactive/*`.
    if (streamRegistry.hasStreamsFor(previewId)) {
      // The frame's real pixel size, off the IHDR of the bytes we already hold. It used to be sent
      // as `0 × 0` on every live frame — the field was on the wire and meaningless, so a client
      // that believed it sized the stage to nothing.
      val (widthPx, heightPx) = PngHeader.dimensions(frameBytes) ?: (0 to 0)
      val frames =
        streamRegistry.consumeForPreview(
          previewId = previewId,
          pngPath = result.artifact.pathOrNull(),
          pngHash = frameHash,
          widthPx = widthPx,
          heightPx = heightPx,
          pngBytes = frameBytes,
        )
      for (frame in frames) {
        sendNotification("streamFrame", encode(StreamFrameParams.serializer(), frame))
      }
    }
    if (firstRenderFinishedSeen.compareAndSet(false, true)) {
      StartupTimings.mark("first renderFinished sent")
      StartupTimings.summary()
    }
    if (frameHash != null) {
      lastFrameHashes[previewId] = frameHash
    }
    // Recorded even when the pixels are unchanged: the semantics tree may still differ (a dropped
    // contentDescription), which `history/diff mode=semantics` must see. The history source
    // dedups only when both are unchanged. Failures never affect the render.
    recordHistoryForRender(
      previewId = previewId,
      result = result,
      finished = finished,
      pngBytes = frameBytes,
    )
    inFlightRenders.remove(result.id)
    // Cleared only after the frame's history/data-product snapshot above, so the next same-preview
    // render can't overwrite per-preview artifacts before this frame's sidecar is recorded. The
    // brief window where this flag stays set after renderFinished is covered by the serve host's
    // bounded coalesced-retry (ServeRenderHost), so no client loses a render to it.
    // An override-bearing request that arrived in that window was parked rather than rejected; it
    // takes over the in-flight slot here, so the next render still can't overtake it.
    if (renderOverrides != null) {
      val next =
        synchronized(overridesFinishLock) {
          previewIdsFinishing.remove(previewId)
          overridesAfterFinish.remove(previewId).also {
            if (it == null || shutdownRequested.get()) {
              previewIdsWithOverridesInFlight.remove(previewId)
            }
          }
        }
      if (next != null && !shutdownRequested.get()) {
        submitRender(previewId, next, acceptedAt = System.currentTimeMillis())
      }
    } else {
      previewIdsWithOverridesInFlight.remove(previewId)
    }
    // D3 — wake any `data/fetch` waiter that queued this render. The waiter re-invokes
    // `dataProducts.fetch` to materialise the payload. We complete the future regardless of
    // dedup (`unchanged: true`): the producer's payload may have changed even when the bytes
    // didn't (an a11y projection re-computed against the same view tree, etc.).
    dataFetchWaiters.remove(result.id)?.complete(RerenderOutcome.Ok(previewId))
    // Save-after-render invariant: a `fileChanged({kind:source})` queued discovery work that has
    // been waiting for this render to ship. The writer queue is FIFO and `renderFinished` is
    // already in it — kicking the discovery scan now guarantees its `discoveryUpdated`
    // notification (if any) lands strictly after the render the user just saw.
    drainPendingDiscovery(discoveryBoundary)
  }

  /**
   * Writes a history entry for the render and emits `historyAdded`. Skipped when history is off or
   * the PNG was never written (stub hosts); failures are logged and swallowed.
   */
  private fun recordHistoryForRender(
    previewId: String,
    result: RenderResult,
    finished: RenderFinishedParams,
    pngBytes: ByteArray? = null,
  ) {
    val mgr = historyManager ?: return
    if (!mgr.isEnabled) return
    val pngPath = result.artifact.pathOrNull() ?: return
    val pngFile = pngPath.toPath()
    if (!fileSystem.exists(pngFile)) {
      return // a stub host's placeholder path
    }
    val bytes =
      pngBytes
        ?: try {
          fileSystem.read(pngFile) { readByteArray() }
        } catch (t: Throwable) {
          System.err.println(
            "compose-ai-daemon: history: failed to read PNG bytes for $previewId at $pngPath " +
              "(${describeThrowable(t)}); skipping history entry",
          )
          return
        }
    val previewMetadata =
      previewIndex.rowResolved(previewId)?.info?.let {
        PreviewMetadataSnapshot(
          displayName = it.displayName,
          group = it.group,
          sourceFile = it.sourceFile,
          config = null,
        )
      }
    // Snapshot the structured data products this render produced (issues #1785, #1869) so a later
    // data diff can compare two entries without pixels. Opportunistic: each inline fetch returns a
    // payload only when the producer wrote the artefact for this pass (it never forces a
    // re-render — a missing file is NotAvailable, not RequiresRerender), so a render that didn't
    // compute a given kind simply records null for it. a11y/theme kinds use literal strings to keep
    // daemon-core off the :data-a11y-core / :data-theme-core build edges.
    //
    // Freshness gate (a11y): a11y artefacts are file-backed and (re)written ONLY on an a11y-mode
    // render; a normal render leaves a prior a11y render's files on disk, so an unconditional fetch
    // would freeze STALE a11y data into this entry and corrupt data diffs. Capture the a11y kinds
    // only when this render actually ran a11y. compose/semantics is written every render, and
    // compose/theme's in-memory registry self-clears when a render doesn't capture it (fetch then
    // returns RequiresRerender, not stale Ok) — so both are fresh-or-null and need no gate.
    val a11yFresh = result.previewContext?.renderMode == "a11y"
    val semantics = fetchHistorySnapshot(previewId, ComposeSemanticsProduct.KIND)
    val a11yAtf = if (a11yFresh) fetchHistorySnapshot(previewId, "a11y/atf") else null
    val a11yHierarchy = if (a11yFresh) fetchHistorySnapshot(previewId, "a11y/hierarchy") else null
    val a11yTouchTargets =
      if (a11yFresh) fetchHistorySnapshot(previewId, "a11y/touchTargets") else null
    val theme = fetchHistorySnapshot(previewId, "compose/theme")
    val entry =
      try {
        mgr.recordRender(
          previewId = previewId,
          pngBytes = bytes,
          trigger = "renderNow",
          triggerDetail = null,
          renderTookMs = finished.tookMs,
          metrics = finished.metrics,
          previewMetadata = previewMetadata,
          semantics = semantics,
          a11yAtf = a11yAtf,
          a11yHierarchy = a11yHierarchy,
          a11yTouchTargets = a11yTouchTargets,
          theme = theme,
        )
      } catch (t: Throwable) {
        System.err.println(
          "compose-ai-daemon: history: HistoryManager.recordRender($previewId) threw " +
            "(${describeThrowable(t)}); continuing",
        )
        return
      }
    if (entry != null) {
      sendNotification(
        "historyAdded",
        encode(
          HistoryAddedParams.serializer(),
          HistoryAddedParams(entry = encodeHistoryEntry(json, entry)),
        ),
      )
    }
  }

  // Opportunistically fetch a data-product payload to freeze into the history entry (issues #1785,
  // #1869). Inline and never forces a re-render; any failure or unavailable kind yields null so
  // history recording stays best-effort and never affects the render itself.
  private fun fetchHistorySnapshot(previewId: String, kind: String): JsonElement? =
    try {
      val outcome =
        extensions.publicDataProducts().fetch(previewId, kind, params = null, inline = true)
      (outcome as? DataProductRegistry.Outcome.Ok)?.result?.payload
    } catch (t: Throwable) {
      System.err.println(
        "compose-ai-daemon: history: $kind fetch for $previewId failed " +
          "(${describeThrowable(t)}); recording entry without it",
      )
      null
    }

  private fun emitRenderFailed(failure: RenderResultOrFailure.Failure) {
    val previewId = hostIdToPreviewId.remove(failure.hostId) ?: failure.hostId.toString()
    acceptedAtMs.remove(failure.hostId)
    hostIdToOverrides.remove(failure.hostId)
    inFlightRenders.remove(failure.hostId)
    previewIdsWithOverridesInFlight.remove(previewId)
    try {
      extensions.activeDataProducts().onRenderFailed(previewId, failure.cause)
    } catch (t: Throwable) {
      System.err.println(
        "compose-ai-daemon: data product onRenderFailed failed for $previewId " +
          "(${describeThrowable(t)})",
      )
    }
    // D3 — wake any data/fetch waiter that queued this render so it can return
    // DataProductFetchFailed rather than ride out its budget.
    dataFetchWaiters
      .remove(failure.hostId)
      ?.complete(
        RerenderOutcome.Failed(failure.cause.message ?: failure.cause.javaClass.simpleName),
      )
    // #1789 — classify the failure into a typed RenderErrorKind + a one-line fix hint for
    // recognized skew signatures, instead of the old blanket kind = "internal".
    val classification = RenderErrorClassifier.classify(failure.cause)
    val renderError =
      RenderError(
        kind = classification.kind,
        message = renderFailureMessage(failure.cause),
        suggestion = classification.suggestion,
      )
    val payload = buildJsonObject {
      put("id", JsonPrimitive(previewId))
      put("error", json.encodeToJsonElement(RenderError.serializer(), renderError))
    }
    sendNotification("renderFailed", payload)
  }

  /** SHA-256 hex of [bytes] — the live lane's dedup key, and history's frame identity. */
  private fun sha256Hex(bytes: ByteArray): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    return buildString(digest.size * 2) {
      for (b in digest) {
        val v = b.toInt() and 0xFF
        if (v < 0x10) append('0')
        append(v.toString(16))
      }
    }
  }

  /**
   * Builds `renderFinished` from [result]. A result without a path gets an unwritten placeholder
   * path. Structured [RenderMetrics] are sent only when all their keys are present; a partial map
   * is logged and sent as `null`, since a half-filled object cannot tell zero from missing.
   */
  private fun renderFinishedFromResult(
    previewId: String,
    result: RenderResult,
    tookMs: Long,
  ): RenderFinishedParams {
    val pngPath = result.artifact.pathOrNull() ?: "$historyDir/daemon-stub-${result.id}.png"
    val metrics =
      when (
        val outcome =
          RenderMetrics.fromFlatMap(
            result.metrics?.takeUnless { it.keys.all { key -> key == "tookMs" } },
          )
      ) {
        is RenderMetrics.FromFlatMapResult.AbsentSource -> null
        is RenderMetrics.FromFlatMapResult.PartialMap -> {
          System.err.println(
            "compose-ai-daemon: RenderMetrics partial map for previewId='$previewId' " +
              "(missing keys: ${outcome.missingKeys.joinToString(",")}); emitting metrics=null",
          )
          null
        }
        is RenderMetrics.FromFlatMapResult.Populated -> outcome.metrics
      }
    // Kinds with nothing for this render simply drop out; an empty list omits the field.
    val requestedKinds: Set<String> = subscriptions.kindsFor(previewId) + globalAttachKinds
    val attachments: List<DataProductAttachment> =
      if (requestedKinds.isEmpty()) emptyList()
      else extensions.publicDataProducts().attachmentsFor(previewId, requestedKinds)
    System.err.println(
      "compose-ai-daemon: [renderFinished] previewId=$previewId " +
        "subscribedKinds=${subscriptions.kindsFor(previewId).sorted()} " +
        "globalAttachKinds=${globalAttachKinds.sorted()} " +
        "attachments=${attachments.map { it.kind }}",
    )
    return RenderFinishedParams.Builder(id = previewId, pngPath = pngPath, tookMs = tookMs)
      .also {
        it.metrics = metrics
        it.dataProducts = attachments.takeIf { list -> list.isNotEmpty() }
        // What the render paid for (compose-preview-server#1181) — rebuilt from the keys the
        // engine recorded into its metrics; null when the host recorded no trace.
        it.workTrace = RenderWorkTraceMetrics.fromMetrics(result.metrics)
      }
      .build()
  }

  // --------------------------------------------------------------------------
  // D1 — data product handlers. See docs/daemon/DATA-PRODUCTS.md.
  // --------------------------------------------------------------------------

  private fun handleDataFetch(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(req.params, DataFetchParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid data/fetch params: ${e.message}",
        )
        return
      }
    val outcome =
      extensions
        .publicDataProducts()
        .fetch(params.previewId, params.kind, params.params, params.inline)
    if (outcome is DataProductRegistry.Outcome.RequiresRerender) {
      // D3 — kick the re-render off the read loop so other notifications / requests aren't
      // blocked while we wait out the budget. The worker thread submits the render, parks on a
      // future the watcher loop completes, then re-asks the registry for the payload.
      handleDataFetchWithRerender(req, params, outcome.mode)
      return
    }
    sendDataFetchOutcome(req, params, outcome)
  }

  /**
   * D3 — handler for the [DataProductRegistry.Outcome.RequiresRerender] branch. Spawns a worker
   * thread (mirrors [submitRenderAsync]'s "fresh thread per call" model — we expect at most a few
   * concurrent fetch-driven re-renders from a UI panel) that:
   *
   * 1. Submits a [RenderRequest.Render] keyed by a fresh host id, payload tagged with the required
   *    `mode=<mode>`. The submit goes through the regular [host] path so the watcher loop emits
   *    `renderStarted`/`renderFinished` exactly as for a `renderNow`-driven render — the panel UI
   *    repaints if the PNG changed (DATA-PRODUCTS.md:291-293).
   * 2. Parks on a [java.util.concurrent.CompletableFuture] keyed by that host id, with the
   *    per-request budget ([dataFetchRerenderBudgetMs]) as the deadline. The future is completed by
   *    [emitRenderFinished] / [emitRenderFailed] when the watcher processes the result.
   * 3. On `Ok`, re-invokes `dataProducts.fetch(...)` and routes the resulting [Outcome] to the wire
   *    via [sendDataFetchOutcome]. On `Failed`, returns `DataProductFetchFailed`. On budget
   *    timeout, returns `DataProductBudgetExceeded`; the render itself keeps going and the waiter
   *    entry is leaked into `dataFetchWaiters` until the watcher finally clears it (PROTOCOL.md § 8
   *    — no mid-render cancellation).
   */
  private fun handleDataFetchWithRerender(
    req: JsonRpcRequest,
    params: DataFetchParams,
    mode: String,
  ) {
    val hostId = RenderHost.nextRequestId()
    val previewId = params.previewId
    val future = java.util.concurrent.CompletableFuture<RerenderOutcome>()
    dataFetchWaiters[hostId] = future
    hostIdToPreviewId[hostId] = previewId
    acceptedAtMs[hostId] = System.currentTimeMillis()
    inFlightRenders.add(hostId)
    // Thread any caller-supplied overrides (theme / device / locale / font-scale / knobs, carried
    // in
    // the fetch's `params` bag) into the re-render, so a `?scroll=long` fetch at non-default
    // overrides produces the matching artefact rather than the preview's defaults.
    //
    // A fetch with none of its own, re-rendering in the preview's normal mode (an on-demand kind
    // the latest render skipped), re-renders at that render's overrides: the client asked for the
    // artefact of what it rendered, and a fetch for an always-on kind would have read exactly that
    // off disk. Without this, `renderNow(overrides)` then `data/fetch(compose/figma-svg)` returns
    // the export of the preview's defaults (compose-preview-server#1795).
    val overrides =
      decodeFetchOverrides(params.params)
        ?: latestRenderOverrides[previewId]?.takeIf { mode.isEmpty() }
    // Register the overrides against this hostId (as `renderNow` does) so `emitRenderFinished`
    // hands
    // them to `onRender` — registries that stamp per-render metadata (e.g. locale / font-scale in
    // the
    // strings product) must see this fetch's overrides, not null, or an override-bearing scroll
    // fetch
    // records its data products as if the default preview rendered.
    overrides?.let { hostIdToOverrides[hostId] = it }
    val target = renderTargetFor(previewId, overrides, mode, fetchedKind = params.kind)
    Thread(
        {
          // Submit goes through the same render thread as renderNow but on a worker so the
          // budget timer below is what bounds wall-clock — not the host's submit timeout.
          submitRerenderForFetch(hostId, target)
          val budgetMs = dataFetchRerenderBudgetMs.coerceAtLeast(1L)
          val outcome =
            try {
              future.get(budgetMs, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
              null
            } catch (t: Throwable) {
              RerenderOutcome.Failed(t.message ?: t.javaClass.simpleName)
            }
          when (outcome) {
            null -> {
              // Budget tripped. Don't cancel the render; just stop waiting. The watcher loop
              // will still fire `renderFinished`/`renderFailed` when the host completes the
              // render, and `dataFetchWaiters` is cleared at that point.
              sendErrorResponse(
                id = req.id,
                code = ERR_DATA_PRODUCT_BUDGET_EXCEEDED,
                message =
                  "data/fetch: re-render budget (${budgetMs}ms) exceeded for kind " +
                    "'${params.kind}'",
              )
            }
            is RerenderOutcome.Failed -> {
              sendErrorResponse(
                id = req.id,
                code = ERR_DATA_PRODUCT_FETCH_FAILED,
                message =
                  "data/fetch: re-render failed for kind '${params.kind}': ${outcome.message}",
              )
            }
            is RerenderOutcome.Ok -> {
              // Re-ask the registry. By this point the renderer has produced the artefact for
              // the requested mode, so a real producer should return `Ok` (or `FetchFailed` if
              // its projection step blew up). A second `RequiresRerender` is treated as a
              // producer bug — we don't recurse, we surface a fetch-failed so callers see it.
              val secondOutcome =
                try {
                  // Strip `force` for the re-ask: the re-render just wrote the artefact, so this
                  // fetch must read it (a still-forced fetch would re-trigger RequiresRerender,
                  // which
                  // the code below treats as a producer bug).
                  extensions
                    .publicDataProducts()
                    .fetch(params.previewId, params.kind, stripForce(params.params), params.inline)
                } catch (t: Throwable) {
                  DataProductRegistry.Outcome.FetchFailed(
                    "registry threw on post-rerender fetch: ${t.message ?: t.javaClass.simpleName}",
                  )
                }
              if (secondOutcome is DataProductRegistry.Outcome.RequiresRerender) {
                sendErrorResponse(
                  id = req.id,
                  code = ERR_DATA_PRODUCT_FETCH_FAILED,
                  message =
                    "data/fetch: producer requested a second re-render for kind " +
                      "'${params.kind}' after one already landed (mode='${secondOutcome.mode}')",
                )
              } else {
                sendDataFetchOutcome(req, params, secondOutcome)
              }
            }
          }
        },
        "compose-ai-daemon-data-fetch-$hostId",
      )
      .apply { isDaemon = true }
      .start()
  }

  /**
   * Submits the fetch-driven re-render onto the host. Mirrors [submitRenderAsync] but takes a
   * pre-encoded payload (with `mode=<mode>`) and routes failures into [renderResultsQueue] so the
   * watcher loop's existing `renderFailed` path handles them — and so the [dataFetchWaiters] future
   * is woken via [emitRenderFailed]'s completion call rather than by this thread.
   */
  private fun submitRerenderForFetch(hostId: Long, target: RenderTarget) {
    Thread(
        {
          try {
            val raw =
              host.submit(
                RenderRequest.Render(id = hostId, target = target),
                timeoutMs = renderTimeoutMs,
              )
            renderResultsQueue.put(raw)
          } catch (e: Throwable) {
            System.err.println(
              "compose-ai-daemon: data/fetch host.submit($hostId) failed: ${e.message}",
            )
            renderResultsQueue.put(RenderResultOrFailure.Failure(hostId, e))
          }
        },
        "compose-ai-daemon-data-fetch-submit-$hostId",
      )
      .apply { isDaemon = true }
      .start()
  }

  /**
   * Decodes a [PreviewOverrides] from a fetch's `params` bag ([DataFetchParams.PARAM_OVERRIDES]).
   */
  private fun decodeFetchOverrides(params: JsonElement?): PreviewOverrides? = runCatching {
    (params as? JsonObject)?.get(DataFetchParams.PARAM_OVERRIDES)?.let {
      json.decodeFromJsonElement(PreviewOverrides.serializer(), it)
    }
  }
    .getOrNull()

  /**
   * Returns [params] without the [DataFetchParams.PARAM_FORCE_RERENDER] key (other keys intact).
   */
  private fun stripForce(params: JsonElement?): JsonElement? =
    when (params) {
      is JsonObject ->
        if (DataFetchParams.PARAM_FORCE_RERENDER in params)
          JsonObject(params - DataFetchParams.PARAM_FORCE_RERENDER)
        else params
      else -> params
    }

  private fun sendDataFetchOutcome(
    req: JsonRpcRequest,
    params: DataFetchParams,
    outcome: DataProductRegistry.Outcome,
  ) {
    when (outcome) {
      is DataProductRegistry.Outcome.Ok ->
        sendResponse(req.id, encode(DataFetchResult.serializer(), outcome.result))
      DataProductRegistry.Outcome.Unknown ->
        sendErrorResponse(
          id = req.id,
          code = ERR_DATA_PRODUCT_UNKNOWN,
          message = "data/fetch: kind not advertised: ${params.kind}",
        )
      DataProductRegistry.Outcome.NotAvailable ->
        sendErrorResponse(
          id = req.id,
          code = ERR_DATA_PRODUCT_NOT_AVAILABLE,
          message = "data/fetch: preview '${params.previewId}' has no render available",
        )
      is DataProductRegistry.Outcome.FetchFailed ->
        sendErrorResponse(
          id = req.id,
          code = ERR_DATA_PRODUCT_FETCH_FAILED,
          message = "data/fetch: ${outcome.message}",
        )
      DataProductRegistry.Outcome.BudgetExceeded ->
        sendErrorResponse(
          id = req.id,
          code = ERR_DATA_PRODUCT_BUDGET_EXCEEDED,
          message = "data/fetch: re-render budget exceeded for kind '${params.kind}'",
        )
      is DataProductRegistry.Outcome.RequiresRerender ->
        // Should never reach here — the dispatch layer handles this branch upstream. Surface
        // as fetch-failed if it does so the caller sees a clean error rather than a hang.
        sendErrorResponse(
          id = req.id,
          code = ERR_DATA_PRODUCT_FETCH_FAILED,
          message =
            "data/fetch: registry returned RequiresRerender(${outcome.mode}) outside the " +
              "re-render dispatch path for kind '${params.kind}'",
        )
    }
  }

  /**
   * Handles `data/subscribe` (when [subscribe] is true) and `data/unsubscribe` (false) — they share
   * the same params shape, so the dispatch path is folded together. Idempotent on both sides:
   * re-subscribing returns ok, unsubscribing a kind that was never subscribed also returns ok.
   * Validates the kind against the registry on subscribe so unattachable / unknown kinds fail fast.
   */
  private fun handleDataSubscribe(req: JsonRpcRequest, subscribe: Boolean) {
    val method = if (subscribe) "data/subscribe" else "data/unsubscribe"
    val params =
      try {
        decodeParams(req.params, DataSubscribeParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid $method params: ${e.message}",
        )
        return
      }
    if (subscribe) {
      val capability =
        extensions.publicDataProductCapabilities().firstOrNull { it.kind == params.kind }
      if (capability == null || !capability.attachable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_DATA_PRODUCT_UNKNOWN,
          message =
            if (capability == null) "$method: kind not advertised: ${params.kind}"
            else "$method: kind '${params.kind}' is not attachable",
        )
        return
      }
      subscriptions.subscribe(params.previewId, params.kind)
      // Notify producers AFTER bookkeeping so a producer that throws during onSubscribe still
      // leaves the dispatcher state consistent with the client's view (a subsequent unsubscribe
      // will clear it). Re-subscribes pass the latest `params` through verbatim — producers that
      // care about reset-on-re-subscribe handle that themselves.
      extensions.publicDataProducts().onSubscribe(params.previewId, params.kind, params.params)
    } else {
      // Only dispatch onUnsubscribe when there was actually a live subscription — spurious
      // tear-down notifications invite producers to log "no such subscription" warnings.
      val existed = subscriptions.unsubscribe(params.previewId, params.kind)
      if (existed) extensions.publicDataProducts().onUnsubscribe(params.previewId, params.kind)
    }
    sendResponse(req.id, encode(DataSubscribeResult.serializer(), DataSubscribeResult.OK))
  }

  /**
   * Per the design doc — subscriptions are sticky-while-visible only. When the client sends a fresh
   * `setVisible` set, drop subscription state for previews that fell out of it. The UI is invited
   * to re-subscribe when the preview returns to view rather than the daemon retaining state for
   * unseen cards.
   *
   * Notifies the registry via [DataProductRegistry.onUnsubscribe] for every dropped pair so
   * producers with per-subscription state (`compose/recomposition`'s delta counters, etc.) can tear
   * down even when the client doesn't send an explicit `data/unsubscribe`.
   */
  private fun pruneSubscriptionsToVisible(visible: Set<String>) {
    for ((id, kind) in subscriptions.retainVisible(visible)) {
      extensions.publicDataProducts().onUnsubscribe(id, kind)
    }
  }

  // --------------------------------------------------------------------------
  // extensions/{list,enable,disable} — see PROTOCOL.md § 3a.
  //
  // The daemon registers every Extension at startup but leaves them inactive. Clients call
  // `extensions/enable` to opt in to specific contributions; the response contains the new public
  // capability snapshot so the client doesn't need a follow-up `list`. Dependencies pulled in
  // transitively are reported in `pulledIn` but their kinds/descriptors do not appear in any
  // public surface — they only flow through their depending extension.
  // --------------------------------------------------------------------------

  private fun handleExtensionsList(req: JsonRpcRequest) {
    val result =
      ExtensionsListResult(
        extensions =
          extensions.infoList().map { info ->
            ExtensionInfoDto(
              id = info.id,
              displayName = info.displayName,
              dependencies = info.dependencies,
              publiclyEnabled = info.publiclyEnabled,
              active = info.active,
              dataProductKinds = info.dataProductKinds,
              dataExtensionIds = info.dataExtensionIds,
              previewExtensionIds = info.previewExtensionIds,
            )
          },
      )
    sendResponse(req.id, encode(ExtensionsListResult.serializer(), result))
  }

  private fun handleExtensionsEnable(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(req.params, ExtensionsEnableParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid extensions/enable params: ${e.message}",
        )
        return
      }
    val outcome = extensions.enable(params.ids)
    val result =
      ExtensionsEnableResult.Builder()
        .also {
          it.newlyEnabled = outcome.newlyEnabled
          it.pulledIn = outcome.pulledIn
          it.alreadyEnabled = outcome.alreadyEnabled
          it.unknown = outcome.unknown
          it.dataProducts = extensions.publicDataProductCapabilities()
          it.dataExtensions = extensions.publicDataExtensionDescriptors()
          it.previewExtensions = extensions.publicPreviewExtensionDescriptors()
        }
        .build()
    sendResponse(req.id, encode(ExtensionsEnableResult.serializer(), result))
  }

  private fun handleExtensionsDisable(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(req.params, ExtensionsDisableParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid extensions/disable params: ${e.message}",
        )
        return
      }
    // Drop subscriptions for kinds whose owning extension is being disabled — the producer side
    // would otherwise leak per-subscription state and a future re-enable would inherit it.
    val priorPublic = extensions.publicDataProductCapabilities().map { it.kind }.toSet()
    val outcome = extensions.disable(params.ids)
    val nowPublic = extensions.publicDataProductCapabilities().map { it.kind }.toSet()
    val droppedKinds = priorPublic - nowPublic
    // We can't dispatch onUnsubscribe through `publicDataProducts()` here because the kind is no
    // longer public. Reach through the active set instead so the producer still tears down its
    // per-subscription state.
    for ((previewId, kind) in subscriptions.removeKinds(droppedKinds)) {
      extensions.activeDataProducts().onUnsubscribe(previewId, kind)
    }
    val result =
      ExtensionsDisableResult(
        disabled = outcome.disabled,
        deactivated = outcome.deactivated,
        stillActiveAsDependency = outcome.stillActiveAsDependency,
        notEnabled = outcome.notEnabled,
        unknown = outcome.unknown,
        dataProducts = extensions.publicDataProductCapabilities(),
        dataExtensions = extensions.publicDataExtensionDescriptors(),
        previewExtensions = extensions.publicPreviewExtensionDescriptors(),
      )
    sendResponse(req.id, encode(ExtensionsDisableResult.serializer(), result))
  }

  // --------------------------------------------------------------------------
  // Interactive (live-stream) mode — docs/daemon/INTERACTIVE.md § 8.
  //
  // Multi-target on the wire: the server keeps a `streamId → (previewId, streamId)` map and
  // each `interactive/start` registers a fresh slot. Concurrent streams targeting different
  // (or even the same) preview ids coexist; inputs route by `frameStreamId` so a stop on
  // one stream leaves the others untouched. Inputs are fire-and-forget — we synthesise an
  // internal `renderNow` against the target preview so the client gets a fresh
  // `renderFinished` (subject to the byte-identical dedup applied in [emitRenderFinished]).
  // --------------------------------------------------------------------------

  private fun handleInteractiveStart(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(
          req.params,
          ee.schimke.composeai.daemon.protocol.InteractiveStartParams.serializer(),
        )
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid interactive/start params: ${e.message}",
        )
        return
      }
    if (params.previewId.isBlank()) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "interactive/start: previewId is blank",
      )
      return
    }
    val streamId = "stream-${nextStreamIdCounter.getAndIncrement()}"
    // v2 — try to allocate a held InteractiveSession. Hosts that don't support interactive mode
    // (FakeHost, the v1-era hosts that haven't overridden the default) throw
    // UnsupportedOperationException, which we silently catch and fall through to the v1 dispatch
    // path. We do NOT propagate that failure to the wire as MethodNotFound: the v1 contract is
    // "interactive/start always succeeds and returns a streamId; inputs route through whatever
    // path the host supports". A v2-aware client gets the held-state semantics; a v1 client
    // doesn't notice the difference. See INTERACTIVE.md § 9 for the rollout rationale.
    var fallbackReason: String? = null
    val session: InteractiveSession? =
      try {
        val classLoader =
          host.userClassloaderHolder?.currentChildLoader()
            ?: this::class.java.classLoader
            ?: ClassLoader.getSystemClassLoader()
        host.acquireInteractiveSession(
          previewId = params.previewId,
          classLoader = classLoader,
          inspectionMode = params.inspectionMode,
          onSessionClosed = { cleanupClosedInteractiveSession(streamId) },
          overrides = params.overrides,
        )
      } catch (t: UnsupportedOperationException) {
        fallbackReason = "${describeThrowable(t)}"
        null
      } catch (t: Throwable) {
        val reason = "${describeThrowable(t)}"
        if (host.supportsInteractive) {
          sendErrorResponse(
            id = req.id,
            code = ERR_INTERNAL,
            message =
              "interactive/start: host advertises held sessions but failed to acquire one for " +
                "previewId='${params.previewId}': $reason",
          )
          return
        }
        // Host overrode the method but failed to allocate (e.g. preview class not found, scene
        // setup threw). Surface as a log notification — the wire-level start still succeeds with
        // the v1 fall-back path so the client gets a usable streamId.
        System.err.println(
          "compose-ai-daemon: interactive/start: acquireInteractiveSession failed for " +
            "previewId='${params.previewId}': $reason; falling back to v1 dispatch",
        )
        fallbackReason = reason
        null
      }
    if (session == null && host.supportsInteractive) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INTERNAL,
        message =
          "interactive/start: host advertises held sessions but did not acquire one for " +
            "previewId='${params.previewId}': ${fallbackReason ?: "unknown reason"}",
      )
      return
    }
    interactiveTargets[streamId] =
      InteractiveTarget(previewId = params.previewId, frameStreamId = streamId)
    // Wipe any cached hash for this preview so the first interactive frame always paints.
    // Without this a `start` after a previous identical render would suppress the bootstrap
    // frame and the client's LIVE chip would have nothing to paint until the user clicks.
    // Per-preview wipe (not per-stream): two streams targeting the same preview both want a
    // fresh first frame, and the dedup state is shared by design.
    lastFrameHashes.remove(params.previewId)
    // …and the idle run with it, so a fresh stream opens at the base cadence rather than inheriting
    // the backoff a previous viewer of this preview left behind.
    interactiveIdleRun.remove(params.previewId)
    if (session != null) {
      interactiveSessions[streamId] = session
      startInteractiveFrameLoop(streamId, params.previewId, session)
    }
    sendResponse(
      req.id,
      encode(
        ee.schimke.composeai.daemon.protocol.InteractiveStartResult.serializer(),
        ee.schimke.composeai.daemon.protocol.InteractiveStartResult(
          frameStreamId = streamId,
          heldSession = session != null,
          fallbackReason = fallbackReason,
        ),
      ),
    )
  }

  // --------------------------------------------------------------------------
  // Live-frame streaming — `stream/start` / `stream/stop` / `stream/visibility`.
  // See docs/daemon/STREAMING.md and [FrameStreamRegistry].
  //
  // `stream/start` opens a held interactive session (same path `interactive/start` uses), then
  // registers a frame-stream subscriber. From there, every `renderFinished` for the target
  // preview also pushes a `streamFrame` notification carrying the frame bytes inline. The
  // stream surface is layered on top of the existing held-session surface so a client can
  // mix `interactive/input` with `stream/*` cleanly — inputs route by `frameStreamId` against
  // either map.
  // --------------------------------------------------------------------------

  // --------------------------------------------------------------------------
  // XR render service — `xr/start` (request) / `xr/updatePanels` + `xr/stop`
  // (notifications). Fronts the native `xr-composite --serve` via [xrSessions].
  // Frames flow out as `streamFrame` notifications, same wire shape as the
  // interactive/stream surfaces. See the "XR render service" section in
  // `protocol/Messages.kt` for the protocol shape.
  // --------------------------------------------------------------------------

  private fun handleXrStart(req: JsonRpcRequest) {
    val manager = xrSessions
    if (manager == null) {
      sendErrorResponse(
        id = req.id,
        code = ERR_METHOD_NOT_FOUND,
        message = "xr/start: XR rendering is not available on this daemon",
      )
      return
    }
    val params =
      try {
        decodeParams(req.params, XrStartParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(req.id, ERR_INVALID_PARAMS, "invalid xr/start params: ${e.message}")
        return
      }
    val streamId = streamRegistry.mintStreamId()
    // Register with the frame-stream registry so XR frames get the same visibility / fps / dedup
    // gating as `stream/start` (driven by `stream/visibility` + maxFps), keyed by this stream id.
    val codec = streamRegistry.negotiateCodec(params.codec)
    streamRegistry.register(
      frameStreamId = streamId,
      previewId = params.previewId,
      codec = codec,
      maxFps = params.maxFps,
    )
    val frame =
      try {
        manager.open(
          streamId,
          params.scene,
          params.sceneDir,
          params.environment,
          params.width,
          params.height,
        )
      } catch (t: Throwable) {
        streamRegistry.unregister(streamId)
        sendErrorResponse(
          req.id,
          ERR_INTERNAL,
          "xr/start: render failed: ${describeThrowable(t)}",
        )
        return
      }
    if (frame == null) {
      streamRegistry.unregister(streamId)
      sendErrorResponse(req.id, ERR_INTERNAL, "xr/start: native XR server unavailable")
      return
    }
    sendResponse(
      req.id,
      encode(
        XrStartResult.serializer(),
        XrStartResult(frameStreamId = streamId, codec = codec, available = true),
      ),
    )
    emitXrFrame(streamId, frame)
  }

  private fun handleXrUpdatePanels(params: XrUpdatePanelsParams) {
    val manager = xrSessions ?: return
    val frame =
      try {
        // `isOpen` is inside the guard, not before it. Unlike the other two port calls fixed
        // alongside this one there is no observable difference — `xr/updatePanels` is a
        // notification, so a throw is absorbed by the outer dispatch and the read loop continues
        // either way, and a test asserting otherwise passes with the guard removed. It is here so
        // every call through the port is guarded uniformly, rather than leaving the next reader to
        // re-derive which ones happen to be safe.
        if (!manager.isOpen(params.frameStreamId)) return
        manager.updatePanels(params.frameStreamId, params.panels)
      } catch (t: Throwable) {
        System.err.println(
          "compose-ai-daemon: xr/updatePanels failed for ${params.frameStreamId}: " +
            "${describeThrowable(t)}",
        )
        return
      }
    emitXrFrame(params.frameStreamId, frame)
  }

  private fun handleXrStructure(req: JsonRpcRequest) {
    val manager = xrSessions
    if (manager == null) {
      sendErrorResponse(
        id = req.id,
        code = ERR_METHOD_NOT_FOUND,
        message = "xr/structure: XR rendering is not available on this daemon",
      )
      return
    }
    val params =
      try {
        decodeParams(req.params, XrStructureParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(req.id, ERR_INVALID_PARAMS, "invalid xr/structure params: ${e.message}")
        return
      }
    val structure =
      try {
        manager.structure(params.frameStreamId)
      } catch (t: Throwable) {
        // A request, so silence is the worst outcome: the outer dispatch would log and continue,
        // leaving this id unanswered until the client's own timeout. Answer it.
        sendErrorResponse(
          req.id,
          ERR_INTERNAL,
          "xr/structure failed: ${describeThrowable(t)}",
        )
        return
      }
    if (structure == null) {
      sendErrorResponse(
        req.id,
        ERR_INVALID_PARAMS,
        "xr/structure: no session open for ${params.frameStreamId}",
      )
      return
    }
    sendResponse(
      req.id,
      encode(
        XrStructureResult.serializer(),
        XrStructureResult(frameStreamId = params.frameStreamId, structure = structure),
      ),
    )
  }

  private fun handleXrStop(params: XrStopParams) {
    // Emit a final marker (mirrors stream/stop) so the client releases decoder state, drop the
    // registry state, then tear down the native session.
    val finalFrame = streamRegistry.finalFrameOnStop(params.frameStreamId)
    streamRegistry.unregister(params.frameStreamId)
    try {
      xrSessions?.close(params.frameStreamId)
    } catch (t: Throwable) {
      // Guarded so the final marker below still goes out. Without this a renderer that failed to
      // drop the session would also cost the client its `final=true` frame, and with it the
      // decoder state this method exists to release.
      System.err.println(
        "compose-ai-daemon: xr/stop close failed for ${params.frameStreamId}: " +
          "${describeThrowable(t)}; continuing",
      )
    }
    if (finalFrame != null) {
      sendNotification("streamFrame", encode(StreamFrameParams.serializer(), finalFrame))
    }
  }

  /**
   * Route one XR [frame] through the frame-stream registry (visibility / fps / dedup gating) and,
   * if it survives the gate, send it as a `streamFrame` notification. The native server already
   * base64-encodes the PNG, so the registry forwards the payload as-is.
   */
  private fun emitXrFrame(frameStreamId: String, frame: XrFrame) {
    val params =
      streamRegistry.consumeForStream(frameStreamId, frame.dataBase64, frame.width, frame.height)
        ?: return
    sendNotification("streamFrame", encode(StreamFrameParams.serializer(), params))
  }

  private fun handleStreamStart(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(req.params, StreamStartParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid stream/start params: ${e.message}",
        )
        return
      }
    if (params.previewId.isBlank()) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "stream/start: previewId is blank",
      )
      return
    }
    // Bound to a local rather than smart cast: `maxFps` is a public property of a class in
    // `:daemon-protocol` now, and Kotlin does not smart cast across a module boundary — the other
    // module is free to turn it into a custom getter without recompiling this one.
    val maxFps = params.maxFps
    if (maxFps != null && maxFps <= 0) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "stream/start: maxFps must be positive when set, got $maxFps",
      )
      return
    }
    val streamId = streamRegistry.mintStreamId()
    var fallbackReason: String? = null
    val session: InteractiveSession? =
      try {
        val classLoader =
          host.userClassloaderHolder?.currentChildLoader()
            ?: this::class.java.classLoader
            ?: ClassLoader.getSystemClassLoader()
        host.acquireInteractiveSession(
          previewId = params.previewId,
          classLoader = classLoader,
          inspectionMode = params.inspectionMode,
          onSessionClosed = { cleanupClosedInteractiveSession(streamId) },
          overrides = params.overrides,
        )
      } catch (t: UnsupportedOperationException) {
        fallbackReason = "${describeThrowable(t)}"
        null
      } catch (t: Throwable) {
        // Same policy as interactive/start: if the host claims to support held sessions but
        // failed, surface as an internal error. Otherwise fall back to v1 stateless renders.
        if (host.supportsInteractive) {
          sendErrorResponse(
            id = req.id,
            code = ERR_INTERNAL,
            message =
              "stream/start: host advertises held sessions but failed to acquire one for " +
                "previewId='${params.previewId}': ${describeThrowable(t)}",
          )
          return
        }
        fallbackReason = "${describeThrowable(t)}"
        null
      }
    // A carried Remote Compose document (`overrides.remoteCompose.documentBase64`) is only ever
    // drawn by a held session: the v1 fallback re-renders the preview id with no overrides, which
    // would stream the preview's own content (a borrowed catalog daemon's) — or nothing at all on a
    // daemon whose preview class does not exist — under a stream the caller opened for its bytes.
    // Refuse instead, so the caller keeps whatever lane it had.
    if (session == null && params.overrides?.remoteCompose?.documentBase64 != null) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INTERNAL,
        message =
          "stream/start: a carried overrides.remoteCompose.documentBase64 needs a held session, " +
            "and none was acquired for previewId='${params.previewId}': " +
            (fallbackReason ?: "unknown reason"),
      )
      return
    }
    val codec = streamRegistry.negotiateCodec(params.codec)
    streamRegistry.register(
      frameStreamId = streamId,
      previewId = params.previewId,
      codec = codec,
      maxFps = params.maxFps,
    )
    // Always register in `interactiveTargets` so `interactive/input` notifications carrying this
    // streamId route to the right preview — the v1 fallback path (no held session) still needs
    // the target entry to know which preview to re-render. The session map and frame-loop are
    // only populated when v2 actually allocated a held session.
    interactiveTargets[streamId] =
      InteractiveTarget(previewId = params.previewId, frameStreamId = streamId)
    if (session != null) {
      streamSessions[streamId] = session
      interactiveSessions[streamId] = session
      startInteractiveFrameLoop(streamId, params.previewId, session)
    }
    // Wipe the per-preview dedup hash so the first stream frame always carries pixels (and is
    // marked as a keyframe by the registry). Mirrors the same wipe `interactive/start` does at
    // line 1910 — without it, a stream that re-attaches to an already-rendered preview would
    // see an `unchanged` heartbeat as its first frame.
    lastFrameHashes.remove(params.previewId)
    // …and the idle run with it, so a fresh stream opens at the base cadence rather than inheriting
    // the backoff a previous viewer of this preview left behind.
    interactiveIdleRun.remove(params.previewId)
    sendResponse(
      req.id,
      encode(
        StreamStartResult.serializer(),
        StreamStartResult(
          frameStreamId = streamId,
          codec = codec,
          heldSession = session != null,
          fallbackReason = fallbackReason,
        ),
      ),
    )
  }

  private fun handleStreamStop(params: ee.schimke.composeai.daemon.protocol.StreamStopParams) {
    // Idempotent — a stop on an unknown stream id is a no-op. Match interactive/stop semantics
    // so a client racing visibility/stop sees the same shape across surfaces.
    val finalFrame = streamRegistry.finalFrameOnStop(params.frameStreamId)
    streamRegistry.unregister(params.frameStreamId)
    // Always drop the routing entry — `handleStreamStart` populates `interactiveTargets`
    // unconditionally (so the v1 fallback path can route inputs), so leaving it in place
    // when no held session was acquired leaks the routing entry across start/stop cycles
    // and lets stale `interactive/input` notifications keep triggering fallback renders.
    // See PR #847 reviewer P2.
    interactiveTargets.remove(params.frameStreamId)
    val session = streamSessions.remove(params.frameStreamId)
    if (session != null) {
      // The session was also registered in `interactiveSessions` so input dispatch went
      // through the held-session path. Tear those down too, mirroring `interactive/stop`'s
      // teardown order so a stream/stop is wire-equivalent to an interactive/stop on the
      // same id.
      stopInteractiveFrameLoop(params.frameStreamId)
      interactiveSessions.remove(params.frameStreamId)
      try {
        session.close()
      } catch (t: Throwable) {
        System.err.println(
          "compose-ai-daemon: stream/stop: session.close() threw " +
            "(${describeThrowable(t)}); continuing",
        )
      }
    }
    if (finalFrame != null) {
      sendNotification("streamFrame", encode(StreamFrameParams.serializer(), finalFrame))
    }
  }

  private fun handleStreamVisibility(
    params: ee.schimke.composeai.daemon.protocol.StreamVisibilityParams,
  ) {
    val resumed =
      streamRegistry.setVisibility(
        frameStreamId = params.frameStreamId,
        visible = params.visible,
        fps = params.fps,
      )
    if (resumed) {
      // Coming back into view is exactly as much a "this preview is no longer resting" signal as an
      // input is, so treat it like one: clear the idle backoff and wake the parked loop. Without
      // the
      // wake, a tab restored during a throttled 1 fps wait (or an idle wait that had backed off to
      // seconds) would keep showing the pre-hide picture until that wait elapsed — the keyframe the
      // registry flags on resume can only be emitted by a render that has actually happened.
      interactiveTargets[params.frameStreamId]?.previewId?.let(interactiveIdleRun::remove)
      interactiveFrameWakes[params.frameStreamId]?.offer(Unit)
    }
  }

  private fun handleInteractiveStop(
    params: ee.schimke.composeai.daemon.protocol.InteractiveStopParams,
  ) {
    // Idempotent on stale or unknown stream ids per INTERACTIVE.md § 8 — `remove` is a no-op
    // when the key isn't present, which is exactly the contract we want.
    interactiveTargets.remove(params.frameStreamId)
    stopInteractiveFrameLoop(params.frameStreamId)
    // Release any held v2 session. close() is idempotent; failures from a host's session
    // teardown shouldn't propagate to the wire (the stop notification is fire-and-forget).
    interactiveSessions.remove(params.frameStreamId)?.let { session ->
      try {
        session.close()
      } catch (t: Throwable) {
        System.err.println(
          "compose-ai-daemon: interactive/stop: session.close() threw " +
            "(${describeThrowable(t)}); continuing",
        )
      }
    }
  }

  private fun startInteractiveFrameLoop(
    streamId: String,
    previewId: String,
    session: InteractiveSession,
  ) {
    if (interactiveFrameIntervalMs <= 0L) return
    stopInteractiveFrameLoop(streamId)
    val wake = ArrayBlockingQueue<Unit>(1)
    interactiveFrameWakes[streamId] = wake
    val thread =
      Thread(
        {
          while (
            running.get() &&
              !shutdownRequested.get() &&
              interactiveTargets.containsKey(streamId) &&
              interactiveSessions[streamId] === session &&
              !session.isClosed
          ) {
            requestInteractiveRender(streamId, previewId, session)
            try {
              // Park on the wake channel rather than sleeping flat, so an input that starts a
              // burst is not stuck behind the idle interval it arrived in the middle of. A token
              // means "the cadence may have changed"; the loop re-reads it on the next pass.
              wake.poll(interactiveFrameCadenceMs(streamId), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
              Thread.currentThread().interrupt()
              return@Thread
            }
          }
        },
        "compose-ai-daemon-interactive-live-$streamId",
      )
    thread.isDaemon = true
    interactiveFrameLoops[streamId] = thread
    thread.start()
  }

  private fun stopInteractiveFrameLoop(streamId: String) {
    interactiveFrameLoops.remove(streamId)?.interrupt()
    interactiveFrameWakes.remove(streamId)
    interactiveBurstUntilMs.remove(streamId)
  }

  /**
   * How long the frame loop for [streamId] should wait before its next render — the burst cadence
   * while an input is still settling, then the idle cadence, then progressively slower while
   * nothing on the preview is moving, and never faster than the stream's own emit gate. See
   * [interactiveBurstUntilMs], [interactiveIdleRun] and [FrameStreamRegistry.emitMinIntervalMs].
   *
   * The emit floor is what makes `stream/visibility` worth sending. The registry has always gated
   * *emission* on visibility, but a loop rendering four times a second into that gate pays the full
   * cost of every dropped frame — a Robolectric capture per tick for a tab nobody is looking at.
   * Reading the same number here turns the throttle into one on the work itself: a hidden stream
   * renders at its throttled fps (1 fps by convention) instead of at the interactive cadence. The
   * `maxFps` cap rides along for free, since rendering faster than a stream can emit is waste on
   * exactly the same grounds.
   *
   * Only streams the registry knows about are floored, so an `interactive/start` session — which
   * has no frame stream and therefore no emit gate — keeps the cadence it had.
   */
  internal fun interactiveFrameCadenceMs(streamId: String): Long =
    maxOf(interactiveRenderCadenceMs(streamId), streamRegistry.emitMinIntervalMs(streamId))

  /** [interactiveFrameCadenceMs] without the emit floor: the burst / idle cadence on its own. */
  private fun interactiveRenderCadenceMs(streamId: String): Long {
    val until = interactiveBurstUntilMs[streamId]
    if (until != null) {
      if (System.currentTimeMillis() < until) {
        return minOf(interactiveBurstIntervalMs, interactiveFrameIntervalMs)
      }
      // Expired: drop the entry so the map does not accumulate one per stream that ever saw input.
      interactiveBurstUntilMs.remove(streamId, until)
    }
    return interactiveIdleCadenceMs(interactiveTargets[streamId]?.previewId)
  }

  /**
   * The idle cadence for [previewId] — [interactiveFrameIntervalMs], doubling for every further
   * byte-identical frame past [interactiveQuiescentAfter], capped at
   * [interactiveIdleMaxIntervalMs].
   *
   * A held session that nobody is touching still has to be *polled*: nothing tells the daemon that
   * an animation has started, so the only way to find out is to render and compare. That is why the
   * loop cannot simply stop. But polling a resting preview four times a second, for as long as its
   * socket stays open, is most of what a live viewer costs on a public server — and because every
   * render refreshes the held session's `lastUsedAtMs`, it also meant the idle lease could never
   * reclaim the sandbox from a viewer who had wandered off. An idle viewer now settles to roughly
   * one render every two seconds instead of four a second.
   *
   * The quiescence signal is free: the daemon already SHA-256s every frame for
   * `renderFinished.unchanged`, and [interactiveIdleRun] counts the run length off that same
   * comparison. Nothing here delays a *response* — an input calls [startInteractiveBurst], which
   * clears the run and wakes the parked loop, so a click during a two-second idle wait is answered
   * at the burst cadence rather than waiting it out.
   *
   * [interactiveQuiescentAfter] frames of grace before backing off at all, because one unchanged
   * frame is ordinary inside an animation — a tween's flat leading edge, a `delay()` that has not
   * elapsed — and reacting to a single one would stutter the cadence for the rest of the motion.
   */
  internal fun interactiveIdleCadenceMs(previewId: String?): Long {
    if (interactiveFrameIntervalMs <= 0L) return interactiveFrameIntervalMs
    val run = previewId?.let { interactiveIdleRun[it] } ?: 0
    if (run < interactiveQuiescentAfter) return interactiveFrameIntervalMs
    // Double per quiescent frame past the grace window. The shift is bounded well below Long
    // overflow by the coerce, which the cap below would enforce anyway.
    val steps = (run - interactiveQuiescentAfter + 1).coerceAtMost(16)
    return (interactiveFrameIntervalMs shl steps).coerceAtMost(interactiveIdleMaxIntervalMs)
  }

  /**
   * Run [streamId]'s frame loop at the burst cadence for the next [interactiveBurstMs], and wake it
   * if it is parked. Called for every input that reaches a held session: the frame the input's own
   * render paints is the one at t≈0, which for press feedback is the frame *before* anything is
   * visible, so the animation only reaches the client if the frames after it are sampled too.
   */
  private fun startInteractiveBurst(streamId: String) {
    // Whatever the burst does, an input is the one reliable signal that this preview is no longer
    // resting — so clear the idle run first, unconditionally.
    interactiveTargets[streamId]?.previewId?.let(interactiveIdleRun::remove)
    if (interactiveFrameIntervalMs <= 0L || interactiveBurstMs <= 0L) return
    interactiveBurstUntilMs[streamId] = System.currentTimeMillis() + interactiveBurstMs
    interactiveFrameWakes[streamId]?.offer(Unit)
  }

  /**
   * Tear down server-side state for the held session attached to [streamId] when it has closed,
   * while leaving the wire-level [streamId] valid so subsequent `interactive/input` notifications
   * from a client that hasn't noticed the close yet route through the v1 stateless dispatch path
   * (and produce a render) rather than dispatching into a dead session and getting silently
   * dropped. Called from the `onSessionClosed` hook the server passes into
   * [RenderHost.acquireInteractiveSession] — fires from whatever thread the host's session ran its
   * close on (typically the watchdog's scheduled-executor thread for an idle-lease auto-close, the
   * JSON-RPC read thread for explicit `interactive/stop`, or the JVM shutdown thread for
   * `cleanShutdown`).
   *
   * Critically does NOT touch [interactiveTargets]: that map is what [handleInteractiveInput]'s
   * lookup keys against to decide between v2 (held session) and v1 (stateless) paths. Keeping the
   * entry means a post-auto-close click still produces pixels. The matching wire entry is finally
   * cleared by [handleInteractiveStop] (when the client eventually hits stop) or by
   * [cleanShutdown].
   *
   * Idempotent against concurrent / repeat close paths: every map operation is a `remove` on a
   * `ConcurrentHashMap`, every registry call is documented as no-op-when-absent, and
   * [stopInteractiveFrameLoop] interrupts at most one running thread. Safe to call from the
   * server-internal handlers (`handleInteractiveStop`, `handleStreamStop`) AFTER they've already
   * removed their entries — the second pass is a no-op. Without this proactive sweep the watchdog
   * auto-close path on Android (idleLeaseMs default 5 min) would leave
   * `interactiveSessions[streamId]` pointing at a dead session until the next render or input tried
   * to use it; the live-frame loop's reactive sweep in [submitInteractiveRenderAsync] eventually
   * catches it but only after one final failed render-then-cleanup round-trip per stream — and
   * during that window any user click is dispatched into the dead session and lost.
   */
  private fun cleanupClosedInteractiveSession(streamId: String) {
    interactiveSessions.remove(streamId)
    pendingInteractiveInputs.remove(streamId)
    pendingLottieScrub.remove(streamId)
    interactiveRenderInFlight.remove(streamId)
    streamSessions.remove(streamId)
    streamRegistry.unregister(streamId)
    stopInteractiveFrameLoop(streamId)
  }

  private fun requestInteractiveRender(
    streamId: String,
    previewId: String,
    session: InteractiveSession,
  ) {
    if (interactiveRenderInFlight.putIfAbsent(streamId, true) == null) {
      submitInteractiveRenderAsync(streamId, previewId, session)
    }
  }

  /**
   * `interactive/setRemoteCompose` — push a panel-side edit (profile selection or named-value
   * change) into the held `RemoteComposeController` so the next composition pass paints the updated
   * remote document without a fresh `renderNow`. Looks up the session by frameStreamId, forwards to
   * [InteractiveSession.dispatchRemoteComposeChange], and falls back silently when the host doesn't
   * carry the binding (defaults to `false`, which the VS Code panel reads as "I should retry
   * through `renderNow.overrides.remoteCompose`"). The fallback is implicit — we don't emit an
   * error to the client because the client's renderNow path is the canonical source of truth and
   * was already wired before this notification was added.
   */
  private fun handleInteractiveSetRemoteCompose(
    params: ee.schimke.composeai.daemon.protocol.InteractiveSetRemoteComposeParams,
  ) {
    if (classpathDirtyEmitted.get() || shutdownRequested.get()) return
    val session = interactiveSessions[params.frameStreamId] ?: return
    try {
      if (session.dispatchRemoteComposeChange(params.change)) {
        interactiveTargets[params.frameStreamId]?.let { target ->
          requestInteractiveRender(params.frameStreamId, target.previewId, session)
        }
      }
    } catch (e: Throwable) {
      System.err.println(
        "compose-ai-daemon: interactive/setRemoteCompose dispatch failed: ${e.message}",
      )
      e.printStackTrace(System.err)
    }
  }

  /**
   * `interactive/setLottie` — scrub the held Lottie scene's timeline in place. Records the latest
   * progress for the stream (coalescing rapid drag ticks to the most recent) and requests a render
   * through the held session; [submitInteractiveRenderAsync] dispatches the pending scrub into the
   * session via [InteractiveSession.dispatchLottieProgress] right before painting. No held session
   * for this stream → drop silently (the panel's `renderNow.overrides.lottie.progress` fallback is
   * the canonical path, as with `interactive/setRemoteCompose`).
   */
  private fun handleInteractiveSetLottie(
    params: ee.schimke.composeai.daemon.protocol.InteractiveSetLottieParams,
  ) {
    if (classpathDirtyEmitted.get() || shutdownRequested.get()) return
    val target = interactiveTargets[params.frameStreamId] ?: return
    val session = interactiveSessions[params.frameStreamId] ?: return
    pendingLottieScrub[params.frameStreamId] = params.progress
    requestInteractiveRender(params.frameStreamId, target.previewId, session)
  }

  private fun handleInteractiveInput(
    params: ee.schimke.composeai.daemon.protocol.InteractiveInputParams,
  ) {
    val target =
      interactiveTargets[params.frameStreamId]
        ?: return // Stale or unknown stream id (never started, already stopped, or typo'd
    // by a programmatic client). Drop silently — resending after stop is a documented
    // client-allowed pattern.
    if (classpathDirtyEmitted.get() || shutdownRequested.get()) {
      return
    }
    val session = interactiveSessions[params.frameStreamId]
    if (session != null) {
      // v2 dispatch path — feed the input into the held composition, render the next frame
      // through the same session. Coalesce: if a render for this stream is already in flight,
      // queue the input rather than spawning another render — the in-flight worker drains the
      // queue and dispatches everything as a batch before its render. See § 9.6 of the design.
      pendingInteractiveInputs
        .computeIfAbsent(params.frameStreamId) { java.util.concurrent.ConcurrentLinkedQueue() }
        .add(params)
      // Try to claim the in-flight slot. Whoever wins owns the render thread; whoever loses
      // already had their input queued and the winner will dispatch it.
      requestInteractiveRender(params.frameStreamId, target.previewId, session)
      // That render paints the frame at t≈0. Press feedback has not drawn anything yet at t≈0 and
      // is over before the idle cadence's next frame, so keep sampling for a moment.
      startInteractiveBurst(params.frameStreamId)
      return
    }
    // v1 fallback: each input enqueues a fresh stateless render of the target preview. The
    // render body composes from scratch each time (LocalInspectionMode = true), so clicks
    // don't yet mutate composition state on hosts without a session — but the wire shape
    // round-trip + frame dedup still work end-to-end.
    val hostId = RenderHost.nextRequestId()
    hostIdToPreviewId[hostId] = target.previewId
    acceptedAtMs[hostId] = System.currentTimeMillis()
    inFlightRenders.add(hostId)
    submitRenderAsync(hostId)
  }

  /**
   * v2 — drain pending interactive inputs for [streamId], dispatch the batch into [session], and
   * render once. Owns the in-flight slot for [streamId] until the render completes; on completion,
   * checks the queue and re-claims if more inputs arrived during the render. Mirrors
   * [submitRenderAsync] structurally — fresh worker thread, no read-loop blocking, results onto
   * [renderResultsQueue] for the existing watcher pipeline.
   *
   * Failures during dispatch or render are routed onto the queue as [RenderResultOrFailure.Failure]
   * for the watcher to demux into a `renderFailed` notification. The in-flight slot is always
   * cleared in `finally` even on failure, and any inputs queued during the failed render still get
   * a chance via the post-finally re-claim — a single bad render shouldn't strand subsequent ones.
   */
  private fun submitInteractiveRenderAsync(
    streamId: String,
    previewId: String,
    session: InteractiveSession,
  ) {
    val hostId = RenderHost.nextRequestId()
    hostIdToPreviewId[hostId] = previewId
    acceptedAtMs[hostId] = System.currentTimeMillis()
    inFlightRenders.add(hostId)
    Thread(
        {
          try {
            // Drain every input currently pending for this stream and dispatch them as a batch
            // before rendering. Inputs that arrive *during* dispatch + render get queued for the
            // next iteration via the post-finally re-claim below.
            val queue = pendingInteractiveInputs[streamId]
            while (queue != null) {
              val next = queue.poll() ?: break
              try {
                session.dispatch(next)
              } catch (e: SemanticsTargetUnresolvedException) {
                // #1784 — interactive/input is fire-and-forget (parity with Desktop, per
                // INTERACTIVE.md §8): a semantic target that resolves to no node / more than one is
                // logged and dropped, NOT routed to the renderFailed path — the matching frame
                // still
                // renders. The structured reason + candidates ride the request-shaped
                // record_preview
                // / recording path instead (Android's recording handler catches this same
                // exception).
                System.err.println(
                  "compose-ai-daemon: interactive/input target unresolved on stream '$streamId' " +
                    "(${e.reason.code}, matchCount=${e.reason.matchCount}); dropping input",
                )
              }
            }
            // Apply the latest pending Lottie scrub (if any) before rendering — coalesced to the
            // most recent drag position. Mutates the held scene's snapshot state so the render
            // below
            // paints the scrubbed frame.
            pendingLottieScrub.remove(streamId)?.let { session.dispatchLottieProgress(it) }
            val result = session.render(hostId)
            renderResultsQueue.put(result)
          } catch (e: Throwable) {
            System.err.println(
              "compose-ai-daemon: interactive session render($hostId) failed: ${e.message}",
            )
            e.printStackTrace(System.err)
            renderResultsQueue.put(RenderResultOrFailure.Failure(hostId, e))
          } finally {
            // Release the in-flight slot, then check if more inputs arrived during the render.
            // If so, re-claim and recurse (on a new worker thread) so the next batch is dispatched
            // and rendered. The recursion always converges because each iteration drains some
            // inputs from the queue; without new arrivals the queue empties and the next claim
            // skips re-spawning.
            interactiveRenderInFlight.remove(streamId)
            // Detect a session that closed itself out from under us — typically the
            // [AndroidInteractiveSession] idle-lease watchdog firing while we were live, but also
            // any host that decides to drop the session asynchronously. Without this branch the
            // live-frame loop in [startInteractiveFrameLoop] keeps re-claiming the in-flight slot
            // and dispatching renders against the dead session, each one throwing
            // `IllegalStateException("…called after close()")`, producing the spin we hit at
            // sample-wear (renders 573, 574, … all failing with the same message). Clearing the
            // session reference makes the loop's `interactiveSessions[streamId] === session` /
            // `!session.isClosed` exit checks fire on its next wake; dropping pending inputs
            // matches the `interactive/stop` contract — stale inputs against a stopped stream
            // are silently discarded.
            if (session.isClosed) {
              // Defensive sweep — typically the host's `onSessionClosed` hook (wired in
              // [handleInteractiveStart]) has already done this synchronously when the session
              // closed, but call again so hosts that don't wire the hook (older test fakes, the
              // default RenderHost interface body) still get cleaned up before the loop's next
              // tick. Idempotent.
              cleanupClosedInteractiveSession(streamId)
            } else {
              val pending = pendingInteractiveInputs[streamId]
              val hasPendingWork =
                (pending != null && pending.isNotEmpty()) ||
                  pendingLottieScrub.containsKey(streamId)
              if (hasPendingWork && interactiveRenderInFlight.putIfAbsent(streamId, true) == null) {
                val curSession = interactiveSessions[streamId]
                val curTarget = interactiveTargets[streamId]
                if (curSession != null && curTarget != null && !curSession.isClosed) {
                  submitInteractiveRenderAsync(streamId, curTarget.previewId, curSession)
                } else {
                  // Session was stopped while we were rendering; drop the queued inputs and clear
                  // the slot. Stale inputs against a stopped stream are dropped per the v1
                  // contract (handleInteractiveInput would also short-circuit on the next poll).
                  pendingInteractiveInputs.remove(streamId)
                  pendingLottieScrub.remove(streamId)
                  interactiveRenderInFlight.remove(streamId)
                }
              }
            }
          }
        },
        "compose-ai-daemon-interactive-render-$hostId",
      )
      .apply { isDaemon = true }
      .start()
  }

  // --------------------------------------------------------------------------
  // Recording (scripted screen-record) — docs/daemon/RECORDING.md.
  //
  // `recording/start`  → request: allocate a held-scene RecordingSession; respond with recordingId.
  // `recording/script` → notification: append timeline events; no response.
  // `recording/stop`   → request: play the timeline back at virtual fps, write per-frame PNGs;
  //                      respond with frame metadata. Runs on a worker thread because the playback
  //                      can take seconds for longer scripts and we don't want to block the
  //                      JSON-RPC read loop.
  // `recording/encode` → request: wrap the on-disk frames into an APNG (v1; mp4/webm v2). Also
  //                      runs on a worker thread.
  //
  // No per-session idle watchdog in v1: when the agent disconnects, the daemon's overall idle-
  // timeout exit path closes every recording via [closeAllRecordingSessions]. The user who
  // requested this surface confirmed that's the right reuse of the existing
  // `composeai.daemon.idleTimeoutMs` knob.
  // --------------------------------------------------------------------------

  private fun handleRecordingStart(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(
          req.params,
          ee.schimke.composeai.daemon.protocol.RecordingStartParams.serializer(),
        )
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid recording/start params: ${e.message}",
        )
        return
      }
    if (params.previewId.isBlank()) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "recording/start: previewId is blank",
      )
      return
    }
    val fps = params.fps ?: DEFAULT_RECORDING_FPS
    if (fps !in MIN_RECORDING_FPS..MAX_RECORDING_FPS) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "recording/start: fps=$fps out of range [$MIN_RECORDING_FPS, $MAX_RECORDING_FPS]",
      )
      return
    }
    val scale = params.scale ?: DEFAULT_RECORDING_SCALE
    if (scale <= 0f || scale > MAX_RECORDING_SCALE) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "recording/start: scale=$scale out of range (0, $MAX_RECORDING_SCALE]",
      )
      return
    }
    val recordingId = "rec-${nextRecordingIdCounter.getAndIncrement()}"
    val classLoader =
      host.userClassloaderHolder?.currentChildLoader()
        ?: this::class.java.classLoader
        ?: ClassLoader.getSystemClassLoader()
    val session: RecordingSession =
      try {
        host.acquireRecordingSession(
          previewId = params.previewId,
          recordingId = recordingId,
          classLoader = classLoader,
          fps = fps,
          scale = scale,
          overrides = params.overrides,
          live = params.live,
        )
      } catch (e: UnsupportedOperationException) {
        sendErrorResponse(
          id = req.id,
          code = ERR_METHOD_NOT_FOUND,
          message = "recording/start: ${e.message ?: "recording unsupported by this host"}",
        )
        return
      } catch (t: Throwable) {
        System.err.println(
          "compose-ai-daemon: recording/start: acquireRecordingSession failed for " +
            "previewId='${params.previewId}': ${describeThrowable(t)}",
        )
        sendErrorResponse(
          id = req.id,
          code = ERR_INTERNAL,
          message = "recording/start: ${describeThrowable(t)}",
        )
        return
      }
    recordings[recordingId] = session
    sendResponse(
      req.id,
      encode(
        ee.schimke.composeai.daemon.protocol.RecordingStartResult.serializer(),
        ee.schimke.composeai.daemon.protocol.RecordingStartResult(recordingId = recordingId),
      ),
    )
  }

  private fun handleRecordingScript(
    params: ee.schimke.composeai.daemon.protocol.RecordingScriptParams,
  ) {
    val session = recordings[params.recordingId] ?: return // Stale id; drop silently.
    try {
      session.postScript(params.events)
    } catch (t: Throwable) {
      System.err.println(
        "compose-ai-daemon: recording/script: postScript failed for " +
          "recordingId='${params.recordingId}': ${describeThrowable(t)}",
      )
    }
  }

  /**
   * RECORDING.md § "live mode" — `recording/input` notification handler. Drops silently when the
   * recording id is unknown (stale, never started, already stopped, or typo'd by the client) or
   * when the session is scripted (mode mismatch surfaces as a `postInput` IllegalStateException
   * which we log but don't propagate — notifications are fire-and-forget).
   */
  private fun handleRecordingInput(
    params: ee.schimke.composeai.daemon.protocol.RecordingInputParams,
  ) {
    val session = recordings[params.recordingId] ?: return
    try {
      session.postInput(params)
    } catch (t: Throwable) {
      System.err.println(
        "compose-ai-daemon: recording/input: postInput failed for " +
          "recordingId='${params.recordingId}': ${describeThrowable(t)}",
      )
    }
  }

  private fun handleRecordingStop(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(
          req.params,
          ee.schimke.composeai.daemon.protocol.RecordingStopParams.serializer(),
        )
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid recording/stop params: ${e.message}",
        )
        return
      }
    val session = recordings[params.recordingId]
    if (session == null) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "recording/stop: unknown recordingId='${params.recordingId}'",
      )
      return
    }
    Thread(
        {
          try {
            val r = session.stop()
            sendResponse(
              req.id,
              encode(
                ee.schimke.composeai.daemon.protocol.RecordingStopResult.serializer(),
                ee.schimke.composeai.daemon.protocol.RecordingStopResult(
                  frameCount = r.frameCount,
                  durationMs = r.durationMs,
                  framesDir = r.framesDir,
                  frameWidthPx = r.frameWidthPx,
                  frameHeightPx = r.frameHeightPx,
                  scriptEvents = r.scriptEvents,
                  capturedScript = r.capturedScript,
                ),
              ),
            )
          } catch (t: Throwable) {
            System.err.println(
              "compose-ai-daemon: recording/stop($${params.recordingId}) failed: ${t.message}",
            )
            sendErrorResponse(
              id = req.id,
              code = ERR_INTERNAL,
              message = "recording/stop: ${describeThrowable(t)}",
            )
          }
        },
        "compose-ai-daemon-recording-stop-${params.recordingId}",
      )
      .apply { isDaemon = true }
      .start()
  }

  /**
   * `recording/generateTest` (issue #2047) — turn a captured live-recording timeline into a
   * runnable Compose UI test, so the VS Code Record toggle (and any other client holding a
   * [RecordingStopResult.capturedScript]) can offer "generate test" without porting
   * [RecordingTestGenerator] to TypeScript. The daemon resolves the composable's real function name
   * from its [previewIndex] (load-bearing for named/variant previews, whose synthetic id isn't the
   * function name) and falls back to a sanitised heuristic when the id isn't in the catalog.
   * Explicit identifier overrides on the params win over the derived defaults.
   */
  private fun handleRecordingGenerateTest(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(
          req.params,
          ee.schimke.composeai.daemon.protocol.RecordingGenerateTestParams.serializer(),
        )
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid recording/generateTest params: ${e.message}",
        )
        return
      }
    try {
      val info = previewIndex.rowResolved(params.previewId)?.info
      val spec =
        RecordingTestGenerator.defaultSpec(
          previewId = params.previewId,
          functionName = info?.methodName,
          classFqn = info?.className,
          events = params.events,
          classNameOverride = params.className,
          methodNameOverride = params.methodName,
          composableInvocationOverride = params.composableInvocation,
          packageNameOverride = params.packageName,
        )
      sendResponse(
        req.id,
        encode(
          ee.schimke.composeai.daemon.protocol.RecordingGenerateTestResult.serializer(),
          ee.schimke.composeai.daemon.protocol.RecordingGenerateTestResult(
            source = RecordingTestGenerator.generate(spec),
          ),
        ),
      )
    } catch (t: Throwable) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INTERNAL,
        message = "recording/generateTest: ${describeThrowable(t)}",
      )
    }
  }

  private fun handleRecordingEncode(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(
          req.params,
          ee.schimke.composeai.daemon.protocol.RecordingEncodeParams.serializer(),
        )
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid recording/encode params: ${e.message}",
        )
        return
      }
    val session = recordings[params.recordingId]
    if (session == null) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "recording/encode: unknown recordingId='${params.recordingId}'",
      )
      return
    }
    Thread(
        {
          try {
            val encoded = session.encode(params.format)
            sendResponse(
              req.id,
              encode(
                ee.schimke.composeai.daemon.protocol.RecordingEncodeResult.serializer(),
                ee.schimke.composeai.daemon.protocol.RecordingEncodeResult(
                  videoPath = encoded.videoPath,
                  mimeType = encoded.mimeType,
                  sizeBytes = encoded.sizeBytes,
                ),
              ),
            )
          } catch (t: Throwable) {
            System.err.println(
              "compose-ai-daemon: recording/encode($${params.recordingId}) failed: ${t.message}",
            )
            sendErrorResponse(
              id = req.id,
              code = ERR_INTERNAL,
              message = "recording/encode: ${describeThrowable(t)}",
            )
          }
        },
        "compose-ai-daemon-recording-encode-${params.recordingId}",
      )
      .apply { isDaemon = true }
      .start()
  }

  /**
   * Stage-2 `compileSources` handler.
   *
   * Routes to the injected [btaCompileService] when one is wired, then mirrors the
   * `fileChanged({kind:"source"})` side-effects on success (host classloader swap + the deferred
   * discovery cascade). Returns one of three outcomes to the editor:
   *
   * - `ok` — compile succeeded, classloader swapped; editor proceeds to render.
   * - `compileError` — BTA returned diagnostics; editor surfaces them in the existing compile-error
   *   banner (same shape stage-0/-1 use for Gradle's `e:` output via `KotlinCompileErrorDetector`).
   * - `fallback` — no BTA service wired, or the service explicitly refused (e.g. KSP detected at
   *   the consumer's classpath). Editor retries the save via stage-1 continuous-compile or stage-0
   *   one-shot Gradle.
   *
   * Honours the no-mid-render-cancellation invariant (DESIGN § 9): the classloader swap is a
   * strong-ref drop, not preemption. Any in-flight render keeps using its already-resolved
   * `Class<?>`; the next render picks up the new bytecode.
   */
  private fun handleCompileSources(req: JsonRpcRequest) {
    val params =
      try {
        decodeParams(req.params, CompileSourcesParams.serializer())
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid compileSources params: ${e.message}",
        )
        return
      }
    if (params.sources.isEmpty()) {
      sendErrorResponse(
        id = req.id,
        code = ERR_INVALID_PARAMS,
        message = "compileSources requires at least one source path",
      )
      return
    }
    val service = btaCompileService
    val startNs = System.nanoTime()
    val outcome =
      if (service == null) {
        ee.schimke.composeai.daemon.compile.BtaCompileService.Outcome.Fallback(
          "btaCompileService not configured — launch descriptor missing btaCompilerClasspath",
        )
      } else {
        try {
          // The sandbox pool's background boot waits for this (CompileActivity).
          CompileActivity.during {
            service.compile(
              sources = params.sources.map { java.nio.file.Path.of(it) },
              changes = params.changes,
            )
          }
        } catch (t: Throwable) {
          System.err.println("compose-ai-daemon: compileSources threw — falling back: $t")
          ee.schimke.composeai.daemon.compile.BtaCompileService.Outcome.Fallback(
            t.message ?: t.javaClass.simpleName,
          )
        }
      }
    val durationMs = (System.nanoTime() - startNs) / 1_000_000

    val result =
      when (outcome) {
        is ee.schimke.composeai.daemon.compile.BtaCompileService.Outcome.Ok -> {
          // Same swap path as `fileChanged({kind:source})`. The next render reads the
          // freshly-compiled bytecode off disk via the new child classloader.
          host.swapUserClassLoaders()
          // And queue the discovery reconcile so a `@Preview` add/remove surfaces in the
          // panel even though the save path didn't issue a separate `fileChanged`. First
          // source path is enough — discovery is scoped per classpath element, not per file.
          queueDiscoveryAfterRender(params.sources.first())
          CompileSourcesResult(result = CompileResultKind.OK, durationMs = durationMs)
        }
        is ee.schimke.composeai.daemon.compile.BtaCompileService.Outcome.CompileError ->
          CompileSourcesResult(
            result = CompileResultKind.COMPILE_ERROR,
            errors = outcome.errors,
            durationMs = durationMs,
          )
        is ee.schimke.composeai.daemon.compile.BtaCompileService.Outcome.Fallback -> {
          // The wire result carries no reason, so say it here: a silent fallback is how a
          // missing classpath directory kept every Android compile on Gradle unnoticed.
          System.err.println("compose-ai-daemon: compileSources fell back: ${outcome.reason}")
          CompileSourcesResult(result = CompileResultKind.FALLBACK, durationMs = durationMs)
        }
      }
    sendResponse(req.id, json.encodeToJsonElement(CompileSourcesResult.serializer(), result))
  }

  /**
   * `compileWarmUp`: warms the in-process compiler for a client that will send `compileSources`,
   * and answers when done. Off the read loop, since it takes seconds and renders keep being served
   * meanwhile; a `compileSources` sent before the answer waits for the warm-up instead of compiling
   * cold. On a module no warm compiler serves, the Build Tools API fallback every edit goes to is
   * warmed instead, and the answer is `ready` with a message saying so; `ready = false` means
   * nothing could be warmed, and the first `compileSources` loads the Build Tools API as before.
   */
  private fun handleCompileWarmUp(req: JsonRpcRequest) {
    // Optional: a client that names no sources (or sends no params) gets the generated warm-up.
    val sources =
      try {
        decodeParams(req.params, CompileWarmUpParams.serializer()).sources
      } catch (e: Throwable) {
        sendErrorResponse(
          id = req.id,
          code = ERR_INVALID_PARAMS,
          message = "invalid compileWarmUp params: ${e.message}",
        )
        return
      }
    val warm = btaCompileService as? WarmCompileService
    if (warm == null) {
      val reason =
        if (btaCompileService == null) "in-process compile is not configured for this module"
        else "no warm compiler in front of the Build Tools API (composeai.daemon.warmCompile)"
      sendCompileWarmUpResult(
        req,
        CompileWarmUpResult.Builder(ready = false).also { it.message = reason },
      )
      return
    }
    Thread(
        {
          val outcome =
            try {
              // The whole warm-up, not each pass: the pool boots no worker until it is done.
              CompileActivity.during { warm.warmUp(sources) }
            } catch (t: Throwable) {
              WarmCompileService.WarmUp.Unavailable("warm-up threw: $t", durationMs = 0)
            }
          val result =
            CompileWarmUpResult.Builder(ready = outcome !is WarmCompileService.WarmUp.Unavailable)
              .also {
                it.durationMs = outcome.durationMs
                it.message =
                  when (outcome) {
                    is WarmCompileService.WarmUp.Unavailable -> outcome.reason
                    is WarmCompileService.WarmUp.Ready ->
                      "${outcome.passes} passes over ${outcome.files} files"
                    is WarmCompileService.WarmUp.FallbackReady ->
                      "Build Tools API warmed; no warm compiler: ${outcome.reason}"
                  }
              }
          sendCompileWarmUpResult(req, result)
        },
        "compose-ai-daemon-compile-warm-up",
      )
      .apply { isDaemon = true }
      .start()
  }

  private fun sendCompileWarmUpResult(req: JsonRpcRequest, result: CompileWarmUpResult.Builder) {
    sendResponse(req.id, json.encodeToJsonElement(CompileWarmUpResult.serializer(), result.build()))
  }

  private fun handleShutdown(req: JsonRpcRequest) {
    shutdownRequested.set(true)
    // Drain in-flight renders before responding, per PROTOCOL.md § 3 and
    // DESIGN.md § 9 ("No mid-render cancellation"). We poll rather than
    // wait/notify because renders complete on submit threads we don't own.
    val drainDeadlineMs = System.currentTimeMillis() + DRAIN_TIMEOUT_MS
    while (rendersOutstanding() && System.currentTimeMillis() < drainDeadlineMs) {
      Thread.sleep(50)
    }
    sendResponse(req.id, JsonNull)
  }

  // --------------------------------------------------------------------------
  // Notification handlers
  // --------------------------------------------------------------------------

  private fun handleNotification(n: JsonRpcNotification) {
    when (n.method) {
      "initialized" -> initialized.set(true)
      "exit" -> handleExit()
      "setVisible" ->
        tryDecode(SetVisibleParams.serializer(), n) {
          visibleIds = it.ids.toSet()
          pruneSubscriptionsToVisible(visibleIds)
          startPlainRenders()
        }
      "setFocus" ->
        tryDecode(SetFocusParams.serializer(), n) {
          focusedIds = it.ids.toSet()
          startPlainRenders()
        }
      "fileChanged" -> tryDecode(FileChangedParams.serializer(), n) { handleFileChanged(it) }
      "interactive/stop" ->
        tryDecode(ee.schimke.composeai.daemon.protocol.InteractiveStopParams.serializer(), n) {
          handleInteractiveStop(it)
        }
      "interactive/input" ->
        tryDecode(ee.schimke.composeai.daemon.protocol.InteractiveInputParams.serializer(), n) {
          handleInteractiveInput(it)
        }
      "interactive/setRemoteCompose" ->
        tryDecode(
          ee.schimke.composeai.daemon.protocol.InteractiveSetRemoteComposeParams.serializer(),
          n,
        ) {
          handleInteractiveSetRemoteCompose(it)
        }
      "interactive/setLottie" ->
        tryDecode(ee.schimke.composeai.daemon.protocol.InteractiveSetLottieParams.serializer(), n) {
          handleInteractiveSetLottie(it)
        }
      "stream/stop" ->
        tryDecode(ee.schimke.composeai.daemon.protocol.StreamStopParams.serializer(), n) {
          handleStreamStop(it)
        }
      "stream/visibility" ->
        tryDecode(ee.schimke.composeai.daemon.protocol.StreamVisibilityParams.serializer(), n) {
          handleStreamVisibility(it)
        }
      "xr/updatePanels" ->
        tryDecode(XrUpdatePanelsParams.serializer(), n) { handleXrUpdatePanels(it) }
      "xr/stop" -> tryDecode(XrStopParams.serializer(), n) { handleXrStop(it) }
      "recording/script" ->
        tryDecode(ee.schimke.composeai.daemon.protocol.RecordingScriptParams.serializer(), n) {
          handleRecordingScript(it)
        }
      "recording/input" ->
        tryDecode(ee.schimke.composeai.daemon.protocol.RecordingInputParams.serializer(), n) {
          handleRecordingInput(it)
        }
      else -> System.err.println("compose-ai-daemon: unknown notification method: ${n.method}")
    }
  }

  /**
   * Routes `fileChanged`:
   * - `source`: swaps the user classloaders (CLASSLOADER.md) and queues incremental discovery
   *   (DESIGN § 8 Tier 2). Neither preempts an in-flight render.
   * - `classpath`: the Tier-1 fingerprint check ([handleClasspathFileChanged]).
   * - `resource`: a no-op until resource reads are tracked per preview.
   */
  private fun handleFileChanged(params: FileChangedParams) {
    when (params.kind) {
      FileKind.SOURCE -> {
        host.swapUserClassLoaders()
        queueDiscoveryAfterRender(params.path)
      }
      FileKind.CLASSPATH -> {
        handleClasspathFileChanged(params)
      }
      FileKind.RESOURCE -> {
        // Deliberately a no-op; harness scenarios assert that.
      }
    }
  }

  /**
   * Deferred discovery coordination: queue + watchdog + drain race semantics live in
   * [DeferredDiscoveryQueue]; execution is serialized through [discoveryRunner] so at most one scan
   * runs at a time per daemon and bursts of saves coalesce instead of spawning parallel scans.
   * Enqueue from the `fileChanged({kind:source})` handler via [queueDiscoveryAfterRender] (which
   * short-circuits when no [incrementalDiscovery] is wired or the path is outside this module's
   * source dirs); drain from [emitRenderFinished] after the render notification flushes.
   */
  private val deferredDiscovery =
    DeferredDiscoveryQueue(
      watchdogMs = discoveryWatchdogMs,
      runForPath = { path -> runIncrementalDiscoveryNow(path) },
    )

  private val discoveryRunner = SerializedDiscoveryRunner(::executeIncrementalDiscovery)

  /**
   * Queues [path] for a deferred discovery cascade. The user-visible invariant this enforces
   * (matching the editor save-loop design): prefer a render notification before metadata, with the
   * save's own watchdog as the no-render fallback. The metadata reconcile is a quiet background
   * pass that only paints the panel when the preview set actually drifted (`discoveryUpdated` is
   * silent on an empty diff — see [runIncrementalDiscoveryNow]).
   *
   * No-op when [incrementalDiscovery] is null — preserves the pre-phase-2 contract for in-process
   * integration tests and the fake-mode harness scenarios that don't wire one — or when [path] is
   * outside this module's configured source directories.
   */
  private fun queueDiscoveryAfterRender(path: String) {
    val discovery = incrementalDiscovery ?: return
    val parsed = runCatching { Path.of(path) }.getOrNull()
    if (parsed != null && !discovery.ownsSourceFile(parsed)) return
    deferredDiscovery.enqueue(path)
  }

  /**
   * Drains saves captured before this frame was published. Later saves wait for another render or
   * their own watchdog; a watchdog and this drain may race to claim each eligible entry.
   */
  private fun drainPendingDiscovery(boundary: Long) {
    deferredDiscovery.drainThrough(boundary)
  }

  /**
   * Submits [path] to the serialized single-worker [discoveryRunner] so at most one ClassGraph scan
   * executes at a time per daemon.
   */
  private fun runIncrementalDiscoveryNow(path: String) {
    if (incrementalDiscovery == null) return
    discoveryRunner.submit(path)
  }

  private fun executeIncrementalDiscovery(path: String) {
    val discovery = incrementalDiscovery ?: return
    val file =
      try {
        Path.of(path)
      } catch (t: Throwable) {
        System.err.println(
          "compose-ai-daemon: incrementalDiscovery: invalid path '$path' " +
            "(${describeThrowable(t)}); skipping",
        )
        return
      }
    if (!discovery.ownsSourceFile(file)) return
    if (!discovery.cheapPrefilter(file, previewIndex)) return
    val scan = discovery.scanForFile(file)
    val diff = previewIndex.diff(newScanForFile = scan, sourceFile = file)
    if (discoveryDiffEmpty(diff)) return
    previewIndex.applyDiff(diff)
    emitDiscoveryUpdated(diff)
  }

  private fun emitDiscoveryUpdated(diff: DiscoveryDiff) {
    val params =
      DiscoveryUpdatedParams(
        added = diff.added.map { encode(PreviewInfoDto.serializer(), it) },
        removed = diff.removed,
        changed = diff.changed.map { encode(PreviewInfoDto.serializer(), it) },
        totalPreviews = diff.totalPreviews,
      )
    sendNotification("discoveryUpdated", encode(DiscoveryUpdatedParams.serializer(), params))
  }

  /**
   * Tier-1 detection (DESIGN § 8). An unchanged cheap hash is a no-op; a drifted cheap hash with an
   * unchanged classpath (a comment edit in a build script) just updates the cheap baseline; only a
   * drifted classpath sends `classpathDirty` and starts the graceful exit.
   */
  private fun handleClasspathFileChanged(params: FileChangedParams) {
    val fingerprint = classpathFingerprint ?: return
    val baseline = classpathSnapshot ?: return
    if (classpathDirtyEmitted.get()) {
      // Already firing — additional notifications collapse into the in-flight exit.
      return
    }
    val freshCheap = fingerprint.cheapHash()
    if (freshCheap == lastObservedCheapHash) {
      // Cheap signal stable since last check (or matches startup). False alarm.
      return
    }
    val freshAuthoritative = fingerprint.classpathHash()
    if (freshAuthoritative == baseline.classpathHash) {
      // Avoid re-walking the classpath on every later fileChanged for the same edit.
      lastObservedCheapHash = freshCheap
      return
    }
    // Both drifted — Tier-1 fired.
    triggerClasspathDirty(
      reason = ClasspathDirtyReason.FINGERPRINT_MISMATCH,
      detail =
        "cheapHash=$freshCheap (was=${baseline.cheapHash}); " +
          "classpathHash=$freshAuthoritative (was=${baseline.classpathHash})",
      changedPath = params.path,
    )
  }

  /**
   * Emits the one-shot `classpathDirty` notification and schedules a graceful exit. Honours the
   * no-mid-render-cancellation invariant: the exit thread waits for [inFlightRenders] to drain
   * (bounded by [classpathDirtyGraceMs]) before tearing the host down. Subsequent `renderNow`
   * requests are refused with [ERR_CLASSPATH_DIRTY].
   */
  private fun triggerClasspathDirty(
    reason: ClasspathDirtyReason,
    detail: String,
    changedPath: String? = null,
  ) {
    if (!classpathDirtyEmitted.compareAndSet(false, true)) return
    val params =
      ClasspathDirtyParams(
        reason = reason,
        detail = detail,
        changedPaths = changedPath?.let { listOf(it) },
      )
    sendNotification("classpathDirty", encode(ClasspathDirtyParams.serializer(), params))
    // Mark the queue closed so any racing `renderNow` is rejected with the documented error code.
    shutdownRequested.set(true)
    Thread(
        {
          // Wait up to the grace window for the writer to flush the notification and any
          // in-flight renders to drain. We deliberately do NOT abort renders — the
          // no-mid-render-cancellation invariant from DESIGN § 9 still applies.
          val deadline = System.currentTimeMillis() + classpathDirtyGraceMs
          while (System.currentTimeMillis() < deadline) {
            if (outbound.isEmpty() && !rendersOutstanding()) break
            try {
              Thread.sleep(20)
            } catch (_: InterruptedException) {
              Thread.currentThread().interrupt()
              break
            }
          }
          // The host goes down here — an Android daemon hands its adopted sandbox workers back to
          // the spare pool from `host.shutdown()` — but the reader and writer stay up until the
          // process exits, so a `renderNow` racing the exit still gets its ClasspathDirty refusal
          // rather than EOF. Clearing `running` here does not stop [readLoop]: it reads
          // [readLoopOpen], which only the read thread clears. [cleanShutdown]'s full teardown
          // (writer sentinel, thread joins) is for the
          // paths where the client is already gone; with `running` cleared first it is a no-op.
          shutdownHost()
          running.set(false)
          cleanShutdown()
          invokeExit(0)
        },
        "compose-ai-daemon-classpath-dirty-exit",
      )
      .apply { isDaemon = false }
      .start()
  }

  /**
   * Cached cheap hash from the most recent observation — starts at the startup snapshot's value and
   * is bumped only when a cheap-drifted-but-authoritative-stable false alarm fires (case 3 in
   * [handleClasspathFileChanged]). All other paths leave it alone, so a flurry of fileChanged
   * notifications for the same touch-but-no-drift event collapses into a single hash recompute.
   */
  @Volatile private var lastObservedCheapHash: String? = classpathSnapshot?.cheapHash

  private fun handleExit() {
    // 0 if the client orchestrated the exit (shutdown received) OR we already initiated a
    // graceful classpath-dirty exit. 1 otherwise (client sent `exit` without `shutdown` first,
    // PROTOCOL.md § 3 — that path is a protocol violation).
    val exitCode = if (shutdownRequested.get() || classpathDirtyEmitted.get()) 0 else 1
    // The read loop ends after this frame even when a classpath-dirty exit already cleared
    // `running` and [cleanShutdown] below is a no-op.
    readLoopOpen.set(false)
    // Sessions first, then the full teardown. [cleanShutdown] flips `running` itself
    // (compareAndSet true→false) and is what shuts the host down — an explicit `exit` used to set
    // `running=false` ahead of it, which made its guard return early and left `host.shutdown()`
    // to the JVM's death: fine for an in-process sandbox, wrong for adopted sandbox workers,
    // which a daemon hands back to the spare pool from `host.shutdown()`
    // (SANDBOX-POOL.md § "Reaping hands the workers back"). The session helpers are idempotent,
    // so their second call inside [cleanShutdown] is a no-op.
    closeAllInteractiveSessions()
    closeAllRecordingSessions()
    closeXrSessions()
    cleanShutdown()
    invokeExit(exitCode)
  }

  /**
   * Drains every held [InteractiveSession] from [interactiveSessions], close()'s each one, and
   * clears the map. Idempotent — a second call after the map is empty is a no-op. Called from both
   * [handleExit] (to handle the explicit-exit path where [cleanShutdown]'s body would early-
   * return) and [cleanShutdown] (to handle the EOF / idle-timeout / classpath-dirty paths). The v2
   * design doc § 9.2 calls out that a session's `close()` must drain any in-flight render before
   * tearing down the scene; the [InteractiveSession.close] contract pushes that responsibility to
   * the implementation.
   */
  /**
   * Close the XR port, best-effort. Called from every teardown path, and deliberately more than
   * once on some of them — the EOF path closes before the idle-timeout grace window and
   * [cleanShutdown] closes again afterwards, exactly as [closeAllInteractiveSessions] is called
   * twice there.
   *
   * Guarded because [XrSessions] is an interface. The old concrete `XrSessionManager` swallowed
   * renderer-close failures internally and was idempotent, so an unguarded call was safe by
   * accident; a port implementation makes neither promise. An exception escaping here would be
   * raised from the middle of [cleanShutdown] — before `host.shutdown()`, before the writer
   * sentinel and the thread joins, and before `invokeExit` — so a renderer that failed to close
   * would strand the daemon rather than end it. Every neighbouring teardown call in [cleanShutdown]
   * is wrapped for the same reason.
   */
  private fun closeXrSessions() {
    val sessions = xrSessions ?: return
    try {
      sessions.close()
    } catch (e: Throwable) {
      System.err.println(
        "compose-ai-daemon: xrSessions.close failed: ${describeThrowable(e)}; " +
          "continuing shutdown",
      )
    }
  }

  private fun closeAllInteractiveSessions() {
    val sessions = interactiveSessions.values.toList()
    interactiveSessions.clear()
    val frameLoops = interactiveFrameLoops.values.toList()
    interactiveFrameLoops.clear()
    interactiveFrameWakes.clear()
    interactiveBurstUntilMs.clear()
    interactiveIdleRun.clear()
    frameLoops.forEach { it.interrupt() }
    // v2 phase 3 — drop any pending coalesced inputs and in-flight claims. The render workers
    // they refer to may still be running; they observe the cleared sessions map on their post-
    // finally re-claim and exit cleanly without re-spawning.
    pendingInteractiveInputs.clear()
    interactiveRenderInFlight.clear()
    for (session in sessions) {
      try {
        session.close()
      } catch (e: Throwable) {
        System.err.println(
          "compose-ai-daemon: closeAllInteractiveSessions: session.close() " +
            "(${session.previewId}) threw ${describeThrowable(e)}; continuing",
        )
      }
    }
  }

  /**
   * RECORDING.md — drains every held [RecordingSession] from [recordings], close()'s each one, and
   * clears the map. Idempotent. Called from both [handleExit] and [cleanShutdown]; mirrors the
   * [closeAllInteractiveSessions] pattern.
   */
  private fun closeAllRecordingSessions() {
    val sessions = recordings.values.toList()
    recordings.clear()
    for (session in sessions) {
      try {
        session.close()
      } catch (e: Throwable) {
        System.err.println(
          "compose-ai-daemon: closeAllRecordingSessions: session.close() " +
            "(${session.previewId}) threw ${describeThrowable(e)}; continuing",
        )
      }
    }
  }

  private fun <T> tryDecode(
    serializer: KSerializer<T>,
    n: JsonRpcNotification,
    block: (T) -> Unit,
  ) {
    try {
      block(decodeParams(n.params, serializer))
    } catch (e: Throwable) {
      System.err.println("compose-ai-daemon: invalid params for ${n.method}: ${e.message}")
    }
  }

  private fun <T> decodeParams(params: JsonElement?, serializer: KSerializer<T>): T {
    val element = params ?: JsonObject(emptyMap())
    return json.decodeFromJsonElement(serializer, element)
  }

  // --------------------------------------------------------------------------
  // Outbound write path
  // --------------------------------------------------------------------------

  private fun sendResponse(id: Long, result: JsonElement) {
    val response = JsonRpcResponse(id = id, result = result, error = null)
    enqueueFrame(json.encodeToString(JsonRpcResponse.serializer(), response))
  }

  private fun sendErrorResponse(id: Long?, code: Int, message: String) {
    val element = buildJsonObject {
      put("jsonrpc", JsonPrimitive("2.0"))
      put("id", if (id == null) JsonNull else JsonPrimitive(id))
      put(
        "error",
        buildJsonObject {
          put("code", JsonPrimitive(code))
          put("message", JsonPrimitive(message))
        },
      )
    }
    enqueueFrame(json.encodeToString(JsonElement.serializer(), element))
  }

  private fun sendNotification(method: String, params: JsonElement) {
    if (!initialized.get() && method != "log") {
      // PROTOCOL.md § 3: daemon must not send notifications before
      // `initialized`. Silently drop pre-initialize notifications.
      return
    }
    val n = JsonRpcNotification(method = method, params = params)
    enqueueFrame(json.encodeToString(JsonRpcNotification.serializer(), n))
  }

  private fun enqueueFrame(jsonText: String) {
    val payload = jsonText.toByteArray(Charsets.UTF_8)
    val header = "Content-Length: ${payload.size}\r\n\r\n".toByteArray(Charsets.US_ASCII)
    val combined = ByteArray(header.size + payload.size)
    System.arraycopy(header, 0, combined, 0, header.size)
    System.arraycopy(payload, 0, combined, header.size, payload.size)
    outbound.put(combined)
  }

  private fun writerLoop() {
    try {
      while (true) {
        val frame = outbound.take()
        if (frame === SHUTDOWN_SENTINEL) return
        output.write(frame)
        output.flush()
      }
    } catch (e: Throwable) {
      System.err.println("compose-ai-daemon: writer loop error: ${e.message}")
    }
  }

  private fun invokeExit(code: Int) {
    if (exitInvoked.compareAndSet(false, true)) {
      onExit(code)
    }
  }

  private fun shutdownHost() {
    try {
      host.shutdown()
    } catch (e: Throwable) {
      System.err.println("compose-ai-daemon: host.shutdown failed: ${e.message}")
    }
  }

  private fun cleanShutdown() {
    if (!running.compareAndSet(true, false)) return
    // Wait for any outstanding renders to drain so we honour the
    // no-mid-render-cancellation invariant even on EOF / unexpected exit
    // paths. Bounded by DRAIN_TIMEOUT_MS to avoid hanging the process.
    val deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS
    while (rendersOutstanding() && System.currentTimeMillis() < deadline) {
      try {
        Thread.sleep(50)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        break
      }
    }
    // H4 — stop the auto-prune scheduler before the host. Idempotent; safe under racing exits.
    try {
      historyManager?.stopAutoPrune()
    } catch (e: Throwable) {
      System.err.println("compose-ai-daemon: historyManager.stopAutoPrune failed: ${e.message}")
    }
    // #1882 — flush any debounced reporting-branch commit batch and stop its scheduler.
    try {
      historyManager?.closeSources()
    } catch (e: Throwable) {
      System.err.println("compose-ai-daemon: historyManager.closeSources failed: ${e.message}")
    }
    closeAllInteractiveSessions()
    closeAllRecordingSessions()
    closeXrSessions()
    shutdownHost()
    // Tell the writer to exit, then drain it so any pending bytes flush.
    outbound.put(SHUTDOWN_SENTINEL)
    try {
      writerThread.join(2_000)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
    }
    // Watcher exits once running=false and inFlightRenders is empty.
    try {
      renderWatcherThread.join(2_000)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
    }
  }

  // --------------------------------------------------------------------------
  // Helpers
  // --------------------------------------------------------------------------

  private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement =
    json.encodeToJsonElement(serializer, value)

  private fun currentPid(): Long =
    try {
      ProcessHandle.current().pid()
    } catch (_: Throwable) {
      // Fallback for environments where ProcessHandle is unavailable.
      ManagementFactory.getRuntimeMXBean().name.substringBefore('@').toLongOrNull() ?: -1L
    }

  /**
   * Project the daemon's `DeviceDimensions` catalog into the wire shape advertised on
   * `InitializeResult.capabilities.knownDevices`. Sorted by id so the client sees a stable order
   * across runs (the underlying map is insertion-ordered today, but spelling that out here keeps
   * the contract independent of catalog-edit ordering).
   */
  private fun buildKnownDevices(): List<KnownDevice> =
    ee.schimke.composeai.daemon.devices.DeviceDimensions.KNOWN_DEVICE_IDS.sorted().map { id ->
      val spec = ee.schimke.composeai.daemon.devices.DeviceDimensions.resolve(id)
      KnownDevice(
        id = id,
        widthDp = spec.widthDp,
        heightDp = spec.heightDp,
        density = spec.density,
        isRound = spec.isRound,
      )
    }

  /** Tagged failure carrier for the watcher loop. */
  private sealed interface RenderResultOrFailure {
    class Failure(val hostId: Long, val cause: Throwable) : RenderResultOrFailure
  }

  /**
   * D3 — completion signal for [dataFetchWaiters]. The watcher loop completes the future with [Ok]
   * when the underlying render lands and with [Failed] when the host rejects it; the data- fetch
   * worker thread reads which one it got and decides whether to re-call the registry, surface
   * `DataProductFetchFailed`, or — on its own timeout path — surface `DataProductBudgetExceeded`.
   */
  private sealed interface RerenderOutcome {
    data class Ok(val previewId: String) : RerenderOutcome

    data class Failed(val message: String) : RerenderOutcome
  }

  public companion object {
    /**
     * PROTOCOL.md § 7. Bumped to 2 when daemons stopped advertising every extension's contributions
     * by default — `initialize.capabilities.{dataProducts,dataExtensions,previewExtensions}` are
     * empty until the client opts in via `extensions/enable`. v1 clients calling against a v2
     * daemon will see empty capability lists and assume nothing is supported; the daemon errors out
     * on `protocolVersion` mismatch so they get a clean handshake failure instead.
     */
    public const val PROTOCOL_VERSION: Int = 2

    /** compose-ai-tools#6114 — what dispatches while the host boots behind an early answer. */
    private val PASSES_WHILE_BOOTING = setOf("initialize", "initialized", "shutdown", "exit")

    /**
     * The `onExit` a **real daemon process** wants: end the JVM with the server's exit code. Named
     * rather than inlined at each `DaemonMain` so the process-ending call sites are greppable, and
     * so no in-process caller reaches it by accident (see the `onExit` parameter doc / #3087).
     */
    public val EXIT_PROCESS: (Int) -> Unit = { code -> exitProcess(code) }

    public const val IDLE_TIMEOUT_PROP: String = DaemonProperties.Names.IDLE_TIMEOUT_MS
    public const val DEFAULT_IDLE_TIMEOUT_MS: Long = 5_000L

    /** PROTOCOL.md § 6 — `daemon.classpathDirtyGraceMs`, default 2000ms. */
    public const val CLASSPATH_DIRTY_GRACE_PROP: String =
      DaemonProperties.Names.CLASSPATH_DIRTY_GRACE_MS
    public const val DEFAULT_CLASSPATH_DIRTY_GRACE_MS: Long = 2_000L

    /**
     * DATA-PRODUCTS.md § "Re-render semantics" — `daemon.dataFetchRerenderBudgetMs`, default
     * 30000ms. The per-request ceiling on a `data/fetch` that triggered a re-render. Sysprop
     * override for tests; `JsonRpcServer` constructor param for in-process callers (the in-process
     * integration tests pin it sub-second so the timeout branch is fast).
     */
    public const val DATA_FETCH_RERENDER_BUDGET_PROP: String =
      DaemonProperties.Names.DATA_FETCH_RERENDER_BUDGET_MS
    public const val DEFAULT_DATA_FETCH_RERENDER_BUDGET_MS: Long = 30_000L

    /**
     * Watchdog window between `fileChanged({kind:source})` and the (deferred) discovery scan. The
     * server prefers to drain the pending-discovery queue from `emitRenderFinished` so the user's
     * new PNG always lands before any `discoveryUpdated`; the watchdog is the fallback for saves
     * that don't drive a render (e.g. file changed but not focused). 1500ms in production keeps the
     * metadata reconcile responsive without racing fast renders. Tests override to a few hundred ms
     * via the sysprop.
     */
    public const val DISCOVERY_WATCHDOG_PROP: String = DaemonProperties.Names.DISCOVERY_WATCHDOG_MS
    public const val DEFAULT_DISCOVERY_WATCHDOG_MS: Long = 1_500L

    /**
     * Ceiling on shutdown drain. Renders that take longer than this are still allowed to finish —
     * but the shutdown response will be sent.
     */
    private const val DRAIN_TIMEOUT_MS: Long = 60_000L

    /**
     * Default per-render `host.submit(...)` timeout — 5 minutes. Generous enough for the first
     * render in a daemon's life (Robolectric cold sandbox bootstrap, ~5–15s) plus a heavy
     * single-render render body. Overridable per-session via `initialize.options.maxRenderMs`.
     */
    public const val DEFAULT_RENDER_TIMEOUT_MS: Long = 5 * 60_000L

    /**
     * Sysprop override for the initial [renderTimeoutMs]. Set to a positive ms value (e.g.
     * `-Dcomposeai.daemon.renderTimeoutMs=30000`) to surface render hangs as timeouts within a
     * debugging-friendly window before the client's `initialize.options.maxRenderMs` lands. Unset /
     * non-positive values keep [DEFAULT_RENDER_TIMEOUT_MS].
     */
    public const val RENDER_TIMEOUT_PROP: String = DaemonProperties.Names.RENDER_TIMEOUT_MS

    /** RECORDING.md — default `recording/start.fps` when the caller doesn't specify one. */
    public const val DEFAULT_RECORDING_FPS: Int = 30

    /** Live interactive preview frame cadence. Conservative to avoid saturating Android renders. */
    public const val INTERACTIVE_FRAME_INTERVAL_MS: Long = 250L

    /**
     * Frame cadence while a live preview is settling an input — roughly 60fps, so press feedback
     * that lives and dies inside one idle frame gap gets sampled rather than skipped.
     */
    public const val INTERACTIVE_BURST_INTERVAL_MS: Long = 16L

    /**
     * How long after an input the burst cadence holds. Long enough for a Material ripple to fade
     * in, hold and fade out (~250ms) plus the shape and container animations a Wear button runs on
     * top of it, and short enough that a resting preview is back to four frames a second before the
     * next tap.
     */
    public const val INTERACTIVE_BURST_MS: Long = 600L

    /**
     * Ceiling on the idle backoff — how rarely a resting live preview is re-rendered.
     *
     * Two seconds takes an idle viewer from four renders a second to roughly one every two, which
     * on a public server is most of what an unattended live session costs. It is also short enough
     * that the preview is never meaningfully stale: an input wakes the loop immediately rather than
     * waiting this out, so the only thing a longer gap delays is an animation that started with
     * nobody touching it.
     */
    public const val INTERACTIVE_IDLE_MAX_INTERVAL_MS: Long = 2_000L

    /**
     * Byte-identical frames tolerated before the idle backoff starts.
     *
     * One unchanged frame mid-animation is ordinary — a tween's flat leading edge, a `delay()` that
     * has not elapsed — and treating it as quiescence would stutter the cadence for the rest of the
     * motion. Three at the idle cadence is ~750ms of nothing moving, which is well past the burst
     * window any input opens.
     */
    public const val INTERACTIVE_QUIESCENT_AFTER: Int = 3

    /** RECORDING.md — minimum legal `recording/start.fps`. */
    public const val MIN_RECORDING_FPS: Int = 1

    /** RECORDING.md — maximum legal `recording/start.fps`. Capped to keep frame budgets sane. */
    public const val MAX_RECORDING_FPS: Int = 120

    /** RECORDING.md — default `recording/start.scale` when the caller doesn't specify one. */
    public const val DEFAULT_RECORDING_SCALE: Float = 1.0f

    /** RECORDING.md — maximum legal `recording/start.scale` (output dimension multiplier). */
    public const val MAX_RECORDING_SCALE: Float = 8.0f

    private const val DEFAULT_DAEMON_VERSION: String = "0.0.0-dev"
    private const val DEFAULT_HISTORY_DIR: String = ".compose-preview-history"

    // JSON-RPC error codes — PROTOCOL.md § 2.
    public const val ERR_PARSE: Int = -32700
    public const val ERR_INVALID_REQUEST: Int = -32600
    public const val ERR_METHOD_NOT_FOUND: Int = -32601
    public const val ERR_INVALID_PARAMS: Int = -32602
    public const val ERR_INTERNAL: Int = -32603
    public const val ERR_NOT_INITIALIZED: Int = -32001

    /** PROTOCOL.md § 5 — `renderNow` rejected because the daemon will exit imminently. */
    public const val ERR_CLASSPATH_DIRTY: Int = -32002

    /** HISTORY.md § "Error codes" — `history/read` referenced a missing entry id. */
    public const val ERR_HISTORY_ENTRY_NOT_FOUND: Int = -32010

    /**
     * HISTORY.md § "Error codes" — `history/diff` was given two entries from different previews.
     * Reserved in the wire enum even though `history/diff` itself isn't implemented in H1+H2 (lands
     * in H3+); pinned here so the code constant is part of the locked surface.
     */
    public const val ERR_HISTORY_DIFF_MISMATCH: Int = -32011

    /**
     * HISTORY.md § "Error codes" — formerly returned when `history/diff` was called with `mode =
     * pixel` before H5 (issue #1873) implemented the pixel pass. **Retired:** pixel mode now
     * populates `diffPx` / `ssim` / `diffPngPath` and never emits this code. Kept as a reserved
     * wire constant so the number isn't recycled for an unrelated error and old clients that
     * special-cased it still compile/resolve it.
     */
    @Deprecated("Pixel mode is implemented (H5); this code is no longer emitted.")
    public const val ERR_HISTORY_PIXEL_NOT_IMPLEMENTED: Int = -32012

    /**
     * HISTORY.md § "Error codes" — `history/diff` was called with `mode = semantics` but one of the
     * two entries has no captured `compose/semantics` snapshot (issue #1785). Distinct from
     * `HistoryEntryNotFound`: the entry exists, but it was recorded by a render that didn't compute
     * semantics (a stub host, or a render that never had the kind subscribed), so there's nothing
     * to diff against.
     */
    public const val ERR_HISTORY_SEMANTICS_NOT_CAPTURED: Int = -32013

    /** DATA-PRODUCTS.md § "Error codes" — kind not advertised by the daemon. */
    public const val ERR_DATA_PRODUCT_UNKNOWN: Int = -32020

    /** DATA-PRODUCTS.md § "Error codes" — preview has never rendered; caller should `renderNow`. */
    public const val ERR_DATA_PRODUCT_NOT_AVAILABLE: Int = -32021

    /** DATA-PRODUCTS.md § "Error codes" — re-render or projection failed; details in `data`. */
    public const val ERR_DATA_PRODUCT_FETCH_FAILED: Int = -32022

    /** DATA-PRODUCTS.md § "Error codes" — re-render budget tripped before the payload landed. */
    public const val ERR_DATA_PRODUCT_BUDGET_EXCEEDED: Int = -32023

    private val SHUTDOWN_SENTINEL = ByteArray(0)
  }
}

internal fun renderFailureMessage(cause: Throwable): String {
  val type = cause.javaClass.simpleName.ifBlank { cause.javaClass.name }
  val detail = cause.message?.takeIf { it.isNotBlank() } ?: return type
  return "$type: $detail"
}

// ---------------------------------------------------------------------------
// LSP-style Content-Length framer (~50 LOC, hand-rolled per PROTOCOL.md § 1).
// ---------------------------------------------------------------------------

internal class FramingException(message: String) : IOException(message)

internal class ContentLengthFramer(private val input: InputStream) {

  /**
   * Reads one framed message, returning its UTF-8 payload bytes. Returns null on clean EOF (i.e.
   * end-of-stream observed at a frame boundary).
   *
   * Header parsing tolerates `\r\n` or `\n` line endings, ignores `Content-Type` and any other
   * headers, and treats a missing `Content-Length` as a [FramingException].
   */
  fun readFrame(): ByteArray? {
    var contentLength = -1
    val headerBuf = ByteArrayOutputStream(64)
    var sawAny = false
    while (true) {
      val line =
        readHeaderLine(headerBuf)
          ?: return if (sawAny) {
            throw FramingException("EOF in headers")
          } else {
            null
          }
      sawAny = true
      if (line.isEmpty()) break
      val colon = line.indexOf(':')
      if (colon <= 0) throw FramingException("malformed header line: '$line'")
      val name = line.substring(0, colon).trim()
      val value = line.substring(colon + 1).trim()
      if (name.equals("Content-Length", ignoreCase = true)) {
        contentLength =
          value.toIntOrNull() ?: throw FramingException("non-integer Content-Length: '$value'")
        if (contentLength < 0) throw FramingException("negative Content-Length: $contentLength")
      }
      // Other headers (Content-Type, etc.) are explicitly ignored per
      // PROTOCOL.md § 1.
    }
    if (contentLength < 0) throw FramingException("missing Content-Length header")
    val payload = ByteArray(contentLength)
    var off = 0
    while (off < contentLength) {
      val n = input.read(payload, off, contentLength - off)
      if (n < 0) throw FramingException("EOF mid-payload after $off/$contentLength bytes")
      off += n
    }
    return payload
  }

  private fun readHeaderLine(buf: ByteArrayOutputStream): String? {
    buf.reset()
    while (true) {
      val b = input.read()
      if (b < 0) {
        return if (buf.size() == 0) null else buf.toString(Charsets.US_ASCII.name())
      }
      if (b == '\n'.code) {
        // Strip trailing \r if present.
        val bytes = buf.toByteArray()
        val end =
          if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1
          else bytes.size
        return String(bytes, 0, end, Charsets.US_ASCII)
      }
      buf.write(b)
    }
  }
}

// ---------------------------------------------------------------------------
// Tiny JSON object builder — avoids a kotlinx-serialization dependency on
// `kotlinx.serialization.json.buildJsonObject` import noise above. Kept local
// so the imports list at the top of the file stays compact.
// ---------------------------------------------------------------------------

private fun buildJsonObject(block: MutableMap<String, JsonElement>.() -> Unit): JsonObject {
  val map = LinkedHashMap<String, JsonElement>()
  map.block()
  return JsonObject(map)
}
