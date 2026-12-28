# ADR-246: Packaging, a multi-RID package carries `kotlin-winrt` members as a gated superset of one `net10.0` content file

## Status
Accepted (2026-12-23), GitHub issue #623. Proposed on 2026-12-08. Revised the same day after a conditional GO, and again after an independent review of PR #625 (a staging task before the compile, helper markers, the gate build's source). Corrected on 2026-12-09 to the as-built slice 3: the marker grammar and keys, the else arm, the stage task's comparison rules, the DSL, and what the pre-pack compile runs. Slice 4 then emitted the `winrt` tag and member-level regions (rule (a) and Granularity below, as built). Decision 6 (the nuspec dependency group, the `projection(...)` DSL, a `-windows` package TFM) was built in slice 10 (the as-built note under decision 6).

- Amends [ADR-184](184-configurable-target-framework.md) (platform TFMs as an opt-in), [ADR-138](138-pack-time-interop-compile-check.md) (the compile reads a staged, validated file set, once per gate branch) and [ADR-189](189-cross-target-package-contract.md) (the cross-RID contract tolerates a gated Windows superset).
- Companion of [ADR-245](245-winrt-objects-at-forward-positions.md), which owns the crossing.
- Research memo: [`docs/research/roadmap/winrt-interop.md`](../research/roadmap/winrt-interop.md).

## Context

The user decided on 2026-12-08 that the multi-RID package is the main case: `commonMain`, `mingwX64Main` with `kotlin-winrt` members, Linux and macOS targets, Android and iOS targets. WinRT members exist only in the Windows producer.

Before slice 3 (**verified** by reading, `nuget-plugin/src/main/kotlin/io/github/xxfast/kotlin/native/nuget/`):

- `KONAN_TO_RID` (`NugetPlugin.kt`) maps `mingw_x64`, `macos_arm64`, `macos_x64`, `linux_x64`, `linux_arm64`; any other target (Android, iOS) is skipped and never errors. That stays.
- ADR-189's contract check required every producer's ABI list and `Interop.cs` tokens to equal the first's; a Windows-only member failed the pack.
- `packNuget` validated the producers and shipped `producers.take(1)`'s `Interop.cs`, while `nugetCompileInterop` ran earlier on the first producer's raw KSP output (the first by RID, `linux-x64` before `win-x64`).
- The lexer turned a `#` line into one `DIRECTIVE:` token string and returned no offsets.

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

### 1. Scope: only packages whose `mingwX64` classpath resolves `kotlin-winrt`

Owner decision: packages without `kotlin-winrt` get **no gate**. Nothing in this ADR changes their output (no markers, no staging rewrite, one compile), and a Windows-only member in such a package still fails ADR-189's check with today's message. ("Byte-identical" here means identical to what the same plugin version produces without this ADR; ADR-245's slice 2 bug fixes change shared C# for every package with a bound interface, independently of this ADR.)

**What activates it.** `winrtModules` (`NugetPlugin.kt`) walks the resolution graph of every `mingw*` main compile classpath, once per project, without downloading a klib. The module is a `kotlin-winrt` module when the group `io.github.compose-fluent` has `winrt-runtime`, `winrt-runtime-mingwx64`, `winrt-projections-windows-sdk` or `winrt-projections-windows-sdk-mingwx64` in it. It takes the selected version (an included build's substitution counts), or the requested one when the dependency did not resolve. A module with no mingw target resolves nothing and is never a superset.

### 2. What is gated

A region of the Windows producer is gated when either:

- **(a)** it carries the `winrt` tag. The plugin reads the tag and gates such a region unconditionally, so a single-producer WinRT package still gates and a `net10.0` consumer still compiles. **Slice 4 emits it** on every region that names a `kotlin-winrt` type: the `NugetWinRT` helper (`helper:NugetWinRT`), the `ComUnboxers` table and the `FromHandle<T>` COM arm, the COM boxer entries, and one `member:<Owner>.<Name>` region per member (below). A processor post-pass (`cir/CirWinRTMembers.kt`) finds them from the C# spellings the classifier put on the COM wire;
- **(b)** none of its keys, nor its children's keys, appears in any non-Windows producer. This needs at least one other producer: with the Windows producer alone, rule (b) gates nothing.

The walk stops at a gated region, so the gate covers the **maximal** region all of whose keys are Windows-only (a type whose every nested key is Windows-only gates as one region). Adjacent gated siblings that touch (only whitespace between) share one `#if`/`#endif`. A member present on a non-Windows producer and missing from Windows is not a superset: today's ADR-189 failure.

**Several Windows producers.** With more than one `win-` RID, their marker-stripped tokens must equal each other in full, and the first one is the one gated and shipped. "Elsewhere" is computed from the non-Windows producers only, so a key present on two Windows producers and no other is still Windows-only.

**Granularity.** Whole declarations, helper entries and, since slice 4, members. A member that names a `kotlin-winrt` type anywhere in its text, or calls one that does, gets its own `winrt` region keyed `member:<Owner>.<Name>`, so a WinRT member on a class every producer has (an `expect`/`actual` class, say) gates alone and the class stays. The `[DllImport]`s only such members call are gated with them, and a keyed helper region that calls a gated member gains the `winrt` tag. A Windows-only member with **no** WinRT type in it, inside a class every producer has, still cannot gate: its class key is present elsewhere, so the member fails the comparison (a ROADMAP item). An interface whose every member is gated stays as an empty interface under a single Windows producer (a ROADMAP item).

### 3. Markers and the rewrite

**Grammar.** The processor writes, under a `kotlin-winrt` module's KSP option `nuget.winrtSuperset=true` and only then:

```
#region knnuget [winrt] [abi:<symbol>]... <key>...
...
#region knnuget else
...
#endregion knnuget
```

Every region closes with `#endregion knnuget` (not a bare `#endregion`). A `#region knnuget else` arm directly after a marked region (only whitespace between) is its fallback: what the other producers render where the Windows producer rendered the region. When the region is gated the rewrite emits `#if <gate>` / `#else` / `#endif`, so a consumer without the gate gets the fallback; when it is not gated the arm is dropped. The arm of an interface bridge (`helper:bridge.<interface>`) is also dropped when there are other producers and none of them has its key: no other producer renders a bridge for the interface, so nobody renders the shared form the arm holds. An else arm takes no key and holds no markers of its own. Plain `#region`/`#endregion` pairs may appear and share the nesting stack. A marker spelled inside a string, interpolation or comment is never one, because the plugin reads markers from the lexer's directive offsets.

**Keys** are declaration names, not ABI symbols:

- `decl:<namespace>.<Name>`, with the generic arity appended in C# style (`` `1 ``) so a generic type and its non-generic holder never share one; `decl:<qualified>.box` and similar for per-entry `Factories`, `Boxers` and `Any` entries;
- `namespace:<name>` for the namespace block;
- `helper:<namespace>.<ModelKind>` for a namespace-level helper declaration (keyed by its model class, never its rendered text, so the key cannot vary with content), and finer keys for conditionally emitted members and entries: `helper:NugetMarshal.<member>`, `helper:NugetMarshal.ReadAny.<kind>`, `helper:collection.<type>`, `helper:import.<entry>`, `helper:delegate.<name>`, `helper:async.<name>`, `helper:NugetTasks.<part>`, `helper:NugetAsyncEnumeration`.

Keys are one word; whitespace inside a key is dropped. The shared helpers span the marshal, any, error, callback, bridge, flow and function renderers, not only the three the first draft listed.

**ABI ownership.** Which symbols a gated region owns is the entry points its `[DllImport]`s name, plus any `abi:<symbol>` words on the marker, plus the entry points of a bridge's dropped else arm. The processor writes `abi:` for the `_dispose` exports of a class, value class, enum, object or sealed class and its subclasses and nested types, because the Kotlin side exports one per type while the C# may release through the shared `nuget_dispose` and never import it (ADR-043). A symbol another producer also exports is shared, never owned. The Windows producer's ABI list minus its owned symbols must equal every other producer's list.

**A producer without markers in a superset module** (a `prebuiltRuntimes` producer built by an older plugin or without the option) is refused with ADR-189's "rebuild the original producer" message. An unbalanced marker, a marker that does not start its line, and a `#if` group that crosses a marker boundary (the rewrite could bind its `#else` to the gate) are refused with the offset and the producer's path.

**The rewrite** works on whole lines from the lexer's directive offsets (the lexer now returns each directive's `start` and `end`). A marker line is widened back to its line start and forward through its terminator, and the replacement keeps the same indentation and terminator, so LF, CRLF and a marker on the last line without a terminator all rewrite correctly. Never a line regex over the text.

**The token comparison** strips markers from every non-Windows file and strips markers, gated regions and the owned symbols from the Windows file, then runs ADR-189's comparison. A Windows-only token outside any gated region (a missed marker) fails the pack loudly.

**The bound-wire helper members.** `csharpHelperMembers` (the bound-wire members of `NugetMarshal`) is a region keyed by the wire (`helper:NugetMarshal.GcHandle`; `helper:NugetMarshal.Com` for the COM wire), written by `csharpHelperMembersKey`. The COM wire adds no member to it: its helper is the separate `winrt`-tagged `helper:NugetWinRT`, so the GCHandle members stay the same on every producer.

**What ships.** When something is gated, the Windows producer's rewritten `Interop.cs`. When nothing is gated, the unmarked Windows producer's file, or the first producer's when there is no Windows producer. For a non-superset module, `producers.take(1)`'s file copied byte for byte.

### 4. Gate symbol

`WINDOWS10_0_<B>_0_OR_GREATER` (**verified** for `19041`). The 3.0 branch nests as `#if CSWINRT3_0` inside that (**verified**). No `WINDOWS`-only gate exists (decision 1). `<B>` comes from, in order:

1. **The DSL**, `nuget { winrt { minWindowsSdkBuild = 19041 } }`, under `@ExperimentalNugetWinRTApi` (a `RequiresOptIn(level = ERROR)` annotation; `winrt { }` needs `@OptIn` or `@file:OptIn`). If a projection version is also resolved and the DSL value is lower, a warning names both (the consumer would compile members against an SDK it may not have).
2. **The resolved projection**: the version `10.0.<B>.0` of `winrt-projections-windows-sdk` or its `-mingwx64` module on the `mingwX64` classpath.
3. **Neither**: a configuration error at `nugetStageInterop` naming both ways out, once something is gated (amended 2026-12-23: a module that only has `winrt-runtime` on its classpath, usually through another library, was refused too).

`<B>` must be at least 10240 (the first Windows 10 build); a lower value fails staging. A `<B>` the .NET SDK does not know as a Windows TFM fails branch 2 of the pre-pack compile. **Inferred**: that the error is `NETSDK1140` or similar; the compile failing is what matters.

### 5. Bound-box names are stable by type

ADR-239's bound boxers named their private externs by list index (`Native_bound_box_<n>`), so a Windows-only boxer would renumber the common ones. Under `nuget.winrtSuperset` only, the names come from the type (`Native_<boxEntry>`, `Native_<unboxEntry>`) and each box is its own region; without the option the positional names are unchanged, and no other name is touched. This replaces the first draft's "COM boxers are appended after the manifest ones".

### 6. Dependencies and platform TFMs (amends ADR-184), slice 10

- The nuspec gains a `net10.0-windows10.0.<B>.0` dependency group: the `net10.0` dependencies plus each declared non-`Windows.` projection package. **Verified** (`DepFolder` spike): dependency groups are chosen independently of `contentFiles`.
- DSL: `nuget { winrt { projection(namespace = "Microsoft.UI", packageId = "Microsoft.WindowsAppSDK", version = "1.6.250205002") } }`.
- `targetFramework` keeps `net10.0` (the superset). As an opt-in Windows-only package it will also accept `netX.0-windows10.0.B.0` (four-part; other spellings get a named error) and `netX.0-windows10.0.B.1` with a warning: a `.1` package fails `.0` consumers with `NU1202` (**verified**). The assets key equals the csproj string for platform TFMs (**verified**), so `bind {}` works under `-windows`; the reverse restore project then needs `EnableWindowsTargeting=true` (**inferred**). Android and iOS never error under any TFM.
**As built (slice 10).** Each sentence above was built as written except where this list says otherwise. The `bind {}` under `-windows` sentence rests on the unit rows and the earlier spike, not a run against a real dependency.

- **Nuspec group.** The group is named for the gate framework: the package framework when it is a Windows one at or above the gate build, else `net10.0-windows10.0.<B>.0`. It is written only when something is gated and a projection is declared, so a package with neither keeps its one group. A Windows-only package below the gate build keeps its own group and gains the gate group.
- **DSL.** `nuget { winrt { projection(namespace, packageId, version) } }` under `@ExperimentalNugetWinRTApi`, as written. It is validated when a task reads it, never when it is declared: a `Windows` or `Windows.*` namespace, an empty or malformed one, a blank package id or version, a namespace declared twice with a different package or version, and two versions of one package id are `[nuget]` errors; the same call twice is one call. The KSP option `nuget.winrtProjections` carries the namespaces, matched on a segment boundary (`KotlinWinRTContract.isProjected`), and a declared type is never marked `ABSENT`. The CsWinRT-remapped `Microsoft.UI.Xaml` names (`UNNAMEABLE_TYPES`, from CsWinRT's mapped-types table) skip as `SKIPPED_WINRT_UNSUPPORTED_SHAPE`. The compile check references each projection package with `IncludeAssets="compile"` on the Windows branches, because the package's build targets need MSIX tooling that `dotnet build` does not have (`MSB4062`).
- **`targetFramework`.** `netX.0-windows10.0.<B>.0` with X >= 10 and `<B>` >= 10240, canonical spelling only: a zero-padded build or major, `net10.0-windows`, a casing change or a fifth part is a named error, because the assets key and the nuspec group need the folder NuGet normalizes to. `.1` is accepted for `26100` only, where the plugin pins the CsWinRT 3.0 preview; another build is an error naming `net10.0-windows10.0.26100.1`. The `.1` warning ("packs for CsWinRT 3 consumers only ... NU1202") is printed by `nugetReportDiagnostics` on every run, not at configuration. The folders under `contentFiles/cs`, `lib` and `build`, the nuspec group and every compile branch use the framework; the generated file is the same. `EnableWindowsTargeting` is set on the reverse restore project and on every compile project under a Windows framework. The Android and iOS clause was not exercised.
- **Version guard** (ADR-245). `kotlinWinRTFloor` and `kotlinWinRTTested` in `gradle.properties` (both 0.1.0 today) are baked into the plugin. `nugetReportDiagnostics`, which `packNuget` depends on, warns and never fails: older than the floor, newer than the tested version, or an unreadable version. Only the numeric `major.minor.patch` prefix counts, so `0.1.0-SNAPSHOT` is `0.1.0`.
- **CI.** `ci.yml` runs `scripts/verify-winrt.sh` on the `windows-latest` leg, after a `./gradlew --stop` and a Media Foundation install that cannot fail the leg. The script also runs the consumer rows on CsWinRT 3.0 (`WinRTIntegrationTests3`, an xunit.v3 executable over the same sources, with `CSWINRT3` defined and `using Windows.Foundation` for `await`). Four CsWinRT 2-only rows, in two files, sit behind `#if !CSWINRT3`. The first CI run took 16 minutes for the WinRT step: 181 WinRT integration rows passed and 1 skipped, 178 CsWinRT 3.0 rows with 1 skipped, and 54 WinRT leak rows. There is no WinRT leak suite on CsWinRT 3.0.

### 7. A staging task, then the pre-pack compile of every branch (amends ADR-138)

**Why a new task.** The compile ran before `packNuget` on the first producer's raw KSP output, so it would never see the `#if`-gated file, and branch 1 (`net10.0`) would fail with `CS0234`/`CS0246` on WinRT members. `kspOutputDir` is the first producer by RID, so neither the compile nor `nugetReportDiagnostics` read the Windows producer.

**`nugetStageInterop`** (`NugetStageInteropTask`, `NugetTaskNames.STAGE_INTEROP`), registered for every module beside `nugetCompileInterop`:

- **Inputs:** every local producer's contract dir (the RID map, not `kspOutputDir`), the `prebuiltRuntimes` dir, the first producer's generated C# dir, `winrtSuperset`, `minWindowsSdkBuild`, `projectionSdkBuild` and the target framework. It depends on the KSP tasks and no link task, so `check` never starts linking.
- **Output:** `build/nuget-staged/` holds exactly the `.cs` files that ship (every generated file but `Interop.cs`, copied, plus the chosen `Interop.cs`) and `gate-branches.txt`, one framework per line, empty unless something is gated.
- **Action:** read each producer's contract, run ADR-189's comparison (gate-aware for a superset module: decisions 2 and 3), and write the shipped set. A non-superset module gets a validated, byte-for-byte copy of what `packNuget` shipped before.
- **Wiring:** `nugetCompileInterop` and `packNuget` take the staged dir instead of `kspOutputDir`, and `nugetCompileInterop` reads `gate-branches.txt`. `packNuget` no longer validates the producers or picks `Interop.cs`; it keeps its native-library checks and still writes the prebuilt-runtimes transfer tree, which carries each producer's **raw, marked** `Interop.cs` and `ForwardAbi.json` so a later pack on another host can re-run the comparison. For a superset module `nugetReportDiagnostics` also reads the `win-x64` producer's diagnostics, and repeated lines are de-duplicated. Order: `kspKotlin<Target>`, `nugetStageInterop`, `nugetCompileInterop`, `packNuget`. An ADR-189 mismatch now fails `check` too, not only `packNuget`.
- **Configuration errors** (no known `<B>`, `<B>` below 10240, a markerless producer, a malformed marker) are thrown by this task.

**The compile, once per branch**, at parity with `GeneratedBindingsCheck.csproj`, `TreatWarningsAsErrors` included:

1. the package TFM's `net<major>.0` list, as today, on the staged file (the gate leaves valid C# for a consumer without the symbol);
2. `net10.0-windows10.0.<B>.0` (2.x branch). As built (review of #632), when `<B>` is 19041 the branch pins `WindowsSdkPackageVersion` to `10.0.19041.57` (`WINRT_19041_SDK_PACKAGE_VERSION`), because the name table's `ABSENT` marks were read from that reference; any other `<B>` keeps the version its .NET SDK bundles;
3. `net10.0-windows10.0.26100.1` with `WindowsSdkPackageVersion=10.0.26100.88-preview` and `Microsoft.Windows.CsWinRT` `3.0.0-preview.261104.1` pinned, and `NETSDK1229` suppressed (3.0 branch; without the pins `NETSDK1229` and `CS0246`, **verified**).

Branches 2 and 3 each run in their own directory (`obj/` never shared), add `EnableWindowsTargeting=true`, and restore apart from build. A failed restore of branch 3 is a warning unless `publish { strictCompileCheck }`, matching that flag's "absent SDK skips" rule. A failed restore of branch 2 is always an error, and a compile error in any branch is always an error. Branches 2 and 3 run only when something is gated.

**Where it is proven.** Slice 3's tests run real processor output through the plugin's gate (`Tier1SupersetStagingTest`) and the stage task over hand-written producer directories (`NugetStageInteropTaskTest`, `InteropGateTest`). Slice 4 adds the real module: `scripts/verify-winrt.sh` packs `test-winrt-library` (a `mingwX64` producer with `kotlin-winrt` and a `linuxX64` one) through `nugetStageInterop` and `nugetCompileInterop`, checks that the staged `Interop.cs` is the gated superset, then runs `WinRTIntegrationTests` against the package, and repeats the stage and compile with the Windows producer alone (`-Pwinrt.singleProducer=true`) to prove the `winrt` tag gates by itself. `scripts/verify.sh` runs it on a Windows host.

### 8. RIDs

`win-x64` is the only Windows RID. `win-arm64` is blocked on Kotlin/Native (no `mingw_arm64` target in the 2.4.10 or 2.4.20 `konan.properties`, **verified**); when it ships, `KONAN_TO_RID` gains a row and the gate is unchanged. `prebuiltRuntimes` producers take part like built ones: the OS comes from their `rid` (a `win-` prefix).

## Consequences

- A multi-RID `kotlin-winrt` package packs with Windows-only declarations gated; Android and iOS stay silently skipped; non-WinRT packages ship the same files as today.
- A new task, `nugetStageInterop`, owns producer validation and the shipped-file choice for every module; `nugetCompileInterop` compiles what ships instead of the first producer's raw output. For a non-WinRT module that is the same `Interop.cs` (`producers.take(1)`) and the same common files.
- An interface whose members all name `kotlin-winrt` types stays on the `net10.0` floor with no members, under one producer as under several (decided 2026-12-23). A type gates whole only when no other producer has it, and gating this one under a single producer would take away a name the same package keeps once a second target joins.
- `ForwardAbi.json` keeps schema 1. Every producer of a superset module carries markers; a markerless producer is refused with the rebuild message.
- A `net10.0` consumer on Windows sees only common members; the docs name the minimum `-windows` TFM.
- The pre-pack compile runs three times for a gated package; branch 3 needs network, and degrades to a warning offline unless strict.

## Amendment (2026-12-23): what a second read of the slices found

Each entry is a defect in the merged slices, with the test that now holds it.

- **Two build failures for modules with no `kotlin-winrt`.** `nugetStageInterop` took
  `prebuiltRuntimes` as an `@InputDirectory`, and `check` runs that task, so the documented snippet
  failed `check` on every machine that hadn't downloaded the other host's tree. And
  `nugetExtractWinRTNames` declared the metadata reader unconditionally: its `onlyIf` skipped the
  task, but storing a configuration cache entry resolves the collection first, so any `mingwX64`
  module needed a repository that serves `kotlinx-metadata-klib` (`NugetStageInteropTaskTest`,
  `NugetWinRTNameTableTest`).
- **A leg that doesn't declare `mingwX64`.** It generates no markers, so packing beside a Windows
  producer reported either a C# token difference at the first marker or "rebuild the producer",
  which never helps. Both name the missing target now (`InteropGateTest`).
- **What a gated member leaves behind.** Gating one member at a time left four things on the
  `net10.0` branch that only it needed (`Tier1WinRTMemberSupportTest`):
  - The scope. A class whose only async member is a WinRT one (`actual class Player` with
    `suspend fun load(): MediaSource`) kept `IAsyncDisposable`, `_scopeHandle` and `DisposeAsync`,
    which the other producer doesn't render, so the two never packed together. They gate when no
    member of the owner or anything below it uses the scope on the floor. The arm of a sealed class
    now renders the same `Dispose()` as a class, so the two forms differ by whole lines. A base whose
    async members are all Windows-only over a subclass that owns the scope elsewhere still can't be
    packed: the scope sits on different types, which a gate can't express.
  - The abstract member. A gated `override` left the concrete class without one (CS0534). The `else`
    arm restates the base's signature and throws `PlatformNotSupportedException`.
  - A sibling called like a BCL type. `fun exception()` gated every member with a `catch (Exception)`
    in it, and `val action` every member taking an `Action<int>`, because a sibling was matched by
    its bare name.
  - A static `Flow` property's closing braces, and `KotlinMutableStateFlow.Create` over the bridge
    machinery that had gone.
- **Numbers that every producer shares** (`Tier1SharedAbiStagingTest`). Three of them counted
  declarations only Windows has, so adding one renamed or renumbered what the others export:
  - Overloads. `actual class Deck` with `play(source: MediaSource)` above `play(name: String)` gave
    the shared overload `deck_play_2` on Windows and `deck_play` everywhere else, and the pack
    failed on the first extern. A namesake that names a WinRT type is numbered after every one that
    names none. Declaration order still decides the rest. A class names one in a bound of its type
    parameters, in a supertype its C# base list keeps (`class Reel : Crate<MediaSource>`), or in the
    type it is nested in (`Reel.Cut`), whose own bounds don't count for it. C# leaves
    `IMediaPlaybackSource` and `Iterable<MediaSource>` off a base list, so a class that only
    implements those names none. An interface's bridge, below, splits its members by the same rule.
  - Constructors. The bare `deck_create` was the primary's, and which one is primary is each
    `actual`'s own choice: Windows wraps a `MediaSource` where Linux keeps the shared `name: String`.
    In a `kotlin-winrt` module every public constructor counts, the shared ones first.
  - Sealed arms. `_get_type` answered an arm's position, so a Windows-only arm moved every arm that
    sorts after it. In a `kotlin-winrt` module the number is the hash of the arm's qualified
    name, on every target. Other modules keep the position.
- **A nested type or an arm only Windows has.** Only namespace-level declarations had a region, so
  `class Reel` added inside a shared `class Deck` put its disposal on the region of `Deck` and
  itself nowhere. Each nested type and arm has its own region now, with its `Factories` row and its
  `FromHandle` row under the same rule (`Tier1SharedAbiStagingTest`).
- **An interface C# implements.** The bridge that carries a C# implementation is one export with a
  slot per member, so one Windows-only member (`actual interface Feeder` adding
  `fun play(source: MediaSource)`) gave it two shapes under one name and the RIDs never packed
  together. On `net10.0` the whole bridge was gated away, so a class there could no longer be passed
  at all. Kotlin exports it twice now: `_bridge_create_winrt` over every member, and
  `_bridge_create` over the shared ones, where a Windows-only member throws
  `UnsupportedOperationException`. The gated region holds the first, its `else` arm the second. An
  interface only Windows declares has no shared form to keep, so its bridge gates without an arm. A
  listener pair (ADR-039) splits its subscribe export the same way, and an interface wrapper in a
  `kotlin-winrt` module always keeps its imports on its carrier class, because what used to move them
  there could be a Windows-only member (`Tier1SharedAbiStagingTest`).
- **A listener interface over C#'s own types.** A member of an ADR-039 listener that takes a WinRT
  object, enum or struct, or a bound C# interface, refused the whole pair. It crosses in the box a
  C#-implemented interface slot uses. A listener property that answers with a box (a list, an
  `Instant?`, a WinRT object) called `NugetMarshal.WrapOwned` in modules that didn't render it
  (CS0117); it does now (`Tier1SharedAbiStagingTest`, `ListenerPairTests`).
- An interface with a Windows-only member the bridge refuses still can't be packed beside another
  producer: Windows has no bridge for it and the others do. The pack names the export.
