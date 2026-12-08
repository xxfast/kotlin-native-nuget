# Suspend and Flow routes lower their arguments outside any `try`

Found while closing handle leaks on throw paths (ADR-245 slice 2). Inferred from reading, never run.

`buildSuspendFunctionBody` (the legacy `suspend` and `Flow`/`StateFlow`/`SharedFlow` parameter routes) reads and lowers its arguments before the `try`. A Kotlin throw during that lowering is not caught, so on the native side it is inferred to abort the process instead of surfacing as an exception on the C# call. Slice 2 moved bound-argument reads ahead of any lowering that can throw on the ordinary route and property setters, and hoisted the bound handle on the legacy routes, but did not move the lowering itself.

Coverage gap: no fixture has an argument whose lowering throws on these routes. Fix shape: build the argument lowering inside the `try`, as the ordinary route does, and add a fault-injection row.
