<!--
  GENERATED FILE — do not edit by hand.

  Source of truth: DaemonProperties in
  daemon/core/src/main/kotlin/ee/schimke/composeai/daemon/config/DaemonProperties.kt
  Regenerate:      ./gradlew :daemon:core:test --tests '*DaemonPropertiesDocTest*' -Pcomposeai.docs.regenerate=true
-->

# Preview daemon — tunables

Every `composeai.daemon.*` system property the daemon and its launch descriptor understand,
generated from the typed registry so the list cannot drift from the code that reads it.

Pass one with `-D<name>=<value>` on the daemon JVM. The Gradle-facing knobs (`maxHeapMb`, `warmSpare`,
`maxRendersPerSandbox`, `backgroundSandboxBoot`) are normally set through the `composePreview.daemon { … }`
DSL rather than by hand — see [CONFIG.md](CONFIG.md).

"Default" is the value used when the property is unset **or** unparseable: a typo never silently
flips a knob.

## Lifecycle and timeouts

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.metrics.everyRenders` | Int | `1` | Report the structured heap and sandbox-age metrics on the first render and every N renders thereafter. Unmeasured renders retain timing but omit the structured metrics block. Values below 1 use 1. Measuring requests no garbage collection. |
| `composeai.daemon.maxConcurrentRenders` | Int | `0` | How many plain `renderNow` renders run at once; the rest wait in priority order (focused, then visible, then the others). 0 means one fewer than the available processors, so a compile is never starved by renders. |
| `composeai.daemon.idleGcMs` | Long | `2000` | Run one garbage collection once no render has completed for this many milliseconds, so an idle daemon gives memory back without a collection between a save and its pixels. 0 disables it. |
| `composeai.daemon.gcEveryRenders` | Int | `100` | Also run one garbage collection, off the render thread, after every this many completed renders. A daemon rendering back-to-back never goes idle, and native memory (Skia bitmaps, Robolectric's native libraries) is released only once a collection reaches the small JVM objects that own it, so without this bound a batch can outgrow its host. 0 disables it. |
| `composeai.daemon.idleTimeoutMs` | Long | `5000` | How long the daemon waits after its last client disconnects before exiting. |
| `composeai.daemon.socketPath` | path | unset | Serve successive clients over a Unix domain socket at this path instead of one client over stdio, keeping the host and its warm sandboxes between them. Unset serves stdio. |
| `composeai.daemon.keepAliveIdleMs` | Long | `300000` | With `composeai.daemon.socketPath` set, how long the daemon stays up with no client connected before it shuts down. |
| `composeai.daemon.renderTimeoutMs` | Long | `300000` | Initial per-render `host.submit` timeout, before `initialize.options.maxRenderMs` lands. Non-positive values keep the default. |
| `composeai.daemon.classpathDirtyGraceMs` | Long | `2000` | Grace window after a classpath-dirty signal before the daemon acts on it. See PROTOCOL.md § 6. |
| `composeai.daemon.dataFetchRerenderBudgetMs` | Long | `30000` | Budget for the re-render a `data/fetch` may trigger. See DATA-PRODUCTS.md § Re-render semantics. |
| `composeai.daemon.discoveryWatchdogMs` | Long | `1500` | Window between `fileChanged({kind:source})` and the deferred discovery scan. |
| `composeai.daemon.interactive.idleLeaseMs` | Long | `60000` | Idle lease before a held interactive session auto-closes. |
| `composeai.daemon.sandboxBootTimeoutMs` | Long | `600000` | Deadline for a Robolectric sandbox bootstrap. The default covers a cold `android-all-instrumented` download; warm boots are 5–15s. |

## Classpath and discovery

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.userClassDirs` | path list | empty | `File.pathSeparator`-delimited user-class directories the child-first loader serves. |
| `composeai.daemon.sourceDirs` | path list | empty | `File.pathSeparator`-delimited source directories owned by this module; incremental discovery skips `fileChanged` paths outside them. |
| `composeai.daemon.userClassPackages` | path list | empty | Packages excluded from Robolectric instrumentation and served from the user classloader. |
| `composeai.daemon.tipReload` | Boolean | `false` | Whether a user-class swap keeps the first loader warm and reloads only the changed classes and the classes that reference them (docs/daemon/CLASSLOADER.md). |
| `composeai.daemon.appCompose` | String | `auto` | Whose Compose runs when the user classpath carries one: `auto` (the app's when newer or unversioned), `app` (always the app's) or `daemon` (always the bundled one). See docs/daemon/CLASSLOADER.md. |
| `composeai.daemon.cheapSignalFiles` | path list | empty | Files whose mtime/size form the cheap classpath-dirty signal. |
| `composeai.daemon.previewsJsonPath` | path | unset | Absolute path to the `previews.json` manifest. Unset boots with an empty preview index. |

## History

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.historyDir` | path | unset | Render-history archive directory. Unset disables history entirely. |
| `composeai.daemon.workspaceRoot` | path | unset | Repository root used for git provenance. Defaults to the daemon JVM's working directory. |
| `composeai.daemon.moduleId` | String | unset | Gradle project path stamped into every history entry's `module` field. |
| `composeai.daemon.gitRefHistory` | list | empty | Reporting refs wired as read-only history sources, e.g. `refs/heads/preview/main`. |
| `composeai.daemon.gitRefHistorySyncMode` | String | `READ_ONLY` | Sync mode for the reporting refs: `READ_ONLY`, `WRITE_LOCAL` or `WRITE_PUSH`. |
| `composeai.daemon.gitRefHistoryDebounceMs` | Long | `1000` | Debounce window coalescing a render burst into one reporting-branch commit. `0` disables. |
| `composeai.daemon.gitRefHistoryPublishPolicy` | String | `cleanOnBranch` | Which renders reach the reporting branch: `all`, or `cleanOnBranch` (the default). |
| `composeai.daemon.history.maxEntriesPerPreview` | Int | `50` | Prune knob — entries retained per preview. `0` or negative disables this knob. |
| `composeai.daemon.history.maxAgeDays` | Int | `14` | Prune knob — maximum entry age in days. `0` or negative disables this knob. |
| `composeai.daemon.history.maxTotalSizeBytes` | Long | `500000000` | Prune knob — total archive size ceiling in bytes. `0` or negative disables this knob. |
| `composeai.daemon.history.autoPruneIntervalMs` | Long | `3600000` | Prune knob — auto-prune scheduler period. `0` or negative disables the scheduler. |

## Sandbox pool

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.sandboxCount` | Int | `1` | In-JVM Robolectric sandbox slots. Set by the supervisor to `1 + replicasPerDaemon`. The Android daemon main derives a larger default (5) when `warmSpare` is on; this default applies to every other reader. |
| `composeai.daemon.warmSpare` | Boolean | `true` | Whether the pool keeps a warm spare sandbox so recycle is an atomic swap. |
| `composeai.daemon.backgroundSandboxBoot` | Boolean | `false` | Whether `initialize` may return once the first sandbox is ready, the rest booting behind it. The Gradle-plugin descriptor sets this `true`; the raw sysprop default is off. |
| `composeai.daemon.warmRenderOnBoot` | Boolean | `true` | Whether each background-booted slot performs a boot-time warm render. |
| `composeai.daemon.useConsumerApplication` | Boolean | `false` | Whether Robolectric instantiates the consumer manifest's `Application` instead of the pinned `android.app.Application` stub. |
| `composeai.daemon.sandboxSdk` | Int | `35` | Android API level the Robolectric sandbox boots. Clamped to 35 below JDK 21, where Robolectric refuses API 36+. |
| `composeai.daemon.maxRendersPerSandbox` | Int | `1000` | Renders a sandbox handles before it is recycled regardless of drift signals. |
| `composeai.daemon.maxHeapMb` | Int | `1024` | Post-GC heap ceiling for the daemon JVM, in MiB. Also becomes `-Xmx`. |
| `composeai.daemon.sandboxWorker.port` | Int | `0` | Loopback port a spawned sandbox worker connects back on. Set by `SandboxProcessPool`; `SandboxWorkerMain` fails fast when unset. |
| `composeai.daemon.sandboxWorker.slot` | Int | `0` | Pool slot index a spawned sandbox worker owns. Set by `SandboxProcessPool`. |
| `composeai.daemon.sandboxWorker.spare` | Boolean | `false` | Whether `SandboxWorkerMain` runs as a pre-booted spare: it boots and warm-renders with no catalog, then listens on a loopback port for the daemon that adopts it. Set by the spare pool that spawns it. |
| `composeai.daemon.sandboxWorker.spares` | list | empty | Loopback ports of pre-booted spare workers reserved for this daemon, adopted by `SandboxProcessPool` ahead of any cold worker boot. Set by the spare pool at launch. |
| `composeai.daemon.lazyInProcessSandbox` | Boolean | `false` | When the daemon adopted spare workers, whether its own in-process sandbox (slot 0) boots only on demand — a held interactive session, a `@PreviewParameter` enumeration, or every worker gone — instead of in the background. Saves a boot and a sandbox's memory per daemon; costs one slot of render capacity until something needs slot 0. |
| `composeai.daemon.onDemandWorkerBoot` | Boolean | `false` | With background boot, whether the worker sandboxes (slots 1..N-1) wait to boot until something needs them — two different previews rendering at once, or a held interactive session — instead of booting behind slot 0 at start. An agent's edit loop renders one preview at a time, and N background Robolectric boots competed with its first compile and render; the first grid render pays the boots instead. |
| `composeai.daemon.poolBootCompileYieldMaxMs` | Long | `60000` | With background boot, how long the pool waits, before it starts each worker sandbox's boot or boot-time warm render, for an in-process `compileSources` or `compileWarmUp` to finish, so the edit loop gets the CPU first. A boot already running is not paused. 0 disables the wait. |
| `composeai.daemon.poolBootCompileQuietMs` | Long | `3000` | How long after an in-process compile ends the pool keeps waiting before the next worker boot step (see `poolBootCompileYieldMaxMs`), so the render that follows the compile, and the next edit of a burst, get the CPU too. |

## Tracing and diagnostics

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.startupQuiet` | Boolean | `false` | Suppress startup-timing marks on stderr. Marks are still buffered for the summary. |
| `composeai.daemon.atrace` | Boolean | `false` | Mirror render trace sections into `android.os.Trace`. |
| `composeai.daemon.perfettoTrace` | Boolean | `false` | Emit a Perfetto trace for each render. Set from the Gradle plugin's daemon DSL. |
| `composeai.daemon.compositionTrace` | Boolean | `false` | Enable Compose composition tracing in the render extension. |
| `composeai.daemon.recordingsDir` | path | unset | Where interactive recordings are written. Unset falls back to a sibling of the render output directory. |

## Bundle IR replay

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.bundleManifestPath` | path | unset | Portable-bundle manifest backing IR replay. Both this and `irDir` must be set. |
| `composeai.daemon.irDir` | path | unset | Directory holding the bundle's serialised preview IR. |

## Data products

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.resDirs` | path list | empty | Android resource directories the resource / i18n data products read. |
| `composeai.daemon.defaultLocale` | String | unset | Locale treated as the source language by the i18n translations data product. |
| `composeai.daemon.postCaptureKinds` | list | empty | Opt-in allowlist of data-product kinds the post-capture processors write on every render (`compose/semantics`, `compose/semantics-wireframe`, `layout/inspector`, `compose/figma-svg`). When set, every other post-capture processor runs only for a render whose subscriptions, `attachDataProducts` or `data/fetch` ask for its kind. Empty keeps every processor's default. For batch clients that read a fixed set of sidecars off disk, such as `bundle pack --with-semantics`. |

## Launch descriptor (set by the Gradle plugin)

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.protocolVersion` | String | unset | Daemon protocol version stamped by the Gradle plugin's launch descriptor. |
| `composeai.daemon.modulePath` | String | unset | Gradle project path of the module the daemon serves. |
| `composeai.daemon.moduleProjectDir` | path | unset | Absolute project directory of the module the daemon serves. |

## In-process compile (BTA)

| Property | Type | Default | Effect |
| --- | --- | --- | --- |
| `composeai.daemon.bta.implClasspath` | path list | empty | Build Tools API implementation JARs loaded into BTA's isolated classloader. |
| `composeai.daemon.bta.compileClasspath` | path list | empty | Compile classpath for stage-2 compiles. |
| `composeai.daemon.bta.compilerPlugins` | path list | empty | Compiler-plugin JARs (Compose, serialization, …) passed to the in-process compile. |
| `composeai.daemon.bta.moduleName` | String | unset | Kotlin module name for stage-2 compiles. |
| `composeai.daemon.bta.outputDir` | path | unset | Class output directory for stage-2 compiles. |
| `composeai.daemon.bta.icWorkingDir` | path | unset | Incremental-compilation working directory for stage-2 compiles. |
| `composeai.daemon.bta.ineligibilityReason` | String | unset | Why the Gradle plugin ruled this module out of in-process compile; surfaced in diagnostics. |
| `composeai.daemon.bta.jvmTarget` | String | unset | JVM bytecode target (for example `17` or `21`) for stage-2 in-process compiles; defaults to `17` when omitted or unrecognized. |
| `composeai.daemon.warmCompile` | Boolean | `true` | Whether `compileSources` first tries the warm compiler, which keeps the class path's compiler state across edits and recompiles only the changed files; edits it cannot prove local, and Kotlin versions it is not built for, fall back to the Build Tools API. `false` always uses the Build Tools API (docs/daemon/WARM-COMPILE.md). |
