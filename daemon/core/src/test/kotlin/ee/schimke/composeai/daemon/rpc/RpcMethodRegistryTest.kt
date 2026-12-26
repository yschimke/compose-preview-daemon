package ee.schimke.composeai.daemon.rpc

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.JsonRpcRequest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Targeted tests for [RpcMethodRegistry], the map `JsonRpcServer.handleRequest` dispatches through
 * instead of the `when (req.method)` it used to carry (issue #5166). The invariants that used to be
 * upheld by the `when` -- one arm per method, an unmatched method falling through to `method not
 * found` -- now live here, so a feature registering its own handlers can't quietly shadow
 * another's.
 */
val RpcMethodRegistryTest by testSuite {
  test("handler dispatches to the registered method") {
    val seen = mutableListOf<String>()
    val registry = RpcMethodRegistry.build { register("history/list") { seen += it.method } }
    registry.handler("history/list")!!.handle(request("history/list"))
    assertEquals(listOf("history/list"), seen)
  }

  test("an unregistered method has no handler -- the caller answers method not found") {
    val registry = RpcMethodRegistry.build { register("renderNow") {} }
    assertNull(registry.handler("nope"))
  }

  test("registering the same method twice fails loudly rather than shadowing") {
    val e =
      assertFailsWith<IllegalArgumentException> {
        RpcMethodRegistry.build {
          register("history/list") {}
          register("history/list") {}
        }
      }
    assertTrue(e.message!!.contains("history/list"))
  }

  test("methods reports every registered name") {
    val registry = RpcMethodRegistry.build {
      register("initialize") {}
      register("shutdown") {}
    }
    assertEquals(setOf("initialize", "shutdown"), registry.methods)
  }
}

private fun request(method: String) = JsonRpcRequest(id = 1L, method = method, params = null)
