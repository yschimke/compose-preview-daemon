package ee.schimke.composeai.daemon

import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.GenericFontFamily
import androidx.compose.ui.unit.Density
import ee.schimke.composeai.data.fonts.SystemFontFamilies
import kotlin.math.roundToInt

/**
 * The family name of a downloadable Google-Fonts face (e.g. `"Orbitron"`), or null for any other
 * font. A `GoogleFontImpl` (`androidx.compose.ui.text.googlefonts`, the `Font(GoogleFont(name), …)`
 * result) is an `AndroidFont` that carries its family name in `getName()` but exposes neither the
 * `identity` (a desktop file path) nor the `resId` (an Android resource) that the other `Font`
 * subtypes do — so without this a branded downloadable face labels as null and the
 * `compose/figma-svg` export collapses it to the Roboto default (the `<text>` names Roboto and
 * `?mode=web` `@import`s Roboto instead of the branded family).
 *
 * Everything here is reflective, so this platform-agnostic module needs no compile dep on the
 * google-fonts artifact and the branch stays unit-testable with a stand-in. The name is read by
 * three routes in descending robustness — declared field, getter, `toString()` — because gating on
 * `getMethods()` alone proved too fragile: across a whole meshcore `:app` render, 846 text nodes
 * captured only generic families and never a single `FontListFontFamily` name, while the font
 * recorder (which reads declared fields) resolved the same faces to `Orbitron` in the same render.
 */
internal fun googleFontFamilyName(font: Any): String? {
  if (!looksLikeGoogleFont(font)) return null
  // The declared field first, deliberately: it is the only route that survives a `getMethods()`
  // that can't resolve every signature on the class. `FontResolverRecorder` reads fields for the
  // same reason and recovers the name from the very renders where this function used to return
  // null — `fonts-used.json` says `Font(GoogleFont("Orbitron", …))` for a preview whose
  // `compose-figma.svg` said Roboto.
  declaredString(font, "name")?.let {
    return it
  }
  reflectedString(font, "getName")?.let {
    return it
  }
  // Last resort: every Compose `Font` names its family in `toString()`, which needs no member
  // lookup at all.
  return googleFontNameFromIdentity(runCatching { font.toString() }.getOrDefault(""))
}

/**
 * Whether [font] is a downloadable Google-Fonts face.
 *
 * Three independent signals, because no single one holds everywhere: the class name, the
 * `toFontRequest()` shape unique to `GoogleFontImpl` (the original check — kept, but no longer the
 * sole gate, since enumerating methods resolves every signature's types and can fail on a classpath
 * where `androidx.core.provider.FontRequest` is absent), and the `GoogleFont("…")` marker in
 * `toString()`. Any one is enough; failing all three means this isn't a downloadable face.
 */
private fun looksLikeGoogleFont(font: Any): Boolean {
  // The exact class, not a substring: a nested/anonymous class merely *enclosed* by something
  // Google-Font-ish carries that name too, and would be mislabelled.
  if (font.javaClass.simpleName == "GoogleFontImpl") return true
  val byToString = runCatching { GOOGLE_FONT_IDENTITY.containsMatchIn(font.toString()) }
  if (byToString.getOrDefault(false)) return true
  return runCatching {
      font.javaClass.methods.any { it.name == "toFontRequest" && it.parameterCount == 0 }
    }
    .getOrDefault(false)
}

/** A non-blank `String` from [font]'s declared field [name], or null. */
private fun declaredString(font: Any, name: String): String? = runCatching {
  font.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(font) as? String
}
  .getOrNull()
  ?.takeIf { it.isNotBlank() }

/** A non-blank `String` from [font]'s zero-arg method [name], or null. */
private fun reflectedString(font: Any, name: String): String? = runCatching {
  font.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }?.invoke(font)
    as? String
}
  .getOrNull()
  ?.takeIf { it.isNotBlank() }

private val GOOGLE_FONT_IDENTITY = Regex("""GoogleFont\("([^"]+)"""")

private val DEVICE_FONT_FAMILY_NAME = Regex("""familyName="([^"]+)"""")

/**
 * The **system-font family** a `Font(DeviceFontFamilyName("roboto-flex"))` face names, as its
 * canonical display name (`"Roboto Flex"`), or null for any other kind of [font].
 *
 * This is the third way a Compose `Font` can identify its face, and the only one with no getter at
 * all: Compose's `DeviceFontFamilyNameFont` is a private class that exposes neither a resource id
 * (`getResId`, the `ResourceFont` route) nor a font-file identity (`getIdentity`, the desktop
 * route) — it holds a private `familyName` and prints it in `toString()`. Without this, every text
 * node in a family declared that way reported **no typeface at all**: `fontFamilyLabel` fell
 * through to null, and the inspector's typography layer drew a style line with the size and weight
 * but nothing naming the face (issue #4327). That is not a rare shape — it is how Wear Compose
 * Material 3's own type ramp declares Roboto Flex, so it covered every Wear preview's text.
 *
 * The declared field is read first and `toString()` is the fallback, mirroring
 * [googleFontFamilyName]: a `getMethods()`/`getDeclaredField` lookup can fail on an obfuscated or
 * repackaged Compose, while the printed form has held steady.
 *
 * The slug is reported through [SystemFontFamilies], which is the same table the renderer seeds the
 * system font map from — so the face the render actually drew and the face the inspector names are
 * the same name, not `Roboto Flex` beside `roboto-flex`. An unmapped slug passes through as itself
 * rather than being guessed at.
 */
internal fun deviceFontFamilyName(font: Any): String? {
  val declared = declaredString(font, "familyName")
  if (declared != null) return SystemFontFamilies.label(declared)
  val printed = runCatching { font.toString() }.getOrDefault("")
  val name =
    DEVICE_FONT_FAMILY_NAME.find(printed)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
  return name?.let(SystemFontFamilies::label)
}

/**
 * The GoogleFont display name embedded in a desktop face's `identity` — a vendored downloadable
 * face is built as `Font(identity = "Font(GoogleFont(\"Orbitron\", …), …)", data = …)`, so on the
 * desktop (Skiko) render `getIdentity()` returns that whole string. Regex the display name back out
 * so the `compose/figma-svg` `<text>` names `Orbitron` (and `?mode=web` `@import`s it) rather than
 * the raw `Font(GoogleFont("Orbitron", …))` blob — the desktop counterpart to
 * [googleFontFamilyName]'s Android `getName()`. Null for any other identity (a plain file path
 * passes through untouched).
 */
internal fun googleFontNameFromIdentity(identity: String): String? =
  GOOGLE_FONT_IDENTITY.find(identity)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

/**
 * The weight from [available] that the CSS / Compose font-matching algorithm resolves a [target]
 * weight to (issue #1934): an exact match if present, otherwise the nearest available weight by the
 * CSS rule — for `[400, 500]` prefer weights in `[target, 500]` ascending, then lighter descending,
 * then heavier ascending; below 400 prefer lighter then heavier; above 500 prefer heavier then
 * lighter. Returns null only for an empty list. Extracted (and `internal`) so the rule can be unit
 * tested without constructing real `Font` instances.
 */
internal fun chooseWeight(available: List<Int>, target: Int): Int? {
  if (available.isEmpty()) return null
  if (target in available) return target
  val lighter = available.filter { it < target }.maxOrNull()
  val heavier = available.filter { it > target }.minOrNull()
  return when {
    target < 400 -> lighter ?: heavier
    target > 500 -> heavier ?: lighter
    else -> available.filter { it in target..500 }.minOrNull() ?: lighter ?: heavier
  }
}

/**
 * The family name for the compact `TextStyle` projection retained on a text layout modifier, or
 * null when the style names no face.
 *
 * `FontFamily.Default` is the one family whose `toString()` is a *sentinel* — the literal
 * `"FontFamily.Default"` — rather than a name anything can resolve: writing it into
 * `layoutTextFontFamily` made the `compose/figma-svg` export emit `font-family="FontFamily.Default,
 * sans-serif"` (saved only by the appended generic) and sent the font-embedding path hunting for a
 * face called `Font Family.Default` (issue #3209). The default family states no more than an
 * inherited one, so it reports as unstated. A `GenericFontFamily` (`FontFamily.SansSerif` …)
 * reports the CSS-ish `name` the export classifies on — the same value the `TextLayoutResult`
 * path's `fontFamilyLabel` reports — rather than whatever its `toString()` happens to spell, so the
 * two capture paths can't disagree about the same style.
 */
internal fun layoutTextFontFamilyLabel(
  family: FontFamily?,
  weight: FontWeight? = null,
  style: FontStyle? = null,
): String? = LayoutTextFontLabels.fontFamilyLabel(family, weight, style)

/**
 * How a text style's font is labelled: the resolved face's identity, its variation axes, its style
 * name. Shared by the layout walk and the daemon's `compose/semantics` producer, so the two capture
 * paths cannot disagree about the same style.
 */
@InternalLayoutInspectorApi
object LayoutTextFontLabels {
  /**
   * Resolved typeface identity for the [family] drawn at [weight]/[style] (issue #1934). A
   * [GenericFontFamily] reports its declared name (`"sans-serif"`, `"monospace"`); a
   * [FontListFontFamily] — which carries no family display name — reports the resolved face's
   * stable [identity][fontIdentity] (the matched [Font]'s `identity` / `res/font/<id>` /
   * [device family name][deviceFontFamilyName]), the only stable per-face handle Compose exposes.
   * Null when the range inherits its family (no explicit `fontFamily`).
   */
  fun fontFamilyLabel(
    family: FontFamily?,
    weight: FontWeight?,
    style: FontStyle?,
  ): String? =
    when {
      family == null -> null
      // `FontFamily.Default` names no face — its `toString()` is the literal "FontFamily.Default",
      // a sentinel that resolves nowhere. Reporting it made the figma-svg export emit
      // `font-family="FontFamily.Default, sans-serif"` and sent the font embedder looking for a
      // face called "Font Family.Default" (issue #3209). It carries exactly as much information as
      // an inherited (null) family, so report it the same way: unstated.
      family == FontFamily.Default -> null
      family is GenericFontFamily -> family.name.takeIf { it.isNotBlank() }
      family is FontListFontFamily -> matchingFont(family, weight, style)?.let(::fontIdentity)
      else -> family.toString().takeIf { it.isNotBlank() }
    }

  fun fontStyleName(style: FontStyle?): String? =
    when (style) {
      null -> null
      FontStyle.Italic -> "italic"
      else -> "normal"
    }

  /**
   * The variable-font axes actually applied to the face [family] resolves to at [weight]/[style]
   * (issue #1934), formatted as `"<axis> <value>"` pairs sorted by axis tag, e.g. `"opsz 18.0, wght
   * 700.0"`. Only a [FontListFontFamily] carries per-[Font] variation settings; the matched font's
   * `getVariationSettings()` is read reflectively (it lives on the platform `Font` subtypes, not
   * the `Font` interface) so this module stays platform-agnostic. [density] resolves the few axes
   * whose value is density-dependent. Null when the face declares no axes (the common non-variable
   * case).
   */
  fun fontVariationLabel(
    family: FontFamily?,
    weight: FontWeight?,
    style: FontStyle?,
    density: Float,
  ): String? {
    val fontList = family as? FontListFontFamily ?: return null
    val font = matchingFont(fontList, weight, style) ?: return null
    val settings =
      runCatching {
        font.javaClass.methods
          .firstOrNull { it.name == "getVariationSettings" && it.parameterCount == 0 }
          ?.invoke(font) as? FontVariation.Settings
      }
        .getOrNull() ?: return null
    val resolveDensity = Density(density)
    return settings.settings
      .mapNotNull { setting ->
        runCatching { "${setting.axisName} ${roundAxis(setting.toVariationValue(resolveDensity))}" }
          .getOrNull()
      }
      .distinct()
      .sorted()
      .joinToString(", ")
      .takeIf { it.isNotBlank() }
  }

  /** Round a variable-font axis value to 2 decimals so it reads cleanly (`700.0`, not `699.99`). */
  private fun roundAxis(value: Float): Float = (value * 100f).roundToInt() / 100f

  /**
   * The [Font] in [family] that matches the requested [weight]/[style], so the family label and
   * variation axes describe the face Compose actually resolves — not an arbitrary entry. Mirrors
   * the font resolver: prefer faces whose style (italic/normal) matches, then pick the nearest
   * available weight by the CSS font-matching rule ([chooseWeight]) rather than declaration order,
   * so a family shipping e.g. weights 300/700 resolves a requested 600 to 700 (as Compose does)
   * instead of the first face. `Font.style` is a name-mangled value-class getter, so it is read
   * reflectively.
   */
  private fun matchingFont(
    family: FontListFontFamily,
    weight: FontWeight?,
    style: FontStyle?,
  ): Font? {
    val fonts = family.fonts
    if (fonts.isEmpty()) return null
    val targetWeight = weight?.weight ?: FontWeight.Normal.weight
    val italic = style == FontStyle.Italic
    val candidates = fonts.filter { it.isItalic() == italic }.ifEmpty { fonts }
    val chosenWeight = chooseWeight(candidates.map { it.weight.weight }, targetWeight)
    return candidates.firstOrNull { it.weight.weight == chosenWeight } ?: candidates.firstOrNull()
  }

  /**
   * Whether this face is the italic one, read reflectively because `Font.style` is a value-class
   * getter whose JVM name carries a signature hash (`getStyle-_-LCdwA`). Compiling a direct call
   * would pin that hash, and the daemon runs against the *consumer's* compose-ui, so the tolerance
   * is the point.
   *
   * Matched on the decoration rather than on a bare prefix. `getStyle` is a prefix of any longer
   * `getStyleXxx` a future `Font` subtype might declare, and `Class.getMethods()` returns its
   * elements in no specified order, so a prefix match would pick between them per run — silently,
   * since a non-`Int` return just reads as "not italic" and mis-selects the face whose family and
   * variation axes get reported. That is the defect `RemoteCatalogValues` shipped with, where
   * `getPrimary` matched `getPrimaryDim`; nothing collides here today, and this keeps it that way.
   * `-` (inline-class mangling) and `$` (an `internal` member's module suffix) are the only things
   * that may follow, since neither can occur in a Kotlin property name.
   */
  private fun Font.isItalic(): Boolean =
    runCatching {
      javaClass.methods
        .filter { it.parameterCount == 0 && isStyleGetter(it.name) }
        .minByOrNull { it.name }
        ?.invoke(this) as? Int
    }
      .getOrNull() == 1

  private fun isStyleGetter(methodName: String): Boolean =
    methodName == "getStyle" ||
      (methodName.length > "getStyle".length &&
        methodName.startsWith("getStyle") &&
        methodName["getStyle".length].let { it == '-' || it == '$' })

  /**
   * Stable identity for a resolved [Font]: a downloadable face's Google-Fonts name, then the
   * [system family][deviceFontFamilyName] a `DeviceFontFamilyName` face names, then the platform
   * font's `identity` (a file path / declared name on desktop), then the [file][fileFontPath] an
   * Android file-backed face was built from, falling back to `res/font/<id>` for an Android
   * `ResourceFont`. Every one of those getters lives on a platform-specific subtype (and the
   * device-family one on a *private* class), so they are read reflectively. Null when none
   * resolves.
   */
  private fun fontIdentity(font: Font): String? =
    googleFontFamilyName(font)
      ?: deviceFontFamilyName(font)
      ?: runCatching {
        font.javaClass.methods
          .firstOrNull { it.name == "getIdentity" && it.parameterCount == 0 }
          ?.invoke(font) as? String
      }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
      // A vendored desktop GoogleFont face carries the `Font(GoogleFont("X", …))` label as its
      // identity; surface the clean display name so the figma-svg names the family, not the blob.
      ?.let { googleFontNameFromIdentity(it) ?: it }
      ?: fileFontPath(font)
      ?: runCatching {
        font.javaClass.methods
          .firstOrNull { it.name == "getResId" && it.parameterCount == 0 }
          ?.invoke(font) as? Int
      }
        .getOrNull()
        ?.let { "res/font/$it" }

  /**
   * The absolute path of the font file an Android **file-backed** face was built from (`Font(File,
   * …)` → `AndroidFileFont`), or null for any other face.
   *
   * `identity` above is a *desktop* concept: `AndroidFileFont` declares `getFile()` and
   * `getCacheKey()` and nothing else, so every branch before this one misses and a file-backed face
   * reached the capture with **no family at all**. That is not a cosmetic gap. The embedded Remote
   * Compose player resolves a `google:` family straight to a cached file whenever the render was
   * given a font cache (`GoogleFontFamilies` in `rc-embedded-player`, which is the only path that
   * can apply variation axes), so on that lane every text run lost its family, the export fell
   * through to `FigmaLayeredSvg.embedFamily(null, …)` and named the default `Roboto` — while the
   * render's own recorder published the real family off the same bytes. `FigmaSvgRenderedFonts`
   * then compared `Roboto Flex` against `Roboto`, correctly concluded a face had been lost, and
   * boxed every text run in the document as `ComposeAI Missing Font` — which is what put the whole
   * of `remote-m3`'s published comparison wall in tofu.
   *
   * A **path** rather than a name, matching what desktop's `identity` already yields for a
   * file-backed face and what [FigmaResourceFonts] documents as this face's captured identity: the
   * export resolves it through `ComposeFigmaSvgDataProducer.fontFilePath`, embeds those exact
   * bytes, and names the `@font-face` from the file's own typographic family via
   * [FigmaResourceFonts.familyName] — the same function `FontResolverRecorder` names it by. Both
   * sides therefore derive the family from one set of bytes through one parser, which is what keeps
   * the audit from disagreeing with itself (the shape issue #4935 settled for the recorder half).
   *
   * Existence is checked here rather than at the export: a face whose cache entry has since been
   * swept is better reported as unstated (the export names a generic and the audit fires) than as a
   * path that resolves to nothing.
   */
  private fun fileFontPath(font: Font): String? = runCatching {
    font.javaClass.methods
      .firstOrNull { it.name == "getFile" && it.parameterCount == 0 }
      ?.invoke(font) as? java.io.File
  }
    .getOrNull()
    ?.takeIf { runCatching { it.isFile }.getOrDefault(false) }
    ?.absolutePath
}

typealias ComposeSemanticsPayload =
  ee.schimke.composeai.data.layoutinspector.ComposeSemanticsPayload

typealias ComposeSemanticsNode = ee.schimke.composeai.data.layoutinspector.ComposeSemanticsNode

typealias ComposeSemanticsTokens = ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTokens

typealias ComposeSemanticsTypography =
  ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTypography

typealias ComposeSemanticsTextColor =
  ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTextColor

typealias ComposeSemanticsTextOverflow =
  ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTextOverflow

typealias ComposeSemanticsTextLine =
  ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTextLine

typealias ComposeSemanticsTextSpan =
  ee.schimke.composeai.data.layoutinspector.ComposeSemanticsTextSpan

typealias ComposeSemanticsInsets = ee.schimke.composeai.data.layoutinspector.ComposeSemanticsInsets

typealias LayoutInspectorPayload = ee.schimke.composeai.data.layoutinspector.LayoutInspectorPayload

typealias LayoutInspectorNode = ee.schimke.composeai.data.layoutinspector.LayoutInspectorNode

typealias LayoutInspectorBounds = ee.schimke.composeai.data.layoutinspector.LayoutInspectorBounds

typealias LayoutInspectorSize = ee.schimke.composeai.data.layoutinspector.LayoutInspectorSize

typealias LayoutInspectorConstraints =
  ee.schimke.composeai.data.layoutinspector.LayoutInspectorConstraints

typealias LayoutInspectorModifier =
  ee.schimke.composeai.data.layoutinspector.LayoutInspectorModifier

typealias LayoutInspectorPlaceholder =
  ee.schimke.composeai.data.layoutinspector.LayoutInspectorPlaceholder
