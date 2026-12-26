package ee.schimke.composeai.daemon.history

import de.infix.testBalloon.framework.core.testSuite
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins the per-render provenance cache ([GitProvenance.snapshot]) — the optimization that keeps
 * history-on-by-default cheap. A render burst must collapse to a single git fetch; once the TTL
 * elapses the next call re-resolves. Uses an injected git runner + clock so it asserts the exact
 * number of `git` invocations without spawning subprocesses or needing a real repo.
 */
val GitProvenanceCacheTest by testSuite {
  test("caches snapshot within ttl and refreshes after expiry") {
    val calls = AtomicInteger(0)
    var nowNanos = 0L
    val provenance =
      GitProvenance(
        workspaceRoot = null,
        env = emptyMap(),
        cacheTtlMs = 1000L,
        nowNanos = { nowNanos },
        gitRunner = countingRunner(calls),
      )
    // Construction resolved the worktree root + remote (2 git calls); none since.
    val afterCtor = calls.get()
    assertEquals(2, afterCtor)

    // First snapshot resolves branch + commit + dirty (3 git calls).
    val first = provenance.snapshot()
    val afterFirst = calls.get()
    assertEquals(afterCtor + 3, afterFirst)
    assertEquals("main", first.second?.branch)
    assertEquals(false, first.second?.dirty)

    // A render burst of 49 more calls within the TTL must not spawn any more git.
    repeat(49) { provenance.snapshot() }
    assertEquals(afterFirst, calls.get(), "burst served from cache")

    // Once the TTL elapses, the next snapshot re-resolves (3 more git calls).
    nowNanos += 1_000_000_000L + 1L
    provenance.snapshot()
    assertEquals(afterFirst + 3, calls.get())
  }

  test("ttl zero disables caching every call resolves") {
    val calls = AtomicInteger(0)
    val provenance =
      GitProvenance(
        workspaceRoot = null,
        env = emptyMap(),
        cacheTtlMs = 0L,
        nowNanos = { 0L }, // clock never advances; caching would otherwise serve a hit forever
        gitRunner = countingRunner(calls),
      )
    val afterCtor = calls.get()
    provenance.snapshot()
    val afterFirst = calls.get()
    provenance.snapshot()
    val afterSecond = calls.get()

    assertTrue(afterFirst > afterCtor)
    // Each snapshot does the same number of git calls — no caching despite the frozen clock.
    assertEquals(afterFirst - afterCtor, afterSecond - afterFirst)
  }
}

/** Fake `git` for a clean repo at /repo on branch main; counts invocations. */
private fun countingRunner(counter: AtomicInteger): (String, List<String>) -> String? = { _, args ->
  counter.incrementAndGet()
  when (args.firstOrNull()) {
    "rev-parse" -> if (args.contains("--show-toplevel")) "/repo" else "deadbeefcafebabe"
    "remote" -> "https://example.com/repo.git"
    "symbolic-ref" -> "main"
    "status" -> "" // clean working tree
    else -> null
  }
}
