@file:OptIn(ExperimentalComposeRuntimeApi::class, ComposeToolingApi::class)

package ee.schimke.composeai.data.recomposition.extractor

import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup
import androidx.compose.runtime.tooling.CompositionObserverHandle
import androidx.compose.runtime.tooling.IdentifiableRecomposeScope
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.boundsInRoot
import ee.schimke.composeai.data.recomposition.InvalidationReason
import ee.schimke.composeai.data.recomposition.RecompositionBounds
import ee.schimke.composeai.data.recomposition.RecompositionNode
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Counts each scope's recompositions on a set of [Recomposer]s from [start] until [close], and
 * reads them as [RecompositionNode]s named after their composables and placed on screen.
 *
 * A scope is joined to its slot-table group through the group's `identity`, which the runtime gives
 * a scope too ([IdentifiableRecomposeScope], Compose 1.12 on; the scope's private `anchor` before).
 * The group names the composable (its `C(Name)` source information, kept when the app was compiled
 * with it, and recorded: see `Composer.setDiagnosticStackTraceEnabled`) and holds the layout nodes
 * the scope emits, whose union is its bounds, in its root's coordinates. A scope the slot tables do
 * not hold keeps its count with neither.
 */
class RecompositionRecorder private constructor() : AutoCloseable {
  private val counters = ConcurrentHashMap<Int, Int>()
  private val invalidations = ConcurrentHashMap<Int, Int>()
  private val scopes = ConcurrentHashMap<Int, RecomposeScope>()
  private val compositions: MutableSet<ObservableComposition> =
    Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
  private val handles = mutableListOf<CompositionObserverHandle>()

  private val listener =
    object : RecompositionObserver.Listener {
      override fun onScopeRecomposed(scope: RecomposeScope) {
        val key = System.identityHashCode(scope)
        scopes[key] = scope
        counters.merge(key, 1, Int::plus)
      }

      override fun onScopeInvalidatedByState(scope: RecomposeScope) {
        invalidations.merge(System.identityHashCode(scope), 1, Int::plus)
      }

      override fun onScopeDisposed(scope: RecomposeScope) {
        val key = System.identityHashCode(scope)
        scopes.remove(key)
        counters.remove(key)
        invalidations.remove(key)
      }

      override fun onCompositionRegistered(composition: ObservableComposition) {
        compositions.add(composition)
        keepScopeIdentities(composition)
      }
    }

  /**
   * The scopes counted so far, with their composables' names and bounds read from [slotTables] and
   * the observed compositions' own; with [reset], counting then starts again from zero.
   */
  fun nodes(
    slotTables: List<CompositionData> = emptyList(),
    reset: Boolean = false,
  ): List<RecompositionNode> {
    val counted = mutableMapOf<Int, Pair<Int, Int>>()
    for (key in counters.keys.toList()) {
      val count = (if (reset) counters.remove(key) else counters[key]) ?: continue
      val invalidated = (if (reset) invalidations.remove(key) else invalidations[key]) ?: 0
      counted[key] = count to invalidated
    }
    if (reset) invalidations.clear()
    val groups = groupsOf(counted.keys, slotTables)
    return counted
      .map { (key, value) ->
        val (count, invalidated) = value
        val group = groups[key]
        RecompositionNode(
          nodeId = Integer.toHexString(key),
          count = count,
          reason = InvalidationReason.of(count, invalidated),
          bounds = group?.bounds,
          sourceFile = group?.sourceFile,
          functionName = group?.functionName,
        )
      }
      .sortedBy { it.nodeId }
  }

  override fun close() {
    val toDispose = synchronized(handles) { handles.toList().also { handles.clear() } }
    for (handle in toDispose) runCatching { handle.dispose() }
  }

  /** What a scope's group says about it. */
  private class GroupFacts(
    val functionName: String?,
    val sourceFile: String?,
    val bounds: RecompositionBounds?,
  )

  /** The facts of each counted scope found in the slot tables, by scope key. */
  private fun groupsOf(keys: Set<Int>, slotTables: List<CompositionData>): Map<Int, GroupFacts> {
    if (keys.isEmpty()) return emptyMap()
    val byIdentity = IdentityHashMap<Any, Int>()
    for (key in keys) {
      val identity = scopes[key]?.let(::identityOf) ?: continue
      byIdentity[identity] = key
    }
    if (byIdentity.isEmpty()) return emptyMap()
    val tables = IdentityHashMap<CompositionData, Unit>()
    for (table in slotTables) tables[table] = Unit
    for (composition in synchronized(compositions) { compositions.toList() }) {
      dataOf(composition)?.let { tables[it] = Unit }
    }
    val out = mutableMapOf<Int, GroupFacts>()
    val walk = Walk(byIdentity, out)
    for (table in tables.keys) {
      runCatching { for (group in table.compositionGroups) walk.group(group, 0) }
    }
    return out
  }

  /** One pass over the slot tables, bottom-up so each group's bounds include its children's. */
  private class Walk(val byIdentity: Map<Any, Int>, val out: MutableMap<Int, GroupFacts>) {
    var visited = 0

    fun group(group: CompositionGroup, depth: Int): Rect? {
      if (++visited > MAX_GROUPS || depth > MAX_DEPTH) return null
      var bounds = boundsOf(group.node)
      for (child in group.compositionGroups) {
        val inner = group(child, depth + 1) ?: continue
        bounds = bounds?.let { union(it, inner) } ?: inner
      }
      val key = group.identity?.let { byIdentity[it] }
      if (key != null) {
        val info = group.sourceInfo
        out[key] =
          GroupFacts(
            functionName = info?.let(::functionName),
            sourceFile = info?.let(::sourceFile),
            bounds = bounds?.toBounds(),
          )
      }
      return bounds
    }
  }

  companion object {
    private const val MAX_GROUPS = 500_000
    private const val MAX_DEPTH = 1_000

    /**
     * Starts counting on every composition of [recomposers]. Throws what the install threw (a
     * [LinkageError] on a runtime without the observer API).
     */
    fun start(recomposers: List<Recomposer>): RecompositionRecorder {
      val recorder = RecompositionRecorder()
      try {
        for (recomposer in recomposers) {
          val handle = RecompositionObserver.install(recomposer, recorder.listener)
          synchronized(recorder.handles) { recorder.handles.add(handle) }
        }
      } catch (t: Throwable) {
        recorder.close()
        throw t
      }
      return recorder
    }

    /** The scope's slot-table identity: the anchor of its restart group. */
    internal fun identityOf(scope: RecomposeScope): Any? {
      try {
        if (scope is IdentifiableRecomposeScope) return scope.identity
      } catch (_: LinkageError) {
        // A runtime before 1.12: no IdentifiableRecomposeScope.
      }
      return field(scope, "anchor")
    }

    /**
     * Has [composition]'s composer keep every scope it runs joined to its group from now on: else
     * only a scope that read state keeps its anchor, and one its caller re-ran (a parameter change)
     * could not be named. The composer's own switch for this, `forceRecomposeScopes`, is what
     * `Composer.collectParameterInformation` sets for Android Studio's inspector; that call also
     * turns source markers on, which mid-composition drops the source information of the groups it
     * recomposes, so the flag is set alone.
     */
    private fun keepScopeIdentities(composition: Any) {
      try {
        val composer = field(composition, "composer") ?: return
        var type: Class<*>? = composer.javaClass
        while (type != null) {
          val flag = type.declaredFields.firstOrNull { it.name == "forceRecomposeScopes" }
          if (flag != null) {
            flag.isAccessible = true
            flag.setBoolean(composer, true)
            return
          }
          type = type.superclass
        }
      } catch (_: Throwable) {
        // Another runtime's layout: such scopes stay unnamed.
      }
    }

    /** A composition's slot table: `slotStorage` (1.13), `slotTable` before. */
    private fun dataOf(composition: Any): CompositionData? =
      (field(composition, "slotStorage") ?: field(composition, "slotTable")) as? CompositionData

    private fun field(receiver: Any, name: String): Any? {
      var type: Class<*>? = receiver.javaClass
      while (type != null) {
        try {
          val field = type.getDeclaredField(name)
          field.isAccessible = true
          return field.get(receiver)
        } catch (_: NoSuchFieldException) {
          type = type.superclass
        } catch (_: RuntimeException) {
          return null
        }
      }
      return null
    }

    private fun boundsOf(node: Any?): Rect? {
      val coordinates = (node as? LayoutInfo)?.coordinates ?: return null
      return try {
        if (coordinates.isAttached) coordinates.boundsInRoot().takeIf { !it.isEmpty } else null
      } catch (_: RuntimeException) {
        null
      }
    }

    private fun union(a: Rect, b: Rect) =
      Rect(
        minOf(a.left, b.left),
        minOf(a.top, b.top),
        maxOf(a.right, b.right),
        maxOf(a.bottom, b.bottom),
      )

    private fun Rect.toBounds() =
      RecompositionBounds(
        x = left.roundToInt(),
        y = top.roundToInt(),
        width = width.roundToInt(),
        height = height.roundToInt(),
      )

    private val NAME = Regex("""C\(([^)]+)\)""")
    private val FILE = Regex("""([A-Za-z0-9_.$-]+\.kt)""")

    /** The composable a group's source information names (`C(Name)`, `CC(Name)`), if any. */
    internal fun functionName(sourceInfo: String): String? =
      NAME.find(sourceInfo)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    /** The file a group's source information names (after `:`), if any. */
    internal fun sourceFile(sourceInfo: String): String? =
      FILE.find(sourceInfo.substringAfterLast(':', ""))?.groupValues?.get(1)
  }
}
