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
 * ADR-246 amendment: what a Windows-only declaration must not move on the producers that lack it.
 * Overload numbers are part of the export names every producer shares, and a nested type or a
 * sealed arm sits inside a declaration they all have.
 */
class Tier1SharedAbiStagingTest {
  /** `Keel` and `Attic` are the supertypes a fixture declares and leaves out of its export. */
  private val base: Map<String, String> = mapOf(
    "nuget.rootPackage" to "tier1.shared",
    "nuget.excludePackages" to "tier1.shared.Keel,tier1.shared.Attic",
    "nuget.winrtSuperset" to "true",
  )

  /**
   * [source] with its `//windows` lines on, as only the Windows producer compiles them, and its
   * `//linux` ones left off: one declaration's two `actual`s.
   */
  private fun windows(
    source: String,
    common: Map<String, String> = emptyMap(),
  ): Tier1Result = Tier1Harness.run(
    sources = mapOf("Fixture.kt" to source.replace("//windows ", "")),
    commonSources = common,
    processorOptions = base + ("nuget.winrtNames" to nameTable(TABLE)),
    libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
  )

  private fun linux(
    source: String,
    common: Map<String, String> = emptyMap(),
  ): Tier1Result = Tier1Harness.run(
    sources = mapOf("Fixture.kt" to source.replace("//linux ", "")),
    commonSources = common,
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
  private fun stage(
    source: String,
    consumer: String = "",
    common: Map<String, String> = emptyMap(),
  ) {
    val windows: Tier1Result = windows(source, common)
    val text: String = stageForwardInterop(
      listOf(producer("linux-x64", linux(source, common)), producer("win-x64", windows)),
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

  /** The members of [source]'s interfaces that a `net10.0` implementation never answers. */
  private fun windowsOnly(source: String): List<String> = windows(source).generated.lines()
    .filter { line -> "is Windows-only, and the C# class" in line }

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
   * Linux declares the interface and renders no bridge for it, because only a Windows signature
   * takes one. So its head and `MintBridge` belong to the bridge, not to the shared interface.
   */
  @Test
  fun `a shared generic interface only Windows signatures take has its bridge gated`() {
    val feeder: String = """
      interface Feeder { fun feed(): Int }
      class Bowl { fun hum(feeder: Feeder): Int = feeder.feed() }
    """.trimIndent()
    val tray: String = """
      interface Tray<T> {
        fun first(): T
        //windows fun load(source: MediaSource): T
      }
    """.trimIndent()
    val loaded: String = tray.replace("  fun first(): T\n", "")
    val deck: String = "//windows class Deck { fun play(tray: Tray<Int>): Int = 1 }"
    val shared: String = """
      class Deck {
        fun name(): String = "Oreo"
        //windows fun play(tray: Tray<Int>, source: MediaSource): Int = 1
      }
    """.trimIndent()
    listOf(
      listOf(feeder, tray, deck),
      listOf(feeder, loaded, deck),
      listOf(tray, deck),
      listOf(feeder, tray, shared),
    ).forEach { declarations ->
      stage(
        "package tier1.shared\n//windows import windows.media.core.MediaSource\n" +
          declarations.joinToString("\n"),
      )
    }
  }

  /**
   * The bridge of `Tray` is Windows-only here and `Tray` itself is not: Linux renders its head without
   * `INugetBridgeable`, so the arm with that head has to stay.
   */
  @Test
  fun `a shared generic interface keeps its head where its whole bridge is gated`() {
    val lid: String = """
      //windows class Tin<T : IBuffer>(val size: Int) { enum class Lid { ON, OFF } }
      interface Tray<T> {
        fun first(): T
        //windows fun lid(lid: Tin.Lid): T
      }
      //windows class Deck { fun play(tray: Tray<Int>, source: IBuffer): Int = 1 }
    """.trimIndent()
    val reel: String = """
      open class Crate<T>
      //windows class Reel : Crate<IBuffer>()
      //windows class Tin<T : Reel>(val size: Int) { enum class Lid { ON, OFF } }
      interface Tray<T> {
        fun first(): T
        //windows fun lid(lid: Tin.Lid): T
      }
      //windows class Deck { fun play(tray: Tray<Int>, source: IBuffer): Int = 1 }
    """.trimIndent()
    listOf(lid, reel).forEach { declarations ->
      stage("package tier1.shared\n//windows import windows.storage.streams.IBuffer\n$declarations")
    }
  }

  /** The bridge of `Player` reads its lambda on every target, with the machinery that carries it. */
  @Test
  fun `a bridge slot that takes a lambda keeps the lambda machinery on the floor`() {
    val source: String = """
      package tier1.shared

      import windows.media.core.MediaSource

      interface Player {
        fun play(source: MediaSource): Int
        fun ask(answer: (Int) -> String): Int
      }

      class Deck { fun all(player: Player): Int = player.ask { "Mylo" } }
    """.trimIndent()

    listOf(GATE to CSWINRT_STUBS, "" to "").forEach { (defines, stubs) ->
      val build: Tier1CSharpBuild =
        Tier1CSharpCompile.compile(staged(windows(source)), stubs, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * `Feeder` brings the bridge machinery to every producer, so each interface only Windows declares
   * is gated inside it and leaves no shared form behind. `Waiter` does leave one: Linux has it.
   */
  @Test
  fun `an interface only Windows has is gated with its whole bridge`() {
    stage(
      """
      package tier1.shared

      //windows import windows.media.core.MediaSource

      interface Feeder { fun feed(): Int }

      interface Waiter {
        fun count(): Int
        //windows fun queue(source: MediaSource): Int
      }

      class Bowl {
        fun fill(feeder: Feeder): Int = feeder.feed()
        fun wait(waiter: Waiter): Int = waiter.count()
      }

      //windows interface Player { fun play(source: MediaSource): Int }
      //windows interface Mixer { fun mix(source: MediaSource): Int; fun stop(): Int }
      //windows interface Tuner<T> { fun tune(source: MediaSource): T }
      //windows interface Stage { fun source(): MediaSource }
      //windows interface Dial { fun turn(): Int }

      //windows class Deck {
      //windows   fun play(player: Player): Int = 0
      //windows   fun mix(mixer: Mixer): Int = mixer.stop()
      //windows   fun tune(tuner: Tuner<String>): Int = 0
      //windows   fun stage(): Stage = TODO()
      //windows   fun turn(dial: Dial): Int = dial.turn()
      //windows }
      """.trimIndent(),
      consumer = """
        namespace Consumer
        {
          using Interop;

          public sealed class Dish : IFeeder, IWaiter
          {
            public int Feed() => 1;
            public int Count() => 1;
            public void Dispose() { }
        #if $GATE
            public int Queue(Windows.Media.Core.MediaSource source) => 0;
        #endif
            public static int Serve(Bowl bowl, Dish dish) => bowl.Fill(dish) + bowl.Wait(dish);
          }

        #if $GATE
          public sealed class Amp : IPlayer, IMixer, ITuner<string>, IDial
          {
            public int Play(Windows.Media.Core.MediaSource source) => 1;
            public int Mix(Windows.Media.Core.MediaSource source) => 1;
            public int Stop() => 1;
            public string Tune(Windows.Media.Core.MediaSource source) => "oreo";
            public int Turn() => 1;
            public void Dispose() { }
            public static int Start(Deck deck, Amp amp)
            {
              using IStage stage = deck.Stage();
              return deck.Play(amp) + deck.Mix(amp) + deck.Tune(amp) + deck.Turn(amp);
            }
          }
        #endif
        }
      """.trimIndent(),
    )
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
    val windowsOnly: List<String> = windowsOnly(source)
    assertTrue(windowsOnly.isNotEmpty() && windowsOnly.none { "`Pack" in it }, "$windowsOnly")
  }

  /**
   * Review of #663: `Queue` is one plain C# class on both producers, but what its dropped supertype
   * is closed over counted. That swapped `stow` and `stow_2`, gave the bridge two shapes, and in a
   * library with one Windows producer made `Pack` throw on `net10.0`.
   */
  @Test
  fun `a class over a supertype C# leaves off is shared like any other`() {
    val source: String = """
      package tier1.shared

      //linux class Queue(val size: Int)
      //windows class Queue(val size: Int) : Iterable<windows.media.core.MediaSource> {
      //windows   override fun iterator(): Iterator<windows.media.core.MediaSource> = TODO()
      //windows }

      interface Packer { fun pack(queue: Queue): Int }

      class Shelf {
        fun stow(queue: Queue): Int = queue.size
        fun stow(name: String): Int = name.length
        fun use(packer: Packer): Int = packer.pack(Queue(1))
      }
    """.trimIndent()

    assertEquals(emptyList(), windowsOnly(source))
    stage(source)
  }

  /** The other declarations whose Windows supertype C# leaves off, for one reason each. */
  @Test
  fun `a supertype C# leaves off never makes a type a WinRT one`() {
    val source: String = """
      package tier1.shared

      //windows import windows.media.core.MediaSource

      interface Playlist<T>
      //windows interface Attic : Playlist<MediaSource>

      //linux class Reel(val size: Int)
      //windows class Reel(val size: Int) : Attic

      //linux class Index(val size: Int)
      //windows class Index(val size: Int) : Playlist<Iterable<MediaSource>>

      //linux enum class Cut { ROUGH, FINAL }
      //windows enum class Cut : Playlist<MediaSource> { ROUGH, FINAL }

      //linux @JvmInline value class Tag(val id: Int)
      //windows @JvmInline value class Tag(val id: Int) : Playlist<MediaSource>

      //linux object Rack { class Slot(val size: Int) }
      //windows object Rack : Playlist<MediaSource> { class Slot(val size: Int) }

      //linux sealed interface Lamp { class On(val watts: Int) : Lamp }
      //windows sealed interface Lamp : Attic { class On(val watts: Int) : Lamp }

      class Deck {
        //windows fun play(source: MediaSource): Int = 0
        enum class Speed { SLOW, FAST }
      }

      interface Packer {
        fun pack(reel: Reel): Int
        fun pack(index: Index): Int
        fun pack(cut: Cut): Int
        fun pack(slot: Rack.Slot): Int
        fun pack(speed: Deck.Speed): Int
      }

      class Shelf {
        fun stow(reel: Reel): Int = 0
        fun stow(index: Index): Int = 0
        fun stow(cut: Cut): Int = 0
        fun stow(tag: Tag): Int = 0
        fun stow(slot: Rack.Slot): Int = 0
        fun stow(lamp: Lamp): Int = 0
        fun stow(on: Lamp.On): Int = 0
        fun stow(speed: Deck.Speed): Int = 0
        fun stow(name: String): Int = 1
        fun use(packer: Packer): Int = packer.pack(Reel(1))
      }
    """.trimIndent()

    assertEquals(emptyList(), windowsOnly(source))
    stage(source)
  }

  /** `Base` carries `Playlist` for `Reel`, and only the unexported `Attic` says it for `Base`. */
  @Test
  fun `an interface the base already carries does not make a type a WinRT one`() {
    val source: String = """
      package tier1.shared

      //windows import windows.media.core.MediaSource

      interface Playlist<T>
      //windows interface Attic : Playlist<MediaSource>
      //linux open class Base
      //windows open class Base : Attic
      //linux class Reel : Base()
      //windows class Reel : Base(), Playlist<MediaSource>

      interface Packer { fun pack(reel: Reel): Int }

      class Shelf {
        fun stow(reel: Reel): Int = 0
        fun stow(name: String): Int = 1
        fun use(packer: Packer): Int = packer.pack(Reel())
      }
    """.trimIndent()

    assertEquals(emptyList(), windowsOnly(source))
    stage(source)
  }

  /** C# drops both bounds from the `where` clause and declares the nested types on every target. */
  @Test
  fun `a bound of the enclosing type does not make a nested one a WinRT one`() {
    val source: String = """
      package tier1.shared

      import windows.media.core.MediaSource

      class Player<T : Collection<MediaSource>>(val size: Int) {
        enum class State { PLAYING, PAUSED }
        interface Listener { fun named(name: String); fun played(source: MediaSource) }
      }

      class Tin<T : MediaSource>(val size: Int) {
        interface Ear { fun named(name: String); fun played(source: MediaSource) }
      }

      interface Watcher { fun name(): String; fun changed(state: Player.State): Int }

      class Deck {
        fun watch(watcher: Watcher): Int = watcher.changed(Player.State.PAUSED)
        fun use(ear: Tin.Ear): Unit = ear.named("Oreo")
        fun addListener(listener: Player.Listener): Unit = listener.named("Mylo")
        fun removeListener(listener: Player.Listener): Unit = Unit
      }
    """.trimIndent()

    assertTrue(windowsOnly(source).none { "`Changed" in it }, "${windowsOnly(source)}")
    val floor: Tier1CSharpBuild = Tier1CSharpCompile.compile(
      staged(windows(source)),
      """
        class Ears : Interop.Player.IListener, Interop.Tin.IEar
        {
          public void Dispose() { }
          public void Named(string name) { }
        }

        static class Floor
        {
          public static void Run(Interop.Deck deck, Ears ears)
          {
            deck.AddListener(ears).Dispose();
            deck.Use(ears);
          }
        }
      """.trimIndent(),
    )
    assertTrue(floor.succeeded, "expected the net10.0 consumer to compile: ${floor.log}")
  }

  /** `Barge` and `Stack` reach theirs through a supertype C# leaves off. */
  @Test
  fun `a supertype C# keeps makes a type a WinRT one`() {
    stage(
      """
      package tier1.shared

      //windows import windows.media.core.MediaSource

      interface Playlist<T>
      //windows interface Attic : Playlist<MediaSource>
      open class Crate<T>
      //windows open class Keel<T> : Crate<T>()

      //windows class Reel : Crate<MediaSource>()
      //windows class Barge : Keel<MediaSource>()
      //windows class Index : Playlist<MediaSource>
      //windows interface Reels : Playlist<MediaSource>
      //windows interface Stack : Attic

      class Shelf {
        //windows fun play(source: MediaSource): Int = 0
        //windows fun stow(reel: Reel): Int = 0
        //windows fun stow(barge: Barge): Int = 0
        //windows fun stow(index: Index): Int = 0
        //windows fun stow(reels: Reels): Int = 0
        //windows fun stow(stack: Stack): Int = 0
        fun stow(name: String): Int = 1
      }
      """.trimIndent(),
    )
  }

  /**
   * C# declares `Cut` inside `Reel`, so a member that names it is gated with `Reel`. Numbered and
   * bridged as shared, `trim` and `trim_2` swap, and a Windows producer can't stage the bridge of
   * `Editor` even alone.
   */
  @Test
  fun `a type nested in a WinRT one is one too`() {
    val source: String = """
      package tier1.shared

      //windows import windows.media.core.MediaSource

      interface Playlist<T>
      open class Crate<T>

      //windows class Reel : Crate<MediaSource>() {
      //windows   enum class Cut { ROUGH, FINAL }
      //windows   class Splice(val at: Int) { class Tape(val width: Int) }
      //windows   interface Ear {
      //windows     fun named(name: String)
      //windows     fun played(source: MediaSource)
      //windows   }
      //windows }
      //windows interface Reels : Playlist<MediaSource> { class Index(val at: Int) }
      //windows @JvmInline value class Clip(val source: MediaSource) { enum class Mark { IN, OUT } }

      interface Editor {
        fun name(): String
        //windows fun play(source: MediaSource)
        //windows fun cut(cut: Reel.Cut): Int
      }

      interface Cutter {
        fun name(): String
        //windows fun cut(cut: Reel.Cut): Int
      }

      class Deck {
        //windows fun trim(cut: Reel.Cut): Int = 0
        //windows fun trim(tape: Reel.Splice.Tape): Int = 0
        //windows fun trim(index: Reels.Index): Int = 0
        //windows fun trim(mark: Clip.Mark): Int = 0
        fun trim(name: String): Int = 1
        fun edit(editor: Editor): String = editor.name()
        fun cut(cutter: Cutter): String = cutter.name()
        //windows fun addEar(ear: Reel.Ear) = Unit
        //windows fun removeEar(ear: Reel.Ear) = Unit
      }
    """.trimIndent()

    stage(source)
    val alone: Tier1Result = staged(windows(source))
    listOf(GATE to CSWINRT_STUBS, "" to "").forEach { (defines, stubs) ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(alone, stubs, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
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

  /**
   * No other producer has the exports of a pair only the Windows `actual` adds, so a bound one
   * fails the pack. The pair every `actual` has, and the one inside a Windows-only class, bind.
   */
  @Test
  fun `a listener pair only the Windows actual adds is skipped with a warning`() {
    val common: Map<String, String> = mapOf(
      "Common.kt" to """
        package tier1.shared

        expect interface Tap {
          fun dripped(litres: Int)
        }

        expect open class Deck() {
          fun play(): Int
          fun addTap(tap: Tap)
          fun removeTap(tap: Tap)
        }

        expect class Side() : Deck
      """.trimIndent(),
    )
    val source: String = """
      package tier1.shared

      actual interface Tap {
        actual fun dripped(litres: Int)
        //windows fun played(source: windows.media.core.MediaSource)
      }

      //windows interface Ear { fun played(source: windows.media.core.MediaSource) }

      actual open class Deck {
        actual fun play(): Int = 1
        actual fun addTap(tap: Tap) {}
        actual fun removeTap(tap: Tap) {}
        //windows open fun addEar(ear: Ear) {}
        //windows open fun removeEar(ear: Ear) {}
      }

      actual class Side : Deck() {
        //windows override fun addEar(ear: Ear) {}
        //windows override fun removeEar(ear: Ear) {}
      }

      //windows class Booth { fun addEar(ear: Ear) {}; fun removeEar(ear: Ear) {} }
    """.trimIndent()

    stage(source, common = common)
    val windows: Tier1Result = windows(source, common)
    val skipped: List<String> = windows.kspWarnings.filter { "[nuget:SKIPPED" in it }
    assertEquals(4, skipped.size, "$skipped")
    listOf("Deck.addEar", "Deck.removeEar", "Side.addEar", "Side.removeEar").forEach { member ->
      val warning: String? = skipped.singleOrNull { "Skipping $member:" in it }
      assertTrue(warning != null && "only on Windows" in warning, "$member: $skipped")
      assertTrue("declare the pair in the `expect` class" in warning, warning)
      assertTrue("Windows-only class" in warning, warning)
    }
    val exports: Set<String> = exports(windows)
    assertTrue(exports.none { "deck_addEar" in it || "side_addEar" in it }, "$exports")
    assertTrue("library_deck_addTap" in exports && "library_booth_addEar" in exports, "$exports")
    listOf("AddTap(global::Interop.ITap", "AddEar(global::Interop.IEar").forEach { member ->
      assertTrue("public IDisposable $member listener)" in windows.generatedCSharp, member)
    }
  }

  private fun exports(result: Tier1Result): Set<String> =
    Regex("""EntryPoint = "([^"]+)"""").findAll(result.generatedCSharp)
      .map { it.groupValues[1] }
      .toSet()
}
