package ee.schimke.composeai.previewdata

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/**
 * Coverage for the pure-function [PreviewResultBuilder] — the manifest → base-results step shared
 * by the CLI and contrib consumers. Doesn't drive any real Gradle build; writes synthetic
 * `previews.json` files and PNGs to a temp dir and asserts on the [PreviewResult] shape that comes
 * back.
 */
val PreviewResultBuilderTest by testSuite {
  testFixture {
    object {
      val tempDir: File = Files.createTempDirectory("preview-result-builder-test").toFile()

      fun cleanup() {
        tempDir.deleteRecursively()
      }

      fun moduleDir(name: String): File =
        tempDir.resolve(name).apply {
          mkdirs()
          resolve("build/compose-previews").mkdirs()
        }

      fun module(gradlePath: String, dir: File = moduleDir(gradlePath)) =
        PreviewModule(gradlePath = gradlePath, projectDir = dir)

      fun writeManifest(module: PreviewModule, manifest: PreviewManifest) {
        module.projectDir
          .resolve("build/compose-previews/previews.json")
          .writeText(json.encodeToString(PreviewManifest.serializer(), manifest))
      }

      fun writePng(module: PreviewModule, relative: String) {
        val file = module.projectDir.resolve("build/compose-previews/$relative")
        file.parentFile.mkdirs()
        val img = java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        ImageIO.write(img, "png", file)
      }
    }
  }
    .closeWith { cleanup() }
    .asContextForEach {
      test("readManifest returns null when previews-json is missing") {
        val module = module(":app")
        assertNull(PreviewResultBuilder.readManifest(module))
      }

      test("a relocated build directory is where manifests and renders are read from") {
        val module =
          PreviewModule(":app", moduleDir(":app"), buildDir = tempDir.resolve("out/app/build"))
        module.previewOutputDir.resolve("renders").mkdirs()
        val manifest =
          PreviewManifest(
            module = ":app",
            variant = "release",
            previews =
              listOf(
                PreviewInfo(
                  id = "Home",
                  functionName = "Home",
                  className = "com.app.HomeKt",
                  captures = listOf(Capture(renderOutput = "renders/Home.png")),
                ),
              ),
          )
        module.previewOutputDir
          .resolve("previews.json")
          .writeText(json.encodeToString(PreviewManifest.serializer(), manifest))
        val png = module.previewOutputDir.resolve("renders/Home.png")
        ImageIO.write(
          java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB),
          "png",
          png,
        )

        val result =
          PreviewResultBuilder.build(PreviewResultBuilder.readAllManifests(listOf(module))).single()
        assertEquals(png.canonicalPath, result.captures.single().pngPath)
        assertEquals(module.projectDir.canonicalPath, result.projectDirectory)
      }

      test("build maps manifest entries to PreviewResults with PNG paths and sha256") {
        val module = module(":app")
        writeManifest(
          module,
          PreviewManifest(
            module = ":app",
            variant = "debug",
            previews =
              listOf(
                PreviewInfo(
                  id = "HomeScreen",
                  functionName = "HomeScreen",
                  className = "com.app.HomeScreenKt",
                  captures = listOf(Capture(renderOutput = "renders/HomeScreen.png")),
                ),
              ),
          ),
        )
        writePng(module, "renders/HomeScreen.png")

        val results =
          PreviewResultBuilder.build(listOf(module to PreviewResultBuilder.readManifest(module)!!))

        assertEquals(1, results.size)
        val home = results.single()
        assertEquals("HomeScreen", home.id)
        assertEquals(":app", home.module)
        assertEquals(module.projectDir.canonicalPath, home.projectDirectory)
        assertNotNull(home.pngPath)
        assertTrue(File(home.pngPath!!).exists(), "PNG path should resolve: ${home.pngPath}")
        assertNotNull(home.sha256)
        // Driver doesn't track diff state — `changed` is always null at this layer; CLI fills it.
        assertNull(home.changed)
        assertEquals(1, home.captures.size)
        assertEquals(home.pngPath, home.captures.single().pngPath)
        assertEquals(home.sha256, home.captures.single().sha256)
      }

      test(
        "build expands previewParameter fan-out by globbing on-disk files in PARAM index order",
      ) {
        val module = module(":params")
        writeManifest(
          module,
          PreviewManifest(
            module = ":params",
            variant = "debug",
            previews =
              listOf(
                PreviewInfo(
                  id = "ParamShow",
                  functionName = "ParamShow",
                  className = "com.params.ParamShowKt",
                  params =
                    PreviewParams(previewParameterProviderClassName = "com.params.SampleProvider"),
                  captures = listOf(Capture(renderOutput = "ParamShow.png")),
                ),
              ),
          ),
        )
        writePng(module, "ParamShow_PARAM_0.png")
        writePng(module, "ParamShow_PARAM_2.png")
        writePng(module, "ParamShow_PARAM_10.png")

        val results =
          PreviewResultBuilder.build(listOf(module to PreviewResultBuilder.readManifest(module)!!))

        val captures = results.single().captures
        assertEquals(3, captures.size, "expected 3 fan-out captures, got ${captures.size}")
        // Numeric PARAM_<idx> entries sort by index, so PARAM_10 lands AFTER PARAM_2 (not before,
        // as
        // lexicographic ordering would produce).
        val names = captures.mapNotNull { it.pngPath }.map { File(it).name }
        assertEquals(
          listOf("ParamShow_PARAM_0.png", "ParamShow_PARAM_2.png", "ParamShow_PARAM_10.png"),
          names,
        )
        assertEquals(
          listOf("parameter 0", "parameter 2", "parameter 10"),
          captures.map { it.parameterLabel },
        )
        // Issue #3819: the label is a lossy human coordinate, so each row also carries the id it
        // can be
        // selected by — the same `<baseId>_<row>` id `serve` routes on, derived once by
        // `PreviewParameterFanout`.
        assertEquals(
          listOf("ParamShow_PARAM_0", "ParamShow_PARAM_2", "ParamShow_PARAM_10"),
          captures.map { it.parameterRowId },
        )
      }

      /** Rows of a permutation sibling are addressed under *their* preview, not the base one. */
      test("fan-out row ids are scoped to the preview that owns the file") {
        val module = module(":params-row-ids")
        writeManifest(
          module,
          PreviewManifest(
            module = ":params-row-ids",
            variant = "debug",
            previews =
              listOf(
                PreviewInfo(
                  id = "ParamShow",
                  functionName = "ParamShow",
                  className = "com.params.ParamShowKt",
                  params =
                    PreviewParams(previewParameterProviderClassName = "com.params.SampleProvider"),
                  captures = listOf(Capture(renderOutput = "ParamShow.png")),
                ),
                PreviewInfo(
                  id = "ParamShow_dark",
                  functionName = "ParamShow",
                  className = "com.params.ParamShowKt",
                  params =
                    PreviewParams(previewParameterProviderClassName = "com.params.SampleProvider"),
                  captures = listOf(Capture(renderOutput = "ParamShow_dark.png")),
                ),
              ),
          ),
        )
        writePng(module, "ParamShow_Crimson.png")
        writePng(module, "ParamShow_dark_Crimson.png")

        val results =
          PreviewResultBuilder.build(listOf(module to PreviewResultBuilder.readManifest(module)!!))

        val byId = results.associateBy { it.id }
        assertEquals(
          listOf("ParamShow_Crimson"),
          byId.getValue("ParamShow").captures.map { it.parameterRowId },
        )
        assertEquals(
          listOf("ParamShow_dark_Crimson"),
          byId.getValue("ParamShow_dark").captures.map { it.parameterRowId },
        )
      }

      /** An ordinary preview has no rows, so nothing there is addressable as one. */
      test("captures that are not provider rows carry no row id") {
        val module = module(":no-rows")
        writeManifest(
          module,
          PreviewManifest(
            module = ":no-rows",
            variant = "debug",
            previews =
              listOf(
                PreviewInfo(
                  id = "Plain",
                  functionName = "Plain",
                  className = "com.app.PlainKt",
                  captures = listOf(Capture(renderOutput = "renders/Plain.png")),
                ),
              ),
          ),
        )
        writePng(module, "renders/Plain.png")

        val results =
          PreviewResultBuilder.build(listOf(module to PreviewResultBuilder.readManifest(module)!!))

        assertEquals(listOf<String?>(null), results.single().captures.map { it.parameterRowId })
      }

      test("build keeps accessibility permutation parameter fan-outs isolated") {
        val module = module(":params-permuted")
        writeManifest(
          module,
          PreviewManifest(
            module = ":params-permuted",
            variant = "debug",
            previews =
              listOf(
                PreviewInfo(
                  id = "ParamShow",
                  functionName = "ParamShow",
                  className = "com.params.ParamShowKt",
                  params =
                    PreviewParams(previewParameterProviderClassName = "com.params.SampleProvider"),
                  captures = listOf(Capture(renderOutput = "ParamShow.png")),
                ),
                PreviewInfo(
                  id = "ParamShow_dark",
                  functionName = "ParamShow",
                  className = "com.params.ParamShowKt",
                  params =
                    PreviewParams(previewParameterProviderClassName = "com.params.SampleProvider"),
                  captures = listOf(Capture(renderOutput = "ParamShow_dark.png")),
                ),
              ),
          ),
        )
        writePng(module, "ParamShow_row.png")
        writePng(module, "ParamShow_dark_row.png")

        val results =
          PreviewResultBuilder.build(listOf(module to PreviewResultBuilder.readManifest(module)!!))

        val byId = results.associateBy { it.id }
        assertEquals(
          listOf("ParamShow_row.png"),
          byId.getValue("ParamShow").captures.mapNotNull { it.pngPath }.map { File(it).name },
        )
        assertEquals(
          listOf("ParamShow_dark_row.png"),
          byId.getValue("ParamShow_dark").captures.mapNotNull { it.pngPath }.map { File(it).name },
        )
      }

      test("build skips previews whose PNG file does not exist on disk yet") {
        val module = module(":missing")
        writeManifest(
          module,
          PreviewManifest(
            module = ":missing",
            variant = "debug",
            previews =
              listOf(
                PreviewInfo(
                  id = "NeverRendered",
                  functionName = "NeverRendered",
                  className = "com.app.NeverRenderedKt",
                  captures = listOf(Capture(renderOutput = "renders/NeverRendered.png")),
                ),
              ),
          ),
        )
        // intentionally no writePng — PNG file doesn't exist

        val results =
          PreviewResultBuilder.build(listOf(module to PreviewResultBuilder.readManifest(module)!!))

        val capture = results.single().captures.single()
        assertNull(capture.pngPath)
        assertNull(capture.sha256)
      }
    }
}

private val json = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
}
