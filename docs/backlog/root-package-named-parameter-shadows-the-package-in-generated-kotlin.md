# A parameter named like a root package shadows the package in generated Kotlin

Found closing out the `kotlin-winrt` struct crossing (ADR-245, #623 slice 8). Pre-existing, reported by the implementer; not reproduced outside WinRT.

Symptom: a public parameter whose name equals a root package segment of a type the generated Kotlin spells fully qualified (`windows` for `windows.foundation.Point`) makes the generated line resolve the name to the parameter, so the generated Kotlin does not compile.

Cause: not established. The generated code qualifies types with their package and does not rename the local.

Coverage gap: no fixture names a parameter after a root package.

Fix shape: render the parameter under a safe local name, as the existing `@keyword` escape and `error_` rename do at render time.
