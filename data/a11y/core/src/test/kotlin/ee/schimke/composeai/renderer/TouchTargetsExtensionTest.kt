package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.data.render.extensions.CommonDataProducts
import ee.schimke.composeai.data.render.extensions.DataExtensionPlanner
import ee.schimke.composeai.data.render.extensions.ExtensionPostCaptureContext
import ee.schimke.composeai.data.render.extensions.RecordingDataProductStore
import ee.schimke.composeai.data.render.extensions.RenderDensity
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val TouchTargetsExtensionTest by testSuite {
  testFixture {
    object {
      val extension = TouchTargetsExtension()
    }
  }
    .asContextForEach {
      test("emits touch targets payload from hierarchy and density") {
        val hierarchy =
          AccessibilityHierarchyPayload(
            nodes =
              listOf(
                AccessibilityNode(
                  label = "Small",
                  role = "Button",
                  states = listOf("clickable"),
                  boundsInScreen = "0,0,80,80",
                ),
                AccessibilityNode(label = "Static text", boundsInScreen = "100,0,200,80"),
              ),
          )

        val store = RecordingDataProductStore()
        store.put(AccessibilityDataProducts.Hierarchy, hierarchy)
        store.put(CommonDataProducts.Density, RenderDensity(2f))
        val scoped = store.scopedFor(extension)

        extension.process(
          ExtensionPostCaptureContext(
            extensionId = extension.id,
            previewId = "preview",
            renderMode = null,
            products = scoped,
          ),
        )

        val emitted = store.require(AccessibilityDataProducts.TouchTargets)
        assertEquals(1, emitted.targets.size)
        val target = emitted.targets.single()
        assertEquals("node-0", target.nodeId)
        assertEquals(40f, target.widthDp)
        assertEquals(40f, target.heightDp)
        assertEquals(listOf("belowMinimum"), target.findings)
      }

      test("scoped store refuses to read undeclared product") {
        val foreignProduct =
          ee.schimke.composeai.data.render.extensions.DataProductKey(
            "foreign/key",
            schemaVersion = 1,
            AccessibilityHierarchyPayload::class.java,
          )
        val scoped = RecordingDataProductStore().scopedFor(extension)

        val ex = assertFailsWith<IllegalArgumentException> { scoped.get(foreignProduct) }
        assertTrue(ex.message!!.contains("undeclared product"))
      }

      test("planner orders touch targets after hierarchy producer") {
        val hierarchyProducer =
          ee.schimke.composeai.data.render.extensions.SimplePlannedDataExtension(
            id = DataExtensionId("a11y"),
            outputs = setOf(AccessibilityDataProducts.Hierarchy),
          )

        val result =
          DataExtensionPlanner.planOutputs(
            extensions = listOf(extension, hierarchyProducer),
            requestedOutputs = setOf(AccessibilityDataProducts.TouchTargets),
            initialProducts = setOf(CommonDataProducts.Density),
          )

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(
          listOf("a11y", TouchTargetsExtension.EXTENSION_ID),
          result.orderedExtensions.map { it.id.value },
        )
      }
    }
}
