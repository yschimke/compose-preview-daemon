package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.render.extensions.compose.CompositionTracing
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Composable-level composition spans, end to end through a real Compose Desktop render.
 *
 * The mechanism is the Compose compiler's own `traceEventStart`/`traceEventEnd` call sites, which
 * only exist if the previews were compiled with source information — so this has to run against a
 * genuinely compiled fixture rather than a fake, or it would prove nothing about the real path.
 */
val CompositionTracingTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()

      fun clearProperty() {
        System.clearProperty(CompositionTracing.ENABLED_PROP)
      }
    }
  }
    .closeWith {
      clearProperty()
      tempFolder.deleteRecursively()
    }
    .asContextForEach {
      test("off by default the trace carries only engine phases") {
        val engine = RenderEngine(outputDir = tempFolder.resolve("renders").apply { mkdirs() })

        val trace = engine.render(redSquareSpec("no-composition"), requestId = 1L).trace

        assertNotNull(trace)
        assertTrue(
          trace.spans.none { it.category == CompositionTracing.CATEGORY },
          "composition spans must not appear unless asked for: " +
            trace!!.spans.map { it.name }.take(5),
        )
      }

      test("when enabled composable spans nest inside set content") {
        System.setProperty(CompositionTracing.ENABLED_PROP, "true")
        val engine = RenderEngine(outputDir = tempFolder.resolve("renders").apply { mkdirs() })

        val trace = engine.render(redSquareSpec("with-composition"), requestId = 1L).trace

        assertNotNull(trace)
        val composition = trace!!.spans.filter { it.category == CompositionTracing.CATEGORY }
        assertTrue(composition.isNotEmpty(), "expected composable spans, got none")
        // The compiler names them with source information, which is the whole value: a bare key
        // would
        // be unactionable.
        assertTrue(
          composition.any { it.name.contains(".kt:") },
          "composable spans should be source-named: ${composition.first().name}",
        )
        // They sit inside `compose:setContent`, so every one is deeper than that phase.
        val setContent = trace.spans.single { it.name == "compose:setContent" }
        assertTrue(
          composition.all { it.depth > setContent.depth },
          "composition spans must nest inside compose:setContent",
        )
        // The engine's own phases are still there and still on their own category.
        assertTrue(trace.spans.any { it.name == "render:once" })
      }

      test("the tracer is uninstalled after the render") {
        System.setProperty(CompositionTracing.ENABLED_PROP, "true")
        val engine = RenderEngine(outputDir = tempFolder.resolve("renders").apply { mkdirs() })
        engine.render(redSquareSpec("first"), requestId = 1L)
        System.clearProperty(CompositionTracing.ENABLED_PROP)

        // A second render with the gate off must be clean — the tracer is process-global, so a
        // leaked
        // one would silently keep instrumenting every later render in the daemon.
        val trace = engine.render(redSquareSpec("second"), requestId = 2L).trace

        assertEquals(
          emptyList<String>(),
          trace!!.spans.filter { it.category == CompositionTracing.CATEGORY }.map { it.name },
        )
      }
    }
}

private fun redSquareSpec(outputBaseName: String) =
  RenderSpec(
    previewId = "composition-trace",
    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
    functionName = "RedSquare",
    widthPx = 64,
    heightPx = 64,
    density = 1.0f,
    showBackground = true,
    outputBaseName = outputBaseName,
  )
