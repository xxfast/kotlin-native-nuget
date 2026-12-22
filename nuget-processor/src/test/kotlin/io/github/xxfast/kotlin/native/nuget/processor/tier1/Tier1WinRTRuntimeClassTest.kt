package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.InteropMarkers
import io.github.xxfast.kotlin.native.nuget.InteropRegion
import io.github.xxfast.kotlin.native.nuget.gatedGroups
import io.github.xxfast.kotlin.native.nuget.interopMarkers
import io.github.xxfast.kotlin.native.nuget.rewriteMarkers
import io.github.xxfast.kotlin.native.nuget.winrtGateSymbol
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-245 slice 4, driven through the real processor: a `kotlin-winrt` runtime class (a class
 * carrying `io.github.composefluent.winrt.runtime.WindowsRuntimeType` with an `rc(` signature) and
 * a CsWinRT-mapped runtime class (`Windows.Foundation.Uri`, which C# spells `System.Uri`) cross on
 * the `BoundInterface` route with the COM wire, at parameter, return, property, receiver and
 * lambda positions, nullable included, behind `[Experimental("KNNUGETWINRT001")]`.
 *
 * The `kotlin-winrt` types are compiled into a separate jar ([Tier1DependencyLibrary]) so KSP
 * sees them as `Origin.KOTLIN_LIB`, as it sees the real projection klib (the KSP probe in the
 * research memo, round 2). Their accessors copy the real 0.1.0 signatures
 * (`io.github.compose-fluent:winrt-runtime-mingwx64:0.1.0` sources): `IWinRTObject.nativeObject`,
 * `ComObjectReference.getRefPointer(): RawComPtr`,
 * `ComWrappersSupport.detachCCWForObject(Any?, Guid?): RawAddress`,
 * `acquireBorrowedInspectableReference(RawAddress)`,
 * `WinRTPlatformApi.releaseRaw(RawAddress)` and `<Type>.Metadata.wrap(IInspectableReference)`.
 * The generated Kotlin compiles against these stubs and the generated C# against [CSWINRT_STUBS];
 * `scripts/verify-winrt.sh` compiles and runs both for real.
 *
 * **The name table option, `nuget.winrtNames`** (ADR-245 decision 1). The Gradle plugin reads the
 * klib metadata of every `kotlin-winrt` projection on the `mingwX64` compile classpath and passes
 * the absolute path of the table it writes. Its format, which this file and
 * `NugetWinRTNameTableTest` (nuget-plugin) both pin:
 *
 * - UTF-8 text, LF line ends. The first line is the header `# knnuget-winrt-names 1` (schema 1).
 * - Then one entry per line, three fields separated by one TAB:
 *   `<Kotlin FQN>\t<KIND>\t<WinRT name>`, sorted by Kotlin FQN.
 * - `<Kotlin FQN>` is the dotted Kotlin name (`windows.media.core.MediaSource`).
 * - `<KIND>` comes from the class's `@WindowsRuntimeType(guidSignature)` prefix, which the klib
 *   metadata carries as a class annotation: `rc(` is `RUNTIME_CLASS`, `enum(` is `ENUM`,
 *   `struct(` is `STRUCT`, `delegate(` is `DELEGATE`, `{` is `INTERFACE` (generic or not).
 * - `<WinRT name>` is the compile-time value of the type's `Metadata.TYPE_NAME`
 *   (`Windows.Media.Core.MediaSource`, `Windows.Foundation.Collections.IObservableVector` with no
 *   arity suffix).
 * - One entry per class that has both the annotation and a `TYPE_NAME`. Read over the real
 *   `windows-sdk_winRTProjection.klib` (10.0.19041.0) that is 9,336 entries: 5,074 interfaces,
 *   2,927 runtime classes, 1,278 enums and 57 delegates. No struct has a `Metadata.TYPE_NAME` (121
 *   of 121; a struct's companion is a `NativeStructAdapter` with only `layout`), so no `STRUCT`
 *   entry is written today, and a struct is named from its `struct(` signature alone. ADR-245
 *   decision 1 says every type has one; for structs it does not.
 * - Lines starting with `#` and blank lines are ignored.
 *
 * The plugin writes it from `nugetExtractWinRTNames` to `build/nuget-winrt/names.tsv`. Without
 * the option (every module that does not resolve `kotlin-winrt`) the processor treats no type as
 * a WinRT type and its output is byte-identical to before this slice (the last cell).
 *
 * Mapped classes have no Kotlin-visible marker of their own: the processor knows
 * `Windows.Foundation.Uri` is `System.Uri` from the spelling table in `KotlinWinRTContract`
 * (ADR-245 decision 6), not from the name table.
 */
class Tier1WinRTRuntimeClassTest {

  /**
   * The target DX: `class Clip(val source: MediaSource)`, no annotation, and every slice 4
   * position. C# spells the CsWinRT projected type with `global::`, never a wrapper or an
   * `IntPtr`.
   */
  @Test
  fun `a runtime class crosses as its CsWinRT projected type at every slice 4 position`() {
    val cs: String = code(clip.generatedCSharp)
    val media = "global::Windows.Media.Core.MediaSource"
    val stream = "global::Windows.Storage.Streams.InMemoryRandomAccessStream"
    listOf(
      "public Clip($media source)",
      "public $media Source",
      "public $stream Cover",
      "public $media? Understudy",
      "public $media Preview()",
      "public $media? BackupOrNull()",
      "public bool Adopt($media next)",
      "public $media Echo($media next)",
      "public string Rename($media next, string title)",
      "public bool Pair($media a, $media b)",
      "public void Inspect(Action<$media> look)",
      "public bool Fetch(Func<$media> make)",
      "public Func<$media> Supplier()",
      "public Func<$media, bool> Checker()",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    assertTrue(
      Regex("""public static string Label\(this $media \w+\)""".escapeGlobal()).containsMatchIn(cs),
      "expected the runtime-class receiver extension `Label`:\n$cs",
    )
    assertTrue(
      clip.kspWarnings.none { warning -> "Clip." in warning || "label" in warning },
      "expected every Clip member and the extension to bind; kspWarnings=${clip.kspWarnings}",
    )
  }

  /** ADR-245 decision 6: `Windows.Foundation.Uri` is `System.Uri` in C#, in and out. */
  @Test
  fun `a mapped runtime class crosses as System Uri`() {
    val cs: String = code(clip.generatedCSharp)
    listOf(
      "public global::System.Uri Origin",
      "public global::System.Uri? Poster",
      "public string Retarget(global::System.Uri uri)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    assertTrue(
      "Windows.Foundation.Uri" !in cs,
      "the mapped class must never be spelled by its WinRT name:\n$cs",
    )
  }

  /**
   * ADR-245 decision 4: Kotlin to C# hands over one owned reference and C# adopts it, typed for a
   * runtime class and through the object path for a mapped class. C# to Kotlin gives one owned
   * reference, `Give` at a non-null position (so `null!` is an `ArgumentNullException` before
   * anything crosses) and `GiveNullable` at a nullable one.
   */
  @Test
  fun `each position adopts or gives through NugetWinRT`() {
    val cs: String = code(clip.generatedCSharp)
    val media = "global::Windows.Media.Core.MediaSource"
    listOf(
      "Source" to "NugetWinRT.Adopt<$media>(",
      "Preview()" to "NugetWinRT.Adopt<$media>(",
      "Understudy" to "NugetWinRT.AdoptNullable<$media>(",
      "BackupOrNull()" to "NugetWinRT.AdoptNullable<$media>(",
      "Origin" to "NugetWinRT.AdoptObject<global::System.Uri>(",
      "Poster" to "NugetWinRT.AdoptObjectNullable<global::System.Uri>(",
      "Adopt(" to "NugetWinRT.Give(next)",
      "Retarget(" to "NugetWinRT.Give(uri)",
    ).forEach { (member, call) ->
      val body: String = member(cs, member)
      assertTrue(call in body, "expected `$call` in $member:\n$body")
    }
    val understudy: String = member(cs, "Understudy")
    assertTrue(
      "NugetWinRT.GiveNullable(value)" in understudy,
      "expected the nullable setter to give through GiveNullable:\n$understudy",
    )
    val constructor: String = member(cs, "Clip($media source)")
    assertTrue(
      "NugetWinRT.Give(source)" in constructor,
      "expected the constructor to give `source`:\n$constructor",
    )
  }

  /**
   * ADR-245 decision 4, the C# helper, emitted once per file that has a COM position: both
   * CsWinRT branches (`#if CSWINRT3_0` for 3.0, `#else` for 2.x) for the give and the adopt, the
   * `ThrowIfNull` that makes `null!` an `ArgumentNullException`, and the adopt's release of the
   * owned pointer in a `finally`.
   */
  @Test
  fun `the NugetWinRT helper carries both CsWinRT branches`() {
    val cs: String = clip.generatedCSharp
    val start: Int = cs.indexOf("internal static unsafe class NugetWinRT")
    assertTrue(start >= 0, "expected `internal static unsafe class NugetWinRT`:\n$cs")
    val end: Int = cs.indexOf("\n    }\n", start)
    val helper: String = cs.substring(start, if (end > 0) end else cs.length)
    listOf(
      "internal static T Adopt<T>(IntPtr abi)",
      "internal static T? AdoptNullable<T>(IntPtr abi)",
      "internal static T AdoptObject<T>(IntPtr abi)",
      "internal static T? AdoptObjectNullable<T>(IntPtr abi)",
      "internal static IntPtr Give(object value)",
      "internal static IntPtr GiveNullable(object? value)",
      "ArgumentNullException.ThrowIfNull(value)",
    ).forEach { expected -> assertTrue(expected in helper, "expected `$expected`:\n$helper") }
    // ADR-245 slice 5: a payload is claimed by statements at its read, so the helper names no
    // `Func` that a user type named `Func` in the root namespace could capture.
    assertTrue("Func<" !in helper, "expected no `Func` in the helper:\n$helper")

    val branches: List<Pair<String, String>> =
      Regex("""#if CSWINRT3_0\n(.*?)\n\s*#else\n(.*?)\n\s*#endif""", RegexOption.DOT_MATCHES_ALL)
        .findAll(helper)
        .map { match -> match.groupValues[1] to match.groupValues[2] }
        .toList()
    assertTrue(branches.size >= 2, "expected a 3.0/2.x pair for Give and for the adopt:\n$helper")
    assertTrue(
      branches.any { (v3, v2) ->
        "WindowsRuntimeMarshal.ConvertToUnmanaged(" in v3 &&
          "global::WinRT.MarshalInspectable<object>.FromManaged(" in v2
      },
      "expected Give's 3.0 and 2.x branches:\n$helper",
    )
    assertTrue(
      branches.any { (v3, v2) ->
        "WindowsRuntimeMarshal.ConvertToManaged(" in v3 &&
          "global::WinRT.MarshalInspectable<T>.FromAbi(" in v2
      },
      "expected the typed adopt's 3.0 and 2.x branches:\n$helper",
    )
    val release: Int = helper.indexOf("Marshal.Release(abi)")
    assertTrue(
      release > 0 && helper.lastIndexOf("finally", release) > 0,
      "expected the adopt to release the owned pointer in a finally:\n$helper",
    )
  }

  /**
   * ADR-245 decision 12: every generated member whose signature names a WinRT type carries
   * `[Experimental("KNNUGETWINRT001")]` (a WinRT parameter marks its method or constructor, since
   * the attribute cannot target a parameter), the file opens the diagnostic for itself with a
   * `#pragma`, and a member with no WinRT type in its signature stays unmarked.
   */
  @Test
  fun `every member whose signature names a WinRT type is experimental`() {
    val cs: String = clip.generatedCSharp
    assertTrue(
      "#pragma warning disable KNNUGETWINRT001" in cs,
      "expected the file to disable KNNUGETWINRT001 for itself:\n$cs",
    )
    val media = "global::Windows.Media.Core.MediaSource"
    listOf(
      "public Clip($media source)",
      "public $media Source",
      "public global::System.Uri? Poster",
      "public bool Adopt($media next)",
      "public string Retarget(global::System.Uri uri)",
      "public void Inspect(Action<$media> look)",
      "public Func<$media> Supplier()",
      "public static string Label(this $media",
    ).forEach { head ->
      assertTrue(experimental(cs, head), "expected `$head` to be marked experimental:\n$cs")
    }
    assertTrue(!experimental(cs, "public string Title"), "`Title` names no WinRT type:\n$cs")
  }

  /**
   * ADR-245 decision 4, the throwing sibling: C# has given one owned pointer, then a later
   * argument (`title ?? throw`, in the call expression itself) throws before the P/Invoke. The
   * pointer local is hoisted above the `try`, zeroed after the consuming call and released in the
   * `finally` while still non-zero, so the reference is never stranded, and a zero pointer is
   * never passed to `Marshal.Release` (which would mask the real exception).
   */
  @Test
  fun `a given argument is released in a finally when a later argument throws`() {
    val rename: String = member(clip.generatedCSharp, "Rename(")
    val given: MatchResult = requireNotNull(
      Regex("""(\w+) = NugetWinRT\.Give\(next\);""").find(rename),
    ) { "expected `next` given into a hoisted local:\n$rename" }
    val local: String = given.groupValues[1]
    val declared: Int = rename.indexOf("IntPtr $local = IntPtr.Zero;")
    val guard: Int = rename.indexOf("title ?? throw new ArgumentNullException(nameof(title))")
    val handedOver: Int = rename.indexOf("$local = IntPtr.Zero;", guard)
    val released: Int = Regex(
      """if \($local != IntPtr\.Zero\) """ +
        """(global::System\.Runtime\.InteropServices\.)?Marshal\.Release\($local\);""",
    ).find(rename)?.range?.first ?: -1
    val readInOrder: Boolean = declared in 0 until given.range.first && given.range.first < guard
    val releasedAfterHandOver: Boolean = guard < handedOver && handedOver < released
    val inFinally: Boolean = rename.lastIndexOf("finally", released) > handedOver
    assertTrue(
      readInOrder && releasedAfterHandOver && inFinally,
      "expected Rename to hoist, give, guard, hand over, then release in a finally:\n$rename",
    )
  }

  /**
   * ADR-245 decision 4, Kotlin's half: each received pointer is wrapped typed
   * (`<Type>.Metadata.wrap(acquireBorrowedInspectableReference(...))`, which takes its own
   * reference) and then released, in one `finally` around every wrap, so a throw from the first
   * wrap still releases the second argument's transferred reference.
   */
  @Test
  fun `Kotlin wraps every received pointer and releases them all in one finally`() {
    val kotlin: String = clip.generated
    assertTrue(
      "acquireBorrowedInspectableReference(" in kotlin,
      "expected the borrowed read of a received pointer:\n$kotlin",
    )
    assertTrue(
      Regex("""MediaSource(\.Metadata)?\.wrap\(""").containsMatchIn(kotlin),
      "expected the typed wrap of a received MediaSource:\n$kotlin",
    )
    val pair: String = export(kotlin, "clip_pair")
    val finally: Int = pair.lastIndexOf("finally")
    assertTrue(finally > 0, "expected a finally in the clip_pair export:\n$pair")
    val wraps: List<Int> = Regex("""\.wrap\(""").findAll(pair).map { it.range.first }.toList()
    assertTrue(
      wraps.size >= 2 && wraps.all { it < finally },
      "expected both wraps inside the try:\n$pair",
    )
    val tail: String = pair.substring(finally)
    val namesA: Boolean = Regex("""\ba\b""").containsMatchIn(tail)
    val namesB: Boolean = Regex("""\bb\b""").containsMatchIn(tail)
    assertTrue(
      namesA && namesB && Regex("""releaseRaw\(""").findAll(tail).count() >= 2,
      "expected one finally releasing both `a` and `b`:\n$pair",
    )
  }

  /**
   * ADR-245 decision 4: Kotlin hands a runtime class out as one owned (`AddRef`'d) pointer to the
   * object itself. For a Kotlin subclass of a composable class (`class Fancy : Button()`), whose
   * `nativeObject` is only the inner object, `detachCCWForObject` alone answers that.
   */
  @Test
  fun `Kotlin hands out an owned pointer to the object itself`() {
    val kotlin: String = clip.generated
    assertTrue("$DETACH(" in kotlin, "expected `$DETACH` for a runtime class result:\n$kotlin")
    assertTrue(
      ".nativeObject" !in kotlin,
      "a composed object's `nativeObject` is its inner object, not the object:\n$kotlin",
    )
  }

  /**
   * ADR-245 decision 3, the erased lambda positions: a returned `() -> MediaSource` reads its
   * result through `NugetMarshal.FromHandle<T>`, and a returned `(MediaSource) -> Boolean` boxes
   * its argument through `Wrap<T>`. A COM pointer must never reach `GCHandle.FromIntPtr`, so a
   * separate `ComUnboxers` table (`Func<IntPtr, object>`) answers first, adopts, and disposes the
   * Kotlin handle in a `finally`; the `BoundUnboxers` table keeps its type and entries.
   */
  @Test
  fun `an erased position adopts through ComUnboxers and boxes through NugetWinRT Give`() {
    val cs: String = clip.generatedCSharp
    val media = "global::Windows.Media.Core.MediaSource"
    assertTrue(
      Regex(
        """Dictionary<Type, Func<IntPtr, object>> ComUnboxers""",
      ).containsMatchIn(cs),
      "expected a ComUnboxers table of Func<IntPtr, object>:\n$cs",
    )
    assertTrue(
      Regex("""\[typeof\($media\)] = static handle => """.escapeGlobal()).findAll(cs)
        .any { match ->
          "NugetWinRT.Adopt<$media>(" in cs.substring(match.range.first).lineSequence().first()
        },
      "expected a ComUnboxers entry adopting MediaSource:\n$cs",
    )
    // `public` since ADR-239: the test was drafted against `internal`.
    val fromHandle: Int = cs.indexOf("public static T FromHandle<T>(")
    assertTrue(fromHandle >= 0, "expected NugetMarshal.FromHandle<T>")
    val comArm: Int = cs.indexOf("ComUnboxers.TryGetValue(typeof(T)", fromHandle)
    val boundArm: Int = cs.indexOf("BoundUnboxers.TryGetValue(typeof(T)", fromHandle)
    assertTrue(
      comArm in (fromHandle + 1) until boundArm,
      "expected the ComUnboxers arm ahead of the BoundUnboxers arm in FromHandle<T>",
    )
    val arm: String = cs.substring(comArm, boundArm)
    assertTrue(
      Regex("""finally\s*\{?\s*Native_dispose\(handle\);""").containsMatchIn(arm),
      "expected the ComUnboxers arm to dispose the Kotlin handle in a finally:\n$arm",
    )
    val boxers: Int = cs.indexOf("BoundBoxers =")
    assertTrue(boxers >= 0, "expected the BoundBoxers table:\n$cs")
    val boxer: String = cs.substring(boxers, cs.indexOf("};", boxers))
    assertTrue(
      "[typeof($media)]" in boxer && "NugetWinRT.Give(value)" in boxer,
      "expected a BoundBoxers entry giving MediaSource through NugetWinRT.Give:\n$boxer",
    )
  }

  /**
   * ADR-245 decision 1: runtime classes name themselves in their signature, and the table must
   * agree. A mismatch is a build error naming both, never a silent pick of either.
   */
  @Test
  fun `a name table that disagrees with the rc signature is an error naming both`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtmismatch

          import windows.media.core.MediaSource

          class Reel(val source: MediaSource)
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(
          TABLE.filterNot { it.first == "windows.media.core.MediaSource" } +
            Triple("windows.media.core.MediaSource", "RUNTIME_CLASS", "Windows.Media.Core.Clip"),
        ),
      ),
      libraries = listOf(winrtStubs),
    )

    assertTrue(
      result.kspErrors.any { error ->
        "Windows.Media.Core.Clip" in error && "Windows.Media.Core.MediaSource" in error
      },
      "expected an error naming the table's and the signature's names; " +
        "kspErrors=${result.kspErrors} kspWarnings=${result.kspWarnings}",
    )
  }

  /**
   * ADR-245 decisions 1 and 13: each limit has its own skip code, the member is absent from both
   * sides, the build does not break, and the rest of the class still binds.
   */
  @Test
  fun `a type missing from the name table skips with WINRT_UNNAMED_TYPE`() {
    assertSkipped(
      code = "WINRT_UNNAMED_TYPE",
      member = "bind",
      csharp = "Bind(",
      source = "fun bind(binder: windows.media.core.MediaBinder): Int = 0",
    )
  }

  @Test
  fun `an undeclared non-Windows projection skips with WINRT_UNDECLARED_PROJECTION`() {
    assertSkipped(
      code = "WINRT_UNDECLARED_PROJECTION",
      member = "press",
      csharp = "Press(",
      source = "fun press(button: microsoft.ui.xaml.controls.Button): Int = 0",
    )
  }

  /**
   * ADR-245 decision 1: `include(...)` and `admit(...)` never wrap a `kotlin-winrt` declaration.
   * Reached through a member, `MediaSource` is declined by name and still crosses as its CsWinRT
   * projected type; no generated `class MediaSource` shadows it.
   */
  @Test
  fun `include and admit decline a kotlin-winrt declaration by name`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtadmit

          import windows.media.core.MediaSource

          class Clipper {
            fun cut(source: MediaSource): MediaSource = source
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.includePackages" to "tier1.winrtadmit,windows",
        "nuget.admit" to "windows.media.core.MediaSource",
      ),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    assertTrue(
      result.kspWarnings.any { warning ->
        "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE]" in warning &&
          "windows.media.core.MediaSource:" in warning && "include(...) and admit(...)" in warning
      },
      "expected MediaSource declined by name; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = code(result.generatedCSharp)
    assertTrue(" class MediaSource" !in cs, "expected no wrapper for MediaSource:\n$cs")
    val media = "global::Windows.Media.Core.MediaSource"
    val member = "public $media Cut($media source)"
    assertTrue(member in cs, "expected `Cut` on the COM wire:\n$cs")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * A module's own `kotlin-winrt` object, a subclass of the runtime's base or an `IWinRTObject`
   * implementer, has no projection to cross as: skipped by name, with no wrapper, and a member
   * taking one skips too rather than breaking the build.
   */
  @Test
  fun `a module's own kotlin-winrt object skips with WINRT_UNSUPPORTED_SHAPE`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtown

          import io.github.composefluent.winrt.runtime.ComObjectReference
          import io.github.composefluent.winrt.runtime.IWinRTObject
          import io.github.composefluent.winrt.runtime.WinRTObjectBase

          class Subclassed : WinRTObjectBase()

          class Implemented : IWinRTObject {
            override val nativeObject: ComObjectReference = ComObjectReference()
          }

          class Holder {
            fun take(value: Subclassed): Int = 0
            fun ping(): Int = 0
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    listOf("tier1.winrtown.Subclassed", "tier1.winrtown.Implemented").forEach { name ->
      assertTrue(
        result.kspWarnings.any { warning ->
          "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE]" in warning && "$name:" in warning
        },
        "expected $name skipped; kspWarnings=${result.kspWarnings}",
      )
    }
    assertTrue(
      result.kspWarnings.any { warning -> "[nuget:SKIPPED_" in warning && "Holder.take:" in warning },
      "expected `take` skipped by name; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = code(result.generatedCSharp)
    listOf(" class Subclassed", " class Implemented", " Take(").forEach { absent ->
      assertTrue(absent !in cs, "expected `$absent` absent:\n$cs")
    }
    assertTrue("public int Ping()" in cs, "expected the plain member to bind:\n$cs")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, CSWINRT_STUBS)
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }

  /**
   * Review of #632: the name table's fourth field marks a row the consumer's C# cannot name,
   * whatever its kind. A runtime class marked so skips with the same code an activation
   * interface does, so an enum, struct or delegate row can carry the mark too.
   */
  @Test
  fun `a runtime class the table marks hidden from C# skips with WINRT_HIDDEN_FROM_CSHARP`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrthidden

          import windows.foundation.Uri
          import windows.media.core.MediaSource

          class Hall {
            fun link(): Uri = error("none")
            fun source(): MediaSource = error("none")
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE, HIDDEN + ("windows.foundation.Uri" to "ACTIVATION")),
      ),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(
      result.kspWarnings.any { warning ->
        "[nuget:SKIPPED_WINRT_HIDDEN_FROM_CSHARP]" in warning &&
          "tier1.winrthidden.Hall.link:" in warning && "`windows.foundation.Uri`" in warning
      },
      "expected `link` skipped as hidden from C#; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = code(result.generatedCSharp)
    assertTrue(" Link(" !in cs, "expected no `Link`:\n$cs")
    assertTrue(" Source(" in cs, "expected the unmarked runtime class to cross:\n$cs")
  }

  /**
   * Review of #632: a type the pinned C# references do not make public (`ABSENT`) skips with the
   * hidden code, its reason in the warning, after every other refusal: `Uri`, which CsWinRT maps
   * to `System.Uri`, still binds, and `IClosable` keeps its own code.
   */
  @Test
  fun `a type the pinned C# references lack skips with its reason, after every other refusal`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtabsent

          import windows.foundation.IClosable
          import windows.foundation.Uri
          import windows.storage.provider.IStorageProviderUICommand

          class Desk {
            fun command(): IStorageProviderUICommand = error("none")
            fun commands(): List<IStorageProviderUICommand> = error("none")
            fun take(command: IStorageProviderUICommand) {}
            fun link(): Uri = error("none")
            fun closer(): IClosable = error("none")
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    fun skipped(member: String, code: String): String? = result.kspWarnings.firstOrNull { warning ->
      "[nuget:SKIPPED_$code]" in warning && "tier1.winrtabsent.Desk.$member:" in warning
    }
    val command: String? = skipped("command", "WINRT_HIDDEN_FROM_CSHARP")
    assertTrue(
      command != null && "not public in the pinned C# Windows SDK references" in command,
      "expected `command` skipped with the absent reason; kspWarnings=${result.kspWarnings}",
    )
    for (member in listOf("commands", "take")) {
      val skip: String? = skipped(member, "WINRT_HIDDEN_FROM_CSHARP")
      assertTrue(
        skip != null && "not public in the pinned C# Windows SDK references" in skip,
        "expected `$member` skipped with the absent reason; kspWarnings=${result.kspWarnings}",
      )
    }
    assertTrue(
      skipped("closer", "WINRT_UNSUPPORTED_SHAPE") != null,
      "expected `closer` to keep its code; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = code(result.generatedCSharp)
    assertTrue(" Link(" in cs, "expected the mapped `Uri` to still bind:\n$cs")
    assertTrue(" Command(" !in cs, "expected no `Command`:\n$cs")
  }

  /**
   * A runtime class the classifier reached only inside a member that skips (its parameter, beside
   * an API contract marker result) still arms `Any` with the WinRT probe and adoption, which call
   * `NugetWinRT`: the helper comes with them, or a Windows consumer fails with `CS0103` (found in
   * slice 6).
   */
  @Test
  fun `a runtime class reached only by a skipped member still compiles`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtreached

          import windows.foundation.FoundationContract
          import windows.media.core.MediaSource

          class Desk {
            fun title(): String = "Mylo"
            fun corner(source: MediaSource): FoundationContract = error("none")
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
      libraries = listOf(winrtStubs),
    )
    assertTrue(
      result.kspWarnings.any { warning ->
        "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE]" in warning && "Desk.corner:" in warning
      },
      "expected corner to skip; kspWarnings=${result.kspWarnings}",
    )
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  @Test
  fun `a type-parameterised WinRT interface skips with WINRT_UNSUPPORTED_SHAPE`() {
    assertSkipped(
      code = "WINRT_UNSUPPORTED_SHAPE",
      member = "playlist",
      csharp = "Playlist(",
      source = "fun playlist(): windows.foundation.collections.IObservableVector<Int> = " +
        "error(\"none\")",
    )
  }

  /**
   * A kind no slice carries (an API contract marker) still skips cleanly with a named diagnostic,
   * the build does not break, and nothing of the member reaches either side. A runtime class at a
   * `suspend`, collection or `Result` position binds since slice 5, an enum since slice 7 and a
   * struct since slice 8.
   */
  @Test
  fun `later-slice kinds skip cleanly and never break the build`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtlater

          import windows.foundation.FoundationContract
          import windows.foundation.Point
          import windows.media.core.MediaSource
          import windows.security.cryptography.certificates.ChainValidationResult

          class Projector {
            fun title(): String = "Oreo and Mylo"
            fun contract(): FoundationContract = error("none")
            fun corner(): Point = error("none")
            fun verdict(): ChainValidationResult = error("none")
            suspend fun openLater(): MediaSource = error("none")
            fun reels(): List<MediaSource> = emptyList()
            fun attempt(): Result<MediaSource> = error("none")
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )

    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    val cs: String = code(result.generatedCSharp)
    assertTrue("public string Title()" in cs, "expected the plain member to bind:\n$cs")
    // A contract marker, by its exact code (the slice 4 test gap).
    assertTrue(
      result.kspWarnings.any { warning ->
        "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE]" in warning && "Projector.contract" in warning
      },
      "expected SKIPPED_WINRT_UNSUPPORTED_SHAPE for contract; kspWarnings=${result.kspWarnings}",
    )
    assertTrue(" Contract(" !in cs, "expected contract absent:\n$cs")
    // Slice 5: a runtime class at a `suspend`, collection or `Result` position binds; slice 7: an
    // enum binds; slice 8: a struct binds.
    listOf("OpenLaterAsync(", "Reels(", "Attempt(", "Verdict(", "Corner(").forEach { head ->
      assertTrue(" $head" in cs, "expected `$head` to bind:\n$cs")
    }
  }

  /**
   * ADR-245 decision 1 / ADR-246 decision 1: without `nuget.winrtNames`, which the plugin passes
   * only to a module that resolves `kotlin-winrt`, the processor recognises no WinRT type. The
   * output for a module that merely has `@WindowsRuntimeType` classes on its classpath is then
   * byte-identical to the output for the same classes without the annotation.
   *
   * A guard, green before slice 4: it is what keeps every non-WinRT package's output unchanged.
   */
  @Test
  fun `without the option the output is byte-identical to an unannotated dependency`() {
    val annotated: Tier1Result = Tier1Harness.run(
      sources = mapOf("Fixture.kt" to clipSource),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    val plain: Tier1Result = Tier1Harness.run(
      sources = mapOf("Fixture.kt" to clipSource),
      libraries = listOf(plainStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )

    listOf("Interop.cs", "CNameExports.kt", "ForwardAbi.json", "NugetDiagnostics.json")
      .forEach { name ->
        assertEquals(
          plain.file(name),
          annotated.file(name),
          "expected $name byte-identical without nuget.winrtNames",
        )
      }
    listOf("NugetWinRT", "KNNUGETWINRT001", "ComUnboxers", "knnuget winrt").forEach { token ->
      assertTrue(token !in annotated.generatedCSharp, "expected no `$token` without the option")
    }
  }

  /**
   * Both halves compile: the Kotlin against the runtime stubs, the C# against [CSWINRT_STUBS] for
   * CsWinRT 2.x and for 3.0 (`CSWINRT3_0`), with warnings as errors.
   */
  @Test
  fun `the generated Kotlin and C# compile for both CsWinRT generations`() {
    assertTrue(clip.compiledClean, "expected the Kotlin to compile: ${clip.compileErrors}")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(clip, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * ADR-246 rule (a), the single-producer case, through the plugin's real gate: the `net10.0`
   * floor it leaves a consumer without the Windows projection has no WinRT name and compiles with
   * no CsWinRT at all, and both Windows branches still build. A member left outside a region that
   * calls a gated one, or a gated `[DllImport]` some ungated member still calls, fails here.
   */
  @Test
  fun `the marked output compiles on every gate branch and the floor drops every winrt region`() {
    val marked: Tier1Result = Tier1Harness.run(
      sources = mapOf("Fixture.kt" to clipSource),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    val floor: String = floorText(marked.generatedCSharp)
    listOf("Windows.Media.Core", "System.Uri", "NugetWinRT", "KNNUGETWINRT001").forEach { token ->
      assertTrue(token !in code(floor), "expected no `$token` on the floor:\n$floor")
    }
    assertTrue("public string Title" in floor, "expected the plain member to stay:\n$floor")
    gatedBranchBuilds(marked, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  private fun assertSkipped(code: String, member: String, csharp: String, source: String) {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtskip

          class Booth {
            fun title(): String = "Mylo"
            $source
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
      libraries = listOf(winrtStubs),
    )

    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    assertTrue(
      result.kspWarnings.any { warning -> code in warning && "Booth.$member" in warning },
      "expected $code naming Booth.$member; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = code(result.generatedCSharp)
    assertTrue(csharp !in cs, "expected `$csharp` absent from the C# declarations:\n$cs")
    assertTrue("booth_$member" !in result.generated, "expected no export for $member")
    assertTrue("public string Title()" in cs, "expected the rest of Booth to bind:\n$cs")
  }

  /** A generated file, with each run's own temp directory (in diagnostic locations) normalised. */
  private fun Tier1Result.file(name: String): String =
    generatedFiles.entries.single { entry -> entry.key.endsWith(name) }.value
      .replace(Regex("""nuget-tier1-\d+"""), "nuget-tier1-")

  /** The C# with every `///` line dropped: generated doc remarks name skipped types. */
  private fun code(cs: String): String =
    cs.lineSequence().filterNot { it.trimStart().startsWith("///") }.joinToString("\n")

  /** The text of the C# member that starts at [head], up to its closing brace at member depth. */
  private fun member(cs: String, head: String): String {
    val start: Int = Regex("""public [^\n(]*\b${Regex.escape(head)}""").find(cs)?.range?.first
      ?: -1
    assertTrue(start >= 0, "expected a public member `$head` in the C#:\n$cs")
    val end: Int = cs.indexOf("\n        }\n", start)
    return cs.substring(start, if (end > 0) end else cs.length)
  }

  /** The generated Kotlin export whose `@CName` ends in [suffix], up to the next export. */
  private fun export(kotlin: String, suffix: String): String {
    val start: Int = kotlin.indexOf("$suffix\")")
    assertTrue(start >= 0, "expected an export ending in `$suffix`:\n$kotlin")
    val end: Int = kotlin.indexOf("@CName(", start + 1)
    return kotlin.substring(start, if (end > 0) end else kotlin.length)
  }

  /** Whether the attribute block directly above the member at [head] marks it experimental. */
  private fun experimental(cs: String, head: String): Boolean {
    val start: Int = cs.indexOf(head)
    assertTrue(start >= 0, "expected `$head` in the C#:\n$cs")
    val above: List<String> = cs.substring(0, start).lines().dropLast(1).reversed()
      .takeWhile { line -> line.trimStart().startsWith("[") }
    return above.any { line ->
      "[global::System.Diagnostics.CodeAnalysis.Experimental(\"KNNUGETWINRT001\"" in line
    }
  }

  /** `global::` reads as a literal in a [Regex] built from a C# spelling. */
  private fun String.escapeGlobal(): String = replace(".", "\\.")

  internal companion object {
    /** Kotlin FQN, kind, WinRT name: what the plugin's `nugetExtractWinRTNames` writes. */
    val TABLE: List<Triple<String, String, String>> = listOf(
      Triple(
        "microsoft.ui.xaml.controls.Button",
        "RUNTIME_CLASS",
        "Microsoft.UI.Xaml.Controls.Button",
      ),
      Triple(
        "microsoft.ui.xaml.data.PropertyChangedEventArgs",
        "RUNTIME_CLASS",
        "Microsoft.UI.Xaml.Data.PropertyChangedEventArgs",
      ),
      Triple("windows.foundation.Uri", "RUNTIME_CLASS", "Windows.Foundation.Uri"),
      Triple(
        "windows.foundation.collections.IObservableVector",
        "INTERFACE",
        "Windows.Foundation.Collections.IObservableVector",
      ),
      Triple("windows.media.core.MediaSource", "RUNTIME_CLASS", "Windows.Media.Core.MediaSource"),
      Triple(
        "windows.security.cryptography.certificates.ChainValidationResult",
        "ENUM",
        "Windows.Security.Cryptography.Certificates.ChainValidationResult",
      ),
      Triple("windows.storage.FileAttributes", "ENUM", "Windows.Storage.FileAttributes"),
      Triple("microsoft.ui.xaml.Visibility", "ENUM", "Microsoft.UI.Xaml.Visibility"),
      // `windows.media.core.MediaSourceState` is annotated and missing here on purpose.
      Triple(
        "windows.storage.streams.InMemoryRandomAccessStream",
        "RUNTIME_CLASS",
        "Windows.Storage.Streams.InMemoryRandomAccessStream",
      ),
      Triple("windows.storage.streams.IBuffer", "INTERFACE", "Windows.Storage.Streams.IBuffer"),
      Triple(
        "windows.media.playback.IMediaPlaybackSource",
        "INTERFACE",
        "Windows.Media.Playback.IMediaPlaybackSource",
      ),
      Triple("windows.foundation.IClosable", "INTERFACE", "Windows.Foundation.IClosable"),
      Triple(
        "microsoft.ui.xaml.data.ICustomProperty",
        "INTERFACE",
        "Microsoft.UI.Xaml.Data.ICustomProperty",
      ),
      Triple(
        "windows.applicationmodel.IAppInfoStatics",
        "INTERFACE",
        "Windows.ApplicationModel.IAppInfoStatics",
      ),
      Triple(
        "windows.storage.provider.IStorageProviderUICommand",
        "INTERFACE",
        "Windows.Storage.Provider.IStorageProviderUICommand",
      ),
      // `windows.storage.streams.IInputStream` is annotated and missing here on purpose too.
      // `windows.media.core.MediaBinder` is annotated in the stubs and missing here on purpose.
      // `windows.foundation.Point` is missing as in the real table: structs have no TYPE_NAME.
    )

    /**
     * Review of #632: the rows the consumer's C# cannot name, by Kotlin FQN, to the reason token
     * the table's fourth field carries, as the real table marks them: `IAppInfoStatics` is internal
     * in CsWinRT for 26100, and the pinned C# references make no `IStorageProviderUICommand`, no
     * `Uri` (mapped to `System.Uri`) and no `IClosable` (mapped to `IDisposable`) public.
     */
    val HIDDEN: Map<String, String> = mapOf(
      "windows.applicationmodel.IAppInfoStatics" to "ACTIVATION",
      "windows.storage.provider.IStorageProviderUICommand" to "ABSENT",
      "windows.foundation.Uri" to "ABSENT",
      "windows.foundation.IClosable" to "ABSENT",
    )

    /** Writes [entries] in the `nuget.winrtNames` format the class KDoc describes, each row in
     *  [hidden] with its reason token. */
    fun nameTable(
      entries: List<Triple<String, String, String>>,
      hidden: Map<String, String> = HIDDEN,
    ): String {
      val file: File = Files.createTempFile("nuget-winrt-names-", ".tsv").toFile()
      file.deleteOnExit()
      val lines: List<String> = entries.sortedBy { it.first }
        .map { (kotlin, kind, winrt) ->
          "$kotlin\t$kind\t$winrt" + (hidden[kotlin]?.let { token -> "\t$token" } ?: "")
        }
      file.writeText((listOf("# knnuget-winrt-names 1") + lines).joinToString("\n") + "\n")
      return file.absolutePath
    }

    val clipSource: String =
      """
      package tier1.winrt

      import windows.foundation.Uri
      import windows.media.core.MediaSource
      import windows.storage.streams.InMemoryRandomAccessStream

      class Clip(val source: MediaSource) {
        val title: String get() = "Oreo"
        var cover: InMemoryRandomAccessStream
          get() = error("none")
          set(value) {}
        var understudy: MediaSource? = null
        var poster: Uri? = null
        val origin: Uri get() = error("none")
        fun preview(): MediaSource = source
        fun backupOrNull(): MediaSource? = understudy
        fun adopt(next: MediaSource): Boolean = next === source
        fun echo(next: MediaSource): MediaSource = next
        fun retarget(uri: Uri): String = ""
        fun rename(next: MediaSource, title: String): String = title
        fun pair(a: MediaSource, b: MediaSource): Boolean = a === b
        fun inspect(look: (MediaSource) -> Unit) { look(source) }
        fun fetch(make: () -> MediaSource): Boolean = make() === source
        fun supplier(): () -> MediaSource = { source }
        fun checker(): (MediaSource) -> Boolean = { it === source }
      }

      fun MediaSource.label(): String = "reel"
      """.trimIndent()

    /** Kotlin: the owned pointer of a runtime class object ([KotlinWinRTContract.DETACH]). */
    internal const val DETACH: String =
      "io.github.composefluent.winrt.runtime.ComWrappersSupport.detachCCWForObject"

    internal const val RUNTIME: String =
      """
      package io.github.composefluent.winrt.runtime

      @Retention(AnnotationRetention.RUNTIME)
      @Target(AnnotationTarget.CLASS)
      annotation class WindowsRuntimeType(val guidSignature: String = "")

      @JvmInline
      value class RawAddress(val value: Long)

      @JvmInline
      value class RawComPtr(val value: Long)

      open class ComObjectReference : AutoCloseable {
        val pointer: RawComPtr get() = RawComPtr(0L)
        val isDisposed: Boolean get() = false
        fun getRefPointer(): RawComPtr = RawComPtr(0L)
        override fun close() {}
      }

      class Guid(value: String)

      object IID {
        val IUnknown: Guid = Guid("00000000-0000-0000-C000-000000000046")
      }

      interface IWinRTObject {
        val nativeObject: ComObjectReference
      }

      open class IUnknownReference(
        pointer: RawComPtr = RawComPtr(0L),
        preventReleaseOnDispose: Boolean = false,
      ) : ComObjectReference()

      object PlatformAbi {
        fun toRawComPtr(pointer: RawAddress): RawComPtr = RawComPtr(pointer.value)
      }

      open class IInspectableReference : IUnknownReference()

      fun acquireBorrowedInspectableReference(pointer: RawAddress): IInspectableReference? = null

      fun acquireInterfaceReference(instance: ComObjectReference, iid: Guid): IUnknownReference =
        IUnknownReference()

      object WinRTPlatformApi {
        fun releaseRaw(unknown: RawAddress): UInt = 0u
      }

      abstract class WinRTObjectBase : IWinRTObject {
        override val nativeObject: ComObjectReference = ComObjectReference()
      }

      class WinRTTypeHandle

      object ComWrappersSupport {
        fun createRcwForOwnedComObject(pointer: RawAddress, tryUseCache: Boolean = true): Any? = null

        fun <T : Any> findObject(
          pointer: RawAddress,
          expectedType: kotlin.reflect.KClass<T>,
        ): T? = null

        fun detachCCWForObject(value: Any?, interfaceId: Guid? = null): RawAddress = RawAddress(0L)

        fun createCCWForObject(
          value: Any,
          interfaceId: Guid? = null,
          declaredReferenceArrayElementType: kotlin.reflect.KClass<*>? = null,
        ): ComObjectReference = ComObjectReference()
      }

      interface WinRTInt32EnumValue {
        val abiValue: Int
      }

      interface WinRTUInt32EnumValue {
        val abiValue: UInt
      }

      @JvmInline
      value class HResult(val value: Int)

      open class WinRTRuntimeException(
        message: String,
        val hResult: HResult? = null,
        cause: Throwable? = null,
      ) : RuntimeException(message, cause)

      class WinRTObjectDisposedException(
        message: String,
        hResult: HResult? = null,
      ) : WinRTRuntimeException(message, hResult)

      class NativeStructLayout(val sizeBytes: Long)

      interface NativeStructAdapter<T> {
        val layout: NativeStructLayout

        fun read(source: RawAddress): T

        fun write(value: T, destination: RawAddress)

        fun disposeAbi(source: RawAddress) {}
      }

      """

    /**
     * The projection classes, file name to source. [annotated] `false` drops every
     * `@WindowsRuntimeType` for the byte-identity guard's twin.
     */
    fun projections(annotated: Boolean): Map<String, String> {
      fun type(signature: String): String =
        if (annotated) "@WindowsRuntimeType(guidSignature = \"$signature\")" else ""

      fun runtimeClass(
        pkg: String,
        name: String,
        winrt: String,
        iid: String,
        implements: String = "",
        // A composable class, the only kind Kotlin declares `open` and C# leaves unsealed.
        composable: Boolean = false,
      ): String =
        """
        package $pkg

        import io.github.composefluent.winrt.runtime.IInspectableReference
        import io.github.composefluent.winrt.runtime.WinRTObjectBase
        import io.github.composefluent.winrt.runtime.WinRTTypeHandle
        import io.github.composefluent.winrt.runtime.WindowsRuntimeType

        ${type("rc($winrt;{$iid})")}
        ${if (composable) "open " else ""}class $name internal constructor() :
          WinRTObjectBase(), AutoCloseable$implements {
          val isOpen: Boolean get() = true

          override fun close() {}

          companion object Metadata {
            const val TYPE_NAME: String = "$winrt"

            val TYPE_HANDLE: WinRTTypeHandle = WinRTTypeHandle()

            fun wrap(instance: IInspectableReference): $name = $name()
          }
        }
        """.trimIndent()

      // A slice 6 interface as `kotlin-winrt` 0.1.0 projects one (`IBuffer` in the published
      // sources): the IID signature, and a companion with `TYPE_NAME`, `IID`, `TYPE_HANDLE` and
      // `wrap(IUnknownReference)`. [complete] false drops the last two, as `IClosable`'s does.
      fun projectedInterface(
        pkg: String,
        name: String,
        winrt: String,
        iid: String,
        members: String,
        complete: Boolean = true,
      ): String =
        """
        package $pkg

        import io.github.composefluent.winrt.runtime.Guid
        import io.github.composefluent.winrt.runtime.IUnknownReference
        import io.github.composefluent.winrt.runtime.WinRTTypeHandle
        import io.github.composefluent.winrt.runtime.WindowsRuntimeType

        ${type("{$iid}")}
        interface $name {
          $members

          companion object Metadata {
            const val TYPE_NAME: String = "$winrt"

            val IID: Guid = Guid("$iid")
            ${if (complete) "val TYPE_HANDLE: WinRTTypeHandle = WinRTTypeHandle()" else ""}
            ${
              if (complete) "fun wrap(instance: IUnknownReference): $name = error(\"stub\")"
              else ""
            }
          }
        }
        """.trimIndent()

      return mapOf(
        "MediaSource.kt" to runtimeClass(
          "windows.media.core", "MediaSource", "Windows.Media.Core.MediaSource",
          "2eb61048-655f-4c37-b813-b4e45dfa0abe",
          implements = ", windows.media.playback.IMediaPlaybackSource",
        ),
        "IMediaPlaybackSource.kt" to projectedInterface(
          "windows.media.playback", "IMediaPlaybackSource",
          "Windows.Media.Playback.IMediaPlaybackSource", "ef9dc2bc-9317-4696-b051-2bad643177b5",
          members = "",
        ),
        "IBuffer.kt" to projectedInterface(
          "windows.storage.streams", "IBuffer", "Windows.Storage.Streams.IBuffer",
          "905a0fe0-bc53-11df-8c49-001e4fc686da",
          members = "val capacity: UInt\n          var length: UInt",
        ),
        // A namesake of `IBuffer` in another namespace, named only by the End-thunk row's table.
        "DevicesIBuffer.kt" to projectedInterface(
          "windows.devices", "IBuffer", "Windows.Devices.IBuffer",
          "2a1e8c3b-5d47-4f60-9b1e-7c3a0d9e6f21",
          members = "val capacity: UInt",
        ),
        // Missing from [TABLE] on purpose: an interface's signature carries no name.
        "IInputStream.kt" to projectedInterface(
          "windows.storage.streams", "IInputStream", "Windows.Storage.Streams.IInputStream",
          "905a0fe2-bc53-11df-8c49-001e4fc686da",
          members = "fun ping(): Int",
        ),
        // Outside the Windows SDK projection, as `Button` is.
        "ICustomProperty.kt" to projectedInterface(
          "microsoft.ui.xaml.data", "ICustomProperty", "Microsoft.UI.Xaml.Data.ICustomProperty",
          "30da92c0-23e8-42a0-ae7c-734a0e5d2782",
          members = "val name: String",
        ),
        // Public in kotlin-winrt but an activation interface: `AppInfo.StaticInterfaces` names it,
        // and CsWinRT 2.x for 26100 and CsWinRT 3 make it internal.
        "IAppInfoStatics.kt" to projectedInterface(
          "windows.applicationmodel", "IAppInfoStatics", "Windows.ApplicationModel.IAppInfoStatics",
          "cf7f59b3-6a03-4ad8-9cbd-bca6ab1d5d9c",
          members = "fun ping(): Int",
        ),
        // In the 19041 Kotlin projection, absent from the 19041 C# reference.
        "IStorageProviderUICommand.kt" to projectedInterface(
          "windows.storage.provider", "IStorageProviderUICommand",
          "Windows.Storage.Provider.IStorageProviderUICommand",
          "0c3e4d3b-7f8a-4c2e-9b61-5d7e3a1f2c84",
          members = "val label: String",
        ),
        // As published: no `TYPE_HANDLE`, no `wrap`, and CsWinRT maps it to `IDisposable`.
        "IClosable.kt" to projectedInterface(
          "windows.foundation", "IClosable", "Windows.Foundation.IClosable",
          "30d5a829-7fa4-4026-83bb-d75bae4ea99e",
          members = "fun close()",
          complete = false,
        ),
        "MediaBinder.kt" to runtimeClass(
          "windows.media.core", "MediaBinder", "Windows.Media.Core.MediaBinder",
          "2b7e40eb-1f73-3b2c-8e41-a7e93ad7ae3a",
        ),
        "Uri.kt" to runtimeClass(
          "windows.foundation", "Uri", "Windows.Foundation.Uri",
          "9e365e57-48b2-4160-956f-c7385120bbfc",
        ),
        "InMemoryRandomAccessStream.kt" to runtimeClass(
          "windows.storage.streams", "InMemoryRandomAccessStream",
          "Windows.Storage.Streams.InMemoryRandomAccessStream",
          "905a0fe1-bc53-11df-8c49-001e4fc686da",
        ),
        "Button.kt" to runtimeClass(
          "microsoft.ui.xaml.controls", "Button", "Microsoft.UI.Xaml.Controls.Button",
          "216c183d-d07a-5aa5-b8a4-0300a2683e87",
          composable = true,
        ),
        // ADR-246 slice 10: a class CsWinRT maps to a .NET one, so no C# names it as projected.
        "PropertyChangedEventArgs.kt" to runtimeClass(
          "microsoft.ui.xaml.data", "PropertyChangedEventArgs",
          "Microsoft.UI.Xaml.Data.PropertyChangedEventArgs",
          "63d0c952-396b-54f4-af8c-ba8724a427bf",
        ),
        "IObservableVector.kt" to """
          package windows.foundation.collections

          import io.github.composefluent.winrt.runtime.WindowsRuntimeType

          ${type("{5917eb53-50b4-4a0d-b309-65862b3f1dbc}")}
          interface IObservableVector<T0> : MutableList<T0>
        """.trimIndent(),
        // Slice 8: structs as `kotlin-winrt` 0.1.0 projects them, named only in the signature.
        "Point.kt" to struct(
          "windows.foundation", "Point", "struct(Windows.Foundation.Point;f4;f4)",
          "x" to "Float", "y" to "Float", annotated = annotated,
        ),
        "SizeInt32.kt" to struct(
          "windows.graphics", "SizeInt32", "struct(Windows.Graphics.SizeInt32;i4;i4)",
          "width" to "Int", "height" to "Int", annotated = annotated,
        ),
        "MediaTimeRange.kt" to struct(
          "windows.media", "MediaTimeRange",
          "struct(Windows.Media.MediaTimeRange;struct(Windows.Foundation.TimeSpan;i8);" +
            "struct(Windows.Foundation.TimeSpan;i8))",
          "start" to "kotlin.time.Duration", "end" to "kotlin.time.Duration", annotated = annotated,
        ),
        // CsWinRT maps it to `System.Numerics.Vector3`.
        "Vector3.kt" to struct(
          "windows.foundation.numerics", "Vector3",
          "struct(Windows.Foundation.Numerics.Vector3;f4;f4;f4)",
          "x" to "Float", "y" to "Float", "z" to "Float", annotated = annotated,
        ),
        // `b1` fields, spiked byte-identical on both CsWinRT generations.
        "BandwidthStatistics.kt" to struct(
          "windows.networking.sockets", "BandwidthStatistics",
          "struct(Windows.Networking.Sockets.BandwidthStatistics;u8;u8;u8;u8;b1;b1)",
          "outbound" to "ULong", "inbound" to "ULong", "outboundInstability" to "ULong",
          "inboundInstability" to "ULong", "outboundPeaked" to "Boolean",
          "inboundPeaked" to "Boolean", annotated = annotated,
        ),
        // A package segment that is a Kotlin keyword, as the published `windows.media.import`.
        "PhotoImportProgress.kt" to struct(
          "windows.media.`import`", "PhotoImportProgress",
          "struct(Windows.Media.Import.PhotoImportProgress;u4;u4;u8;u8;f8)",
          "itemsImported" to "UInt", "totalItemsToImport" to "UInt", "bytesImported" to "ULong",
          "totalBytesToImport" to "ULong", "importProgress" to "Double", annotated = annotated,
        ),
        // Non-blittable: an `HSTRING` field, a nested `DateTime` C# widens to a `DateTimeOffset`,
        // and an `IReference<UInt64>` field.
        "SortEntry.kt" to struct(
          "windows.storage.search", "SortEntry", "struct(Windows.Storage.Search.SortEntry;string;b1)",
          "propertyName" to "String", "ascendingOrder" to "Boolean", annotated = annotated,
        ),
        "ProfileUsage.kt" to struct(
          "windows.networking.networkoperators", "ProfileUsage",
          "struct(Windows.Networking.NetworkOperators.ProfileUsage;u4;" +
            "struct(Windows.Foundation.DateTime;i8))",
          "usageInMegabytes" to "UInt", "lastSyncTime" to "Long", annotated = annotated,
        ),
        "HttpProgress.kt" to struct(
          "windows.web.http", "HttpProgress",
          "struct(Windows.Web.Http.HttpProgress;u8;" +
            "pinterface({61c17706-2d65-11e0-9ae8-d48564015472};u8))",
          "bytesSent" to "ULong", "totalBytesToSend" to "ULong?", annotated = annotated,
        ),
        // Outside the Windows SDK projection, as `Button` is.
        "Thickness.kt" to struct(
          "microsoft.ui.xaml", "Thickness", "struct(Microsoft.UI.Xaml.Thickness;f8;f8;f8;f8)",
          "left" to "Double", "top" to "Double", "right" to "Double", "bottom" to "Double",
          annotated = annotated,
        ),
        // An API contract marker: an empty signature and no `Metadata` adapter, as published.
        "FoundationContract.kt" to """
          package windows.foundation

          import io.github.composefluent.winrt.runtime.WindowsRuntimeType

          ${type("struct(Windows.Foundation.FoundationContract;)")}
          class FoundationContract
        """.trimIndent(),
        "ChainValidationResult.kt" to int32Enum(
          "windows.security.cryptography.certificates", "ChainValidationResult",
          "Windows.Security.Cryptography.Certificates.ChainValidationResult",
          "Success" to 0, "Untrusted" to 1, "Revoked" to 2, annotated = annotated,
        ),
        // A `u4` flags enum, as `kotlin-winrt` 0.1.0 projects `Windows.Storage.FileAttributes`.
        "FileAttributes.kt" to """
          package windows.storage

          import io.github.composefluent.winrt.runtime.WinRTUInt32EnumValue
          import io.github.composefluent.winrt.runtime.WindowsRuntimeType

          @JvmInline
          ${type("enum(Windows.Storage.FileAttributes;u4)")}
          value class FileAttributes(override val abiValue: UInt) : WinRTUInt32EnumValue {
            infix fun or(other: FileAttributes): FileAttributes =
              FileAttributes(abiValue or other.abiValue)

            companion object Metadata {
              const val TYPE_NAME: String = "Windows.Storage.FileAttributes"

              val Normal: FileAttributes = FileAttributes(0u)
              val ReadOnly: FileAttributes = FileAttributes(1u)
              val Archive: FileAttributes = FileAttributes(32u)
            }
          }
        """.trimIndent(),
        // Missing from [TABLE] on purpose.
        "MediaSourceState.kt" to int32Enum(
          "windows.media.core", "MediaSourceState", "Windows.Media.Core.MediaSourceState",
          "Initial" to 0, "Opening" to 1, annotated = annotated,
        ),
        // Outside the Windows SDK projection, as `Button` is.
        "Visibility.kt" to int32Enum(
          "microsoft.ui.xaml", "Visibility", "Microsoft.UI.Xaml.Visibility",
          "Visible" to 0, "Collapsed" to 1, annotated = annotated,
        ),
      )
    }

    /**
     * A struct as `kotlin-winrt` 0.1.0 projects `SizeInt32`: a plain class whose fields are its
     * constructor's, value equality, and a `Metadata` companion that reads and writes the ABI bytes.
     */
    private fun struct(
      pkg: String,
      name: String,
      signature: String,
      vararg fields: Pair<String, String>,
      annotated: Boolean = true,
    ): String {
      fun zero(type: String): String = when (type) {
        "Int", "Long" -> "0"
        "UInt", "ULong" -> "0u"
        "Float" -> "0f"
        "Double" -> "0.0"
        "Boolean" -> "false"
        "String" -> "\"\""
        "kotlin.time.Duration" -> "kotlin.time.Duration.ZERO"
        else -> "null"
      }
      val parameters: String = fields.joinToString(", ") { (field, type) -> "val $field: $type" }
      val equal: String = fields.joinToString(" && ") { (field, _) -> "$field == other.$field" }
      return """
        package $pkg

        import io.github.composefluent.winrt.runtime.NativeStructAdapter
        import io.github.composefluent.winrt.runtime.NativeStructLayout
        import io.github.composefluent.winrt.runtime.RawAddress
        import io.github.composefluent.winrt.runtime.WindowsRuntimeType

        ${if (annotated) "@WindowsRuntimeType(guidSignature = \"$signature\")" else ""}
        class $name($parameters) {
          override fun equals(other: Any?): Boolean = other is $name && $equal

          override fun hashCode(): Int = ${fields.first().first}.hashCode()

          companion object Metadata : NativeStructAdapter<$name> {
            override val layout: NativeStructLayout = NativeStructLayout(8)

            override fun read(source: RawAddress): $name =
              $name(${fields.joinToString(", ") { (_, type) -> zero(type) }})

            override fun write(value: $name, destination: RawAddress) {}
          }
        }
      """.trimIndent()
    }

    /** An `i4` enum as `kotlin-winrt` 0.1.0 projects `ChainValidationResult`, entries included. */
    private fun int32Enum(
      pkg: String,
      name: String,
      winrt: String,
      vararg entries: Pair<String, Int>,
      annotated: Boolean = true,
    ): String {
      val annotation: String =
        if (annotated) "@WindowsRuntimeType(guidSignature = \"enum($winrt;i4)\")" else ""
      val members: String = entries
        .joinToString("\n          ") { (entry, value) -> "val $entry: $name = $name($value)" }
      return """
      package $pkg

      import io.github.composefluent.winrt.runtime.WinRTInt32EnumValue
      import io.github.composefluent.winrt.runtime.WindowsRuntimeType

      @JvmInline
      $annotation
      value class $name(override val abiValue: Int) : WinRTInt32EnumValue {
        companion object Metadata {
          const val TYPE_NAME: String = "$winrt"

          $members
        }
      }
      """.trimIndent()
    }

    /**
     * The C# half of the stubs: the projected classes and the two CsWinRT marshalling entry points
     * `NugetWinRT` calls, at the signatures ADR-245 verified (2.x `WinRT.MarshalInspectable<T>`,
     * 3.0 `WindowsRuntime.InteropServices.WindowsRuntimeMarshal`), so Tier 1 compiles the
     * generated C# for both generations on any OS.
     */
    val CSWINRT_STUBS: String =
      """
      namespace Windows.Media.Playback { public interface IMediaPlaybackSource { } }
      namespace Windows.Media.Core
      {
          public sealed class MediaSource : global::Windows.Media.Playback.IMediaPlaybackSource { }
      }
      namespace Windows.Storage.Streams
      {
          public sealed class InMemoryRandomAccessStream { }

          public interface IBuffer
          {
              uint Capacity { get; }
              uint Length { get; set; }
          }
      }
      namespace Windows.Security.Cryptography.Certificates
      {
          public enum ChainValidationResult { Success = 0, Untrusted = 1, Revoked = 2 }
      }
      namespace Windows.Storage
      {
          [System.Flags]
          public enum FileAttributes : uint { Normal = 0, ReadOnly = 1, Archive = 32 }
      }
      namespace Windows.Foundation { public struct Point { public float _x; public float _y; } }
      namespace Windows.Graphics { public struct SizeInt32 { public int Width; public int Height; } }
      namespace Windows.Media
      {
          public struct MediaTimeRange { public System.TimeSpan Start; public System.TimeSpan End; }
      }
      namespace Windows.Media.Import
      {
          public struct PhotoImportProgress
          {
              public uint ItemsImported;
              public uint TotalItemsToImport;
              public ulong BytesImported;
              public ulong TotalBytesToImport;
              public double ImportProgress;
          }
      }
      namespace Windows.Networking.Sockets
      {
          public struct BandwidthStatistics
          {
              public ulong OutboundBitsPerSecond;
              public ulong InboundBitsPerSecond;
              public ulong OutboundBitsPerSecondInstability;
              public ulong InboundBitsPerSecondInstability;
              public bool OutboundBandwidthPeaked;
              public bool InboundBandwidthPeaked;
          }
      }
      namespace WinRT
      {
          public interface IWinRTObject { }

          public static class MarshalInspectable<T>
          {
              public static System.IntPtr FromManaged(T o, bool unwrapObject = true) => default;
              public static T FromAbi(System.IntPtr ptr) => default!;
          }

          public static class ExceptionHelpers
          {
              public static System.Exception GetExceptionForHR(int hr) => new System.Exception();
          }
      }
      namespace WindowsRuntime.InteropServices.Marshalling
      {
          public static class RestrictedErrorInfoExceptionMarshaller
          {
              public static System.Exception? ConvertToManaged(int value) => null;
          }
      }
      namespace WindowsRuntime { public abstract class WindowsRuntimeObject { } }
      namespace WindowsRuntime.InteropServices
      {
          public static unsafe class WindowsRuntimeMarshal
          {
              public static void* ConvertToUnmanaged(object? value) => null;
              public static object? ConvertToManaged(void* value) => null;
          }
      }
      """.trimIndent()

    val winrtStubs: File by lazy {
      Tier1DependencyLibrary.compile(
        mapOf("Runtime.kt" to RUNTIME) + projections(annotated = true),
      )
    }

    val plainStubs: File by lazy {
      Tier1DependencyLibrary.compile(
        mapOf("Runtime.kt" to RUNTIME) + projections(annotated = false),
      )
    }

    /** One run of [clipSource] with the table, shared by every positive cell. */
    val clip: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Fixture.kt" to clipSource),
        processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }
  }
}

/** The gate symbol the single-producer staging row compiles against (Windows 10 build 19041). */
internal val WINRT_GATE: String = winrtGateSymbol(19041)

/**
 * ADR-246 rule (a) through the real gate: [result]'s marked `Interop.cs` rewritten by the plugin's
 * own `interopMarkers` / `gatedGroups` / `rewriteMarkers`, as the single-producer staging row
 * ships it, then built on each branch. The Windows branch builds with [stubs] for both CsWinRT
 * generations; the `net10.0` floor builds with [floor] only, no projection. Each builds its XML
 * documentation as `nugetCompileInterop` does, so a cref to a gated type is CS1574.
 *
 * @return each branch's name to its build, so a failure names the branch.
 */
internal fun gatedBranchBuilds(
  result: Tier1Result,
  stubs: String,
  floor: String = "",
): Map<String, Tier1CSharpBuild> {
  val cs: String = result.generatedCSharp
  val interop: String = result.generatedFiles.keys.single { it.endsWith("Interop.cs") }
  val markers: InteropMarkers = interopMarkers(cs)
  val groups: List<List<InteropRegion>> = gatedGroups(cs, markers, null)
  val gated: String = rewriteMarkers(cs, markers, groups, WINRT_GATE)
  val view: Tier1Result = result.copy(generatedFiles = result.generatedFiles + (interop to gated))
  return mapOf(
    "windows" to Tier1CSharpCompile.compile(view, stubs, WINRT_GATE, documentationFile = true),
    "windows CsWinRT 3" to Tier1CSharpCompile.compile(view, stubs, "$WINRT_GATE;CSWINRT3_0", documentationFile = true),
    "net10.0" to Tier1CSharpCompile.compile(view, floor, "", documentationFile = true),
  )
}

/** What the real gate leaves a consumer without the Windows projection: every gated group dropped. */
internal fun floorText(cs: String): String {
  val markers: InteropMarkers = interopMarkers(cs)
  return rewriteMarkers(cs, markers, gatedGroups(cs, markers, null), gate = null)
}
