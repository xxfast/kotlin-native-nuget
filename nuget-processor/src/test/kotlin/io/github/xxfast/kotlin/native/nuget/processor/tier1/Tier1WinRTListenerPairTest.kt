package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.CONSUMER_FEEDABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.GATE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.boundRun
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.plain
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.staged
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTDelegateTest.Companion.ROWS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTDelegateTest.Companion.STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTDelegateTest.Companion.stubs
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * An `add`/`remove` pair over a type C# already has. A lambda pair is still ADR-037's listener
 * whatever it takes. A pair over a WinRT interface, a WinRT delegate or a bound C# interface is two
 * ordinary members: ADR-039's listener route implements a Kotlin interface in C#, and these are not
 * the library's to implement.
 */
class Tier1WinRTListenerPairTest {

  /** The void listener thunk spelled the struct `global::Library.Windows.Graphics.SizeInt32`. */
  @Test
  fun `a lambda pair over a WinRT struct or enum binds as a listener`() {
    val result: Tier1Result = winrt(
      """
        package tier1.structs

        import windows.graphics.SizeInt32
        import windows.security.cryptography.certificates.ChainValidationResult

        class Perch {
          fun addSizeListener(listener: (SizeInt32) -> Unit) {}
          fun removeSizeListener(listener: (SizeInt32) -> Unit) {}
          fun addVerdictListener(listener: (ChainValidationResult) -> Unit) {}
          fun removeVerdictListener(listener: (ChainValidationResult) -> Unit) {}
        }
      """.trimIndent(),
    )

    result.assertBuilds()
    val cs: String = plain(result.generatedCSharp)
    listOf(
      "public IDisposable AddSizeListener(Action<global::Windows.Graphics.SizeInt32> listener)",
      "public IDisposable AddVerdictListener(Action<global::Windows.Security.Cryptography." +
        "Certificates.ChainValidationResult> listener)",
    ).forEach { member -> assertTrue(member in cs, "expected `$member`:\n$cs") }
  }

  /** The pair used to vanish, and an interface declaring it left its class short (CS0535). */
  @Test
  fun `an add and remove pair over a WinRT delegate binds as two ordinary members`() {
    val result: Tier1Result = winrt(
      """
        package tier1.delegates

        import windows.pets.FedHandler

        interface Ticking {
          fun addTick(handler: FedHandler)
          fun removeTick(handler: FedHandler?)
        }

        class Clock : Ticking {
          override fun addTick(handler: FedHandler) {}
          override fun removeTick(handler: FedHandler?) {}
        }

        sealed class Alarm {
          class Loud : Alarm() {
            fun addRing(handler: FedHandler) {}
            fun removeRing(handler: FedHandler) {}
          }
        }
      """.trimIndent(),
    )

    result.assertBuilds()
    val cs: String = plain(result.generatedCSharp)
    val handler = "global::Windows.Pets.FedHandler"
    listOf(
      "void AddTick($handler handler)", "void RemoveTick($handler? handler)",
      "public void AddRing($handler handler)", "public void RemoveRing($handler handler)",
    ).forEach { member -> assertTrue(member in cs, "expected `$member`:\n$cs") }
  }

  /** The Kotlin half exported the pair and the C# half dropped it, with no diagnostic. */
  @Test
  fun `an add and remove pair over a WinRT interface binds as two ordinary members`() {
    val result: Tier1Result = winrt(
      """
        package tier1.interfaces

        import windows.media.playback.IMediaPlaybackSource
        import windows.storage.streams.IBuffer

        class Booth {
          fun addSource(source: IMediaPlaybackSource) {}
          fun removeSource(source: IMediaPlaybackSource) {}
          fun subscribeBuffer(buffer: IBuffer) {}
          fun unsubscribeBuffer(buffer: IBuffer) {}
        }
      """.trimIndent(),
    )

    result.assertBuilds()
    val cs: String = plain(result.generatedCSharp)
    listOf(
      "public void AddSource(global::Windows.Media.Playback.IMediaPlaybackSource source)",
      "public void RemoveSource(global::Windows.Media.Playback.IMediaPlaybackSource source)",
      "public void SubscribeBuffer(global::Windows.Storage.Streams.IBuffer buffer)",
      "public void UnsubscribeBuffer(global::Windows.Storage.Streams.IBuffer buffer)",
    ).forEach { member -> assertTrue(member in cs, "expected `$member`:\n$cs") }
  }

  /**
   * Review of #642: with the WinRT interface no longer a listener, the other interface was the only
   * one left, and the pair became a subscription that never passed the buffer.
   */
  @Test
  fun `a listener beside a WinRT interface keeps both parameters`() {
    val result: Tier1Result = winrt(
      """
        package tier1.beside

        import windows.storage.streams.IBuffer

        interface TasteListener {
          fun onTaste(sips: Int)
        }

        class Kitchen {
          fun addTaste(listener: TasteListener, bowl: IBuffer) {}
          fun removeTaste(listener: TasteListener, bowl: IBuffer) {}
          fun addSip(bowl: IBuffer, listener: (Int) -> Unit) {}
          fun removeSip(bowl: IBuffer, listener: (Int) -> Unit) {}
        }
      """.trimIndent(),
    )

    result.assertBuilds()
    val cs: String = plain(result.generatedCSharp)
    val bowl = "global::Windows.Storage.Streams.IBuffer bowl"
    listOf(
      "public void AddTaste(ITasteListener listener, $bowl)",
      "public void RemoveTaste(ITasteListener listener, $bowl)",
      "public void AddSip($bowl, Action<int> listener)",
      "public void RemoveSip($bowl, Action<int> listener)",
    ).forEach { member -> assertTrue(member in cs, "expected `$member`:\n$cs") }
  }

  /** The same hole on the `GCHandle` wire, which predates WinRT. */
  @Test
  fun `an add and remove pair over a bound CSharp interface binds as two ordinary members`() {
    val result: Tier1Result = boundRun(
      """
        package tier1.boundpair

        import bound.menagerie.IFeedable

        class Farm {
          fun addAnimal(animal: IFeedable) {}
          fun removeAnimal(animal: IFeedable) {}
        }
      """.trimIndent(),
      implementable = true,
    )

    assertTrue(result.kspErrors.isEmpty(), "kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val cs: String = plain(result.generatedCSharp)
    listOf(
      "public void AddAnimal(global::Test.Menagerie.IFeedable animal)",
      "public void RemoveAnimal(global::Test.Menagerie.IFeedable animal)",
    ).forEach { member -> assertTrue(member in cs, "expected `$member`:\n$cs") }
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, CONSUMER_FEEDABLE)
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }

  private fun winrt(fixture: String): Tier1Result = Tier1Harness.run(
    sources = mapOf("Fixture.kt" to fixture),
    processorOptions = mapOf(
      "nuget.winrtNames" to nameTable(ROWS),
      "nuget.winrtSuperset" to "true",
    ),
    libraries = listOf(stubs, Tier1Classpath.kotlinxCoroutinesCore),
  )

  private fun Tier1Result.assertBuilds() {
    assertTrue(kspErrors.isEmpty(), "kspErrors=$kspErrors")
    val skipped: List<String> = kspWarnings.filter { warning -> "[nuget:SKIPPED" in warning }
    assertTrue(skipped.isEmpty(), "expected nothing skipped: $skipped")
    assertTrue(compiledClean, "expected the Kotlin to compile: $compileErrors")
    listOf("", GATE, "$GATE;CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(this), STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }
}
