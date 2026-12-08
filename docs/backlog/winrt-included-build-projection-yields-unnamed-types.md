# An included-build `kotlin-winrt` projection yields unnamed types

Found closing out the `kotlin-winrt` runtime-class crossing (ADR-245, #623 slice 4).

Symptom: when an included build substitutes the `kotlin-winrt` projection under another module name, `nugetExtractWinRTNames` writes a table with only its header, and every member naming a projected type skips with `SKIPPED_WINRT_UNNAMED_TYPE`.

Cause: the klib filter in `NugetPlugin.kt` (`winrtNamesTask`) keeps only `ModuleComponentIdentifier`s in the group `io.github.compose-fluent`. No klib of a substituted projection matches that filter, so none reaches the reader. The module still counts as a `kotlin-winrt` module (ADR-246 decision 1 counts a substitution), so the table task runs and writes the empty table instead of failing.

Coverage gap: `NugetWinRTNameTableTest` has no case for a substituted projection or an empty table.

Fix shape: also take the klibs of a substituted project whose classpath carries `@WindowsRuntimeType` types, or fail with a message naming the substitution instead of an empty table.
