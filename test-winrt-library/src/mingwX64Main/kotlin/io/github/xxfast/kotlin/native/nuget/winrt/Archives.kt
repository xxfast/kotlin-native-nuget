package io.github.xxfast.kotlin.native.nuget.winrt

import windows.media.core.MediaSource

/**
 * ADR-246 rule (a) to a fixpoint (#630 review 5, 6): every declaration naming a generated type over
 * a WinRT type is itself a WinRT member. `current()` names [Reel], so it is Windows-only on the
 * interface and on the abstract class; `count()` names nothing WinRT and stays on every producer.
 */
interface Archive {
  fun current(): Reel

  fun count(): Int
}

/** The abstract-class twin of [Archive]. */
abstract class ArchiveBase {
  abstract fun current(): Reel

  fun count(): Int = 1
}

/** A Kotlin [Archive] over one source. */
class Album(private val source: MediaSource) : Archive {
  override fun current(): Reel = Reel(source)

  override fun count(): Int = 2
}

/** A Kotlin [ArchiveBase] over one source. */
class Shoebox(private val source: MediaSource) : ArchiveBase() {
  override fun current(): Reel = Reel(source)
}

/** Takes either archive by its Kotlin type: no WinRT type in either signature. */
object Vault {
  fun open(archive: Archive): Int = archive.count()

  fun base(archive: ArchiveBase): Int = archive.count()
}

/**
 * A [Reel] receiver. A top-level extension over a value class skips by name
 * (`SKIPPED_UNSUPPORTED_TYPE`), so it must leave no extension block, empty or not, on either branch.
 */
fun Reel.title(): String = source.uri?.path.orEmpty().removePrefix("/").removeSuffix(".mp4")

/** A value class over a value class over a runtime class: gated through [Reel]. */
value class OuterReel(val inner: Reel)

/** Returns the nested struct. */
object Shelf {
  fun outer(clip: Clip): OuterReel = OuterReel(clip.reel())
}

/**
 * A generic interface C# implements, with a runtime-class slot: its bridge's
 * `BridgeState<T>.Create` call is Windows-only, so the interface keeps `INugetBridgeable<I>` on the
 * Windows branch only.
 */
interface GenericProjector<T> {
  fun project(item: T, source: MediaSource): Boolean
}

/** Calls a C# [GenericProjector] from Kotlin. */
class Stage(private val source: MediaSource) {
  fun mount(projector: GenericProjector<String>): Boolean = projector.project("oreo", source)
}
