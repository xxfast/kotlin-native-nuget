@file:OptIn(ExperimentalNativeApi::class, NativeRuntimeApi::class)

package io.github.xxfast.kotlin.native.nuget.winrt

import windows.foundation.Uri
import windows.media.core.MediaSource
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi

/**
 * The leak harness's view from Kotlin (`WinRTLeakTests`), the `Morgue` of this fixture: it watches
 * one Kotlin wrapper of a WinRT object through a weak reference, so C# can ask whether the bridge
 * kept it alive after both sides let go.
 */
object Vet {
  private var watched: WeakReference<MediaSource>? = null
  private var kept: MediaSource? = null

  /** Kotlin creates a source, watches it and keeps no strong reference. */
  fun create(): MediaSource {
    val created: MediaSource = MediaSource.createFromUri(Uri("http://127.0.0.1:9/vet.mp4"))
    watched = WeakReference(created)
    return created
  }

  /** As [create], behind an erased position: the lambda is the only strong reference. */
  fun supplier(): () -> MediaSource {
    val created: MediaSource = create()
    return { created }
  }

  /** Kotlin holds [candidate] strongly until [release]. */
  fun hold(candidate: MediaSource) {
    kept = candidate
    watched = WeakReference(candidate)
  }

  /** Whether Kotlin can still use the held source after C# let go of its own reference. */
  fun isHeldOpen(): Boolean = kept?.isOpen ?: false

  fun release() {
    kept = null
  }

  fun isAlive(): Boolean = watched?.get() != null

  fun collect() {
    GC.collect()
  }

  fun forget() {
    watched = null
    kept = null
  }
}
