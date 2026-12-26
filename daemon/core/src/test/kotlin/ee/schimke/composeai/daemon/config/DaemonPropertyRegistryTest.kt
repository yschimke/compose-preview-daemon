package ee.schimke.composeai.daemon.config

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Pins the two invariants that make [DaemonProperties] a registry rather than a list that drifts:
 * it is **complete** (every `composeai.daemon.*` literal in the tree is declared) and it is the
 * **only** place those names are spelled inside `daemon/`.
 *
 * Both checks read the source tree, so a stray literal fails on the pull request that introduces it
 * rather than months later, when a rename silently stops honouring somebody's `-D` flag.
 */
val DaemonPropertyRegistryTest by testSuite {
  test("names are unique") {
    val duplicates =
      DaemonProperties.ALL.groupBy { it.name }.filterValues { it.size > 1 }.keys.sorted()
    assertEquals(emptyList<String>(), duplicates, "duplicate names in DaemonProperties.ALL")
    assertEquals(DaemonProperties.ALL.size, DaemonProperties.BY_NAME.size)
  }

  test("every name is under the daemon prefix") {
    assertEquals(
      emptyList<String>(),
      DaemonProperties.ALL.map { it.name }.filterNot { it.startsWith(PREFIX) },
      "DaemonProperties declares $PREFIX* knobs only",
    )
  }

  test("every group is rendered") {
    assertEquals(
      emptySet<String>(),
      DaemonProperties.ALL.map { it.group }.toSet() - DaemonProperties.GROUPS.toSet(),
      "group missing from DaemonProperties.GROUPS — the generated table would drop it",
    )
  }

  test("the source scan sees the daemon modules") {
    // Guards the two scanning tests below against being vacuously green.
    assertTrue(kotlinSources(File(repoRoot(), "daemon")).size > 100)
  }

  test("registry declares every literal in the tree") {
    val undeclared =
      kotlinSources(repoRoot())
        .flatMap { file -> literalsIn(file).map { it to file.relativeTo(repoRoot()) } }
        .filterNot { (name, _) -> name in DaemonProperties.BY_NAME }
        .sortedBy { it.first }
    if (undeclared.isNotEmpty()) {
      fail(
        "these $PREFIX* names are used in the tree but not declared in DaemonProperties:\n" +
          undeclared.joinToString("\n") { (name, file) -> "  $name  ($file)" },
      )
    }
  }

  test("daemon modules spell no daemon property literal") {
    val offenders =
      kotlinSources(File(repoRoot(), "daemon"))
        .filterNot { it.path.endsWith(REGISTRY_FILE) }
        .flatMap { file ->
          literalsIn(file)
            .filterNot { name ->
              OWNED_SPELLINGS.any { file.path.endsWith(it.key) && name.startsWith(it.value) }
            }
            .map { "  $it  (${file.relativeTo(repoRoot())})" }
        }
        .sorted()
    if (offenders.isNotEmpty()) {
      fail(
        "daemon/ must reach $PREFIX* knobs through DaemonProperties — a typed entry, or " +
          "DaemonProperties.Names.* in a const context — never a string literal:\n" +
          offenders.joinToString("\n"),
      )
    }
  }
}

private const val PREFIX = "composeai.daemon."

private const val REGISTRY_FILE = "config/DaemonProperties.kt"

/**
 * The one file, per prefix, allowed to spell names the registry cannot: a module below
 * `:daemon:core` reads them and cannot depend on the registry, so it owns the spelling and
 * [DaemonProperties.Names] refers to its constants instead of repeating the strings.
 */
private val OWNED_SPELLINGS = mapOf("compile/DefaultBtaCompileService.kt" to PREFIX + "bta.")

/** Matches a *string literal* only, so KDoc prose like `-Dcomposeai.daemon.foo=1` is fine. */
private val LITERAL = Regex("\"(composeai\\.daemon\\.[A-Za-z.]+)\"")

private fun literalsIn(file: File): List<String> =
  LITERAL.findAll(file.readText()).map { it.groupValues[1] }.distinct().toList()

private fun kotlinSources(root: File): List<File> =
  root
    .walkTopDown()
    .onEnter { it.name != "build" && it.name != ".git" }
    .filter { it.isFile && it.extension == "kt" }
    .toList()

private fun repoRoot(): File {
  var dir: File? = File("").absoluteFile
  while (dir != null) {
    if (File(dir, "settings.gradle.kts").isFile) return dir
    dir = dir.parentFile
  }
  error("could not locate the repository root from ${File("").absolutePath}")
}
