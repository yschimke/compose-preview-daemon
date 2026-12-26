import com.gradleup.tapmoc.configureKotlinCompatibility

plugins {
  id("composeai.base-conventions")
  id("composeai.maven-publishing")
  id("composeai.abi-validation")
  alias(libs.plugins.kotlin.jvm)
  id("composeai.testballoon-conventions")
}

dependencies {
  testImplementation(libs.truth)
}

// Apps compile against this, so build it for an older Kotlin than the one this repository uses.
configureKotlinCompatibility(libs.versions.kotlinComposeRuntimes.get())

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-glimmer-environment-connector",
    displayName = "Compose Preview - Glimmer Environment Connector",
    description =
      "Post-capture environment backdrops and additive compositing for Glimmer previews.",
  )
  inceptionYear.set("2026")
}
