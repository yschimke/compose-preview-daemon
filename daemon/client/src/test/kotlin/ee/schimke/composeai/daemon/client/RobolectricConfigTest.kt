package ee.schimke.composeai.daemon.client

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory

val RobolectricConfigTest by testSuite {
  testFixture {
    object {
      val temp: File = createTempDirectory().toFile()
    }
  }
    .closeWith { temp.deleteRecursively() }
    .asContextForEach {
      /**
       * Robolectric merges a parent package's `robolectric.properties` into a child's. The app-tour
       * lane must therefore be a *sibling* of the renderer package: nested under it, it would
       * inherit the stub `application=` line — the one line an Activity preview must not have.
       */
      test("the app tour package is a sibling of the renderer package") {
        assertThat(RobolectricConfig.APP_TOUR_PACKAGE)
          .doesNotContain("${RobolectricConfig.RENDERER_PACKAGE}.")
        assertThat(RobolectricConfig.APP_TOUR_PACKAGE.substringBeforeLast('.'))
          .isEqualTo(RobolectricConfig.RENDERER_PACKAGE.substringBeforeLast('.'))
      }

      test("the composable lane pins the stub application and the app tour lane does not") {
        val config = RobolectricConfig(sdkLevel = 35)
        assertThat(config.composableLaneBody()).contains("application=android.app.Application")
        assertThat(config.appTourLaneBody()).doesNotContain("application=")
        // Everything else is identical, so the lanes cannot drift on graphics or shadows.
        assertThat(config.appTourLaneBody())
          .isEqualTo(
            config
              .composableLaneBody()
              .lines()
              .filterNot { it.startsWith("application=") }
              .joinToString("\n"),
          )
      }

      test("a preview safe application can be opted into") {
        assertThat(
            RobolectricConfig(sdkLevel = 35, useConsumerApplication = true).composableLaneBody(),
          )
          .doesNotContain("application=")
      }

      test("writeTo lays both files out on the package paths robolectric looks at") {
        val root = temp.resolve("config").apply { mkdirs() }
        assertThat(RobolectricConfig(sdkLevel = 33).writeTo(root)).isEqualTo(root)

        val composable =
          File(root, "${RobolectricConfig.RENDERER_PACKAGE_PATH}/${RobolectricConfig.FILE_NAME}")
        val appTour =
          File(root, "${RobolectricConfig.APP_TOUR_PACKAGE_PATH}/${RobolectricConfig.FILE_NAME}")
        assertThat(composable.isFile).isTrue()
        assertThat(appTour.isFile).isTrue()
        assertThat(composable.readText()).startsWith("sdk=33\n")
        assertThat(composable.readText()).endsWith("\n")
      }

      test("writing twice overwrites rather than appends") {
        val root = temp.resolve("config2").apply { mkdirs() }
        RobolectricConfig(sdkLevel = 33).writeTo(root)
        RobolectricConfig(sdkLevel = 35).writeTo(root)

        val composable =
          File(root, "${RobolectricConfig.RENDERER_PACKAGE_PATH}/${RobolectricConfig.FILE_NAME}")
        assertThat(composable.readText()).startsWith("sdk=35\n")
        assertThat(composable.readText()).doesNotContain("sdk=33")
      }

      test("no clock packages writes the files exactly as before") {
        val config = RobolectricConfig(sdkLevel = 35)
        assertThat(config.clockPackages).isEmpty()
        assertThat(config.systemProperties()).isEmpty()
        assertThat(config.withClockPackages(listOf(" ", "")).composableLaneBody())
          .isEqualTo(config.composableLaneBody())
        assertThat(config.composableLaneBody()).doesNotContain("instrumentedPackages=")
        assertThat(config.composableLaneBody()).doesNotContain("ShadowConsumerClock")
      }

      /**
       * Both halves of consumer clock pinning (compose-ai-tools#5945), on both lanes: the
       * consumer's packages instrumented, `ShadowConsumerClock` registered (Robolectric instruments
       * its `ShadowSystem` target itself), and the same list handed to the render JVM.
       */
      test("clock packages instrument the consumer and register the clock shadow on both lanes") {
        val config =
          RobolectricConfig(sdkLevel = 35, useConsumerApplication = true)
            .withClockPackages(listOf(" com.example.app.", "com.example.lib.", "com.example.app."))

        assertThat(config.sdkLevel).isEqualTo(35)
        assertThat(config.useConsumerApplication).isTrue()
        assertThat(config.clockPackages).containsExactly("com.example.app.", "com.example.lib.")
        for (body in listOf(config.composableLaneBody(), config.appTourLaneBody())) {
          assertThat(body.lines())
            .contains("instrumentedPackages=com.example.app.,com.example.lib.")
          assertThat(body.lines())
            .contains(
              "shadows=ee.schimke.composeai.renderer.ShadowFontsContractCompat," +
                "ee.schimke.composeai.renderer.ShadowConsumerClock",
            )
        }
        assertThat(config.systemProperties())
          .containsExactly(
            RobolectricConfig.CLOCK_PACKAGES_PROPERTY,
            "com.example.app.,com.example.lib.",
          )
      }

      test("clock packages overlapping the runtime are dropped") {
        val config =
          RobolectricConfig(sdkLevel = 35)
            .withClockPackages(
              listOf(
                "java.",
                "android.",
                "org.robolectric.",
                "ee.schimke.composeai.",
                "com.example.",
              ),
            )
        assertThat(config.clockPackages).containsExactly("com.example.")
      }
    }
}
