package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Measures whether the **two duplicated desktop render bodies still agree pixel-for-pixel**.
 *
 * [RenderEngine]'s KDoc records that it is a deliberate copy of `:renderer-desktop`'s
 * `renderPreview`, kept in sync by hand until the v2 reconciliation extracts a shared helper
 * ([DESIGN.md §
 * 7](../../../../../../docs/daemon/DESIGN.md#7-sharing-strategy--what-crosses-the-boundary)), and
 * that "the bench + CI pixel-diff will catch divergence". Nothing in the ordinary test suite
 * actually renders the *same* preview down *both* paths and compares, so that claim has never been
 * checked directly — this does.
 *
 * Why it matters beyond hygiene: the only remaining fork-per-render cost in the tree is
 * `composePreviewRender`, which spawns one `javaexec` per capture (measured at 2.15 s/preview by
 * m3-catalog, ~43 min for its 1095-preview catalog). Routing it at the daemon instead would
 * amortise that the way `RcJvmWorkerPool` did for the cmp-jvm lane — but only if the daemon draws
 * the same pixels the standalone renderer does. If these two have already drifted, every baked
 * catalog PNG would move on the switch, and the drift is a bug to fix first rather than a diff to
 * accept.
 *
 * Scope is deliberately the subset both bodies support today: a single frame of a simple
 * composable.
 *
 * The real gap is narrower than [RenderEngine]'s KDoc claims. That comment says the scroll /
 * animation / GIF paths "stay behind the standalone renderer for now", but the daemon has since
 * gained them — it dispatches its LONG / GIF render modes into `:renderer-desktop`'s
 * `DesktopScrollMode`, and `@ScrollingPreview(END)` landed in #3517. What the daemon still does not
 * do is **fan a `@PreviewParameter` provider out**: it renders the first value under the bare id,
 * where the standalone renderer emits one file per value. That is the blocker on routing
 * `composePreviewRender` here, and it is a capability to add rather than a divergence to repair.
 */
val RenderBodyDivergenceTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      fun renderViaDaemon(): ByteArray {
        val outputDir = tempFolder.resolve("daemon-renders").apply { mkdirs() }
        val host = DesktopHost(engine = RenderEngine(outputDir = outputDir))
        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(
                target =
                  RenderTarget.Spec(
                    RenderSpec(
                      className = FIXTURE_CLASS,
                      functionName = FIXTURE_FUNCTION,
                      widthPx = WIDTH,
                      heightPx = HEIGHT,
                      density = DENSITY,
                      showBackground = true,
                      outputBaseName = "divergence-daemon",
                    ),
                  ),
              ),
              timeoutMs = 120_000,
            )
          val path =
            requireNotNull(result.artifact.pathOrNull()) { "daemon render returned no pngPath" }
          return File(path).readBytes()
        } finally {
          host.shutdown(timeoutMs = 30_000)
        }
      }

      /**
       * Drive `:renderer-desktop`'s `main()` in-process. It is the same entry point
       * `RenderPreviewsTask.invokeRenderer` spawns per capture, and on the success path it only
       * writes the file and returns — `exitProcess` is reached solely on argument/render failure,
       * which would fail this test loudly rather than silently killing the JVM.
       */
      fun renderViaStandaloneRenderer(): ByteArray {
        val outputFile =
          File(
            tempFolder.resolve("standalone-renders").apply { mkdirs() },
            "divergence-standalone.png",
          )
        ee.schimke.composeai.renderer.main(
          arrayOf(
            FIXTURE_CLASS,
            FIXTURE_FUNCTION,
            WIDTH.toString(),
            HEIGHT.toString(),
            DENSITY.toString(),
            /* showBackground = */ "true",
            /* backgroundColor = */ "0",
            outputFile.absolutePath,
          ),
        )
        assertTrue(outputFile.isFile, "standalone renderer wrote no file")
        return outputFile.readBytes()
      }
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("the daemon and standalone render bodies produce the same png") {
        val daemonPng = renderViaDaemon()
        val standalonePng = renderViaStandaloneRenderer()

        assertTrue(daemonPng.isNotEmpty(), "daemon render produced no bytes")
        assertTrue(standalonePng.isNotEmpty(), "standalone render produced no bytes")

        val daemon = decode(daemonPng, "daemon")
        val standalone = decode(standalonePng, "standalone")

        // Decoded pixels, not the compressed bytes. The claim under test is that the two render
        // bodies
        // *draw* the same thing; a future change to either path's encoder settings or ancillary
        // chunks
        // would move the bytes without moving a single pixel, and failing here for that would block
        // the
        // refactor this gate exists to unblock.
        assertEquals(
          standalone.width to standalone.height,
          daemon.width to daemon.height,
          "render dimensions differ: standalone ${standalone.width}x${standalone.height} vs " +
            "daemon ${daemon.width}x${daemon.height}",
        )
        val differing = (standalone.argb.indices).count { standalone.argb[it] != daemon.argb[it] }
        assertEquals(
          0,
          differing,
          "the daemon's duplicated render body must draw the same pixels as :renderer-desktop's " +
            "renderPreview — they are hand-synced copies, and any drift moves every baked PNG the " +
            "moment a caller is routed from one to the other ($differing of ${standalone.argb.size} " +
            "pixels differ)",
        )

        // Identical pixels but different bytes is not a failure, and is worth knowing about: it
        // means
        // the encodings have parted company, so a routing switch would still churn every committed
        // catalog PNG in git even though nothing looks different.
        if (!daemonPng.contentEquals(standalonePng)) {
          System.err.println(
            "note: pixels agree but PNG encodings differ — daemon ${daemonPng.size} bytes vs " +
              "standalone ${standalonePng.size} bytes, first difference at byte " +
              "${firstDifference(daemonPng, standalonePng)}",
          )
        }
      }
    }
}

private class Decoded(val width: Int, val height: Int, val argb: IntArray)

private const val FIXTURE_CLASS = "ee.schimke.composeai.daemon.RedFixturePreviewsKt"

private const val FIXTURE_FUNCTION = "RedSquare"

private const val WIDTH = 64

private const val HEIGHT = 64

private const val DENSITY = 1.0f

private fun decode(png: ByteArray, label: String): Decoded {
  val image =
    requireNotNull(javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(png))) {
      "$label render did not decode as a PNG"
    }
  val argb = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
  return Decoded(image.width, image.height, argb)
}

private fun firstDifference(a: ByteArray, b: ByteArray): Int {
  val n = minOf(a.size, b.size)
  for (i in 0 until n) if (a[i] != b[i]) return i
  return n
}
