package io.github.xxfast.kotlin.native.nuget.test.menagerie

import test.menagerie.IFeedable

// ADR-245 slice 2: the top-level owner of a bound interface property (Barn.kt has the class and
// object owners). Its own file, so the C# static class is `Pasture` and not a `BarnKt` beside the
// `Barn` class.

/** Top-level non-null `var`: starts as a Kotlin-implemented goat, C# can graze its own. */
var grazer: IFeedable = Billy()

/**
 * A bound extension receiver with a setter whose value can be refused: C# passing `null!` fails the
 * value's null guard after the receiver has been turned into a GCHandle (ADR-245 decision 4).
 */
var IFeedable.barnName: String
  get() = nickname ?: describe()
  set(value) {
    nickname = value
  }

/** The ADR-079 two-call getter over a bound receiver: each of its two calls takes its own handle. */
val IFeedable.legsOrNone: Int? get() = legs.takeIf { count -> count > 0 }
