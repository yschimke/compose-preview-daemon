// The `layout/inspector` walk, without the daemon: what the daemon's connector and any other host
// (the Android simulator, against a running app) call to read the layout tree under a Compose
// owner. Depends only on the payload model and the extractor contract; Compose is `compileOnly`, so
// the walk binds to whichever Compose the host runs, as the connector's always has.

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
  api(libs.composeai.data.layoutinspector.core)
  // `SystemFontFamilies`: a `DeviceFontFamilyName` node is reported as the family the render drew.
  implementation(project(":data-fonts-core"))
  compileOnly(libs.jetbrains.compose.ui)
  testImplementation(libs.jetbrains.compose.ui)
  // `ComposeInternalFieldContractTest` builds *real* modifier chains to check that the private
  // field names `ModifierTokenResolver` reflects on still exist in the pinned Compose.
  testImplementation(libs.jetbrains.compose.foundation)
  // `LayoutInspectorDataExtractorTest` lays out a real `ImageComposeScene`.
  testImplementation(compose.desktop.currentOs)
  testImplementation(libs.kotlinx.serialization.json)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-layoutinspector-extractor",
    displayName = "Compose Preview - Layout Inspector Extractor",
    description = "The layout/inspector walk over a Compose layout tree, for any host.",
  )
  inceptionYear.set("2026")
}

kotlin { compilerOptions { optIn.add("ee.schimke.composeai.daemon.InternalLayoutInspectorApi") } }
