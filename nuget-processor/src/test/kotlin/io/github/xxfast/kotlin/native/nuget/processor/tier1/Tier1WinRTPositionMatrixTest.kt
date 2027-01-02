package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.DETACH
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import kotlin.test.Test
import kotlin.test.assertEquals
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
   * ADR-246 rule (a) over every position at once, through the plugin's real gate: the `net10.0`
   * floor has no WinRT name and compiles with no projection, and both Windows branches build. The
   * cross-type references (the interface bridge factory calling `impl.Current`, the thunk pointers
   * a callback passes) are what this covers that the single-class cell does not.
   */
  @Test
  fun `the marked matrix compiles on every gate branch and the floor drops every winrt region`() {
    val marked: Tier1Result = Tier1Harness.run(
      sources = mapOf("Fixture.kt" to source),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    val floor: String = floorText(marked.generatedCSharp)
    listOf("Windows.Media.Core", "System.Uri", "NugetWinRT", "ComUnboxers").forEach { token ->
      assertTrue(token !in code(floor), "expected no `$token` on the floor")
    }
    listOf("public Task<int> RestAsync(", "public string Title", "public Deck()").forEach { kept ->
      assertTrue(kept in floor, "expected `$kept` to stay outside every winrt region")
    }
    gatedBranchBuilds(marked, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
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
    order(
      "public static T FromHandle<T>(IntPtr handle)",
      "if (handle == IntPtr.Zero) return default!;",
    )
    order("if (handle == IntPtr.Zero) return default!;", "ComUnboxers.TryGetValue(typeof(T)")
    order(
      "internal static IntPtr Wrap<T>(T value, out bool owned)",
      "if (value == null) return IntPtr.Zero;",
    )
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
      // A runtime-class receiver with defaulted parameters, read before the defaults' locals.
      "public static string Clip(this $MEDIA receiver, int? start = null, string? label = null)",
      // User parameters spelled like the generator's hoisted locals keep their own slots.
      "public $MEDIA Rename($MEDIA nugetBound0, int? nugetBound1 = null)",
      "public static int Shadow(this $MEDIA receiver, $MEDIA nugetBound0, int? receiver_ = null)",
      // A value class's secondary constructor taking a runtime class.
      "public Take($MEDIA source, int offset)",
      // A value class over a runtime class, a record struct riding the COM wire as a view.
      "public readonly record struct Reel($MEDIA Source)",
      "public string Label()",
      "public global::Interop.Reel With($MEDIA other)",
      "public int Hold(global::Interop.Reel reel)",
      "public global::Interop.Reel Pick()",
      "public global::Interop.Reel? MaybeReel(global::Interop.Reel? reel)",
      "public global::Interop.Reel? ReelSlot",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
  }

  /**
   * ADR-245 decision 4 at the hoisted reads: each received COM pointer is released exactly once,
   * after the call, on the receiver-plus-defaults dispatcher and the value-class constructor too
   * (which read their bound inputs first, slice 2's review).
   */
  @Test
  fun `every received pointer is released once after the call`() {
    val kotlin: String = matrix.generatedFiles.filterKeys { it.endsWith(".kt") }.values
      .joinToString("\n")
    // The `@CName` export whose body contains [marker].
    fun export(marker: String): String {
      val at: Int = kotlin.indexOf(marker)
      assertTrue(at >= 0, "expected an export containing `$marker`")
      val start: Int = kotlin.lastIndexOf("@CName(", at)
      val end: Int = kotlin.indexOf("@CName(", start + 1).takeIf { it > 0 } ?: kotlin.length
      return kotlin.substring(start, end)
    }
    mapOf(
      "@CName(\"library_tier1_winrtmatrix__mediasource_clip\")" to listOf("receiver"),
      "@CName(\"library_tier1_winrtmatrix__mediasource_shadow\")" to
        listOf("receiver", "nugetBound0"),
      "@CName(\"library_tier1_winrtmatrix__editor_rename\")" to listOf("nugetBound0"),
      // The value-class secondary constructor, which reads its bound input first.
      "tier1.winrtmatrix.Take(nugetBound0, offset)" to listOf("source"),
      // A value class over a runtime class: its receiver, and an argument beside it.
      "@CName(\"library_tier1_winrtmatrix__reel_label\")" to listOf("value"),
      "@CName(\"library_tier1_winrtmatrix__reel_with\")" to listOf("value", "other"),
      "@CName(\"library_tier1_winrtmatrix__editor_hold\")" to listOf("reel"),
    ).forEach { (marker, slots) ->
      val body: String = export(marker)
      slots.forEach { slot ->
        val release = "WinRTPlatformApi.releaseRaw(io.github.composefluent.winrt.runtime." +
          "RawAddress($slot.toLong()))"
        assertEquals(1, body.split(release).size - 1, "expected one release of `$slot`:\n$body")
        // Read once too: a second read of a transferred GCHandle would free it twice.
        val read = "RawAddress($slot.toLong()))!!"
        assertEquals(1, body.split(read).size - 1, "expected one read of `$slot`:\n$body")
      }
    }
  }

  /**
   * Slice 2's review records a bound type on a C#-implemented interface's slots: in a module where
   * only such a slot names the runtime class (no lambda, no erased position), the COM arms a C#
   * implementation crosses through are still emitted, and both CsWinRT generations compile.
   */
  @Test
  fun `an interface slot alone carries the COM arms`() {
    val only: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Only.kt" to """
          package tier1.winrtonly

          import windows.media.core.MediaSource

          interface Screen {
            val now: MediaSource
            fun show(source: MediaSource): Boolean
          }

          class Stage {
            fun mount(screen: Screen): Boolean = screen.show(screen.now)
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
      libraries = listOf(winrtStubs),
    )
    assertTrue(only.kspErrors.isEmpty(), "expected no error; kspErrors=${only.kspErrors}")
    assertTrue(only.compiledClean, "expected the Kotlin to compile: ${only.compileErrors}")
    val cs: String = code(only.generatedCSharp)
    listOf(
      "[typeof($MEDIA)] = static handle =>",
      "NugetMarshal.FromHandle<$MEDIA>(arg0)",
      "NugetMarshal.WrapOwned<$MEDIA>(result)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(only, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * ADR-245 slice 5: the shapes slice 4 refused (a collection, `suspend`, `Flow`, `Result`, a
   * `suspend` lambda and a `Flow` source of a runtime class, and an interface awaiting or emitting
   * one) bind, and a C# class implementing `ILoader` crosses.
   */
  @Test
  fun `async, collection and Result shapes bind`() {
    val skipped: List<String> = matrix.kspWarnings.filter { warning ->
      "[nuget:SKIPPED_" in warning && listOf("Editor.", "Loader").any { owner -> owner in warning }
    }
    assertTrue(skipped.isEmpty(), "expected every Editor and Loader member to bind: $skipped")
    val cs: String = code(matrix.generatedCSharp)
    listOf(
      "public $MEDIA? Attempt()",
      "public void Batch(IReadOnlyList<$MEDIA> sources)",
      "IReadOnlyDictionary<string, $MEDIA> Index()",
      "public KotlinFlow<$MEDIA> Stream()",
      "public KotlinFlow<$MEDIA> Relay(",
      "public void Register(",
      "public Task LaterAsync(",
      "public Task AwaitAsync(",
      "public Task DrainAsync(",
      "public Task OpenAsync($MEDIA source",
      "public Task<$MEDIA> FetchAsync(",
      "public Task<$MEDIA?> FetchMaybeAsync(",
      "public KotlinFlow<$MEDIA?> StreamMaybe()",
      "public void Feed(",
      "Task<$MEDIA> LoadAsync(",
      "Task<$MEDIA?> LoadMaybeAsync(",
      "KotlinFlow<$MEDIA> Watch()",
    ).forEach { head -> assertTrue(head in cs, "expected `$head` in the C#:\n$cs") }
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(matrix, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * ADR-245 decision 12: a member whose signature names a WinRT type, or the record struct of a
   * value class over one, is experimental; so is that struct, which covers its own members. A
   * C# 14 `extension(...)` block takes no attribute (CS7014), so each member inside one does.
   */
  @Test
  fun `every member naming a WinRT type is experimental, extension members included`() {
    val lines: List<String> = code(matrix.generatedCSharp).lines()
    val struct: Int = lines.indexOfFirst { "public readonly record struct Reel(" in it }
    val structEnd: Int = (struct until lines.size).first { index -> lines[index] == "    }" }
    assertTrue(struct > 0 && experimental(lines, struct), "expected the Reel struct experimental")
    val heads: List<Int> = lines.indices.filter { index ->
      val line: String = lines[index].trim()
      // An interface member has no modifier; it sits at type-member depth, a local deeper. Any
      // return type: `Type Name(` or `Type Name {`, never a modifier, a statement or a call.
      val publicMember: Boolean = line.startsWith("public ")
      val memberDepth: Boolean =
        lines[index].startsWith(" ".repeat(8) + line) && lines[index].length - line.length == 8
      val typedReturn: Boolean = INTERFACE_MEMBER.containsMatchIn(line)
      val member: Boolean = publicMember || memberDepth && typedReturn
      val declared: Boolean = " extern " !in line && !line.startsWith("public sealed class")
      val concrete: Boolean = declared && index !in struct..structEnd
      val namesWinRT: Boolean =
        MEDIA in line || "global::System.Uri" in line || "global::Interop.Reel" in line
      member && concrete && namesWinRT
    }
    assertTrue(heads.size > 20, "expected the matrix's WinRT members; found ${heads.size}")
    heads.forEach { head ->
      assertTrue(experimental(lines, head), "not experimental: ${lines[head]}")
    }
    // The interface slots the filter must reach whatever their return type.
    listOf("global::Interop.Reel Reel()", "global::System.Uri Origin()", "string Label(").forEach { slot ->
      val head: Int = lines.indexOfFirst { line -> line.trim().startsWith(slot) }
      assertTrue(head in heads, "expected the interface slot `$slot` among the checked members")
    }
    listOf("public string Tag", "public string MaybeTag").forEach { member ->
      val head: Int = lines.indexOfFirst { it.trim() == member }
      assertTrue(head > 0 && experimental(lines, head), "expected `$member` experimental")
    }
    val noInlineAttribute: Boolean =
      lines.none { line -> line.trim().startsWith("extension(") && "Experimental" in line }
    val noPrecedingAttribute: Boolean = lines.indices.none { index ->
      lines[index].trim().startsWith("extension(") && "Experimental" in lines[index - 1]
    }
    assertTrue(
      noInlineAttribute && noPrecedingAttribute,
      "an extension block must carry no attribute",
    )
  }

  private fun experimental(lines: List<String>, head: Int): Boolean =
    (head - 1 downTo 0).asSequence()
      .map { index -> lines[index].trim() }
      .takeWhile { line -> line.startsWith("[") }
      .any { line -> "Experimental(\"KNNUGETWINRT001\"" in line }

  /**
   * The Kotlin half of the same delegate: taking an owned pointer (`detachCCWForObject`) can throw (a
   * closed or context-mismatched object), so beside another payload every pointer is taken into a
   * local first and a failure releases the ones taken before `invoke` hands them over. A lone
   * runtime-class payload keeps its inline read; nothing beside it can strand it.
   */
  @Test
  fun `a multi-payload callback takes every owned pointer before it invokes`() {
    val kotlin: String = matrix.generatedFiles.filterKeys { it.endsWith(".kt") }.values
      .joinToString("\n").lines().joinToString("\n") { line -> line.trim() }
    val release = "io.github.composefluent.winrt.runtime.WinRTPlatformApi.releaseRaw(" +
      "io.github.composefluent.winrt.runtime.RawAddress(nugetReceived.toLong()))"
    val taken: String = listOf(
      "  var lookOwned0: COpaquePointer? = null",
      "  var lookOwned1: COpaquePointer? = null",
      "  try {",
      "    lookOwned0 = $DETACH(lookArg0).value" +
        ".toCPointer<kotlinx.cinterop.CPointed>()!!",
      "    lookOwned1 = $DETACH(lookArg1).value" +
        ".toCPointer<kotlinx.cinterop.CPointed>()!!",
      "  } catch (nugetFailure: Throwable) {",
      "    lookOwned0?.let { nugetReceived -> $release }",
      "    lookOwned1?.let { nugetReceived -> $release }",
      "    throw nugetFailure",
      "  }",
    ).joinToString("\n") { line -> line.trim() }
    assertTrue(taken in kotlin, "expected both pointers taken first in `pair`:\n$kotlin")
    assertTrue(
      "lookFn.invoke(lookOwned0, lookOwned1, lookUserData, nugetErr)" in kotlin,
      "expected `invoke` to pass the taken pointers:\n$kotlin",
    )
    // `mixed` has one runtime-class payload beside a string and a scalar: taken first too.
    assertTrue("lookFn.invoke(NugetHandles.retain(lookArg0 as Any), lookOwned1, lookArg2" in kotlin)
  }

  /**
   * ADR-245 decision 4 in a callback delegate: Kotlin hands over one owned pointer per runtime
   * class payload, and a read can throw (a value class whose `init` C# re-runs). So each pointer
   * slot is zeroed before its read (copied into a scratch local first), and the `finally` frees
   * the slots no read reached, each by its own wire.
   */
  @Test
  fun `a runtime-class callback claims every pointer slot and frees the unread ones`() {
    val cs: String = matrix.generatedCSharp
    val bodies: List<String> = cs.lines().map { line -> line.trim() }
      .filter { line -> line.startsWith("try { IntPtr nugetClaimed") && "look(" in line }
    val release = "global::System.Runtime.InteropServices.Marshal.Release"
    val adopt = "NugetWinRT.Adopt<$MEDIA>"
    fun claim(slot: String, read: String, index: Int = slot.drop(1).toInt()) =
      "nugetClaimed = $slot; $slot = IntPtr.Zero; var nugetPayload$index = $read(nugetClaimed);"

    assertEquals(
      "try { IntPtr nugetClaimed; ${claim("a0", adopt)} ${claim("a1", adopt)} " +
        "look(nugetPayload0, nugetPayload1); }" +
        " finally { if (a0 != IntPtr.Zero) $release(a0); if (a1 != IntPtr.Zero) $release(a1); }",
      bodies.single { body -> "look(nugetPayload0, nugetPayload1);" in body },
    )
    // A mixed payload list: the string box is claimed too and disposed as a box; the scalar is
    // by value and needs neither.
    assertEquals(
      "try { IntPtr nugetClaimed; ${claim("a0", "NugetMarshal.FromHandle<string>")} " +
        "${claim("a1", adopt)} look(nugetPayload0, nugetPayload1, a2); }" +
        " finally { if (a0 != IntPtr.Zero) NugetMarshal.Dispose(a0); " +
        "if (a1 != IntPtr.Zero) $release(a1); }",
      bodies.single { body -> "FromHandle<string>" in body },
    )
    // A result alone has no slot to claim: nothing was given if the delegate throws.
    assertTrue("return NugetWinRT.Give(make());" in cs, "expected the bare result body:\n$cs")
    // The scratch local moves off a user lambda spelled like it.
    assertTrue(
      "try { IntPtr nugetClaimed_; nugetClaimed_ = a0; a0 = IntPtr.Zero; " +
        "var nugetPayload0 = $adopt(nugetClaimed_); nugetClaimed(nugetPayload0); }" in cs,
      "expected the scratch local renamed off the user's `nugetClaimed`:\n$cs",
    )
  }

  /**
   * A claiming delegate frees each unread slot by its own kind, so a bound C# interface beside a
   * runtime class frees its GCHandle, never `NugetMarshal.Dispose` (a `StableRef` dispose).
   */
  @Test
  fun `a claiming delegate frees a bound interface slot by its own wire`() {
    val manifest: java.io.File = java.nio.file.Files.createTempFile("nuget-bound-types-", ".json")
      .toFile().apply {
        deleteOnExit()
        writeText(
          """{ "interfaces": [ { "kotlinName": "bound.menagerie.IFeedable", """ +
            """"csharpName": "Test.Menagerie.IFeedable", "implementable": true } ] }""",
        )
      }
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to """
          package bound.menagerie

          import kotlinx.cinterop.COpaquePointer

          interface IFeedable {
            fun describe(): String
          }

          internal fun nugetIFeedableValue(handle: COpaquePointer): IFeedable = TODO()
          internal fun nugetIFeedableHandleOut(value: IFeedable): COpaquePointer = TODO()
        """.trimIndent(),
        "Fixture.kt" to """
          package tier1.winrtbound

          import bound.menagerie.IFeedable
          import windows.media.core.MediaSource

          class Kennel {
            fun inspect(look: (IFeedable, MediaSource) -> Unit) {}
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.boundTypesManifest" to manifest.absolutePath,
      ),
      libraries = listOf(winrtStubs),
    )

    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    val body: String = result.generatedCSharp.lines().map { line -> line.trim() }
      .single { line -> line.startsWith("try { IntPtr nugetClaimed") && "look(" in line }
    val release = "global::System.Runtime.InteropServices.Marshal.Release"
    assertTrue(
      body.endsWith(
        "finally { if (a0 != IntPtr.Zero) GCHandle.FromIntPtr(a0).Free(); " +
          "if (a1 != IntPtr.Zero) $release(a1); }",
      ),
      "expected the GCHandle freed and the COM pointer released:\n$body",
    )
    val consumer: String = CSWINRT_STUBS +
      "\nnamespace Test.Menagerie { public interface IFeedable { string Describe(); } }"
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, consumer, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * The thunk's ctx miss (ADR-161 part C) frees every payload slot the delegate never read. A COM
   * slot is an owned pointer, not a `StableRef`, so it has its own delegate segment (`Com`) and
   * thunk, whose miss releases it; `NugetMarshal.Dispose` would hand it to
   * `asStableRef().dispose()`.
   */
  @Test
  fun `a runtime-class payload's thunk releases it on a ctx miss`() {
    val cs: String = matrix.generatedCSharp
    val release = "global::System.Runtime.InteropServices.Marshal.Release"
    fun miss(thunk: String): String {
      val start: Int = cs.indexOf("internal static void ${thunk}Thunk(")
      assertTrue(start >= 0, "expected `${thunk}Thunk`:\n$cs")
      return cs.substring(cs.indexOf("if (target is null)", start), cs.indexOf("return;", start))
    }
    val pair: String = miss("NugetComComVoidCallback")
    val releasesFirst: Boolean = "if (a0 != IntPtr.Zero) $release(a0);" in pair
    val releasesSecond: Boolean = "if (a1 != IntPtr.Zero) $release(a1);" in pair
    assertTrue(
      releasesFirst && releasesSecond && "NugetMarshal.Dispose" !in pair,
      "expected both COM slots released on a miss:\n$pair",
    )
    val mixed: String = miss("NugetStringComIntVoidCallback")
    val disposesBox: Boolean = "if (a0 != IntPtr.Zero) NugetMarshal.Dispose(a0);" in mixed
    val releasesCom: Boolean = "if (a1 != IntPtr.Zero) $release(a1);" in mixed
    assertTrue(
      disposesBox && releasesCom && "a2)" !in mixed,
      "expected the box disposed, the COM slot released and the scalar left alone:\n$mixed",
    )
  }

  /**
   * The COM arm of `NugetMarshal.FromHandle<T>` and every other member that takes or returns a
   * raw pointer is `public` only inside an `internal` type, so its effective accessibility is the
   * generated assembly's own (`Interop.cs` compiles into the consumer). The surface gains no
   * public raw-pointer entry.
   */
  @Test
  fun `no public type exposes a raw pointer`() {
    val lines: List<String> = code(matrix.generatedCSharp).lines()
    val typeDeclaration = Regex("""\b(class|struct|interface|record)\s+\w""")
    val exposed: List<String> = lines.indices.mapNotNull { index ->
      val line: String = lines[index]
      // The declaration alone: not a body, nor a constructor initializer's arguments.
      val signature: String = line.substringBefore("=>").substringBefore("{")
        .substringBefore(" : base(").substringBefore(" : this(")
      if (!line.trim().startsWith("public ") || " extern " in line || "IntPtr" !in signature) {
        return@mapNotNull null
      }
      val indent: Int = line.length - line.trimStart().length
      val owner: String = (index - 1 downTo 0).map { lines[it] }.first { candidate ->
        val shallower: Boolean = candidate.length - candidate.trimStart().length < indent
        candidate.isNotBlank() && shallower && typeDeclaration.containsMatchIn(candidate)
      }
      if (owner.trim().startsWith("public ")) "${owner.trim()} -> ${line.trim()}" else null
    }
    assertTrue(
      exposed.isEmpty(),
      "expected no public raw-pointer member on a public type:\n$exposed",
    )
    assertTrue(
      lines.any { line -> line.trim().startsWith("public static T FromHandle<T>(IntPtr handle)") },
      "expected the `FromHandle<T>` this pins",
    )
  }

  /**
   * Slice 4's review: a C#-implemented interface slot, a lambda and a `suspend`, `Flow`, `Result`
   * or collection position reached through a value class over a runtime class (`Reel`) or over a
   * bound C# interface (`FeedBox`), or through a collection of either, is a later slice's. Each
   * skips by name, the C# implementer bridge is refused with its reason, and the marked output
   * builds through the real gate on the Windows branch and on the `net10.0` floor.
   */
  @Test
  fun `later-slice shapes through a value class or a collection skip by name and build`() {
    assertTrue(review.kspErrors.isEmpty(), "expected no error; kspErrors=${review.kspErrors}")
    assertTrue(review.compiledClean, "expected the Kotlin to compile: ${review.compileErrors}")
    fun skipped(kind: String, declaration: String) = assertTrue(
      review.kspWarnings.any { warning -> "[nuget:$kind]" in warning && "$declaration:" in warning },
      "expected $kind for $declaration; kspWarnings=${review.kspWarnings}",
    )
    val winrt = "SKIPPED_WINRT_UNSUPPORTED_SHAPE"
    val bound = "SKIPPED_BOUND_TYPE_POSITION"
    fun bound(declaration: String) = assertTrue(
      review.kspWarnings.none { warning -> "[nuget:" in warning && "$declaration:" in warning },
      "expected $declaration to bind; kspWarnings=${review.kspWarnings}",
    )
    // Item 3: a value class over a bound type in a C#-implemented slot names its member, and the
    // implementer is refused. Slice 5 carries a collection of either in a slot, so those bind.
    mapOf(
      "ReelScreen.nextReel" to winrt, "StreamScreen.stream" to winrt,
      "BoxScreen.nextBox" to bound, "BoxScreen.takeBox" to bound, "BoxScreen.boxes" to bound,
    ).forEach { (declaration, kind) -> skipped(kind, declaration) }
    listOf("ReelScreen", "StreamScreen", "BoxScreen", "ReelSlotScreen", "BoxSlotScreen")
      .forEach { screen -> skipped("SKIPPED_UNIMPLEMENTABLE_INTERFACE", "winrtreview.$screen") }
    listOf("ListScreen.show", "BatchScreen.next", "FeedsScreen.feeds").forEach(::bound)
    listOf("ListScreen", "BatchScreen", "FeedsScreen").forEach { screen ->
      bound("tier1.winrtreview.$screen")
    }
    // Item 9: a value class over a runtime class at an async or `Result` position; slice 5 carries
    // a list of one.
    listOf("attempt", "stream", "open", "take").forEach { member ->
      skipped(winrt, "Loader.$member")
    }
    bound("Loader.reels")
    // The bound-interface twin: a suspend result or parameter and a Flow element.
    listOf("next", "take", "stream").forEach { member -> skipped(bound, "BoxLoader.$member") }
    // Item 4: slice 5 carries a collection payload and a returned lambda's collection result.
    listOf("Batcher.batch", "Batcher.batches").forEach(::bound)
    val cs: String = code(review.generatedCSharp)
    // A Kotlin-backed `I...SlotScreen` still declares its viewed slot as the struct it returns.
    listOf(
      "global::Interop.Reel ShowReel(global::Interop.Reel reel);",
      "public global::Interop.Reel ShowReel(global::Interop.Reel reel)",
      "global::Interop.FeedBox Box(global::Interop.FeedBox box);",
      "public int Ping()",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    gatedBranchBuilds(review, "$CSWINRT_STUBS\n$FEEDABLE", FEEDABLE).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the $branch branch to build: ${build.log}")
    }
  }

  /**
   * Slice 4's review item 1: a value class over a bound input (`CheckedFeed` on the GCHandle wire,
   * `CheckedReel` on the COM wire) whose `init` throws must not strand an input beside it. Every
   * export reads all its raw bound inputs before it re-wraps the value class: an argument beside
   * one, a value-class receiver beside a bound argument, and an extension setter's value beside
   * its bound receiver.
   */
  @Test
  fun `every bound input is read before a value class over one is wrapped`() {
    val kotlin: String = review.generatedFiles.filterKeys { it.endsWith(".kt") }.values
      .joinToString("\n")
    fun export(name: String): String {
      val start: Int = kotlin.indexOf("@CName(\"$name\")")
      assertTrue(start >= 0, "expected the `$name` export:\n$kotlin")
      val end: Int = kotlin.indexOf("@CName(", start + 1).takeIf { it > 0 } ?: kotlin.length
      return kotlin.substring(start, end)
    }
    val gcHandle = "nugetIFeedableValue("
    val com = ".toLong()))!!"
    mapOf(
      "library_tier1_winrtreview__yard_pair" to (gcHandle to "CheckedFeed("),
      "library_tier1_winrtreview__checkedfeed_combine" to (gcHandle to "CheckedFeed("),
      "library_tier1_winrtreview__ifeedable_set_partner" to (gcHandle to "CheckedFeed("),
      "library_tier1_winrtreview__splicer_pair" to (com to "CheckedReel("),
      "library_tier1_winrtreview__checkedreel_combine" to (com to "CheckedReel("),
    ).forEach { (name, marks) ->
      val (read: String, wrap: String) = marks
      val body: String = export(name)
      val lastRead: Int = body.lastIndexOf(read)
      val firstWrap: Int = body.indexOf(wrap)
      assertTrue(
        lastRead in 0 until firstWrap,
        "expected every `$read` before the first `$wrap` in `$name`:\n$body",
      )
    }
  }

  /**
   * ADR-246 rule (a) to a fixpoint: a generated type over a WinRT type (`Reel`, then `OuterReel`
   * over it) is a WinRT type to every declaration naming it, an interface or abstract member
   * included; a bridge C# implements keeps its shared members' form on the floor, so the interface
   * keeps `INugetBridgeable<I>` there; an overload beside a gated one
   * (`Open(string)` beside `Open(MediaSource)`) keeps its own callers ungated. A top-level
   * extension over `Reel` skips by name and leaves no extension block on either branch, as does a
   * suspend member extension over it. Read off
   * the real gate's `net10.0` text; the builds are the cell above.
   */
  @Test
  fun `a declaration naming a gated generated type gates with it, to a fixpoint`() {
    val floor: String = code(floorText(review.generatedCSharp))
    listOf(
      "global::Interop.Reel Current()",
      "public abstract global::Interop.Reel Current()",
      "record struct OuterReel(",
      "public global::Interop.OuterReel Outer()",
      "bool Project(T item",
      "Open(global::Windows.Media.Core.MediaSource source)",
    ).forEach { gated -> assertTrue(gated !in floor, "expected `$gated` gated:\n$floor") }
    listOf(
      "public interface IArchive : IDisposable",
      // The bridge over the members that name no WinRT type, which other producers export too.
      "public interface IGenericProjector<T> : IDisposable, INugetBridgeable<IGenericProjector<T>>",
      "GenericProjectorHandleOf",
      // The interface's own default `TryOpen`, unmodified, not the class's `public` one.
      "\n        bool TryOpen(string url,",
      "global::Interop.Clip Open(string url);",
      "public int Base(global::Interop.ArchiveBase archive)",
    ).forEach { kept -> assertTrue(kept in floor, "expected `$kept` on the floor:\n$floor") }
    val lines: List<String> = code(review.generatedCSharp).lines()
    listOf(
      "global::Interop.Reel Current();",
      "public global::Interop.OuterReel Outer()",
      "public readonly record struct OuterReel(global::Interop.Reel Inner)",
    ).forEach { member ->
      val head: Int = lines.indexOfFirst { line -> line.trim().startsWith(member) }
      assertTrue(head > 0 && experimental(lines, head), "expected `$member` experimental")
    }
    assertTrue(
      lines.none { line -> "extension(global::Interop.Reel " in line },
      "expected no extension block over Reel on either branch",
    )
    // A doc on an ungated declaration links a gated type as `<c>`, never a cref (CS1574).
    val floorDocs: String = floorText(review.generatedCSharp)
    assertTrue(
      Regex("""cref="global::Interop\.(Outer)?Reel"""").find(floorDocs) == null &&
        "<c>Reel</c>" in floorDocs && "<c>OuterReel</c>" in floorDocs && "<c>the shelf one</c>" in floorDocs,
      "expected the ungated docs to demote their gated crefs:\n$floorDocs",
    )
    // And a member extension on the legacy route (`Cutter.trim`).
    listOf(".title:", ".length:", ".trim:").forEach { name ->
      assertTrue(
        review.kspWarnings.any { warning ->
          "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE]" in warning && name in warning
        },
        "expected `$name` to skip by name; kspWarnings=${review.kspWarnings}",
      )
    }
  }

  /** The C# with every `///` line dropped: generated doc remarks name skipped types. */
  private fun code(cs: String): String =
    cs.lineSequence().filterNot { it.trimStart().startsWith("///") }.joinToString("\n")

  private companion object {
    const val MEDIA: String = "global::Windows.Media.Core.MediaSource"
    val MEDIA_PATTERN: String = Regex.escape(MEDIA)
    val INTERFACE_MEMBER: Regex =
      Regex("""^(?!(?:private|internal|protected|static|return|throw|new|var|await)\b)[\w:.?\[\]]+(?:<[^()]*>)?\??\s+\w+\s*[({]""")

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

      // Interface slots of every return type, for the experimental filter (#630 review 13).
      interface Gallery {
        fun reel(): Reel
        fun origin(): Uri
        fun label(source: MediaSource): String
      }

      class Hall : Gallery {
        override fun reel(): Reel = error("none")
        override fun origin(): Uri = error("none")
        override fun label(source: MediaSource): String = ""
      }

      @JvmInline
      value class Take(val number: Int) {
        constructor(source: MediaSource, offset: Int = 0) : this(offset)
        fun stage(source: MediaSource): MediaSource = source
      }

      interface Loader {
        suspend fun load(): MediaSource
        suspend fun loadMaybe(): MediaSource?
        fun watch(): Flow<MediaSource>
        val queue: Flow<MediaSource?>
        fun ping(): Int
      }

      // Reachable, so `ILoader` gets a C# implementer bridge that must not name those members.
      class Booth {
        fun seat(loader: Loader): Int = loader.ping()
      }

      @JvmInline
      value class Reel(val source: MediaSource) {
        fun label(): String = "reel"
        fun with(other: MediaSource): Reel = Reel(other)
      }

      class Editor(val first: MediaSource, val speed: Int = 1) {
        fun trim(source: MediaSource, start: Int = 0, end: Int = 10): MediaSource = source
        fun swap(a: MediaSource?, b: MediaSource): MediaSource? = a
        fun pair(look: (MediaSource, MediaSource) -> Unit) {}
        fun mixed(look: (String, MediaSource, Int) -> Unit) {}
        fun produce(make: () -> MediaSource): Boolean = true
        fun claimed(nugetClaimed: (MediaSource) -> Unit) {}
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
        suspend fun fetch(): MediaSource = first
        suspend fun fetchMaybe(): MediaSource? = null
        fun streamMaybe(): Flow<MediaSource?> = emptyFlow()
        fun rename(nugetBound0: MediaSource, nugetBound1: Int = 0): MediaSource = nugetBound0
        fun hold(reel: Reel): Int = 0
        fun pick(): Reel = Reel(first)
        fun maybeReel(reel: Reel?): Reel? = reel
        var reelSlot: Reel? = null
        companion object {
          fun blank(): MediaSource = error("none")
        }
      }

      val MediaSource.tag: String get() = "reel"
      val MediaSource?.maybeTag: String get() = "reel"
      val Editor.cover: MediaSource get() = first
      val Editor.title: String get() = "Oreo"
      fun Editor.splice(source: MediaSource): MediaSource = source
      fun MediaSource.clip(start: Int = 0, label: String = "Mylo"): String = label
      fun MediaSource.shadow(nugetBound0: MediaSource, receiver: Int = 0): Int = receiver
      """.trimIndent()

    /** The consumer's own declaration of the bound interface `bound.menagerie.IFeedable` names. */
    const val FEEDABLE: String =
      "namespace Test.Menagerie { public interface IFeedable { string Describe(); } }"

    /** `bound.menagerie.IFeedable` as the reverse direction's generated stub declares it. */
    val boundSource: String =
      """
      package bound.menagerie

      import kotlinx.cinterop.COpaquePointer

      interface IFeedable {
        fun describe(): String
      }

      internal fun nugetIFeedableValue(handle: COpaquePointer): IFeedable = TODO()
      internal fun nugetIFeedableHandleOut(value: IFeedable): COpaquePointer = TODO()
      """.trimIndent()

    /** A bound-types manifest naming `bound.menagerie.IFeedable`, implementable. */
    fun boundManifest(): String = java.nio.file.Files.createTempFile("nuget-bound-types-", ".json")
      .toFile()
      .apply {
        deleteOnExit()
        writeText(
          """{ "interfaces": [ { "kotlinName": "bound.menagerie.IFeedable", """ +
            """"csharpName": "Test.Menagerie.IFeedable", "implementable": true } ] }""",
        )
      }
      .absolutePath

    /** Slice 4's review shapes, one interface per C#-implemented slot so each is named. */
    val reviewSource: String =
      """
      package tier1.winrtreview

      import bound.menagerie.IFeedable
      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.emptyFlow
      import windows.media.core.MediaSource

      @JvmInline value class Reel(val source: MediaSource)
      @JvmInline value class FeedBox(val feed: IFeedable)

      interface ListScreen { fun show(sources: List<MediaSource>); fun ping(): Int }
      interface BatchScreen { suspend fun next(): List<MediaSource>; fun ping(): Int }
      interface ReelScreen { suspend fun nextReel(): Reel; fun ping(): Int }
      interface StreamScreen { val stream: Flow<Reel>; fun ping(): Int }
      interface ReelSlotScreen { fun showReel(reel: Reel): Reel; fun ping(): Int }
      interface BoxSlotScreen { fun box(box: FeedBox): FeedBox; fun ping(): Int }
      interface FeedsScreen { fun feeds(feeds: List<IFeedable>); fun ping(): Int }
      interface BoxScreen {
        suspend fun nextBox(): FeedBox
        suspend fun takeBox(box: FeedBox)
        val boxes: Flow<FeedBox>
        fun ping(): Int
      }

      class Theater {
        fun list(screen: ListScreen): Int = screen.ping()
        fun batch(screen: BatchScreen): Int = screen.ping()
        fun reel(screen: ReelScreen): Int = screen.ping()
        fun stream(screen: StreamScreen): Int = screen.ping()
        fun reelSlot(screen: ReelSlotScreen): Int = screen.ping()
        fun boxSlot(screen: BoxSlotScreen): Int = screen.ping()
        fun feeds(screen: FeedsScreen): Int = screen.ping()
        fun box(screen: BoxScreen): Int = screen.ping()
      }

      class Batcher {
        fun batch(look: (List<MediaSource>) -> Unit) {}
        fun batches(): () -> List<MediaSource> = { emptyList() }
        fun ping(): Int = 0
      }

      class Loader {
        fun attempt(): Result<Reel> = error("none")
        fun reels(): List<Reel> = emptyList()
        fun stream(): Flow<Reel> = emptyFlow()
        suspend fun open(): Reel = error("none")
        suspend fun take(reel: Reel) {}
        fun ping(): Int = 0
      }

      class BoxLoader {
        suspend fun next(): FeedBox = error("none")
        suspend fun take(box: FeedBox) {}
        fun stream(): Flow<FeedBox> = emptyFlow()
        fun ping(): Int = 0
      }

      /** Hands out a [Reel]; only [ping] reaches every producer. */
      interface Archive { fun current(): Reel; fun ping(): Int }
      abstract class ArchiveBase { abstract fun current(): Reel; fun ping(): Int = 0 }
      /** Opens an [Archive] of [Reel]s, see [OuterReel] and [the shelf one][OuterReel]. */
      class Vault {
        fun open(archive: Archive): Int = archive.ping()
        fun base(archive: ArchiveBase): Int = archive.ping()
      }
      fun Reel.title(): String = ""
      val Reel.length: Int get() = 0
      class Cutter { suspend fun Reel.trim(): String = "" }
      @JvmInline value class OuterReel(val inner: Reel)
      class Shelf { fun outer(): OuterReel = error("none") }

      interface GenericProjector<T> { fun project(item: T, source: MediaSource): Boolean }
      class Stage { fun mount(projector: GenericProjector<String>): Boolean = true }

      class Clip(val title: String)
      interface Opener {
        fun open(url: String): Result<Clip>
        fun open(source: MediaSource): Clip
      }
      class Booth { fun seat(opener: Opener): Int = 0 }

      @JvmInline value class CheckedFeed(val feed: IFeedable) {
        init { require(feed.describe().isNotEmpty()) }
        fun combine(other: IFeedable): Int = 0
      }
      class Yard { fun pair(first: CheckedFeed, second: IFeedable): Int = 0 }
      var IFeedable.partner: CheckedFeed
        get() = CheckedFeed(this)
        set(value) {}

      @JvmInline value class CheckedReel(val source: MediaSource) {
        init { require(source.isOpen) }
        fun combine(other: MediaSource): Int = 0
      }
      class Splicer { fun pair(first: CheckedReel, second: MediaSource): Int = 0 }
      """.trimIndent()

    val review: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Bound.kt" to boundSource, "Fixture.kt" to reviewSource),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(TABLE),
          "nuget.winrtSuperset" to "true",
          "nuget.boundTypesManifest" to boundManifest(),
        ),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }

    val matrix: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Fixture.kt" to source),
        processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }
  }
}
