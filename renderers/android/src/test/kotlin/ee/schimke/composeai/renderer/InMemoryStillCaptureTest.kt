package ee.schimke.composeai.renderer

import com.github.takahirom.roborazzi.*
import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalRoborazziApi::class)
val InMemoryStillCaptureTest by testSuite {
  testFixture {
    object {
        val temporary: File = createTempDirectory().toFile()

        var oldResultDir: String? = null

        lateinit var reportDirectory: java.io.File

        fun isolateReports() {
          oldResultDir = System.getProperty("roborazzi.result.dir")
          reportDirectory = temporary.resolve("reports").apply { mkdirs() }
          System.setProperty("roborazzi.result.dir", reportDirectory.path)
        }

        fun restore() {
          if (oldResultDir == null) System.clearProperty("roborazzi.result.dir")
          else System.setProperty("roborazzi.result.dir", oldResultDir!!)
        }
      }
      .apply { isolateReports() }
  }
    .closeWith {
      restore()
      temporary.deleteRecursively()
    }
    .asContextForEach {
      for ((colors, expected) in
        listOf(
          listOf(1) to VisualSettleOutcome.NEVER_CHANGED,
          listOf(1, 2, 2, 2) to VisualSettleOutcome.SETTLED,
          listOf(1, 2) to VisualSettleOutcome.STILL_CHANGING,
        )) {
        test("released canvas images settle and encode only the final frame: ${expected}") {
          val output = createTempDirectory(temporary.toPath()).toFile().resolve("frame.png")
          val options =
            RoborazziOptions(
              taskType = RoborazziTaskType.Record,
              captureType = RoborazziOptions.CaptureType.Screenshot(),
              uiTreeDumpOptions = null,
            )
          assertTrue(canDeferStillEncoding(output, options))
          val priorReports = reportDirectory.listFiles()!!.size
          var captures = 0
          var advances = 0
          var callbacks = 0
          var finalColor = 0
          val outcome =
            captureRoborazziVisuallySettledFrame(
              output,
              "canvas",
              options,
              advanceFrame = { advances++ },
              onFinalDecodedFrame = {
                callbacks++
                assertEquals(finalColor, it.getRGB(4, 2))
              },
            ) { file, current ->
              assertFalse(file.exists(), "Intermediate PNG must not be written")
              assertEquals(priorReports, reportDirectory.listFiles()!!.size)
              val image = BufferedImage(5, 3, BufferedImage.TYPE_INT_ARGB)
              finalColor = 0xff000000.toInt() or colors[captures++ % colors.size]
              image.setRGB(4, 2, finalColor)
              val canvas = AwtRoboCanvas(8, 7, false, BufferedImage.TYPE_INT_ARGB)
              canvas.drawImage(image, AwtRoboCanvas.CompositeMode.Src)
              try {
                canvas.save(
                  file.path,
                  1.0,
                  mapOf("probe" to "metadata-survives"),
                  current.recordOptions.imageIoFormat,
                )
              } finally {
                canvas.release()
              }
              current.reportOptions.captureResultReporter.report(
                CaptureResult.Recorded(file.absolutePath, System.nanoTime(), emptyMap()),
                RoborazziTaskType.Record,
              )
            }
          assertEquals(expected, outcome)
          assertEquals(
            if (expected == VisualSettleOutcome.SETTLED) 4 else VISUAL_SETTLE_MAX_SAMPLES,
            captures,
          )
          assertEquals(captures - 1, advances)
          assertEquals(1, callbacks)
          assertEquals(priorReports + captures, reportDirectory.listFiles()!!.size)
          val result = ImageIO.read(output)
          assertEquals(5, result.width)
          assertEquals(3, result.height)
          assertEquals(finalColor, result.getRGB(4, 2))
          ImageIO.createImageInputStream(output).use { input ->
            val reader = ImageIO.getImageReaders(input).next()
            try {
              reader.input = input
              val tree = reader.getImageMetadata(0).getAsTree("javax_imageio_1.0")
              val entries =
                (tree as javax.imageio.metadata.IIOMetadataNode).getElementsByTagName("TextEntry")
              assertTrue(
                (0 until entries.length).any {
                  entries.item(it).attributes.getNamedItem("value")?.nodeValue ==
                    "metadata-survives"
                },
              )
            } finally {
              reader.dispose()
            }
          }
        }
      }

      test("missing image and capture failure never deliver a final callback") {
        var callbacks = 0
        val options =
          RoborazziOptions(
            taskType = RoborazziTaskType.Record,
            captureType = RoborazziOptions.CaptureType.Screenshot(),
            uiTreeDumpOptions = null,
          )
        assertFailsWith<IllegalStateException> {
          captureRoborazziVisuallySettledFrame(
            createTempDirectory(temporary.toPath()).toFile().resolve("missing.png"),
            "missing",
            options,
            {},
            { callbacks++ },
          ) { _, _ ->
          }
        }
        assertFailsWith<IllegalArgumentException> {
          captureRoborazziVisuallySettledFrame(
            createTempDirectory(temporary.toPath()).toFile().resolve("failure.png"),
            "failure",
            options,
            {},
            { callbacks++ },
          ) { _, _ ->
            throw IllegalArgumentException("capture failed")
          }
        }
        assertEquals(0, callbacks)
      }

      test("custom encoders keep decoder validation on the fallback path") {
        var callbacks = 0
        val options =
          RoborazziOptions(
            taskType = RoborazziTaskType.Record,
            captureType = RoborazziOptions.CaptureType.Screenshot(),
            uiTreeDumpOptions = null,
            recordOptions =
              RoborazziOptions.RecordOptions(
                imageIoFormat =
                  JvmImageIoFormat(
                    awtImageWriter = AwtImageWriter { file, _, _ -> file.writeText("not a png") },
                  ),
              ),
          )
        val output = createTempDirectory(temporary.toPath()).toFile().resolve("bad.png")
        assertFalse(canDeferStillEncoding(output, options))
        assertFailsWith<IllegalStateException> {
          captureRoborazziVisuallySettledFrame(output, "bad", options, {}, { callbacks++ }) {
            file,
            current ->
            (current.recordOptions.imageIoFormat as JvmImageIoFormat)
              .awtImageWriter
              .write(file, emptyMap(), BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB))
          }
        }
        assertEquals(0, callbacks)
      }

      test("only plain recording and default png configuration qualify") {
        val output = createTempDirectory(temporary.toPath()).toFile().resolve("guard.png")
        val options =
          RoborazziOptions(
            taskType = RoborazziTaskType.Record,
            captureType = RoborazziOptions.CaptureType.Screenshot(),
            uiTreeDumpOptions = null,
          )
        for (task in RoborazziTaskType.entries) {
          assertEquals(
            task == RoborazziTaskType.Record,
            canDeferStillEncoding(output, options.copy(taskType = task)),
          )
        }
        assertFalse(canDeferStillEncoding(output.resolveSibling("guard.webp"), options))
        assertFalse(
          canDeferStillEncoding(
            output,
            options.copy(
              recordOptions =
                options.recordOptions.copy(pixelBitConfig = RoborazziOptions.PixelBitConfig.Rgb565),
            ),
          ),
        )
      }

      test("failed final encoding publishes neither callback nor queued success reports") {
        val file = temporary.resolve("directory.png").apply { mkdirs() }
        file.resolve("keep-directory-nonempty").writeText("block replacement by ImageIO")
        val options =
          RoborazziOptions(
            taskType = RoborazziTaskType.Record,
            captureType = RoborazziOptions.CaptureType.Screenshot(),
            uiTreeDumpOptions = null,
          )
        var callbacks = 0
        var captures = 0
        assertFailsWith<Exception> {
          captureRoborazziVisuallySettledFrame(
            file,
            "encode failure",
            options,
            {},
            { callbacks++ },
          ) { target, current ->
            captures++
            (current.recordOptions.imageIoFormat as JvmImageIoFormat)
              .awtImageWriter
              .write(
                target,
                emptyMap(),
                BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB),
              )
            current.reportOptions.captureResultReporter.report(
              CaptureResult.Recorded(target.absolutePath, System.nanoTime(), emptyMap()),
              RoborazziTaskType.Record,
            )
          }
        }
        assertEquals(VISUAL_SETTLE_MAX_SAMPLES, captures)
        assertEquals(0, callbacks)
        assertEquals(0, reportDirectory.listFiles()!!.size)
      }

      test("custom reporter retains immediate file availability through fallback") {
        val output = createTempDirectory(temporary.toPath()).toFile().resolve("reported.png")
        var reports = 0
        val options =
          RoborazziOptions(
            taskType = RoborazziTaskType.Record,
            captureType = RoborazziOptions.CaptureType.Screenshot(),
            uiTreeDumpOptions = null,
            reportOptions =
              RoborazziOptions.ReportOptions(
                object : RoborazziOptions.CaptureResultReporter {
                  override fun report(
                    captureResult: CaptureResult,
                    roborazziTaskType: RoborazziTaskType,
                  ) {
                    assertTrue(output.isFile)
                    reports++
                  }
                },
              ),
          )
        assertFalse(canDeferStillEncoding(output, options))
        captureRoborazziVisuallySettledFrame(output, "reported", options, {}, {}) { target, current
          ->
          (current.recordOptions.imageIoFormat as JvmImageIoFormat)
            .awtImageWriter
            .write(
              target,
              emptyMap(),
              BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB),
            )
          current.reportOptions.captureResultReporter.report(
            CaptureResult.Recorded(target.absolutePath, System.nanoTime(), emptyMap()),
            RoborazziTaskType.Record,
          )
        }
        assertEquals(VISUAL_SETTLE_MAX_SAMPLES, reports)
      }
    }
}
