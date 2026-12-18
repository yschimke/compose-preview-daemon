package ee.schimke.composeai.daemon.config

import ee.schimke.composeai.daemon.compile.DefaultBtaCompileService
import java.io.File

/**
 * The one place every `composeai.daemon.*` system property is declared.
 *
 * Before this registry each knob was a bare `System.getProperty("composeai.daemon.…")` at its point
 * of use, with its default and its parsing inline. That made the set an *unversioned public API
 * surface* nobody could enumerate: the names were string literals invisible to the ABI validator,
 * and a rename was a silent behaviour change rather than a compile error.
 *
 * Three things follow from declaring them here instead:
 * - **Enumerable.** [DaemonProperties.ALL] is the complete list, and `docs/daemon/TUNABLES.md` is
 *   generated from it (see `DaemonPropertiesDocTest`) rather than hand-maintained.
 * - **Typed.** Each entry states its type, its default and how a raw string becomes a value, so
 *   `daemon.idleTimeoutMs` parses the same way everywhere it is read.
 * - **Renameable.** Call sites reference `DaemonProperties.Names.…`, so a rename is a compile
 *   error.
 *
 * `DaemonPropertyRegistryTest` pins the invariant that no `"composeai.daemon.…"` literal is left in
 * `daemon/` outside this file.
 *
 * ### Producer-only entries
 *
 * Some entries are written by the Gradle plugin's daemon launch descriptor and read outside
 * `daemon/` (the `bta.*` compile inputs, the descriptor's `maxHeapMb` / `warmSpare` echo, the data
 * connectors' `resDirs` / `defaultLocale`). They are declared here too — the point of the registry
 * is that the *name space* is enumerable, not just the half this module happens to read.
 */
public sealed class DaemonProperty<T>(
  /** The system-property name, e.g. `composeai.daemon.idleTimeoutMs`. */
  public val name: String,
  /** The value used when the property is unset or unparseable. */
  public val defaultValue: T,
  /** One-line description, rendered into the generated tunables table. */
  public val doc: String,
  /** Which area of the daemon this knob belongs to; groups the generated table. */
  public val group: String,
) {
  /** Type name for the generated table (`Boolean`, `Long`, `path list`, …). */
  public abstract val typeLabel: String

  /** Parses a raw property value; `null` (unset) and unparseable input both yield the default. */
  public abstract fun parse(raw: String?): T

  /**
   * The inverse of [parse]: a value as the string a launcher puts after `-D<name>=`.
   *
   * This exists so the *producer* side of the namespace gets the guarantee the consumer side
   * already had. Without it a caller building a launch descriptor hand-writes both the name and the
   * encoding — which is how `userClassDirs` came to be joined with `File.pathSeparator` by three
   * separate hands in three repositories, each correct only by inspection.
   *
   * `parse(render(v)) == v` holds for every value the daemon would itself produce, and
   * `DaemonPropertyRoundTripTest` pins it across [DaemonProperties.ALL]. It does **not** hold for a
   * value the parser deliberately corrects — an [IntProperty] floored at its minimum parses `0`
   * back as that minimum — because the clamp is the parser doing its job, not the two directions
   * disagreeing.
   *
   * Rendering a null [StringProperty] / [PathProperty] yields the empty string, which is not the
   * same as leaving the property out. A caller that means "unset" omits the entry.
   */
  public abstract fun render(value: T): String

  /** Reads and parses this property. [lookup] is a seam for tests. */
  public fun read(lookup: (String) -> String? = System::getProperty): T = parse(lookup(name))

  /** How the default renders in the generated table. */
  public open val defaultLabel: String
    get() = defaultValue?.let { "`$it`" } ?: "unset"

  override fun toString(): String = "$typeLabel $name (default $defaultValue)"
}

/** A free-form string knob. `null` default means "unset is meaningful". */
public class StringProperty(
  name: String,
  default: String? = null,
  doc: String,
  group: String,
) : DaemonProperty<String?>(name, default, doc, group) {
  override val typeLabel: String = "String"

  override fun parse(raw: String?): String? = raw?.takeIf { it.isNotBlank() } ?: defaultValue

  override fun render(value: String?): String = value ?: ""
}

/** An absolute filesystem path carried as a string. Same parsing as [StringProperty]. */
public class PathProperty(name: String, doc: String, group: String) :
  DaemonProperty<String?>(name, null, doc, group) {
  override val typeLabel: String = "path"

  override fun parse(raw: String?): String? = raw?.takeIf { it.isNotBlank() }

  override fun render(value: String?): String = value ?: ""
}

/**
 * A `File.pathSeparator`-delimited list of paths. Empty when unset — every consumer of these treats
 * "unset" and "empty" alike.
 */
public class PathListProperty(name: String, doc: String, group: String) :
  DaemonProperty<List<String>>(name, emptyList(), doc, group) {
  override val typeLabel: String = "path list"

  override val defaultLabel: String = "empty"

  override fun parse(raw: String?): List<String> =
    raw?.split(File.pathSeparator)?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

  override fun render(value: List<String>): String = value.joinToString(File.pathSeparator)
}

/** A comma/semicolon-separated list. Empty when unset. */
public class CsvListProperty(name: String, doc: String, group: String) :
  DaemonProperty<List<String>>(name, emptyList(), doc, group) {
  override val typeLabel: String = "list"

  override val defaultLabel: String = "empty"

  override fun parse(raw: String?): List<String> =
    raw?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

  override fun render(value: List<String>): String = value.joinToString(",")
}

/**
 * A boolean knob. `true` / `false` are matched case-insensitively; anything else — including an
 * unset property — yields [defaultValue], so a typo never silently flips a default.
 */
public class BooleanProperty(name: String, default: Boolean, doc: String, group: String) :
  DaemonProperty<Boolean>(name, default, doc, group) {
  override val typeLabel: String = "Boolean"

  override fun parse(raw: String?): Boolean =
    when {
      raw == null -> defaultValue
      raw.trim().equals("true", ignoreCase = true) -> true
      raw.trim().equals("false", ignoreCase = true) -> false
      else -> defaultValue
    }

  override fun render(value: Boolean): String = value.toString()
}

/** An integer knob, optionally floored at [min] the way the reading site already coerced it. */
public class IntProperty(
  name: String,
  default: Int,
  doc: String,
  group: String,
  private val min: Int? = null,
) : DaemonProperty<Int>(name, default, doc, group) {
  override val typeLabel: String = "Int"

  override fun parse(raw: String?): Int {
    val parsed = raw?.trim()?.toIntOrNull() ?: defaultValue
    return min?.let { parsed.coerceAtLeast(it) } ?: parsed
  }

  override fun render(value: Int): String = value.toString()
}

/** A millisecond / byte-count knob, optionally floored at [min]. */
public class LongProperty(
  name: String,
  default: Long,
  doc: String,
  group: String,
  private val min: Long? = null,
) : DaemonProperty<Long>(name, default, doc, group) {
  override val typeLabel: String = "Long"

  override fun parse(raw: String?): Long {
    val parsed = raw?.trim()?.toLongOrNull() ?: defaultValue
    return min?.let { parsed.coerceAtLeast(it) } ?: parsed
  }

  override fun render(value: Long): String = value.toString()
}

/**
 * The registry itself. [Names] holds the raw names as `const val` so existing published `const val
 * …_PROP` declarations can delegate to them without changing their ABI (a `const val` initialised
 * from another `const val` still compiles to a `ConstantValue` field); the typed entries below
 * carry the default, the parse and the doc.
 */
public object DaemonProperties {

  /** Group labels — also the section headings of the generated tunables table. */
  private const val G_LIFECYCLE = "Lifecycle and timeouts"
  private const val G_CLASSPATH = "Classpath and discovery"
  private const val G_HISTORY = "History"
  private const val G_SANDBOX = "Sandbox pool"
  private const val G_TRACING = "Tracing and diagnostics"
  private const val G_BUNDLE = "Bundle IR replay"
  private const val G_DATA = "Data products"
  private const val G_DESCRIPTOR = "Launch descriptor (set by the Gradle plugin)"
  private const val G_BTA = "In-process compile (BTA)"

  /**
   * Property names as compile-time constants.
   *
   * Referenced from the published `const val …_PROP` declarations that predate this registry, which
   * must stay `const` to keep their `ConstantValue` ABI.
   */
  public object Names {
    public const val IDLE_TIMEOUT_MS: String = "composeai.daemon.idleTimeoutMs"
    public const val SOCKET_PATH: String = "composeai.daemon.socketPath"
    public const val KEEP_ALIVE_IDLE_MS: String = "composeai.daemon.keepAliveIdleMs"
    public const val METRICS_EVERY_RENDERS: String = "composeai.daemon.metrics.everyRenders"
    public const val IDLE_GC_MS: String = "composeai.daemon.idleGcMs"
    public const val GC_EVERY_RENDERS: String = "composeai.daemon.gcEveryRenders"
    public const val MAX_CONCURRENT_RENDERS: String = "composeai.daemon.maxConcurrentRenders"
    public const val RENDER_TIMEOUT_MS: String = "composeai.daemon.renderTimeoutMs"
    public const val CLASSPATH_DIRTY_GRACE_MS: String = "composeai.daemon.classpathDirtyGraceMs"
    public const val DATA_FETCH_RERENDER_BUDGET_MS: String =
      "composeai.daemon.dataFetchRerenderBudgetMs"
    public const val DISCOVERY_WATCHDOG_MS: String = "composeai.daemon.discoveryWatchdogMs"
    public const val INTERACTIVE_IDLE_LEASE_MS: String = "composeai.daemon.interactive.idleLeaseMs"
    public const val SANDBOX_BOOT_TIMEOUT_MS: String = "composeai.daemon.sandboxBootTimeoutMs"

    public const val USER_CLASS_DIRS: String = "composeai.daemon.userClassDirs"
    public const val SOURCE_DIRS: String = "composeai.daemon.sourceDirs"
    public const val USER_CLASS_PACKAGES: String = "composeai.daemon.userClassPackages"
    public const val TIP_RELOAD: String = "composeai.daemon.tipReload"
    public const val APP_COMPOSE: String = "composeai.daemon.appCompose"
    public const val CHEAP_SIGNAL_FILES: String = "composeai.daemon.cheapSignalFiles"
    public const val PREVIEWS_JSON_PATH: String = "composeai.daemon.previewsJsonPath"

    public const val HISTORY_DIR: String = "composeai.daemon.historyDir"
    public const val WORKSPACE_ROOT: String = "composeai.daemon.workspaceRoot"
    public const val MODULE_ID: String = "composeai.daemon.moduleId"
    public const val GIT_REF_HISTORY: String = "composeai.daemon.gitRefHistory"
    public const val GIT_REF_HISTORY_SYNC_MODE: String = "composeai.daemon.gitRefHistorySyncMode"
    public const val GIT_REF_HISTORY_DEBOUNCE_MS: String =
      "composeai.daemon.gitRefHistoryDebounceMs"
    public const val GIT_REF_HISTORY_PUBLISH_POLICY: String =
      "composeai.daemon.gitRefHistoryPublishPolicy"
    public const val HISTORY_MAX_ENTRIES_PER_PREVIEW: String =
      "composeai.daemon.history.maxEntriesPerPreview"
    public const val HISTORY_MAX_AGE_DAYS: String = "composeai.daemon.history.maxAgeDays"
    public const val HISTORY_MAX_TOTAL_SIZE_BYTES: String =
      "composeai.daemon.history.maxTotalSizeBytes"
    public const val HISTORY_AUTO_PRUNE_INTERVAL_MS: String =
      "composeai.daemon.history.autoPruneIntervalMs"

    public const val SANDBOX_COUNT: String = "composeai.daemon.sandboxCount"
    public const val WARM_SPARE: String = "composeai.daemon.warmSpare"
    public const val BACKGROUND_SANDBOX_BOOT: String = "composeai.daemon.backgroundSandboxBoot"
    public const val WARM_RENDER_ON_BOOT: String = "composeai.daemon.warmRenderOnBoot"
    public const val USE_CONSUMER_APPLICATION: String = "composeai.daemon.useConsumerApplication"
    public const val SANDBOX_SDK: String = "composeai.daemon.sandboxSdk"
    public const val MAX_RENDERS_PER_SANDBOX: String = "composeai.daemon.maxRendersPerSandbox"
    public const val MAX_HEAP_MB: String = "composeai.daemon.maxHeapMb"
    public const val SANDBOX_WORKER_PORT: String = "composeai.daemon.sandboxWorker.port"
    public const val SANDBOX_WORKER_SLOT: String = "composeai.daemon.sandboxWorker.slot"
    public const val SANDBOX_WORKER_SPARE: String = "composeai.daemon.sandboxWorker.spare"
    public const val SANDBOX_WORKER_SPARES: String = "composeai.daemon.sandboxWorker.spares"
    public const val LAZY_IN_PROCESS_SANDBOX: String = "composeai.daemon.lazyInProcessSandbox"
    public const val ON_DEMAND_WORKER_BOOT: String = "composeai.daemon.onDemandWorkerBoot"
    public const val POOL_BOOT_COMPILE_YIELD_MAX_MS: String =
      "composeai.daemon.poolBootCompileYieldMaxMs"
    public const val POOL_BOOT_COMPILE_QUIET_MS: String = "composeai.daemon.poolBootCompileQuietMs"

    public const val STARTUP_QUIET: String = "composeai.daemon.startupQuiet"
    public const val ATRACE: String = "composeai.daemon.atrace"
    public const val PERFETTO_TRACE: String = "composeai.daemon.perfettoTrace"
    public const val COMPOSITION_TRACE: String = "composeai.daemon.compositionTrace"
    public const val RECORDINGS_DIR: String = "composeai.daemon.recordingsDir"

    public const val BUNDLE_MANIFEST_PATH: String = "composeai.daemon.bundleManifestPath"
    public const val IR_DIR: String = "composeai.daemon.irDir"

    public const val RES_DIRS: String = "composeai.daemon.resDirs"
    public const val DEFAULT_LOCALE: String = "composeai.daemon.defaultLocale"
    public const val POST_CAPTURE_KINDS: String = "composeai.daemon.postCaptureKinds"

    public const val PROTOCOL_VERSION: String = "composeai.daemon.protocolVersion"
    public const val MODULE_PATH: String = "composeai.daemon.modulePath"
    public const val MODULE_PROJECT_DIR: String = "composeai.daemon.moduleProjectDir"

    // Spelled once, in `:daemon-compile`, which reads them and cannot see this registry (it is
    // below `:daemon:core`). Registered here by reference so the table and the lookups agree.
    public const val BTA_IMPL_CLASSPATH: String = DefaultBtaCompileService.SYSPROP_IMPL_CLASSPATH
    public const val BTA_COMPILE_CLASSPATH: String =
      DefaultBtaCompileService.SYSPROP_COMPILE_CLASSPATH
    public const val BTA_COMPILER_PLUGINS: String =
      DefaultBtaCompileService.SYSPROP_COMPILER_PLUGINS
    public const val BTA_MODULE_NAME: String = DefaultBtaCompileService.SYSPROP_MODULE_NAME
    public const val BTA_OUTPUT_DIR: String = DefaultBtaCompileService.SYSPROP_OUTPUT_DIR
    public const val BTA_IC_WORKING_DIR: String = DefaultBtaCompileService.SYSPROP_IC_WORKING_DIR
    public const val BTA_INELIGIBILITY_REASON: String =
      DefaultBtaCompileService.SYSPROP_INELIGIBILITY_REASON
    public const val BTA_JVM_TARGET: String = DefaultBtaCompileService.SYSPROP_JVM_TARGET
    public const val WARM_COMPILE: String = "composeai.daemon.warmCompile"
  }

  // ---- Lifecycle and timeouts ---------------------------------------------------------------

  public val metricsEveryRenders: IntProperty =
    IntProperty(
      Names.METRICS_EVERY_RENDERS,
      1,
      "Report the structured heap and sandbox-age metrics on the first render and every N " +
        "renders thereafter. Unmeasured renders retain timing but omit the structured metrics " +
        "block. Values below 1 use 1. Measuring requests no garbage collection.",
      G_LIFECYCLE,
      min = 1,
    )

  public val maxConcurrentRenders: IntProperty =
    IntProperty(
      Names.MAX_CONCURRENT_RENDERS,
      0,
      "How many plain `renderNow` renders run at once; the rest wait in priority order (focused, " +
        "then visible, then the others). 0 means one fewer than the available processors, so a " +
        "compile is never starved by renders.",
      G_LIFECYCLE,
      min = 0,
    )

  public val idleGcMs: LongProperty =
    LongProperty(
      Names.IDLE_GC_MS,
      2_000L,
      "Run one garbage collection once no render has completed for this many milliseconds, so " +
        "an idle daemon gives memory back without a collection between a save and its pixels. " +
        "0 disables it.",
      G_LIFECYCLE,
      min = 0L,
    )

  public val gcEveryRenders: IntProperty =
    IntProperty(
      Names.GC_EVERY_RENDERS,
      100,
      "Also run one garbage collection, off the render thread, after every this many completed " +
        "renders. A daemon rendering back-to-back never goes idle, and native memory (Skia " +
        "bitmaps, Robolectric's native libraries) is released only once a collection reaches the " +
        "small JVM objects that own it, so without this bound a batch can outgrow its host. " +
        "0 disables it.",
      G_LIFECYCLE,
      min = 0,
    )

  public val idleTimeoutMs: LongProperty =
    LongProperty(
      Names.IDLE_TIMEOUT_MS,
      5_000L,
      "How long the daemon waits after its last client disconnects before exiting.",
      G_LIFECYCLE,
    )

  public val socketPath: PathProperty =
    PathProperty(
      Names.SOCKET_PATH,
      "Serve successive clients over a Unix domain socket at this path instead of one client over " +
        "stdio, keeping the host and its warm sandboxes between them. Unset serves stdio.",
      G_LIFECYCLE,
    )

  public val keepAliveIdleMs: LongProperty =
    LongProperty(
      Names.KEEP_ALIVE_IDLE_MS,
      5 * 60_000L,
      "With `composeai.daemon.socketPath` set, how long the daemon stays up with no client connected before it " +
        "shuts down.",
      G_LIFECYCLE,
      min = 1_000L,
    )

  public val renderTimeoutMs: LongProperty =
    LongProperty(
      Names.RENDER_TIMEOUT_MS,
      5 * 60_000L,
      "Initial per-render `host.submit` timeout, before `initialize.options.maxRenderMs` lands. " +
        "Non-positive values keep the default.",
      G_LIFECYCLE,
    )

  public val classpathDirtyGraceMs: LongProperty =
    LongProperty(
      Names.CLASSPATH_DIRTY_GRACE_MS,
      2_000L,
      "Grace window after a classpath-dirty signal before the daemon acts on it. " +
        "See PROTOCOL.md § 6.",
      G_LIFECYCLE,
    )

  public val dataFetchRerenderBudgetMs: LongProperty =
    LongProperty(
      Names.DATA_FETCH_RERENDER_BUDGET_MS,
      30_000L,
      "Budget for the re-render a `data/fetch` may trigger. See DATA-PRODUCTS.md § Re-render " +
        "semantics.",
      G_LIFECYCLE,
    )

  public val discoveryWatchdogMs: LongProperty =
    LongProperty(
      Names.DISCOVERY_WATCHDOG_MS,
      1_500L,
      "Window between `fileChanged({kind:source})` and the deferred discovery scan.",
      G_LIFECYCLE,
    )

  public val interactiveIdleLeaseMs: LongProperty =
    LongProperty(
      Names.INTERACTIVE_IDLE_LEASE_MS,
      60_000L,
      "Idle lease before a held interactive session auto-closes.",
      G_LIFECYCLE,
    )

  public val sandboxBootTimeoutMs: LongProperty =
    LongProperty(
      Names.SANDBOX_BOOT_TIMEOUT_MS,
      10L * 60L * 1000L,
      "Deadline for a Robolectric sandbox bootstrap. The default covers a cold " +
        "`android-all-instrumented` download; warm boots are 5–15s.",
      G_LIFECYCLE,
    )

  // ---- Classpath and discovery --------------------------------------------------------------

  public val userClassDirs: PathListProperty =
    PathListProperty(
      Names.USER_CLASS_DIRS,
      "`File.pathSeparator`-delimited user-class directories the child-first loader serves.",
      G_CLASSPATH,
    )

  public val sourceDirs: PathListProperty =
    PathListProperty(
      Names.SOURCE_DIRS,
      "`File.pathSeparator`-delimited source directories owned by this module; incremental " +
        "discovery skips `fileChanged` paths outside them.",
      G_CLASSPATH,
    )

  public val userClassPackages: PathListProperty =
    PathListProperty(
      Names.USER_CLASS_PACKAGES,
      "Packages excluded from Robolectric instrumentation and served from the user classloader.",
      G_CLASSPATH,
    )

  public val tipReload: BooleanProperty =
    BooleanProperty(
      Names.TIP_RELOAD,
      false,
      "Whether a user-class swap keeps the first loader warm and reloads only the changed " +
        "classes and the classes that reference them (docs/daemon/CLASSLOADER.md).",
      G_CLASSPATH,
    )

  public val appCompose: StringProperty =
    StringProperty(
      Names.APP_COMPOSE,
      "auto",
      "Whose Compose runs when the user classpath carries one: `auto` (the app's when newer or " +
        "unversioned), `app` (always the app's) or `daemon` (always the bundled one). " +
        "See docs/daemon/CLASSLOADER.md.",
      G_CLASSPATH,
    )

  public val cheapSignalFiles: PathListProperty =
    PathListProperty(
      Names.CHEAP_SIGNAL_FILES,
      "Files whose mtime/size form the cheap classpath-dirty signal.",
      G_CLASSPATH,
    )

  public val previewsJsonPath: PathProperty =
    PathProperty(
      Names.PREVIEWS_JSON_PATH,
      "Absolute path to the `previews.json` manifest. Unset boots with an empty preview index.",
      G_CLASSPATH,
    )

  // ---- History ------------------------------------------------------------------------------

  public val historyDir: PathProperty =
    PathProperty(
      Names.HISTORY_DIR,
      "Render-history archive directory. Unset disables history entirely.",
      G_HISTORY,
    )

  public val workspaceRoot: PathProperty =
    PathProperty(
      Names.WORKSPACE_ROOT,
      "Repository root used for git provenance. Defaults to the daemon JVM's working directory.",
      G_HISTORY,
    )

  public val moduleId: StringProperty =
    StringProperty(
      Names.MODULE_ID,
      null,
      "Gradle project path stamped into every history entry's `module` field.",
      G_HISTORY,
    )

  public val gitRefHistory: CsvListProperty =
    CsvListProperty(
      Names.GIT_REF_HISTORY,
      "Reporting refs wired as read-only history sources, e.g. `refs/heads/preview/main`.",
      G_HISTORY,
    )

  public val gitRefHistorySyncMode: StringProperty =
    StringProperty(
      Names.GIT_REF_HISTORY_SYNC_MODE,
      "READ_ONLY",
      "Sync mode for the reporting refs: `READ_ONLY`, `WRITE_LOCAL` or `WRITE_PUSH`.",
      G_HISTORY,
    )

  public val gitRefHistoryDebounceMs: LongProperty =
    LongProperty(
      Names.GIT_REF_HISTORY_DEBOUNCE_MS,
      1_000L,
      "Debounce window coalescing a render burst into one reporting-branch commit. `0` disables.",
      G_HISTORY,
      min = 0L,
    )

  public val gitRefHistoryPublishPolicy: StringProperty =
    StringProperty(
      Names.GIT_REF_HISTORY_PUBLISH_POLICY,
      "cleanOnBranch",
      "Which renders reach the reporting branch: `all`, or `cleanOnBranch` (the default).",
      G_HISTORY,
    )

  public val historyMaxEntriesPerPreview: IntProperty =
    IntProperty(
      Names.HISTORY_MAX_ENTRIES_PER_PREVIEW,
      50,
      "Prune knob — entries retained per preview. `0` or negative disables this knob.",
      G_HISTORY,
    )

  public val historyMaxAgeDays: IntProperty =
    IntProperty(
      Names.HISTORY_MAX_AGE_DAYS,
      14,
      "Prune knob — maximum entry age in days. `0` or negative disables this knob.",
      G_HISTORY,
    )

  public val historyMaxTotalSizeBytes: LongProperty =
    LongProperty(
      Names.HISTORY_MAX_TOTAL_SIZE_BYTES,
      500_000_000L,
      "Prune knob — total archive size ceiling in bytes. `0` or negative disables this knob.",
      G_HISTORY,
    )

  public val historyAutoPruneIntervalMs: LongProperty =
    LongProperty(
      Names.HISTORY_AUTO_PRUNE_INTERVAL_MS,
      60L * 60L * 1000L,
      "Prune knob — auto-prune scheduler period. `0` or negative disables the scheduler.",
      G_HISTORY,
    )

  // ---- Sandbox pool -------------------------------------------------------------------------

  public val sandboxCount: IntProperty =
    IntProperty(
      Names.SANDBOX_COUNT,
      1,
      "In-JVM Robolectric sandbox slots. Set by the supervisor to `1 + replicasPerDaemon`. The " +
        "Android daemon main derives a larger default (5) when `warmSpare` is on; this default " +
        "applies to every other reader.",
      G_SANDBOX,
      min = 1,
    )

  public val warmSpare: BooleanProperty =
    BooleanProperty(
      Names.WARM_SPARE,
      true,
      "Whether the pool keeps a warm spare sandbox so recycle is an atomic swap.",
      G_SANDBOX,
    )

  public val backgroundSandboxBoot: BooleanProperty =
    BooleanProperty(
      Names.BACKGROUND_SANDBOX_BOOT,
      false,
      "Whether `initialize` may return once the first sandbox is ready, the rest booting behind " +
        "it. The Gradle-plugin descriptor sets this `true`; the raw sysprop default is off.",
      G_SANDBOX,
    )

  public val warmRenderOnBoot: BooleanProperty =
    BooleanProperty(
      Names.WARM_RENDER_ON_BOOT,
      true,
      "Whether each background-booted slot performs a boot-time warm render.",
      G_SANDBOX,
    )

  public val useConsumerApplication: BooleanProperty =
    BooleanProperty(
      Names.USE_CONSUMER_APPLICATION,
      false,
      "Whether Robolectric instantiates the consumer manifest's `Application` instead of the " +
        "pinned `android.app.Application` stub.",
      G_SANDBOX,
    )

  public val sandboxSdk: IntProperty =
    IntProperty(
      Names.SANDBOX_SDK,
      35,
      "Android API level the Robolectric sandbox boots. Clamped to 35 below JDK 21, where " +
        "Robolectric refuses API 36+.",
      G_SANDBOX,
      min = 21,
    )

  public val maxRendersPerSandbox: IntProperty =
    IntProperty(
      Names.MAX_RENDERS_PER_SANDBOX,
      1_000,
      "Renders a sandbox handles before it is recycled regardless of drift signals.",
      G_SANDBOX,
      min = 1,
    )

  public val maxHeapMb: IntProperty =
    IntProperty(
      Names.MAX_HEAP_MB,
      1_024,
      "Post-GC heap ceiling for the daemon JVM, in MiB. Also becomes `-Xmx`.",
      G_SANDBOX,
    )

  public val sandboxWorkerPort: IntProperty =
    IntProperty(
      Names.SANDBOX_WORKER_PORT,
      0,
      "Loopback port a spawned sandbox worker connects back on. Set by `SandboxProcessPool`; " +
        "`SandboxWorkerMain` fails fast when unset.",
      G_SANDBOX,
    )

  public val sandboxWorkerSlot: IntProperty =
    IntProperty(
      Names.SANDBOX_WORKER_SLOT,
      0,
      "Pool slot index a spawned sandbox worker owns. Set by `SandboxProcessPool`.",
      G_SANDBOX,
    )

  public val sandboxWorkerSpare: BooleanProperty =
    BooleanProperty(
      Names.SANDBOX_WORKER_SPARE,
      false,
      "Whether `SandboxWorkerMain` runs as a pre-booted spare: it boots and warm-renders with no " +
        "catalog, then listens on a loopback port for the daemon that adopts it. Set by the " +
        "spare pool that spawns it.",
      G_SANDBOX,
    )

  public val sandboxWorkerSpares: CsvListProperty =
    CsvListProperty(
      Names.SANDBOX_WORKER_SPARES,
      "Loopback ports of pre-booted spare workers reserved for this daemon, adopted by " +
        "`SandboxProcessPool` ahead of any cold worker boot. Set by the spare pool at launch.",
      G_SANDBOX,
    )

  public val onDemandWorkerBoot: BooleanProperty =
    BooleanProperty(
      Names.ON_DEMAND_WORKER_BOOT,
      false,
      "With background boot, whether the worker sandboxes (slots 1..N-1) wait to boot until " +
        "something needs them — two different previews rendering at once, or a held interactive " +
        "session — instead of booting behind slot 0 at start. An agent's edit loop renders one " +
        "preview at a time, and N background Robolectric boots competed with its first compile " +
        "and render; the first grid render pays the boots instead.",
      G_SANDBOX,
    )

  public val poolBootCompileYieldMaxMs: LongProperty =
    LongProperty(
      Names.POOL_BOOT_COMPILE_YIELD_MAX_MS,
      60_000L,
      "With background boot, how long the pool waits, before it starts each worker sandbox's boot " +
        "or boot-time warm render, for an in-process `compileSources` or `compileWarmUp` to " +
        "finish, so the edit loop gets the CPU first. A boot already running is not paused. " +
        "0 disables the wait.",
      G_SANDBOX,
      min = 0L,
    )

  public val poolBootCompileQuietMs: LongProperty =
    LongProperty(
      Names.POOL_BOOT_COMPILE_QUIET_MS,
      3_000L,
      "How long after an in-process compile ends the pool keeps waiting before the next worker " +
        "boot step (see `poolBootCompileYieldMaxMs`), so the render that follows the compile, and " +
        "the next edit of a burst, get the CPU too.",
      G_SANDBOX,
      min = 0L,
    )

  public val lazyInProcessSandbox: BooleanProperty =
    BooleanProperty(
      Names.LAZY_IN_PROCESS_SANDBOX,
      false,
      "When the daemon adopted spare workers, whether its own in-process sandbox (slot 0) boots " +
        "only on demand — a held interactive session, a `@PreviewParameter` enumeration, or every " +
        "worker gone — instead of in the background. Saves a boot and a sandbox's memory per " +
        "daemon; costs one slot of render capacity until something needs slot 0.",
      G_SANDBOX,
    )

  // ---- Tracing and diagnostics --------------------------------------------------------------

  public val startupQuiet: BooleanProperty =
    BooleanProperty(
      Names.STARTUP_QUIET,
      false,
      "Suppress startup-timing marks on stderr. Marks are still buffered for the summary.",
      G_TRACING,
    )

  public val atrace: BooleanProperty =
    BooleanProperty(
      Names.ATRACE,
      false,
      "Mirror render trace sections into `android.os.Trace`.",
      G_TRACING,
    )

  public val perfettoTrace: BooleanProperty =
    BooleanProperty(
      Names.PERFETTO_TRACE,
      false,
      "Emit a Perfetto trace for each render. Set from the Gradle plugin's daemon DSL.",
      G_TRACING,
    )

  public val compositionTrace: BooleanProperty =
    BooleanProperty(
      Names.COMPOSITION_TRACE,
      false,
      "Enable Compose composition tracing in the render extension.",
      G_TRACING,
    )

  public val recordingsDir: PathProperty =
    PathProperty(
      Names.RECORDINGS_DIR,
      "Where interactive recordings are written. Unset falls back to a sibling of the render " +
        "output directory.",
      G_TRACING,
    )

  // ---- Bundle IR replay ---------------------------------------------------------------------

  public val bundleManifestPath: PathProperty =
    PathProperty(
      Names.BUNDLE_MANIFEST_PATH,
      "Portable-bundle manifest backing IR replay. Both this and `irDir` must be set.",
      G_BUNDLE,
    )

  public val irDir: PathProperty =
    PathProperty(Names.IR_DIR, "Directory holding the bundle's serialised preview IR.", G_BUNDLE)

  // ---- Data products ------------------------------------------------------------------------

  public val resDirs: PathListProperty =
    PathListProperty(
      Names.RES_DIRS,
      "Android resource directories the resource / i18n data products read.",
      G_DATA,
    )

  public val defaultLocale: StringProperty =
    StringProperty(
      Names.DEFAULT_LOCALE,
      null,
      "Locale treated as the source language by the i18n translations data product.",
      G_DATA,
    )

  public val postCaptureKinds: CsvListProperty =
    CsvListProperty(
      Names.POST_CAPTURE_KINDS,
      "Opt-in allowlist of data-product kinds the post-capture processors write on every render " +
        "(`compose/semantics`, `compose/semantics-wireframe`, `layout/inspector`, " +
        "`compose/figma-svg`). When set, every other post-capture processor runs only for a " +
        "render whose subscriptions, `attachDataProducts` or `data/fetch` ask for its kind. " +
        "Empty keeps every processor's default. For batch clients that read a fixed set of " +
        "sidecars off disk, such as `bundle pack --with-semantics`.",
      G_DATA,
    )

  // ---- Launch descriptor --------------------------------------------------------------------

  public val protocolVersion: StringProperty =
    StringProperty(
      Names.PROTOCOL_VERSION,
      null,
      "Daemon protocol version stamped by the Gradle plugin's launch descriptor.",
      G_DESCRIPTOR,
    )

  public val modulePath: StringProperty =
    StringProperty(
      Names.MODULE_PATH,
      null,
      "Gradle project path of the module the daemon serves.",
      G_DESCRIPTOR,
    )

  public val moduleProjectDir: PathProperty =
    PathProperty(
      Names.MODULE_PROJECT_DIR,
      "Absolute project directory of the module the daemon serves.",
      G_DESCRIPTOR,
    )

  // ---- In-process compile (BTA) -------------------------------------------------------------

  public val btaImplClasspath: PathListProperty =
    PathListProperty(
      Names.BTA_IMPL_CLASSPATH,
      "Build Tools API implementation JARs loaded into BTA's isolated classloader.",
      G_BTA,
    )

  public val btaCompileClasspath: PathListProperty =
    PathListProperty(Names.BTA_COMPILE_CLASSPATH, "Compile classpath for stage-2 compiles.", G_BTA)

  public val btaCompilerPlugins: PathListProperty =
    PathListProperty(
      Names.BTA_COMPILER_PLUGINS,
      "Compiler-plugin JARs (Compose, serialization, …) passed to the in-process compile.",
      G_BTA,
    )

  public val btaModuleName: StringProperty =
    StringProperty(Names.BTA_MODULE_NAME, null, "Kotlin module name for stage-2 compiles.", G_BTA)

  public val btaOutputDir: PathProperty =
    PathProperty(Names.BTA_OUTPUT_DIR, "Class output directory for stage-2 compiles.", G_BTA)

  public val btaIcWorkingDir: PathProperty =
    PathProperty(
      Names.BTA_IC_WORKING_DIR,
      "Incremental-compilation working directory for stage-2 compiles.",
      G_BTA,
    )

  public val btaIneligibilityReason: StringProperty =
    StringProperty(
      Names.BTA_INELIGIBILITY_REASON,
      null,
      "Why the Gradle plugin ruled this module out of in-process compile; surfaced in diagnostics.",
      G_BTA,
    )

  public val btaJvmTarget: StringProperty =
    StringProperty(
      Names.BTA_JVM_TARGET,
      null,
      "JVM bytecode target (for example `17` or `21`) for stage-2 in-process compiles; defaults " +
        "to `17` when omitted or unrecognized.",
      G_BTA,
    )

  public val warmCompile: BooleanProperty =
    BooleanProperty(
      Names.WARM_COMPILE,
      true,
      "Whether `compileSources` first tries the warm compiler, which keeps the class path's " +
        "compiler state across edits and recompiles only the changed files; edits it cannot " +
        "prove local, and Kotlin versions it is not built for, fall back to the Build Tools " +
        "API. `false` always uses the Build Tools API (docs/daemon/WARM-COMPILE.md).",
      G_BTA,
    )

  /**
   * Every declared property, in the order the generated table renders them.
   *
   * `DaemonPropertyRegistryTest` asserts this is complete against the `composeai.daemon.*` literals
   * in the tree, and that the names are unique.
   */
  public val ALL: List<DaemonProperty<*>> =
    listOf(
      metricsEveryRenders,
      maxConcurrentRenders,
      idleGcMs,
      gcEveryRenders,
      idleTimeoutMs,
      socketPath,
      keepAliveIdleMs,
      renderTimeoutMs,
      classpathDirtyGraceMs,
      dataFetchRerenderBudgetMs,
      discoveryWatchdogMs,
      interactiveIdleLeaseMs,
      sandboxBootTimeoutMs,
      userClassDirs,
      sourceDirs,
      userClassPackages,
      tipReload,
      appCompose,
      cheapSignalFiles,
      previewsJsonPath,
      historyDir,
      workspaceRoot,
      moduleId,
      gitRefHistory,
      gitRefHistorySyncMode,
      gitRefHistoryDebounceMs,
      gitRefHistoryPublishPolicy,
      historyMaxEntriesPerPreview,
      historyMaxAgeDays,
      historyMaxTotalSizeBytes,
      historyAutoPruneIntervalMs,
      sandboxCount,
      warmSpare,
      backgroundSandboxBoot,
      warmRenderOnBoot,
      useConsumerApplication,
      sandboxSdk,
      maxRendersPerSandbox,
      maxHeapMb,
      sandboxWorkerPort,
      sandboxWorkerSlot,
      sandboxWorkerSpare,
      sandboxWorkerSpares,
      lazyInProcessSandbox,
      onDemandWorkerBoot,
      poolBootCompileYieldMaxMs,
      poolBootCompileQuietMs,
      startupQuiet,
      atrace,
      perfettoTrace,
      compositionTrace,
      recordingsDir,
      bundleManifestPath,
      irDir,
      resDirs,
      defaultLocale,
      postCaptureKinds,
      protocolVersion,
      modulePath,
      moduleProjectDir,
      btaImplClasspath,
      btaCompileClasspath,
      btaCompilerPlugins,
      btaModuleName,
      btaOutputDir,
      btaIcWorkingDir,
      btaIneligibilityReason,
      btaJvmTarget,
      warmCompile,
    )

  /** [ALL] keyed by property name. */
  public val BY_NAME: Map<String, DaemonProperty<*>> = ALL.associateBy { it.name }

  /** Section order of the generated table. */
  public val GROUPS: List<String> =
    listOf(
      G_LIFECYCLE,
      G_CLASSPATH,
      G_HISTORY,
      G_SANDBOX,
      G_TRACING,
      G_BUNDLE,
      G_DATA,
      G_DESCRIPTOR,
      G_BTA,
    )

  /**
   * Renders the tunables table written to `docs/daemon/TUNABLES.md`. Kept next to the declarations
   * so a new property shows up in the docs the moment it is declared — `DaemonPropertiesDocTest`
   * fails the build when the checked-in file drifts.
   */
  public fun renderMarkdown(): String = buildString {
    appendLine("<!--")
    appendLine("  GENERATED FILE — do not edit by hand.")
    appendLine()
    appendLine("  Source of truth: DaemonProperties in")
    appendLine(
      "  daemon/core/src/main/kotlin/ee/schimke/composeai/daemon/config/DaemonProperties.kt",
    )
    appendLine(
      "  Regenerate:      ./gradlew :daemon:core:test --tests '*DaemonPropertiesDocTest*' " +
        "-Pcomposeai.docs.regenerate=true",
    )
    appendLine("-->")
    appendLine()
    appendLine("# Preview daemon — tunables")
    appendLine()
    appendLine(
      "Every `composeai.daemon.*` system property the daemon and its launch descriptor understand,",
    )
    appendLine(
      "generated from the typed registry so the list cannot drift from the code that reads it.",
    )
    appendLine()
    appendLine(
      "Pass one with `-D<name>=<value>` on the daemon JVM. The Gradle-facing knobs " +
        "(`maxHeapMb`, `warmSpare`,",
    )
    appendLine(
      "`maxRendersPerSandbox`, `backgroundSandboxBoot`) are normally set through the " +
        "`composePreview.daemon { … }`",
    )
    appendLine("DSL rather than by hand — see [CONFIG.md](CONFIG.md).")
    appendLine()
    appendLine(
      "\"Default\" is the value used when the property is unset **or** unparseable: a typo never " +
        "silently",
    )
    appendLine("flips a knob.")
    for (group in GROUPS) {
      val entries = ALL.filter { it.group == group }
      if (entries.isEmpty()) continue
      appendLine()
      appendLine("## $group")
      appendLine()
      appendLine("| Property | Type | Default | Effect |")
      appendLine("| --- | --- | --- | --- |")
      for (property in entries) {
        appendLine(
          "| `${property.name}` | ${property.typeLabel} | ${property.defaultLabel} | ${property.doc} |",
        )
      }
    }
  }
}
