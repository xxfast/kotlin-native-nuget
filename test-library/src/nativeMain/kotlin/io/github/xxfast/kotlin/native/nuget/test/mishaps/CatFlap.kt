package io.github.xxfast.kotlin.native.nuget.test.mishaps

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf

/**
 * ADR-030 on the flow routes: while the flap is [jammed], every member throws before it has a flow
 * to answer, so the throw belongs to the export that ran the member and not to the flow.
 *
 * Mylo is on the wrong side of the door, and says so.
 */
class CatFlap {
  /** Whether every flow member below throws. */
  var jammed: Boolean = false

  private fun <T> through(flow: T): T {
    check(!jammed) { "the flap is jammed" }
    return flow
  }

  private var _visits: Flow<Int>? = flowOf(1, 2)
  private val _open = MutableStateFlow(true)
  private val _passes = MutableStateFlow(3)
  private val _bell = MutableSharedFlow<Int>(replay = 1).also { bell -> bell.tryEmit(7) }

  /** A nullable cold flow `var`: the presence probe, the handle C# mints, and both setters. */
  var visits: Flow<Int>?
    get() = through(_visits)
    set(value) {
      _visits = through(value)
    }

  val open: StateFlow<Boolean> get() = through(_open.asStateFlow())

  val passes: MutableStateFlow<Int> get() = through(_passes)

  val bell: SharedFlow<Int> get() = through(_bell)

  /** A re-invoked `StateFlow` return. */
  fun count(step: Int): StateFlow<Int> = through(MutableStateFlow(step))

  /** The same behind a presence probe, with an argument whose handle lives for one call. */
  fun lastSeen(cats: List<String>): StateFlow<String>? =
    through(cats.lastOrNull()?.let { cat -> MutableStateFlow(cat) })

  /** Held returns: the member runs once, and C# owns the flow it answers. */
  fun tally(cats: List<String>): MutableStateFlow<Int> = through(MutableStateFlow(cats.size))

  fun knocks(first: Int): MutableSharedFlow<Int> =
    through(MutableSharedFlow<Int>(replay = 1).also { knocks -> knocks.tryEmit(first) })

  /** What Kotlin holds in [visits], read past the jam. */
  suspend fun firstVisit(): Int? = _visits?.first()
}

/** A flow member with no owner handle: a jammed read of an `object`'s property. */
object FlapLog {
  val entries: StateFlow<Int> get() = error("the log is behind the flap")
}
