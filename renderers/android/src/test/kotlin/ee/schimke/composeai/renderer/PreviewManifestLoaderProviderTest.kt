package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.overrides.OverrideSeed
import ee.schimke.composeai.data.overrides.OverrideSeedKind
import ee.schimke.composeai.data.overrides.OverrideVariantSpec
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the `@PreviewParameter` provider-loading behaviour in
 * [PreviewManifestLoader.expandParameterProvider] / `loadProviderValues` (issue #2493):
 * - a `private` (package-private in bytecode) provider is opened up with `isAccessible` and
 *   enumerated instead of crashing with `IllegalAccessException`;
 * - a provider that can't be loaded is isolated to its own preview — it returns no rows and writes
 *   a `.error.json` card rather than throwing out of the shard's `@Parameters` method.
 */
val PreviewManifestLoaderProviderTest by testSuite {
  testFixture {
    object {
      val tmp: File = createTempDirectory().toFile()

      fun clearOutputDir() {
        System.clearProperty("composeai.render.outputDir")
      }
    }
  }
    .closeWith {
      clearOutputDir()
      tmp.deleteRecursively()
    }
    .asContextForEach {
      test("a preview with no provider binds its parameter knobs from the variant seed") {
        // The bake-lane half of the knob format: with no `@PreviewParameter` fan-out, a preview's
        // only
        // arguments are its own defaulted parameters, and an `@OverrideVariant` naming one has to
        // reach
        // it as an argument (the controller seed the same spec feeds serves the *other* format).
        val rows =
          PreviewManifestLoader.expandParameterProvider(
            RenderPreviewEntry(
              id = "ShoppingCard",
              functionName = "ShoppingCard",
              className = "com.example.PreviewsKt",
              captures = listOf(RenderPreviewCapture(renderOutput = "renders/ShoppingCard.png")),
              knobs =
                listOf(
                  RenderPreviewKnob("title", 0, "STRING", "Shopping list"),
                  RenderPreviewKnob("count", 1, "INT", "3"),
                ),
              overrides =
                OverrideVariantSpec(
                  name = "empty",
                  seeds =
                    listOf(OverrideSeed(key = "count", kind = OverrideSeedKind.INT, raw = "0")),
                ),
            ),
          )

        // One row, as for any preview without a provider — but now carrying arguments. The unseeded
        // `title` stays null so `invokeWithDefaultMask` sets its bit and the compiled default runs.
        assertEquals(1, rows.size)
        assertEquals(listOf(null, 0), rows.single().previewArgs)
      }

      test("a preview whose knobs nothing seeds keeps the zero-argument invoke") {
        val rows =
          PreviewManifestLoader.expandParameterProvider(
            RenderPreviewEntry(
              id = "ShoppingCard",
              functionName = "ShoppingCard",
              className = "com.example.PreviewsKt",
              captures = listOf(RenderPreviewCapture(renderOutput = "renders/ShoppingCard.png")),
              knobs = listOf(RenderPreviewKnob("title", 0, "STRING", "Shopping list")),
            ),
          )

        assertEquals(1, rows.size)
        assertEquals(emptyList<Any?>(), rows.single().previewArgs)
      }

      test("private provider is enumerated instead of throwing IllegalAccessException") {
        val rows =
          PreviewManifestLoader.expandParameterProvider(
            entry("FooPreview", "com.example.testproviders.PrivateStringProvider"),
          )

        // One row per provided value ("alpha", "beta", "gamma"), each carrying its own value.
        assertEquals(3, rows.size)
        assertEquals(
          listOf("alpha", "beta", "gamma"),
          rows.map { it.previewArgs.single() as String },
        )
        // Every fan-out row is suffixed off the base id / renderOutput.
        assertTrue(rows.all { it.entry.id.startsWith("FooPreview") && it.entry.id != "FooPreview" })
      }

      test("missing provider is isolated to its preview and writes an error card") {
        System.setProperty("composeai.render.outputDir", tmp.absolutePath)

        val rows =
          PreviewManifestLoader.expandParameterProvider(
            entry("FooPreview", "com.example.testproviders.DoesNotExist"),
          )

        // No rows for the broken preview — but crucially no throw, so sibling previews still load.
        assertTrue(rows.isEmpty())
        // The failure surfaces as a per-preview error card at the base output path.
        assertTrue(File(tmp, "FooPreview.png.error.json").exists())
      }

      test("provider whose getValues throws is isolated and carded") {
        System.setProperty("composeai.render.outputDir", tmp.absolutePath)

        val rows =
          PreviewManifestLoader.expandParameterProvider(
            entry("FooPreview", "com.example.testproviders.ThrowingProvider"),
          )

        assertTrue(rows.isEmpty())
        assertTrue(File(tmp, "FooPreview.png.error.json").exists())
      }

      test("a successful provider clears a stale error card from a prior failed run") {
        System.setProperty("composeai.render.outputDir", tmp.absolutePath)
        // Simulate a leftover card from a run when the provider was still broken.
        val staleCard = File(tmp, "FooPreview.png.error.json")
        staleCard.writeText("{}")

        val rows =
          PreviewManifestLoader.expandParameterProvider(
            entry("FooPreview", "com.example.testproviders.PrivateStringProvider"),
          )

        assertEquals(3, rows.size)
        assertFalse(
          staleCard.exists(),
          "stale error card should be cleared once the provider loads",
        )
      }
    }
}

private fun entry(id: String, providerFqn: String?): RenderPreviewEntry =
  RenderPreviewEntry(
    id = id,
    functionName = id,
    className = "com.example.PreviewsKt",
    params = RenderPreviewParams(previewParameterProviderClassName = providerFqn),
    captures = listOf(RenderPreviewCapture(renderOutput = "renders/$id.png")),
  )
