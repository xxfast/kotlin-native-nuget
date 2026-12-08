# Three test gaps around bound-interface handle ownership

Found while closing handle leaks on throw paths (ADR-245 slice 2).

- No runtime row pins "Kotlin reads bound arguments before a throwing lowering". Only a text-pinned Tier 1 cell covers it, so a regression that keeps the text but reorders the work would pass. Needs a Kotlin fixture whose argument lowering throws after a bound argument.
- `BoundExtensionReceiver_TwoCallGetter_IsCollected` (`LeakTests/CollectabilityTests.cs`) may pass without the fix: it was not run against the old generator, so whether it fails when the getter hands one handle to two calls is unverified.
- The Tier 1 value-class cell (`Tier1BoundInterfacePositionTest`) has no nullable method, so `fun stray(): IFeedable?` on a value class is covered only by the `Paddock.goat` getter. Add one to `Paddock`.
