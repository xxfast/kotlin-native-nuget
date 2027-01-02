package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-037 and ADR-039: the subscribe export hands Kotlin the listener and nothing else, so an
 * `add`/`remove` pair is a subscription only when that call compiles: the listener first, every
 * other parameter optional. A lambda pair that needs more is refused, since Kotlin would keep a
 * delegate C# frees when `AddX` returns. A listener interface pair is two ordinary members.
 */
class Tier1ListenerPairParametersTest {

  @Test
  fun `a pair that takes its listener alone is a subscription`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.listenerplain

      interface TapListener {
        fun onTap(litres: Int)
      }

      class Sink {
        fun addTap(listener: TapListener) {}
        fun removeTap(listener: TapListener) {}
        fun subscribeLeak(listener: TapListener) {}
        fun unsubscribeLeak(listener: TapListener) {}
        fun addDrip(listener: (Int) -> Unit) {}
        fun removeDrip(listener: (Int) -> Unit) {}
        fun subscribeDrop(listener: (Int) -> Unit) {}
        fun unsubscribeDrop(listener: (Int) -> Unit) {}
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertNothingSkipped()
    result.assertListenerMembers(
      "public IDisposable AddTap(global::Interop.ITapListener listener)",
      "public IDisposable SubscribeLeak(global::Interop.ITapListener listener)",
      "public IDisposable AddDrip(Action<int> listener)",
      "public IDisposable SubscribeDrop(Action<int> listener)",
    )
  }

  @Test
  fun `an interface pair that needs more than its listener binds as two ordinary members`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.listenerparameters

      interface TapListener {
        fun onTap(litres: Int)
      }

      class Sink {
        fun addTap(listener: TapListener, litres: Int) {}
        fun removeTap(listener: TapListener) {}
        fun addSplash(litres: Int = 1, listener: TapListener) {}
        fun removeSplash(listener: TapListener) {}
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertNothingSkipped()
    result.assertListenerMembers(
      "public void AddTap(global::Interop.ITapListener listener, int litres)",
      "public void RemoveTap(global::Interop.ITapListener listener)",
      "public void AddSplash(int? litres, global::Interop.ITapListener listener)",
      "public void RemoveSplash(global::Interop.ITapListener listener)",
    )
  }

  /** Two per-call members would leave Kotlin with a delegate C# frees when `AddDrip` returns. */
  @Test
  fun `a lambda pair that needs more than its listener is refused by name`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.lambdaparameters

      class Sink {
        fun addDrip(litres: Int, listener: (Int) -> Unit) {}
        fun removeDrip(litres: Int, listener: (Int) -> Unit) {}
        fun addDrop(listener: (Int) -> Unit) {}
        fun removeDrop(listener: (Int) -> Unit, force: Boolean) {}
        fun subscribeSplash(litres: Int = 1, listener: (Int) -> Unit) {}
        fun unsubscribeSplash(listener: (Int) -> Unit) {}
        fun addLeak(listener: suspend (Int) -> Unit, litres: Int) {}
        fun removeLeak(listener: suspend (Int) -> Unit) {}
        fun drain(listener: (Int) -> Unit) {}
      }

      class Crate<T>(val item: T) {
        fun addItem(litres: Int, listener: (T) -> Unit) {}
        fun removeItem(litres: Int, listener: (T) -> Unit) {}
      }

      sealed class Valve {
        class Open : Valve() {
          fun addTurn(litres: Int, listener: (Int) -> Unit) {}
          fun removeTurn(litres: Int, listener: (Int) -> Unit) {}
        }
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertListenerMembers()
    assertTrue("Drain(Action<int> listener)" in result.generatedCSharp)
    result.assertRefused(
      "Sink.addDrip", "Sink.removeDrip",
      "Sink.addDrop", "Sink.removeDrop",
      "Sink.subscribeSplash", "Sink.unsubscribeSplash",
      "Sink.addLeak", "Sink.removeLeak",
      "Crate.addItem", "Crate.removeItem",
      "Valve.Open.addTurn", "Valve.Open.removeTurn",
    )
    val drip: String = result.skipped().first { warning -> "Sink.addDrip" in warning }
    assertTrue("`addDrip` / `removeDrip` stored-callback pair is not bound" in drip, drip)
    assertTrue("take the listener first" in drip && "default" in drip, drip)
  }

  /** No base binds the pair either, so an override of one half has nothing to override (CS0115). */
  @Test
  fun `a refused lambda pair is refused on every class that overrides it`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.lambdaoverrides

      abstract class Fitting {
        abstract fun addDrip(litres: Int, listener: (Int) -> Unit)
        open fun removeDrip(litres: Int, listener: (Int) -> Unit) {}
      }

      class Tap : Fitting() {
        override fun addDrip(litres: Int, listener: (Int) -> Unit) {}
      }

      abstract class Tank<T> {
        abstract fun addFill(litres: Int, listener: (T) -> Unit)
        abstract fun removeFill(litres: Int, listener: (T) -> Unit)
      }

      class Barrel : Tank<Int>() {
        override fun addFill(litres: Int, listener: (Int) -> Unit) {}
        override fun removeFill(litres: Int, listener: (Int) -> Unit) {}
      }

      sealed interface Nozzle {
        fun addSpray(litres: Int, listener: (Int) -> Unit)
        fun removeSpray(litres: Int, listener: (Int) -> Unit)

        class Fan : Nozzle {
          override fun addSpray(litres: Int, listener: (Int) -> Unit) {}
          override fun removeSpray(litres: Int, listener: (Int) -> Unit) {}
        }
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertListenerMembers()
  }

  /** `ISource` declares both halves, so the class that implements it has to carry them (CS0535). */
  @Test
  fun `a lambda pair an exported interface declares stays on its implementations`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.lambdainterface

      interface Source {
        fun addDrip(litres: Int, listener: (Int) -> Unit)
        fun removeDrip(litres: Int, listener: (Int) -> Unit)
      }

      class Spring : Source {
        override fun addDrip(litres: Int, listener: (Int) -> Unit) {}
        override fun removeDrip(litres: Int, listener: (Int) -> Unit) {}
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertNothingSkipped()
  }

  @Test
  fun `a pair whose other parameters are optional is still a subscription`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.listenerdefaults

      interface LeakListener {
        fun onLeak(litres: Int)
      }

      class Pipe {
        fun addLeak(listener: LeakListener, loud: Boolean = false) {}
        fun removeLeak(listener: LeakListener) {}
        fun addDrop(listener: (Int) -> Unit, loud: Boolean = false) {}
        fun removeDrop(listener: (Int) -> Unit) {}
        fun addTap(listener: LeakListener, vararg tags: String) {}
        fun removeTap(listener: LeakListener) {}
        fun addDrip(listener: (Int) -> Unit, loud: Boolean = false, vararg tags: String) {}
        fun removeDrip(listener: (Int) -> Unit, vararg tags: String) {}
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertNothingSkipped()
    result.assertListenerMembers(
      "public IDisposable AddLeak(global::Interop.ILeakListener listener)",
      "public IDisposable AddDrop(Action<int> listener)",
      "public IDisposable AddTap(global::Interop.ILeakListener listener)",
      "public IDisposable AddDrip(Action<int> listener)",
    )
  }

  /** Kotlin forbids an `actual` from restating a default, so the exported half reports none. */
  @Test
  fun `a default the expect declaration writes keeps the pair a subscription`() {
    val result: Tier1Result = Tier1Harness.run(
      commonSources = mapOf(
        "Pipe.kt" to """
          package tier1.expectdefaults

          interface LeakListener {
            fun onLeak(litres: Int)
          }

          expect class Pipe() {
            fun addLeak(listener: LeakListener, loud: Boolean = false)
            fun removeLeak(listener: LeakListener)
            fun addDrop(listener: (Int) -> Unit, loud: Boolean = false)
            fun removeDrop(listener: (Int) -> Unit)
          }
        """.trimIndent(),
      ),
      sources = mapOf(
        "PipeActual.kt" to """
          package tier1.expectdefaults

          actual class Pipe {
            actual fun addLeak(listener: LeakListener, loud: Boolean) {}
            actual fun removeLeak(listener: LeakListener) {}
            actual fun addDrop(listener: (Int) -> Unit, loud: Boolean) {}
            actual fun removeDrop(listener: (Int) -> Unit) {}
          }
        """.trimIndent(),
      ),
    )

    result.assertBuilds()
    result.assertNothingSkipped()
    result.assertListenerMembers(
      "public IDisposable AddLeak(global::Interop.ILeakListener listener)",
      "public IDisposable AddDrop(Action<int> listener)",
    )
  }

  /** The arm has no `expect` half of its own: the default is on the one its base's member has. */
  @Test
  fun `an arm overriding an expect member with a default keeps the pair a subscription`() {
    val result: Tier1Result = Tier1Harness.run(
      commonSources = mapOf(
        "Valve.kt" to """
          package tier1.expectarm

          interface TurnListener {
            fun onTurn(degrees: Int)
          }

          expect sealed class Valve {
            open fun addTurn(listener: TurnListener, loud: Boolean = false)
            open fun removeTurn(listener: TurnListener)
            open fun addDrip(listener: (Int) -> Unit, loud: Boolean = false)
            open fun removeDrip(listener: (Int) -> Unit)
          }
        """.trimIndent(),
      ),
      sources = mapOf(
        "ValveActual.kt" to """
          package tier1.expectarm

          actual sealed class Valve {
            actual open fun addTurn(listener: TurnListener, loud: Boolean) {}
            actual open fun removeTurn(listener: TurnListener) {}
            actual open fun addDrip(listener: (Int) -> Unit, loud: Boolean) {}
            actual open fun removeDrip(listener: (Int) -> Unit) {}

            class Open : Valve() {
              override fun addTurn(listener: TurnListener, loud: Boolean) {}
              override fun removeTurn(listener: TurnListener) {}
              override fun addDrip(listener: (Int) -> Unit, loud: Boolean) {}
              override fun removeDrip(listener: (Int) -> Unit) {}
            }
          }
        """.trimIndent(),
      ),
    )

    result.assertBuilds()
    result.assertListenerMembers(
      "public IDisposable AddTurn(global::Interop.ITurnListener listener)",
      "public IDisposable AddDrip(Action<int> listener)",
    )
  }

  /** One half may spell a typealias where the other spells its type. */
  @Test
  fun `a default is found on an expect declaration that spells an alias`() {
    val result: Tier1Result = Tier1Harness.run(
      commonSources = mapOf(
        "Pipe.kt" to """
          package tier1.expectaliases

          typealias DropHandler = (Int) -> Unit
          typealias Litres = Int

          interface LeakListener {
            fun onLeak(litres: Int)
          }

          expect class Gauge

          expect class Pipe() {
            fun addDrop(listener: DropHandler, loud: Boolean = false)
            fun removeDrop(listener: DropHandler)
            fun addDrip(listener: (Int) -> Unit, loud: Boolean = false)
            fun removeDrip(listener: (Int) -> Unit)
            fun addLeak(listener: LeakListener, from: Litres = 1)
            fun removeLeak(listener: LeakListener)
            fun fit(gauges: Map<Gauge, Litres>, loud: Boolean = false)
          }
        """.trimIndent(),
      ),
      sources = mapOf(
        "PipeActual.kt" to """
          package tier1.expectaliases

          class Dial

          actual typealias Gauge = Dial

          actual class Pipe {
            actual fun addDrop(listener: (Int) -> Unit, loud: Boolean) {}
            actual fun removeDrop(listener: (Int) -> Unit) {}
            actual fun addDrip(listener: DropHandler, loud: Boolean) {}
            actual fun removeDrip(listener: DropHandler) {}
            actual fun addLeak(listener: LeakListener, from: Int) {}
            actual fun removeLeak(listener: LeakListener) {}
            actual fun fit(gauges: Map<Gauge, Int>, loud: Boolean) {}
          }
        """.trimIndent(),
      ),
    )

    result.assertBuilds()
    result.assertListenerMembers(
      "public IDisposable AddDrop(Action<int> listener)",
      "public IDisposable AddDrip(Action<int> listener)",
      "public IDisposable AddLeak(global::Interop.ILeakListener listener)",
    )
    // Expanding must not tell the `expect class` from the `actual typealias` it stands for.
    val fit: String = result.generatedCSharp.lines().first { line -> "public void Fit(" in line }
    assertTrue("bool? loud = null" in fit, fit)
  }

  /** What these declare can't be a subscription: a subclass or `ISource` has to carry each half. */
  @Test
  fun `a lambda pair with a later remove overload is ordinary members`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.lambdaoverloads

      abstract class Sink {
        abstract fun addDrip(listener: (Int) -> Unit)
        abstract fun removeDrip(listener: (Int) -> Unit)
        abstract fun removeDrip(listener: (Int, Int) -> Boolean)
      }

      interface Source {
        fun addDrop(listener: (Int) -> Unit)
        fun removeDrop(listener: (Int) -> Unit)
        fun removeDrop(listener: (Int, Int) -> Boolean)
      }

      class Spring : Source {
        override fun addDrop(listener: (Int) -> Unit) {}
        override fun removeDrop(listener: (Int) -> Unit) {}
        override fun removeDrop(listener: (Int, Int) -> Boolean) {}
      }

      open class Tap {
        open fun addLeak(listener: (Int) -> Unit) {}
        open fun removeLeak(listener: (Int) -> Unit) {}
        open fun removeLeak(listener: (Int, Int) -> Boolean) {}
      }

      class Mixer : Tap() {
        override fun addLeak(listener: (Int) -> Unit) {}
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertNothingSkipped()
    assertTrue("IDisposable Add" !in result.generatedCSharp, "${result.listenerMembers()}")
  }

  /** `TapListener` by interface, `List` by accident: `kotlin.collections.List` is one too. */
  @Test
  fun `an interface pair with a later remove overload is ordinary members`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.interfaceoverloads

      interface TapListener {
        fun onTap(litres: Int)
      }

      interface Hub {
        fun addTap(listener: TapListener)
        fun removeTap(listener: TapListener)
        fun removeTap(id: Int)
      }

      open class HubBase : Hub {
        override fun addTap(listener: TapListener) {}
        override fun removeTap(listener: TapListener) {}
        override fun removeTap(id: Int) {}
      }

      class Shelf {
        fun addTags(tags: List<String>) {}
        fun removeTags(tags: List<String>) {}
        fun removeTags(prefix: String) {}
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertNothingSkipped()
    result.assertListenerMembers(
      "public virtual void AddTap(global::Interop.ITapListener listener)",
      "public virtual void RemoveTap(global::Interop.ITapListener listener)",
      "public virtual void RemoveTap(int id)",
      "public void AddTags(IReadOnlyList<string> tags)",
      "public void RemoveTags(IReadOnlyList<string> tags)",
      "public void RemoveTags(string prefix)",
    )
  }

  /** `suspend` and `Flow` members bind on their own route, and two lambda types are no pair. */
  @Test
  fun `a member that is no half of a pair still binds beside its namesake`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.halves

      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.flowOf

      class Sink {
        suspend fun addDrip(listener: (Int) -> Unit) {}
        fun removeDrip(listener: (Int) -> Unit) {}
        fun removeDrip(id: Int) {}
        fun addLeak(listener: (Int) -> Unit): Flow<Int> = flowOf(1)
        fun removeLeak(listener: (Int) -> Unit) {}
        fun addDrop(block: (Int) -> Unit) {}
        fun removeDrop(block: (String) -> Unit) {}
        fun removeDrop(id: Int) {}
      }
      """.trimIndent(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )

    result.assertBuilds()
    val members: List<String> = result.listenerMembers()
    listOf(
      "public void RemoveDrip(Action<int> listener)",
      "public void RemoveDrip(int id)",
      "public void RemoveLeak(Action<int> listener)",
      "public void AddDrop(Action<int> block)",
      "public void RemoveDrop(Action<string> block)",
      "public void RemoveDrop(int id)",
    ).forEach { member -> assertTrue(member in members, "expected `$member` in $members") }
  }

  @Test
  fun `an add overload that needs more is refused beside the pair that does not`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.addoverloads

      class Sink {
        fun addDrip(listener: (Int) -> Unit) {}
        fun addDrip(listener: (Int) -> Unit, everyMs: Int) {}
        fun removeDrip(listener: (Int) -> Unit) {}
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertListenerMembers("public IDisposable AddDrip(Action<int> listener)")
    assertEquals(1, result.skipped().size, "${result.skipped()}")
    assertTrue("Sink.addDrip" in result.skipped().single(), "${result.skipped()}")
  }

  private fun Tier1Result.assertBuilds() {
    assertTrue(kspErrors.isEmpty(), "kspErrors=$kspErrors")
    assertTrue(compiledClean, "expected the Kotlin to compile: $compileErrors")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(this, "")
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }

  private fun Tier1Result.skipped(): List<String> =
    kspWarnings.filter { warning -> "[nuget:SKIPPED" in warning }

  private fun Tier1Result.assertNothingSkipped() =
    assertTrue(skipped().isEmpty(), "expected nothing skipped: ${skipped()}")

  /** Both halves of each pair named exactly once, and neither one exported. */
  private fun Tier1Result.assertRefused(vararg members: String) {
    val named: List<String> = skipped()
      .map { warning -> warning.substringAfter("Skipping ").substringBefore(":") }
    assertEquals(members.toList().sorted(), named.sorted(), "${skipped()}")
    assertTrue(skipped().all { "SKIPPED_UNSUPPORTED_INPUT" in it }, "${skipped()}")
    val exported: List<String> = members
      .map { member -> member.substringAfterLast('.') }
      .filter { member -> "_$member\"" in generated }
    assertEquals(emptyList(), exported, "expected no export")
  }

  /** Every `add`/`remove` (or `subscribe`/`unsubscribe`) member the C# declares, in any order. */
  private fun Tier1Result.assertListenerMembers(vararg members: String) =
    assertEquals(members.toList().sorted(), listenerMembers().sorted())

  private fun Tier1Result.listenerMembers(): List<String> = generatedCSharp.lines()
    .map { line -> line.trim() }
    .filter { line -> LISTENER_MEMBER.containsMatchIn(line) }

  private companion object {
    val LISTENER_MEMBER = Regex("""^public .*\b(Add|Remove|Subscribe|Unsubscribe)[A-Z]\w*\(""")
  }
}
