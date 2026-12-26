package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.render.PreviewContext
import kotlin.test.assertEquals
import kotlin.test.assertNull

val DeviceBackgroundThemeCaptureTest by testSuite {
  test("reads background from preview context theme payload") {
    val colors = mapOf("background" to "#FFFFFFFF")
    val context = themeContext(colors)

    val result = DeviceBackgroundThemeCapture.from(context)?.background()

    assertEquals("#FFFFFFFF", result?.color)
    assertEquals("material3.background", result?.source)
  }

  test("returns null for unknown payload shape") {
    val context =
      PreviewContext.Builder(
          previewId = "preview",
          backend = null,
          renderMode = null,
          outputBaseName = null,
        )
        .putInspectionValue("compose.material3.themePayload", Any())
        .build()

    assertNull(DeviceBackgroundThemeCapture.from(context))
  }
}

@Suppress("unused")
private class ThemePayloadLike(private val resolvedTokens: ResolvedTokensLike) {
  fun getResolvedTokens(): ResolvedTokensLike = resolvedTokens
}

@Suppress("unused")
private class ResolvedTokensLike(private val colorScheme: Map<String, String>) {
  fun getColorScheme(): Map<String, String> = colorScheme
}

private fun themeContext(colors: Map<String, String>): PreviewContext =
  PreviewContext.Builder(
      previewId = "preview",
      backend = null,
      renderMode = null,
      outputBaseName = null,
    )
    .putInspectionValue(
      "compose.material3.themePayload",
      ThemePayloadLike(ResolvedTokensLike(colors)),
    )
    .build()
