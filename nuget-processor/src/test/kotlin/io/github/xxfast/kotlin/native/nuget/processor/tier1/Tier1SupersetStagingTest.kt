package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.ForwardPackageProducer
import io.github.xxfast.kotlin.native.nuget.StagedInterop
import io.github.xxfast.kotlin.native.nuget.csharpContractTokens
import io.github.xxfast.kotlin.native.nuget.stageForwardInterop
import io.github.xxfast.kotlin.native.nuget.processor.cir.withoutRegionMarkers
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-246 decisions 2 and 3, end to end: two producers of one `kotlin-winrt` module rendered by the
 * real processor under `nuget.winrtSuperset`, one with Windows-only declarations, staged by the
 * plugin's own `stageForwardInterop` (its sources compile into this module's tests). The staged
 * file read without the gate must be the other producer's C#, and read with it the Windows
 * producer's, token for token.
 */
class Tier1SupersetStagingTest {
  private val gate = "WINDOWS10_0_19041_0_OR_GREATER"

  private val common: String = """
    package tier1.superset

    class Pair2<A, B>(val first: A, val second: B)

    class Common(val name: String) {
      fun greet(): String = "hi " + name
      fun apply1(f: (Int) -> Int): Int = f(1)
      fun pair(): Pair2<String, Int> = Pair2(name, 1)
    }
  """.trimIndent()

  private val windowsOnly: String = """
    package tier1.superset

    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.flowOf

    class WinOnly(val id: Int) {
      fun bytes(): ByteArray = byteArrayOf(1)
    }

    interface WinFeeder {
      fun feed(): Int
    }

    class WinProblem(message: String) : Exception(message)

    class WinUser {
      fun use(feeder: WinFeeder): Int = feeder.feed()
      fun apply3(f: (Int, Int, Int) -> Int): Int = f(1, 2, 3)
      fun pair(): Pair2<WinOnly, Int> = Pair2(WinOnly(1), 2)
      fun fail(): Int = throw WinProblem("no")
      suspend fun later(): Int = 1
      fun ticks(): Flow<Int> = flowOf(1)
    }
  """.trimIndent()

  private val coroutines: List<File> = listOf(Tier1Classpath.kotlinxCoroutinesCore)

  private val options: Map<String, String> =
    mapOf("nuget.rootPackage" to "tier1.superset", "nuget.winrtSuperset" to "true")

  private fun producer(rid: String, result: Tier1Result): ForwardPackageProducer {
    assertTrue(result.kspErrors.isEmpty(), result.kspErrors.joinToString("\n"))
    val dir: File = Files.createTempDirectory("superset-$rid").toFile()
    File(dir, "Interop.cs").writeText(result.generatedCSharp)
    val abi: String =
      result.generatedFiles.entries.first { it.key.endsWith("ForwardAbi.json") }.value
    File(dir, "ForwardAbi.json").writeText(abi)
    return ForwardPackageProducer(rid, dir)
  }

  // The shipped file as a consumer's compiler reads it, with the gate symbol defined or not.
  private fun preprocess(source: String, defined: Boolean): String {
    val kept = StringBuilder()
    // Per open `#if`: whether it is the gate, and whether the current arm is live.
    val stack = ArrayDeque<Pair<Boolean, Boolean>>()
    source.lineSequence().forEach { line ->
      val text: String = line.trim()
      val live: Boolean = stack.all { it.second }
      when {
        text == "#if $gate" -> stack.addLast(true to defined)
        text.startsWith("#if") -> {
          stack.addLast(false to true)
          if (live) kept.appendLine(line)
        }
        text == "#else" && stack.last().first -> {
          val (_, arm: Boolean) = stack.removeLast()
          stack.addLast(true to !arm)
        }
        text == "#endif" && stack.last().first -> stack.removeLast()
        text == "#endif" || text == "#else" -> {
          if (text == "#endif") stack.removeLast()
          if (live) kept.appendLine(line)
        }
        live -> kept.appendLine(line)
      }
    }
    return kept.toString()
  }

  @Test
  fun `real processor output stages a gate around exactly the windows-only parts`() {
    val linux: Tier1Result = Tier1Harness.run(mapOf("Common.kt" to common), options, coroutines)
    val windows: Tier1Result =
      Tier1Harness.run(
        mapOf("Common.kt" to common, "WindowsOnly.kt" to windowsOnly),
        options,
        coroutines,
      )

    val staged: StagedInterop = stageForwardInterop(
      listOf(producer("linux-x64", linux), producer("win-x64", windows)),
      superset = true,
      gateBuild = 19041,
    )

    assertTrue(staged.gated)
    val windowsSurface: List<String> = listOf(
      "class WinOnly", "interface IWinFeeder", "WinFeederBridgeState", "class WinProblem",
      "NugetIntIntIntIntCallback", "public class KotlinFlow<T>",
      "Pair2<global::Interop.WinOnly, int>",
      "using System.Threading.Tasks;",
    )
    val gated: String = preprocess(staged.text, defined = true)
    val ungated: String = preprocess(staged.text, defined = false)
    windowsSurface.forEach { surface ->
      assertTrue(surface in gated, "`$surface` missing from the Windows render:\n$gated")
      assertTrue(surface !in ungated, "`$surface` shipped outside the gate:\n$ungated")
    }
    assertEquals(
      csharpContractTokens(linux.generatedCSharp.withoutRegionMarkers()),
      csharpContractTokens(preprocess(staged.text, defined = false)),
    )
    assertEquals(
      csharpContractTokens(windows.generatedCSharp.withoutRegionMarkers()),
      csharpContractTokens(preprocess(staged.text, defined = true)),
    )
  }

  // Every shared helper here exists on both producers, so only the per-item regions inside it
  // (bridge entries, exported exceptions, flow kinds, lambda arities) can decide what is gated.
  private val sharedHelpers: String = """
    package tier1.superset

    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.flowOf

    interface Feeder {
      fun feed(): Int
    }

    class Problem(message: String) : Exception(message)

    class Shared {
      fun use(feeder: Feeder): Int = feeder.feed()
      fun fail(): Int = throw Problem("no")
      fun ticks(): Flow<Int> = flowOf(1)
      fun adder(): (Int) -> Int = { it + 1 }
      suspend fun run(block: suspend (Int) -> Int): Int = block(1)
      fun drain(source: Flow<Int>): Int = 0
    }
  """.trimIndent()

  private val windowsHelpers: String = """
    package tier1.superset

    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.MutableStateFlow
    import kotlinx.coroutines.flow.StateFlow

    interface WinFeeder {
      fun feed(): Int
    }

    class WinProblem(message: String) : Exception(message)

    class WinShared {
      fun use(feeder: WinFeeder): Int = feeder.feed()
      fun fail(): Int = throw WinProblem("no")
      val level: StateFlow<Int> = MutableStateFlow(1)
      fun adder2(): (Int, Int) -> Int = { a, b -> a + b }
      suspend fun run2(block: suspend (Int, Int) -> Int): Int = block(1, 2)
      fun drainText(source: Flow<String>): Int = 0
    }
  """.trimIndent()

  @Test
  fun `items added to a helper both producers render gate inside that helper`() {
    val linux: Tier1Result =
      Tier1Harness.run(mapOf("Shared.kt" to sharedHelpers), options, coroutines)
    val windows: Tier1Result = Tier1Harness.run(
      mapOf("Shared.kt" to sharedHelpers, "WindowsHelpers.kt" to windowsHelpers),
      options,
      coroutines,
    )

    val staged: StagedInterop = stageForwardInterop(
      listOf(producer("linux-x64", linux), producer("win-x64", windows)),
      superset = true,
      gateBuild = 19041,
    )

    assertTrue(staged.gated)
    val gated: String = preprocess(staged.text, defined = true)
    val ungated: String = preprocess(staged.text, defined = false)
    val windowsItems: List<String> = listOf(
      "public class KotlinFunc<T1, T2, TResult>", "class NugetManagedFunc<T1, T2, TResult>",
      "Invoke2(", "WinFeederBridgeState.Create(winfeederImpl)", "\"tier1.superset.WinProblem\" =>",
      "public class KotlinStateFlow<T>", "NugetAsyncIntIntBegin(", "NugetAsyncStringCurrentThunk(",
    )
    windowsItems.forEach { item ->
      assertTrue(item in gated, "`$item` missing from the Windows render:\n$gated")
      assertTrue(item !in ungated, "`$item` shipped outside the gate:\n$ungated")
    }
    val sharedItems: List<String> = listOf(
      "public class KotlinFunc<T1, TResult>", "FeederBridgeState.Create(feederImpl)",
      "\"tier1.superset.Problem\" =>", "public class KotlinFlow<T>", "NugetAsyncIntBegin(",
      "NugetAsyncIntCurrentThunk(",
    )
    sharedItems.forEach { item -> assertTrue(item in ungated, "`$item` was gated:\n$ungated") }
    assertEquals(
      csharpContractTokens(linux.generatedCSharp.withoutRegionMarkers()),
      csharpContractTokens(preprocess(staged.text, defined = false)),
    )
    assertEquals(
      csharpContractTokens(windows.generatedCSharp.withoutRegionMarkers()),
      csharpContractTokens(preprocess(staged.text, defined = true)),
    )
  }

  // [common] rendered alone and with [windowsOnly], staged, and each side read back through the
  // gate token for token. Returns the read with the gate defined, then without.
  private fun stagePair(
    common: Map<String, String>,
    windowsOnly: Map<String, String>,
    extraOptions: Map<String, String> = emptyMap(),
    baseOptions: Map<String, String> = options,
  ): Pair<String, String> {
    val linux: Tier1Result = Tier1Harness.run(common, baseOptions + extraOptions, coroutines)
    val windows: Tier1Result =
      Tier1Harness.run(common + windowsOnly, baseOptions + extraOptions, coroutines)
    val staged: StagedInterop = stageForwardInterop(
      listOf(producer("linux-x64", linux), producer("win-x64", windows)),
      superset = true,
      gateBuild = 19041,
    )
    val gated: String = preprocess(staged.text, defined = true)
    val ungated: String = preprocess(staged.text, defined = false)
    assertEquals(
      csharpContractTokens(linux.generatedCSharp.withoutRegionMarkers()),
      csharpContractTokens(ungated),
    )
    assertEquals(
      csharpContractTokens(windows.generatedCSharp.withoutRegionMarkers()),
      csharpContractTokens(gated),
    )
    return gated to ungated
  }

  private fun assertGated(gated: String, ungated: String, vararg items: String) {
    items.forEach { item ->
      assertTrue(item in gated, "`$item` missing from the Windows render:\n$gated")
      assertTrue(item !in ungated, "`$item` shipped outside the gate:\n$ungated")
    }
  }

  // A flow alone reaches `System.Collections.Generic` after `System.Threading.Channels`; a `List`
  // reaches it ahead of them. Neither using is Windows-only, so their order must not differ.
  @Test
  fun `a flow-only producer and one adding a list render the same using order`() {
    val common: Map<String, String> = mapOf(
      "Ticks.kt" to """
        package tier1.superset

        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.flowOf

        class Ticker {
          fun ticks(): Flow<Int> = flowOf(1)
        }
      """.trimIndent(),
    )
    val windowsOnly: Map<String, String> = mapOf(
      "WinList.kt" to """
        package tier1.superset

        class WinLister {
          fun items(): List<Int> = listOf(1)
        }
      """.trimIndent(),
    )
    val (gated: String, ungated: String) = stagePair(common, windowsOnly)
    assertGated(gated, ungated, "class WinLister")
    assertTrue("using System.Collections.Generic;" in ungated, ungated)
  }

  // Without a root package two Kotlin packages share one C# namespace, so a Windows-only generic
  // `Foo<T>` sits beside a shared plain `Foo`: C# keeps `IFoo` and `IFoo<T>` apart, and so must
  // every bridge region of the generic one.
  @Test
  fun `a generic interface sharing a plain interface's name gates its own bridge`() {
    val common: Map<String, String> = mapOf(
      "Foo.kt" to """
        package tier1.plain

        interface Foo {
          fun feed(): Int
        }

        class FooUser {
          fun use(foo: Foo): Int = foo.feed()
        }
      """.trimIndent(),
    )
    val windowsOnly: Map<String, String> = mapOf(
      "WinFoo.kt" to """
        package tier1.generic

        interface Foo<T> {
          fun feed(): T
        }

        class WinFooUser {
          fun use(foo: Foo<Int>): Int = 0
        }
      """.trimIndent(),
    )
    val (gated: String, ungated: String) =
      stagePair(common, windowsOnly, baseOptions = mapOf("nuget.winrtSuperset" to "true"))
    assertGated(gated, ungated, "class WinFooUser", "FooBridgeState<T>")
    assertTrue("FooBridgeState.Create(" in ungated, ungated)
  }

  // ADR-239's bound boxes render in one list: a Windows-only box ahead of a shared one would shift
  // the shared one's positional extern names unless the superset names them for their exports.
  @Test
  fun `a windows-only bound box ahead of a shared one leaves the shared one alone`() {
    val manifest: File = Files.createTempFile("superset-bound-", ".json").toFile()
    manifest.deleteOnExit()
    manifest.writeText(
      """
      {
        "interfaces": [
          {
            "kotlinName": "bound.zoo.IAardvark", "csharpName": "Zoo.IAardvark",
            "implementable": true
          },
          { "kotlinName": "bound.zoo.IZebra", "csharpName": "Zoo.IZebra", "implementable": true }
        ]
      }
      """.trimIndent(),
    )
    val bound: Map<String, String> = mapOf(
      "Bound.kt" to """
        package bound.zoo

        interface IAardvark {
          fun describe(): String
        }

        interface IZebra {
          fun describe(): String
        }
      """.trimIndent(),
    )
    val common: Map<String, String> = bound + mapOf(
      "Zebras.kt" to """
        package tier1.superset

        import bound.zoo.IZebra

        class Zebras {
          fun counter(): (IZebra) -> Int = { 0 }
        }
      """.trimIndent(),
    )
    val windowsOnly: Map<String, String> = mapOf(
      "Aardvarks.kt" to """
        package tier1.superset

        import bound.zoo.IAardvark

        class Aardvarks {
          fun counter(): (IAardvark) -> Int = { 0 }
        }
      """.trimIndent(),
    )
    val options: Map<String, String> = mapOf("nuget.boundTypesManifest" to manifest.absolutePath)
    val (gated: String, ungated: String) = stagePair(common, windowsOnly, options)
    assertGated(gated, ungated, "[typeof(global::Zoo.IAardvark)]")
  }

  // ADR-242: an all-scalar data class crosses as a C# value and never imports its `_dispose`, so
  // only its marker's `abi:` tag can tell the gate the export is Windows-only.
  @Test
  fun `a windows-only scalar data class owns its unimported dispose export`() {
    val common: Map<String, String> = mapOf(
      "Plain.kt" to """
        package tier1.superset

        class Plain {
          fun one(): Int = 1
        }
      """.trimIndent(),
    )
    val windowsOnly: Map<String, String> = mapOf(
      "WinPoint.kt" to """
        package tier1.superset

        data class WinPoint(val x: Int, val y: Int)

        class WinGeo {
          fun origin(): WinPoint = WinPoint(0, 0)
        }
      """.trimIndent(),
    )
    val (gated: String, ungated: String) = stagePair(common, windowsOnly)
    assertGated(gated, ungated, "WinPoint")
  }
}
