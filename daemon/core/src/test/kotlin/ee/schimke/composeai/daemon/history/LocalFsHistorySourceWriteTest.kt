package ee.schimke.composeai.daemon.history

import de.infix.testBalloon.framework.core.testSuite
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Pins the on-disk write contract from HISTORY.md § "On-disk schema":
 * - PNG file lands at `<historyDir>/<sanitisedPreviewId>/<id>.png`.
 * - Sidecar JSON lands at `<historyDir>/<sanitisedPreviewId>/<id>.json` and parses back into the
 *   same [HistoryEntry].
 * - `index.jsonl` accumulates one line per write in append order.
 * - Dedup-by-hash: a second write of identical bytes does NOT re-write the PNG, but DOES write a
 *   sidecar + index line whose `pngPath` points at the original PNG.
 */
val LocalFsHistorySourceWriteTest by testSuite {
  testFixture {
    object {
        lateinit var tmpDir: java.nio.file.Path

        fun setUp() {
          tmpDir = Files.createTempDirectory("history-write-test")
        }

        fun tearDown() {
          tmpDir.toFile().deleteRecursively()
        }

        fun makeEntry(
          id: String,
          previewId: String,
          hash: String,
          size: Long,
          semantics: JsonElement? = null,
          a11yAtf: JsonElement? = null,
          a11yHierarchy: JsonElement? = null,
          a11yTouchTargets: JsonElement? = null,
          theme: JsonElement? = null,
        ): HistoryEntry =
          HistoryEntry(
            id = id,
            previewId = previewId,
            module = ":t",
            timestamp = "2026-04-30T10:12:34Z",
            pngHash = hash,
            pngSize = size,
            pngPath = "$id.png",
            producer = "daemon",
            trigger = "renderNow",
            source = HistorySourceInfo(kind = "fs", id = "fs:${tmpDir.toAbsolutePath()}"),
            renderTookMs = 1L,
            semantics = semantics,
            a11yAtf = a11yAtf,
            a11yHierarchy = a11yHierarchy,
            a11yTouchTargets = a11yTouchTargets,
            theme = theme,
          )
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("three distinct writes produce three pngs three sidecars three index lines") {
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "com.example.Foo"
        val sanitised = "com.example.Foo"

        val entries =
          (1..3).map { i ->
            val bytes = byteArrayOf(i.toByte(), 0x00, 0x01)
            val hash = LocalFsHistorySource.sha256Hex(bytes)
            val entry =
              makeEntry(
                id = "ts-$i-${hash.take(8)}",
                previewId = previewId,
                hash = hash,
                size = bytes.size.toLong(),
              )
            source.write(entry, bytes)
            Triple(entry, bytes, hash)
          }

        val previewDir = tmpDir.resolve(sanitised)
        assertTrue(Files.isDirectory(previewDir))
        for ((entry, _, _) in entries) {
          val pngFile = previewDir.resolve("${entry.id}.png")
          val sidecarFile = previewDir.resolve("${entry.id}.json")
          assertTrue(Files.exists(pngFile), "PNG missing for ${entry.id}")
          assertTrue(Files.exists(sidecarFile), "Sidecar missing for ${entry.id}")
          val text = Files.readString(sidecarFile)
          val decoded = json.decodeFromString(HistoryEntry.serializer(), text)
          assertEquals(entry.id, decoded.id)
          assertEquals(entry.previewId, decoded.previewId)
          assertEquals(entry.pngHash, decoded.pngHash)
          assertEquals("${entry.id}.png", decoded.pngPath)
        }

        val indexLines =
          Files.readAllLines(tmpDir.resolve(LocalFsHistorySource.INDEX_FILENAME)).filter {
            it.isNotBlank()
          }
        assertEquals(3, indexLines.size)
        val ids = indexLines.map { json.decodeFromString(HistoryEntry.serializer(), it).id }
        assertEquals(entries.map { it.first.id }, ids)
      }

      test("data products persist in sidecar but are stripped from index") {
        // Issue #1869 — the a11y/theme payloads captured per render must round-trip through the
        // full
        // sidecar (so a later data diff can read them back) yet stay out of the lean index.jsonl,
        // exactly like the semantics snapshot (#1785).
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "com.example.Card"
        val bytes = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val hash = LocalFsHistorySource.sha256Hex(bytes)
        val atf =
          json.parseToJsonElement(
            """{"findings":[{"level":"ERROR","type":"TouchTargetSizeCheck","message":"too small"}]}""",
          )
        val hierarchy =
          json.parseToJsonElement("""{"nodes":[{"label":"Submit","boundsInScreen":"0,0,10,10"}]}""")
        val touch =
          json.parseToJsonElement(
            """{"targets":[{"nodeId":"n2","boundsInScreen":"0,0,10,10","widthDp":10.0,"heightDp":10.0,"findings":["belowMinimumSize"]}]}""",
          )
        val theme =
          json.parseToJsonElement(
            """{"resolvedTokens":{"colorScheme":{"primary":"#FF0000"},"typography":{},"shapes":{}}}""",
          )

        val entry =
          makeEntry(
            id = "20260430-101010-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
            a11yAtf = atf,
            a11yHierarchy = hierarchy,
            a11yTouchTargets = touch,
            theme = theme,
          )
        assertEquals(WriteResult.WRITTEN, source.write(entry, bytes))

        val sidecar =
          json.decodeFromString(
            HistoryEntry.serializer(),
            Files.readString(tmpDir.resolve(previewId).resolve("${entry.id}.json")),
          )
        assertEquals(atf, sidecar.a11yAtf, "a11y/atf snapshot survives in the sidecar")
        assertEquals(hierarchy, sidecar.a11yHierarchy)
        assertEquals(touch, sidecar.a11yTouchTargets)
        assertEquals(theme, sidecar.theme, "compose/theme snapshot survives in the sidecar")

        val indexLines =
          Files.readAllLines(tmpDir.resolve(LocalFsHistorySource.INDEX_FILENAME)).filter {
            it.isNotBlank()
          }
        assertEquals(1, indexLines.size)
        val indexEntry = json.decodeFromString(HistoryEntry.serializer(), indexLines.single())
        assertEquals(entry.id, indexEntry.id)
        assertNull(indexEntry.a11yAtf, "a11y/atf must be stripped from the lean index line")
        assertNull(indexEntry.a11yHierarchy)
        assertNull(indexEntry.a11yTouchTargets)
        assertNull(indexEntry.theme, "compose/theme must be stripped from the lean index line")
      }

      test("consecutive identical render returns SKIPPED DUPLICATE and writes nothing") {
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "Foo"
        val bytes = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val hash = LocalFsHistorySource.sha256Hex(bytes)

        val firstEntry =
          makeEntry(
            id = "a-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
          )
        val secondEntry =
          makeEntry(
            id = "b-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
          )
        val firstResult = source.write(firstEntry, bytes)
        val secondResult = source.write(secondEntry, bytes)

        assertEquals(WriteResult.WRITTEN, firstResult)
        assertEquals(
          WriteResult.SKIPPED_DUPLICATE,
          secondResult,
          "Tier 1 dedup: most-recent hash matches → skip everything",
        )

        val previewDir = tmpDir.resolve("Foo")
        val firstPng = previewDir.resolve("${firstEntry.id}.png")
        val firstSidecar = previewDir.resolve("${firstEntry.id}.json")
        val secondPng = previewDir.resolve("${secondEntry.id}.png")
        val secondSidecar = previewDir.resolve("${secondEntry.id}.json")

        assertTrue(Files.exists(firstPng), "First PNG must exist")
        assertTrue(Files.exists(firstSidecar), "First sidecar must exist")
        assertFalse(Files.exists(secondPng), "Second PNG must NOT exist (skipped)")
        assertFalse(Files.exists(secondSidecar), "Second sidecar must NOT exist (skipped)")

        // Index has exactly one line — the second write didn't append.
        val indexLines =
          Files.readAllLines(tmpDir.resolve(LocalFsHistorySource.INDEX_FILENAME)).filter {
            it.isNotBlank()
          }
        assertEquals(1, indexLines.size)
      }

      test("a then b then a keeps three entries with png path pointer on third") {
        // Tier 2 — non-consecutive matching hash. Render history A → B → A: the third entry IS a
        // meaningful event ("we went back to A"), so a sidecar lands; but the PNG points at the
        // first A's bytes rather than re-writing them.
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "Bouncy"
        val bytesA = byteArrayOf(0x01, 0x02, 0x03)
        val bytesB = byteArrayOf(0x09, 0x08, 0x07)
        val hashA = LocalFsHistorySource.sha256Hex(bytesA)
        val hashB = LocalFsHistorySource.sha256Hex(bytesB)

        val firstA =
          makeEntry(
            id = "20260430-100000-${hashA.take(8)}",
            previewId = previewId,
            hash = hashA,
            size = 3,
          )
        val midB =
          makeEntry(
            id = "20260430-100001-${hashB.take(8)}",
            previewId = previewId,
            hash = hashB,
            size = 3,
          )
        val secondA =
          makeEntry(
            id = "20260430-100002-${hashA.take(8)}",
            previewId = previewId,
            hash = hashA,
            size = 3,
          )

        assertEquals(WriteResult.WRITTEN, source.write(firstA, bytesA))
        assertEquals(WriteResult.WRITTEN, source.write(midB, bytesB))
        assertEquals(
          WriteResult.WRITTEN,
          source.write(secondA, bytesA),
          "A → B → A: third write is meaningful, must land",
        )

        val previewDir = tmpDir.resolve("Bouncy")
        val firstAPng = previewDir.resolve("${firstA.id}.png")
        val midBPng = previewDir.resolve("${midB.id}.png")
        val secondAPng = previewDir.resolve("${secondA.id}.png")
        val secondASidecar = previewDir.resolve("${secondA.id}.json")

        assertTrue(Files.exists(firstAPng), "First A PNG exists")
        assertTrue(Files.exists(midBPng), "Mid B PNG exists")
        assertFalse(Files.exists(secondAPng), "Second A's PNG must NOT be rewritten — pointer-only")
        assertTrue(Files.exists(secondASidecar), "Second A sidecar exists")

        val secondSidecarEntry =
          json.decodeFromString(HistoryEntry.serializer(), Files.readString(secondASidecar))
        assertEquals(
          "${firstA.id}.png",
          secondSidecarEntry.pngPath,
          "Second A sidecar's pngPath points at first A's PNG",
        )

        val indexLines =
          Files.readAllLines(tmpDir.resolve(LocalFsHistorySource.INDEX_FILENAME)).filter {
            it.isNotBlank()
          }
        assertEquals(3, indexLines.size)
      }

      test("consecutive identical render skip survives simulated cross restart") {
        // Tier 1 dedup must hit even when the "first" entry was written by a previous daemon
        // process
        // and the in-memory cache is empty — the source walks the per-preview directory listing.
        val previewId = "Bar"
        val bytes = byteArrayOf(0x77, 0x77, 0x77)
        val hash = LocalFsHistorySource.sha256Hex(bytes)
        val firstEntry =
          makeEntry(
            id = "20260430-101000-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
          )
        assertEquals(
          WriteResult.WRITTEN,
          LocalFsHistorySource(historyDir = tmpDir).write(firstEntry, bytes),
        )

        val sourceB = LocalFsHistorySource(historyDir = tmpDir)
        val secondEntry =
          makeEntry(
            id = "20260430-101005-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
          )
        val secondResult = sourceB.write(secondEntry, bytes)

        assertEquals(
          WriteResult.SKIPPED_DUPLICATE,
          secondResult,
          "Cross-restart tier-1 dedup: most-recent hash on disk matches → SKIPPED_DUPLICATE",
        )

        val previewDir = tmpDir.resolve("Bar")
        val firstPng = previewDir.resolve("${firstEntry.id}.png")
        val secondPng = previewDir.resolve("${secondEntry.id}.png")
        val secondSidecar = previewDir.resolve("${secondEntry.id}.json")
        assertTrue(Files.exists(firstPng))
        assertFalse(Files.exists(secondPng), "Cross-restart skip must NOT write a duplicate PNG")
        assertFalse(Files.exists(secondSidecar), "Cross-restart skip must NOT write a sidecar")

        // Index has exactly one line — the second write didn't append.
        val indexLines =
          Files.readAllLines(tmpDir.resolve(LocalFsHistorySource.INDEX_FILENAME)).filter {
            it.isNotBlank()
          }
        assertEquals(1, indexLines.size)
      }

      test("semantics only change with identical pixels is recorded not deduped") {
        // Issue #1785 — a render that changes only semantics (e.g. a dropped testTag /
        // contentDescription) produces byte-identical pixels. Tier-1 dedup must NOT skip it, else
        // `history/diff mode=semantics` could never report the change. The PNG is still
        // pointer-deduped
        // (tier 2), so only a fresh sidecar + index line land — no duplicate bytes.
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "SemanticOnly"
        val bytes = byteArrayOf(0x42, 0x42, 0x42)
        val hash = LocalFsHistorySource.sha256Hex(bytes)

        val first =
          makeEntry(
            id = "20260430-100000-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
            semantics = semanticsJson(testTag = "submit"),
          )
        val second =
          makeEntry(
            id = "20260430-100001-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
            semantics = semanticsJson(testTag = "cancel"),
          )

        assertEquals(WriteResult.WRITTEN, source.write(first, bytes))
        assertEquals(
          WriteResult.WRITTEN,
          source.write(second, bytes),
          "identical pixels but a changed semantics tree must land",
        )

        val previewDir = tmpDir.resolve("SemanticOnly")
        val secondPng = previewDir.resolve("${second.id}.png")
        val secondSidecar = previewDir.resolve("${second.id}.json")
        assertFalse(Files.exists(secondPng), "Second PNG must NOT be rewritten — pointer-only")
        assertTrue(Files.exists(secondSidecar), "Second sidecar must exist")
        val secondEntry =
          json.decodeFromString(HistoryEntry.serializer(), Files.readString(secondSidecar))
        assertEquals("${first.id}.png", secondEntry.pngPath, "Second pngPath points at first's PNG")

        val indexLines =
          Files.readAllLines(tmpDir.resolve(LocalFsHistorySource.INDEX_FILENAME)).filter {
            it.isNotBlank()
          }
        assertEquals(2, indexLines.size)
      }

      test("identical pixels and identical semantics is skipped") {
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "Steady"
        val bytes = byteArrayOf(0x55, 0x66, 0x77)
        val hash = LocalFsHistorySource.sha256Hex(bytes)

        val first =
          makeEntry(
            id = "20260430-100000-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
            semantics = semanticsJson(testTag = "submit"),
          )
        val second =
          makeEntry(
            id = "20260430-100001-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
            semantics = semanticsJson(testTag = "submit"),
          )

        assertEquals(WriteResult.WRITTEN, source.write(first, bytes))
        assertEquals(
          WriteResult.SKIPPED_DUPLICATE,
          source.write(second, bytes),
          "identical pixels AND identical semantics is still a pure duplicate",
        )
      }

      test("identical semantics with different node id is skipped") {
        // The volatile per-render `nodeId` reshuffles between identical renders. Because the dedup
        // compares trees structurally (SemanticsDiff ignores nodeId), a re-render whose only delta
        // is
        // nodeId churn must still dedup — otherwise every identical render would record a spurious
        // entry.
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "NodeIdChurn"
        val bytes = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val hash = LocalFsHistorySource.sha256Hex(bytes)

        val first =
          makeEntry(
            id = "20260430-100000-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
            semantics = semanticsJson(nodeId = "1", testTag = "submit"),
          )
        val second =
          makeEntry(
            id = "20260430-100001-${hash.take(8)}",
            previewId = previewId,
            hash = hash,
            size = bytes.size.toLong(),
            semantics = semanticsJson(nodeId = "999", testTag = "submit"),
          )

        assertEquals(WriteResult.WRITTEN, source.write(first, bytes))
        assertEquals(
          WriteResult.SKIPPED_DUPLICATE,
          source.write(second, bytes),
          "nodeId-only churn is not a semantic change → dedup still skips",
        )
      }

      test("preview id with path separator is sanitised") {
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val rawId = "com/example/foo:bar"
        val bytes = byteArrayOf(1, 2, 3)
        val hash = LocalFsHistorySource.sha256Hex(bytes)
        val entry =
          makeEntry(
            id = "ts-${hash.take(8)}",
            previewId = rawId,
            hash = hash,
            size = bytes.size.toLong(),
          )
        source.write(entry, bytes)

        // sanitisation collapses '/' and ':' to '_'
        assertTrue(Files.isDirectory(tmpDir.resolve("com_example_foo_bar")))
        assertNotNull(Files.list(tmpDir.resolve("com_example_foo_bar")).findFirst().orElse(null))
      }
    }
}

private val json = Json { ignoreUnknownKeys = true }

/** A one-node `compose/semantics` payload as a [JsonElement], for seeding sidecars. */
private fun semanticsJson(nodeId: String = "1", testTag: String): JsonElement =
  json.parseToJsonElement(
    """{"root":{"nodeId":"$nodeId","boundsInRoot":"0,0,10,10","testTag":"$testTag"}}""",
  )
