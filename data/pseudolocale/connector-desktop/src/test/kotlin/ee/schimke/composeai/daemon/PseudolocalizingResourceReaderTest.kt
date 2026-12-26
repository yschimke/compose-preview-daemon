package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.pseudolocale.Pseudolocale
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.ResourceReader

/**
 * Verifies the desktop connector pseudolocalises strings at the
 * `org.jetbrains.compose.resources.ResourceReader` byte level — parallels
 * `PseudolocaleResourcesSpanPreservationTest` on Android, which covers the same contract through
 * the `Resources.getText` interception path.
 *
 * The Compose Resources record format the test pokes at is `getStringItem` in
 * `StringResourcesUtils.kt`: UTF-8 bytes split on `|`, last segment is the data:
 * - `string` — single Base64 of the UTF-8 text.
 * - `string-array` — comma-separated Base64 chunks.
 * - `plurals` — comma-separated `<category>:<Base64>` pairs.
 */
@OptIn(ExperimentalResourceApi::class, ExperimentalEncodingApi::class)
val PseudolocalizingResourceReaderTest by testSuite {
  test("string records get the accent and bracket wrap") {
    val (path, offset, size, raw) = stringRecord("string", "Hello")
    val reader = PseudolocalizingResourceReader(stubReader(path, raw), Pseudolocale.ACCENT)

    val out = runBlocking { reader.readPart(path, offset, size) }
    val decoded = decodeStringRecord(out)

    assertTrue(decoded.startsWith("["), "accented output should start with '[': $decoded")
    assertTrue(decoded.endsWith("]"), "accented output should end with ']': $decoded")
    assertTrue(
      decoded.contains("Ĥêļļö"),
      "accented output should contain the accent form of Hello: $decoded",
    )
  }

  test("string records get the per-word RLO PDF wrap in bidi mode") {
    val (path, offset, size, raw) = stringRecord("string", "Hello world")
    val reader = PseudolocalizingResourceReader(stubReader(path, raw), Pseudolocale.BIDI)

    val out = runBlocking { reader.readPart(path, offset, size) }
    val decoded = decodeStringRecord(out)

    // RLO `‮` then characters then PDF `‬` for each whitespace-separated word.
    val rlo = '‮'
    val pdf = '‬'
    assertTrue(
      decoded.contains("${rlo}Hello${pdf}"),
      "bidi output should wrap 'Hello' in RLO/PDF: $decoded",
    )
    assertTrue(
      decoded.contains("${rlo}world${pdf}"),
      "bidi output should wrap 'world' in RLO/PDF: $decoded",
    )
  }

  test("format placeholders survive the transform untouched") {
    val (path, offset, size, raw) = stringRecord("string", "Hello %1\$s, you have %2\$d items")
    val reader = PseudolocalizingResourceReader(stubReader(path, raw), Pseudolocale.ACCENT)

    val out = runBlocking { reader.readPart(path, offset, size) }
    val decoded = decodeStringRecord(out)

    assertTrue(decoded.contains("%1\$s"), "placeholder %1\$s should survive: $decoded")
    assertTrue(decoded.contains("%2\$d"), "placeholder %2\$d should survive: $decoded")
  }

  test("string-array records pseudolocalise each entry") {
    val items = listOf("Save", "Cancel", "Retry")
    val (path, offset, size, raw) = arrayRecord(items)
    val reader = PseudolocalizingResourceReader(stubReader(path, raw), Pseudolocale.ACCENT)

    val out = runBlocking { reader.readPart(path, offset, size) }
    val record = out.decodeToString()
    val parts = record.removePrefix("string-array|").split(",")

    assertEquals(items.size, parts.size)
    val decodedItems = parts.map { Base64.decode(it).decodeToString() }
    assertTrue(decodedItems[0].contains("Šàʌê"), "first entry accented: ${decodedItems[0]}")
    assertTrue(decodedItems[1].contains("Çàñçêļ"), "second entry accented: ${decodedItems[1]}")
    assertTrue(decodedItems[2].contains("Ŕêţŕý"), "third entry accented: ${decodedItems[2]}")
  }

  test("plural records pseudolocalise each category") {
    val plurals = mapOf("one" to "%1\$d item", "other" to "%1\$d items")
    val (path, offset, size, raw) = pluralRecord(plurals)
    val reader = PseudolocalizingResourceReader(stubReader(path, raw), Pseudolocale.ACCENT)

    val out = runBlocking { reader.readPart(path, offset, size) }
    val record = out.decodeToString()
    val data = record.removePrefix("plurals|")
    val decoded =
      data.split(",").associate { entry ->
        val cat = entry.substringBefore(':')
        val pseudo = Base64.decode(entry.substringAfter(':')).decodeToString()
        cat to pseudo
      }

    assertEquals(setOf("one", "other"), decoded.keys)
    assertTrue(decoded["one"]!!.contains("îţêɱ"), "one form pseudolocalised: ${decoded["one"]}")
    assertTrue(
      decoded["other"]!!.contains("îţêɱš"),
      "other form pseudolocalised: ${decoded["other"]}",
    )
    assertTrue(
      decoded["one"]!!.contains("%1\$d"),
      "placeholder preserved in one: ${decoded["one"]}",
    )
  }

  test("non-string records pass through untouched") {
    // A record with no `|` separator — emulates an image / raw-bytes resource. The reader must
    // return the bytes unchanged, byte-for-byte.
    val raw = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    val reader = PseudolocalizingResourceReader(stubReader("img.png", raw), Pseudolocale.ACCENT)

    val out = runBlocking { reader.readPart("img.png", 0, raw.size.toLong()) }

    assertArrayEqualsBytes(raw, out)
  }

  test("read and getUri delegate unchanged") {
    val raw = "delegated-bytes".encodeToByteArray()
    val delegate = stubReader("any", raw, uri = "file:///fake/any")
    val reader = PseudolocalizingResourceReader(delegate, Pseudolocale.ACCENT)

    val read = runBlocking { reader.read("any") }
    assertArrayEqualsBytes(raw, read)
    assertSame("file:///fake/any", reader.getUri("any"))
  }
}

@OptIn(ExperimentalResourceApi::class, ExperimentalEncodingApi::class)
// -- helpers --------------------------------------------------------------
private data class Record(
  val path: String,
  val offset: Long,
  val size: Long,
  val bytes: ByteArray,
)

@OptIn(ExperimentalResourceApi::class, ExperimentalEncodingApi::class)
private fun stringRecord(type: String, text: String): Record {
  val bytes = "$type|${Base64.encode(text.encodeToByteArray())}".encodeToByteArray()
  return Record("strings.cvr", 0, bytes.size.toLong(), bytes)
}

@OptIn(ExperimentalResourceApi::class, ExperimentalEncodingApi::class)
private fun arrayRecord(items: List<String>): Record {
  val joined = items.joinToString(",") { Base64.encode(it.encodeToByteArray()) }
  val bytes = "string-array|$joined".encodeToByteArray()
  return Record("strings.cvr", 0, bytes.size.toLong(), bytes)
}

@OptIn(ExperimentalResourceApi::class, ExperimentalEncodingApi::class)
private fun pluralRecord(items: Map<String, String>): Record {
  val joined =
    items.entries.joinToString(",") { (k, v) -> "$k:${Base64.encode(v.encodeToByteArray())}" }
  val bytes = "plurals|$joined".encodeToByteArray()
  return Record("strings.cvr", 0, bytes.size.toLong(), bytes)
}

@OptIn(ExperimentalResourceApi::class, ExperimentalEncodingApi::class)
private fun decodeStringRecord(bytes: ByteArray): String {
  val record = bytes.decodeToString()
  val data = record.substringAfterLast('|')
  return Base64.decode(data).decodeToString()
}

@OptIn(ExperimentalResourceApi::class, ExperimentalEncodingApi::class)
private fun stubReader(
  path: String,
  bytes: ByteArray,
  uri: String = "file:///fake/$path",
): ResourceReader {
  val expectedPath = path
  val resolvedUri = uri
  return object : ResourceReader {
    override suspend fun read(path: String): ByteArray {
      check(path == expectedPath) { "unexpected path $path" }
      return bytes
    }

    override suspend fun readPart(path: String, offset: Long, size: Long): ByteArray {
      check(path == expectedPath) { "unexpected path $path" }
      return bytes.copyOfRange(offset.toInt(), (offset + size).toInt())
    }

    override fun getUri(path: String): String {
      check(path == expectedPath) { "unexpected path $path" }
      return resolvedUri
    }
  }
}

@OptIn(ExperimentalResourceApi::class, ExperimentalEncodingApi::class)
private fun assertArrayEqualsBytes(expected: ByteArray, actual: ByteArray) {
  assertEquals(expected.size, actual.size, "byte length")
  for (i in expected.indices) {
    assertEquals(expected[i], actual[i], "byte at $i")
  }
}
