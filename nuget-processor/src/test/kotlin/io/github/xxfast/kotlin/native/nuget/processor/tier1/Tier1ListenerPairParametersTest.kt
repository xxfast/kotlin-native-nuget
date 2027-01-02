package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-037 and ADR-039: the subscribe export hands Kotlin the listener and nothing else, so an
 * `add`/`remove` pair is a subscription only when that call compiles: the listener first, every
 * other parameter with a default. Any other pair is two ordinary members.
 */
class Tier1ListenerPairParametersTest {

  @Test
  fun `a pair that needs more than its listener binds as two ordinary members`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.listenerparameters

      interface TapListener {
        fun onTap(litres: Int)
      }

      class Sink {
        fun addTap(listener: TapListener, litres: Int) {}
        fun removeTap(listener: TapListener) {}
        fun addDrip(litres: Int, listener: (Int) -> Unit) {}
        fun removeDrip(litres: Int, listener: (Int) -> Unit) {}
        fun addSplash(litres: Int = 1, listener: TapListener) {}
        fun removeSplash(listener: TapListener) {}
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    listOf(
      "public void AddTap(global::Interop.ITapListener listener, int litres)",
      "public void RemoveTap(global::Interop.ITapListener listener)",
      "public void AddDrip(int litres, Action<int> listener)",
      "public void RemoveDrip(int litres, Action<int> listener)",
      "public void AddSplash(int? litres, global::Interop.ITapListener listener)",
      "public void RemoveSplash(global::Interop.ITapListener listener)",
    ).forEach { member -> result.assertDeclares(member) }
  }

  @Test
  fun `a pair whose other parameters have defaults is still a subscription`() {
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
      }
      """.trimIndent(),
    )

    result.assertBuilds()
    result.assertDeclares("public IDisposable AddLeak(global::Interop.ILeakListener listener)")
    result.assertDeclares("public IDisposable AddDrop(Action<int> listener)")
  }

  private fun Tier1Result.assertBuilds() {
    assertTrue(kspErrors.isEmpty(), "kspErrors=$kspErrors")
    assertTrue(compiledClean, "expected the Kotlin to compile: $compileErrors")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(this, "")
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }

  private fun Tier1Result.assertDeclares(member: String) {
    val signatures: List<String> = generatedCSharp.lines().map { line -> line.trim() }
      .filter { line -> line.startsWith("public ") }
    assertTrue(member in signatures, "expected `$member` in:\n${signatures.joinToString("\n")}")
  }
}
