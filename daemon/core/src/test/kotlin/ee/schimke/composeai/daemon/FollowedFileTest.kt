package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val FollowedFileTest by testSuite {
  testFixture {
    object {
        lateinit var file: File

        var reads = 0

        val failures = mutableListOf<Throwable>()

        fun setUp() {
          file = Files.createTempFile("followed-file", ".txt").toFile()
        }

        fun tearDown() {
          file.delete()
        }

        fun write(text: String, modified: Long) {
          file.writeText(text)
          Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(modified))
        }

        fun followed(initial: String): FollowedFile<String> =
          FollowedFile(
            file = file,
            initial = initial,
            read = {
              reads++
              it.readText().also { text -> check(text != "broken") { "unparseable" } }
            },
            onReadFailed = { failures += it },
          )
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("the first lookup checks the initial value against the file") {
        write("on disk", modified = 1_000_000L)

        assertEquals("on disk", followed(initial = "handed over").current())
      }

      test("an unchanged file is read once") {
        write("A", modified = 1_000_000L)
        val followed = followed(initial = "A")

        followed.current()
        followed.current()

        assertEquals(1, reads)
      }

      test("a rewritten file is read again") {
        write("A", modified = 1_000_000L)
        val followed = followed(initial = "A")
        followed.current()

        write("A and B", modified = 2_000_000L)

        assertEquals("A and B", followed.current())
      }

      test("a file modified inside the racy window is read on every lookup") {
        write("A", modified = System.currentTimeMillis())
        val followed = followed(initial = "A")

        followed.current()
        followed.current()

        assertEquals(2, reads)
      }

      test("a file that does not parse keeps the last value and is tried again") {
        write("A", modified = 1_000_000L)
        val followed = followed(initial = "A")
        followed.current()

        write("broken", modified = 2_000_000L)
        assertEquals("A", followed.current())
        assertEquals(1, failures.size)
        val readsWhileBroken = reads

        // Still broken, unchanged: neither parsed nor reported again.
        assertEquals("A", followed.current())
        assertEquals(readsWhileBroken, reads)
        assertEquals(1, failures.size)

        write("B", modified = 3_000_000L)
        assertEquals("B", followed.current())
      }

      test("a deleted file keeps the last value") {
        write("A", modified = 1_000_000L)
        val followed = followed(initial = "A")
        followed.current()

        assertTrue(file.delete())

        assertEquals("A", followed.current())
        assertTrue(failures.isEmpty())
      }
    }
}
