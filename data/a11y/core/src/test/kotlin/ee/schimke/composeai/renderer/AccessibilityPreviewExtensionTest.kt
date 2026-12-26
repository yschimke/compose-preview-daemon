package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.PipelineCapability
import ee.schimke.composeai.data.render.RenderPreviewExtension
import ee.schimke.composeai.data.render.pipeline.PreviewPipelinePlan
import ee.schimke.composeai.data.render.pipeline.PreviewPipelineValidator
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val AccessibilityPreviewExtensionTest by testSuite {
  test("atf checks can run over accessibility nodes") {
    val plan =
      PreviewPipelinePlan(
        steps = listOf(AtfChecksPreviewExtension.finalSampleChecker),
        initialCapabilities = setOf(PipelineCapability.AccessibilityNodes),
      )

    assertTrue(PreviewPipelineValidator.validate(plan).isEmpty())
  }

  test("generic overlay legend can use accessibility overlay annotations") {
    val plan =
      PreviewPipelinePlan(
        steps =
          listOf(
            AccessibilityOverlayPreviewExtension.annotationProcessor,
            RenderPreviewExtension.overlayLegendProcessor,
          ),
        initialCapabilities =
          setOf(
            PipelineCapability.ImageArtifact,
            PipelineCapability.AccessibilityNodes,
            PipelineCapability.AccessibilityFindings,
          ),
      )

    assertTrue(PreviewPipelineValidator.validate(plan).isEmpty())
  }

  test("overlay can use final sample extraction") {
    val plan =
      PreviewPipelinePlan(
        steps =
          listOf(
            AccessibilitySemanticsPreviewExtension.finalSampleExtractor,
            AtfChecksPreviewExtension.finalSampleChecker,
            AccessibilityOverlayPreviewExtension.annotationProcessor,
            RenderPreviewExtension.overlayLegendProcessor,
          ),
        initialCapabilities =
          setOf(
            PipelineCapability.SingleFrame,
            PipelineCapability.DeviceGeometry,
            PipelineCapability.SemanticsSnapshot,
            PipelineCapability.ImageArtifact,
          ),
      )

    assertTrue(PreviewPipelineValidator.validate(plan).isEmpty())
  }

  test("overlay can use each frame extraction") {
    val plan =
      PreviewPipelinePlan(
        steps =
          listOf(
            AccessibilitySemanticsPreviewExtension.eachFrameExtractor,
            AtfChecksPreviewExtension.eachFrameChecker,
            AccessibilityOverlayPreviewExtension.annotationProcessor,
            RenderPreviewExtension.overlayLegendProcessor,
          ),
        initialCapabilities =
          setOf(
            PipelineCapability.Frames,
            PipelineCapability.MultipleFrames,
            PipelineCapability.DeviceGeometry,
            PipelineCapability.SemanticsSnapshot,
            PipelineCapability.ImageArtifact,
          ),
      )

    assertTrue(PreviewPipelineValidator.validate(plan).isEmpty())
  }

  test("annotated preview descriptor composes a11y checks and generic overlay legend") {
    val plan =
      PreviewPipelinePlan(
        steps = AccessibilityAnnotatedPreviewExtension.descriptor.steps,
        initialCapabilities =
          setOf(
            PipelineCapability.SingleFrame,
            PipelineCapability.DeviceGeometry,
            PipelineCapability.SemanticsSnapshot,
            PipelineCapability.ImageArtifact,
          ),
      )

    assertTrue(PreviewPipelineValidator.validate(plan).isEmpty())
  }

  test("accessibility overlay product belongs to image producing composed step") {
    assertTrue(AccessibilityOverlayPreviewExtension.annotationProcessor.productKinds.isEmpty())
    assertTrue(AccessibilityOverlayPreviewExtension.descriptor.cliCommands.isEmpty())

    val overlayStep =
      AccessibilityAnnotatedPreviewExtension.descriptor.steps.single {
        it.id == RenderPreviewExtension.overlayLegendProcessor.id
      }
    assertEquals(
      listOf(AccessibilityOverlayPreviewExtension.KIND_OVERLAY),
      overlayStep.productKinds,
    )
    assertTrue(overlayStep.provides.contains(PipelineCapability.AnnotatedImageArtifact))

    val command =
      AccessibilityAnnotatedPreviewExtension.descriptor.cliCommands.single {
        it.id == "a11y-overlay.get"
      }
    assertEquals(listOf(AccessibilityOverlayPreviewExtension.KIND_OVERLAY), command.productKinds)
  }
}
