package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.render.extensions.DataExtensionPlanner
import ee.schimke.composeai.data.render.extensions.DataExtensionTarget
import ee.schimke.composeai.data.render.extensions.ExtensionPostCaptureContext
import ee.schimke.composeai.data.render.extensions.RecordingDataProductStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val AccessibilityHierarchyExtensionTest by testSuite {
  testFixture {
    object {
      val extension = AccessibilityHierarchyExtension()
    }
  }
    .asContextForEach {
      test("declares expected outputs and target") {
        assertTrue(extension.inputs.isEmpty())
        assertEquals(
          setOf(AccessibilityDataProducts.Hierarchy, AccessibilityDataProducts.Atf),
          extension.outputs,
        )
        assertEquals(setOf(DataExtensionTarget.Android), extension.targets)
      }

      test("fails loudly when view root context key missing") {
        val store = RecordingDataProductStore()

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
        assertTrue(
          ex.message!!.contains(AccessibilityHierarchyContextKeys.ViewRoot.name),
          ex.message!!,
        )
      }

      test("planner schedules hierarchy before touch targets") {
        val result =
          DataExtensionPlanner.planOutputs(
            extensions = listOf(TouchTargetsExtension(), extension),
            requestedOutputs = setOf(AccessibilityDataProducts.TouchTargets),
            initialProducts =
              setOf(ee.schimke.composeai.data.render.extensions.CommonDataProducts.Density),
            target = DataExtensionTarget.Android,
          )

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(
          listOf(AccessibilityHierarchyExtension.EXTENSION_ID, TouchTargetsExtension.EXTENSION_ID),
          result.orderedExtensions.map { it.id.value },
        )
      }

      test("planner schedules hierarchy before overlay") {
        val result =
          DataExtensionPlanner.planOutputs(
            extensions = listOf(OverlayExtension(), extension),
            requestedOutputs = setOf(AccessibilityDataProducts.Overlay),
            initialProducts =
              setOf(ee.schimke.composeai.data.render.extensions.CommonDataProducts.ImageArtifact),
            target = DataExtensionTarget.Android,
          )

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(
          listOf(AccessibilityHierarchyExtension.EXTENSION_ID, OverlayExtension.EXTENSION_ID),
          result.orderedExtensions.map { it.id.value },
        )
      }

      test("planner co schedules all consumers after single hierarchy producer") {
        val result =
          DataExtensionPlanner.planOutputs(
            extensions = listOf(OverlayExtension(), TouchTargetsExtension(), extension),
            requestedOutputs =
              setOf(AccessibilityDataProducts.Overlay, AccessibilityDataProducts.TouchTargets),
            initialProducts =
              setOf(
                ee.schimke.composeai.data.render.extensions.CommonDataProducts.ImageArtifact,
                ee.schimke.composeai.data.render.extensions.CommonDataProducts.Density,
              ),
            target = DataExtensionTarget.Android,
          )

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(
          AccessibilityHierarchyExtension.EXTENSION_ID,
          result.orderedExtensions.first().id.value,
        )
        val tail = result.orderedExtensions.drop(1).map { it.id.value }
        assertTrue(
          tail.containsAll(
            listOf(OverlayExtension.EXTENSION_ID, TouchTargetsExtension.EXTENSION_ID),
          ),
          "expected overlay + touchTargets after hierarchy, got $tail",
        )
      }
    }
}
