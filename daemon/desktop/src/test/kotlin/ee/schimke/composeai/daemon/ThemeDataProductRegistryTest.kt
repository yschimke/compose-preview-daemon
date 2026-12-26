package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.data.theme.ResolvedThemeTokens
import ee.schimke.composeai.data.theme.ThemePayload
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val ThemeDataProductRegistryTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("capabilities advertise compose theme as medium cost inline product") {
        val registry = ThemeDataProductRegistry()
        val cap = registry.capabilities.single()
        assertEquals("compose/theme", cap.kind)
        assertEquals(2, cap.schemaVersion)
        assertEquals(DataProductTransport.INLINE, cap.transport)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertTrue(cap.requiresRerender)
      }

      test("fetch without captured payload requires theme rerender") {
        val registry = ThemeDataProductRegistry()
        val outcome = registry.fetch("preview-1", "compose/theme", params = null, inline = true)
        assertTrue(outcome is DataProductRegistry.Outcome.RequiresRerender)
        assertEquals("theme", (outcome as DataProductRegistry.Outcome.RequiresRerender).mode)
      }

      test("theme mode render captures material tokens for fetch and attachments") {
        val outputDir = tempFolder.resolve("renders").apply { mkdirs() }
        val registry = ThemeDataProductRegistry()
        val engine =
          RenderEngine(
            outputDir = outputDir,
            previewContextCapture =
              object : RenderEngine.PreviewContextCapture {
                override fun shouldCapture(previewId: String?, renderMode: String?): Boolean =
                  registry.shouldCapture(previewId, renderMode)
              },
          )

        val result =
          engine.render(
            spec =
              RenderSpec(
                previewId = "preview-1",
                renderMode = "theme",
                className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                functionName = "RedSquare",
                widthPx = 32,
                heightPx = 32,
                density = 1.0f,
                outputBaseName = "theme-red-square",
              ),
            requestId = RenderHost.nextRequestId(),
          )
        registry.onRender("preview-1", result)

        val fetch =
          registry.fetch("preview-1", "compose/theme", params = null, inline = true)
            as DataProductRegistry.Outcome.Ok
        assertEquals("compose/theme", fetch.result.kind)
        val payload = fetch.result.payload!!.jsonObject
        val tokens = payload["resolvedTokens"]!!.jsonObject
        val colorScheme = tokens["colorScheme"]!!.jsonObject
        assertTrue(colorScheme["primary"]!!.jsonPrimitive.content.matches(Regex("#[0-9A-F]{8}")))
        assertNotNull(tokens["typography"]!!.jsonObject["titleMedium"])
        assertNotNull(tokens["shapes"]!!.jsonObject["medium"])
        assertEquals(0, payload["consumers"]!!.jsonArray.size)

        val attachments = registry.attachmentsFor("preview-1", setOf("compose/theme"))
        assertEquals(1, attachments.size)
        assertEquals("compose/theme", attachments.single().kind)
        assertEquals(
          colorScheme["primary"],
          attachments
            .single()
            .payload!!
            .jsonObject["resolvedTokens"]!!
            .jsonObject["colorScheme"]!!
            .jsonObject["primary"],
        )
      }

      test("theme mode render attributes consumers to tokens read") {
        val outputDir = tempFolder.resolve("renders-consumers").apply { mkdirs() }
        val registry = ThemeDataProductRegistry()
        val engine =
          RenderEngine(
            outputDir = outputDir,
            previewContextCapture =
              object : RenderEngine.PreviewContextCapture {
                override fun shouldCapture(previewId: String?, renderMode: String?): Boolean =
                  registry.shouldCapture(previewId, renderMode)
              },
          )

        val result =
          engine.render(
            spec =
              RenderSpec(
                previewId = "preview-consumers",
                renderMode = "theme",
                className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                functionName = "ThemedAttributionText",
                widthPx = 64,
                heightPx = 64,
                density = 1.0f,
                outputBaseName = "theme-consumers",
              ),
            requestId = RenderHost.nextRequestId(),
          )
        registry.onRender("preview-consumers", result)

        val fetch =
          registry.fetch("preview-consumers", "compose/theme", params = null, inline = true)
            as DataProductRegistry.Outcome.Ok
        val payload = fetch.result.payload!!.jsonObject
        val consumers = payload["consumers"]!!.jsonArray
        assertTrue(consumers.isNotEmpty(), "expected at least one attributed consumer")

        val tokensPerNode = consumers.map { entry ->
          entry.jsonObject["tokens"]!!.jsonArray.map { it.jsonPrimitive.content }
        }
        assertTrue(
          tokensPerNode.any { "error" in it },
          "expected a consumer attributed to the error colour",
        )
        assertTrue(
          tokensPerNode.any { "titleMedium" in it },
          "expected a consumer attributed to titleMedium typography",
        )
        // nodeId must live in the same SemanticsNode id space as compose/semantics so the two
        // products
        // join directly — those ids are numeric.
        consumers.forEach { entry ->
          val nodeId = entry.jsonObject["nodeId"]!!.jsonPrimitive.content
          assertTrue(
            nodeId.toIntOrNull() != null,
            "nodeId should be a numeric semantics id, was '$nodeId'",
          )
        }
      }

      test("theme mode prefers preview local material theme tokens") {
        val outputDir = tempFolder.resolve("renders-local-theme").apply { mkdirs() }
        val registry = ThemeDataProductRegistry()
        val engine =
          RenderEngine(
            outputDir = outputDir,
            previewContextCapture =
              object : RenderEngine.PreviewContextCapture {
                override fun shouldCapture(previewId: String?, renderMode: String?): Boolean =
                  registry.shouldCapture(previewId, renderMode)
              },
          )

        val result =
          engine.render(
            spec =
              RenderSpec(
                previewId = "preview-local-theme",
                renderMode = "theme",
                className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                functionName = "ThemedPrimarySquare",
                widthPx = 32,
                heightPx = 32,
                density = 1.0f,
                outputBaseName = "theme-local-square",
              ),
            requestId = RenderHost.nextRequestId(),
          )
        registry.onRender("preview-local-theme", result)

        val fetch =
          registry.fetch("preview-local-theme", "compose/theme", params = null, inline = true)
            as DataProductRegistry.Outcome.Ok
        val colorScheme =
          fetch.result.payload!!
            .jsonObject["resolvedTokens"]!!
            .jsonObject["colorScheme"]!!
            .jsonObject
        assertEquals("#FF123456", colorScheme["primary"]!!.jsonPrimitive.content)
      }

      test("subscribed preview captures on default render") {
        val outputDir = tempFolder.resolve("renders").apply { mkdirs() }
        val registry = ThemeDataProductRegistry()
        registry.onSubscribe("preview-2", "compose/theme", JsonPrimitive("ignored"))
        val engine =
          RenderEngine(
            outputDir = outputDir,
            previewContextCapture =
              object : RenderEngine.PreviewContextCapture {
                override fun shouldCapture(previewId: String?, renderMode: String?): Boolean =
                  registry.shouldCapture(previewId, renderMode)
              },
          )

        val result =
          engine.render(
            spec =
              RenderSpec(
                previewId = "preview-2",
                className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                functionName = "RedSquare",
                widthPx = 32,
                heightPx = 32,
                density = 1.0f,
                outputBaseName = "subscribed-theme-red-square",
              ),
            requestId = RenderHost.nextRequestId(),
          )
        registry.onRender("preview-2", result)

        val outcome = registry.fetch("preview-2", "compose/theme", params = null, inline = true)
        assertTrue(outcome is DataProductRegistry.Outcome.Ok)
      }

      test("desktop host resolves preview id payload and theme mode") {
        val outputDir = tempFolder.resolve("renders").apply { mkdirs() }
        val registry = ThemeDataProductRegistry()
        val engine =
          RenderEngine(
            outputDir = outputDir,
            previewContextCapture =
              object : RenderEngine.PreviewContextCapture {
                override fun shouldCapture(previewId: String?, renderMode: String?): Boolean =
                  registry.shouldCapture(previewId, renderMode)
              },
          )
        val host =
          DesktopHost(
            engine = engine,
            previewSpecResolver = { previewId ->
              if (previewId == "preview-3") {
                RenderSpec(
                  className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                  functionName = "RedSquare",
                  widthPx = 32,
                  heightPx = 32,
                  density = 1.0f,
                  outputBaseName = "host-theme-red-square",
                )
              } else null
            },
          )
        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(
                id = RenderHost.nextRequestId(),
                target = RenderTarget.Preview(previewId = "preview-3", renderMode = "theme"),
              ),
            )
          registry.onRender("preview-3", result)
          val outcome = registry.fetch("preview-3", "compose/theme", params = null, inline = true)
          assertTrue(outcome is DataProductRegistry.Outcome.Ok)
        } finally {
          host.shutdown()
        }
      }

      test("non theme render clears stale payload for preview") {
        val registry = ThemeDataProductRegistry()
        registry.capture(
          "preview-3",
          ThemePayload(
            resolvedTokens =
              ResolvedThemeTokens(
                colorScheme = emptyMap(),
                typography = emptyMap(),
                shapes = emptyMap(),
              ),
          ),
        )

        registry.onRender(
          "preview-3",
          RenderResult(id = 1, classLoaderHashCode = 1, classLoaderName = "test"),
        )
        val freshFetch = registry.fetch("preview-3", "compose/theme", params = null, inline = true)
        assertTrue(freshFetch is DataProductRegistry.Outcome.Ok)

        registry.onRender(
          "preview-3",
          RenderResult(id = 2, classLoaderHashCode = 1, classLoaderName = "test"),
        )
        val staleFetch = registry.fetch("preview-3", "compose/theme", params = null, inline = true)
        assertTrue(staleFetch is DataProductRegistry.Outcome.RequiresRerender)
      }
    }
}
