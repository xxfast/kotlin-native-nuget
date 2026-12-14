package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Backlog `callback-payload-read-that-throws-strands-later-boxes`: a delegate reads its pointer
 * payloads one after another, and a read that throws (a value class whose `init` C# re-runs) used
 * to strand every later `StableRef` box. A delegate with two pointer payloads now claims each slot
 * before its read (the slice-4 runtime-class shape), and its `finally` disposes the ones no read
 * reached. A single payload has nothing to strand and keeps its text. A suspend lambda's payloads
 * are claimed inside the call its Begin thunk starts.
 *
 * Oreo and Mylo are the two names every pair here carries.
 */
class Tier1CallbackClaimTest {

  private val result: Tier1Result by lazy {
    Tier1Harness.run(
      """
        package tier1.claims

        class Den {
          fun pair(combine: (String, String) -> String): String = combine("Oreo", "Mylo")

          fun single(name: (String) -> Int): Int = name("Oreo")

          suspend fun later(combine: suspend (String, String) -> Unit) = combine("Oreo", "Mylo")
        }
      """.trimIndent(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
  }

  private fun claim(slot: String, index: Int): String = "nugetClaimed = $slot; " +
    "$slot = IntPtr.Zero; var nugetPayload$index = NugetMarshal.FromHandle<string>(nugetClaimed);"

  private val releases: String = "if (a0 != IntPtr.Zero) NugetMarshal.Dispose(a0); " +
    "if (a1 != IntPtr.Zero) NugetMarshal.Dispose(a1);"

  @Test
  fun `a delegate with two pointer payloads claims them`() {
    val cs: String = result.generatedCSharp
    assertTrue(
      "try { IntPtr nugetClaimed; ${claim("a0", 0)} ${claim("a1", 1)} " +
        "return NugetMarshal.WrapString(combine(nugetPayload0, nugetPayload1)); } " +
        "finally { $releases }" in cs,
      "expected the pair delegate claimed:\n$cs",
    )
  }

  @Test
  fun `a delegate with one pointer payload keeps its text`() {
    val cs: String = result.generatedCSharp
    assertTrue(
      "return name(NugetMarshal.FromHandle<string>(a0));" in cs,
      "expected the single-payload delegate unchanged:\n$cs",
    )
  }

  @Test
  fun `a suspend lambda claims its payloads inside the started call`() {
    val cs: String = result.generatedCSharp
    assertTrue(
      "token => { try { IntPtr nugetClaimed; ${claim("a0", 0)} ${claim("a1", 1)} " +
        "return combine(nugetPayload0, nugetPayload1, token); } finally { $releases } }" in cs,
      "expected the suspend lambda's started call claimed:\n$cs",
    )
  }

  @Test
  fun `the claimed delegates compile`() {
    assertTrue(result.compileErrors.isEmpty(), "got: ${result.compileErrors}")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, "")
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }
}
