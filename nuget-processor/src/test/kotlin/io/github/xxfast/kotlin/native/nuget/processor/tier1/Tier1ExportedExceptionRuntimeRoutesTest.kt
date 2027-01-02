package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-241: at an erased `T`, a Kotlin-backed exception keeps its handle (identity) rather than
 * crossing as managed-exception text.
 *
 * Oreo hands Mylo a treat he has to unwrap later.
 */
class Tier1ExportedExceptionRuntimeRoutesTest {

  private val result: Tier1Result by lazy {
    Tier1Harness.run(
      """
      package tier1.routes

      class Spoiled(message: String) : Exception(message)

      class Pantry {
        // A `Throwable` lambda component: what renders the erased `Wrap<T>` exception arm.
        fun spoiler(): (String) -> Throwable = { key -> Spoiled(key) }
        fun <T> echo(value: T): T = value
      }
      """.trimIndent(),
      processorOptions = mapOf("nuget.rootPackage" to "tier1"),
    )
  }

  @Test
  fun `an erased exception keeps its handle before it would cross as text`() {
    assertTrue(result.compiledClean, "expected a clean compile; got: ${result.compileErrors}")
    val code: List<String> = result.generatedCSharp.lines().filterNot { it.trimStart().startsWith("///") }
    assertTrue(
      code.any { line ->
        "if (value is Exception exception && value is not INugetHandle) return Owning(Native_throwable_from_text(" in line
      },
      "expected the managed-text arm to exclude Kotlin-backed exceptions; " +
        "lines=${code.filter { "throwable_from_text(" in it }}",
    )
  }
}
