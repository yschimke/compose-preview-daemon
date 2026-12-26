package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.data.render.extensions.CommonDataProducts
import ee.schimke.composeai.data.render.extensions.DataExtensionPlanner
import ee.schimke.composeai.data.render.extensions.DataExtensionTarget
import ee.schimke.composeai.data.render.extensions.ExtensionPostCaptureContext
import ee.schimke.composeai.data.render.extensions.RecordingDataProductStore
import ee.schimke.composeai.data.render.extensions.RenderImageArtifact
import ee.schimke.composeai.data.render.extensions.SimplePlannedDataExtension
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val OverlayExtensionTest by testSuite {
  testFixture {
    object {
      val extension = OverlayExtension()
    }
  }
    .asContextForEach {
      test("declares expected inputs outputs and target") {
        assertEquals(
          setOf(
            AccessibilityDataProducts.Hierarchy,
            AccessibilityDataProducts.Atf,
            CommonDataProducts.ImageArtifact,
          ),
          extension.inputs,
        )
        assertEquals(setOf(AccessibilityDataProducts.Overlay), extension.outputs)
        assertEquals(setOf(DataExtensionTarget.Android), extension.targets)
      }

      test("fails loudly when output directory context value missing") {
        val store = RecordingDataProductStore()
        store.put(AccessibilityDataProducts.Hierarchy, AccessibilityHierarchyPayload(emptyList()))
        store.put(AccessibilityDataProducts.Atf, AccessibilityFindingsPayload(emptyList()))
        store.put(CommonDataProducts.ImageArtifact, RenderImageArtifact("/tmp/preview.png"))

        val ex =
          assertFailsWith<IllegalStateException> {
            extension.process(
              ExtensionPostCaptureContext(
                extensionId = extension.id,
                previewId = "preview",
                renderMode = null,
                products = store.scopedFor(extension),
              ),
            )
          }
        assertTrue(ex.message!!.contains(OverlayContextKeys.OutputDirectory.name), ex.message!!)
      }

      test("planner orders overlay after hierarchy and atf producers") {
        val hierarchyAtfProducer =
          SimplePlannedDataExtension(
            id = DataExtensionId("a11y"),
            outputs = setOf(AccessibilityDataProducts.Hierarchy, AccessibilityDataProducts.Atf),
          )

        val result =
          DataExtensionPlanner.planOutputs(
            extensions = listOf(extension, hierarchyAtfProducer),
            requestedOutputs = setOf(AccessibilityDataProducts.Overlay),
            initialProducts = setOf(CommonDataProducts.ImageArtifact),
            target = DataExtensionTarget.Android,
          )

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(
          listOf("a11y", OverlayExtension.EXTENSION_ID),
          result.orderedExtensions.map { it.id.value },
        )
      }

      test("planner schedules overlay and touch targets together after hierarchy") {
        val hierarchyAtfProducer =
          SimplePlannedDataExtension(
            id = DataExtensionId("a11y"),
            outputs = setOf(AccessibilityDataProducts.Hierarchy, AccessibilityDataProducts.Atf),
          )

        val result =
          DataExtensionPlanner.planOutputs(
            extensions = listOf(extension, TouchTargetsExtension(), hierarchyAtfProducer),
            requestedOutputs =
              setOf(AccessibilityDataProducts.Overlay, AccessibilityDataProducts.TouchTargets),
            initialProducts = setOf(CommonDataProducts.ImageArtifact, CommonDataProducts.Density),
            target = DataExtensionTarget.Android,
          )

        assertTrue(result.isValid, result.errors.toString())
        val ordered = result.orderedExtensions.map { it.id.value }
        assertEquals("a11y", ordered.first())
        assertTrue(
          ordered.containsAll(
            listOf(OverlayExtension.EXTENSION_ID, TouchTargetsExtension.EXTENSION_ID),
          ),
          "expected both consumers after the hierarchy producer, got $ordered",
        )
      }
    }
}
