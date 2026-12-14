package io.github.xxfast.kotlin.native.nuget.test.menagerie

import test.menagerie.IFeedable

// ADR-245 slice 4 review: a value class over a bound C# interface ([IFeedable], ADR-088), the
// ADR-235 WIRE view on the GCHandle wire. Its `init` refuses a resident with no legs, so a crossing
// re-wraps it and can throw after another bound input beside it was handed over.

/** A resident checked to stand on its own legs. */
value class CheckedFeed(val feed: IFeedable) {
  init {
    require(feed.legs > 0) { "${feed.describe()} has no legs to stand on" }
  }

  /** The receiver position, with a bound argument beside it: both residents' legs. */
  fun combine(other: IFeedable): Int = feed.legs + other.legs
}

/** Oreo and Mylo's trough. */
class Trough {
  /** The identity position: the same C# resident comes back out. */
  fun echo(checked: CheckedFeed): CheckedFeed = checked

  /** An argument beside a bound argument: both residents' legs. */
  fun pair(first: CheckedFeed, second: IFeedable): Int = first.feed.legs + second.legs

  /** The result position: the resident, checked. */
  fun check(feedable: IFeedable): CheckedFeed = CheckedFeed(feedable)
}

/** An extension property on a bound receiver whose setter takes one: a partner no taller. */
var IFeedable.partner: CheckedFeed
  get() = CheckedFeed(this)
  set(value) {
    require(value.feed.legs <= legs) { "${value.feed.describe()} outgrows ${describe()}" }
  }
