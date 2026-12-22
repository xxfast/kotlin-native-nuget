# ADR-245: Forward, `kotlin-winrt` types cross as their CsWinRT projected types on the `BoundInterface` route with a sealed COM wire

## Status
Accepted (2026-12-23), GitHub issue #623. Proposed on 2026-12-08, shipped as slices 1 to 10, then corrected after a review of the whole range.

- Replaces the projection plan of [ADR-244](244-winrt-abi-from-kotlin-native.md), which is Rejected.
- Packaging (multi-RID superset, platform TFMs, pre-pack compile) is [ADR-246](246-windows-superset-package.md).
- Amends [ADR-088](088-kotlin-implemented-interfaces-at-forward-positions.md) (a `wire` on `BoundInterface`). ADR-242 is not amended.
- Departs, stated, from the intent behind `AGENTS.md:46` ("A `when` over `BridgeType` never ends in `else`: list every variant so adding one is a compile error at each site"): two new facts are **fields**, `BoundInterface.wire` and `ValueClass.csharpEnum`, so the compiler does not find the sites that read them (decisions 3 and 7 say what finds them instead).
- Fifth revision, after an independent review of PR #625 (round 6 in the memo). Fourth revision, same day, after a NO-GO gate review. The user decided: no deferrals, the multi-RID superset is the main case, an experimental marker. Upstream issues: [kotlin-winrt#31](https://github.com/compose-fluent/kotlin-winrt/issues/31) (HTTPS bug), [kotlin-winrt#32](https://github.com/compose-fluent/kotlin-winrt/issues/32) (stability questions).
- Research memo, with every spike command and output: [`docs/research/roadmap/winrt-interop.md`](../research/roadmap/winrt-interop.md).
- Corrected on 2026-12-10 to the as-built slice 8 (structs): decisions 1, 9 and 13 below, marked "as built (slice 8)". There is no `WinRTStruct` variant: a struct is a `ValueClass` with a `winrtStruct` flag over the `ByteArray` wire. The box and unbox exports take and return a bytes handle, not a `(void*, length)` pair. `b1` is admitted. A struct is named from its `struct(...)` signature (no struct has a `TYPE_NAME`). A struct with a string, `IReference`, object, `Char` or GUID field, or a nested `DateTime`, `HResult` or `EventRegistrationToken`, skips as `SKIPPED_WINRT_NON_BLITTABLE_STRUCT`, because the ABI-twin route is closed: CsWinRT 3's ABI twin cannot be referenced at compile time and boxing one in crashes on 3.0, while the 2.x twin works. `Windows.Foundation.Numerics` structs spell as `System.Numerics`. Of the 91 value structs of the 19041 SDK (121 `struct(` signatures include 30 API contract markers), 5 skip.
- Corrected on 2026-12-10 to the as-built slice 5 (async, collection, `Result` and `Any` positions): decisions 4 and 5 below, marked "as built (slice 5)".
- Corrected on 2026-12-09 to the as-built slice 4 (the runtime and mapped class crossing): the name table's transport and format, the struct naming finding (decision 1), what `ComKind` and the fixture carry, the skip codes' consumer spellings, the test layout.

## Context

Issue #623: a KMP library's `mingwX64` code builds a real `Windows.Media.Core.MediaSource` and C# receives it as the projected type, the same instance, with no wrapper, `IntPtr` or hand-written C#. The library also targets Android, iOS, Linux and macOS.

Kotlin consumes WinRT through the author's projection, `compose-fluent/kotlin-winrt` (MIT). C# consumes it through CsWinRT. Both agree on the WinRT ABI. We build only the crossing, reusing what the bridge already carries.

```kotlin
// mingwX64Main, against io.github.compose-fluent:winrt-projections-windows-sdk
actual class Clip internal constructor(val source: MediaSource, actual val title: String) : AutoCloseable {
  var poster: Uri? = null
  actual override fun close() {}
}
```

```csharp
using Clip clip = await Library.OpenAsync(url, "X-Session", token);
mediaPlayer.Source = clip.Source;                    // global::Windows.Media.Core.MediaSource, the object Kotlin built
clip.Poster = new Uri("https://example.com/p.png");  // System.Uri
```

All spikes: `winrt-runtime-mingwx64:0.1.0`, `winrt-projections-windows-sdk:10.0.19041.0`, Kotlin 2.4.10, KSP 2.3.10, .NET SDK 10.0.301, Windows 11, CsWinRT 2.x (`net10.0-windows10.0.26100.0`) and CsWinRT 3.0 preview (`net10.0-windows10.0.26100.1`).

## Alternatives Considered

### 1. `BoundInterface` with a sealed `wire` (chosen)

A `kotlin-winrt` runtime class is the foreign-owned, foreign-spelled object `BoundInterface` already models (`forward/ForwardMarshallingModel.kt:218-241`); only the wire differs. The wire is a sealed type, and every wire spelling goes through one funnel with an exhaustive `when (wire)` (decision 3).

- Pros: the positions `BoundInterface` already supports are inherited; the plan and the skip reasons stay one set.
- Cons: `BoundInterface` supports fewer positions than it looked (decision 2), so most positions are new work either way, shared with ADR-088's bound interfaces.

### 2. A new `BridgeType.WinRTRuntimeClass` variant

- Pros: the compiler finds every `when`.
- Cons: `is BridgeType.BoundInterface` is on 162 lines in 27 files of `nuget-processor/src/main` (`grep`, **verified**). A twin variant duplicates every one, and each position would be built twice, once per variant.

### 3. Enums on `BridgeType.Enum`

- Cons: the `Enum` wire is the Kotlin `ordinal`, spelled inline on 22 lines in 10 files (**verified**, `grep -rn "\.ordinal" nuget-processor/src/main`). A missed site crosses the ordinal, which equals `abiValue` for most contiguous WinRT enums: silent, hidden by coincidence. Rejected for `ValueClass` (decision 7).

### 4. Structs on the ADR-242 component path

- Cons: component C# names disagree for CsWinRT-mapped structs (`Windows.Foundation.Point`: fields `_x`, `_y`, `double` properties `X`, `Y`, **verified** by reflection), and every value costs N crossings. Rejected for the ABI bytes (decision 9).

### 5. Our own projection, a wrapper, a Tier 1 `Long`

ADR-244 and the issue's constraints. Rejected.

## Decision

### 1. Recognition, names and the contract guard

A Kotlin type is a `kotlin-winrt` type when its declaration carries `io.github.composefluent.winrt.runtime.WindowsRuntimeType`. The `guidSignature` prefix picks the kind.

| kind | `guidSignature` (**verified** with the KSP probe over the klib unless noted) | cased WinRT name available to KSP? |
|---|---|---|
| runtime class | `rc(Windows.Media.Core.MediaSource;{2eb61048-...})` | **yes**, in the signature |
| enum | `enum(Windows.Security.Cryptography.Certificates.ChainValidationResult;i4)` | **yes** |
| struct | `struct(Windows.Foundation.Point;f4;f4)` (read from sources) | **yes**, in the signature only: no `kotlin-winrt` struct has a `TYPE_NAME`, so it has no name-table row (found in slice 4: all 121 structs of the published projection lack one, pinned by `NugetWinRTNameTableTest`'s counts; as built in slice 8 a struct is named from this signature) |
| interface | `{ef9dc2bc-9317-4696-b051-2bad643177b5}` (`IMediaPlaybackSource`) | no; from the name table below |
| delegate | `delegate({faaea667-fbeb-49cb-adb2-71184c556e43})` (`TimerElapsedHandler`) | no; from the name table below |
| generic interface | `{5917eb53-...}` with type parameter `T0` (`IObservableVector<T0>`) | no, and a type parameter |

**The name table: `Metadata.TYPE_NAME` read from the klib metadata (verified).** The companion `Metadata` of a `kotlin-winrt` runtime class, enum, interface or delegate declares `public const val TYPE_NAME` with the cased WinRT name (the plugin's name table test reads rows of all four kinds); **a struct's does not** (found in slice 4, see the struct row above). KSP does not hand out that constant's value for a library declaration (its API has no constant-value accessor; inferred, and the KSP probe also showed the lowercased package and no name-bearing annotation, verified). The klib's serialized Kotlin metadata does carry it. A scratch JVM reader using `org.jetbrains.kotlinx:kotlinx-metadata-klib:0.0.6` (`KlibModuleMetadata.read` over the unzipped `default/linkdata` of `windows-sdk_winRTProjection.klib`, then `KmProperty.compileTimeValue`) printed, for the published 10.0.19041.0 mingwX64 projection built by Kotlin 2.4.10:

```
windows/media/playback/IMediaPlaybackSource.Metadata.TYPE_NAME value=StringValue("Windows.Media.Playback.IMediaPlaybackSource")
windows/storage/streams/IBuffer.Metadata.TYPE_NAME value=StringValue("Windows.Storage.Streams.IBuffer")
windows/system/threading/TimerElapsedHandler.Metadata.TYPE_NAME value=StringValue("Windows.System.Threading.TimerElapsedHandler")
TYPE_NAME properties with a compile-time value: 9550
```

Decision:

- **It lands in slice 4**, the first slice that names a type, so slice 4's `WINRT_UNNAMED_TYPE` cell and the cross-check have their table.
- **The Gradle plugin builds the table** (as built, `nugetExtractWinRTNames`, registered only for a module with a mingw target and run only when its mingw classpath resolves `kotlin-winrt`). For each klib of group `io.github.compose-fluent` on the mingw compile classpaths it reads every `<Type>.Metadata.TYPE_NAME` compile-time value in an isolated worker classloader, and writes `build/nuget-winrt/names.tsv`: a first line `# knnuget-winrt-names 1`, then `<Kotlin FQN>	<KIND>	<WinRT name>` sorted by FQN, where `KIND` is the `guidSignature` prefix (`RUNTIME_CLASS`, `ENUM`, `STRUCT`, `DELEGATE`, `INTERFACE`). The path reaches the processor as the KSP option `nuget.winrtNames=<file URI>`, a per-task `CommandLineArgumentProvider` added to each mingw KSP task only, not a shared `ksp.arguments` entry: another target's KSP task never sees it, so its output cannot change. The table is an input of that task, so a projection change re-runs it. The reader, `kotlinx-metadata-klib` 0.0.6, is resolved from the consumer's repositories, not bundled into the plugin.
- **The processor** names every kind from the table: interfaces and delegates need it; runtime classes and enums cross-check it against their signature (a mismatch is a build error naming both; slice 4 does this for runtime classes). A struct has no table row, so slice 8 names it from the `struct(<name>;...)` signature of `@WindowsRuntimeType` (as built, **verified**: the signature carries the cased name).
- **A type missing from the table** takes `WINRT_UNNAMED_TYPE`. As built the diagnostic is `SKIPPED_WINRT_UNNAMED_TYPE`. A projection an included build substitutes under another name is read as the one it stands for: the task takes the klibs of every component the graph selected for an `io.github.compose-fluent` coordinate.
- **Risk, stated:** `kotlinx-metadata-klib` 0.0.6 is the last published release of that reader; that it keeps reading klib metadata from Kotlin versions past 2.4.10 is **inferred**. Its failure is loud (a read exception at build time, named by the plugin). The reader and the `TYPE_NAME` convention live behind `KotlinWinRTContract` and the version guard. Upstream's #32 answer (a `name` on `@WindowsRuntimeType`) would let KSP read it directly and retire the reader.
- The internal CCW-registry lookup considered in round 4 is dropped.

**Any type-parameterised WinRT type** (`IObservableVector<T0>`) and **any unknown prefix** take the named skip `WINRT_UNSUPPORTED_SHAPE`, naming the signature. Generic WinRT collections and async types that `kotlin-winrt` already maps to Kotlin (`IVector<T>` to a list, `IAsyncOperation<T>` to `suspend`) never reach this route.

**The C# name rule** is `global::` plus the WinRT name: from the name table for every kind that has a row, cross-checked against the signature text between `(` and the first `;` for runtime classes and enums (a struct has no row, so it is named from that signature text only; as built in slice 8, **verified**). The C# spelling is **verified** to compile for runtime class (`MediaSource`), enum (`ChainValidationResult`), struct (`SizeInt32`, `Point`, `MediaTimeRange`) and interface (`IMediaPlaybackSource`, `IBuffer`, cast targets in the spikes); for a delegate it is **inferred** (a CsWinRT delegate type of that name exists, `DataProviderHandler` by reflection). CsWinRT-mapped runtime classes take their .NET name from a spelling table in the contract object (decision 6).

**Contract object and version guard.** One internal object, `KotlinWinRTContract`, holds the annotation and argument names, the prefixes and every accessor the emitters spell (`nativeObject.getRefPointer()`, `acquireBorrowedInspectableReference`, `WinRTPlatformApi.releaseRaw`, `Metadata.wrap`, `Metadata.read`/`write`/`layout.sizeBytes`, `abiValue`, `ComWrappersSupport.createCCWForObject`). In slice 10 (nothing reads them earlier), root `gradle.properties` gains `kotlinWinRTFloor=0.1.0`/`kotlinWinRTTested=0.1.0`, and the plugin warns (ADR-195 style) when the resolved `winrt-runtime` is outside the range, below the floor included. **Inferred**: the resolved version is readable from the `mingwX64` compile classpath; wrong is a missing warning only.

| upstream change | effect | loud or silent |
|---|---|---|
| annotation renamed or moved | not recognised; today's dependency-type skip | loud |
| signature format changed | wrong name: `CS0234` at the pre-pack compile | loud |
| an accessor renamed | generated Kotlin fails to compile | loud |
| `getRefPointer()` stops `AddRef`ing | C# over-releases | **silent until a crash**; leak row 1 catches it |
| borrowed `wrap` stops taking its own reference | Kotlin's `releaseRaw` drops the last reference | **silent until a crash**; leak row 2 catches it |
| a struct layout drifts | wrong field values | the C# length check (`bytes.Length == sizeof(T)`) catches a size change; a same-size reorder is caught only by the struct round-trip rows |

**Placement** (`forward/ForwardBridgeTypeClassifier.kt`, **verified** by reading): after ADR-074's `actual typealias` redirect (`:324-328`), after ADR-088's `boundInterfaces` (`:330-340`), before `specializedProtocol`, `collectionType` and the ADR-115 opt-in gate (`:403`). The closure never admits or walks a `@WindowsRuntimeType` declaration, an `IWinRTObject` subtype or a `io.github.composefluent.winrt.runtime` declaration, so `admit(...)` or a broad `include` cannot turn `MediaSource` into a forward wrapper (`NugetProcessor.kt:1766-1769`).

### 2. What `BoundInterface` actually gives today

Read against the code (**verified** by reading):

| position | today on the GCHandle wire | source |
|---|---|---|
| sync parameter, nullable included | supported | `forward/ForwardCirPlanProjection.kt:1680-1698` (`boundInterfacePrelude`, ADR-238 null) |
| sync non-null return | supported | `forward/ForwardCirPlanProjection.kt:1872`, `:2757-2761` |
| extension receiver | supported | `forward/ForwardPropertyPlanner.kt:1878-1880` |
| lambda payload and result | supported | `forward/ForwardCirCallbackProjection.kt:189, 281`, `forward/ForwardKotlinPlanEmitter.kt:2592` |
| erased lambda positions (ADR-239 boxers) | supported | `cir/CirMarshalRenderer.kt:216-245`, `exports/RetainHandleExports.kt:73-87` |
| property get and set | **shipped skip** `SKIPPED_BOUND_TYPE_POSITION` | `forward/ForwardPropertyPlanner.kt:1880-1886` ("unreachable rather than unimplemented"), `tier1/Tier1BoundInterfacePositionTest.kt:87` |
| nullable result | skip `BOUND_INTERFACE_POSITION` | `forward/ForwardCallablePlanner.kt:6661` |
| collection element | skip; `BoundInterface` sits in the refused arm lists | `forward/ForwardCallablePlanner.kt:6725`, `forward/ForwardLegacyRouteCollections.kt:2767, 2808` |
| `suspend` return, `Flow`/`StateFlow` element | not on the plan; `exports/SuspendFunctionExports.kt:842` is a **parameter** slot type | |
| `Result<T>`, `Result<T?>` | not supported (a runtime class there is a slice 5 shape) | |

**Inherited by the COM wire:** sync parameter (nullable too), sync non-null return, receiver, lambda payload and result, erased lambda positions.

**New work, shared with ADR-088:** property get and set, nullable result, collection element, `suspend` return, `Flow`/`StateFlow` element, `Result<T>`. Property get/set and the nullable result land **first on the GCHandle wire**, proven with the existing `IFeedable` fixtures, before any COM code (slice 2 in the memo).

### 3. The wire: sealed, behind one funnel

```kotlin
data class BoundInterface(
  val qualifiedName: String,
  val csharpType: String,
  val implementable: Boolean = true,
  val wire: BoundWire = BoundWire.GcHandle,
)
sealed interface BoundWire {
  data object GcHandle : BoundWire
  data class Com(val kind: ComKind) : BoundWire
}
enum class ComKind { RUNTIME_CLASS, MAPPED_CLASS, INTERFACE }  // as built in slice 4: RUNTIME_CLASS and MAPPED_CLASS; INTERFACE arrives with slice 6
```

The emitter needs the kind. C# side: a runtime class adopts through `Adopt<T>`; a mapped class and an interface adopt through the object path and a cast (`AdoptObject<T>`, decision 4). Kotlin side: a runtime class and a mapped class wrap through `T.wrap`; an interface wraps after a `QueryInterface` and hands out through `IWinRTObject` or a CCW (decision 8).

**The funnel (slice 1, being built, no behaviour change).** Every bound `GCHandle` spelling moves behind `boundIn(type, expr)` / `boundOut(type, expr)` in one file, each an exhaustive `when (wire)` with only `GcHandle` populated. Proof: byte-identical `Interop.cs` and generated Kotlin on today's fixtures. The sites it collects (**verified** by reading):

- `boundInterfacePrelude` (`forward/ForwardCirPlanProjection.kt:1693`) and `boundInterfaceReturnStatements` (`:2757-2761`);
- `NugetMarshal.GiveGcHandle`/`TakeGcHandle<T>` uses (`forward/ForwardCirCallbackProjection.kt:189, 281, 462`);
- inline `GCHandle.Alloc` (`cir/CirCollectionParameters.kt:575-581`, `forward/ForwardCirPropertyProjection.kt:862`);
- the boxer lambdas (`cir/CirMarshalRenderer.kt:237, 245`);
- **the erased unbox in `FromHandle<T>`** (`cir/CirMarshalRenderer.kt:354-359`: `BoundUnboxers.TryGetValue(typeof(T), ...)`, then `TakeGcHandle<T>(boundGcHandle)`). Erased lambda positions (`forward/ForwardCirCallbackProjection.kt:211-216, 286-288`) reach it, so without this site a COM pointer would reach `GCHandle.FromIntPtr`. Slice 1 routes its `TakeGcHandle<T>` spelling through the funnel with identical output; the COM wire gets its own gated table in slice 4 (below);
- the Kotlin helpers `valueHelper()`/`handleOutExpression()` (`forward/ForwardKotlinPlanEmitter.kt:2180-2185`, 11 call sites).

**COM at erased positions, a gated `ComUnboxers` table (slice 4).** `BoundUnboxers` is `Dictionary<Type, Func<IntPtr, IntPtr>>` returning a `GCHandle` pointer (`:354-359`); its type and entries stay as they are, so non-WinRT output does not change. A second dictionary, `ComUnboxers` (`Dictionary<Type, Func<IntPtr, object>>`), lives in the gated region; each entry calls the type's unbox export (an owned COM pointer from `getRefPointer()`, the ADR-239 shape) and adopts it. `FromHandle<T>` gains one gated arm before the `BoundUnboxers` arm. The processor emits it between `#region knnuget winrt <key>` / `#endregion` markers, not an `#if`, because it does not know `<B>`; the plugin rewrites the markers (ADR-246 decision 3). As built, the table is the region `helper:NugetMarshal.ComUnboxers` and the arm is `helper:NugetMarshal.FromHandle.com`, both tagged `winrt`, rendered only once a COM box exists. Shipped form, after the rewrite, for `<B>` = 19041:

```csharp
#if WINDOWS10_0_19041_0_OR_GREATER
if (ComUnboxers.TryGetValue(typeof(T), out Func<IntPtr, object>? unboxCom))
{
    try { return (T)unboxCom(handle); }
    finally { Native_dispose(handle); }
}
#endif
```

The `finally` disposes the Kotlin handle even when the unbox or the adoption throws (today's `BoundUnboxers` arm disposes only on success; that is left alone).

**The boxer `owned` order (slice 2, as built).** `Wrap<T>` used to set `owned = true` before calling a bound boxer, so a boxer that threw inside `CreateList`/`CreateSet`/`CreateMap` made the element loop's `finally` dispose `IntPtr.Zero`, which aborted the host. Every minting arm now reports `owned` through one `Owning` helper that runs only after the producing call returns; the `Boxers` and generic value class arms keep their `owned = false`, mint, `owned = true` order. It is ungated shared C#, so `Interop.cs` changes for every package with a bound interface. `NugetWinRT.Give` can throw (decision 4), so this landed before any COM boxer exists.

**The guard** replaces the earlier generated-C# lint: a processor **source** test, scoped to `BoundInterface` emission. `GCHandle.Alloc(` appears on 24 lines in 13 files of `nuget-processor/src/main` (**verified**, `grep -rn "GCHandle.Alloc("`) for callbacks, flows and lambdas, and `GiveGcHandle` is defined in `cir/CirMarshalRenderer.kt:278`, so a blanket ban cannot pass. The test fails if a bound-interface code path spells a GCHandle literal outside the funnel. "Bound-interface code path" is two things: a branch on `is BridgeType.BoundInterface`, **and** the bound helper text in `cir/CirMarshalRenderer.kt` that is not under any such branch: the `BoundBoxers`/`BoundUnboxers` tables and lambdas (`:216-245`), the `Wrap<T>` bound arm (`:598`) and the `FromHandle<T>` bound arm (`:354-359`, plain `appendLine` text, **verified** by reading). A test scoped to the branches alone would miss the `FromHandle<T>` site. Its exact form belongs to slice 1, which is being built. Plus one Tier 1 cell per position and wire.

**Why a sealed wire on the existing variant, despite `AGENTS.md:46`.** The rule (no `else` in a `when` over `BridgeType`) exists so that adding a case is a compile error at every site that must decide. With the funnel, the only sites that must decide about the wire are the funnel's two `when (wire)`s, and they are exhaustive over a sealed type, so adding a wire is still a compile error exactly where it matters. The other 160-odd `BoundInterface` lines decide about the position, which is the same for both wires. A new variant would make every one of those lines decide again with the same answer. This departure is stated here, not hidden in code. ADR-242's choice of a variant for `DataValue` is unaffected: there the wire changes the plan, here it does not.

**Further sites the COM wire must reach** (**verified** by reading):

- The two manifest-driven registries, `cir/CirTranslator.kt:1348` (`boundBoxes = classifier.boundInterfaces.map`) and `NugetProcessor.kt:4068` (`addBoundInterfaceBoxExports(forwardClassifier.boundInterfaces, ...)`), iterate `bound-types.json`. `kotlin-winrt` types are not in it, so the classifier records a **reached WinRT types** set, and both registries iterate the union. COM boxers are appended **after** the manifest ones so no existing private extern is renumbered (ADR-246 decision 5).
- The per-type Kotlin helpers `nuget<Name>Value`/`HandleOut` are emitted by the reverse generator (`nuget-plugin/.../NugetGenerateBindingsTask.kt:6901-6903`); a forward-side emitter writes the COM pair per reached WinRT type.
- `NugetAsyncBound${simpleName}End` (`forward/ForwardCirCallbackProjection.kt:425-428`) names the async End thunk from the C# simple name with non-alphanumerics filtered, so a bound `global::A.Source` and a WinRT `global::Windows.Media.Core.Source` collide. The name is derived from the qualified name instead.

### 4. Ownership: owned transfer both ways

Matches ADR-086 and the existing receiver-owned bound wire ("the RECEIVING side owns it", `forward/ForwardCirPlanProjection.kt:1680-1684`). One Kotlin helper serves parameters and results (`forward/ForwardKotlinPlanEmitter.kt:2341, 2592`, `forward/ForwardAsyncCallback.kt:523`, `exports/RetainHandleExports.kt:75`), and C# cannot release after the call where C# *returns* the pointer to Kotlin (lambda result `forward/ForwardCirCallbackProjection.kt:189`, async End `:462`, boxer lambda `cir/CirMarshalRenderer.kt:237`). So every crossing transfers one owned reference, and the receiver releases it.

| direction | sender | receiver |
|---|---|---|
| Kotlin to C# | runtime or mapped class: `x.nativeObject.getRefPointer().value` (owned); interface: decision 8 | `NugetWinRT.Adopt<T>` / `AdoptObject<T>`: convert, then `Marshal.Release` |
| C# to Kotlin | `NugetWinRT.Give(x)` (non-null position) or `GiveNullable(x)`: owned (`MarshalInspectable<object>.FromManaged` / `ConvertToUnmanaged`) | `try { T.wrap(acquireBorrowedInspectableReference(RawAddress(p))!!) } finally { WinRTPlatformApi.releaseRaw(RawAddress(p)) }` |

The Kotlin receiver releases in a `finally`, so a failing `wrap` (or the interface `QueryInterface`, decision 8) still releases the transferred reference. With several COM parameters, one `finally` around all the wraps releases **every** received pointer (each `releaseRaw` is owed whatever happened to the others), so a throw from the first `wrap` does not strand the later ones. `wrap` takes its own reference before it returns (verified below), so the `finally` order is safe.

- **Kotlin to C#, verified** on `MediaSource` (count 2 after `getRefPointer`, same RCW on a second read, probe-only after both drop).
- **C# to Kotlin, verified** (`host9`, both versions): C# `Give` of a C#-created `MediaSource`, Kotlin `MediaSource.wrap(borrowed)` then `releaseRaw`: count 3 to 4 (C#'s RCW, the probe, Kotlin's own), 2 after C# dropped and collected, Kotlin used the object (`isOpen`), 1 (probe only) after Kotlin dropped and collected.
- **Kotlin-created object round trip, verified** (`host10`, both versions): Kotlin made a `MediaSource`, C# adopted it, gave it back owned, Kotlin's typed `wrap` + `releaseRaw` returned Kotlin's original instance (`sameAsKotlinOriginal=1`), the count was unchanged by the round trip, and probe-only (1) after both dropped.
- **Untyped adoption, `ComWrappersSupport.createRcwForOwnedComObject(pointer)`** (`ComWrappersSupport.kt:344`): when it was the first call into the projection, it adopted the reference correctly but returned a generic wrapper, not a `MediaSource` (`kind=0`). After touching `MediaSource.Metadata.TYPE_HANDLE` first (the companion `init` registers the projection), it returned a `MediaSource` (`kind=1`), used it after C# dropped, and counts returned to the probe (**verified**, both versions). So untyped adoption works for registered types. Typed positions use typed `wrap`; `Any` uses untyped adoption (decision 5).
- **Mapped classes have no identity**: a `System.Uri` given twice produces two `Windows.Foundation.Uri` objects (`kind=2`, not Kotlin's original, **verified**); a `System.Uri` is a .NET value-like object. Documented.
- **Null at a non-null position.** `Give(object value)` throws `ArgumentNullException` (`ArgumentNullException.ThrowIfNull`) before anything crosses; `GiveNullable(object? value)` returns `IntPtr.Zero` for `null` and is used only at nullable positions. A `null!` from C# never reaches a non-null Kotlin pointer parameter.
- **A sibling argument that throws after `Give`.** C# has produced one owned pointer, then a later argument's conversion throws before the P/Invoke. The generated call releases it. There is no `sent` flag: the handle local is hoisted above the `try`, zeroed after the consuming call, and freed in the `finally` when it is still non-zero. Shape, per COM argument `x`:

  ```csharp
  IntPtr xAbi = IntPtr.Zero;   // hoisted above the try, so the finally sees every argument
  try
  {
      xAbi = NugetWinRT.Give(x);
      IntPtr yAbi = ...;           // a later argument; may throw
      var result = Native_swap(handle, xAbi, yAbi);
      xAbi = IntPtr.Zero;          // consumed: Kotlin owns it now
      return result;
  }
  finally
  {
      if (xAbi != IntPtr.Zero) Marshal.Release(xAbi);
  }
  ```

  The `!= IntPtr.Zero` guard also stops `Marshal.Release(IntPtr.Zero)` (which throws `ArgumentNullException`) from masking the real exception. The same shape covers every C#-to-Kotlin COM site: the plan routes, the legacy `suspend`/`Flow` parameter routes (`cir/CirCollectionParameters.kt`, `hoistingBoundTransfers` and the `transfers` hand-over in the route body; they used to allocate a `GCHandle` with no cleanup), and the boxer path (covered by the `owned` order fix, decision 3).
- **Kotlin to C# with several COM payloads** (a callback with two WinRT arguments, `forward/ForwardCirCallbackProjection.kt:182-188`): each argument is adopted in order; if adopting the first throws, the later owned pointers are released in a `finally`. As built there is no `taken` flag: each pointer slot is claimed before its read (`NugetWinRT.Claim` zeroes the slot, then reads it) and the `finally` frees the slots no read reached, by kind.
- **The GCHandle wire had the same gaps** (`forward/ForwardCirPlanProjection.kt:1680-1684`: receiver-owned, no cleanup by design; `cir/CirCollectionParameters.kt`, which had no cleanup). Slice 2, as built, applies the same hoisted `finally` there (`GCHandle.FromIntPtr(h).Free()` in place of `Marshal.Release`), on the plan route, the legacy `suspend`, `Flow`, `StateFlow` and `SharedFlow` parameter routes and extension-property setters. It changes `Interop.cs` for every package with a bound interface.
- **As built (slice 4, callback payloads).** A callback delegate with a runtime-class payload claims each pointer slot before reading it, and a `finally` frees the slots no read reached, each by its kind: a COM payload by `Marshal.Release`, any other pointer as the `StableRef` box it is. An earlier read that throws therefore strands none of the later ones. A COM payload uses a `Com` delegate name segment and its own thunk, so the late-invocation path (Kotlin invoking a per-call lambda after its call returned, ADR-161 part C) releases the pointer instead of disposing it as a `StableRef`. **As built (slice 5)** the claim is a statement form in the generated C# (a scratch local takes the slot, the slot is zeroed, then the payload is read from the scratch local; `NugetWinRT.Claim` no longer exists), and the Kotlin side takes every owned COM pointer of a multi-payload callback into locals before it invokes, so a later payload expression that throws releases the earlier pointers. Slice 5 widened the claim past runtime classes: every delegate with two or more pointer payloads, and every C#-implemented interface slot with two, claims. The GCHandle wire's callback segment is named `Bound` (its own thunk, whose late-invocation path frees the `GCHandle` instead of disposing a `StableRef`). A delegate with a single `StableRef` payload keeps its shipped text. A value class over a runtime class crosses as its source's pointer, so the same owned-transfer rules apply; `default(T)` throws `ArgumentException` before anything crosses.
- **Inferred**: none of this is spiked (it needs the generator); leak row 3 throws from the second argument and asserts the count, on both wires.

**The C# helper** (`internal static unsafe class NugetWinRT`, in the gated region, emitted only when a COM position exists):

```csharp
internal static unsafe class NugetWinRT
{
    internal static T Adopt<T>(IntPtr abi) where T : class            // runtime class, non-null
        => abi != IntPtr.Zero ? Convert<T>(abi) : throw NoValue<T>();
    internal static T? AdoptNullable<T>(IntPtr abi) where T : class
        => abi == IntPtr.Zero ? null : Convert<T>(abi);
    internal static T AdoptObject<T>(IntPtr abi) where T : class       // mapped classes (System.Uri) and interfaces
        => abi != IntPtr.Zero ? (T)ConvertObject(abi) : throw NoValue<T>();
    internal static T? AdoptObjectNullable<T>(IntPtr abi) where T : class
        => abi == IntPtr.Zero ? null : (T)ConvertObject(abi);
    internal static IntPtr Give(object value)                         // non-null position; owned, the receiver releases
    {
        global::System.ArgumentNullException.ThrowIfNull(value);
#if CSWINRT3_0
        return (IntPtr)global::WindowsRuntime.InteropServices.WindowsRuntimeMarshal.ConvertToUnmanaged(value);
#else
        return global::WinRT.MarshalInspectable<object>.FromManaged(value);
#endif
    }
    internal static IntPtr GiveNullable(object? value) => value is null ? IntPtr.Zero : Give(value);
    private static T Convert<T>(IntPtr abi) where T : class
    {
        try
        {
#if CSWINRT3_0
            return (T?)global::WindowsRuntime.InteropServices.WindowsRuntimeMarshal.ConvertToManaged((void*)abi) ?? throw NoValue<T>();
#else
            return global::WinRT.MarshalInspectable<T>.FromAbi(abi) ?? throw NoValue<T>();
#endif
        }
        finally { global::System.Runtime.InteropServices.Marshal.Release(abi); }
    }
    private static object ConvertObject(IntPtr abi)
    {
        try
        {
#if CSWINRT3_0
            return global::WindowsRuntime.InteropServices.WindowsRuntimeMarshal.ConvertToManaged((void*)abi) ?? throw NoValue<object>();
#else
            return global::WinRT.MarshalInspectable<object>.FromAbi(abi) ?? throw NoValue<object>();
#endif
        }
        finally { global::System.Runtime.InteropServices.Marshal.Release(abi); }
    }
    private static global::System.InvalidOperationException NoValue<T>() =>
        new($"Kotlin returned no {typeof(T).FullName} for a non-null position.");
}
```

**Nullable and `TreatWarningsAsErrors`, verified** (`scratchpad/winrt/kwinrt/host12`, a class library with `Nullable=enable` and `TreatWarningsAsErrors=true` on `net10.0-windows10.0.26100.0` and `.1`): without `?? throw`, the 3.0 branch fails with `CS8600` and `CS8603` (`ConvertToManaged(void*)` returns `object?`) and the 2.x branch is clean; with `?? throw NoValue<T>()` on both branches, both build. This covers the helper only; the rest of the generated file under the Windows branches is checked by slice 3's compile.

`MarshalInspectable<T>` (not `<object>`) for runtime classes on 2.x because a sealed `T` uses its own factory even when the runtime class name is unresolvable (read from CsWinRT `master`, **inferred** for shipped 2.x). A slice 4 integration row was planned for it at a **runtime-class** position (the interface row in decision 8 goes through `ConvertObject`, not `MarshalInspectable<T>`, so it does not): Kotlin returns, at a `T`-typed position, an object whose `GetRuntimeClassName` is not projected in the consumer, and the row asserts the C# value is a `T`. No such object was found in slice 4, so no row exists and the claim stays **inferred**; the memo lists the row as missing.

### 5. Lazy unbox at async, collection and `Any` positions

A `net10.0` consumer on Windows loads the same DLL as a `-windows` one but compiles only the ungated C# (ADR-246). At `Any`, `suspend`, `Flow`/`StateFlow` and collection positions the value travels through shared, ungated machinery (ADR-237 boxers, task completion, element loops), so an owned COM pointer there would reach ungated code that cannot release it.

At those positions Kotlin keeps an **ordinary Kotlin handle** (`NugetHandles.retain`, the `StableRef` every route already carries) to the `kotlin-winrt` object. The gated C# turns it into the projected object through an unbox export of exactly the ADR-239 shape (`exports/RetainHandleExports.kt:77-86`: `export_<unbox>(handle) -> pointer`, body `getRefPointer()` on the unboxed value), `Adopt`s, and disposes the Kotlin handle in a `finally` (the `ComUnboxers` arm, decision 3). **Verified** (`host13`, both CsWinRT versions): a `MediaSource` boxed in a `StableRef<Any>`, unboxed to `getRefPointer()` by an export, the handle disposed, then adopted, is the same C# object the direct path returns, and the count goes back to the probe alone (1) after C# and Kotlin both drop. Consequences:

- ungated code only ever sees a Kotlin handle (an ADR-237 `object` for `Any`), never a COM pointer;
- cancel-then-complete cannot leak a COM reference: none exists until C# asks;
- for an interface kind the unbox body is decision 8's branch (`is IWinRTObject`, else `createCCWForObject(...).use { getRefPointer() }`), not `getRefPointer()` alone; the `Any` probe below tests `is IWinRTObject` only, so a Kotlin-implemented WinRT interface at `Any` crosses as an ADR-237 Kotlin object (documented; a row asserts it);
- `getRefPointer()` runs on the **converting** thread, so a non-agile object yields the pointer for the context that converts it (decision 11).

Into Kotlin at typed positions (a `List<MediaSource>` parameter) C# `Give`s per element and Kotlin adopts per element with the typed `wrap` plus `releaseRaw` of decision 4.

**`Any`.**

- **Out: a per-module probe export, no runtime change.** `Any` out stays `NugetHandles.retain(value)`, and `nuget_box_kind` lives in `nuget-runtime` (`NugetRuntime.kt:999-1026`), which cannot depend on `kotlin-winrt`; a `kotlin-winrt` object is tag `OBJECT` there, or `LIST`/`MAP`/`SET` when its projection implements a Kotlin collection. So the WinRT test is a generated per-module export, `kn_<lib>_winrt_try_unbox(void* handle) -> void*`: `getRefPointer().value` (owned) when the boxed value `is IWinRTObject`, else `0`. Gated `ReadAny` calls it **after the `null` check and before `switch (Native_box_kind(handle))`** (`cir/CirAnyRenderer.kt:56-59`), so a WinRT collection is not read as a Kotlin list. Shipped form after ADR-246's marker rewrite (the processor emits `#region knnuget winrt <key>` markers):

  ```csharp
  #if WINDOWS10_0_19041_0_OR_GREATER
  IntPtr com = Native_winrt_try_unbox(handle);
  if (com != IntPtr.Zero)
  {
      Native_dispose(handle);               // only on a hit: the fallbacks below take ownership of the handle
      return NugetWinRT.AdoptObject<object>(com);
  }
  #endif
  ```

  The handle is disposed only when the probe hits: on a miss, the `switch` and the `KotlinTypes`/`KotlinObject` fallbacks (`:79-86`) take ownership as today. Ungated C# never calls the probe and reads an ADR-237 `KotlinObject`. Cost: one extra P/Invoke per `Any` read in a Windows-TFM consumer of a WinRT package. The earlier "WinRT box tag" in the ADR-237 dispatch is dropped: it needed a runtime change. **Verified** (`host11`, `host13`, both versions): the probe returned `0` for a boxed `String`, `MediaSource` for a boxed `MediaSource` (the same RCW as the direct path) and `System.Uri` for a boxed `Windows.Foundation.Uri`. The ownership counts are `host13`'s; `host11`'s first sequence printed 2 for the same check, not reproduced once each step ran in a `NoInlining` method (cause **inferred**: a debug-build local kept the RCW alive).
- **In.** A gated C# arm in `WrapAnyReference` (`cir/CirAnyRenderer.kt:117-142`), **after** the `INugetGenericValue` and `Boxers` arms (so WinRT enums and structs, which get `Boxers` entries in slices 7 and 8, are boxed as values) and **before** the `byte[]`, `IDictionary`, `ISet` and `IEnumerable` arms and both terminal fallbacks (`HandleFor` and `BoxManaged`, `:135-140`), so a WinRT collection or a `System.Uri` is not taken as a .NET collection or a managed box. It matches every reached mapped class by type first (`value is global::System.Uri`, from the contract's spelling table, decision 6), then a CsWinRT object (2.x `WinRT.IWinRTObject`; the 3.0 test is **inferred**, read in slice 5), `Give`s it to a generated Kotlin export that adopts untyped with `createRcwForOwnedComObject` (**verified** to yield the projected type once registered) and returns an `Any` handle. A `System.Uri` at `Any` arrives in Kotlin as a fresh `Windows.Foundation.Uri` and comes back as a fresh `System.Uri`: no identity round trip (decision 4's mapped-class row).
- **Registration.** The generated module init touches `Metadata.TYPE_HANDLE` of every reached WinRT type, so those resolve to their Kotlin classes. The seam is the one ADR-241 already uses for `nugetInstallMappedType` (`exports/ExceptionMappingExports.kt:37`, emitted from `exports/FlowExports.kt:1206`, `exports/InterfaceBridgeFactoryExports.kt:66`, `exports/SharedFlowExports.kt:175`): those are lazy first-use installs, not one module init, so slice 5 was to add one generated `nugetWinRTRegister()` called from the same three places plus the `Any`-in export. **As built (slice 5)** there is no `nugetWinRTRegister`: the untyped-adopt export of the `Any`-in arm reads `T.Metadata.TYPE_HANDLE` of every reached WinRT type before it adopts, and a typed position adopts through the type's own `wrap` (**inferred**: that needs no registration). **Inferred** that this covers every first crossing; a row adopts an unreached-then-reached type. An unreached type arrives as `kotlin-winrt`'s generic wrapper (an `IWinRTObject` that is not the projected class); documented.

**As built (slice 5), the departures from decisions 3 to 5.** Each read against the code and the Tier 1 and integration rows of slice 5:

- **The `Any` arms are emitted only when the module reaches a WinRT type** (`CirWinRTAny`, set from the classifier's reached WinRT types). A module without `kotlin-winrt` has no `Native_winrt_try_unbox` or `Native_winrt_adopt_any` and no WinRT arm in `ReadAny` or `WrapAnyReference` (Tier 1 pins the absence). The arms are `winrt`-tagged regions (`helper:NugetMarshal.ReadAny.winrt`, `helper:NugetMarshal.WrapAnyReference.winrt`), so the `net10.0` floor reads an `Any` that holds a WinRT object as an ADR-237 object.
- **ADR-243's `KotlinList<T>` and its `using` shape are not applied to a list of a COM or bound element.** `carriesHandle()` is false for `BoundInterface`, so such a list is an `IReadOnlyList<T>` the caller does not dispose.
- **A `null` element in a non-null collection parameter throws `ArgumentNullException` at the parameter site** (the collection element guard), before anything is given to Kotlin or queued; `List<T?>` takes the `null`.
- **The collection-read ABI takes an error slot, for every module.** `nuget_list_count`, `nuget_list_get`, `nuget_set_count`, `nuget_set_element_at`, `nuget_map_count`, `nuget_map_key_at` and `nuget_map_value_at` write a throw of the library's own `size`, `get` or iterator to the slot, and the C# wrapper raises it, so a collection that fails part-way is an exception instead of an aborted host; the marshal helpers' `catch` releases the wrappers already read. This changes `Interop.cs` and the runtime for every package, not only WinRT ones.
- **A value class over a runtime class or bound interface binds in a `List`, not at `suspend`, `Flow`, `Result`, `Any` or an extension.** `SKIPPED_WINRT_UNSUPPORTED_SHAPE` (WinRT) and `SKIPPED_BOUND_TYPE_POSITION` (bound) name the position. `value class MaybeReel(val source: MediaSource?)` stays `SKIPPED_UNSUPPORTED_TYPE`.
- **Skips are named by their wire.** A bound interface with no mint bridge anywhere but a plain parameter is `SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE`. The generic input, return and property codes remain for a nullable map key (a .NET dictionary has no null key) only.
- **Known limitation, GCHandle wire.** A C# object crossing into Kotlin twice is two unequal Kotlin proxies (a reverse proxy has never had `equals` or `hashCode`; ADR-089's identity table runs from a Kotlin object to one C# bridge). `Set.contains` and `Map.get` on a crossed key miss; the COM wire matches by COM identity. Pinned by `GranaryTests.KnownLimitation_ACSharpObjectCrossedTwice_IsTwoUnequalKotlinProxies`, not intended behaviour.
- **Review round (#631).** The COM unbox exports (`__bound_<fqn>_unbox` and `__winrt_try_unbox`) take an error slot on both halves, so a reference Kotlin already closed throws in C# (`ReadAny` releases the box before it throws) instead of escaping `@CName`; the GCHandle unbox keeps its one-parameter shape because its read cannot throw. A successful collection read always writes the error slot and the C# local is initialised, so `[module: SkipLocalsInit]` is safe. A disposed `KotlinFlow` enumerator drains its queue even for a direct element with no release delegate. A `suspend` lambda takes its COM payloads before minting the rest, so a failed mint strands nothing. Two WinRT types with the same simple name in different namespaces get distinct suspend-lambda End thunks. Verified by `SpoilerTests`, `SpoilerLeakTests` and `Tier1WinRTReviewFixTest`.
- **Review round (#634).** An extension property on a struct receiver (`val Point.horizontal`, `val Point?.hasLocation`) plans as the receiver's bytes, as an extension function does. A value class on the `ByteArray` wire keeps its Kotlin default (`widenDeclared` asks the planned underlying, not the declared value class), at constructors, a nullable parameter (`KotlinOptional<V?>`), a `List` one and a data class's `Copy`; the legacy `suspend` route keeps it required, as it does any non-null collection. A nullable refused `kotlin-winrt` type (non-blittable struct, undeclared projection, hidden from C#, unnamed enum, `IClosable?`) keeps its own skip code at a parameter, return and property instead of `NULLABLE` (`isRefusedAnywhere` reads `boundRefusal`). The bytes helpers (`ReadBytes`, `CreateBytes`, `NugetBytesNative`, the `byte[]` `Any` arms) take the `winrt` tag when no ungated declaration uses them, so a package whose only bytes are a struct's shows nothing of them on the `net10.0` floor, and a struct no bound member names leaves no helper rows. A string constant containing a struct's or enum's C# name is no longer a use of that type, and a `Map` with a struct key and a `null` value at a non-null value position releases the key's bytes handle. Gate order for a struct: `ACTIVATION` refuses first; `ABSENT` waits for the projection, adapter and blittability checks, so no struct skip code changed. The seven numerics structs are exempt from `ABSENT`, as `Uri` is, since they are `System.Numerics` types; the name table has no struct rows today, so no SDK struct skips as `ABSENT` in practice. Verified by `Tier1WinRTStructTest`, `StructTests` and `StructLeakTests`, whose runtime rows now round-trip `Matrix3x2`, `Matrix4x4`, `Plane`, `Quaternion`, `Vector2` and `Vector4` field by field.
- **Review round (#635).** Invoking a returned lambda or delegate after its target was disposed throws `ObjectDisposedException`, and a C# lambda of two or more arguments whose first payload fails to convert releases the payloads it never read (both shared with plain lambdas). A signature that names its own delegate is refused instead of recursing without end. The generated file disables `CS0618` and `CS0612` around its `winrt` regions only, so a member over an `[Obsolete]` SDK type no longer fails the compile check, for every WinRT kind. A refused delegate names itself and its reason at every position (an extension receiver, a lambda property returning one, a `Result`, a lambda payload). `ACTIVATION` refuses a delegate before its own refusals, `ABSENT` after. A delegate binds on enum members, a value class's member results, C# implementations of a Kotlin interface and `suspend` and `Flow` members that take one. Two defects stay open, both pre-existing for plain lambdas and both needing an ABI change: a Kotlin-made lambda that throws when C# invokes it ends the process, and a C# exception thrown in a handler WinRT invoked stays referenced from the thread's last-fault slot (`AThrowingKotlinHandler_SurfacesInCSharp` and `AFaultWinRTCarried_LeavesNothingRootedOnTheThread` are `Skip`'d rows pinning them). Verified by `Tier1WinRTDelegateTest`, `DelegateTests`, `DelegatePositionTests` and `DelegateLeakTests`.

### 6. Mapped runtime classes

`Windows.Foundation.Uri` arrives as `System.Uri` (**verified** out and in, both versions; Kotlin read `host` after C# released). The C# spelling comes from a table in `KotlinWinRTContract` taken from [CsWinRT's mapping table](https://learn.microsoft.com/en-us/windows/apps/develop/platform/csharp-winrt/net-mappings-of-winrt-types); entries beyond `Uri` are **inferred**, and a wrong one is `CS0234` at the pre-pack compile. A mapped entry is exempt from the `ABSENT` mark (decision 8, review of #632), because the Windows name is absent from the C# references by design; so a wrong spelling is not caught by the name table and still fails the compile, while an unmapped type missing from a reference skips. Mapped interfaces and delegates are not on this route (decision 1).

### 7. Enums: `ValueClass` with a C# cast

`kotlin-winrt` enums are `public value class ChainValidationResult(override val abiValue: Int) : WinRTInt32EnumValue` (**verified** by reading). The Kotlin side is ADR-014's value class unchanged (unbox `.abiValue`, re-wrap with the public constructor). `ValueClass` gains `csharpEnum: Boolean = false`, and the C# spelling becomes `(T)v` / `(int)x` (`uint` for `u4` flags). **Verified**: `Untrusted.abiValue` read as `(ChainValidationResult)v` printed `Untrusted` on both versions.

**Which missed sites are loud, and which are not.** A site that spells the C# value class by name fails the pre-pack compile when it misses the flag:

| site | today's spelling | on a C# enum |
|---|---|---|
| wrap, `forward/ForwardValueClassUnderlying.kt:222` (`csharpWrap`) | `new T(v)` | `CS1729`, loud |
| unwrap, `forward/ForwardValueClassUnderlying.kt:149` (`underlyingCs`) | `x.Value` | `CS1061`, loud |
| legacy erased read, `forward/ForwardLegacyRouteCollections.kt:1107-1112` (`legacyValueClassRead`) | `T.NugetUnbox(handle)` | `CS0117`, loud |

The **generic** sites are not loud: `FromHandle<T>` and `Wrap<T>` look the type up in `Factories`/`Boxers` (`cir/CirMarshalRenderer.kt:183-198`), which register exported value classes only, so `FromHandle<ChainValidationResult>` compiles and throws `NotSupportedException` at run time. The earlier claim that every missed site is `CS1729` was wrong. So the erased positions get their own mechanism, and a test per erased position:

- **Kotlin, per reached enum,** two generated exports: `kn_<lib>_winrt_enum_<n>_unbox(void* handle) -> int32_t` (`(handle.asStableRef<Any>().get() as E).abiValue`) and `kn_<lib>_winrt_enum_<n>_box(int32_t v) -> void*` (`NugetHandles.retain(E(v))`). Not `nuget_unwrap_enum_ordinal`: the value is `abiValue`, never the ordinal.
- **C#, gated,** a `Factories` entry (`h => (E)Native_winrt_enum_<n>_unbox(h)`) and a `Boxers` entry (`v => Native_winrt_enum_<n>_box((int)(E)v)`), with the handle ownership the exported value-class entries already have (`:183-198`). Appended after the existing entries (ADR-246 decision 5).
- **The three named sites** branch on `csharpEnum` (`legacyValueClassRead` emits `(E)Native_winrt_enum_<n>_unbox(handle)` and disposes the handle as its value-class twin does).
- **Tests:** a Tier 1 cell and an integration row per erased position (`Any`, `List`, `Flow`, `suspend`, lambda payload) for a `kotlin-winrt` enum, because the compiler does not catch a miss there.

**Inferred**: that the three named sites and the two dictionaries are every place a value class is spelled; slice 7 greps `is BridgeType.ValueClass ->` (66 lines) and lists each one in its PR.

**Typed `HRESULT`**: a generated arm in `nugetMappedType` (ADR-241's seam) maps `WinRTRuntimeException` and subclasses (`WinRTRuntimeException.kt:3-53`, **verified** by reading; `hResult: HResult?`) to a row carrying the `HRESULT`. Gated C# uses CsWinRT's mapping (`RO_E_CLOSED` to `ObjectDisposedException`); the **ungated** fallback is `System.Runtime.InteropServices.Marshal.GetExceptionForHR(hr)`, which a `net10.0` consumer always has. **Inferred**: CsWinRT's helper names and how ADR-177's row carries the `int`.

**As built (slice 7), the enum mechanism.** The Kotlin side is ADR-014's value class unchanged, `ValueClass.csharpEnum = true`, and the C# spelling is `(T)v` over the `int` or `uint` wire, **verified** by the integration suite on CsWinRT 2.x. Departures from the text above:

- The box and unbox exports are named by the Kotlin fully qualified name, not an index: `<lib>__winrt_enum_<FQN with dots as underscores>_box` and `_unbox`. The box takes the raw value and retains `E(value)`; the unbox reads the Kotlin handle and returns `abiValue`.
- A `Flow` sends the value out as its raw number and takes it in boxed (`Wrap<E>`, the `Boxers` row, which Kotlin reads back as the enum). A `MutableStateFlow` write is boxed the same way.
- An enum names itself in its `@WindowsRuntimeType` signature, so the name table is cross-checked as for a runtime class; a disagreement is a build error naming both.
- An enum without an `Int` or `UInt` `abiValue` skips with `SKIPPED_WINRT_UNSUPPORTED_SHAPE`. **Inferred**: no Windows SDK enum has that shape; no row pins it.
- A data class with an enum component is not an all-scalar value (ADR-242): it stays a handle and only the enum member is gated.

**Typed `HRESULT`, as built (slice 7, after the #633 review).** Kotlin's `nugetMappedType` sends `winrt:hresult:<decimal>` for a `WinRTRuntimeException` whose HRESULT is a failure code (negative), after the exported classes and before the rows; a `WinRTObjectDisposedException` with none is `RO_E_CLOSED`. A success code (0, 1) stays a Kotlin exception: the success guard is on the Kotlin side. C# `NugetErrorNative.MapHResult` is a table of the codes CsWinRT special-cases (2.x `ExceptionHelpers.GetExceptionForHR`, 3.0 `WellKnownExceptionMappings`, the same list, less the four XAML codes and `ERROR_INVALID_WINDOW_HANDLE`) and builds a fresh exception with Kotlin's message, the cause chain below it as the inner exception, `HResult` set to the code, and `Data["KotlinType"]` and `Data["KotlinStackTrace"]`.

Why a table and not CsWinRT's lookup: both generations consult the thread's restricted error info in their lookups (2.x in `ExceptionHelpers.GetExceptionForHR`, 3.0 `ConvertToManaged` through `RestrictedErrorInfo.GetExceptionForHR`), so each hands back whatever exception that info holds when the code matches, an object that belongs to some earlier failure. Neither can be used. Verified by `AStaleErrorInfo_NeverStandsInForTheFailure`.

Decisions:
- The default arm is `COMException` with Kotlin's message, the code kept in `HResult`.
- The helper names no WinRT type, so it renders outside every region, about 45 lines, and the plain `net10.0` floor maps a WinRT failure too. This supersedes the ungated `Marshal.GetExceptionForHR` fallback the design asked for, and both producers of a superset module render the same text (ADR-246 decision 2). The ADR-246 conflict that kept the floor generic is gone, and so is the CsWinRT 3.0 branch.
- The helper lives in generated code, not in the `Kotlin.Native.Interop` contract package, and since 2026-12-23 only a module that sees `kotlin-winrt` renders it (see the amendment).
- An enum's C# erased rows render only where a bound member names it, so `Any` carries a `kotlin-winrt` enum only there; an unbound enum's C# rows are dropped by a post-pass while its Kotlin box and unbox exports still emit.
- A value class over a `kotlin-winrt` enum unwraps its struct to the enum and casts it, since the CsWinRT enum has no `AbiValue` property. **Compile-proven** at property, parameter, return, nullable and list positions; no runtime row.
- Bit 31 of a flags enum survives `Any`, a list and a `Flow` (verified).
### 8. Interfaces

Named from decision 1's table. Mechanics:

- **Out, Kotlin (as built, slice 6).** A value of interface type `I` is a projected object or a Kotlin class implementing `I`; the second is not an `IWinRTObject` (**verified**, `host11`), so `x.nativeObject` does not compile for it. The generated Kotlin is one call with no `is IWinRTObject` branch, because `createCCWForObject` unwraps a projected object itself:

  ```kotlin
  ComWrappersSupport.createCCWForObject(x, I.IID).use { it.getRefPointer().value }
  ```

- **Out, C#.** `NugetWinRT.AdoptObject<I>` (and `AdoptObjectNullable<I>`): the object path, then the cast (**verified**: a `MediaSource` pointer converted to an object that `is IMediaPlaybackSource`; a CCW pointer converted to `WinRT.IInspectable` on 2.x and `WindowsRuntimeInspectable` on 3.0 and cast to `IBuffer`).
- **The CCW ownership contract, verified** (`host13`, both versions, a Kotlin `IBuffer` implementation): with the temporary reference from `createCCWForObject` still open plus the pointer from `getRefPointer()`, the count read 3; `close()` on the temporary took it to 2, so `close()` releases exactly the temporary's reference and `.use { getRefPointer() }` hands out exactly one owned reference. C# adopted (4 while its RCW lived, `Capacity=32`), Kotlin dropped its own reference and collected, and the object stayed alive (`alive=1`) while C# or a probe held it; after the last external reference went, Kotlin collected it (`alive=0`). The **absolute** count carries a standing 1 inside `kotlin-winrt` (2 with only the probe left); its origin is **inferred** (an internal reference of the CCW that does not root the Kotlin object, since the object collected). Leak row 7 asserts the delta and `WeakReference` collection, never `count == 1`. The same Kotlin object handed out twice gave the same pointer and the same C# object (**verified**, `host11`).
- **In (as built, slice 6).** `findObject(p, I::class)` first, so Kotlin's own object comes back as itself (a CCW's original or an already wrapped projected object); otherwise `I.wrap(...)` over a `QueryInterface` off a borrowed `IUnknownReference(PlatformAbi.toRawComPtr(RawAddress(p)), preventReleaseOnDispose = true)`. `wrap` alone is not enough (it always answers a new proxy, so identity breaks), and `MarshalInterface.of(...).fromAbi` is avoided because its fallback iterates the unlocked type registry. The borrowed reference matters: `acquireBorrowedInspectableReference` queries an owned `IInspectable` that the export cannot close, which held one extra reference per crossing of a C# implementation (100 for 50 crossings); the borrowed one holds only the wrapper's reference (50 for 50), and one Kotlin collection returns the count to the baseline. A failed `QueryInterface` still releases the transferred reference. `ComKind.INTERFACE` exists. Spiked on CsWinRT 2.x (`net10.0-windows10.0.26100.0`) and 3.0 (`.26100.1`, CsWinRT 3.0.0-preview.261104.1); the integration suite runs on 2.x only.
- **One proxy per object (2026-12-23).** `wrap` answers a new proxy per crossing and a proxy has no `equals`, so an object C# passed twice was two unequal Kotlin values, and an `add`/`remove` pair over an interface never found what it stored unless Kotlin had made the object. This decision claimed a match by COM identity that only runtime classes had (their `equals` compares pointers). A read now asks `NugetProxies.resolve` in `nuget-runtime` before `findObject`: a weak table from the object's `IUnknown` and the interface to the proxy Kotlin still holds. The table comes first because an object that crosses at `Any` in between is registered with `kotlin-winrt` as its class, and `findObject` would then answer that instead. It keeps only values that hold an open reference on the object, so an address cannot be reused under it. A CCW's Kotlin original holds none and is never kept. Registering the proxy in `kotlin-winrt`'s own cache was rejected: `Any` positions read that cache, and an object once seen as an interface then lost its class there (**verified**). Identity is per declared type: the same object at `IBuffer` and at `Buffer`, or a proxy WinRT itself handed Kotlin, is still another value. The cost is one `QueryInterface` per crossing.
- **Skips (as built).** `IClosable` (projected with no `TYPE_HANDLE` or `wrap`) and any generic WinRT interface skip with `SKIPPED_WINRT_UNSUPPORTED_SHAPE`; an interface missing from the name table is `WINRT_UNNAMED_TYPE`; a non-`Windows.*` one with no declared projection is `WINRT_UNDECLARED_PROJECTION`. An exported Kotlin class implementing a WinRT interface stays an ordinary forward class (`SKIPPED_UNEXPORTED_SUPERTYPE`).
- **Failed interface query (as built, review of #632).** Kotlin handed a C# object that does not implement the interface surfaces in C# as an `InvalidCastException` (`E_NOINTERFACE` through the HRESULT mapping, the Kotlin exception attached), at every position including the first of two `suspend` arguments and a `suspend` or `Flow` extension receiver, and the other arguments are released. The `StateFlow` `_value` and `_has_value` exports and the held `MutableStateFlow` and `MutableSharedFlow` acquire exports aborted the host on it until 2026-12-23, when they gained the error slot every other synchronous export carries ([ADR-030](030-property-exception-propagation.md)). A C# class must expose the interface on its COM vtable; a parameterless `[WinRTExposedType]` does not.
- **A type absent from a C# projection (as built, review of #632).** Some SDK types exist in the Kotlin projection but not in a C# projection (`Windows.Devices.AllJoyn` is gone from the CsWinRT 3 26100 reference, `IStorageProviderUICommand` is newer than 19041, `IAppInfoStatics` is internal). `KotlinWinRTContract.HIDDEN_REASONS` now has two tokens, `ACTIVATION` and `ABSENT`, and the `SKIPPED_WINRT_HIDDEN_FROM_CSHARP` warning names which. The `ABSENT` source is a plugin resource, `winrt-public-types.txt` (6491 `Windows.*` names, generic arity dropped, sorted), the intersection of the public types of the two references the package compiles against: `Microsoft.Windows.SDK.NET.Ref` `10.0.19041.57` (CsWinRT 2) and the CsWinRT 3 pair (`10.0.26100.88-preview`, `Microsoft.Windows.CsWinRT` `3.0.0-preview.261104.1`). `nugetExtractWinRTNames` marks every `Windows.*` name-table row not in that set, so the consumer's build needs no dotnet and no network and the table is the same on every host. `NugetWinRTPublicTypesTest` regenerates the list from the pinned packages and compares, so the file is never hand-edited. Declined or not applied: the mark is applied after every other refusal, so `IClosable`, `Windows.UI.Xaml.*` and undeclared projections keep their own codes; `Windows.Foundation.Uri` is exempt (mapped to `System.Uri`, decision 6); a declared non-`Windows.*` projection is never marked. Limits, accepted: a type missing from only one of the two references is skipped on both; with `minWindowsSdkBuild` above 19041 a type added to the SDK after 19041 is still skipped; below 19041 a too-new type still fails the compile check (`CS0234`). The member that used to fail `nugetCompileInterop` now skips.
- **Unresolvable runtime class name row** (interface positions): an interface-typed position whose value's runtime class is not projected in the consumer; asserts the C# value is usable as the interface. The runtime-class twin of this row is decision 4's.

### 9. Structs: a `ValueClass` over the `ByteArray` wire

As built (slice 8): there is no `WinRTStruct` variant. A struct is `BridgeType.ValueClass(underlying = ByteArray, winrtStruct = true, csharpType = "global::<WinRT name>")`, an ADR-235 wire value class on the ADR-151 `ByteArray` wire (one pointer slot, `nuget_bytes_count`, `nuget_bytes_copy`), beside `csharpEnum` and under the shared `isWinRTValue`. No `sizeBytes` field: `X.Metadata.layout.sizeBytes` is a run-time property of the Kotlin object, read in generated Kotlin at run time.

- **Sync positions.** Kotlin out allocates `ByteArray(X.Metadata.layout.sizeBytes)`, pins it, `X.Metadata.write(v, RawAddress(pinned))`, and returns it on the `ByteArray` wire; in, it checks the length, pins the received bytes and `X.Metadata.read(RawAddress(pinned))`. C# reads and writes through `NugetWinRT.FromBytes<T>` and `ToBytes`, which refuse a length other than `sizeof(T)`.
- **Erased positions** (`List`/`Set`/`Map` element, `Flow`, `suspend`, `Any`, lambda payload). A Kotlin `List<SizeInt32>` holds `SizeInt32` objects, not `ByteArray`s. Each reached struct gets two generated exports, as enums do (decision 7). As built, both take and return a bytes handle: `kn_<lib>_winrt_struct_<n>_unbox(void* handle) -> void*` returns a Kotlin `ByteArray` handle holding the struct's bytes, and `kn_<lib>_winrt_struct_<n>_box(void* bytesHandle) -> void*` reads that handle and retains the struct. There is no `(void*, length)` pair. Gated C# `Factories`, `Boxers` and `KotlinTypes` rows call them.
- **Verified** with direct pointers (`host6`, both versions): `Point` (CsWinRT-mapped) `X=1.5 Y=2.5`, `SizeInt32` `640x480`, `MediaTimeRange` (Kotlin `Duration`, C# `TimeSpan`) `1500ms/2750ms`, both directions; Kotlin `sizeBytes` equalled C# `sizeof(T)` for all three. Slice 8 measured `Unsafe.SizeOf` for all 91 value structs of the 19041 projection on both CsWinRT generations.
- **Blittability is a whitelist over the signature grammar** (`KotlinWinRTContract.BLITTABLE_FIELDS`): `i1 u1 i2 u2 i4 u4 i8 u8 f4 f8 b1`, `enum(...)`, and `struct(...)` whose members all pass, recursively. `b1` is admitted: it is one byte on both sides (`BandwidthStatistics`, `CorePhysicalKeyStatus`), which the slice 8 rows round-trip. `c2` (kotlin-winrt aligns it to 1, C# to 2) and `g16` were never spiked and no SDK struct needs them, so they stay out. A nested `DateTime` (CsWinRT widens it to a 16-byte `DateTimeOffset`, so `ProfileUsage` is 16 bytes in Kotlin and 24 in C#), `HResult` (an `Exception` in C#) and `EventRegistrationToken` are refused by name before their fields. `TimeSpan` is a `long` of ticks on all three sides and crosses.
- **Non-blittable structs** take `SKIPPED_WINRT_NON_BLITTABLE_STRUCT`: 5 of the 91 value structs (`ProfileUsage`, `StorePackageUpdateStatus`, `AccessListEntry`, `SortEntry`, `HttpProgress`). The 30 API contract markers of the 121 `struct(` signatures have no fields and no adapter and skip as `SKIPPED_WINRT_UNSUPPORTED_SHAPE`. The ABI-twin route that would lift this is closed: 2.x has public `ABI.Windows.Storage.Search.SortEntry` with `FromAbi`, `FromManaged` and `DisposeAbi` (**verified** by reflection) and it works, but CsWinRT 3's ABI twin cannot be referenced at compile time and boxing one in crashes on 3.0, and one generated file serves both generations. `HttpProgress` also differs in size between Kotlin and C#.
- **Nesting.** The earlier text misread the planner: `List<ByteArray>` and `Map<K, ByteArray>` values already bind; only `Set` elements and `Map` keys are declined for `ByteArray` (`forward/ForwardCallablePlanner.kt:5958-5969`, `declinesByteArrayComponent`; naming at `:6683-6690`), because a Kotlin `ByteArray` has identity equality. A struct is not a `ByteArray` in Kotlin: `kotlin-winrt` structs override `equals`/`hashCode` by value (**verified** by reading `SizeInt32` in the published projection sources, `windows_graphics.kt:253-268`; generator-wide is **inferred**), and C# structs compare by value. So a struct binds in every element position, `Set` elements and `Map` keys included, through the erased exports above; it never takes the `ByteArray` decline. A Tier 1 cell per element position, and a `Set<SizeInt32>` row asserting de-duplication on both sides.

### 10. Delegates

A `kotlin-winrt` delegate is a `fun interface` (`TimerElapsedHandler`, **verified** by reading); a CsWinRT delegate is a .NET delegate. A WinRT handler is normally kept by WinRT after the call, so the C# delegate must live as long as Kotlin's adapter, not as long as the call.

The earlier text said "the stored route". That named the wrong mechanism: ADR-037's stored-callback route is chosen by member shape, `add<X>`/`remove<X>` (or `subscribe`/`unsubscribe`) pairs (`exports/StoredCallbackExports.kt:68-76`), and a WinRT delegate parameter is usually not on such a pair. The mechanism that ties a C# delegate's lifetime to a Kotlin function's is ADR-236's `nuget_func_from_managed` (`nuget-runtime/.../NugetManagedLambda.kt:117-153`): a retained Kotlin `FunctionN`, arity 0 to 3, whose `Cleaner` frees the C# key when Kotlin collects the function. The review said it is used only by property setters; reading shows two users today (**verified** by reading): ADR-236's `KotlinFunc`/`KotlinAction` implicit conversions (`cir/CirManagedLambdaRenderer.kt:1-8`, `cir/CirFunctionRenderer.kt:45`) and ADR-239's stored listeners with a result or a rich payload (`exports/StoredCallbackExports.kt:305-312`, minted at `cir/CirClassTranslator.kt:6031`), which read every payload with `FromHandle<T>`. A WinRT delegate parameter reuses that `NugetManagedLambda.Mint` path.

- **Parameter (C# to Kotlin).** C# builds the function through `nuget_func_from_managed` (arity = the delegate's parameter count). Generated Kotlin unwraps the handle to `(Any?, ...) -> Any?` and passes a SAM adapter, `TimerElapsedHandler { timer -> fn(timer) }`. The arguments cross **erased** (`NugetHandles.retain`, `NugetManagedLambda.kt:64-68`), and the C# invoke thunk reads them with `FromHandle<T>`. So a delegate whose arguments are WinRT runtime classes, enums or structs needs the gated `ComUnboxers` (decision 3, slice 4), the enum entries (decision 7) and the struct entries (decision 9) first. **Inferred**: that WinRT releasing its CCW lets Kotlin collect the adapter and the function, so the cleaner frees the C# key. Leak row 8 counts the C# delegate's `WeakReference` after the timer is cancelled and both runtimes collect.
- **Return and property get (Kotlin to C#).** Generated Kotlin wraps the SAM as a `FunctionN` (`{ a -> sam.invoke(a) }`) on the existing returned-lambda route (ADR-236 getter); C# builds the CsWinRT delegate type over it (`new global::Windows.System.Threading.TimerElapsedHandler(t => kotlin(t))`). A property set is the parameter case. **Inferred**, row per position.
- **Arity above 3** (`nuget_func_from_managed` throws for it, `NugetManagedLambda.kt:150`) and **unbridgeable signatures** (a parameter or result type with no crossing: an array, an `out` parameter, a type-parameterised WinRT type, a non-blittable struct) take the named skip `WINRT_UNSUPPORTED_SHAPE`, naming the delegate and the offending parameter.
- **Verified so far** (`host9`, both versions), and only this: C# allocated a `GCHandle` to an `Action` and passed a static `[UnmanagedCallersOnly]` thunk plus the handle; Kotlin built `TimerElapsedHandler { fn(ctx) }` and passed it to `ThreadPoolTimer.createTimer(handler, 300.ms)`, keeping nothing; C# dropped its references, both runtimes collected, and the timer fired once (`ticks=1`). So `kotlin-winrt`'s CCW keeps the Kotlin SAM alive. That spike did not use `nuget_func_from_managed`; the delegate slice's **first task** is the same spike through it, plus the leak-row count above.
- Identity is not preserved (a C# delegate in and back is a new delegate). Accepted and documented; WinRT event removal uses tokens.
- The C# spelling is `global::` plus the delegate's `TYPE_NAME` from decision 1's name table (**verified** readable for `TimerElapsedHandler`).

**As built (slice 9), the departures from decision 10.** Read against the code and the Tier 1 and runtime rows:

- **Mechanism as predicted.** A parameter mints through `nuget_func_from_managed` and Kotlin wraps the function in the SAM constructor; a return and a property get ride the returned-lambda route. The spike the text asked for ran as the runtime rows (`DelegateTests`, `DelegateLeakTests`): a handler `ThreadPoolTimer` keeps fires after C# dropped its references, and the C# delegate is collected once the timer is cancelled.
- **The classifier answers every delegate as a refusal that carries its lambda handle** (`BridgeType.Unsupported.winrtDelegate`); only a parameter, return or property promotes it. Every other position reads the refusal, so the reason reaches the warning.
- **The C# conversion is `new D(result.Invoke!)`.** A plain `result.Invoke` fails with CS8622 (nullability of the parameter types differs from the target delegate), so the generated text takes the null-forgiving form.
- **`SKIPPED_WINRT_UNSUPPORTED_SHAPE` names the delegate and the limit** (`` `D` is not carried here: <why> ``): arity above 3, a parameter or result with no crossing, a generic delegate, a position that is not a parameter, return or property, and a signature that names itself. `SKIPPED_WINRT_HIDDEN_FROM_CSHARP` keeps its reasons and is decided after the delegate's own refusals.
- **Positions.** A delegate binds on every owner a plain lambda does (enum members, value class member results, C# implementations of a Kotlin interface, `suspend` and `Flow` members that take one), nullable included; a defaulted nullable parameter is `KotlinOptional<D?>`. It is refused in a collection, as a lambda payload or result, as an extension receiver and as a `suspend` or `Flow` result or element, as a plain lambda is.
- **The lambda machinery a delegate alone needs** (`KotlinAction`, `KotlinFunc`, the managed lambda helpers) takes the `winrt` tag, so it stays off the `net10.0` floor.

### 11. Threading

`getRefPointer()` `AddRef`s and returns `pointerForCurrentContext()` (`RawComObjectReferenceSupport.kt:110-115`, `Context.kt:215-233`, **verified** by reading). At a sync position C# converts on the thread Kotlin produced the pointer on; at async, collection and `Any` positions the lazy unbox (decision 5) calls `getRefPointer()` on the converting thread. Agile classes **verified** on MTA and STA. Non-agile: **inferred**, rows below.

### 12. Experimental marker

Every generated C# member or type whose signature mentions a WinRT type carries `[global::System.Diagnostics.CodeAnalysis.Experimental("KNNUGETWINRT001", UrlFormat = "https://xxfast.github.io/kotlin-native-nuget/winrt.html")]`; a WinRT parameter marks its method or constructor (`AttributeUsage` has no `Parameter`, **verified** by reflection). The generated file opens with `#pragma warning disable KNNUGETWINRT001` inside the gated region (**verified**: the pragma'd file compiled, a second file got `error KNNUGETWINRT001`). The Kotlin DSL marker is ADR-246's.

### 13. Skip codes and `strictDependencyTypes`

New: `WINRT_UNNAMED_TYPE` (no `TYPE_NAME` in the table), `WINRT_UNSUPPORTED_SHAPE`, `WINRT_NON_BLITTABLE_STRUCT`, `WINRT_UNDECLARED_PROJECTION` (a non-`Windows.` namespace without a declared projection package, ADR-246). As built the consumer sees them as `SKIPPED_WINRT_UNNAMED_TYPE`, `SKIPPED_WINRT_UNSUPPORTED_SHAPE` and `SKIPPED_WINRT_UNDECLARED_PROJECTION` and slice 8 adds `SKIPPED_WINRT_NON_BLITTABLE_STRUCT` (a struct with a field C# does not read as its own bytes); an API contract marker struct takes `SKIPPED_WINRT_UNSUPPORTED_SHAPE`. A fourth, `WINRT_HIDDEN_FROM_CSHARP` (`SKIPPED_WINRT_HIDDEN_FROM_CSHARP`), refuses a WinRT type of any kind that the consumer's C# cannot name, by one gate on the name table's hidden-from-C# mark; it has two reasons, and the warning names which (review of #632): `ACTIVATION`, a runtime class's statics or factory interface (`IAppInfoStatics`, internal in the 26100 C# projection), and `ABSENT`, a `Windows.*` type not public in both pinned C# references (decision 8). `WINRT_UNDECLARED_PROJECTION` also covers `Windows.UI.Xaml.*`, which a Windows SDK consumer does not get. Slice 4 uses `WINRT_UNSUPPORTED_SHAPE` for every later-slice kind and position, a runtime class at a `suspend`, `Flow`, collection, `Result` or `Any` position included. Each is its own code, one per limit, following `ForwardPlanSkipReason`'s convention (`forward/ForwardCallablePlanner.kt:62`; `BOUND_INTERFACE_POSITION` covers both nullable and collection). Under ADR-154's strict they stay warnings (`docs/adr/154-forward-dependency-type-admission.md:157-160`): none is an unmade admission decision.

### 14. Ownership contract (docs)

Each side owns its own references. `Clip.Dispose()` releases the Kotlin `Clip` (ADR-187); a `MediaPlayer` holding the source keeps it alive. The bridge never calls `IClosable.Close` (a `MediaSource` row asserts the source is still usable after `Clip.Dispose()`); C# `MediaSource.Dispose()` closes the shared object for Kotlin too (**verified** on `HttpBaseProtocolFilter`, which then throws `RO_E_CLOSED`, and on `MediaSource`, which reads `State` as `Closed` and throws `MF_E_SHUTDOWN` from `Reset`).

### 15. Tests and leak rows (per slice in the memo)

- `WinRTFloorTests` (2026-12-23): the packed superset on plain `net10.0`, with the members every producer exports and no Windows one.
- Fixture `test-winrt-library`: as built in slice 4, `mingwX64` (debug link only) and `linuxX64`, no `macosArm64` yet; one member per slice 4 position; an `expect`/`actual` class (`Playbill`) with a Windows-only `Uri` member. `scripts/verify-winrt.sh` packs it and runs the consumers, and `scripts/verify.sh` runs that script on a Windows host.
- `WinRTIntegrationTests` (`net10.0-windows10.0.19041.0`; as built in slice 4 there is no 3.0 twin yet, the Tier 1 C# compile covers both CsWinRT generations against stubs) and a 3.0 twin, slice 10 (`net10.0-windows10.0.26100.1`, `WindowsSdkPackageVersion` `10.0.26100.88-preview`, `Microsoft.Windows.CsWinRT` `3.0.0-preview.261104.1`; without them `NETSDK1229` and `CS0246`, **verified**). Headline rows over a loopback HLS server with `Cache-Control: no-store`: manifest header; `seg0.ts` header after `MediaPlayer.Source` (**verified** deterministic, 6 of 6); identity both ways, STA then MTA; cancel with `SocketError.ConnectionReset` (**verified**); HTTPS self-signed (a named skip citing kotlin-winrt#31 until the 2026-12-23 amendment).
- `WinRTLeakTests`, own process (`AGENTS.md:98`): (1) Kotlin-to-C# create path, absolute count over N reads; (2) C#-to-Kotlin owned transfer, the `host9` sequence; (3) the throwing sibling argument; (4) rooted RCW baseline; (5) `nuget_live_handles` after opens, disposes and cancels; (6) STA: a Kotlin-built object created on an MTA thread and read on an STA thread, balanced by `AssertBalanced` while the `Clip` is still alive; (7) the CCW of a Kotlin-implemented interface: the count delta of one per hand-out and `WeakReference` collection of the Kotlin object, not an absolute count (decision 8); (8) a WinRT delegate parameter: the C# delegate is collected after WinRT drops the handler (decision 10); (9) the `Any` probe: N `Any` reads of a WinRT object return to the probe count, and a miss leaves `nuget_live_handles` unchanged after the `KotlinObject` is disposed.
- CI: debug link on the per-PR Windows leg at `-Xmx8g` for that leg (repo default `-Xmx3072M`, `gradle.properties:14-16`); NativeAOT rows against the debug DLL on the free runner (as built 2026-12-23: `AotWinRTIntegrationTests` compiles the `WinRTIntegrationTests` sources, run by `scripts/verify-aot.ps1 -WinRT`); the release link (20 GB heap, 9m38s, **measured**; 8 GB thrashed) and its rows run by hand before each release, recorded in the release checklist.

## Consequences

- `kotlin-winrt` runtime classes, mapped classes, enums and blittable structs cross as their CsWinRT types, the same object for runtime classes, from one content file for both CsWinRT versions.
- `BoundInterface` gains a sealed `wire`; the funnel makes every wire spelling one exhaustive `when`. `BoundInterface` itself gains property get/set, nullable result, collection, `suspend`, `Flow` and `Result` positions, which ADR-088's bound interfaces also get.
- one new `ValueClass` flag (`winrtStruct`), five new skip codes, and two fields (`BoundInterface.wire`, `ValueClass.csharpEnum`) whose readers the compiler does not list (the funnel and the per-erased-position rows stand in).
- Per reached enum and struct, two generated Kotlin exports (box and unbox) and gated `Factories`/`Boxers` entries; per module, the `Any` probe export and the `Any`-in adoption export; a gated `ComUnboxers` table.
- Two slice 2 changes reach every package with a bound interface, not only WinRT ones: the boxer `owned` order and the throwing-sibling `finally` on the GCHandle wire. Both are bug fixes (a host abort and a `GCHandle` leak).
- Interfaces and delegates are **not** blocked: their names come from the klib metadata name table (decision 1). The plugin does not bundle `kotlinx-metadata-klib`: as built, `nugetExtractWinRTNames` resolves it from the consumer's repositories into an isolated worker classloader, so a consumer needs `mavenCentral()` or a mirror of it. Structs are the exception: they have no `TYPE_NAME`, so they are named from the signature.
- **Blocked upstream:** `win-arm64` on Kotlin/Native (no `mingw_arm64` target, **verified**); the plain `add` of an ignorable certificate error on kotlin-winrt#31, which the library author can go around (2026-12-23 amendment).
- Not blocked, previously thought blocked: a Kotlin-implemented WinRT interface handed to C# (`createCCWForObject`, **verified**, its close contract too).

## Amendment (2026-12-23): what a second read of the slices found

Each entry is a defect in the merged slices, with the test that now holds it.

- **Bound argument reads.** #631 gave the bound read its own arm on the `suspend` and `Flow` routes
  and spelled the parameter bare, so a keyword name (`` `object` ``) generated Kotlin that doesn't
  parse. It affected bound C# interfaces with no `kotlin-winrt` in the module too. And decision 4's
  "read every bound input first" read them in declared order: an interface query that throws left a
  later argument's `GCHandle` unread, and only COM pointers are released on that path. A `GCHandle`
  read can't throw, so handles are read first on every route, ahead of a COM receiver as well
  (`Tier1BoundArgumentReadTest`).
- **`add`/`remove` pairs over C#'s own types.** A lambda pair whose payload is a WinRT struct took
  the void listener thunk, which spelled it `global::<Library>.Windows.Graphics.SizeInt32` (CS0234)
  outside any gate, so the whole `Interop.cs` failed on every branch. It rides the managed listener
  now, like an enum does. A pair over a WinRT interface, a WinRT delegate or a bound C# interface was
  claimed by ADR-039's route, which implements a Kotlin interface in C#: the interface pair was
  dropped with no diagnostic, and the delegate pair was refused on the class while its interface
  still declared it (CS0535). Those are C#'s types and not the library's listeners, so both members
  bind as ordinary ones (`Tier1WinRTListenerPairTest`).
- **The `HRESULT` table's names.** `MapHResult` renders in every module, WinRT or not, and spelled
  its exceptions bare, so a library class called `TimeoutException` or `COMException` in the root
  package captured the name and `Interop.cs` stopped compiling. 0.10.0 packed that library. Every arm
  is `global::System.` now (`Tier1HResultNamesakeTest`).
- **`flowOn(Dispatchers.Default)` ran 64 items ahead.** #631 dispatches every coroutine launched
  for C# through a wrapper that forgets each task, so an idle worker can't keep a finished call's
  arguments. The wrapper wasn't equal to `Dispatchers.Default`, so a library's
  `flowOn(Dispatchers.Default)` took the operator's buffered path and broke the one-unread-item
  rule (ADR-207), in every package. It equals the dispatcher it wraps now, which is the comparison
  `flowOn` makes (**verified** on kotlinx.coroutines 1.10.2 and Kotlin 2.4.20). A
  `flowOn(Dispatchers.Default + CoroutineName("..."))` compares the other way round and still
  buffers (`CollectForCSharpTest`, `LaunchKeptTaskTest`).
- **`suspend` lambda wrappers.** The two guards the delegate slice gave `KotlinFunc` and
  `NugetManagedFunc` stopped at the plain twins. A `suspend` delegate whose target C# had disposed
  handed Kotlin a zero handle, which ends the process; it throws `ObjectDisposedException` now. A C#
  `suspend` delegate of two or more arguments stranded the later ones when the first read threw;
  they are released (`Tier1ManagedSuspendLambdaTest`, `ReturnedLambdaOwnerTests`).
- **Two exports handed a COM pointer over with no error slot.** Taking a pointer throws for a
  reference Kotlin released, and a throw that escapes `@CName` ends the process. A member of a value
  class over a plain type (`value class ClipId(val id: String)` with `fun open(): MediaSource`) kept
  ADR-014's slotless route, and so did `__winrt_adopt_any`, which also leaked the pointer when
  registering a projection threw. A value class member with a bound result, a C# interface included,
  rides ADR-225's ordinary route now (`Tier1WinRTErrorSlotTest`, `HResultTests`).
- **A Kotlin delegate that throws.** Decision 10 shipped with this as a known limit: the invoke
  export had no error slot, so the throw ended the process. It has one now, for plain Kotlin lambdas
  too (`FuncInvokeFailureTest`, `ReturnedLambdaOwnerTests`, `DelegateTests`).
- **A Kotlin subclass of a composable class handed out its inner object.** `class Fancy : Button()`
  composes over a WinRT object, and its `nativeObject` is that inner object: C# got a plain button
  with another COM identity, and passing it back never found `Fancy`. A runtime class goes out
  through `ComWrappersSupport.detachCCWForObject` now, which is still `nativeObject.getRefPointer()`
  for every other class and still throws for a closed one. **Verified** by reading `winrt-runtime`
  0.1.0 and by compiling against it. **Inferred** at run time: the only composable classes are XAML
  and `Windows.UI.Composition` ones, and no fixture can build one.
- **The self-signed HTTPS row was never blocked.** kotlin-winrt#31 breaks the typed `add` on
  `IVector<ChainValidationResult>`: it boxes the enum where the slot takes the `i4`. The list is
  backed by a public `WinRTVectorReference` whose `append` takes a raw word, so Kotlin can ignore
  `Untrusted` with public API only (**verified** on Windows, both CsWinRT versions). The row runs now,
  and so do a master playlist, a nested one, an AES-128 key and a segment, and a DASH manifest, init
  and media segment, all over TLS and all with Kotlin's header (`StudioHttpTests`).
- **"Never closes the source" was asserted by reading `State`,** which a closed `MediaSource`
  answers too. The rows compare it with `Closed` now, and `SourceOwnershipTests` pins both halves of
  decision 14 on a source C# plays after `Clip.Dispose()` and both collectors.
- **A type parameter bounded by one of C#'s own types.** `<T : IBuffer>` was spelled as a wrapper of
  the library's (`global::<Library>.Windows.Storage.Streams.IIBuffer`, CS0234), outside any gate, so
  one generic declaration broke `Interop.cs` on every branch; a bound C# interface took the same
  path. An interface and an unsealed class (`System.Uri`, a composable class) are spelled as
  themselves and gated. A class C# seals (`MediaSource`), an enum, a struct and a delegate can't be a
  C# constraint (CS0701), so that bound is dropped with `INFO_DROPPED_BOUND`
  (`Tier1WinRTGenericBoundTest`).
- **Who renders the `HRESULT` table.** Every module carried its 45 lines, though only a module that
  sees `kotlin-winrt` ever sends the key. The table renders where the plugin found it on some target
  (`nuget.winrtSuperset`, which every target of the module gets), so all producers of a package still
  agree and a library without WinRT has none of it. That settles the open question of moving it to
  `KotlinException.CreateMapped`: the contract package stays free of WinRT codes
  (`Tier1WinRTEnumTest`).
