package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.CONSUMER_FEEDABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.GATE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.boundRun
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.staged
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 slice 5, the PR #631 review: generated-code findings, each on a module that holds only
 * the shape the finding names, so no other member can mask it.
 */
class Tier1WinRTReviewFixTest {

  /**
   * Review item 4: a bound `Flow` input is the module's only boxed async route. Its `Current` thunk
   * reads `NugetAsyncEnumeration.CurrentBoxed`, so the helper must declare it on both wires, for a
   * nullable element too.
   */
  @Test
  fun `a WinRT Flow input alone still declares CurrentBoxed`() {
    val com: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to flowInputOnly(
          "MediaSource", "import windows.media.core.MediaSource", "tier1.flowincom",
        ),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(com.kspErrors.isEmpty(), "expected no error; kspErrors=${com.kspErrors}")
    val windows: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(com), CSWINRT_STUBS, GATE)
    assertTrue(windows.succeeded, "expected the COM wire to compile under the gate: ${windows.log}")
  }

  /** Review item 4 on the GCHandle wire: a bound C# interface `Flow` input alone. */
  @Test
  fun `a bound interface Flow input alone still declares CurrentBoxed`() {
    val bound: Tier1Result = boundRun(
      flowInputOnly("IFeedable", "import bound.menagerie.IFeedable", "tier1.flowinbound"),
      implementable = true,
    )
    assertTrue(bound.kspErrors.isEmpty(), "expected no error; kspErrors=${bound.kspErrors}")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(bound, CONSUMER_FEEDABLE)
    assertTrue(build.succeeded, "expected the GCHandle wire to compile: ${build.log}")
  }

  /**
   * Review item 5: two WinRT runtime classes share a simple name (`Windows.Media` and
   * `Windows.Media.PlayTo` both declare `PlaybackRateChangeRequestedEventArgs`). Every name keyed
   * by a bound type's simple name must tell them apart: the suspend-lambda End thunks are the only
   * such names (the Begin, Current and delegate names are keyed by wire, the boxers by `typeof`,
   * the box exports by the Kotlin name), so the fixture crosses each position once per type.
   */
  @Test
  fun `two WinRT namesakes get distinct generated names`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf("Fixture.kt" to NAMESAKES),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE + NAMESAKE_ROWS),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(namesakeStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val build: Tier1CSharpBuild =
      Tier1CSharpCompile.compile(staged(result), CSWINRT_STUBS + NAMESAKE_CSWINRT, GATE)
    assertTrue(build.succeeded, "expected the C# to compile under the gate: ${build.log}")
  }

  /**
   * Review item 6: the only WinRT type a module names sits in a member that skips (a suspend lambda
   * whose nested lambda is refused). The classifier still reached it, so the `Any` arms call
   * `NugetWinRT`, and the helper must come with them though no member names a projected type.
   */
  @Test
  fun `a WinRT type only a skipped member names still brings the NugetWinRT helper`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.dangling

          import windows.media.core.MediaSource

          class Parrot {
            fun echo(value: Any?): Any? = value
            fun listen(handler: suspend (MediaSource, () -> Unit) -> Unit) {}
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
    assertTrue(
      result.kspWarnings.any { warning -> "Parrot.listen" in warning },
      "expected `listen` to skip; kspWarnings=${result.kspWarnings}",
    )
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(result), CSWINRT_STUBS, GATE)
    assertTrue(build.succeeded, "expected the C# to compile under the gate: ${build.log}")
  }

  /**
   * Review item 11: a C#-implemented interface whose `Flow` emits a value class over a runtime
   * class. The member keeps its wire code, and the interface's refusal names the value class whose
   * box pair is missing, not a bare runtime class.
   */
  @Test
  fun `a refused bridge slot names the value class it cannot carry`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.watcher

          import kotlinx.coroutines.flow.Flow
          import windows.media.core.MediaSource

          @JvmInline value class Reel(val source: MediaSource)
          interface Watcher { fun watch(): Flow<Reel>; fun ping(): Int }
          class Booth { fun seat(watcher: Watcher): Int = watcher.ping() }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(
      result.kspWarnings.any { warning ->
        "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE] Skipping Watcher.watch:" in warning
      },
      "expected the member to keep its wire code; kspWarnings=${result.kspWarnings}",
    )
    val bridge: String = result.kspWarnings.single { warning ->
      "[nuget:SKIPPED_UNIMPLEMENTABLE_INTERFACE] Skipping tier1.watcher.Watcher:" in warning
    }
    assertTrue(
      "`Reel`, a value class over a WinRT runtime class" in bridge &&
        "emits a WinRT runtime class" !in bridge,
      "expected the refusal to name the value class:\n$bridge",
    )
  }

  /**
   * Review item 1: an erased COM read takes its pointer lazily, in the unbox export, and a closed
   * reference throws there. Both COM unbox exports carry an error slot on both halves, so the throw
   * reaches C# as an exception instead of escaping `@CName`. The GCHandle wire's read cannot
   * throw and keeps its one-parameter shape.
   */
  @Test
  fun `a COM unbox reports a throw through an error slot on both halves`() {
    val com: Tier1Result = Tier1WinRTAsyncCollectionTest.com
    listOf("_bound_windows_media_core_MediaSource_unbox", "_winrt_try_unbox").forEach { export ->
      val kotlin: String = kotlinExport(com.generated, export)
      listOf("errorOut: COpaquePointer?", "catch (e: Throwable)", "buildError(e").forEach { part ->
        assertTrue(part in kotlin, "expected `$part` in the Kotlin export:\n$kotlin")
      }
    }
    val cs: String = com.generatedCSharp
    val entries: List<String> =
      listOf("_bound_windows_media_core_MediaSource_unbox\")]", "_winrt_try_unbox\")]")
    entries.forEach { entry ->
      val lines: List<String> = cs.lines()
      val at: Int = lines.indexOfFirst { line -> entry in line }
      assertTrue(
        at >= 0 && lines[at + 1].trimEnd().endsWith("(IntPtr handle, out IntPtr error);"),
        "expected the `$entry` import to carry an error slot:\n$cs",
      )
    }
    val readAny: String = cs.substring(cs.indexOf("internal static object? ReadAny("))
    val miss: String = readAny.substring(0, readAny.indexOf("Native_box_kind(handle)"))
    val thrown: Int = miss.indexOf("throw NugetErrorNative.BuildException(")
    assertTrue(
      thrown in 0 until miss.indexOf("AdoptObject<object>("),
      "expected `ReadAny` to throw the unbox error before it reads a hit:\n$miss",
    )
    assertTrue(
      "Native_dispose(handle);" in miss.substring(miss.indexOf("Native_winrt_try_unbox"), thrown),
      "expected `ReadAny` to release the box before it throws:\n$miss",
    )
    val bound: String = Tier1WinRTAsyncCollectionTest.bound.generatedCSharp
    assertTrue(
      Regex("""_unbox(_\d+)?\(IntPtr handle\);""").containsMatchIn(bound),
      "expected the GCHandle unbox to keep its shape:\n$bound",
    )
    listOf(GATE, "$GATE;CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(com), CSWINRT_STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /** The `@CName` function whose C name ends with [suffix], up to the next annotation. */
  private fun kotlinExport(kotlin: String, suffix: String): String {
    val start: Int = kotlin.indexOf("$suffix\")")
    assertTrue(start >= 0, "expected an export ending `$suffix`:\n$kotlin")
    val next: Int = kotlin.indexOf("@CName(", start)
    val end: Int = if (next < 0) kotlin.length else next
    return kotlin.substring(start, end)
  }

  private companion object {
    const val MEDIA_ARGS: String = "Windows.Media.PlaybackRateChangeRequestedEventArgs"
    const val PLAY_TO_ARGS: String = "Windows.Media.PlayTo.PlaybackRateChangeRequestedEventArgs"

    val NAMESAKE_ROWS: List<Triple<String, String, String>> = listOf(
      Triple("windows.media.PlaybackRateChangeRequestedEventArgs", "RUNTIME_CLASS", MEDIA_ARGS),
      Triple(
        "windows.media.playto.PlaybackRateChangeRequestedEventArgs", "RUNTIME_CLASS", PLAY_TO_ARGS,
      ),
    )

    val NAMESAKE_CSWINRT: String = """

      namespace Windows.Media { public sealed class PlaybackRateChangeRequestedEventArgs { } }
      namespace Windows.Media.PlayTo
      {
          public sealed class PlaybackRateChangeRequestedEventArgs { }
      }
    """.trimIndent()

    val NAMESAKES: String = """
      package tier1.namesake

      import kotlinx.coroutines.flow.Flow
      import windows.media.PlaybackRateChangeRequestedEventArgs
      import windows.media.playto.PlaybackRateChangeRequestedEventArgs as PlayToArgs

      class Player {
        fun onRate(read: suspend () -> PlaybackRateChangeRequestedEventArgs) {}
        fun onPlayToRate(read: suspend () -> PlayToArgs) {}
        fun onRateSeen(seen: suspend (PlaybackRateChangeRequestedEventArgs) -> Unit) {}
        fun onPlayToRateSeen(seen: suspend (PlayToArgs) -> Unit) {}
        suspend fun rates(input: Flow<PlaybackRateChangeRequestedEventArgs>): Int = 0
        suspend fun playToRates(input: Flow<PlayToArgs>): Int = 0
      }
    """.trimIndent()

    /** The usual stubs plus the two namesakes, as `kotlin-winrt` declares runtime classes. */
    val namesakeStubs: File by lazy {
      fun runtimeClass(pkg: String, winrt: String, iid: String): String = """
        package $pkg

        import io.github.composefluent.winrt.runtime.IInspectableReference
        import io.github.composefluent.winrt.runtime.WinRTObjectBase
        import io.github.composefluent.winrt.runtime.WinRTTypeHandle
        import io.github.composefluent.winrt.runtime.WindowsRuntimeType

        @WindowsRuntimeType(guidSignature = "rc($winrt;{$iid})")
        class PlaybackRateChangeRequestedEventArgs internal constructor() : WinRTObjectBase() {
          companion object Metadata {
            const val TYPE_NAME: String = "$winrt"

            val TYPE_HANDLE: WinRTTypeHandle = WinRTTypeHandle()

            fun wrap(instance: IInspectableReference): PlaybackRateChangeRequestedEventArgs =
              PlaybackRateChangeRequestedEventArgs()
          }
        }
      """.trimIndent()
      Tier1DependencyLibrary.compile(
        mapOf("Runtime.kt" to Tier1WinRTRuntimeClassTest.RUNTIME) +
          Tier1WinRTRuntimeClassTest.projections(annotated = true) +
          mapOf(
            "MediaArgs.kt" to runtimeClass(
              "windows.media", MEDIA_ARGS, "2ce2f1d4-bcbc-4a7b-a2a2-a5d1c2f8a3e1",
            ),
            "PlayToArgs.kt" to runtimeClass(
              "windows.media.playto", PLAY_TO_ARGS, "0f84e1a2-6b47-4a8c-9e3d-5c2b7d9f1a04",
            ),
          ),
      )
    }

    /** A module whose only async route is a `Flow` of [type] passed in, plain and nullable. */
    fun flowInputOnly(type: String, imports: String, pkg: String): String = """
      package $pkg

      $imports
      import kotlinx.coroutines.flow.Flow

      class Counter {
        suspend fun count(input: Flow<$type>): Int = 0
        suspend fun countMaybe(input: Flow<$type?>): Int = 0
      }
    """.trimIndent()
  }
}
