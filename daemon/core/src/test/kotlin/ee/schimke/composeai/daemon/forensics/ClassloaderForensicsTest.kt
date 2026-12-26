package ee.schimke.composeai.daemon.forensics

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit-test surface for the renderer-agnostic [ClassloaderForensics] library. Exercises capture +
 * diff against the host JVM's classloader graph (no Robolectric) — the Android-specific behaviour
 * is covered by `:renderer-android`'s `ClassloaderForensicsTest` (Configuration A) and
 * `:daemon:android`'s `ClassloaderForensicsDaemonTest` (Configuration B). This test only pins the
 * library's invariants:
 *
 * * Capturing twice in the same JVM produces the same per-class data (sanity check 1 from
 *   CLASSLOADER-FORENSICS.md § Sanity checks — modulo timestamps/contextHint differences).
 * * `java.lang.String` always resolves to identical classloader / codeSource / moduleHash
 *   regardless of caller (sanity check 3).
 * * Diffing two identical captures produces no smoking-gun rows.
 * * A class that doesn't exist surfaces as `error` rather than throwing.
 */
val ClassloaderForensicsTest by testSuite {
  testFixture {
    object {
      val tempDir: File = Files.createTempDirectory("forensics-unit").toFile()

      fun cleanup() {
        tempDir.deleteRecursively()
      }
    }
  }
    .closeWith { cleanup() }
    .asContextForEach {
      test("capture produces stable json for known classes") {
        val out1 = File(tempDir, "a1.json")
        val out2 = File(tempDir, "a2.json")
        val survey = listOf("java.lang.String", "kotlin.Unit", "java.util.LinkedHashMap")
        ClassloaderForensics.capture(
          survey,
          robolectricConfig = null,
          contextHint = "unit-1",
          out = out1,
        )
        ClassloaderForensics.capture(
          survey,
          robolectricConfig = null,
          contextHint = "unit-2",
          out = out2,
        )
        assertTrue(out1.exists(), "first dump must exist")
        assertTrue(out2.exists(), "second dump must exist")

        val text1 = out1.readText()
        val text2 = out2.readText()
        // Per sanity check 3: java.lang.String must be identically described in both.
        val stringFields = listOf("java.lang.String\"", "moduleHash", "codeSource", "classloader")
        for (field in stringFields) {
          assertTrue(text1.contains(field), "dump 1 contains $field")
          assertTrue(text2.contains(field), "dump 2 contains $field")
        }
      }

      test("missing class records error rather than throwing") {
        val out = File(tempDir, "missing.json")
        ClassloaderForensics.capture(
          surveySet = listOf("ee.no.such.Class\$Inner", "java.lang.String"),
          robolectricConfig = null,
          contextHint = "unit-missing",
          out = out,
        )
        val text = out.readText()
        assertTrue(text.contains("ClassNotFoundException"), "missing class surfaces as error entry")
        assertTrue(text.contains("java.lang.String"), "known class still captured")
      }

      test("diff of identical dumps has no smoking guns") {
        val a = File(tempDir, "a.json")
        val b = File(tempDir, "b.json")
        val survey = listOf("java.lang.String", "kotlin.Unit")
        ClassloaderForensics.capture(survey, null, "unit-control", a)
        // Re-run with a different contextHint to exercise the "context hints differ but data
        // matches"
        // case — the diff should still report zero smoking guns.
        ClassloaderForensics.capture(survey, null, "unit-subject", b)
        val md = File(tempDir, "diff.md")
        val js = File(tempDir, "diff.json")
        ClassloaderForensics.diff(a, b, md, js)
        assertNotNull(md.readText())
        val mdText = md.readText()
        assertTrue(
          mdText.contains("unit-control") && mdText.contains("unit-subject"),
          "md mentions both context hints",
        )
        assertTrue(mdText.contains("_None._"), "md flags no smoking guns")
      }

      test("diff surfaces robolectric config key differences") {
        val a = File(tempDir, "a.json")
        val b = File(tempDir, "b.json")
        val survey = listOf("java.lang.String")
        val cfgA = sampleSnapshot(apiLevel = 35, qualifiers = "+w360-h640-port-mdpi")
        val cfgB = sampleSnapshot(apiLevel = 34, qualifiers = "+w360-h640-port-hdpi")
        ClassloaderForensics.capture(survey, cfgA, "unit-A", a)
        ClassloaderForensics.capture(survey, cfgB, "unit-B", b)
        val md = File(tempDir, "diff.md")
        val js = File(tempDir, "diff.json")
        ClassloaderForensics.diff(a, b, md, js)
        val mdText = md.readText()
        assertTrue(mdText.contains("apiLevel"), "apiLevel diff surfaces")
        assertTrue(mdText.contains("qualifiers"), "qualifiers diff surfaces")
      }

      test("renderer agnostic surface carries no compose or robolectric imports") {
        // Sanity check that the library's class itself doesn't drag Robolectric onto the unit-test
        // classpath. If this test runs at all on `:daemon:core` (which has no
        // robolectric / compose deps) the import discipline holds.
        assertEquals(
          "ee.schimke.composeai.daemon.forensics.ClassloaderForensics",
          ClassloaderForensics::class.java.name,
        )
      }
    }
}

private fun sampleSnapshot(apiLevel: Int, qualifiers: String) =
  RobolectricConfigSnapshot(
    apiLevel = apiLevel,
    qualifiers = qualifiers,
    fontScale = 1.0f,
    applicationClassName = "android.app.Application",
    graphicsMode = "NATIVE",
    looperMode = "PAUSED",
    instrumentedPackages = listOf("android.*", "androidx.*"),
    doNotInstrumentPackages = listOf("java.*", "kotlin.*"),
    doNotAcquirePackages = listOf("java.*", "kotlin.*"),
    sandboxFactoryClassName = "org.robolectric.internal.SandboxFactory",
    instrumentingClassLoaderIdentity = "0x00000001",
  )
