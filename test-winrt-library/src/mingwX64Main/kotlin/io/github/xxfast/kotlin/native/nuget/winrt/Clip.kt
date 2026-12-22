package io.github.xxfast.kotlin.native.nuget.winrt

import windows.foundation.Uri
import windows.media.core.MediaSource
import windows.media.core.MediaSourceState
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

  /**
   * Takes a runtime class and reads it in Kotlin: the path C# built the source with, so a Kotlin
   * wrapper over any other object reads a different one.
   */
  fun pathOf(candidate: MediaSource): String = candidate.uri?.path.orEmpty()

  /** Reads [thumbnail]'s size in Kotlin: C# sets a non-default one on the stream it swaps in. */
  fun thumbnailSize(): Long = thumbnail.size.toLong()

  /** Takes and returns the same instance: C# must get back the object it passed in. */
  fun echo(candidate: MediaSource): MediaSource = candidate

  /** Kotlin sees its own: true only for the very object this clip holds. */
  fun isOwnSource(candidate: MediaSource): Boolean = candidate === source

  /** Reads [source] in Kotlin: `Closed` once C# disposed the object both sides share. */
  fun sourceState(): MediaSourceState = source.state

  /** Calls into [source] from Kotlin: a closed source refuses it. */
  fun rewind() {
    source.reset()
  }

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

  /** Two runtime-class payloads: C# adopts both, in order. */
  fun inspectPair(look: (MediaSource, MediaSource) -> Unit) {
    look(source, source)
  }

  /**
   * Ownership on a callback's throw path (ADR-245 decision 4): C# re-runs [Ticket]'s `init` as it
   * reads the first payload, and the box office closes first, so that read throws before the
   * runtime class and the title are read. The thunk still frees both, and the throw reaches C#.
   */
  fun inspectWithClosedTicket(look: (Ticket, MediaSource, String) -> Unit) {
    val ticket = Ticket("oreo")
    BoxOffice.open = false
    try {
      look(ticket, source, title)
    } finally {
      BoxOffice.open = true
    }
  }

  /**
   * Ownership on a multi-payload callback's throw path (#630 review 2): the second source's
   * reference is already closed, so taking its pointer throws after the first was taken. The
   * lowering releases the first and rethrows; C# is never called.
   */
  fun inspectBesideClosed(look: (MediaSource, MediaSource) -> Unit) {
    val closed: MediaSource = MediaSource.createFromUri(Uri("http://127.0.0.1:9/closed.mp4"))
    closed.nativeObject.close()
    look(source, closed)
  }

  private var kept: ((MediaSource) -> Unit)? = null

  /** Keeps a per-call lambda past its call, which C# unregisters as soon as this returns. */
  fun keep(look: (MediaSource) -> Unit) {
    kept = look
  }

  /**
   * Invokes the lambda [keep] stored after C# let it go: the thunk's key lookup misses, so it
   * drops the call and releases the reference Kotlin handed over for [source] (ADR-161 part C).
   */
  fun lookAgain() {
    kept?.invoke(source)
  }

  /** A lambda result: C# returns a source, and Kotlin answers whether it is its own. */
  fun fetch(make: () -> MediaSource): Boolean = make() === source

  /** A value class over a runtime class (ADR-235): C# sees a `Reel` record struct. */
  fun reel(): Reel = Reel(source)

  /** Kotlin sees its own through the struct: true only for a reel over this clip's source. */
  fun isOwnReel(reel: Reel): Boolean = reel.source === source

  /** An erased position (a returned lambda): its result crosses through `FromHandle<T>`. */
  fun sourceSupplier(): () -> MediaSource = { source }

  /** An erased position (a returned lambda): its argument crosses through `Wrap<T>`. */
  fun ownSourceCheck(): (MediaSource) -> Boolean = { candidate -> candidate === source }
}
