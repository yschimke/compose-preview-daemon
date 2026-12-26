package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Unit coverage for the `localeTag` → JVM-default-`Locale` half of the render locale override (the
 * companion helpers on [RenderEngine]). These need no Skiko/`ImageComposeScene` render, so they run
 * without native graphics libs.
 *
 * The load-bearing assertion is [overrideJvmDefaultLocaleReachesComposeUiTextLocale]: CMP string
 * resources resolve their locale through `rememberResourceEnvironment()` →
 * `androidx.compose.ui.text.intl.Locale.current`, which on Skiko/desktop reads the JVM default
 * `Locale`. Proving `overrideJvmDefaultLocale(...)` moves *that* API is what proves a
 * `@Preview(locale = …)` override now reaches `stringResource(...)` — the pixel-level end-to-end is
 * [OverrideIntegrationTest.localeTagOverrideReachesComposeResourceLocale].
 */
val RenderEngineLocaleTest by testSuite {
  test("effective locale tag passes through real tags and folds pseudolocales") {
    assertEquals("de", RenderEngine.effectiveLocaleTag("de"))
    assertEquals("ar", RenderEngine.effectiveLocaleTag("ar"))
    // Pseudolocales fold to their base — `LocaleList("en-XA")` / `Locale.forLanguageTag("en-XA")`
    // would otherwise throw or degrade depending on the JVM's ICU build. Both fold to `en`: the
    // accent (`en-XA`) and bidi (`ar-XB`) pseudolocales both wrap English copy — `ar-XB`'s RTL is a
    // layout flip (`Pseudolocale.BIDI.isRtl`), not real Arabic text (see `Pseudolocale`).
    assertEquals("en", RenderEngine.effectiveLocaleTag("en-XA"))
    assertEquals("en", RenderEngine.effectiveLocaleTag("ar-XB"))
    // No override → nothing to apply.
    assertNull(RenderEngine.effectiveLocaleTag(null))
    assertNull(RenderEngine.effectiveLocaleTag(""))
    assertNull(RenderEngine.effectiveLocaleTag("   "))
  }

  /**
   * The other edge of the pseudolocale string cache (#4371, and the #4384 / #4385 reviews). CMP's
   * process-wide `stringItemsCache` stores whatever the *first* reader returned for a key, so after
   * a pseudo composition it holds accented / bidi text; anything composing afterwards would be
   * served that text for a locale it never asked for, its own reader never consulted. The
   * around-composable only clears on entry, so the exit is the renderer's to close — and it closes
   * it while the locale gate is still held exclusively, so nothing else can be composing when it
   * happens.
   *
   * Asserts *which scopes clear* rather than the reflective clear itself, which has its own
   * coverage in `PseudolocaleResourceCacheTest`.
   */
  test("a pseudolocale scope clears the string cache on its way out") {
    val before = RenderEngine.pseudolocaleCacheClears

    // Both pseudolocales clean up after themselves…
    RenderEngine.enterPreviewLocale("en-XA").close()
    assertEquals(
      before + 1,
      RenderEngine.pseudolocaleCacheClears,
      "an accent scope must drop its transformed string items before releasing the gate",
    )
    RenderEngine.enterPreviewLocale("ar-XB").close()
    assertEquals(before + 2, RenderEngine.pseudolocaleCacheClears)

    // …and nothing else touches the shared cache: an ordinary render keeps it warm, and so does a
    // real locale, whose cached strings are the truthful contents for that locale.
    RenderEngine.enterPreviewLocale(null).close()
    RenderEngine.enterPreviewLocale("de").close()
    assertEquals(
      before + 2,
      RenderEngine.pseudolocaleCacheClears,
      "only a pseudolocale scope may clear the shared cache",
    )
  }

  /**
   * The property that makes the flagless design correct where three flag-based ones raced: the
   * clear lands on `close`, i.e. before the gate is released, so the next scope — whatever thread
   * it belongs to — cannot observe transformed items.
   */
  test("the clear lands on close not lazily afterwards") {
    val scope = RenderEngine.enterPreviewLocale("en-XA")
    val duringScope = RenderEngine.pseudolocaleCacheClears
    scope.close()
    assertEquals(duringScope + 1, RenderEngine.pseudolocaleCacheClears)
    RenderEngine.enterPreviewLocale(null).close()
    assertEquals(
      duringScope + 1,
      RenderEngine.pseudolocaleCacheClears,
      "a scope entered afterwards has nothing of its own to clean up",
    )
  }

  /**
   * A held pseudolocale scene keeps composing between one-shot renders (#4384 review), on its own
   * executor. The flag-based designs had to describe that scene from the outside and kept losing
   * the race; clearing on scope exit makes it a non-question — every frame the session composes
   * cleans up after itself, under the gate, before anything else can enter.
   */
  test("every held pseudolocale frame cleans up after itself") {
    val before = RenderEngine.pseudolocaleCacheClears
    // Frames of an open `en-XA` session with an ordinary render interleaved — the sequence that
    // used to leave the cache dirty under a flag that read false.
    RenderEngine.enterPreviewLocale("en-XA").close()
    RenderEngine.enterPreviewLocale(null).close()
    RenderEngine.enterPreviewLocale("en-XA").close()
    RenderEngine.enterPreviewLocale("en-XA").close()
    assertEquals(
      before + 3,
      RenderEngine.pseudolocaleCacheClears,
      "each pseudolocale frame clears; the ordinary render in between has nothing to do",
    )
  }

  test("override and restore round trips the jvm default locale") {
    val original = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("en-US"))
      val marker = Locale.getDefault()

      val previous = RenderEngine.overrideJvmDefaultLocale("de")
      assertSame(
        marker,
        previous,
        "override should return the prior default so tearDown can restore it",
      )
      assertEquals("de", Locale.getDefault().language)

      RenderEngine.restoreJvmDefaultLocale(previous)
      assertSame(marker, Locale.getDefault(), "restore should put the prior default back")
    } finally {
      Locale.setDefault(original)
    }
  }

  test("override is a no op without a tag") {
    val original = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("en-US"))
      val marker = Locale.getDefault()
      // No effective tag → no switch, nothing to restore.
      assertNull(RenderEngine.overrideJvmDefaultLocale(null))
      assertSame(marker, Locale.getDefault())
      // Restoring a null previous must not touch the default either.
      RenderEngine.restoreJvmDefaultLocale(null)
      assertSame(marker, Locale.getDefault())
    } finally {
      Locale.setDefault(original)
    }
  }

  /**
   * The crux: `overrideJvmDefaultLocale` must move `androidx.compose.ui.text.intl.Locale.current` —
   * the exact locale CMP `stringResource(...)` resolves against on desktop. Reading it needs no
   * render, so this proves the mechanism cheaply.
   */
  test("override jvm default locale reaches compose ui text locale") {
    val original = Locale.getDefault()
    try {
      val previous = RenderEngine.overrideJvmDefaultLocale("de")
      assertEquals(
        "de",
        androidx.compose.ui.text.intl.Locale.current.language,
        "the JVM default switch must reach androidx.compose.ui.text.intl.Locale.current, the " +
          "locale CMP string resources read on desktop",
      )
      RenderEngine.restoreJvmDefaultLocale(previous)
    } finally {
      Locale.setDefault(original)
    }
  }

  // --- The process-wide gate (issue #3721). The concurrency behaviour it exists for is asserted
  // against real held sessions in `DesktopInteractiveSessionTest`; these pin the contract of the
  // helper itself, which needs no Skiko.
  test("with preview locale applies and restores around the block") {
    val original = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("en-US"))
      val marker = Locale.getDefault()
      val seen = RenderEngine.withPreviewLocale("de") { Locale.getDefault().language }
      assertEquals("de", seen, "the block must run under the override")
      assertSame(marker, Locale.getDefault(), "and the previous default must be back afterwards")
    } finally {
      Locale.setDefault(original)
    }
  }

  test("with preview locale restores when the block throws") {
    val original = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("en-US"))
      val marker = Locale.getDefault()
      try {
        RenderEngine.withPreviewLocale<Unit>("de") { error("boom") }
      } catch (_: IllegalStateException) {}
      assertSame(
        marker,
        Locale.getDefault(),
        "a throwing render must not leave the daemon's default locale moved",
      )
    } finally {
      Locale.setDefault(original)
    }
  }

  /**
   * `renderOnce` nests `driveStaticScrollToEnd` inside itself, and both go through the gate — so
   * same-mode nesting has to be reentrant on both sides or a localized scrolling capture deadlocks
   * against itself.
   */
  test("with preview locale nests in either mode") {
    val original = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("en-US"))
      val nestedWrite =
        RenderEngine.withPreviewLocale("de") {
          RenderEngine.withPreviewLocale("de") { Locale.getDefault().language }
        }
      assertEquals("de", nestedWrite)
      assertEquals(
        "en",
        RenderEngine.withPreviewLocale(null) {
          RenderEngine.withPreviewLocale(null) { Locale.getDefault().language }
        },
      )
      // Restoration unwinds to the outer scope's locale, not to whatever the inner one captured.
      assertEquals("en-US", Locale.getDefault().toLanguageTag())
    } finally {
      Locale.setDefault(original)
    }
  }

  /**
   * A read→write upgrade is the one nesting `ReentrantReadWriteLock` cannot serve: it blocks
   * forever rather than failing. It can't happen while one `SceneState` means one locale for a
   * whole render, but a future caller that breaks that invariant must get a diagnosable exception
   * instead of a hung daemon.
   */
  test("with preview locale refuses a read to write upgrade") {
    val original = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("en-US"))
      val failure =
        try {
          RenderEngine.withPreviewLocale(null) {
            RenderEngine.withPreviewLocale("de") { "should not reach here" }
          }
          null
        } catch (e: IllegalStateException) {
          e
        }
      assertNotNull(failure, "a localized render nested inside an unlocalized one must fail loudly")
      assertTrue(
        failure?.message?.contains("upgrade") == true,
        "the message should name the upgrade; got \"${failure?.message}\"",
      )
    } finally {
      Locale.setDefault(original)
    }
  }
}
