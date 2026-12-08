# WinRT interop: a `kotlin-winrt` object Kotlin built reaches C# as the CsWinRT projected type (issue #623)

- ROADMAP: no line yet. Source is GitHub issue #623 as of 2026-12-08: "C# consumers should receive a `Windows.Media.Core.MediaSource` that Kotlin built".
- Researched: 2026-12-08, in two rounds.
  - Round 1 (about 30 of 60 minutes) measured two ways to *project* WinRT ourselves: route A, a direct-ABI generator, and route B, the CsWinRT projection over the reverse bridge.
  - The user then rejected building a projection at all.
  - Round 2 (about 30 of 60 minutes, plus the doc rewrite, plus round 2b spikes for the second Fable review) spiked `compose-fluent/kotlin-winrt` as the Kotlin side and the crossing on CsWinRT 2.x and 3.0.
  - Round 3 (about 60 of 90 minutes): the user ruled no deferrals, multi-RID superset as the main case, and an experimental marker; the coordinator added "ride the existing bridges". Spiked the superset package, stored into-Kotlin lifetime, structs as ABI bytes, mapped/interface/enum crossings, CsWinRT reflection, and the `[Experimental]` diagnostic.
  - Every spike ran in the session scratchpad (`scratchpad/winrt/` round 1; `scratchpad/winrt/kwinrt/` rounds 2 and 3; `scratchpad/winrt/superset/`, `scratchpad/winrt/experimental/` round 3), none in the repo or its Gradle build.
- Restatement:
  - **Kotlin side.** A KMP library's `mingwX64` code builds a real `MediaSource` through its author's WinRT projection (`kotlin-winrt`): `HttpBaseProtocolFilter`, `HttpClient` with a default header, `AdaptiveMediaSource.createFromUriAsync(...).await()`, `MediaSource.createFromAdaptiveMediaSource`.
  - **Forward.** The library publishes `actual class Clip internal constructor(val source: MediaSource, ...)` plus WinRT parameters, setters, structs, enums, delegates and `Uri`, and C# receives `clip.Source` as `global::Windows.Media.Core.MediaSource`, the same object. There is no wrapper, no `IntPtr` and no hand-written C#. The library also has Android, iOS, Linux and macOS targets; the package is a multi-RID superset.
  - **Direction.** Forward only (C# objects flow into Kotlin at forward parameter positions, which is still the forward bridge). Kotlin's consumption of WinRT is the author's dependency, not ours.
- Verdict: **fix**, crossing only. [ADR-245](../../adr/245-winrt-objects-at-forward-positions.md) (the crossing on `BoundInterface` with a sealed COM wire) and [ADR-246](../../adr/246-windows-superset-package.md) (the gated superset package) are Proposed, revised in round 4 after a NO-GO gate review. [ADR-244](../../adr/244-winrt-abi-from-kotlin-native.md), our own projection, is Rejected and kept as the record. Ten slices; none blocked on an open ROADMAP line. Blocked on third parties: win-arm64, the HTTPS row (interface and delegate names come from the klib metadata, round 5). #623 stays open until the HTTPS row runs.

## Findings

### Round 5 (2026-12-08): interface and delegate names from the klib metadata (verified)

Recommendation 1 of round 4, run. Order tried:

1. **KSP const value:** not available. The KSP API used has no constant-value accessor for a `KOTLIN_LIB` property, and `Resolver.getDeclarationsFromPackage` returned 0 declarations for klib packages (round 4). Not pursued further. Inferred, not exhaustively searched.
2. **Annotations:** none carries the name (round 4 probe listed every annotation on the type and its `Metadata` members: `WindowsRuntimeType` with the IID only, `WinRTProjectedInterface`, `WinRTSupportedOSPlatform`, `WinRTContractVersion`). Verified.
3. **Reading the klib's serialized metadata: works.** The published `windows-sdk_winRTProjection.klib` (in `~/.gradle/caches/modules-2/files-2.1/io.github.compose-fluent/winrt-projections-windows-sdk-mingwx64/10.0.19041.0/`) carries `default/linkdata/package_*/*.knm`. A scratch JVM program (`scratchpad/kmreader/`, Gradle 9.6.1, Kotlin 2.4.10, dependency `org.jetbrains.kotlinx:kotlinx-metadata-klib:0.0.6`; `org.jetbrains.kotlin:kotlin-metadata-klib:2.4.10` does not exist on Maven Central) read it with `KlibModuleMetadata.read(provider)` over the unzipped `linkdata` and printed each `TYPE_NAME`'s `KmProperty.compileTimeValue`:

```
windows/media/playback/IMediaPlaybackSource.Metadata.TYPE_NAME kind=DECLARATION value=StringValue("Windows.Media.Playback.IMediaPlaybackSource")
windows/storage/streams/IBuffer.Metadata.TYPE_NAME kind=DECLARATION value=StringValue("Windows.Storage.Streams.IBuffer")
windows/system/threading/TimerElapsedHandler.Metadata.TYPE_NAME kind=DECLARATION value=StringValue("Windows.System.Threading.TimerElapsedHandler")
TYPE_NAME properties with a compile-time value: 9550
```

4. Side artifacts: not needed. (The Gradle module metadata and POM were not read.)

Result: the Gradle plugin builds a `Kotlin FQN -> WinRT name` table from every resolved `kotlin-winrt` projection klib and hands it to KSP through an option file; interfaces and delegates are no longer blocked. The round 4 CCW-registry lookup is dropped. Risk: `kotlinx-metadata-klib` 0.0.6 is the last release; reading klib metadata from later Kotlin versions is inferred, and a failure is a loud build error. The #32 ask below stays useful: a `name` on `@WindowsRuntimeType` would let KSP read it directly and retire the reader.

### Round 4 (2026-12-08, gate review NO-GO on ADR-245, conditional GO on ADR-246)

Spikes in `scratchpad/winrt/kwinrt/lib/src/mingwX64Main/kotlin/Spike4.kt`, host `host9`, KSP probe `kspprobe/`. Both CsWinRT versions printed the same unless noted.

**Owned transfer into Kotlin (verified, `host9`).**

```
untyped: ComWrappersSupport.createRcwForOwnedComObject(p) on a C#-created MediaSource
  [owned] baseline count=3 (2.x) / 2 (3.0)
  [owned] kotlin adopted kind=0 count=4 / 3          kind=0: generic wrapper; first call into the projection (see host10: a registration-order artefact)
  [owned] after C# dropped + GC count=2 use=-1       refcount right, object unusable as MediaSource
  [owned] after kotlin dropped + GC count=1
typed: MediaSource.wrap(acquireBorrowedInspectableReference(p)!!); WinRTPlatformApi.releaseRaw(p)
  [owned] kotlin adopted kind=1 count=4 / 3
  [owned] after C# dropped + GC count=2 use=0        isOpen readable after C# let go
  [owned] after kotlin dropped + GC count=1 (expect 1)
mapped Uri, Kotlin-made, read in C# (System.Uri), given back owned:
  [owned-cache] kotlin adopted kind=2                a NEW Windows.Foundation.Uri, not Kotlin's original (no identity for mapped types)
  [owned-cache] after kotlin dropped + GC count=1
```

`WinRTPlatformApi` is a public `expect object` with `releaseRaw(RawAddress)` (`NativePlatformSeams.kt:356-363`).

**Kotlin-implemented WinRT interface to C# (verified).** `class KBuf : IBuffer { capacity = 32u; length = 5u }`, `ComWrappersSupport.createCCWForObject(KBuf(), IBuffer.Metadata.IID).getRefPointer()` (public, `ComWrappersSupport.kt:986`):

```
[ccw] C# got WinRT.IInspectable Capacity=32 Length=5                     (2.x)
[ccw] C# got WindowsRuntime.WindowsRuntimeInspectable Capacity=32 Length=5   (3.0)
[ccw] dropped both sides, no crash
```

No refcount measured. Not third-party blocked.

**Stored delegate (verified).** C# `GCHandle.Alloc(Action)` + static `[UnmanagedCallersOnly]` thunk; Kotlin `TimerElapsedHandler { fn(ctx) }` passed to `ThreadPoolTimer.createTimer(handler, 300.ms)`, nothing kept in Kotlin; C# dropped its references, both GCs ran: `[delegate stored] ticks ... = 1`.

**What KSP reads for interfaces and delegates (verified, `kspprobe`).**

```
iface -> qn=windows.media.playback.IMediaPlaybackSource pkg=windows.media.playback simple=IMediaPlaybackSource kind=INTERFACE typeParams=[]
  ann WindowsRuntimeType args=[guidSignature={ef9dc2bc-9317-4696-b051-2bad643177b5}]
  ann WinRTProjectedInterface / WinRTSupportedOSPlatform(value=Windows10.0.10240.0) / WinRTContractVersion(contract=Windows.Foundation.UniversalApiContract, version=65536)
  companion Metadata.TYPE_NAME mods=[PUBLIC, FINAL, CONST] type=String      (no value exposed)
del -> qn=windows.system.threading.TimerElapsedHandler ... kind=INTERFACE
  ann WindowsRuntimeType args=[guidSignature=delegate({faaea667-fbeb-49cb-adb2-71184c556e43})]
  companion Metadata.TYPE_NAME [PUBLIC, FINAL, CONST]; DESCRIPTOR/TYPE_HANDLE INTERNAL; RCW_FACTORY PRIVATE
gen -> qn=windows.foundation.collections.IObservableVector ... typeParams=[T0]
  ann WindowsRuntimeType args=[guidSignature={5917eb53-50b4-4a0d-b309-65862b3f1dbc}]
Resolver.getDeclarationsFromPackage("windows.media.playback" | "windows.system.threading" | "windows.foundation.collections") -> decls=0
```

The simple name keeps its casing, the package is lowercased, and no sibling lookup works. `TYPE_NAME`'s value was **not asked for** (the probe line that would have tried was removed after an opt-in compile error); that KSP cannot read it is **inferred** from the API used having no constant-value accessor.

**The internal CCW registry names interfaces (verified, `kspprobe` `ccwProbe`; superseded by round 5, not used).**

```
PROBE ccw object found=true vis=INTERNAL
PROBE ccw fns=94 sample=[register_Windows_Media_Playback_IMediaPlaybackSource, register_Windows_Storage_Streams_IBuffer]
```

KSP resolves `internal object io.github.composefluent.winrt.projections.support.WinRTProjectedInterfaceCcwFactories_windows_sdk_dll` from the klib; its 94 `register_<Cased_Name>` functions name the interfaces that have a CCW factory. No delegates. It is an upstream internal.

**Untyped adoption after registration, and the Kotlin-created typed round trip (verified, `host10`).**

```
== 2.x == (3.0 identical except baselines one lower)
  [untyped-registered] baseline count=3
  [untyped-registered] kind=1 (1 = MediaSource) count=4      MediaSource.Metadata.TYPE_HANDLE touched first
  [untyped-registered] after C# drop count=2 use=0
  [untyped-registered] after kotlin drop count=1
  [typed-roundtrip] baseline count=4
  [typed-roundtrip] sameAsKotlinOriginal=1 count=4            typed wrap + releaseRaw on a Kotlin-made MediaSource
  [typed-roundtrip] after C# drop count=2
  [typed-roundtrip] after kotlin drop count=1 (expect 1)
```

The round-4 `kind=0` from `createRcwForOwnedComObject` was a registration-order artefact: it was the first call into the projection. With the companion initialised it returns the projected class.

**Ask for kotlin-winrt#32 (to post):**

> Could `@WindowsRuntimeType` carry the WinRT type name for interfaces and delegates too, e.g. `@WindowsRuntimeType(guidSignature = "{ef9dc2bc-...}", name = "Windows.Media.Playback.IMediaPlaybackSource")`, or a separate `@WinRTTypeName(...)`? Runtime classes, enums and structs already have it inside the signature (`rc(Name;...)`). A KSP processor reading a dependency klib sees the Kotlin package lowercased and cannot read `Metadata.TYPE_NAME`'s `const` value, so it cannot recover the namespace casing that a C# consumer needs to name the CsWinRT type.

**Reading checks (verified).** `forward/ForwardPropertyPlanner.kt:1878-1886` (bound property out is an `error`, receiver only), `tier1/Tier1BoundInterfacePositionTest.kt:87` (property skip test), `forward/ForwardLegacyRouteCollections.kt:2767, 2808` (refused arm lists), `forward/ForwardCirPlanProjection.kt:1680-1698` (receiver-owned fresh transfer, no cleanup), `cir/CirTranslator.kt:1348`, `NugetProcessor.kt:4068` (manifest-driven registries), `exports/RetainHandleExports.kt:73-87` (unbox export shape), `forward/ForwardKotlinPlanEmitter.kt:2341, 2592`, `forward/ForwardCallablePlanner.kt:6654-6692` (`ByteArray` nesting), `nuget-plugin/.../PackNugetTask.kt:174-177`, `ForwardPackageContract.kt:11, 126-132, 168-175`, `NugetCompileInteropTask.kt:157-163` (`strictCompileCheck`), `AGENTS.md:46`.

### Round 3 (2026-12-08, user decisions: no deferrals, multi-RID superset, experimental marker)

> **Corrected in round 4.** The spike outputs stand. Round 3's "repo reuse survey" overstated `BoundInterface`'s positions (property, nullable result, collection, `suspend`, `Flow` and `Result` are not supported today), used a borrowed-for-the-call wire into Kotlin (now an owned transfer Kotlin releases), and called the Kotlin-implemented interface third-party blocked (it is not). See round 4 and ADR-245.

All in the session scratchpad (`scratchpad/winrt/kwinrt/lib/src/mingwX64Main/kotlin/Spike2.kt`, `Spike3.kt`; hosts `host4` to `host7`; `scratchpad/winrt/superset/`; `scratchpad/winrt/experimental/`). Debug `kwinrt.dll` relinked with gradle 9.6.1 against the same pinned artifacts. Hosts run `net10.0-windows10.0.26100.0` (CsWinRT 2.x) and `net10.0-windows10.0.26100.1` (CsWinRT 3.0 preview pins).

**Superset package (verified, `superset/c-OneFolder`, `c-TwoFolders`, `c-Dep`).** Consumer TFMs `net10.0`, `net10.0-windows`, `...17763.0`, `...19041.0`, `...26100.1`, consumer `AllowUnsafeBlocks=false`:

```
OneFolder (one contentFiles/cs/net10.0/OneFile.cs, WinRT members under #if WINDOWS10_0_19041_0_OR_GREATER, nested #if CSWINRT3_0, one unsafe member; build/net10.0/OneFolder.targets sets AllowUnsafeBlocks):
  net10.0 / net10.0-windows / ...17763.0 -> Common only
  ...19041.0 -> Common + "Windows.Media.Core.MediaSource cswinrt=2.x"
  ...26100.1 -> Common + "cswinrt=3.0"
TwoFolders (net10.0 and net10.0-windows10.0.19041.0 content folders):
  net10.0 / -windows / 17763 -> common-from-net10.0-folder
  19041.0 and 26100.1 -> ONLY SupersetProbeWin (common lost: NuGet picks the nearest folder only)
DepFolder (OneFolder plus dependency groups: net10.0 empty, net10.0-windows10.0.19041.0 -> Newtonsoft.Json 13.0.3), read from obj/project.assets.json:
  net10.0:                     deps=               content=contentFiles/cs/net10.0/OneFile.cs newtonsoft=False
  net10.0-windows:             deps=               content=...OneFile.cs newtonsoft=False
  net10.0-windows10.0.17763.0: deps=               content=...OneFile.cs newtonsoft=False
  net10.0-windows10.0.19041.0: deps=Newtonsoft.Json content=...OneFile.cs newtonsoft=True
  net10.0-windows10.0.26100.1: deps=Newtonsoft.Json content=...OneFile.cs newtonsoft=True
```

So: one `net10.0` content folder with `#if` gates serves every consumer; the package's `build/net10.0/<id>.targets` turns `unsafe` on for a `-windows` consumer (closes the round 2b inferred claim); dependency groups are chosen independently of `contentFiles`, so a `-windows` group can carry a projection dependency (Windows App SDK) without splitting the content.

**Into Kotlin, stored (verified, `host7` + `Spike3.kt` `ks3_store`/`ks3_use`/`ks3_drop`).** C# passes an owned `ToAbi` pointer and releases it in a `finally`; Kotlin does `MediaSource.wrap(acquireBorrowedInspectableReference(RawAddress(p))!!)` and stores it. Probe reference held throughout:

```
== 2.x ==
  probe+C# baseline count=3
  after kotlin stored (C# still holds RCW) count=4 store=1
  after C# dropped RCW + GC count=2 (probe 1 + kotlin's own ref expected 2)
  kotlin uses stored after C# let go: isOpen=0 count=2
  after kotlin dropped + GC count=1 (expect 1: probe only)
== 3.0 ==
  probe+C# baseline count=2
  after kotlin stored (C# still holds RCW) count=3 store=1
  after C# dropped RCW + GC count=2
  kotlin uses stored after C# let go: isOpen=0 count=2
  after kotlin dropped + GC count=1
```

`wrap` over the borrowed reference takes Kotlin's own reference (+1), the object survives C# letting go, and Kotlin's GC releases it. The wire into Kotlin is borrowed for the call; Kotlin owns its own.

**Into Kotlin, identity (verified, `host4`).** A pointer from a C# RCW of an object Kotlin built comes back as Kotlin's original instance (`ks2_take ... sameAsKotlinOriginal=1`, both versions); a C#-created object wraps fine (`sameAsKept=0`).

**Mapped class, interface, enum (verified, `host4`).**

```
[uri] object path -> System.Uri value=http://example.com/a?b=1 ; ABI.System.Uri.FromAbi -> System.Uri     (2.x; 3.0 object path also System.Uri)
[iface] object path -> Windows.Media.Core.MediaSource isIMediaPlaybackSource=True sameAsMs=True ; MarshalInterface<IMediaPlaybackSource>.FromAbi -> MediaSource sameAsMs=True
[enum] Untrusted   (Kotlin ChainValidationResult.Untrusted.abiValue read as the C# enum, both versions)
```

**Structs as ABI bytes (verified, `host6` + `Spike3.kt`).** Kotlin `X.Metadata.write(value, RawAddress(dst))` into a C# `&local`, and `X.Metadata.read(RawAddress(src))` from one:

```
2.x and 3.0 identical:
[point] kotlinSize=8 csSize=8 X=1.5 Y=2.5          (Windows.Foundation.Point is CsWinRT-mapped, lives in WinRT.Runtime)
[size] kotlinSize=8 csSize=8 W=640 H=480
[range] kotlinSize=16 csSize=16 start=1500ms end=2750ms   (MediaTimeRange, TimeSpan fields <- kotlin Duration)
[size in] kotlin saw 19201080 (expect 19201080)
[range in] kotlin saw 400000250 (expect 400000250)
```

Size of the struct set (verified, `grep` over the `winrt-projections-windows-sdk:10.0.19041.0` sources): 52 distinct `struct(` signatures; exactly one carries a `string` field (`Windows.Storage.Search.SortEntry;string;b1`); none carries `DateTime`, `HResult` or `EventRegistrationToken`.

**CsWinRT shapes (verified, reflection in `host5`, 2.x).**

- `Windows.Graphics.SizeInt32`: value type, `ctor(Int32 _Width, Int32 _Height)`, fields `Width`, `Height`.
- `Windows.Foundation.Point`: in `WinRT.Runtime`, `ctor(Single, Single)` and `ctor(Double, Double)`, public fields `_x`, `_y` (Single), properties `X`, `Y` (Double). A mapped struct: component names differ from the WinRT field names, the bytes do not.
- `Windows.Media.MediaTimeRange`: `ctor(TimeSpan _Start, TimeSpan _End)`, fields `Start`, `End`.
- Delegates: `Windows.ApplicationModel.DataTransfer.DataProviderHandler` is a normal .NET delegate; public `ABI.Windows.ApplicationModel.DataTransfer.DataProviderHandler` has `FromAbi(IntPtr)`, `FromManaged(T)`, `DisposeAbi`; `WinRT.MarshalDelegate.FromAbi<T>(IntPtr)` is public.

**kotlin-winrt shapes (verified by reading the 0.1.0 projection and runtime sources).**

- Struct: `public class SizeInt32(public val width: Int, public val height: Int)` with `companion object Metadata : NativeStructAdapter<SizeInt32>`; `NativeStructAdapter` is public with `layout: NativeStructLayout` (`sizeBytes`, `alignmentBytes`), `read(RawAddress)`, `write(value, RawAddress)` (`NativeStructInterop.kt:93-146`).
- Delegate: `public fun interface DataProviderHandler : WinRTProjectedDelegate { operator fun invoke(request: DataProviderRequest) }`; `createWinRTDelegateHandle()` is public but `WinRTDelegateHandle` has an `internal constructor`, and `Metadata.fromAbi(RawAddress)` and `DESCRIPTOR` are `internal` (`windows_applicationmodel_datatransfer.kt:2632-2680`). So a COM delegate pointer cannot be turned into a Kotlin delegate through public API today.
- Exceptions: `open class WinRTRuntimeException(message, val hResult: HResult?, cause, val restrictedErrorInfo)` plus `WinRTIllegalArgumentException`, `WinRTObjectDisposedException` and others (`WinRTRuntimeException.kt:3-53`).

**Raw ABI workaround for the HTTPS bug (inconclusive).** `ks2_raw_add` called vtable slot 13 (`Append`) on the pointer from the list's `nativeObject.getRefPointer()` and died with `Fatal error 0xC0000005` (exit 139, verified). The spike did **not** `QueryInterface` for the `IVector<ChainValidationResult>` IID first, so the pointer was probably not an `IVector` and slot 13 was not `Append`. Route A's raw `Append` on a real `IVector` pointer worked (ADR-244). So a workaround may exist for the library author; it is the author's Kotlin code, not our bridge, and the HTTPS row stays tied to kotlin-winrt #31.

**win-arm64 (verified).** `grep -c mingw_arm64` over `~/.konan/kotlin-native-prebuilt-windows-x86_64-{2.4.10,2.4.20}/konan/konan.properties` gives `0` for both. Kotlin/Native has no Windows arm64 target.

**C# `[Experimental]` (verified, `scratchpad/winrt/experimental`).** `[System.Diagnostics.CodeAnalysis.Experimental("KNNUGETWINRT001", UrlFormat = ...)]` on a property, used in the same compilation, gives `error KNNUGETWINRT001: 'Lib.Clip.Source' is for evaluation purposes only and is subject to change or removal in future updates. Suppress this diagnostic to proceed.`

**`[Experimental]` targets and `#pragma` (verified, `scratchpad/winrt/experimental2`).** `AttributeUsage: Assembly, Module, Class, Struct, Enum, Constructor, Method, Property, Field, Event, Interface, Delegate` (no `Parameter`). A file opening with `#pragma warning disable KNNUGETWINRT001` used an `[Experimental("KNNUGETWINRT001")]` class and ran (`1`); a second file `Use.cs` in the same project got `error KNNUGETWINRT001: 'Lib.Clip' is for evaluation purposes only ...`.

**Uri and interface into Kotlin (verified, `host8` + `Spike3.kt` `ks3_uri_in`, `ks3_buf_in`).** Both versions printed the same:

```
[uri in] store=1
[uri in] after C# released + GC: kotlin host/absoluteUri ok=1          (C# Lend(new System.Uri("https://example.com/p.png")) -> Kotlin Uri.wrap(borrowed))
[iface in] store=1 count=4
[iface in] after C# dropped + GC: count=2 kotlin IBuffer.capacity=16   (C# Lend(new Buffer(16)) -> Kotlin IBuffer.Metadata.wrap(acquireInterfaceReference(borrowed, IBuffer.Metadata.IID)))
[iface in] after kotlin dropped + GC: count=1 (expect 1)
```

Interface `Metadata.wrap` takes an `IUnknownReference`, not the `InspectableReference` that `acquireBorrowedInspectableReference` returns (a compile error on the first attempt, `Argument type mismatch`), so the in path is `acquireInterfaceReference(borrowed, IID)` (public, a `QueryInterface`, `ComObjectReference.kt:202-203`). `acquireBorrowedInterfaceReference(pointer, iid)` is also public (`WinRTProjectionInterop.kt:127-136`) but does not `QueryInterface`. The projection registers per-interface CCW factories (`WinRTProjectedInterfaceCcwFactories_windows_sdk_dll.register_Windows_Storage_Streams_IBuffer()`), but no public call returning a CCW pointer for a plain Kotlin object was found.

**Per-type bound helpers come from the reverse generator (verified by reading).** `nuget<Name>HandleOut` and its value twin are emitted by `nuget-plugin/.../NugetGenerateBindingsTask.kt:6901-6903` from `bound-types.json`; the forward emitter only spells them (`ForwardKotlinPlanEmitter.kt:2180-2185`). A `kotlin-winrt` type has no reverse stub, so the COM wire needs a forward-side emitter of those helpers.

**Index-derived C# names (verified by reading).** `cir/CirMarshalRenderer.kt:216-245` names the bound boxers' private externs `Native_bound_box_$index`/`Native_bound_unbox_$index` (the `EntryPoint` is name-derived). A superset with Windows-only boxers would renumber the common ones; ADR-246 slice 1 renames them.

**Release link (verified, round 2).** Release link of the whole SDK projection: 9m38s at `-Xmx20g` (`librel/rel.log`), GC-thrashing failure at 8g; debug about 3 min at 8g.

**Repo reuse survey (verified by reading, `nuget-processor/src/main/kotlin/io/github/xxfast/kotlin/native/nuget/processor/`).**

- `BridgeType.BoundInterface(qualifiedName, csharpType, implementable)` (`forward/ForwardMarshallingModel.kt:218-241`): the pipeline does not own the C# spelling; wire is a C# `GCHandle` `IntPtr`.
- 34 `is BridgeType.BoundInterface ->` branch sites. Their wire spellings go through a small set:
  - Kotlin: `valueHelper()` and `handleOutExpression()` (`forward/ForwardKotlinPlanEmitter.kt:2180-2185`), 11 call sites in 4 files.
  - C#: `NugetMarshal.GiveGcHandle` / `TakeGcHandle<T>` (`cir/CirMarshalRenderer.kt:270-278`, used at `forward/ForwardCirCallbackProjection.kt:189, 281, 462`), inline `GCHandle.ToIntPtr(GCHandle.Alloc(...))` at `cir/CirCollectionParameters.kt:578` and `forward/ForwardCirPropertyProjection.kt:862`, `boundInterfaceReturnStatements` (`forward/ForwardCirPlanProjection.kt:2757-2761`), the ADR-171 bound boxers (`cir/CirMarshalRenderer.kt:237, 358`).
  - Conversions `GC_HANDLE_TO_BOUND_VALUE`/`BOUND_VALUE_TO_GC_HANDLE` (`forward/ForwardMarshallingModel.kt:802-805, 1581-1583, 1695-1696`; `forward/ForwardCallablePlanner.kt:4360, 4691, 5178`; `forward/ForwardPropertyPlanner.kt:1883`).
- Existing `BoundInterface` gaps: `BOUND_INTERFACE_POSITION` (`forward/ForwardCallablePlanner.kt:294`) at a nullable (`:6661`) and a collection element (`:6725`, "collections of bound interfaces are deferred").
- `ForwardPlanSkipReason` has 49 codes (`forward/ForwardCallablePlanner.kt:62`); the convention is one code per mechanism limit, not per position (`BOUND_INTERFACE_POSITION` covers both nullable and collection).
- `KONAN_TO_RID` (`nuget-plugin/.../NugetPlugin.kt:22-28`) maps only `mingw_x64`, `macos_arm64`, `macos_x64`, `linux_x64`, `linux_arm64`; a target outside it is skipped (`:182`). iOS and Android targets never reach packing.
- `validateForwardPackageContracts` (`ForwardPackageContract.kt:40-94`): first producer is the baseline; every other must match its ABI list and `Interop.cs` tokens exactly.
- Lambda routes: per-call `(T) -> R` parameter (features row 133), stored callback pair (row 134), lambda property whose `var` takes any C# delegate with a Kotlin-owned lifetime (row 131), returned lambda (ADR-239, row 132).

### Round 2: `kotlin-winrt` as the Kotlin side (kwinrt spike)

> **Superseded in part by round 3.** The spike outputs below stand. The design conclusions drawn from them in rounds 2 and 2b (v1 refusals of parameters, setters, other kinds and positions; `-windows` TFM required; "only `mingwX64`" error; `.1` refused; a new `WinRTRuntimeClass` variant) no longer hold: see ADR-245 and ADR-246.

Setup:

- `scratchpad/winrt/kwinrt/lib`: a scratch KMP project, Kotlin 2.4.10, Gradle 9.6.1, JDK 25.
  - `implementation("io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0")`
  - `implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")`
  - `mingwX64 { binaries { sharedLib { baseName = "kwinrt" } } }`
- **The hosts:**
  - `host/` is a `net10.0-windows10.0.19041.0` console host.
  - `host3/` multi-targets `net10.0-windows10.0.26100.0;net10.0-windows10.0.26100.1` from one `Program.cs`.
  - `kspprobe/` is a throwaway KSP processor.
  - `pkgprobe/` is a hand-built contentFiles package.
  - `tfmkey/` is a restore probe.

**Q1. It builds from prebuilt klibs (verified).**

- **What Gradle used.** Gradle resolved the projection and `winrt-runtime-mingwx64:0.1.0` from Maven Central, with no generator and no IR plugin.
- **The klibs.** The klib manifests (`unzip -p <klib> '*/manifest'`) show:
  - `native_targets=mingw_x64` on all of them;
  - `linkerOpts=-lruntimeobject` on `winrt-runtime-cinterop-winrtString` only;
  - dependencies on `winrt-authoring`, atomicfu, `kotlinx-coroutines-core` and `kotlinx-io`.
- **`libruntimeobject.a`.** It resolved from `~/.konan/dependencies/msys2-mingw-w64-x86_64-2/x86_64-w64-mingw32/lib/libruntimeobject.a` (`find ~/.konan -name libruntimeobject.a`), Kotlin/Native's own bundle.
- **License.** The POM declares MIT, although GitHub detects none.
- **Link cost, whole projection linked:**

| link | `org.gradle.jvmargs` | time | `kwinrt.dll` |
|---|---|---|---|
| `linkDebugSharedMingwX64` | `-Xmx8g` | about 3 min | 224,660,992 bytes |
| `linkReleaseSharedMingwX64` | `-Xmx8g` | failed: "JVM garbage collector is thrashing" | |
| `linkReleaseSharedMingwX64` | `-Xmx20g` | `real 9m38.026s`, `exit=0` | 92,335,616 bytes |

**Q2. The #623 calls (verified, except HTTPS).** `Spike.kt` (`open()` builds the filter, the client with `X-Session: secret-123`, awaits `createFromUriAsync`, checks `Success`, returns `Clip(MediaSource.createFromAdaptiveMediaSource(...))`). Host output, CsWinRT 3.0 TFM:

```
[kotlin] add(Untrusted) failed: WinRT call failed: The parameter is incorrect.
[kotlin] status=Success
[kotlin] cancelled: JobCancellationException
[cancel] result=1 (1 = CancellationException)
  server: GET /live.m3u8 HTTP/1.1 | X-Session: secret-123
  server:  | (no X-Session)
  server: server: IOException Unable to write data to the transport connection: An established connection was aborted by the software in your host machine..
  server: GET /live.m3u8 HTTP/1.1 | X-Session: secret-123
  server: server: IOException Unable to read data from the transport connection: An existing connection was forcibly closed by the remote host..
```

- **Header (superseded by round 2b, which proved the segment request deterministically with `Cache-Control: no-store`).** The header reached the **manifest request only**. No segment request appears; nothing set `MediaPlayer.Source` long enough to fetch one. Round 1's hand-written ABI spike did log `GET /seg0.ts HTTP/1.1 | X-Session: secret-123` after `MediaPlayer.Source` was set, but that was not through `kotlin-winrt`.
- **Two log lines unexplained in round 2** (round 2b showed the WinRT HTTP cache answers repeat opens without `no-store`). A connection that sent zero bytes (`| (no X-Session)`), and an aborted write on the success listener. Only one manifest GET is logged for the two opens that shared that listener; a reused or cached connection is the guess (**inferred**).
- **Cancellation.** The second `GET` is the hanging listener. Kotlin `job.cancel()` produced `JobCancellationException`, and the server's read failed with "forcibly closed by the remote host": the WinRT operation was cancelled and dropped its connection. `kotlin-winrt`'s `await` registers `invokeOnCancellation { cancelAsyncInfo }` (`WinRTAsyncReferences.kt:462-480, 719` in the runtime sources jar, **verified** by reading).
- **Upstream bug (verified).** `filter.ignorableServerCertificateErrors.add(ChainValidationResult(v))` fails with `E_INVALIDARG`, "Provided value is not an ignorable ChainValidationResult value. (0x80070057)", for every ignorable value 1, 3, 4 and 7.
  - On the same filter, crossed to C# (`ks_filter_ptr`), `f.IgnorableServerCertificateErrors.Add(ChainValidationResult.Untrusted)` succeeds and `Count` is 1.
  - The self-signed HTTPS path is blocked in Kotlin. The crossing is not.
  - Guessed cause (**inferred**): the enum `value class` is boxed (as `IReference<T>` or an `IInspectable`) instead of passed as a raw `i4`.
  - Side note: an uncaught Kotlin exception inside the spike's `@CName` `runBlocking` export killed the host process. That was the spike's export, not generated code.

**Q3. Generated type shape (verified).**

- **The class and its annotation.** `klib dump-metadata` and the sources jar show:

  ```kotlin
  @WindowsRuntimeType(guidSignature = "rc(Windows.Media.Core.MediaSource;{2eb61048-655f-4c37-b813-b4e45dfa0abe})")
  public class MediaSource internal constructor(...) : WinRTObjectBase<IInspectableReference>(castOwnedInspectableReference(_inner, Metadata.DEFAULT_INTERFACE_IID), ...), IMediaSource2, ..., AutoCloseable
  ```

  `WindowsRuntimeType` is `@Retention(RUNTIME) @Target(CLASS) annotation class WindowsRuntimeType(val guidSignature: String = "")` in `io.github.composefluent.winrt.runtime` (`WinRTProjectionAnnotations.kt:28-32`).
- **Signature counts** in the projection: 2,927 `rc(`, 1,278 `enum(`, 121 `struct(`, 57 `delegate(`.
- **Pointer API:**
  - `interface IWinRTObject { val nativeObject: ComObjectReference }`
  - `ComObjectReference.pointer: RawComPtr` is borrowed.
  - `getRefPointer(): RawComPtr` is `AddRef`'d.
  - `@JvmInline value class RawComPtr(val value: Long)`.
  - Both point at the default interface.
- **Ownership.** The Kotlin object holds one reference and releases it when Kotlin collects it (the count fell to the probe alone after Kotlin GC).

**KSP reads the rule from the klib (verified).** `kspprobe/` (KSP 2.3.10, the repo's version) logs each property type of `class Clip(val source: MediaSource, val uri: Uri, val op: IAsyncAction, val cvr: ChainValidationResult)`. Output of `:app:kspKotlinMingwX64`:

```
w: [ksp] PROBE prop Clip.source -> windows.media.core.MediaSource origin=KOTLIN_LIB kind=CLASS mods=[FINAL, PUBLIC]
w: [ksp] PROBE   ann io.github.composefluent.winrt.runtime.WindowsRuntimeType args=[guidSignature=rc(Windows.Media.Core.MediaSource;{2eb61048-655f-4c37-b813-b4e45dfa0abe})]
w: [ksp] PROBE   supers=[io.github.composefluent.winrt.runtime.WinRTObjectBase, windows.media.core.IMediaSource2, ..., io.github.composefluent.winrt.runtime.IWinRTObject, kotlin.Any]
w: [ksp] PROBE prop Clip.uri -> windows.foundation.Uri origin=KOTLIN_LIB kind=CLASS mods=[FINAL, PUBLIC]
w: [ksp] PROBE   ann io.github.composefluent.winrt.runtime.WindowsRuntimeType args=[guidSignature=rc(Windows.Foundation.Uri;{9e365e57-48b2-4160-956f-c7385120bbfc})]
w: [ksp] PROBE prop Clip.op -> windows.foundation.IAsyncAction origin=KOTLIN_LIB kind=INTERFACE mods=[ABSTRACT, PUBLIC]
w: [ksp] PROBE   ann io.github.composefluent.winrt.runtime.WindowsRuntimeType args=[guidSignature={5a648006-843a-4da9-865b-9d26e5dfad7b}]
w: [ksp] PROBE   ann io.github.composefluent.winrt.runtime.WinRTProjectedInterface args=[]
w: [ksp] PROBE prop Clip.cvr -> windows.security.cryptography.certificates.ChainValidationResult origin=KOTLIN_LIB kind=CLASS mods=[FINAL, PUBLIC, INLINE]
w: [ksp] PROBE   ann io.github.composefluent.winrt.runtime.WindowsRuntimeType args=[guidSignature=enum(Windows.Security.Cryptography.Certificates.ChainValidationResult;i4)]
```

**The name half of the rule breaks for mapped types (verified).** `static System.Type T = typeof(Windows.Foundation.Uri);` in `host3` fails with `error CS0234: The type or namespace name 'Uri' does not exist in the namespace 'Windows.Foundation'` on both TFMs. CsWinRT maps it to `System.Uri`. Other mapped runtime classes come from [the CsWinRT mapping table](https://learn.microsoft.com/en-us/windows/apps/develop/platform/csharp-winrt/net-mappings-of-winrt-types): WinUI's `NotifyCollectionChangedEventArgs`, `PropertyChangedEventArgs` and `DataErrorsChangedEventArgs`. That these are the only ones is **inferred**; the rest of the table is interfaces, structs and delegates.

**Q4. The crossing (verified on `MediaSource`, both CsWinRT versions, debug and release DLL).** Output, `host3`, `-f net10.0-windows10.0.26100.0` (2.x) then `.1` (3.0); the `[owned]` run adds one probe reference first:

```
== CsWinRT 2.x ==
[borrowed] kotlin-held count=1
[borrowed] FromAbi -> Windows.Media.Core.MediaSource sameOnSecond=True count=3
[borrowed] player.Source same=True
[borrowed] after C# drop + GC: count=1 (kotlin still holds)
[owned] count after kotlin AddRef=2
[owned] FromAbi -> Windows.Media.Core.MediaSource sameOnSecond=True count=4
[owned] after C# drop + Kotlin GC, probe-only count=1 (1 = only our probe ref left)
== CsWinRT 3.0 ==
[borrowed] kotlin-held count=1
[borrowed] FromAbi -> Windows.Media.Core.MediaSource sameOnSecond=True count=2
[borrowed] player.Source same=True
[borrowed] after C# drop + GC: count=1 (kotlin still holds)
[owned] count after kotlin AddRef=2
[owned] FromAbi -> Windows.Media.Core.MediaSource sameOnSecond=True count=3
[owned] after C# drop + Kotlin GC, probe-only count=1 (1 = only our probe ref left)
```

- **Labels and conversion calls.** The `FromAbi` label in the 3.0 lines is the spike's print string; the call there is `WindowsRuntimeMarshal.ConvertToManaged`. The 2.x call is the generic `WinRT.MarshalInspectable<object>.FromAbi(p)` cast to `T`, not `MediaSource.FromAbi`.
- **Release DLL.** The same `.1` run against the 92 MB release DLL printed identical lines.
- **Owned transfer** (Kotlin `getRefPointer()`, C# convert then `Marshal.Release` in `finally`) is safe for a property and for a freshly returned object.
- **Borrowed transfer** is safe only while the Kotlin owner outlives the conversion.

**Q5. CsWinRT 3.0 (verified).**

- **Defaults fail.** `net10.0-windows10.0.26100.1` with SDK 10.0.301 defaults fails: `warning NETSDK1229` ("The current project is targeting the Windows SDK version ''") and `error CS0246: The type or namespace name 'Windows' could not be found`.
  - The SDK maps `10.0.26100.1` to `WindowsSdkPackageVersion="10.0.26100.57"` (`Microsoft.NETCoreSdk.BundledVersions.props:812`).
  - That package's `data/FrameworkList.xml` has only the `Windows` and `Xaml` profiles. The SDK asks for the `Microsoft.Windows.SDK.NET.Ref.CsWinRT3.Windows` framework reference (`obj/project.assets.json`).
- **The preview projection is not enough.** `<WindowsSdkPackageVersion>10.0.26100.88-preview</WindowsSdkPackageVersion>` has `CsWinRT3.Windows` and `CsWinRT3.Xaml` profiles and `lib/cswinrt3/`. Compilation succeeds, then `cswinrtgen` fails: "Tools directory 'tools' is invalid or does not exist", `MSB6011`. `WinRT.Runtime.dll` 3.0 is not in that pack.
- **Two pins build and run.** Adding `<PackageReference Include="Microsoft.Windows.CsWinRT" Version="3.0.0-preview.261104.1" />` makes it work. Loaded assemblies: `Microsoft.Windows.SDK.NET 10.0.26100.86`, `WinRT.Sdk.Projection`, `WinRT.Runtime 3.0.0.0`.
- **The marshal API.** `WindowsRuntime.InteropServices.WindowsRuntimeMarshal, WinRT.Runtime, Version=3.0.0.0` public statics:
  - `GetIid[T]()`
  - `NativeReferenceEquals(Object, Object)`
  - `IsReferenceToManagedObject(Void*)`
  - `TryGetManagedObject(Void*, Object&)`
  - `TryGetNativeObject(Object, Void*&)`
  - `ConvertToUnmanaged(Object)` and `ConvertToUnmanaged(Object, Guid&)`
  - `ConvertToManaged(Void*)`, which returns `Object`
  - `Free(Void*)`
  - `MediaSource.FromAbi` is absent (`FromAbi present: False`).
- **The symbol.** `CSWINRT3_0` is defined under `.1` (`CSWINRT3_0 defined`) and comes from `Microsoft.NET.Sdk.BeforeCommon.targets:228-230`, conditioned on `_TargetPlatformVersionUsesCsWinRT3`. That property is true when the platform version's revision is 1 (`Microsoft.NET.TargetFrameworkInference.targets:76-77`).
- **One shipped source file serves both.**
  - `pkgprobe/` packs `contentFiles/cs/net10.0-windows10.0.19041.0/Probe.cs` (a `Wrap<T>` and a `Mode` under `#if CSWINRT3_0`), `lib/net10.0-windows10.0.19041.0/_._`, and a nuspec `contentFiles` entry with `buildAction="Compile"`.
  - A consumer targeting both `26100.0` and `26100.1` restores it and prints `mode=2.x` and `mode=3.0`.
  - The plugin's package ships source in `contentFiles` (`nuget-plugin/src/main/kotlin/io/github/xxfast/kotlin/native/nuget/PackNugetTask.kt:174-181`), `lib/<tfm>/_._` (`:186-188`) and `AllowUnsafeBlocks` in its targets (`:377`) (**verified** by reading). So one content folder is enough.

**Q6. Cross-host (inferred).**

- **Expected to work.** `kotlin-winrt` publishes `mingw_x64` klibs with no host restriction, and its only native link input, `libruntimeobject.a`, comes from the K/N mingw bundle (verified on Windows). Round 1 read `konan.properties`: macOS and Linux hosts download the same `msys2-mingw-w64-x86_64-2` archive. The repo's macOS CI leg already links a `mingwX64` library (`.github/workflows/ci.yml:326-330`).
- **Not run.** No macOS or Linux link of `kotlin-winrt` was attempted.
- **If wrong.** A macOS-hosted pack of a WinRT library fails at link time, loudly.

**Assets-file key for platform TFMs (verified).** `tfmkey/` restored the same `PackageReference` under several TFM spellings:

- `<TargetFrameworks>net10.0-windows10.0.19041;net10.0-windows10.0.19041.0;net10.0-windows</TargetFrameworks>`, giving `project.assets.json` target keys `"net10.0-windows"`, `"net10.0-windows10.0.19041"` and `"net10.0-windows10.0.19041.0"`;
- single `<TargetFramework>` with `net10.0-windows10.0.19041.0`, `net10.0-windows10.0.26100.1` and `net10.0`, giving keys identical to the string.

So `deriveDllPaths`' `assets.targets[targetFramework]` (`nuget-plugin/src/main/kotlin/io/github/xxfast/kotlin/native/nuget/rir/RirParsing.kt:46`) would find a platform TFM's key. The restore project writes `<TargetFramework>$targetFramework</TargetFramework>` plus `<RuntimeIdentifiers>` (`NugetGenerateRestoreProjectTask.kt:45-46`); its per-RID keys were not checked for platform TFMs.

### Forward export funnel and a `kotlin-winrt` class (verified by reading, not run)

- **Never a root.** The forward roots are `resolver.getAllFiles()` declarations (`nuget-processor/src/main/kotlin/io/github/xxfast/kotlin/native/nuget/processor/NugetProcessor.kt:1783-1795`): the module's own sources. A `kotlin-winrt` class has `origin=KOTLIN_LIB`, so `isExported` (`:1720-1731`) never sees it as a root.
- **How it enters.** It can enter only through the ADR-066 closure (`:2068-2093`), whose cross-module gate is `crossModuleAdmissionAllowed = effectiveInclude.isNotEmpty() || context.admit.isNotEmpty()` (`:2081`).
- **Today: a loud skip.** With neither set, `Clip.source` plans as `CROSS_MODULE_DISABLED_DEPENDENCY_TYPE`. With a scope that does not cover `windows.*`, it plans as `UNEXPORTED_DEPENDENCY_TYPE` (`forward/ForwardCallablePlanner.kt:217-236`). Both are named skips.
- **The hazard.** `admit("windows.media.core.MediaSource")`, or an `include` covering `windows`, makes `isAdmitted` (`:1766-1769`) true. The closure would then admit `MediaSource` as a forward wrapper class and walk its members: the wrapper #623 forbids.
- **The fix.** Two parts:
  - recognise the class in `ForwardBridgeTypeClassifier.classify` beside ADR-088's `boundInterfaces` branch (`forward/ForwardBridgeTypeClassifier.kt:330-340`);
  - make `ForwardReachabilityClosure` (`forward/ForwardReachabilityClosure.kt`) refuse any `@WindowsRuntimeType` declaration.

### Round 2b: spikes for the second Fable review

All in `kwinrt/host3`, both TFMs, debug DLL.

**Typed versus `<object>` on 2.x (verified on `MediaSource`; the divergent case read from source).**

```
[typed2x] MarshalInspectable<MediaSource>.FromAbi -> Windows.Media.Core.MediaSource sameAsObjectPath=True
```

CsWinRT `master` source, read 2026-12-08:

- `MarshalInspectable<T>.FromAbi` calls `ComWrappersSupport.CreateRcwForComObject<T>` (`src/WinRT.Runtime/Marshalers.cs`).
- That function sets `CreateRCWType = typeof(T)`.
- `DefaultComWrappers.CreateObject` uses `T`'s factory directly when `CreateRCWType.IsSealed`. Otherwise it resolves the type from the runtime class name and falls back to the bare `IInspectable` wrapper when that is null (`src/WinRT.Runtime/ComWrappersSupport.net5.cs`).

So `<object>` plus our cast throws `InvalidCastException` on an unresolvable name, while `<T>` builds `T`. That `master` matches the shipped 2.x is **inferred**. Decision: `MarshalInspectable<T>`.

**STA thread (verified).** `ks_open_owned` ran and its result was converted on a `Thread` with `ApartmentState.STA`. The same pointer was then converted on the MTA main thread:

```
[sta] apartment=STA type=Windows.Media.Core.MediaSource sameOnSecond=True count=4      (2.x; 3.0 printed count=3)
[sta] read on MTA main thread: same object=True
[sta] after drop + GC probe-only count=1
```

`getRefPointer()` returns `pointerForCurrentContext()`, `AddRef`'d (`winrt-runtime` 0.1.0 sources: `RawComObjectReferenceSupport.kt:110-115`, `Context.kt:215-233`):

- the original pointer if free-threaded or in the creating context;
- else a per-context reference through an agile reference;
- else the original pointer.

**Segment request carries the header through `kotlin-winrt` (verified, deterministic with `no-store`).** Three runs per version. Each: open, convert, `new MediaPlayer { Source = ms }`, poll the server log for up to 8 s.

- **Without `Cache-Control: no-store`:** run 0 logged `GET /seg0.ts HTTP/1.1 | X-Session: secret-123` after 113 ms; runs 1 and 2 logged nothing at all after 8 s. The WinRT HTTP cache answered, which also explains the earlier "one manifest GET for two opens".
- **With `Cache-Control: no-store`** on every response, all 6 runs logged:

  ```
  GET /live.m3u8 HTTP/1.1 | X-Session: secret-123 || GET /seg0.ts HTTP/1.1 | X-Session: secret-123 || GET /seg0.ts HTTP/1.1 | X-Session: secret-123
  ```

  This came 107 to 115 ms after `Source` was set.

**Cancel error code (verified, both versions).**

```
server: IOException socketError=ConnectionReset Unable to read data from the transport connection: An existing connection was forcibly closed by the remote host..
```

The row asserts `((SocketException)e.InnerException).SocketErrorCode == SocketError.ConnectionReset`, not the message.

**Revision `.1` package (verified).**

- `pkgprobe1/` repacked under `net10.0-windows10.0.19041.1`.
- A `19041.0` consumer gets `NU1202: Package Probe.Pkg 1.0.1 is not compatible with net10.0-windows10.0.19041 ... supports: net10.0-windows10.0.19041.1`.
- `26100.0` and `26100.1` consumers print `mode=2.x` and `mode=3.0`.

**Label corrections.**

- The release DLL ran on the `.1` TFM only.
- `MediaPlayer.Source` identity was measured in the borrowed run only.
- `pkgprobe` had no `build/<tfm>/` folder, and its consumer set `AllowUnsafeBlocks` itself. So the plugin's own `build/<tfm>/<id>.targets` turning on `unsafe` for the 3.0 `void*` under a platform TFM is **inferred** until slice 2b packs the fixture.

**Repo facts read for the review (verified by reading).**

- `ForwardAdmissionRefusal` is at `forward/ForwardReachabilityClosure.kt:50-63`.
- The classifier's `actual typealias` redirect is at `ForwardBridgeTypeClassifier.kt:324-328`, re-entering at `:776`; `boundInterfaces` at `:330-340`; the ADR-115 opt-in gate at `:403`.
- ADR-154 strict is at `docs/adr/154-forward-dependency-type-admission.md:157-160`.
- ADR-195's range: `gradle.properties:9-10`, `NugetKotlinVersion.kt`, `NugetPlugin.kt:58`.
- Heap defaults: `gradle.properties:14-16`, both `-Xmx3072M`.
- The check-csproj parity comment is at `NugetCompileInteropTask.kt:62-69`; `GeneratedBindingsCheck.csproj` sets `TreatWarningsAsErrors`.
- The packed-binary fallback is at `NugetPlugin.kt:615-617`; the `prebuiltRuntimes` RID listing at `NugetPlugin.kt:644`.
- The leak-process rule is `AGENTS.md:98`.
- `grep -rn "is BridgeType.BoundInterface" nuget-processor` gives 164 lines in 29 files.

### Round 1 evidence (kept; it is why ADR-244 is a record, not a plan)

- **Route A (direct ABI, hand-written cinterop over `roapi.h`/`winstring.h`/`inspectable.h`, `konanc` 2.4.10) did every #623 call (verified).**
  - Calls: activation, factory and statics, a live `IVector` `Append`, the header `Append`, `CreateFromUriAsync` with a Kotlin-implemented completion handler, cancellation through `IAsyncInfo.Cancel`, and `FromAbi` identity.
  - The handler's rules:
    - its QI allow-list is `IUnknown`, `IAgileObject` and its own pinterface IID (`bd68cc00-724c-5a76-a437-1464ebdda4ac`), because answering `INoMarshal` gave `0x80004021`;
    - a QI must `AddRef`;
    - its `StableRef` lives until its own `Release` reaches zero.
  - In that spike `IVector<ChainValidationResult>.Append(1)` **worked**, and the self-signed HTTPS open reached `Success`. That is evidence the `kotlin-winrt` failure is a `kotlin-winrt` bug, not a Windows restriction.
  - The raw outputs are in ADR-244, "Route A spike output (round 1, kept as the record)".
- **Route B (the CsWinRT projection over the reverse bridge) does not reach #623 without six features (verified by running the repo reader over `Microsoft.Windows.SDK.NET.Ref` 10.0.19041.57).** The gaps:
  - `System.Uri` is unbound;
  - every `IAsyncOperation<T>` sits outside the bound assemblies (ADR-072 Decision 9);
  - `IHttpFilter` is inadmissible (ADR-070 Decision 6);
  - `IgnorableServerCertificateErrors` is an eager copy (ADR-155, `NugetGenerateBindingsTask.kt:2878`);
  - bound class stubs are `internal` (`NugetGenerateBindingsTask.kt:4238`).
- **Close versus release.** C# `Dispose()` on a projected object is `IClosable.Close` on the shared object: Kotlin's next call returned `RO_E_CLOSED`, `0x80000013`. That is **verified on `HttpBaseProtocolFilter` only**, inferred for `MediaSource`.
- **`FromManaged` returns an owned pointer.** Two calls gave the same pointer, count 2 then 3, and `FromManaged(null)` is `0x0`. **Verified on `HttpBaseProtocolFilter` only.**
- **Threading.** A K/N worker with no `RoInitialize` is implicit MTA and can activate WinRT. All seven #623 classes are `MarshalingBehavior(Agile)`. Verified in a console host only.
- **Packaging.** A hand-built package under `net10.0-windows10.0.19041.0` compiles into `19041.0` and `22621.0` consumers, and a `net10.0` consumer gets `NU1202` (verified).

### Prior art

- `compose-fluent/kotlin-winrt` is the Kotlin ecosystem's route A. The user's decision makes it the Kotlin side. https://github.com/compose-fluent/kotlin-winrt
- C++/WinRT, the Rust `windows` crate, Swift and CsWinRT all generate from `.winmd` and call the ABI directly (round 1, from recall). That is what made a projection of our own a whole product, not a feature.
- Python.NET, Xamarin and Kotlin/JS were not consulted: the user's decision settled the route.

## Recommendation

ADR-245 (crossing on `BoundInterface` with a sealed `BoundWire`, behind one funnel) and ADR-246 (gated superset, `kotlin-winrt` packages only). Round 3's reuse map overstated `BoundInterface`: what it gives today is a sync parameter (nullable too), a sync non-null return, a receiver, lambda payloads and results, and erased lambda positions. Property get/set, nullable result, collection element, `suspend`, `Flow` and `Result` are new work, shared with ADR-088's bound interfaces, done on the GCHandle wire first.

### Slice stack (dependency order)

Prices are estimates from the sites read, not measurements. "Reused" is mechanism that carries the shape unchanged; "new" is mechanism written here.

**1. Funnel refactor, no behaviour change** (being built).
- Files: a new funnel file under `forward/`; `forward/ForwardCirPlanProjection.kt:1693, 2757-2761`; `forward/ForwardCirCallbackProjection.kt:189, 281, 462`; `cir/CirCollectionParameters.kt:578`; `forward/ForwardCirPropertyProjection.kt:862`; `cir/CirMarshalRenderer.kt:237, 245`; `forward/ForwardKotlinPlanEmitter.kt:2180-2185`; `forward/ForwardMarshallingModel.kt:237-241` (`BoundWire` with `GcHandle` only).
- Defining tests: byte-identical `Interop.cs` and Kotlin on today's fixtures; the processor source test (no `GiveGcHandle`/`TakeGcHandle`/`GCHandle.Alloc(` for bound types outside the funnel file).
- Leak rows: none (no behaviour change). Reused: everything. New: the funnel. Small.

**2. `BoundInterface` property get/set and nullable result, GCHandle wire.**
- Files: `forward/ForwardPropertyPlanner.kt:1878-1886`, `forward/ForwardCirPropertyProjection.kt`, `forward/ForwardPropertyKotlinEmitter.kt:679, 712`, `forward/ForwardCallablePlanner.kt:6661`.
- Defining tests: `Tier1BoundInterfacePositionTest` flips from skip to bind (`:87`); integration rows on the `IFeedable` fixtures (get, set, nullable result).
- Leak rows: `nuget_live_handles` counts `StableRef`s only (ADR-120), so it cannot see a leaked `GCHandle`. The row sets N C#-implemented `IFeedable`s through the property, drops them, lets Kotlin collect and C# collect, and asserts every C# object is gone (`WeakReference.IsAlive == false`), which a leaked `GCHandle` would prevent. Reused: the receiver-owned wire. New: two positions. Medium.

**3. Superset package (ADR-246, plugin).**
- Files: processor C# renderer region seam (markers, `mingwX64` + `kotlin-winrt` only); `nuget-plugin/.../ForwardPackageContract.kt:40-94, 168-175`; `PackNugetTask.kt:174-215, 372-410`; `NugetCompileInteropTask.kt:36-46, 62-110, 157-163`; `NugetExtension.kt:95-117` (`winrt {}` DSL, `@ExperimentalNugetWinRTApi`); `NugetPlugin.kt:22-28, 182, 644`.
- Defining tests: ProjectBuilder `mingwX64` + `linuxX64` pack with a Windows-only member (gated, packs); same without `kotlin-winrt` (byte-identical, still fails ADR-189); a single-producer WinRT pack still gates; CRLF marker rewrite; three-branch compile; `.gradle.kts` `@file:OptIn` test for the DSL marker.
- Leak rows: none. Reused: ADR-189 lexer and comparison, nuspec writer, ADR-184 validation. New: markers, gate rewrite, union of keys, dependency group, DSL. Medium-large.

**4. COM wire for runtime and mapped classes.**
- Files: new `forward/KotlinWinRTContract.kt`; `forward/ForwardBridgeTypeClassifier.kt:324-403`; `forward/ForwardReachabilityClosure.kt`; `NugetProcessor.kt:1766-1769, 4068`; `cir/CirTranslator.kt:1348`; the funnel's `Com` arms; forward-side emitter of `nuget<Name>Value`/`HandleOut`; `forward/ForwardCirCallbackProjection.kt:425-428` (qualified-name End thunk); `NugetWinRT`; `[Experimental]` + `#pragma`; root `gradle.properties` (range); `test-winrt-library/`, `WinRTIntegrationTests/`, `WinRTLeakTests/`.
- Defining tests: Tier 1 per inherited position per wire (parameter, nullable parameter, return, receiver, lambda payload/result, erased lambda) plus property and nullable result from slice 2; `WINRT_UNNAMED_TYPE`, `WINRT_UNSUPPORTED_SHAPE`, `WINRT_UNDECLARED_PROJECTION` cells; headline integration rows (HTTP manifest header, `seg0.ts` header, identity both ways, STA, cancel, `Uri` in and out, the `MediaSource`-still-plays-after-`Clip.Dispose()` row, HTTPS skip).
- Leak rows 1 (create path), 2 (owned transfer in), 3 (throwing sibling), 4 (rooted RCW), 5 (`nuget_live_handles`), 6 (STA). Reused: slices 1-2's positions. New: COM arms, contract object, helper emitter, classifier. Medium-large.

**5. Async and collection positions on the lazy-unbox route, with `Result` and `Any`.**
- Files: `exports/RetainHandleExports.kt:73-87` (unbox export per reached WinRT type), `forward/ForwardCallablePlanner.kt:6725`, `forward/ForwardLegacyRouteCollections.kt:2767, 2808`, suspend and Flow route emitters, ADR-237 boxer emitters, ADR-108 `Result` rewrite.
- Defining tests: `suspend` return, `Flow`/`StateFlow` element, `List`/`Map`/`Set` element, `Result`, `Any` rows for both wires; a `net10.0` consumer (ungated) reading an `Any` that holds a WinRT object gets a Kotlin object, no crash.
- Leak rows: cancel-then-complete leaves no COM reference; N collection reads return to baseline. Reused: Kotlin handles, ADR-239 unbox shape. New: positions for both wires. Medium-large.

**6. Interfaces.** Files: the plugin's klib metadata name table (`kotlinx-metadata-klib` read of `Metadata.TYPE_NAME`, KSP option), `KotlinWinRTContract`, funnel `Com(INTERFACE)` arms. Defining tests: `IBuffer` and `IMediaPlaybackSource` out and in; a Kotlin `IBuffer` implementation handed to C# (`createCCWForObject`); the unresolvable-runtime-class row; `WINRT_UNNAMED_TYPE` cell for a type missing from the table; the name table read over the real projection klib (ProjectBuilder). Leak row 7 (CCW). Mechanics and names verified. Medium (the reader is new).

**7. Enums and typed `HRESULT`.**
- Files: `ValueClass` C# spelling sites (66 `is BridgeType.ValueClass ->` lines), ADR-241 `nugetMappedType` arm emitter, ADR-177 row.
- Defining tests: enum out/in including a `u4` flags enum; `RO_E_CLOSED` maps to `ObjectDisposedException` gated, `Marshal.GetExceptionForHR` ungated.
- Leak rows: none. Reused: `ValueClass` Kotlin side entirely. New: the cast spelling, one exception arm. Small-medium.

**8. Delegates.** Named from the slice 6 table. Mechanics verified (stored route, WinRT keeps the SAM alive). `DelegateSpelling` on the function-type variants, stored-route default. Small-medium.

**9. Structs.**
- First task: spike the ABI-twin route for a non-blittable struct (`SortEntry`) on both versions.
- Files: `forward/ForwardMarshallingModel.kt` (`WinRTStruct`), every arm list beside `BridgeType.ByteArray` (proxy: 165 lines in 30 files), `forward/ForwardCallablePlanner.kt:6657, 6689` (element arm).
- Defining tests: `Point`, `SizeInt32`, `MediaTimeRange` out and in; `List<SizeInt32>`; the `sizeof` check firing on a stub with a wrong size; `WINRT_NON_BLITTABLE_STRUCT` cell (or its lift).
- Leak rows: none (bytes). Reused: the `ByteArray` wire and runtime. New: the variant and two conversions per side. Medium.

**10. `-windows`/`.1` TFM opt-in, three-branch pre-pack compile hardening, version guard, CI.**
- Files: `NugetExtension.kt:95-117`, `NugetCompileInteropTask.kt`, `nuget-plugin/build.gradle.kts:97-119`, `.github/workflows/ci.yml` (Windows heap 8g, NativeAOT rows on the debug DLL), `scripts/verify.sh:75`, the release checklist (manual release-link run).
- Defining tests: TFM validation units, `.1` warning, `NU1202` consumer, version-guard warning, NativeAOT twins.
- Leak rows: none. Small-medium.

Rejected, one line each: a twin `WinRTRuntimeClass` variant (duplicates 162 lines, every position built twice); a flag on `Interface` (wrong wire); enums on `BridgeType.Enum` (55 inline ordinals, silent coincidental misses); structs on the ADR-242 component path (mapped names disagree); two content folders (verified broken); a processor-side gate (KSP cannot see other targets); `createRcwForOwnedComObject` for adoption (verified untyped); a generated-C# lint (replaced by a processor source test); our own projection (ADR-244).

## Files an implementation touches

Listed per slice above. Docs (documenter only): `docs/topics/supported-features.md` rows, a WinRT topic page (ownership, threading, superset consumer TFMs, `NoWarn KNNUGETWINRT001`, CsWinRT 3.0 pins, mapped types have no identity, delegates have no identity), ADR-088/184/138/189/242 amendment notes, `AGENTS.md:46` wording for sealed wires behind a funnel.

## Sample test

```csharp
// WinRTLeakTests (own process): C# to Kotlin is an owned transfer Kotlin releases after wrapping.
[Fact]
public void SetterTransfer_KotlinKeepsExactlyItsOwnReference()
{
    IntPtr probe = SetCreatedSource(clip);        // NoInlining: create in C#, clip.Source = it, keep an owned probe
    Settle();
    Assert.Equal(2, ComProbe.Count(probe));       // probe + Kotlin (host9: count=2 after C# dropped)
    clip.Dispose(); Settle();
    Assert.Equal(1, ComProbe.Count(probe));
    Marshal.Release(probe);
}

[Fact]
public void ThrowingSibling_ReleasesTheGivenPointer()
{
    IntPtr probe = Probe(source); Settle();
    int before = ComProbe.Count(probe);
    Assert.Throws<ArgumentNullException>(() => clip.Swap(source, null!));   // second argument throws after Give
    Settle();
    Assert.Equal(before, ComProbe.Count(probe));
    Marshal.Release(probe);
}
```

The slice 1 processor source test is scoped to bound-interface emission, not a blanket ban: `GCHandle.Alloc(` has 26 sites in 14 files for callbacks, flows and lambdas, and `GiveGcHandle` is defined in `cir/CirMarshalRenderer.kt:278`. Its exact form (which file is the funnel, how a bound-interface branch is recognised) belongs to slice 1, which is being built, so no sample is given here.

## Deferred scope

The user ruled "no deferrals". What still falls short:

1. **Non-blittable structs**: owner answer, ship `WINRT_NON_BLITTABLE_STRUCT` with the ABI-twin spike as slice 9's first task.

## Blocked on a third party

1. *(Interfaces and delegates are no longer here: round 5 reads their names from the klib metadata.)*
2. **`win-arm64`**: no Kotlin/Native `mingw_arm64` target (verified, 2.4.10 and 2.4.20).
3. **The HTTPS row**: kotlin-winrt#31. A raw-vtable attempt crashed without a `QueryInterface`, so it is inconclusive; a workaround would be the author's code.

No longer blocked: a Kotlin-implemented WinRT interface handed to C# (`createCCWForObject`, verified).

## Open what-questions

Decided by the user, 2026-12-08:

1. No WinRT projection of ours; `kotlin-winrt` is the Kotlin side. ADR-244 Rejected.
2. The crossing only; target DX `class Clip internal constructor(val source: MediaSource)`, no annotation.
3. Ship over HTTP; the HTTPS row is a named skip citing kotlin-winrt#31; #623 stays open until it passes.
4. Upstream issues filed: kotlin-winrt#31 and #32.
5. No deferrals.
6. Multi-RID is the main case; Android and iOS never error.
7. Experimental marker: yes, C# `KNNUGETWINRT001`, Kotlin `@ExperimentalNugetWinRTApi`.

Owner stand-in answers (coordinator, round 4):

8. Non-blittable structs ship the skip; the ABI-twin spike is the struct slice's first task.
9. Delegate identity: accepted and documented.
10. `.1` package TFM: accepted with a warning, in the last PR.
11. No gate for packages without `kotlin-winrt`: ADR-189's failure stands, non-WinRT output untouched.
12. DSL marker level `ERROR` as ADR-181, unless a ProjectBuilder test shows `@file:OptIn` fails in a `.gradle.kts`.
13. No paid runner: the release link and its rows run by hand before each release (release checklist); NativeAOT rows against the debug DLL on the free runner.
14. Below-floor `kotlin-winrt` warns.
15. CI media stack: a workflow install step, else skip only the media rows by name.
16. The bridge never calls `Close`; a `MediaSource` row proves it.

Still open, with a recommendation:

17. **The `kotlinx-metadata-klib` dependency** (0.0.6, last release) in the plugin. Recommendation: accept, behind `KotlinWinRTContract` and the version guard, with a ProjectBuilder test that reads the pinned projection klib; post the #32 ask so a future `name` on `@WindowsRuntimeType` can retire it.
19. **Struct blittability for `b1`/`c2`**: excluded from the whitelist conservatively. Recommendation: spike one `b1` struct in slice 9 and widen if it round-trips.

## Inferred claims (not verified by this research)

Each with what breaks if it is wrong:

- **The throwing-sibling `finally`** releases exactly the unsent pointers. Wrong: a leak, caught by leak row 3.
- **The stored route's cleaner frees the `GCHandle` when WinRT releases the CCW.** Wrong: a delegate leak, caught by a `nuget_live_handles`-style count in slice 8.
- **No refcount measured for the CCW** of a Kotlin-implemented interface. Wrong: a leak, caught by leak row 7.
- **A member-less enum or plain interface exports no ABI symbol.** Wrong: harmless; the identity key still gates it.
- **An `actual class` may declare extra public members.** Wrong: the superset example needs another shape; loud at Kotlin compile.
- **CsWinRT 2.x `MarshalInspectable<T>` uses `T`'s factory for an unresolvable runtime class name.** Wrong: `InvalidCastException`, caught by the unresolvable-name row.
- **CsWinRT's `HRESULT` helper names and ADR-177's row carrying an `int`.** Wrong: loud compile error or design change in slice 7.
- **The `ByteArray` memcpy preserves struct bytes.** Wrong: struct rows fail, loud.
- **NativeAOT on both CsWinRT versions** keeps the conversions working. Wrong: loud publish or runtime failure.
- **A package's targets cannot set `WindowsSdkPackageVersion` before restore.** Wrong: the `.1` warning is overcautious.
- **`EnableWindowsTargeting=true`** suffices off Windows. Wrong: `NETSDK1100`, loud.
- **`TreatWarningsAsErrors` is clean under the Windows branches.** Wrong: pre-pack failure, loud.
- **8g fits the per-PR Windows leg; `windows-latest` has Media Foundation.** Wrong: loud CI failure.
- **The resolved `winrt-runtime` version is readable** for the guard. Wrong: a missing warning only.
- **`kotlin-winrt` keeps `getRefPointer()` owned and borrowed `wrap` reference-taking.** Wrong: use-after-free, silent until a crash; leak rows 1 and 2 catch it.
- **Non-agile classes** on the sync wire and the lazy unbox. Wrong: a row failure, loud.
- **The CsWinRT mapping table beyond `Uri`.** Wrong: `CS0234`, loud.
- **`IClosable.Close` semantics on `MediaSource`** (verified on `HttpBaseProtocolFilter` only).
- **The upstream `E_INVALIDARG` cause**: a guess.
