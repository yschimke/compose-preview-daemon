plugins {
  id("composeai.base-conventions")
  id("composeai.maven-publishing")
  id("composeai.abi-validation")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  id("composeai.testballoon-conventions")
}

dependencies {
  api(project(":data-navigation-core"))
  api(project(":daemon-connector-api"))
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-navigation-connector",
    displayName = "Compose Preview - Navigation Data Product Connector",
    description =
      "Daemon-side navigation data-product connector: serves the data/navigation kind from on-disk artefacts written by the Android producer.",
  )
  inceptionYear.set("2026")
}
