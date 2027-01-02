package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.HIDDEN
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 slice 7 (decision 7): a `kotlin-winrt` enum (`value class ChainValidationResult(override
 * val abiValue: Int) : WinRTInt32EnumValue`, a `u4` flags enum over `UInt`) is ADR-014's value
 * class on the Kotlin side and the CsWinRT enum on the C# side, spelled with a cast where a record
 * struct is spelled with `new V(v)` and `v.Value`. Every position an `Int` value class reaches, it
 * reaches; the erased ones (`Any`, collections, `Flow`, `suspend`, lambdas) through two generated
 * exports per enum and gated `Factories`/`Boxers`/`KotlinTypes` rows, because there the compiler
 * catches no miss.
 *
 * And a WinRT `HRESULT` (`WinRTRuntimeException.hResult`) crosses to C# in the ADR-177 mapped-type
 * key, so C# builds the exception CsWinRT gives a C# caller of the same API.
 */
class Tier1WinRTEnumTest {

  @Test
  fun `an enum binds at every position with no processor error and both halves compile`() {
    assertTrue(matrix.kspErrors.isEmpty(), "expected no error; kspErrors=${matrix.kspErrors}")
    assertTrue(matrix.compiledClean, "expected the Kotlin to compile: ${matrix.compileErrors}")
    val skipped: List<String> = matrix.kspWarnings.filter { warning ->
      "[nuget:SKIPPED_" in warning && "tier1.winrtenum." in warning
    }
    assertTrue(skipped.isEmpty(), "expected every member to bind: $skipped")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(matrix, CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  @Test
  fun `C# spells the CsWinRT enum at every position`() {
    val cs: String = code(matrix.generatedCSharp)
    listOf(
      "public Inspector($VERDICT verdict)",
      "public $VERDICT Verdict",
      "public $ATTRIBUTES Attributes",
      "public $VERDICT? Last",
      "public bool Check($VERDICT result)",
      "public $VERDICT Next()",
      "public $VERDICT? Maybe()",
      "public int Either($VERDICT? result)",
      "public $ATTRIBUTES Combine($ATTRIBUTES a, $ATTRIBUTES b)",
      "public $ATTRIBUTES? Flags()",
      "public IReadOnlyList<$VERDICT> History()",
      "public int Count(IReadOnlyList<$VERDICT> results)",
      "public IReadOnlySet<$VERDICT> Distinct(IReadOnlySet<$VERDICT> results)",
      "public IReadOnlyDictionary<string, $VERDICT> ByName()",
      "public int Tally(IReadOnlyDictionary<$VERDICT, int> results)",
      "public IReadOnlyList<$VERDICT?> Maybes()",
      "public IReadOnlyList<$ATTRIBUTES> Masks()",
      "public Task<$VERDICT> LaterAsync(",
      "public Task<bool> JudgeAsync($VERDICT result",
      "public KotlinFlow<$VERDICT> Stream()",
      "public object Boxed()",
      "public int Unbox(object value)",
      "public void Inspect(Action<$VERDICT> look)",
      "public int Decide(Func<$VERDICT> make)",
      "public Func<$VERDICT, bool> Judge()",
      "public Certificate($VERDICT verdict, int serial)",
      "public static $VERDICT Standing",
      "$VERDICT Audit($VERDICT result);",
      "public static string Describe(this $VERDICT receiver)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    val resultOverEnum = Regex("""public \S*Result<\S*${Regex.escape(VERDICT)}>\S* Attempt\(\)""")
    val attemptBinds: Boolean = resultOverEnum.containsMatchIn(cs) ||
      "public $VERDICT Attempt()" in cs
    assertTrue(attemptBinds, "expected `Attempt` to bind over the enum:\n$cs")
  }

  /**
   * ADR-245 decision 7: the C# value is the enum, so a read casts the wire value to it and a write
   * casts it back, `int` for an `i4` enum and `uint` for a `u4` one. A record struct's `new V(v)`
   * and `v.Value` do not compile on an enum, which is how the loud sites were found.
   */
  @Test
  fun `the wire value is cast to and from the enum`() {
    val cs: String = code(matrix.generatedCSharp)
    val check: String = member(cs, "Check(")
    assertTrue("(int)result" in check, "expected `(int)result`:\n$check")
    val next: String = member(cs, "Next(")
    assertTrue("($VERDICT)" in next, "expected the cast in Next:\n$next")
    val combine: String = member(cs, "Combine(")
    assertTrue("(uint)a" in combine && "($ATTRIBUTES)" in combine, "expected uint casts:\n$combine")
    listOf(
      "new $VERDICT(",
      "new $ATTRIBUTES(",
      ".AbiValue",
      "$VERDICT.NugetUnbox",
      "$VERDICT.NugetBox",
    ).forEach { absent -> assertTrue(absent !in cs, "expected no `$absent`:\n$cs") }
  }

  /**
   * ADR-245 decision 7, the erased positions: per reached enum a box export (`abiValue` in, the
   * public constructor) and an unbox export (the boxed value's `abiValue`), never the Kotlin
   * ordinal, and C# `Factories`, `Boxers` and `KotlinTypes` rows calling them, each in a `winrt`
   * region so only the Windows branch sees the enum.
   */
  @Test
  fun `each reached enum gets a box and an unbox export and gated erased rows`() {
    val kotlin: String = matrix.generated
    val verdictKey = "windows_security_cryptography_certificates_ChainValidationResult"
    val box: String = export(kotlin, "__winrt_enum_${verdictKey}_box")
    assertTrue(
      "windows.security.cryptography.certificates.ChainValidationResult(" in box,
      "expected the box to construct the enum:\n$box",
    )
    val unbox: String = export(kotlin, "__winrt_enum_${verdictKey}_unbox")
    assertTrue(".abiValue" in unbox, "expected the unbox to read abiValue:\n$unbox")
    assertTrue("ordinal" !in unbox, "expected no ordinal:\n$unbox")
    val flags: String = export(kotlin, "__winrt_enum_windows_storage_FileAttributes_unbox")
    assertTrue("UInt" in flags, "expected a u4 enum to unbox to UInt:\n$flags")

    val cs: String = marked.generatedCSharp
    listOf(
      "[typeof($VERDICT)] = static handle =>",
      "[typeof($VERDICT)] = static value =>",
      "[\"windows.security.cryptography.certificates.ChainValidationResult\"] = static handle =>",
      "[typeof($ATTRIBUTES)] = static handle =>",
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
   * ADR-245 decision 7 on the `Flow` route: Kotlin boxes each emission's raw value and C# reads it
   * as that raw value and casts, so the two halves agree on the element without a box pair; a
   * `Flow` argument's element crosses as the enum's own box (`Wrap<E>`, the `Boxers` row), which
   * Kotlin reads back as the enum.
   */
  @Test
  fun `a Flow element crosses as its raw value out and as its own box in`() {
    val kotlin: String = matrix.generated
    val collect: String = export(kotlin, "__inspector_stream_collect")
    assertTrue(
      "NugetHandles.retain((value).abiValue as Any)" in collect,
      "expected the emission boxed as its raw value:\n$collect",
    )
    val countIn: String = export(kotlin, "__inspector_countIn_async")
    val unboxed = "as windows.security.cryptography.certificates.ChainValidationResult)"
    assertTrue(unboxed in countIn, "expected each argument element read as the enum:\n$countIn")
    val cs: String = matrix.generatedCSharp
    val read = "read: static h => ($VERDICT)(NugetMarshal.FromHandle<int>(h))"
    assertTrue(read in cs, "expected `$read` in the C#")
  }

  /** ADR-245 decision 12: a member whose only WinRT type is an enum is experimental too. */
  @Test
  fun `a member naming only an enum is experimental`() {
    val cs: String = matrix.generatedCSharp
    listOf("public bool Check(", "public $VERDICT Next()", "public $ATTRIBUTES Attributes")
      .forEach { head -> assertTrue(experimental(cs, head), "expected `$head` experimental") }
    assertTrue(!experimental(cs, "public string Title()"), "expected `Title` not experimental")
  }

  /** ADR-246 rule (a): the floor carries no enum and compiles with no projection. */
  @Test
  fun `the marked matrix compiles on every gate branch and the floor drops every enum`() {
    val floor: String = floorText(marked.generatedCSharp)
    // The spelled CsWinRT types; a receiver holder (`ChainValidationResultExtensions`) is named
    // from Kotlin and gated whole by the plugin once the Linux producer lacks it (rule (b)).
    listOf(VERDICT, ATTRIBUTES).map { it.removePrefix("global::") }.forEach { token ->
      assertTrue(token !in code(floor), "expected no `$token` on the floor:\n$floor")
    }
    assertTrue("public string Title()" in floor, "expected the plain member to stay:\n$floor")
    gatedBranchBuilds(marked, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /** ADR-245 decision 13: each enum limit by its exact code; the rest of the class binds. */
  @Test
  fun `an enum the table does not list skips with WINRT_UNNAMED_TYPE`() {
    assertSkipped(
      "SKIPPED_WINRT_UNNAMED_TYPE",
      "state",
      "fun state(): windows.media.core.MediaSourceState = error(\"none\")",
    )
  }

  @Test
  fun `an enum outside the Windows SDK skips with WINRT_UNDECLARED_PROJECTION`() {
    assertSkipped(
      "SKIPPED_WINRT_UNDECLARED_PROJECTION",
      "visibility",
      "fun visibility(): microsoft.ui.xaml.Visibility = error(\"none\")",
    )
  }

  /**
   * ADR-245 decision 1: an enum names itself in its signature, and the table must agree. A
   * mismatch is a build error naming both, as for a runtime class.
   */
  @Test
  fun `a name table that disagrees with the enum signature is an error naming both`() {
    val verdict = "windows.security.cryptography.certificates.ChainValidationResult"
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtenummismatch

          import $verdict

          class Booth {
            fun verdict(): ChainValidationResult = error("none")
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(
          TABLE.filterNot { it.first == verdict } +
            Triple(verdict, "ENUM", "Windows.Security.Cryptography.Certificates.Verdict"),
        ),
      ),
      libraries = listOf(winrtStubs),
    )
    assertTrue(
      result.kspErrors.any { error ->
        "Windows.Security.Cryptography.Certificates.Verdict" in error &&
          "Windows.Security.Cryptography.Certificates.ChainValidationResult" in error
      },
      "expected an error naming both names; kspErrors=${result.kspErrors}",
    )
  }

  /**
   * ADR-245 decision 7, the `HRESULT`: in a `kotlin-winrt` module the generated `nugetMappedType`
   * keys any `WinRTRuntimeException` by its `HRESULT` (an `WinRTObjectDisposedException` with none
   * by `RO_E_CLOSED`), after this library's exported classes and before the rows.
   */
  @Test
  fun `nugetMappedType keys a WinRT exception by its HRESULT`() {
    val kotlin: String = matrix.generated
    val start: Int = kotlin.indexOf("fun nugetMappedType(")
    assertTrue(start >= 0, "expected nugetMappedType:\n$kotlin")
    val body: String = kotlin.substring(start, kotlin.indexOf("\n}\n", start))
    listOf(
      "io.github.composefluent.winrt.runtime.WinRTRuntimeException",
      "io.github.composefluent.winrt.runtime.WinRTObjectDisposedException",
      "\"winrt:hresult:\"",
      "-2147483629",
      "nugetRowType(t)",
    ).forEach { expected -> assertTrue(expected in body, "expected `$expected`:\n$body") }
  }

  /**
   * Review of #633 (item 4): only a failure code is keyed. A `WinRTRuntimeException` built with a
   * success `HRESULT` (`HResult(0)` is legal) falls through to the rows, as any other exception.
   */
  @Test
  fun `nugetMappedType keys only a failure HRESULT`() {
    val kotlin: String = matrix.generated
    val start: Int = kotlin.indexOf("fun nugetMappedType(")
    val body: String = kotlin.substring(start, kotlin.indexOf("\n}\n", start))
    assertTrue(") < 0 ->" in body, "expected the arm to test for a failure code:\n$body")
  }

  /**
   * Review of #633 (items 3, 4, 7): C# builds the exception for the key Kotlin sent from its own
   * table of the codes CsWinRT special-cases, with Kotlin's message, the Kotlin cause chain below
   * it, and the `HRESULT` set. Never CsWinRT's lookup, which hands back whatever exception the
   * thread's restricted error info holds when its code matches, an object that belongs to someone
   * else. The table names no WinRT type, so it renders in every module outside every region: the
   * floor maps a WinRT failure too, and both producers of a superset module render it alike.
   */
  @Test
  fun `C# maps the HRESULT key from its own table on every branch`() {
    val cs: String = marked.generatedCSharp
    listOf(
      "\"winrt:hresult:\"",
      "Data[\"KotlinType\"]",
      "Data[\"KotlinStackTrace\"]",
      "new global::System.ObjectDisposedException(message, inner)",
      "new global::System.ArgumentOutOfRangeException(message, inner)",
      "new global::System.Runtime.InteropServices.COMException(message, inner)",
      "HResult = hr",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#") }
    listOf("WinRT.ExceptionHelpers", "RestrictedErrorInfoExceptionMarshaller", "GetExceptionForHR")
      .forEach { absent -> assertTrue(absent !in cs, "expected no `$absent` in the C#") }
    val build: String = cs.substring(cs.indexOf("internal static Exception BuildException("))
      .substringBefore("\n        }\n")
    assertTrue(
      "MapHResult(mappedType, kotlinType, msg, stackTrace, inner)" in build,
      "expected BuildException to map with the message and the causes:\n$build",
    )
    val causes: String = cs.substring(cs.indexOf("private static Exception? BuildCauses("))
      .substringBefore("\n        }\n")
    assertTrue(
      "MapHResult(causeMapped, causeType, causeMsg, causeStack, inner)" in causes,
      "expected BuildCauses to map with the message and the chain below:\n$causes",
    )
    val floor: String = floorText(cs)
    listOf("Exception? MapHResult(", "MapHResult(mappedType", "MapHResult(causeMapped")
      .forEach { line -> assertTrue(line in floor, "expected `$line` on the floor") }
  }

  /**
   * ADR-246 decision 2: the option `nuget.winrtSuperset` alone changes only markers, so the
   * mapping renders the same in the Linux producer of a superset module and in a module with no
   * option at all; only the Kotlin arm that keys the failure needs `kotlin-winrt`.
   */
  @Test
  fun `every producer renders the same mapping`() {
    val linux: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to "package tier1.winrtfloor\n\nfun title(): String = \"Mylo\"\n",
      ),
      processorOptions = mapOf("nuget.winrtSuperset" to "true"),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue("Exception? MapHResult(" in linux.generatedCSharp, "expected the Linux mapping")
    assertTrue("WinRTRuntimeException" !in linux.generated, "expected no HRESULT arm in Kotlin")
    val plain: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to "package tier1.winrtnone\n\nfun title(): String = \"Mylo\"\n",
      ),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue("Exception? MapHResult(" in plain.generatedCSharp, "expected the plain mapping")
  }

  /**
   * Review of #633 (item 1): a value class over a `kotlin-winrt` enum rides the enum's wire at
   * every position the value-class route reaches, so C# unwraps the struct to the enum and casts
   * that, never reading a property the CsWinRT enum does not have.
   */
  @Test
  fun `a value class over an enum binds at every value-class position and compiles`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtenumtagged

          import windows.security.cryptography.certificates.ChainValidationResult

          @JvmInline
          value class Tagged(val value: ChainValidationResult)

          class Ledger(var tagged: Tagged) {
            var maybe: Tagged? = null
            fun raw(tagged: Tagged): Int = tagged.value.abiValue
            fun make(raw: Int): Tagged = Tagged(ChainValidationResult(raw))
            fun maybeRaw(tagged: Tagged?): Int = tagged?.value?.abiValue ?: -1
            fun maybeMake(present: Boolean): Tagged? = if (present) tagged else null
            fun all(): List<Tagged> = listOf(tagged)
            fun count(items: List<Tagged>): Int = items.size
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
    val skipped: List<String> = result.kspWarnings.filter { warning ->
      "[nuget:SKIPPED_" in warning && "tier1.winrtenumtagged." in warning
    }
    assertTrue(skipped.isEmpty(), "expected every member to bind: $skipped")
    assertTrue(".AbiValue" !in code(result.generatedCSharp), "expected no `.AbiValue`")
    gatedBranchBuilds(result, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * Review of #633 (items 2 and 5): an enum's erased rows come with a member that binds and names
   * it, never with classification alone. A member skipped for another of its types classified the
   * enum on the way, wherever the enum sits in it, and must leave no `typeof` row behind: one the
   * consumer's projection lacks would fail its build for a member it never got. And `Any` carries
   * an enum only where a bound member names it: here none does, so `Boxed()` reaches C# as an
   * opaque `KotlinObject`, and a C# enum passed to `Raw` reaches Kotlin as a managed object. The
   * enum a bound member does name in the same module keeps its rows.
   */
  @Test
  fun `an enum no bound member names gets no erased rows`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtenumunbound

          import windows.media.core.MediaSourceState
          import windows.security.cryptography.certificates.ChainValidationResult
          import windows.storage.FileAttributes

          class Desk {
            fun title(): String = "Mylo"
            fun attributes(): FileAttributes = FileAttributes.Archive
            fun boxed(): Any = ChainValidationResult.Revoked
            fun raw(value: Any): Int = (value as ChainValidationResult).abiValue
            fun first(verdict: ChainValidationResult, state: MediaSourceState): Int = 0
            fun second(state: MediaSourceState, verdict: ChainValidationResult): Int = 0
            fun returned(state: MediaSourceState): ChainValidationResult = error("none")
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
    listOf("first", "second", "returned").forEach { member ->
      assertTrue(
        result.kspWarnings.any { "[nuget:SKIPPED_WINRT_UNNAMED_TYPE]" in it && "Desk.$member" in it },
        "expected Desk.$member skipped; kspWarnings=${result.kspWarnings}",
      )
    }
    val cs: String = code(result.generatedCSharp)
    assertTrue("public object Boxed()" in cs, "expected the Any members to bind:\n$cs")
    assertTrue(VERDICT !in cs, "expected no row naming the enum:\n$cs")
    val kept = "[typeof($ATTRIBUTES)] = static handle =>"
    assertTrue(kept in cs, "expected the bound enum's `$kept` row:\n$cs")
    gatedBranchBuilds(result, CSWINRT_STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * Review of #633 (item 2), modelled: the CsWinRT 3.0 `10.0.26100` reference projects no
   * `Windows.Devices.AllJoyn` (verified with the real reference by the review: CS0234), so an
   * AllJoyn enum spelled on the 3.0 branch fails the consumer's build. Tier 1 restores no package,
   * so the stub below stands in for that reference by dropping the namespace under `CSWINRT3_0`.
   * The plugin marks the row `ABSENT` (review of #632: not in the pinned references' public
   * types), and the enum takes slice 6's hidden gate after its own refusals.
   */
  @Test
  fun `an enum the CsWinRT 3 projection lacks leaves the 3 branch compiling`() {
    val alljoyn = "windows.devices.alljoyn.AllJoynAuthenticationMechanism"
    val projection: File = Tier1DependencyLibrary.compile(
      mapOf(
        "AllJoyn.kt" to """
          package windows.devices.alljoyn

          import io.github.composefluent.winrt.runtime.WinRTInt32EnumValue
          import io.github.composefluent.winrt.runtime.WindowsRuntimeType

          @JvmInline
          @WindowsRuntimeType(guidSignature = "enum(Windows.Devices.AllJoyn.AllJoynAuthenticationMechanism;i4)")
          value class AllJoynAuthenticationMechanism(override val abiValue: Int) : WinRTInt32EnumValue
        """.trimIndent(),
      ),
      dependencies = listOf(winrtStubs),
    )
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtenumalljoyn

          import windows.devices.alljoyn.AllJoynAuthenticationMechanism

          class Bus {
            fun title(): String = "Mylo"
            fun echo(value: AllJoynAuthenticationMechanism): AllJoynAuthenticationMechanism = value
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(
          TABLE + Triple(alljoyn, "ENUM", "Windows.Devices.AllJoyn.AllJoynAuthenticationMechanism"),
          hidden = HIDDEN + (alljoyn to "ABSENT"),
        ),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, projection, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(
      result.kspWarnings.any { warning ->
        "[nuget:SKIPPED_WINRT_HIDDEN_FROM_CSHARP]" in warning && "Bus.echo" in warning &&
          "not public in the pinned C# Windows SDK references" in warning
      },
      "expected Bus.echo skipped as ABSENT; kspWarnings=${result.kspWarnings}",
    )
    val stubs: String = CSWINRT_STUBS + """

      #if !CSWINRT3_0
      namespace Windows.Devices.AllJoyn { public enum AllJoynAuthenticationMechanism { None = 0 } }
      #endif
    """.trimIndent()
    gatedBranchBuilds(result, stubs).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  private fun assertSkipped(code: String, member: String, declaration: String) {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtenumskip

          class Booth {
            fun title(): String = "Mylo"
            $declaration
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
      libraries = listOf(winrtStubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    assertTrue(
      result.kspWarnings.any { warning ->
        "[nuget:$code]" in warning && "Booth.$member" in warning
      },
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
    const val VERDICT = "global::Windows.Security.Cryptography.Certificates.ChainValidationResult"
    const val ATTRIBUTES = "global::Windows.Storage.FileAttributes"

    /** Every position an `Int` value class reaches, over an `i4` enum and a `u4` flags enum. */
    val source: String =
      """
      package tier1.winrtenum

      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.MutableStateFlow
      import kotlinx.coroutines.flow.StateFlow
      import kotlinx.coroutines.flow.count
      import kotlinx.coroutines.flow.flowOf
      import windows.security.cryptography.certificates.ChainValidationResult
      import windows.storage.FileAttributes

      class Inspector(var verdict: ChainValidationResult) {
        var attributes: FileAttributes = FileAttributes.Normal
        var last: ChainValidationResult? = null
        fun title(): String = "Oreo"
        fun check(result: ChainValidationResult): Boolean = result == verdict
        fun next(): ChainValidationResult = ChainValidationResult.Revoked
        fun maybe(): ChainValidationResult? = last
        fun either(result: ChainValidationResult?): Int = result?.abiValue ?: -1
        fun combine(a: FileAttributes, b: FileAttributes): FileAttributes = a or b
        fun flags(): FileAttributes? = null
        fun history(): List<ChainValidationResult> = listOf(verdict)
        fun count(results: List<ChainValidationResult>): Int = results.size
        fun distinct(results: Set<ChainValidationResult>): Set<ChainValidationResult> = results
        fun byName(): Map<String, ChainValidationResult> = mapOf("oreo" to verdict)
        fun tally(results: Map<ChainValidationResult, Int>): Int = results.size
        fun maybes(): List<ChainValidationResult?> = listOf(null, verdict)
        fun countMaybes(results: List<ChainValidationResult?>): Int = results.count { it != null }
        fun masks(): List<FileAttributes> = listOf(attributes)
        suspend fun later(): ChainValidationResult = verdict
        suspend fun judge(result: ChainValidationResult): Boolean = result == verdict
        fun stream(): Flow<ChainValidationResult> = flowOf(verdict)
        fun attempt(): Result<ChainValidationResult> = Result.success(verdict)
        fun boxed(): Any = verdict
        fun unbox(value: Any): Int = (value as ChainValidationResult).abiValue
        fun inspect(look: (ChainValidationResult) -> Unit) { look(verdict) }
        fun decide(make: () -> ChainValidationResult): Int = make().abiValue
        fun judge(): (ChainValidationResult) -> Boolean = { it == verdict }
        val state: StateFlow<ChainValidationResult> = MutableStateFlow(verdict)
        val held: MutableStateFlow<ChainValidationResult> = MutableStateFlow(verdict)
        val heldMaybe: MutableStateFlow<ChainValidationResult?> = MutableStateFlow(null)
        suspend fun countIn(incoming: Flow<ChainValidationResult>): Int = incoming.count()
        var listener: ((ChainValidationResult) -> Unit)? = null
      }

      data class Certificate(val verdict: ChainValidationResult, val serial: Int)

      object Registry {
        var standing: ChainValidationResult = ChainValidationResult.Success
      }

      interface Auditor {
        fun audit(result: ChainValidationResult): ChainValidationResult
      }

      fun Inspector.run(auditor: Auditor): ChainValidationResult = auditor.audit(verdict)

      fun ChainValidationResult.describe(): String = abiValue.toString()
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
