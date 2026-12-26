package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.daemon.protocol.DataProductTransport
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.RemoteComposeOverride
import ee.schimke.composeai.daemon.protocol.RemoteComposeProfile
import ee.schimke.composeai.daemon.protocol.RemoteHostAction
import ee.schimke.composeai.daemon.protocol.RemoteNamedValue
import ee.schimke.composeai.data.remotecompose.RemoteComposeDeclarationsPayload
import ee.schimke.composeai.data.remotecompose.RemoteComposeDocumentPayload
import ee.schimke.composeai.data.remotecompose.RemoteComposeKnobDeclaration
import ee.schimke.composeai.data.remotecompose.RemoteComposePayload
import ee.schimke.composeai.data.render.IrSidecarChannel
import ee.schimke.composeai.data.render.PreviewContext
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.compose.AroundComposableHook
import ee.schimke.composeai.data.render.extensions.compose.hasAroundComposableHook
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

val RemoteComposeDataProductTest by testSuite {
  testFixture {
    object {
      fun reset() {
        RemoteComposeController.resetForNewSession()
        // The IR sidecar channel is process-static; drop anything a test left so it can't leak
        // into
        // the next one.
        IrSidecarChannel.setCurrentPreviewId(null)
        IrSidecarChannel.consume("preview-1")
        IrSidecarChannel.consume("preview-2")
      }
    }
  }
    .closeWith { reset() }
    .asContextForEach {
      test("extension declares around composable hook in outer environment") {
        val extension = RemoteComposeOverrideExtension(RemoteComposeOverride.Builder().build())
        val hook: AroundComposableHook = extension

        assertEquals(DataExtensionId("compose/remotecompose"), extension.id)
        assertEquals(setOf(DataExtensionHookKind.AroundComposable), extension.hooks)
        assertEquals(DataExtensionPhase.OuterEnvironment, extension.constraints.phase)
        assertTrue(extension.hasAroundComposableHook)
        assertEquals(extension, hook)
      }

      test("planner always returns extension even without override") {
        val planner = RemoteComposePreviewOverrideExtension()
        val planned = planner.plan(PreviewOverrides())
        assertTrue(planned is AroundComposableHook, "expected planner to always produce a hook")
        assertEquals(DataExtensionId("compose/remotecompose"), planned.id)
      }

      test("planner threads override through to extension") {
        val override =
          RemoteComposeOverride.Builder()
            .also {
              it.profile = RemoteComposeProfile.ANDROIDX
              it.namedValues = mapOf("score" to RemoteNamedValue.FloatValue(0.75f))
            }
            .build()
        val planned =
          RemoteComposePreviewOverrideExtension().plan(PreviewOverrides(remoteCompose = override))
        assertTrue(planned is RemoteComposeOverrideExtension)
      }

      test("capabilities advertise compose remotecompose as inline no rerender product") {
        val cap =
          RemoteComposeDataProductRegistry().capabilities.single {
            it.kind == "compose/remotecompose"
          }
        assertEquals(2, cap.schemaVersion)
        assertEquals(DataProductTransport.INLINE, cap.transport)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertEquals(false, cap.requiresRerender)
      }

      test("capabilities advertise compose remotecompose doc as inline no rerender product") {
        val cap =
          RemoteComposeDataProductRegistry().capabilities.single {
            it.kind == "compose/remotecompose-doc"
          }
        assertEquals(1, cap.schemaVersion)
        assertEquals(DataProductTransport.INLINE, cap.transport)
        assertTrue(cap.attachable)
        assertTrue(cap.fetchable)
        assertEquals(false, cap.requiresRerender)
      }

      test("fetch before any render returns not available") {
        val registry = RemoteComposeDataProductRegistry()
        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/remotecompose", params = null, inline = true),
        )
      }

      test("fetch unknown kind returns unknown") {
        val registry = RemoteComposeDataProductRegistry()
        assertEquals(
          DataProductRegistry.Outcome.Unknown,
          registry.fetch("preview-1", "compose/theme", params = null, inline = true),
        )
      }

      test("controller set replaces named values and profile") {
        val controller = RemoteComposeController
        controller.set(
          RemoteComposeOverride.Builder()
            .also {
              it.profile = RemoteComposeProfile.ANDROIDX
              it.namedValues =
                mapOf(
                  "score" to RemoteNamedValue.FloatValue(0.5f),
                  "label" to RemoteNamedValue.StringValue("hello"),
                )
            }
            .build(),
        )
        assertEquals(RemoteComposeProfile.ANDROIDX, controller.profile.value)
        assertEquals(RemoteNamedValue.FloatValue(0.5f), controller.valueOf("score"))
        assertEquals(RemoteNamedValue.StringValue("hello"), controller.valueOf("label"))

        controller.set(
          RemoteComposeOverride.Builder()
            .also { it.namedValues = mapOf("score" to RemoteNamedValue.FloatValue(0.9f)) }
            .build(),
        )
        assertNull(controller.profile.value, "profile must clear when new override drops it")
        assertEquals(RemoteNamedValue.FloatValue(0.9f), controller.valueOf("score"))
        assertNull(controller.valueOf("label"), "dropped key must not linger")
      }

      /**
       * [RemoteComposeController.set] is called from *inside* composition by
       * [RemoteComposeOverrideExtension] so the first pass is seeded, which makes idempotence
       * load-bearing rather than a nicety: an unconditional write there dirties state the same pass
       * reads. Same guard [RemoteComposeController.setNamedValue] / `setProfile` / `setPlayer`
       * carry.
       */
      test("controller set is idempotent and does not notify when nothing changed") {
        val controller = RemoteComposeController
        val override =
          RemoteComposeOverride.Builder()
            .also {
              it.profile = RemoteComposeProfile.ANDROIDX
              it.namedValues = mapOf("score" to RemoteNamedValue.FloatValue(0.5f))
              it.acceptedHostActions = listOf("allowed")
            }
            .build()
        controller.set(override)

        var notifications = 0
        val unregister = controller.addChangeListener { notifications++ }
        try {
          controller.set(override)
          assertEquals(0, notifications, "re-applying an identical override must notify nobody")
          controller.set(
            override
              .newBuilder()
              .also { it.namedValues = mapOf("score" to RemoteNamedValue.FloatValue(1f)) }
              .build(),
          )
          assertEquals(1, notifications, "a changed override must still notify")
        } finally {
          unregister()
        }
      }

      /**
       * The on-dispose counterpart. The extension applies its seed during composition but disposes
       * through a `DisposableEffect`, so when the override changes the *new* seed is already
       * installed by the time the *old* one's `onDispose` runs — a blind `set(null)` there would
       * leave the live render unseeded.
       */
      test("controller clear seed only clears while that seed is still applied") {
        val controller = RemoteComposeController
        val outgoing =
          RemoteComposeOverride.Builder()
            .also { it.namedValues = mapOf("fill" to RemoteNamedValue.StringValue("red")) }
            .build()
        val incoming =
          RemoteComposeOverride.Builder()
            .also { it.namedValues = mapOf("fill" to RemoteNamedValue.StringValue("blue")) }
            .build()

        controller.set(outgoing)
        controller.set(incoming)
        controller.clearSeed(outgoing)
        assertEquals(
          RemoteNamedValue.StringValue("blue"),
          controller.valueOf("fill"),
          "a stale render's dispose must not clear the seed that replaced it",
        )

        controller.clearSeed(incoming)
        assertNull(
          controller.valueOf("fill"),
          "the render that still owns the seed clears it on dispose",
        )
      }

      test("controller set named value merges without dropping existing keys") {
        val controller = RemoteComposeController
        controller.set(
          RemoteComposeOverride.Builder()
            .also {
              it.namedValues =
                mapOf("a" to RemoteNamedValue.IntValue(1), "b" to RemoteNamedValue.IntValue(2))
            }
            .build(),
        )
        controller.setNamedValue("a", RemoteNamedValue.IntValue(42))
        controller.setNamedValue("c", RemoteNamedValue.BooleanValue(true))
        assertEquals(RemoteNamedValue.IntValue(42), controller.valueOf("a"))
        assertEquals(RemoteNamedValue.IntValue(2), controller.valueOf("b"))
        assertEquals(RemoteNamedValue.BooleanValue(true), controller.valueOf("c"))
      }

      test("controller record host action respects accepted list filter") {
        val controller = RemoteComposeController
        controller.set(
          RemoteComposeOverride.Builder()
            .also { it.acceptedHostActions = listOf("allowed") }
            .build(),
        )
        controller.recordHostAction(RemoteHostAction(payload = "allowed", handlerId = 1f))
        controller.recordHostAction(RemoteHostAction(payload = "rejected", handlerId = 2f))
        val captured = controller.hostActions.value
        assertEquals(1, captured.size)
        assertEquals("allowed", captured.single().payload)
      }

      test("controller record host action caps at buffer size") {
        val controller = RemoteComposeController
        val cap = RemoteComposePayload.HOST_ACTION_BUFFER_SIZE
        repeat(cap + 5) {
          controller.recordHostAction(RemoteHostAction(payload = "p$it", handlerId = it.toFloat()))
        }
        val captured = controller.hostActions.value
        assertEquals(cap, captured.size)
        assertEquals("p5", captured.first().payload)
        assertEquals("p${cap + 4}", captured.last().payload)
      }

      test("on render captures payload after override applied") {
        val registry = RemoteComposeDataProductRegistry()
        val override =
          RemoteComposeOverride.Builder()
            .also {
              it.profile = RemoteComposeProfile.WEAR_WIDGETS
              it.namedValues = mapOf("brightness" to RemoteNamedValue.FloatValue(0.6f))
            }
            .build()
        RemoteComposeController.set(override)
        RemoteComposeController.recordHostAction(RemoteHostAction(payload = "tap", handlerId = 3f))

        registry.onRender(
          previewId = "preview-1",
          result = stubRenderResult(),
          overrides = PreviewOverrides(remoteCompose = override),
          previewContext = stubContext(),
        )

        val outcome =
          registry.fetch("preview-1", "compose/remotecompose", params = null, inline = true)
        assertTrue(outcome is DataProductRegistry.Outcome.Ok)
      }

      test("on render clears payload when controller empty") {
        val registry = RemoteComposeDataProductRegistry()
        registry.capture("preview-1", RemoteComposePayload(profile = RemoteComposeProfile.ANDROIDX))
        registry.onRender(
          previewId = "preview-1",
          result = stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )
        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/remotecompose", params = null, inline = true),
        )
      }

      test("controller record declaration dedupes by name and preserves order") {
        val controller = RemoteComposeController
        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("label", RemoteNamedValue.StringValue("Tap me")),
        )
        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("score", RemoteNamedValue.FloatValue(0f)),
        )
        // Re-declaring "label" (recomposition) replaces its value but keeps first-seen position.
        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("label", RemoteNamedValue.StringValue("Filled")),
        )
        val decls = controller.declarations()
        assertEquals(2, decls.size)
        assertEquals("label", decls[0].name)
        assertEquals(RemoteNamedValue.StringValue("Filled"), decls[0].default)
        assertEquals("score", decls[1].name)
      }

      test("controller declarations clear on reset") {
        val controller = RemoteComposeController
        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("label", RemoteNamedValue.StringValue("Tap me")),
        )
        controller.resetForNewSession()
        assertTrue(controller.declarations().isEmpty())
      }

      test("controller clear declarations keeps named values and profile") {
        val controller = RemoteComposeController
        controller.set(
          RemoteComposeOverride.Builder()
            .also {
              it.profile = RemoteComposeProfile.ANDROIDX
              it.namedValues = mapOf("a" to RemoteNamedValue.IntValue(1))
            }
            .build(),
        )
        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("label", RemoteNamedValue.StringValue("x")),
        )
        controller.clearDeclarations()
        assertTrue(controller.declarations().isEmpty(), "declarations must clear")
        assertEquals(
          RemoteComposeProfile.ANDROIDX,
          controller.profile.value,
          "profile must survive a declarations-only clear",
        )
        assertEquals(RemoteNamedValue.IntValue(1), controller.valueOf("a"))
      }

      test("dispose via set null keeps declarations for post render snapshot") {
        // On Android the around-composable's onDispose runs before the host's onRender snapshot, so
        // dispose (modelled by `set(null)`) must NOT drop declarations — otherwise the knobs vanish
        // before `declarationsFor` reads them. Regression guard for the P1 on the bridge PR.
        val controller = RemoteComposeController
        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("label", RemoteNamedValue.StringValue("Filled")),
        )
        controller.set(
          RemoteComposeOverride.Builder()
            .also { it.namedValues = mapOf("label" to RemoteNamedValue.StringValue("seed")) }
            .build(),
        )
        controller.set(null) // simulates the around-composable's onDispose
        assertEquals(
          listOf("label"),
          controller.declarations().map { it.name },
          "declarations must survive dispose for the host's post-render snapshot",
        )
      }

      test("on render captures declared knobs in payload") {
        val registry = RemoteComposeDataProductRegistry()
        RemoteComposeController.recordDeclaration(
          RemoteComposeKnobDeclaration("label", RemoteNamedValue.StringValue("Filled")),
        )
        RemoteComposeController.recordDeclaration(
          RemoteComposeKnobDeclaration("shaderColor", RemoteNamedValue.ColorValue("#FF7DE2FF")),
        )

        registry.onRender(
          previewId = "preview-1",
          result = stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )

        val outcome =
          registry.fetch("preview-1", "compose/remotecompose", params = null, inline = true)
        assertTrue(outcome is DataProductRegistry.Outcome.Ok)
        val payload =
          Json.decodeFromJsonElement(
            RemoteComposePayload.serializer(),
            (outcome as DataProductRegistry.Outcome.Ok).result.payload!!,
          )
        assertEquals(2, payload.declarations.size)
        assertEquals("label", payload.declarations[0].name)
        assertEquals(RemoteNamedValue.StringValue("Filled"), payload.declarations[0].default)
        assertEquals("shaderColor", payload.declarations[1].name)
      }

      test("declarations json is null when empty and a payload when declared") {
        val controller = RemoteComposeController
        assertNull(controller.declarationsJson(), "no declarations → no sidecar")

        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("label", RemoteNamedValue.StringValue("Filled")),
        )
        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("stopColor", RemoteNamedValue.ColorValue("#FF7DE2FF")),
        )
        val jsonStr = controller.declarationsJson()
        assertNotNull(jsonStr)
        val payload =
          Json.decodeFromString(RemoteComposeDeclarationsPayload.serializer(), jsonStr!!)
        assertEquals(2, payload.declarations.size)
        assertEquals("label", payload.declarations[0].name)
        assertEquals(RemoteNamedValue.StringValue("Filled"), payload.declarations[0].default)
        assertEquals("stopColor", payload.declarations[1].name)
      }

      test("declarations json carries the capture player even with no knobs") {
        val controller = RemoteComposeController
        controller.clearDeclarations()
        assertNull(
          controller.declarationsJson(),
          "nothing declared and no player → still no sidecar",
        )

        // The common case this exists for: a sticker with no editable knobs. Before the player was
        // recorded, `declarationsJson` returned null here and the renderer DELETED the sidecar, so
        // most
        // Remote Compose captures carried none — and there was nowhere for the player to ride out.
        controller.recordCapturePlayer("cmp-android")
        val jsonStr = controller.declarationsJson()
        assertNotNull(jsonStr, "a recorded player is worth a sidecar on its own")
        val payload =
          Json.decodeFromString(RemoteComposeDeclarationsPayload.serializer(), jsonStr!!)
        assertTrue(payload.declarations.isEmpty(), "no knobs were declared")
        assertEquals("cmp-android", payload.capturePlayer)

        // …and it is per-capture, so a pooled sandbox cannot hand the next preview a stale answer.
        controller.clearDeclarations()
        assertNull(controller.declarationsJson())
      }

      test("declarations json records the view player when that is what drew it") {
        // The whole reason this is recorded rather than derived: a consumer shipping the connector
        // without the optional embedded-player runtime draws through the view player, with nothing
        // in
        // its annotations saying so.
        val controller = RemoteComposeController
        controller.clearDeclarations()
        controller.recordCapturePlayer("java")
        val payload =
          Json.decodeFromString(
            RemoteComposeDeclarationsPayload.serializer(),
            controller.declarationsJson()!!,
          )
        assertEquals("java", payload.capturePlayer)
        controller.clearDeclarations()
      }

      test("declarations json reads null when two players drew one capture") {
        // `RemoteOverridablePreview` is public and a preview may call it twice with different
        // `player`
        // arguments, each drawing part of the same PNG. Naming one would let the server satisfy a
        // bare
        // request for that player with pixels the other partly drew, so a mixed capture has no
        // single
        // true answer and reads as unrecorded.
        val controller = RemoteComposeController
        controller.clearDeclarations()
        controller.recordCapturePlayer("cmp-android")
        controller.recordCapturePlayer("java")
        controller.recordDeclaration(
          RemoteComposeKnobDeclaration("label", RemoteNamedValue.StringValue("x")),
        )
        val payload =
          Json.decodeFromString(
            RemoteComposeDeclarationsPayload.serializer(),
            controller.declarationsJson()!!,
          )
        assertNull(payload.capturePlayer, "two players → no single answer")
        assertEquals(1, payload.declarations.size, "…and the knobs still ride out")

        // Re-recording the same player is not a conflict: a recomposition takes the same branch.
        controller.clearDeclarations()
        controller.recordCapturePlayer("cmp-android")
        controller.recordCapturePlayer("cmp-android")
        assertEquals(
          "cmp-android",
          Json.decodeFromString(
              RemoteComposeDeclarationsPayload.serializer(),
              controller.declarationsJson()!!,
            )
            .capturePlayer,
        )
        controller.clearDeclarations()
      }

      test("reset for new session drops the recorded capture player") {
        // Every other per-session facet is reset there; leaving this one would have a fresh
        // session's
        // sidecar claim a player it never composed through.
        val controller = RemoteComposeController
        controller.clearDeclarations()
        controller.recordCapturePlayer("java")
        controller.resetForNewSession()
        assertNull(controller.declarationsJson(), "the player is per-session state too")
      }

      test("document fetch before any render returns not available") {
        val registry = RemoteComposeDataProductRegistry()
        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/remotecompose-doc", params = null, inline = true),
        )
      }

      test("on render captures the document fetchable as base64") {
        val registry = RemoteComposeDataProductRegistry()
        val rc = byteArrayOf(1, 2, 3, 4, 5)
        offerIr("preview-1", rc)

        registry.onRender(
          "preview-1",
          stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )

        val outcome =
          registry.fetch("preview-1", "compose/remotecompose-doc", params = null, inline = true)
        assertTrue(outcome is DataProductRegistry.Outcome.Ok)
        val result = (outcome as DataProductRegistry.Outcome.Ok).result
        assertEquals("compose/remotecompose-doc", result.kind)
        val payload =
          Json.decodeFromJsonElement(RemoteComposeDocumentPayload.serializer(), result.payload!!)
        assertContentEquals(rc, Base64.getDecoder().decode(payload.documentBase64))
        // The render drained the channel — a second render with nothing offered clears the
        // document.
        assertNull(IrSidecarChannel.peek("preview-1"))
      }

      test("the document is captured even when the preview declares no knobs") {
        // The knob payload and the document are independent facets: a preview can emit a `.rc`
        // while
        // declaring zero editable knobs, and the empty-knob clear must not suppress the document.
        val registry = RemoteComposeDataProductRegistry()
        offerIr("preview-1", byteArrayOf(9, 9, 9))

        registry.onRender(
          "preview-1",
          stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )

        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/remotecompose", params = null, inline = true),
          "no knobs → the knob facet is unavailable",
        )
        assertTrue(
          registry.fetch("preview-1", "compose/remotecompose-doc", params = null, inline = true)
            is DataProductRegistry.Outcome.Ok,
          "…but the captured document is still fetchable",
        )
      }

      test("a render with no capture clears a stale document") {
        val registry = RemoteComposeDataProductRegistry()
        offerIr("preview-1", byteArrayOf(7))
        registry.onRender(
          "preview-1",
          stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )
        // Next render offers nothing — the previously captured document must not linger.
        registry.onRender(
          "preview-1",
          stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )
        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/remotecompose-doc", params = null, inline = true),
        )
      }

      test("a protolayout capture is left for its own drainer") {
        // The RC drainer must not swallow another format's capture: it peeks, and only consumes a
        // Remote Compose capture. A protolayout tile's IR stays put for its own consumer.
        val registry = RemoteComposeDataProductRegistry()
        offerIr("preview-1", byteArrayOf(4, 2), format = IrSidecarChannel.FORMAT_PROTOLAYOUT)

        registry.onRender(
          "preview-1",
          stubRenderResult(),
          overrides = null,
          previewContext = stubContext(),
        )

        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/remotecompose-doc", params = null, inline = true),
          "a non-RC capture yields no RC document",
        )
        val left = IrSidecarChannel.peek("preview-1")
        assertNotNull(left, "the protolayout capture must survive the RC drainer")
        assertEquals(IrSidecarChannel.FORMAT_PROTOLAYOUT, left!!.format)
      }

      /**
       * #401: a seed nothing applied (e.g. a direct `RemoteDocumentPreview`) is reported, not
       * silent.
       */
      test("on render warns when named values were not consumed") {
        val registry = RemoteComposeDataProductRegistry()
        RemoteComposeController.clearDeclarations()

        registry.onRender("preview-1", stubRenderResult(), namedValueOverrides(), stubContext())

        val warnings = fetchPayload(registry).warnings
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("'preview-1'"), warnings.single())
        assertTrue(warnings.single().contains("WearM3.primary"), warnings.single())
        assertTrue(warnings.single().contains("does not support"), warnings.single())
      }

      test("on render does not warn when a player consumed the named values") {
        val registry = RemoteComposeDataProductRegistry()
        RemoteComposeController.set(namedValueOverrides().remoteCompose)
        RemoteComposeController.clearDeclarations()
        RemoteComposeController.markNamedValuesConsumed()

        registry.onRender("preview-1", stubRenderResult(), namedValueOverrides(), stubContext())

        assertTrue(fetchPayload(registry).warnings.isEmpty())
      }

      test("named value consumption resets at render start") {
        RemoteComposeController.markNamedValuesConsumed()
        RemoteComposeController.clearDeclarations()
        assertTrue(!RemoteComposeController.namedValuesWereConsumed())
      }

      test("on render without named values never warns") {
        val registry = RemoteComposeDataProductRegistry()
        RemoteComposeController.clearDeclarations()

        registry.onRender("preview-1", stubRenderResult(), PreviewOverrides(), stubContext())

        assertEquals(
          DataProductRegistry.Outcome.NotAvailable,
          registry.fetch("preview-1", "compose/remotecompose", params = null, inline = true),
        )
      }
    }
}

/** Stash [bytes] as [previewId]'s captured IR of [format], the way a render's producer would. */
private fun offerIr(
  previewId: String,
  bytes: ByteArray,
  format: String = IrSidecarChannel.FORMAT_REMOTECOMPOSE,
) {
  IrSidecarChannel.setCurrentPreviewId(previewId)
  IrSidecarChannel.offer(format, bytes)
  IrSidecarChannel.setCurrentPreviewId(null)
}

private fun namedValueOverrides(): PreviewOverrides =
  PreviewOverrides(
    remoteCompose =
      RemoteComposeOverride.Builder()
        .also {
          it.namedValues = mapOf("WearM3.primary" to RemoteNamedValue.ColorValue("#FF00D775"))
        }
        .build(),
  )

private fun fetchPayload(registry: RemoteComposeDataProductRegistry): RemoteComposePayload {
  val outcome = registry.fetch("preview-1", "compose/remotecompose", params = null, inline = true)
  assertTrue(outcome is DataProductRegistry.Outcome.Ok)
  return Json.decodeFromJsonElement(
    RemoteComposePayload.serializer(),
    (outcome as DataProductRegistry.Outcome.Ok).result.payload!!,
  )
}

private fun stubRenderResult(): RenderResult =
  RenderResult(
    id = 1L,
    classLoaderHashCode = 0,
    classLoaderName = "test",
    previewContext = stubContext(),
  )

private fun stubContext(): PreviewContext =
  PreviewContext(
    previewId = "preview-1",
    backend = "test",
    renderMode = null,
    outputBaseName = null,
  )
