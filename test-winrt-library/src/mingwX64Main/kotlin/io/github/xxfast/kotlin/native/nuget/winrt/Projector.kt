package io.github.xxfast.kotlin.native.nuget.winrt

import windows.media.core.MediaSource

/**
 * A Kotlin interface C# implements, with runtime-class slots. The bridge arms a C# implementation
 * crosses through are Windows-only, so the plugin's real gate (ADR-246) must drop them from the
 * `net10.0` floor while the interface's Windows producer keeps them.
 */
interface Projector {
  /** Kotlin hands C# its source. */
  fun project(source: MediaSource): Boolean

  /** C# hands Kotlin one of its own. */
  fun spare(): MediaSource
}

/** Calls a C# [Projector] from Kotlin. */
object Projection {
  /** Mylo's spare when C#'s projector takes the clip's source, else the clip's own source. */
  fun screen(clip: Clip, projector: Projector): MediaSource =
    if (projector.project(clip.source)) projector.spare() else clip.source
}
