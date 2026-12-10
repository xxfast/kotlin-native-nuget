package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-245 slice 8 (decision 9): a blittable `kotlin-winrt` struct (`class SizeInt32(val width: Int,
 * val height: Int)` with a `Metadata : NativeStructAdapter<SizeInt32>` companion) crosses as the
 * CsWinRT struct, its ABI bytes on the ADR-151 `ByteArray` wire: Kotlin writes and reads them with
 * `Metadata.write`/`read`, C# with `Unsafe.ReadUnaligned`/`WriteUnaligned` after a length check.
 * Each is named from its `struct(<WinRT name>;...)` signature, never the name table (whose row
 * can only mark it hidden from C#), and CsWinRT's
 * `Windows.Foundation.Numerics` structs are spelled as their `System.Numerics` twins. The erased
 * positions (`Any`, collections, `Flow`, `suspend`, lambdas) go through two generated exports per
 * struct and gated `Factories`/`Boxers`/`KotlinTypes` rows, as an enum's do.
 *
 * A struct whose bytes C# cannot read as its own (an `HSTRING`, a nested `DateTime`, an
 * `IReference` field) skips as `WINRT_NON_BLITTABLE_STRUCT`.
 */
class Tier1WinRTStructTest {

  @Test
  fun `a struct binds at every position with no processor error and both halves compile`() {
    assertTrue(matrix.kspErrors.isEmpty(), "expected no error; kspErrors=${matrix.kspErrors}")
    assertTrue(matrix.compiledClean, "expected the Kotlin to compile: ${matrix.compileErrors}")
    val skipped: List<String> = matrix.kspWarnings.filter { warning ->
      "[nuget:SKIPPED_" in warning && "tier1.winrtstruct." in warning
    }
    assertTrue(skipped.isEmpty(), "expected every member to bind: $skipped")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(matrix, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  @Test
  fun `C# spells the CsWinRT struct at every position`() {
    val cs: String = code(matrix.generatedCSharp)
    listOf(
      "public Perch($POINT spot)",
      "public $POINT Spot",
      "public $SIZE Window",
      "public $RANGE? LastNap",
      "public int Area($SIZE size)",
      "public $SIZE Grow($SIZE size)",
      "public $RANGE Nap()",
      "public $VECTOR Heading()",
      "public float Length($VECTOR v)",
      "public $STATS Stats()",
      "public $PROGRESS Progress()",
      "public $POINT? Maybe()",
      "public bool Either($POINT? spot)",
      "public IReadOnlyList<$SIZE> Sizes()",
      "public int Total(IReadOnlyList<$SIZE> sizes)",
      "public IReadOnlySet<$SIZE> Distinct(IReadOnlySet<$SIZE> sizes)",
      "public IReadOnlyDictionary<string, $SIZE> Named()",
      "public string? Lookup(IReadOnlyDictionary<$SIZE, string> frames)",
      "public IReadOnlyList<$SIZE?> Maybes()",
      "public Task<$SIZE> LaterAsync(",
      "public Task<int> AreaLaterAsync($SIZE size",
      "public KotlinFlow<$SIZE> Stream()",
      "public object Boxed()",
      "public int Unbox(object value)",
      "public void Inspect(Action<$SIZE> look)",
      "public int Measure(Func<$SIZE> make)",
      "public Func<$SIZE, int> Measurer()",
      "public Sighting($POINT at, string name)",
      "public static $POINT Origin",
      "$POINT Saw($POINT at);",
      "public static string Describe(this $POINT receiver)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    assertTrue(
      Regex("""public \S*Result<\S*${Regex.escape(SIZE)}>\S* Attempt\(\)""").containsMatchIn(cs) ||
        "public $SIZE Attempt()" in cs,
      "expected `Attempt` to bind over the struct:\n$cs",
    )
  }

  /**
   * ADR-245 decision 9: the C# value is the CsWinRT struct, read from the bytes Kotlin wrote and
   * written to the bytes Kotlin reads, never constructed: a mapped struct's fields differ from its
   * WinRT ones (`Point` has `_x` and `X`), its bytes do not.
   */
  @Test
  fun `the struct crosses as its ABI bytes both ways`() {
    val cs: String = code(matrix.generatedCSharp)
    assertTrue(
      "NugetWinRT.FromBytes<$SIZE>(" in member(cs, "Grow("),
      "expected the read in Grow:\n${member(cs, "Grow(")}",
    )
    assertTrue(
      "NugetWinRT.ToBytes(size)" in member(cs, "Area("),
      "expected the write in Area:\n${member(cs, "Area(")}",
    )
    // A value class over a struct reaches the struct through its own property, then its bytes.
    val mark: String = member(cs, "Mark(")
    listOf("NugetWinRT.ToBytes(spot.At)", "NugetWinRT.FromBytes<$POINT>(").forEach { expected ->
      assertTrue(expected in mark, "expected `$expected` in Mark:\n$mark")
    }
    // A nullable element's bytes are minted once, from its present value: `nugetCompileInterop`'s
    // nullable analysis refuses a second read through a `byte[]?` (CS8604).
    assertTrue(
      "x.HasValue ? NugetMarshal.CreateBytes(NugetWinRT.ToBytes(x.Value)) : (IntPtr?)null" in
        member(cs, "Present("),
      "expected one present-value write in Present:\n${member(cs, "Present(")}",
    )
    listOf("new $SIZE(", "new $POINT(", "new $VECTOR(").forEach { absent ->
      assertTrue(absent !in cs, "expected no `$absent`:\n$cs")
    }
    val helper: String = cs.substring(cs.indexOf("internal static unsafe class NugetWinRT"))
    listOf(
      "FromBytes<T>(byte[] bytes) where T : unmanaged",
      "ToBytes<T>(T value) where T : unmanaged",
      "bytes.Length != sizeof(T)",
      "InvalidOperationException",
    ).forEach { expected -> assertTrue(expected in helper, "expected `$expected` in NugetWinRT") }

    val kotlin: String = matrix.generated
    val grow: String = export(kotlin, "__perch_grow")
    assertTrue("windows.graphics.SizeInt32.Metadata" in grow, "expected the adapter in grow:\n$grow")
    listOf(".read(", ".write(", "layout.sizeBytes").forEach { expected ->
      assertTrue(expected in kotlin, "expected `$expected` in the Kotlin")
    }
  }

  /**
   * ADR-245 decision 9, the erased positions: per reached struct a box export (bytes in, the
   * struct retained) and an unbox export (a boxed struct's bytes), and C# `Factories`, `Boxers` and
   * `KotlinTypes` rows calling them, each in a `winrt` region so only the Windows branch sees it.
   */
  @Test
  fun `each reached struct gets a box and an unbox export and gated erased rows`() {
    val kotlin: String = matrix.generated
    val key = "windows_graphics_SizeInt32"
    val box: String = export(kotlin, "__winrt_struct_${key}_box")
    assertTrue("windows.graphics.SizeInt32.Metadata" in box, "expected the box to read:\n$box")
    val unbox: String = export(kotlin, "__winrt_struct_${key}_unbox")
    assertTrue("as windows.graphics.SizeInt32" in unbox, "expected the unbox to cast:\n$unbox")

    val cs: String = marked.generatedCSharp
    listOf(
      "[typeof($SIZE)] = static handle =>",
      "[typeof($SIZE)] = static value =>",
      "[\"windows.graphics.SizeInt32\"] = static handle =>",
    ).forEach { row ->
      val at: Int = cs.indexOf(row)
      assertTrue(at >= 0, "expected `$row` in the C#:\n$cs")
      val open: Int = cs.lastIndexOf("#region knnuget", at)
      assertTrue(
        cs.substring(open, cs.indexOf('\n', open)).startsWith("#region knnuget winrt"),
        "expected `$row` inside a winrt region:\n${cs.substring(open, at + row.length)}",
      )
    }
  }

  /**
   * kotlin-winrt declares `package windows.media.`import``, but `import` is a soft keyword: the
   * generated Kotlin spells the struct bare wherever it names it, and still compiles.
   */
  @Test
  fun `a struct in a keyword package compiles`() {
    val progress: String = export(matrix.generated, "__perch_progress")
    assertTrue(
      "windows.media.import.PhotoImportProgress.Metadata" in progress,
      "expected the adapter in progress:\n$progress",
    )
    assertTrue(matrix.compiledClean, "expected the Kotlin to compile: ${matrix.compileErrors}")
  }

  /** ADR-245 decision 12: a member whose only WinRT type is a struct is experimental too. */
  @Test
  fun `a member naming only a struct is experimental`() {
    val cs: String = matrix.generatedCSharp
    listOf("public int Area(", "public $VECTOR Heading()", "public $SIZE Window")
      .forEach { head -> assertTrue(experimental(cs, head), "expected `$head` experimental") }
    assertTrue(!experimental(cs, "public string Title()"), "expected `Title` not experimental")
  }

  /** ADR-246 rule (a): the floor carries no struct and compiles with no projection. */
  @Test
  fun `the marked matrix compiles on every gate branch and the floor drops every struct`() {
    val floor: String = floorText(marked.generatedCSharp)
    listOf(POINT, SIZE, RANGE, VECTOR).map { it.removePrefix("global::") }.forEach { token ->
      assertTrue(token !in code(floor), "expected no `$token` on the floor:\n$floor")
    }
    assertTrue("public string Title()" in floor, "expected the plain member to stay:\n$floor")
    gatedBranchBuilds(marked, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * The enum rule (review of #633) for a struct: its erased rows come with a member that binds and
   * names it, never with classification alone. Every member naming `SizeInt32` skips for an
   * unnamed enum beside it, so no `SizeInt32` row is left; `Point`, which a bound member names,
   * keeps its rows.
   */
  @Test
  fun `a struct no bound member names gets no erased rows`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtstructunbound

          import windows.foundation.Point
          import windows.graphics.SizeInt32
          import windows.media.core.MediaSourceState

          class Desk {
            fun title(): String = "Mylo"
            fun spot(): Point = Point(1f, 2f)
            fun boxed(): Any = SizeInt32(1, 2)
            fun first(size: SizeInt32, state: MediaSourceState): Int = 0
            fun returned(state: MediaSourceState): SizeInt32 = error("none")
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    listOf("first", "returned").forEach { member ->
      assertTrue(
        result.kspWarnings.any { "[nuget:SKIPPED_WINRT_UNNAMED_TYPE]" in it && "Desk.$member" in it },
        "expected Desk.$member skipped; kspWarnings=${result.kspWarnings}",
      )
    }
    val cs: String = code(result.generatedCSharp)
    assertTrue("public object Boxed()" in cs, "expected the Any member to bind:\n$cs")
    assertTrue(SIZE !in cs, "expected no row naming the struct:\n$cs")
    val kept = "[typeof($POINT)] = static handle =>"
    assertTrue(kept in cs, "expected the bound struct's `$kept` row:\n$cs")
    gatedBranchBuilds(result, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * A string constant whose text spells a WinRT type is no reference to it: it stays on the floor,
   * and it keeps no erased rows for the struct or enum whose every member skipped.
   */
  @Test
  fun `a string constant spelling a WinRT type is not a reference to it`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtliteral

          import windows.graphics.SizeInt32
          import windows.media.core.MediaSourceState
          import windows.security.cryptography.certificates.ChainValidationResult

          const val STRUCT_EXAMPLE: String = "$SIZE"
          const val ENUM_EXAMPLE: String = "$VERDICT"

          class Desk {
            fun title(): String = "Mylo"
            fun boxed(): Any = SizeInt32(1, 2)
            fun first(size: SizeInt32, state: MediaSourceState): Int = 0
            fun second(verdict: ChainValidationResult, state: MediaSourceState): Int = 0
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    val cs: String = code(result.generatedCSharp)
    listOf(SIZE, VERDICT).forEach { spelling ->
      assertTrue("[typeof($spelling)]" !in cs, "expected no row for `$spelling`:\n$cs")
    }
    val floor: String = floorText(result.generatedCSharp)
    listOf("StructExample = \"$SIZE\"", "EnumExample = \"$VERDICT\"").forEach { constant ->
      assertTrue(constant in floor, "expected `$constant` on the floor:\n$floor")
    }
    gatedBranchBuilds(result, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * A defaulted parameter keeps its struct: a non-null one and a nullable one, a data class's
   * `copy`, a constructor's and a `suspend` function's, and (the same default route) a value class
   * over a `ByteArray` or a `List` that is no WinRT type, nullable too.
   */
  @Test
  fun `a defaulted struct or bytes value class parameter keeps its parameter`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdefault

          import windows.foundation.Point

          data class Sighting(val at: Point, val name: String)

          class Mat(at: Point = Point(0f, 0f), val label: String = "x") {
            val across: Float = at.x
          }

          @JvmInline
          value class Print(val bytes: ByteArray)

          @JvmInline
          value class Tags(val all: List<String>)

          class Easel {
            fun place(at: Point = Point(0f, 0f), label: String = "x"): String = label
            fun maybePlace(at: Point? = null): Boolean = at != null
            fun stamp(print: Print = Print(byteArrayOf(1))): Int = print.bytes.size
            fun maybeStamp(print: Print? = Print(byteArrayOf(2))): Int = print?.bytes?.size ?: 0
            fun tag(tags: Tags = Tags(listOf("a"))): Int = tags.all.size
            suspend fun later(at: Point = Point(0f, 0f)): Float = at.x
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val cs: String = code(result.generatedCSharp)
    listOf(
      Regex("""public [^\n]*\bCopy\([^)\n]*$POINT\?? at\b"""),
      Regex("""public string Place\([^)\n]*$POINT\?? at\b"""),
      // A nullable parameter's default is any value, so it rides `KotlinOptional<Point?>`.
      Regex("""public bool MaybePlace\([^)\n]*KotlinOptional<$POINT\?> at\b"""),
      Regex("""public int Stamp\([^)\n]*Print\?? print\b"""),
      Regex("""public int MaybeStamp\([^)\n]*KotlinOptional<global::Interop.Print\?> print\b"""),
      Regex("""public int Tag\([^)\n]*Tags\?? tags\b"""),
      Regex("""public Mat\([^)\n]*$POINT\?? at\b"""),
      // The legacy `suspend` route keeps a defaulted WIRE value class required, as it does a
      // non-null collection or a `T`: it has no unset encoding there (`legacyWidenedIndices`).
      Regex("""public Task<float> LaterAsync\($POINT at\b"""),
    ).forEach { head -> assertTrue(head.containsMatchIn(cs), "expected `$head` in the C#:\n$cs") }
    gatedBranchBuilds(result, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * An extension property binds on a struct receiver as an extension function does, a nullable
   * receiver included, and a `Point` and a `Point?` property of one name both bind: they are two
   * C# receivers, as `Int` and `Int?` are.
   */
  @Test
  fun `an extension property binds on a struct receiver`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtstructprop

          import windows.foundation.Point

          val Point.horizontal: Float get() = x
          val Point?.hasLocation: Boolean get() = this != null
          val Point.label: String get() = "point"
          // One JVM signature with the line above, where the harness compiles; one per receiver in C#.
          @get:JvmName("maybeLabel")
          val Point?.label: String get() = "maybe"
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    val skipped: List<String> = result.kspWarnings.filter { "[nuget:SKIPPED_" in it }
    assertTrue(skipped.isEmpty(), "expected every property to bind; skipped=$skipped")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val cs: String = code(result.generatedCSharp)
    listOf(
      "extension($POINT receiver)",
      "extension($POINT? receiver)",
      "public float Horizontal",
      "public bool HasLocation",
    ).forEach { head -> assertTrue(head in cs, "expected `$head` in the C#:\n$cs") }
    assertTrue(Regex("""public string Label\b""").findAll(cs).count() == 2, "expected two `Label`s:\n$cs")
    gatedBranchBuilds(result, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * ADR-246 rule (a): the bytes machinery a struct alone needs is Windows-only, so the floor of a
   * module whose only bytes use is a struct is the floor of the same module without it. An
   * ordinary `ByteArray` member, or bytes at an erased position, keeps the machinery on the floor.
   */
  @Test
  fun `the bytes machinery a struct alone needs stays off the floor`() {
    fun floorOf(vararg members: String): String {
      val result: Tier1Result = Tier1Harness.run(
        sources = mapOf(
          "Fixture.kt" to """
            package tier1.winrtbytesfloor

            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.emptyFlow
            import windows.foundation.Point

            class Desk {
              fun title(): String = "Mylo"
              ${members.joinToString("\n              ")}
            }
          """.trimIndent(),
        ),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(TABLE),
          "nuget.winrtSuperset" to "true",
        ),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
      assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
      gatedBranchBuilds(result, CSWINRT_STUBS).forEach { (branch, build) ->
        assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
      }
      return floorText(result.generatedCSharp)
    }
    val point = "fun spot(): Point = Point(1f, 2f)"
    // Classified, then skipped for its other type: no bound member names the struct.
    val unbound = "fun first(at: Point, state: windows.media.core.MediaSourceState): Int = 0"
    val structOnly: String = floorOf(point)
    val skipped: String = floorOf(unbound)
    listOf("ReadBytes", "CreateBytes", "NugetBytesNative", "typeof(byte[])", "is byte[]").forEach { token ->
      assertTrue(token !in structOnly, "expected no `$token` on the floor:\n$structOnly")
      assertTrue(token !in skipped, "expected no `$token` on the unbound floor:\n$skipped")
    }
    // Blank lines aside: a gated member leaves the blank line that separated it.
    fun String.text(): String = lines().filter { line -> line.isNotBlank() }.joinToString("\n")
    assertEquals(
      floorOf().text(), structOnly.text(), "expected the floor of the module without the struct",
    )
    val raw = "fun raw(): ByteArray = byteArrayOf(1)"
    listOf(floorOf(point, raw), floorOf(unbound, raw)).forEach { ordinary ->
      listOf("ReadBytes", "NugetBytesNative").forEach { token ->
        assertTrue(token in ordinary, "expected `$token` on the floor:\n$ordinary")
      }
    }
    val erased: String = floorOf(point, "fun chunks(): Flow<ByteArray> = emptyFlow()")
    assertTrue("typeof(byte[])" in erased, "expected the erased bytes arm on the floor:\n$erased")
  }

  /**
   * A nullable struct refused for its own reason is refused for that reason, at a parameter, a
   * return and a property, not as a nullable input: the same code and type its non-null twin gets.
   * So is a nullable enum, interface or runtime class refused for its own.
   */
  @Test
  fun `a nullable refused struct keeps its own skip reason`() {
    val size = "windows.graphics.SizeInt32"
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtnullablerefusal

          class Booth {
            fun title(): String = "Mylo"
            fun take(entry: windows.storage.search.SortEntry?): Boolean = entry != null
            fun give(): windows.storage.search.SortEntry? = null
            var held: windows.storage.search.SortEntry? = null
            fun pad(thickness: microsoft.ui.xaml.Thickness?): Boolean = thickness != null
            fun window(size: $size?): Boolean = size != null
            fun unnamed(state: windows.media.core.MediaSourceState?): Boolean = state != null
            fun closable(closable: windows.foundation.IClosable?): Boolean = closable != null
            fun link(uri: windows.foundation.Uri?): Boolean = uri != null
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(
          TABLE + Triple(size, "STRUCT", "Windows.Graphics.SizeInt32"),
          hidden = mapOf(size to "ACTIVATION", "windows.foundation.Uri" to "ACTIVATION"),
        ),
      ),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    listOf(
      Triple("take", "SKIPPED_WINRT_NON_BLITTABLE_STRUCT", "SortEntry"),
      Triple("give", "SKIPPED_WINRT_NON_BLITTABLE_STRUCT", "SortEntry"),
      Triple("held", "SKIPPED_WINRT_NON_BLITTABLE_STRUCT", "SortEntry"),
      Triple("pad", "SKIPPED_WINRT_UNDECLARED_PROJECTION", "Thickness"),
      Triple("window", "SKIPPED_WINRT_HIDDEN_FROM_CSHARP", "SizeInt32"),
      // The other kinds: an unnamed enum and an interface with no projection to adopt it through.
      Triple("unnamed", "SKIPPED_WINRT_UNNAMED_TYPE", "MediaSourceState"),
      Triple("closable", "SKIPPED_WINRT_UNSUPPORTED_SHAPE", "IClosable"),
      // And a runtime class the table hides.
      Triple("link", "SKIPPED_WINRT_HIDDEN_FROM_CSHARP", "Uri"),
    ).forEach { (member, code, type) ->
      val warning: String? = result.kspWarnings.firstOrNull { "Booth.$member" in it }
      assertTrue(
        warning != null && "[nuget:$code]" in warning && type in warning,
        "expected $code naming $type for Booth.$member; got: $warning",
      )
    }
  }

  /**
   * The base's async and collection shape matrix (`suspend`, `Flow` sources, nested and keyed
   * collections, `Result`, `Any`, `suspend` and collection lambdas, at a class, companion, object,
   * value class, interface, top level and extension) over a struct, mixed with a second one: every
   * member binds, and the C# compiles for both CsWinRT generations and the floor.
   */
  @Test
  fun `every async and collection shape binds for a struct`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to Tier1WinRTAsyncCollectionTest.shapes(
          "SizeInt32",
          "Point",
          "import windows.graphics.SizeInt32\nimport windows.foundation.Point",
          "tier1.winrtstructasync",
        ),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    val skipped: List<String> = result.kspWarnings.filter { "[nuget:SKIPPED_" in it }
    assertTrue(skipped.isEmpty(), "expected every member to bind; skipped=$skipped")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val staged: Tier1Result = Tier1WinRTAsyncCollectionTest.staged(result)
    val gate: String = Tier1WinRTAsyncCollectionTest.GATE
    listOf(gate, "$gate;CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
    val floor: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged, "")
    assertTrue(floor.succeeded, "expected the floor view to compile: ${floor.log}")
  }

  /** ADR-245 decision 13: each struct limit by its exact code; the rest of the class binds. */
  @Test
  fun `a struct with an HSTRING field skips with WINRT_NON_BLITTABLE_STRUCT`() {
    assertSkipped(
      "SKIPPED_WINRT_NON_BLITTABLE_STRUCT",
      "sort",
      "fun sort(): windows.storage.search.SortEntry = error(\"none\")",
    )
  }

  /** C# widens a WinRT `DateTime` to a 16-byte `DateTimeOffset`: same name, other bytes. */
  @Test
  fun `a struct with a nested DateTime skips with WINRT_NON_BLITTABLE_STRUCT`() {
    assertSkipped(
      "SKIPPED_WINRT_NON_BLITTABLE_STRUCT",
      "usage",
      "fun usage(): windows.networking.networkoperators.ProfileUsage = error(\"none\")",
    )
  }

  @Test
  fun `a struct with an IReference field skips with WINRT_NON_BLITTABLE_STRUCT`() {
    assertSkipped(
      "SKIPPED_WINRT_NON_BLITTABLE_STRUCT",
      "progress",
      "fun progress(): windows.web.http.HttpProgress = error(\"none\")",
    )
  }

  @Test
  fun `a list of a non-blittable struct skips with WINRT_NON_BLITTABLE_STRUCT`() {
    assertSkipped(
      "SKIPPED_WINRT_NON_BLITTABLE_STRUCT",
      "sorts",
      "fun sorts(entries: List<windows.storage.search.SortEntry>): Int = entries.size",
    )
  }

  /** An API contract marker carries no value and no `Metadata` adapter to cross through. */
  @Test
  fun `an API contract marker skips with WINRT_UNSUPPORTED_SHAPE`() {
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "contract",
      "fun contract(): windows.foundation.FoundationContract = error(\"none\")",
    )
  }

  @Test
  fun `a struct outside the Windows SDK skips with WINRT_UNDECLARED_PROJECTION`() {
    assertSkipped(
      "SKIPPED_WINRT_UNDECLARED_PROJECTION",
      "thickness",
      "fun thickness(): microsoft.ui.xaml.Thickness = error(\"none\")",
    )
  }

  /**
   * Review of #632: the plugin's table lists structs too (`STRUCT`), and a row marked hidden from
   * C# refuses the struct like any other kind, ahead of the signature that would carry it.
   */
  @Test
  fun `a struct the name table marks hidden skips with WINRT_HIDDEN_FROM_CSHARP`() {
    val size = "windows.graphics.SizeInt32"
    assertSkipped(
      "SKIPPED_WINRT_HIDDEN_FROM_CSHARP",
      "window",
      "fun window(): $size = $size(1, 2)",
      table = nameTable(
        TABLE + Triple(size, "STRUCT", "Windows.Graphics.SizeInt32"),
        hidden = mapOf(size to "ACTIVATION"),
      ),
    )
  }

  /**
   * Review of #632: `ABSENT` (a `Windows.*` type the pinned C# references lack) refuses a struct
   * only after every other refusal, so a non-blittable struct or a contract marker keeps its own
   * code; `ACTIVATION` still refuses first. A CsWinRT-mapped numerics struct is absent from the
   * references by name (it is `System.Numerics.Vector3` there) and still crosses, as `Uri` does.
   */
  @Test
  fun `an ABSENT struct skips after every other refusal and a mapped one still crosses`() {
    val rows: Map<String, Pair<String, String>> = mapOf(
      "windows.graphics.SizeInt32" to ("Windows.Graphics.SizeInt32" to "ABSENT"),
      "windows.storage.search.SortEntry" to ("Windows.Storage.Search.SortEntry" to "ABSENT"),
      "windows.foundation.FoundationContract" to
        ("Windows.Foundation.FoundationContract" to "ABSENT"),
      "windows.foundation.numerics.Vector3" to
        ("Windows.Foundation.Numerics.Vector3" to "ABSENT"),
      "windows.web.http.HttpProgress" to ("Windows.Web.Http.HttpProgress" to "ACTIVATION"),
    )
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtabsent

          class Booth {
            fun title(): String = "Mylo"
            fun window(): windows.graphics.SizeInt32 = windows.graphics.SizeInt32(1, 2)
            fun sorts(entry: windows.storage.search.SortEntry): Int = 0
            fun contract(): windows.foundation.FoundationContract = error("none")
            fun heading(): windows.foundation.numerics.Vector3 = error("none")
            fun progress(): windows.web.http.HttpProgress = error("none")
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(
          TABLE + rows.map { (kotlin, row) -> Triple(kotlin, "STRUCT", row.first) },
          hidden = rows.mapValues { (_, row) -> row.second },
        ),
      ),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    listOf(
      Triple("window", "SKIPPED_WINRT_HIDDEN_FROM_CSHARP", "not public in the pinned"),
      Triple("sorts", "SKIPPED_WINRT_NON_BLITTABLE_STRUCT", "SortEntry"),
      Triple("contract", "SKIPPED_WINRT_UNSUPPORTED_SHAPE", "FoundationContract"),
      Triple("progress", "SKIPPED_WINRT_HIDDEN_FROM_CSHARP", "statics or factory"),
    ).forEach { (member, code, names) ->
      val warning: String? = result.kspWarnings.firstOrNull { "Booth.$member" in it }
      assertTrue(
        warning != null && "[nuget:$code]" in warning && names in warning,
        "expected $code with `$names` for Booth.$member; got: $warning",
      )
    }
    assertTrue(
      result.kspWarnings.none { "Booth.heading" in it },
      "expected the mapped struct to cross; kspWarnings=${result.kspWarnings}",
    )
    assertTrue("$VECTOR Heading()" in code(result.generatedCSharp), "expected Heading to bind")
  }

  private fun assertSkipped(
    code: String,
    member: String,
    declaration: String,
    table: String = nameTable(TABLE),
  ) {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtstructskip

          class Booth {
            fun title(): String = "Mylo"
            $declaration
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to table),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    assertTrue(
      result.kspWarnings.any { warning -> "[nuget:$code]" in warning && "Booth.$member" in warning },
      "expected $code naming Booth.$member; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = code(result.generatedCSharp)
    val pascal: String = member.replaceFirstChar { it.uppercase() }
    assertTrue(" $pascal(" !in cs, "expected `$pascal` absent:\n$cs")
    assertTrue("public string Title()" in cs, "expected the rest of Booth to bind:\n$cs")
  }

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
    val start: Int = kotlin.indexOf("$suffix\"")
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
    const val POINT = "global::Windows.Foundation.Point"
    const val SIZE = "global::Windows.Graphics.SizeInt32"
    const val RANGE = "global::Windows.Media.MediaTimeRange"
    const val VECTOR = "global::System.Numerics.Vector3"
    const val STATS = "global::Windows.Networking.Sockets.BandwidthStatistics"
    const val PROGRESS = "global::Windows.Media.Import.PhotoImportProgress"
    const val VERDICT = "global::Windows.Security.Cryptography.Certificates.ChainValidationResult"

    /** Every position a struct reaches, over a plain, a mapped and a `b1` struct. */
    val source: String =
      """
      package tier1.winrtstruct

      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.MutableStateFlow
      import kotlinx.coroutines.flow.StateFlow
      import kotlinx.coroutines.flow.count
      import kotlinx.coroutines.flow.flowOf
      import windows.foundation.Point
      import windows.foundation.numerics.Vector3
      import windows.graphics.SizeInt32
      import windows.media.MediaTimeRange
      import windows.networking.sockets.BandwidthStatistics

      class Perch(var spot: Point) {
        var window: SizeInt32 = SizeInt32(640, 480)
        var lastNap: MediaTimeRange? = null
        fun title(): String = "Oreo"
        fun area(size: SizeInt32): Int = size.width * size.height
        fun grow(size: SizeInt32): SizeInt32 = size
        fun nap(): MediaTimeRange = error("none")
        fun heading(): Vector3 = error("none")
        fun length(v: Vector3): Float = v.x
        fun stats(): BandwidthStatistics = error("none")
        fun progress(): windows.media.`import`.PhotoImportProgress = error("none")
        fun maybe(): Point? = null
        fun either(spot: Point?): Boolean = spot != null
        fun sizes(): List<SizeInt32> = listOf(window)
        fun total(sizes: List<SizeInt32>): Int = sizes.size
        fun distinct(sizes: Set<SizeInt32>): Set<SizeInt32> = sizes
        fun named(): Map<String, SizeInt32> = mapOf("oreo" to window)
        fun lookup(frames: Map<SizeInt32, String>): String? = frames[window]
        fun maybes(): List<SizeInt32?> = listOf(null, window)
        fun present(sizes: List<SizeInt32?>): Int = sizes.size
        suspend fun later(): SizeInt32 = window
        suspend fun areaLater(size: SizeInt32): Int = size.width
        fun stream(): Flow<SizeInt32> = flowOf(window)
        suspend fun countIn(incoming: Flow<SizeInt32>): Int = incoming.count()
        fun attempt(): Result<SizeInt32> = Result.success(window)
        fun boxed(): Any = window
        fun unbox(value: Any): Int = (value as SizeInt32).width
        fun inspect(look: (SizeInt32) -> Unit) { look(window) }
        fun measure(make: () -> SizeInt32): Int = make().width
        fun measurer(): (SizeInt32) -> Int = { it.width }
        val state: StateFlow<SizeInt32> = MutableStateFlow(window)
        val held: MutableStateFlow<SizeInt32> = MutableStateFlow(window)
        var listener: ((SizeInt32) -> Unit)? = null
      }

      data class Sighting(val at: Point, val name: String)

      @JvmInline
      value class Spot(val at: Point)

      class Easel {
        fun mark(spot: Spot): Spot = spot
      }

      object Registry {
        var origin: Point = Point(0f, 0f)
      }

      interface Watcher {
        fun saw(at: Point): Point
      }

      fun Perch.watch(watcher: Watcher): Point = watcher.saw(spot)

      fun Point.describe(): String = x.toString()
      """.trimIndent()

    val matrix: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Fixture.kt" to source),
        processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }

    /** The same matrix as the Windows producer of a superset module renders it, markers kept. */
    val marked: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Fixture.kt" to source),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(TABLE),
          "nuget.winrtSuperset" to "true",
        ),
        libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }
  }
}
