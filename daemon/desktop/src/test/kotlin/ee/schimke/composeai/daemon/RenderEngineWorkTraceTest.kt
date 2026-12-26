package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.config.DaemonProperties.Names as DaemonPropertiesNames
import ee.schimke.composeai.daemon.protocol.DataExtensionId
import ee.schimke.composeai.data.render.extensions.DataExtensionConstraints
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.ExtensionPostCaptureContext
import ee.schimke.composeai.data.render.extensions.PlannedDataExtension
import ee.schimke.composeai.data.render.extensions.PostCaptureProcessor
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The per-render work trace (compose-preview-server#1181): a desktop render reports, through
 * [RenderResult.metrics] and [RenderWorkTraceMetrics.fromMetrics], exactly the post-capture
 * processors that actually ran on its frame, in order — which is what `renderFinished.workTrace`
 * carries to the client.
 */
val RenderEngineWorkTraceTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("the trace lists the processors that actually ran, in order") {
        val calls = CopyOnWriteArrayList<String>()
        val engine =
          RenderEngine(
            outputDir = tempFolder.resolve("renders").apply { mkdirs() },
            dataArtifactExtensions =
              listOf(
                RecordingProcessor("test/first", calls),
                NotAProcessor(),
                // A processor that throws still ran — and still cost the render its time.
                RecordingProcessor("test/throws", calls, fail = true),
                RecordingProcessor("test/last", calls),
              ),
          )

        val result = engine.render(redSquareSpec("work-trace-custom"), requestId = 1L)

        val trace = RenderWorkTraceMetrics.fromMetrics(result.metrics)
        assertNotNull(trace, "a desktop render must record a work trace: ${result.metrics}")
        val expected = listOf("test/first", "test/throws", "test/last")
        assertEquals(expected, calls.toList(), "the processors the engine actually invoked")
        assertEquals(expected, trace!!.processors)
        assertEquals(expected, trace.dataKinds)
        assertEquals(expected.toSet(), trace.stepMs!!.keys)
        assertTrue(trace.stepMs!!.values.all { it >= 0L }, "step times are non-negative")
      }

      test("a render that runs no processor records an empty trace, not a missing one") {
        val engine =
          RenderEngine(
            outputDir = tempFolder.resolve("renders").apply { mkdirs() },
            dataArtifactExtensions = emptyList(),
          )

        val result = engine.render(redSquareSpec("work-trace-empty"), requestId = 1L)

        val trace = RenderWorkTraceMetrics.fromMetrics(result.metrics)
        assertNotNull(trace, "recorded, and nothing ran: ${result.metrics}")
        assertEquals(emptyList<String>(), trace!!.processors)
        assertEquals(emptyList<String>(), trace.dataKinds)
      }

      test("the default processor set is reported, figma-svg included") {
        // A caller that predates the gate sends no requested kinds (`null`) and still gets every
        // processor, the figma-svg export included, and the trace has to say so.
        val engine = RenderEngine(outputDir = tempFolder.resolve("renders").apply { mkdirs() })

        val result = engine.render(redSquareSpec("work-trace-default"), requestId = 1L)

        val processors = RenderWorkTraceMetrics.fromMetrics(result.metrics)?.processors
        assertEquals(
          listOf(
              ComposeSemanticsExtension.ID,
              ComposeSemanticsWireframeExtension.ID,
              LayoutInspectorExtension.ID,
              ComposeFigmaSvgExtension.ID,
            )
            .map { it.value },
          processors,
        )
        assertTrue("compose/figma-svg" in processors.orEmpty())
      }

      test("a postCaptureKinds allowlist runs only the allowlisted and requested processors") {
        val calls = CopyOnWriteArrayList<String>()
        val engine =
          RenderEngine(
            outputDir = tempFolder.resolve("renders").apply { mkdirs() },
            dataArtifactExtensions =
              listOf(
                RecordingProcessor("compose/semantics", calls),
                RecordingProcessor("compose/semantics-wireframe", calls),
                RecordingProcessor("layout/inspector", calls),
                RecordingProcessor("compose/figma-svg", calls),
              ),
          )

        val result =
          withPostCaptureKinds("compose/semantics,layout/inspector") {
            engine.render(
              // A subscription or fetch adds its kind on top of the allowlist.
              redSquareSpec("work-trace-allowlist")
                .copy(requestedDataKinds = setOf("compose/figma-svg")),
              requestId = 1L,
            )
          }

        val ran = listOf("compose/semantics", "layout/inspector", "compose/figma-svg")
        assertEquals(ran, calls.toList())
        assertEquals(ran, RenderWorkTraceMetrics.fromMetrics(result.metrics)!!.processors)
        assertTrue(PostCaptureGate.wasSkipped(result.metrics, "compose/semantics-wireframe"))
      }

      test("an unsubscribed render skips the on-demand figma-svg export and records it") {
        val calls = CopyOnWriteArrayList<String>()
        fun engine() =
          RenderEngine(
            outputDir = createTempDirectory(tempFolder.toPath()).toFile(),
            dataArtifactExtensions =
              listOf(
                RecordingProcessor("compose/semantics", calls),
                RecordingProcessor("compose/figma-svg", calls),
              ),
          )

        // An unsubscribed `renderNow` arrives with an empty (not null) requested set. The export
        // costs
        // seconds per render, so it waits until a subscription, attach or fetch asks for its kind.
        val plain =
          withPostCaptureKinds(null) {
            engine()
              .render(
                redSquareSpec("work-trace-unsubscribed").copy(requestedDataKinds = emptySet()),
                requestId = 1L,
              )
          }
        assertEquals(listOf("compose/semantics"), calls.toList())
        assertTrue(PostCaptureGate.wasSkipped(plain.metrics, "compose/figma-svg"))

        calls.clear()
        val requested =
          withPostCaptureKinds(null) {
            engine()
              .render(
                redSquareSpec("work-trace-requested")
                  .copy(requestedDataKinds = setOf("compose/figma-svg")),
                requestId = 1L,
              )
          }
        assertEquals(listOf("compose/semantics", "compose/figma-svg"), calls.toList())
        assertFalse(PostCaptureGate.wasSkipped(requested.metrics, "compose/figma-svg"))
      }
    }
}

/** A post-capture processor that records each call, and optionally throws. */
private class RecordingProcessor(
  id: String,
  private val calls: MutableList<String>,
  private val fail: Boolean = false,
) : PostCaptureProcessor {
  override val id: DataExtensionId = DataExtensionId(id)
  override val hooks: Set<DataExtensionHookKind> = setOf(DataExtensionHookKind.AfterCapture)
  override val constraints: DataExtensionConstraints = DataExtensionConstraints()

  override fun process(context: ExtensionPostCaptureContext) {
    calls += id.value
    if (fail) error("${id.value} blew up")
  }
}

/** Planned but not a post-capture processor, so the engine's loop must not run or report it. */
private class NotAProcessor : PlannedDataExtension {
  override val id: DataExtensionId = DataExtensionId("test/not-a-processor")
  override val hooks: Set<DataExtensionHookKind> = setOf(DataExtensionHookKind.AroundComposable)
  override val constraints: DataExtensionConstraints = DataExtensionConstraints()
}

private fun redSquareSpec(outputBaseName: String) =
  RenderSpec(
    previewId = "ee.schimke.composeai.daemon.RedFixturePreviewsKt.RedSquare",
    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
    functionName = "RedSquare",
    widthPx = 64,
    heightPx = 64,
    density = 1.0f,
    showBackground = true,
    outputBaseName = outputBaseName,
  )

private fun <T> withPostCaptureKinds(value: String?, block: () -> T): T {
  val name = DaemonPropertiesNames.POST_CAPTURE_KINDS
  val previous = System.getProperty(name)
  if (value == null) System.clearProperty(name) else System.setProperty(name, value)
  try {
    return block()
  } finally {
    if (previous == null) System.clearProperty(name) else System.setProperty(name, previous)
  }
}
