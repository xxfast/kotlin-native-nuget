package io.github.xxfast.kotlin.native.nuget.test.menagerie

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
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
