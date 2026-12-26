package ee.schimke.composeai.daemon.pool

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.config.DaemonProperties
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The adoption messages round-trip through the worker codec, and the handshake prefix a spare
 * prints is the one `daemon-client`'s `SandboxSparePool` scans for — the two live in different
 * modules and must agree as bytes.
 */
val SandboxWorkerProtocolConfigureTest by testSuite {
  test("configure carries the properties and the adopting pid") {
    val request: WorkerRequest =
      WorkerRequest.Configure(
        systemProperties =
          mapOf(
            DaemonProperties.Names.USER_CLASS_DIRS to "/catalog/classes",
            "composeai.render.outputDir" to "/catalog/renders",
          ),
        parentPid = 4242,
      )
    val line = workerJson.encodeToString(WorkerRequest.serializer(), request)
    assertTrue(line.contains("\"type\":\"configure\""), line)
    assertEquals(request, workerJson.decodeFromString(WorkerRequest.serializer(), line))
  }

  test("configured carries the worker pid") {
    val response: WorkerResponse = WorkerResponse.Configured(pid = 99)
    val line = workerJson.encodeToString(WorkerResponse.serializer(), response)
    assertTrue(line.contains("\"type\":\"configured\""), line)
    assertEquals(response, workerJson.decodeFromString(WorkerResponse.serializer(), line))
  }

  test("release round-trips as a request of its own") {
    val line = workerJson.encodeToString(WorkerRequest.serializer(), WorkerRequest.Release)
    assertTrue(line.contains("\"type\":\"release\""), line)
    assertEquals(
      WorkerRequest.Release,
      workerJson.decodeFromString(WorkerRequest.serializer(), line),
    )
  }

  test("the spare handshake prefix is what the spare pool scans for") {
    assertEquals("composeai-spare-worker: listening", SandboxWorkerMain.SPARE_HANDSHAKE_PREFIX)
  }
}
