# TakeGcHandle frees nothing if its cast throws

Found in the slice 5 review (ADR-245, #623). Older than that slice.

`NugetMarshal.TakeGcHandle<T>` reads `(T)gcHandle.Target!` before it calls `gcHandle.Free()`. If the cast throws, the handle is never freed and stays rooted, with its target.

Fix shape: free in a `finally`, or free before the cast and cast the copied target. The fix changes `test-companion` output.

Coverage gap: no row hands a `GCHandle` of the wrong type to `TakeGcHandle`.
