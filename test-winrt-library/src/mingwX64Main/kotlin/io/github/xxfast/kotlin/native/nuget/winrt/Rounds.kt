package io.github.xxfast.kotlin.native.nuget.winrt

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import windows.foundation.DeferralCompletedHandler

/**
 * #635 review 12: the positions a plain lambda binds at, over a real SDK delegate. Each input is
 * kept past the call that handed it over, which a per-call callback pair would not survive.
 */
enum class Shift {
  Day,
  Night;

  fun keep(handler: DeferralCompletedHandler) {
    Rounds.keep(handler)
  }

  fun made(): DeferralCompletedHandler = DeferralCompletedHandler { Rounds.ring(ordinal + 1) }
}

/** A value class member hands a delegate out. */
value class Stride(val step: Int) {
  fun made(): DeferralCompletedHandler = DeferralCompletedHandler { Rounds.ring(step) }
}

/** An ordinary Kotlin interface C# implements, with a delegate at every slot. */
interface Kennel {
  var onFed: DeferralCompletedHandler?

  fun ring(handler: DeferralCompletedHandler)

  fun made(): DeferralCompletedHandler
}

/** Mylo's rounds: where the kept handler lives, and what every Kotlin-made one counts into. */
object Rounds {
  private var kept: DeferralCompletedHandler? = null

  var rung: Int = 0
    private set

  internal fun keep(handler: DeferralCompletedHandler) {
    kept = handler
  }

  internal fun ring(step: Int) {
    rung += step
  }

  /** Invokes the handler a `keep` stored, long after that call returned. */
  fun fire(): Boolean {
    val handler: DeferralCompletedHandler = kept ?: return false
    handler()
    return true
  }

  fun clear() {
    kept = null
    rung = 0
  }

  /** A `suspend` member keeps its input after suspending, so the extern has long returned. */
  suspend fun keepLater(handler: DeferralCompletedHandler): Int {
    delay(20)
    kept = handler
    return 1
  }

  /** A `Flow` member keeps its input when collected. */
  fun watch(handler: DeferralCompletedHandler): Flow<Int> = flow {
    kept = handler
    emit(1)
  }

  /**
   * Walks a C# kennel through every slot: hands it a Kotlin handler, invokes the one it makes, and
   * round-trips one through its property. The handler handed to `ring` counts 100.
   */
  fun walk(kennel: Kennel): Boolean {
    kennel.ring(DeferralCompletedHandler { ring(100) })
    kennel.made().invoke()
    kennel.onFed = DeferralCompletedHandler { ring(10) }
    val read: DeferralCompletedHandler = kennel.onFed ?: return false
    read()
    kennel.onFed = null
    return kennel.onFed == null
  }
}
