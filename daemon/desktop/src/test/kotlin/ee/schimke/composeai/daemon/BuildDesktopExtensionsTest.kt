package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies the per-backend extension matrix asserted by issue #1201 — closing the chip-shows- "kind
 * not advertised" gap on CMP-desktop sessions. The test exercises the registry-building helper
 * directly rather than spinning up a full JSON-RPC server: the wire-level `extensions/list`
 * round-trip is exercised by [JsonRpcDesktopIntegrationTest] elsewhere, what's specific to this PR
 * is which `Extension` instances [buildDesktopExtensions] emits given a particular config.
 *
 * **What's still Android-only.** The negative assertions below pin the kinds the desktop daemon
 * deliberately does NOT advertise yet because their producers are Android-API-bound (`uiautomator`,
 * `resources/used`). `a11y` IS advertised (overlay-only): ATF itself is Android-only, but the "what
 * a screen reader sees" overlay + legend is portable — see `a11y_overlay_only_advertised_*`.
 * Issue #1201's per-row triage tracks the migration path; the panel should honour
 * `ServerCapabilities.backend == "desktop"` and grey the remaining chips out instead of relying on
 * the daemon to advertise them.
 */
val BuildDesktopExtensionsTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("core extensions register without data root") {
        val ids = build(dataRoot = null)
        assertTrue("device/clip" in ids)
        assertTrue("device/background" in ids)
        assertTrue("render/trace" in ids)
        assertTrue("render/test-failure" in ids)
        assertTrue("animation/lottie" in ids)
        assertTrue("render/overlay-legend" in ids)
        assertTrue("data/theme" in ids)
        assertTrue("data/wallpaper" in ids)
        assertTrue("data/pseudolocale" in ids)
        // Issue #1205 — `data/focus` registers the focus / keyboard-traversal override planner so
        // `renderNow.overrides.focus` is no longer silently ignored on the desktop backend.
        assertTrue("data/focus" in ids)
        assertTrue("data/recomposition" in ids)
        assertTrue("recording/script" in ids)

        // File-based registries gate on dataRoot — none should appear here.
        assertFalse("fonts/used" in ids)
        assertFalse("displayfilter" in ids)
        assertFalse("compose/trace" in ids)
      }

      test("fonts used advertised when data root set") {
        val dataRoot = tempFolder.resolve("data").apply { mkdirs() }
        val ids = build(dataRoot = dataRoot)
        assertTrue(
          "fonts/used" in ids,
          "'fonts/used' missing — produces NotAvailable on desktop until a Skia font " +
            "producer lands, but advertising it removes the wire-level 'kind not advertised' error",
        )
      }

      test("displayfilter gated on filters sysprop via helper flag") {
        val dataRoot = tempFolder.resolve("data").apply { mkdirs() }
        assertFalse("displayfilter" in build(dataRoot = dataRoot, displayFilterEnabled = false))
        assertTrue("displayfilter" in build(dataRoot = dataRoot, displayFilterEnabled = true))
      }

      test("compose trace still gated on perfetto flag") {
        val dataRoot = tempFolder.resolve("data").apply { mkdirs() }
        assertFalse("compose/trace" in build(dataRoot = dataRoot, composeTraceEnabled = false))
        assertTrue("compose/trace" in build(dataRoot = dataRoot, composeTraceEnabled = true))
      }

      test("layoutinspector and strings kinds advertised when data root set") {
        val dataRoot = tempFolder.resolve("data").apply { mkdirs() }
        val ids = build(dataRoot = dataRoot)
        // Phase 2 (#1201): the connector modules moved from `android.library` to Compose
        // Multiplatform JVM, so `:daemon:desktop` can register their file-based registries. The
        // producer side is still Android-only (Robolectric semantics tree); these registries return
        // NotAvailable on desktop until a CMP-portable producer ports.
        assertTrue("compose/semantics" in ids)
        assertTrue("layout/inspector" in ids)
        assertTrue("text/strings" in ids)
        assertTrue("i18n/translations" in ids)
      }

      test("data navigation advertised when data root set") {
        val dataRoot = tempFolder.resolve("data").apply { mkdirs() }
        val ids = build(dataRoot = dataRoot)
        // Phase 4 (#1201): registry extracted from :daemon:android into :data-navigation-connector
        // so
        // desktop can register it. Producer side stays in :daemon:android (Intent reflection).
        assertTrue("data/navigation" in ids)
      }

      test("scroll advertised when data root set") {
        // Issue #1604 — scroll is the first #1201 gap closed end-to-end on desktop: the registry
        // lives
        // in the pure-JVM `:data-scroll-connector` and `:renderer-desktop` already carries the
        // capture,
        // so `render/scroll/long` / `render/scroll/gif` are produced on demand rather than tripping
        // `-32020 kind not advertised`. The extension gates on `dataRoot` like the other
        // file-backed
        // registries (the artefacts land under `<dataRoot>/render-scroll-{long,gif}/`).
        assertFalse("scroll" in build(dataRoot = null))
        val ids = build(dataRoot = tempFolder.resolve("scroll-data").apply { mkdirs() })
        assertTrue("scroll" in ids)
      }

      test("scroll extension advertises long and gif descriptors") {
        // The scroll extension carries the LONG / GIF preview-extension descriptors so MCP /
        // `previewExtensions/list` clients discover the scroll surface — mirroring
        // `:daemon:android`'s
        // `DaemonMain`. Without the descriptors the panel would see an advertised data-product kind
        // it
        // can't attribute to an extension.
        val extensions =
          buildDesktopExtensions(
            previewIndex = PreviewIndex.empty(),
            recompositionRegistry = RecompositionDataProductRegistry(),
            themeRegistry = ThemeDataProductRegistry(),
            wallpaperRegistry = WallpaperDataProductRegistry(),
            launcherWidgetRegistry = LauncherWidgetDataProductRegistry(),
            historyManager = null,
            dataRoot = tempFolder.resolve("scroll-desc-data").apply { mkdirs() },
            composeTraceEnabled = false,
            displayFilterEnabled = false,
          )
        val scroll = extensions.single { it.id == "scroll" }
        val kinds = scroll.dataProductCapabilities.map { it.kind }.toSet()
        assertTrue(
          ee.schimke.composeai.scroll.ScrollPreviewExtension.KIND_LONG in kinds &&
            ee.schimke.composeai.scroll.ScrollPreviewExtension.KIND_GIF in kinds,
          "scroll registry must advertise render/scroll/long + render/scroll/gif; got $kinds",
        )
        val descriptorIds = scroll.previewExtensionDescriptors.map { it.id }.toSet()
        assertTrue(
          ee.schimke.composeai.scroll.ScrollPreviewExtension.longScrollDescriptor.id in
            descriptorIds &&
            ee.schimke.composeai.scroll.ScrollPreviewExtension.gifScrollDescriptor.id in
              descriptorIds,
          "scroll extension must advertise its LONG + GIF descriptors; got $descriptorIds",
        )
      }

      test("touch overlay and keyboard band advertise data extension descriptors") {
        // The override-driven extensions (`data/touch-overlay` + `data/keyboard`) carry a
        // `DataExtensionDescriptor` so GUI clients (panel, MCP) can discover them via
        // `initialize.capabilities.dataExtensions` and gate per-card toggle UI on the daemon
        // actually shipping the matching planner. Without descriptors the capability list is empty
        // and clients fall back to hardcoded knowledge of the field names.
        val extensions =
          buildDesktopExtensions(
            previewIndex = PreviewIndex.empty(),
            recompositionRegistry = RecompositionDataProductRegistry(),
            themeRegistry = ThemeDataProductRegistry(),
            wallpaperRegistry = WallpaperDataProductRegistry(),
            launcherWidgetRegistry = LauncherWidgetDataProductRegistry(),
            historyManager = null,
            dataRoot = null,
            composeTraceEnabled = false,
            displayFilterEnabled = false,
          )
        val touch = extensions.single { it.id == "data/touch-overlay" }
        val touchDescriptorIds = touch.dataExtensionDescriptors.map { it.id.value }
        assertTrue(
          TouchOverlayExtension.ID.value in touchDescriptorIds,
          "data/touch-overlay must advertise its DataExtensionDescriptor so the panel can " +
            "discover the toggle; got $touchDescriptorIds",
        )
        val keyboard = extensions.single { it.id == "data/keyboard" }
        val keyboardDescriptorIds = keyboard.dataExtensionDescriptors.map { it.id.value }
        assertTrue(
          KeyboardOverrideExtension.ID.value in keyboardDescriptorIds,
          "data/keyboard must advertise its DataExtensionDescriptor so the panel can " +
            "discover the toggle; got $keyboardDescriptorIds",
        )
      }

      test("android only kinds stay unadvertised on desktop") {
        val dataRoot = tempFolder.resolve("data").apply { mkdirs() }
        val ids =
          build(dataRoot = dataRoot, composeTraceEnabled = true, displayFilterEnabled = true)
        // Producers for these kinds are Android-API-bound — the panel should grey them out based on
        // `ServerCapabilities.backend == "desktop"` rather than expecting the daemon to advertise.
        // Tracking migration of each in issue #1201.
        assertFalse("resources/used" in ids)
        assertFalse("uiautomator" in ids)
      }

      test("a11y overlay only advertised when data root set") {
        // ATF is Android-only, but the desktop daemon now produces an overlay-only a11y pass
        // (Compose
        // semantics → AWT overlay + legend, empty findings). The registry is file-based, so it
        // gates on
        // dataRoot like the other file-backed registries.
        assertFalse("a11y" in build(dataRoot = null))
        assertTrue("a11y" in build(dataRoot = tempFolder.resolve("a11y-data").apply { mkdirs() }))
      }
    }
}

private fun build(
  dataRoot: File? = null,
  composeTraceEnabled: Boolean = false,
  displayFilterEnabled: Boolean = false,
  historyManager: ee.schimke.composeai.daemon.history.HistoryManager? = null,
): Set<String> {
  val ids =
    buildDesktopExtensions(
        previewIndex = PreviewIndex.empty(),
        recompositionRegistry = RecompositionDataProductRegistry(),
        themeRegistry = ThemeDataProductRegistry(),
        wallpaperRegistry = WallpaperDataProductRegistry(),
        launcherWidgetRegistry = LauncherWidgetDataProductRegistry(),
        historyManager = historyManager,
        dataRoot = dataRoot,
        composeTraceEnabled = composeTraceEnabled,
        displayFilterEnabled = displayFilterEnabled,
      )
      .map { it.id }
  return ids.toSet()
}
