package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.motion.ApngDecoder
import ee.schimke.composeai.motion.apngDelayFor
import java.awt.image.BufferedImage
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Covers [renderInteractionPreview]: that the dispatched pointer is real and lands where the script
 * says, that the capture window is derived from the script, and that the APNG carries the exact
 * frame delay the format was chosen for.
 *
 * The assertions are all made on **pixels**, not on the renderer's own bookkeeping. A capture that
 * wrote the right number of frames while the pointer went nowhere is the failure this whole feature
 * exists to avoid, and only the pixels can tell the two apart.
 */
val DesktopInteractionRendererTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      fun render(
        function: String,
        spec: InteractionSpec,
        name: String,
        widthPx: Int = 90,
        heightPx: Int = 30,
        wrapWidth: Boolean = false,
        wrapHeight: Boolean = false,
        captureGutter: PreviewCaptureGutter = PreviewCaptureGutter.None,
      ): File {
        val outputFile =
          File(
            tempFolder.resolve(name).apply { mkdirs() },
            "$name.${spec.format.name.lowercase()}",
          )
        renderInteractionPreview(
          className = fixtureClass,
          functionName = function,
          widthPx = widthPx,
          heightPx = heightPx,
          density = 1.0f,
          showBackground = false,
          backgroundColor = 0L,
          outputFile = outputFile,
          wrapperClassName = null,
          previewArgs = emptyList(),
          localeTag = null,
          spec = spec,
          wrapWidth = wrapWidth,
          wrapHeight = wrapHeight,
          captureGutter = captureGutter,
        )
        return outputFile
      }
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("a capture gutter grows the recording's canvas and moves nothing inside it") {
        // Issue #4452 — an `@InteractionPreview` on a component that declares a `@CaptureGutter`
        // used
        // to come back cropped to the bare component while its still carried the shadow. The two
        // renders below are the same script on the same fixture; only the gutter differs.
        val gutter = PreviewCaptureGutter(startPx = 4, topPx = 4, endPx = 4, bottomPx = 5)
        val bare =
          ApngFrames.read(render("ThreeCellSelector", spec(targets = listOf(2)), "no-gutter"))
        val guttered =
          ApngFrames.read(
            render(
              "ThreeCellSelector",
              spec(targets = listOf(2)),
              "gutter",
              captureGutter = gutter,
            ),
          )

        val bareFrame = bare.first()
        val gutteredFrame = guttered.first()
        assertEquals(bareFrame.width + gutter.horizontalPx, gutteredFrame.width)
        assertEquals(bareFrame.height + gutter.verticalPx, gutteredFrame.height)

        // The gesture still lands on cell 2 — the pointer resolves its target from the
        // composition's
        // own node bounds, which already carry the inset, so nothing had to be offset by hand.
        assertTrue(
          guttered.last().isWhiteAt(75 + gutter.startPx, 15 + gutter.topPx),
          "cell 2 ends selected inside the guttered canvas",
        )
      }

      test("the dispatched tap lands on the addressed cell, not the first one") {
        // Target 2 only. If the renderer aimed at the root's centre, or at index 0, the third cell
        // would never light up — which is exactly the bug this addressing scheme has to rule out.
        val output = render("ThreeCellSelector", spec(targets = listOf(2)), "target-two")

        val frames = ApngFrames.read(output)
        val first = frames.first()
        val last = frames.last()

        assertTrue(first.isWhiteAt(15, 15), "cell 0 starts selected")
        assertTrue(!first.isWhiteAt(75, 15), "cell 2 starts unselected")
        assertTrue(last.isWhiteAt(75, 15), "cell 2 ends selected — the tap landed on it")
        assertTrue(!last.isWhiteAt(15, 15), "cell 0 ends unselected")
      }

      test("repeating a target repeats the gesture (the toggle idiom)") {
        // `[2, 0]` is a two-step script: the capture has to pass THROUGH cell 2 being lit and come
        // back
        // to cell 0. An implementation that only dispatched the last target would end in the same
        // place
        // but never show the middle, so the mid-capture assertion is the one carrying the weight.
        val output = render("ThreeCellSelector", spec(targets = listOf(2, 0)), "toggle")

        val frames = ApngFrames.read(output)
        assertTrue(frames.any { it.isWhiteAt(75, 15) }, "some frame shows cell 2 selected")
        assertTrue(frames.last().isWhiteAt(15, 15), "the last frame is back on cell 0")
      }

      test("press and hold keeps the pointer down for the declared dwell") {
        // The fixture is white only WHILE held, so the count of white frames measures the dwell. At
        // a
        // 50ms interval a 600ms hold is ~12 frames; a momentary tap would be at most 2. The
        // assertion
        // is deliberately loose at the edges (frame boundaries land where they land) and tight
        // enough
        // to fail a capture that released early or never pressed at all.
        val output =
          render(
            "HoldToLight",
            spec(
              targets = listOf(0),
              gesture = InteractionGestureKind.PRESS_AND_HOLD,
              holdMs = 600,
            ),
            "hold",
            widthPx = 30,
          )

        val held = ApngFrames.read(output).count { it.isWhiteAt(15, 15) }
        assertTrue(held in 9..14, "expected ~12 held frames for a 600ms hold at 50ms, got $held")
      }

      test("a tap is momentary where a hold is not") {
        val output = render("HoldToLight", spec(targets = listOf(0)), "tap-momentary", widthPx = 30)

        val held = ApngFrames.read(output).count { it.isWhiteAt(15, 15) }
        assertTrue(held <= 3, "a 90ms tap should light at most a couple of frames, got $held")
        assertTrue(held >= 1, "but it must still register as a press at all")
      }

      test("the capture window is derived from the script") {
        // lead-in 100 + per target (90ms tap press + 200ms gap) = 100 + 2 * 290 = 680ms; at 50ms
        // that
        // is 13 frames. Pinned because the duration is derived rather than declared — the point
        // being
        // that adding a target lengthens the recording without anyone restating a duration.
        val output = render("ThreeCellSelector", spec(targets = listOf(1, 2)), "window")

        assertEquals(13, ApngFrames.read(output).size)
      }

      test("a 60fps capture carries an exact one-sixtieth frame delay") {
        // The reason APNG is the default format at all: 16ms is 1/60 of a second only if the
        // container
        // can express a rational delay. A GIF would quantise this to 20ms (50fps), unevenly.
        val output =
          render("ThreeCellSelector", spec(targets = listOf(1), frameIntervalMs = 16), "sixty-fps")

        assertEquals(1.toShort() to 60.toShort(), ApngFrames.firstDelay(output))
      }

      test("an out-of-range target fails the render rather than publishing a miss") {
        val error = runCatching {
          render("ThreeCellSelector", spec(targets = listOf(7)), "out-of-range")
        }
          .exceptionOrNull()

        assertNotEquals(null, error, "an unresolvable target must not render")
        assertTrue(
          error?.message?.contains("3 clickable node(s)") == true,
          "the message should name the count so the script can be fixed: ${error?.message}",
        )
      }

      test("a wrapped capture is cropped to the composable, not to the device sandbox") {
        // The regression this whole capture-region change exists for. `ThreeCellSelector` is
        // 90x30dp,
        // and at density 1 in a 400x300 sandbox a wrapped render must publish 90x30 — the same size
        // the
        // single-frame path crops its sticker to. Before the wrap box reached this path every
        // capture
        // came out sandbox-sized, so a 137x84 switch shipped as a 1050x2100 recording of a switch
        // adrift in empty space. Asserting the *dimensions* is the one-line check that would have
        // caught it; asserting only the pixels never would, because the pixels were fine — just
        // lost
        // in a field of background.
        val output =
          render(
            "ThreeCellSelector",
            spec(targets = listOf(1)),
            "wrapped",
            widthPx = 400,
            heightPx = 300,
            wrapWidth = true,
            wrapHeight = true,
          )

        val frames = ApngFrames.read(output)
        assertTrue(frames.isNotEmpty(), "expected frames, got none")
        for (frame in frames) {
          assertEquals(90, frame.width)
          assertEquals(30, frame.height)
        }
      }

      test("a popup owner is captured and expands wrapped motion bounds") {
        val output =
          render(
            "OpenPopupOnTap",
            spec(targets = listOf(0)),
            "popup-owner",
            widthPx = 90,
            heightPx = 30,
            wrapWidth = true,
            wrapHeight = true,
          )

        val frames = ApngFrames.read(output)
        assertEquals(90, frames.last().width, "the popup owner expands capture to the 90px scene")
        assertTrue(
          frames.last().isWhiteAt(55, 15),
          "the separate popup owner is present in the encoded frame",
        )
      }

      test("a real Material AlertDialog is captured from its separate owner") {
        val output =
          render(
            "OpenAlertDialogOnTap",
            spec(targets = listOf(0)),
            "alert-dialog-owner",
            widthPx = 320,
            heightPx = 240,
            wrapWidth = true,
            wrapHeight = true,
          )

        val last = ApngFrames.read(output).last()
        assertEquals(320, last.width)
        assertEquals(240, last.height)
        assertTrue(last.alphaAt(160, 120) > 0, "the dialog/scrim paints the scene centre")
      }

      test("an unwrapped capture keeps the requested frame") {
        // The device-framed case still fills its sandbox — cropping is what a *wrapped* axis asks
        // for,
        // and a `@Preview` that declared a device size means it.
        val output =
          render(
            "ThreeCellSelector",
            spec(targets = listOf(1)),
            "unwrapped",
            widthPx = 200,
            heightPx = 120,
          )

        val first = ApngFrames.read(output).first()
        assertEquals(200, first.width)
        assertEquals(120, first.height)
      }

      test("content that grows mid-recording is re-recorded at the size it grew to") {
        // `ExpandOnTap` measures 30x30 at rest and 90x30 once tapped. Cropping to the resting
        // measurement would slice the expansion off at x=30 — the exact frame edge the revealed
        // half
        // sits behind — so the recording has to notice it outgrew its crop and record again. The
        // pixel
        // assertion at x=60 is the one that matters: the frames could be the right SIZE while the
        // revealed content was never captured.
        val output =
          render(
            "ExpandOnTap",
            spec(targets = listOf(0)),
            "growth",
            widthPx = 400,
            heightPx = 300,
            wrapWidth = true,
            wrapHeight = true,
          )

        val frames = ApngFrames.read(output)
        assertEquals(90, frames.first().width, "re-recorded at the grown width")
        assertEquals(30, frames.first().height)
        assertTrue(frames.last().isWhiteAt(60, 15), "the revealed half is in the encoded pixels")
      }

      test("padding a frame moves and scales nothing") {
        // The property that makes the fixed frame size safe. `ExpandOnTap` rests at 30x30 inside a
        // capture sized 90x30 for its later expansion, so its early frames are padded — and the
        // whole
        // question is what happened to the component while that padding was added.
        //
        // Scaled up to fill, the cell would cover x=60. Re-centred, it would have left x=15.
        // Neither
        // is true here: the cell is exactly where it composed, at its own size, and the space it
        // has
        // not grown into yet is untouched padding.
        val output =
          render(
            "ExpandOnTap",
            spec(targets = listOf(0)),
            "padding",
            widthPx = 400,
            heightPx = 300,
            wrapWidth = true,
            wrapHeight = true,
          )

        val frames = ApngFrames.read(output)
        val resting = frames.first()
        assertEquals(90, resting.width)
        assertEquals(
          0,
          resting.alphaAt(60, 15),
          "the cell did not scale up to fill the padded canvas",
        )
        assertEquals(255, resting.alphaAt(15, 15), "the cell did not drift from the top-left")
        assertEquals(0, resting.alphaAt(35, 15), "nor did it grow rightwards into the padding")
        // ...and once it genuinely expands, that same pixel is real content rather than padding.
        assertTrue(
          frames.last().isWhiteAt(60, 15),
          "the expansion reaches the space the padding held",
        )
      }

      test("motionCropSize takes the measured content only on a wrapped axis") {
        val scene = androidx.compose.ui.unit.IntSize(400, 300)
        val measured = androidx.compose.ui.unit.IntSize(90, 30)

        assertEquals(
          androidx.compose.ui.unit.IntSize(90, 30),
          motionCropSize(measured, true, true, 400, 300, scene),
        )
        assertEquals(
          androidx.compose.ui.unit.IntSize(90, 300),
          motionCropSize(measured, true, false, 400, 300, scene),
        )
        assertEquals(
          androidx.compose.ui.unit.IntSize(400, 300),
          motionCropSize(measured, false, false, 400, 300, scene),
        )
        // Never larger than the scene that was actually rendered.
        assertEquals(
          androidx.compose.ui.unit.IntSize(400, 300),
          motionCropSize(androidx.compose.ui.unit.IntSize(9000, 9000), true, true, 400, 300, scene),
        )
      }

      test("apngDelayFor snaps the canonical rates and carries anything else literally") {
        assertEquals(1.toShort() to 60.toShort(), apngDelayFor(16))
        assertEquals(1.toShort() to 60.toShort(), apngDelayFor(17))
        assertEquals(1.toShort() to 30.toShort(), apngDelayFor(33))
        assertEquals(1.toShort() to 50.toShort(), apngDelayFor(20))
        assertEquals(120.toShort() to 1000.toShort(), apngDelayFor(120))
      }
    }
}

private val fixtureClass = "ee.schimke.composeai.renderer.InteractionRenderTestFixturesKt"

private fun spec(
  targets: List<Int>,
  gesture: InteractionGestureKind = InteractionGestureKind.TAP,
  holdMs: Int = 600,
  gapMs: Int = 200,
  leadInMs: Int = 100,
  frameIntervalMs: Int = 50,
  format: MotionFormatKind = MotionFormatKind.APNG,
) =
  InteractionSpec(
    gesture = gesture,
    targets = targets,
    holdMs = holdMs,
    gapMs = gapMs,
    leadInMs = leadInMs,
    frameIntervalMs = frameIntervalMs,
    format = format,
  )

/** The capture's composited frames and first delay, read through the shared [ApngDecoder]. */
private object ApngFrames {

  // The JVM's stock ImageIO decodes only the FIRST frame of an APNG, and every later frame is now
  // stored as only the rectangle that changed — so frames are composited by the decoder that
  // mirrors the encoder rather than split out of the chunk stream.
  fun read(file: File): List<BufferedImage> = ApngDecoder.decode(file).frames.map { it.image }

  fun firstDelay(file: File): Pair<Short, Short> =
    ApngDecoder.decode(file).frames.first().delay.let {
      it.numerator.toShort() to it.denominator.toShort()
    }
}

private fun BufferedImage.alphaAt(x: Int, y: Int): Int = (getRGB(x, y) shr 24) and 0xFF

/** True when the pixel is (near-)white — the fixtures' "this is the active one" signal. */
private fun BufferedImage.isWhiteAt(x: Int, y: Int): Boolean {
  val rgb = getRGB(x, y)
  val r = (rgb shr 16) and 0xFF
  val g = (rgb shr 8) and 0xFF
  val b = rgb and 0xFF
  return r > 200 && g > 200 && b > 200
}
