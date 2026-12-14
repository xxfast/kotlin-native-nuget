# A late-invoked lambda with a bound C# interface payload disposes a GCHandle

Found closing out the `kotlin-winrt` runtime-class crossing (ADR-245, #623 slice 4). The bug is older than that slice and lives on `main`.

Repro: `Pen.inspect(look: (IFeedable) -> Int)`, a per-call lambda whose payload is a bound C# interface, runs through `NugetObjectIntCallbackThunk`. If Kotlin keeps the lambda and invokes it after the `inspect` call returned, the thunk's key lookup misses and it runs `NugetMarshal.Dispose(a0)` on a payload that is a `GCHandle` pointer, not a `StableRef`.

Cause: the GCHandle wire shares the `StableRef` delegate name segment and thunk. The COM wire already has its own segment (`Com`), whose miss path releases the pointer.

Fix shape: a `Bound` delegate name segment for the GCHandle wire, freeing with `GCHandle.FromIntPtr(h).Free()`. It renames a delegate, so it changes `test-library` output. A delegate mixing a GCHandle payload and a COM payload shares this path for its GCHandle slot, so it needs the same fix.

Coverage gap: no test invokes a bound-interface lambda late.
