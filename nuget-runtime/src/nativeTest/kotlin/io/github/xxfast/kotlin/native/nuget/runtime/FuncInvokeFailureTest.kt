@file:OptIn(ExperimentalForeignApi::class, NugetRuntimeApi::class)

package io.github.xxfast.kotlin.native.nuget.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value

/**
 * A Kotlin lambda C# invokes can throw. Uncaught in a `@CName` export that ends the process, so
 * each arity writes it to the trailing error slot, as a collection read does.
 */
class FuncInvokeFailureTest {

  private fun lambda(arity: Int, body: () -> Any?): Any {
    val one: (Any?) -> Any? = { body() }
    val two: (Any?, Any?) -> Any? = { _, _ -> body() }
    val three: (Any?, Any?, Any?) -> Any? = { _, _, _ -> body() }
    return listOf(body, one, two, three)[arity]
  }

  private fun invoke(arity: Int, handle: COpaquePointer, error: COpaquePointer): COpaquePointer? =
    when (arity) {
      0 -> export_nuget_func0_invoke(handle, error)
      1 -> export_nuget_func1_invoke(handle, null, error)
      2 -> export_nuget_func2_invoke(handle, null, null, error)
      else -> export_nuget_func3_invoke(handle, null, null, null, error)
    }

  @Test
  fun `every arity reports a throw in the slot`() {
    val live: Long = NugetHandles.live.value
    (0..3).forEach { arity ->
      val handle: COpaquePointer =
        NugetHandles.retain(lambda(arity) { error("Oreo broke the bowl") })
      memScoped {
        val error: COpaquePointerVar = alloc()
        assertNull(invoke(arity, handle, error.ptr))
        val envelope: COpaquePointer = assertNotNull(error.value, "arity $arity reported nothing")
        assertEquals("Oreo broke the bowl", export_nuget_error_message(envelope))
        NugetHandles.release(envelope)
      }
      NugetHandles.release(handle)
    }
    assertEquals(live, NugetHandles.live.value)
  }

  /** The slot is written on success too, so what C# left in it is never read as an error. */
  @Test
  fun `every arity clears the slot on success`() {
    (0..3).forEach { arity ->
      val handle: COpaquePointer = NugetHandles.retain(lambda(arity) { 9 })
      memScoped {
        val error: COpaquePointerVar = alloc()
        error.value = handle
        val result: COpaquePointer = assertNotNull(invoke(arity, handle, error.ptr))
        assertNull(error.value)
        assertEquals(9, result.asStableRef<Any>().get())
        NugetHandles.release(result)
      }
      NugetHandles.release(handle)
    }
  }
}
