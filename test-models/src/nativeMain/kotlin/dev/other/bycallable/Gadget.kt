package dev.other.bycallable

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Issue #637 / ADR-247 fixture: top-level extension functions declared in a dependency module.
 * [Gadget] and [GadgetState] are admitted (`admit("dev.other.bycallable")`) and reached from
 * `:test-library` (`gadgetry/GadgetBench.kt`), so the types are already in C#. The extensions
 * below are reached by nothing: the closure walks types, never a dependency package's top-level
 * callables, so they bind only once `admitCallable(...)` names them.
 *
 * Two arms on purpose: [state] is a `Flow` of a sealed type (the shape the issue names, on the
 * extension `Flow` route), and [stateCount] is a plain sync extension on the ADR-062 plan route.
 * A fixture with only one of them would prove only one route.
 *
 * Oreo's laser pointer sits idle until Mylo pounces on it.
 */

/** An abstract dependency class, so the receiver crosses as an abstract backing wrapper. */
abstract class Gadget {

  /** Tells one gadget's states apart from another's. */
  abstract val id: Int
}

/** The one concrete [Gadget]; deliberately not named by any signature in the export scope. */
class Widget(override val id: Int) : Gadget()

/** A sealed state, with an object arm and a payload arm. */
sealed class GadgetState {

  /** Nobody is playing with the gadget. */
  data object Idle : GadgetState()

  /** Mylo is chasing gadget [id]. */
  class Active(val id: Int) : GadgetState()
}

/** The `Flow<Sealed>` extension from #637: idle first, then active with this gadget's id. */
fun Gadget.state(): Flow<GadgetState> = flowOf(GadgetState.Idle, GadgetState.Active(id))

/** The sync extension arm: how many states [state] emits. */
fun Gadget.stateCount(): Int = 2
