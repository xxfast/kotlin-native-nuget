# ADR-246: Packaging, a multi-RID package carries `kotlin-winrt` members as a gated superset of one `net10.0` content file

## Status
Proposed (2026-12-08), GitHub issue #623. Revised the same day after a conditional GO, and again after an independent review of PR #625 (a staging task before the compile, helper markers, the gate build's source).

- Amends [ADR-184](184-configurable-target-framework.md) (platform TFMs as an opt-in), [ADR-138](138-pack-time-interop-compile-check.md) (the compile reads a staged, validated file set, once per gate branch) and [ADR-189](189-cross-target-package-contract.md) (the cross-RID contract tolerates a gated Windows superset).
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

Owner decision: packages without `kotlin-winrt` get **no gate**. Nothing in this ADR changes their output (no markers, no staging rewrite, one compile), and a Windows-only member in such a package still fails ADR-189's check with today's message. ("Byte-identical" here means identical to what the same plugin version produces without this ADR; ADR-245's slice 2 bug fixes change shared C# for every package with a bound interface, independently of this ADR.)

**What activates it.** The module's `mingwX64` compile classpath resolves `io.github.compose-fluent:winrt-runtime-mingwx64` (the `kotlin-winrt` runtime; module names **verified** in the local Gradle cache, `winrt-runtime-mingwx64` and `winrt-projections-windows-sdk-mingwx64`). Detection is by module coordinate on the resolved classpath, done once by the plugin.

### 2. What is gated

In a `kotlin-winrt` package, a region is gated if either:

- **(a)** the processor tagged it `winrt`: every region whose generated text mentions a WinRT type or helper (`NugetWinRT`, the `#pragma warning disable KNNUGETWINRT001`, a struct length check, the `ComUnboxers` table and the enum and struct `Factories`/`Boxers` entries, a member with a WinRT type in its signature). Gated **unconditionally**, so a single-producer WinRT package still gates and a `net10.0` consumer still compiles;
- **(b)** its key is absent from every non-Windows producer. Each region carries a key: its owned ABI symbols if any, else a **declaration identity** (the Kotlin FQN plus member name). The identity key covers declarations that export nothing.

  **Verified** by reading `test-library/build/.../mingwX64Main/resources/ForwardAbi.json`: a member-bearing enum does export symbols (`kn_testlibrary_cat__mood_box_entry`, getters). **Inferred**: a member-less enum or a plain interface declaration exports none, which is why the identity key exists.

The gate covers the **maximal** region all of whose keys are Windows-only (a type whose every member is Windows-only is gated as one region), not merely the outermost marked one. A member present on a non-Windows producer and missing from Windows is not a superset: today's ADR-189 failure.

### 3. Markers and the rewrite

- **Who emits markers.** Decision 2(b) compares keys across producers, so every producer must carry them, not only `mingwX64`. The plugin passes a KSP option (`nuget.winrtSuperset=true`) to **every** target's KSP run of a module whose `mingwX64` compile classpath resolves `kotlin-winrt`; with it set, each producer emits `#region knnuget <tag> <key>` / `#endregion` lines. Without it (every non-WinRT module), no producer emits markers and output is byte-identical to today.
- **Conditional shared helpers are marked too.** The shared C# is not one fixed block: helpers appear only when a file needs them, for example `NugetBytesNative` ("only exists in a file that planned a `ByteArray` somewhere", `cir/CirMarshalRenderer.kt:678`, class at `:1027`), `NugetListNative` (`:1045`), the `ReadAny` `case` arms behind `includesList`/`includesSet`/`includesMap`/`includesBytes` (`cir/CirAnyRenderer.kt:67-77`) and the matching `WrapAnyReference` arms (`:123-133`). If only the Windows producer reaches a `ByteArray` (a WinRT struct, ADR-245 decision 9), its file has helpers the Linux file lacks, and the token comparison fails although nothing is wrong. So under the option, every **conditionally emitted** helper class, method, dictionary entry and `switch` arm in `CirMarshalRenderer`, `CirAnyRenderer` and `CirErrorRenderer` is wrapped in a marker whose key is a helper identity (`helper:<ClassName>`, `helper:<ClassName>.<member>`, `helper:ReadAny.case<N>`). Decision 2(b) then gates it on Windows when no other producer emitted it. **Inferred**: that these three renderers hold every conditional shared helper; slice 3 lists each `if (helper.` / `includes` branch in its PR, and the synthetic two-producer test (decision 7) has a Windows-only `ByteArray` member to prove it.
- **A producer without markers in a WinRT package** (a `prebuiltRuntimes` producer built on another host by an older plugin, or without the option) is refused with ADR-189's existing "rebuild the original producer" message. A key list in a separate file beside `ForwardAbi.json` was the alternative; markers in `Interop.cs` were chosen because the file already travels with every producer and the comparison already reads it.
- **The rewrite** works from directive offsets. The lexer (`ForwardPackageContract.kt:172-175`) today returns only token strings, so it is extended to return each directive's offsets. Its directive offsets start at the `#` (after any indentation, which the whitespace skip consumed) and end before the `\n` (`source.indexOf('\n', index)`, `:173`), so a CRLF line's `\r` sits inside the directive text. The rewrite therefore widens each marker to the **whole line**: back from the `#` to the previous `\n` (or file start), taking the indentation, and forward through the `\r\n` or `\n`. It writes the replacement line with the same indentation and the same terminator it removed. Never a line regex over the text. Unit tests: an indented marker, a CRLF file, an LF file, and a marker on the last line without a terminator.
- **The token comparison** strips gated regions and markers from the Windows file and compares with each non-Windows producer's file stripped of markers. A Windows-only token outside any gated region (a missed marker) fails the pack loudly.
- **The ABI-list comparison** uses the Windows producer's ABI list minus the symbols owned by gated regions; that must equal every other producer's list exactly.
- `producers.take(1)` (`PackNugetTask.kt:177`) stays unless something is gated; then the Windows producer's rewritten file is shipped. Both choices are made in `nugetStageInterop` (decision 7).

### 4. Gate symbol

`WINDOWS10_0_<B>_0_OR_GREATER` (**verified** for `19041`). The 3.0 branch nests as `#if CSWINRT3_0` (**verified**). No `WINDOWS`-only gate exists (decision 1). `<B>` comes from, in order:

1. **The DSL**, `nuget { winrt { minWindowsSdkBuild = 19041 } }` (under `@ExperimentalNugetWinRTApi`), when set. If a projection version is also resolved and the DSL value is lower, a warning names both (the consumer would compile members against an SDK it may not have).
2. **The resolved projection**: the version `10.0.<B>.0` of `io.github.compose-fluent:winrt-projections-windows-sdk-mingwx64` on the `mingwX64` compile classpath.
3. **Neither**: a configuration error at `nugetStageInterop`, naming both ways out: "`kotlin-winrt` is on the `mingwX64` classpath but no Windows SDK build is known for the gate: add `winrt-projections-windows-sdk` or set `nuget { winrt { minWindowsSdkBuild = ... } }`". A module using `winrt-runtime` with only a non-SDK projection (Windows App SDK) lands here.

A `<B>` the .NET SDK does not know as a Windows TFM fails branch 2 of the pre-pack compile (decision 7), loud. **Inferred**: that the error is `NETSDK1140` or similar; the compile failing is what matters.

### 5. Nothing is renumbered

The ADR-239 bound boxers name their private externs by list index (`cir/CirMarshalRenderer.kt:216-245`, **verified**). COM boxers are appended **after** the manifest ones, so every existing extern keeps its number and the common tokens match across producers. The same holds for the enum and struct `Factories`/`Boxers` entries and the `ComUnboxers` table of ADR-245 (all appended or gated). Nothing is renamed: the earlier memo line saying slice 1 renames the boxers was wrong; slice 1 keeps today's names and output.

### 6. Dependencies and platform TFMs (amends ADR-184)

- The nuspec gains a `net10.0-windows10.0.<B>.0` dependency group: the `net10.0` dependencies plus each declared non-`Windows.` projection package. **Verified** (`DepFolder` spike): dependency groups are chosen independently of `contentFiles`.
- DSL, annotated with `@ExperimentalNugetWinRTApi`, a `@RequiresOptIn(level = ERROR)` marker mirroring ADR-181 (owner decision; it drops to `WARNING` only if a ProjectBuilder test shows `@file:OptIn` failing in a `.gradle.kts`):

  ```kotlin
  nuget { winrt { projection(namespace = "Microsoft.UI", packageId = "Microsoft.WindowsAppSDK", version = "1.6.250205002") } }
  ```

- `targetFramework` keeps `net10.0` (the superset). As an opt-in Windows-only package it also accepts `netX.0-windows10.0.B.0` (four-part; other spellings get a named error) and `netX.0-windows10.0.B.1` with a warning: a `.1` package fails `.0` consumers with `NU1202` (**verified**), and its consumers set `WindowsSdkPackageVersion` themselves (**inferred**: a package's targets apply after restore). The assets key equals the csproj string for platform TFMs (**verified**), so `bind {}` works under `-windows`; the reverse restore project gets `EnableWindowsTargeting=true` (**inferred**, ProjectBuilder test). Android and iOS never error under any TFM.

### 7. A staging task, then the pre-pack compile of every branch (amends ADR-138)

**Why a new task.** Today `nugetCompileInterop` runs **before** `packNuget` and compiles the raw KSP output (`NugetCompileInteropTask.kt:118-136`; `task.generatedCsDirs.from(kspOutputDir)`, `NugetPlugin.kt:680`), and `packNuget` is what validates the producers and picks the shipped `Interop.cs` (`PackNugetTask.kt:153, 174-177`). The compile would never see the `#if`-gated file; branch 1 (`net10.0`) would fail with `CS0234`/`CS0246` on the WinRT members. Also, `kspOutputDir` is the **first** producer by RID (`contractDirs` is `sortedBy { it.rid }`, then `values.firstOrNull()`, `NugetPlugin.kt:634-646`, **verified** by reading): with `mingwX64` + `linuxX64` that is `linux-x64`, so neither the compile nor `nugetReportDiagnostics` (`:662-668`) reads the Windows producer today.

**`nugetStageInterop`** (`NugetStageInteropTask`, `NugetTaskNames.STAGE_INTEROP`; the name follows the `nuget<Verb><Noun>` tasks beside it and is confirmed against them in slice 3). Registered for every module, beside `compileInterop` (`NugetPlugin.kt:675`):

- **Inputs:** every local producer's contract dir (`contractDirs`, the RID map, not `kspOutputDir`), the `prebuiltRuntimes` dir, `winrtSuperset: Property<Boolean>` (decision 1's detection), `gateBuild: Property<Int>` (decision 4, absent when not WinRT). `dependsOn(kspTask)`. **No link outputs**: `forwardPackageProducers(locals, contracts, prebuilt)` reads only `locals.keys` (`ForwardPackageContract.kt:13-21`, **verified** by reading), so the stage task passes `contractDirs` for both and never depends on a link task; `check` does not start linking.
- **Output:** `@OutputDirectory stagedDir` = `build/nuget-staged/`, holding exactly the `.cs` files that ship, and `gate-branches.txt` (empty unless something is gated).
- **Action:** build the producers with `forwardPackageProducers(...)` (the function `packNuget` uses), run `validateForwardPackageContracts` (gate-aware for a WinRT module: decisions 2 and 3), then write the shipped set: the common generated files plus `producers.take(1)`'s `Interop.cs` (today's choice), or, when anything is gated, the Windows producer's rewritten `Interop.cs`. For a non-WinRT module it is a validated copy of what `packNuget` ships today.
- **Wiring** (outputs, not only `dependsOn`, so Gradle infers the order and caching):
  - `compileInterop.generatedCsDirs.from(stage.flatMap { it.stagedDir })`, replacing `kspOutputDir` at `NugetPlugin.kt:680`; `compileInterop.gateBranches.set(stage.flatMap { it.gateBranchesFile }.map(::readLines))`.
  - `packNuget.generatedCsDirs.from(stage.flatMap { it.stagedDir })`, replacing `:751`. The reverse shims keep their own `generatedCsDirs.from(...)` on both tasks (`:411, 417`), untouched. `packNuget` **stops** calling `validateForwardPackageContracts` (`PackNugetTask.kt:153`) and stops selecting `Interop.cs` (`:174-177`): the validation and the choice move into the stage task, they are not run twice. `packNuget` keeps its native-library checks and still builds `producers` itself for them and for `writePrebuiltRuntimesOutput` (`PackNugetTask.kt:140-168`). The prebuilt-runtimes transfer output carries each producer's **raw, marked** `Interop.cs` and `ForwardAbi.json`, never the staged file, so a later pack on another host can re-run the comparison. `requireGeneratedCsDir` (`PackNugetTask.kt:213-219`) only checks that the dir exists; its error message names the producing task from known layouts (`generatedCsProducer`), which gains the staged layout.
  - For a WinRT module, `reportDiagnostics.diagnosticsFiles` also takes the `win-x64` producer's dir, so the `WINRT_*` skip codes (ADR-245 decision 13) reach the console. A non-WinRT module's diagnostics are unchanged.
  - Order: `kspKotlin<Target>` (all) then `nugetStageInterop` then `nugetCompileInterop` then `packNuget`. `check` still depends on `nugetCompileInterop` (`:713-717`).
- **Configuration errors** (the `<B>` error of decision 4, a markerless producer in a WinRT module) are thrown by this task, so `check` reports them too.

**The compile, once per branch**, at parity with `GeneratedBindingsCheck.csproj` (`NugetCompileInteropTask.kt:62-69`), `TreatWarningsAsErrors` included. `compileTargetFrameworks` (`:36-46`) today maps the package TFM through `net(\d+)\.0` to a `net<major>.0` list; it gains the stage task's branch list:

1. the package TFM's `net<major>.0` list, as today (the gate leaves valid C#);
2. `net10.0-windows10.0.<B>.0` (2.x branch);
3. `net10.0-windows10.0.26100.1` with the plugin's pinned `WindowsSdkPackageVersion` and `Microsoft.Windows.CsWinRT` preview (3.0 branch; without them `NETSDK1229`, `CS0246`, **verified**).

For a `-windows` **package** TFM (decision 6's opt-in, slice 10) `compileTargetFrameworks` accepts `net(\d+)\.0-windows10\.0\.(\d+)\.([01])` and returns that TFM verbatim as the only branch (no `net10.0` consumer exists), with the 3.0 pins when the revision is `1`. Any other `-windows` spelling is already refused by decision 6's validation before this point.

Branches 2 and 3 add `EnableWindowsTargeting=true` (**inferred** needed off Windows). A failed **restore** of branch 3's preview packages is a warning unless `publish { strictCompileCheck }` (`NugetCompileInteropTask.kt:157-163`), matching that flag's existing "absent SDK skips" rule; a compile error in any branch is always an error.

**Where it is proven: slice 3.** The branches need gated C# that ADR-245's COM slices have not emitted yet, so slice 3's tests use a **synthetic producer**: hand-written `prebuiltRuntimes/win-x64/` and `linux-x64/` producer dirs whose `Interop.cs` has a `winrt`-tagged region, a stub `NugetWinRT` class, a `#if CSWINRT3_0` block, an `unsafe` member and a Windows-only `ByteArray` helper, plus their `ForwardAbi.json`. Rule 2(b) is also tested for real: a module with `kotlin-winrt` on its `mingwX64` classpath and a `mingwX64`-only member of plain types (`fun windowsOnly(): Int`), no WinRT type involved.

### 8. RIDs

`win-x64` is the only Windows RID. `win-arm64` is blocked on Kotlin/Native (no `mingw_arm64` target in the 2.4.10 or 2.4.20 `konan.properties`, **verified**); when it ships, `KONAN_TO_RID` gains a row and the gate is unchanged. `prebuiltRuntimes` producers take part like built ones: the OS comes from their `rid`.

## Consequences

- A multi-RID `kotlin-winrt` package packs with Windows-only members gated; Android and iOS stay silently skipped; non-WinRT packages ship the same files as today.
- A new task, `nugetStageInterop`, owns producer validation and the shipped-file choice for every module; `nugetCompileInterop` compiles what ships instead of the first producer's raw output. For a non-WinRT, single-producer module that is the same file; for a multi-RID non-WinRT module it is the same `Interop.cs` (`producers.take(1)`) and the same common files.
- `ForwardAbi.json` keeps schema 1. Every producer of a WinRT module carries markers; a markerless producer in such a package is refused with the rebuild message.
- A `net10.0` consumer on Windows sees only common members; the docs name the minimum `-windows` TFM.
- The pre-pack compile runs three times for a WinRT package; branch 3 needs network, and degrades to a warning offline unless strict.
