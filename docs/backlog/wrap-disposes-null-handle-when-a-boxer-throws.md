# `Wrap<T>` disposes a null handle when a boxer or nested writer throws

Found while funnelling the bound-interface wire spellings (ADR-245 slice 1). Verified by reading only, never reproduced.

The generated `NugetMarshal.Wrap<T>` sets `owned = true` (`cir/CirMarshalRenderer.kt:590`) before the later arms run: the `CollectionWriters` arm (`:597`), the bound boxer arm (`:598`) and the scalar `nuget_wrap_*` arms. `owned` is an `out`, so the caller sees `true` even when an arm throws before returning a handle. The `finally` in the list/set `elementLoop` (`:1005-1016`) and in `CreateMap` (`:752-762`) then calls `Dispose(IntPtr.Zero)`. `nuget_dispose` takes a non-null pointer, so the host process aborts instead of the exception propagating.

The `Boxers` and generic value class arms already guard the same hazard: they write `owned = false`, mint, then `owned = true` (`:630-643`). A nested collection writer that rethrows is the likeliest trigger. On that path the `GCHandle` minted by `GiveGcHandle` also leaks (inferred).

Fix shape: set `owned = true` only after the minting call returns, per arm, as the `Boxers` arm does. Coverage gap: no fixture makes a boxer or nested writer throw, so a fault-injection row (the Performance & Resource Hygiene ladder's rung 2) would pin it.
