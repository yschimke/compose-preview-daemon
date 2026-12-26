plugins {
  id("composeai.base-conventions")
  id("composeai.maven-publishing")
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.serialization)
  id("composeai.testballoon-conventions")
}

android { namespace = "ee.schimke.composeai.data.resources.connector" }

dependencies {
  implementation(libs.composeai.common.io)
  api(project(":data-resources-core"))
  api(project(":daemon-connector-api"))
  testImplementation(libs.kotlinx.serialization.json)
  testImplementation(libs.robolectric)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-resources-connector",
    displayName = "Compose Preview - Resources Data Product Connector",
    description = "Daemon-side resources data-product connector for Compose Preview.",
  )
  inceptionYear.set("2026")
}
