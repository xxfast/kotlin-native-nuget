# A WinRT type that one C# projection lacks fails the package compile check instead of skipping

Found in the review round of the WinRT interface crossing (ADR-245, #632).

Symptom: a member over a `kotlin-winrt` type that the consumer's C# projection does not contain generates C# that does not compile, so `nugetCompileInterop` fails with `CS0234`. Examples: `Windows.Devices.AllJoyn` types are absent from the CsWinRT 3 26100 reference, and `IStorageProviderUICommand` is absent from the 19041 C# projection. Runtime classes, interfaces and enums are all affected.

Cause: the only source of the `WINRT_HIDDEN_FROM_CSHARP` mark is a hand-listed set of statics and factory interfaces that are internal in a projection (`IAppInfoStatics`). Nothing records which types a given projection lacks.

Fix shape: a second source for the mark, derived from each producer's reference assembly, so the member skips with `SKIPPED_WINRT_HIDDEN_FROM_CSHARP`.
