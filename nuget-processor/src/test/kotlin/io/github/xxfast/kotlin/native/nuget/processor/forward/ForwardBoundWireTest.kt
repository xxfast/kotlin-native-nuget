package io.github.xxfast.kotlin.native.nuget.processor.forward

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A bound C# interface's wire is spelled in `ForwardBoundWire.kt` and nowhere else, so a second
 * [BoundWire] is a compile error at every spelling instead of a grep.
 */
class ForwardBoundWireTest {

  private val sources: List<File> = File("src/main/kotlin").walkTopDown()
    .filter { file -> file.isFile && file.extension == "kt" && file.name != "ForwardBoundWire.kt" }
    .toList()

  @Test
  fun `no bound GCHandle helper is spelled outside the funnel`() {
    assertTrue(sources.isNotEmpty(), "no sources under ${File("src/main/kotlin").absolutePath}")
    // `GiveGcHandle` and `TakeGcHandle` exist only for bound interfaces, so neither may appear.
    val offenders: List<String> = sources.flatMap { file ->
      file.readLines().mapIndexedNotNull { index, line ->
        val spelled: Boolean = "GiveGcHandle" in line || "TakeGcHandle" in line
        if (spelled) "${file.name}:${index + 1}: ${line.trim()}" else null
      }
    }

    assertEquals(emptyList(), offenders)
  }

  /**
   * `GCHandle.Alloc(` is also how callbacks, flows, cancellation sources, async tasks and managed
   * lambdas root their own C# objects, none of which is a bound interface. Those uses are pinned
   * per file: a new one in any file fails here, and is either a bound type (route it through the
   * funnel) or another protocol's own handle (raise its count).
   */
  @Test
  fun `GCHandle Alloc outside the funnel is only the non-bound protocols`() {
    val expected: Map<String, Int> = mapOf(
      "CirAnyRenderer.kt" to 1,
      "CirBridgeRenderer.kt" to 2,
      "CirCallbackRenderer.kt" to 5,
      "CirClassRenderer.kt" to 1,
      "CirConcurrencyRenderer.kt" to 1,
      "CirFlowRenderer.kt" to 1,
      "CirFunctionRenderer.kt" to 4,
      "CirManagedLambdaRenderer.kt" to 4,
      "CirSharedFlowRenderer.kt" to 1,
    )

    val actual: Map<String, Int> = sources
      .associate { file -> file.name to file.readText().split("GCHandle.Alloc(").size - 1 }
      .filterValues { count -> count > 0 }

    assertEquals(expected, actual)
  }

  @Test
  fun `the erased take is read off the bound boxes' wire`() {
    val wires: List<BoundWire> = listOf(BoundWire.GcHandle, BoundWire.GcHandle)

    assertEquals("TakeGcHandle<T>(boundGcHandle)", wires.csharpErasedTakeCall("T", "boundGcHandle"))
  }

  @Test
  fun `the erased take keeps its spelling with no bound box`() {
    val wires: List<BoundWire> = emptyList()

    assertEquals("TakeGcHandle<T>(boundGcHandle)", wires.csharpErasedTakeCall("T", "boundGcHandle"))
  }

  @Test
  fun `the async End name stays the simple name without a namesake`() {
    val bound = BridgeType.BoundInterface("test.menagerie.IFeedable", "global::Test.Menagerie.IFeedable")

    val name: String = BridgeType.AsyncCallback(emptyList(), bound).forwardAsyncEndName()

    assertEquals("NugetAsyncBoundIFeedableEnd", name)
  }

  @Test
  fun `namesake bound interfaces get distinct async End names`() {
    val names: List<String> = listOf("global::Test.Menagerie.IFeedable", "global::Test.Kennel.IFeedable")
      .map { csharpType ->
        val bound = BridgeType.BoundInterface(
          qualifiedName = csharpType.removePrefix("global::").lowercase(),
          csharpType = csharpType,
          simpleNameCollides = true,
        )
        BridgeType.AsyncCallback(emptyList(), bound).forwardAsyncEndName()
      }

    assertEquals("NugetAsyncBoundTest_Menagerie_IFeedableEnd", names.first())
    assertNotEquals(names.first(), names.last())
  }
}
