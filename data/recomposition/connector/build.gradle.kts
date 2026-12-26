@file:Suppress("DEPRECATION")

plugins {
  id("composeai.base-conventions")
  id("composeai.maven-publishing")
  id("composeai.abi-validation")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.multiplatform)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
  id("composeai.testballoon-conventions")
}

dependencies {
  api(project(":daemon-connector-api"))
  api(project(":data-render-compose"))
  api(project(":data-recomposition-core"))
  implementation(project(":data-recomposition-extractor"))
  implementation(libs.jetbrains.compose.runtime)
  implementation(libs.jetbrains.compose.ui)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-recomposition-connector",
    displayName = "Compose Preview - Recomposition Data Product Connector",
    description = "Daemon-side recomposition data-product connector for Compose Preview.",
  )
  inceptionYear.set("2026")
}
