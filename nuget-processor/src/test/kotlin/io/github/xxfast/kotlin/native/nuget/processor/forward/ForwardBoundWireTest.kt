package io.github.xxfast.kotlin.native.nuget.processor.forward

import io.github.xxfast.kotlin.native.nuget.processor.cir.CirAsyncEnd
import io.github.xxfast.kotlin.native.nuget.processor.cir.distinctAsyncEnds
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A bound C# interface's wire is spelled in `ForwardBoundWire.kt` and nowhere else, so a second
 * [BoundWire] is a compile error at every spelling instead of a grep.
 */
class ForwardBoundWireTest {

  private val root: File = File("src/main/kotlin")

  /** Every main source but the funnel, keyed by its path under [root] with `/` separators. */
  private val sources: Map<String, String> = root.walkTopDown()
    .filter { file -> file.isFile && file.extension == "kt" && file.name != "ForwardBoundWire.kt" }
    .associate { file -> file.relativeTo(root).invariantSeparatorsPath to file.readText() }

  private fun offenders(spelled: (String) -> Boolean): List<String> =
    sources.flatMap { (path, text) ->
      text.lines().mapIndexedNotNull { index, line ->
        if (spelled(line)) "$path:${index + 1}: ${line.trim()}" else null
      }
    }

  private fun counts(literal: String): Map<String, Int> = sources
    .mapValues { (_, text) -> text.split(literal).size - 1 }
    .filterValues { count -> count > 0 }

  @Test
  fun `no bound GCHandle helper is spelled outside the funnel`() {
    assertTrue(sources.isNotEmpty(), "no sources under ${root.absolutePath}")
    // `GiveGcHandle` and `TakeGcHandle` exist only for bound interfaces, so neither may appear:
    // not at a typed position, and not in `NugetMarshal`'s own `FromHandle<T>` take either.
    val offenders: List<String> = offenders { line -> "GiveGcHandle" in line || "TakeGcHandle" in line }

    assertEquals(emptyList(), offenders)
  }

  /**
   * The reverse pipeline's Kotlin helpers are spelled only by the funnel's `valueExpression` and
   * `handleOutExpression`. The template form only: the `nuget{Iface}Value` in KDoc is prose.
   */
  @Test
  fun `no Kotlin bound helper template outside the funnel`() {
    val offenders: List<String> = offenders { line -> "nuget\${" in line }

    assertEquals(emptyList(), offenders)
  }

  /** A wire is named where it is minted (the classifier) and spelled (the funnel), nowhere else. */
  @Test
  fun `the GcHandle wire is named only where it is minted`() {
    val allowed: Set<String> = setOf(
      "io/github/xxfast/kotlin/native/nuget/processor/forward/ForwardMarshallingModel.kt",
      "io/github/xxfast/kotlin/native/nuget/processor/forward/ForwardBridgeTypeClassifier.kt",
    )

    val offenders: List<String> = offenders { line -> "BoundWire.GcHandle" in line }
      .filterNot { offender -> offender.substringBefore(':') in allowed }

    assertEquals(emptyList(), offenders)
  }

  /**
   * `GCHandle.Alloc(`, `.ToIntPtr(` and `.FromIntPtr(` are also how callbacks, flows, cancellation
   * sources, async tasks, managed lambdas and the bridge token probe (`TryResolveCSharp`) root and
   * read their own C# objects, none of which is a bound interface. Those uses are pinned per file:
   * a new one fails here, and is either a bound type (route it through the funnel) or another
   * protocol's own handle (raise its count).
   */
  @Test
  fun `GCHandle outside the funnel is only the non-bound protocols`() {
    val cir = "io/github/xxfast/kotlin/native/nuget/processor/cir"
    val rooted: Map<String, Int> = mapOf(
      "$cir/CirAnyRenderer.kt" to 1,
      "$cir/CirBridgeRenderer.kt" to 2,
      "$cir/CirCallbackRenderer.kt" to 5,
      "$cir/CirClassRenderer.kt" to 1,
      "$cir/CirConcurrencyRenderer.kt" to 1,
      "$cir/CirFlowRenderer.kt" to 1,
      "$cir/CirFunctionRenderer.kt" to 4,
      "$cir/CirManagedLambdaRenderer.kt" to 4,
      "$cir/CirSharedFlowRenderer.kt" to 1,
    )
    val pointed: Map<String, Int> = mapOf(
      "$cir/CirAnyRenderer.kt" to 1,
      "$cir/CirBridgeRenderer.kt" to 2,
      "$cir/CirCallbackRenderer.kt" to 5,
      "$cir/CirClassRenderer.kt" to 1,
      "$cir/CirConcurrencyRenderer.kt" to 1,
      "$cir/CirFlowRenderer.kt" to 1,
      "$cir/CirFunctionRenderer.kt" to 3,
      "$cir/CirManagedLambdaRenderer.kt" to 4,
      "$cir/CirSharedFlowRenderer.kt" to 1,
    )
    val read: Map<String, Int> = mapOf(
      "$cir/CirAnyRenderer.kt" to 1,
      "$cir/CirCallbackRenderer.kt" to 11,
      "$cir/CirFlowRenderer.kt" to 1,
      "$cir/CirManagedLambdaRenderer.kt" to 9,
      "$cir/CirMarshalRenderer.kt" to 1,
    )

    assertEquals(rooted, counts("GCHandle.Alloc("), "GCHandle.Alloc(")
    assertEquals(pointed, counts("GCHandle.ToIntPtr("), "GCHandle.ToIntPtr(")
    assertEquals(read, counts("GCHandle.FromIntPtr("), "GCHandle.FromIntPtr(")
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
  fun `equal async Ends collapse to one`() {
    val end = CirAsyncEnd("NugetAsyncBoundIFeedableEnd", "IntPtr", "read<A>")

    assertEquals(listOf(end), distinctAsyncEnds(listOf(end, end)))
  }

  @Test
  fun `two different async Ends under one name fail generation`() {
    val first = CirAsyncEnd("NugetAsyncBoundIFeedableEnd", "IntPtr", "read<A.IFeedable>")
    val second = CirAsyncEnd("NugetAsyncBoundIFeedableEnd", "IntPtr", "read<B.IFeedable>")

    val failure: IllegalStateException = assertFailsWith { distinctAsyncEnds(listOf(first, second)) }

    assertContains(failure.message.orEmpty(), "read<A.IFeedable>")
    assertContains(failure.message.orEmpty(), "read<B.IFeedable>")
  }
}
