package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.ForwardPackageProducer
import io.github.xxfast.kotlin.native.nuget.stageForwardInterop
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.GATE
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
 * ADR-246 amendment: what a Windows-only declaration must not move on the producers that lack it.
 * Overload numbers are part of the export names every producer shares, and a nested type or a
 * sealed arm sits inside a declaration they all have.
 */
class Tier1SharedAbiStagingTest {
  private val base: Map<String, String> =
    mapOf("nuget.rootPackage" to "tier1.shared", "nuget.winrtSuperset" to "true")

  /**
   * [source] with its `//windows` lines on, as only the Windows producer compiles them, and its
   * `//linux` ones left off: one declaration's two `actual`s.
   */
  private fun windows(source: String): Tier1Result = Tier1Harness.run(
    sources = mapOf("Fixture.kt" to source.replace("//windows ", "")),
    processorOptions = base + ("nuget.winrtNames" to nameTable(TABLE)),
    libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
  )

  private fun linux(source: String): Tier1Result = Tier1Harness.run(
    sources = mapOf("Fixture.kt" to source.replace("//linux ", "")),
    processorOptions = base,
    libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
  )

  private fun producer(rid: String, result: Tier1Result): ForwardPackageProducer {
    assertTrue(result.kspErrors.isEmpty(), result.kspErrors.joinToString("\n"))
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val dir: File = Files.createTempDirectory("shared-$rid").toFile()
    File(dir, "Interop.cs").writeText(result.generatedCSharp)
    val abi: String =
      result.generatedFiles.entries.first { it.key.endsWith("ForwardAbi.json") }.value
    File(dir, "ForwardAbi.json").writeText(abi)
    return ForwardPackageProducer(rid, dir)
  }

  /**
   * The one C# both producers of [source] ship, compiled beside [consumer] with the gate and
   * without it. Staging itself proves that what is left without the gate is the other producer's.
   */
  private fun stage(source: String, consumer: String = "") {
    val windows: Tier1Result = windows(source)
    val text: String = stageForwardInterop(
      listOf(producer("linux-x64", linux(source)), producer("win-x64", windows)),
      superset = true,
      gateBuild = 19041,
    ).text
    val interop: String = windows.generatedFiles.keys.single { it.endsWith("Interop.cs") }
    val staged: Tier1Result =
      windows.copy(generatedFiles = windows.generatedFiles + (interop to text))
    listOf(GATE to CSWINRT_STUBS, "" to "").forEach { (defines, stubs) ->
      val build: Tier1CSharpBuild =
        Tier1CSharpCompile.compile(staged, stubs + "\n" + consumer, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  private val overloads: String = """
    package tier1.shared

    //windows fun cue(source: windows.media.core.MediaSource): Int = 0
    fun cue(name: String): Int = 1
    fun cue(index: Int): Int = 2

    //windows suspend fun nap(source: windows.media.core.MediaSource): Int = 0
    suspend fun nap(name: String): Int = 1

    interface Feeder {
      //windows fun feed(source: List<windows.media.core.MediaSource>): Int = 0
      fun feed(name: String): Int = 1
      fun feed(index: Int): Int = 2
    }

    class Deck(val name: String) {
      //windows constructor(source: windows.media.core.MediaSource) : this("windows")
      constructor(index: Int) : this(index.toString())

      //windows fun play(source: windows.media.core.MediaSource): Int = 0
      fun play(name: String): Int = 1
      fun play(index: Int): Int = 2

      companion object {
        //windows fun of(source: windows.media.core.MediaSource): Deck = Deck("windows")
        fun of(name: String): Deck = Deck(name)
      }
    }

    //windows fun Deck.eject(source: windows.media.core.MediaSource?): Int = 0
    fun Deck.eject(name: String): Int = 1

    object Rack {
      //windows fun load(source: windows.media.core.MediaSource): Int = 0
      fun load(name: String): Int = 1
    }
  """.trimIndent()

  /** Each `//windows` overload comes first in its declaration order, where it used to take `_1`. */
  @Test
  fun `a WinRT overload declared first leaves the shared exports their names`() {
    stage(overloads)
    val shared: Set<String> = exports(linux(overloads))
    val missing: Set<String> = shared - exports(windows(overloads))
    assertEquals(emptySet(), missing, "exports the Windows producer renamed")
  }

  /** The numbering is still declaration order among the overloads every producer has. */
  @Test
  fun `overloads that name no WinRT type keep their declaration order`() {
    val text: String = windows(overloads).generatedCSharp
    val play: List<String> = Regex("""extern int Native_Play(\w*)\(NugetKotlinHandle handle, (.*)\);""")
      .findAll(text)
      .map { match -> "${match.groupValues[1]}: ${match.groupValues[2]}" }
      .toList()
    assertEquals(3, play.size, "$play")
    assertTrue(play.any { it.startsWith(": ") && "string name" in it }, "$play")
    assertTrue(play.any { it.startsWith("_2: ") && "int index" in it }, "$play")
    assertTrue(play.any { it.startsWith("_3: ") && "IntPtr source" in it }, "$play")
  }

  private val nested: String = """
    package tier1.shared

    class Deck(val name: String) {
      class Tape(val length: Int) {
        //windows class Leader(val source: windows.media.core.MediaSource)
        class Trailer(val length: Int)
      }
      //windows class Reel(val source: windows.media.core.MediaSource)
      //windows enum class Speed(val rate: Int) { SLOW(1), FAST(2) }
    }

    interface Feeder {
      fun feed(): Int
      //windows class Tray(val source: windows.media.core.MediaSource) : Feeder { override fun feed(): Int = 1 }
    }

    object Rack {
      fun count(): Int = 1
      //windows object Slot { fun source(): windows.media.core.MediaSource? = null }
    }

    sealed class Shelf {
      class Top(val n: Int) : Shelf() {
        //windows class Lamp(val source: windows.media.core.MediaSource)
        fun lit(): Boolean = true
      }
      data class Low(val n: Int) : Shelf()
      //windows class Media(val source: windows.media.core.MediaSource) : Shelf()
    }

    sealed class Outcome<out T> {
      class Ok<out T>(val value: T) : Outcome<T>()
      class Failed(val reason: String) : Outcome<Nothing>()
      //windows class Playing(val source: windows.media.core.MediaSource) : Outcome<Nothing>()
    }

    sealed class Signal
    class Green(val n: Int) : Signal()
    //windows class Stream(val source: windows.media.core.MediaSource) : Signal()
    //windows class Beep(val n: Int) : Signal()

    sealed interface Light { fun lit(): Boolean }
    class Spot(val n: Int) : Light { override fun lit(): Boolean = true }
    //windows class Beam(val source: windows.media.core.MediaSource) : Light { override fun lit(): Boolean = false }
    fun light(): Light = Spot(1)
  """.trimIndent()

  /** Each owner is on both producers, and what is nested in it only on Windows. */
  @Test
  fun `a nested type and a sealed arm only Windows has are gated on their own`() {
    stage(
      nested,
      consumer = """
        namespace Consumer
        {
          using Interop;

          public static class Nested
          {
            public static readonly System.Type[] Shared =
            {
              typeof(Deck.Tape.Trailer), typeof(Shelf.Top), typeof(Shelf.Low),
              typeof(Outcome.Ok<int>), typeof(Outcome.Failed<int>), typeof(Green), typeof(Spot),
            };
        #if $GATE
            public static readonly System.Type[] Windows =
            {
              typeof(Deck.Tape.Leader), typeof(Deck.Reel), typeof(Deck.Speed),
              typeof(IFeeder.Tray), typeof(Rack.Slot), typeof(Shelf.Top.Lamp), typeof(Shelf.Media),
              typeof(Outcome.Playing<int>), typeof(Stream), typeof(Beep), typeof(Beam),
            };
        #endif
          }
        }
      """.trimIndent(),
    )
  }

  private val bridged: String = """
    package tier1.shared

    import kotlinx.coroutines.flow.Flow

    interface Feeder {
      //windows val source: windows.media.core.MediaSource
      fun feed(name: String): Int
      //windows fun feed(source: windows.media.core.MediaSource): Int
      fun feed(index: Int): Int
      //windows suspend fun later(): windows.media.core.MediaSource
      suspend fun nap(): String
      //windows var spare: windows.media.core.MediaSource?
      var mood: String
      //windows fun reels(): Flow<windows.media.core.MediaSource>
      fun naps(): Flow<Int>
    }

    interface Eater : Feeder { fun eat(): Int }

    interface Waiter {
      fun count(): Int
      //windows fun List<windows.media.core.MediaSource>.queued(): Int
    }

    interface Box<T> {
      fun get(): T
      //windows fun put(source: windows.media.core.MediaSource): T
    }

    interface Marker {
      //windows fun source(): windows.media.core.MediaSource
    }

    class Bowl {
      fun fill(feeder: Feeder): Int = feeder.feed("oreo")
      fun eat(eater: Eater): Int = eater.eat()
      fun wait(waiter: Waiter): Int = waiter.count()
      fun open(box: Box<String>): String = box.get()
      fun mark(marker: Marker) {}
    }
  """.trimIndent()

  /**
   * The factory takes one delegate per member, so the Windows one never matched the others. A
   * consumer without the projection calls the one every producer exports, over what it can see.
   */
  @Test
  fun `a C# implementation of an interface with WinRT members crosses without them`() {
    stage(
      bridged,
      consumer = """
        namespace Consumer
        {
          using System;
          using Interop;

          public sealed class Dish : IWaiter, IBox<string>, IMarker
          {
            public int Count() => 1;
            public string Get() => "oreo";
            public void Dispose() { }
        #if $GATE
            public int Queued(System.Collections.Generic.IReadOnlyList<Windows.Media.Core.MediaSource> receiver) => 0;
            public string Put(Windows.Media.Core.MediaSource source) => "oreo";
            public Windows.Media.Core.MediaSource Source() => throw new NotSupportedException();
        #endif
            public static int Serve(Bowl bowl, Dish dish)
            {
              bowl.Mark(dish);
              return bowl.Wait(dish) + bowl.Open(dish).Length;
            }
          }
        }
      """.trimIndent(),
    )
  }

  /**
   * Review of #654: the bridge machinery left the floor with the last bridge that had no `winrt`
   * tag, and a bridge that splits is tagged though its other half is the floor's.
   */
  @Test
  fun `a bridge that only differs by a WinRT member keeps its machinery on every consumer`() {
    val interfaces: Map<String, String> = mapOf(
      "Box<String>" to """
        interface Box<T> {
          fun get(): T
          //windows fun put(source: windows.media.core.MediaSource): T
        }
      """.trimIndent(),
      "Feeder" to """
        interface Feeder {
          fun feed(name: String): Int
          //windows fun feed(source: windows.media.core.MediaSource): Int
        }
      """.trimIndent(),
    )
    interfaces.forEach { (type, declaration) ->
      stage("package tier1.shared\n\n$declaration\n\nclass Bowl { fun open(it: $type) {} }")
    }
  }

  /**
   * Review of #653: the bare `_create` was the primary's, and the primary is each `actual`'s own
   * choice, so the constructor both producers share had two names.
   */
  @Test
  fun `constructors every producer has keep their exports whichever one is primary`() {
    stage(
      """
        package tier1.shared

        //linux class Deck(name: String) { constructor(size: Int) : this("mylo") }
        //windows class Deck internal constructor(source: windows.media.core.MediaSource) {
        //windows   constructor(name: String) : this(TODO() as windows.media.core.MediaSource)
        //windows   constructor(size: Int) : this(TODO() as windows.media.core.MediaSource)
        //windows }

        //linux class Reel(name: String) { constructor(size: Int) : this("oreo") }
        //windows class Reel(source: windows.media.core.MediaSource) {
        //windows   constructor(name: String) : this(TODO() as windows.media.core.MediaSource)
        //windows   constructor(size: Int) : this(TODO() as windows.media.core.MediaSource)
        //windows }

        sealed class Film {
          //linux class Short(name: String) : Film()
          //windows class Short(source: windows.media.core.MediaSource) : Film() {
          //windows   constructor(name: String) : this(TODO() as windows.media.core.MediaSource)
          //windows }
        }
      """.trimIndent(),
      consumer = """
        namespace Consumer
        {
          using Interop;

          public static class Cinema
          {
            public static object[] Open() =>
            [
              new Deck("mylo"), new Deck(3), new Reel("oreo"), new Reel(3), new Film.Short("luna"),
            ];
        #if $GATE
        #pragma warning disable KNNUGETWINRT001
            public static object[] Open(Windows.Media.Core.MediaSource source) =>
              [new Reel(source), new Film.Short(source)];
        #endif
          }
        }
      """.trimIndent(),
    )
  }

  /**
   * Review of #653: `Crate` is one C# class on both producers, but its Windows `actual` counted as
   * a WinRT type. That swapped `stow` and `stow_2`, and took `Pack` off the shared bridge.
   */
  @Test
  fun `a class that implements a WinRT interface is shared like any other`() {
    val source: String = """
      package tier1.shared

      //linux class Crate(val size: Int)
      //windows class Crate(val size: Int) : windows.media.playback.IMediaPlaybackSource

      interface Packer {
        fun pack(crate: Crate): Int
        //windows fun load(source: windows.media.core.MediaSource): Int
      }

      interface Tap {
        fun dripped(crate: Crate)
        //windows fun played(source: windows.media.core.MediaSource)
      }

      class Shelf {
        fun stow(crate: Crate): Int = crate.size
        fun stow(name: String): Int = name.length
        fun use(packer: Packer): Int = packer.pack(Crate(1))
        fun addTap(tap: Tap) = tap.dripped(Crate(1))
        fun removeTap(tap: Tap) = Unit
      }
    """.trimIndent()

    stage(
      source,
      consumer = """
        namespace Consumer
        {
          using Interop;

          public sealed class Dish : IPacker, ITap
          {
            public int Pack(Crate crate) => crate.Size;
            public void Dripped(Crate crate) { }
            public void Dispose() { }
        #if $GATE
            public int Load(Windows.Media.Core.MediaSource source) => 0;
            public void Played(Windows.Media.Core.MediaSource source) { }
        #endif
          }
        }
      """.trimIndent(),
    )
    val windowsOnly: List<String> = windows(source).generated.lines()
      .filter { line -> "is Windows-only, and the C# class" in line }
    assertTrue(windowsOnly.isNotEmpty() && windowsOnly.none { "`Pack" in it }, "$windowsOnly")
  }

  @Test
  fun `an interface wrapper looks the same whichever of its members are async`() {
    stage(
      """
      package tier1.shared

      import kotlinx.coroutines.flow.StateFlow
      //windows import windows.media.core.MediaSource

      interface Feeder {
        fun feed(): Int
        //windows suspend fun later(): MediaSource
        //windows val reel: StateFlow<MediaSource>
      }

      class Bowl(val level: StateFlow<Int>) {
        fun feeder(): Feeder = TODO()
      }
      """.trimIndent(),
      consumer = """
        namespace Consumer
        {
          using Interop;

          public static class Feeding
          {
            public static int Feed(Bowl bowl)
            {
              using IFeeder feeder = bowl.Feeder();
              return feeder.Feed();
            }
          }
        }
      """.trimIndent(),
    )
  }

  @Test
  fun `a listener with WinRT members subscribes without them`() {
    stage(
      """
      package tier1.shared

      //windows import windows.media.core.MediaSource

      interface Ear {
        val name: String
        //windows val source: MediaSource?
        fun heard(name: String)
        //windows fun played(source: MediaSource)
        //windows fun trusted(result: windows.security.cryptography.certificates.ChainValidationResult)
      }

      class Deck {
        fun addEar(ear: Ear) = ear.heard(ear.name)
        fun removeEar(ear: Ear) = Unit
        fun play(): Int = 1
      }

      class Reel<T : Any>(val item: T) {
        fun addEar(ear: Ear) = ear.heard(ear.name)
        fun removeEar(ear: Ear) = Unit
      }
      """.trimIndent(),
      consumer = """
        namespace Consumer
        {
          using System;
          using Interop;

          public sealed class Cat : IEar
          {
            public string Name => "oreo";
            public void Heard(string name) { }
            public void Dispose() { }
        #if $GATE
            public Windows.Media.Core.MediaSource? Source => null;
            public void Played(Windows.Media.Core.MediaSource source) { }
            public void Trusted(Windows.Security.Cryptography.Certificates.ChainValidationResult result) { }
        #endif
            public static int Listen(Deck deck, Reel<string> reel, Cat cat)
            {
              using IDisposable first = deck.AddEar(cat);
              using IDisposable second = reel.AddEar(cat);
              return deck.Play();
            }
          }
        }
      """.trimIndent(),
    )
  }

  private fun exports(result: Tier1Result): Set<String> =
    Regex("""EntryPoint = "([^"]+)"""").findAll(result.generatedCSharp)
      .map { it.groupValues[1] }
      .toSet()
}
