package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.Orientation
import ee.schimke.composeai.daemon.protocol.PreviewOverrideValue
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.UiMode
import ee.schimke.composeai.data.overrides.OverrideSeed
import ee.schimke.composeai.data.overrides.OverrideSeedKind
import ee.schimke.composeai.data.overrides.OverrideVariantSpec
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/**
 * Plumbing-only coverage for [PreviewManifestRouter.routeTarget]. Issue #1440 added two new wire
 * tokens to the routed `RenderSpec` payload — `wrapperClassName` and `kind=GLANCE_APPWIDGET` —
 * sourced from the nested `params` block the gradle plugin's discovery emits. The end-to-end
 * coverage (real rendering through `RobolectricHost`) for the same fields lives in the harness's
 * S3.5+/S4 scenarios; this test sits on the routing layer alone so it stays cheap and runs in the
 * unit-test source set.
 *
 * The wrapper case asserts that a `params.wrapperClassName` set in the manifest emerges in the
 * routed payload as a top-level `wrapperClassName=` token — without this the render body cannot
 * route `@PreviewWrapper` previews through the wrapper's `Wrap(content)` (the upstream annotation
 * has `AnnotationRetention.BINARY`, so the runtime-reflection fallback misses every real-world
 * preview).
 *
 * The Glance case asserts that `params.kind=GLANCE_APPWIDGET` propagates through routing so the
 * render body dispatches through `GlanceAppWidgetPreviewComposable` instead of falling through to
 * `InvokeComposable`.
 */
val PreviewManifestRouterRoutingTest by testSuite {
  test("routeTarget applies manifest variant seed and lets a live override win") {
    val previewId = "CheckboxButtonChecked_VARIANT_unchecked"
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = previewId,
              className = "com.example.WearPreviewsKt",
              functionName = "CheckboxButtonChecked",
              overrides =
                OverrideVariantSpec(
                  name = "unchecked",
                  seeds =
                    listOf(
                      OverrideSeed(
                        key = "checked",
                        kind = OverrideSeedKind.BOOLEAN,
                        raw = "false",
                      ),
                    ),
                ),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val baked = router.routedSpec(previewId)
    assertEquals(
      PreviewOverrideValue.BooleanValue(false),
      baked.overrides?.namedOverrides?.get("checked"),
    )

    val live =
      PreviewOverrides(namedOverrides = mapOf("checked" to PreviewOverrideValue.BooleanValue(true)))
    val layered = router.routedSpec(previewId, live)
    assertEquals(
      PreviewOverrideValue.BooleanValue(true),
      layered.overrides?.namedOverrides?.get("checked"),
    )
  }

  test("routeTarget forwards wrapperClassName from nested params") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "wrapped",
              className = "com.example.PreviewsKt",
              functionName = "Wrapped",
              params =
                PreviewParamsEntry(
                  widthDp = 100,
                  heightDp = 100,
                  wrapperClassName = "com.example.RemotePreviewWrapper",
                ),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val routed = router.routedSpec("wrapped")

    assertTrue(
      (routed.wrapperClassName == "com.example.RemotePreviewWrapper"),
      "routed payload must carry wrapperClassName so RenderEngine can route through Wrap(content). " +
        "spec=$routed",
    )
  }

  test("routeTarget forwards the PreviewParameter provider from nested params") {
    // Issue #3027: the provider FQN is the only thing that lets the render body resolve a
    // parameterized preview's `(<T>, Composer, int)` overload — `@PreviewParameter` has BINARY
    // retention, so the sandbox can't recover it by reflecting on the composable. Without this
    // token every such preview died on `getDeclaredComposableMethod` with NoSuchMethodException.
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "themed",
              className = "com.example.PreviewsKt",
              functionName = "ThemedPreview",
              params =
                PreviewParamsEntry(
                  widthDp = 100,
                  heightDp = 100,
                  previewParameterProviderClassName = "com.example.ThemeProvider",
                  previewParameterLimit = 3,
                ),
            ),
          ),
      )

    val routed = PreviewManifestRouter(manifest = manifest).routedSpec("themed")

    assertTrue(
      (routed.previewParameterProviderClassName == "com.example.ThemeProvider"),
      "routed payload must carry the provider FQN. spec=$routed",
    )
    assertTrue(
      (routed.previewParameterLimit == 3),
      "a non-default limit rides along too. spec=$routed",
    )
    val spec = routed
    assertEquals("com.example.ThemeProvider", spec.previewParameterProviderClassName)
    assertEquals(3, spec.previewParameterLimit)
  }

  test("routeTarget omits the provider token for an ordinary preview") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "plain",
              className = "com.example.PreviewsKt",
              functionName = "Plain",
              params = PreviewParamsEntry(widthDp = 100, heightDp = 100),
            ),
          ),
      )

    val routed = PreviewManifestRouter(manifest = manifest).routedSpec("plain")

    assertFalse((routed.previewParameterProviderClassName == ""))
    assertEquals(null, routed.previewParameterProviderClassName)
  }

  test("routeTarget emits wrapHeight for a widthDp-only preview - the TcpConnectPanel shape") {
    // Regression for the figma-svg collapse: the router MUST set the wrap flags, or RenderEngine
    // never enters the measure-and-crop path — leaving no-height previews reflowed past the 320px
    // frame to zero.
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "tcp",
              className = "com.example.PreviewsKt",
              functionName = "TcpConnectPanel",
              params = PreviewParamsEntry(widthDp = 340, density = 2.625f, showBackground = true),
            ),
          ),
      )
    val routed = PreviewManifestRouter(manifest = manifest).routedSpec("tcp")

    assertFalse(routed.wrapWidth, "width is pinned → no wrapWidth. spec=$routed")
    assertTrue(
      (routed.wrapHeight == true),
      "no height → wrapHeight=true must ride the payload. spec=$routed",
    )
    assertTrue((routed.widthPx == 893), "pinned width stays 340dp × 2.625 = 893px. spec=$routed")
    assertTrue(
      (routed.heightPx == 2100),
      "wrapped height uses the 800dp sandbox bound (2100px). spec=$routed",
    )
  }

  test("routeTarget emits both wrap flags for a no-size preview") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "sticker",
              className = "com.example.PreviewsKt",
              functionName = "Sticker",
              params = PreviewParamsEntry(density = 2.0f, showBackground = true),
            ),
          ),
      )
    val routed = PreviewManifestRouter(manifest = manifest).routedSpec("sticker")

    assertTrue((routed.wrapWidth == true), "wrapWidth=true must ride the payload. spec=$routed")
    assertTrue((routed.wrapHeight == true), "wrapHeight=true must ride the payload. spec=$routed")
  }

  test("routeTarget omits wrap flags for an explicitly sized preview") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "sized",
              className = "com.example.PreviewsKt",
              functionName = "Sized",
              params = PreviewParamsEntry(widthDp = 300, heightDp = 170),
            ),
          ),
      )
    val routed = PreviewManifestRouter(manifest = manifest).routedSpec("sized")

    assertFalse(routed.wrapWidth, "explicit size → no wrapWidth token. spec=$routed")
    assertFalse(routed.wrapHeight, "explicit size → no wrapHeight token. spec=$routed")
  }

  test("routeTarget omits wrapHeight when an inbound heightPx override pins the axis") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "tcp",
              className = "com.example.PreviewsKt",
              functionName = "TcpConnectPanel",
              params = PreviewParamsEntry(widthDp = 340, density = 2.625f),
            ),
          ),
      )
    val routed =
      PreviewManifestRouter(manifest = manifest).routedSpec("tcp", PreviewOverrides(heightPx = 900))

    assertFalse(
      routed.wrapHeight,
      "inbound heightPx override pins the axis → no wrapHeight. spec=$routed",
    )
    assertTrue((routed.heightPx == 900), "inbound heightPx override wins. spec=$routed")
  }

  test("routeTarget omits wrapperClassName when params has none") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "plain",
              className = "com.example.PreviewsKt",
              functionName = "Plain",
              params = PreviewParamsEntry(widthDp = 100, heightDp = 100),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val routed = router.routedSpec("plain")

    assertFalse(
      (routed.wrapperClassName == ""),
      "no wrapperClassName in manifest → no wrapperClassName= token in routed payload. spec=$routed",
    )
  }

  test("routeTarget forwards GLANCE_APPWIDGET kind from nested params") {
    // The gradle plugin's discovery emits `params.kind = "GLANCE_APPWIDGET"` for
    // `@androidx.glance.preview.Preview` functions; the daemon's render path needs the `kind=`
    // token in the rewritten payload to dispatch to `GlanceAppWidgetPreviewComposable`.
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "glance",
              className = "com.example.GlancePreviewsKt",
              functionName = "MyWidgetPreview",
              params = PreviewParamsEntry(widthDp = 200, heightDp = 200, kind = "GLANCE_APPWIDGET"),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val routed = router.routedSpec("glance")

    assertTrue(
      (routed.kind == "GLANCE_APPWIDGET"),
      "Glance previews must carry kind=GLANCE_APPWIDGET so RenderEngine routes through " +
        "GlanceAppWidgetPreviewComposable. spec=$routed",
    )
  }

  test("routeTarget preserves Wear theme catalog kind and display name") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "wearthemecatalog__Dark",
              className = "com.example.JetcasterWearDarkThemeCatalog",
              functionName = "Dark theme",
              params =
                PreviewParamsEntry(
                  name = "Dark",
                  widthDp = 227,
                  heightDp = 227,
                  kind = "WEAR_THEME_CATALOG",
                  wrapperClassName = "com.example.JetcasterWearDarkThemeCatalog",
                ),
            ),
          ),
      )

    val routed = PreviewManifestRouter(manifest = manifest).routedSpec("wearthemecatalog__Dark")
    val spec = routed

    assertTrue(
      spec.kind == "WEAR_THEME_CATALOG",
      "Wear theme catalogs must retain their strategy kind. spec=$routed",
    )
    assertTrue(
      spec.previewName == "Dark",
      "the synthetic sheet's clean theme name must survive routing. spec=$routed",
    )
    assertTrue(
      spec.wrapperClassName == "com.example.JetcasterWearDarkThemeCatalog",
      "the provider FQN must survive routing. spec=$routed",
    )
  }

  test("routeTarget derives uiMode=dark from the manifest night bit") {
    // A `_Dark` multipreview variant differs from its `_Light` sibling ONLY by
    // `@Preview(uiMode = UI_MODE_NIGHT_YES)`. Dropping the bit rendered both variants identically
    // (theme = whatever the previous render's night qualifier left behind), so the bundled
    // layout/semantics/figma-svg data products for the two variants were byte-equal and the
    // published catalog SVG's theme was render-order-dependent.
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "screen_Dark",
              className = "com.example.PreviewsKt",
              functionName = "Screen",
              // UI_MODE_NIGHT_YES (0x20) | UI_MODE_TYPE_NORMAL (0x01)
              params = PreviewParamsEntry(widthDp = 411, heightDp = 914, uiMode = 0x21),
            ),
            PreviewManifestEntry(
              id = "screen_Light",
              className = "com.example.PreviewsKt",
              functionName = "Screen",
              // UI_MODE_NIGHT_NO (0x10) | UI_MODE_TYPE_NORMAL (0x01)
              params = PreviewParamsEntry(widthDp = 411, heightDp = 914, uiMode = 0x11),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val dark = router.routedSpec("screen_Dark")
    val light = router.routedSpec("screen_Light")

    assertTrue(
      (dark.uiMode == RenderSpec.SpecUiMode.DARK),
      "night bit must emit uiMode=dark. payload=$dark",
    )
    // The no-night case must emit an EXPLICIT light: Robolectric qualifiers apply incrementally
    // (`setQualifiers("+…")`), so omitting the token would inherit the previous render's `night`.
    assertTrue(
      (light.uiMode == RenderSpec.SpecUiMode.LIGHT),
      "non-night must emit uiMode=light. payload=$light",
    )
  }

  test("routeTarget lets an inbound uiMode override win over the manifest bit") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "screen",
              className = "com.example.PreviewsKt",
              functionName = "Screen",
              params = PreviewParamsEntry(widthDp = 411, heightDp = 914, uiMode = 0x21),
            ),
          ),
      )
    val routed =
      PreviewManifestRouter(manifest = manifest)
        .routedSpec("screen", PreviewOverrides(uiMode = UiMode.LIGHT))

    assertTrue(
      (routed.uiMode == RenderSpec.SpecUiMode.LIGHT),
      "inbound override wins. spec=$routed",
    )
    assertFalse(
      (routed.uiMode == RenderSpec.SpecUiMode.DARK),
      "manifest bit must not double-emit. spec=$routed",
    )
  }

  /**
   * Issue #2883. `fontScale` and `locale` were the last two `@Preview` axes the router still
   * dropped: the DTO didn't declare them, so `ignoreUnknownKeys` swallowed them and a
   * large-font/locale annotation rendered exactly like its default sibling. That made the data
   * products those renders carry — layout, semantics and, most visibly, `compose/figma-svg` —
   * byte-identical across variants whose Gradle-rendered PNGs plainly differ.
   */
  test("routeTarget forwards fontScale and locale from nested params") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "large-font",
              className = "com.example.PreviewsKt",
              functionName = "FeedScreen",
              params = PreviewParamsEntry(widthDp = 400, fontScale = 1.5f, locale = "ar-XB"),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val routed = router.routedSpec("large-font")

    assertTrue((routed.fontScale == 1.5f), "fontScale must reach the render. spec=$routed")
    assertTrue((routed.localeTag == "ar-XB"), "locale must reach the render. spec=$routed")
  }

  test("routeTarget lets an inbound fontScale override the manifest") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "large-font",
              className = "com.example.PreviewsKt",
              functionName = "FeedScreen",
              params = PreviewParamsEntry(widthDp = 400, fontScale = 1.5f),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val routed = router.routedSpec("large-font", PreviewOverrides(fontScale = 2.0f))

    assertTrue((routed.fontScale == 2.0f), "inbound override wins. spec=$routed")
    assertEquals(2.0f, routed.fontScale, "manifest value must not survive the override")
  }

  test("routeTarget omits a redundant unit fontScale") {
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "plain",
              className = "com.example.PreviewsKt",
              functionName = "FeedScreen",
              params = PreviewParamsEntry(widthDp = 400, fontScale = 1.0f),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val routed = router.routedSpec("plain")

    assertNull(routed.fontScale, "1.0 is the annotation default")
  }

  test("routeTarget sizes a manifest-declared device from the device catalog") {
    // #3113 made a device frame own its size, so the resolver stops honouring the manifest's
    // widthDp/heightDp for a device preview. Nothing then supplied the device's own extent on this
    // path — `DeviceDimensions` was consulted only for an INBOUND `device=` override — so a Wear
    // preview routed at the fixed 320² default instead of 192dp × 2.0 = 384². The routed payload is
    // what the render body consumes, so assert the frame there, not just the wrap flags.
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "wear",
              className = "com.example.PreviewsKt",
              functionName = "WearTile",
              params =
                PreviewParamsEntry(
                  device = "id:wearos_small_round",
                  widthDp = 192,
                  heightDp = 192,
                  density = 2.0f,
                ),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val routed = router.routedSpec("wear")

    assertTrue((routed.widthPx == 384), "device frame width. spec=$routed")
    assertTrue((routed.heightPx == 384), "device frame height. spec=$routed")
    assertTrue((routed.device == "id:wearos_small_round"), "device id forwarded. spec=$routed")
    assertFalse((routed.wrapWidth == true), "a device frame never wraps. spec=$routed")
  }

  test("routeTarget truncates a fractional device frame exactly like the bake") {
    // Batch/live parity: `RenderPreviewsTask` converts a catalog-derived device frame with
    // `(dp * density).toInt()`, so this path must truncate too. `id:pixel_5` is the case that
    // exposes a rounding difference — 393dp × 2.75 = 1080.75 — where rounding half-up would put
    // the live render at 1081 px against a 1080 px baked snapshot.
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "phone",
              className = "com.example.PreviewsKt",
              functionName = "Phone",
              params = PreviewParamsEntry(device = "id:pixel_5", density = 2.75f),
            ),
          ),
      )

    val routed = PreviewManifestRouter(manifest = manifest).routedSpec("phone")

    assertTrue((routed.widthPx == 1080), "393dp × 2.75 truncates to 1080, not 1081. spec=$routed")
    assertTrue((routed.heightPx == 2340), "851dp × 2.75 truncates to 2340. spec=$routed")
  }

  test("routeTarget keeps an inbound explicit size over the device frame") {
    // Precedence is unchanged: an explicit inbound widthPx still beats the device-derived extent.
    val manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "wear",
              className = "com.example.PreviewsKt",
              functionName = "WearTile",
              params = PreviewParamsEntry(device = "id:wearos_small_round", density = 2.0f),
            ),
          ),
      )
    val router = PreviewManifestRouter(manifest = manifest)

    val routed = router.routedSpec("wear", PreviewOverrides(widthPx = 600))

    assertTrue((routed.widthPx == 600), "inbound width wins. spec=$routed")
    assertTrue((routed.heightPx == 384), "height still device-derived. spec=$routed")
  }

  test("routeTarget rotates a landscape device frame for orientation=portrait") {
    // #3547 — `?device=id:pixel_tablet&orientation=portrait` on the preview server rendered a
    // 2560x1600 landscape bitmap. The Android router forwarded `orientation` as a bare token and
    // never touched the device-derived pixels, so the frame stayed landscape while
    // `RenderEngine.applyPreviewQualifiers` derived a contradicting `port` qualifier from it.
    val router = routerWithSizedPreview()

    val routed =
      router.routedSpec(
        "sized",
        PreviewOverrides(device = "id:pixel_tablet", orientation = Orientation.PORTRAIT),
      )

    // Pixel Tablet: 1280x800dp at density 2.0 => 2560x1600px landscape, rotated to 1600x2560.
    assertTrue((routed.widthPx == 1600), "expected widthPx=1600 in $routed")
    assertTrue((routed.heightPx == 2560), "expected heightPx=2560 in $routed")
    assertTrue(
      (routed.orientation == RenderSpec.SpecOrientation.PORTRAIT),
      "orientation token must still ride along in $routed",
    )
  }

  test("routeTarget leaves a device frame already in the requested orientation alone") {
    val router = routerWithSizedPreview()

    val routed =
      router.routedSpec(
        "sized",
        PreviewOverrides(device = "id:pixel_tablet", orientation = Orientation.LANDSCAPE),
      )

    assertTrue((routed.widthPx == 2560), "expected widthPx=2560 in $routed")
    assertTrue((routed.heightPx == 1600), "expected heightPx=1600 in $routed")
  }

  test("routeTarget lets explicit pixels outrank the orientation request") {
    val router = routerWithSizedPreview()

    val routed =
      router.routedSpec(
        "sized",
        PreviewOverrides(
          device = "id:pixel_tablet",
          orientation = Orientation.PORTRAIT,
          widthPx = 900,
        ),
      )

    // Naming exact pixels outranks the rotation, so the caller's 900 stays on the width axis
    // rather than being swapped onto the height.
    assertTrue((routed.widthPx == 900), "expected widthPx=900 in $routed")
    assertTrue((routed.heightPx == 1600), "expected heightPx=1600 in $routed")
  }

  test("routeTarget rotates the manifest frame when no device is given") {
    // Orientation is not a device-only control: a preview with its own dp gets rotated too.
    val router = routerWithSizedPreview()

    val routed = router.routedSpec("sized", PreviewOverrides(orientation = Orientation.LANDSCAPE))

    assertTrue((routed.widthPx == 400), "expected widthPx=400 in $routed")
    assertTrue((routed.heightPx == 200), "expected heightPx=200 in $routed")
  }
}

/** Routes [previewId] with [overrides] and unwraps the resolved spec the router produced. */
private fun PreviewManifestRouter.routedSpec(
  previewId: String,
  overrides: PreviewOverrides? = null,
): RenderSpec =
  (routeTarget(RenderTarget.Preview(previewId = previewId, overrides = overrides))
      as RenderTarget.Spec)
    .spec

private val json = Json { ignoreUnknownKeys = true }

/** A 200x400px portrait preview (100x200dp at density 2.0), sized on both axes so no wrap. */
private fun routerWithSizedPreview(): PreviewManifestRouter =
  PreviewManifestRouter(
    manifest =
      PreviewManifest(
        previews =
          listOf(
            PreviewManifestEntry(
              id = "sized",
              className = "com.example.PreviewsKt",
              functionName = "Sized",
              params = PreviewParamsEntry(widthDp = 100, heightDp = 200, density = 2.0f),
            ),
          ),
      ),
  )
