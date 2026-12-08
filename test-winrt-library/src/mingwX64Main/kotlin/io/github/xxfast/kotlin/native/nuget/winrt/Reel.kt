package io.github.xxfast.kotlin.native.nuget.winrt

import windows.media.core.MediaSource

/**
 * A value class over a runtime class (ADR-235): C# sees `record struct Reel(MediaSource Source)`,
 * crossing as the source's own COM pointer at every position.
 */
value class Reel(val source: MediaSource) {
  /** A member: Kotlin re-wraps the receiver from the one pointer it was handed. */
  fun isOpen(): Boolean = source.isOpen

  /** A member taking and returning the type: a new reel over [other]. */
  fun recut(other: MediaSource): Reel = Reel(other)
}
