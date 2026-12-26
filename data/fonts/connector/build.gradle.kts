plugins {
  id("composeai.base-conventions")
  id("composeai.maven-publishing")
  id("composeai.abi-validation")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  id("composeai.testballoon-conventions")
}

dependencies {
  api(project(":data-fonts-core"))
  api(project(":daemon-connector-api"))
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-fonts-connector",
    displayName = "Compose Preview - Fonts Data Product Connector",
    description = "Daemon-side fonts data-product connector for Compose Preview.",
  )
  inceptionYear.set("2026")
}
