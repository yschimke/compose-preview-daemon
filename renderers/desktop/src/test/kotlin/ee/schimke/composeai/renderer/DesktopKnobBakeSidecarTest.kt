package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.PreviewOverrideValue
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end proof of the **desktop bake lane** for parameter knobs: a preview written as plain
 * Compose — no harness call, no controller, no `previewOverride*` — leaves an
 * `<stem>.overrides.json` beside its PNG describing the controls a viewer should draw.
 *
 * That sidecar is what `compose-preview serve` reads its override list from, for a daemon-backed
 * host too (the daemon supplies renders, not declarations), so before this the whole knob format
 * was invisible to `serve` for anything baked offline. [DesktopKnobRendererTest] covers the pixels
 * a seed produces; this covers what the capture *announces*, which is the half that was missing.
 */
val DesktopKnobBakeSidecarTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      fun clearController() {
        ee.schimke.composeai.overrides.PreviewOverrideController.resetForNewSession()
      }

      /** One capture through the real render entry, returning its PNG and the sidecar beside it. */
      fun bake(
        base: String,
        knobs: List<PreviewKnobSpec> = stickerKnobs,
        function: String = "KnobSticker",
      ): Pair<File, File> {
        val out = File(tempFolder.resolve(base).apply { mkdirs() }, "$base.png")
        renderPreview(
          className = fixtureClass,
          functionName = function,
          widthPx = 400,
          heightPx = 400,
          density = 1.0f,
          showBackground = true,
          backgroundColor = 0xFFFFFFFF,
          outputFile = out,
          wrapperClassName = null,
          wrapWidth = true,
          wrapHeight = true,
          previewArgs = emptyList(),
          localeTag = null,
          captureGutter = PreviewCaptureGutter.None,
          knobs = knobs,
        )
        return out to File(out.parentFile, "${out.nameWithoutExtension}.overrides.json")
      }
    }
  }
    .closeWith {
      clearController()
      tempFolder.deleteRecursively()
    }
    .asContextForEach {
      test("a baked preview publishes its parameter knobs as declarations") {
        val (png, sidecar) = bake("unseeded")

        assertTrue(png.isFile && png.length() > 0, "render wrote no PNG")
        assertTrue(
          sidecar.isFile,
          "no overrides sidecar beside the render: ${sidecar.absolutePath}",
        )

        val json = sidecar.readText()
        // Both knobs declared, at the literal defaults discovery read out of the compiled body.
        assertTrue(json.contains(""""key":"sizeDp""""), json)
        assertTrue(json.contains(""""key":"dark""""), json)
        // …and nothing seeded, so what is in force is what the author wrote.
        assertEquals(
          2,
          Regex("\"current\"").findAll(json).count(),
          "a viewer would show a `current` that disagrees with the pixels beside it",
        )
        assertTrue(json.contains("40"), json)
      }

      test("a seeded knob reaches the pixels and the declaration together") {
        ee.schimke.composeai.overrides.PreviewOverrideController.set(
          mapOf("sizeDp" to PreviewOverrideValue.IntValue(90)),
        )
        val (png, sidecar) = bake("seeded")

        // The seed bound as an argument — this is the whole path under test: a manifest-shaped knob
        // list plus a `namedOverrides` seed, with no `previewOverride*` call anywhere in the
        // fixture.
        val image = ByteArrayInputStream(png.readBytes()).use { ImageIO.read(it) }
        assertEquals(90, image.width, "the seed did not reach the parameter")

        val json = sidecar.readText()
        // The unseeded sibling still declares, and still reports its author default — a partial
        // seed
        // must not blank the knobs it did not name.
        assertTrue(json.contains(""""key":"dark""""), json)
        assertTrue(json.contains("90"), "the declaration did not follow the seed: $json")
      }

      test("a preview with no knobs writes no sidecar, exactly as before") {
        val (png, sidecar) = bake("plain", knobs = emptyList())
        assertTrue(png.isFile && png.length() > 0, "render wrote no PNG")
        assertTrue(
          !sidecar.exists(),
          "an unknobbed preview must not start emitting an empty override list",
        )
      }

      test("an enum knob is declared as a closed, exhaustive set of options") {
        val (_, sidecar) = bake("enum-unseeded", knobs = enumKnobs, function = "EnumKnobSticker")

        val json = sidecar.readText()
        assertTrue(json.contains(""""key":"size""""), json)
        // The whole reason the kind exists. Without these a viewer draws a text box, which shows
        // the
        // current value and hides every alternative — so `Large` would be reachable only by someone
        // who
        // had read the source, which is exactly the regression a `previewOverrideChoice` migration
        // would otherwise be.
        assertTrue(json.contains(""""options""""), "no options on the declaration: $json")
        assertTrue(
          json.contains(""""optionsExhaustive":true"""),
          "the picker is not exhaustive: $json",
        )
        for (constant in listOf("Small", "Medium", "Large")) {
          assertTrue(json.contains(constant), "option $constant missing: $json")
        }
      }

      test("an enum seed binds by constant name and reaches the pixels") {
        ee.schimke.composeai.overrides.PreviewOverrideController.set(
          mapOf("size" to PreviewOverrideValue.StringValue("Large")),
        )
        val (png, sidecar) = bake("enum-seeded", knobs = enumKnobs, function = "EnumKnobSticker")

        // The seed crosses the process boundary as the constant's NAME and becomes the constant
        // itself
        // at the invoke seam — the one conversion the format could not previously make.
        val image = ByteArrayInputStream(png.readBytes()).use { ImageIO.read(it) }
        assertEquals(120, image.width, "the enum seed did not reach the parameter")
        assertTrue(sidecar.readText().contains("Large"), "the declaration did not follow the seed")
      }

      test("a seed naming no constant of the enum falls back to the author default") {
        ee.schimke.composeai.overrides.PreviewOverrideController.set(
          mapOf("size" to PreviewOverrideValue.StringValue("Enormous")),
        )
        val (png, _) = bake("enum-bogus", knobs = enumKnobs, function = "EnumKnobSticker")

        // Dropped, not coerced and not fatal: a constant the enum does not have is what a stale
        // client
        // sends after a rename, and rendering the author default is the honest answer to it.
        val image = ByteArrayInputStream(png.readBytes()).use { ImageIO.read(it) }
        assertEquals(40, image.width, "a bogus enum seed must render the default")
      }

      test("an aliased enum knob offers and binds the kit's own spelling") {
        // The migration case. A catalog that has been seeding `iconSize=extra-large` has that
        // vocabulary written into every `@OverrideVariant` it has accumulated AND into the design
        // kit
        // its renders are compared against — and `extra-large` is not a legal Kotlin identifier, so
        // the
        // constant cannot simply be renamed to it. Both halves have to speak the declared text.
        ee.schimke.composeai.overrides.PreviewOverrideController.set(
          mapOf("size" to PreviewOverrideValue.StringValue("extra-large")),
        )
        val (png, sidecar) = bake("aliased", knobs = aliasedKnobs, function = "AliasedKnobSticker")

        val image = ByteArrayInputStream(png.readBytes()).use { ImageIO.read(it) }
        assertEquals(120, image.width, "the kit-spelled seed did not bind")

        val json = sidecar.readText()
        // The picker offers the declared text, not the constant names — so what a viewer sends is
        // what
        // an `@OverrideVariant` already carries, and the two cannot drift apart.
        for (spelling in listOf("default", "large", "extra-large")) {
          assertTrue(json.contains(spelling), "option $spelling missing: $json")
        }
        assertTrue(!json.contains("ExtraLarge"), "constant name leaked into the options: $json")
      }

      test("an aliased enum default is reported in the declared vocabulary") {
        val (_, sidecar) =
          bake("aliased-default", knobs = aliasedKnobs, function = "AliasedKnobSticker")

        // `Default` is the constant; `default` is what it answers to. A viewer showing the former
        // as
        // the default of a picker offering the latter would offer a "reset" the knob then rejects.
        val json = sidecar.readText()
        assertTrue(
          json.contains(""""default""""),
          "the default is not in the declared vocabulary: $json",
        )
      }
    }
}

private val fixtureClass = "ee.schimke.composeai.renderer.KnobRenderTestFixturesKt"

/** [KnobSticker]'s knobs, exactly as `previews.json` records them — defaults included. */
private val stickerKnobs =
  listOf(
    PreviewKnobSpec("sizeDp", 0, "INT", "40"),
    PreviewKnobSpec("dark", 1, "BOOLEAN", "false"),
  )

/** [EnumKnobSticker]'s one knob, as `previews.json` records a closed set. */
private val enumKnobs =
  listOf(PreviewKnobSpec("size", 0, "ENUM", "Small", listOf("Small", "Medium", "Large")))

/** [AliasedKnobSticker]'s knob: options are the DECLARED texts, which is what discovery emits. */
private val aliasedKnobs =
  listOf(PreviewKnobSpec("size", 0, "ENUM", "default", listOf("default", "large", "extra-large")))
