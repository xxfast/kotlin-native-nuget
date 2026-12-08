# The superset staging tests have three gaps

Found while closing out the `kotlin-winrt` superset package (ADR-246, #623 slice 3). Each gap is a case no test reaches; none is a known bug.

- **Included builds.** The `kotlin-winrt` detection (`winrtModules` in `NugetPlugin.kt`) reads the resolved graph and takes the selected version, so an included build that substitutes the module should resolve (inferred, not run). No test substitutes `kotlin-winrt` through a composite build and walks the result.
- **Configuration cache.** The configuration-cache test for the new providers was never run red against the old ones, so it may pass for a reason other than the fix.
- **Stable bound names.** Under `nuget.winrtSuperset`, bound-box helper names come from the type (`Native_<boxEntry>`) instead of the index. `CirStableBoundNamesTest` covers the renderer only; no Tier 1 or integration test compiles two producers with different bound sets and compares them.

Fix shape: a ProjectBuilder or TestKit case with an included build for the first, a red run of the second against the previous commit, and a two-producer Tier 1 case for the third.
