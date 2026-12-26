package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Regression coverage for multiple valid Compose owner/root nodes (issue #2871). */
val MultipleSemanticsRootsRenderTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("renders and exports data from the activity surface when a popup adds another root") {
        val outputDir = tempFolder.resolve("renders-multiple-roots").apply { mkdirs() }
        System.setProperty(RenderEngine.OUTPUT_DIR_PROP, outputDir.absolutePath)
        System.setProperty("roborazzi.test.record", "true")
        val previewId = "multiple-roots"
        val host =
          PreviewManifestRouter(
            manifest =
              PreviewManifest(
                previews =
                  listOf(
                    PreviewManifestEntry(
                      id = previewId,
                      className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                      functionName = "MultipleSemanticsRoots",
                      params = PreviewParamsEntry(widthDp = 96, heightDp = 96, density = 1.0f),
                    ),
                  ),
              ),
          )

        host.start()
        try {
          val result =
            host.submit(
              RenderRequest.Render(target = RenderTarget.Preview(previewId = "$previewId")),
              timeoutMs = 120_000,
            )
          assertNotNull(result.artifact.pathOrNull(), "PNG path must be populated")
          assertTrue(File(result.artifact.pathOrNull()!!).isFile, "rendered PNG must exist")

          val previewDataDir = outputDir.parentFile!!.resolve("data/$previewId")
          val rootDependentProducts =
            listOf(
              "compose-semantics.json",
              "compose-semantics-wireframe.svg",
              "layout-inspector.json",
              "compose-figma.svg",
              "i18n-translations.json",
              "uia-hierarchy.json",
            )
          for (name in rootDependentProducts) {
            assertTrue(
              previewDataDir.resolve(name).isFile,
              "$name must survive the additional root; wrote ${previewDataDir.list()?.toList()}",
            )
          }
          val semantics = previewDataDir.resolve("compose-semantics.json")
          val payload = semantics.readText()
          assertTrue(
            "activity-surface" in payload,
            "the selected tree must be the activity surface: $payload",
          )
        } finally {
          host.shutdown()
        }
      }
    }
}
