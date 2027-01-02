package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.ForwardPackageProducer
import io.github.xxfast.kotlin.native.nuget.stageForwardInterop
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.GATE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.staged
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-246 amendment: what a gated member leaves behind on a branch without the projection. The
 * scope an async member runs on, the abstract member an override implements, and a sibling that
 * only shares a gated member's name each broke the `net10.0` compile, or the comparison with a
 * producer that has no such member.
 */
class Tier1WinRTMemberSupportTest {
  private val base: Map<String, String> =
    mapOf("nuget.rootPackage" to "tier1.support", "nuget.winrtSuperset" to "true")

  private fun windows(source: String): Tier1Result = Tier1Harness.run(
    sources = mapOf("Fixture.kt" to source),
    processorOptions = base + ("nuget.winrtNames" to nameTable(TABLE)),
    libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
  )

  private fun linux(source: String): Tier1Result = Tier1Harness.run(
    sources = mapOf("Fixture.kt" to source),
    processorOptions = base,
    libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
  )

  private fun producer(rid: String, result: Tier1Result): ForwardPackageProducer {
    assertTrue(result.kspErrors.isEmpty(), result.kspErrors.joinToString("\n"))
    val dir: File = Files.createTempDirectory("support-$rid").toFile()
    File(dir, "Interop.cs").writeText(result.generatedCSharp)
    val abi: String =
      result.generatedFiles.entries.first { it.key.endsWith("ForwardAbi.json") }.value
    File(dir, "ForwardAbi.json").writeText(abi)
    return ForwardPackageProducer(rid, dir)
  }

  private fun assertCompiles(result: Tier1Result) {
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    listOf(GATE to CSWINRT_STUBS, "$GATE;CSWINRT3_0" to CSWINRT_STUBS, "" to "")
      .forEach { (defines, stubs) ->
        val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(result), stubs, defines)
        assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
      }
  }

  private val common: String = """
    package tier1.support

    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.MutableStateFlow
    import kotlinx.coroutines.flow.StateFlow

    class Player(val name: String) {
      fun title(): String = name
      //windows suspend fun load(): windows.media.core.MediaSource = TODO()
    }

    open class Deck(val name: String) {
      //windows val level: MutableStateFlow<windows.media.core.MediaSource> = TODO()
    }

    class Tape(name: String) : Deck(name) {
      fun side(): Int = 1
    }

    abstract class Source {
      abstract fun length(): Int
      //windows val hot: StateFlow<windows.media.core.MediaSource> = TODO()
    }

    sealed class Shelf {
      class Top(val n: Int) : Shelf() {
        //windows suspend fun load(): windows.media.core.MediaSource = TODO()
      }
      class Low(val n: Int) : Shelf()
    }

    sealed class Rack {
      fun count(): Int = 1
      //windows fun reels(): Flow<windows.media.core.MediaSource> = TODO()
      class One(val n: Int) : Rack()
    }

    class Mixed(val name: String) {
      suspend fun nap(): Int = 1
      //windows suspend fun load(): windows.media.core.MediaSource = TODO()
    }
  """.trimIndent()

  /**
   * Every async member of `Player`, `Deck`, `Source`, `Shelf.Top` and `Rack` is Windows-only, so
   * the other producer renders none of them with a scope. `Mixed` naps everywhere and keeps its.
   */
  @Test
  fun `a scope only WinRT members need is gated with them`() {
    val windows: Tier1Result = windows(common.replace("//windows ", ""))
    val linux: Tier1Result = linux(common)
    val text: String = stageForwardInterop(
      listOf(producer("linux-x64", linux), producer("win-x64", windows)),
      superset = true,
      gateBuild = 19041,
    ).text
    assertTrue("#if $GATE" in text, "expected a gate in:\n$text")
    val floor: String = floorText(windows.generatedCSharp)
    listOf(
      "public class Player : IDisposable, INugetHandle",
      "public class Deck : IDisposable, INugetHandle",
      "public abstract class Source : IDisposable, INugetHandle",
      "public sealed class Top : Shelf\n",
      "public abstract class Rack : IDisposable, INugetHandle",
      "public class Mixed : IDisposable, IAsyncDisposable, INugetHandle",
    ).forEach { head -> assertTrue(head in floor, "expected `$head` in:\n$floor") }
    assertEquals(1, Regex("""internal NugetScopeHandle GetOrCreateScope\(""").findAll(floor).count())
    assertCompiles(windows)
  }

  /** The interface's own `IAsyncDisposable` goes with its last ungated async member. */
  @Test
  fun `an interface is async disposable on the floor only with an async member there`() {
    val result: Tier1Result = windows(
      """
      package tier1.support

      import windows.media.core.MediaSource

      interface Feeder {
        fun feed(): Int
        suspend fun reel(): MediaSource
      }

      interface Eater : Feeder {
        fun eat(): Int
      }

      interface Waiter : Feeder {
        suspend fun nap(): Int
      }

      class Impl(val n: Int) : Eater {
        override fun feed(): Int = 1
        override fun eat(): Int = 1
        override suspend fun reel(): MediaSource = TODO()
      }

      class Users {
        fun eater(): Eater = TODO()
        fun waiter(): Waiter = TODO()
      }
      """.trimIndent(),
    )
    val floor: String = floorText(result.generatedCSharp)
    listOf(
      "public interface IFeeder : IDisposable\n",
      "public interface IEater : IFeeder, IDisposable\n",
      "public interface IWaiter : IFeeder, IDisposable, IAsyncDisposable\n",
      "public class Impl : IEater, IDisposable, INugetHandle",
    ).forEach { head -> assertTrue(head in floor, "expected `$head` in:\n$floor") }
    assertCompiles(result)
  }

  /** A base with only Windows-only async members keeps its scope for a subclass that naps. */
  @Test
  fun `a subclass with an ungated async member keeps the base's scope`() {
    val result: Tier1Result = windows(
      """
      package tier1.support

      import windows.media.core.MediaSource

      open class Deck(val name: String) {
        suspend fun load(): MediaSource = TODO()
      }

      class Tape(name: String) : Deck(name) {
        suspend fun nap(): Int = 1
      }
      """.trimIndent(),
    )
    val floor: String = floorText(result.generatedCSharp)
    val head = "public class Deck : IDisposable, IAsyncDisposable, INugetHandle"
    assertTrue(head in floor, "expected `$head` in:\n$floor")
    assertCompiles(result)
  }

  /** CS0534: the abstract member is on every branch, so the floor's override throws. */
  @Test
  fun `a gated override of an abstract member leaves a throwing one behind`() {
    val result: Tier1Result = windows(
      """
      package tier1.support

      import windows.media.core.MediaSource

      abstract class Source<T : Any> {
        abstract val held: Any
        abstract fun take(): Any
        abstract fun give(count: Int, name: String?): Any?
        abstract fun give(count: Int): Any
        abstract fun swap(item: T): Any
        open fun spare(): Any = 1
      }

      abstract class Middle<K : Any> : Source<K>()

      class WinSource(val n: Int) : Middle<String>() {
        override val held: MediaSource get() = TODO()
        override fun take(): MediaSource = TODO()
        override fun give(count: Int, name: String?): MediaSource? = TODO()
        override fun give(count: Int): Any = 1
        override fun swap(item: String): MediaSource = TODO()
        override fun spare(): MediaSource = TODO()
      }
      """.trimIndent(),
    )
    val floor: String = floorText(result.generatedCSharp)
    listOf(
      "public override object Held { get => throw new",
      "public override object Take() => throw new",
      "public override object? Give(int count, string? name) => throw new",
      "public override object Swap(string item) => throw new",
    ).forEach { arm -> assertTrue(arm in floor, "expected `$arm` in:\n$floor") }
    assertEquals(4, Regex("PlatformNotSupportedException").findAll(floor).count(), floor)
    assertCompiles(result)
  }

  /** `fun exception()` renders `Exception(`, which every `catch (Exception)` beside it spells too. */
  @Test
  fun `a gated member named as a BCL type gates no sibling`() {
    val result: Tier1Result = windows(
      """
      package tier1.support

      import windows.media.core.MediaSource

      class Log(val name: String) {
        val action: MediaSource get() = TODO()
        val func: MediaSource get() = TODO()
        fun exception(): MediaSource = TODO()
        fun task(): MediaSource = TODO()
        fun each(block: (Int) -> Unit): Int = 1
        fun map(block: (Int) -> Int): Int = 1
        suspend fun nap(): Int = 1
      }
      """.trimIndent(),
    )
    val floor: String = floorText(result.generatedCSharp)
    listOf("int Each(", "int Map(", "Task<int> NapAsync(").forEach { member ->
      assertTrue(member in floor, "expected `$member` in:\n$floor")
    }
    assertCompiles(result)
  }

  /** A static flow property's accessors sat at the member's own indentation, where a gate ends. */
  @Test
  fun `a static flow property over a WinRT type is gated whole`() {
    val result: Tier1Result = windows(
      """
      package tier1.support

      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.MutableStateFlow
      import windows.media.core.MediaSource

      object Counter {
        fun count(): Int = 1
        val reels: Flow<MediaSource> = TODO()
        var level: MutableStateFlow<MediaSource> = TODO()
      }

      val String.reels: Flow<MediaSource> get() = TODO()
      """.trimIndent(),
    )
    assertTrue("Count()" in floorText(result.generatedCSharp), "expected `Count` to stay")
    assertCompiles(result)
  }

  /** `Create` mints over the interface bridge machinery, which goes with the last bridge. */
  @Test
  fun `a mutable hot flow's Create goes with the bridge it mints over`() {
    val result: Tier1Result = windows(
      """
      package tier1.support

      import kotlinx.coroutines.flow.MutableSharedFlow
      import kotlinx.coroutines.flow.MutableStateFlow
      import windows.media.core.MediaSource

      interface Tank {
        val level: MutableStateFlow<MediaSource>
        val pings: MutableSharedFlow<MediaSource>
      }

      class Users {
        fun level(): MutableStateFlow<Int> = TODO()
        fun pings(): MutableSharedFlow<Int> = TODO()
        fun use(tank: Tank): Int = 1
      }
      """.trimIndent(),
    )
    assertCompiles(result)
  }
}
