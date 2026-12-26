// test-only: begin
package ee.schimke.composeai.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType

/**
 * TestBalloon for a module's tests, which it runs as an engine of the JUnit 6 platform. Tests are
 * suites asserting with `kotlin.test`; see "Write tests with TestBalloon" in AGENTS.md.
 *
 * An Android module's host tests also get JUnit 4 and its vintage engine: TestBalloon runs its
 * suites through JUnit 4 there, and without the engine they are left out silently. The same engine
 * runs the Robolectric tests, which are still JUnit 4.
 *
 * Applied after the Kotlin or Android plugin, so that the module's configurations exist by name.
 */
class ComposeAiTestBalloonConventionsPlugin : Plugin<Project> {
  override fun apply(project: Project) {
    project.pluginManager.apply("de.infix.testBalloon")
    val libs = project.extensions.getByType<VersionCatalogsExtension>().named("libs")
    fun addTo(configuration: String, library: String) {
      project.dependencies.add(configuration, libs.findLibrary(library).get())
    }
    project.configurations.configureEach {
      if (name == "testImplementation" || name == "commonTestImplementation") {
        addTo(name, "testballoon-framework-core")
        project.dependencies.add(name, "org.jetbrains.kotlin:kotlin-test")
      }
      // The BOM lifts the JUnit 5 that kotlin-test asks for.
      if (name == "testImplementation" || name == "jvmTestImplementation") {
        val bom = libs.findLibrary("junit-bom").get()
        project.dependencies.add(name, project.dependencies.platform(bom))
      }
    }
    project.pluginManager.withPlugin("com.android.library") {
      addTo("testImplementation", "junit")
      addTo("testRuntimeOnly", "junit-vintage-engine")
    }
    project.tasks.withType<Test>().configureEach { useJUnitPlatform() }
  }
}
// test-only: end
