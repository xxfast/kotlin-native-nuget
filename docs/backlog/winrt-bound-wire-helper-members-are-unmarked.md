# The bound-wire helper members are unmarked

Found while staging the `kotlin-winrt` superset package (ADR-246, #623 slice 3).

`csharpHelperMembers` (`forward/ForwardBoundWire.kt`) renders the `NugetMarshal` members for the bound-interface wires in play: today `TakeGcHandle<T>` and `GiveGcHandle`, or the baseline when no wire is in play. `CirMarshalRenderer` writes them with no `#region knnuget` marker, on the reasoning that one wire renders the same members on every producer.

That holds only while `GcHandle` is the only wire. Once the COM wire (ADR-245) exists, a Windows producer renders members the other producers do not, they sit outside every gated region, and the token comparison in `nugetStageInterop` fails the pack. The failure is loud, never a wrong package.

Fix shape: slice 4 wraps each wire's members in a region keyed by the wire (`helper:NugetMarshal.<wire>`), tagged `winrt` for the COM wire, and adds a Tier 1 case with a Windows-only wire beside a Linux producer.
