package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-030: every synchronous export of a flow member runs the member itself, and a getter, a
 * method or a setter can throw before it has a flow to answer. A throw that leaves a `@CName`
 * export ends the process, so each one carries the error slot and its C# half reads it.
 *
 * `_collect` and `_emit` are not here: they launch, and report through their callbacks.
 */
class Tier1FlowReadErrorSlotTest {

  private val result: Tier1Result by lazy {
    Tier1Harness.run(FIXTURE, libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore))
  }

  @Test
  fun `every synchronous flow export guards the member it runs`() {
    assertEquals(emptyList(), result.kspWarnings.filter { "SKIPPED" in it })
    assertTrue(result.compiledClean, "generated Kotlin must compile; got: ${result.compileErrors}")
    val exports: List<String> = result.generated
      .split(Regex("""(?=@CName)"""))
      .filter { export -> "__kiosk_" in export || "Crate<" in export }
      .filterNot { export -> "onNext" in export || "callbackPtr" in export }
      .filterNot { export -> "_dispose" in export }
    val unguarded: List<String> = exports
      .filterNot { export -> "errorOut" in export && "catch (e: Throwable)" in export }
      .map { export -> requireNotNull(Regex("""@CName\("([^"]+)""").find(export)).groupValues[1] }
    assertEquals(emptyList(), unguarded)
    // The members below must all have reached the flow route, or the list above proves nothing.
    val names: String = exports.joinToString("\n") { export -> export.lineSequence().first() }
    listOf(
      "get_menu_flow", "get_menu_has_value", "set_menu", "set_menu_source",
      "get_open_value", "get_queue_value", "get_closed_has_value", "get_calls_replay_cache",
      "orders_value", "maybe_value", "maybe_has_value", "late_has_value", "stock", "bells",
      "tagged_value", "tagged_flow", "counts_value",
    ).forEach { name -> assertContains(names, name) }
  }

  @Test
  fun `the generated reads throw what the slot carries and compile`() {
    val csharp: String = result.generatedCSharp
    assertContains(
      csharp, "NugetErrorNative.Check(Native_GetOpenValue(_handle, out IntPtr error), error)",
    )
    assertContains(
      csharp, "if (!NugetErrorNative.Check(Native_GetClosedHasValue(_handle, out IntPtr error), error))",
    )
    // A collection argument's handle is released before the slot is read.
    assertContains(csharp, "NugetErrorNative.Check(flow, error);")
    assertContains(csharp, "if (!NugetErrorNative.Check(hasValue, error))")
    Tier1CSharpCompile.assertCompiles(result, CONSUMER, allowUnsafe = true)
  }

  private companion object {
    val FIXTURE: String = """
      package tier1.flowreads

      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.MutableSharedFlow
      import kotlinx.coroutines.flow.MutableStateFlow
      import kotlinx.coroutines.flow.SharedFlow
      import kotlinx.coroutines.flow.StateFlow

      @JvmInline
      value class Crate<T>(val item: T)

      class Kiosk {
        var menu: Flow<Int>?
          get() = error("no menu")
          set(value) { error("no menu") }
        val open: StateFlow<Boolean> get() = error("shut")
        val queue: MutableStateFlow<Int> get() = error("shut")
        val closed: StateFlow<Int>? get() = error("shut")
        val calls: SharedFlow<Int> get() = error("shut")

        fun orders(error: Int): StateFlow<Int> = error("shut")
        fun maybe(hasValue: Int, tags: List<String>): StateFlow<Int>? = error("shut")
        fun late(tags: List<String>): Flow<Int>? = error("shut")
        fun stock(tags: List<String>): MutableStateFlow<Int> = error("shut")
        fun bells(tags: List<String>): MutableSharedFlow<Int> = error("shut")
        fun tagged(tags: List<String>): StateFlow<String> = error("shut")
      }

      fun <T> Crate<T>.counts(tags: List<String>): StateFlow<Int> = error("shut")
      fun <T> Crate<T>.stock(tags: List<String>): MutableStateFlow<Int> = error("shut")
    """.trimIndent()

    val CONSUMER: String = """
      using System.Collections.Generic;
      using Interop;

      namespace Consumer
      {
          public static class Probe
          {
              public static object?[] Run(Kiosk kiosk, Crate<string> crate, List<string> tags) =>
                  new object?[]
                  {
                      kiosk.Menu, kiosk.Open.Value, kiosk.Queue.Value, kiosk.Closed?.Value,
                      kiosk.Calls.ReplayCache, kiosk.Orders(1).Value, kiosk.Maybe(1, tags)?.Value,
                      kiosk.Late(tags), kiosk.Stock(tags).Value, kiosk.Bells(tags),
                      kiosk.Tagged(tags).Value, crate.Counts(tags).Value,
                      crate.Stock(tags).Value,
                  };
          }
      }
    """.trimIndent()
  }
}
