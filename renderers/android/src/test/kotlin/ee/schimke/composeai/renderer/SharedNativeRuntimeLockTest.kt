package ee.schimke.composeai.renderer

import de.infix.testBalloon.framework.core.testSuite
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Concurrency contract of the cache lock. Deliberately a plain JVM test rather than a Robolectric
 * one: the bug it covers is that a `FileLock` is held per *JVM*, so two Robolectric sandboxes
 * initializing the cache at once used to get `OverlappingFileLockException` — an unchecked
 * exception `ensureLoaded`'s `IOException | ReflectiveOperationException` catch does not cover, so
 * it escaped raw instead of as the intended `AssertionError`.
 */
val SharedNativeRuntimeLockTest by testSuite {
  test("concurrent callers serialize instead of overlapping the file lock") {
    val lockPath = Files.createTempDirectory("cache-lock").resolve("runtime.lock")
    val threads = 8
    val start = CyclicBarrier(threads)
    val done = CountDownLatch(threads)
    val concurrent = AtomicInteger()
    val peak = AtomicInteger()
    val completed = AtomicInteger()
    val failure = AtomicReference<Throwable>()

    repeat(threads) {
      Thread {
        try {
          start.await()
          SharedNativeRuntimeLoader.withExclusiveCacheLock(lockPath) {
            peak.accumulateAndGet(concurrent.incrementAndGet(), ::maxOf)
            // Long enough that an overlapping acquisition would land inside this window.
            Thread.sleep(25)
            concurrent.decrementAndGet()
            completed.incrementAndGet()
          }
        } catch (t: Throwable) {
          failure.compareAndSet(null, t)
        } finally {
          done.countDown()
        }
      }
        .apply { isDaemon = true }
        .start()
    }

    assertTrue(done.await(60, TimeUnit.SECONDS), "threads did not finish")
    assertNull(failure.get(), "a caller failed: ${failure.get()}")
    assertEquals(threads, completed.get())
    assertEquals(1, peak.get(), "callers overlapped inside the lock")
  }

  test("the lock is released when the body throws") {
    val lockPath = Files.createTempDirectory("cache-lock").resolve("runtime.lock")

    runCatching {
      SharedNativeRuntimeLoader.withExclusiveCacheLock<Unit>(lockPath) {
        throw java.io.IOException("boom")
      }
    }

    // A leaked lock would make this second acquisition throw rather than return.
    val second = SharedNativeRuntimeLoader.withExclusiveCacheLock(lockPath) { "ok" }
    assertEquals("ok", second)
  }
}
