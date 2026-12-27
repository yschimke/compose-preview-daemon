// Daemon module — see docs/daemon/DESIGN.md § 6 for layout, § 9 for the
// sandbox-holder pattern (B1.3), and § 11 for SandboxScope discipline.
//
// Mirrors :renderer-android's plugin and dependency choices intentionally.
// The daemon needs the same Robolectric / Compose / Roborazzi stack on its
// classpath as the existing JUnit render path, because B1.4 (later) duplicates
// the render body into this module. For B1.1–B1.3 the runtime deps are present
// but only the protocol types and the dummy-@Test sandbox holder are used.
//
// **Published to Maven Central** as `ee.schimke.composeai:daemon-android` —
// pairs with `daemon-core` so the Android (Robolectric) daemon backend is
// consumable by coordinate. Single artifact across the supported Compose +
// Roborazzi range; Compose / Roborazzi / UI-test / activity-compose stay
// `compileOnly` and are supplied by the consumer's runtime, same pattern
// `:renderer-android` already uses (see DESIGN.md § 17 for the decision and
// § 19 for the captureToImage fallback if Roborazzi's API ever does break).
// Pre-1.0; expect API breakage across minor versions.

import java.util.concurrent.Callable
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
  id("composeai.base-conventions")
  id("composeai.maven-publishing")
  alias(libs.plugins.android.library)
  alias(libs.plugins.compose.compiler)
  // D-harness.v2 — `PreviewManifestRouter` (mirrors :daemon:desktop's) reads a JSON
  // manifest mapping previewId to RenderSpec for harness-driven real-mode runs. Plugin only adds
  // the @Serializable processor; kotlinx-serialization-json is already on the classpath via
  // `:daemon:core`'s `api(libs.kotlinx.serialization.json)`.
  alias(libs.plugins.kotlin.serialization)
  id("composeai.testballoon-conventions")
}

// The daemon is launched as a local JVM process by the Gradle plugin (or
// directly via the published JAR for embedders), so the older-Kotlin-runtime
// ABI dance done in :renderer-android (via tapmoc.configureKotlinCompatibility)
// is not required here. We get the project's default Kotlin stdlib at runtime.

android {
  namespace = "ee.schimke.composeai.daemon"
  // OkHttp 5.5's Android variant declares minCompileSdk 37. Keep targetSdk/minSdk on the shared
  // convention defaults; compileSdk only controls which APIs are available while compiling.
  compileSdk = 37
  // D-harness.v2 — promote the fixture composables (RedSquare/BlueSquare/GreenSquare/SlowSquare/
  // BoomComposable) from this module's `src/test/...` into a real testFixtures source set so
  // `:daemon:harness`'s test runtime classpath can pull them via
  // `testImplementation(testFixtures(project(":daemon:android")))` — same shape
  // `:daemon:desktop` already uses for the desktop testFixtures.
  //
  // AGP 9 supports test fixtures on android library variants; the testFixtures source set
  // produces a published JAR-shape artefact that JVM consumers (the harness is plain
  // `org.jetbrains.kotlin.jvm`) can consume via the standard `testFixtures(project(...))` accessor.
  testFixtures { enable = true }

  // `NewApi` is mis-calibrated for this module and cannot produce a true positive here.
  //
  // The conventions plugin sets `minSdk = 24`, a floor for code that ships to a device. Nothing in
  // this module ever does. It is an Android library by packaging only — it compiles against
  // Android and Robolectric types, and every entry point executes on the **daemon JVM**, under
  // Robolectric at `RobolectricHost.ANDROID_SDK` (35), against a full JDK.
  //
  // The files lint flags are the proof: `SandboxProcessPool` spawns and reaps the sandbox JVMs
  // through `ProcessBuilder` / `Process#destroyForcibly`, which is not something an app does on a
  // device at all, and `RenderEngine` / `RobolectricHost` / `PreviewManifestRouter` reach for
  // `java.nio.file`, `java.time` and `java.util.Base64` beside it.
  //
  // So lint reads a device floor of 24 against JDK classes that are simply present, and reports 19
  // errors, every one of them `java.*`. Raising `minSdk` instead would be worse: it changes the
  // published AAR's floor for consumers to describe a deployment that does not happen. Core
  // library desugaring would push a dexing requirement onto consumers for the same non-existent
  // deployment.
  //
  // Disabled here rather than in `composeai.android-conventions`, because the device-facing
  // `data/*/connector` modules should keep the check. `:renderer-android` carries the same block
  // for the same reason.
  lint { disable += "NewApi" }
}

dependencies {
  implementation(libs.composeai.common.io)
  // PreviewBackground — the shared showBackground/backgroundColor/uiMode resolution.
  implementation(libs.composeai.data.render.core)
  // Renderer-agnostic protocol types, JsonRpcServer, RenderHost interface,
  // and RenderRequest/RenderResult data classes — see DESIGN.md § 4. The
  // core module re-exposes kotlinx-serialization-json as `api`, so we don't
  // re-declare it here.
  implementation(project(":daemon:core"))
  // `compose/recomposition` kind constants. The full connector module is desktop-only
  // (it depends on Compose Multiplatform's compose.ui for the `ImageComposeScene` reflection
  // path); the Android registry advertises the kind from a stub that returns NotAvailable
  // until the in-sandbox observer install lands in a follow-up.
  implementation(project(":data-recomposition-core"))
  // `LocalPreviewBackgroundCleared` — provided around the rendered preview so a composable that
  // draws its own opaque fill can drop it under the `clearBackground` ("crisp outline") override.
  implementation(project(":slot-preview-runtime"))
  implementation(project(":data-fonts-connector"))
  implementation(project(":data-render-connector"))
  implementation(project(":data-history-connector"))
  implementation(project(":data-layoutinspector-connector"))
  // Navigation registry + payload types — extracted from this module in #1201 phase 4 so
  // `:daemon:desktop` can also depend on the registry. The producer (Intent → wire payload) stays
  // here because it imports `android.content.Intent`.
  implementation(project(":data-navigation-connector"))
  implementation(project(":data-resources-connector"))
  implementation(project(":data-strings-connector"))
  implementation(project(":data-theme-connector"))
  implementation(project(":data-wallpaper-connector"))
  // Wear OS ambient-mode connector — Robolectric shadow of `AmbientLifecycleObserver`,
  // `AmbientStateController`, the `AroundComposable` extension that primes it, and the
  // `AmbientInputDispatchObserver` that wakes on activating gestures during recording.
  implementation(project(":data-ambient-connector"))
  // Wear OS one-handed-gesture connector — `GestureStateController`, the `AroundComposable`
  // extension planned from `renderNow.overrides.gestures`, and the `compose/gestures` registry.
  // Gated at registration on the wear-compose gesture API (`isWearGestureAvailable`), same shape as
  // the ambient connector above.
  implementation(project(":data-gestures-connector"))
  runtimeOnly(project(":data-gestures-robolectric-stubs"))
  // Wear SDK compatibility surface. The signature-only Android library supplies the optional
  // platform classes that generic android.jar omits; the connector shadows only the safe,
  // simulator-owned behavior exercised by Wear Compose / Tiles.
  implementation(project(":data-wear-sdk-connector"))
  runtimeOnly(project(":data-wear-sdk-robolectric-stubs"))
  // Display-filter connector — DisplayFilterDataProductRegistry + DisplayFilterDataProducer.
  // DaemonMain reads `composeai.displayfilter.filters` via `DisplayFilterConfig` to decide
  // whether to register the extension; the host's render pipeline reads the same prop and
  // calls `DisplayFilterDataProducer.writeArtifacts(...)` post-capture (RenderEngine wiring
  // lands in a follow-up).
  implementation(project(":data-displayfilter-connector"))
  // Focus / keyboard-traversal connector — `FocusController`, the `AroundComposable` extension
  // that installs `LocalInputModeManager provides KeyboardInputModeManager` and drives the focus
  // walk from a `LaunchedEffect`, the `FocusPreviewOverrideExtension` planner consuming
  // `renderNow.overrides.focus`, and the post-capture `FocusOverlay`. The renderer-android plugin
  // path consumes the same connector — see `:renderer-android`'s `implementation` line.
  implementation(project(":data-focus-connector"))
  // Soft-keyboard (IME) connector — `KeyboardController`, the always-on `AroundComposable`
  // extension that shadows `LocalSoftwareKeyboardController` to mirror natural app-side IME state
  // (focused `BasicTextField`, explicit `keyboardController.show()`) into the band overlay, and
  // the `KeyboardPreviewOverrideExtension` planner consuming `renderNow.overrides.keyboard`. The
  // session's `dispatch(KEY_*)` path also calls into `KeyboardController` from this module.
  implementation(project(":data-keyboard-connector"))
  // Runtime-permissions connector — `PermissionsController` (process-static grant + queried-set
  // state), the always-on `AroundComposable` extension that pushes
  // `renderNow.overrides.permissions` into Robolectric's `ShadowApplication` grant state, the
  // `PermissionsPreviewOverrideExtension` planner, the `PermissionsDataProductRegistry` serving
  // the captured payload, and `ShadowContextWrapperPermissionTracker` (Robolectric shadow that
  // records every `ContextCompat.checkSelfPermission(...)` call). Registered on the engine via
  // `RobolectricHost.previewOverrideExtensions` and via the daemon's `ExtensionRegistry` below.
  implementation(project(":data-permissions-connector"))
  // Remote Compose connector — `RemoteComposeController` (process-static named-value map +
  // host-action ring buffer + active profile state), the always-on `AroundComposable` extension
  // that installs `LocalRemoteComposeHost` so user code inside a `RemotePreview { ... }` block
  // can read seeded named values + the daemon-requested profile and report `HostAction` events
  // back, the `RemoteComposePreviewOverrideExtension` planner consuming
  // `renderNow.overrides.remoteCompose`, and the `RemoteComposeDataProductRegistry` serving the
  // captured payload (`compose/remotecompose`). Registered on the engine via
  // `RobolectricHost.previewOverrideExtensions` and via the daemon's `ExtensionRegistry` below;
  // both registrations are gated on `androidx.compose.remote.*` being loadable from the sandbox
  // classloader so plain-Android consumers without the alpha artifacts don't trip a
  // `NoClassDefFoundError` on extension instantiation. Mirrors the
  // `isWearAmbientAvailable`-gated `:data-ambient-connector` pattern.
  implementation(project(":data-remotecompose-connector"))
  // Touch-event visualization connector — same module `:daemon:desktop` consumes. The
  // `TouchOverlayExtension` `AroundComposable` is pure Compose foundation/runtime so the single
  // shared JVM module works on both backends (no Android/desktop fork needed, unlike
  // `:data-keyboard-connector` which forks for Android-specific `WindowInsetsCompat`).
  implementation(project(":data-touch-overlay-connector"))
  // Plain-Compose named-override connector — same portable module `:daemon:desktop` consumes. Seeds
  // `renderNow.overrides.namedOverrides` into the `previewOverride*` lookups and produces the
  // `compose/overrides` data product (the preview's declared editable knobs).
  implementation(project(":data-preview-overrides-connector"))
  // The controller itself, not just the connector that plans it: the render body records a
  // parameter knob's declaration through `PreviewOverrideController.record` so both override
  // formats reach `compose/overrides` on one channel. The connector depends on the runtime with
  // `implementation`, so it isn't on this module's compile classpath transitively.
  implementation(project(":data-preview-overrides-runtime"))
  // Launcher-widget container-size connector — same shape as `:data-touch-overlay-connector`
  // (single shared JVM module on both backends). `LauncherWidgetExtension` wraps the preview in
  // a sized `Box` matching the clamped whole-cell footprint, driven from
  // `renderNow.overrides.launcherWidget` via the planner registered in `RobolectricHost`'s
  // `previewOverrideExtensions` list.
  implementation(project(":data-launcher-widget-connector"))
  // Pseudolocale connector — `Pseudolocalizer` (en-XA / ar-XB transforms), `PseudolocaleResources`
  // / `PseudolocaleContext` runtime resource interception, and the
  // `PseudolocalePreviewOverrideExtension` planner mapped to `localeTag` in {en-XA, ar-XB}. No
  // build-time `pseudoLocalesEnabled` / `resConfigs` requirement on the consumer.
  implementation(project(":data-pseudolocale-connector"))
  // Scroll data-product connector — advertises render/scroll/long and render/scroll/gif as
  // requiresRerender=true kinds. RenderEngine.kt branches into the renderer's scroll scenario
  // handlers (handleLongCapture / handleGifCapture) when `RenderSpec.renderMode` is
  // `"scroll-long"` / `"scroll-gif"`. Writes to the same on-disk paths Gradle's
  // `composePreviewRenderAll` writes, so the host's `gradleService.readPreviewImage` reads the
  // same file either way. See issue #1528.
  implementation(project(":data-scroll-connector"))
  // UIAutomator-shaped Selector + UiObject — RobolectricHost.performUiAutomatorAction decodes
  // selector JSON via decodeSelectorJson and walks the SemanticsNode tree via
  // UiAutomator.findObject(rule, selector, useUnmergedTree).
  implementation(project(":data-uiautomator-core"))
  // `uia.*` script-event descriptors + `UiAutomatorDataProducer` / `UiAutomatorDataProductRegistry`
  // (#874). DaemonMain registers an Extension(id="uiautomator", ...) carrying these descriptors
  // and the registry; AndroidRecordingSession registers a handler per id that routes to
  // dispatchUiAutomator; RenderEngine.kt calls the producer's `writeArtifacts(...)` post-capture.
  implementation(project(":data-uiautomator-connector"))

  // Android-platform-specific UIAutomator hierarchy producer — `RenderEngine.kt` installs
  // `UiAutomatorHierarchyExtension` and runs the typed extension contract to compute the
  // `UiAutomatorHierarchyPayload` before handing it to `UiAutomatorDataProducer`.
  implementation(project(":data-uiautomator-hierarchy-android"))

  // Inherit the renderer's Compose/Roborazzi helpers (GoogleFontInterceptor,
  // AnimationInspector, ScrollDriver, PixelSystemFontAliases, RenderManifest,
  // PreviewRenderStrategy, etc.) — see DESIGN.md § 7.
  implementation(project(":renderer-android"))
  implementation(libs.okio)

  // Accessibility data product (registry + producer + post-capture extensions) lives in its
  // own module pair: `:data-a11y-connector` brings `:data-a11y-core` (the generic ATF +
  // overlay code, published) along transitively. `RenderEngine.kt` calls
  // `AccessibilityDataProducer.writeArtifacts(...)` through this dep, which in turn drives
  // `runAccessibilityPostCapturePipeline` (`TouchTargetsExtension` + `OverlayExtension`).
  // `api` so downstream `:samples:android-daemon-bench` etc. can also see
  // `AccessibilityFinding` / `AccessibilityNode` without adding their own project dep.
  api(project(":data-a11y-connector"))

  // Android-platform-specific hierarchy producer — `RenderEngine.kt` installs
  // `AccessibilityHierarchyExtension` and runs the typed extension contract instead of calling
  // `AccessibilityChecker.analyze` directly. Pairs with `:data-a11y-core`'s consumers
  // (TouchTargetsExtension, OverlayExtension) and any future `:data-a11y-hierarchy-desktop`.
  implementation(project(":data-a11y-hierarchy-android"))

  // The daemon process holds a Robolectric sandbox open via a dummy @Test
  // (DESIGN.md § 9), so JUnit + Robolectric must be on the *main* classpath,
  // not just test. DaemonHost in src/main runs the JUnit core programmatically.
  implementation(libs.robolectric)
  implementation(libs.junit)

  // Compose UI test deps — needed by the per-preview render body that B1.4
  // copied in. Listed compileOnly to mirror :renderer-android's contract
  // (consumer module supplies the actual runtime versions). Roborazzi is
  // declared compileOnly here because B1.4's RenderEngine references
  // `captureRoboImage` / `RoborazziOptions` directly; runtime resolution
  // comes via :renderer-android's `implementation(libs.roborazzi.compose)`.
  compileOnly(platform(libs.compose.bom.compat))
  compileOnly(libs.compose.ui)
  compileOnly(libs.compose.foundation)
  compileOnly(libs.compose.material3)
  compileOnly(libs.compose.runtime)
  compileOnly(libs.compose.runtime.tracing)
  compileOnly(libs.compose.ui.tooling.preview)
  compileOnly(libs.activity.compose)
  compileOnly("androidx.compose.ui:ui-test-junit4")
  compileOnly("androidx.compose.ui:ui-test-manifest")
  compileOnly(libs.roborazzi)
  compileOnly(libs.roborazzi.compose)

  // atrace-level render-phase sections (see AndroidxTraceSections). `implementation`, not
  // compileOnly like the Compose stack above: the standalone lib-daemon-android sidecar has no
  // consumer module to supply it, and the artifact is tiny + binary-stable so the version-skew
  // rationale behind the compileOnly contract doesn't apply.
  implementation(libs.androidx.tracing)

  // Test classpath: real runtime versions for the RobolectricHost
  // sandbox-reuse assertion. Protocol round-trip and JsonRpcServer
  // framing/integration tests now live in :daemon:core.
  testImplementation(platform(libs.compose.bom.compat))
  testImplementation(libs.compose.ui)
  testImplementation(libs.compose.foundation)
  testImplementation(libs.compose.material3)
  testImplementation(libs.compose.runtime)
  testImplementation(libs.compose.runtime.tracing)
  testImplementation(libs.compose.ui.tooling.preview)
  testImplementation(libs.activity.compose)
  testImplementation("androidx.compose.ui:ui-test-junit4")
  testImplementation("androidx.compose.ui:ui-test-manifest")
  // The floor the Gradle plugin also applies (compose-ai-tools#5989): ui-test-junit4 brings
  // espresso-core 3.5.x, which fails every render on API 37 (R13). This runtime classpath is the
  // compose-preview-android-daemon sidecar's, so the one-shot renderer gets the floor too.
  testImplementation(libs.espresso.core)
  testImplementation(libs.robolectric)
  testImplementation(libs.roborazzi)
  testImplementation(libs.roborazzi.compose)
  testImplementation(platform(libs.rcplayers.bom))
  testImplementation(libs.rcplayer.embedded.android)
  testImplementation(libs.compose.remote.player.core)
  testImplementation(libs.compose.remote.core)
  // The other two players the connector draws a carried document with, so
  // `AndroidInteractiveCarriedRealPlayerTest` plays one through the real connector in a held
  // session: `androidx-view` (remote-player-view, plus remote-player-compose its backend links)
  // and `cmp-android` (the CMP player). Consumer-supplied in production like the rest of the
  // family: `isConsumerSuppliedRemoteCompose` keeps their jars off the sidecar classpath, and the
  // sidecar resolves without `rc-player-compose` at all so its transitive closure (Ktor, Coil, a
  // newer coroutines line) never reaches it either — see `sidecarRuntimeCfg`.
  testImplementation(libs.compose.remote.player.view)
  testImplementation(libs.compose.remote.player.compose)
  testImplementation(libs.rcplayer.compose)

  // D-harness.v2 — testFixtures source set holds RedFixturePreviews.kt so its `RedSquare`,
  // `BlueSquare`, `GreenSquare`, `SlowSquare`, `BoomComposable` composables are consumable from
  // `:daemon:harness`'s test runtime classpath via
  // `testImplementation(testFixtures(project(":daemon:android")))`. Mirrors
  // `:daemon:desktop`'s testFixtures wireup. The Compose foundation/runtime/ui surface
  // is the only piece the fixture composables touch — listed compileOnly because the consumer
  // (`renderer-android` for unit tests, `:daemon:harness` for the real-mode S1-S8 Android
  // tests) supplies the runtime versions.
  "testFixturesImplementation"(platform(libs.compose.bom.compat))
  "testFixturesImplementation"(libs.compose.runtime)
  "testFixturesImplementation"(libs.compose.foundation)
  "testFixturesImplementation"(libs.compose.material3)
  "testFixturesImplementation"(libs.compose.material.icons.core)
  "testFixturesImplementation"(libs.compose.ui)
  // `ThemedTintedSquare` carries a real `@PreviewParameter(SquareTintProvider::class)` so
  // `previewParameterPreviewRendersFirstProviderValue` exercises the exact annotation shape a
  // consumer writes (issue #3027) rather than a stand-in with a bare parameter.
  "testFixturesImplementation"(libs.compose.ui.tooling.preview)
  // `BrandedDownloadableText` builds a `Font(GoogleFont("Orbitron"), …)` family so
  // `FigmaSvgDownloadableFontFamilyTest` can prove the export names the branded face rather than
  // collapsing to Roboto — the exact shape a consumer's production typography uses.
  "testFixturesImplementation"(libs.compose.ui.text.google.fonts)
  // `GoogleFontIntrospectionDiagnosticTest` builds the same face directly to record what a
  // downloadable `Font` exposes to reflection inside the sandbox.
  testImplementation(libs.compose.ui.text.google.fonts)
  // `previewOverride*` — the fixture `OverridableSquare` declares editable knobs so
  // `PreviewOverridesDataFetchE2ETest` can prove the sandbox→host bridge surfaces them via
  // `data/fetch?kind=compose/overrides`.
  "testFixturesImplementation"(project(":data-preview-overrides-runtime"))
}

// D-harness.v2 — the spawned daemon's runtime classpath is built from the daemon module's
// `debugUnitTestRuntimeClasspath` (see the `writeDaemonClasspath` task below). That config is
// already wired up by AGP for the standalone JUnit / Robolectric path (`./gradlew
// :daemon:android:test`) — same classes the daemon needs at runtime when spawned as a
// subprocess by the harness. No separate `daemonRuntimeExtras` configuration is needed: every
// dependency `RenderEngineTest` already exercises (Compose UI test rule, Roborazzi, R.jars for
// transitive AARs, the right multiplatform-Android variant of compose-ui-test) is on this
// classpath.

// D-harness.v2 — the harness (`:daemon:harness`) needs the runtime classpath of this
// module + its testFixtures (where the `RedSquare`/`BlueSquare`/etc fixture composables live)
// in order to spawn the Android daemon as a subprocess for `-Ptarget=android` real-mode runs.
// `:daemon:harness` is plain `org.jetbrains.kotlin.jvm` so it can't directly consume an
// `com.android.library` module's variants — AGP exposes the daemon as an AAR with AAR-shaped
// transitive deps (e.g. roborazzi, androidx.compose.* are AAR-only), and a plain JVM consumer
// can't run AGP's AAR→JAR transforms.
//
// Workaround: this task resolves the daemon's runtime classpath inside this module (which is
// Android-aware by construction), writes the absolute paths to a text file, and surfaces it via
// a custom `daemonClasspathDescriptor` consumable configuration the harness reads at test time.
// See `daemon/harness/build.gradle.kts`'s `androidDaemonClasspath` consumer.
val daemonRuntimeClasspathFile = layout.buildDirectory.file("daemon-harness/runtime-classpath.txt")

// AGP's `debugRuntimeClasspath` configuration carries the resolved runtime, but iterating its
// `elements` re-resolves the project itself with default attributes that hit ambiguity (many
// `android-*` secondary variants). Use an `ArtifactView` with the standard `artifactType=jar`
// filter so we select the classes JAR from each transitive component (and the local module's
// JAR) cleanly.
// Note: AGP 9 creates the per-variant runtime classpath configurations lazily; they aren't
// available at script-level resolution time. Use `afterEvaluate` to access them once AGP has
// finished registering its variants. The descriptor task itself is registered eagerly so
// `:daemon:harness`'s `androidDaemonClasspath` configuration can wire up `dependsOn`
// without needing afterEvaluate semantics.
val writeDaemonClasspath =
  tasks.register("writeDaemonClasspath") {
    description =
      "Resolves :daemon:android's debug runtime classpath + testFixtures into a text " +
        "file the harness's RealAndroidHarnessLauncher reads at test time. (D-harness.v2)"
    group = "verification"
    val outputFileProvider = daemonRuntimeClasspathFile
    outputs.file(outputFileProvider)
  }

// The same descriptor for the `compose-preview-android-daemon` sidecar, minus the Remote Compose
// family. That family reaches the test runtime classpath only through this module's own
// `testImplementation` lines; every production caller (`:data-remotecompose-connector`) links
// against it `compileOnly`, so the consumer supplies it, like Compose itself. Shipping it anyway
// put an alpha line on the daemon's PARENT `-cp`, where `UserClassLoaderHolder` resolves every
// `androidx.*` class first: a bundle's own `remote-creation-compose` was never consulted, its
// `remote-core` was, and the two halves of one family met at render time as a `NoSuchMethodError`
// (yschimke/wear-m3-catalog#652). The harness keeps the unfiltered list its tests run against.
val sidecarRuntimeClasspathFile =
  layout.buildDirectory.file("daemon-harness/sidecar-runtime-classpath.txt")

val writeSidecarClasspath =
  tasks.register("writeSidecarClasspath") {
    description =
      "Writes the Android daemon sidecar's classpath: writeDaemonClasspath's list without the " +
        "consumer-supplied Remote Compose family."
    group = "distribution"
    outputs.file(sidecarRuntimeClasspathFile)
  }

/** The Remote Compose artifacts a consumer brings, and the sidecar therefore must not. */
fun isConsumerSuppliedRemoteCompose(id: ComponentIdentifier): Boolean =
  id is ModuleComponentIdentifier &&
    (id.group == "androidx.compose.remote" ||
      id.group == "androidx.wear.compose.remote" ||
      (id.group == "ee.schimke.composeai" &&
        (id.module.startsWith("third-party-rc-") || id.module.startsWith("rc-player-"))))

// AGP's SDK android.jar — needed on the spawned daemon's classpath so JUnit / Robolectric can
// introspect annotations referencing `android.app.Application` etc. before sandbox bootstrap. The
// gradle-plugin's `AndroidPreviewClasspath.buildTestClasspath` already does the same thing for
// the standalone JUnit path; we mirror it here for the daemon path.
val androidComponents =
  extensions.getByType(com.android.build.api.variant.LibraryAndroidComponentsExtension::class.java)
val androidBootClasspath = androidComponents.sdkComponents.bootClasspath

afterEvaluate {
  val artifactTypeAttr = Attribute.of("artifactType", String::class.java)
  // Use the daemon module's *test* runtime classpath as the source of truth — AGP fully
  // configures it for the standalone JUnit/Robolectric path (`./gradlew
  // :daemon:android:test`), including AGP-generated R.jars for transitive AARs, the
  // correct multiplatform variant of `androidx.compose.ui:ui-test-junit4` (resolves to
  // `-android` not `-jvmstubs`), and `androidx.customview.poolingcontainer:R$id`. The harness's
  // spawned daemon needs the same classes at runtime — it's literally running the same render
  // body in the same kind of Robolectric sandbox, just from a different process. The
  // testFixtures source set's classes are ALSO on this classpath (Gradle's `testRuntimeClasspath`
  // includes the testFixtures jar by convention).
  val testRuntimeCfg = configurations.findByName("debugUnitTestRuntimeClasspath")
  val mainBundleTask = tasks.findByName("bundleLibRuntimeToJarDebug")
  val tfBundleTask = tasks.findByName("bundleLibRuntimeToJarDebugTestFixtures")
  if (testRuntimeCfg == null || mainBundleTask == null || tfBundleTask == null) {
    return@afterEvaluate
  }
  // Wrap the artifactView's lazy `FileCollection` in a `Callable`-backed `project.files(...)` so
  // resolution of `debugUnitTestRuntimeClasspath` is deferred until task execution rather than
  // happening during task-graph build. Mirrors the pattern in
  // `gradle-plugin/.../AndroidPreviewSupport.kt`'s rendererJars wireup. Without this, Gradle
  // queries the artifactView while computing `writeDaemonClasspath`'s task dependencies, which
  // races with concurrent variant resolution under `org.gradle.parallel=true` and throws
  // `ConcurrentModificationException` from inside AGP's variant attribute machinery.
  val testRuntimeJarsView =
    testRuntimeCfg.incoming.artifactView { attributes { attribute(artifactTypeAttr, "jar") } }.files
  val testRuntimeJars = project.files(Callable { testRuntimeJarsView })
  val mainBundleFiles = mainBundleTask.outputs.files
  val tfBundleFiles = tfBundleTask.outputs.files
  // AGP-generated R.jar containing the transitive AAR's R.id classes (e.g.
  // `androidx.customview.poolingcontainer.R$id`). Without this on the spawned daemon's classpath,
  // `setContent` fails with NoClassDefFoundError when Compose's PoolingContainer accesses the
  // generated id constants. Standalone `:daemon:android:test` gets it for free via
  // AGP's wireup; we mirror it here.
  val unitTestRJarTask = tasks.findByName("processDebugUnitTestResources")
  val unitTestRJarFiles = unitTestRJarTask?.outputs?.files
  val bootClasspathProvider = androidBootClasspath
  // Resolved separately from the test runtime, without the CMP player: excluding it after
  // resolution (the component filter below) would drop its own jars but keep everything it pulled
  // in or upgraded — Ktor, Coil, a newer kotlinx-coroutines line — on the shipped sidecar. A copy
  // with the module excluded resolves the closure the sidecar had before the player was a test
  // dependency here.
  val sidecarRuntimeCfg =
    testRuntimeCfg.copyRecursive().apply {
      isCanBeConsumed = false
      exclude(mapOf("group" to "ee.schimke.composeai", "module" to "rc-player-compose"))
    }
  val sidecarRuntimeJarsView =
    sidecarRuntimeCfg.incoming
      .artifactView {
        attributes { attribute(artifactTypeAttr, "jar") }
        componentFilter { !isConsumerSuppliedRemoteCompose(it) }
      }
      .files
  val sidecarRuntimeJars = project.files(Callable { sidecarRuntimeJarsView })
  fun Task.writesClasspath(
    testRuntimeJars: FileCollection,
    outFile: Provider<RegularFile>,
  ) {
    dependsOn(mainBundleTask, tfBundleTask)
    if (unitTestRJarTask != null) {
      dependsOn(unitTestRJarTask)
    }
    inputs.files(testRuntimeJars, mainBundleFiles, tfBundleFiles)
    if (unitTestRJarFiles != null) {
      inputs.files(unitTestRJarFiles)
    }
    inputs.files(bootClasspathProvider)
    doLast {
      val all = linkedSetOf<String>()
      // Local module's main JAR + testFixtures JAR first so the daemon's `RenderEngine` and the
      // fixture composables outrank any clash from external deps.
      mainBundleFiles.forEach { all.add(it.absolutePath) }
      tfBundleFiles.forEach { all.add(it.absolutePath) }
      // R.jar from `processDebugUnitTestResources` (transitive AAR R-classes).
      unitTestRJarFiles
        ?.filter { it.exists() && it.name.endsWith(".jar") }
        ?.forEach { all.add(it.absolutePath) }
      // The full test runtime classpath. Brings multiplatform-Android variants of
      // androidx.compose.ui:ui-test-*, all transitive deps.
      testRuntimeJars.forEach { all.add(it.absolutePath) }
      // SDK android.jar last (bottom of classpath).
      bootClasspathProvider.get().forEach { all.add(it.asFile.absolutePath) }
      outFile.get().asFile.apply {
        parentFile.mkdirs()
        writeText(all.joinToString(System.lineSeparator()))
      }
    }
  }
  writeDaemonClasspath.configure { writesClasspath(testRuntimeJars, daemonRuntimeClasspathFile) }
  writeSidecarClasspath.configure {
    writesClasspath(sidecarRuntimeJars, sidecarRuntimeClasspathFile)
  }
}

// Consumable configuration that surfaces the classpath text file as an artifact. The harness
// declares a counterpart `androidDaemonClasspath` configuration with matching attributes and
// reads `it.singleFile`. Plain-text content; no AGP transforms involved on the consumer side.
val daemonHarnessClasspathFile =
  configurations.create("daemonHarnessClasspathFile") {
    isCanBeConsumed = true
    isCanBeResolved = false
    attributes {
      attribute(
        Attribute.of("ee.schimke.composeai.daemon.harness.classpath", String::class.java),
        "android",
      )
    }
  }

// AGP `testFixtures { enable = true }` ships `daemon-android-<version>-test-fixtures.aar` as
// part of the published `release` component. The fixture composables (`RedSquare`/`BlueSquare`/
// etc.) are internal harness aids, not for consumers. Skip the testFixtures publication
// configurations from the `release` component. The configuration names are AGP's own
// `releaseTestFixturesVariantRelease{Api,Runtime,Source}Publication` (the "Variant…Publication"
// suffix is the AGP-side naming, NOT the standard `releaseTestFixtures*Elements` from
// `java-test-fixtures`); we observed them with a one-off diagnostic.
//
// In-build `testFixtures(project(":daemon:android"))` consumption from `:daemon:harness` is
// unaffected — that uses the project dep, not the published artifact.
afterEvaluate {
  val releaseComponent =
    components.findByName("release") as? org.gradle.api.component.AdhocComponentWithVariants
  releaseComponent?.let { component ->
    // Only the Api and Runtime publications are actually attached to the `release` component as
    // variants — `releaseTestFixturesVariantReleaseSourcePublication` exists as a configuration
    // but isn't part of the component, so trying to skip it errors with "Variant for
    // configuration ... does not exist in component". The .module file confirms only Api and
    // Runtime variants leak; skipping those two also drops the test-fixtures.aar artifact.
    listOf(
        "releaseTestFixturesVariantReleaseApiPublication",
        "releaseTestFixturesVariantReleaseRuntimePublication",
      )
      .forEach { name ->
        configurations.findByName(name)?.let {
          component.withVariantsFromConfiguration(it) { skip() }
        }
      }
  }
}

// The sidecar's counterpart, consumed by `:distribution`'s `stageDaemonAndroidLibs`.
val daemonSidecarClasspathFile =
  configurations.create("daemonSidecarClasspathFile") {
    isCanBeConsumed = true
    isCanBeResolved = false
    attributes {
      attribute(
        Attribute.of("ee.schimke.composeai.daemon.harness.classpath", String::class.java),
        "android-sidecar",
      )
    }
  }

artifacts {
  add(daemonHarnessClasspathFile.name, writeDaemonClasspath)
  add(daemonSidecarClasspathFile.name, writeSidecarClasspath)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "daemon-android",
    displayName = "Compose Preview — Daemon Android",
    description =
      "Robolectric-based Android backend of the compose-preview daemon: holds a long-lived Robolectric sandbox open via the dummy-@Test trick, renders @Preview composables to PNG. Compose / Roborazzi / UI-test stay compileOnly — consumer supplies runtime versions, same as :renderer-android. Pre-1.0; pairs with daemon-core.",
  )
  inceptionYear.set("2025")
}

// test-only: begin
// CI splits the classes between two runners with `-Pcomposeai.testShard=1/2` and `2/2`. A class's
// shard comes from its name alone, so every class, a new one included, is in exactly one of them.
// Without the property the task runs everything.
val testShard =
  providers.gradleProperty("composeai.testShard").orNull?.let { shard ->
    val match =
      requireNotNull(Regex("([1-9][0-9]?)/([1-9][0-9]?)").matchEntire(shard)) {
        "composeai.testShard must be <shard>/<shards>, such as 1/2, was '$shard'"
      }
    val (index, count) = match.destructured.toList().map { it.toInt() }
    require(index <= count) { "composeai.testShard has no shard $index of $count" }
    index to count
  }

testShard?.let { (index, count) ->
  tasks.withType<Test>().configureEach {
    inputs.property("testShard", "$index/$count")
    exclude {
      // A nested class goes where its outer class does.
      !it.isDirectory && Math.floorMod(it.path.substringBefore('$').hashCode(), count) != index - 1
    }
  }
}

// test-only: end

// One JVM per test class.
//
// Robolectric's native-graphics runtime binds to a SINGLE classloader per process: it loads
// `libandroid_runtime.so` once and registers its JNI natives against whichever sandbox's
// instrumented framework classes got there first. A second sandbox in the same JVM comes up with a
// `Typeface` whose system font map never populated, and the first native call that touches it
// (`Paint.getFontMetrics` from `AndroidSemanticsWireframe`, say) takes the whole process down with
// a
// `SIGSEGV` in `libandroid_runtime.so` — killing the test executor and every test after it.
//
// This module has two runners that necessarily disagree on `InstrumentationConfiguration` — plain
// `RobolectricTestRunner` for the direct tests, and `SandboxHoldingRunner` (which excludes the
// bridge package) for everything driven through `RobolectricHost` — so a shared JVM allocates two
// sandboxes and dies partway through the suite. Before this, the executor aborted around test 70 of
// 216 and the rest never ran at all.
//
// Robolectric boot dominates the runtime either way, so the extra JVM starts cost little next to
// the ~150 tests a dead executor was silently skipping. See #3072.
//
// Those per-class JVMs run side by side, half the cores at a time. With the default of one fork,
// the ~90 classes booted Robolectric strictly one after another and `:daemon:android:test` alone
// took 9-13 minutes of CI, the whole tail of `Module Unit Tests`. Separate processes, so the
// single-classloader constraint above still holds per fork; same ratio
// compose-preview-server's `:server:test` uses.
tasks.withType<Test>().configureEach {
  forkEvery = 1
  maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
}
