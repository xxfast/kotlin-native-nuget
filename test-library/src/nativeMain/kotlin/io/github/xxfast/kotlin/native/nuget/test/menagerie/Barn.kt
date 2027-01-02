package io.github.xxfast.kotlin.native.nuget.test.menagerie

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import test.menagerie.IFeedable

// ADR-245 slice 2: the bound C# interface ([IFeedable], ADR-088) at the positions [Farm] leaves
// out: a property (`val` getter, `var` getter and setter, on a class, an object and at top level,
// see Pasture.kt) and a nullable result (a method return and a property), all on the GCHandle
// wire. [Farm] keeps the parameter and non-null return positions.

/**
 * Billy the barn goat: a Kotlin-implemented [IFeedable], so the getters below hand C# a minted
 * bridge (ADR-085) rather than a C# object's own GCHandle, and a setter handed that bridge back
 * must resolve to this same Kotlin object (ADR-085's token probe).
 */
internal class Billy : IFeedable {
  override fun describe(): String = "Billy the barn goat"

  override val legs: Int get() = 4

  override fun feed(food: String) {}

  override var nickname: String? = null
}

/**
 * Oreo and Mylo's barn. [greeter] is Kotlin-implemented and fixed; [tenant] starts as the same
 * Kotlin goat and takes whatever C# sets; [stray] starts empty.
 */
class Barn {
  /** `val` getter: a Kotlin-implemented [IFeedable] handed out. */
  val greeter: IFeedable = Billy()

  /** `var` getter and setter: a C#-implemented tenant must come back as the same instance. */
  var tenant: IFeedable = greeter

  /** Nullable `var`: null both ways, and a present value both ways. */
  var stray: IFeedable? = null

  /** Nullable method return. */
  fun strayOrNone(): IFeedable? = stray

  /** Dispatches into the tenant, so a test sees the setter reached the C# object's own logic. */
  fun tenantDescription(): String = tenant.describe()

  /** Kotlin-side identity: a bridge set back into [tenant] must arrive as [greeter] itself. */
  fun tenantIsGreeter(): Boolean = tenant === greeter

  /**
   * A bound interface argument followed by one whose marshalling can throw: C# passing `null!`
   * for [name] fails its null guard after [feedable] has been turned into a GCHandle.
   */
  fun lodge(feedable: IFeedable, name: String): String = "$name lodges with ${feedable.describe()}"

  /** The `suspend` twin of [lodge]: the same sibling on the legacy `suspend` parameter route. */
  suspend fun lodgeLater(feedable: IFeedable, name: String): String = lodge(feedable, name)

  /** The `Flow` twin of [lodge], on the legacy `Flow` parameter route: one line per collect. */
  fun lodgeWatch(feedable: IFeedable, name: String): Flow<String> = flowOf(lodge(feedable, name))
}

/** The object owner: a nullable `var` and a Kotlin-implemented `val`. */
object Henhouse {
  val keeper: IFeedable = Billy()

  var lodger: IFeedable? = null
}

/**
 * A bound interface on a value class's members. The getter and [keeper] ride the shipped
 * no-error-slot value-class route; [lodge] and [echo] take a bound argument, so they ride the
 * ordinary route, whose prelude owns the transfer handle.
 */
value class Paddock(val name: String) {
  /**
   * A secondary constructor over a bound argument: C# declares the transfer handle before its
   * `CreateChecked` call and frees it if the call never takes it.
   */
  constructor(feedable: IFeedable) : this(feedable.describe())

  /** Nullable getter: null for an empty paddock, Billy otherwise. */
  val goat: IFeedable? get() = if (name.isEmpty()) null else Billy()

  /** Non-null method result: always Billy. */
  fun keeper(): IFeedable = Billy()

  /** Nullable method result: null for an empty paddock, Billy otherwise. */
  fun stray(): IFeedable? = if (name.isEmpty()) null else Billy()

  /** A bound argument on a value-class member. */
  fun lodge(feedable: IFeedable): String = "${feedable.describe()} lodges in $name"

  /** A C# argument handed straight back: the same C# object must come out. */
  fun echo(feedable: IFeedable): IFeedable = feedable
}

/**
 * A value-class secondary constructor over a list: its C# parameter is `IReadOnlyList<string>`,
 * built into a list handle its `CreateChecked` declares and disposes.
 */
value class Tag(val name: String) {
  constructor(names: List<String>, sep: Char) : this(names.joinToString(sep.toString()))
}

/**
 * A Kotlin interface whose property is a bound interface. A C#-implemented [Herdsman] answers
 * [tenant] through `NugetMarshal.Wrap<IFeedable>` and takes it through `FromHandle<IFeedable>`,
 * both of which need the `BoundBoxers` / `BoundUnboxers` entry.
 */
interface Herdsman {
  var tenant: IFeedable
}

/** Reads and writes a [Herdsman]'s tenant from Kotlin. */
class Stable {
  fun inspect(herdsman: Herdsman): IFeedable = herdsman.tenant

  fun install(herdsman: Herdsman, feedable: IFeedable) {
    herdsman.tenant = feedable
  }
}

/** A value class over a bound C# interface: C# gets a record struct over the C# type itself. */
value class Halter(val animal: IFeedable)

/** [Halter] at the synchronous positions: a parameter, a return and a `var`. */
class TackRoom {
  var hung: Halter = Halter(Billy())

  fun read(halter: Halter): String = halter.animal.describe()

  fun echo(halter: Halter): Halter = halter
}

/** How long [Granary.late] keeps going after a cancellation reached it. */
private const val LATE_MILLIS: Long = 300

/** Whether this goat answers to [other]'s name: the one identity a crossing keeps. */
private fun IFeedable.isNamed(other: IFeedable): Boolean = describe() == other.describe()

/**
 * ADR-245 slice 5: [IFeedable] at the async, collection and `Result` positions on the GCHandle
 * wire. A C# goat that crosses in and is housed is found again when the same C# object crosses a
 * second time, by name: each crossing is a fresh reverse proxy, with no Kotlin identity or
 * equality of its own (`===` and `==` tell two crossings of one goat apart). Billy comes out as a
 * minted bridge.
 */
class Granary {
  private val residents: MutableList<IFeedable> = mutableListOf()
  private val latest: MutableStateFlow<IFeedable?> = MutableStateFlow(null)

  /** Whether a goat of this name is housed. */
  fun isHoused(feedable: IFeedable): Boolean = residents.any { it.isNamed(feedable) }

  fun size(): Int = residents.size

  fun clear() {
    residents.clear()
    latest.value = null
  }

  // Collections, both directions.

  fun residents(): List<IFeedable> = residents.toList()

  /** The residents with a `null` at the end. */
  fun residentsOrNone(): List<IFeedable?> = residents + null

  /** Houses every goat; returns the new size. */
  fun house(feedables: List<IFeedable>): Int {
    residents += feedables
    latest.value = residents.lastOrNull()
    return residents.size
  }

  fun houseMaybe(feedables: List<IFeedable?>): Int = feedables.count { it != null }

  fun flock(): Set<IFeedable> = residents.toSet()

  /** Whether [flock] holds a goat named as [feedable]: a `Set` crossed live, element by element. */
  fun isFlocked(flock: Set<IFeedable>, feedable: IFeedable): Boolean =
    flock.any { it.isNamed(feedable) }

  fun stalls(): Map<String, IFeedable> =
    residents.withIndex().associate { (position, feedable) -> "$position" to feedable }

  /** [feedable]'s tag in [tags], its key found by name: a `Map` key crossed live. */
  fun tagOf(tags: Map<IFeedable, String>, feedable: IFeedable): String? =
    tags.entries.firstOrNull { (key, _) -> key.isNamed(feedable) }?.value

  fun nameTags(): Map<IFeedable, String> =
    residents.withIndex().associate { (position, feedable) -> feedable to "$position" }

  /**
   * A fresh [Stable] in every slot but the second, which throws on read, so C# fails part-way
   * through. A [Stable] wrapper the read built is released by that read, not by a Kotlin cleaner.
   */
  fun brokenStables(): List<Stable> = object : AbstractList<Stable>() {
    override val size: Int get() = 3

    override fun get(index: Int): Stable =
      if (index == 1) error("Billy kicked the second stall down") else Stable()
  }

  /**
   * [brokenStables] as a `MutableList`, which C# reads through `ReadList`: a read-only list of
   * handles is a `KotlinList` read through `ReadOwnedList` instead (ADR-243).
   */
  val brokenStableRow: MutableList<Stable>
    get() = object : AbstractMutableList<Stable>() {
      override val size: Int get() = 3

      override fun get(index: Int): Stable =
        if (index == 1) error("Billy kicked the second stall down") else Stable()

      override fun add(index: Int, element: Stable): Unit = throw UnsupportedOperationException()
      override fun removeAt(index: Int): Stable = throw UnsupportedOperationException()
      override fun set(index: Int, element: Stable): Stable = throw UnsupportedOperationException()
    }

  /**
   * Three [Stable]s whose second walk throws: the runtime walks the set once per element, so C#
   * reads the first and fails on the second.
   */
  val brokenStableSet: Set<Stable>
    get() = object : AbstractSet<Stable>() {
      private val stables: List<Stable> = List(3) { Stable() }
      private var walks: Int = 0
      override val size: Int get() = 3

      override fun iterator(): Iterator<Stable> =
        if (walks++ == 0) stables.iterator() else error("Billy kicked the second stall down")
    }

  /**
   * Three named [Stable]s whose third walk throws: C# reads the first key, then its value, and
   * fails on the second key.
   */
  val brokenStableMap: Map<String, Stable>
    get() = object : AbstractMap<String, Stable>() {
      private val stables: Map<String, Stable> = List(3) { "stall $it" to Stable() }.toMap()
      private var walks: Int = 0
      override val entries: Set<Map.Entry<String, Stable>> =
        object : AbstractSet<Map.Entry<String, Stable>>() {
          override val size: Int get() = 3

          override fun iterator(): Iterator<Map.Entry<String, Stable>> =
            if (walks++ < 2) stables.entries.iterator()
            else error("Billy kicked the second stall down")
        }
    }

  /**
   * Three [Stable]s keyed by [Stable]s whose second walk throws: C# reads the first key, then fails
   * on its value, with that key wrapped and not yet in the dictionary.
   */
  val brokenStableKeys: Map<Stable, Stable>
    get() = object : AbstractMap<Stable, Stable>() {
      private val stables: Map<Stable, Stable> = List(3) { Stable() to Stable() }.toMap()
      private var walks: Int = 0
      override val entries: Set<Map.Entry<Stable, Stable>> =
        object : AbstractSet<Map.Entry<Stable, Stable>>() {
          override val size: Int get() = 3

          override fun iterator(): Iterator<Map.Entry<Stable, Stable>> =
            if (walks++ < 1) stables.entries.iterator()
            else error("Billy kicked the second stall down")
        }
    }

  // Known limitation, pinned rather than intended: each crossing of a C# object is a fresh
  // reverse proxy with no `equals` or `hashCode` of its own, so Kotlin identity and equality tell
  // two crossings of one goat apart.

  /** Whether [first] and [second] are one Kotlin object (`===`). */
  fun sameKotlinObject(first: IFeedable, second: IFeedable): Boolean = first === second

  /** `Set.contains` on a crossed element. */
  fun flockContains(flock: Set<IFeedable>, feedable: IFeedable): Boolean = feedable in flock

  /** `Map.get` on a crossed key. */
  fun tagLookup(tags: Map<IFeedable, String>, feedable: IFeedable): String? = tags[feedable]

  /** The residents twice, one level of nesting. */
  fun rows(): List<List<IFeedable>> = listOf(residents.toList(), residents.toList())

  // `suspend`.

  suspend fun fetch(): IFeedable {
    yield()
    return residents.firstOrNull() ?: Billy()
  }

  suspend fun fetchMaybe(): IFeedable? {
    yield()
    return residents.firstOrNull()
  }

  /** Houses [feedable] after a suspension point; returns the new size. */
  suspend fun admit(feedable: IFeedable): Int {
    yield()
    return house(listOf(feedable))
  }

  suspend fun echo(feedable: IFeedable): IFeedable {
    yield()
    return feedable
  }

  /** Never returns: a cancelled call must free its argument. */
  suspend fun hold(feedable: IFeedable): Int {
    check(feedable.legs >= 0)
    awaitCancellation()
  }

  /** A fresh Billy after a cancellation already reached it: nothing may keep the result. */
  suspend fun late(): IFeedable = withContext(NonCancellable) {
    delay(LATE_MILLIS)
    Billy()
  }

  // `Flow`.

  fun parade(): Flow<IFeedable> = flow { residents.toList().forEach { emit(it) } }

  /** A `null` first, then the residents. */
  fun paradeOrNone(): Flow<IFeedable?> = flow {
    emit(null)
    residents.toList().forEach { emit(it) }
  }

  /** Fresh Billys forever: a collector cancels it mid-emission. */
  fun endless(): Flow<IFeedable> = flow { while (true) emit(Billy()) }

  /** The most recently housed goat. */
  val newest: StateFlow<IFeedable?> get() = latest

  /** A C# `IAsyncEnumerable<IFeedable>` as a Kotlin flow: how many are housed, by identity. */
  suspend fun countHoused(feedables: Flow<IFeedable>): Int = feedables.count { isHoused(it) }

  // `Result`.

  fun attempt(position: Int): Result<IFeedable> = runCatching { residents[position] }

  fun attemptMaybe(position: Int): Result<IFeedable?> =
    Result.success(residents.getOrNull(position))

  fun attemptAll(): Result<List<IFeedable>> = Result.success(residents.toList())

  // Lambdas.

  /** Awaits C#'s goat and houses it. */
  suspend fun await(make: suspend () -> IFeedable): Int = house(listOf(make()))

  /** Awaits C#'s goats and houses them. */
  suspend fun awaitAll(make: suspend () -> List<IFeedable>): Int = house(make())

  fun inspectAll(look: (List<IFeedable>) -> Unit) {
    look(residents.toList())
  }

  fun gather(make: () -> List<IFeedable>): Int = house(make())
}

/** A Kotlin interface whose members await, emit and list goats: C# implements it. */
interface Caretaker {
  suspend fun fetch(): IFeedable

  fun herd(): List<IFeedable>

  fun watch(): Flow<IFeedable>
}

/** Calls a [Caretaker] from Kotlin. */
object Shed {
  suspend fun describeFetched(caretaker: Caretaker): String = caretaker.fetch().describe()

  fun herdSize(caretaker: Caretaker): Int = caretaker.herd().size

  suspend fun countWatched(caretaker: Caretaker): Int = caretaker.watch().count()
}
