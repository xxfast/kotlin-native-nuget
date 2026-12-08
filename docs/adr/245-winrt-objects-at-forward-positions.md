# ADR-245: Forward, `kotlin-winrt` types cross as their CsWinRT projected types on the `BoundInterface` route with a sealed COM wire

## Status
Proposed (2026-12-08), GitHub issue #623.

- Replaces the projection plan of [ADR-244](244-winrt-abi-from-kotlin-native.md), which is Rejected.
- Packaging (multi-RID superset, platform TFMs, pre-pack compile) is [ADR-246](246-windows-superset-package.md).
- Amends [ADR-088](088-kotlin-implemented-interfaces-at-forward-positions.md) (a `wire` on `BoundInterface`) and the application of the `AGENTS.md:46` rule "a new variant over a flag" for two fields: `BoundInterface.wire` and `ValueClass.csharpEnum` (decisions 3 and 7). ADR-242 is not amended.
- Fourth revision, same day, after a NO-GO gate review. The user decided: no deferrals, the multi-RID superset is the main case, an experimental marker. Upstream issues: [kotlin-winrt#31](https://github.com/compose-fluent/kotlin-winrt/issues/31) (HTTPS bug), [kotlin-winrt#32](https://github.com/compose-fluent/kotlin-winrt/issues/32) (stability questions).
- Research memo, with every spike command and output: [`docs/research/roadmap/winrt-interop.md`](../research/roadmap/winrt-interop.md).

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

- Cons: the `Enum` wire is the Kotlin `ordinal`, spelled inline 55 times in 15 files (**verified** by `grep`). A missed site crosses the ordinal, which equals `abiValue` for most contiguous WinRT enums: silent, hidden by coincidence. Rejected for `ValueClass` (decision 7).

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
| struct | `struct(Windows.Foundation.Point;f4;f4)` (read from sources) | **yes** |
| interface | `{ef9dc2bc-9317-4696-b051-2bad643177b5}` (`IMediaPlaybackSource`) | no; from the name table below |
| delegate | `delegate({faaea667-fbeb-49cb-adb2-71184c556e43})` (`TimerElapsedHandler`) | no; from the name table below |
| generic interface | `{5917eb53-...}` with type parameter `T0` (`IObservableVector<T0>`) | no, and a type parameter |

**The name table: `Metadata.TYPE_NAME` read from the klib metadata (verified).** Every `kotlin-winrt` type's companion `Metadata` declares `public const val TYPE_NAME` with the cased WinRT name. KSP does not hand out that constant's value for a library declaration (its API has no constant-value accessor; inferred, and the KSP probe also showed the lowercased package and no name-bearing annotation, verified). The klib's serialized Kotlin metadata does carry it. A scratch JVM reader using `org.jetbrains.kotlinx:kotlinx-metadata-klib:0.0.6` (`KlibModuleMetadata.read` over the unzipped `default/linkdata` of `windows-sdk_winRTProjection.klib`, then `KmProperty.compileTimeValue`) printed, for the published 10.0.19041.0 mingwX64 projection built by Kotlin 2.4.10:

```
windows/media/playback/IMediaPlaybackSource.Metadata.TYPE_NAME value=StringValue("Windows.Media.Playback.IMediaPlaybackSource")
windows/storage/streams/IBuffer.Metadata.TYPE_NAME value=StringValue("Windows.Storage.Streams.IBuffer")
windows/system/threading/TimerElapsedHandler.Metadata.TYPE_NAME value=StringValue("Windows.System.Threading.TimerElapsedHandler")
TYPE_NAME properties with a compile-time value: 9550
```

Decision:

- **The Gradle plugin builds the table.** It already resolves the `mingwX64` compile classpath; for each `kotlin-winrt` projection klib on it, it reads every `<Type>.Metadata.TYPE_NAME` compile-time value into a `Kotlin FQN -> WinRT name` table, written to a build file whose path reaches the processor as a KSP option (an input of the KSP task, so a projection change re-runs it).
- **The processor** names every kind from the table: interfaces and delegates need it; runtime classes, enums and structs cross-check it against their signature (a mismatch is a build error naming both).
- **A type missing from the table** takes `WINRT_UNNAMED_TYPE` (hint: "no `Metadata.TYPE_NAME` found for this kotlin-winrt type").
- **Risk, stated:** `kotlinx-metadata-klib` 0.0.6 is the last published release of that reader; that it keeps reading klib metadata from Kotlin versions past 2.4.10 is **inferred**. Its failure is loud (a read exception at build time, named by the plugin). The reader and the `TYPE_NAME` convention live behind `KotlinWinRTContract` and the version guard. Upstream's #32 answer (a `name` on `@WindowsRuntimeType`) would let KSP read it directly and retire the reader.
- The internal CCW-registry lookup considered in round 4 is dropped.

**Any type-parameterised WinRT type** (`IObservableVector<T0>`) and **any unknown prefix** take the named skip `WINRT_UNSUPPORTED_SHAPE`, naming the signature. Generic WinRT collections and async types that `kotlin-winrt` already maps to Kotlin (`IVector<T>` to a list, `IAsyncOperation<T>` to `suspend`) never reach this route.

**The C# name rule** is `global::` plus the WinRT name: from the name table for every kind, cross-checked against the signature text between `(` and the first `;` for runtime classes, enums and structs. The C# spelling is **verified** to compile for runtime class (`MediaSource`), enum (`ChainValidationResult`), struct (`SizeInt32`, `Point`, `MediaTimeRange`) and interface (`IMediaPlaybackSource`, `IBuffer`, cast targets in the spikes); for a delegate it is **inferred** (a CsWinRT delegate type of that name exists, `DataProviderHandler` by reflection). CsWinRT-mapped runtime classes take their .NET name from a spelling table in the contract object (decision 6).

**Contract object and version guard.** One internal object, `KotlinWinRTContract`, holds the annotation and argument names, the prefixes and every accessor the emitters spell (`nativeObject.getRefPointer()`, `acquireBorrowedInspectableReference`, `WinRTPlatformApi.releaseRaw`, `Metadata.wrap`, `Metadata.read`/`write`/`layout.sizeBytes`, `abiValue`, `ComWrappersSupport.createCCWForObject`). Root `gradle.properties` gains `kotlinWinRTFloor=0.1.0`/`kotlinWinRTTested=0.1.0`, and the plugin warns (ADR-195 style) when the resolved `winrt-runtime` is outside the range, below the floor included. **Inferred**: the resolved version is readable from the `mingwX64` compile classpath; wrong is a missing warning only.

| upstream change | effect | loud or silent |
|---|---|---|
| annotation renamed or moved | not recognised; today's dependency-type skip | loud |
| signature format changed | wrong name: `CS0234` at the pre-pack compile | loud |
| an accessor renamed | generated Kotlin fails to compile | loud |
| `getRefPointer()` stops `AddRef`ing | C# over-releases | **silent until a crash**; leak row 1 catches it |
| borrowed `wrap` stops taking its own reference | Kotlin's `releaseRaw` drops the last reference | **silent until a crash**; leak row 2 catches it |
| a struct layout drifts | wrong field values | the generated `sizeof` check catches a size change; a same-size reorder is caught only by the struct round-trip rows |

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
| `Result<T>` | not supported | |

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
enum class ComKind { RUNTIME_CLASS, MAPPED_CLASS, INTERFACE }
```

The emitter needs the kind: a runtime class adopts through `Adopt<T>` and wraps through `T.wrap`; a mapped class adopts through the object path and a cast.

**The funnel (slice 1, being built, no behaviour change).** Every bound `GCHandle` spelling moves behind `boundIn(type, expr)` / `boundOut(type, expr)` in one file, each an exhaustive `when (wire)` with only `GcHandle` populated. Proof: byte-identical `Interop.cs` and generated Kotlin on today's fixtures. The sites it collects (**verified** by reading): `boundInterfacePrelude` (`forward/ForwardCirPlanProjection.kt:1693`), `boundInterfaceReturnStatements` (`:2757-2761`), `NugetMarshal.GiveGcHandle`/`TakeGcHandle<T>` uses (`forward/ForwardCirCallbackProjection.kt:189, 281, 462`), inline `GCHandle.Alloc` (`cir/CirCollectionParameters.kt:578`, `forward/ForwardCirPropertyProjection.kt:862`), the boxer lambdas (`cir/CirMarshalRenderer.kt:237, 245`), and the Kotlin helpers `valueHelper()`/`handleOutExpression()` (`forward/ForwardKotlinPlanEmitter.kt:2180-2185`, 11 call sites).

**The guard** replaces the earlier generated-C# lint: a processor **source** test, scoped to `BoundInterface` emission. `GCHandle.Alloc(` appears at 26 sites in 14 files for callbacks, flows and lambdas, and `GiveGcHandle` is defined in `cir/CirMarshalRenderer.kt:278`, so a blanket ban cannot pass. The test fails if a bound-interface code path (a branch on `is BridgeType.BoundInterface`) spells a GCHandle literal outside the funnel. Its exact form belongs to slice 1, which is being built. Plus one Tier 1 cell per position and wire.

**Why a sealed wire on the existing variant, despite `AGENTS.md:46`.** The rule exists so that adding a case is a compile error at every site that must decide. With the funnel, the only sites that must decide about the wire are the funnel's two `when (wire)`s, and they are exhaustive over a sealed type, so adding a wire is still a compile error exactly where it matters. The other 160-odd `BoundInterface` lines decide about the position, which is the same for both wires. A new variant would make every one of those lines decide again with the same answer. This is an amendment of the rule's application, stated here, not an exception hidden in code. ADR-242's "variant over flag" reasoning for `DataValue` is unaffected: there the wire changes the plan, here it does not.

**Further sites the COM wire must reach** (**verified** by reading):

- The two manifest-driven registries, `cir/CirTranslator.kt:1348` (`boundBoxes = classifier.boundInterfaces.map`) and `NugetProcessor.kt:4068` (`addBoundInterfaceBoxExports(forwardClassifier.boundInterfaces, ...)`), iterate `bound-types.json`. `kotlin-winrt` types are not in it, so the classifier records a **reached WinRT types** set, and both registries iterate the union. COM boxers are appended **after** the manifest ones so no existing private extern is renumbered (ADR-246 decision 5).
- The per-type Kotlin helpers `nuget<Name>Value`/`HandleOut` are emitted by the reverse generator (`nuget-plugin/.../NugetGenerateBindingsTask.kt:6901-6903`); a forward-side emitter writes the COM pair per reached WinRT type.
- `NugetAsyncBound${simpleName}End` (`forward/ForwardCirCallbackProjection.kt:425-428`) names the async End thunk from the C# simple name with non-alphanumerics filtered, so a bound `global::A.Source` and a WinRT `global::Windows.Media.Core.Source` collide. The name is derived from the qualified name instead.

### 4. Ownership: owned transfer both ways

Matches ADR-086 and the existing receiver-owned bound wire ("the RECEIVING side owns it", `forward/ForwardCirPlanProjection.kt:1680-1684`). One Kotlin helper serves parameters and results (`forward/ForwardKotlinPlanEmitter.kt:2341, 2592`, `forward/ForwardAsyncCallback.kt:523`, `exports/RetainHandleExports.kt:75`), and C# cannot release after the call where C# *returns* the pointer to Kotlin (lambda result `forward/ForwardCirCallbackProjection.kt:189`, async End `:462`, boxer lambda `cir/CirMarshalRenderer.kt:237`). So every crossing transfers one owned reference, and the receiver releases it.

| direction | sender | receiver |
|---|---|---|
| Kotlin to C# | `x.nativeObject.getRefPointer().value` (owned) | `NugetWinRT.Adopt<T>`: convert, then `Marshal.Release` |
| C# to Kotlin | `NugetWinRT.Give(x)`: owned (`MarshalInspectable<object>.FromManaged` / `ConvertToUnmanaged`) | `T.wrap(acquireBorrowedInspectableReference(RawAddress(p))!!)` then `WinRTPlatformApi.releaseRaw(RawAddress(p))` |

- **Kotlin to C#, verified** on `MediaSource` (count 2 after `getRefPointer`, same RCW on a second read, probe-only after both drop).
- **C# to Kotlin, verified** (`host9`, both versions): C# `Give` of a C#-created `MediaSource`, Kotlin `MediaSource.wrap(borrowed)` then `releaseRaw`: count 3 to 4 (C#'s RCW, the probe, Kotlin's own), 2 after C# dropped and collected, Kotlin used the object (`isOpen`), 1 (probe only) after Kotlin dropped and collected.
- **Kotlin-created object round trip, verified** (`host10`, both versions): Kotlin made a `MediaSource`, C# adopted it, gave it back owned, Kotlin's typed `wrap` + `releaseRaw` returned Kotlin's original instance (`sameAsKotlinOriginal=1`), the count was unchanged by the round trip, and probe-only (1) after both dropped.
- **Untyped adoption, `ComWrappersSupport.createRcwForOwnedComObject(pointer)`** (`ComWrappersSupport.kt:344`): when it was the first call into the projection, it adopted the reference correctly but returned a generic wrapper, not a `MediaSource` (`kind=0`). After touching `MediaSource.Metadata.TYPE_HANDLE` first (the companion `init` registers the projection), it returned a `MediaSource` (`kind=1`), used it after C# dropped, and counts returned to the probe (**verified**, both versions). So untyped adoption works for registered types. Typed positions use typed `wrap`; `Any` uses untyped adoption (decision 5).
- **Mapped classes have no identity**: a `System.Uri` given twice produces two `Windows.Foundation.Uri` objects (`kind=2`, not Kotlin's original, **verified**); a `System.Uri` is a .NET value-like object. Documented.
- **A sibling argument that throws after `Give`.** C# has produced one owned pointer, then a later argument's conversion throws before the P/Invoke. The generated call releases it: each COM prelude declares `bool <x>Sent = false`, the statement immediately before the native call sets every `Sent` flag, and a `finally` calls `Marshal.Release` for each pointer whose flag is still false. Today's GCHandle prelude has the same gap (no cleanup, by design, `:1680-1684`) and leaks a `GCHandle` in that case; the funnel gives both wires the same `finally`. **Inferred**: not spiked (it needs the generator); a leak row throws from the second argument and asserts the count.

**The C# helper** (`internal static unsafe class NugetWinRT`, in the gated region, emitted only when a COM position exists):

```csharp
internal static unsafe class NugetWinRT
{
    internal static T Adopt<T>(IntPtr abi) where T : class            // runtime class, non-null
        => abi != IntPtr.Zero ? Convert<T>(abi) : throw NoValue<T>();
    internal static T? AdoptNullable<T>(IntPtr abi) where T : class
        => abi == IntPtr.Zero ? null : Convert<T>(abi);
    internal static T AdoptMapped<T>(IntPtr abi) where T : class       // System.Uri and friends
        => abi != IntPtr.Zero ? (T)ConvertObject(abi) : throw NoValue<T>();
    internal static T? AdoptMappedNullable<T>(IntPtr abi) where T : class
        => abi == IntPtr.Zero ? null : (T)ConvertObject(abi);
    internal static IntPtr Give(object? value)                        // owned; the receiver releases
    {
        if (value is null) return IntPtr.Zero;
#if CSWINRT3_0
        return (IntPtr)global::WindowsRuntime.InteropServices.WindowsRuntimeMarshal.ConvertToUnmanaged(value);
#else
        return global::WinRT.MarshalInspectable<object>.FromManaged(value);
#endif
    }
    private static T Convert<T>(IntPtr abi) where T : class
    {
        try
        {
#if CSWINRT3_0
            return (T)global::WindowsRuntime.InteropServices.WindowsRuntimeMarshal.ConvertToManaged((void*)abi);
#else
            return global::WinRT.MarshalInspectable<T>.FromAbi(abi);
#endif
        }
        finally { global::System.Runtime.InteropServices.Marshal.Release(abi); }
    }
    private static object ConvertObject(IntPtr abi) { /* same, MarshalInspectable<object> on 2.x */ }
    private static global::System.InvalidOperationException NoValue<T>() =>
        new($"Kotlin returned no {typeof(T).FullName} for a non-null position.");
}
```

`MarshalInspectable<T>` (not `<object>`) for runtime classes on 2.x because a sealed `T` uses its own factory even when the runtime class name is unresolvable (read from CsWinRT `master`, **inferred** for shipped 2.x). An integration row returns an object whose runtime class name does not resolve to its static type (an interface-typed value handed out as its runtime class) and asserts the static type (decision 8).

### 5. Lazy unbox at async, collection and `Any` positions

A `net10.0` consumer on Windows loads the same DLL as a `-windows` one but compiles only the ungated C# (ADR-246). At `Any`, `suspend`, `Flow`/`StateFlow` and collection positions the value travels through shared, ungated machinery (ADR-237 boxers, task completion, element loops), so an owned COM pointer there would reach ungated code that cannot release it.

At those positions Kotlin keeps an **ordinary Kotlin handle** (`NugetHandles.retain`, the `StableRef` every route already carries) to the `kotlin-winrt` object. The gated C# turns it into the projected object through an unbox export of exactly the ADR-239 shape (`exports/RetainHandleExports.kt:77-86`: `export_<unbox>(handle) -> pointer`, body `getRefPointer()` on the unboxed value), then `Adopt`s. Consequences:

- ungated code only ever sees a Kotlin handle (an ADR-237 `object` for `Any`), never a COM pointer;
- cancel-then-complete cannot leak a COM reference: none exists until C# asks;
- `getRefPointer()` runs on the **converting** thread, so a non-agile object yields the pointer for the context that converts it (decision 11).

Into Kotlin at typed positions (a `List<MediaSource>` parameter) C# `Give`s per element and Kotlin adopts per element with the typed `wrap` plus `releaseRaw` of decision 4.

**`Any`.**

- **Out.** A generated per-module Kotlin arm in front of the ADR-237 boxer dispatch: `is IWinRTObject` boxes the value as an ordinary Kotlin handle with a **WinRT box tag** (the runtime has no `kotlin-winrt` dependency, so the arm is generated). That tag is how gated C# learns the handle holds a WinRT object. Gated C# calls the unbox export, adopts with `ConvertObject`, and returns the projected object; ungated C# sees the tag's fallback, an ADR-237 Kotlin object.
- **In.** A gated C# arm before the ADR-237 fallback tests for a CsWinRT object (2.x `WinRT.IWinRTObject`; the 3.0 test is **inferred**, read in slice 5), `Give`s it to a generated Kotlin export that adopts untyped with `createRcwForOwnedComObject` (**verified** to yield the projected type once registered). The generated module init touches `Metadata.TYPE_HANDLE` of every reached WinRT type, so those resolve to their Kotlin classes. An unreached type arrives as `kotlin-winrt`'s generic wrapper (an `IWinRTObject` that is not the projected class); documented.

### 6. Mapped runtime classes

`Windows.Foundation.Uri` arrives as `System.Uri` (**verified** out and in, both versions; Kotlin read `host` after C# released). The C# spelling comes from a table in `KotlinWinRTContract` taken from [CsWinRT's mapping table](https://learn.microsoft.com/en-us/windows/apps/develop/platform/csharp-winrt/net-mappings-of-winrt-types); entries beyond `Uri` are **inferred**, and a wrong one is `CS0234` at the pre-pack compile. Mapped interfaces and delegates are not on this route (decision 1).

### 7. Enums: `ValueClass` with a C# cast

`kotlin-winrt` enums are `public value class ChainValidationResult(override val abiValue: Int) : WinRTInt32EnumValue` (**verified** by reading). The Kotlin side is ADR-014's value class unchanged (unbox `.abiValue`, re-wrap with the public constructor). `ValueClass` gains `csharpEnum: Boolean = false`, and the C# spelling becomes `(T)v` / `(int)x` (`uint` for `u4` flags). This is a second flag under `AGENTS.md:46`, declared here, with no funnel: the rule's purpose (a missed site is caught) still holds because a missed C# site emits `new ChainValidationResult(v)` on a C# enum, `CS1729`, loud at the pre-pack compile. **Verified**: `Untrusted.abiValue` read as `(ChainValidationResult)v` printed `Untrusted` on both versions.

**Typed `HRESULT`**: a generated arm in `nugetMappedType` (ADR-241's seam) maps `WinRTRuntimeException` and subclasses (`WinRTRuntimeException.kt:3-53`, **verified** by reading; `hResult: HResult?`) to a row carrying the `HRESULT`. Gated C# uses CsWinRT's mapping (`RO_E_CLOSED` to `ObjectDisposedException`); the **ungated** fallback is `System.Runtime.InteropServices.Marshal.GetExceptionForHR(hr)`, which a `net10.0` consumer always has. **Inferred**: CsWinRT's helper names and how ADR-177's row carries the `int`.

### 8. Interfaces

Named from decision 1's table. Mechanics:

- **Out**, Kotlin hands the object's own `getRefPointer()` and C# converts through the object path and casts (**verified**: a `MediaSource` pointer converted to an object that `is IMediaPlaybackSource`).
- **In**, `I.Metadata.wrap(acquireInterfaceReference(borrowed, I.Metadata.IID))` then `releaseRaw` (the `QueryInterface` is needed because interface `wrap` takes an `IUnknownReference`; **verified** with `IBuffer`, `capacity=16` read after C# dropped, count back to probe).
- **A Kotlin class implementing a WinRT interface, handed to C#: works.** `ComWrappersSupport.createCCWForObject(KBuf(), IBuffer.Metadata.IID)` (public, `ComWrappersSupport.kt:986`) gave a pointer that C# converted and cast to `IBuffer`, reading `Capacity=32 Length=5` on both versions (**verified**; C# saw `WinRT.IInspectable` on 2.x and `WindowsRuntimeInspectable` on 3.0, so the cast is what types it). No refcount was measured for the CCW; a leak row covers it. Not third-party blocked.
- **Unresolvable runtime class name row**: an interface-typed position whose value's runtime class is not projected in the consumer; asserts the C# value is usable as the interface.

### 9. Structs: `WinRTStruct` over the `ByteArray` wire

One new variant, `BridgeType.WinRTStruct(qualifiedName, csharpType, sizeBytes)`, on the ADR-151 `ByteArray` wire (one pointer slot, `nuget_bytes_count`, `nuget_bytes_copy`). A new variant here because `ByteArray` is a `data object` with nowhere to carry the C# type (`forward/ForwardMarshallingModel.kt:275`), and the compiler finding its sites is wanted.

- Kotlin out `X.Metadata.write(v, RawAddress(buf))` into a buffer, then the bytes; in `X.Metadata.read(RawAddress(pinned))`. C# `MemoryMarshal.Read<T>` / `Write`.
- **Verified** with direct pointers (`host6`, both versions): `Point` (CsWinRT-mapped) `X=1.5 Y=2.5`, `SizeInt32` `640x480`, `MediaTimeRange` (Kotlin `Duration`, C# `TimeSpan`) `1500ms/2750ms`, both directions; Kotlin `sizeBytes` equalled C# `sizeof(T)` for all three. **Inferred**: the `ByteArray` memcpy between them changes nothing.
- **Blittability is a whitelist over the signature grammar**: `i1 u1 i2 u2 i4 u4 i8 u8 f4 f8 g16`, `enum(...)`, and `struct(...)` whose members are all whitelisted (recursively). Everything else (`string`, `b1`, `c2`, `rc(`, `{`, `pinterface(`, `delegate(`, unknown) is non-blittable. `b1` and `c2` are excluded because CsWinRT gives `SortEntry` an ABI twin with `Byte` for its `Boolean` (**verified** by reflection), so `bool` layout is not assumed. 51 of 52 SDK struct signatures carry no `string` (**verified** `grep`); how many carry `b1`/`c2` is unmeasured.
- **Non-blittable structs** take `WINRT_NON_BLITTABLE_STRUCT`. The struct slice's first task is a spike of the ABI-twin route: 2.x has public `ABI.Windows.Storage.Search.SortEntry` with `FromAbi`, `FromManaged`, `DisposeAbi` (**verified** by reflection); 3.0 and `HSTRING` ownership are **unverified**.
- **Nesting.** `ByteArray` is refused as a collection element (`forward/ForwardCallablePlanner.kt:6657, 6689`). `WinRTStruct` gets its own arm there; the struct slice lifts it for `WinRTStruct` (per-element bytes), so `List<SizeInt32>` binds. Until that arm lands, `List<SizeInt32>` skips as `BYTE_ARRAY`-shaped and the hint names it.
- The generated C# checks `sizeof(T) == <sizeBytes>` once per struct type and throws on mismatch.

### 10. Delegates

A `kotlin-winrt` delegate is a `fun interface` (`TimerElapsedHandler`, **verified** by reading); a CsWinRT delegate is a .NET delegate. Mechanics: the existing function-type routes with a Kotlin SAM adapter, **defaulting WinRT delegate parameters to the stored route**, because a WinRT handler is normally kept by WinRT after the call.

- **Verified** (`host9`, both versions): C# allocated a `GCHandle` to an `Action` and passed a static `[UnmanagedCallersOnly]` thunk plus the handle (the stored route's shape); Kotlin built `TimerElapsedHandler { fn(ctx) }` and passed it to `ThreadPoolTimer.createTimer(handler, 300.ms)`, keeping nothing; C# dropped its references, both runtimes collected, and the timer fired once (`ticks=1`). `kotlin-winrt`'s CCW keeps the Kotlin SAM alive; the `GCHandle` keeps the C# delegate alive until the stored route's cleaner frees it (**inferred**: the cleaner runs when WinRT releases the CCW).
- Identity is not preserved (a C# delegate in and back is a new delegate). Accepted and documented; WinRT event removal uses tokens.
- The C# spelling is `global::` plus the delegate's `TYPE_NAME` from decision 1's name table (**verified** readable for `TimerElapsedHandler`).

### 11. Threading

`getRefPointer()` `AddRef`s and returns `pointerForCurrentContext()` (`RawComObjectReferenceSupport.kt:110-115`, `Context.kt:215-233`, **verified** by reading). At a sync position C# converts on the thread Kotlin produced the pointer on; at async, collection and `Any` positions the lazy unbox (decision 5) calls `getRefPointer()` on the converting thread. Agile classes **verified** on MTA and STA. Non-agile: **inferred**, rows below.

### 12. Experimental marker

Every generated C# member or type whose signature mentions a WinRT type carries `[global::System.Diagnostics.CodeAnalysis.Experimental("KNNUGETWINRT001", UrlFormat = "https://xxfast.github.io/kotlin-native-nuget/winrt.html")]`; a WinRT parameter marks its method or constructor (`AttributeUsage` has no `Parameter`, **verified** by reflection). The generated file opens with `#pragma warning disable KNNUGETWINRT001` inside the gated region (**verified**: the pragma'd file compiled, a second file got `error KNNUGETWINRT001`). The Kotlin DSL marker is ADR-246's.

### 13. Skip codes and `strictDependencyTypes`

New: `WINRT_UNNAMED_TYPE` (no `TYPE_NAME` in the table), `WINRT_UNSUPPORTED_SHAPE`, `WINRT_NON_BLITTABLE_STRUCT`, `WINRT_UNDECLARED_PROJECTION` (a non-`Windows.` namespace without a declared projection package, ADR-246). Each is its own code, one per limit, following `ForwardPlanSkipReason`'s convention (`forward/ForwardCallablePlanner.kt:62`; `BOUND_INTERFACE_POSITION` covers both nullable and collection). Under ADR-154's strict they stay warnings (`docs/adr/154-forward-dependency-type-admission.md:157-160`): none is an unmade admission decision.

### 14. Ownership contract (docs)

Each side owns its own references. `Clip.Dispose()` releases the Kotlin `Clip` (ADR-187); a `MediaPlayer` holding the source keeps it alive. The bridge never calls `IClosable.Close` (a `MediaSource` row asserts the source still plays after `Clip.Dispose()`); C# `MediaSource.Dispose()` closes the shared object for Kotlin too (**verified on `HttpBaseProtocolFilter` only**, `RO_E_CLOSED`).

### 15. Tests and leak rows (per slice in the memo)

- Fixture `test-winrt-library`: `mingwX64`, `linuxX64`, `macosArm64`; one member per position and kind; an `expect`/`actual` class with a Windows-only member.
- `WinRTIntegrationTests` (`net10.0-windows10.0.19041.0`) and a 3.0 twin (`net10.0-windows10.0.26100.1`, `WindowsSdkPackageVersion` `10.0.26100.88-preview`, `Microsoft.Windows.CsWinRT` `3.0.0-preview.261104.1`; without them `NETSDK1229` and `CS0246`, **verified**). Headline rows over a loopback HLS server with `Cache-Control: no-store`: manifest header; `seg0.ts` header after `MediaPlayer.Source` (**verified** deterministic, 6 of 6); identity both ways, STA then MTA; cancel with `SocketError.ConnectionReset` (**verified**); HTTPS self-signed a named skip citing kotlin-winrt#31.
- `WinRTLeakTests`, own process (`AGENTS.md:98`): (1) Kotlin-to-C# create path, absolute count over N reads; (2) C#-to-Kotlin owned transfer, the `host9` sequence; (3) the throwing sibling argument; (4) rooted RCW baseline; (5) `nuget_live_handles` after opens, disposes and cancels; (6) STA, including MTA-created read on STA, asserted after `Clip` is disposed and collected; (7) the CCW of a Kotlin-implemented interface.
- CI: debug link on the per-PR Windows leg at `-Xmx8g` for that leg (repo default `-Xmx3072M`, `gradle.properties:14-16`); NativeAOT rows against the debug DLL on the free runner; the release link (20 GB heap, 9m38s, **measured**; 8 GB thrashed) and its rows run by hand before each release, recorded in the release checklist.

## Consequences

- `kotlin-winrt` runtime classes, mapped classes, enums and blittable structs cross as their CsWinRT types, the same object for runtime classes, from one content file for both CsWinRT versions.
- `BoundInterface` gains a sealed `wire`; the funnel makes every wire spelling one exhaustive `when`. `BoundInterface` itself gains property get/set, nullable result, collection, `suspend`, `Flow` and `Result` positions, which ADR-088's bound interfaces also get.
- One new variant (`WinRTStruct`), four new skip codes.
- Interfaces and delegates are **not** blocked: their names come from the klib metadata name table (decision 1). The plugin gains a `kotlinx-metadata-klib` dependency for it.
- **Blocked upstream:** `win-arm64` on Kotlin/Native (no `mingw_arm64` target, **verified**); the HTTPS row on kotlin-winrt#31 (a raw-vtable attempt crashed without a `QueryInterface`, so it is inconclusive). #623 stays open until the HTTPS row runs.
- Not blocked, previously thought blocked: a Kotlin-implemented WinRT interface handed to C# (`createCCWForObject`, **verified**).
