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
 * offsets. The producers here are hand-written marked `Interop.cs` files, the smallest input that
 * shows each rule. The processor's own `winrt` tags are pinned by its `Tier1WinRT*` tests and run
 * end to end through `:test-winrt-library`'s superset package (`scripts/verify-winrt.sh`).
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
    assertContains(error.message.orEmpty(), "Declare mingwX64")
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
  // the processor names it on the region's marker with `abi:`, and only a named symbol is owned.
  @Test fun `an unimported dispose export is owned only when the gated marker names it`() {
    val typed: String = windows
      .replace("\"kn_demo_windows_only\"", "\"kn_demo_windowsonly_create\"")
      .replace("knnuget decl:Demo.WindowsOnly", "knnuget abi:kn_demo_windowsonly_dispose decl:Demo.WindowsOnly")
    val abi: List<String> = linuxAbi + "kn_demo_windowsonly_create() -> int"
    val disposed: List<String> = abi + "kn_demo_windowsonly_dispose(in pointer) -> void"
    val staged: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", typed, disposed),
    )
    assertContains(staged, "#if $gate")
    assertFalse(staged.contains("abi:"), staged)

    // No prefix heuristic: a gated `kn_demo_windowsonly_create` does not claim `kn_demo_windowsonly_x_dispose`.
    val stray = assertFailsWith<IllegalArgumentException> {
      stage(
        producer("linux-x64", linux, linuxAbi),
        producer("win-x64", typed, abi + "kn_demo_windowsonly_x_dispose(in pointer) -> void"),
      )
    }
    assertContains(stray.message.orEmpty(), "kn_demo_windowsonly_x_dispose")
  }

  // A gated subclass importing an export it inherits from a shared base does not own it.
  @Test fun `a symbol another producer exports stays in the windows ABI even when a gated region imports it`() {
    val inherits: String = windows.replace(
      "        public static int Value() => Native_windows_only();",
      "        public static int Value() => Native_windows_only();\n" +
        "        [DllImport(\"kn_demo\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"kn_demo_common\")]\n" +
        "        private static extern int Native_inherited();",
    )
    stage(producer("linux-x64", linux, linuxAbi), producer("win-x64", inherits, windowsAbi))
  }

  @Test fun `an EntryPoint spelled outside a DllImport attribute is not owned`() {
    val spelled: String = windows.replace(
      "    public static class WindowsOnly\n    {\n",
      "    public static class WindowsOnly\n    {\n        internal const string EntryPoint = \"kn_demo_spelled\";\n",
    )
    val error = assertFailsWith<IllegalArgumentException> {
      stage(
        producer("linux-x64", linux, linuxAbi),
        producer("win-x64", spelled, windowsAbi + "kn_demo_spelled() -> int"),
      )
    }
    assertContains(error.message.orEmpty(), "kn_demo_spelled")
  }

  @Test fun `two windows producers must agree in full and neither poisons the gate`() {
    val shipped: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", windows, windowsAbi),
      producer("win-arm64", windows, windowsAbi),
    )
    assertFalse(withoutGate(shipped).contains("WindowsOnly"), shipped)
    val error = assertFailsWith<IllegalArgumentException> {
      stage(
        producer("linux-x64", linux, linuxAbi),
        producer("win-x64", windows, windowsAbi),
        producer("win-arm64", linux, linuxAbi),
      )
    }
    assertContains(error.message.orEmpty(), "win-arm64")
  }

  // ADR-246: where the Windows producer rendered a region, the others rendered its fallback.
  @Test fun `a gated region with a fallback arm becomes if else endif`() {
    val primary = "    #region knnuget helper:Demo.Of.bridge\n        return Bridge(value);\n    #endregion knnuget\n"
    val fallback = "    #region knnuget else\n        throw new NotSupportedException();\n    #endregion knnuget\n"
    fun body(arm: String) = "#region knnuget namespace:Demo\nstatic class Of\n{\n    static int F(object value)\n    {\n$arm    }\n}\n#endregion knnuget\n"
    val linuxSource: String = body("        throw new NotSupportedException();\n")
    val shipped: String = stage(
      producer("linux-x64", linuxSource, emptyList()),
      producer("win-x64", body(primary + fallback), emptyList()),
    )
    assertContains(
      shipped,
      "    #if $gate\n        return Bridge(value);\n    #else\n        throw new NotSupportedException();\n    #endif\n",
    )
    // An ungated region drops its fallback arm everywhere.
    val both: String = body(primary + fallback)
    val ungated: String = stage(producer("linux-x64", both, emptyList()), producer("win-x64", both, emptyList()))
    assertEquals(body("        return Bridge(value);\n").let(::withoutMarkers), ungated)
  }

  // The arm of a bridge is its interface's shared form. When only Windows declares the interface,
  // that form would name a type gated away with its declaration.
  @Test fun `a bridge no other producer has loses its else arm and owns what the arm imports`() {
    fun state(name: String, entry: String): String =
      "class $name\n{\n    [DllImport(\"kn_demo\", EntryPoint = \"$entry\")]\n" +
        "    private static extern int Create();\n}\n"

    fun bridge(name: String): String =
      "#region knnuget winrt helper:bridge.global::Demo.I$name\n" +
        state(name, "kn_demo_${name.lowercase()}_winrt") + "#endregion knnuget\n" +
        "#region knnuget else\n" + state(name, "kn_demo_${name.lowercase()}") +
        "#endregion knnuget\n"

    fun abi(vararg entries: String): List<String> = entries.map { "$it() -> int" }

    val shared: String = "#region knnuget helper:bridge.global::Demo.IFeeder\n" +
      state("Feeder", "kn_demo_feeder") + "#endregion knnuget\n"
    val shipped: String = stage(
      producer("linux-x64", shared, abi("kn_demo_feeder")),
      producer(
        "win-x64",
        bridge("Feeder") + bridge("Player"),
        abi("kn_demo_feeder", "kn_demo_feeder_winrt", "kn_demo_player", "kn_demo_player_winrt"),
      ),
    )
    assertEquals(
      "#if $gate\n" + state("Feeder", "kn_demo_feeder_winrt") + "#else\n" +
        state("Feeder", "kn_demo_feeder") + "#endif\n" +
        "#if $gate\n" + state("Player", "kn_demo_player_winrt") + "#endif\n",
      shipped,
    )
  }

  // With no other producer to compare against, nothing says Windows alone declares the interface.
  @Test fun `a single producer keeps the else arm of a bridge`() {
    val source: String = "#region knnuget winrt helper:bridge.global::Demo.IPlayer\n" +
      "class Player { }\n#endregion knnuget\n" +
      "#region knnuget else\nclass Shared { }\n#endregion knnuget\n"
    assertEquals(
      "#if $gate\nclass Player { }\n#else\nclass Shared { }\n#endif\n",
      stage(producer("win-x64", source, emptyList())),
    )
  }

  @Test fun `an else arm that follows nothing is refused`() {
    val source = "#region knnuget else\nclass E { }\n#endregion knnuget\n"
    val error = assertFailsWith<IllegalArgumentException> { stage(producer("win-x64", source, emptyList())) }
    assertContains(error.message.orEmpty(), "does not directly follow")
  }

  @Test fun `a marker inside a plain region is gated through the plain region's parent`() {
    fun plain(inner: String): String =
      linux.replace("    #endregion knnuget\n}", "    #endregion knnuget\n    #region Plain\n$inner    #endregion\n}")
    val hidden = "    #region knnuget decl:Demo.Hidden\n    class Hidden { }\n    #endregion knnuget\n"
    val shipped: String =
      stage(producer("linux-x64", plain(""), linuxAbi), producer("win-x64", plain(hidden), linuxAbi))
    assertContains(shipped, "    #region Plain\n    #if $gate\n    class Hidden { }\n    #endif\n    #endregion\n")
  }

  @Test fun `a conditional crossing a marker boundary is refused`() {
    val opened = "#if X\n#region knnuget winrt decl:Demo.C\nclass C { }\n#endif\n#endregion knnuget\n"
    val error = assertFailsWith<IllegalArgumentException> { stage(producer("win-x64", opened, emptyList())) }
    assertContains(error.message.orEmpty(), "may not cross")
    val dangling = "#region knnuget winrt decl:Demo.C\n#if X\nclass C { }\n#endregion knnuget\n#endif\n"
    assertFailsWith<IllegalArgumentException> { stage(producer("win-x64", dangling, emptyList())) }
  }

  @Test fun `marker text inside a raw string literal is not a marker`() {
    val source = "#region knnuget winrt decl:Demo.Raw\nclass Raw\n{\n    const string S = \"\"\"\n#endregion knnuget\n\"\"\";\n}\n#endregion knnuget\n"
    val shipped: String = stage(producer("win-x64", source, emptyList()))
    assertEquals("#if $gate\nclass Raw\n{\n    const string S = \"\"\"\n#endregion knnuget\n\"\"\";\n}\n#endif\n", shipped)
  }

  @Test fun `a gate build before windows 10 is refused`() {
    val error = assertFailsWith<IllegalArgumentException> {
      stage(producer("win-x64", windows, windowsAbi), build = 0)
    }
    assertContains(error.message.orEmpty(), "minWindowsSdkBuild")
  }

  @Test fun `a member missing from windows is not a superset`() {
    assertFailsWith<IllegalArgumentException> {
      stage(producer("linux-x64", windows, windowsAbi), producer("win-x64", linux, linuxAbi))
    }
  }

  // A comment is no contract token, so the two producers agree and only the shipped text tells
  // which one was picked.
  @Test fun `nothing gated ships the windows producer without its markers`() {
    val windowsOnlyComment: String = linux.replace("#nullable enable", "#nullable enable\n// win")
    val shipped: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", windowsOnlyComment, linuxAbi),
    )
    assertEquals(withoutMarkers(windowsOnlyComment), shipped)
  }

  @Test fun `a verbatim string of quotes is a verbatim string and not a raw one`() {
    val quote = "@\"\"\"\""
    val single = "#region knnuget winrt decl:Demo.V\nclass V { const string Q = $quote; }\n" +
      "#endregion knnuget\n"
    assertEquals(
      "#if $gate\nclass V { const string Q = $quote; }\n#endif\n",
      stage(producer("win-x64", single, emptyList())),
    )
    // Read as raw strings, the two literals would close each other and swallow the markers between.
    val pair = "#region knnuget winrt decl:Demo.A\nclass A { const string Q = $quote; }\n" +
      "#endregion knnuget\n#region knnuget winrt decl:Demo.B\n" +
      "class B { const string Q = $quote; }\n#endregion knnuget\n"
    assertEquals(
      "#if $gate\nclass A { const string Q = $quote; }\nclass B { const string Q = $quote; }\n" +
        "#endif\n",
      stage(producer("win-x64", pair, emptyList())),
    )
  }

  @Test fun `an empty abi tag or a tag after a key is refused`() {
    val cases: List<Pair<String, String>> = listOf(
      "#region knnuget abi: decl:Demo.C" to "no symbol",
      "#region knnuget abi:kn_demo_c_dispose winrt decl:Demo.C" to "'winrt' tag",
      "#region knnuget decl:Demo.C else" to "'else' tag",
    )
    cases.forEach { (open, message) ->
      val source = "$open\nclass C { }\n#endregion knnuget\n"
      val error = assertFailsWith<IllegalArgumentException>(open) {
        stage(producer("win-x64", source, emptyList()))
      }
      assertContains(error.message.orEmpty(), message)
    }
  }

  @Test fun `an else or elif crossing a marker boundary is refused`() {
    listOf("#else", "#elif Y").forEach { arm ->
      val source = "#if X\n#region knnuget winrt decl:Demo.C\nclass C { }\n$arm\nclass D { }\n" +
        "#endregion knnuget\n#endif\n"
      val error = assertFailsWith<IllegalArgumentException>(arm) {
        stage(producer("win-x64", source, emptyList()))
      }
      assertContains(error.message.orEmpty(), "may not cross")
    }
  }

  @Test fun `an else arm is refused unless it is the only one right after a marked region`() {
    val primary = "#region knnuget helper:Demo.P\nclass P { }\n#endregion knnuget\n"
    val arm = "#region knnuget else\nclass E { }\n#endregion knnuget\n"
    val nested =
      "#region knnuget else\n#region knnuget decl:Demo.N\nclass N { }\n#endregion knnuget\n" +
        "#endregion knnuget\n"
    val cases: Map<String, String> = mapOf(
      "two arms" to primary + arm + arm,
      "not adjacent" to primary + "class Between { }\n" + arm,
      "markers inside" to primary + nested,
    )
    cases.forEach { (case, source) ->
      val error = assertFailsWith<IllegalArgumentException>(case) {
        stage(producer("win-x64", source, emptyList()))
      }
      assertContains(error.message.orEmpty(), "does not directly follow")
    }
  }

  // The gate is the maximal Windows-only region; an `abi:` named by a region inside it is owned
  // all the same.
  @Test fun `a gated region owns the abi tags of the regions inside it`() {
    val windowsNamespace: String = linux + """
      |#region knnuget namespace:Demo.Win
      |namespace Demo.Win
      |{
      |    #region knnuget abi:kn_demo_win_only_dispose decl:Demo.Win.Only
      |    public static class Only { }
      |    #endregion knnuget
      |}
      |#endregion knnuget
      |
    """.trimMargin()
    val disposed: List<String> = linuxAbi + "kn_demo_win_only_dispose(in pointer) -> void"
    val shipped: String = stage(
      producer("linux-x64", linux, linuxAbi),
      producer("win-x64", windowsNamespace, disposed),
    )
    assertContains(shipped, "#if $gate\nnamespace Demo.Win\n")
  }

  @Test fun `a superset module without a known windows sdk build is a configuration error`() {
    val error: IllegalStateException = assertFailsWith<IllegalStateException> {
      stage(producer("win-x64", windows, windowsAbi), build = null)
    }
    assertContains(error.message.orEmpty(), "winrt-projections-windows-sdk")
    assertContains(error.message.orEmpty(), "minWindowsSdkBuild")
  }

  // `winrt-runtime` alone, usually through another library: no member names a WinRT type.
  @Test fun `a superset module with nothing gated needs no windows sdk build`() {
    val shipped: String = stage(producer("win-x64", linux, linuxAbi), build = null)
    assertFalse("#region knnuget" in shipped, shipped)
    assertFalse("#if" in shipped, shipped)
  }

  // One leg declares `mingwX64` and the other doesn't, so only one runs with markers. Neither the
  // token comparison nor "rebuild the producer" would say so.
  @Test fun `a marked producer in a module with no mingw target names the missing target`() {
    val error = assertFailsWith<IllegalArgumentException> {
      stageForwardInterop(
        listOf(
          producer("osx-arm64", withoutMarkers(linux), linuxAbi),
          producer("win-x64", windows, windowsAbi),
        ),
        superset = false, gateBuild = null,
      )
    }
    assertContains(error.message.orEmpty(), "win-x64")
    assertContains(error.message.orEmpty(), "Declare mingwX64")
    assertFalse("Forward package contract differs" in error.message.orEmpty(), error.message)
  }

  @Test fun `a non-superset module ships the first producer unchanged and still fails on a windows-only member`() {
    val plain: StagedInterop = stageForwardInterop(
      listOf(producer("win-x64", withoutMarkers(linux), linuxAbi)),
      superset = false,
      gateBuild = null,
    )
    assertEquals(withoutMarkers(linux), plain.text)
    assertFalse(plain.gated)
    val error = assertFailsWith<IllegalArgumentException> {
      stageForwardInterop(
        listOf(
          producer("linux-x64", withoutMarkers(linux), linuxAbi),
          producer("win-x64", withoutMarkers(windows), windowsAbi),
        ),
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
    assertContains(error.message.orEmpty(), "offset 0")
  }
}
