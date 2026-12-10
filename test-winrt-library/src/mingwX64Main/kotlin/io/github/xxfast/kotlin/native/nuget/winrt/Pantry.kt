@file:OptIn(ExperimentalNativeApi::class, NativeRuntimeApi::class)

package io.github.xxfast.kotlin.native.nuget.winrt

import windows.media.core.MediaSource
import windows.media.playback.IMediaPlaybackSource
import windows.storage.streams.Buffer
import windows.storage.streams.IBuffer
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi

/**
 * A Kotlin implementation of a WinRT interface (ADR-245 slice 6). Private, so C# only ever sees it
 * as `Windows.Storage.Streams.IBuffer`, through the CCW `kotlin-winrt` makes for it.
 */
private class Bowl(override val capacity: UInt) : IBuffer {
  override var length: UInt = 0u
}

/**
 * Issue #623's interfaces: `kotlin-winrt` interfaces at every position kind, crossing as the
 * CsWinRT projected interface, the same COM object both ways. Kotlin keeps one [bowl] of its own,
 * Oreo's food bowl, so C# can check it gets the same one back.
 */
class Pantry(capacity: Int) {
  private val bowl: IBuffer = Bowl(capacity.toUInt())

  /** Kotlin's own implementation, the same object on every call. */
  fun bowl(): IBuffer = bowl

  /** A fresh Kotlin implementation on every call. */
  fun fresh(capacity: Int): IBuffer = Bowl(capacity.toUInt())

  /** True only for the very object [bowl] hands out: a round trip must give Kotlin its own. */
  fun isOwnBowl(candidate: IBuffer): Boolean = candidate === bowl

  /**
   * A Kotlin lambda C# calls with a buffer: its argument reaches Kotlin through the bound boxer
   * (`Wrap<T>`), not through an export of its own.
   */
  fun checker(): (IBuffer) -> Boolean = { candidate -> candidate.capacity > 0u }

  /** Reads through the interface, in Kotlin: C#'s own implementation answers. */
  fun capacityOf(candidate: IBuffer): Int = candidate.capacity.toInt()

  fun lengthOf(candidate: IBuffer): Int = candidate.length.toInt()

  /** Writes through the interface, in Kotlin: C# sees it on its own object. */
  fun fill(candidate: IBuffer, length: Int) {
    candidate.length = length.toUInt()
  }

  /** Takes and returns the same instance. */
  fun echo(candidate: IBuffer): IBuffer = candidate

  /** A nullable interface property. */
  var stored: IBuffer? = null

  /** A projected runtime class at an interface position: C# gets the real `Buffer`. */
  fun system(capacity: Int): IBuffer = Buffer(capacity.toUInt())

  /** A runtime class handed out as one of its interfaces. */
  fun playable(source: MediaSource): IMediaPlaybackSource = source

  /** True only when [candidate], read at an interface position, is Kotlin's own [clip] source. */
  fun isClipSource(clip: Clip, candidate: IMediaPlaybackSource): Boolean = candidate === clip.source

  /** A collection of Kotlin implementations, the first being [bowl]. */
  fun bowls(): List<IBuffer> = listOf(bowl, Bowl(8u), Bowl(16u))

  /** Sums what C# hands in, read in Kotlin. */
  fun totalCapacity(buffers: List<IBuffer>): Int = buffers.sumOf { it.capacity.toInt() }

  suspend fun bowlLater(): IBuffer = bowl

  /**
   * Two owned interface arguments on the legacy suspend route: a failed query on the first must
   * not strand the second's reference.
   */
  suspend fun capacityOfBoth(first: IBuffer, second: IBuffer): Int =
    first.capacity.toInt() + second.capacity.toInt()

  /** `Any` out: a Kotlin implementation is no WinRT object, so C# gets a Kotlin object. */
  fun asAny(): Any = bowl

  /** `Any` in: whether what C# hands back is Kotlin's own bowl. */
  fun isOwnBowlAny(candidate: Any): Boolean = candidate === bowl

  /** `Any` out: a projected object, which C# gets as its projected class. */
  fun systemAsAny(capacity: Int): Any = Buffer(capacity.toUInt())

  /** A lambda payload: Kotlin hands its bowl to C#. */
  fun inspect(look: (IBuffer) -> Unit) {
    look(bowl)
  }

  /** A lambda result: C# returns a buffer, Kotlin reads it. */
  fun capacityFrom(make: () -> IBuffer): Int = make().capacity.toInt()

  /**
   * Ownership on a throw path (ADR-245 decision 4): [label] follows the interface argument, so a
   * C# `null!` for it throws after `candidate` was already given.
   */
  fun relabel(candidate: IBuffer, label: String): String = "$label ${candidate.capacity}"
}

/** An interface receiver: Kotlin reads C#'s implementation. */
fun IBuffer.portion(): String = "a bowl for $capacity"

/**
 * An interface receiver read ahead of an owned interface argument on the legacy suspend route: a
 * failed query on the receiver must not strand the argument's reference.
 */
suspend fun IBuffer.capacityWith(other: IBuffer): Int = capacity.toInt() + other.capacity.toInt()

/**
 * The leak harness's view of interface values from Kotlin (`WinRTLeakTests`), the [Vet] of this
 * slice: it watches one Kotlin implementation through a weak reference, and holds one C#
 * implementation until told to let go.
 */
object Larder {
  private var watched: WeakReference<IBuffer>? = null
  private var held: IBuffer? = null

  /** Kotlin creates a bowl, watches it and keeps no strong reference. */
  fun create(capacity: Int): IBuffer {
    val created: IBuffer = Bowl(capacity.toUInt())
    watched = WeakReference(created)
    return created
  }

  /** Kotlin holds [candidate] strongly until [release]. */
  fun hold(candidate: IBuffer) {
    held = candidate
  }

  /** Kotlin reads the held buffer's capacity, or `null` once nothing is held. */
  fun heldCapacity(): Int? = held?.capacity?.toInt()

  fun release() {
    held = null
  }

  fun isAlive(): Boolean = watched?.get() != null

  fun collect() {
    GC.collect()
  }

  fun forget() {
    watched = null
    held = null
  }
}
