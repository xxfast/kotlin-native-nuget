package io.github.xxfast.kotlin.native.nuget.winrt

import windows.foundation.DeferralCompletedHandler

/** ADR-245 slice 9: a delegate at a top-level function. Kotlin rings [handler] [times] over. */
fun dinnerBell(handler: DeferralCompletedHandler, times: Int) {
  repeat(times) { handler() }
}

/** A Kotlin-made delegate from a top-level function; each ring is counted on [Pager]. */
fun lunchBell(): DeferralCompletedHandler = DeferralCompletedHandler { Pager.page() }
