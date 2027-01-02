# Kotlin 2.5.0: pin, floor, tested, and the kotlin-winrt fork proof

Date: 2026-12-20. Status: research, no decision taken. Every claim is labelled **verified** (read in code, an ADR, a published page, or a commit) or **inferred** (not run here). Repo facts were read from `origin/main` at `3c8e1c93`.

## Why now

#623 (WinRT `MediaSource` crossing, ADR-245 and ADR-246) is blocked on a `kotlin-winrt` release that carries `02a93204c` (typed collection ABI, fixes compose-fluent/kotlin-winrt#31). Upstream master is on Kotlin 2.5.0. We want to build the fork `xxfast/kotlin-winrt`, `publishToMavenLocal`, point `test-winrt-library` at it and unskip `WinRTIntegrationTests/StudioHttpTests.cs:84`. The question was whether that forces our own Kotlin pin or range to move.

Short answer: it does not. The fork proof and the Kotlin 2.5.0 question are independent. Section 2 says why; sections 3 to 7 answer the range question on its own merits.

## 1. Facts

### 1.1 This repo

| Fact | Where | Label |
|---|---|---|
| Pin is Kotlin `2.4.10`, KSP `2.3.10`, KotlinPoet `2.2.0`, coroutines `1.10.2` | `gradle/libs.versions.toml` | verified |
| `kotlinFloor=2.4.0`, `kotlinTested=2.4.20`; `kotlinWinRTFloor=kotlinWinRTTested=0.1.0` | `gradle.properties` | verified |
| The included build hand-copies `kotlin("jvm") version "2.4.10"`, `kotlin("plugin.serialization") version "2.4.10"`, `kotlinNativeVersion = "2.4.10"`, `coroutinesVersion = "1.10.2"`, KSP Gradle plugin `2.3.10`, and `kotlinx-metadata-klib:0.0.6` (`compileOnly`) | `nuget-plugin/build.gradle.kts` | verified |
| Floor must be `major.minor.0` of the KGP on the plugin test classpath: `kotlinFloor_matchesTheMinorThisBuildCompilesWith` | `nuget-plugin/src/test/.../NugetKotlinVersionTest.kt:90-97` | verified |
| The pure-function tests use private `floor = "2.4.0"` and `tested = "2.4.20"` vals, not the generated constants. Only `kotlinTested_isNotBelowFloor` reads `KOTLIN_TESTED` | same file, lines 17-18, 101 | verified |
| The below-floor message computes `$abi` from the floor; no literal "2.4" in plugin source | `NugetKotlinVersion.kt:32-34` | verified |
| CI `consumer` job: matrix `[floor, tested]` on `macos-latest`, JDK 17; the behaviour half (fixture-consumer pack, IntegrationTests, LeakTests, 12 to 18 min a leg) runs on a PR only when the diff touches `gradle.properties`, build files, plugin, runtime, annotations, smoke-test, fixture-consumer or `ci.yml`; always on `main`. Step 4 asserts the `test-library` klib `compiler_version` equals the leg and the published runtime's equals the pin | `.github/workflows/ci.yml:296-430` | verified |
| 5 macOS jobs per run is the free plan's concurrency cap | ADR-195 decision 5 | verified |
| `nuget-runtime` and `nuget-annotations` declare `macosX64()`; `KONAN_TO_RID` maps `macos_x64` to `osx-x64`; prerequisites list it as a supported target with no CI | `nuget-runtime/build.gradle.kts:13`, `nuget-annotations/build.gradle.kts:25`, `NugetPlugin.kt:39`, `docs/topics/prerequisites.md` | verified |
| Fixtures declare `mingwX64`, `macosArm64`, and `linuxX64` on Linux hosts; no `macosX64` | `test-library/build.gradle.kts:126-141`, `ci.yml` comment | verified |
| `test-winrt-library` is built by the root build (the pin compiler) in `scripts/verify-winrt.sh` with `--no-daemon -Xmx8g`; it depends on `io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0` from `mingwX64Main` | `test-winrt-library/build.gradle.kts`, `scripts/verify-winrt.sh:50-52` | verified |
| Root repositories: `mavenCentral()` only, no `mavenLocal()` | `settings.gradle.kts` | verified |
| The WinRT name table reads klibs as zip or directory; the filter keeps only external `io.github.compose-fluent` modules, so an included-build substitution yields an empty table and every type skips (`SKIPPED_WINRT_UNNAMED_TYPE`) | `WinRTNamesAction.kt:126`, ROADMAP WinRT section | verified |
| The kotlin-winrt version guard compares the numeric prefix only, so `0.1.0-SNAPSHOT` counts as `0.1.0`; it warns, never fails | ADR-246 decision 10 | verified |
| Gradle wrapper `9.1.0` | `gradle/wrapper/gradle-wrapper.properties` | verified |
| ADR-195's record: `2.5.0-Beta1` warns and builds the smoke consumer (link only, not the fixture-consumer suites) | ADR-195 implementation verification | verified |
| 1.0.0 policy items include "the supported toolchain range"; WinRT is experimental and outside the semver guarantee | `ROADMAP.md` 1.0.0 section | verified |
| ADR-106: on 2.4.10 the generated `Uuid` exports need no `@OptIn(ExperimentalUuidApi::class)`; the OptIn is needed only below 2.4 | `docs/adr/106-uuid-mapping.md:63, 450-458` | verified |

### 1.2 Kotlin and the ecosystem

| Fact | Source | Label |
|---|---|---|
| Kotlin releases: 2.4.0 (2026-06-03), 2.4.10 (2026-07-14), 2.4.20 (2026-09-07), 2.4.21 bug fix (2026-10-08), 2.5.0 (2026-12-02). Planned: 2.5.20 March 2027, 2.6.0 June 2027. No 2.4.30 | kotlinlang.org/docs/releases.html | verified (page read 2026-12-19) |
| Maven Central has `kotlin-stdlib` 2.4.21 and 2.5.0, `kotlin-gradle-plugin` 2.5.0, `kotlin-native-prebuilt` 2.5.0 | repo1.maven.org metadata | verified |
| klib binaries are backwards compatible since 1.9.20 ("the 2.0.x compiler can read binaries produced by the 1.9.2x compiler"). Forward compatibility is not guaranteed ("the 2.0.x compiler is not guaranteed to read binaries produced by the 2.1.x compiler"). No N-1 window is stated for klibs; the three-version window on that page is JVM only | kotlinlang.org/docs/kotlin-evolution-principles.html | verified |
| Forward incompatibility is real, not theoretical: a 2.3.21 compiler skips our 2.4.0-ABI klib with "incompatible ABI version '2.4.0'" and the build fails at compile time | ADR-195 context, by execution | verified |
| KT-71007 "Align KLIB ABI version with the language version", Fixed: the ABI version is the compiler's stable language version (`1.202.0` became `2.2`) | youtrack.jetbrains.com/issue/KT-71007 | verified |
| KT-85359 "ExportKlibToOlderAbiVersion with LV=2.2 is silently ignored", Fixed: "Only one previous language version is supported by `ExportKlibToOlderAbiVersion`"; an older LV silently produced the current ABI, the fix adds a diagnostic | youtrack.jetbrains.com/issue/KT-85359 | verified |
| Kotlin 2.5.0: the compiler emits errors when processing `macosX64`, `tvosX64`, `watchosX64`; macOS on Intel is no longer a Kotlin/Native host; the compiler no longer consumes klibs produced before 1.6.0; "This change doesn't affect the compatibility guarantees" | kotlinlang.org/docs/whatsnew25.html | verified |
| Kotlin 2.5.0 is "fully compatible with Gradle 8.14 through 9.8.1" | same page | verified |
| KSP: 2.3.16 (2026-12-16) is latest; 2.3.15 enforces Gradle 8.13+ and KGP 2.2.10+; KSP 2.3.x is versioned independently of Kotlin | github.com/google/ksp/releases, ADR-195 | verified |
| Whether KSP 2.3.10's embedded analysis handles Kotlin 2.5.0 language constructs in consumer source (full value classes, companion extensions) | no source | inferred, unknown |
| KotlinPoet 2.5.0 (2026-12-17) targets Kotlin 2.5.0 and KSP 2.3.15 | github.com/square/kotlinpoet/releases | verified |
| coroutines 1.11.0 is on Central; 1.10.2 is the pin | repo1.maven.org | verified |

### 1.3 kotlin-winrt, upstream and fork

| Fact | Source | Label |
|---|---|---|
| Only release: v0.1.0 (2026-10-11). Fix commit `02a93204c` is 2026-10-12, in master, 459 commits behind master head `408e359c3` (2026-12-15) | `gh api` | verified |
| xxfast's comment on #31 (2026-12-14): fixed by `02a93204c`, same repro passes on Kotlin 2.5.0 and 2.4.20; issue still open | `gh api` | verified (the "fixed" is the user's own run) |
| Fork `xxfast/kotlin-winrt`: master 1 behind upstream; branches `fix/33-type-registry-race` and `test/31-enum-vector-append`, each one commit ahead | `gh api` | verified |
| Upstream `libs.versions.toml` moved `kotlin` from 2.4.0 to 2.5.0 in `dc85e84e0` (PR #30, 2026-12-02). The build still ships compiler-plugin artifacts for 2.4.0 and 2.4.20 | commit diff | verified |
| Mechanism for 2.4 consumers: `gradle/native-publications.settings.gradle.kts` sets `kotlin.native.version=2.4.0` on every project when any task name starts with `publish`, or when `-PkotlinWinRT.nativePublication=true`. RELEASING.md: "Public `mingwX64` KLIBs and cinterops use the 2.4.0 Native ABI so applications on all three Kotlin versions can link them." It is **not** `ExportKlibToOlderAbiVersion` | commit diff, docs/RELEASING.md | verified |
| Upstream's PR says independent Native consumers on 2.4.0, 2.4.20 and 2.5.0 linked and ran | PR #30 body | verified text, not run here |
| Upstream build host: Windows x64, JDK 25, Gradle 9.4, Visual Studio C++ build tools, Windows SDK 10.0.26100.0. A consumer needs none of that (ADR-244: prebuilt klibs link with no IR plugin) | README, ADR-244 | verified |
| Projection artifact versions follow the SDK baseline; a snapshot build appends `-kotlin-winrt-0.1.0-SNAPSHOT` (e.g. `10.0.26100.0-kotlin-winrt-0.1.0-SNAPSHOT`); `winrt.baseVersion=0.1.0`; the SDK list includes 10.0.19041.0 | docs/USAGE.md, gradle.properties | verified |
| The published 0.1.0 projection klib was built by Kotlin 2.4.10 | ADR-245 decision 1 | verified |

## 2. The fork-based #623 proof

What it needs, in order. None of it depends on our pin, floor or tested.

1. **A Windows host with JDK 25 and the VS C++ build tools** to build the fork (upstream requirement, verified). The generator reads `.winmd` from the installed SDK. Our CI Windows leg runs `verify-winrt.sh` but has no VS tools step, so the fork build is a developer-machine task.
2. **Build the fork at master** (plus `fix/33-type-registry-race` if the registry race matters for the row) with `./gradlew publishToMavenLocal -PkotlinWinRT.projections.windowsSdkVersion=10.0.19041.0`. The `publish` prefix switches Kotlin/Native to 2.4.0 (verified by reading); pass `-PkotlinWinRT.nativePublication=true` as well to be explicit. Expected coordinates: `winrt-runtime[-mingwx64]:0.1.0-SNAPSHOT` and `winrt-projections-windows-sdk[-mingwx64]:10.0.19041.0-kotlin-winrt-0.1.0-SNAPSHOT`. That the SDK property selects the 19041 baseline for the published projection is inferred from the build script; check the local repo listing after publish.
3. **Our side, local edits only**: add `mavenLocal()` to `dependencyResolutionManagement.repositories` in `settings.gradle.kts` (behind a property such as `-Pwinrt.mavenLocal` if it is to be kept), change the `test-winrt-library` dependency to the snapshot coordinate, remove the `Skip` on `StudioHttpTests.cs:84`, run `bash scripts/verify-winrt.sh`. The runtime version `0.1.0-SNAPSHOT` reads as `0.1.0` to the guard (verified prefix rule), so no `kotlinWinRTTested` change for the proof.
4. **Pitfalls**:
   - Do not reuse the Central coordinate `10.0.19041.0` from Maven Local: Gradle takes the first repository that has the module, and the module cache already holds Central's copy. Use the snapshot coordinate (distinct). Same class of problem as the NuGet cache rows in AGENTS.md.
   - Do not use `includeBuild` substitution: the name-table filter keeps only external `io.github.compose-fluent` modules, so every WinRT type would skip (verified ROADMAP item).
   - If the klibs come out at ABI 2.5.0 (a custom task that does not start with `publish`, and no `-PkotlinWinRT.nativePublication=true`), our 2.4.10 compiler skips them with the ADR-195 resolver message and the symptom reads like missing types. Check `default/manifest` `abi_version=2.4.0` in the published klib before debugging anything else.
   - `kotlinx-metadata-klib` 0.0.6 reading a klib built by Kotlin/Native 2.4.0: same minor as today's 0.1.0 (built by 2.4.10). Low risk, inferred.
   - The fork's JVM jars (toolkit, generator) are built by Kotlin 2.5.0. Our fixture resolves only the `mingwX64` variants and applies no kotlin-winrt Gradle or compiler plugin (ADR-244 verified), so no 2.5.0 JVM bytecode reaches our build. Inferred for the published Gradle module metadata of the snapshot.
5. **What the proof buys**: evidence for an upstream release request and for unskipping. The row cannot stay unskipped on `main` against a Maven Local snapshot; it unskips when a kotlin-winrt release with `02a93204c` is on Central and `test-winrt-library` moves to it. At that point `kotlinWinRTTested` (and `kotlinWinRTFloor` if the fixture needs the new runtime API) move, and the `docs/topics/winrt.md` lines about the 0.1.0 `E_INVALIDARG` and the registry race, and ROADMAP lines 211 and 215, are revised.

## 3. Option A: stay on 2.4.x, raise `kotlinTested` to 2.5.0

Range `2.4.0` to `2.5.0`. Pin stays `2.4.10` (or `2.4.21`, see D1).

- **Consumer impact**: none breaking. A 2.5.0 consumer stops seeing the "newer than the last version tested" warning. A 2.4.x consumer is unchanged. Verified by reading `kotlinSupport`.
- **What the fork proof needs from it**: nothing (section 2). A does give the fixture-consumer suites a 2.5.0 leg, which is the first time the real `IntegrationTests` and `LeakTests` run on 2.5.0 (ADR-195 ran only the smoke link on Beta1). The WinRT fixture is built by the root build at the pin, so A does not exercise WinRT on 2.5.0; `-PkotlinVersion=tested` on the root build would, but that rebuilds the runtime on 2.5.0 too (ADR-195 amendment 2026-10-05), so it proves "the repo builds on 2.5.0", not what a consumer gets.
- **CI cost**: zero new jobs. The `tested` leg changes version. The PR touches `gradle.properties`, so the behaviour half runs on the PR (verified path filter) and the green leg is the evidence ADR-195 asks for.
- **Risk**: low. Known unknowns: KSP 2.3.10 under KGP 2.5.0 (2.3.15 enforces KGP 2.2.10+, so the minimum is fine; whether the embedded analysis trips over 2.5.0 consumer source is inferred, and the fixtures use no 2.5 features); the CI step that reads `test-library/build/classes/kotlin/macosArm64/main/klib/test-library/default/manifest` assumes the unpacked klib layout stays (upstream PR #30 mentions handling "Kotlin 2.5's unpacked Native KLIB output"; our path already names the unpacked form; inferred). `nuget-runtime` at ABI 2.4.0 is read by a 2.5.0 consumer under the backward-compatibility guarantee (verified rule).
- **klib ABI**: the published klibs stay 2.4.0; a 2.5.0 consumer reads them (backward, guaranteed). The consumer's own klib is 2.5.0 and is linked only by itself.
- **1.0.0**: consistent with ADR-195's model (floor follows the pin's minor, tested is a one-line fact). The stability policy item can state the rule as "floor is the minor of the compiler that builds the klibs, tested is the newest Kotlin CI has run". Widens the range to two minors, which is what a 1.0 consumer would expect.
- **Disadvantages**: the repo itself keeps building on 2.4.10 and cannot use 2.5 language features (irrelevant to a generator). Each new Kotlin release still needs the one-line bump. 2.4.10 is two bug-fix releases behind 2.4.21.

Files under A:

- `gradle.properties`: `kotlinTested=2.5.0`.
- `docs/topics/prerequisites.md`: a new compatibility row for the next release (`2.4.0` to `2.5.0`), the "Above `2.4.20`" bullet and its example message (use `2.5.20` as the example newer version).
- `docs/adr/195-kotlin-version-range.md`: a dated amendment line recording the tested bump and the green leg (one sentence).
- No test change: the pure-function rows use private vals; `kotlinTested_isNotBelowFloor` stays green.
- No CI change.

## 4. Option B: bump the pin to 2.5.0

Floor moves to `2.5.0` (the guard test forces it), tested `2.5.0`.

- **Consumer impact**: every 2.4.x consumer fails at configuration time with the floor message (loud, by design of ADR-195). A second break the thread did not list: the 2.5.0 compiler errors on `macosX64` (verified), so `nuget-runtime` and `nuget-annotations` must drop the target, the `osx-x64` row leaves the prerequisites table, and a consumer who declared `macosX64` loses the runtime klib for it. That is a release-notes "Breaking changes" entry with two items, in a minor (pre-1.0).
- **What moves**: `gradle/libs.versions.toml` (`kotlin`, and optionally `ksp` 2.3.16, `kotlinpoet` 2.5.0, `coroutines` 1.11.0); `nuget-plugin/build.gradle.kts` (two `version "2.4.10"` plugin lines, `kotlinNativeVersion`, the KSP Gradle plugin line if `ksp` moves, `coroutinesVersion` if `coroutines` moves: AGENTS.md's duplicated-pins warning); `gradle.properties` (`kotlinFloor`, `kotlinTested`); `nuget-runtime/build.gradle.kts` and `nuget-annotations/build.gradle.kts` (remove `macosX64()` and its source-set wiring); `NugetPlugin.kt` `KONAN_TO_RID` (keep or drop the `macos_x64` row; keeping it lets `prebuiltRuntimes` name the RID but nothing can build it); `docs/topics/prerequisites.md` (new row `2.5.0` to `2.5.0`, the floor bullet and message now say `2.5.0` and ABI 2.5, the target table loses `macosX64`); `docs/adr/195-kotlin-version-range.md` amendment; `ci.yml` (nothing required: the `pin` grep follows the catalog; but the `[floor, tested]` matrix runs 2.5.0 twice until 2.5.20 ships, so drop to one leg or accept a duplicate); `release.yml` (nothing); the kotlin-winrt range is untouched (the fork klibs are 2.4.0 ABI and a 2.5.0 compiler reads them, upstream validated 2.5.0 consumers). Kotlin 2.5.0 is compatible with Gradle 9.1.0 (verified range 8.14 to 9.8.1).
- **What the fork proof needs from it**: nothing. Neutral.
- **CI cost**: no new jobs; one redundant leg until 2.5.20. The Windows leg's WinRT link already runs at 8 GB; whether 2.5.0 needs more is inferred (the What's new page tells users of the new KMP compilation scheme to raise the daemon heap; that scheme is separate and not something we would enable).
- **Risk**: the largest. Three independent compilers move at once: the processor's build, the runtime klibs consumers link, and the plugin's own Kotlin. The specific unknown is ADR-060 Tier 1, which runs KSP2 programmatically with `symbol-processing-aa-embeddable:2.3.10` beside `kotlin-compiler-embeddable` at the pin (`nuget-processor/build.gradle.kts:25-26`, verified). KSP's embedded analysis API is built against a particular compiler; mixing it with a 2.5.0 `kotlin-compiler-embeddable` may fail at class-load or diverge in behaviour. Inferred; the fix is a KSP bump, and whether 2.3.16 embeds a 2.5-era compiler is unknown. Also inferred: the ADR-193 compile test resolves `kotlin-native-prebuilt:2.5.0` (exists on Central, verified) and reads the coroutines 1.10.2 klib (older, backward compatible).
- **klib ABI**: published klibs become ABI 2.5.0; no 2.4.x compiler reads them (forward not guaranteed, and ADR-195 showed the refusal is real).
- **1.0.0**: forces the toolchain-range policy decision now, before it is written. If 1.0.0 later says "the floor moves only at a major", then every Kotlin minor after 1.0.0 is a trapped choice. If it says "the floor follows the pin's minor", B is just early. Either way B should follow the policy, not precede it. ROADMAP's 0.11.0 onward is reverse parity; B would ride whichever minor ships next.

## 5. Option C: pin 2.5.0 and keep 2.4 consumers with `-XXLanguage:+ExportKlibToOlderAbiVersion`

ADR-195 alternative 3, deferred there for a 2.3 floor. Re-read for a 2.4 floor under a 2.5.0 pin.

- **Mechanics**: compile `nuget-runtime` and `nuget-annotations` with `-language-version 2.4 -XXLanguage:+ExportKlibToOlderAbiVersion` (free compiler args on the native compilations; inferred that KGP passes them through). Expected `abi_version=2.4.0` in the manifest while `compiler_version=2.5.0`. Floor stays `2.4.0` with pin `2.5.0`, so the guard test must compare the floor to the export language version, not the KGP version, and CI step 4 should assert `abi_version` as well as `compiler_version`.
- **What the ADR-195 deferral got wrong for this case**: the `@OptIn(ExperimentalUuidApi::class)` concern. ADR-106 verified 2.4.10 needs no OptIn; LV 2.4 under a 2.5.0 compiler should behave as 2.4.10 did (inferred). The generated code in a consumer is compiled by the consumer's compiler anyway, so only our two small klibs are affected. The concern was real for a 2.3 floor, not this one.
- **What stands**: KT-85359 says one previous language version only, so this scheme is permanently a one-minor window (2.5 exports 2.4; the day the pin is 2.6, 2.4 drops). It is an unstable `-XX` switch that can vanish in any release. Kotlin 2.5.0 extends consistent cross-module inlining during klib compilation (verified page); whether a klib exported to the 2.4 ABI carries 2.5-only IR that a 2.4.0 compiler rejects at link is inferred and is exactly what a spike would test.
- **Upstream chose the other mechanism**: kotlin-winrt builds its native publications with Kotlin/Native 2.4.0 under KGP 2.5.0 rather than exporting to an older ABI (verified). That is a data point against C and for D2.
- **Consumer impact**: none if it works; `macosX64` still has to go (compiler error, independent of the flag).
- **Fork proof**: nothing.
- **CI cost**: zero jobs; a new manifest assertion.
- **Is a spike worth it now?** No. It only matters if B is wanted and 2.4 consumers matter. If both hold, D2 is the lower-risk way to get the same range. Spike cost if ever wanted: about two hours (build the two klibs with the flag, `unzip -p ... default/manifest`, link the smoke consumer at `-Psmoke.kotlin=floor`).

## 6. Option D: other shapes

### D1. Pin 2.4.21 as an interim

- 2.4.21 is a bug-fix release (2026-10-08, verified). Floor stays `2.4.0` (same minor). Tested should move with it or past it (`2.4.21` or `2.5.0`); nothing enforces tested at or above the pin, but the docs define tested as the highest CI leg.
- Files: `gradle/libs.versions.toml` `kotlin`, the three hand pins in `nuget-plugin/build.gradle.kts` (`kotlin("jvm")`, `kotlin("plugin.serialization")`, `kotlinNativeVersion`), `gradle.properties` `kotlinTested` if it moves, `docs/topics/prerequisites.md` if tested moves. Needs a full `scripts/verify.sh`, which is why it is a free rider on a PR that runs one anyway, not a reason for a PR.
- Consumer impact: none. CI cost: none. Risk: low. Fork proof: nothing.

### D2. Pin 2.5.0 for the JVM side, build the klibs with Kotlin/Native 2.4.x

What kotlin-winrt does. `kotlin.native.version=2.4.21` (or 2.4.0) under KGP 2.5.0 keeps the published klibs at ABI 2.4.0 and the floor at `2.4.0` while the processor and plugin compile on 2.5.0. ADR-195 alternative 4 without the publish matrix.

- Pros: a supported KGP property rather than an `-XX` flag; a real project validated the shape on 2.4.0, 2.4.20 and 2.5.0 consumers (upstream PR #30 text, not run here). `macosX64` survives, because the old Kotlin/Native compiler builds it (inferred).
- Cons: two compilers in one build; the guard test and CI step 4 must read the Kotlin/Native version, not the KGP version; KGP warns on the mismatch (inferred). It also answers nothing we need today, since the processor gains nothing from 2.5.0.

### D3. Do nothing

The fork proof does not need a change. The only cost of waiting is that 2.5.0 consumers see a warning that says "expected to work" without the evidence. A is cheap enough that D3 is not worth choosing.

## 7. Comparison

| | A: tested 2.5.0 | B: pin 2.5.0 | C: pin 2.5.0 + export flag | D1: pin 2.4.21 | D2: KGP 2.5.0, K/N 2.4.x |
|---|---|---|---|---|---|
| Consumer break | none | 2.4.x consumers, and `macosX64` | `macosX64` only | none | none |
| Range | 2.4.0 to 2.5.0 | 2.5.0 to 2.5.0 | 2.4.0 to 2.5.0, one-minor window | 2.4.0 to 2.4.21 or 2.5.0 | 2.4.0 to 2.5.0 |
| Files | 3 | about 12 | about 14 | 4 to 6 | about 12 |
| CI jobs | +0 | +0 (one redundant leg) | +0, +1 assertion | +0 | +0 |
| Biggest unknown | KSP 2.3.10 on 2.5.0 consumer source (inferred low) | Tier 1 AA embeddable vs compiler 2.5.0 (inferred) | 2.5 IR in a 2.4-ABI klib (inferred) | none | KGP/K-N mismatch warnings (inferred) |
| Helps the #623 proof | no | no | no | no | no |
| Release | patch or next minor, no break note | minor, two break notes | minor, one break note | patch | minor, no break |
| 1.0.0 | fits ADR-195 as written | decides the toolchain policy by accident | adds an unstable flag to a 1.0 story | neutral | plausible 1.0 shape if two-minor windows are wanted |

## 8. Recommendation

**Do A now.** One line in `gradle.properties`, the prerequisites table, an ADR-195 amendment line. The PR itself runs the `tested` behaviour half on 2.5.0 (verified path filter), which is the evidence. Take D1 along only if a full `scripts/verify.sh` is being run on that PR anyway.

**Run the #623 proof separately and first**, on a Windows machine with the VS tools, as in section 2. It does not wait on A.

**Do not do B or C now.** B's second break (`macosX64`) and its Tier 1 unknown make it a project of its own, and it pre-empts the 1.0.0 toolchain policy. Write the policy first; the ROADMAP already has the line. When the floor does move, D2 is the shape to evaluate before C, because it is a supported property and a real project runs it.

Suggested policy sentence for the 1.0.0 item, to decide later: the floor is `major.minor.0` of the compiler that builds the published klibs and moves at most once per Kotlin minor, announced in release notes; tested is the newest Kotlin the CI consumer leg has run and moves whenever a release ships.

### Files that change under A

| File | Change |
|---|---|
| `gradle.properties` | `kotlinTested=2.5.0` |
| `docs/topics/prerequisites.md` | new compatibility row for the next release, `2.4.0` to `2.5.0`; the "Above" bullet and its example message use `2.5.20` |
| `docs/adr/195-kotlin-version-range.md` | one dated amendment line: tested raised to 2.5.0, consumer leg green on the PR |

Nothing in `nuget-plugin/build.gradle.kts`, `ci.yml`, `release.yml`, the tests or the kotlin-winrt range moves.

### Files for the #623 proof (local, not for `main` until a kotlin-winrt release)

| File | Change |
|---|---|
| `settings.gradle.kts` | `mavenLocal()` in `dependencyResolutionManagement.repositories`, behind a property if kept |
| `test-winrt-library/build.gradle.kts` | projection coordinate to the fork's snapshot version |
| `WinRTIntegrationTests/StudioHttpTests.cs` | remove the `Skip` at line 84 |

On a release: `gradle.properties` (`kotlinWinRTTested`, and `kotlinWinRTFloor` if the fixture needs the new API), `test-winrt-library/build.gradle.kts` (the released coordinate), `docs/topics/winrt.md` (the 0.1.0 defect notes near lines 403 and 454), `ROADMAP.md` (lines 211 and 215).

## 9. Open items a spike would settle

1. The fixture-consumer suites on Kotlin 2.5.0 (A's CI leg answers this; nothing to do by hand).
2. Whether `symbol-processing-aa-embeddable:2.3.10` loads beside `kotlin-compiler-embeddable:2.5.0` (only if B is ever wanted).
3. Whether a klib exported with `ExportKlibToOlderAbiVersion` from 2.5.0 links under 2.4.0 (only if C is ever wanted).
4. The fork's published coordinates and `abi_version` after `publishToMavenLocal` (section 2, step 2; the first thing to check on the Windows box).

