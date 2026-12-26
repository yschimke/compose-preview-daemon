package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.daemon.protocol.LauncherResizeAxes
import ee.schimke.composeai.daemon.protocol.LauncherResizeOrder
import ee.schimke.composeai.daemon.protocol.LauncherWidgetOverride
import ee.schimke.composeai.daemon.protocol.LauncherWidgetSize
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.WallpaperOverride
import ee.schimke.composeai.data.render.PreviewContext
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.compose.AroundComposableHook
import ee.schimke.composeai.data.render.extensions.compose.hasAroundComposableHook
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val LauncherWidgetDataProductTest by testSuite {
  test("extension declares around composable hook") {
    val extension =
      LauncherWidgetExtension(LauncherWidgetOverride(cells = LauncherWidgetSize(2, 3)))
    val hook: AroundComposableHook = extension

    assertEquals(DataExtensionId("compose/launcher-widget"), extension.id)
    assertEquals(setOf(DataExtensionHookKind.AroundComposable), extension.hooks)
    assertEquals(DataExtensionPhase.OuterEnvironment, extension.constraints.phase)
    assertTrue(extension.hasAroundComposableHook)
    assertEquals(extension, hook)
  }

  test("planner returns around composable when override present") {
    val planner = LauncherWidgetPreviewOverrideExtension()
    val planned =
      planner.plan(
        PreviewOverrides(launcherWidget = LauncherWidgetOverride(cells = LauncherWidgetSize(4, 2))),
      )
    assertTrue(planned is AroundComposableHook, "expected planner to produce a hook")
    assertEquals(DataExtensionId("compose/launcher-widget"), planned!!.id)
  }

  test("planner abstains when override absent") {
    val planner = LauncherWidgetPreviewOverrideExtension()
    assertEquals(null, planner.plan(PreviewOverrides()))
    assertEquals(null, planner.plan(PreviewOverrides(widthPx = 64)))
    // Unrelated overrides on the same bag don't accidentally trigger the planner.
    assertEquals(
      null,
      planner.plan(PreviewOverrides(wallpaper = WallpaperOverride(seedColor = "#FF3366"))),
    )
  }

  test("resolve clamps cells into configured bounds") {
    val resolved =
      LauncherWidgetOverride(
          cells = LauncherWidgetSize(7, 0),
          minCells = LauncherWidgetSize(1, 3),
          maxCells = LauncherWidgetSize(4, 5),
        )
        .resolve()
    assertEquals(LauncherWidgetSize(4, 3), resolved.cells)
  }

  test("resolve applies default bounds when none specified") {
    // Bare override with no min/max — defaults clamp 7×7 into 1×1..5×5.
    val resolved = LauncherWidgetOverride(cells = LauncherWidgetSize(7, 7)).resolve()
    assertEquals(LauncherWidgetSize(5, 5), resolved.cells)
    assertEquals(72, resolved.cellSizeDp)
    assertEquals(8, resolved.cellSpacingDp)
  }

  test("resolve honours caller cell size and spacing") {
    val resolved =
      LauncherWidgetOverride(cells = LauncherWidgetSize(2, 2), cellSizeDp = 96, cellSpacingDp = 12)
        .resolve()
    assertEquals(96, resolved.cellSizeDp)
    assertEquals(12, resolved.cellSpacingDp)
  }

  test("resolve launcher mode defaults off and honours the flag") {
    assertEquals(
      false,
      LauncherWidgetOverride(cells = LauncherWidgetSize(2, 2)).resolve().launcherMode,
    )
    assertEquals(
      true,
      LauncherWidgetOverride(cells = LauncherWidgetSize(2, 2), launcherMode = true)
        .resolve()
        .launcherMode,
    )
  }

  test("resolve rejects inverted bounds") {
    val override =
      LauncherWidgetOverride(
        cells = LauncherWidgetSize(2, 2),
        minCells = LauncherWidgetSize(4, 4),
        maxCells = LauncherWidgetSize(1, 1),
      )
    assertFailsWith<IllegalArgumentException> { override.resolve() }
  }

  test("resolve clamps negative dimensions to zero") {
    // `cellSizeDp = -5` is nonsensical but the protocol allows any Int; coerceAtLeast(0)
    // protects the dp-multiply arithmetic from producing negative `widthDp`.
    val resolved =
      LauncherWidgetOverride(cells = LauncherWidgetSize(1, 1), cellSizeDp = -5, cellSpacingDp = -2)
        .resolve()
    assertEquals(0, resolved.cellSizeDp)
    assertEquals(0, resolved.cellSpacingDp)
  }

  test("stops diagonal walks the spec example") {
    // 1×1 → 4×2 under DIAGONAL must visit exactly 1×1, 2×1, 3×2, 4×2.
    val stops =
      launcherWidgetStops(
        LauncherWidgetSize(1, 1),
        LauncherWidgetSize(4, 2),
        LauncherResizeOrder.DIAGONAL,
      )
    assertEquals(
      listOf(
        LauncherWidgetSize(1, 1),
        LauncherWidgetSize(2, 1),
        LauncherWidgetSize(3, 2),
        LauncherWidgetSize(4, 2),
      ),
      stops,
    )
  }

  test("stops width first walks one axis to completion") {
    val stops =
      launcherWidgetStops(
        LauncherWidgetSize(1, 1),
        LauncherWidgetSize(4, 2),
        LauncherResizeOrder.WIDTH_FIRST,
      )
    assertEquals(
      listOf(
        LauncherWidgetSize(1, 1),
        LauncherWidgetSize(2, 1),
        LauncherWidgetSize(3, 1),
        LauncherWidgetSize(4, 1),
        LauncherWidgetSize(4, 2),
      ),
      stops,
    )
  }

  test("stops height first walks height to completion") {
    val stops =
      launcherWidgetStops(
        LauncherWidgetSize(1, 1),
        LauncherWidgetSize(4, 2),
        LauncherResizeOrder.HEIGHT_FIRST,
      )
    assertEquals(
      listOf(
        LauncherWidgetSize(1, 1),
        LauncherWidgetSize(1, 2),
        LauncherWidgetSize(2, 2),
        LauncherWidgetSize(3, 2),
        LauncherWidgetSize(4, 2),
      ),
      stops,
    )
  }

  test("stops default order is width first") {
    assertEquals(
      launcherWidgetStops(
        LauncherWidgetSize(1, 1),
        LauncherWidgetSize(4, 2),
        LauncherResizeOrder.WIDTH_FIRST,
      ),
      launcherWidgetStops(LauncherWidgetSize(1, 1), LauncherWidgetSize(4, 2)),
    )
  }

  for (order in LauncherResizeOrder.entries) {
    test("stops zero delta collapses to single stop in every order: $order") {
      assertEquals(
        listOf(LauncherWidgetSize(2, 3)),
        launcherWidgetStops(LauncherWidgetSize(2, 3), LauncherWidgetSize(2, 3), order),
      )
    }
  }

  for (order in LauncherResizeOrder.entries) {
    test("stops pure horizontal grow is independent of order: $order") {
      val expected =
        listOf(
          LauncherWidgetSize(1, 2),
          LauncherWidgetSize(2, 2),
          LauncherWidgetSize(3, 2),
          LauncherWidgetSize(4, 2),
        )

      assertEquals(
        expected,
        launcherWidgetStops(LauncherWidgetSize(1, 2), LauncherWidgetSize(4, 2), order),
      )
    }
  }

  test("stops shrink walks the diagonal path in reverse") {
    val forward =
      launcherWidgetStops(
        LauncherWidgetSize(1, 1),
        LauncherWidgetSize(4, 2),
        LauncherResizeOrder.DIAGONAL,
      )
    val reverse =
      launcherWidgetStops(
        LauncherWidgetSize(4, 2),
        LauncherWidgetSize(1, 1),
        LauncherResizeOrder.DIAGONAL,
      )
    assertEquals(forward.reversed(), reverse)
  }

  // -----------------------------------------------------------------------
  // LauncherWidgetDataProductRegistry — captures the resolved cells + dp
  // footprint per preview for `data/fetch?kind=compose/launcher-widget`.
  // -----------------------------------------------------------------------
  test("registry capabilities advertise inline no rerender product") {
    val registry = LauncherWidgetDataProductRegistry()
    val cap = registry.capabilities.single()
    assertEquals("compose/launcher-widget", cap.kind)
    assertEquals(1, cap.schemaVersion)
    assertEquals(DataProductTransport.INLINE, cap.transport)
    assertTrue(cap.attachable)
    assertTrue(cap.fetchable)
    assertEquals(false, cap.requiresRerender)
  }

  test("registry fetch before any render returns not available") {
    val registry = LauncherWidgetDataProductRegistry()
    val outcome =
      registry.fetch("preview-1", "compose/launcher-widget", params = null, inline = true)
    assertEquals(DataProductRegistry.Outcome.NotAvailable, outcome)
  }

  test("registry on render with override captures resolved size and dp footprint") {
    val registry = LauncherWidgetDataProductRegistry()
    val result = stubRenderResult()
    val overrides =
      PreviewOverrides(launcherWidget = LauncherWidgetOverride(cells = LauncherWidgetSize(4, 2)))

    registry.onRender("preview-1", result, overrides, previewContext = null)

    val outcome =
      registry.fetch("preview-1", "compose/launcher-widget", params = null, inline = true)
    assertTrue(outcome is DataProductRegistry.Outcome.Ok)
    val payload = (outcome as DataProductRegistry.Outcome.Ok).result.payload!!.jsonObject
    val cells = payload["cells"]!!.jsonObject
    assertEquals(4, cells["width"]!!.jsonPrimitive.content.toInt())
    assertEquals(2, cells["height"]!!.jsonPrimitive.content.toInt())
    // 4*72 + 3*8 = 312, 2*72 + 1*8 = 152 at the connector defaults
    assertEquals(72, payload["cellSizeDp"]!!.jsonPrimitive.content.toInt())
    assertEquals(8, payload["cellSpacingDp"]!!.jsonPrimitive.content.toInt())
    assertEquals(312, payload["widthDp"]!!.jsonPrimitive.content.toInt())
    assertEquals(152, payload["heightDp"]!!.jsonPrimitive.content.toInt())
  }

  test("registry on render echoes launcher mode flag") {
    val registry = LauncherWidgetDataProductRegistry()
    registry.onRender(
      "preview-1",
      stubRenderResult(),
      PreviewOverrides(
        launcherWidget =
          LauncherWidgetOverride(cells = LauncherWidgetSize(4, 2), launcherMode = true),
      ),
      previewContext = null,
    )
    val outcome =
      registry.fetch("preview-1", "compose/launcher-widget", null, true)
        as DataProductRegistry.Outcome.Ok
    assertEquals(
      true,
      outcome.result.payload!!.jsonObject["launcherMode"]!!.jsonPrimitive.content.toBoolean(),
    )

    // Default render without the flag reports false.
    registry.onRender(
      "preview-2",
      stubRenderResult(),
      PreviewOverrides(launcherWidget = LauncherWidgetOverride(cells = LauncherWidgetSize(2, 2))),
      previewContext = null,
    )
    val plain =
      registry.fetch("preview-2", "compose/launcher-widget", null, true)
        as DataProductRegistry.Outcome.Ok
    assertEquals(
      false,
      plain.result.payload!!.jsonObject["launcherMode"]!!.jsonPrimitive.content.toBoolean(),
    )
  }

  test("registry on render with clamping captures post clamp cells") {
    val registry = LauncherWidgetDataProductRegistry()
    val overrides =
      PreviewOverrides(
        launcherWidget =
          LauncherWidgetOverride(
            cells = LauncherWidgetSize(7, 7),
            minCells = LauncherWidgetSize(1, 3),
            maxCells = LauncherWidgetSize(4, 5),
          ),
      )

    registry.onRender("preview-1", stubRenderResult(), overrides, previewContext = null)

    val outcome =
      registry.fetch("preview-1", "compose/launcher-widget", null, true)
        as DataProductRegistry.Outcome.Ok
    val cells = outcome.result.payload!!.jsonObject["cells"]!!.jsonObject
    assertEquals(4, cells["width"]!!.jsonPrimitive.content.toInt())
    assertEquals(5, cells["height"]!!.jsonPrimitive.content.toInt())
  }

  test("registry on render without override drops previous capture") {
    val registry = LauncherWidgetDataProductRegistry()
    val result = stubRenderResult()

    registry.onRender(
      "preview-1",
      result,
      PreviewOverrides(launcherWidget = LauncherWidgetOverride(cells = LauncherWidgetSize(2, 2))),
      previewContext = null,
    )
    assertTrue(
      registry.fetch("preview-1", "compose/launcher-widget", null, true)
        is DataProductRegistry.Outcome.Ok,
    )

    registry.onRender("preview-1", result, overrides = null, previewContext = null)

    assertEquals(
      DataProductRegistry.Outcome.NotAvailable,
      registry.fetch("preview-1", "compose/launcher-widget", null, true),
    )
  }

  test("registry attachments returned for subscribed kind") {
    val registry = LauncherWidgetDataProductRegistry()
    registry.onRender(
      "preview-1",
      stubRenderResult(),
      PreviewOverrides(launcherWidget = LauncherWidgetOverride(cells = LauncherWidgetSize(2, 2))),
      previewContext = null,
    )

    val attachments = registry.attachmentsFor("preview-1", setOf("compose/launcher-widget"))
    assertEquals(1, attachments.size)
    assertEquals("compose/launcher-widget", attachments.single().kind)
  }

  // -----------------------------------------------------------------------
  // LauncherWidgetMetadataChannel — per-render carrier for widget-source
  // metadata (Glance previewSizeMode reflection, future XML auto-discovery).
  // Verified via the registry's onRender path since the channel's consume is
  // internal and the registry is the only intended reader.
  // -----------------------------------------------------------------------
  test("channel offer no op when current preview id unset") {
    val registry = LauncherWidgetDataProductRegistry()
    LauncherWidgetMetadataChannel.setCurrentPreviewId(null)
    // Should silently no-op — no id to key on.
    LauncherWidgetMetadataChannel.offer(
      LauncherWidgetMetadata(resizeAxes = LauncherResizeAxes.NONE),
    )
    registry.onRender("preview-x", stubRenderResult(), overrides = null, previewContext = null)
    assertEquals(
      DataProductRegistry.Outcome.NotAvailable,
      registry.fetch("preview-x", "compose/launcher-widget", null, true),
    )
  }

  test("registry on render picks up channel metadata for glance responsive") {
    val registry = LauncherWidgetDataProductRegistry()
    val responsive =
      LauncherWidgetMetadata(
        supportedCells = listOf(LauncherWidgetSize(2, 1), LauncherWidgetSize(4, 2)),
        resizeAxes = LauncherResizeAxes.BOTH,
      )
    LauncherWidgetMetadataChannel.setCurrentPreviewId("preview-1")
    try {
      LauncherWidgetMetadataChannel.offer(responsive)
    } finally {
      LauncherWidgetMetadataChannel.setCurrentPreviewId(null)
    }
    // No override — the registry should still surface a payload from the channel alone.
    registry.onRender("preview-1", stubRenderResult(), overrides = null, previewContext = null)

    val outcome =
      registry.fetch("preview-1", "compose/launcher-widget", null, true)
        as DataProductRegistry.Outcome.Ok
    val payload = outcome.result.payload!!.jsonObject
    val supported = payload["supportedCells"]!!.jsonArray
    assertEquals(2, supported.size)
    assertEquals("both", payload["resizeAxes"]!!.jsonPrimitive.content)
  }

  test("registry on render glance single signals no resize") {
    val registry = LauncherWidgetDataProductRegistry()
    LauncherWidgetMetadataChannel.setCurrentPreviewId("preview-1")
    try {
      LauncherWidgetMetadataChannel.offer(
        LauncherWidgetMetadata(supportedCells = emptyList(), resizeAxes = LauncherResizeAxes.NONE),
      )
    } finally {
      LauncherWidgetMetadataChannel.setCurrentPreviewId(null)
    }
    registry.onRender("preview-1", stubRenderResult(), overrides = null, previewContext = null)

    val outcome =
      registry.fetch("preview-1", "compose/launcher-widget", null, true)
        as DataProductRegistry.Outcome.Ok
    val payload = outcome.result.payload!!.jsonObject
    assertEquals(0, payload["supportedCells"]!!.jsonArray.size)
    assertEquals("none", payload["resizeAxes"]!!.jsonPrimitive.content)
  }
}

private fun stubRenderResult(): RenderResult =
  RenderResult(
    id = 1L,
    classLoaderHashCode = 0,
    classLoaderName = "test",
    previewContext =
      PreviewContext(
        previewId = "preview-1",
        backend = "test",
        renderMode = null,
        outputBaseName = null,
      ),
  )
