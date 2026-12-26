package ee.schimke.composeai.renderer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Fixture for the refusal tests below: no scrollable anywhere in the composition, so the LONG / GIF
 * scroll driver's semantics query finds nothing and `renderScrollPreview` declines.
 */
@Composable
fun NoScrollableFixture() {
  Box(modifier = Modifier.fillMaxSize().background(Color.Red))
}

/**
 * Issue #2191 — when `renderScrollPreview` declines ("no scrollable found"), the desktop renderer
 * must NOT fall through to a single-frame render into a *data product* output
 * (`data/render-scroll-{long,gif}/`): that writes PNG bytes into a `.gif`-named product, or stamps
 * the unscrolled first viewport into the long-scroll path, and the panel shows a still frame under
 * a "scroll gif" label as if capture succeeded. Mirrors the Android renderer's rule
 * (RobolectricRenderTest's `productFellThrough`): write the structured `.error.json` sidecar
 * instead. Primary captures (`renders/<id>.png`) keep the "produce SOMETHING on disk" fall-through.
 */
val ScrollProductRefusalTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test(
        "gif data product with no scrollable writes an error sidecar, not png bytes into the gif",
      ) {
        val previewsRoot = tempFolder.resolve("compose-previews").apply { mkdirs() }
        val outputFile = previewsRoot.resolve("data/render-scroll-gif/NoScrollableFixture.gif")

        main(rendererArgs(outputFile, scrollMode = "GIF"))

        assertFalse(outputFile.exists(), "no .gif must be written when capture declined")
        val sidecar = File(outputFile.parentFile, outputFile.name + ".error.json")
        assertTrue(sidecar.exists(), "structured error sidecar must be written")
        val json = sidecar.readText()
        assertTrue(json.contains("compose-preview-error/v1"))
        assertTrue(json.contains("no scrollable composable found"))
        assertTrue(json.contains("refusing to"))
        assertTrue(json.contains("data product path"))
      }

      test(
        "long data product with no scrollable writes an error sidecar, not the unscrolled frame",
      ) {
        val previewsRoot = tempFolder.resolve("compose-previews").apply { mkdirs() }
        val outputFile = previewsRoot.resolve("data/render-scroll-long/NoScrollableFixture.png")

        main(rendererArgs(outputFile, scrollMode = "LONG"))

        assertFalse(outputFile.exists(), "no long-scroll PNG must be written when capture declined")
        val sidecar = File(outputFile.parentFile, outputFile.name + ".error.json")
        assertTrue(sidecar.exists(), "structured error sidecar must be written")
        assertTrue(sidecar.readText().contains("no scrollable composable found"))
      }

      test("refusal deletes a stale product left behind by a previous fall-through") {
        val previewsRoot = tempFolder.resolve("compose-previews").apply { mkdirs() }
        val outputFile = previewsRoot.resolve("data/render-scroll-gif/NoScrollableFixture.gif")
        outputFile.parentFile.mkdirs()
        // A PNG-bytes-in-.gif artefact from a run predating the refusal — must not survive.
        outputFile.writeBytes(byteArrayOf(1, 2, 3))

        main(rendererArgs(outputFile, scrollMode = "GIF"))

        assertFalse(outputFile.exists(), "stale mislabelled product must be deleted")
        assertTrue(File(outputFile.parentFile, outputFile.name + ".error.json").exists())
      }

      test("primary capture keeps the single-frame fall-through") {
        val previewsRoot = tempFolder.resolve("compose-previews").apply { mkdirs() }
        val outputFile = previewsRoot.resolve("renders/NoScrollableFixture.png")

        main(rendererArgs(outputFile, scrollMode = "LONG"))

        assertTrue(outputFile.exists(), "capture path still falls through to a single frame")
        assertTrue(outputFile.length() > 0)
        assertFalse(File(outputFile.parentFile, outputFile.name + ".error.json").exists())
      }

      test("isDataProductOutput matches the data grandparent convention") {
        assertTrue(isDataProductOutput(File("/x/data/render-scroll-gif/a.gif")))
        assertTrue(isDataProductOutput(File("/x/data/render-scroll-long/a.png")))
        assertFalse(isDataProductOutput(File("/x/renders/a.png")))
        assertFalse(isDataProductOutput(File("a.png")))
      }
    }
}

private val fixtureClass = "ee.schimke.composeai.renderer.ScrollProductRefusalTestKt"

private fun rendererArgs(outputFile: File, scrollMode: String): Array<String> =
  arrayOf(
    fixtureClass,
    "NoScrollableFixture",
    "100",
    "160",
    "1.0",
    "true",
    "0",
    outputFile.absolutePath,
    "", // wrapperClassName
    "false", // wrapWidth
    "false", // wrapHeight
    "", // previewParameterProviderFqn
    "0", // previewParameterLimit
    "", // localeTag
    scrollMode,
    "VERTICAL",
    "0", // scrollMaxScrollPx
    "0", // scrollFrameIntervalMs
  )
