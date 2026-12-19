package io.github.xxfast.kotlin.native.nuget.test.gadgetry

import dev.other.bycallable.Gadget
import dev.other.bycallable.GadgetState
import dev.other.bycallable.Widget

/**
 * Issue #637 precondition: [Gadget] and [GadgetState] reach the export scope through these
 * module-local signatures, so the types are declared in C# whether or not the dependency's own
 * extensions (`dev.other.bycallable.state`, `stateCount`) are admitted. Without this file a red
 * run could be "the types are missing" rather than "the callables are missing".
 */

/** Hands C# a gadget to call the dependency extensions on. */
fun makeGadget(id: Int): Gadget = Widget(id)

/** Reaches [GadgetState] and both of its arms from a parameter position. */
fun describeState(state: GadgetState): String = when (state) {
  GadgetState.Idle -> "Oreo ignores the laser pointer"
  is GadgetState.Active -> "Mylo pounces on gadget ${state.id}"
}
