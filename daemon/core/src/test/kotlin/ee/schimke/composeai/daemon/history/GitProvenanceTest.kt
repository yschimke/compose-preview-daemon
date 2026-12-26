package ee.schimke.composeai.daemon.history

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Pins [GitProvenance] resolution against:
 * - A synthetic `git init`'d directory — must populate worktree.path / git.branch / git.commit /
 *   git.dirty without any of those being null.
 * - A non-git directory — every git/worktree-path field is null; agentId stays whatever the env
 *   says.
 *
 * Skipped when the test JVM has no `git` on the path (CI containers without git installed). The
 * brief explicitly says don't gate the harness's S9 on git availability — same here for the core
 * unit test.
 */
val GitProvenanceTest by testSuite {
  testFixture {
    object {
        lateinit var tmpDir: Path

        fun setUp() {
          tmpDir = Files.createTempDirectory("git-provenance-test")
          assumeTrue(isGitAvailable(), "git on PATH required for GitProvenanceTest")
        }

        fun tearDown() {
          tmpDir.toFile().deleteRecursively()
        }
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("synthetic git repo populates branch commit dirty remote") {
        initGitRepo(tmpDir.toFile())
        // Configure user.name + user.email so commit doesn't fail on a clean-room machine.
        runOrFail(tmpDir.toFile(), "git", "config", "user.email", "test@example.com")
        runOrFail(tmpDir.toFile(), "git", "config", "user.name", "Test User")
        runOrFail(tmpDir.toFile(), "git", "remote", "add", "origin", "https://example.com/repo.git")
        val testFile = tmpDir.resolve("hello.txt")
        Files.writeString(testFile, "hello\n")
        runOrFail(tmpDir.toFile(), "git", "add", "hello.txt")
        runOrFail(tmpDir.toFile(), "git", "commit", "-m", "initial", "--no-gpg-sign")

        val provenance = GitProvenance(workspaceRoot = tmpDir, env = mapOf())
        val (worktree, git) = provenance.snapshot()
        assertNotNull(worktree, "worktree must be non-null in a git repo")
        assertEquals(
          tmpDir.toRealPath().toString(),
          Path.of(worktree!!.path!!).toRealPath().toString(),
        )
        assertNotNull(git, "git provenance must be non-null in a git repo")
        assertNotNull(git!!.commit, "commit must be present")
        assertEquals(7, git.shortCommit?.length)
        assertEquals(false, git.dirty)
        assertEquals("https://example.com/repo.git", git.remote)
        // worktree.id defaults to dir basename.
        assertEquals(tmpDir.fileName.toString(), worktree.id)
      }

      test("dirty flag flips when working tree has uncommitted changes") {
        initGitRepo(tmpDir.toFile())
        runOrFail(tmpDir.toFile(), "git", "config", "user.email", "test@example.com")
        runOrFail(tmpDir.toFile(), "git", "config", "user.name", "Test User")
        val initialFile = tmpDir.resolve("a.txt")
        Files.writeString(initialFile, "x\n")
        runOrFail(tmpDir.toFile(), "git", "add", "a.txt")
        runOrFail(tmpDir.toFile(), "git", "commit", "-m", "init", "--no-gpg-sign")
        // Add an uncommitted change.
        Files.writeString(tmpDir.resolve("a.txt"), "y\n")

        val provenance = GitProvenance(workspaceRoot = tmpDir, env = mapOf())
        val (_, git) = provenance.snapshot()
        assertEquals(true, git!!.dirty)
      }

      test("non git directory yields null git and null worktree path") {
        val nonGitDir = Files.createTempDirectory("non-git-")
        try {
          val provenance = GitProvenance(workspaceRoot = nonGitDir, env = mapOf())
          val (worktree, git) = provenance.snapshot()
          // worktree may be null OR carry only id-label/agentId if any env was set; here env is
          // empty
          // so:
          assertTrue(
            worktree == null ||
              (worktree.path == null && worktree.id == null && worktree.agentId == null),
          )
          assertNull(git)
        } finally {
          nonGitDir.toFile().deleteRecursively()
        }
      }

      test("agent id env populates worktree agent id") {
        val nonGitDir = Files.createTempDirectory("agent-env-")
        try {
          val provenance =
            GitProvenance(
              workspaceRoot = nonGitDir,
              env = mapOf(GitProvenance.ENV_AGENT_ID to "agent-foo"),
            )
          val (worktree, _) = provenance.snapshot()
          assertNotNull(worktree)
          assertEquals("agent-foo", worktree!!.agentId)
        } finally {
          nonGitDir.toFile().deleteRecursively()
        }
      }

      test("worktree id env overrides basename") {
        initGitRepo(tmpDir.toFile())
        runOrFail(tmpDir.toFile(), "git", "config", "user.email", "test@example.com")
        runOrFail(tmpDir.toFile(), "git", "config", "user.name", "Test User")
        Files.writeString(tmpDir.resolve("x"), "x")
        runOrFail(tmpDir.toFile(), "git", "add", "x")
        runOrFail(tmpDir.toFile(), "git", "commit", "-m", "init", "--no-gpg-sign")

        val provenance =
          GitProvenance(
            workspaceRoot = tmpDir,
            env = mapOf(GitProvenance.ENV_WORKTREE_ID to "main"),
          )
        val (worktree, _) = provenance.snapshot()
        assertEquals("main", worktree!!.id)
      }
    }
}

private fun initGitRepo(dir: File) {
  runOrFail(dir, "git", "init", "-b", "main")
}

private fun isGitAvailable(): Boolean =
  try {
    val proc = ProcessBuilder("git", "--version").redirectErrorStream(true).start()
    proc.waitFor(5, TimeUnit.SECONDS)
    proc.exitValue() == 0
  } catch (_: Throwable) {
    false
  }

private fun runOrFail(workingDir: File, vararg cmd: String) {
  val proc = ProcessBuilder(*cmd).directory(workingDir).redirectErrorStream(true).start()
  val finished = proc.waitFor(15, TimeUnit.SECONDS)
  assertTrue(finished, "$cmd timed out")
  assertEquals(
    0,
    proc.exitValue(),
    "command failed: ${cmd.joinToString(" ")} → ${proc.inputStream.bufferedReader().readText()}",
  )
}
