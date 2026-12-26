package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContentEquals
import kotlin.test.assertNull
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem

val CachedDeviceArtSourceTest by testSuite {
  testFixture {
    object {
      val fs = FakeFileSystem()

      fun seed(path: String, bytes: ByteArray) {
        fs.createDirectories(path.toPath().parent!!)
        fs.write(path.toPath()) { write(bytes) }
      }
    }
  }
    .asContextForEach {
      test("returns cached layer bytes") {
        val bytes = byteArrayOf(1, 2, 3, 4)
        seed("/cache/wear_round/port_back.png", bytes)
        val source = CachedDeviceArtSource("/cache", fs)
        assertContentEquals(bytes, source.fetch("wear_round", "back"))
      }

      test("miss returns null") {
        val source = CachedDeviceArtSource("/cache", fs)
        assertNull(source.fetch("wear_round", "back"))
      }

      test("empty cached file returns null") {
        seed("/cache/pixel_5/port_back.png", ByteArray(0))
        val source = CachedDeviceArtSource("/cache", fs)
        assertNull(source.fetch("pixel_5", "back"))
      }
    }
}
