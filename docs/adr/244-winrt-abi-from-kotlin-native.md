# ADR-244: WinRT, Kotlin/Native calls the WinRT ABI directly through bindings generated from raw `.winmd`, not through the CsWinRT projection

## Status
Rejected (2026-12-08), GitHub issue #623. What we build instead is [ADR-245](245-winrt-objects-at-forward-positions.md). Research memo: [`docs/research/roadmap/winrt-interop.md`](../research/roadmap/winrt-interop.md), which carries every spike command and output this ADR cites.

> **Why rejected.** The user decided on 2026-12-08 that this project does not build a WinRT projection:
>
> - A projection of a foreign platform API is outside [GOALS.md](../../GOALS.md). The bridge maps the author's Kotlin API to C# and a NuGet package's API to Kotlin. It does not reimplement Windows.
> - It would open a third open-ended backlog (events, progress, structs, `IMap`, implemented interfaces, the Windows App SDK) beside the forward and reverse ones.
> - Route A already exists as a maintained library. `compose-fluent/kotlin-winrt` is route A, and it builds here from prebuilt klibs (alternative 5, corrected below).
>
> Kotlin consuming WinRT is the library author's projection, `kotlin-winrt` first. We build only the forward crossing: a `kotlin-winrt` runtime class at a published position reaches C# as the CsWinRT projected type (ADR-245).
>
> The route A versus route B measurements below stay as the evidence for that decision. They show what a projection costs and that the CsWinRT projection cannot be bound over the reverse bridge.

## Context

Issue #623: a KMP library's `mingwX64` code must create and configure real WinRT objects, and its published API must hand one of them (`Windows.Media.Core.MediaSource`) to C# as the projected type, the same instance. The Kotlin half needs, at minimum:

- activation (`new HttpBaseProtocolFilter()`), a factory constructor (`new HttpClient(IHttpFilter)`), statics (`AdaptiveMediaSource.CreateFromUriAsync`, `MediaSource.CreateFromAdaptiveMediaSource`);
- a runtime-class property mutated in place: `IgnorableServerCertificateErrors` is `IVector<ChainValidationResult>`, and `Add` must change the filter, not a copy;
- `Windows.Foundation.Uri`, a string pair on `DefaultRequestHeaders`, an enum with explicit values;
- `IAsyncOperation<AdaptiveMediaSourceCreationResult>` awaited from a coroutine, with coroutine cancellation cancelling the WinRT operation.

The user asked for a general WinRT capability with these types as its first fixture. The types are declared by Windows in `.winmd` metadata, not by a NuGet package of ours, and the .NET-side metadata for them is the CsWinRT projection assembly `Microsoft.Windows.SDK.NET.dll`.

Two routes exist. Both were measured, not reasoned about:

- **Route B** binds the CsWinRT projection over the existing reverse bridge (ADR-041 registered thunks, GCHandle-backed handles). Running the repo's `NugetMetadataReader` over `Microsoft.Windows.SDK.NET.Ref` 10.0.19041.57 (**verified**, spike) skips `CreateFromUriAsync` (`System.Uri` unbound; behind it every `IAsyncOperation<T>` is "generic definition outside the bound assemblies", ADR-072 Decision 9, and the reader knows only `Task`/`ValueTask`/`IAsyncEnumerable`, `NugetMetadataReader/Program.cs:126-133`), skips `HttpClient(IHttpFilter)` (`IHttpFilter` inadmissible, ADR-070 Decision 6), binds `IgnorableServerCertificateErrors` as a read-only `List<ChainValidationResult>` copy (`NugetGenerateBindingsTask.kt:2878` over ADR-155, **verified by reading the generator, not by running it**), and every bound class stub is `internal class` (`NugetGenerateBindingsTask.kt:4238`), so a public `Clip.source: MediaSource` cannot be declared.
- **Route A** generates Kotlin that calls the WinRT ABI itself: `RoActivateInstance`/`RoGetActivationFactory`, `IInspectable`, QI, `AddRef`/`Release`, HSTRING, vtable slots. A spike did every #623 call this way from a `konanc` 2.4.10 `mingwX64` DLL (**verified**, below).

### Route A spike output (round 1, kept as the record)

**Setup.** A cinterop `.def` over the K/N-bundled mingw sysroot headers:

- `headers = windows.h roapi.h winstring.h inspectable.h`
- `headerFilter = roapi.h winstring.h inspectable.h hstring.h`
- `compilerOpts = -DCINTERFACE -DCOBJMACROS -DWIN32_LEAN_AND_MEAN`
- `linkerOpts = -lruntimeobject -lole32`

The DLL is loaded by a `net10.0-windows10.0.19041.0` console host:

```
[C#] filter mutated in Kotlin: IgnorableServerCertificateErrors=[Untrusted]
[kotlin handler] QueryInterface 94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90 -> S_OK        (IAgileObject)
[kotlin handler] QueryInterface bd68cc00-724c-5a76-a437-1464ebdda4ac -> S_OK        (the handler's own IID)
[kotlin handler] Invoke status=1 apartment=1/0
[kotlin] AdaptiveMediaSourceCreationStatus=0 (0 = Success)
[C#] FromAbi -> Windows.Media.Core.MediaSource state=Initial sameOnSecondFromAbi=True
[C#] mediaPlayer.Source = ms ok; player.Source is same=True
[C#] https no ignore: ptr=0x0                      (creation status 1, ManifestDownloadFailure)
[C#] https ignore Untrusted: ptr=0x27024938ca0     (Success)
[kotlin] Cancel called
[kotlin] AsyncStatus=2 (Canceled)
[kotlin handler] Invoke status=2 apartment=1/0     (arrives AFTER spike_open had returned)
  server: GET /live.m3u8 HTTP/1.1 | X-Session: secret-123
  server: GET /seg0.ts HTTP/1.1 | X-Session: secret-123      (after MediaPlayer.Source was set)
  server: IOException ... An existing connection was forcibly closed by the remote host.  (the cancelled request)
```

The parenthesised notes were added when the output was copied; the lines before them are the tool output.

What this shows:

- The raw `IVector.Append(1)` of `ChainValidationResult.Untrusted` works, and self-signed HTTPS reaches `Success` with it. The `kotlin-winrt` `E_INVALIDARG` (ADR-245) is therefore that library's bug, not a Windows restriction.
- The header reached the segment request here. That is through this hand-written ABI path only; through `kotlin-winrt` the header was observed on the manifest request only.

**Completion-handler refcount trace** (a counter created at 1; QI counts):

```
[kotlin] put_Completed done; releasing our own handler reference
[kotlin handler] Release -> 1
[kotlin handler] Invoke status=1 apartment=1/0          (cancel path: Invoke status=2, same tail)
[kotlin handler] Release -> 0 (ZERO: StableRef may be freed now)
[kotlin] releasing info and op (completed)
```

## Alternatives Considered

### 1. Route A: direct ABI, generated from raw `.winmd` (proposed here; not adopted)

The plugin restores `Microsoft.Windows.SDK.Contracts`, reads its contract `.winmd` files with `System.Reflection.Metadata` opened **without** WinRT projections, and generates `mingwX64Main` Kotlin over a small WinRT base in `nuget-runtime`.

- Pros: reaches every #623 member with no change to a decided ADR. `IVector<T>` is a live COM interface, so in-place mutation is native. Cancellation is `IAsyncInfo.Cancel`. No .NET on the call path, so it also works in a Kotlin/Native executable with no .NET host. Same shape as every other non-.NET WinRT projection and as Kotlin/Native's own cinterop.
- Cons: the most new code. A new reader mode, a new generator, a COM-object implementation for delegates, and a pinterface IID algorithm, none of which exist today.

### 2. Route B: the CsWinRT projection over the reverse bridge

- Pros: reuses the reverse pipeline; identity is trivial (Kotlin holds a GCHandle to the RCW).
- Cons: six new features before #623 compiles: a `System.Uri` mapping, an `IAsyncOperation`/`IAsyncAction` async kind with `AsTask(token)` cancellation, marker-interface admission (contradicts ADR-070 Decision 6), a live mutable collection kind (contradicts ADR-155's eager copy), bound classes at forward positions, and a platform-TFM bind source (ADR-184). Every WinRT call pays a Kotlin, managed thunk, CsWinRT, COM chain. Windows interop would sit behind `@ExperimentalNugetBindingApi` (ADR-181).

### 3. Hybrid: route B for Kotlin's calls, `FromAbi` for the forward crossing

Inherits every gap of route B; the forward crossing was never route B's problem. Rejected.

### 4. Hand-written cinterop per type, no generator

What the spike is. Does not scale past a handful of interfaces and asks the library author to know vtable slots. Rejected.

### 5. Depend on the community `kotlin-winrt` projection for the Kotlin half (what the user chose, see Status)

`compose-fluent/kotlin-winrt` (https://github.com/compose-fluent/kotlin-winrt, created 2026-03-26, pushed 2026-12-02, 48 stars, read through `gh api` on 2026-12-08) is a Kotlin/Native `mingwX64` and JVM WinRT projection. Its README says:

- it "follows Microsoft's CsWinRT and C++/WinRT projection model";
- it generates from "Windows SDK, NuGet or local WinMD files";
- it ships `winrt-runtime` ("WinRT ABI, COM interop, activation, marshaling, object identity") and `winrt-metadata` ("WinMD loading").

It is route A, maintained outside this repo.

This alternative was first rejected on three grounds. All three were wrong, and the second spike corrected them on 2026-12-08:

- **License.** GitHub detects none (`license: null`), but the published POM of `io.github.compose-fluent:winrt-runtime-mingwx64:0.1.0` declares MIT (**verified**, POM downloaded from Maven Central).
- **Build host.** The Windows x64 host, JDK 25, Gradle 9.4, Visual Studio C++ build tools and compiler IR plugin that its `docs/USAGE.md` lists are what *its generator* needs. A consumer needs none of them. A scratch KMP project on Kotlin 2.4.10 with `implementation("io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0")` compiled and linked a `mingwX64` shared library from the prebuilt klibs on Maven Central, with no IR plugin applied (**verified**, Windows host).
  - Its klibs declare `native_targets=mingw_x64` and one link option, `-lruntimeobject`. That option resolved from Kotlin/Native's own `~/.konan/dependencies/msys2-mingw-w64-x86_64-2/x86_64-w64-mingw32/lib/libruntimeobject.a`, not from a system toolchain (**verified** on Windows).
  - Linking it on a macOS or Linux host is **inferred**, not run.
- **Kotlin versions.** The IR plugin's 2.4.0, 2.4.20 and 2.5.0 pins apply to its generator build only. The consumer build above used Kotlin 2.4.10 (**verified**).

The spike also ran #623 through it: activation, the `HttpClient` header, `createFromUriAsync(...).await()` and its cancellation (**verified**). One call fails: its `IVector<ChainValidationResult>.add` returns `E_INVALIDARG` for every ignorable value. The memo carries the numbers and ADR-245 the consequences.

## Decision (as proposed; not adopted, see Status)

Route A. A `.winmd` binding generator in the plugin, a WinRT base in `nuget-runtime`, and no C# on the Kotlin-to-WinRT call path.

### Metadata ingestion

- **Source.** `Microsoft.Windows.SDK.Contracts` from nuget.org. Version 10.0.26100.7705 carries 94 contract `.winmd` files under `ref/netstandard2.0/`; all #623 types are in `Windows.Foundation.UniversalApiContract.winmd` (12,564 types) and `Windows.Foundation.FoundationContract.winmd`, with the same IIDs as the SDK's union `Windows.winmd` (**verified**, downloaded and read). A `dotnet restore` of a `net10.0` project with a `PackageReference` to it succeeds with no license prompt despite `requireLicenseAcceptance=true`, and `project.assets.json` lists the `.winmd` paths (`ref/netstandard2.0/Windows.Foundation.UniversalApiContract.winmd` and the rest), so the existing restore-then-read-the-assets path finds them (**verified** on Windows; the Linux and macOS legs are **inferred**, it is a plain nuget.org package). The installed SDK's `UnionMetadata` is not used: it exists only on Windows hosts with the SDK, and `release.yml` packs on `macos-latest`.
- **Build-time only. Load-bearing.** The contracts package must not be a `bind {}` dependency: every bound id's resolved version flows into `PackNugetTask.dependencyVersions` (`NugetPlugin.kt:398-417`) and from there into the packed nuspec's dependency group (`PackNugetTask.kt:396-410`, both **verified** by reading), so consumers would inherit a .NET Framework-era reference package beside CsWinRT's projection. It is restored by its own input and excluded from `boundIds`.
- **Raw reading. Load-bearing.** The reader must call `PEReader.GetMetadataReader(MetadataReaderOptions.None)`. The default applies the WinRT-to-.NET projection and reads `Windows.Foundation.IClosable` back as `System.IDisposable` (**verified**: 4 hits with the default, 0 with `None`). The repo reader uses the default (`NugetMetadataReader/Program.cs:144`). A winmd mode on the default would silently emit .NET names and compute IIDs over the wrong signatures.
- **What to read**, all present in `Windows.winmd` 10.0.26100.0 with `MemberReferenceHandle` attribute constructors (**verified**): `GuidAttribute` per interface, `DefaultAttribute` on the `InterfaceImpl` row (the class's default interface), `ActivatableAttribute` (no type: default constructor; with a type: factory interface), `StaticAttribute(Type)` (statics interface), `ExclusiveToAttribute`, `MarshalingBehaviorAttribute`, `ThreadingAttribute`, enum fields with explicit values.
- **Vtable slots.** Slot = 6 + the method's index in its interface `TypeDef`, after `IUnknown` (3) and `IInspectable` (3). **Verified** for the eleven interfaces the end-to-end spike called (for example `IAdaptiveMediaSourceStatics` slot 8 is `CreateFromUriAsync(Uri, HttpClient)`, `IVector`1` slot 13 is `Append`); for the rest it is the documented WinRT ABI rule (**inferred**).
- **Scope.** The reachability closure of an explicit type list, ADR-066/ADR-154 style, with named skips for members that reference something the generator cannot bind. Not whole namespaces: one contract is 12,564 types.

### The Kotlin surface (what a library author writes)

```kotlin
// mingwX64Main, against generated bindings
import windows.foundation.Uri
import windows.media.core.MediaSource
import windows.media.streaming.adaptive.AdaptiveMediaSource
import windows.media.streaming.adaptive.AdaptiveMediaSourceCreationStatus
import windows.security.cryptography.certificates.ChainValidationResult
import windows.web.http.HttpClient
import windows.web.http.filters.HttpBaseProtocolFilter

suspend fun openSource(url: String, headerName: String, headerValue: String): MediaSource {
  val filter = HttpBaseProtocolFilter()
  filter.ignorableServerCertificateErrors.add(ChainValidationResult.Untrusted)   // live IVector
  val client = HttpClient(filter)
  client.defaultRequestHeaders.append(headerName, headerValue)
  val result = AdaptiveMediaSource.createFromUri(Uri(url), client)              // suspend, cancellable
  check(result.status == AdaptiveMediaSourceCreationStatus.Success) { "status ${result.status}" }
  return MediaSource.createFromAdaptiveMediaSource(result.mediaSource)
}
```

- A runtime class is a Kotlin class over one owned COM reference to its default interface; other interfaces are QI'd lazily and cached. Constructors from `ActivatableAttribute`; statics in a `companion object`, as reverse bindings already do (`NugetGenerateBindingsTask.kt:4261`). Getter/setter pairs are Kotlin properties. Names follow the reverse rules (camelCase members, ADR-152's `Async` strip). Packages are the lowercased namespace. Never decided: the ADR was rejected first.
- Enums are value-backed (`ChainValidationResult.Untrusted` is 1, **verified**), not ordinal-backed like reverse enum stubs, and `[Flags]` enums keep their bits.
- `IClosable` maps to `AutoCloseable.close()` calling `Close`, as CsWinRT maps it to `Dispose`. Releasing the reference is the `Cleaner`'s job, never `close()`'s: close is object-level (a C# `Dispose()` made Kotlin's next call return `RO_E_CLOSED`, `0x80000013`: **verified on `HttpBaseProtocolFilter` only**, not on `MediaSource`), release is reference-level.
- `Windows.Foundation.Uri` stays a generated `Uri` class (Kotlin has no stdlib URI); `HSTRING` is `String`.
- `IVector<T>`/`IVectorView<T>` are live `MutableList<T>`/`List<T>` views over the vtable, the C++/WinRT and CsWinRT behaviour (ADR-073:147-157). In-place `Append` from Kotlin was seen by a C# `FromAbi` of the same filter (`IgnorableServerCertificateErrors=[Untrusted]`, **verified**).
- `IAsyncOperation<T>`/`IAsyncAction` are `suspend` functions (below).
- A failing HRESULT throws `WinRTException(hresult, message)`, the message from `IRestrictedErrorInfo` when present (**inferred**: not spiked).

### The runtime base (`nuget-runtime`, `mingwX64Main`)

- A cinterop over the K/N-bundled mingw sysroot: `headers = windows.h roapi.h winstring.h inspectable.h`, `headerFilter = roapi.h winstring.h inspectable.h hstring.h`, `compilerOpts = -DCINTERFACE -DCOBJMACROS -DWIN32_LEAN_AND_MEAN`, `linkerOpts = -lruntimeobject -lole32`. **Verified** on the Windows host (`~/.konan/dependencies/msys2-mingw-w64-x86_64-2` has the headers and `libruntimeobject.a`; cinterop maps `LPCWSTR` to `String`, `RO_INIT_TYPE` to `UInt` constants). For macOS and Linux hosts, K/N 2.4.10's `konan.properties` sets `targetSysRoot.mingw_x64 = $toolchainDependency.mingw_x64` and `dependencies.macos_arm64-mingw_x64`/`dependencies.linux_x64-mingw_x64 = $toolchainDependency.mingw_x64` (`msys2-mingw-w64-x86_64-2`), the same archive the Windows host uses (**verified** by reading; the archive's contents on those hosts were not listed). If a host's copy lacks the headers, the base declares the six combase functions itself and resolves them with `GetProcAddress`. Acceptance for slice 1 includes the macOS leg green, since `release.yml` packs there.
- Vtable calls are `CPointer<CFunction<...>>` invocations on `slot(p, i)`; all `HRESULT`s are `Int`. **Verified.**
- **Apartment.** No `RoInitialize` per thread. In a .NET host, a K/N `Worker` thread that never initialized COM is in the implicit MTA (`CoGetApartmentType` 1/1) with the main thread MTA **and** with it `[STAThread]`, and `RoActivateInstance` works there (**verified**, console host; a real WPF/WinUI dispatcher host is **inferred**). The base calls `CoIncrementMTAUsage` once on first use so the MTA cannot disappear under a host with only STA threads (**inferred**, documented API, not spiked). All #623 classes are `MarshalingBehavior(Agile)` and `Threading(Both)` (**verified**), so no cross-apartment marshaling is needed; a non-agile class is a named skip in v1.
- **References.** `WinRTObject` holds exactly one reference, released by a `Cleaner`; every out-parameter pointer the generated code receives is already `AddRef`'d by the callee and is adopted, never `AddRef`'d again. Live references would have been counted by a new runtime counter (not built; ADR-245 uses a refcount probe instead).

### Async (`IAsyncOperation<T>`, `IAsyncAction`)

`suspendCancellableCoroutine`; the generated code calls the method, then `put_Completed` with a Kotlin-implemented COM delegate, and `invokeOnCancellation` calls `IAsyncInfo.Cancel` (slot 9 of `00000036-0000-0000-c000-000000000046`). On `Invoke(status)`: `Completed` calls `GetResults` and resumes, `Canceled` resumes with `CancellationException`, `Error` reads `get_ErrorCode` and throws `WinRTException`. **Verified**: `Cancel` moved a pending `CreateFromUriAsync` to `Canceled`, the handler got `Invoke(status=2)`, and the loopback server saw its connection reset. The coroutine wrapper around it is **inferred** (the spike polled `get_Status` and used no coroutines).

Rules for the Kotlin-implemented delegate, each learned from a failing or lucky spike run:

1. **QI answers only `IUnknown`, `IAgileObject` (`94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90`) and the delegate's own IID.** Answering `INoMarshal` too made `put_Completed` fail with `0x80004021` (**verified**). The runtime also asked for `0000001b-...`, `00000039-...` and `00000144-...`; `E_NOINTERFACE` for all of them worked (**verified**).
2. **The delegate's IID is the parameterized IID**, computed by the generator with the WinRT pinterface algorithm. Known answer: `AsyncOperationCompletedHandler<AdaptiveMediaSourceCreationResult>` is `bd68cc00-724c-5a76-a437-1464ebdda4ac`; the operation asked for exactly that and CsWinRT's `GuidGenerator.GetIID` prints the same (**verified**). The generator's own implementation is **inferred** until a unit test pins this value. A wrong IID fails loudly at `put_Completed`.
3. **A successful QI `AddRef`s.** With a QI that returned `self` without counting, the operation's `Release`s drove the handler's count to -3 (**verified**); a real delegate would have been freed while the operation still held it.
4. **The continuation's `StableRef` lives until the delegate's own `Release` reaches zero.** `Invoke(status=Canceled)` arrived after the caller had returned (**verified**). With a real counter (start at 1, the caller releases its own reference after `put_Completed`), the count reached 0 right after `Invoke` on both the success and the cancel path, before the caller released the operation (**verified**, trace in the memo). Freeing the record in `invokeOnCancellation` or on `Invoke` is a use-after-free. Resume exactly once, guarded the way `awaitForKotlin` guards its handles (`NugetAwait.kt:31-46`).
5. `Invoke` arrives on a WinRT thread-pool thread in the MTA, which K/N attaches (**verified**), so `AddRef`/`Release` race across threads: the generated counter is atomic (the spike's plain `LongVar` was not), and the delegate's native memory and `StableRef` are freed when it reaches zero.

### DSL (shape pending Step 2)

```kotlin
nuget {
  windows {
    sdk("10.0.26100.7705")                      // Microsoft.Windows.SDK.Contracts version
    include(
      "Windows.Media.Core.MediaSource",
      "Windows.Media.Streaming.Adaptive.AdaptiveMediaSource",
      "Windows.Web.Http.HttpClient",
      "Windows.Web.Http.Filters.HttpBaseProtocolFilter",
    )
  }
}
```

The bindings are generated into a `mingwX64Main` source directory only; a project with no `mingwX64` target gets a configuration error naming the block. The verb names are pending: `include(...)` already means export roots at the top level, and ADR-182 froze `includeNamespaces`/`excludeNamespaces` for `bind {}`, so a type-list verb here needs its own name.

## Consequences

None: the ADR is rejected. Nothing below is built. The list is what adopting it would have meant, kept so the cost stays on record.

- Kotlin on `mingwX64` gets a WinRT projection that does not depend on .NET at call time or on the experimental reverse marker. The forward crossing to the projected C# type would have been a separate ADR; the adopted ADR-245 crosses `kotlin-winrt` objects instead.
- New subsystems: a `--winmd` reader mode and its JSON model, a generate task, a `mingwX64Main` runtime source set with a cinterop, and a COM delegate implementation. The reverse pipeline is untouched; its open lines (`System.Uri`, generic interfaces, `ValueTask`) are neither closed nor blocked.
- Deferred, each a ROADMAP line when the stack lands: events, `...WithProgress` progress, `IMap`/`IMapView`/`IIterable` beyond the fixture's closure, `IReference<T>`, WinRT structs, implementing WinRT interfaces in Kotlin beyond completion handlers, non-agile classes, third-party `.winmd` packages (Windows App SDK), KDoc from the contracts package's `en/*.xml`.
- Load-bearing claims still **inferred**, and what breaks if wrong: the pinterface IID implementation (fails loudly at QI or `put_Completed`); slot order for interfaces beyond the eleven the spike called (a wrong slot calls the wrong function, possibly silently for same-signature neighbours: pin a second known slot per generated interface family in the reader fixture); the mingw sysroot on non-Windows hosts (link failure, loud); `CoIncrementMTAUsage` need in a real UI host (an activation `HRESULT`, loud).
