# Two suspend Flow members of one element type share a bridge End thunk and its label

Pre-existing, found while funnelling the bound-interface wire spellings (ADR-245 slice 1); not fixed there.

`slot.asyncEndName()` (`forward/ForwardInterfaceBridgePlanner.kt`) names a bridge End thunk by result shape, so two interface members whose `suspend` result is a `Flow<String>` both get `NugetBridgeAsyncFlowStringEnd`. `bridgeAsyncEnds` (`cir/CirBridgeRenderer.kt`) bakes the member's C# name into that thunk's body as the `NugetTasks.Register` label, and `CirTranslator` deduplicates the bridge Ends by name alone (the comment next to `distinctAsyncEnds` in `cir/CirTranslator.kt` names this; `distinctAsyncEnds` covers only suspend-lambda Ends). The second member is served the first's label.

Verified by reading the generated `Interop.cs` on today's fixtures: one `NugetBridgeAsyncFlowStringEndThunk` carries `"SpecialsAsync"`, and the `Specials` and `Delivery` bridge registrations both pass `NugetBridgeAsyncFlowStringEndPtr`, so `DeliveryAsync` is served `"SpecialsAsync"`.

Consumer-visible symptom: none today. `NugetTasks.Register` uses the label only as the `ArgumentNullException` parameter name, and the thunk calls it behind an `is KotlinFlow<string> nugetValue` guard, so a null never reaches it. It becomes a wrong name in any message that starts reading the label.

Fix shape: either make the label a thunk argument rather than a body constant, or fold the member into the End name for flow shapes. No fixture asserts a label, so cover it with a Tier 1 test on two same-shape members.
