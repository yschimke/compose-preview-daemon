package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pins the runtime coordinator clip signal used for scroll viewports in figma-svg (#3056). */
val AppliedCoordinatorClipTest by testSuite {
  test("reads an applied runtime clip from a coordinator superclass") {
    assertTrue(ModifierTokenResolver.appliedClipsContent(ConcreteCoordinator(true)))
  }

  test("does not mark a coordinator that did not clip") {
    assertFalse(ModifierTokenResolver.appliedClipsContent(ConcreteCoordinator(false)))
  }

  test("is safely false when an older coordinator has no clip field") {
    assertFalse(ModifierTokenResolver.appliedClipsContent(Any()))
  }
}

private open class CoordinatorFields(@JvmField val isClipping: Boolean)

/** The real field is declared on `NodeCoordinator`, above the concrete coordinator subclass. */
private class ConcreteCoordinator(clipping: Boolean) : CoordinatorFields(clipping)
