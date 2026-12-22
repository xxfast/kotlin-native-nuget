package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-245 slice 6 (decision 8): a non-generic `kotlin-winrt` interface (`IBuffer`,
 * `IMediaPlaybackSource`) rides the runtime class's COM wire with `ComKind.INTERFACE`, named from
 * the plugin's name table, at every sync position a runtime class reaches. The async, collection,
 * `Result` and `Any` positions run through [Tier1WinRTAsyncCollectionTest]'s shared fixture.
 *
 * - Out, Kotlin hands one owned pointer through `ComWrappersSupport.createCCWForObject(x, IID)`,
 *   which unwraps a projected object and makes a CCW for a Kotlin implementation, so one spelling
 *   serves both (`x.nativeObject` does not compile for an interface).
 * - In, Kotlin asks its own table for the proxy it still holds (`NugetProxies.resolve`), then
 *   `ComWrappersSupport.findObject(p, I::class)` for its own object on a round trip (a typed `wrap`
 *   alone answers a new proxy, spiked), and wraps a queried reference otherwise, then
 *   releases the transferred pointer. Not `MarshalInterface.of(...).fromAbi`, whose fallback
 *   also iterates the type registry kotlin-winrt 0.1.0 writes without a lock.
 * - C# adopts through the object path and a cast, `NugetWinRT.AdoptObject<I>`.
 */
class Tier1WinRTInterfaceTest {

  @Test
  fun `a WinRT interface crosses as its CsWinRT projected interface at every sync position`() {
    assertTrue(shelf.kspErrors.isEmpty(), "expected no error; kspErrors=${shelf.kspErrors}")
    val skipped: List<String> = shelf.kspWarnings.filter { warning ->
      "[nuget:SKIPPED_" in warning && "tier1.winrtiface." in warning &&
        listOf("closer", "stream", "custom", "statics").none { name -> ".$name:" in warning }
    }
    assertTrue(skipped.isEmpty(), "expected every other member to bind: $skipped")
    val cs: String = code(shelf.generatedCSharp)
    listOf(
      "public Shelf($BUFFER buffer)",
      "public $BUFFER Buffer",
      "public $BUFFER Current",
      "public $BUFFER? Spare",
      "public $BUFFER Make(int capacity)",
      "public int SizeOf($BUFFER candidate)",
      "public $BUFFER Echo($BUFFER candidate)",
      "public $BUFFER? SpareOrNull()",
      "public bool Pair($BUFFER a, $BUFFER? b)",
      "public void Inspect(Action<$BUFFER> look)",
      "public bool Fetch(Func<$BUFFER> make)",
      "public Func<$BUFFER> Supplier()",
      "public Func<$BUFFER, bool> Checker()",
      "public $PLAYBACK Playable($MEDIA source)",
      "public bool IsMedia($PLAYBACK candidate)",
      "public readonly record struct Page($BUFFER Buffer)",
      "$BUFFER Held { get; }",
      "int Read($BUFFER buffer);",
      "$BUFFER? Next();",
      "public Slot($BUFFER buffer, int index)",
      "public static $BUFFER? Shared",
      "public static $BUFFER DefaultBuffer",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    assertTrue(
      Regex("""public static int Size\(this ${Regex.escape(BUFFER)} \w+\)""").containsMatchIn(cs),
      "expected the interface receiver extension `Size`:\n$cs",
    )
  }

  /** ADR-245 decisions 4 and 8: C# adopts through the object path and a cast, never typed. */
  @Test
  fun `C# adopts an interface through the object path`() {
    val cs: String = code(shelf.generatedCSharp)
    listOf(
      "NugetWinRT.AdoptObject<$BUFFER>(",
      "NugetWinRT.AdoptObjectNullable<$BUFFER>(",
      "NugetWinRT.AdoptObject<$PLAYBACK>(",
      "NugetWinRT.Give(",
      "NugetWinRT.GiveNullable(",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    listOf("NugetWinRT.Adopt<$BUFFER>(", "NugetWinRT.AdoptNullable<$BUFFER>(").forEach { absent ->
      assertTrue(absent !in cs, "expected no typed adoption `$absent`:\n$cs")
    }
  }

  /**
   * Out: one owned pointer from `createCCWForObject`, for a projected object and a Kotlin
   * implementation alike. In: the interface marshaler, then one release of the transferred pointer.
   */
  @Test
  fun `Kotlin hands out a CCW pointer and reads through the interface marshaler`() {
    val make: String = export(shelf.generated, "_shelf_make")
    assertTrue(
      "io.github.composefluent.winrt.runtime.ComWrappersSupport.createCCWForObject(" in make &&
        "windows.storage.streams.IBuffer.IID" in make && ".use {" in make,
      "expected the out pointer from createCCWForObject(..., IID).use:\n$make",
    )
    assertTrue("nativeObject" !in make, "an interface value has no nativeObject:\n$make")
    val sizeOf: String = export(shelf.generated, "_shelf_sizeOf")
    val find = "io.github.composefluent.winrt.runtime.ComWrappersSupport.findObject(" +
      "io.github.composefluent.winrt.runtime.RawAddress("
    assertEquals(
      1,
      sizeOf.split(find).size - 1,
      "expected one lookup of Kotlin's own object:\n$sizeOf",
    )
    // The table is asked first, by COM identity, or an object that crossed as its class in between
    // would no longer be found as the proxy a Kotlin collection holds.
    assertTrue(
      "NugetProxies.resolve(" in sizeOf &&
        sizeOf.indexOf("runtime.IID.IUnknown).use {") in 0 until sizeOf.indexOf(find),
      "expected the proxy table ahead of the lookup, keyed on IUnknown:\n$sizeOf",
    )
    val wrap = "windows.storage.streams.IBuffer.wrap(" +
      "io.github.composefluent.winrt.runtime.acquireInterfaceReference("
    assertEquals(
      1,
      sizeOf.split(wrap).size - 1,
      "expected one wrap of a queried reference:\n$sizeOf",
    )
    assertTrue(
      "windows.storage.streams.IBuffer.IID" in sizeOf,
      "expected the query for IBuffer:\n$sizeOf",
    )
    // The query is off a borrowed reference: an owned inspectable one would hold the C# object
    // until Kotlin's collector ran, one more reference per crossing (counted in WinRTLeakTests).
    val borrowed = "io.github.composefluent.winrt.runtime.IUnknownReference(" +
      "io.github.composefluent.winrt.runtime.PlatformAbi.toRawComPtr(" +
      "io.github.composefluent.winrt.runtime.RawAddress(candidate.toLong())), " +
      "preventReleaseOnDispose = true)"
    assertTrue(borrowed in sizeOf, "expected the query off a borrowed reference:\n$sizeOf")
    assertTrue(
      "acquireBorrowedInspectableReference" !in sizeOf,
      "expected no owned inspectable temporary on the interface read:\n$sizeOf",
    )
    assertEquals(
      1,
      sizeOf.split("WinRTPlatformApi.releaseRaw(").size - 1,
      "expected one release of the received pointer:\n$sizeOf",
    )
    assertTrue("MarshalInterface" !in sizeOf, "expected no interface marshaler read:\n$sizeOf")
    // A runtime class keeps its slice 4 spelling beside it.
    val playable: String = export(shelf.generated, "_shelf_playable")
    assertTrue(
      "windows.media.core.MediaSource.wrap(" in playable &&
        "windows.media.playback.IMediaPlaybackSource.IID" in playable,
      "expected the MediaSource read typed and the result handed out as the interface:\n$playable",
    )
  }

  /**
   * Review of #632: an interface's erased box queries what C# gave, which a C# object CsWinRT
   * exposes without the interface fails. Its box and unbox report a throw through an error slot C#
   * checks.
   */
  @Test
  fun `an interface's erased box and unbox report a failed query through an error slot`() {
    val kotlin: String = shelf.generated
    listOf("IBuffer_box", "IBuffer_unbox").forEach { suffix ->
      val exported: String = export(kotlin, suffix)
      assertTrue(
        "errorOut: COpaquePointer?" in exported && "buildError(e, ::nugetMappedType)" in exported,
        "expected `$suffix` to write a throw to its error slot:\n$exported",
      )
    }
    val cs: String = code(shelf.generatedCSharp)
    listOf(
      Regex("""IBuffer_box"\)]\s+private static extern IntPtr \w+\(IntPtr gcHandle, out IntPtr error\);"""),
      Regex("""IBuffer_unbox"\)]\s+private static extern IntPtr \w+\(IntPtr handle, out IntPtr error\);"""),
      Regex(
        """\[typeof\(${Regex.escape(BUFFER)}\)] = static value => """ +
          """Reported\(\w+\(NugetWinRT\.Give\(value\), out IntPtr error\), error\)""",
      ),
      Regex("""AdoptObject<${Regex.escape(BUFFER)}>\(Reported\(\w+\(handle, out IntPtr error\), error\)\)"""),
    ).forEach { expected -> assertTrue(expected.containsMatchIn(cs), "expected `$expected`:\n$cs") }
  }

  /**
   * Review of #632: a legacy `suspend` route takes its owned arguments one statement at a time. A
   * first take that throws (a failed query) releases the later arguments' pointers before it
   * rethrows; the last take owes nothing more.
   */
  @Test
  fun `a throwing first take releases the later suspend arguments`() {
    val both: String = export(shelf.generated, "_shelf_both_async")
    val release = "io.github.composefluent.winrt.runtime.WinRTPlatformApi.releaseRaw("
    val first: String = both.lines().single { line -> line.trimStart().startsWith("val firstArg") }
    val second: String =
      both.lines().single { line -> line.trimStart().startsWith("val secondArg") }
    assertTrue(
      "catch (nugetFailure: Throwable) { second?.let { " in first && "throw nugetFailure" in first,
      "expected the first take to release the nullable second pointer on a throw:\n$first",
    )
    assertEquals(1, first.split(release).size - 2, "expected one extra release:\n$first")
    assertTrue("nugetFailure" !in second, "expected the last take unchanged:\n$second")
  }

  /**
   * Review of #632: an interface receiver on a legacy `suspend` or `Flow` extension is its own take
   * ahead of the parameters' (ADR-240). A failed query on it releases every argument pointer too,
   * and on a flow export it runs inside the guarded prelude, not ahead of the `try` where its throw
   * left `@CName` and aborted the host.
   */
  @Test
  fun `a throwing receiver take releases the suspend and flow arguments`() {
    val kotlin: String = shelf.generated
    val receiverTake = "val obj = (try { (receiver).let { nugetTaken ->"
    listOf("_ibuffer_sum_async", "_ibuffer_watch_collect", "_ibuffer_watch_flow").forEach { name ->
      val exported: String = export(kotlin, name)
      val guard: Int = exported.indexOf("try {")
      val take: Int = exported.indexOf(receiverTake)
      assertTrue(guard in 0 until take, "expected `$name`'s receiver take inside its try:\n$exported")
    }
    val takes: List<String> = kotlin.lines()
      .filter { line -> line.trimStart().startsWith(receiverTake) }
    assertEquals(3, takes.size, "expected the sum, collect and flow receiver takes:\n$kotlin")
    takes.forEach { take ->
      assertTrue(
        "catch (nugetFailure: Throwable) { " +
          "io.github.composefluent.winrt.runtime.WinRTPlatformApi.releaseRaw(" +
          "io.github.composefluent.winrt.runtime.RawAddress(other.toLong()))" in take,
        "expected the receiver take to release `other` on a throw:\n$take",
      )
    }
  }

  /**
   * Review of #632: a receiver with no argument after it is still taken inside the guard, after
   * the parameters' prelude has nothing left to run; a value class over an interface is refused
   * at a suspend parameter, so no bound take of it can go unreleased.
   */
  @Test
  fun `a receiver alone is taken inside the guard`() {
    val kotlin: String = shelf.generated
    listOf("_ibuffer_drain_async", "_ibuffer_ticks_collect", "_ibuffer_ticks_flow").forEach { name ->
      val exported: String = export(kotlin, name)
      val guard: Int = exported.indexOf("try {")
      val take: Int = exported.indexOf("val obj = (receiver).let { nugetTaken ->")
      assertTrue(guard in 0 until take, "expected `$name`'s receiver take inside its try:\n$exported")
    }
    assertTrue(
      shelf.kspWarnings.any { warning ->
        "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE] Skipping Shelf.bound:" in warning
      },
      "expected the value class parameter refused; kspWarnings=${shelf.kspWarnings}",
    )
  }

  /**
   * #631 review 5 for interfaces: two WinRT interfaces sharing a simple name in different
   * namespaces each get their own async End thunk, as two runtime classes do, rather than one name
   * minted twice aborting generation.
   */
  @Test
  fun `two namesake interfaces each get their own async End thunk`() {
    val source: String =
      """
      package tier1.winrtnamesake

      class Kitchen {
        fun bake(make: suspend () -> windows.storage.streams.IBuffer): Boolean = true
        fun grill(make: suspend () -> windows.devices.IBuffer): Boolean = true
      }
      """.trimIndent()
    val table: List<Triple<String, String, String>> =
      TABLE + Triple("windows.devices.IBuffer", "INTERFACE", "Windows.Devices.IBuffer")
    val kitchen: Tier1Result = Tier1Harness.run(
      sources = mapOf("Kitchen.kt" to source),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(table)),
      libraries = listOf(winrtStubs),
    )

    assertTrue(kitchen.kspErrors.isEmpty(), "expected no error; kspErrors=${kitchen.kspErrors}")
    val cs: String = code(kitchen.generatedCSharp)
    listOf(
      "public bool Bake(Func<$TOKEN, $TASK<$BUFFER>> make)",
      "public bool Grill(Func<$TOKEN, $TASK<global::Windows.Devices.IBuffer>> make)",
      "NugetAsyncBoundWindows_0Storage_0Streams_0IBufferEnd",
      "NugetAsyncBoundWindows_0Devices_0IBufferEnd",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    assertTrue("NugetAsyncBoundIBufferEnd" !in cs, "expected no simple-name End thunk:\n$cs")
  }

  @Test
  fun `the generated Kotlin and C# compile for both CsWinRT generations and the gate`() {
    assertTrue(shelf.compiledClean, "expected the Kotlin to compile: ${shelf.compileErrors}")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(shelf, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
    val marked: Tier1Result = Tier1Harness.run(
      sources = mapOf("Fixture.kt" to source),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    val floor: String = code(floorText(marked.generatedCSharp))
    listOf("Windows.Storage.Streams", "Windows.Media.Playback", "NugetWinRT").forEach { token ->
      assertTrue(token !in floor, "expected no `$token` on the floor:\n$floor")
    }
    assertTrue("public string Title" in floor, "expected the plain member on the floor:\n$floor")
    gatedBranchBuilds(marked, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /** ADR-245 decision 12: a member naming a WinRT interface is experimental. */
  @Test
  fun `every member naming a WinRT interface is experimental`() {
    val cs: String = shelf.generatedCSharp
    listOf(
      "public $BUFFER Make(int capacity)",
      "public int SizeOf($BUFFER candidate)",
      "public $PLAYBACK Playable($MEDIA source)",
      "public readonly record struct Page($BUFFER Buffer)",
    ).forEach { head ->
      assertTrue(experimental(cs, head), "expected `$head` experimental:\n$cs")
    }
    assertTrue(!experimental(cs, "public string Title"), "expected Title unmarked")
  }

  /**
   * An interface `kotlin-winrt` projects with no `TYPE_HANDLE` or `wrap` (`IClosable`, which
   * CsWinRT also maps to `IDisposable`), one the name table lacks (an interface's signature has
   * no name), and one outside the Windows SDK projection each skip by their own code.
   */
  @Test
  fun `an interface the wire cannot name or adopt skips by its own code`() {
    mapOf(
      "closer" to "WINRT_UNSUPPORTED_SHAPE",
      "stream" to "WINRT_UNNAMED_TYPE",
      "custom" to "WINRT_UNDECLARED_PROJECTION",
      "statics" to "WINRT_HIDDEN_FROM_CSHARP",
    ).forEach { (member, code) ->
      assertTrue(
        shelf.kspWarnings.any { warning ->
          "[nuget:SKIPPED_$code]" in warning && "tier1.winrtiface.Shelf.$member:" in warning
        },
        "expected Shelf.$member to skip with $code; kspWarnings=${shelf.kspWarnings}",
      )
      val pascal: String = member.replaceFirstChar { it.uppercase() }
      assertTrue(" $pascal(" !in code(shelf.generatedCSharp), "expected no `$pascal`")
      assertTrue("_shelf_$member\"" !in shelf.generated, "expected no export for $member")
    }
  }

  /**
   * A module's own class implementing a WinRT interface is an ordinary Kotlin class at its own
   * positions (its C# wrapper does not implement the projected interface, which keeps the
   * shipped `SKIPPED_UNEXPORTED_SUPERTYPE`), and the same object crosses as the projected
   * interface where the position is typed so.
   */
  @Test
  fun `a module's own interface implementation crosses as the interface where typed so`() {
    val cs: String = code(shelf.generatedCSharp)
    listOf(
      "public class Ledger",
      "public global::Interop.Ledger Ledger()",
      "public $BUFFER LedgerBuffer()",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    assertTrue(
      shelf.kspWarnings.any { warning ->
        "[nuget:SKIPPED_UNEXPORTED_SUPERTYPE]" in warning && "Ledger : IBuffer" in warning
      },
      "expected Ledger's supertype skip unchanged; kspWarnings=${shelf.kspWarnings}",
    )
    assertTrue(
      shelf.kspWarnings.none { warning -> "SKIPPED_WINRT" in warning && "Ledger" in warning },
      "expected Ledger itself not to skip as a WinRT object; kspWarnings=${shelf.kspWarnings}",
    )
  }

  /** The C# with every `///` line dropped: generated doc remarks name skipped types. */
  private fun code(cs: String): String =
    cs.lineSequence().filterNot { it.trimStart().startsWith("///") }.joinToString("\n")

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

  private companion object {
    const val BUFFER: String = "global::Windows.Storage.Streams.IBuffer"
    const val PLAYBACK: String = "global::Windows.Media.Playback.IMediaPlaybackSource"
    const val MEDIA: String = "global::Windows.Media.Core.MediaSource"
    const val TOKEN: String = "global::System.Threading.CancellationToken"
    const val TASK: String = "global::System.Threading.Tasks.Task"

    val source: String =
      """
      package tier1.winrtiface

      import microsoft.ui.xaml.data.ICustomProperty
      import windows.applicationmodel.IAppInfoStatics
      import windows.foundation.IClosable
      import windows.media.core.MediaSource
      import windows.media.playback.IMediaPlaybackSource
      import windows.storage.streams.IBuffer
      import windows.storage.streams.IInputStream

      /** A Kotlin implementation, private so it crosses only where a position names `IBuffer`. */
      private class Stack(override val capacity: UInt) : IBuffer {
        override var length: UInt = 0u
      }

      /** A public one, which is also an ordinary Kotlin class at its own positions. */
      class Ledger : IBuffer {
        override val capacity: UInt = 4u
        override var length: UInt = 0u
      }

      class Shelf(val buffer: IBuffer) {
        val title: String get() = "Oreo"
        var current: IBuffer = buffer
        var spare: IBuffer? = null
        fun make(capacity: Int): IBuffer = Stack(capacity.toUInt())
        fun sizeOf(candidate: IBuffer): Int = candidate.capacity.toInt()
        fun echo(candidate: IBuffer): IBuffer = candidate
        fun spareOrNull(): IBuffer? = spare
        fun pair(a: IBuffer, b: IBuffer?): Boolean = a === b
        fun inspect(look: (IBuffer) -> Unit) { look(buffer) }
        fun fetch(make: () -> IBuffer): Boolean = make() === buffer
        fun supplier(): () -> IBuffer = { buffer }
        fun checker(): (IBuffer) -> Boolean = { it === buffer }
        fun playable(source: MediaSource): IMediaPlaybackSource = source
        fun isMedia(candidate: IMediaPlaybackSource): Boolean = candidate is MediaSource
        fun ledger(): Ledger = Ledger()
        fun ledgerBuffer(): IBuffer = Ledger()
        fun closer(): IClosable = error("none")
        fun stream(): IInputStream = error("none")
        fun custom(): ICustomProperty = error("none")
        fun statics(): IAppInfoStatics = error("none")
        suspend fun both(first: IBuffer, second: IBuffer?): Int = 0
        suspend fun bound(first: IBuffer, page: Page): Int = 0
      }

      fun IBuffer.size(): Int = capacity.toInt()
      suspend fun IBuffer.sum(other: IBuffer): Int = 0
      fun IBuffer.watch(other: IBuffer): kotlinx.coroutines.flow.Flow<Int> =
        kotlinx.coroutines.flow.emptyFlow()
      suspend fun IBuffer.drain(): Int = 0
      fun IBuffer.ticks(): kotlinx.coroutines.flow.Flow<Int> = kotlinx.coroutines.flow.emptyFlow()

      @JvmInline
      value class Page(val buffer: IBuffer) {
        fun size(): Int = buffer.capacity.toInt()
      }

      interface Reader {
        val held: IBuffer
        fun read(buffer: IBuffer): Int
        fun next(): IBuffer?
      }

      class Desk {
        fun use(reader: Reader): Int = reader.read(reader.held)
      }

      data class Slot(val buffer: IBuffer, val index: Int)

      object Library {
        var shared: IBuffer? = null
      }

      val defaultBuffer: IBuffer get() = error("none")
      """.trimIndent()

    val shelf: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Fixture.kt" to source),
        processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }
  }
}
