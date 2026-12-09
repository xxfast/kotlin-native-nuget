package io.github.xxfast.kotlin.native.nuget.winrt

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.yield
import windows.foundation.Uri
import windows.media.core.MediaSource

/**
 * #631 review 1 and 3: sources whose native reference Kotlin already closed, so handing one to C#
 * throws when its pointer is taken. Every position that takes that pointer must turn the throw
 * into C#'s exception and release what it already took, never abort the host.
 */
class Spoiler {
  private fun spoiled(): MediaSource =
    MediaSource.createFromUri(Uri("http://127.0.0.1:9/spoiled.mp4"))
      .also { it.nativeObject.close() }

  // Typed positions: the pointer is taken inside the export's own `try`.

  fun now(): MediaSource = spoiled()

  fun attempt(): Result<MediaSource> = Result.success(spoiled())

  // Erased positions: the pointer is taken later, when C# unboxes the Kotlin handle.

  suspend fun later(): MediaSource {
    yield()
    return spoiled()
  }

  fun stream(): Flow<MediaSource> = flow { emit(spoiled()) }

  fun shelf(): List<MediaSource> = listOf(spoiled())

  fun anything(): Any = spoiled()

  // A C# `suspend` lambda handed a live payload, then a spoiled one: the first must not strand.

  suspend fun besideSpoiled(
    source: MediaSource,
    look: suspend (MediaSource, MediaSource) -> Unit,
  ) {
    look(source, spoiled())
  }

  suspend fun clipBesideSpoiled(clip: Clip, look: suspend (Clip, MediaSource) -> Unit) {
    look(clip, spoiled())
  }
}
