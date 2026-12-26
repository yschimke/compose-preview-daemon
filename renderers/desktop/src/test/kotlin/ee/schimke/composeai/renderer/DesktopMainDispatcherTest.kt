package ee.schimke.composeai.renderer

import androidx.compose.ui.graphics.toArgb
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * The desktop renderer's runtime carries a real `Dispatchers.Main`, bound to the AWT event dispatch
 * thread the scene is driven on ([DesktopUiThread]).
 *
 * Without one, `Dispatchers.Main` resolves to `kotlinx-coroutines-test`'s `TestMainDispatcher`
 * (Compose UI Test brings it onto the classpath) with no platform dispatcher to delegate to, and
 * the first access throws `IllegalStateException: Module with the Main dispatcher is missing`. A
 * Compose Multiplatform app supplies Main from `kotlinx-coroutines-swing` in its *application*
 * module, so the library modules a catalog renders never carry it: every route of tunjid/heron
 * rendered as a single flat surface colour, because its navigation library takes
 * `Dispatchers.Main.immediate` while composing the scaffold.
 */
val DesktopMainDispatcherTest by testSuite {
  testFixture {
    object {
        val tempFolder: File = createTempDirectory().toFile()

        fun requireSkikoNatives() {
          assumeTrue(SKIKO_LOADED, "skiko natives unavailable: $skikoLoadFailure")
        }
      }
      .apply { requireSkikoNatives() }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("main dispatches onto the event dispatch thread") {
        assertFalse(SwingUtilities.isEventDispatchThread())
        val onEdt = runBlocking {
          withContext(Dispatchers.Main) { SwingUtilities.isEventDispatchThread() }
        }
        assertTrue(onEdt, "Dispatchers.Main must run its work on the AWT event dispatch thread")
      }

      test("main immediate runs inline on the render thread") {
        val ranInline = CompletableFuture<Boolean>()
        DesktopUiThread.run {
          ranInline.complete(
            !Dispatchers.Main.immediate.isDispatchNeeded(Dispatchers.Main.immediate),
          )
        }
        assertTrue(
          ranInline.get(5, TimeUnit.SECONDS),
          "Main.immediate must not re-dispatch from the thread the scene composes on",
        )
      }

      test("a preview taking main immediate while composing renders its content") {
        val out = File(tempFolder.resolve("main").apply { mkdirs() }, "main.png")
        val args = Array(49) { "" }
        args[0] = "ee.schimke.composeai.renderer.MainDispatcherFixturesKt"
        args[1] = "MainImmediateScopePreview"
        args[2] = "64"
        args[3] = "64"
        args[4] = "1.0"
        args[5] = "false"
        args[6] = "0"
        args[7] = out.absolutePath

        main(args)

        val sidecar = File(out.parentFile, "${out.name}.error.json")
        assertFalse(sidecar.exists(), "render threw: ${sidecar.takeIf { it.exists() }?.readText()}")
        assertTrue(out.isFile, "render wrote no PNG")
        val image = ImageIO.read(out)
        assertEquals(
          MAIN_SCOPE_FILL.toArgb(),
          image.getRGB(image.width / 2, image.height / 2),
          "the preview's own fill must reach the frame",
        )
      }
    }
}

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
