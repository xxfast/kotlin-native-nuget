package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.GATE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.staged
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 amendment: every export that takes or hands out a COM pointer can throw (a reference
 * Kotlin closed, a failed interface query), and a throw that escapes `@CName` ends the process. So
 * each has an error slot, the two that shipped without one included.
 */
class Tier1WinRTErrorSlotTest {

  private val result: Tier1Result by lazy {
    Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.slots

          import windows.media.core.MediaSource

          class Shelf {
            fun keep(item: Any): Any = item
          }

          @JvmInline value class ClipId(val id: String) {
            fun open(): MediaSource = TODO()
            fun maybe(): MediaSource? = null
            fun open(speed: Int): MediaSource = TODO()
            val source: MediaSource get() = TODO()
            val length: Int get() = id.length
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs),
    )
  }

  private fun export(name: String): String {
    val text: String = result.generated.substringAfter("@CName(\"$name\")", "")
    assertTrue(text.isNotEmpty(), "expected the export `$name` in:\n${result.generated}")
    return text.substringBefore("@CName(")
  }

  private val prefix: String by lazy {
    Regex("""@CName\("(\w+)__winrt_adopt_any"\)""").find(result.generated)?.groupValues?.get(1)
      ?: error("no adopting export in:\n${result.generated}")
  }

  @Test
  fun `adopting an Any reports a throw and releases a pointer it never took`() {
    val adopt: String = export("${prefix}__winrt_adopt_any")
    assertTrue("errorOut: COpaquePointer?" in adopt, "expected an error slot:\n$adopt")
    assertTrue("buildError(e, ::nugetMappedType)" in adopt, "expected the throw reported:\n$adopt")
    val registered: String = adopt.substringBefore("createRcwForOwnedComObject(")
    assertTrue(
      "TYPE_HANDLE" in registered && "releaseRaw(" in registered,
      "expected a failed registration to release the pointer:\n$adopt",
    )
    assertTrue(
      "Native_winrt_adopt_any(NugetWinRT.Give(value), out IntPtr winrtError);" in
        result.generatedCSharp,
      "expected C# to read the slot",
    )
  }

  @Test
  fun `a value class member handing out a COM pointer has an error slot`() {
    val stem: String =
      Regex("""@CName\("(\w+)_get_length"\)""").find(result.generated)!!.groupValues[1]
    listOf("${stem}_open", "${stem}_open_2", "${stem}_maybe", "${stem}_get_source").forEach { name ->
      val export: String = export(name)
      assertTrue("errorOut: COpaquePointer?" in export, "expected an error slot:\n$export")
    }
    // The shipped route of a member that hands out no pointer keeps its shape (ADR-014).
    assertTrue("errorOut" !in export("${stem}_get_length"), "expected no slot on `length`")
  }

  @Test
  fun `the C# compiles for both CsWinRT generations and the floor`() {
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    listOf(GATE, "$GATE;CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild =
        Tier1CSharpCompile.compile(staged(result), CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
    val floor: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(result), "")
    assertTrue(floor.succeeded, "expected the floor view to compile: ${floor.log}")
  }
}
