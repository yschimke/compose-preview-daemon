plugins {
  id("composeai.base-conventions")
  id("composeai.maven-publishing")
  id("composeai.abi-validation")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.multiplatform)
  alias(libs.plugins.compose.compiler)
  id("composeai.testballoon-conventions")
}

dependencies {
  api(libs.composeai.data.render.core)
  api(libs.jetbrains.compose.runtime)
  api(libs.jetbrains.compose.ui)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-render-compose",
    displayName = "Compose Preview - Render Data Product Compose Hooks",
    description = "Compose-aware hooks for generic render data-extension application.",
  )
  inceptionYear.set("2026")
}
