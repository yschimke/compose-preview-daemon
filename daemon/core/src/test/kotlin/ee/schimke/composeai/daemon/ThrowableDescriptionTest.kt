package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The property that matters: a throwable whose own message is null must still say what went wrong.
 * Each test below fails against the old `"${t.javaClass.simpleName}: ${t.message}"` spelling.
 */
val ThrowableDescriptionTest by testSuite {
  test("renders name and message") {
    assertEquals("IllegalStateException: boom", describeThrowable(IllegalStateException("boom")))
  }

  test("omits the colon when there is no message") {
    // The old spelling produced "IllegalStateException: null" here.
    assertEquals("IllegalStateException", describeThrowable(IllegalStateException()))
  }

  test("blank message is treated as absent") {
    assertEquals("IllegalStateException", describeThrowable(IllegalStateException("   ")))
  }

  /**
   * The real case from the field: `recording/start` reported `ExceptionInInitializerError: null`,
   * which names neither the class that failed to initialise nor why. The cause carries both.
   */
  test("carries the cause of a messageless throwable") {
    val boom = ExceptionInInitializerError(NoClassDefFoundError("kotlinx/coroutines/GlobalScope"))
    assertEquals(
      "ExceptionInInitializerError ← caused by NoClassDefFoundError: kotlinx/coroutines/GlobalScope",
      describeThrowable(boom),
    )
  }

  test("walks several links") {
    val root = IllegalArgumentException("bad arg")
    val mid = RuntimeException("wrapping", root)
    val top = IllegalStateException("outer", mid)
    assertEquals(
      "IllegalStateException: outer ← caused by RuntimeException: wrapping ← " +
        "caused by IllegalArgumentException: bad arg",
      describeThrowable(top),
    )
  }

  /** A long chain is truncated rather than allowed to fill a log line or a protocol field. */
  test("caps depth") {
    var t = RuntimeException("level-0")
    repeat(12) { t = RuntimeException("level-${it + 1}", t) }
    val described = describeThrowable(t)
    assertTrue(described.endsWith("← caused by …"), "must mark the truncation: $described")
    // Four rendered causes after the head, then the ellipsis: five separators in total.
    assertEquals(
      5,
      described.split("← caused by ").size - 1,
      "head + 4 causes + the truncation marker",
    )
    assertTrue(described.startsWith("RuntimeException: level-12"), "head must survive: $described")
  }

  /** A cause cycle must terminate rather than spin. */
  test("terminates on a cycle") {
    val a = RuntimeException("a")
    val b = RuntimeException("b", a)
    a.initCause(b)
    val described = describeThrowable(a)
    assertTrue(described.contains("(cycle)"), "must report the cycle: $described")
  }

  /** An anonymous throwable subclass has an empty `simpleName`; the line must still name it. */
  test("names an anonymous throwable") {
    val anon = object : RuntimeException("anon") {}
    val described = describeThrowable(anon)
    assertTrue(!described.startsWith(":"), "must not start with a bare colon: $described")
    assertTrue(described.contains("anon"), "must carry the message: $described")
  }
}
