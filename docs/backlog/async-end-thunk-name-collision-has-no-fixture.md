# The async End thunk rename for same-named bound interfaces has no fixture

Found while funnelling the bound-interface wire spellings (ADR-245 slice 1).

`forwardAsyncEndName` (`forward/ForwardCirCallbackProjection.kt`) mints one `NugetAsyncBound{Name}End` per bound interface (ADR-088) result. `CirTranslator` deduplicates End thunks by name, so two bound interfaces with one simple name in different namespaces would drop the second thunk. To prevent that, `boundNamesakes(csharpNames)` finds the simple names two bound C# names share, over the bound-types manifest. `ForwardBridgeTypeClassifier.boundAsyncEndNamesakes` holds the set, and `forwardAsyncEndName` reads it through `ForwardWriteClassifier.current`. A namesake spells its End from the full C# name with `global::` stripped, `_` as `__` and `.` as `_0` (`NugetAsyncBoundTest_0Menagerie_0IFeedableEnd`), so two full names never spell one token.

`ForwardBridgeTypeClassifierTest` covers the spelling through the real classify path (a manifest, the classifier, `forwardAsyncEndName`). What is still open:

- No fixture in `test-library` or `TestDependency` has two bound interfaces sharing a simple name, so no generated and compiled C# has exercised a namesake End.
- The set is manifest-wide: a namesake renames the thunk even when only one of the pair is ever an async result. That is harmless but untested, and it makes the thunk name depend on unrelated bound packages.
- Characters other than letters, digits, `.` and `_` are dropped from the spelling, so a nested type's `+` vanishes. `distinctAsyncEnds` fails generation if that ever merges two different Ends, which is also untested.

Fix shape: add a `TestDependency` fixture with two same-named interfaces in different namespaces, one returned from a `suspend` function, and compile it through `nugetCompileInterop`.
