# Test and documentation gaps after the runtime-class slice

Found closing out the `kotlin-winrt` runtime-class crossing (ADR-245, #623 slice 4).

- No test asserts the exact skip code for a WinRT struct. `Tier1WinRTRuntimeClassTest` checks only that a named `[nuget:` warning appears; the code `SKIPPED_WINRT_UNSUPPORTED_SHAPE` is read from the classifier. Enums are pinned by `Tier1WinRTEnumTest` for the unnamed and undeclared codes; the no-`abiValue` enum shape has no row, and no SDK enum has it.
- The empty-interface-on-the-floor case ([details](winrt-interface-of-only-winrt-members-is-empty-on-the-floor.md)) has no test.
- C# `MediaSource.Dispose()` closing the object for Kotlin is unpinned and undocumented. ADR-245 decision 14 records it as verified on `HttpBaseProtocolFilter` only.
- A value class over a bound C# interface is compiled and text-pinned in Tier 1 but has no runtime row.
