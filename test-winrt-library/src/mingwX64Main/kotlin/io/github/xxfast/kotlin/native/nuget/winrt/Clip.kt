package io.github.xxfast.kotlin.native.nuget.winrt

import windows.foundation.Uri
import windows.media.core.MediaSource
import windows.storage.streams.InMemoryRandomAccessStream

/**
 * Issue #623's target DX: a plain Kotlin class holding a real `kotlin-winrt` object, with no
 * annotation. Each member is one ADR-245 slice 4 position; C# sees
 * `global::Windows.Media.Core.MediaSource`,
 * `global::Windows.Storage.Streams.InMemoryRandomAccessStream` and `System.Uri`, the same COM
 * objects Kotlin holds.
 */
class Clip(val source: MediaSource) {
  /** A `var` runtime-class property. Kotlin builds the first one. */
  var thumbnail: InMemoryRandomAccessStream = InMemoryRandomAccessStream()

  /** A nullable runtime-class property, `null` until C# sets one. */
  var understudy: MediaSource? = null

  /** A nullable mapped-class property: `System.Uri?` in C#. */
  var poster: Uri? = null

  /** A mapped-class property Kotlin builds: `System.Uri` in C#. */
  val origin: Uri = Uri("https://cattery.example/clips/oreo-and-mylo")

  /** No WinRT type in its signature, so C# never marks it experimental. */
  val title: String get() = "Oreo and Mylo"

  /** Returns a runtime class Kotlin creates on every call. */
  fun trailer(): MediaSource = MediaSource.createFromUri(Uri("http://127.0.0.1:9/trailer.mp4"))

  /** A nullable runtime-class result: [understudy], read back. */
  fun understudyOrNull(): MediaSource? = understudy

  /** Takes a runtime class and uses it in Kotlin. */
  fun isOpen(candidate: MediaSource): Boolean = candidate.isOpen

  /** Takes and returns the same instance: C# must get back the object it passed in. */
  fun echo(candidate: MediaSource): MediaSource = candidate

  /** Kotlin sees its own: true only for the very object this clip holds. */
  fun isOwnSource(candidate: MediaSource): Boolean = candidate === source

  /** A mapped-class parameter, read in Kotlin. */
  fun hostOf(uri: Uri): String = uri.host

  /** A mapped-class result. */
  fun posterFor(name: String): Uri = Uri("https://cattery.example/posters/$name.png")

  /**
   * Ownership on a throw path (ADR-245 decision 4): [title] follows a runtime-class argument, so a
   * C# `null!` for it throws after `candidate` was already given to Kotlin.
   */
  fun retitle(candidate: MediaSource, title: String): String =
    if (candidate.isOpen) "$title (open)" else title

  /** Two runtime-class arguments: Kotlin wraps both and releases both, whatever happens. */
  fun isSamePair(first: MediaSource, second: MediaSource): Boolean = first === second

  /** A lambda payload: Kotlin hands its own source to C#. */
  fun inspect(look: (MediaSource) -> Unit) {
    look(source)
  }

  /** A lambda result: C# returns a source, and Kotlin answers whether it is its own. */
  fun fetch(make: () -> MediaSource): Boolean = make() === source

  /** An erased position (a returned lambda): its result crosses through `FromHandle<T>`. */
  fun sourceSupplier(): () -> MediaSource = { source }

  /** An erased position (a returned lambda): its argument crosses through `Wrap<T>`. */
  fun ownSourceCheck(): (MediaSource) -> Boolean = { candidate -> candidate === source }
}
