package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the `@PreviewParameter` stale fan-out cleanup in `DesktopRendererMain`, in particular the
 * sibling protection from issue #2193: `@Preview(name = "Dark")` on `Foo` produces a sibling
 * preview whose stem (`Foo_Dark`) is an underscore-extension of `Foo`'s, so `Foo`'s prefix-greedy
 * sweep matched — and deleted — the sibling's base render and fan-out. The plugin now passes the
 * sibling stems in and [deleteStaleFanoutFiles] must leave their files alone.
 */
val DeleteStaleFanoutFilesTest by testSuite {
  testFixture {
    object {
      val tmp: File = createTempDirectory().toFile()

      fun touch(name: String): File = tmp.resolve(name).apply { createNewFile() }
    }
  }
    .closeWith { tmp.deleteRecursively() }
    .asContextForEach {
      test("deletes stale fan-out and keeps expected fan-out") {
        val template = File(tmp, "Foo.png")
        touch("Foo_Alice.png")
        touch("Foo_PARAM_0.png")
        touch("Foo_renamed label.png")

        deleteStaleFanoutFiles(template, expectedNames = setOf("Foo_Alice.png"))

        assertTrue(File(tmp, "Foo_Alice.png").exists())
        assertFalse(File(tmp, "Foo_PARAM_0.png").exists())
        assertFalse(File(tmp, "Foo_renamed label.png").exists())
      }

      test("keeps sibling preview base render and its fan-out (issue 2193)") {
        val template = File(tmp, "Foo.png")
        // The `@Preview(name = "Dark")` sibling's outputs — underscore-extensions of `Foo`.
        touch("Foo_Dark.png")
        touch("Foo_Dark_Alice.png")
        // Genuinely stale fan-out of `Foo` itself.
        touch("Foo_stale.png")

        deleteStaleFanoutFiles(
          template,
          expectedNames = setOf("Foo_Alice.png"),
          protectedSiblingStems = listOf("Foo_Dark"),
        )

        assertTrue(File(tmp, "Foo_Dark.png").exists())
        assertTrue(File(tmp, "Foo_Dark_Alice.png").exists())
        assertFalse(File(tmp, "Foo_stale.png").exists())
      }

      test("sibling protection does not shield unrelated stems sharing a name prefix") {
        val template = File(tmp, "Foo.png")
        // `Foo_Darkish` extends the string `Foo_Dark` but is NOT `Foo_Dark.<ext>` nor `Foo_Dark_*`,
        // so the sibling stem must not shield it.
        touch("Foo_Darkish.png")

        deleteStaleFanoutFiles(
          template,
          expectedNames = emptySet(),
          protectedSiblingStems = listOf("Foo_Dark"),
        )

        assertFalse(File(tmp, "Foo_Darkish.png").exists())
      }

      test("only files matching the template prefix and extension are candidates") {
        val template = File(tmp, "Foo.png")
        touch("Foobar_x.png")
        touch("Foo_x.gif")
        touch("Bar_x.png")

        deleteStaleFanoutFiles(template, expectedNames = emptySet())

        assertTrue(File(tmp, "Foobar_x.png").exists())
        assertTrue(File(tmp, "Foo_x.gif").exists())
        assertTrue(File(tmp, "Bar_x.png").exists())
      }

      /**
       * The orphan PR #3815 hit: a row that FAILED leaves only `<row>.png.error.json`, never a PNG,
       * so the sweep's extension filter matched nothing and the sidecar survived the provider
       * rename that retired the row. The CLI then rediscovers it by glob and can print a dead
       * exception as a current failure.
       */
      test("deletes the error sidecar of a stale row") {
        val template = File(tmp, "Foo.png")
        touch("Foo_renamed.png.error.json")

        deleteStaleFanoutFiles(template, expectedNames = setOf("Foo_Alice.png"))

        assertFalse(File(tmp, "Foo_renamed.png.error.json").exists())
      }

      test("keeps the companions of an expected row") {
        val template = File(tmp, "Foo.png")
        touch("Foo_Alice.png")
        touch("Foo_Alice.png.error.json")
        touch("Foo_Alice.png.warnings.json")

        deleteStaleFanoutFiles(template, expectedNames = setOf("Foo_Alice.png"))

        assertTrue(File(tmp, "Foo_Alice.png").exists())
        assertTrue(File(tmp, "Foo_Alice.png.error.json").exists())
        assertTrue(File(tmp, "Foo_Alice.png.warnings.json").exists())
      }

      test("deletes the warnings sidecar of a stale row") {
        val template = File(tmp, "Foo.png")
        touch("Foo_renamed.png")
        touch("Foo_renamed.png.warnings.json")

        deleteStaleFanoutFiles(template, expectedNames = emptySet())

        assertFalse(File(tmp, "Foo_renamed.png").exists())
        assertFalse(File(tmp, "Foo_renamed.png.warnings.json").exists())
      }

      /**
       * A companion belongs to the output it names, so it is scoped by that output's extension
       * exactly as the output itself is — the renderer forks per output and a GIF template's
       * subprocess must not sweep the PNG template's rows (or their sidecars).
       */
      test("companions are scoped to the template extension") {
        val gifTemplate = File(tmp, "Foo.gif")
        touch("Foo_stale.gif.error.json")
        touch("Foo_stale.png.error.json")

        deleteStaleFanoutFiles(gifTemplate, expectedNames = emptySet())

        assertFalse(File(tmp, "Foo_stale.gif.error.json").exists())
        assertTrue(File(tmp, "Foo_stale.png.error.json").exists())
      }

      /**
       * A `.json` data-product template makes every companion in the directory end with the
       * template's own extension, so a classifier that tries the plain extension before the
       * companion suffixes reads `Foo_Alice.png.error.json` as a JSON output of its own and deletes
       * the PNG's *current* diagnostics. Note this one predates the companion sweep: the pre-#3822
       * filter was a bare `endsWith(".json")`, which matched it just the same.
       */
      test("a json template does not claim another extension's companions") {
        val jsonTemplate = File(tmp, "Foo.json")
        touch("Foo_Alice.png.error.json")
        touch("Foo_Alice.gif.warnings.json")
        touch("Foo_stale.json.error.json")

        deleteStaleFanoutFiles(jsonTemplate, expectedNames = setOf("Foo_Alice.json"))

        assertTrue(File(tmp, "Foo_Alice.png.error.json").exists())
        assertTrue(File(tmp, "Foo_Alice.gif.warnings.json").exists())
        assertFalse(File(tmp, "Foo_stale.json.error.json").exists())
      }

      test("sibling protection covers the sibling's companions (issue 2193)") {
        val template = File(tmp, "Foo.png")
        touch("Foo_Dark_Alice.png.error.json")
        touch("Foo_stale.png.error.json")

        deleteStaleFanoutFiles(
          template,
          expectedNames = setOf("Foo_Alice.png"),
          protectedSiblingStems = listOf("Foo_Dark"),
        )

        assertTrue(File(tmp, "Foo_Dark_Alice.png.error.json").exists())
        assertFalse(File(tmp, "Foo_stale.png.error.json").exists())
      }
    }
}
