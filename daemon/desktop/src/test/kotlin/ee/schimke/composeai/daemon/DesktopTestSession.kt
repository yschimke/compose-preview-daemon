package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.TestSession
import de.infix.testBalloon.framework.core.testScope

/**
 * Runs this module's tests without a coroutine `TestScope`. While one is active, kotlinx's test
 * machinery takes every uncaught coroutine exception in the JVM, so a failing recomposition never
 * reaches the handler `DesktopRecordingSession` reports it from. The tests drive real scenes in
 * real time, so they have no use for a virtual clock.
 */
class DesktopTestSession :
  TestSession(testConfig = DefaultConfiguration.testScope(isEnabled = false))
