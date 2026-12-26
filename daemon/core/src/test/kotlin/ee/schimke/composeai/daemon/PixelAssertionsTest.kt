package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit tests for the pure [pixelAssertVerdict] golden-image verdict logic (issues #1967, #2519) —
 * the part of the `assert.pixels` recording handler that doesn't need a held scene or file IO.
 * Lives in `:daemon:core` alongside the verdict it covers (relocated from `:daemon:desktop` when
 * Android gained `assert.pixels` too). The wired handlers (deferred post-loop diff against the
 * frame each session wrote) are covered by the integration tests in `DesktopRecordingSessionTest` /
 * `AndroidRecordingSessionTest`.
 */
val PixelAssertionsTest by testSuite {
  test("fails closed when baseline missing") {
    val verdict = pixelAssertVerdict(actualPng = solidPng(8, 8, 0xFFFFFF), baselinePng = null)
    assertTrue(verdict is AssertionVerdict.Failed)
    assertTrue((verdict as AssertionVerdict.Failed).reason.contains("baseline"))
  }

  test("fails closed when recorded frame missing") {
    val verdict = pixelAssertVerdict(actualPng = null, baselinePng = solidPng(8, 8, 0xFFFFFF))
    assertTrue(verdict is AssertionVerdict.Failed)
    assertTrue((verdict as AssertionVerdict.Failed).reason.contains("frame"))
  }

  test("passes on identical frames") {
    val a = solidPng(8, 8, 0x3366CC)
    val b = solidPng(8, 8, 0x3366CC)
    assertEquals(AssertionVerdict.Passed, pixelAssertVerdict(a, b))
  }

  test("fails on drift beyond tolerance and reports delta") {
    // Solid black vs solid white: every channel maxed out, far beyond PixelDiff's default cap.
    val verdict = pixelAssertVerdict(solidPng(8, 8, 0x000000), solidPng(8, 8, 0xFFFFFF))
    assertTrue(verdict is AssertionVerdict.Failed)
    val reason = (verdict as AssertionVerdict.Failed).reason
    assertTrue(reason.contains("maxDelta"), "reports maxDelta; got $reason")
  }

  test("fails on dimension mismatch") {
    val verdict = pixelAssertVerdict(solidPng(4, 4, 0xFFFFFF), solidPng(8, 8, 0xFFFFFF))
    assertTrue(verdict is AssertionVerdict.Failed)
    assertTrue((verdict as AssertionVerdict.Failed).reason.contains("dimension"))
  }
}

private fun solidPng(width: Int, height: Int, rgb: Int): ByteArray {
  val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
  for (y in 0 until height) for (x in 0 until width) img.setRGB(x, y, rgb)
  return ByteArrayOutputStream().use {
    ImageIO.write(img, "png", it)
    it.toByteArray()
  }
}
