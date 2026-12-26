package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** [CompileActivity], which the sandbox pool's background boot waits on. */
val CompileActivityTest by testSuite {
  testFixture {
    object {
        fun reset() {
          CompileActivity.resetForTest()
        }
      }
      .apply { reset() }
  }
    .asContextForEach {
      test(
        "nothing compiling and nothing compiled means no wait",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 10_000.milliseconds),
      ) {
        assertFalse(CompileActivity.isActive)
        assertEquals(0L, CompileActivity.awaitQuiet(quietMs = 5_000, maxWaitMs = 5_000))
      }

      test(
        "waits for a running compile and then the quiet period",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 10_000.milliseconds),
      ) {
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val compile = thread {
          CompileActivity.during {
            inside.countDown()
            release.await()
          }
        }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        assertTrue(CompileActivity.isActive)
        var waitedMs = -1L
        var returnedAt = 0L
        val waiter = thread {
          waitedMs = CompileActivity.awaitQuiet(quietMs = 300, maxWaitMs = 8_000)
          returnedAt = System.nanoTime()
        }
        Thread.sleep(400)
        assertTrue(waiter.isAlive, "must not return while the compile runs")
        val endedAt = System.nanoTime()
        release.countDown()
        compile.join()
        waiter.join(5_000)
        assertFalse(waiter.isAlive)
        assertFalse(CompileActivity.isActive)
        assertTrue(waitedMs >= 400, "waited $waitedMs ms")
        val afterEndMs = (returnedAt - endedAt) / 1_000_000
        assertTrue(afterEndMs >= 250, "returned $afterEndMs ms after the compile ended")
      }

      test(
        "a recent compile holds the waiter for the rest of the quiet period",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 10_000.milliseconds),
      ) {
        CompileActivity.during {}
        val waitedMs = CompileActivity.awaitQuiet(quietMs = 300, maxWaitMs = 5_000)
        assertTrue(waitedMs in 200..2_000, "waited $waitedMs ms")
        assertEquals(0L, CompileActivity.awaitQuiet(quietMs = 300, maxWaitMs = 5_000))
      }

      test(
        "a compile that never ends holds the waiter only until the cap",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 10_000.milliseconds),
      ) {
        val release = CountDownLatch(1)
        val inside = CountDownLatch(1)
        val compile = thread {
          CompileActivity.during {
            inside.countDown()
            release.await()
          }
        }
        try {
          assertTrue(inside.await(5, TimeUnit.SECONDS))
          val waitedMs = CompileActivity.awaitQuiet(quietMs = 0, maxWaitMs = 300)
          assertTrue(waitedMs in 250..3_000, "waited $waitedMs ms")
          assertEquals(0L, CompileActivity.awaitQuiet(quietMs = 0, maxWaitMs = 0))
        } finally {
          release.countDown()
          compile.join()
        }
      }

      test(
        "a throwing compile still ends",
        testConfig = TestConfig.testScope(isEnabled = true, timeout = 10_000.milliseconds),
      ) {
        runCatching { CompileActivity.during { error("boom") } }
        assertFalse(CompileActivity.isActive)
      }
    }
}
