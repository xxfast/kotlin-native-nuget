package io.github.xxfast.kotlin.native.nuget.winrt

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import windows.foundation.Uri
import windows.media.core.MediaSource

// ADR-245 slice 5: a runtime class (`MediaSource`) and a mapped class (`Uri`) at the async,
// collection, `Result` and `Any` positions. Oreo's and Mylo's reels never play; they only cross.

/** Oreo's toy, which C# sees only through [Playlist.anyToy]. */
private class Toy

/** How long [Playlist.late] keeps going after a cancellation reached it. */
private const val LATE_MILLIS: Long = 300

/**
 * A playlist of sources Kotlin keeps. Identity is Kotlin's `===`: a C# source that crosses in and
 * is queued must be found again when the same C# object crosses a second time.
 */
class Playlist {
  private val queued: MutableList<MediaSource> = mutableListOf()
  private val handlers: MutableList<suspend (MediaSource) -> Unit> = mutableListOf()
  private val latest: MutableStateFlow<MediaSource?> = MutableStateFlow(null)
  private var pending: Flow<MediaSource>? = null

  /** Kotlin builds a source over [url] and queues it. */
  fun add(url: String): MediaSource {
    val created: MediaSource = MediaSource.createFromUri(Uri(url))
    queued += created
    latest.value = created
    return created
  }

  /** Whether this exact source object is queued. */
  fun isQueued(source: MediaSource): Boolean = queued.any { it === source }

  /** How many sources are queued. */
  fun size(): Int = queued.size

  fun clear() {
    queued.clear()
    latest.value = null
  }

  // Collections, both directions.

  fun sources(): List<MediaSource> = queued.toList()

  /** The queue with a `null` at the end. */
  fun sourcesOrNone(): List<MediaSource?> = queued + null

  fun sourcesOrNull(present: Boolean): List<MediaSource>? = if (present) queued.toList() else null

  /** Queues every source; returns the new size. */
  fun enqueue(incoming: List<MediaSource>): Int {
    queued += incoming
    return queued.size
  }

  /** Counts the present sources. */
  fun enqueueMaybe(incoming: List<MediaSource?>): Int = incoming.count { it != null }

  fun library(): Set<MediaSource> = queued.toSet()

  /** Whether [shelf] contains [source]: a `Set` element compared by Kotlin equality. */
  fun shelve(shelf: Set<MediaSource>, source: MediaSource): Boolean = source in shelf

  fun index(): Map<String, MediaSource> =
    queued.withIndex().associate { (position, source) -> "$position" to source }

  /** How many of [index]'s values are queued, by identity. */
  fun catalog(index: Map<String, MediaSource>): Int = index.values.count { isQueued(it) }

  fun keyed(): Map<MediaSource, String> =
    queued.withIndex().associate { (position, source) -> source to "$position" }

  /** [source]'s key in [keys]: a `Map` key looked up by Kotlin equality. */
  fun lookup(keys: Map<MediaSource, String>, source: MediaSource): String? = keys[source]

  /** The queue twice, one level of nesting. */
  fun shelves(): List<List<MediaSource>> = listOf(queued.toList(), queued.toList())

  /** Counts every source in [shelves]. */
  fun stack(shelves: List<List<MediaSource>>): Int = shelves.sumOf { it.size }

  /** A mapped class as an element: `System.Uri` in C#. */
  fun links(urls: List<String>): List<Uri> = urls.map { Uri(it) }

  fun hosts(links: List<Uri>): List<String> = links.map { it.host }

  /**
   * A list whose second element throws on read, so C# fails part-way through it and gets the
   * error, not an aborted process.
   */
  fun brokenSources(): List<MediaSource> = object : AbstractList<MediaSource>() {
    override val size: Int get() = 3

    override fun get(index: Int): MediaSource =
      if (index == 1) error("Oreo knocked the second reel off the shelf") else queued.first()
  }

  // `suspend`.

  suspend fun fetch(url: String): MediaSource {
    yield()
    return add(url)
  }

  suspend fun fetchMaybe(url: String?): MediaSource? {
    yield()
    return url?.let { add(it) }
  }

  /** Queues [source] after a suspension point; true once it is queued. */
  suspend fun adopt(source: MediaSource): Boolean {
    yield()
    queued += source
    return true
  }

  suspend fun adoptMaybe(source: MediaSource?): Boolean {
    yield()
    return source != null
  }

  /**
   * Two arguments given in order: a null second one throws in C# after the first is given, and
   * that first reference must be released, as the call never reaches Kotlin.
   */
  suspend fun pair(first: MediaSource, second: MediaSource): Boolean {
    yield()
    return first.uri?.path == second.uri?.path
  }

  suspend fun echo(source: MediaSource): MediaSource {
    yield()
    return source
  }

  /**
   * Never returns for a source with a path (Oreo's has one): a cancelled call must release its
   * argument. Reading the path, a value no default carries, proves the argument crossed live.
   */
  suspend fun hold(source: MediaSource): Int {
    if (source.uri?.path.isNullOrEmpty()) return 1
    awaitCancellation()
  }

  /**
   * Returns a fresh source after a cancellation already reached it: the result arrives after C#
   * gave up, and nothing may keep it. Not queued, so nothing in Kotlin keeps it either.
   */
  suspend fun late(url: String): MediaSource = withContext(NonCancellable) {
    delay(LATE_MILLIS)
    MediaSource.createFromUri(Uri(url))
  }

  suspend fun playlistLater(): List<MediaSource> {
    yield()
    return queued.toList()
  }

  // `Flow`.

  fun stream(): Flow<MediaSource> = flow { queued.toList().forEach { emit(it) } }

  /** A `null` first, then the queue. */
  fun streamMaybe(): Flow<MediaSource?> = flow {
    emit(null)
    queued.toList().forEach { emit(it) }
  }

  /** Fresh sources forever: a collector cancels it mid-emission. */
  fun endless(url: String): Flow<MediaSource> = flow {
    while (true) emit(MediaSource.createFromUri(Uri(url)))
  }

  /** The most recently added source. */
  val current: StateFlow<MediaSource?> get() = latest

  /** A C# `IAsyncEnumerable<MediaSource>` as a Kotlin flow: how many are queued, by identity. */
  suspend fun countQueued(incoming: Flow<MediaSource>): Int = incoming.count { isQueued(it) }

  suspend fun countPresent(incoming: Flow<MediaSource?>): Int = incoming.count { it != null }

  /** Keeps [incoming] for [drain], a `Flow` source on a plain method. */
  fun feed(incoming: Flow<MediaSource>) {
    pending = incoming
  }

  /** Queues everything [feed] was given. */
  suspend fun drain(): Int {
    val sources: List<MediaSource> = pending?.toList() ?: emptyList()
    pending = null
    queued += sources
    return sources.size
  }

  // `Result`.

  fun attempt(position: Int): Result<MediaSource> = runCatching { queued[position] }

  fun attemptMaybe(position: Int): Result<MediaSource?> = Result.success(queued.getOrNull(position))

  fun attemptAll(): Result<List<MediaSource>> = Result.success(queued.toList())

  // `Any`.

  fun anything(position: Int): Any = queued[position]

  fun anythingMaybe(position: Int): Any? = queued.getOrNull(position)

  /** A mapped class behind `Any`: `System.Uri` in C#. */
  fun anyLink(url: String): Any = Uri(url)

  /** A Kotlin object behind `Any` that is no WinRT one, so C# keeps its Kotlin handle. */
  fun anyToy(): Any = Toy()

  /** What Kotlin sees behind an `Any`: the projected class, not a managed box. */
  fun kindOf(value: Any?): String = when (value) {
    null -> "null"
    is MediaSource -> if (isQueued(value)) "queued MediaSource" else "MediaSource"
    is Uri -> "Uri ${value.host}"
    else -> value::class.simpleName ?: "unknown"
  }

  // Lambdas.

  /** Awaits C#'s source and queues it. */
  suspend fun await(make: suspend () -> MediaSource): Boolean {
    queued += make()
    return true
  }

  suspend fun awaitMaybe(make: suspend () -> MediaSource?): Boolean = make() != null

  /** Awaits C#'s list and queues it. */
  suspend fun awaitAll(make: suspend () -> List<MediaSource>): Int {
    val sources: List<MediaSource> = make()
    queued += sources
    return sources.size
  }

  fun inspectAll(look: (List<MediaSource>) -> Unit) {
    look(queued.toList())
  }

  /** Queues C#'s list. */
  fun gather(make: () -> List<MediaSource>): Int {
    val sources: List<MediaSource> = make()
    queued += sources
    return sources.size
  }

  fun register(handler: suspend (MediaSource) -> Unit) {
    handlers += handler
  }

  /** Hands every queued source to every registered handler. */
  suspend fun announce(): Int {
    queued.toList().forEach { source -> handlers.forEach { handler -> handler(source) } }
    return queued.size * handlers.size
  }

  fun unregisterAll() {
    handlers.clear()
  }
}

/** A Kotlin interface whose members await, emit and list sources: C# implements it. */
interface Curator {
  suspend fun pick(): MediaSource

  suspend fun pickMaybe(): MediaSource?

  fun all(): List<MediaSource>

  fun watch(): Flow<MediaSource>
}

/** Calls a [Curator] from Kotlin. */
object Gallery {
  /** Queues the curator's pick on [playlist]. */
  suspend fun pickInto(curator: Curator, playlist: Playlist): Boolean =
    playlist.adopt(curator.pick())

  suspend fun hasPick(curator: Curator): Boolean = curator.pickMaybe() != null

  fun countAll(curator: Curator): Int = curator.all().size

  suspend fun countWatched(curator: Curator): Int = curator.watch().count()
}
