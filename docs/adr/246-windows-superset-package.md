# ADR-246: Packaging, a multi-RID package carries `kotlin-winrt` members as a gated superset of one `net10.0` content file

## Status
Proposed (2026-12-08), GitHub issue #623. Revised the same day after a conditional GO.

- Amends [ADR-184](184-configurable-target-framework.md) (platform TFMs as an opt-in), [ADR-138](138-pack-time-interop-compile-check.md) (one compile per gate branch) and [ADR-189](189-cross-target-package-contract.md) (the cross-RID contract tolerates a gated Windows superset).
- Companion of [ADR-245](245-winrt-objects-at-forward-positions.md), which owns the crossing.
- Research memo: [`docs/research/roadmap/winrt-interop.md`](../research/roadmap/winrt-interop.md).

## Context

The user decided on 2026-12-08 that the multi-RID package is the main case: `commonMain`, `mingwX64Main` with `kotlin-winrt` members, Linux and macOS targets, Android and iOS targets. WinRT members exist only in the Windows producer.

Today (**verified** by reading, `nuget-plugin/src/main/kotlin/io/github/xxfast/kotlin/native/nuget/`):

- `KONAN_TO_RID` (`NugetPlugin.kt:22-28`) maps `mingw_x64`, `macos_arm64`, `macos_x64`, `linux_x64`, `linux_arm64`; any other target (Android, iOS) is skipped (`:182`) and never errors. That stays.
- ADR-189's `validateForwardPackageContracts` (`ForwardPackageContract.kt:40-94`) requires every producer's ABI list and `Interop.cs` tokens to equal the first's; a Windows-only member fails the pack. `ForwardPackageProducer` already carries the `rid` (`ForwardPackageContract.kt:11`), which gives the OS.
- `PackNugetTask.kt:174-177` ships `producers.take(1)`'s `Interop.cs`.
- The lexer turns a `#` line into one `DIRECTIVE:` token string (`ForwardPackageContract.kt:172-175`); it does not return offsets today. (The earlier revision read `:130` as "comments are refused inside braces"; that check is inside interpolated-string holes only, so it says nothing about markers.)

## Alternatives Considered

### 1. One `net10.0` content file, WinRT regions under `#if` (chosen)

**Verified** (`scratchpad/winrt/superset/`, consumer `AllowUnsafeBlocks=false`), one `contentFiles/cs/net10.0/OneFile.cs` with WinRT members under `#if WINDOWS10_0_19041_0_OR_GREATER`, a nested `#if CSWINRT3_0`, an `unsafe` member, and `build/net10.0/OneFolder.targets` setting `AllowUnsafeBlocks`:

| consumer TFM | compiled |
|---|---|
| `net10.0`, `net10.0-windows`, `net10.0-windows10.0.17763.0` | common only |
| `net10.0-windows10.0.19041.0` | common + WinRT, 2.x branch |
| `net10.0-windows10.0.26100.1` | common + WinRT, 3.0 branch |

### 2. Two content folders

**Verified broken**: `19041.0` and `26100.1` consumers got only the `-windows` folder and lost every common member (nearest folder only).

### 3. A `-windows` package TFM as the route

Cannot serve Linux or macOS consumers. Kept only as an opt-in (decision 6).

### 4. Gate in the processor

KSP runs per target and never sees the other targets' ABI. It can mark regions, not decide the Windows-only set.

## Decision

### 1. Scope: only packages whose `mingwX64` producer resolves `kotlin-winrt`

Owner decision: packages without `kotlin-winrt` get **no gate**. Their output is byte-identical to today, and a Windows-only member in such a package still fails ADR-189's check with today's message.

### 2. What is gated

In a `kotlin-winrt` package, a region is gated if either:

- **(a)** the processor tagged it `winrt`: every region whose generated text mentions a WinRT type or helper (`NugetWinRT`, the `#pragma warning disable KNNUGETWINRT001`, a `sizeof` check, a member with a WinRT type in its signature). Gated **unconditionally**, so a single-producer WinRT package still gates and a `net10.0` consumer still compiles;
- **(b)** its key is absent from every non-Windows producer. Each region carries a key: its owned ABI symbols if any, else a **declaration identity** (the Kotlin FQN plus member name). The identity key covers declarations that export nothing.

  **Verified** by reading `test-library/build/.../mingwX64Main/resources/ForwardAbi.json`: a member-bearing enum does export symbols (`kn_testlibrary_cat__mood_box_entry`, getters). **Inferred**: a member-less enum or a plain interface declaration exports none, which is why the identity key exists.

The gate covers the **maximal** region all of whose keys are Windows-only (a type whose every member is Windows-only is gated as one region), not merely the outermost marked one. A member present on a non-Windows producer and missing from Windows is not a superset: today's ADR-189 failure.

### 3. Markers and the rewrite

- **Who emits markers.** Decision 2(b) compares keys across producers, so every producer must carry them. The plugin passes a KSP option (`nuget.winrtSuperset=true`) to **every** target's KSP run of a module whose `mingwX64` compile classpath resolves `kotlin-winrt`; with it set, each producer emits `#region knnuget <tag> <key>` / `#endregion` lines. Without it (every non-WinRT module), no producer emits markers and output is byte-identical to today.
- **A producer without markers in a WinRT package** (a `prebuiltRuntimes` producer built on another host by an older plugin, or without the option) is refused with ADR-189's existing "rebuild the original producer" message. A key list in a separate file beside `ForwardAbi.json` was the alternative; markers in `Interop.cs` were chosen because the file already travels with every producer and the comparison already reads it.
- **The rewrite** works from directive offsets. The lexer (`ForwardPackageContract.kt:172-175`) today returns only token strings, so it is extended to return each directive's start and end offsets. The plugin replaces whole marker lines at those offsets, preserving each line's original ending (CRLF exact). Never a line regex over the text.
- **The token comparison** strips gated regions and markers from the Windows file and compares with each non-Windows producer's file stripped of markers. A Windows-only token outside any gated region (a missed marker) fails the pack loudly.
- **The ABI-list comparison** uses the Windows producer's ABI list minus the symbols owned by gated regions; that must equal every other producer's list exactly.
- `producers.take(1)` (`PackNugetTask.kt:177`) stays unless something is gated; then the Windows producer's rewritten file is shipped.

### 4. Gate symbol

`WINDOWS10_0_<B>_0_OR_GREATER`, `10.0.<B>.0` being the resolved `winrt-projections-windows-sdk` version (**verified** for `19041`). The 3.0 branch nests as `#if CSWINRT3_0` (**verified**). No `WINDOWS`-only gate exists (decision 1).

### 5. Nothing is renumbered

The ADR-171 boxers name their private externs by list index (`cir/CirMarshalRenderer.kt:216-245`, **verified**). COM boxers are appended **after** the manifest ones, so every existing extern keeps its number and the common tokens match across producers.

### 6. Dependencies and platform TFMs (amends ADR-184)

- The nuspec gains a `net10.0-windows10.0.<B>.0` dependency group: the `net10.0` dependencies plus each declared non-`Windows.` projection package. **Verified** (`DepFolder` spike): dependency groups are chosen independently of `contentFiles`.
- DSL, annotated with `@ExperimentalNugetWinRTApi`, a `@RequiresOptIn(level = ERROR)` marker mirroring ADR-181 (owner decision; it drops to `WARNING` only if a ProjectBuilder test shows `@file:OptIn` failing in a `.gradle.kts`):

  ```kotlin
  nuget { winrt { projection(namespace = "Microsoft.UI", packageId = "Microsoft.WindowsAppSDK", version = "1.6.250205002") } }
  ```

- `targetFramework` keeps `net10.0` (the superset). As an opt-in Windows-only package it also accepts `netX.0-windows10.0.B.0` (four-part; other spellings get a named error) and `netX.0-windows10.0.B.1` with a warning: a `.1` package fails `.0` consumers with `NU1202` (**verified**), and its consumers set `WindowsSdkPackageVersion` themselves (**inferred**: a package's targets apply after restore). The assets key equals the csproj string for platform TFMs (**verified**), so `bind {}` works under `-windows`; the reverse restore project gets `EnableWindowsTargeting=true` (**inferred**, ProjectBuilder test). Android and iOS never error under any TFM.

### 7. Pre-pack compile (amends ADR-138)

For a package with a gated region, `nugetCompileInterop` compiles the shipped file once per branch, at parity with `GeneratedBindingsCheck.csproj` (`NugetCompileInteropTask.kt:62-69`), `TreatWarningsAsErrors` included:

1. `net10.0` (the gate leaves valid C#);
2. `net10.0-windows10.0.<B>.0` (2.x branch);
3. `net10.0-windows10.0.26100.1` with the plugin's pinned `WindowsSdkPackageVersion` and `Microsoft.Windows.CsWinRT` preview (3.0 branch; without them `NETSDK1229`, `CS0246`, **verified**).

Branches 2 and 3 add `EnableWindowsTargeting=true` (**inferred** needed off Windows). A failed **restore** of branch 3's preview packages is a warning unless `publish { strictCompileCheck }` (`NugetCompileInteropTask.kt:157-163`), matching that flag's existing "absent SDK skips" rule; a compile error in any branch is always an error.

### 8. RIDs

`win-x64` is the only Windows RID. `win-arm64` is blocked on Kotlin/Native (no `mingw_arm64` target in the 2.4.10 or 2.4.20 `konan.properties`, **verified**); when it ships, `KONAN_TO_RID` gains a row and the gate is unchanged. `prebuiltRuntimes` producers take part like built ones: the OS comes from their `rid`.

## Consequences

- A multi-RID `kotlin-winrt` package packs with Windows-only members gated; Android and iOS stay silently skipped; non-WinRT packages are byte-identical to today.
- `ForwardAbi.json` keeps schema 1. Every producer of a WinRT module carries markers; a markerless producer in such a package is refused with the rebuild message.
- A `net10.0` consumer on Windows sees only common members; the docs name the minimum `-windows` TFM.
- The pre-pack compile runs three times for a WinRT package; branch 3 needs network, and degrades to a warning offline unless strict.
