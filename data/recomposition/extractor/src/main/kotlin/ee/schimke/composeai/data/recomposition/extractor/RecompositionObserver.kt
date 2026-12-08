@file:OptIn(ExperimentalComposeRuntimeApi::class)

package ee.schimke.composeai.data.recomposition.extractor

import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.CompositionObserverHandle
import androidx.compose.runtime.tooling.CompositionRegistrationObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.observe

/**
 * Installs a [CompositionObserver] on every composition a [Recomposer] holds, now and later, and
 * reports each scope's exits, state invalidations and disposal to a [Listener]. Shared by every
 * host of `compose/recomposition`: the daemon's desktop connector and [RecompositionRecorder].
 *
 * [CompositionObserver] is `@ExperimentalComposeRuntimeApi`: a runtime that renamed it fails the
 * install with a [LinkageError], which callers catch and report as "instrumentation unavailable".
 */
object RecompositionObserver {
  /** What the observer reports. Called on the recomposer's thread. */
  interface Listener {
    /** [scope]'s body ran to completion: one recomposition (or its first composition). */
    fun onScopeRecomposed(scope: RecomposeScope)

    /** A snapshot write to a state [scope] read invalidated it. */
    fun onScopeInvalidatedByState(scope: RecomposeScope)

    /** [scope] left the composition. */
    fun onScopeDisposed(scope: RecomposeScope)

    /** [composition] joined [Recomposer]'s, including those already there at install. */
    fun onCompositionRegistered(composition: ObservableComposition) {}
  }

  /**
   * Observes every composition of [recomposer] until the returned handle is disposed. Also reports
   * the compositions registered before the call, synchronously, so an install after the first
   * render still sees the live tree.
   */
  fun install(recomposer: Recomposer, listener: Listener): CompositionObserverHandle {
    val perCompositionHandles = mutableListOf<CompositionObserverHandle>()
    val perCompositionObserver =
      object : CompositionObserver {
        override fun onBeginComposition(composition: ObservableComposition) {}

        // Counted at exit, not entry: a body that throws midway did not recompose.
        override fun onScopeEnter(scope: RecomposeScope) {}

        override fun onReadInScope(scope: RecomposeScope, value: Any) {}

        override fun onScopeExit(scope: RecomposeScope) {
          listener.onScopeRecomposed(scope)
        }

        override fun onEndComposition(composition: ObservableComposition) {}

        override fun onScopeInvalidated(scope: RecomposeScope, value: Any?) {
          // A non-null value is the state object whose write invalidated the scope; null is an
          // unconditional `invalidate()`, which says nothing about state. A scope that recomposes
          // without landing here re-ran because its caller did: a parameter change.
          if (value != null) listener.onScopeInvalidatedByState(scope)
        }

        override fun onScopeDisposed(scope: RecomposeScope) {
          listener.onScopeDisposed(scope)
        }
      }
    val registrationObserver =
      object : CompositionRegistrationObserver {
        override fun onCompositionRegistered(composition: ObservableComposition) {
          val handle = composition.setObserver(perCompositionObserver)
          synchronized(perCompositionHandles) { perCompositionHandles.add(handle) }
          listener.onCompositionRegistered(composition)
        }

        // Its handle is disposed with the rest; disposing it now would be a no-op.
        override fun onCompositionUnregistered(composition: ObservableComposition) {}
      }
    val recomposerHandle = recomposer.observe(registrationObserver)
    return object : CompositionObserverHandle {
      override fun dispose() {
        runCatching { recomposerHandle.dispose() }
        val handles = synchronized(perCompositionHandles) { perCompositionHandles.toList() }
        for (handle in handles) runCatching { handle.dispose() }
      }
    }
  }
}
