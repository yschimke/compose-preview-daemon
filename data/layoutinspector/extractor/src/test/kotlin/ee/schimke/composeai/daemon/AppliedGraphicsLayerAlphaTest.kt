package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Pins the per-coordinator graphics-layer alpha path used by the figma-svg exporter (#2615). */
val AppliedGraphicsLayerAlphaTest by testSuite {
  test("reads applied alpha from a Compose 1_9 coordinator") {
    val coordinates = AppliedGraphicsLayerAlphaConcreteCoordinator(layer = Any(), alpha = 1f)

    assertEquals(1f, ModifierTokenResolver.appliedGraphicsLayerAlpha(coordinates)!!, 0.001f)
  }

  test("preserves an intentional transparent applied layer") {
    val coordinates = AppliedGraphicsLayerAlphaConcreteCoordinator(layer = Any(), alpha = 0f)

    assertEquals(0f, ModifierTokenResolver.appliedGraphicsLayerAlpha(coordinates)!!, 0.001f)
  }

  test("does not expose the coordinator sentinel before a layer exists") {
    val coordinates = AppliedGraphicsLayerAlphaConcreteCoordinator(layer = null, alpha = 0.8f)

    assertNull(ModifierTokenResolver.appliedGraphicsLayerAlpha(coordinates))
  }
}

private open class AppliedGraphicsLayerAlphaCoordinatorFields(
  @JvmField val layer: Any?,
  @JvmField val lastLayerAlpha: Float,
)

/** Mirrors Compose 1.9.5, where the coordinator has no `wasLayerBlockInvoked` field. */
private class AppliedGraphicsLayerAlphaConcreteCoordinator(layer: Any?, alpha: Float) :
  AppliedGraphicsLayerAlphaCoordinatorFields(layer, alpha)
