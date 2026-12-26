package ee.schimke.composeai.daemon.config

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.test.assertEquals

/**
 * `docs/daemon/TUNABLES.md` is generated from [DaemonProperties.renderMarkdown]; this test is the
 * gate that keeps the checked-in copy honest.
 *
 * Regenerate with:
 * ```
 * ./gradlew :daemon:core:test --tests '*DaemonPropertiesDocTest*' -Pcomposeai.docs.regenerate=true
 * ```
 */
val DaemonPropertiesDocTest by testSuite {
  test("generated table matches checked in doc") {
    val expected = DaemonProperties.renderMarkdown()
    val doc = File(repoRoot(), "docs/daemon/TUNABLES.md")

    if (System.getProperty("composeai.docs.regenerate") == "true") {
      doc.parentFile.mkdirs()
      doc.writeText(expected)
      return@test
    }

    assertEquals(
      expected,
      if (doc.isFile) doc.readText() else "",
      "docs/daemon/TUNABLES.md is generated from DaemonProperties and is out of date. " +
        "Regenerate with: ./gradlew :daemon:core:test --tests '*DaemonPropertiesDocTest*' " +
        "-Pcomposeai.docs.regenerate=true",
    )
  }
}

private fun repoRoot(): File {
  var dir: File? = File("").absoluteFile
  while (dir != null) {
    if (File(dir, "settings.gradle.kts").isFile) return dir
    dir = dir.parentFile
  }
  error("could not locate the repository root from ${File("").absolutePath}")
}
