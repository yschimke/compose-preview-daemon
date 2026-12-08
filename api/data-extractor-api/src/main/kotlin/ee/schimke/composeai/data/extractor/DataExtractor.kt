package ee.schimke.composeai.data.extractor

/**
 * One data product read off a live Compose UI, by whatever hosts it: the render daemon after a
 * capture, or the Android simulator against a running app.
 *
 * Found through [java.util.ServiceLoader]
 * (`META-INF/services/ee.schimke.composeai.data.extractor.DataExtractor`), so a host needs no
 * knowledge of the products it serves: it builds a [context] from what it holds, asks every
 * extractor it found, and relays each answer under its [kind]. The boundary is JDK types only (a
 * map in, a JSON string out), so an extractor can live in a class loader of its own — with its own
 * Kotlin and kotlinx-serialization — over the host's Compose.
 */
interface DataExtractor {
  /** The product's kind, as the daemon advertises it (`layout/inspector`). */
  val kind: String

  /** The payload's schema version, as the daemon advertises it. */
  val schemaVersion: Int

  /**
   * The payload, as JSON, from [context] (keyed by [DataExtractorKeys]); null when the context
   * holds nothing this product reads (no Compose root, a runtime it cannot read).
   */
  fun extract(context: Map<String, Any?>): String?

  /**
   * Starts reading a product that accrues while the UI runs (how often each composable recomposed)
   * rather than one read at an instant: the host keeps the [DataRecording] and asks it for the
   * payload later, then closes it. Null when this product is read at an instant (the default) or
   * [context] holds nothing it can watch; [extract] answers for such a product.
   */
  fun record(context: Map<String, Any?>): DataRecording? = null
}

/**
 * A [DataExtractor.record]ing under way. Closing it stops the watching; a host closes every
 * recording it started.
 */
interface DataRecording : AutoCloseable {
  /**
   * The payload accrued since the recording started, as JSON, from [context] (keyed by
   * [DataExtractorKeys], read at this instant: where the composables are now). With
   * [DataExtractorKeys.RESET] true, the recording starts again from zero after this read.
   */
  fun extract(context: Map<String, Any?>): String?

  override fun close()
}

/** The [DataExtractor.extract] context's keys, and the type each value has. */
object DataExtractorKeys {
  /** `androidx.compose.ui.semantics.SemanticsNode`: the unmerged root of one Compose owner. */
  const val SEMANTICS_ROOT: String = "semanticsRoot"

  /** `List<androidx.compose.runtime.tooling.CompositionData>`: that owner's compositions. */
  const val SLOT_TABLES: String = "slotTables"

  /** `Float`: pixels per dp. */
  const val DENSITY: String = "density"

  /** `Float`: the font scale. */
  const val FONT_SCALE: String = "fontScale"

  /**
   * `List<androidx.compose.runtime.Recomposer>`: the recomposers driving that owner, for a product
   * that [records][DataExtractor.record] the compositions as they run.
   */
  const val RECOMPOSERS: String = "recomposers"

  /** `Boolean`: a [DataRecording.extract] that starts the recording again from zero. */
  const val RESET: String = "reset"
}
