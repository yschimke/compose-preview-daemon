package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.render.extensions.DataExtensionHookKind
import ee.schimke.composeai.data.render.extensions.DataExtensionPhase
import ee.schimke.composeai.data.render.extensions.DataExtensionTarget
import ee.schimke.composeai.data.render.extensions.ExtensionContextData
import ee.schimke.composeai.data.render.extensions.ExtensionPostCaptureContext
import ee.schimke.composeai.data.render.extensions.RecordingDataProductStore
import ee.schimke.composeai.data.render.extensions.provides
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Pins the shared [ComposeFigmaSvgExtension]: an after-capture, capture-phase processor targeting
 * both backends, over the shared [RenderArtifactContextKeys]. Each daemon injects its own font
 * resolver; here a null resolver is enough to exercise the contract.
 */
val ComposeFigmaSvgExtensionTest by testSuite {
  test("is an after-capture capture-phase processor targeting both backends") {
    val ext = extension()
    assertEquals(ComposeFigmaSvgDataProducer.KIND, ext.id.value)
    assertEquals(setOf(DataExtensionHookKind.AfterCapture), ext.hooks)
    assertEquals(DataExtensionPhase.Capture, ext.constraints.phase)
    assertEquals(setOf(DataExtensionTarget.Android, DataExtensionTarget.Desktop), ext.targets)
  }

  test("process fails fast when the captured semantics root is missing") {
    val ext = extension()
    val rootDir = Files.createTempDirectory("compose-figma-svg-extension-test").toFile()
    try {
      val store = RecordingDataProductStore()
      val context =
        ExtensionPostCaptureContext(
          extensionId = ext.id,
          previewId = null,
          renderMode = null,
          products = store.scopedFor(ext),
          data =
            ExtensionContextData.of(
              RenderArtifactContextKeys.RootDir provides rootDir,
              RenderArtifactContextKeys.OutputBaseName provides "preview-base",
            ),
        )
      assertFailsWith<IllegalStateException> { ext.process(context) }
    } finally {
      rootDir.deleteRecursively()
    }
  }
}

private fun extension() = ComposeFigmaSvgExtension(fontResolver = { null })
