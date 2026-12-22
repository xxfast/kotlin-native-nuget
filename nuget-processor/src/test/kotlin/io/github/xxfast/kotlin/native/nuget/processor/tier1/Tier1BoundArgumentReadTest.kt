package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * How an export reads its bound arguments (a C# interface's `GCHandle`, a WinRT object's COM
 * pointer) once C# has given them up: under the name Kotlin declared, and in an order that leaves
 * nothing behind when one of the reads throws.
 */
class Tier1BoundArgumentReadTest {

  /**
   * #631 moved the bound read into its own arm and spelled the parameter bare, so a keyword name
   * at a `suspend` or `Flow` position generated `nugetIFeedableValue(object)`.
   */
  @Test
  fun `a keyword or backticked bound argument is read by its backticked name on every route`() {
    val result: Tier1Result = mixed(
      """
        package tier1.keywords

        import bound.menagerie.IFeedable
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.emptyFlow
        import windows.media.core.MediaSource
        import windows.storage.streams.IBuffer

        class Bowl {
          fun serve(`object`: IFeedable, `in`: MediaSource?): Int = 1
          suspend fun feed(`object`: IFeedable, `in`: IFeedable?): Int = 1
          suspend fun play(`object`: MediaSource, `in`: IBuffer?, `the third`: IBuffer): Int = 1
          fun watch(`object`: IFeedable, `in`: MediaSource): Flow<Int> = emptyFlow()
        }

        suspend fun fetch(`class`: MediaSource, `val`: IFeedable): Int = 1
      """.trimIndent(),
    )

    assertTrue(result.kspErrors.isEmpty(), "kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
  }

  /**
   * A COM read can throw (an interface query the C# object fails); a `GCHandle` read cannot. C#
   * has zeroed both by then, so a handle read after the throw is a C# object rooted for good.
   */
  @Test
  fun `a GCHandle argument is read before any COM argument on every route`() {
    val result: Tier1Result = mixed(
      """
        package tier1.order

        import bound.menagerie.IFeedable
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.emptyFlow
        import windows.storage.streams.IBuffer

        class Bowl(first: IBuffer, second: IFeedable) {
          fun serve(first: IBuffer, second: IFeedable): Int = 1
          suspend fun feed(first: IBuffer, second: IFeedable): Int = 1
          fun watch(first: IBuffer, second: IFeedable): Flow<Int> = emptyFlow()
        }

        fun IBuffer.stir(second: IFeedable): Int = 1
        suspend fun IBuffer.stirLater(second: IFeedable): Int = 1
        fun IBuffer.stirring(second: IFeedable): Flow<Int> = emptyFlow()
      """.trimIndent(),
    )

    assertTrue(result.kspErrors.isEmpty(), "kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val exports: List<String> = result.generated.split("@CName(")
      .filter { export -> Regex("""\bsecond\b""") in export }
    assertTrue(exports.size == 9, "expected nine exports with both wires, got ${exports.size}")
    exports.forEach { export ->
      assertTrue(
        export.indexOf("nugetIFeedableValue(") < export.indexOf("IBuffer.wrap("),
        "expected the GCHandle to be read first:\n$export",
      )
    }
  }

  /**
   * Review of #641: an extension property's setter has a receiver and a value, and read the value
   * first whatever its wire, so a COM value that failed its query left the receiver's handle behind.
   */
  @Test
  fun `a setter reads its GCHandle before its COM pointer, whichever one is the receiver`() {
    val result: Tier1Result = mixed(
      """
        package tier1.setters

        import bound.menagerie.IFeedable
        import windows.storage.streams.IBuffer

        @JvmInline value class Dish(val bowl: IBuffer)

        var IFeedable.bowl: IBuffer
          get() = TODO()
          set(value) {}
        var IFeedable.dish: Dish
          get() = TODO()
          set(value) {}
        var IBuffer.owner: IFeedable
          get() = TODO()
          set(value) {}
      """.trimIndent(),
    )

    assertTrue(result.kspErrors.isEmpty(), "kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val setters: List<String> = result.generated.split("@CName(")
      .filter { export -> "nugetIFeedableValue(" in export && "IBuffer.wrap(" in export }
    assertTrue(setters.size == 3, "expected three setters with both wires, got ${setters.size}")
    setters.forEach { export ->
      assertTrue(
        export.indexOf("nugetIFeedableValue(") < export.indexOf("IBuffer.wrap("),
        "expected the GCHandle to be read first:\n$export",
      )
    }
  }

  /** [fixture] in a module that sees both a bound C# interface and the WinRT projections. */
  private fun mixed(fixture: String): Tier1Result {
    val manifest: File = Files.createTempFile("nuget-bound-types-", ".json").toFile()
    manifest.deleteOnExit()
    manifest.writeText(
      """{ "interfaces": [ { "kotlinName": "bound.menagerie.IFeedable", """ +
        """"csharpName": "Test.Menagerie.IFeedable", "implementable": true } ] }""",
    )
    return Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to """
          package bound.menagerie

          import kotlinx.cinterop.COpaquePointer

          interface IFeedable { fun describe(): String }

          internal fun nugetIFeedableValue(handle: COpaquePointer): IFeedable = TODO()
          internal fun nugetIFeedableHandleOut(value: IFeedable): COpaquePointer = TODO()
        """.trimIndent(),
        "Fixture.kt" to fixture,
      ),
      processorOptions = mapOf(
        "nuget.boundTypesManifest" to manifest.absolutePath,
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
  }
}
