package io.github.xxfast.kotlin.native.nuget.test.menagerie

import test.menagerie.IFeedable

// ADR-245 slice 2: the top-level owner of a bound interface property (Barn.kt has the class and
// object owners). Its own file, so the C# static class is `Pasture` and not a `BarnKt` beside the
// `Barn` class.

/** Top-level non-null `var`: starts as a Kotlin-implemented goat, C# can graze its own. */
var grazer: IFeedable = Billy()
