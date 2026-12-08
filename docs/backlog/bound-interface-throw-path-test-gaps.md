# No runtime row pins that Kotlin reads bound arguments before a throwing lowering

Found while closing handle leaks on throw paths (ADR-245 slice 2).

Kotlin reads every bound argument and receiver before any lowering that can throw, so a defaulted parameter's lowering or a setter's `value` cannot run ahead of the funnel. Only a Tier 1 text pin covers it: a regression that keeps the text but reorders the work would pass.

Fix shape: a Kotlin fixture whose argument lowering throws after a bound argument, and an `IntegrationTests` or `LeakTests` row asserting the bound C# object is collectable afterwards.
