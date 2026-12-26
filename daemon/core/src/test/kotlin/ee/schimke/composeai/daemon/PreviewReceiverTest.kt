package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The receiver a preview method is invoked on (compose-preview-daemon#343). */
val PreviewReceiverTest by testSuite {
  test("a top-level preview takes no receiver") {
    val method = Class.forName(TOP_LEVEL_FILE_CLASS).getDeclaredMethod("topLevelPreview")
    assertNull(PreviewReceiver.of(method))
  }

  test("a preview inside an object is invoked on the singleton") {
    val method = ObjectPreviews::class.java.getDeclaredMethod("itemPreview")
    assertSame(ObjectPreviews, PreviewReceiver.of(method))
    assertEquals("object", method.invoke(PreviewReceiver.of(method)))
  }

  test("a preview inside a class is invoked on a fresh instance") {
    val method = ClassPreviews::class.java.getDeclaredMethod("itemPreview")
    val first = PreviewReceiver.of(method)
    assertTrue(first is ClassPreviews)
    assertNotSame(first, PreviewReceiver.of(method))
    assertEquals("class", method.invoke(first))
  }

  test("a preview inside a companion object is invoked on the companion itself") {
    val method = WithCompanion.Companion::class.java.getDeclaredMethod("itemPreview")
    assertSame(WithCompanion.Companion, PreviewReceiver.of(method))
    assertEquals(1, WithCompanion.initialisations)
  }

  test("a class with no no-arg constructor is named") {
    val method = NeedsArgument::class.java.getDeclaredMethod("itemPreview")
    val error = runCatching { PreviewReceiver.of(method) }.exceptionOrNull()
    assertTrue(error is IllegalStateException, "$error")
    assertTrue(error!!.message!!.contains(NeedsArgument::class.java.name))
  }
}

private object ObjectPreviews {
  fun itemPreview(): String = "object"
}

private class ClassPreviews {
  fun itemPreview(): String = "class"
}

private class WithCompanion {
  companion object {
    var initialisations = 0

    init {
      initialisations++
    }

    fun itemPreview(): String = "companion"
  }
}

private class NeedsArgument(private val label: String) {
  fun itemPreview(): String = label
}

private const val TOP_LEVEL_FILE_CLASS = "ee.schimke.composeai.daemon.PreviewReceiverTestKt"

@Suppress("unused") internal fun topLevelPreview(): String = "top-level"
