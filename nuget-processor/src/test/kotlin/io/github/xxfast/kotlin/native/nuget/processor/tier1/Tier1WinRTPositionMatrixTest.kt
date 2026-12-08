package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 slice 4, every slice 2 bound-interface position a runtime class can reach, in one module.
 * Each position either binds on the COM wire or skips with a named diagnostic; none may raise a
 * processor error, leave the generated Kotlin uncompilable, or leave the generated C# uncompilable
 * for either CsWinRT generation (2.x, and 3.0 behind `CSWINRT3_0`). The C# compiles against
 * [CSWINRT_STUBS], so this runs on any OS.
 */
class Tier1WinRTPositionMatrixTest {

  @Test
  fun `every position compiles on both halves with no processor error`() {
    assertTrue(matrix.kspErrors.isEmpty(), "expected no error; kspErrors=${matrix.kspErrors}")
    assertTrue(matrix.compiledClean, "expected the Kotlin to compile: ${matrix.compileErrors}")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(matrix, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * ADR-246 rule (a) over every position at once: the marked output with each `winrt` region
   * dropped compiles with no projection. The cross-type references (the interface bridge factory
   * calling `impl.Current`, the thunk pointers a callback passes) are what this covers that the
   * single-class cell does not.
   */
  @Test
  fun `the marked matrix compiles with every winrt region dropped and no projection`() {
    val marked: Tier1Result = Tier1Harness.run(
      sources = mapOf("Fixture.kt" to source),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    val interop: String = marked.generatedFiles.keys.single { it.endsWith("Interop.cs") }
    val dropped: String = withoutWinRTRegions(marked.generatedCSharp)
    listOf("Windows.Media.Core", "System.Uri", "NugetWinRT", "ComUnboxers").forEach { token ->
      assertTrue(token !in code(dropped), "expected no `$token` once winrt regions drop")
    }
    listOf("public Task<int> RestAsync(", "public string Title", "public Deck()").forEach { kept ->
      assertTrue(kept in dropped, "expected `$kept` to stay outside every winrt region")
    }
    val view: Tier1Result = marked.copy(generatedFiles = marked.generatedFiles + (interop to dropped))
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(view, "")
    assertTrue(build.succeeded, "expected the non-Windows view to compile: ${build.log}")
  }

  /**
   * A `null` at an erased position never reaches the COM arms: `FromHandle<T>` returns `default`
   * on a zero handle before it looks in `ComUnboxers` (`Queue(null, ...)` from Kotlin), and `Wrap`
   * returns a zero handle for `null` before `BoundBoxers` would call `NugetWinRT.Give` (a C#
   * `Maybe` lambda returning `null`), which throws on `null`.
   */
  @Test
  fun `a null at an erased position is answered before the COM arms`() {
    val cs: String = matrix.generatedCSharp
    fun order(first: String, then: String) {
      val at: Int = cs.indexOf(first)
      assertTrue(at >= 0 && at < cs.indexOf(then, at), "expected `$first` before `$then`")
    }
    order("public static T FromHandle<T>(IntPtr handle)", "if (handle == IntPtr.Zero) return default!;")
    order("if (handle == IntPtr.Zero) return default!;", "ComUnboxers.TryGetValue(typeof(T)")
    order("internal static IntPtr Wrap<T>(T value, out bool owned)", "if (value == null) return IntPtr.Zero;")
    order("if (value == null) return IntPtr.Zero;", "BoundBoxers.TryGetValue(typeof(T)")
  }

  /** The slice 2 positions, each on the COM wire: object and top-level properties, data-class
   *  properties and `Copy`, sealed members, interface members and C#-implemented slots, value
   *  class members, defaulted parameters, lambdas, companions and extensions. */
  @Test
  fun `every slice 2 position binds on the COM wire`() {
    val cs: String = code(matrix.generatedCSharp)
    listOf(
      "public static $MEDIA? Reel",
      "public static global::System.Uri Origin",
      "public static $MEDIA Cut($MEDIA source)",
      "public static $MEDIA Featured",
      "public static $MEDIA? Spare",
      "public Shot($MEDIA source, int take)",
      "public Shot Copy($MEDIA? source = null, int? take = null)",
      "public virtual $MEDIA Backdrop()",
      "public Live($MEDIA source)",
      "$MEDIA Current { get; }",
      "bool Play($MEDIA source);",
      "void Queue($MEDIA? source, int? at = null);",
      "public bool Drive(global::Interop.IPlayer player, $MEDIA source)",
      "public $MEDIA Stage($MEDIA source)",
      "public Editor($MEDIA first, int? speed = null)",
      "public $MEDIA Trim($MEDIA source, int? start = null, int? end = null)",
      "public $MEDIA? Swap($MEDIA? a, $MEDIA b)",
      "public void Pair(Action<$MEDIA, $MEDIA> look)",
      "public bool Maybe(Func<$MEDIA?> make)",
      "public Action<$MEDIA>? OnCut",
      "public static $MEDIA Blank()",
      "public static $MEDIA Splice(this global::Interop.Editor receiver, $MEDIA source)",
      "public $MEDIA Cover",
      "extension($MEDIA receiver)",
      "extension($MEDIA? receiver)",
      // A C# implementation of the Kotlin interface: Kotlin's argument adopted, C#'s result given.
      "NugetMarshal.FromHandle<$MEDIA>(arg0)",
      "NugetMarshal.WrapOwned<$MEDIA>(result)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
  }

  /** Later-slice shapes skip with `WINRT_UNSUPPORTED_SHAPE` naming the WinRT type. */
  @Test
  fun `later-slice shapes skip naming the WinRT type`() {
    listOf(
      "attempt", "batch", "index", "stream", "relay", "register", "later", "await", "drain", "open",
    ).forEach { member ->
      assertTrue(
        matrix.kspWarnings.any { warning ->
          "SKIPPED_WINRT_UNSUPPORTED_SHAPE" in warning && "Editor.$member:" in warning &&
            "`windows.media.core.MediaSource`" in warning
        },
        "expected WINRT_UNSUPPORTED_SHAPE naming MediaSource for $member; " +
          "kspWarnings=${matrix.kspWarnings}",
      )
    }
    // Positions closed to every type, WinRT or not, keep their own reason: a value class over a
    // reference type with no value-class wire, and a `Flow` parameter of a plain class method.
    listOf("winrtmatrix.Reel:", "Editor.feed:").forEach { member ->
      assertTrue(
        matrix.kspWarnings.any { warning -> "[nuget:SKIPPED_" in warning && member in warning },
        "expected $member to skip by name; kspWarnings=${matrix.kspWarnings}",
      )
    }
    val cs: String = code(matrix.generatedCSharp)
    listOf("Attempt(", "Batch(", "Index(", "Stream(", "Relay(", "Register(", "LaterAsync(",
      "AwaitAsync(", "DrainAsync(", "OpenAsync(").forEach { head ->
      assertTrue(" $head" !in cs, "expected `$head` absent:\n$cs")
    }
    assertTrue("public Task<int> RestAsync(" in cs, "expected a plain suspend member to bind:\n$cs")
  }

  /** ADR-245 decision 12: a member whose signature names a WinRT type is experimental. A C# 14
   *  `extension(...)` block takes no attribute (CS7014), so each member inside one does. */
  @Test
  fun `every member naming a WinRT type is experimental, extension members included`() {
    val lines: List<String> = code(matrix.generatedCSharp).lines()
    val heads: List<Int> = lines.indices.filter { index ->
      val line: String = lines[index].trim()
      // An interface member has no modifier; it sits at type-member depth, a local deeper.
      val member: Boolean = line.startsWith("public ") ||
        lines[index].startsWith(" ".repeat(8) + line) && lines[index].length - line.length == 8 &&
        Regex("""^(bool|void|$MEDIA_PATTERN)\b""").containsMatchIn(line)
      member && " extern " !in line && !line.startsWith("public sealed class") &&
        (MEDIA in line || "global::System.Uri" in line)
    }
    assertTrue(heads.size > 20, "expected the matrix's WinRT members; found ${heads.size}")
    heads.forEach { head -> assertTrue(experimental(lines, head), "not experimental: ${lines[head]}") }
    listOf("public string Tag", "public string MaybeTag").forEach { member ->
      val head: Int = lines.indexOfFirst { it.trim() == member }
      assertTrue(head > 0 && experimental(lines, head), "expected `$member` experimental")
    }
    assertTrue(
      lines.none { line -> line.trim().startsWith("extension(") && "Experimental" in line } &&
        lines.indices.none { index ->
          lines[index].trim().startsWith("extension(") && "Experimental" in lines[index - 1]
        },
      "an extension block must carry no attribute",
    )
  }

  private fun experimental(lines: List<String>, head: Int): Boolean =
    (head - 1 downTo 0).asSequence()
      .map { index -> lines[index].trim() }
      .takeWhile { line -> line.startsWith("[") }
      .any { line -> "Experimental(\"KNNUGETWINRT001\"" in line }

  /** The C# with every `///` line dropped: generated doc remarks name skipped types. */
  private fun code(cs: String): String =
    cs.lineSequence().filterNot { it.trimStart().startsWith("///") }.joinToString("\n")

  private companion object {
    const val MEDIA: String = "global::Windows.Media.Core.MediaSource"
    val MEDIA_PATTERN: String = Regex.escape(MEDIA)

    val source: String =
      """
      package tier1.winrtmatrix

      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.emptyFlow
      import windows.foundation.Uri
      import windows.media.core.MediaSource

      object Studio {
        var reel: MediaSource? = null
        val origin: Uri get() = error("none")
        fun cut(source: MediaSource): MediaSource = source
      }

      val featured: MediaSource get() = error("none")
      var spare: MediaSource? = null

      data class Shot(val source: MediaSource, val take: Int)

      sealed class Scene {
        abstract fun backdrop(): MediaSource
        class Live(val source: MediaSource) : Scene() {
          override fun backdrop(): MediaSource = source
        }
        object Empty : Scene() {
          override fun backdrop(): MediaSource = error("none")
        }
      }

      interface Player {
        val current: MediaSource
        fun play(source: MediaSource): Boolean
        fun queue(source: MediaSource?, at: Int = 0)
      }

      class Deck : Player {
        override val current: MediaSource get() = error("none")
        override fun play(source: MediaSource): Boolean = true
        override fun queue(source: MediaSource?, at: Int) {}
        fun drive(player: Player, source: MediaSource): Boolean = player.play(source)
      }

      @JvmInline
      value class Take(val number: Int) {
        fun stage(source: MediaSource): MediaSource = source
      }

      @JvmInline
      value class Reel(val source: MediaSource)

      class Editor(val first: MediaSource, val speed: Int = 1) {
        fun trim(source: MediaSource, start: Int = 0, end: Int = 10): MediaSource = source
        fun swap(a: MediaSource?, b: MediaSource): MediaSource? = a
        fun pair(look: (MediaSource, MediaSource) -> Unit) {}
        fun maybe(make: () -> MediaSource?): Boolean = true
        fun attempt(): Result<MediaSource?> = Result.success(null)
        var onCut: ((MediaSource) -> Unit)? = null
        suspend fun later(look: (MediaSource) -> Unit) {}
        suspend fun await(make: suspend () -> MediaSource) {}
        suspend fun drain(sources: Flow<MediaSource>) {}
        suspend fun open(source: MediaSource) {}
        suspend fun rest(): Int = 0
        fun register(handler: suspend (MediaSource) -> Unit) {}
        fun feed(sources: Flow<MediaSource>) {}
        fun relay(sources: Flow<Int>): Flow<MediaSource> = emptyFlow()
        fun stream(): Flow<MediaSource> = emptyFlow()
        fun batch(sources: List<MediaSource>) {}
        fun index(): Map<String, MediaSource> = emptyMap()
        companion object {
          fun blank(): MediaSource = error("none")
        }
      }

      val MediaSource.tag: String get() = "reel"
      val MediaSource?.maybeTag: String get() = "reel"
      val Editor.cover: MediaSource get() = first
      val Editor.title: String get() = "Oreo"
      fun Editor.splice(source: MediaSource): MediaSource = source
      """.trimIndent()

    val matrix: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Fixture.kt" to source),
        processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }
  }
}
