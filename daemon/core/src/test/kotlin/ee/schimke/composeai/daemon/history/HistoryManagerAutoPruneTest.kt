package ee.schimke.composeai.daemon.history

import de.infix.testBalloon.framework.core.testSuite
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the H4 auto-prune scheduler contract on [HistoryManager].
 *
 * - Schedule fires periodic prune passes; each non-empty pass invokes the listener with `reason:
 *   AUTO`.
 * - All-off config (every knob ≤ 0) suppresses the scheduler entirely; no thread is started.
 * - Idempotent: a second pass with no new entries does NOT emit a notification.
 */
val HistoryManagerAutoPruneTest by testSuite {
  testFixture {
    object {
        lateinit var tmpDir: Path

        fun setUp() {
          tmpDir = Files.createTempDirectory("history-auto-prune-test")
        }

        fun tearDown() {
          tmpDir.toFile().deleteRecursively()
        }

        fun writeEntry(
          source: LocalFsHistorySource,
          previewId: String,
          timestamp: Instant,
          suffix: String = "",
        ): HistoryEntry {
          val bytes = ("preview-$previewId-$suffix-${timestamp.toEpochMilli()}").toByteArray()
          val hash = LocalFsHistorySource.sha256Hex(bytes)
          val tsId =
            OffsetDateTime.ofInstant(timestamp, ZoneOffset.UTC)
              .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
          val isoTs =
            OffsetDateTime.ofInstant(timestamp, ZoneOffset.UTC)
              .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
          val id = "$tsId-$suffix-${hash.take(8)}"
          val entry =
            HistoryEntry(
              id = id,
              previewId = previewId,
              module = ":t",
              timestamp = isoTs,
              pngHash = hash,
              pngSize = bytes.size.toLong(),
              pngPath = "$id.png",
              producer = "daemon",
              trigger = "renderNow",
              source = HistorySourceInfo(kind = "fs", id = "fs:${tmpDir.toAbsolutePath()}"),
              renderTookMs = 1L,
            )
          source.write(entry, bytes)
          return entry
        }
      }
      .apply { setUp() }
  }
    .closeWith { tearDown() }
    .asContextForEach {
      test("auto prune fires when an entry is over age") {
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "P"
        val now = Instant.now()
        // 5 entries on a single preview: 3 over-age (100 days), 2 within cutoff. The newest
        // survives
        // via floor; the 2 within cutoff survive age; the 3 over-age (other than the newest) get
        // pruned. Total removed = 2.
        writeEntry(source, previewId, now, suffix = "r0")
        writeEntry(source, previewId, now.minusSeconds(60), suffix = "r1")
        writeEntry(source, previewId, now.minusSeconds(101L * 24 * 3600), suffix = "o0")
        writeEntry(source, previewId, now.minusSeconds(102L * 24 * 3600), suffix = "o1")
        writeEntry(source, previewId, now.minusSeconds(103L * 24 * 3600), suffix = "o2")

        val notifications = LinkedBlockingQueue<PruneNotification>()
        val mgr =
          HistoryManager(
            sources = listOf(source),
            module = ":t",
            gitProvenance = null,
            pruneConfig =
              HistoryPruneConfig(
                maxEntriesPerPreview = 0,
                maxAgeDays = 14,
                maxTotalSizeBytes = 0L,
                autoPruneIntervalMs = 100L, // fast schedule for the test
              ),
          )
        mgr.setPruneListener { notifications.put(it) }
        try {
          mgr.startAutoPrune(initialDelayMs = 50L)
          val notif = notifications.poll(5, TimeUnit.SECONDS)
          assertTrue(notif != null, "auto-prune notification must arrive")
          assertEquals(PruneReason.AUTO, notif!!.reason)
          assertEquals(3, notif.removedIds.size) // o0, o1, o2 — the newest of those three is also
          // pruned because the per-preview floor only protects one entry per preview (the global
          // newest, "r0"); the 3 over-age entries are all dropped.
        } finally {
          mgr.stopAutoPrune()
        }
      }

      test("auto prune idempotent no notification after steady state") {
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val previewId = "P"
        writeEntry(source, previewId, Instant.now())

        val notifications = LinkedBlockingQueue<PruneNotification>()
        val mgr =
          HistoryManager(
            sources = listOf(source),
            module = ":t",
            gitProvenance = null,
            pruneConfig =
              HistoryPruneConfig(
                maxEntriesPerPreview = 50,
                maxAgeDays = 14,
                maxTotalSizeBytes = 500_000_000,
                autoPruneIntervalMs = 50L,
              ),
          )
        mgr.setPruneListener { notifications.put(it) }
        try {
          mgr.startAutoPrune(initialDelayMs = 30L)
          // Wait long enough for several passes — none should fire because the single entry is
          // within
          // every threshold.
          Thread.sleep(400)
          assertNull(
            notifications.poll(0, TimeUnit.MILLISECONDS),
            "no-op auto-prune passes must NOT emit historyPruned",
          )
        } finally {
          mgr.stopAutoPrune()
        }
      }

      test("all off config disables scheduler entirely") {
        val source = LocalFsHistorySource(historyDir = tmpDir)
        val invokeCount = AtomicInteger(0)
        val mgr =
          HistoryManager(
            sources = listOf(source),
            module = ":t",
            gitProvenance = null,
            pruneConfig =
              HistoryPruneConfig(
                maxEntriesPerPreview = 0,
                maxAgeDays = 0,
                maxTotalSizeBytes = 0L,
                autoPruneIntervalMs = 0L,
              ),
          )
        mgr.setPruneListener { invokeCount.incrementAndGet() }
        try {
          mgr.startAutoPrune(initialDelayMs = 5L)
          Thread.sleep(200)
          // Listener never fires; the scheduler thread is never created.
          assertEquals(0, invokeCount.get())
        } finally {
          mgr.stopAutoPrune()
        }
      }
    }
}
