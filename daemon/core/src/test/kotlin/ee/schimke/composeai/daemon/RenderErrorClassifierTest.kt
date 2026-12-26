package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.RenderErrorKind
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val RenderErrorClassifierTest by testSuite {
  test("androidx compose on desktop is classpath skew with a classpath suggestion") {
    val c =
      RenderErrorClassifier.classify(
        "java.lang.NoSuchMethodError: Implemented only in JetBrains fork",
      )
    assertEquals(RenderErrorKind.CLASSPATH_SKEW, c.kind)
    assertTrue(c.suggestion!!.contains("org.jetbrains.compose"), c.suggestion)
  }

  test("skiko bindings ahead of their native is classpath skew with a skiko suggestion") {
    val c =
      RenderErrorClassifier.classify(
        "java.lang.UnsatisfiedLinkError: 'int org.jetbrains.skia.paragraph.ParagraphKt" +
          "._nGetUnresolvedCodepointsCount(long)'",
      )
    assertEquals(RenderErrorKind.CLASSPATH_SKEW, c.kind)
    assertTrue(c.suggestion!!.contains("skiko-awt-runtime"), c.suggestion)
  }

  test("a missing skiko native is classpath skew") {
    val c =
      RenderErrorClassifier.classify(
        "org.jetbrains.skiko.LibraryLoadException: Cannot find libskiko-linux-x64.so.sha256, " +
          "proper native dependency missing.",
      )
    assertEquals(RenderErrorKind.CLASSPATH_SKEW, c.kind)
    assertTrue(c.suggestion!!.contains("skiko-awt-runtime"), c.suggestion)
  }

  test("a skiko native the host cannot load is not blamed on the jars") {
    listOf(
        "org.jetbrains.skiko.LibraryLoadException: Failed to load libskiko\n" +
          "java.lang.UnsatisfiedLinkError: /tmp/skiko/libskiko-linux-x64.so: libGL.so.1: " +
          "cannot open shared object file: No such file or directory",
        "org.jetbrains.skiko.LibraryLoadException: Failed to load libskiko\n" +
          "java.lang.UnsatisfiedLinkError: /lib/x86_64-linux-gnu/libc.so.6: version " +
          "`GLIBC_2.34' not found (required by /tmp/skiko/libskiko-linux-x64.so)",
      )
      .forEach {
        assertTrue(RenderErrorClassifier.classify(it).kind != RenderErrorKind.CLASSPATH_SKEW, it)
      }
  }

  test("an unrelated unsatisfied link error is not blamed on skiko") {
    val c =
      RenderErrorClassifier.classify(
        "java.lang.UnsatisfiedLinkError: no sqlitejdbc in java.library.path",
      )
    assertEquals(RenderErrorKind.RUNTIME, c.kind)
  }

  test("newer sdk is sdk mismatch with an sdk suggestion") {
    val c =
      RenderErrorClassifier.classify("PackageParser: Requires newer sdk version #36 (current #35)")
    assertEquals(RenderErrorKind.SDK_MISMATCH, c.kind)
    assertTrue(c.suggestion!!.contains("compileSdk"), c.suggestion)
  }

  test("capture path failure is capture") {
    val c =
      RenderErrorClassifier.classify(
        "java.lang.RuntimeException: captureRoboImage / PixelCopy failed",
      )
    assertEquals(RenderErrorKind.CAPTURE, c.kind)
    assertNotNull(c.suggestion)
  }

  test("robolectric lock is capture with sandbox suggestion") {
    val c =
      RenderErrorClassifier.classify(
        "java.io.IOException: /home/user/.robolectric-download-lock: permission denied",
      )
    assertEquals(RenderErrorKind.CAPTURE, c.kind)
    assertTrue(c.suggestion!!.contains(".robolectric-download-lock"), c.suggestion)
  }

  test("missing composable is missing composable with a suggestion") {
    val c =
      RenderErrorClassifier.classify(
        "java.lang.NoSuchMethodException: getDeclaredComposableMethod failed",
      )
    assertEquals(RenderErrorKind.MISSING_COMPOSABLE, c.kind)
    assertTrue(c.suggestion!!.contains("@Composable"), c.suggestion)
  }

  test("required parameter is unset parameter with a suggestion") {
    val c =
      RenderErrorClassifier.classify(
        "java.lang.IllegalArgumentException: preview parameter 'user' has no value (missing " +
          "@PreviewParameter provider)",
      )
    assertEquals(RenderErrorKind.UNSET_PARAMETER, c.kind)
    assertTrue(c.suggestion!!.contains("@PreviewParameter"), c.suggestion)
  }

  test("bare package parser error does not get the sdk suggestion") {
    val c = RenderErrorClassifier.classify("PackageParser: Malformed AndroidManifest.xml")
    assertNull(
      c.suggestion,
      "a non-SDK PackageParser error must not be masked with the compileSdk hint",
    )
    assertEquals(RenderErrorKind.RUNTIME, c.kind)
  }

  test("host infra failure stays internal") {
    val eof = RenderErrorClassifier.classify("java.io.EOFException: sandbox stdio closed")
    assertEquals(RenderErrorKind.INTERNAL, eof.kind)
    val ioClosed = RenderErrorClassifier.classify("java.io.IOException: Stream closed")
    assertEquals(RenderErrorKind.INTERNAL, ioClosed.kind)
  }

  test("timeout is timeout") {
    val c = RenderErrorClassifier.classify("java.util.concurrent.TimeoutException: timed out")
    assertEquals(RenderErrorKind.TIMEOUT, c.kind)
  }

  test("unknown composition error defaults to runtime without a suggestion") {
    val c = RenderErrorClassifier.classify(IllegalStateException("boom"))
    assertEquals(RenderErrorKind.RUNTIME, c.kind)
    assertNull(c.suggestion)
  }

  test("walks the cause chain for signatures") {
    val cause =
      RuntimeException(
        "wrapper",
        IllegalStateException("PackageParser: Requires newer sdk version"),
      )
    assertEquals(RenderErrorKind.SDK_MISMATCH, RenderErrorClassifier.classify(cause).kind)
    assertNotNull(RenderErrorClassifier.classify(cause).suggestion)
  }

  test("render failure message prefixes the exception type") {
    assertEquals(
      "ClassNotFoundException: com.example.CatalogPreviewsKt",
      renderFailureMessage(ClassNotFoundException("com.example.CatalogPreviewsKt")),
    )
    assertEquals("IllegalStateException", renderFailureMessage(IllegalStateException()))
  }
}
