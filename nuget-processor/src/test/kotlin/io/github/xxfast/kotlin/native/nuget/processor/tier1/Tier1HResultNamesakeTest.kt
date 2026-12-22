package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 decision 7 amendment: every module renders the `HRESULT` table, so a library class named
 * after one of its exceptions must not capture the name. Sharing the root namespace is enough, no
 * WinRT needed: that class has no `(string, Exception)` constructor, or isn't an exception at all.
 */
class Tier1HResultNamesakeTest {

  @Test
  fun `a class named after a mapped BCL exception does not capture it`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.namesake

      class TimeoutException(message: String) : Exception(message)
      class COMException(val code: Int)

      class Bowl {
        fun fill(grams: Int): Int = if (grams > 90) throw TimeoutException("still eating") else grams
        fun port(): COMException = COMException(3)
      }
      """.trimIndent(),
      processorOptions = mapOf("nuget.rootPackage" to "tier1.namesake"),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, CONSUMER)
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }

  private companion object {
    val CONSUMER: String = """
      using Interop;

      public static class Kitchen
      {
          public static int Code() => new Bowl().Port().Code;
      }
    """.trimIndent()
  }
}
