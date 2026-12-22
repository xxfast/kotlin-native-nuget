package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-245 amendment: the two guards #635 gave the plain lambda wrappers, on their `suspend` twins.
 * `IntegrationTests/ReturnedLambdaOwnerTests.cs` runs the disposal one.
 */
class Tier1ManagedSuspendLambdaTest {

  private val cs: String by lazy {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.supper

      class Supper {
        val call: suspend () -> Unit = { }
        val count: suspend () -> Int = { 9 }
        val plate: suspend (String) -> String = { cat -> cat }
        val serve: suspend (String, Int) -> Unit = { _, _ -> }
        val weigh: suspend (String, Int, String) -> Int = { _, grams, _ -> grams }
      }
      """.trimIndent(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    result.generatedCSharp
  }

  private fun body(declaration: String): String {
    val rest: String = cs.substringAfter("class $declaration ", missingDelimiterValue = "")
    assertTrue(rest.isNotEmpty(), "expected `$declaration` in:\n$cs")
    return rest.substringBefore("\n    }\n")
  }

  /** The invoke export dereferences whatever it is handed, and a disposed wrapper reads zero. */
  @Test
  fun `a disposed suspend lambda wrapper refuses to invoke`() {
    val invokes: List<String> = Regex("""public Task(?:<TResult>)? InvokeAsync\(""").findAll(cs)
      .map { match -> cs.substring(match.range.first).substringBefore("\n        }") }.toList()
    assertEquals(8, invokes.size, "expected an `InvokeAsync` per arity and result shape")
    invokes.forEach { invoke ->
      assertTrue(
        "ObjectDisposedException.ThrowIf(_handle.IsInvalid, this);" in invoke,
        "expected a disposal guard in:\n$invoke",
      )
    }
  }

  /**
   * Kotlin retains every argument before it begins a C# delegate, so with two or more a first read
   * that throws would strand the rest.
   */
  @Test
  fun `a managed suspend lambda of two or more arguments releases the ones no read reached`() {
    val action: String = body("NugetManagedSuspendAction<T1, T2>")
    assertTrue(
      "Claim<T1>(args, 0)" in action && "Claim<T2>(args, 1)" in action &&
        "ReleaseUnread(args, 2);" in action,
      "expected claimed reads and a release in the arity 2 action:\n$action",
    )
    val func: String = body("NugetManagedSuspendFunc<T1, T2, T3, TResult>")
    assertTrue(
      "Claim<T3>(args, 2)" in func && "ReleaseUnread(args, 3);" in func,
      "expected claimed reads and a release in the arity 3 func:\n$func",
    )
    val single: String = body("NugetManagedSuspendFunc<T1, TResult>")
    assertTrue("Claim<" !in single, "expected the arity 1 func to keep its text:\n$single")
  }
}
