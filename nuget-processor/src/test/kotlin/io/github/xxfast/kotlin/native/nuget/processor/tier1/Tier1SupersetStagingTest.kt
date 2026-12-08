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
    val abi: String = result.generatedFiles.entries.first { it.key.endsWith("ForwardAbi.json") }.value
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
        text == "#else" && stack.last().first -> stack.addLast(stack.removeLast().let { true to !it.second })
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
      Tier1Harness.run(mapOf("Common.kt" to common, "WindowsOnly.kt" to windowsOnly), options, coroutines)

    val staged: StagedInterop = stageForwardInterop(
      listOf(producer("linux-x64", linux), producer("win-x64", windows)),
      superset = true,
      gateBuild = 19041,
    )

    assertTrue(staged.gated)
    val windowsSurface: List<String> = listOf(
      "class WinOnly", "interface IWinFeeder", "WinFeederBridgeState", "class WinProblem",
      "NugetIntIntIntIntCallback", "public class KotlinFlow<T>", "Pair2<global::Interop.WinOnly, int>",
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
}
