package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.ForwardPackageProducer
import io.github.xxfast.kotlin.native.nuget.stageForwardInterop
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 slice 5: a `kotlin-winrt` runtime class (the COM wire) and a bound C# interface (the
 * GCHandle wire, ADR-088) at the async, collection, `Result` and `Any` positions, plus the
 * interface members and lambdas that carry them. One fixture, [shapes], runs on both wires and on
 * a plain Kotlin class as the control: every member binds on every wire, and each wire's C#
 * compiles, the COM wire's for CsWinRT 2.x, CsWinRT 3.0 and the `net10.0` floor view.
 */
class Tier1WinRTAsyncCollectionTest {

  /** Every member binds on the COM wire: no member of the fixture skips. */
  @Test
  fun `every async and collection shape binds on the COM wire`() {
    assertBinds(com, "tier1.winrtasync.")
    val cs: String = plain(com.generatedCSharp)
    heads(MEDIA, "global::System.Uri").forEach { head ->
      assertTrue(head in cs, "expected `$head` in the C#:\n$cs")
    }
  }

  /**
   * The COM wire's C# compiles for both CsWinRT generations, staged as the single Windows producer
   * (ADR-246 rule (a)) and read with the gate defined, as a `-windows` consumer reads it.
   */
  @Test
  fun `the COM wire compiles for CsWinRT 2 and 3`() {
    listOf(GATE, "$GATE;CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(com), CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * ADR-246 floor view: with every `winrt` region dropped the C# names no WinRT type and still
   * compiles, and the shared helpers a non-WinRT member needs (`FromHandle`, `Wrap`, `ReadAny`,
   * the collection writers) survive it. A collection row over a WinRT element used to gate the
   * whole helper field, so the floor view lost `FromHandle` and failed with `CS0103`.
   */
  @Test
  fun `the floor view drops every WinRT member and keeps the shared helpers`() {
    val floor: String = floorText(com.generatedCSharp)
    assertTrue("Windows.Media" !in floor, "expected no WinRT spelling in the floor view:\n$floor")
    listOf(
      "public static T FromHandle<T>(",
      "internal static IntPtr Wrap<T>(",
      "internal static object? ReadAny(",
      "CollectionWriters",
    ).forEach { kept -> assertTrue(kept in floor, "expected `$kept` in the floor view:\n$floor") }
    // The staged file read without the gate, as a `net10.0` consumer reads it.
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(com), "")
    assertTrue(build.succeeded, "expected the floor view to compile: ${build.log}")
  }

  /**
   * ADR-245 slice 6: a WinRT interface (`IBuffer`, mixed with `IMediaPlaybackSource`) at every
   * async, collection, `Result` and `Any` shape, on the runtime class's COM wire: each binds, its
   * C# compiles for both CsWinRT generations and the floor, and the `Any`-in adoption registers
   * the interface projection as it does a runtime class.
   */
  @Test
  fun `every async and collection shape binds for a WinRT interface`() {
    assertBinds(iface, "tier1.winrtifaceasync.")
    val cs: String = plain(iface.generatedCSharp)
    heads(BUFFER, PLAYBACK).forEach { head ->
      assertTrue(head in cs, "expected `$head` in the C#:\n$cs")
    }
    assertTrue("NugetWinRT.Adopt<$BUFFER>(" !in cs, "expected no typed interface adoption:\n$cs")
    listOf(GATE, "$GATE;CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild =
        Tier1CSharpCompile.compile(staged(iface), CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
    val floor: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(iface), "")
    assertTrue(floor.succeeded, "expected the floor view to compile: ${floor.log}")
    val kotlin: String = iface.generated
    listOf(
      "windows.storage.streams.IBuffer.TYPE_HANDLE",
      "windows.media.playback.IMediaPlaybackSource.TYPE_HANDLE",
      "ComWrappersSupport.createCCWForObject(",
      "ComWrappersSupport.findObject(",
    ).forEach { expected -> assertTrue(expected in kotlin, "expected `$expected`:\n$kotlin") }
  }

  /** Every member binds on the GCHandle wire too, and its C# compiles. */
  @Test
  fun `every async and collection shape binds on the GCHandle wire`() {
    assertBinds(bound, "tier1.boundasync.")
    val cs: String = plain(bound.generatedCSharp)
    heads(FEEDABLE, "$FEEDABLE?").forEach { head ->
      assertTrue(head in cs, "expected `$head` in the C#:\n$cs")
    }
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(bound, CONSUMER_FEEDABLE)
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }

  /**
   * ADR-245 decision 5, `Any` out: a per-module probe export answers the WinRT object's owned
   * pointer, and gated `ReadAny` asks it after the `null` check and before the box-kind switch, so
   * a WinRT object at `Any` reaches C# as its projected class, not a `KotlinObject`. The Kotlin
   * handle is disposed only on a hit.
   */
  @Test
  fun `Any out probes for a WinRT object before the box-kind switch`() {
    val kotlin: String = com.generated
    assertTrue("_winrt_try_unbox\")" in kotlin, "expected the probe export:\n$kotlin")
    assertTrue("IWinRTObject" in kotlin, "expected the probe to test IWinRTObject:\n$kotlin")
    val readAny: String = section(com.generatedCSharp, "internal static object? ReadAny(")
    val probe: Int = readAny.indexOf("Native_winrt_try_unbox(handle)")
    val kind: Int = readAny.indexOf("Native_box_kind(handle)")
    assertTrue(probe in 0 until kind, "expected the probe before the box-kind switch:\n$readAny")
    val region: Int = readAny.lastIndexOf("#region knnuget winrt", probe)
    assertTrue(region >= 0, "expected the probe inside a winrt region:\n$readAny")
    val hit: String = readAny.substring(probe, kind)
    listOf("Native_dispose(handle)", "NugetWinRT.AdoptObject<object>(").forEach { expected ->
      assertTrue(expected in hit, "expected `$expected` on the hit:\n$hit")
    }
  }

  /**
   * A suspend lambda's Begin thunk frees an unread payload on a ctx miss (ADR-161 part C), as a
   * per-call delegate's thunk does: an owned COM pointer by `Marshal.Release`, never
   * `NugetMarshal.Dispose` (a `StableRef` dispose).
   */
  @Test
  fun `a suspend lambda's Begin thunk releases a COM payload on a ctx miss`() {
    val begin: String =
      section(com.generatedCSharp, "internal static IntPtr NugetAsyncComBeginThunk(")
    val miss: String = begin.substringAfter("if (target is null)").substringBefore("throw new")
    assertTrue(
      "if (a0 != IntPtr.Zero) global::System.Runtime.InteropServices.Marshal.Release(a0);" in miss,
      "expected the COM payload released on a miss:\n$begin",
    )
    assertTrue("NugetMarshal.Dispose(a0)" !in miss, "expected no StableRef dispose:\n$begin")
  }

  /**
   * ADR-245 decision 5, `Any` in: a gated `WrapAnyReference` arm matches each mapped class
   * first, then a CsWinRT object (2.x `WinRT.IWinRTObject`, 3.0
   * `WindowsRuntime.WindowsRuntimeObject`), after the `Boxers` arm and before the .NET
   * collection arms, and gives it to an adopting export that registers the reached types first.
   */
  @Test
  fun `Any in adopts a WinRT object after the boxers and before the collections`() {
    val wrap: String = section(com.generatedCSharp, "private static IntPtr WrapAnyReference(")
    val boxers: Int = wrap.indexOf("Boxers.TryGetValue")
    val uri: Int = wrap.indexOf("is global::System.Uri")
    val v3: Int = wrap.indexOf("is global::WindowsRuntime.WindowsRuntimeObject")
    val v2: Int = wrap.indexOf("is global::WinRT.IWinRTObject")
    val dictionary: Int = wrap.indexOf("IDictionary")
    assertTrue(boxers in 0 until uri, "expected the Uri arm after the boxers:\n$wrap")
    assertTrue(uri < v3 && uri < v2, "expected the mapped class first:\n$wrap")
    assertTrue(v3 in 0 until dictionary && v2 in 0 until dictionary, "expected both tests:\n$wrap")
    assertTrue("#if CSWINRT3_0" in wrap, "expected the generation switch:\n$wrap")
    assertTrue("Native_winrt_adopt_any(" in wrap, "expected the adopting export call:\n$wrap")
    val kotlin: String = com.generated
    listOf(
      "_winrt_adopt_any\")",
      "createRcwForOwnedComObject(",
      "MediaSource.TYPE_HANDLE",
      "Uri.TYPE_HANDLE",
    ).forEach { expected -> assertTrue(expected in kotlin, "expected `$expected`:\n$kotlin") }
  }

  /** A module without `kotlin-winrt` gets none of the WinRT `Any` machinery. */
  @Test
  fun `a module without kotlin-winrt has no WinRT Any arm`() {
    listOf(control.generatedCSharp, control.generated, bound.generatedCSharp).forEach { text ->
      listOf("winrt_try_unbox", "winrt_adopt_any", "WindowsRuntimeObject").forEach { absent ->
        assertTrue(absent !in text, "expected no `$absent`:\n$text")
      }
    }
  }

  /**
   * The shapes past the slice's list (a list nested two levels, a nullable map key or set
   * element, a value class over the type in a list, a `Flow` of lists or maps, a
   * `MutableSharedFlow`, a stored listener pair) never break the build: each binds and compiles,
   * or skips with a named code, on both wires.
   */
  @Test
  fun `awkward shapes bind or skip by name on both wires`() {
    val runs: List<Pair<Tier1Result, String>> = listOf(
      awkwardCom to "tier1.winrtodd.",
      awkwardBound to "tier1.boundodd.",
      awkwardIface to "tier1.winrtifaceodd.",
    )
    runs.forEach { (run, pkg) ->
      assertTrue(run.kspErrors.isEmpty(), "expected no error in $pkg; kspErrors=${run.kspErrors}")
      assertTrue(run.compiledClean, "expected the Kotlin to compile: ${run.compileErrors}")
      // Only the nullable map key skips, and it names the reason: a .NET dictionary has no null
      // key. Everything else binds.
      val skipped: List<String> = run.kspWarnings.filter { warning -> "Skipping" in warning }
      val expected: Map<String, String> = mapOf(
        "${pkg}Odd.keysMaybe:" to "SKIPPED_UNSUPPORTED_RETURN",
        "${pkg}Odd.keysMaybeIn:" to "SKIPPED_UNSUPPORTED_INPUT",
      )
      assertTrue(skipped.size == expected.size, "expected only the null keys to skip: $skipped")
      expected.forEach { (declaration, kind) ->
        assertTrue(
          skipped.any { warning ->
            "[nuget:$kind] Skipping $declaration" in warning && "cannot hold a null key" in warning
          },
          "expected $kind for $declaration: $skipped",
        )
      }
    }
    listOf(awkwardCom, awkwardIface).forEach { run ->
      listOf(GATE, "$GATE;CSWINRT3_0").forEach { defines ->
        val build: Tier1CSharpBuild =
          Tier1CSharpCompile.compile(staged(run), CSWINRT_STUBS, defines)
        assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
      }
      val floor: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(run), "")
      assertTrue(floor.succeeded, "expected the floor view to compile: ${floor.log}")
    }
    val bound: Tier1CSharpBuild = Tier1CSharpCompile.compile(awkwardBound, CONSUMER_FEEDABLE)
    assertTrue(bound.succeeded, "expected the C# to compile: ${bound.log}")
  }

  /**
   * A bound interface with no mint bridge (`implementable = false`) cannot go out erased, so
   * every slice-5 shape over it skips by name, and nothing it skips breaks the build.
   */
  @Test
  fun `an unimplementable bound interface skips every erased shape by name`() {
    val run: Tier1Result = unimplementable
    assertTrue(run.kspErrors.isEmpty(), "expected no error; kspErrors=${run.kspErrors}")
    assertTrue(run.compiledClean, "expected the Kotlin to compile: ${run.compileErrors}")
    val skipped: List<String> = run.kspWarnings.filter { warning -> "[nuget:SKIPPED_" in warning }
    // The implementable twin binds every member, so the missing mint bridge is the one cause:
    // every skip names it, the generic input, return and property codes included.
    val named = "[nuget:SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE]"
    val loader = "[nuget:SKIPPED_UNIMPLEMENTABLE_INTERFACE] Skipping tier1.boundnomint.Loader:"
    val unnamed: List<String> =
      skipped.filterNot { warning -> named in warning || loader in warning }
    assertTrue(unnamed.isEmpty(), "expected every skip to name the missing mint: $unnamed")
    listOf(
      "fetch", "stream", "playlist", "queue", "keyed", "attempt", "playlistProp", "indexProp",
      "drain", "relay", "feed", "feedMaybe", "awaitMaybe", "register", "inspectAll", "gather",
      "inspectIndex", "playlistLater", "queueLater", "playlistFlow", "watchAll", "attemptLater",
      "suppliers", "awaitAll", "onEach",
    ).forEach { member ->
      assertTrue(
        skipped.any { warning -> named in warning && "Studio.$member:" in warning },
        "expected Studio.$member to skip by name: $skipped",
      )
    }
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(run, CONSUMER_FEEDABLE)
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }

  /** The control (a plain Kotlin class) binds the same shapes, bar the `Flow` sources. */
  @Test
  fun `the control binds every shape but a Flow source of a class`() {
    val skipped: List<String> = control.kspWarnings.filter { "[nuget:SKIPPED_" in it }
    listOf("drain", "relay", "feed", "feedMaybe").forEach { member ->
      assertTrue(
        skipped.any { warning -> "Studio.$member:" in warning },
        "expected Studio.$member to skip for a Kotlin class: $skipped",
      )
    }
    assertTrue(skipped.size == 4, "expected only the four Flow sources to skip: $skipped")
  }

  private fun assertBinds(result: Tier1Result, pkg: String) {
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    val skipped: List<String> = result.kspWarnings.filter { warning ->
      "[nuget:SKIPPED_" in warning
    }
    assertTrue(skipped.isEmpty(), "expected every member of $pkg to bind; skipped=$skipped")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
  }

  /** The text from [head] to the end of its member, at member depth. */
  private fun section(cs: String, head: String): String {
    val start: Int = cs.indexOf(head)
    assertTrue(start >= 0, "expected `$head` in the C#:\n$cs")
    return cs.substring(start, cs.indexOf("\n        }\n", start))
  }

  /** Public member heads per shape, [type] the element's C# spelling, [other] the mixed one. */
  private fun heads(type: String, other: String): List<String> = listOf(
    "public Task<$type> FetchAsync(",
    "public Task<$type?> FetchMaybeAsync(",
    "public Task<bool> PlayAsync($type source,",
    "public Task<bool> PlayMaybeAsync($type? source,",
    "public Task<$type> EchoAsync($type source,",
    "public KotlinFlow<$type> Stream()",
    "public KotlinFlow<$type?> StreamMaybe()",
    "public KotlinStateFlow<$type?> Reels",
    "public KotlinFlow<$type> Live",
    "public KotlinSharedFlow<$type> Shared",
    "public KotlinMutableStateFlow<$type?> Mutable",
    "public KotlinStateFlow<$type?> State()",
    "public Task<int> DrainAsync(IAsyncEnumerable<$type> sources,",
    "public KotlinFlow<$type> Relay(IAsyncEnumerable<$type> sources)",
    "public int Feed(IAsyncEnumerable<$type> sources)",
    "public int FeedMaybe(IAsyncEnumerable<$type?> sources)",
    "public IReadOnlyList<$type> Playlist()",
    "public IReadOnlyList<$type?> PlaylistMaybe()",
    "public IReadOnlyList<$type>? PlaylistOrNull()",
    "public int Queue(IReadOnlyList<$type> sources)",
    "public int QueueMaybe(IReadOnlyList<$type?> sources)",
    "public IReadOnlySet<$type> Library()",
    "public int Shelve(IReadOnlySet<$type> sources)",
    "public IReadOnlyDictionary<string, $type> Index()",
    "public IReadOnlyDictionary<$type, string> Keyed()",
    "public int Catalog(IReadOnlyDictionary<string, $type> index)",
    "public int CatalogKeys(IReadOnlyDictionary<$type, string> index)",
    "public IReadOnlyList<IReadOnlyList<$type>> Nested()",
    "public int NestIn(IReadOnlyList<IReadOnlyList<$type>> nested)",
    "public IReadOnlyList<$other> Mixed()",
    "public $type Attempt()",
    "public bool TryAttempt(",
    "public $type? AttemptMaybe()",
    "public IReadOnlyList<$type> AttemptAll()",
    "public object Anything()",
    "public object? AnythingMaybe()",
    "public bool Accept(object value)",
    "public bool AcceptMaybe(object? value)",
    "public IReadOnlyList<$type> PlaylistProp",
    "public IReadOnlyDictionary<string, $type> IndexProp",
    "public Task<bool> AwaitAsync(Func<CancellationToken, Task<$type>> make,",
    "public Task<bool> AwaitMaybeAsync(Func<CancellationToken, Task<$type?>> make,",
    "public void Register(Func<$type, CancellationToken, Task> handler)",
    "public void InspectAll(Action<IReadOnlyList<$type>> look)",
    "public int Gather(Func<IReadOnlyList<$type>> make)",
    "public void InspectIndex(Action<IReadOnlyDictionary<string, $type>> look)",
    "public Task<IReadOnlyList<$type>> PlaylistLaterAsync(",
    "public Task<int> QueueLaterAsync(IReadOnlyList<$type> sources,",
    "public KotlinFlow<IReadOnlyList<$type>> PlaylistFlow()",
    "public KotlinFlow<int> WatchAll(IReadOnlyList<$type> sources)",
    "public Task<$type> AttemptLaterAsync(",
    "public Func<IReadOnlyList<$type>> Suppliers()",
    "public Task<int> AwaitAllAsync(Func<CancellationToken, Task<IReadOnlyList<$type>>> make,",
    "public int OnEach(Func<$type, CancellationToken, Task> look)",
    "public static Task<$type> FetchStaticAsync(",
    "public static IReadOnlyList<$type> PlaylistStatic()",
    "public static IReadOnlyList<$type> Shelf",
    "Task<$type> LoadAsync(CancellationToken",
    "Task<$type?> LoadMaybeAsync(",
    "Task<int> TakeAsync($type source,",
    "KotlinFlow<$type> Watch()",
    "KotlinFlow<$type?> Queue",
    "IReadOnlyList<$type> All()",
    "int Put(IReadOnlyList<$type> sources)",
    "public Task<$type> LoadAsync(ILoader loader,",
    "public static Task<$type> OpenSourceAsync(",
    "public static IReadOnlyList<$type> PlaylistTop()",
    "public static KotlinFlow<$type> StreamTop()",
    "public static IReadOnlyList<$type> ShelfTop",
    "public IReadOnlyList<$type> Cover",
    "public static KotlinFlow<$type> StreamExt(this Studio receiver)",
    "public static Task<$type> FetchExtAsync(this Studio receiver,",
  )

  internal companion object {
    /** The ADR-246 gate symbol a `-windows` consumer defines. */
    const val GATE: String = "WINDOWS10_0_19041_0_OR_GREATER"

    /**
     * [result] with its `Interop.cs` staged as the single Windows producer (ADR-246 rule (a)):
     * every `winrt` region under the gate, every `else` arm its `#else`.
     */
    fun staged(result: Tier1Result): Tier1Result {
      val dir: File = Files.createTempDirectory("winrt-staged").toFile()
      val interop: String = result.generatedFiles.keys.single { it.endsWith("Interop.cs") }
      File(dir, "Interop.cs").writeText(result.generatedCSharp)
      val abi: String = result.generatedFiles.entries
        .first { it.key.endsWith("ForwardAbi.json") }.value
      File(dir, "ForwardAbi.json").writeText(abi)
      val text: String = stageForwardInterop(
        listOf(ForwardPackageProducer("win-x64", dir)),
        superset = true,
        gateBuild = 19041,
      ).text
      return result.copy(generatedFiles = result.generatedFiles + (interop to text))
    }

    const val MEDIA: String = "global::Windows.Media.Core.MediaSource"
    const val BUFFER: String = "global::Windows.Storage.Streams.IBuffer"
    const val PLAYBACK: String = "global::Windows.Media.Playback.IMediaPlaybackSource"
    const val FEEDABLE: String = "global::Test.Menagerie.IFeedable"
    const val CONSUMER_FEEDABLE: String =
      "namespace Test.Menagerie { public interface IFeedable { string Describe(); } }"

    /** [cs] without doc comments and with the BCL namespaces a head would otherwise repeat. */
    fun plain(cs: String): String = cs.lineSequence()
      .filterNot { line -> line.trimStart().startsWith("///") }
      .joinToString("\n")
      .replace("global::System.Collections.Generic.", "")
      .replace("global::System.Threading.Tasks.", "")
      .replace("global::System.Threading.", "")
      .replace("global::System.Func<", "Func<")
      .replace("global::System.Action<", "Action<")
      .replace("global::Interop.", "")

    /**
     * Every shape, over [type] (and [other] for a list mixing a second one): `suspend`,
     * `Flow`/`StateFlow`/`SharedFlow`, `Flow` sources, `List`/`Set`/`Map` both ways and nested,
     * `Result`, `Any`, collection properties, `suspend` lambdas and collection lambdas, at a
     * class, a companion, an object, a value class, an interface, top level and an extension.
     */
    fun shapes(type: String, other: String, imports: String, pkg: String): String = """
      package $pkg

      $imports
      import kotlinx.coroutines.flow.*

      class Studio {
        suspend fun fetch(): $type = error("none")
        suspend fun fetchMaybe(): $type? = null
        suspend fun play(source: $type): Boolean = true
        suspend fun playMaybe(source: $type?): Boolean = true
        suspend fun echo(source: $type): $type = source
        fun stream(): Flow<$type> = emptyFlow()
        fun streamMaybe(): Flow<$type?> = emptyFlow()
        val reels: StateFlow<$type?> = MutableStateFlow(null)
        val live: Flow<$type> get() = emptyFlow()
        val shared: SharedFlow<$type> = MutableSharedFlow()
        val mutable: MutableStateFlow<$type?> = MutableStateFlow(null)
        fun state(): StateFlow<$type?> = MutableStateFlow(null)
        suspend fun drain(sources: Flow<$type>): Int = 0
        fun relay(sources: Flow<$type>): Flow<$type> = sources
        fun feed(sources: Flow<$type>): Int = 0
        fun feedMaybe(sources: Flow<$type?>): Int = 0
        fun playlist(): List<$type> = emptyList()
        fun playlistMaybe(): List<$type?> = emptyList()
        fun playlistOrNull(): List<$type>? = null
        fun queue(sources: List<$type>): Int = 0
        fun queueMaybe(sources: List<$type?>): Int = 0
        fun library(): Set<$type> = emptySet()
        fun shelve(sources: Set<$type>): Int = 0
        fun index(): Map<String, $type> = emptyMap()
        fun keyed(): Map<$type, String> = emptyMap()
        fun catalog(index: Map<String, $type>): Int = 0
        fun catalogKeys(index: Map<$type, String>): Int = 0
        fun nested(): List<List<$type>> = emptyList()
        fun nestIn(nested: List<List<$type>>): Int = 0
        fun mixed(): List<$other> = emptyList()
        fun attempt(): Result<$type> = error("none")
        fun attemptMaybe(): Result<$type?> = Result.success(null)
        fun attemptAll(): Result<List<$type>> = Result.success(emptyList())
        fun anything(): Any = error("none")
        fun anythingMaybe(): Any? = null
        fun accept(value: Any): Boolean = true
        fun acceptMaybe(value: Any?): Boolean = true
        var playlistProp: List<$type> = emptyList()
        val indexProp: Map<String, $type> get() = emptyMap()
        suspend fun await(make: suspend () -> $type): Boolean = true
        suspend fun awaitMaybe(make: suspend () -> $type?): Boolean = true
        fun register(handler: suspend ($type) -> Unit) {}
        fun inspectAll(look: (List<$type>) -> Unit) {}
        fun gather(make: () -> List<$type>): Int = 0
        fun inspectIndex(look: (Map<String, $type>) -> Unit) {}
        suspend fun playlistLater(): List<$type> = emptyList()
        suspend fun queueLater(sources: List<$type>): Int = 0
        fun playlistFlow(): Flow<List<$type>> = emptyFlow()
        fun watchAll(sources: List<$type>): Flow<Int> = emptyFlow()
        suspend fun attemptLater(): Result<$type> = error("none")
        fun suppliers(): () -> List<$type> = { emptyList() }
        suspend fun awaitAll(make: suspend () -> List<$type>): Int = 0
        fun onEach(look: suspend ($type) -> Unit): Int = 0
        companion object {
          suspend fun fetchStatic(): $type = error("none")
          fun playlistStatic(): List<$type> = emptyList()
        }
      }

      object Archive {
        suspend fun fetch(): $type = error("none")
        fun stream(): Flow<$type> = emptyFlow()
        fun playlist(): List<$type> = emptyList()
        val shelf: List<$type> get() = emptyList()
      }

      @JvmInline
      value class Take(val number: Int) {
        suspend fun fetch(): $type = error("none")
        fun stream(): Flow<$type> = emptyFlow()
        fun playlist(): List<$type> = emptyList()
      }

      interface Loader {
        suspend fun load(): $type
        suspend fun loadMaybe(): $type?
        suspend fun take(source: $type): Int
        fun watch(): Flow<$type>
        val queue: Flow<$type?>
        fun all(): List<$type>
        fun put(sources: List<$type>): Int
        fun ping(): Int
      }

      class Booth {
        fun seat(loader: Loader): Int = loader.ping()
        suspend fun load(loader: Loader): $type = loader.load()
      }

      suspend fun openSource(): $type = error("none")
      fun playlistTop(): List<$type> = emptyList()
      fun streamTop(): Flow<$type> = emptyFlow()
      val shelfTop: List<$type> get() = emptyList()
      val Studio.cover: List<$type> get() = emptyList()
      suspend fun Studio.fetchExt(): $type = error("none")
      fun Studio.streamExt(): Flow<$type> = emptyFlow()
    """.trimIndent()

    val com: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf(
          "Fixture.kt" to shapes(
            "MediaSource",
            "Uri",
            "import windows.media.core.MediaSource\nimport windows.foundation.Uri",
            "tier1.winrtasync",
          ),
        ),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(TABLE),
          "nuget.winrtSuperset" to "true",
        ),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }

    /** [shapes] over a WinRT interface, mixed with a second one (ADR-245 slice 6). */
    val iface: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf(
          "Fixture.kt" to shapes(
            "IBuffer",
            "IMediaPlaybackSource",
            "import windows.storage.streams.IBuffer\n" +
              "import windows.media.playback.IMediaPlaybackSource",
            "tier1.winrtifaceasync",
          ),
        ),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(TABLE),
          "nuget.winrtSuperset" to "true",
        ),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }

    val awkwardIface: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf(
          "Fixture.kt" to awkward(
            "IBuffer", "import windows.storage.streams.IBuffer", "tier1.winrtifaceodd",
          ),
        ),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(TABLE),
          "nuget.winrtSuperset" to "true",
        ),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }

    val bound: Tier1Result by lazy {
      boundRun(
        shapes("IFeedable", "IFeedable?", "import bound.menagerie.IFeedable", "tier1.boundasync"),
        implementable = true,
      )
    }

    val unimplementable: Tier1Result by lazy {
      boundRun(
        shapes("IFeedable", "IFeedable?", "import bound.menagerie.IFeedable", "tier1.boundnomint"),
        implementable = false,
      )
    }

    val awkwardCom: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf(
          "Fixture.kt" to awkward(
            "MediaSource", "import windows.media.core.MediaSource", "tier1.winrtodd",
          ),
        ),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(TABLE),
          "nuget.winrtSuperset" to "true",
        ),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }

    val awkwardBound: Tier1Result by lazy {
      boundRun(
        awkward("IFeedable", "import bound.menagerie.IFeedable", "tier1.boundodd"),
        implementable = true,
      )
    }

    /** Shapes past the slice's own list, over [type]. */
    fun awkward(type: String, imports: String, pkg: String): String = """
      package $pkg

      $imports
      import kotlinx.coroutines.flow.*

      @JvmInline value class Reel(val source: $type)

      class Odd {
        fun deep(): List<List<List<$type>>> = emptyList()
        fun deepIn(deep: List<List<List<$type>>>): Int = 0
        fun keysMaybe(): Map<$type?, String> = emptyMap()
        fun keysMaybeIn(index: Map<$type?, String>): Int = 0
        fun setMaybe(): Set<$type?> = emptySet()
        fun setMaybeIn(sources: Set<$type?>): Int = 0
        fun reels(): List<Reel> = emptyList()
        fun reelsIn(reels: List<Reel>): Int = 0
        fun flowLists(): Flow<List<$type>> = emptyFlow()
        fun flowMaps(): Flow<Map<String, $type>> = emptyFlow()
        val sharedMutable: MutableSharedFlow<$type> = MutableSharedFlow()
        suspend fun mapLater(): Map<$type, List<$type>> = emptyMap()
        fun addListener(listener: ($type) -> Unit) {}
        fun removeListener(listener: ($type) -> Unit) {}
        fun peek(look: (List<List<$type>>) -> Unit) {}
      }
    """.trimIndent()

    /** [fixture] over the reverse pipeline's `IFeedable` stub, its manifest saying
     *  [implementable]. */
    fun boundRun(fixture: String, implementable: Boolean): Tier1Result {
      val manifest: File = Files.createTempFile("nuget-bound-types-", ".json").toFile()
      manifest.deleteOnExit()
      manifest.writeText(
        """{ "interfaces": [ { "kotlinName": "bound.menagerie.IFeedable", """ +
          """"csharpName": "Test.Menagerie.IFeedable", "implementable": $implementable } ] }""",
      )
      return Tier1Harness.run(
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
          "Fixture.kt" to fixture,
        ),
        processorOptions = mapOf("nuget.boundTypesManifest" to manifest.absolutePath),
        libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
      )
    }

    val control: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf(
          "Note.kt" to "package tier1.control\n\nclass Note(val text: String)\n" +
            "class Memo(val text: String)",
          "Fixture.kt" to shapes("Note", "Memo", "", "tier1.control"),
        ),
        libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
      )
    }
  }
}
