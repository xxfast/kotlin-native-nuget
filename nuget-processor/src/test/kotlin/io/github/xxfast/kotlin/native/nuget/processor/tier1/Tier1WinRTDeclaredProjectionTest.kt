package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-246 decision 6 (slice 10): a WinRT namespace outside the Windows SDK projection crosses once
 * its C# projection package is declared, `nuget { winrt { projection(namespace = "Microsoft.UI",
 * packageId = "Microsoft.WindowsAppSDK", version = "...") } }`. The plugin passes the declared
 * namespaces as the KSP option `nuget.winrtProjections`, comma-joined; a type whose WinRT name is
 * a declared namespace or under it (matched on a segment boundary) is then spelled exactly as a
 * Windows SDK type is, `global::` plus its WinRT name. Without the option nothing changes: the
 * type skips with `SKIPPED_WINRT_UNDECLARED_PROJECTION`, as `Tier1WinRTRuntimeClassTest`,
 * `Tier1WinRTEnumTest` and `Tier1WinRTStructTest` pin.
 *
 * No end-to-end row: the only published Kotlin projection outside the Windows SDK is
 * `winrt-projections-windows-app-sdk`, whose link and C# package are too heavy for a fixture, so
 * the generated C# is compiled here against stubs on the floor and on both CsWinRT generations.
 */
class Tier1WinRTDeclaredProjectionTest {
  private val source: String =
    """
    package tier1.winrtprojection

    import microsoft.ui.xaml.Thickness
    import microsoft.ui.xaml.Visibility
    import microsoft.ui.xaml.controls.Button
    import microsoft.ui.xaml.data.ICustomProperty
    import microsoft.ui.xaml.data.PropertyChangedEventArgs
    import windows.media.core.MediaSource

    class Panel(val button: Button) {
      val title: String get() = "Mylo"

      fun press(next: Button): Boolean = next.isOpen

      fun describe(custom: ICustomProperty): String = custom.name

      fun visibility(): Visibility = error("none")

      fun pad(thickness: Thickness): Double = thickness.left

      fun play(media: MediaSource): Boolean = media.isOpen

      fun changed(args: PropertyChangedEventArgs): Int = 0
    }
    """.trimIndent()

  private fun run(projections: String?, superset: Boolean = false): Tier1Result = Tier1Harness.run(
    sources = mapOf("Fixture.kt" to source),
    processorOptions = buildMap {
      put("nuget.winrtNames", nameTable(TABLE))
      if (projections != null) put("nuget.winrtProjections", projections)
      if (superset) put("nuget.winrtSuperset", "true")
    },
    libraries = listOf(winrtStubs),
  )

  private fun code(cs: String): String =
    cs.lineSequence().filterNot { it.trimStart().startsWith("///") }.joinToString("\n")

  private fun Tier1Result.skips(code: String, member: String): Boolean =
    kspWarnings.any { warning -> code in warning && "Panel.$member" in warning }

  @Test
  fun `a declared projection's class, interface, enum and struct cross as their projected types`() {
    val result: Tier1Result = run("Microsoft.UI")
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    val cs: String = code(result.generatedCSharp)
    listOf(
      "public Panel(global::Microsoft.UI.Xaml.Controls.Button button)",
      "public global::Microsoft.UI.Xaml.Controls.Button Button",
      "public bool Press(global::Microsoft.UI.Xaml.Controls.Button next)",
      "public string Describe(global::Microsoft.UI.Xaml.Data.ICustomProperty custom)",
      "public global::Microsoft.UI.Xaml.Visibility Visibility()",
      "public double Pad(global::Microsoft.UI.Xaml.Thickness thickness)",
      "public bool Play(global::Windows.Media.Core.MediaSource media)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    assertTrue(
      result.kspWarnings.none { warning -> "WINRT_UNDECLARED_PROJECTION" in warning },
      "expected no undeclared projection; kspWarnings=${result.kspWarnings}",
    )
    // Experimental like every member naming a WinRT type (ADR-245 decision 12).
    val press: Int = cs.indexOf("public bool Press(")
    val above: String = cs.substring(0, press).lines().takeLast(4).joinToString("\n")
    assertTrue("KNNUGETWINRT001" in above, "expected Press to be experimental:\n$above")
  }

  @Test
  fun `the generated Kotlin and C# compile for both CsWinRT generations`() {
    val result: Tier1Result = run("Microsoft.UI")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /** The compile gate: a declared projection's members sit in `winrt` regions like any other. */
  @Test
  fun `a declared projection's members are gated off the floor and compile on each branch`() {
    val marked: Tier1Result = run("Microsoft.UI", superset = true)
    val floor: String = code(floorText(marked.generatedCSharp))
    listOf("Microsoft.UI", "Windows.Media.Core").forEach { token ->
      assertTrue(token !in floor, "expected no `$token` on the floor:\n$floor")
    }
    assertTrue("public string Title" in floor, "expected the plain member to stay:\n$floor")
    gatedBranchBuilds(marked, STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /** A namespace is matched whole: `Microsoft.U` is not a prefix of `Microsoft.UI`. */
  @Test
  fun `a declared namespace admits its own types and those under it, on a segment boundary`() {
    val result: Tier1Result = run("Microsoft.U,Microsoft.UI.Xaml.Controls")
    val cs: String = code(result.generatedCSharp)
    assertTrue("public bool Press(global::Microsoft.UI.Xaml.Controls.Button next)" in cs, cs)
    listOf("describe", "visibility", "pad").forEach { member ->
      assertTrue(
        result.skips("WINRT_UNDECLARED_PROJECTION", member),
        "expected Panel.$member undeclared; kspWarnings=${result.kspWarnings}",
      )
    }
    assertTrue("Describe(" !in cs && "Pad(" !in cs, "expected the undeclared members absent:\n$cs")
  }

  @Test
  fun `a blank option declares nothing and the skip names the DSL`() {
    listOf(null, "", " , ").forEach { option ->
      val result: Tier1Result = run(option)
      listOf("press", "describe", "visibility", "pad").forEach { member ->
        assertTrue(
          result.skips("WINRT_UNDECLARED_PROJECTION", member),
          "expected Panel.$member undeclared for `$option`; kspWarnings=${result.kspWarnings}",
        )
      }
      assertTrue(
        result.kspWarnings.any { warning -> "projection(" in warning && "Panel.press" in warning },
        "expected the hint to name projection(...); kspWarnings=${result.kspWarnings}",
      )
      assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    }
  }

  /**
   * CsWinRT maps some `Microsoft.UI.Xaml` types to .NET ones (`PropertyChangedEventArgs` is
   * `System.ComponentModel.PropertyChangedEventArgs`) and projects some helpers not at all, so
   * their WinRT names do not exist in C#. They skip instead of failing the compile check.
   */
  @Test
  fun `a type CsWinRT maps away from its WinRT name skips with WINRT_UNSUPPORTED_SHAPE`() {
    val result: Tier1Result = run("Microsoft.UI")
    assertTrue(
      result.skips("WINRT_UNSUPPORTED_SHAPE", "changed"),
      "expected Panel.changed unsupported; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = code(result.generatedCSharp)
    assertTrue("Changed(" !in cs, "expected `Changed(` absent from the C#:\n$cs")
    assertTrue("PropertyChangedEventArgs" !in cs, "expected the mapped class unnamed:\n$cs")
  }

  /**
   * ADR-246 decision 6: a declared projection is never marked `ABSENT`. The table marks only a
   * `Windows.*` type the pinned C# references lack, so beside a declared projection that type
   * still skips, and the declared one binds.
   */
  @Test
  fun `a declared projection's type binds beside a Windows type the references lack`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtprojection

          import microsoft.ui.xaml.controls.Button
          import windows.storage.provider.IStorageProviderUICommand

          class Panel {
            fun press(next: Button): Boolean = next.isOpen
            fun take(command: IStorageProviderUICommand) {}
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtProjections" to "Microsoft.UI",
      ),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    val cs: String = code(result.generatedCSharp)
    val press = "public bool Press(global::Microsoft.UI.Xaml.Controls.Button next)"
    assertTrue(press in cs, "expected `$press` in the C#:\n$cs")
    assertTrue(
      result.skips("WINRT_HIDDEN_FROM_CSHARP", "take"),
      "expected Panel.take hidden; kspWarnings=${result.kspWarnings}",
    )
    assertTrue("Take(" !in cs, "expected `Take(` absent from the C#:\n$cs")
  }

  private companion object {
    /** [CSWINRT_STUBS] plus the C# a declared `Microsoft.WindowsAppSDK` projection brings. */
    val STUBS: String = CSWINRT_STUBS + "\n" +
      """
      namespace Microsoft.UI.Xaml
      {
          public enum Visibility { Visible = 0, Collapsed = 1 }

          public struct Thickness
          {
              public double Left;
              public double Top;
              public double Right;
              public double Bottom;
          }
      }
      namespace Microsoft.UI.Xaml.Controls { public sealed class Button { } }
      namespace Microsoft.UI.Xaml.Data { public interface ICustomProperty { string Name { get; } } }
      """.trimIndent()
  }
}
