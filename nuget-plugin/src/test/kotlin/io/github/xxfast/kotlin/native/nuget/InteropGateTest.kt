package io.github.xxfast.kotlin.native.nuget

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ADR-246 decisions 2 and 3: the gate is computed from `#region knnuget` markers every producer of
 * a `kotlin-winrt` module carries, and rewritten into `#if`/`#endif` from the lexer's directive
 * offsets. The producers here are synthetic (hand-written marked `Interop.cs` files), because no
 * processor emits a `winrt` tag yet.
 */
class InteropGateTest {
  private val gate = "WINDOWS10_0_19041_0_OR_GREATER"

  private fun producer(rid: String, source: String, abi: List<String>): ForwardPackageProducer {
    val dir: File = Files.createTempDirectory("gate-$rid").toFile()
    val entries: String = abi.sorted().joinToString(",") { "\"$it\"" }
    File(dir, "ForwardAbi.json").writeText("""{"schemaVersion":1,"abi":[$entries]}""")
    File(dir, "Interop.cs").writeText(source)
    return ForwardPackageProducer(rid, dir)
  }

  private fun stage(vararg producers: ForwardPackageProducer, build: Int? = 19041): String =
    stageForwardInterop(producers.toList(), superset = true, gateBuild = build).text

  // The `#if <gate>` blocks of a shipped file removed, through the lexer's directive offsets.
  private fun withoutGate(source: String): String {
    val directives: List<CsharpDirective> = lexCsharp(source).directives
    val out = StringBuilder()
    var cursor = 0
    var depth = 0
    var skipFrom = -1
    directives.forEach { directive ->
      val text: String = source.substring(directive.start, directive.end).trim()
      if (text == "#if $gate" && depth == 0) {
        out.append(source, cursor, directive.start)
        skipFrom = directive.start
        depth = 1
        return@forEach
      }
      if (depth == 0) return@forEach
      if (text.startsWith("#if")) depth++
      if (text == "#endif") depth--
      if (depth == 0 && skipFrom >= 0) {
        cursor = directive.end
        skipFrom = -1
      }
    }
    out.append(source, cursor, source.length)
    return out.toString()
  }

  private val linux: String = """
    |#nullable enable
    |#region knnuget helper:usings
    |using System;
    |using System.Runtime.InteropServices;
    |#endregion knnuget
    |
    |#region knnuget namespace:Demo
    |namespace Demo
    |{
    |    #region knnuget decl:Demo.Common
    |    public static class Common
    |    {
    |        [DllImport("kn_demo", CallingConvention = CallingConvention.Cdecl, EntryPoint = "kn_demo_common")]
    |        private static extern int Native_common();
    |        public static int Value() => Native_common();
    |    }
    |    #endregion knnuget
    |}
    |#endregion knnuget
    |
  """.trimMargin()

  private val windows: String = """
    |#nullable enable
    |#region knnuget helper:usings
    |using System;
    |using System.Runtime.InteropServices;
    |#endregion knnuget
    |
    |#region knnuget namespace:Demo
    |namespace Demo
    |{
    |    #region knnuget decl:Demo.Common
    |    public static class Common
    |    {
    |        [DllImport("kn_demo", CallingConvention = CallingConvention.Cdecl, EntryPoint = "kn_demo_common")]
    |        private static extern int Native_common();
    |        public static int Value() => Native_common();
    |    }
    |    #endregion knnuget
    |
    |    #region knnuget decl:Demo.WindowsOnly
    |    public static class WindowsOnly
    |    {
    |        [DllImport("kn_demo", CallingConvention = CallingConvention.Cdecl, EntryPoint = "kn_demo_windows_only")]
    |        private static extern int Native_windows_only();
    |        public static int Value() => Native_windows_only();
    |    }
    |    #endregion knnuget
    |
    |    #region knnuget winrt decl:Demo.NugetWinRT
    |    internal static class NugetWinRT
    |    {
    |#if CSWINRT3_0
    |        internal const int Version = 3;
    |#else
    |        internal const int Version = 2;
    |#endif
    |    }
    |    #endregion knnuget
    |
    |    #region knnuget helper:NugetBytesNative
    |    internal static class NugetBytesNative
    |    {
    |        internal static byte[] Empty() => new byte[0];
    |    }
    |    #endregion knnuget
    |}
    |#endregion knnuget
    |
  """.trimMargin()

  private val linuxAbi = listOf("kn_demo_common() -> int")
  private val windowsAbi = listOf("kn_demo_common() -> int", "kn_demo_windows_only() -> int")

  @Test fun `a single producer gates only its winrt regions`() {
    val shipped: String = stage(producer("win-x64", windows, windowsAbi))
    assertContains(shipped, "    #if $gate\n    internal static class NugetWinRT")
    assertContains(shipped, "public static class WindowsOnly")
    assertFalse(shipped.contains("#region knnuget"), shipped)
    assertFalse(shipped.contains("#endregion knnuget"), shipped)
    assertFalse(withoutGate(shipped).contains("NugetWinRT"))
  }

  @Test fun `regions absent from every other producer are gated with their symbols`() {
    val shipped: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", windows, windowsAbi),
    )
    val stripped: String = withoutGate(shipped)
    assertFalse(stripped.contains("WindowsOnly"), stripped)
    assertFalse(stripped.contains("NugetBytesNative"), stripped)
    assertFalse(stripped.contains("NugetWinRT"), stripped)
    assertContains(stripped, "public static class Common")
  }

  @Test fun `adjacent windows-only regions merge into one gate`() {
    val shipped: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", windows, windowsAbi),
    )
    assertEquals(1, Regex("#if $gate").findAll(shipped).count(), shipped)
    assertEquals(1, Regex("(?m)^\\s*#endif\\s*$").findAll(shipped).count() - 1, shipped)
  }

  @Test fun `the gate-stripped windows file compares equal to the other producers`() {
    val shipped: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", windows, windowsAbi),
    )
    val expected: List<String> = csharpContractTokens(withoutMarkers(linux))
    assertEquals(expected, csharpContractTokens(withoutGate(shipped)))
  }

  @Test fun `a nested windows-only region is gated as the maximal enclosing region`() {
    val windowsNamespace: String = windows + """
      |#region knnuget namespace:Demo.Win
      |namespace Demo.Win
      |{
      |    #region knnuget decl:Demo.Win.Only
      |    public static class Only { }
      |    #endregion knnuget
      |}
      |#endregion knnuget
      |
    """.trimMargin()
    val shipped: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", windowsNamespace, windowsAbi),
    )
    assertContains(
      shipped,
      "#if $gate\nnamespace Demo.Win\n{\n    public static class Only { }\n}\n#endif\n",
    )
  }

  @Test fun `crlf input keeps crlf terminators and indentation`() {
    val shipped: String = stage(producer("win-x64", windows.replace("\n", "\r\n"), windowsAbi))
    assertContains(shipped, "\r\n    #if $gate\r\n    internal static class NugetWinRT\r\n")
    assertContains(shipped, "    }\r\n    #endif\r\n")
    assertFalse(Regex("(?<!\r)\n").containsMatchIn(shipped), "an LF crept into a CRLF file")
  }

  @Test fun `a marker on the last line without a terminator is rewritten`() {
    val source: String =
      "#region knnuget winrt decl:Demo.Last\ninternal static class Last { }\n#endregion knnuget"
    val shipped: String = stage(producer("win-x64", source, emptyList()))
    assertEquals("#if $gate\ninternal static class Last { }\n#endif", shipped)
  }

  @Test fun `marker text inside strings comments and interpolations is not a marker`() {
    val source = """
      |#region knnuget winrt decl:Demo.Text
      |internal static class Text
      |{
      |    internal const string A = "#region knnuget decl:Fake";
      |    internal static string B(int x) => ${'$'}"{x} #endregion knnuget";
      |    // #endregion knnuget
      |    /* #region knnuget decl:Other
      |    */
      |    internal const string C = @"
      |#endregion knnuget
      |";
      |}
      |#endregion knnuget
      |
    """.trimMargin()
    val shipped: String = stage(producer("win-x64", source, emptyList()))
    assertTrue(shipped.startsWith("#if $gate\n"), shipped)
    assertTrue(shipped.endsWith("}\n#endif\n"), shipped)
    assertContains(shipped, "\"#region knnuget decl:Fake\"")
    assertContains(shipped, "@\"\n#endregion knnuget\n\"")
  }

  @Test fun `a markerless producer in a superset module is refused with the rebuild message`() {
    val error = assertFailsWith<IllegalArgumentException> {
      stage(
        producer("linux-x64", withoutMarkers(linux), linuxAbi),
        producer("win-x64", windows, windowsAbi),
      )
    }
    assertContains(error.message.orEmpty(), "linux-x64")
    assertContains(error.message.orEmpty(), "Rebuild the original producer")
  }

  @Test fun `a windows-only token outside any marked region fails loudly`() {
    val missed: String = windows.replace(
      "namespace Demo\n{\n",
      "namespace Demo\n{\n    public static class Missed { }\n",
    )
    val error = assertFailsWith<IllegalArgumentException> {
      stage(producer("linux-x64", linux, linuxAbi), producer("win-x64", missed, windowsAbi))
    }
    assertContains(error.message.orEmpty(), "Missed")
  }

  @Test fun `a windows-only symbol outside a gated region fails the ABI comparison`() {
    val error = assertFailsWith<IllegalArgumentException> {
      stage(
        producer("linux-x64", linux, linuxAbi),
        producer("win-x64", windows, windowsAbi + "kn_demo_stray() -> int"),
      )
    }
    assertContains(error.message.orEmpty(), "kn_demo_stray")
  }

  // ADR-043 lets a type's `_dispose` export go unimported (a data class crossed as a value), so
  // a gated region owns it through the prefix of the entry points it does import.
  @Test fun `an unimported dispose export of a gated declaration is owned by the gate`() {
    val typed: String =
      windows.replace("\"kn_demo_windows_only\"", "\"kn_demo_windowsonly_create\"")
    val abi: List<String> = linuxAbi + "kn_demo_windowsonly_create() -> int"
    val disposed: List<String> = abi + "kn_demo_windowsonly_dispose(in pointer) -> void"
    val staged: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", typed, disposed),
    )
    assertContains(staged, "#if $gate")

    val stray = assertFailsWith<IllegalArgumentException> {
      stage(
        producer("linux-x64", linux, linuxAbi),
        producer("win-x64", typed, abi + "kn_demo_other_dispose(in pointer) -> void"),
      )
    }
    assertContains(stray.message.orEmpty(), "kn_demo_other_dispose")

    // A `_dispose` the other producers export too is shared, never owned by the gate.
    val shared: List<String> = linuxAbi + "kn_demo_windowsonly_dispose(in pointer) -> void"
    stage(producer("linux-x64", linux, shared), producer("win-x64", typed, disposed))
  }

  @Test fun `a member missing from windows is not a superset`() {
    assertFailsWith<IllegalArgumentException> {
      stage(producer("linux-x64", windows, windowsAbi), producer("win-x64", linux, linuxAbi))
    }
  }

  @Test fun `nothing gated ships the first producer without its markers`() {
    val shipped: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", linux, linuxAbi),
    )
    assertEquals(withoutMarkers(linux), shipped)
  }

  @Test fun `a superset module without a known windows sdk build is a configuration error`() {
    val error: IllegalStateException = assertFailsWith<IllegalStateException> {
      stage(producer("win-x64", windows, windowsAbi), build = null)
    }
    assertContains(error.message.orEmpty(), "winrt-projections-windows-sdk")
    assertContains(error.message.orEmpty(), "minWindowsSdkBuild")
  }

  @Test fun `a non-superset module ships the first producer unchanged and still fails on a windows-only member`() {
    val plain: StagedInterop = stageForwardInterop(
      listOf(producer("win-x64", linux, linuxAbi)),
      superset = false,
      gateBuild = null,
    )
    assertEquals(linux, plain.text)
    assertFalse(plain.gated)
    val error = assertFailsWith<IllegalArgumentException> {
      stageForwardInterop(
        listOf(producer("linux-x64", linux, linuxAbi), producer("win-x64", windows, windowsAbi)),
        superset = false, gateBuild = null,
      )
    }
    assertContains(error.message.orEmpty(), "Forward package contract differs")
  }

  @Test fun `a plain region inside a marked one is kept and pairs on the same stack`() {
    val source: String =
      "#region knnuget winrt decl:Demo.P\n#region Plain\nclass P { }\n#endregion\n#endregion knnuget\n"
    assertEquals(
      "#if $gate\n#region Plain\nclass P { }\n#endregion\n#endif\n",
      stage(producer("win-x64", source, emptyList())),
    )
    val crossed: String =
      "#region knnuget winrt decl:Demo.P\n#region Plain\nclass P { }\n#endregion knnuget\n#endregion\n"
    assertFailsWith<IllegalArgumentException> { stage(producer("win-x64", crossed, emptyList())) }
  }

  @Test fun `an unbalanced marker fails with its offset`() {
    val error = assertFailsWith<IllegalArgumentException> {
      stage(producer("win-x64", "#region knnuget decl:Demo.Open\nclass Open { }\n", emptyList()))
    }
    assertContains(error.message.orEmpty(), "#region knnuget")
  }
}
