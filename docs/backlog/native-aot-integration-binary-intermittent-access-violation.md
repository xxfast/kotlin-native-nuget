# The NativeAOT integration binary intermittently dies with an access violation

Found while verifying the ADR-245 slice 2 stack. The faulting test is not identified.

**Observed:**
- One `scripts/verify.sh` run on `06a9d72e` ended with exit 139 and `0xc0000005`, symbolized to `WKS::gc_heap::mark_object_simple`.
- Plain reruns of the same binary passed 5 of 5.
- With a small gen0 budget forcing frequent GCs, 1 run in 6 hit an access-violation fail-fast inside a test body.
- Copies of the binaries from `main` (2026-10-12) and from slice 1 each exited 139 once in 20 runs.

**Inferred:**
- It very likely predates this stack. The `main` and slice 1 runs were not like-for-like: copied binaries fail the tests that need repo files, so the 20 runs exercised fewer tests.
- A fault in the GC mark phase points at a corrupted managed heap or a `GCHandle` freed twice. Nothing established which.

Next step: a serial run with GC stress (`DOTNET_GCgen0size` small, or `GCStress`) to find the test, then bisect between `main` and the stack tip.
