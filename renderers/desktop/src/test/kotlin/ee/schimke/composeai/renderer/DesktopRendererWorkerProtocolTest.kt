package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * End-to-end check that a **pooled capture is indistinguishable from a forked one**.
 *
 * `DesktopRendererReentrancyTest` proves the renderer is safe to call repeatedly in one process;
 * this proves the *transport* around it adds nothing — that a worker driven over its frame protocol
 * writes the same pixels to the same place as the per-capture `javaexec` it replaces, keeps serving
 * after a capture it cannot draw, and exits cleanly when its stdin closes.
 *
 * The plugin-side pool (`DesktopRenderWorkerPool`) is covered separately against a stub; this one
 * runs the real renderer, so it needs skiko's natives and skips loudly without them.
 */
val DesktopRendererWorkerProtocolTest by testSuite {
  testFixture {
    object {
        val tempFolder: File = createTempDirectory().toFile()

        var worker: Process? = null

        fun requireSkikoNatives() {
          if (!SKIKO_LOADED) {
            System.err.println(
              "DesktopRendererWorkerProtocolTest skipped entirely: skiko's native library did not load, " +
                "so the pooled-capture transport was never exercised. Cause: $skikoLoadFailure",
            )
          }
          assumeTrue(SKIKO_LOADED, "skiko natives unavailable: $skikoLoadFailure")
        }

        fun stopWorker() {
          worker?.destroyForcibly()
        }
      }
      .apply { requireSkikoNatives() }
  }
    .closeWith {
      stopWorker()
      tempFolder.deleteRecursively()
    }
    .asContextForEach {
      test("a worker draws what the forked renderer draws and stays warm across captures") {
        // Reference: the renderer invoked exactly as `invokeRenderer` forks it today.
        val forked = File(tempFolder.resolve("forked").apply { mkdirs() }, "sticker.png")
        renderForked(forked)
        assertTrue(forked.isFile, "forked render wrote no file")

        val process = startWorker().also { worker = it }
        val toWorker = DataOutputStream(process.outputStream.buffered())
        val fromWorker = DataInputStream(process.inputStream.buffered())

        assertEquals(MAGIC_HELLO, fromWorker.readInt(), "hello magic")
        assertEquals(WORKER_PROTOCOL_VERSION, fromWorker.readInt(), "protocol version")

        val pooledDir = tempFolder.resolve("pooled").apply { mkdirs() }
        val first = File(pooledDir, "sticker-1.png")
        assertEquals(STATUS_OK, fromWorker.exchange(toWorker, argsFor(first), requestId = 1))
        assertPixelsEqual(forked, first, "a pooled capture must draw what the forked renderer drew")

        // Second capture on the SAME process — the amortisation the pool exists for, which must not
        // change the picture either.
        val second = File(pooledDir, "sticker-2.png")
        assertEquals(STATUS_OK, fromWorker.exchange(toWorker, argsFor(second), requestId = 2))
        assertPixelsEqual(forked, second, "a warm capture drifted from the first")

        // Closing stdin is the shutdown contract; the worker must exit 0, not be killed.
        toWorker.close()
        assertTrue(process.waitFor(120, TimeUnit.SECONDS), "worker did not exit after stdin closed")
        assertEquals(0, process.exitValue(), "clean shutdown exit code")
      }

      test("a capture the renderer cannot draw does not cost the worker") {
        val process = startWorker().also { worker = it }
        val toWorker = DataOutputStream(process.outputStream.buffered())
        val fromWorker = DataInputStream(process.inputStream.buffered())
        fromWorker.readInt()
        fromWorker.readInt()

        // A class that isn't there. The renderer records this per capture rather than dying,
        // exactly
        // as the forked path reported it via one non-zero exit.
        val doomed = File(tempFolder.resolve("doomed").apply { mkdirs() }, "missing.png")
        val bad =
          argsFor(doomed).toMutableList().also {
            it[0] = "ee.schimke.composeai.renderer.NoSuchClassKt"
          }
        fromWorker.exchange(toWorker, bad, requestId = 1)

        // The point: the worker is still serving. A pool that lost a warm JVM to every bad preview
        // would give most of the amortisation back on a module with one broken capture.
        val good = File(tempFolder.resolve("after").apply { mkdirs() }, "sticker.png")
        assertEquals(
          STATUS_OK,
          fromWorker.exchange(toWorker, argsFor(good), requestId = 2),
          "worker did not survive a capture it could not draw",
        )
        assertTrue(good.isFile, "recovered capture wrote no file")
      }
    }
}

private class DesktopRendererWorkerProtocolDecoded(
  val width: Int,
  val height: Int,
  val argb: IntArray,
)

private const val FIXTURE_CLASS = "ee.schimke.composeai.renderer.SizeBoundsRenderTestFixturesKt"

private const val FIXTURE_FUNCTION = "WrapContentSticker"

private const val WIDTH = 200

private const val HEIGHT = 200

private const val DENSITY = 2.0f

private var skikoLoadFailure: String? = null

private val SKIKO_LOADED: Boolean by lazy {
  try {
    org.jetbrains.skia.FontMgr.default.familiesCount
    true
  } catch (t: Throwable) {
    skikoLoadFailure = "${t::class.java.simpleName}: ${t.message}"
    false
  }
}

private fun assertPixelsEqual(expected: File, actual: File, message: String) {
  val a = decode(expected.readBytes())
  val b = decode(actual.readBytes())
  assertEquals(a.width to a.height, b.width to b.height, "$message (size)")
  val differing = a.argb.indices.count { a.argb[it] != b.argb[it] }
  assertEquals(0, differing, "$message ($differing of ${a.argb.size} pixels differ)")
}

private fun DataInputStream.exchange(
  toWorker: DataOutputStream,
  args: List<String>,
  requestId: Int,
  seed: String = "",
  knobs: String = "",
): Int {
  val seedBytes = seed.toByteArray(Charsets.UTF_8)
  val knobBytes = knobs.toByteArray(Charsets.UTF_8)
  toWorker.writeInt(MAGIC_REQUEST)
  toWorker.writeInt(requestId)
  toWorker.writeInt(seedBytes.size)
  toWorker.write(seedBytes)
  toWorker.writeInt(knobBytes.size)
  toWorker.write(knobBytes)
  toWorker.writeInt(args.size)
  args.forEach {
    val b = it.toByteArray(Charsets.UTF_8)
    toWorker.writeInt(b.size)
    toWorker.write(b)
  }
  toWorker.flush()

  assertEquals(MAGIC_RESPONSE, readInt(), "response magic")
  assertEquals(requestId, readInt(), "response is for the request we sent")
  val status = readInt()
  val len = readInt()
  ByteArray(len).also { readFully(it) }
  return status
}

private fun argsFor(target: File) =
  listOf(
    FIXTURE_CLASS,
    FIXTURE_FUNCTION,
    WIDTH.toString(),
    HEIGHT.toString(),
    DENSITY.toString(),
    "true",
    "0",
    target.absolutePath,
  )

private fun renderForked(target: File) {
  val process =
    ProcessBuilder(
        jvmCommand("ee.schimke.composeai.renderer.DesktopRendererMainKt") + argsFor(target),
      )
      .redirectError(ProcessBuilder.Redirect.INHERIT)
      .start()
  assertTrue(process.waitFor(180, TimeUnit.SECONDS), "forked render did not finish")
  assertEquals(0, process.exitValue(), "forked render exit code")
}

private fun startWorker(): Process =
  ProcessBuilder(jvmCommand("ee.schimke.composeai.renderer.DesktopRendererWorkerMainKt"))
    .redirectError(ProcessBuilder.Redirect.INHERIT)
    .start()

/**
 * Identical flags for both lanes — differing ones would make them draw differently for reasons that
 * have nothing to do with pooling.
 */
private fun jvmCommand(mainClass: String): List<String> {
  // The running launcher, not a hand-built `bin/java` — that name is `java.exe` on Windows.
  val launcher =
    ProcessHandle.current().info().command().orElse(null)?.takeIf { File(it).canExecute() }
      ?: listOf("java", "java.exe")
        .map { File(System.getProperty("java.home"), "bin/$it") }
        .firstOrNull { it.canExecute() }
        ?.absolutePath
      ?: "java"
  return listOf(
    launcher,
    "-Dapple.awt.UIElement=true",
    "-cp",
    System.getProperty("java.class.path"),
    mainClass,
  )
}

private fun decode(png: ByteArray): DesktopRendererWorkerProtocolDecoded {
  val image =
    requireNotNull(ImageIO.read(ByteArrayInputStream(png))) { "render did not decode as a PNG" }
  return DesktopRendererWorkerProtocolDecoded(
    image.width,
    image.height,
    image.getRGB(0, 0, image.width, image.height, null, 0, image.width),
  )
}
