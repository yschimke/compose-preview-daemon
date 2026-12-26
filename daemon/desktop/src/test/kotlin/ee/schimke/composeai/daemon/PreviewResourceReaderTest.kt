package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.assertContentEquals
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.JvmResourceReader

@OptIn(ExperimentalResourceApi::class)
val PreviewResourceReaderTest by testSuite {
  testFixture {
    object {
      val tempFolder: File = createTempDirectory().toFile()
    }
  }
    .closeWith { tempFolder.deleteRecursively() }
    .asContextForEach {
      test("reader resolves compose resources carried only by preview classloader") {
        val resourcePath =
          "composeResources/com.example.generated.resources/values/strings.commonMain.cvr"
        val expected = "string|catalog title".encodeToByteArray()
        val resourceFile = tempFolder.toPath().resolve(resourcePath)
        Files.createDirectories(resourceFile.parent)
        Files.write(resourceFile, expected)

        URLClassLoader(arrayOf(tempFolder.toURI().toURL()), null).use { previewClassLoader ->
          val actual = runBlocking { previewResourceReader(previewClassLoader).read(resourcePath) }
          assertContentEquals(expected, actual)
        }
      }

      test("preview and daemon share the same compose resource API classes") {
        val parentClass = JvmResourceReader::class.java
        val resourceRuntime = parentClass.protectionDomain.codeSource.location
        val holder =
          UserClassLoaderHolder(
            urls = listOf(resourceRuntime),
            parentSupplier = { parentClass.classLoader },
          )

        holder.currentChildLoader().use { previewClassLoader ->
          assertSame(
            parentClass,
            previewClassLoader.loadClass(parentClass.name),
            "LocalResourceReader and its implementation must retain one class identity",
          )
        }
      }
    }
}
