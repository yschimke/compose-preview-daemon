package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.render.extensions.PreviewWrapperSubstitutionProvider
import ee.schimke.composeai.data.render.extensions.isStructuralPreviewWrapper
import ee.schimke.composeai.data.render.extensions.loadPreviewWrapperClass
import java.util.ServiceLoader
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Pins the wrapper-substitution contract that lets preview authors keep their existing
 * `@PreviewWrapper(RemotePreviewWrapper::class)` annotation untouched when the connector is on the
 * classpath. Covers the provider's matching logic, the META-INF service registration, and the
 * renderer-facing [loadPreviewWrapperClass] helper that both `:renderer-android` and
 * `:renderer-desktop` call from their `resolveWrapper`s.
 */
val RemoteComposeWrapperSubstitutionTest by testSuite {
  test("substitutes upstream RemotePreviewWrapper for the override-aware wrapper") {
    val provider = RemoteComposeWrapperSubstitution()
    val substitute =
      provider.substituteFor("androidx.compose.remote.tooling.preview.RemotePreviewWrapper")
    assertNotNull(substitute, "connector must substitute upstream wrapper")
    assertSame(RemoteOverridablePreviewWrapper::class.java, substitute)
  }

  test("leaves unrelated wrapper FQNs alone") {
    val provider = RemoteComposeWrapperSubstitution()
    assertNull(provider.substituteFor("com.example.MyOwnWrapper"))
    assertNull(provider.substituteFor("androidx.compose.ui.tooling.preview.OtherWrapper"))
  }

  test("service file registers the provider on the classpath") {
    val providers = ServiceLoader.load(PreviewWrapperSubstitutionProvider::class.java).toList()
    assertTrue(
      providers.any { it is RemoteComposeWrapperSubstitution },
      "META-INF/services must list RemoteComposeWrapperSubstitution; found $providers",
    )
  }

  test("loadPreviewWrapperClass routes the upstream FQN through the connector substitute") {
    val resolved =
      loadPreviewWrapperClass("androidx.compose.remote.tooling.preview.RemotePreviewWrapper")
    assertSame(RemoteOverridablePreviewWrapper::class.java, resolved)
  }

  test("loadPreviewWrapperClass falls back to Class-forName for unsubstituted FQNs") {
    // `String` is a stand-in — any always-loadable class works as the "fall through" probe.
    val resolved = loadPreviewWrapperClass("java.lang.String")
    assertEquals(String::class.java, resolved)
  }

  /**
   * Every RemoteCompose wrapper must read as **structural**, so the serve viewer's declared-theme
   * selector (and the theme optimiser that pre-renders every preview under every theme) nests a
   * theme around the wrapper instead of replacing it. Replacing it drops the capture the body needs
   * and the render dies with `IllegalStateException: Invalid applier` — the whole `meshcore-mobile`
   * widget set did exactly that.
   *
   * Both the connector's own wrappers and the upstream FQN are asserted: the check runs against the
   * wrapper the preview *declared*, which is the upstream one, before substitution swaps it.
   */
  test("remote compose wrappers are structural") {
    val provider = RemoteComposeWrapperSubstitution()
    assertTrue(
      provider.isStructural("androidx.compose.remote.tooling.preview.RemotePreviewWrapper"),
    )
    assertTrue(provider.isStructural(RemoteOverridablePreviewWrapper::class.java.name))
    assertTrue(provider.isStructural(RemoteEmbeddedPreviewWrapper::class.java.name))
    assertFalse(provider.isStructural("com.example.AppLightThemeProvider"))
  }

  test("isStructuralPreviewWrapper sees the connector's declaration through the SPI") {
    assertTrue(isStructuralPreviewWrapper(RemoteOverridablePreviewWrapper::class.java.name))
    assertFalse(isStructuralPreviewWrapper("com.example.AppLightThemeProvider"))
  }
}
