package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.CONSUMER_FEEDABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.GATE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.boundRun
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.staged
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import io.github.xxfast.kotlin.native.nuget.processor.cir.REGION_OPEN
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 amendment: a type parameter bounded by one of C#'s own types (`<T : IBuffer>`). The bound
 * was spelled as a wrapper of the library's (`global::Tier1.Windows.Storage.Streams.IIBuffer`,
 * CS0234), outside any gate, so one generic function broke `Interop.cs` on every branch. An
 * interface or an unsealed class is spelled as itself; a class C# seals (`MediaSource`), an enum or
 * a struct is no C# constraint at all (CS0701), so the bound is dropped and reported.
 */
class Tier1WinRTGenericBoundTest {

  private val result: Tier1Result by lazy {
    Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.bounds

          import microsoft.ui.xaml.controls.Button
          import windows.foundation.Uri
          import windows.media.core.MediaSource
          import windows.storage.streams.IBuffer

          class Bowl<T : IBuffer>(val water: T) {
            fun refill(next: T): T = next
          }

          class Shelf<T : MediaSource>(val reel: T)

          class Tray<T : Any>(val item: T)

          fun <T : Tray<IBuffer>> stack(tray: T): Int = 0

          class Nap {
            fun <T : IBuffer> drink(bowl: T): T = bowl
            fun <T : MediaSource> watch(reel: T): T = reel
            fun <T : Uri> visit(uri: T): Int = 0
            fun <T : Button> press(button: T): Int = 0
            suspend fun <T : IBuffer> lap(bowl: T): T = bowl
            fun length(): Int = 0
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtProjections" to "Microsoft.UI",
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs),
    )
  }

  private val buffer = "where T : global::Windows.Storage.Streams.IBuffer"

  @Test
  fun `a bound C# can constrain by is spelled as the C# type`() {
    val cs: String = result.generatedCSharp
    listOf(
      "public T Drink<T>(T bowl) $buffer",
      "LapAsync<T>(T bowl, CancellationToken cancellationToken = default) $buffer",
      "public int Visit<T>(T uri) where T : global::System.Uri",
      "public int Press<T>(T button) where T : global::Microsoft.UI.Xaml.Controls.Button",
      "Tray<global::Windows.Storage.Streams.IBuffer>",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in:\n$cs") }
    assertTrue(
      Regex("""public class Bowl<T>[^\n]*\Q$buffer\E""").containsMatchIn(cs),
      "expected `Bowl<T>` constrained in:\n$cs",
    )
    assertTrue("$REGION_OPEN winrt member:Interop.Bowl\n" in cs, "expected `Bowl` named:\n$cs")
    assertTrue(".Windows.Storage" !in cs.replace("global::Windows", ""), "a wrapper's name:\n$cs")
  }

  /** A bound C# interface took the same path, with no `kotlin-winrt` in the module. */
  @Test
  fun `a bound on a bound C# interface is spelled as the C# interface`() {
    val bound: Tier1Result = boundRun(
      """
      package tier1.bounds

      import bound.menagerie.IFeedable

      class Hutch<T : IFeedable>(val guest: T)
      """.trimIndent(),
      implementable = true,
    )
    val head = "where T : global::Test.Menagerie.IFeedable"
    assertTrue(head in bound.generatedCSharp, "expected `$head` in:\n${bound.generatedCSharp}")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(bound, CONSUMER_FEEDABLE)
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }

  @Test
  fun `a bound C# seals is dropped and reported`() {
    val cs: String = result.generatedCSharp
    assertTrue("public T Watch<T>(T reel) where T : notnull" in cs, "expected `Watch` free:\n$cs")
    listOf("watch", "Shelf").forEach { owner ->
      assertTrue(
        result.kspWarnings.any { line ->
          "INFO_DROPPED_BOUND" in line && owner in line && "sealed" in line
        },
        "expected the dropped bound of `$owner`; warnings=${result.kspWarnings}",
      )
    }
  }

  @Test
  fun `the C# compiles for both CsWinRT generations and the floor`() {
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val stubs = "$CSWINRT_STUBS\nnamespace Microsoft.UI.Xaml.Controls { public class Button { } }"
    listOf(GATE, "$GATE;CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(result), stubs, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
    val floor: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(result), "")
    assertTrue(floor.succeeded, "expected the floor view to compile: ${floor.log}")
    assertTrue("Length()" in floorText(result.generatedCSharp), "expected the plain member to stay")
  }
}
