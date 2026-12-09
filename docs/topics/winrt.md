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
- Keep `mavenCentral()` (or another repository that serves `kotlinx-metadata-klib` 0.0.6) in the
  build's repositories. The plugin resolves the metadata reader from there when it reads the
  projection's type names ([`nugetExtractWinRTNames`](gradle-tasks.md#nugetextractwinrtnames)).
- A C# consumer targets `net10.0-windows10.0.<build>.0`. See
  [`winrt { }`](nuget-dsl.md#winrt-superset) for which build and for what everyone else sees.
- Opt in to the experimental marker (below).

## Where a runtime class crosses

A runtime class crosses wherever a Kotlin signature can carry it, nullable or not: parameters,
returns and constructor parameters, properties (class, `object`, top-level, data class, sealed,
extension), interface members and C#-implemented interface slots, value class members and secondary
constructors, defaulted parameters, extension receivers, lambda payloads and results, and
companions. `Windows.Foundation.Uri` is the one mapped class: it crosses as `System.Uri`.

A callback may carry two or more runtime-class payloads; each is released on every path, including
a payload read that throws before the lambda runs.

A value class over a runtime class binds as a `record struct` over the projected type, crossing as
the source's pointer. The generated struct is experimental, and `default(Reel)` has no source, so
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
ones. A WinRT member on a class the other targets also have (`expect`/`actual`) is gated alone;
the rest of the class stays. See [`winrt { }`](nuget-dsl.md#winrt-superset).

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

Three enum shapes skip: an enum missing from the plugin's name table (`SKIPPED_WINRT_UNNAMED_TYPE`), one outside the Windows SDK projection such as `Microsoft.UI.Xaml.Visibility` (`SKIPPED_WINRT_UNDECLARED_PROJECTION`), and one without an `Int` or `UInt` `abiValue` (`SKIPPED_WINRT_UNSUPPORTED_SHAPE`; no Windows SDK enum has that shape). If the name table and the enum's own `@WindowsRuntimeType` signature disagree, the build fails with an error naming both names.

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
closes the shared `MediaSource`.

## What skips today

A skipped member is absent from the C# surface, the build still succeeds, and the warning names the
Kotlin type.

| Kotlin | Diagnostic |
|---|---|
| a runtime class, or a value class over one, as a `suspend` result or parameter, `Flow` element, `Result` or collection element | `SKIPPED_WINRT_UNSUPPORTED_SHAPE` |
| a collection of a runtime class in a lambda payload or result | `SKIPPED_UNSUPPORTED_INPUT` or `SKIPPED_UNSUPPORTED_RETURN` |
| a top-level extension over a value class over a runtime class | `SKIPPED_UNSUPPORTED_TYPE` |
| a class of yours that subclasses a runtime class or implements `IWinRTObject`, and a `kotlin-winrt` declaration an `include(...)` or `admit(...)` reaches | `SKIPPED_WINRT_UNSUPPORTED_SHAPE` |
| a WinRT interface, enum, struct or delegate, or a generic WinRT type, at any position | `SKIPPED_WINRT_UNSUPPORTED_SHAPE` |
| a projection type the plugin's name table does not list | `SKIPPED_WINRT_UNNAMED_TYPE` |
| a type outside `Windows.*` (`Microsoft.UI`), or in `Windows.UI.Xaml` | `SKIPPED_WINRT_UNDECLARED_PROJECTION` |
| a Kotlin interface C# implements, with a `suspend`, `Flow`, collection or value class slot over a runtime class | `SKIPPED_UNIMPLEMENTABLE_INTERFACE` |

The warnings are listed in the [Forward overview](forward-overview.md#where-these-messages-appear).

## Limits

- A runtime class at an `Any` position does not skip: the signature binds as `object`, and the value crosses as an opaque Kotlin object, not the projected type, until the `Any` position is carried.
- `admit(...)` or `include(...)` of a `kotlin-winrt` package never wraps a WinRT type: the declaration is declined with `SKIPPED_WINRT_UNSUPPORTED_SHAPE`, and it still crosses as its CsWinRT type. Drop the entry that names it.
- A class of yours that subclasses a runtime class, or implements `IWinRTObject`, skips with `SKIPPED_WINRT_UNSUPPORTED_SHAPE`. Expose the projected class or a plain Kotlin class instead.
- A value class over a runtime class does not cross inside a collection, `suspend`, `Flow` or `Result` yet; the member skips.
- Under a single Windows producer, an interface whose members are all WinRT stays as an empty
  interface on the `net10.0` floor.
- A projection substituted by an included build under another name yields unnamed types, so every
  member using one skips with `SKIPPED_WINRT_UNNAMED_TYPE`.
- Adding an ignorable certificate error to `HttpBaseProtocolFilter` from Kotlin fails with
  `E_INVALIDARG` in `kotlin-winrt` 0.1.0
  ([kotlin-winrt#31](https://github.com/compose-fluent/kotlin-winrt/issues/31)), so a self-signed
  HTTPS source cannot be built in Kotlin yet.
- `win-x64` is the only Windows target. Kotlin/Native has no Windows arm64 target.
