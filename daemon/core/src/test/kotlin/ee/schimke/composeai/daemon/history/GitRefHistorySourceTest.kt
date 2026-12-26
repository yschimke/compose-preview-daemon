package ee.schimke.composeai.daemon.history

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * `GitRefHistorySource` unit tests — the reporting-branch source (read + WRITE_LOCAL). Each test
 * synthesises a temp git repo, then drives the source through its public surface; WRITE_LOCAL tests
 * dogfood the writer (write via the source, read back via the source) and inspect the resulting ref
 * tree directly.
 *
 * **`git` binary required.** All tests `assumeTrue` on `git --version` so CI runners without git
 * skip cleanly. Production callers tolerate missing git the same way [GitProvenance] does.
 */
val GitRefHistorySourceTest by testSuite {
  testFixture {
    object {
        lateinit var repoRoot: Path

        var bareRemote: Path? = null

        val warnLog = StringBuilder()

        val warnCount = AtomicInteger(0)

        val warnEmitter: (String) -> Unit = { msg ->
          synchronized(warnLog) {
            warnLog.append(msg).append('\n')
            warnCount.incrementAndGet()
          }
        }

        fun setUp() {
          assumeTrue(gitAvailable(), "git on PATH required for GitRefHistorySource tests")
          repoRoot = Files.createTempDirectory("git-ref-test")
          runOk("git", "init", "-q", repoRoot.toString())
          runOk("git", "-C", repoRoot.toString(), "config", "user.email", "test@example.com")
          runOk("git", "-C", repoRoot.toString(), "config", "user.name", "Test")
          runOk("git", "-C", repoRoot.toString(), "config", "commit.gpgsign", "false")
          runOk("git", "-C", repoRoot.toString(), "config", "tag.gpgsign", "false")
          Files.writeString(repoRoot.resolve("README"), "init")
          runOk("git", "-C", repoRoot.toString(), "add", "README")
          runOk("git", "-C", repoRoot.toString(), "commit", "-q", "-m", "init")
        }

        fun tearDown() {
          if (this::repoRoot.isInitialized) repoRoot.toFile().deleteRecursively()
          bareRemote?.parent?.toFile()?.deleteRecursively()
        }

        // -------------------------------------------------------------------------
        // Publish policy / curation (#1872) — `ref` is refs/heads/preview/main ⇒ sourceBranch =
        // "main"
        // -------------------------------------------------------------------------
        // The gate reads live git state (not the cached entry.git), so these drive the real
        // working tree:
        // `onBranch("main")` matches sourceBranch; `dirtyWorkingTree()` makes `git status`
        // non-empty.
        fun onBranch(name: String) {
          runOk("git", "-C", repoRoot.toString(), "checkout", "-B", name)
        }

        fun dirtyWorkingTree() {
          Files.writeString(repoRoot.resolve("wip.uncommitted"), "edit-in-progress")
        }

        // -------------------------------------------------------------------------
        // Helpers
        // -------------------------------------------------------------------------
        /** Commit count on the reporting ref (fails if the ref doesn't exist yet). */
        fun refCommitCount(): Int =
          capture("git", "-C", repoRoot.toString(), "rev-list", "--count", ref).trim().toInt()

        /** Creates a bare repo and wires it as `origin` of [repoRoot]; cleaned up in [tearDown]. */
        fun setUpBareRemote(): String {
          val bare = Files.createTempDirectory("git-ref-remote").resolve("remote.git")
          bareRemote = bare
          runOk("git", "init", "--bare", "-q", bare.toString())
          runOk("git", "-C", repoRoot.toString(), "remote", "add", "origin", bare.toString())
          return bare.toString()
        }

        fun source(
          syncMode: GitRefHistorySource.SyncMode,
          historyRef: String = ref,
          debounceMs: Long = 0,
          publishPolicy: GitRefHistorySource.PublishPolicy = GitRefHistorySource.PublishPolicy.ALL,
        ): GitRefHistorySource =
          GitRefHistorySource(
            repoRoot = repoRoot,
            ref = historyRef,
            syncMode = syncMode,
            warnEmitter = warnEmitter,
            debounceMs = debounceMs,
            publishPolicy = publishPolicy,
          )

        fun entry(
          id: String,
          previewId: String,
          bytes: ByteArray,
          timestamp: String = "2026-04-30T10:12:34Z",
          a11yHierarchy: JsonElement? = null,
          theme: JsonElement? = null,
          git: GitInfo? = null,
        ): HistoryEntry =
          HistoryEntry(
            id = id,
            previewId = previewId,
            module = ":t",
            timestamp = timestamp,
            pngHash = LocalFsHistorySource.sha256Hex(bytes),
            pngSize = bytes.size.toLong(),
            pngPath = "$id.png",
            producer = "daemon",
            trigger = "renderNow",
            source = HistorySourceInfo(kind = "fs", id = "fs:/some/dir"),
            renderTookMs = 1L,
            a11yHierarchy = a11yHierarchy,
            theme = theme,
            git = git,
          )

        fun mktree(input: String): String {
          val pb =
            ProcessBuilder(listOf("git", "-C", repoRoot.toString(), "mktree"))
              .redirectErrorStream(false)
              .start()
          pb.outputStream.use { it.write(input.toByteArray(StandardCharsets.UTF_8)) }
          require(pb.waitFor(15, TimeUnit.SECONDS)) { "mktree timed out" }
          require(pb.exitValue() == 0) { "mktree failed" }
          return pb.inputStream.bufferedReader().readText().trim()
        }

        fun hashObject(bytes: ByteArray): String {
          val pb =
            ProcessBuilder(
                listOf("git", "-C", repoRoot.toString(), "hash-object", "-w", "--stdin"),
              )
              .redirectErrorStream(false)
              .start()
          pb.outputStream.use { it.write(bytes) }
          require(pb.waitFor(15, TimeUnit.SECONDS)) { "hash-object timed out" }
          require(pb.exitValue() == 0) { "hash-object failed" }
          return pb.inputStream.bufferedReader().readText().trim()
        }

        fun commitTree(treeSha: String, parent: String?, message: String): String {
          val args =
            mutableListOf("git", "-C", repoRoot.toString(), "commit-tree", treeSha, "-m", message)
          if (parent != null) {
            args.add("-p")
            args.add(parent)
          }
          val pb = ProcessBuilder(args).redirectErrorStream(false).start()
          require(pb.waitFor(15, TimeUnit.SECONDS)) { "commit-tree timed out" }
          require(pb.exitValue() == 0) { "commit-tree failed" }
          return pb.inputStream.bufferedReader().readText().trim()
        }
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      // -------------------------------------------------------------------------
      // Read: missing / empty ref
      // -------------------------------------------------------------------------
      test("missing ref returns empty and warns once") {
        val source = source(SyncModeOf.READ_ONLY, "refs/heads/preview/nonexistent")
        val page = source.list(HistoryFilter())
        assertEquals(0, page.totalCount)
        assertTrue(page.entries.isEmpty())
        assertEquals(1, warnCount.get())
        assertTrue(warnLog.contains("refs/heads/preview/nonexistent"))
        assertTrue(warnLog.contains("git fetch"))

        source.list(HistoryFilter())
        assertEquals(1, warnCount.get(), "one-shot warn guard")

        assertNull(source.read("does-not-exist", includeBytes = false))
        assertEquals(1, warnCount.get())
      }

      test("empty ref returns empty no warn") {
        val emptyCommit = commitTree(mktree(""), parent = null, message = "empty")
        runOk("git", "-C", repoRoot.toString(), "update-ref", ref, emptyCommit)

        val page = source(SyncModeOf.READ_ONLY).list(HistoryFilter())
        assertEquals(0, page.totalCount)
        assertEquals(0, warnCount.get(), "ref exists → no warn")
      }

      // -------------------------------------------------------------------------
      // WRITE_LOCAL
      // -------------------------------------------------------------------------
      test("supports writes reflects sync mode") {
        assertFalse(source(SyncModeOf.READ_ONLY).supportsWrites())
        assertTrue(source(SyncModeOf.WRITE_LOCAL).supportsWrites())
      }

      test("write local creates ref round trips and writes manifest") {
        val src = source(SyncModeOf.WRITE_LOCAL)
        val bytes = "render-A".toByteArray()
        val e =
          entry(
            id = "20260430-101234-aaaaaaaa",
            previewId = "com.example.A",
            bytes = bytes,
            a11yHierarchy = json.parseToJsonElement("""{"nodes":[]}"""),
            theme =
              json.parseToJsonElement(
                """{"resolvedTokens":{"colorScheme":{},"typography":{},"shapes":{}}}""",
              ),
          )
        assertEquals(WriteResult.WRITTEN, src.write(e, bytes))

        // The ref tree carries the git-as-the-log layout (overwritten per-preview paths +
        // manifest).
        val tree = capture("git", "-C", repoRoot.toString(), "ls-tree", "-r", "--name-only", ref)
        assertTrue(tree.contains("com.example.A/render.png"))
        assertTrue(tree.contains("com.example.A/entry.json"))
        assertTrue(tree.contains("com.example.A/a11y.json"))
        assertTrue(tree.contains("com.example.A/theme.json"))
        assertTrue(tree.contains("manifest.json"))
        assertFalse(tree.contains("a11y-atf.json"), "no a11y-atf file when not captured")

        val manifest =
          json.decodeFromString(
            ReportingBranchManifest.serializer(),
            capture("git", "-C", repoRoot.toString(), "show", "$ref:manifest.json"),
          )
        assertEquals(1, manifest.formatVersion)
        assertEquals(1, manifest.previews.size)
        assertEquals("com.example.A", manifest.previews[0].previewId)
        assertTrue(
          manifest.previews[0].dataProducts.containsAll(listOf("a11y/hierarchy", "compose/theme")),
        )

        // Round-trips through the source's own read surface, stamped as a git source.
        val page = src.list(HistoryFilter())
        assertEquals(1, page.totalCount)
        val listed = page.entries[0]
        // Commit-walk timeline (#1868): entries are addressed by `<shortCommit>:<previewId>`.
        assertEquals("com.example.A", listed.previewId)
        assertTrue(listed.id.endsWith(":com.example.A"))
        assertEquals("git", listed.source.kind)
        assertTrue(listed.source.id.startsWith("git:$ref"))

        val read = src.read(listed.id, includeBytes = true)
        assertNotNull(read)
        assertTrue(File(read!!.pngPath).exists())
        assertEquals("render-A", String(read.pngBytes!!))
      }

      test("write local skips unchanged render") {
        val src = source(SyncModeOf.WRITE_LOCAL)
        val bytes = "steady".toByteArray()
        val e =
          entry(id = "20260430-100000-11111111", previewId = "com.example.Steady", bytes = bytes)

        assertEquals(WriteResult.WRITTEN, src.write(e, bytes))
        assertEquals(
          WriteResult.SKIPPED_DUPLICATE,
          src.write(e, bytes),
          "identical render content adds nothing → no second commit",
        )
        assertEquals(
          "1",
          capture("git", "-C", repoRoot.toString(), "rev-list", "--count", ref).trim(),
        )
      }

      test("write local overwrites and drops stale data file") {
        val src = source(SyncModeOf.WRITE_LOCAL)
        val previewId = "com.example.Card"

        val first =
          entry(
            id = "20260430-100000-aaaaaaaa",
            previewId = previewId,
            bytes = "v1".toByteArray(),
            a11yHierarchy =
              json.parseToJsonElement("""{"nodes":[{"label":"x","boundsInScreen":"0,0,1,1"}]}"""),
          )
        assertEquals(WriteResult.WRITTEN, src.write(first, "v1".toByteArray()))
        assertTrue(
          capture("git", "-C", repoRoot.toString(), "ls-tree", "-r", "--name-only", ref)
            .contains("$previewId/a11y.json"),
        )

        // A later render with different pixels and NO a11y must overwrite render.png and drop
        // a11y.json.
        val second =
          entry(id = "20260430-100100-bbbbbbbb", previewId = previewId, bytes = "v2".toByteArray())
        assertEquals(WriteResult.WRITTEN, src.write(second, "v2".toByteArray()))

        val tree = capture("git", "-C", repoRoot.toString(), "ls-tree", "-r", "--name-only", ref)
        assertTrue(tree.contains("$previewId/render.png"))
        assertFalse(
          tree.contains("$previewId/a11y.json"),
          "stale a11y.json must be removed on overwrite",
        )

        val page = src.list(HistoryFilter())
        // Commit-walk timeline (#1868): both renders of the preview are visible (one per commit),
        // even
        // though the tip tree keeps only the latest render.png.
        assertEquals(2, page.totalCount, "timeline read → one entry per changed render")
        assertEquals("com.example.Card", page.entries[0].previewId)
        assertTrue(page.entries[0].id.endsWith(":com.example.Card"))
        assertEquals(
          "2",
          capture("git", "-C", repoRoot.toString(), "rev-list", "--count", ref).trim(),
        )
      }

      // -------------------------------------------------------------------------
      // Commit-walk timeline read (#1868)
      // -------------------------------------------------------------------------
      test("commit walk exposes full timeline and reads an older point") {
        val src = source(SyncModeOf.WRITE_LOCAL)
        val previewId = "com.example.Timeline"
        // Three distinct renders of the same preview → three commits (skip-if-no-diff would
        // collapse
        // identical ones, so the bytes differ).
        val v1 =
          entry("20260430-100000-11111111", previewId, "v1".toByteArray(), "2026-04-30T10:00:00Z")
        val v2 =
          entry("20260430-100100-22222222", previewId, "v2".toByteArray(), "2026-04-30T10:01:00Z")
        val v3 =
          entry("20260430-100200-33333333", previewId, "v3".toByteArray(), "2026-04-30T10:02:00Z")
        assertEquals(WriteResult.WRITTEN, src.write(v1, "v1".toByteArray()))
        assertEquals(WriteResult.WRITTEN, src.write(v2, "v2".toByteArray()))
        assertEquals(WriteResult.WRITTEN, src.write(v3, "v3".toByteArray()))

        val page = src.list(HistoryFilter())
        // The tip tree still holds one render.png, but the timeline exposes all three commits.
        assertEquals(3, page.totalCount)
        assertTrue(page.entries.all { it.previewId == previewId })
        assertTrue(page.entries.all { it.id.endsWith(":$previewId") })
        // Newest commit first.
        assertEquals("2026-04-30T10:02:00Z", page.entries[0].timestamp)
        assertEquals("2026-04-30T10:00:00Z", page.entries[2].timestamp)

        // previousId is relinked to the adjacent-older timeline id (resolvable on the ref), not the
        // raw
        // LocalFs timestamp id; the oldest entry has none.
        assertEquals(page.entries[1].id, page.entries[0].previousId)
        assertEquals(page.entries[2].id, page.entries[1].previousId)
        assertNull(page.entries[2].previousId)

        // Read the *oldest* point by its `<shortCommit>:<previewId>` id → its own bytes, not the
        // tip's.
        val oldest = page.entries[2]
        val read = src.read(oldest.id, includeBytes = true)
        assertNotNull(read)
        assertEquals("v1", String(read!!.pngBytes!!))
        assertEquals("git", read.entry.source.kind)
      }

      test("cross source listing dedups and filters by source kind") {
        val historyDir = Files.createTempDirectory("xsource-localfs")
        try {
          val localFs = LocalFsHistorySource(historyDir = historyDir)
          val git = source(SyncModeOf.WRITE_LOCAL)
          val previewId = "com.example.X"

          // Same render written to BOTH sources.
          val sharedBytes = "shared".toByteArray()
          val shared =
            entry(id = "20260430-090000-deadbeef", previewId = previewId, bytes = sharedBytes)
          localFs.write(shared, sharedBytes)
          git.write(shared, sharedBytes)

          // A git-only render of a different preview.
          val gitOnlyBytes = "git-only".toByteArray()
          val gitOnly =
            entry(
              id = "20260430-100000-99999999",
              previewId = "com.example.Y",
              bytes = gitOnlyBytes,
            )
          git.write(gitOnly, gitOnlyBytes)

          val manager =
            HistoryManager(sources = listOf(localFs, git), module = ":t", gitProvenance = null)

          val all = manager.list(HistoryFilter())
          assertEquals(2, all.totalCount)
          assertEquals(
            "fs",
            all.entries.first { it.id == shared.id }.source.kind,
            "shared render surfaces from LocalFs (priority 0)",
          )
          assertEquals("git", all.entries.first { it.previewId == "com.example.Y" }.source.kind)

          val gitPage = manager.list(HistoryFilter(sourceKind = "git"))
          assertEquals(2, gitPage.totalCount)
          assertTrue(gitPage.entries.all { it.source.kind == "git" })

          val fsPage = manager.list(HistoryFilter(sourceKind = "fs"))
          assertEquals(1, fsPage.totalCount)
          assertEquals(shared.id, fsPage.entries.single().id)
        } finally {
          historyDir.toFile().deleteRecursively()
        }
      }

      test("reads legacy index format as fallback") {
        // A ref written under the legacy read-only format (`_index.jsonl` + `<id>.{png,json}`) must
        // keep reading via the fallback, even though the writer now emits the git-as-the-log
        // layout.
        val e =
          entry(
            id = "20260430-100000-aaaaaaaa",
            previewId = "com.example.Legacy",
            bytes = "x".toByteArray(),
          )
        val dir = "com.example.Legacy"
        val pngSha = hashObject("x".toByteArray())
        val sidecarSha =
          hashObject(
            json.encodeToString(HistoryEntry.serializer(), e).toByteArray(StandardCharsets.UTF_8),
          )
        val sub =
          mktree("100644 blob $pngSha\t${e.id}.png\n100644 blob $sidecarSha\t${e.id}.json\n")
        val indexSha =
          hashObject(
            (json.encodeToString(HistoryEntry.serializer(), e) + "\n").toByteArray(
              StandardCharsets.UTF_8,
            ),
          )
        val root = mktree("040000 tree $sub\t$dir\n100644 blob $indexSha\t_index.jsonl\n")
        val commit = commitTree(root, parent = null, message = "legacy")
        runOk("git", "-C", repoRoot.toString(), "update-ref", ref, commit)

        val src = source(SyncModeOf.READ_ONLY)
        val page = src.list(HistoryFilter())
        assertEquals(1, page.totalCount)
        assertEquals(e.id, page.entries[0].id)
        assertEquals("git", page.entries[0].source.kind)

        val read = src.read(e.id, includeBytes = true)
        assertNotNull(read)
        assertEquals("x", String(read!!.pngBytes!!))
      }

      // -------------------------------------------------------------------------
      // H10-read — on-demand ref serving through HistoryManager (issue #1872)
      // -------------------------------------------------------------------------
      test("on demand ref serves unconfigured branch through manager") {
        // Populate the reporting branch via the WRITE_LOCAL writer (dogfood), with two previews.
        val writer = source(SyncModeOf.WRITE_LOCAL)
        val bytesA = "render-A".toByteArray()
        val bytesB = "render-B".toByteArray()
        val entryA =
          entry(id = "20260430-101200-aaaaaaaa", previewId = "com.example.A", bytes = bytesA)
        val entryB =
          entry(id = "20260430-101300-bbbbbbbb", previewId = "com.example.B", bytes = bytesB)
        assertEquals(WriteResult.WRITTEN, writer.write(entryA, bytesA))
        assertEquals(WriteResult.WRITTEN, writer.write(entryB, bytesB))

        val localDir = Files.createTempDirectory("on-demand-localfs")
        try {
          // The branch is deliberately NOT in `gitRefs` — it's only reachable on demand via `ref`.
          val manager =
            HistoryManager.forLocalFsAndGitRefs(
              historyDir = localDir,
              module = ":t",
              gitProvenance = null,
              gitRefs = emptyList(),
              repoRoot = repoRoot,
              warnEmitter = warnEmitter,
            )

          // Without `ref`, only the (empty) configured local source is consulted — the branch is
          // unseen.
          assertEquals(0, manager.list(HistoryFilter()).totalCount)
          assertNull(manager.read(entryA.id, includeBytes = false))

          // With `ref`, the listing is served on-demand from that branch, stamped as a git source.
          val page = manager.list(HistoryFilter(ref = ref))
          assertEquals(2, page.totalCount)
          assertTrue(page.entries.all { it.source.kind == "git" })
          // Commit-walk ids are `<shortCommit>:<previewId>`; match on the stable previewId.
          assertEquals(
            setOf("com.example.A", "com.example.B"),
            page.entries.map { it.previewId }.toSet(),
          )

          // Other filter dimensions still apply within the ref's entries.
          val narrowed = manager.list(HistoryFilter(ref = ref, previewId = "com.example.A"))
          assertEquals(1, narrowed.totalCount)
          assertEquals("com.example.A", narrowed.entries.single().previewId)

          // A ref-scoped read resolves the bytes by the timeline id; an id without a ref stays
          // invisible.
          val aId = narrowed.entries.single().id
          val read = manager.read(aId, includeBytes = true, ref = ref)
          assertNotNull(read)
          assertEquals("render-A", String(read!!.pngBytes!!))
          assertEquals("git", read.entry.source.kind)
          assertNull(manager.read(aId, includeBytes = false))
        } finally {
          localDir.toFile().deleteRecursively()
        }
      }

      test("on demand ref without factory yields empty") {
        // A manager with no git-ref factory (no repo root — fake-mode/test paths) must tolerate a
        // `ref`
        // request: it returns empty / null rather than throwing or falling back to configured
        // sources.
        val manager = HistoryManager(sources = emptyList(), module = ":t", gitProvenance = null)
        assertEquals(0, manager.list(HistoryFilter(ref = ref)).totalCount)
        assertNull(manager.read("any-id", includeBytes = false, ref = ref))
      }

      // -------------------------------------------------------------------------
      // WRITE_PUSH (#1880) — push to a local bare remote; auth remotes can't run in CI.
      // -------------------------------------------------------------------------
      test("write push publishes the ref to the remote") {
        val bare = setUpBareRemote()
        val src = source(SyncModeOf.WRITE_PUSH)
        val bytes = "render-A".toByteArray()
        val e = entry(id = "20260430-101200-aaaaaaaa", previewId = "com.example.A", bytes = bytes)
        assertEquals(WriteResult.WRITTEN, src.write(e, bytes))

        // The local ref has it...
        assertEquals(1, src.list(HistoryFilter()).totalCount)
        // ...and the push landed it on the remote too.
        val remoteTree = capture("git", "--git-dir=$bare", "ls-tree", "-r", "--name-only", ref)
        assertTrue(remoteTree.contains("com.example.A/entry.json"))
        assertTrue(remoteTree.contains("com.example.A/render.png"))
        assertEquals(0, warnCount.get(), "no push warning on success")
      }

      test("write push retries on a race without clobbering") {
        val bare = setUpBareRemote()
        val src = source(SyncModeOf.WRITE_PUSH)

        // Two clean pushes of different previews advance the remote to an X+Z tip.
        val x =
          entry(
            id = "20260430-100000-aaaaaaaa",
            previewId = "com.example.X",
            bytes = "x".toByteArray(),
          )
        assertEquals(WriteResult.WRITTEN, src.write(x, "x".toByteArray()))
        val z =
          entry(
            id = "20260430-100100-bbbbbbbb",
            previewId = "com.example.Z",
            bytes = "z".toByteArray(),
          )
        assertEquals(WriteResult.WRITTEN, src.write(z, "z".toByteArray()))

        // Simulate a competing writer: rewind the LOCAL ref to the X-only commit so the next push
        // is a
        // non-fast-forward against the remote's X+Z tip (the remote keeps X+Z).
        val xOnly = capture("git", "-C", repoRoot.toString(), "rev-parse", "$ref~1").trim()
        runOk("git", "-C", repoRoot.toString(), "update-ref", ref, xOnly)

        val y =
          entry(
            id = "20260430-100200-cccccccc",
            previewId = "com.example.Y",
            bytes = "y".toByteArray(),
          )
        assertEquals(WriteResult.WRITTEN, src.write(y, "y".toByteArray()))

        // The retry fetched the remote tip and replayed Y on top — all three previews survive on
        // the
        // remote, with no clobber and no warning.
        val remoteTree = capture("git", "--git-dir=$bare", "ls-tree", "-r", "--name-only", ref)
        assertTrue(remoteTree.contains("com.example.X/entry.json"), "X kept")
        assertTrue(remoteTree.contains("com.example.Z/entry.json"), "Z (the competing render) kept")
        assertTrue(remoteTree.contains("com.example.Y/entry.json"), "Y landed via retry")
        assertEquals(0, warnCount.get(), "race resolved without warning")
      }

      test("write push degrades to one warning without a remote") {
        // No `origin` configured: the push (and the fetch retry) fail, but the render is unaffected
        // and
        // the local commit still lands.
        val src = source(SyncModeOf.WRITE_PUSH)
        val bytes = "render".toByteArray()
        val e = entry(id = "20260430-101200-aaaaaaaa", previewId = "com.example.A", bytes = bytes)
        assertEquals(WriteResult.WRITTEN, src.write(e, bytes))
        assertEquals(1, src.list(HistoryFilter()).totalCount, "local commit still made")
        assertEquals(1, warnCount.get(), "one-time push warning")
        assertTrue(warnLog.contains("could not push"))
      }

      test("write push publishes pending commits on a later dedup") {
        // First render commits locally but the push fails — no remote yet (one warning).
        val src = source(SyncModeOf.WRITE_PUSH)
        val bytes = "render-A".toByteArray()
        val e = entry(id = "20260430-101200-aaaaaaaa", previewId = "com.example.A", bytes = bytes)
        assertEquals(WriteResult.WRITTEN, src.write(e, bytes))
        assertEquals(1, warnCount.get())

        // The remote becomes available; an unchanged render dedups locally but must still publish
        // the
        // pending local commit (#1880 review) — not strand it until the pixels change.
        val bare = setUpBareRemote()
        assertEquals(WriteResult.SKIPPED_DUPLICATE, src.write(e, bytes))
        val remoteTree = capture("git", "--git-dir=$bare", "ls-tree", "-r", "--name-only", ref)
        assertTrue(
          remoteTree.contains("com.example.A/entry.json"),
          "dedup'd render still published the pending commit",
        )
        assertEquals(1, warnCount.get(), "no new warning once the push succeeds")
      }

      // -------------------------------------------------------------------------
      // Debounce / burst coalescing (#1882)
      // -------------------------------------------------------------------------
      test("debounce coalesces a burst into one commit flushed on close") {
        // A long window that won't fire during the test — close() forces the flush, proving both
        // coalescing (3 writes → 1 commit) and flush-on-shutdown together.
        val src = source(SyncModeOf.WRITE_LOCAL, debounceMs = 10_000)
        src.write(
          entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray()),
          "a".toByteArray(),
        )
        src.write(
          entry("20260430-100001-bbbbbbbb", "com.example.B", "b".toByteArray()),
          "b".toByteArray(),
        )
        src.write(
          entry("20260430-100002-cccccccc", "com.example.C", "c".toByteArray()),
          "c".toByteArray(),
        )

        src.close() // flush the buffered batch

        assertEquals(1, refCommitCount(), "burst coalesced into a single commit")
        val tree = capture("git", "-C", repoRoot.toString(), "ls-tree", "-r", "--name-only", ref)
        assertTrue(tree.contains("com.example.A/entry.json"))
        assertTrue(tree.contains("com.example.B/entry.json"))
        assertTrue(tree.contains("com.example.C/entry.json"))
      }

      test("debounce scheduler flushes after the window") {
        val src = source(SyncModeOf.WRITE_LOCAL, debounceMs = 150)
        try {
          src.write(
            entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray()),
            "a".toByteArray(),
          )
          src.write(
            entry("20260430-100001-bbbbbbbb", "com.example.B", "b".toByteArray()),
            "b".toByteArray(),
          )
          Thread.sleep(900) // > window + commit time; the daemon thread flushes on its own
          assertEquals(1, refCommitCount(), "scheduled flush produced one commit")
          val tree = capture("git", "-C", repoRoot.toString(), "ls-tree", "-r", "--name-only", ref)
          assertTrue(tree.contains("com.example.A/entry.json"))
          assertTrue(tree.contains("com.example.B/entry.json"))
        } finally {
          src.close()
        }
      }

      test("debounce keeps the latest render for a repeated preview") {
        val src = source(SyncModeOf.WRITE_LOCAL, debounceMs = 10_000)
        val previewId = "com.example.A"
        src.write(
          entry("20260430-100000-aaaaaaaa", previewId, "v1".toByteArray()),
          "v1".toByteArray(),
        )
        src.write(
          entry("20260430-100001-bbbbbbbb", previewId, "v2".toByteArray()),
          "v2".toByteArray(),
        )
        src.close()

        assertEquals(1, refCommitCount())
        val page = src.list(HistoryFilter())
        assertEquals(1, page.totalCount)
        val read = src.read(page.entries[0].id, includeBytes = true)
        assertNotNull(read)
        assertEquals("v2", String(read!!.pngBytes!!), "latest render wins in the coalesced batch")
      }

      test("debounce dedups an unchanged render returning skipped") {
        // A duplicate render must report SKIPPED even while debounced, so recordRender doesn't emit
        // a
        // phantom `historyAdded` (#1882 review).
        val src = source(SyncModeOf.WRITE_LOCAL, debounceMs = 10_000)
        val e = entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray())
        assertEquals(WriteResult.WRITTEN, src.write(e, "a".toByteArray()))
        // Identical render in the same window dedups against the buffered one.
        assertEquals(WriteResult.SKIPPED_DUPLICATE, src.write(e, "a".toByteArray()))
        src.close()
        assertEquals(1, refCommitCount())
        // Once committed, an identical render dedups against the ref tip too.
        assertEquals(WriteResult.SKIPPED_DUPLICATE, src.write(e, "a".toByteArray()))
        src.close()
        assertEquals(1, refCommitCount())
      }

      test("debounce latest wins skips a round trip back to current") {
        // Burst v2 then back to v1 against a branch already at v1 ⇒ no net change, no stale v2
        // committed
        // (#1882 review).
        val src = source(SyncModeOf.WRITE_LOCAL, debounceMs = 10_000)
        val previewId = "com.example.A"
        assertEquals(
          WriteResult.WRITTEN,
          src.write(
            entry("20260430-100000-aaaaaaaa", previewId, "v1".toByteArray()),
            "v1".toByteArray(),
          ),
        )
        src.close()
        assertEquals(1, refCommitCount())

        src.write(
          entry("20260430-100001-bbbbbbbb", previewId, "v2".toByteArray()),
          "v2".toByteArray(),
        )
        src.write(
          entry("20260430-100002-cccccccc", previewId, "v1".toByteArray()),
          "v1".toByteArray(),
        )
        src.close()

        assertEquals(1, refCommitCount(), "net-no-change burst makes no commit")
        val read = src.read(src.list(HistoryFilter()).entries[0].id, includeBytes = true)
        assertEquals("v1", String(read!!.pngBytes!!), "branch stays at v1")
      }

      test("debounce write push pushes the coalesced batch on close") {
        val bare = setUpBareRemote()
        val src = source(SyncModeOf.WRITE_PUSH, debounceMs = 10_000)
        src.write(
          entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray()),
          "a".toByteArray(),
        )
        src.write(
          entry("20260430-100001-bbbbbbbb", "com.example.B", "b".toByteArray()),
          "b".toByteArray(),
        )
        src.close()

        val remoteTree = capture("git", "--git-dir=$bare", "ls-tree", "-r", "--name-only", ref)
        assertTrue(remoteTree.contains("com.example.A/entry.json"), "batch pushed to the remote")
        assertTrue(remoteTree.contains("com.example.B/entry.json"))
        assertEquals(0, warnCount.get(), "no push warning on success")
      }

      test("clean on branch records a clean render on the tracked branch") {
        onBranch("main")
        val src = source(SyncModeOf.WRITE_LOCAL, publishPolicy = PolicyOf.CLEAN_ON_BRANCH)
        val e = entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray())
        assertEquals(WriteResult.WRITTEN, src.write(e, "a".toByteArray()))
        assertEquals(1, src.list(HistoryFilter()).totalCount)
      }

      test("clean on branch skips a dirty render") {
        onBranch("main")
        dirtyWorkingTree()
        val src = source(SyncModeOf.WRITE_LOCAL, publishPolicy = PolicyOf.CLEAN_ON_BRANCH)
        val e = entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray())
        assertEquals(WriteResult.SKIPPED_DUPLICATE, src.write(e, "a".toByteArray()))
        assertEquals(0, src.list(HistoryFilter()).totalCount, "dirty render kept off the branch")
      }

      test("clean on branch skips an off branch render") {
        onBranch("feature-x")
        val src = source(SyncModeOf.WRITE_LOCAL, publishPolicy = PolicyOf.CLEAN_ON_BRANCH)
        val e = entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray())
        assertEquals(WriteResult.SKIPPED_DUPLICATE, src.write(e, "a".toByteArray()))
        assertEquals(
          0,
          src.list(HistoryFilter()).totalCount,
          "off-branch render kept off the branch",
        )
      }

      test("clean on branch reads live dirtiness not stale provenance") {
        // #1922 review: a save-loop can carry a stale clean snapshot (entry.git dirty=false) into a
        // render of a now-dirty tree. The gate must read the tree *now* and still skip it.
        onBranch("main")
        dirtyWorkingTree()
        val src = source(SyncModeOf.WRITE_LOCAL, publishPolicy = PolicyOf.CLEAN_ON_BRANCH)
        val staleClean =
          entry(
            "20260430-100000-aaaaaaaa",
            "com.example.A",
            "a".toByteArray(),
            git = GitInfo(branch = "main", dirty = false),
          )
        assertEquals(WriteResult.SKIPPED_DUPLICATE, src.write(staleClean, "a".toByteArray()))
        assertEquals(
          0,
          src.list(HistoryFilter()).totalCount,
          "stale-clean provenance doesn't admit a dirty render",
        )
      }

      test("clean on branch ignores history artifacts when checking dirtiness") {
        // #1923 review: HistoryManager writes the local FS archive (under
        // .compose-preview-history/)
        // before this git source, so a fresh `git status` sees those just-written files. If the
        // history dir isn't gitignored that churn must NOT count as "dirty" and self-block curation
        // —
        // only a change to *real* source content should.
        onBranch("main")
        val historyDir = repoRoot.resolve(".compose-preview-history")
        Files.createDirectories(historyDir)
        Files.writeString(historyDir.resolve("20260430-100000-aaaaaaaa.png"), "fs-archive-render")
        val src = source(SyncModeOf.WRITE_LOCAL, publishPolicy = PolicyOf.CLEAN_ON_BRANCH)
        val e = entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray())
        assertEquals(WriteResult.WRITTEN, src.write(e, "a".toByteArray()))
        assertEquals(1, src.list(HistoryFilter()).totalCount, "history churn alone isn't dirty")
      }

      test("clean on branch ignores a legacy history dir in another module") {
        // #3407: the archive now defaults to the user cache, so `cacheDir.parent` is outside the
        // repo
        // and the relative-path check can't help. A pre-#3407 in-tree archive under ANOTHER module
        // is
        // still not the user's edit — only the name check keeps it from self-blocking curation.
        onBranch("main")
        // The module dir must be tracked, else `git status --porcelain` collapses the whole
        // untracked
        // subtree to `?? feature/` and never mentions the archive at all.
        val moduleDir = repoRoot.resolve("feature/ui")
        Files.createDirectories(moduleDir)
        Files.writeString(moduleDir.resolve("Screen.kt"), "// source")
        runOk("git", "-C", repoRoot.toString(), "add", "feature/ui/Screen.kt")
        runOk("git", "-C", repoRoot.toString(), "commit", "-m", "add module")
        val legacy = moduleDir.resolve(".compose-preview-history")
        Files.createDirectories(legacy)
        Files.writeString(legacy.resolve("20260430-100000-aaaaaaaa.png"), "fs-archive-render")
        val src = source(SyncModeOf.WRITE_LOCAL, publishPolicy = PolicyOf.CLEAN_ON_BRANCH)
        val e = entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray())
        assertEquals(WriteResult.WRITTEN, src.write(e, "a".toByteArray()))
        assertEquals(
          1,
          src.list(HistoryFilter()).totalCount,
          "a sibling module's history churn isn't dirty",
        )
      }

      test("clean on branch skips when real content dirty despite history artifacts") {
        // The flip side: history artifacts are ignored, but a real source edit alongside them still
        // marks the tree dirty and keeps the render off the branch.
        onBranch("main")
        val historyDir = repoRoot.resolve(".compose-preview-history")
        Files.createDirectories(historyDir)
        Files.writeString(historyDir.resolve("20260430-100000-aaaaaaaa.png"), "fs-archive-render")
        dirtyWorkingTree()
        val src = source(SyncModeOf.WRITE_LOCAL, publishPolicy = PolicyOf.CLEAN_ON_BRANCH)
        val e = entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray())
        assertEquals(WriteResult.SKIPPED_DUPLICATE, src.write(e, "a".toByteArray()))
        assertEquals(0, src.list(HistoryFilter()).totalCount, "real dirty content still blocks")
      }

      test("policy all records dirty and off branch renders") {
        onBranch("feature-x")
        dirtyWorkingTree()
        val src = source(SyncModeOf.WRITE_LOCAL, publishPolicy = PolicyOf.ALL)
        val e = entry("20260430-100000-aaaaaaaa", "com.example.A", "a".toByteArray())
        assertEquals(WriteResult.WRITTEN, src.write(e, "a".toByteArray()))
        assertEquals(1, src.list(HistoryFilter()).totalCount, "ALL keeps today's behaviour")
      }
    }
}

// Alias so the tests read clearly without importing the nested enum at call sites.
private object SyncModeOf {
  val READ_ONLY = GitRefHistorySource.SyncMode.READ_ONLY
  val WRITE_LOCAL = GitRefHistorySource.SyncMode.WRITE_LOCAL
  val WRITE_PUSH = GitRefHistorySource.SyncMode.WRITE_PUSH
}

private object PolicyOf {
  val ALL = GitRefHistorySource.PublishPolicy.ALL
  val CLEAN_ON_BRANCH = GitRefHistorySource.PublishPolicy.CLEAN_ON_BRANCH
}

private val ref = "refs/heads/preview/main"

private val json = Json {
  ignoreUnknownKeys = true
  encodeDefaults = false
}

private fun capture(vararg args: String): String {
  val pb = ProcessBuilder(args.toList()).redirectErrorStream(false).start()
  val out = pb.inputStream.readBytes()
  require(pb.waitFor(15, TimeUnit.SECONDS)) { "${args.joinToString(" ")} timed out" }
  require(pb.exitValue() == 0) { "${args.joinToString(" ")} failed" }
  return String(out, StandardCharsets.UTF_8)
}

private fun runOk(vararg args: String) {
  val pb = ProcessBuilder(args.toList()).redirectErrorStream(true).start()
  require(pb.waitFor(15, TimeUnit.SECONDS)) { "${args.joinToString(" ")} timed out" }
  if (pb.exitValue() != 0) {
    error("${args.joinToString(" ")} failed: ${pb.inputStream.bufferedReader().readText()}")
  }
}

private fun gitAvailable(): Boolean =
  try {
    val pb = ProcessBuilder("git", "--version").redirectErrorStream(true).start()
    pb.waitFor(5, TimeUnit.SECONDS) && pb.exitValue() == 0
  } catch (_: Throwable) {
    false
  }
