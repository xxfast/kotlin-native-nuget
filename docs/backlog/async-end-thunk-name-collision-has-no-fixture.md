# The async End thunk rename for same-named bound interfaces has no fixture

Found while funnelling the bound-interface wire spellings (ADR-245 slice 1).

`forwardAsyncEndName` (`forward/ForwardCirCallbackProjection.kt:422`) mints one `NugetAsyncBound{Name}End` per bound interface (ADR-088) result. `CirTranslator` deduplicates End thunks by name, so two bound interfaces with one simple name in different namespaces used to drop the second thunk silently. `BoundInterface.simpleNameCollides` now makes the name spell the full C# name (`.` as `_`). The classifier sets the flag from the bound-types manifest (`forward/ForwardBridgeTypeClassifier.kt:344`, `namesakes > 1`).

Only a unit test that sets the flag by hand covers this. No fixture has two bound interfaces with one simple name in different namespaces, so the classifier's true branch has never run and the real manifest path is unverified end to end.

The flag is manifest-wide: a namesake renames the thunk even when only one of the pair is an async result. That is harmless but untested, and it makes the thunk name depend on unrelated bound packages.

Fix shape: add a `TestDependency` fixture with two same-named interfaces in different namespaces, one returned from a `suspend` function, and compile it through `nugetCompileInterop`.
