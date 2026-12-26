// The `compose/recomposition` observer, without the daemon: what the daemon's desktop connector and
// any other host (the Android simulator, against a running app) install on a Recomposer to count
// each scope's recompositions. Depends only on the payload model and the extractor contract;
// Compose is `compileOnly`, so the observer binds to whichever Compose the host runs.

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
  api(project(":data-extractor-api"))
  api(project(":data-recomposition-core"))
  compileOnly(libs.jetbrains.compose.runtime)
  compileOnly(libs.jetbrains.compose.ui)
  // `RecompositionDataExtractorTest` recomposes a real `ImageComposeScene`.
  testImplementation(compose.desktop.currentOs)
  testImplementation(libs.kotlinx.serialization.json)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-recomposition-extractor",
    displayName = "Compose Preview - Recomposition Extractor",
    description = "The compose/recomposition observer over a Compose Recomposer, for any host.",
  )
  inceptionYear.set("2026")
}
