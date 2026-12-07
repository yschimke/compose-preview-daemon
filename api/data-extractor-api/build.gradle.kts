// The contract a data extractor implements so a host other than the daemon can run it: the Android
// simulator, which runs an app on Robolectric, loads extractor jars beside the app's own Compose
// and asks each for its product by kind. Deliberately free of every dependency but the JDK — the
// host and the extractor may sit in different class loaders, and only this interface is shared.

plugins {
  id("composeai.base-conventions")
  id("composeai.maven-publishing")
  id("composeai.abi-validation")
  alias(libs.plugins.kotlin.jvm)
}

dependencies { testImplementation(libs.junit) }

composeAiMavenPublishing {
  coordinates(
    artifactId = "data-extractor-api",
    displayName = "Compose Preview - Data Extractor API",
    description = "The service interface a host loads Compose data extractors through.",
  )
  inceptionYear.set("2026")
}
