# Windows Runtime objects (experimental)

A [`kotlin-winrt`](https://github.com/compose-fluent/kotlin-winrt) runtime class in a public Kotlin
signature reaches C# as its CsWinRT projected type: the same COM object, with no wrapper, no
`IntPtr` and no annotation. The bridge ships no WinRT projection of its own.

```kotlin
// mingwX64Main, with io.github.compose-fluent:winrt-projections-windows-sdk
class Clip(val source: MediaSource) {
  var understudy: MediaSource? = null
  val origin: Uri = Uri("https://cattery.example/clips/oreo-and-mylo")

  fun echo(candidate: MediaSource): MediaSource = candidate
}
```

```C#
MediaSource oreo = MediaSource.CreateFromUri(new Uri("http://127.0.0.1:9/oreo.mp4"));
using var clip = new Clip(oreo);

MediaSource source = clip.Source;          // the same object as oreo
MediaSource back = clip.Echo(oreo);        // and the same object again
clip.Understudy = null;                    // nullable stays nullable
Uri origin = clip.Origin;                  // Windows.Foundation.Uri crosses as System.Uri
```

## Setup

- Depend on the projection from the `mingwX64` source set only. The plugin detects `kotlin-winrt`
  on the `mingwX64` compile classpath and turns the Windows support on for that module.

  ```kotlin
  kotlin {
    mingwX64 { binaries { sharedLib() } }

    sourceSets {
      mingwX64Main.dependencies {
        implementation("io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0")
      }
    }
  }
  ```

- Give the link memory. Linking the whole Windows SDK projection into a RELEASE library, which is
  what `packNuget` picks when both exist, took about 10 minutes and a 20 GB Gradle heap here, and
  8 GB never finished. Set `org.gradle.jvmargs=-Xmx20g`, or declare
  `sharedLib(listOf(NativeBuildType.DEBUG))`, which links in about 3 minutes at 8 GB.
- Declare `mingwX64` on every host that builds the package, even one that only packs a prebuilt
  Windows binary. The markers that let the hosts' output differ are generated only where that target
  is declared.
- Keep `mavenCentral()` (or another repository that serves `kotlinx-metadata-klib` 0.0.6) in the
  build's repositories. The plugin resolves the metadata reader from there when it reads the
  projection's type names ([`nugetExtractWinRTNames`](gradle-tasks.md#nugetextractwinrtnames)).
- A C# consumer targets `net10.0-windows10.0.<build>.0`. See
  [`winrt { }`](nuget-dsl.md#winrt-superset) for which build and for what everyone else sees, and for
  shipping a Windows-only package instead.
- To cross a type outside the Windows SDK, such as `Microsoft.UI`, declare its C# package
  ([Types outside the Windows SDK](#types-outside-the-windows-sdk)).
- Opt in to the experimental marker (below).

## Where a runtime class crosses

A runtime class crosses wherever a Kotlin signature can carry it, nullable or not: parameters,
returns and constructor parameters, properties (class, `object`, top-level, data class, sealed,
extension), interface members and C#-implemented interface slots, the members of a
[listener interface](lambdas-and-callbacks.md), value class members and secondary
constructors, defaulted parameters, extension receivers, lambda payloads and results, and
companions. It also crosses as a `suspend` argument or result, a `suspend` lambda, a `Flow`,
`StateFlow` or `SharedFlow` element, a `Flow` parameter, a `List`, `Set` or `Map` (nested, as a map key, in
a lambda payload), a `Result<T>`, `Result<T?>` or `Result<List<T>>`, and as `Any`, in both directions.
`Windows.Foundation.Uri` is the one mapped class: it crosses as `System.Uri`.

```kotlin
class Playlist {
  private val queued: MutableList<MediaSource> = mutableListOf()

  suspend fun fetch(url: String): MediaSource {
    yield()
    return add(url)
  }

  fun sources(): List<MediaSource> = queued.toList()

  fun stream(): Flow<MediaSource> = flow { queued.toList().forEach { emit(it) } }

  fun attempt(position: Int): Result<MediaSource> = runCatching { queued[position] }

  fun anything(position: Int): Any = queued[position]
}
```

```C#
MediaSource premiere = await playlist.FetchAsync(url);   // Task<MediaSource>
IReadOnlyList<MediaSource> sources = playlist.Sources();
MediaSource first = playlist.Attempt(0);                 // throws when Kotlin's Result failed
object any = playlist.Anything(0);                       // the projected MediaSource, not an opaque box
```

The awaited `AdaptiveMediaSource.createFromUriAsync` crosses this way (`Studio.OpenSourceAsync`), and
cancelling the C# `CancellationToken` cancels the WinRT operation Kotlin is awaiting.

A `Set` element or `Map` key that C# crosses twice matches by COM identity, so `Set.contains` and
`Map.get` find it. A `null` element in a non-null list or set throws `ArgumentNullException` at the
parameter, before anything is queued.

A type parameter can be bounded by a WinRT interface or by a class C# leaves unsealed:
`fun <T : IBuffer> drink(bowl: T): T` is `T Drink<T>(T bowl) where T : IBuffer`. C# can't constrain by
a sealed class such as `MediaSource`, an enum or a struct, so that bound is dropped and reported as
`INFO_DROPPED_BOUND`.

A callback may carry two or more runtime-class payloads; each is released on every path, including
a payload read that throws before the lambda runs.

A value class over a runtime class binds as a `record struct` over the projected type, crossing as
the source's pointer, also inside a `List`. It does not yet cross at `suspend`, `Flow`, `Result`, `Any` or
extension positions. The generated struct is experimental, and `default(Reel)` has no source, so
it throws `ArgumentException` before anything crosses.

```kotlin
value class Reel(val source: MediaSource) {
  fun path(): String = source.uri?.path.orEmpty()
  fun recut(other: MediaSource): Reel = Reel(other)
}
```

An interface or abstract member that names such a value class is Windows-only, like any member that
names a WinRT type, and so is the `INugetBridgeable<I>` conformance of a generic interface with a
runtime-class slot. A C# class cannot implement an interface whose slot names the value class
(`SKIPPED_UNIMPLEMENTABLE_INTERFACE`).

A doc comment link to a Windows-only type renders as `<c>` instead of `<see cref>`, so the
documentation of the common surface compiles on every target.

## Experimental opt-in

Every generated member that names a WinRT type carries
`[Experimental("KNNUGETWINRT001")]`; a WinRT parameter marks its method or constructor, and each
member of a C# 14 `extension` block is marked on its own. Members with no WinRT type are not marked.
Opt in once per project:

```xml
<PropertyGroup>
  <NoWarn>$(NoWarn);KNNUGETWINRT001</NoWarn>
</PropertyGroup>
```

The API is outside the 1.0.0 stability guarantee.

## What a consumer without the Windows projection sees

The WinRT members of a package live in the same `net10.0` file as everything else, behind a gate
that only a `net10.0-windows10.0.<build>.0` consumer satisfies. `net10.0` on any OS, and
`net10.0-windows` below the gate build, get the members every target exports and none of the WinRT
ones, and none of the byte-array helpers that a WinRT struct alone needs. See
[`winrt { }`](nuget-dsl.md#winrt-superset).

A WinRT member on a class the other targets also have (`expect`/`actual`) is gated alone; the rest of
the class stays.

- **`await using`.** A class is `IAsyncDisposable` where it has an async member. If all of those
  return WinRT types, it is plain `IDisposable` for a consumer without the projection.
- **An override of an abstract member** that narrows its return to a WinRT type is still there
  without the projection, under the base's signature, and throws `PlatformNotSupportedException`.
- **A subclass that is the first to have an async member on the other targets**, below a base whose
  async members are all WinRT ones, can't be packed with them. Give the base an async member every
  target has.

## Types outside the Windows SDK {id="types-outside-the-windows-sdk"}

A type from another WinRT projection, such as `Microsoft.UI` from the Windows App SDK, crosses once
you declare the NuGet package that projects its namespace. A declared type crosses exactly like a
Windows SDK one, of every kind: runtime class, interface, enum, struct and delegate.

```kotlin
nuget {
  winrt {
    projection(namespace = "Microsoft.UI", packageId = "Microsoft.WindowsAppSDK", version = "1.6.250205002")
  }
}
```

```kotlin
class Panel(val button: Button) {   // microsoft.ui.xaml.controls.Button
  fun press(next: Button): Boolean = next.isOpen
  fun visibility(): Visibility = error("none")
}
```

```C#
public Panel(global::Microsoft.UI.Xaml.Controls.Button button)
public bool Press(global::Microsoft.UI.Xaml.Controls.Button next)
public global::Microsoft.UI.Xaml.Visibility Visibility()
```

- The namespace covers itself and everything under it. `Windows.*` namespaces are refused, since every
  Windows consumer already has them. Declare a namespace once, with one version per package.
- A Windows consumer restores the package with yours. A consumer of a package that declares the Windows App SDK needs
  `EnableMsixTooling=true` in its project.
- Without the declaration the type skips with `SKIPPED_WINRT_UNDECLARED_PROJECTION`.
- `Microsoft.UI.Xaml` names that CsWinRT maps to a .NET type or leaves out of C#
  (`INotifyPropertyChanged`, `ICommand`, the `*Helper` classes) skip with
  `SKIPPED_WINRT_UNSUPPORTED_SHAPE` even when declared.
- A declared type is never skipped as `ABSENT` ([below](#types-your-c-cannot-name)).
- A wrong declaration surfaces when a task reads it, not when the build script evaluates. The
  compile check restores the package, so it needs network access.

Only the `io.github.compose-fluent` projection klibs are read, so the namespace must come from one
of them.

## Enums

A `kotlin-winrt` enum crosses as the CsWinRT enum at every position, as a cast in both directions and never a wrapper. It is experimental and Windows-only like the rest. That covers properties, constructor parameters, parameters and returns, nullable ones, `List`, `Set` and `Map` (nullable elements too), `suspend`, `Flow` in and out, `StateFlow`, `MutableStateFlow`, `Result`, `Any`, lambdas both ways, and a stored listener.

```kotlin
class Checkup(var verdict: ChainValidationResult) {
  var attributes: FileAttributes = FileAttributes.Normal

  fun fromRaw(raw: Int): ChainValidationResult = ChainValidationResult(raw)
  fun combine(first: FileAttributes, second: FileAttributes): FileAttributes = first or second
  fun history(): List<ChainValidationResult> =
    listOf(ChainValidationResult.Success, ChainValidationResult.Revoked, ChainValidationResult(99))
}
```

```C#
public global::Windows.Security.Cryptography.Certificates.ChainValidationResult FromRaw(int raw)
// ... Native_FromRaw(...) then:
return (global::Windows.Security.Cryptography.Certificates.ChainValidationResult)(nativeResult);
```

A flags enum such as `FileAttributes` (`u4`) crosses as a `uint`-backed enum and keeps combined bits. A raw value with no name survives both ways: `checkup.FromRaw(99)` is `(ChainValidationResult)99`. A data class with an enum component stays an ordinary handle; only its enum member is Windows-only. A value class over an enum binds too. Bit 31 of a flags enum survives every position, `Any`, a list and a `Flow` included.

`Any` carries a `kotlin-winrt` enum as the C# enum only where a bound member of the module names that enum; otherwise it arrives as an opaque Kotlin object. A runtime class or interface crosses `Any` as itself once the module reaches any WinRT type.

Three enum shapes skip: an enum missing from the plugin's name table (`SKIPPED_WINRT_UNNAMED_TYPE`), one outside the Windows SDK projection and not declared, such as `Microsoft.UI.Xaml.Visibility` (`SKIPPED_WINRT_UNDECLARED_PROJECTION`), and one without an `Int` or `UInt` `abiValue` (`SKIPPED_WINRT_UNSUPPORTED_SHAPE`; no Windows SDK enum has that shape). If the name table and the enum's own `@WindowsRuntimeType` signature disagree, the build fails with an error naming both names.

## Structs

A blittable `kotlin-winrt` struct crosses as the CsWinRT struct, by value, at every position an enum does, plus data class components, extension receivers, a value class over a struct and interface members. A struct is a copy: it has no identity, no owner and nothing to dispose. Members that take or return one are experimental and Windows-only like the rest.

```kotlin
class Perch(var spot: Point) {
  var window: SizeInt32 = SizeInt32(640, 480)
  var lastNap: MediaTimeRange? = null

  fun grow(size: SizeInt32): SizeInt32 = SizeInt32(size.width * 2, size.height + 1)
  fun nap(): MediaTimeRange = MediaTimeRange(1500.milliseconds, 2750.milliseconds)
  fun sizes(): List<SizeInt32> = listOf(SizeInt32(1, 2), SizeInt32(3, 4))
  fun distinctSizes(): Set<SizeInt32> = setOf(SizeInt32(1, 2), SizeInt32(1, 2), SizeInt32(5, 6))
  suspend fun later(): SizeInt32 = SizeInt32(13, 14)
}
```

```C#
public global::Windows.Graphics.SizeInt32 Grow(global::Windows.Graphics.SizeInt32 size)
public global::Windows.Media.MediaTimeRange Nap()
public IReadOnlyList<global::Windows.Graphics.SizeInt32> Sizes()
```

`perch.DistinctSizes()` returns two sizes, because Kotlin and C# both compare these structs by value. A Kotlin `Duration` field is a `TimeSpan`. Nullable structs, `Map` keys and values, `Flow`, `StateFlow`, `MutableStateFlow`, `Result`, `Any` and lambdas in both directions all carry the struct too.

The C# name is the WinRT name under `global::`. The seven `Windows.Foundation.Numerics` structs (`Matrix3x2`, `Matrix4x4`, `Plane`, `Quaternion`, `Vector2`, `Vector3`, `Vector4`) are `System.Numerics.<name>`, because that is what CsWinRT projects them as.

A struct parameter with a Kotlin default stays a parameter, and a nullable one takes `KotlinOptional<Point?>`. That holds for constructors and a data class's `Copy`. A `suspend` function keeps a defaulted struct parameter required. An extension property on a struct receiver binds like an extension function, a nullable receiver included:

```kotlin
val Point.horizontal: Float get() = x
val Point?.hasLocation: Boolean get() = this != null
```

Only a struct whose fields are all plain numbers can cross. The admitted fields are the integer types, `Float`, `Double`, `Boolean`, an enum, a `Duration` (`TimeSpan`) and a nested struct that passes the same test. A string, `IReference`, object, `Char` or GUID field, or a nested `DateTime`, `HResult` or `EventRegistrationToken`, refuses the whole struct with `SKIPPED_WINRT_NON_BLITTABLE_STRUCT`. In the 19041 SDK that is 5 of the 91 value structs: `ProfileUsage`, `StorePackageUpdateStatus`, `AccessListEntry`, `SortEntry` and `HttpProgress`. Expose the fields you need as separate members instead.

`Any` carries a struct as the C# struct only where a bound member of the module names that struct; otherwise it arrives as an opaque Kotlin object, as an enum does.

The other struct shapes skip with the codes in [What skips today](#what-skips-today): an API contract marker such as `Windows.Foundation.FoundationContract` has no fields (`SKIPPED_WINRT_UNSUPPORTED_SHAPE`), one outside `Windows.*` with no declared projection, or under `Windows.UI.Xaml`, (`SKIPPED_WINRT_UNDECLARED_PROJECTION`), and a struct that is itself nullable (`SortEntry?`) skips with the same code as the struct, not a generic nullable warning. The same holds for a nullable enum, interface or runtime class that is refused.

## Delegates

A non-generic `kotlin-winrt` delegate (a Kotlin `fun interface` such as `TimerElapsedHandler` or `DeferralCompletedHandler`) crosses as the CsWinRT delegate type, at a parameter, a return (`Result<D>` too) and a property. That holds on classes, objects, companions, constructors, top-level functions, extensions, interfaces (a C# implementation included), abstract and sealed classes, data classes, enum members and value class member results, and on `suspend` and `Flow`-returning members that take a delegate. Nullable delegates cross too, and a defaulted nullable one is `KotlinOptional<D?>`. Members are experimental and Windows-only like the rest.

```kotlin
class Feeder(private val onServed: DeferralCompletedHandler?) {
  var onElapsed: TimerElapsedHandler? = null

  /** WinRT keeps [handler] until the one-shot timer fired; Kotlin keeps nothing. */
  fun schedule(handler: TimerElapsedHandler, delayMillis: Int) {
    ThreadPoolTimer.createTimer(handler, delayMillis.milliseconds)
  }

  /** A Kotlin-made handler C# gives to its own `ThreadPoolTimer`. */
  fun counter(): TimerElapsedHandler = TimerElapsedHandler { ticks++ }
}
```

```C#
public void Schedule(global::Windows.System.Threading.TimerElapsedHandler handler, int delayMillis)
public global::Windows.System.Threading.TimerElapsedHandler Counter()
```

A C# handler passed to Kotlin can be kept by WinRT after the call returns, as `ThreadPoolTimer.createTimer` and `createPeriodicTimer` do. C# can also invoke or hand on a handler Kotlin made. A delegate with a result (`PerceptionStartFaceAuthenticationHandler`) and one with payloads cross like a [lambda](lambdas-and-callbacks.md) with the same payloads; arity 0 to 3.

Identity is not preserved: a C# delegate that goes into Kotlin and comes back out is a new delegate, and passing the same one twice gives Kotlin two handlers. So an `addTick(handler)` and `removeTick(handler)` pair binds as two plain methods, and the second can't find what the first stored. Take a Kotlin lambda instead (`addTick(listener: () -> Unit)`), which gives C# an [`IDisposable`](lambdas-and-callbacks.md), or return a token from the first.

Nothing is disposed by hand. A C# delegate lives until Kotlin or WinRT drops it, and a Kotlin delegate lives until C# collects its delegate. A kept C# handler that captures its own C# owner keeps that owner alive until the handler is replaced or the owner is disposed, the same rule as a [stored C# lambda](lambdas-and-callbacks.md#kotlin-c-lambda-properties-and-returns). Invoking a returned delegate after its target was disposed throws `ObjectDisposedException`.

A member over an SDK type that CsWinRT marks `[Obsolete]` (the perception delegates above) binds and compiles like any other; your own use of that type still warns.

These shapes skip with `SKIPPED_WINRT_UNSUPPORTED_SHAPE`, and the warning names the delegate and the reason:

- a delegate inside a collection, as a lambda payload or result, as an extension receiver, or as a `suspend` or `Flow` result or element;
- a delegate of more than three parameters, or whose parameter or result has no crossing (`WorkItemHandler` takes a `WinRTAsyncActionReference`);
- a generic delegate such as `TypedEventHandler<,>`, and a delegate whose signature names itself.

A delegate your C# cannot name skips with `SKIPPED_WINRT_HIDDEN_FROM_CSHARP` (`ACTIVATION` or `ABSENT`, see [Types your C# cannot name](#types-your-c-cannot-name)). A position that a plain Kotlin lambda is refused at stays refused for a delegate.

A Kotlin-made delegate that throws when C# invokes it throws in C#, as any Kotlin call does.

One known limit, shared with plain Kotlin lambdas:

- A C# exception thrown in a handler that WinRT invoked stays referenced from that thread until the next crossing on it clears it.

## WinRT failures

A WinRT failure thrown in Kotlin reaches C# as the exception CsWinRT gives a C# caller of the same API, on every branch, the plain `net10.0` floor included. The exception carries Kotlin's message (not the one CsWinRT would format), `HResult` set to the code, and the cause chain as inner exceptions; a mapped cause keeps the chain below it. The Kotlin type and stack trace are in `Data["KotlinType"]` and `Data["KotlinStackTrace"]`. This holds for a sync member, `suspend` and `Flow`. A stale restricted error info left on the thread is never consulted, and a non-failure code (0, 1) stays the generic `KotlinException`.

A reference Kotlin released itself (`WinRTObjectDisposedException`, no code) is treated as `RO_E_CLOSED`. A WinRT failure as the cause of an `IllegalStateException` is a `KotlinInvalidOperationException` whose `InnerException` is the mapped one.

| HRESULT | C# exception |
|---|---|
| `RO_E_CLOSED` 0x80000013 | `ObjectDisposedException` |
| `E_BOUNDS` 0x8000000B | `ArgumentOutOfRangeException` |
| 0x8000000C, 0x8000000D, 0x8000000E, 0x80000018, 0x80073D54, 0x80131509 | `InvalidOperationException` |
| 0x80004003 | `NullReferenceException` |
| 0x80004001 | `NotImplementedException` |
| 0x80070005 | `UnauthorizedAccessException` |
| 0x80070057 | `ArgumentException` |
| 0x80004002 | `InvalidCastException` |
| 0x8007000E | `OutOfMemoryException` |
| 0x80070032 | `NotSupportedException` |
| 0x80070216 | `ArithmeticException` |
| 0x800700CE | `PathTooLongException` |
| 0x80070002 | `FileNotFoundException` |
| 0x80070026 | `EndOfStreamException` |
| 0x80070003 | `DirectoryNotFoundException` |
| 0x800703E9 | `StackOverflowException` |
| 0x8007000B | `BadImageFormatException` |
| 0x800704C7 | `OperationCanceledException` |
| 0x800705B4 | `TimeoutException` |
| any other failure code, such as 0x8007139F | `COMException`, code kept in `HResult` |

The list follows CsWinRT's own mapping, minus its XAML-specific codes.

```C#
var stream = new InMemoryRandomAccessStream();
stream.Dispose();
var thrown = Assert.Throws<ObjectDisposedException>(() => Faults.SizeOf(stream));
// thrown.HResult == 0x80000013
```

## Ownership and identity

Each crossing hands over one reference and the receiving side releases it, also when a later
argument throws. A runtime class keeps its identity both ways: an object C# passes in comes back as
the same C# object, and Kotlin sees its own instance when it gets its own object back. A
`System.Uri` has no identity, because every crossing makes a new `Windows.Foundation.Uri`; compare
by value. `null!` at a non-null position throws `ArgumentNullException` before anything reaches
Kotlin.

Each side owns its own reference. Disposing the Kotlin `Clip` releases Kotlin's hold and never
closes the shared `MediaSource`: C# can go on playing it after both collectors have run.

`Dispose()` on the WinRT object itself is different. It's WinRT's own `Close`, and there's one
object, so C# closing the `MediaSource` closes it for Kotlin too. Kotlin then reads its `state` as
`Closed` and its `reset()` throws. Dispose the source when nothing on either side needs it any more,
or leave it to the collectors.

If Kotlin has already closed a WinRT object and hands it to C# (a returned or `Result` value, a
`suspend` result, a `Flow` element, a collection element or `Any`), the call fails in C# with
Kotlin's "disposed" exception instead of aborting the process. A `suspend` lambda that receives
several WinRT payloads releases the ones it already took when a later payload cannot be read.

A `Flow` of WinRT objects holds each queued element until you read it. Disposing the enumerator
drops an element it queued but never handed out, so an unread object is not kept alive by a
disposed enumerator.

## Playing an authenticated stream

A library can keep the credential and the certificate exception in Kotlin, and give C# a source
that plays anywhere a `MediaSource` does. Every request the player makes goes out on Kotlin's
`HttpClient`: manifests, nested playlists, keys and segments, for HLS and DASH.

```kotlin
suspend fun open(url: String, header: String, value: String): Clip {
  val filter = HttpBaseProtocolFilter()
  filter.ignoreUntrusted()
  val client = HttpClient(filter)
  client.defaultRequestHeaders!!.append(header, value)

  val result = AdaptiveMediaSource.createFromUriAsync(Uri(url), client).await()
  check(result.status == AdaptiveMediaSourceCreationStatus.Success) { "${result.status}" }
  return Clip(MediaSource.createFromAdaptiveMediaSource(result.mediaSource!!))
}

// `kotlin-winrt` 0.1.0 can't `add` an enum to a WinRT list, so append the raw value.
private fun HttpBaseProtocolFilter.ignoreUntrusted() {
  val errors = ignorableServerCertificateErrors as IWinRTObject
  (errors.nativeObject as WinRTVectorReference)
    .append(RawAddress(ChainValidationResult.Untrusted.abiValue.toLong()))
}
```

```C#
using Clip clip = await Library.OpenAsync(url, "X-Session", token, cancellationToken);
mediaPlayer.Source = clip.Source;   // Windows.Media.Core.MediaSource
```

- The plain `ignorableServerCertificateErrors.add(...)` throws `E_INVALIDARG` in `kotlin-winrt`
  0.1.0 ([kotlin-winrt#31](https://github.com/compose-fluent/kotlin-winrt/issues/31)). Go back to it
  once you build against a release with the fix.
- Windows remembers an accepted certificate for the whole process. Once one filter ignores
  `Untrusted` for a host and port, every WinRT client in that process accepts it there.

## Interfaces

A non-generic `kotlin-winrt` interface (`IBuffer`, `IMediaPlaybackSource`) crosses at every position a runtime class does, as the CsWinRT projected interface over the same COM object. Its members are `[Experimental("KNNUGETWINRT001")]` and Windows-only, like a runtime class.

```kotlin
private class Bowl(override val capacity: UInt) : IBuffer {
  override var length: UInt = 0u
}

class Pantry(capacity: Int) {
  private val bowl: IBuffer = Bowl(capacity.toUInt())

  fun bowl(): IBuffer = bowl
  fun isOwnBowl(candidate: IBuffer): Boolean = candidate === bowl
  fun capacityOf(candidate: IBuffer): Int = candidate.capacity.toInt()
}
```

```C#
public global::Windows.Storage.Streams.IBuffer Bowl()
public bool IsOwnBowl(global::Windows.Storage.Streams.IBuffer candidate)
```

A Kotlin class that implements the interface can be returned or passed at an interface-typed position. C# gets a CsWinRT object that casts to the interface, the same C# object on every crossing of the same Kotlin object, and handing it back gives Kotlin its own instance (`===`). A projected runtime class at an interface position arrives as the real class: `Buffer` for `IBuffer`, `MediaSource` for `IMediaPlaybackSource`.

A C# class that implements the projected interface can be passed into Kotlin. Kotlin reads and writes through it, and handing it back gives C# the very object. Declare it `partial`, as CsWinRT's source generator wants:

```C#
private sealed partial class Tray(uint capacity) : IBuffer
{
    public uint Capacity => capacity;
    public uint Length { get; set; }
}

var tray = new Tray(40);
pantry.CapacityOf(tray);          // 40, read by Kotlin through the interface
Assert.Same(tray, pantry.Echo(tray));
```

The class has to expose the interface on its COM vtable. A parameterless `[WinRTExposedType]` does not; the `partial` class above does, and a class it is nested in has to be `partial` too.

With `PublishAot`, CsWinRT 2.x builds that vtable only when your project references XAML controls or is a WinRT component, and gives no warning otherwise. The class then reaches Kotlin without its interface and the call throws `InvalidCastException`. Turn it on in the project:

```xml
<PropertyGroup>
  <CsWinRTAotOptimizerEnabled>Auto</CsWinRTAotOptimizerEnabled>
</PropertyGroup>
```

A .NET list you give to a WinRT API needs a vtable too. Use `new List<string> { "oreo" }`, not `["oreo"]`: the compiler's own type behind a collection expression never gets one.

If Kotlin is handed a C# object that does not implement the interface, the call throws an `InvalidCastException` in C# (`E_NOINTERFACE`, with the Kotlin exception attached) instead of aborting the process. That holds at every position, including the first of two `suspend` arguments and a `suspend` or `Flow` extension receiver, and the call's other arguments are released.

Kotlin may keep a C# implementation it was given, so the Kotlin wrapper holds one COM reference until Kotlin's garbage collector runs. While Kotlin holds the wrapper, the same object crossing again at the same interface is the same Kotlin value, so `Set.contains`, `Map.get` and an `add`/`remove` pair find it:

```C#
IBuffer bowl = new Windows.Storage.Streams.Buffer(8);
doorbell.AddBowl(bowl);
doorbell.RemoveBowl(bowl);        // finds the bowl it stored
```

Identity is per declared type. An object that crosses as `IBuffer` and again as `Buffer` is two Kotlin values, and so is one your Kotlin code also got from a WinRT API itself.

At an `Any` position a Kotlin implementation arrives in C# as a Kotlin object, not as the interface, while a projected object arrives as its projected class.

An exported Kotlin class that implements a WinRT interface stays an ordinary class whose C# wrapper does not implement the interface (`SKIPPED_UNEXPORTED_SUPERTYPE`). Expose the value typed as the interface instead.

These interface shapes skip:

| Kotlin | Diagnostic |
|---|---|
| a WinRT type your C# cannot name: a runtime class's statics interface that is internal (`IAppInfoStatics`), or a type missing from a C# Windows SDK projection (`Windows.Devices.AllJoyn` types, `IStorageProviderUICommand`) | `SKIPPED_WINRT_HIDDEN_FROM_CSHARP` |
| `IClosable` (`kotlin-winrt` projects it with no `TYPE_HANDLE` or `wrap`), and any generic WinRT interface | `SKIPPED_WINRT_UNSUPPORTED_SHAPE` |
| an interface the plugin's name table does not list | `SKIPPED_WINRT_UNNAMED_TYPE` |
| a non-`Windows.*` interface with no declared projection (see [above](#types-outside-the-windows-sdk)) | `SKIPPED_WINRT_UNDECLARED_PROJECTION` |

## First WinRT calls from several threads

`kotlin-winrt` 0.1.0 fills its type registry from lazy initialization with no lock. If two threads make their first WinRT calls at the same time, the registry can be corrupted for the rest of the process: every later WinRT access then fails with "There was an error during file or class initialization" (`FileFailedToInitializeException`). Make the first WinRT calls from one thread. This is an upstream defect with a fix open in [kotlin-winrt#35](https://github.com/compose-fluent/kotlin-winrt/pull/35).

## What skips today

A skipped member is absent from the C# surface, the build still succeeds, and the warning names the
Kotlin type.

| Kotlin | Diagnostic |
|---|---|
| a value class over a runtime class as a `suspend` result or parameter, `Flow` element, `Result`, `Any`, or in a C#-implemented slot | `SKIPPED_WINRT_UNSUPPORTED_SHAPE` |
| a `Map` with a nullable runtime-class key (a .NET dictionary has no null key) | `SKIPPED_UNSUPPORTED_INPUT` or `SKIPPED_UNSUPPORTED_RETURN` |
| `value class MaybeReel(val source: MediaSource?)`, a nullable handle underlying | `SKIPPED_UNSUPPORTED_TYPE` |
| a top-level extension over a value class over a runtime class | `SKIPPED_UNSUPPORTED_TYPE` |
| a class of yours that subclasses a runtime class or implements `IWinRTObject`, and a `kotlin-winrt` declaration an `include(...)` or `admit(...)` reaches | `SKIPPED_WINRT_UNSUPPORTED_SHAPE` |
| a generic WinRT type at any position, or a WinRT delegate where it cannot cross, see [Delegates](#delegates) | `SKIPPED_WINRT_UNSUPPORTED_SHAPE` |
| a projection type the plugin's name table does not list | `SKIPPED_WINRT_UNNAMED_TYPE` |
| a WinRT type of any kind that the consumer's C# cannot name, see [Types your C# cannot name](#types-your-c-cannot-name) | `SKIPPED_WINRT_HIDDEN_FROM_CSHARP` |
| a type outside `Windows.*` (`Microsoft.UI`) with no declared projection, or in `Windows.UI.Xaml` | `SKIPPED_WINRT_UNDECLARED_PROJECTION` |
| a Kotlin interface C# implements, with a slot over a value class over a runtime class | `SKIPPED_UNIMPLEMENTABLE_INTERFACE` |

A position that cannot cross is named by its wire: `SKIPPED_WINRT_UNSUPPORTED_SHAPE` for a WinRT type, and for a bound C# interface `SKIPPED_BOUND_TYPE_POSITION`, or `SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE` when Kotlin cannot implement the interface so it cannot go out. The generic input, return and property codes stay only for a nullable map key and a nullable handle underlying.

The warnings are listed in the [Forward overview](forward-overview.md#where-these-messages-appear).

## Types your C# cannot name {id="types-your-c-cannot-name"}

`kotlin-winrt` projects every Windows SDK type, but a C# projection does not always contain or expose the same ones. A member over a type your C# cannot name is skipped with `SKIPPED_WINRT_HIDDEN_FROM_CSHARP`, and the warning gives one of two reasons, whatever the type's kind (runtime class, interface, enum or delegate). No Windows SDK struct is marked today, so a struct skips only with its own codes above:

- `ACTIVATION`: a runtime class's statics or factory interface, which CsWinRT may make internal (`IAppInfoStatics`).
- `ABSENT`: a `Windows.*` type that is not public in both C# projections the package compiles against, the CsWinRT 2 reference for Windows SDK build 19041 (`Microsoft.Windows.SDK.NET.Ref` `10.0.19041.57`) and the CsWinRT 3 reference. Examples are the `Windows.Devices.AllJoyn` types (gone from the CsWinRT 3 reference) and `IStorageProviderUICommand` (newer than 19041).

Both are decided at build time from data the plugin ships, so no .NET SDK or network access is involved and every host skips the same members. `Windows.Foundation.Uri` is never marked, because it crosses as `System.Uri`. A type from a declared non-`Windows.*` projection is never marked either.

Limits:

- A type missing from only one of the two projections is skipped for both, so a member that would compile on one branch is still absent.
- With `minWindowsSdkBuild` above 19041, types added to the SDK after 19041 are still skipped, though your C# can name them.
- With `minWindowsSdkBuild` below 19041, a type newer than the build you target still fails the C# compile check (`nugetCompileInterop`, `CS0234`). Raise the floor or do not export a member over it.

## Limits

- `admit(...)` or `include(...)` of a `kotlin-winrt` package never wraps a WinRT type: the declaration is declined with `SKIPPED_WINRT_UNSUPPORTED_SHAPE`, and it still crosses as its CsWinRT type. Drop the entry that names it.
- A class of yours that subclasses a runtime class, or implements `IWinRTObject`, skips with `SKIPPED_WINRT_UNSUPPORTED_SHAPE`. Expose it as the projected class (`val fancy: Button`), and C# gets your object as that class, or expose a plain Kotlin class instead.
- A value class over a runtime class crosses inside a `List` but not at `suspend`, `Flow`, `Result` or `Any` yet; the member skips.
- A bound C# interface on the GCHandle wire has no equality across crossings: a C# object that crosses into Kotlin twice is two unequal Kotlin proxies, so `Set.contains` and `Map.get` on a crossed key miss. Compare by a domain key, as `Granary.isHoused` does by name. A `kotlin-winrt` object is not affected. See [the bridgeable subset](bridgeable-subset.md#bound-interface-identity).
- Under a single Windows producer, an interface whose members are all WinRT stays as an empty
  interface on the `net10.0` floor.
- A member over a Windows SDK type that a C# projection lacks skips; see [Types your C# cannot name](#types-your-c-cannot-name) for the two reasons and their limits.
- `win-x64` is the only Windows target. Kotlin/Native has no Windows arm64 target.
