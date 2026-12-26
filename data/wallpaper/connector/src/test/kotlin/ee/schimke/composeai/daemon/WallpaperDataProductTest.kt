package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.WallpaperOverride
import ee.schimke.composeai.daemon.protocol.WallpaperPaletteStyle
import ee.schimke.composeai.data.render.PreviewContext
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.compose.AroundComposableHook
import ee.schimke.composeai.data.render.extensions.compose.hasAroundComposableHook
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val WallpaperDataProductTest by testSuite {
  test("wallpaper override extension declares around composable hook") {
    val extension = WallpaperOverrideExtension(WallpaperOverride(seedColor = "#FF3366"))
    val hook: AroundComposableHook = extension

    assertEquals(DataExtensionId("compose/wallpaper"), extension.id)
    assertEquals(setOf(DataExtensionHookKind.AroundComposable), extension.hooks)
    assertEquals(DataExtensionPhase.UserEnvironment, extension.constraints.phase)
    assertTrue(extension.hasAroundComposableHook)
    assertEquals(extension, hook)
  }

  test("wallpaper planner returns around composable when seed present") {
    val planner = WallpaperPreviewOverrideExtension()
    val planned =
      planner.plan(PreviewOverrides(wallpaper = WallpaperOverride(seedColor = "#FF3366")))
    assertTrue(planned is AroundComposableHook, "expected planner to produce a hook")
    assertEquals(DataExtensionId("compose/wallpaper"), planned!!.id)
  }

  test("wallpaper planner abstains when seed absent") {
    val planner = WallpaperPreviewOverrideExtension()
    assertEquals(null, planner.plan(PreviewOverrides()))
    assertEquals(null, planner.plan(PreviewOverrides(widthPx = 64)))
  }

  test("capabilities advertise compose wallpaper as inline no rerender product") {
    val registry = WallpaperDataProductRegistry()
    val cap = registry.capabilities.single()
    assertEquals("compose/wallpaper", cap.kind)
    assertEquals(1, cap.schemaVersion)
    assertEquals(DataProductTransport.INLINE, cap.transport)
    assertTrue(cap.attachable)
    assertTrue(cap.fetchable)
    assertEquals(false, cap.requiresRerender)
  }

  test("fetch before any render returns not available") {
    val registry = WallpaperDataProductRegistry()
    val outcome = registry.fetch("preview-1", "compose/wallpaper", params = null, inline = true)
    assertEquals(DataProductRegistry.Outcome.NotAvailable, outcome)
  }

  test("fetch unknown kind returns unknown") {
    val registry = WallpaperDataProductRegistry()
    val outcome = registry.fetch("preview-1", "compose/theme", params = null, inline = true)
    assertEquals(DataProductRegistry.Outcome.Unknown, outcome)
  }

  test("on render with override captures seed for subsequent fetch") {
    val registry = WallpaperDataProductRegistry()
    val result = stubRenderResult()
    val overrides = PreviewOverrides(wallpaper = WallpaperOverride(seedColor = "#FF3366FF"))

    registry.onRender("preview-1", result, overrides, previewContext = null)

    val outcome = registry.fetch("preview-1", "compose/wallpaper", params = null, inline = true)
    assertTrue(outcome is DataProductRegistry.Outcome.Ok)
    val payload = (outcome as DataProductRegistry.Outcome.Ok).result.payload!!.jsonObject
    assertEquals("#FF3366FF", payload["seedColor"]!!.jsonPrimitive.content)
    assertEquals(false, payload["isDark"]!!.jsonPrimitive.boolean)
    assertEquals("tonalSpot", payload["paletteStyle"]!!.jsonPrimitive.content)
    assertEquals(0.0, payload["contrastLevel"]!!.jsonPrimitive.content.toDouble(), 0.0001)
    val derived = payload["derivedColorScheme"]!!.jsonObject
    assertNotNull(derived["primary"])
    assertTrue(derived["primary"]!!.jsonPrimitive.content.matches(Regex("#[0-9A-F]{8}")))
  }

  test("on render propagates palette style and contrast into payload") {
    val registry = WallpaperDataProductRegistry()
    val tonalResult = stubRenderResult()
    val vibrantResult = stubRenderResult()

    registry.onRender(
      "preview-1",
      tonalResult,
      PreviewOverrides(
        wallpaper =
          WallpaperOverride(
            seedColor = "#FF3366FF",
            paletteStyle = WallpaperPaletteStyle.TONAL_SPOT,
            contrastLevel = 0.0,
          ),
      ),
      previewContext = null,
    )
    val tonalPrimary =
      ((registry.fetch("preview-1", "compose/wallpaper", null, true)
          as DataProductRegistry.Outcome.Ok)
        .result
        .payload!!
        .jsonObject["derivedColorScheme"]!!
        .jsonObject["primary"]!!
        .jsonPrimitive
        .content)

    registry.onRender(
      "preview-1",
      vibrantResult,
      PreviewOverrides(
        wallpaper =
          WallpaperOverride(
            seedColor = "#FF3366FF",
            paletteStyle = WallpaperPaletteStyle.VIBRANT,
            contrastLevel = 1.0,
          ),
      ),
      previewContext = null,
    )
    val vibrantOutcome =
      registry.fetch("preview-1", "compose/wallpaper", null, true) as DataProductRegistry.Outcome.Ok
    val vibrantPayload = vibrantOutcome.result.payload!!.jsonObject
    assertEquals("vibrant", vibrantPayload["paletteStyle"]!!.jsonPrimitive.content)
    assertEquals(1.0, vibrantPayload["contrastLevel"]!!.jsonPrimitive.content.toDouble(), 0.0001)
    val vibrantPrimary =
      vibrantPayload["derivedColorScheme"]!!.jsonObject["primary"]!!.jsonPrimitive.content
    assertNotEquals(
      tonalPrimary,
      vibrantPrimary,
      "vibrant + high contrast should produce a different primary than tonalSpot/default",
    )
  }

  test("on render without override drops previous capture") {
    val registry = WallpaperDataProductRegistry()
    val result = stubRenderResult()

    registry.onRender(
      "preview-1",
      result,
      PreviewOverrides(wallpaper = WallpaperOverride(seedColor = "#FF3366FF")),
      previewContext = null,
    )
    assertTrue(
      registry.fetch("preview-1", "compose/wallpaper", null, true)
        is DataProductRegistry.Outcome.Ok,
    )

    registry.onRender("preview-1", result, overrides = null, previewContext = null)

    assertEquals(
      DataProductRegistry.Outcome.NotAvailable,
      registry.fetch("preview-1", "compose/wallpaper", null, true),
    )
  }

  test("on render with explicit is dark flips derived brightness") {
    val registry = WallpaperDataProductRegistry()
    val result = stubRenderResult()

    registry.onRender(
      "preview-1",
      result,
      PreviewOverrides(wallpaper = WallpaperOverride(seedColor = "#FF3366FF", isDark = true)),
      previewContext = null,
    )

    val outcome =
      registry.fetch("preview-1", "compose/wallpaper", null, true) as DataProductRegistry.Outcome.Ok
    val payload = outcome.result.payload!!.jsonObject
    assertEquals(true, payload["isDark"]!!.jsonPrimitive.boolean)
  }

  test("attachments returned for subscribed kind") {
    val registry = WallpaperDataProductRegistry()
    registry.onRender(
      "preview-1",
      stubRenderResult(),
      PreviewOverrides(wallpaper = WallpaperOverride(seedColor = "#FF3366FF")),
      previewContext = null,
    )

    val attachments = registry.attachmentsFor("preview-1", setOf("compose/wallpaper"))
    assertEquals(1, attachments.size)
    assertEquals("compose/wallpaper", attachments.single().kind)
    assertEquals(1, attachments.single().schemaVersion)
  }

  test("attachments empty when kind not in set") {
    val registry = WallpaperDataProductRegistry()
    registry.onRender(
      "preview-1",
      stubRenderResult(),
      PreviewOverrides(wallpaper = WallpaperOverride(seedColor = "#FF3366FF")),
      previewContext = null,
    )

    assertEquals(emptyList<Any>(), registry.attachmentsFor("preview-1", setOf("compose/theme")))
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
