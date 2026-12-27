package ee.schimke.composeai.previewdata

import java.io.File

/**
 * Handle for a subproject that applies `ee.schimke.composeai.preview`.
 *
 * [gradlePath] is the colon-separated project path **without** its leading colon (e.g. `"app"`,
 * `"auth:composables"`) — used to address Gradle tasks like
 * `":$gradlePath:composePreviewRenderAll"` and to identify the module in CLI output / persisted
 * state. [projectDir] is the actual filesystem directory of that subproject, resolved via Gradle's
 * Tooling API. Using it instead of `projectRoot/$gradlePath` is what makes nested subprojects
 * (`:foo:bar`) and any custom `project.projectDir` override work correctly — see issue #157.
 *
 * [buildDir] is the project's `layout.buildDirectory`, which a build may relocate: AndroidX puts
 * every module's under `out/androidx/<path>/build` (compose-ai-tools#5946). It defaults to Gradle's
 * own default, `<projectDir>/build`. Read preview outputs through [previewOutputDir].
 */
public data class PreviewModule
@JvmOverloads
constructor(
  val gradlePath: String,
  val projectDir: File,
  val buildDir: File = projectDir.resolve("build"),
) : java.io.Serializable {
  /** Where the plugin writes this module's manifest, renders and data products. */
  public val previewOutputDir: File
    get() = buildDir.resolve("compose-previews")
}
