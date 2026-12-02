package ee.schimke.composeai.daemon.client

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test

/**
 * A daemon can run code its host did not write, so the frames it sends are bounded before they are
 * read: an oversized one ends the session rather than allocating whatever it asks for.
 */
class DaemonClientFrameLimitsTest {

  @Test
  fun `a frame asking for more than the limit ends the session without allocating it`() {
    // Closing is not enough: without the limit the client would try the allocation, fail with an
    // OutOfMemoryError (or, in a host started with -XX:+ExitOnOutOfMemoryError, exit), and only
    // then close. The refusal has to come first.
    val reported =
      assertClosesOn("Content-Length: 2147483000\r\n\r\n".toByteArray(Charsets.US_ASCII))
    assertThat(reported).contains("over the")
    assertThat(reported).doesNotContain("OutOfMemoryError")
  }

  @Test
  fun `a header line with no end ends the session`() {
    assertThat(assertClosesOn(ByteArray(64 * 1024) { 'a'.code.toByte() }))
      .contains("header line over")
  }

  @Test
  fun `an ordinary frame still arrives`() {
    val input = PipedInputStream(64 * 1024)
    val peer = PipedOutputStream(input)
    val seen = CountDownLatch(1)
    DaemonClient(
        input,
        ByteArrayOutputStream(),
        { method, _ -> if (method == "ping") seen.countDown() },
      )
      .use {
        val body = """{"jsonrpc":"2.0","method":"ping","params":{}}""".toByteArray(Charsets.UTF_8)
        peer.write("Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
        peer.write(body)
        peer.flush()
        assertThat(seen.await(5, TimeUnit.SECONDS)).isTrue()
        peer.close()
      }
  }

  /**
   * Feeds [bytes] to a client, asserts its session closes, and returns what its reader reported.
   */
  private fun assertClosesOn(bytes: ByteArray): String {
    val input = PipedInputStream(128 * 1024)
    val peer = PipedOutputStream(input)
    val closed = CountDownLatch(1)
    val err = ByteArrayOutputStream()
    val previous = System.err
    System.setErr(PrintStream(err, true))
    try {
      DaemonClient(input, ByteArrayOutputStream(), { _, _ -> }, onClose = { closed.countDown() })
        .use {
          try {
            peer.write(bytes)
            peer.flush()
            assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue()
          } finally {
            runCatching { peer.close() }
          }
        }
    } finally {
      System.setErr(previous)
    }
    return err.toString(Charsets.UTF_8)
  }
}
