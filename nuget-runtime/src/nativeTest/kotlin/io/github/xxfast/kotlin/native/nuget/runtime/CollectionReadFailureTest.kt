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
 * ADR-245 slice 5: a library collection whose own `get`, `size` or iterator throws hands C# the
 * error through the read's trailing error slot, never an uncaught throw that aborts the host.
 * Driven through the real exports, the way the generated C# reads a collection.
 */
class CollectionReadFailureTest {

  private val message = "Oreo knocked the second bowl off the shelf"

  /** Throws at index 1, or from `size` when [sizeThrows]. */
  private inner class BrokenList(private val sizeThrows: Boolean = false) : AbstractList<String>() {
    override val size: Int get() = if (sizeThrows) error(message) else 3
    override fun get(index: Int): String = if (index == 1) error(message) else "bowl $index"
  }

  /** A set whose iterator throws after the first element. */
  private inner class BrokenSet : AbstractSet<String>() {
    override val size: Int get() = 3
    override fun iterator(): Iterator<String> = iterator {
      yield("bowl 0")
      error(message)
    }
  }

  /** A map whose entry iterator throws after the first entry. */
  private inner class BrokenMap : AbstractMap<String, String>() {
    override val entries: Set<Map.Entry<String, String>> = BrokenEntries()
  }

  private inner class BrokenEntries : AbstractSet<Map.Entry<String, String>>() {
    override val size: Int get() = 3
    override fun iterator(): Iterator<Map.Entry<String, String>> = iterator {
      yield(Entry("bowl 0", "kibble"))
      error(message)
    }
  }

  private class Entry(override val key: String, override val value: String) :
    Map.Entry<String, String>

  /** Runs [read] with a fresh error slot; the slot's value after the call. */
  private fun failureOf(read: (COpaquePointer) -> Unit): COpaquePointer? = memScoped {
    val slot: COpaquePointerVar = alloc<COpaquePointerVar>()
    slot.value = null
    read(slot.ptr)
    slot.value
  }

  private fun assertFailedWithMessage(error: COpaquePointer?) {
    assertNotNull(error, "expected the error slot to be written")
    assertEquals("kotlin.IllegalStateException", export_nuget_error_type(error))
    assertEquals(message, export_nuget_error_message(error))
    NugetHandles.release(error)
  }

  private fun withHandle(value: Any, block: (COpaquePointer) -> Unit) {
    val handle: COpaquePointer = NugetHandles.retain(value)
    try {
      block(handle)
    } finally {
      NugetHandles.release(handle)
    }
  }

  @Test
  fun `a list read that throws writes the error slot and returns null`() =
    withHandle(BrokenList()) { handle ->
      var first: COpaquePointer? = null
      val untouched: COpaquePointer? =
        failureOf { slot -> first = export_nuget_list_get(handle, 0, slot) }
      assertNull(untouched, "expected a good read to leave the error slot alone")
      val read: COpaquePointer = assertNotNull(first)
      assertEquals("bowl 0", read.asStableRef<Any>().get())
      NugetHandles.release(read)
      var second: COpaquePointer? = null
      assertFailedWithMessage(failureOf { slot -> second = export_nuget_list_get(handle, 1, slot) })
      assertNull(second)
    }

  @Test
  fun `a list count that throws writes the error slot`() =
    withHandle(BrokenList(sizeThrows = true)) { handle ->
      var count: Int = -1
      assertFailedWithMessage(failureOf { slot -> count = export_nuget_list_count(handle, slot) })
      assertEquals(0, count)
    }

  @Test
  fun `a set read that throws writes the error slot`() = withHandle(BrokenSet()) { handle ->
    var element: COpaquePointer? = null
    assertFailedWithMessage(
      failureOf { slot -> element = export_nuget_set_element_at(handle, 0, slot) },
    )
    assertNull(element)
  }

  @Test
  fun `a map key or value read that throws writes the error slot`() =
    withHandle(BrokenMap()) { handle ->
      assertFailedWithMessage(failureOf { slot -> export_nuget_map_key_at(handle, 0, slot) })
      assertFailedWithMessage(failureOf { slot -> export_nuget_map_value_at(handle, 0, slot) })
      assertEquals(3, export_nuget_map_count(handle, null))
    }

  /**
   * PR #631 review 8: a good read clears the slot rather than leaving whatever it held, so a slot
   * reused after a failure (or never zeroed, under C#'s `SkipLocalsInit`) never reads as an error.
   */
  @Test
  fun `a good read clears an error slot that already held a pointer`() =
    withHandle(BrokenList()) { handle ->
      val stale: COpaquePointer = NugetHandles.retain("a stale error")
      try {
        val read: COpaquePointer? = memScoped {
          val slot: COpaquePointerVar = alloc<COpaquePointerVar>()
          slot.value = stale
          val element: COpaquePointer? = export_nuget_list_get(handle, 0, slot.ptr)
          assertNull(slot.value, "expected a good read to clear the error slot")
          element
        }
        NugetHandles.release(assertNotNull(read))
      } finally {
        NugetHandles.release(stale)
      }
    }

  /** A library's own exception, mapped only by its module's rows. */
  private class Spilt : Exception("Mylo spilt the kibble")

  /**
   * Known limitation, pinned rather than intended: a collection read classifies with the module's
   * rows only once a mint site installed them, and no collection export installs them. Before that
   * a library's own exception has no mapped row, so C# sees it untyped.
   */
  @Test
  fun `known limitation - a list read maps a library exception only once a classifier is in`() {
    val installed: ((Throwable) -> String?)? = nugetModuleMappedType.value
    val spilt: List<String> = object : AbstractList<String>() {
      override val size: Int get() = 1
      override fun get(index: Int): String = throw Spilt()
    }
    try {
      nugetModuleMappedType.value = null
      assertEquals("", mappedRowOf(spilt))
      nugetInstallMappedType { t -> if (t is Spilt) "library.Spilt" else nugetStdlibMappedType(t) }
      assertEquals("library.Spilt", mappedRowOf(spilt))
    } finally {
      nugetModuleMappedType.value = installed
    }
  }

  /** The mapped row the first read of [list] reports. */
  private fun mappedRowOf(list: List<String>): String {
    var row = "unread"
    withHandle(list) { handle ->
      val error: COpaquePointer =
        assertNotNull(failureOf { slot -> export_nuget_list_get(handle, 0, slot) })
      row = export_nuget_error_cause_mapped_type(error, 0)
      NugetHandles.release(error)
    }
    return row
  }
}
