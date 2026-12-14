# Flow value, has-value and acquire exports lower their member outside the try

Left over from the legacy `suspend` and Flow argument fix (ADR-245 slice 5). The argument lowering of the `suspend` and Flow parameter routes now runs inside the `try` (`Tier1LegacyPreludeGuardTest`); these exports do not.

Symptom, inferred from the export text and never run: a Kotlin throw from the member a `StateFlow` or `Flow` export reads aborts the process instead of reaching C#. The `_value`, `_has_value` and acquire bodies of the Flow, StateFlow and SharedFlow exports (`exports/FlowExports.kt`, `SharedFlowExports.kt`) evaluate the member outside any `try`, because they have no error slot (`export_..._get_<prop>_value` is documented "No errorOut").

Fix shapes, three identified, none chosen:
- an error slot per export on both halves (C# and Kotlin), sharing one runtime guard;
- evaluate the member once in the acquire export, which already has an error slot;
- a runtime guard only.

Coverage gap: no fixture has a Flow or StateFlow member whose getter throws.
