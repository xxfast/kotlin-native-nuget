package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Backlog `csharp-implemented-slot-payload-reads-have-no-claim`: a C#-implemented interface slot
 * reads its pointer payloads one after another, so a read that throws used to strand every later
 * `StableRef` box. A slot with two pointer payloads now claims each before its read, and its
 * `finally` disposes the ones no read reached, on the synchronous and the `suspend` slot alike. A
 * slot with one keeps its text.
 *
 * Oreo grooms first, Mylo second.
 */
class Tier1BridgeSlotClaimTest {

  private val result: Tier1Result by lazy {
    Tier1Harness.run(
      """
        package tier1.slotclaims

        interface Groomer {
          fun groom(first: String, second: String): String
          suspend fun later(first: String, second: String): Int
          fun single(name: String): Int
        }

        fun brush(groomer: Groomer): String = groomer.groom("Oreo", "Mylo")
      """.trimIndent(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
  }

  private fun claim(index: Int): String = "nugetClaimed = arg$index; arg$index = IntPtr.Zero; " +
    "string value$index = NugetMarshal.FromHandle<string>(nugetClaimed);"

  private val releases: String = "finally { if (arg0 != IntPtr.Zero) NugetMarshal.Dispose(arg0); " +
    "if (arg1 != IntPtr.Zero) NugetMarshal.Dispose(arg1); }"

  @Test
  fun `a slot with two pointer payloads claims them`() {
    val cs: String = result.generatedCSharp
    assertTrue(
      "IntPtr nugetClaimed; try { ${claim(0)} ${claim(1)} " +
        "string result = impl.Groom(value0, value1); return NugetMarshal.WrapString(result); } " +
        releases in cs,
      "expected the groom slot claimed:\n$cs",
    )
  }

  @Test
  fun `a suspend slot with two pointer payloads claims them`() {
    val cs: String = result.generatedCSharp
    assertTrue(
      "IntPtr nugetClaimed; try { ${claim(0)} ${claim(1)} return NugetTasks.Begin(" in cs,
      "expected the later slot claimed:\n$cs",
    )
  }

  @Test
  fun `a slot with one pointer payload keeps its text`() {
    val cs: String = result.generatedCSharp
    assertTrue(
      "{ string value0 = NugetMarshal.FromHandle<string>(arg0); " +
        "return impl.Single(value0); }" in cs,
      "expected the single slot unchanged:\n$cs",
    )
  }

  @Test
  fun `the claimed slots compile`() {
    assertTrue(result.compileErrors.isEmpty(), "got: ${result.compileErrors}")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, "")
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }
}
