package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit tests for [ClasspathFingerprint] — Tier-1 dirty detection (DESIGN § 8). Pins the documented
 * properties of both hashes:
 *
 * - **Cheap hash** is sensitive to file *bytes* (so a comment-only edit IS detected — the classpath
 *   hash then catches it as a false alarm and the daemon stays running).
 * - **Classpath hash** is sensitive to `(absolutePath, length, lastModified)` only — a JAR being
 *   re-resolved on disk (different mtime) flips the hash without reading bytes.
 * - Both are deterministic across calls when the inputs are unchanged.
 * - SHA-256 hex output (64 chars).
 */
val ClasspathFingerprintTest by testSuite {
  testFixture {
    object {
      val tmp: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tmp.deleteRecursively() }
    .asContextForEach {
      test("cheap hash is deterministic") {
        val a = tmp.resolve("a.toml").apply { createNewFile() }.apply { writeText("foo = 1\n") }
        val b =
          tmp.resolve("b.gradle.kts").apply { createNewFile() }.apply { writeText("plugins {}\n") }
        val fp1 =
          ClasspathFingerprint(cheapSignalFiles = listOf(a, b), classpathEntries = emptyList())
        val fp2 =
          ClasspathFingerprint(cheapSignalFiles = listOf(a, b), classpathEntries = emptyList())
        val h1 = fp1.cheapHash()
        val h2 = fp2.cheapHash()
        assertEquals(h1, h2, "cheap hash must be stable across instances over the same disk state")
        assertEquals(
          ClasspathFingerprint.SHA_256_HEX_LENGTH,
          h1.length,
          "cheap hash must be SHA-256 hex",
        )
      }

      test("cheap hash changes when file bytes change") {
        val a = tmp.resolve("a.toml").apply { createNewFile() }.apply { writeText("foo = 1\n") }
        val fp = ClasspathFingerprint(cheapSignalFiles = listOf(a), classpathEntries = emptyList())
        val before = fp.cheapHash()
        a.writeText("foo = 2\n")
        val after = fp.cheapHash()
        assertNotEquals(
          before,
          after,
          "editing a cheap-signal file's bytes must drift the cheap hash",
        )
      }

      test("cheap hash handles missing files") {
        val present =
          tmp.resolve("present.toml").apply { createNewFile() }.apply { writeText("x = 1\n") }
        val ghost = File(tmp, "ghost.toml") // never created
        val fp =
          ClasspathFingerprint(
            cheapSignalFiles = listOf(present, ghost),
            classpathEntries = emptyList(),
          )
        val before = fp.cheapHash()
        assertEquals(ClasspathFingerprint.SHA_256_HEX_LENGTH, before.length)
        // Creating the ghost must drift the hash.
        ghost.writeText("y = 2\n")
        val after = fp.cheapHash()
        assertNotEquals(before, after)
      }

      test("classpath hash is deterministic") {
        val jar =
          tmp.resolve("a.jar").apply { createNewFile() }.apply { writeBytes(ByteArray(128) { 1 }) }
        val cls = tmp.resolve("classes").apply { mkdirs() }
        val fp =
          ClasspathFingerprint(cheapSignalFiles = emptyList(), classpathEntries = listOf(jar, cls))
        val h1 = fp.classpathHash()
        val h2 = fp.classpathHash()
        assertEquals(h1, h2, "classpath hash must be stable")
        assertEquals(ClasspathFingerprint.SHA_256_HEX_LENGTH, h1.length)
      }

      test("classpath hash drifts when jar mtime changes") {
        val jar =
          tmp.resolve("a.jar").apply { createNewFile() }.apply { writeBytes(ByteArray(128) { 1 }) }
        val fp =
          ClasspathFingerprint(cheapSignalFiles = emptyList(), classpathEntries = listOf(jar))
        val before = fp.classpathHash()
        // Force a fresh mtime — the FS resolution is millisecond-level on most modern Linux +
        // macOS;
        // sleep 50ms to ensure the new value differs from the original.
        Thread.sleep(50)
        jar.setLastModified(System.currentTimeMillis())
        val after = fp.classpathHash()
        assertNotEquals(
          before,
          after,
          "changing a classpath JAR's mtime must drift the classpath hash",
        )
      }

      test("classpath hash drifts when jar size changes") {
        val jar =
          tmp.resolve("a.jar").apply { createNewFile() }.apply { writeBytes(ByteArray(128) { 1 }) }
        val fp =
          ClasspathFingerprint(cheapSignalFiles = emptyList(), classpathEntries = listOf(jar))
        val before = fp.classpathHash()
        jar.writeBytes(ByteArray(256) { 1 })
        val after = fp.classpathHash()
        assertNotEquals(
          before,
          after,
          "changing a classpath JAR's size must drift the classpath hash",
        )
      }

      test("snapshot packages both hashes") {
        val a = tmp.resolve("a.toml").apply { createNewFile() }.apply { writeText("foo = 1\n") }
        val jar =
          tmp.resolve("a.jar").apply { createNewFile() }.apply { writeBytes(ByteArray(8) { 1 }) }
        val fp = ClasspathFingerprint(cheapSignalFiles = listOf(a), classpathEntries = listOf(jar))
        val snap = fp.snapshot()
        assertNotNull(snap)
        assertEquals(fp.cheapHash(), snap.cheapHash)
        assertEquals(fp.classpathHash(), snap.classpathHash)
      }

      test("parses sysprop with path separator") {
        val a = File("/abs/gradle/libs.versions.toml").absoluteFile
        val b = File("/abs/build.gradle.kts").absoluteFile
        val value = listOf(a, b).joinToString(File.pathSeparator) { it.absolutePath }
        val parsed = ClasspathFingerprint.parseCheapSignalFilesSysprop(value)
        assertEquals(2, parsed.size)
        assertEquals(a.absolutePath, parsed[0].absolutePath)
        assertEquals(b.absolutePath, parsed[1].absolutePath)
      }

      test("parses empty sysprop to empty list") {
        assertTrue(ClasspathFingerprint.parseCheapSignalFilesSysprop(null).isEmpty())
        assertTrue(ClasspathFingerprint.parseCheapSignalFilesSysprop("").isEmpty())
        assertTrue(ClasspathFingerprint.parseCheapSignalFilesSysprop("   ").isEmpty())
      }

      test("cheap hash microbenchmark bounded") {
        // Realistic project: 50 build.gradle.kts files at ~2KB each. We assert the cheap recompute
        // stays well under 100ms (DESIGN § 8 — "few ms even for a large project"). Test runs on the
        // dev box; CI may be slower but 100ms is a generous ceiling that catches a real perf
        // regression without flap.
        val files =
          (1..50).map { i ->
            tmp
              .resolve("build-$i.gradle.kts")
              .apply { createNewFile() }
              .apply {
                writeBytes(ByteArray(2048) { (it and 0xFF).toByte() })
              }
          }
        val fp = ClasspathFingerprint(cheapSignalFiles = files, classpathEntries = emptyList())
        // Warm — first call pays JIT + MessageDigest init.
        fp.cheapHash()
        val start = System.nanoTime()
        repeat(10) { fp.cheapHash() }
        val tookMsTotal = (System.nanoTime() - start) / 1_000_000
        System.err.println(
          "ClasspathFingerprintTest.cheap_hash_microbenchmark_bounded: 50 files × 2KB × 10 iters = ${tookMsTotal}ms",
        )
        assertTrue(
          tookMsTotal < 1_000,
          "cheap hash should recompute fast — 50 files × 2KB × 10 iters in ${tookMsTotal}ms",
        )
      }
    }
}
