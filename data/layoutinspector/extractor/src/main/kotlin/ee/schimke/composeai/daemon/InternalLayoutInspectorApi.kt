package ee.schimke.composeai.daemon

/**
 * The layout walk's internals that the daemon's connector shares (the modifier token resolver, the
 * font labels): public only because the connector is another module. Not for other callers; they
 * change with the walk.
 */
@RequiresOptIn(
  message = "The layout inspector's internals, shared with the daemon's connector only.",
  level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
annotation class InternalLayoutInspectorApi
