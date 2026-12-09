# A collection read throws the typed exception only after a mint site has run

Found in slice 5 (ADR-245, #623), commit `c209209f`. Verified by test: `CollectionReadFailureTest` in `nuget-runtime` and `KnownLimitation_AListRead_IsTypedOnlyOnceAMintSiteInstalledTheClassifier` in `IntegrationTests/ExportedExceptionTypeTests.cs`.

Symptom: when a Kotlin collection read throws an exported exception type (ADR-241), C# gets the typed exception only if an export that hands C# a suspend lambda or a hot flow has already run in the process. Before that, C# gets the generic exception.

Cause: the read classifies inside the runtime (`nuget_list_get` and the set and map reads) with whatever `nugetInstallMappedType` installed, and only the suspend-lambda and hot-flow mint sites install the module classifier.

Fix shape: install the classifier at every site that hands C# a collection handle.

Coverage gap: the two tests pin the limitation, so they must flip to the typed result when it is fixed.
