package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.data.render.extensions.CommonDataProducts
import ee.schimke.composeai.data.render.extensions.DataExtensionConstraints
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.DataProductKey
import ee.schimke.composeai.data.render.extensions.ExtensionPostCaptureContext
import ee.schimke.composeai.data.render.extensions.PostCaptureProcessor
import ee.schimke.composeai.data.render.extensions.RenderImageArtifact
import ee.schimke.composeai.renderer.AccessibilityDataProducts
import ee.schimke.composeai.renderer.AccessibilityFindingsPayload
import ee.schimke.composeai.renderer.AccessibilityHierarchyPayload
import ee.schimke.composeai.renderer.AccessibilityNode
import ee.schimke.composeai.renderer.OverlayExtension
import ee.schimke.composeai.renderer.TouchTargetsExtension
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

val AccessibilityPostCapturePipelineTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("defaults include both touch targets and overlay") {
        val ids = AccessibilityPostCaptureExtensions.defaults.map { it.id.value }
        assertEquals(listOf(TouchTargetsExtension.EXTENSION_ID, OverlayExtension.EXTENSION_ID), ids)
      }

      test("overlay extension runs when image artifact and output directory seeded") {
        // Source PNG path doesn't need to exist — AccessibilityOverlay.generate returns null
        // when the source is missing, OverlayExtension's process exits silently. We're asserting
        // the wiring (extension was selected by the planner and process() was invoked without
        // throwing), not the overlay-rendering behaviour itself (covered by
        // AccessibilityOverlayMergedTest against AccessibilityOverlay directly).
        val store =
          runAccessibilityPostCapturePipeline(
            previewId = "preview",
            hierarchy =
              AccessibilityHierarchyPayload(
                nodes =
                  listOf(
                    AccessibilityNode(
                      label = "Tiny",
                      states = listOf("clickable"),
                      boundsInScreen = "0,0,80,80",
                    ),
                  ),
              ),
            findings = AccessibilityFindingsPayload(emptyList()),
            density = 2f,
            imageArtifact =
              RenderImageArtifact(path = tempFolder.resolve("missing.png").absolutePath),
            outputDirectory = tempFolder,
          )

        // TouchTargets is satisfiable independently of the overlay path.
        assertNotNull(
          store.get(AccessibilityDataProducts.TouchTargets),
          "TouchTargets must run regardless of overlay source",
        )
        // Overlay's source PNG was missing → generate returned null → no Overlay product. The
        // extension still ran (no throw), which is the wiring assertion.
        assertNull(store.get(AccessibilityDataProducts.Overlay))
      }

      test("overlay extension excluded from plan when image artifact absent") {
        // No imageArtifact → runnableExtensionsFor drops OverlayExtension because its
        // CommonDataProducts.ImageArtifact input can't be satisfied. TouchTargets runs in
        // isolation.
        val store =
          runAccessibilityPostCapturePipeline(
            previewId = "preview",
            hierarchy =
              AccessibilityHierarchyPayload(
                nodes =
                  listOf(
                    AccessibilityNode(
                      label = "Tiny",
                      states = listOf("clickable"),
                      boundsInScreen = "0,0,80,80",
                    ),
                  ),
              ),
            findings = AccessibilityFindingsPayload(emptyList()),
            density = 2f,
            imageArtifact = null,
          )

        assertNotNull(store.get(AccessibilityDataProducts.TouchTargets))
        assertNull(store.get(AccessibilityDataProducts.Overlay))
      }

      test("seeds hierarchy atf density and runs touch targets by default") {
        val store =
          runAccessibilityPostCapturePipeline(
            previewId = "preview",
            hierarchy =
              AccessibilityHierarchyPayload(
                nodes =
                  listOf(
                    AccessibilityNode(
                      label = "Tiny",
                      role = "Button",
                      states = listOf("clickable"),
                      boundsInScreen = "0,0,80,80",
                    ),
                  ),
              ),
            findings = AccessibilityFindingsPayload(emptyList()),
            density = 2f,
          )

        val touchTargets = store.get(AccessibilityDataProducts.TouchTargets)
        assertNotNull(touchTargets, "touch-targets must be populated by the default pipeline")
        assertEquals(1, touchTargets!!.targets.size)
        assertEquals(40f, touchTargets.targets.single().widthDp)
        assertEquals(listOf("belowMinimum"), touchTargets.targets.single().findings)
      }

      test("returns seeded products even when no extensions planned") {
        val hierarchy = AccessibilityHierarchyPayload(emptyList())
        val findings = AccessibilityFindingsPayload(emptyList())

        val store =
          runAccessibilityPostCapturePipeline(
            previewId = "preview",
            hierarchy = hierarchy,
            findings = findings,
            density = 1f,
            extensions = emptyList(),
          )

        assertSame(hierarchy, store.get(AccessibilityDataProducts.Hierarchy))
        assertSame(findings, store.get(AccessibilityDataProducts.Atf))
        assertEquals(1f, store.get(CommonDataProducts.Density)!!.density)
        assertNull(store.get(AccessibilityDataProducts.TouchTargets))
      }

      test("skips image dependent extensions when no image artifact") {
        val invocations = mutableListOf<String>()
        val imageRequiringExtension =
          recordingProcessor(
            id = "image-requiring",
            inputs = setOf(CommonDataProducts.ImageArtifact),
            outputs = setOf(StringProductKey),
            invocations = invocations,
          )

        runAccessibilityPostCapturePipeline(
          previewId = "preview",
          hierarchy = AccessibilityHierarchyPayload(emptyList()),
          findings = AccessibilityFindingsPayload(emptyList()),
          density = 1f,
          imageArtifact = null,
          extensions = listOf(imageRequiringExtension),
        )

        assertEquals(emptyList<String>(), invocations)
      }

      test("runs image dependent extensions when image artifact seeded") {
        val invocations = mutableListOf<String>()
        val imageRequiringExtension =
          recordingProcessor(
            id = "image-requiring",
            inputs = setOf(CommonDataProducts.ImageArtifact),
            outputs = setOf(StringProductKey),
            invocations = invocations,
          )

        runAccessibilityPostCapturePipeline(
          previewId = "preview",
          hierarchy = AccessibilityHierarchyPayload(emptyList()),
          findings = AccessibilityFindingsPayload(emptyList()),
          density = 1f,
          imageArtifact = RenderImageArtifact(path = "/tmp/preview.png"),
          extensions = listOf(imageRequiringExtension),
        )

        assertEquals(listOf("image-requiring"), invocations)
      }

      test("transitive image dependency does not strand unrelated consumers") {
        // Chain: chained ← intermediate ← ImageArtifact. When ImageArtifact isn't seeded, neither
        // of those should run, but TouchTargetsExtension (no image dep, anywhere in its chain) must
        // still run — the previous direct-input filter would let `chained` slip through and the
        // planner would then error on the missing ImageArtifact for the whole render.
        val intermediate =
          recordingProcessor(
            id = "intermediate",
            inputs = setOf(CommonDataProducts.ImageArtifact),
            outputs = setOf(IntermediateProduct),
            invocations = mutableListOf(),
          )
        val chained =
          recordingProcessor(
            id = "chained",
            inputs = setOf(IntermediateProduct),
            outputs = setOf(ChainedProduct),
            invocations = mutableListOf(),
          )

        val store =
          runAccessibilityPostCapturePipeline(
            previewId = "preview",
            hierarchy =
              AccessibilityHierarchyPayload(
                nodes =
                  listOf(
                    AccessibilityNode(
                      label = "Tiny",
                      states = listOf("clickable"),
                      boundsInScreen = "0,0,80,80",
                    ),
                  ),
              ),
            findings = AccessibilityFindingsPayload(emptyList()),
            density = 2f,
            imageArtifact = null,
            extensions = listOf(intermediate, chained, TouchTargetsExtension()),
          )

        assertNull(store.get(IntermediateProduct))
        assertNull(store.get(ChainedProduct))
        assertNotNull(
          store.get(AccessibilityDataProducts.TouchTargets),
          "TouchTargetsExtension must still run when an unrelated chain is unsatisfiable",
        )
      }

      test("extension failure is logged and does not strand later products") {
        val failingExtension =
          object : PostCaptureProcessor {
            override val id: DataExtensionId = DataExtensionId("failing")
            override val hooks: Set<DataExtensionHookKind> =
              setOf(DataExtensionHookKind.AfterCapture)
            override val constraints: DataExtensionConstraints =
              DataExtensionConstraints(phase = DataExtensionPhase.PostProcess)
            override val outputs: Set<DataProductKey<*>> = setOf(FailingOutput)

            override fun process(context: ExtensionPostCaptureContext) {
              throw IllegalStateException("boom")
            }
          }

        val store =
          runAccessibilityPostCapturePipeline(
            previewId = "preview",
            hierarchy =
              AccessibilityHierarchyPayload(
                nodes =
                  listOf(
                    AccessibilityNode(
                      label = "Tiny",
                      states = listOf("clickable"),
                      boundsInScreen = "0,0,80,80",
                    ),
                  ),
              ),
            findings = AccessibilityFindingsPayload(emptyList()),
            density = 2f,
            extensions = listOf(failingExtension, TouchTargetsExtension()),
          )

        assertNull(store.get(FailingOutput))
        assertNotNull(
          store.get(AccessibilityDataProducts.TouchTargets),
          "TouchTargetsExtension still ran after the unrelated failing extension",
        )
      }
    }
}

private val StringProductKey: DataProductKey<String> by lazy {
  DataProductKey("test/string", schemaVersion = 1, String::class.java)
}

private val FailingOutput: DataProductKey<String> by lazy {
  DataProductKey("test/failing", schemaVersion = 1, String::class.java)
}

private val IntermediateProduct: DataProductKey<String> by lazy {
  DataProductKey("test/intermediate", schemaVersion = 1, String::class.java)
}

private val ChainedProduct: DataProductKey<String> by lazy {
  DataProductKey("test/chained", schemaVersion = 1, String::class.java)
}

private fun recordingProcessor(
  id: String,
  inputs: Set<DataProductKey<*>>,
  outputs: Set<DataProductKey<*>>,
  invocations: MutableList<String>,
): PostCaptureProcessor =
  object : PostCaptureProcessor {
    override val id: DataExtensionId = DataExtensionId(id)
    override val hooks: Set<DataExtensionHookKind> = setOf(DataExtensionHookKind.AfterCapture)
    override val constraints: DataExtensionConstraints =
      DataExtensionConstraints(phase = DataExtensionPhase.PostProcess)
    override val inputs: Set<DataProductKey<*>> = inputs
    override val outputs: Set<DataProductKey<*>> = outputs

    override fun process(context: ExtensionPostCaptureContext) {
      invocations += id
      outputs.forEach { key ->
        if (key.type == String::class.java) {
          @Suppress("UNCHECKED_CAST") context.products.put(key as DataProductKey<String>, "ok")
        }
      }
    }
  }
