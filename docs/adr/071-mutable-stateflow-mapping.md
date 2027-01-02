# ADR-071: `MutableStateFlow<T>` mapping: settable `.Value` via `KotlinMutableStateFlow<T> : KotlinStateFlow<T>`, an ordinary forward-direction setter export (not Phase 7)

## Status

Accepted

## Context

ADR-065 mapped `StateFlow<T>` to `KotlinStateFlow<T> : KotlinFlow<T>` with a synchronous, get-only
`T Value { get; }`. It folded `MutableStateFlow<T>` into that same read-only mapping and deferred the
write:

> **Settable `.Value`** (true `MutableStateFlow<T>` write): needs a C#→Kotlin value-**setter**
> export (a reverse-direction write of `T` into `stateFlow.value`), which is a Phase 7 bidirectional
> concern, not a forward-only mapping.
> See [ADR-065](065-stateflow-mapping.md), "Deferred"; repeated verbatim at ROADMAP.md:115.

**That rationale is wrong, and correcting it is the first job of this ADR.**

### This is not Phase 7. It is ordinary forward-direction parameter marshalling.

Phase 7 ("Bidirectional support (C# → Kotlin)", ROADMAP.md:131-143) is about *control* flowing from
Kotlin into C#: delegates, `Marshal.GetFunctionPointerForDelegate`, `GCHandle`, stored callbacks,
interface bridging (ADR-036, ADR-037, ADR-039). None of that is involved in writing a value into a
`MutableStateFlow`. The call still originates in C#, still enters Kotlin through a `@CName` export,
and still returns to C#. The `T` travels as an ordinary **input parameter**, exactly like the
parameter of any generated method or `var` property setter.

The repository already does this, today, in the shipped StateFlow test suite:

- **Verified-in-repo**, `test-library/.../CatMoodTracker.kt:60-62`:
  ```kotlin
  fun setMood(newMood: String) {
    _mood.value = newMood
  }
  ```
- **Verified-in-repo**, `IntegrationTests/StateFlowTests.cs:57`: `tracker.SetMood("zoomies");`

That is a C#-originated write of a `String` into a Kotlin `MutableStateFlow.value`, crossing the C
ABI as an ordinary method parameter, passing today. The only thing missing is that the write is
spelled as a hand-written Kotlin method instead of being generated from the declared
`MutableStateFlow<T>` member. **No new bridge machinery of any kind is required.**

The generic setter machinery also already exists and is already exercised for every ordinary `var`
property. **Verified-in-repo**, `ForwardPropertyKotlinEmitter.kt:123-146` (`addSetter`) emits

```kotlin
@CName("cat_set_name")
fun export_cat_set_name(handle: COpaquePointer, value: String, errorOut: COpaquePointer?) {
  try {
    handle.asStableRef<Cat>().get().name = value
  } catch (e: Throwable) { /* errorOut = StableRef.create(buildError(e)) */ }
}
```

and `ForwardPropertyKotlinEmitter.kt:182-205` (`valueExpression` / `kotlinInputType`) already covers
every input shape this ADR needs: `Primitive` and `Char` and `String` pass by value; `Enum` passes as
`Int`; `ObjectHandle` passes as `COpaquePointer` and is unwrapped with
`value.asStableRef<Cat>().get()`; `Nullable(ObjectHandle)` as a nullable pointer. A
`MutableStateFlow` write is that same emitter's assignment with `.value` spliced into the access
expression.

**The boundary where the "reverse" framing would actually have bitten** is narrower than ADR-065
claimed, and this ADR routes around it rather than into it: a *generic, handle-keyed* setter (one
shared export taking the `MutableStateFlow<*>` handle plus a boxed `Any` value) would need a C#-side
generic `ToHandle<T>` and an unchecked Kotlin-side cast. That shape is required only for the
ADR-068 `suspend fun`-returning variant, and is deferred (see Alternative 3 and Deferred scope).

### What Kotlin's `MutableStateFlow` actually guarantees

**Verified** from `kotlinx.coroutines` source
([`StateFlow.kt`](https://github.com/Kotlin/kotlinx.coroutines/blob/master/kotlinx-coroutines-core/common/src/flow/StateFlow.kt),
fetched during this research):

```kotlin
public interface MutableStateFlow<T> : StateFlow<T>, MutableSharedFlow<T> {
    /**
     * Setting a value that is [equal][Any.equals] to the previous one does nothing.
     * This property is **thread-safe** and can be safely updated from concurrent coroutines
     * without external synchronization.
     */
    public override var value: T
    public fun compareAndSet(expect: T, update: T): Boolean
}
```
(lines 158-181)

and the implementation (lines 321-344):

```kotlin
set(value) { updateState(null, value ?: NULL) }
override fun compareAndSet(expect: T, update: T): Boolean = updateState(expect ?: NULL, update ?: NULL)

private fun updateState(expectedState: Any?, newState: Any): Boolean {
    synchronized(this) {
        val oldState = _state.value
        if (expectedState != null && oldState != expectedState) return false
        if (oldState == newState) return true   // <- calls Any.equals on the OLD value
        _state.value = newState
        ...
```

Three consequences that shape the design, all **verified from that source**:

1. The setter is `synchronized` and explicitly documented thread-safe from concurrent callers.
2. The setter **invokes `Any.equals` on the previous value** (line 332). A user `equals` that throws
   makes the `value` setter throw. So the setter export is not provably non-throwing, unlike
   ADR-065's `_value` *getter*, and must carry `errorOut`.
3. `update { }` / `updateAndGet { }` are **inline extension functions** (lines 197-237) implemented
   as a `compareAndSet` retry loop, not interface members. They are not exportable as-is.

### How other interop targets surface a settable observable value

#### SKIE (Touchlab): the closest precedent, and **verified from source this session**

ADR-065 listed "`SkieSwiftMutableStateFlow<T>` exposes a settable `value`" as *inferred, not
verified*. It is now **verified**, from SKIE's own acceptance-test fixture
(`SKIE/acceptance-tests/functional/src/test/resources/tests/coroutines/flow/mapping/subtypes/mutablestateflow/nonnull/_.swift`,
retrieved via `gh api repos/touchlab/SKIE/contents/...`):

```swift
func sum(flow: SkieSwiftMutableStateFlow<KotlinInt>) async throws -> Int32 { ... }

try! await AKt.flow.emit(value: KotlinInt(1))
let sum1 = AKt.flow.value
AKt.flow.value = KotlinInt(2)               // <-- settable `value`
let emitResult = AKt.flow.tryEmit(value: KotlinInt(3))
let cacheSum = AKt.flow.replayCache...
let subscriptionCount = AKt.flow.subscriptionCount.value
let setResult = AKt.flow.compareAndSet(expect: 3, update: 4)
```

So SKIE: (a) uses a **distinct type** `SkieSwiftMutableStateFlow<T>` rather than making
`SkieSwiftStateFlow<T>` settable, (b) surfaces the write as a **settable `value` property**, not a
`setValue` method, and (c) *additionally* exposes `compareAndSet`, `emit`, `tryEmit`, `replayCache`,
`subscriptionCount`. This ADR follows (a) and (b) and defers (c).

#### Kotlin/Native ObjC Export and Swift Export (official)

Unchanged from ADR-026/065's survey: neither treats any `Flow` type specially; a `MutableStateFlow`
appears as an opaque Kotlin object with no bridged `value`. *Inferred; no official StateFlow mapping
is documented for either.*

#### Java (JVM)

A Kotlin `var` in an interface compiles to a `getValue()`/`setValue()` pair, so Java sees
`flow.setValue(x)`. The write is an ordinary synchronous setter call, and only `collect` is hard,
the same data point ADR-065 recorded for the read. *Inferred (standard Kotlin-to-JVM property
lowering); not spiked.*

#### Kotlin/JS `@JsExport`

No `StateFlow`/`MutableStateFlow` support; developers hand-wrap. *Inferred, per ADR-026.*

#### .NET's own idiom, and the one place it disagrees

Rx.NET's `BehaviorSubject<T>` is the semantic analogue of `MutableStateFlow<T>`, and its `Value` is
**get-only**; writes go through `OnNext(T)`. **Verified** from
[`BehaviorSubject.cs`](https://github.com/dotnet/reactive/blob/main/Rx.NET/Source/src/System.Reactive/Subjects/BehaviorSubject.cs)
(fetched this session):

```csharp
public T Value
{
    get { lock (_gate) { CheckDisposed(); _exception?.Throw(); return _value; } }
}
```

That is a real counter-datapoint, but it is a consequence of `BehaviorSubject<T>`'s `IObserver<T>`
conformance (`OnNext` already *is* the write path), not of a C# preference for methods over settable
properties. Elsewhere C# is unambiguous: mutable state on an observable object is a settable property
(every `INotifyPropertyChanged` view-model, every `ObservableProperty` in the MVVM Toolkit). Kotlin's
own spelling is `var value`, SKIE's is `value =`, and a settable `.Value` is what a C# developer
reading `KotlinMutableStateFlow<T>` in IntelliSense will expect. We take the settable property.

`INotifyPropertyChanged` remains deferred and out of scope (ROADMAP.md:120); this ADR does not
reopen it.

## Alternatives Considered

### 1. `KotlinMutableStateFlow<T> : KotlinStateFlow<T>` with a `new`-shadowed settable `Value` (chosen)

A `MutableStateFlow<T>`-**declared** member maps to a generated `KotlinMutableStateFlow<T>`, which
extends `KotlinStateFlow<T>` (and therefore `KotlinFlow<T>` / `IAsyncEnumerable<T>`) and adds a
settable `Value`. The write is backed by a per-member, monomorphic `@CName` setter export whose
parameter is the element type's ordinary wire type.

```csharp
using var tracker = new CatMoodTracker("Mylo");
tracker.TreatCount.Value = 7;                    // C# -> Kotlin write
Assert.Equal(7, tracker.TreatCount.Value);       // read back through the same flow
```

**Pros:**
- Mirrors Kotlin's own `MutableStateFlow : StateFlow : Flow` hierarchy exactly, so a
  `KotlinMutableStateFlow<T>` is assignable to `KotlinStateFlow<T>`, `KotlinFlow<T>` and
  `IAsyncEnumerable<T>`, the same honesty argument ADR-065 made for `KotlinStateFlow : KotlinFlow`.
- Mirrors SKIE's verified `SkieSwiftMutableStateFlow<T>` + settable `value`.
- Read-only `StateFlow<T>` members are completely untouched: no existing generated API changes
  shape, no existing test changes.
- The setter export is byte-for-byte the shape `ForwardPropertyKotlinEmitter.addSetter` already
  emits for every ordinary `var` property, including its `errorOut` (verified, `:123-146`). No new
  marshalling primitive is introduced. Primitives cross by value, with **no boxing at all**, cheaper
  than the `.Value` *read*, which must box into a `StableRef`.

**Cons:**
- C# does **not** permit an `override` to add a `set` accessor, so the derived `Value` must use
  `new` hiding. **Verified by spike** (below). `new` hiding is a smell in general; here it is
  benign because the base getter and the derived getter read the same underlying `_readValue`
  delegate, so a base-typed reference observes the write (also verified by spike).
- One extra native export per mutable StateFlow member, on top of ADR-065's `_collect` and `_value`.

### 2. `SetValue(T)` method on `KotlinStateFlow<T>` (no new type)

Add `public void SetValue(T value)` directly to `KotlinStateFlow<T>`, throwing
`NotSupportedException` when the underlying flow is read-only.

**Pros:** no new type, no `new` hiding, no CS0546 problem.

**Cons:** it is a **lying API**: `IntelliSense` offers `SetValue` on every `StateFlow<T>` including
genuinely read-only ones, and the failure is a runtime exception rather than a compile error. That
directly contradicts GOALS #2 (idiomatic) and the whole reason ADR-065 rejected its own Alternative 3.
It also loses the type-level distinction Kotlin itself draws and SKIE preserves. Rejected.

### 3. One shared, handle-keyed generic setter export (`nuget_mutablestateflow_set_value`)

Mirror ADR-068's `nuget_stateflow_collect` / `nuget_stateflow_value`: a single export taking the
`MutableStateFlow<*>` `StableRef` handle plus a boxed `Any` value handle, with a C#-side generic
`NugetMarshal.ToHandle<T>` as the inverse of the existing `FromHandle<T>`.

**Pros:** one export for the whole program regardless of member count; the only shape that can also
serve the ADR-068 `suspend fun`-returning variant, whose flow handle is only known at runtime.

**Cons:**
- Needs a Kotlin-side `handle.asStableRef<MutableStateFlow<Any?>>().get().value = boxed` with an
  **unchecked** cast: the compiler can no longer reject a type mismatch at generation time, and a
  wrong `T` would corrupt the flow silently rather than failing to compile.
- Needs a new generic `ToHandle<T>` and `nuget_wrap_*` coverage for every primitive. Today
  `nuget_wrap_*` exists only for `string`/`int`/`long`/`float`/`double`/`bool` (**verified-in-repo**,
  `GenericClassExports.kt:363-386` (`addNugetWrapHelperExports`, six types)), so `byte`, `short`,
  `uint`, `ulong`, `ubyte`, `ushort` would all need new exports.
- Boxes every primitive write into a `StableRef` for no benefit; option 1 passes an `Int` in a
  register.
- The ADR-065 property/method routes never obtain the flow's own handle (their exports are keyed on
  the *owner* handle (verified, `ClassExports.kt:150-164`), so this option would additionally
  require a new `_flow_handle` export just to get the receiver.

Rejected for v1. It remains the right shape for the deferred `suspend fun`-returning-MutableStateFlow
item, where the receiver genuinely is a runtime flow handle.

### 4. `Update(Func<T,T>)` / `CompareAndSet(T, T)` in v1

Export `compareAndSet` alongside the setter and build `Update` on top of it in C#, matching Kotlin's
`update { }` and SKIE's verified `compareAndSet`.

**Pros:** atomic read-modify-write; `Value = f(Value)` is not atomic.

**Cons:** `compareAndSet` needs a second monomorphic export per member with two value parameters,
and for object elements its semantics depend on `Any.equals` being invoked on a Kotlin object
reached through a C#-held handle (correct, but a distinct thing to specify and test). It is additive
and non-breaking: adding `CompareAndSet` later cannot change the meaning of `Value =`. Deferred to
keep v1 to one new export shape.

## Decision

Use **option 1**.

### KSP detection: key on the DECLARED type, split the existing set

**Verified-in-repo**: detection is already an exact `qualifiedName` match against
`STATE_FLOW_TYPES = { "kotlinx.coroutines.flow.StateFlow", "kotlinx.coroutines.flow.MutableStateFlow" }`
(`CirTypeMapping.kt:70-73`), consulted at `CirClassTranslator.kt:153,310,316,332,548,726`,
`ClassExports.kt:115,205,211,257`, `ForwardBridgeTypeClassifier.kt:206`,
`ForwardReachabilityClosure.kt:193`, `NugetProcessor.kt:553,561,845,878`. It is **never**
`isAssignableFrom`; ADR-065 made that a load-bearing invariant.

That invariant is exactly what makes this feature safe, and it answers the "common idiom" question
directly. Split the set, keep the union for every existing call site:

```kotlin
internal val MUTABLE_STATE_FLOW_TYPES = setOf("kotlinx.coroutines.flow.MutableStateFlow")
internal val READ_ONLY_STATE_FLOW_TYPES = setOf("kotlinx.coroutines.flow.StateFlow")
internal val STATE_FLOW_TYPES = READ_ONLY_STATE_FLOW_TYPES + MUTABLE_STATE_FLOW_TYPES  // unchanged
```

Only the *new* branch (emit a setter export, render `KotlinMutableStateFlow<T>`) tests
`in MUTABLE_STATE_FLOW_TYPES`. Every existing site keeps testing `in STATE_FLOW_TYPES` and is
unchanged.

Consequences for the idiomatic Kotlin pattern, all following from "declared type only":

| Kotlin declaration | C# surface |
|---|---|
| `private val _x = MutableStateFlow(0)` | **nothing**: private members are not exported (verified, `ClassExports.kt:79` filters `Visibility.PUBLIC`) |
| `val x: StateFlow<Int> = _x.asStateFlow()` | `KotlinStateFlow<int>`, get-only `.Value` (**unchanged from ADR-065**) |
| `val x: StateFlow<Int> = _x` (upcast, no `asStateFlow`) | `KotlinStateFlow<int>`, get-only; declared type wins, runtime type is irrelevant |
| `val x: MutableStateFlow<Int> = MutableStateFlow(0)` | `KotlinMutableStateFlow<int>`, settable `.Value` |
| `var x: MutableStateFlow<Int>` (mutable *member*) | `KotlinMutableStateFlow<int>` for the element write; reassigning the whole flow member stays out of scope |

So the ubiquitous `private val _x` / `val x: StateFlow<T> = _x` pattern keeps producing exactly
today's read-only binding, which is the correct and honest answer: the library author deliberately
published a read-only view. A settable `.Value` appears only when the author published
`MutableStateFlow<T>` itself.

### Kotlin export signature (new, one per mutable StateFlow member)

For `val treatCount: MutableStateFlow<Int>` on `CatMoodTracker` (native prefix `catmoodtracker`):

```kotlin
// existing, unchanged: catmoodtracker_get_treatCount_collect  (ADR-026 shape)
// existing, unchanged: catmoodtracker_get_treatCount_value    (ADR-065 shape, no errorOut)

// NEW: ADR-071
@CName("catmoodtracker_set_treatCount_value")
fun export_catmoodtracker_set_treatCount_value(
  handle: COpaquePointer,
  value: Int,
  errorOut: COpaquePointer?,
) {
  try {
    handle.asStableRef<CatMoodTracker>().get().treatCount.value = value
  } catch (e: Throwable) {
    if (errorOut != null) {
      errorOut.reinterpret<COpaquePointerVar>().pointed.value =
        StableRef.create(buildError(e)).asCPointer()
    }
  }
}
```

Element-type wire shapes, reusing `ForwardPropertyKotlinEmitter.kotlinInputType` / `valueExpression`
verbatim (verified, `:182-205`):

| element `T` | export parameter | assignment |
|---|---|---|
| `Int`/`Long`/`Boolean`/`Double`/… | the Kotlin primitive | `.value = value` |
| `String` | `String` | `.value = value` |
| object (e.g. `Cat`) | `COpaquePointer` | `.value = value.asStableRef<Cat>().get()` |

The `errorOut` is **not** defensive boilerplate: `MutableStateFlow.value`'s setter calls
`Any.equals` on the previous value (verified, `StateFlow.kt:332`), so a throwing `equals` propagates
out of the setter. This is consistent with [ADR-030](030-property-exception-propagation.md)'s
wrap-all-setters policy and with `addSetter`'s existing `errorOut` parameter. ADR-065's `_value`
getter omitted it when this was written; since 2026-12-23 it carries one too, because the member
that answers the flow can throw.

Method-return form (`fun moodDial(): MutableStateFlow<String>`) mirrors ADR-065's method variant:
export `catmoodtracker_moodDial_set_value(handle, <method params…>, value, errorOut)`, body
`obj.moodDial(args).value = value`.

### Generated C# helper: `KotlinMutableStateFlow<T>`

Emitted once, immediately after `KotlinStateFlow<T>` in `CirFlowRenderer.kt`, gated by a new
`tracker.needsMutableStateFlow` (which implies `needsStateFlow`, which already implies `needsFlow`):

```csharp
public class KotlinMutableStateFlow<T> : KotlinStateFlow<T>
{
    private readonly Action<T> _writeValue;

    internal KotlinMutableStateFlow(
        NugetFlowCollectDelegate startCollect,
        Func<IntPtr> readValue,
        Action<T> writeValue,
        IntPtr ownedHandle = default)
        : base(startCollect, readValue, ownedHandle)
    {
        _writeValue = writeValue;
    }

    // `new`, not `override`: C# forbids an override from adding a set accessor (CS0546).
    public new T Value
    {
        get => base.Value;
        set => _writeValue(value);
    }
}
```

`KotlinStateFlow<T>` is a non-sealed `public class` with an `internal` constructor and a
non-virtual `public T Value => NugetMarshal.FromHandle<T>(_readValue());`, **verified-in-repo**,
`CirFlowRenderer.kt:137-159`. So this subclass compiles in the same generated `Interop.cs`, and
`_readValue` is reached through `base.Value` without changing the base at all.

**Verified by spike** (see "Spikes" below) that (a) an `override` adding a setter is `error CS0546`,
and (b) the `new`-shadowed form compiles with **zero warnings** and a base-typed reference observes
a write made through the derived setter.

### Generated C# property getter

```csharp
public KotlinMutableStateFlow<int> TreatCount
{
    get
    {
        if (_handle == IntPtr.Zero)
            throw new ObjectDisposedException(nameof(CatMoodTracker));
        return new KotlinMutableStateFlow<int>(
            (onNext, onComplete, onError, userData) =>
                Native_GetTreatCountCollect(_handle, GetOrCreateScope(), onNext, onComplete, onError, userData),
            () => Native_GetTreatCountValue(_handle),
            v =>
            {
                Native_SetTreatCountValue(_handle, v, out IntPtr error);
                if (error != IntPtr.Zero) throw NugetErrorNative.BuildException(error);
            });
    }
}

[DllImport("test", CallingConvention = CallingConvention.Cdecl, EntryPoint = "catmoodtracker_set_treatCount_value")]
private static extern void Native_SetTreatCountValue(IntPtr handle, int value, out IntPtr error);
```

This is the existing ADR-065 getter (verified shape, `CirClassTranslator.kt:236-245`) plus a third
constructor argument. For an **object** element the write lambda passes the handle and guards null:

```csharp
v =>
{
    if (v is null) throw new ArgumentNullException(nameof(v));
    Native_SetFavouriteToyValue(_handle, v._handle, out IntPtr error);
    if (error != IntPtr.Zero) throw NugetErrorNative.BuildException(error);
}
```

(Corrected post-implementation: the write lambda's parameter is named `v`, not `value`; `value` is
not in scope inside this lambda, it belongs to the enclosing property's `set` accessor, so
`nameof(value)` here is `CS0103`. The shipped code correctly uses `nameof(v)` at both generated
sites, property and function-return.)

`_handle` is `internal` on every generated wrapper (**verified-in-repo**,
`CirClassRenderer.kt:40,150` (`internal IntPtr _handle;`)), so no reflection is needed (unlike
`NugetMarshal.CreateBox<T>`, which needs it because `T` is generic there; here the lambda is
generated at a site where the element type is concrete).

### Threading

**Verified** from kotlinx source (`StateFlow.kt:164-165, 329`): the `value` setter is documented
thread-safe and its body runs under `synchronized(this)`. **Verified-in-repo** that Kotlin `@CName`
exports are already invoked from arbitrary .NET threads: `StructuredConcurrencyTests.cs:86-91`
calls `service.Dispose()` (a `_dispose` export) from ten `Task.Run` threadpool threads, and every
`await foreach` continuation in `StateFlowTests.cs` resumes on a threadpool thread before calling
back into Kotlin. At design time this was **inferred, not spiked**: a `.Value` write from an
arbitrary .NET threadpool thread was expected to be safe on the strength of Kotlin/Native's new
memory model (no thread confinement, no freezing) plus the two verified data points above, but it
was the one claim in this ADR whose failure mode is a rare crash rather than a compile error, so the
v1 test set was required to include a write issued from `Task.Run`. **Confirmed post-implementation:**
`IntegrationTests/MutableStateFlowTests.cs`'s
`SettableValue_WriteFromThreadpoolThread_MyloGetsHisTreatFromABackgroundThread` issues a `.Value`
write from `Task.Run` and passes; the claim is now verified, not inferred.

### Claim labelling

**Verified (repo source read this session, cited above):** `STATE_FLOW_TYPES` is an exact-declared-
qualifiedName match, not `isAssignableFrom` (`CirTypeMapping.kt:70-73` and all call sites); only
public properties are exported (`ClassExports.kt:79`); `KotlinStateFlow<T>` is non-sealed with an
`internal` ctor and non-virtual `Value` (`CirFlowRenderer.kt:137-159`); `_handle` is `internal`
(`CirClassRenderer.kt:40,150`); the ADR-065 property getter/lambda shape
(`CirClassTranslator.kt:236-245`) and `_value` export shape (`ClassExports.kt:150-164`,
`:513-543`); `ForwardPropertyKotlinEmitter.addSetter`'s existing errorOut-carrying setter export and
its per-type input marshalling (`:123-146, 182-205`); nullable-primitive setters use a two-export
`NullableDispatch` (`ForwardPropertyPlanner.kt:124-134`); `nuget_wrap_*` covers only six types
(`GenericClassExports.kt:363-386`); a C#-originated write into a Kotlin `MutableStateFlow.value`
already works end to end (`CatMoodTracker.kt:60-62` + `StateFlowTests.cs:57`); exports are already
called from .NET threadpool threads (`StructuredConcurrencyTests.cs:86-91`).

**Verified (external source fetched this session):** `MutableStateFlow`'s `var value` /
`compareAndSet` / thread-safety kdoc / `equals`-based conflation / `update` being an inline
extension (kotlinx.coroutines `StateFlow.kt:158-237, 321-344`); `SkieSwiftMutableStateFlow` exposes
a **settable** `value` plus `compareAndSet`/`emit`/`tryEmit` (SKIE acceptance-test fixture, path
cited above), this **upgrades ADR-065's explicitly-inferred SKIE `.value` claim to verified**;
Rx.NET `BehaviorSubject<T>.Value` is get-only (dotnet/reactive `BehaviorSubject.cs`).

**Verified by spike (commands and output below):** C# rejects an `override` that adds a `set`
accessor with `error CS0546`; the `new`-shadowed settable `Value` compiles warning-free and a
base-typed reference observes the derived write.

**Inferred at design time, since confirmed post-implementation:**
- That the generated Kotlin setter export and the `KotlinMutableStateFlow<T>` subclass compile and
  round-trip on the real Kotlin/Native toolchain in the dylib-in-.NET-host topology. Evidence was
  strong before implementation (the export body is the already-shipped `addSetter` shape with
  `.value` appended to the access expression; the C# subclass is the already-shipped
  `KotlinStateFlow<T>` plus one delegate), but no konanc build had been run at design time. **Now
  verified:** `scripts/verify.sh` is green (konanc build via `packNuget`, plus `GeneratedBindingsCheck`,
  Roslyn warnings-as-errors, on the generated `Interop.cs`), so both the Kotlin export and the C#
  subclass compile and round-trip on the real toolchain.
- That a `.Value` write from an arbitrary .NET threadpool thread is safe. **Now verified** (see
  Threading above).

**Inferred, not spiked (unrelated to the two items above, still open):**
- Java's `setValue()` lowering, and ObjC/Swift/JS Export having no `MutableStateFlow` treatment.

### Spikes run for this ADR

```
$ cd <mktemp -d>/probe && dotnet new classlib && cat > P.cs   # override adding a setter
$ dotnet build -v q --nologo
P.cs(11,52): error CS0546: 'Derived1<T>.Value.set': cannot override because
             'Base<T>.Value' does not have an overridable set accessor
```

```
$ # same file, `public new T Value { get => base.Value; set => _write(value); }`
$ dotnet build -v q --nologo
Build succeeded.          # zero warnings
$ dotnet run               # console variant: d.Value = 42; Base<int> asBase = d;
derived=42 base=42
```

(`dotnet --version` = `10.0.300`; the language rule exercised is not version-specific.)

**Not spiked at design time:** anything requiring the Kotlin/Native toolchain (konanc build cost),
consistent with ADR-026/065/068, which likewise relied on the walking-skeleton integration test as
the real ABI validator. That toolchain run happened during implementation instead, via
`scripts/verify.sh` (`packNuget` runs konanc; `GeneratedBindingsCheck` compiles the generated C#
with warnings as errors), so the claim is confirmed, not merely inferred, as of this ADR's
Accepted status.

## Consequences

### ROADMAP correction (do this)

ROADMAP.md:115 and ADR-065's "Deferred" bullet both state that a settable `.Value` "needs a C#→Kotlin
value-setter export … which is a Phase 7 bidirectional concern". **That rationale is wrong** and must
be corrected when this ships: the write is ordinary forward-direction parameter marshalling using
machinery that has been in the repo since ADR-030. The item belongs in Phase 6 next to its ADR-065 /
067 / 068 siblings, not behind Phase 7. Nothing in Phase 7 (ADR-036/037/039) is a prerequisite.

### New / changed nodes

- `CirTypeMapping.kt`: `MUTABLE_STATE_FLOW_TYPES` / `READ_ONLY_STATE_FLOW_TYPES`; `STATE_FLOW_TYPES`
  becomes their union so no existing call site changes. `CollectionHelperTracker` gains
  `needsMutableStateFlow`.
- `CirModel.kt`: `CirProperty` / `CirMethod` gain `isMutableStateFlow: Boolean` and
  `stateFlowSetValueNativeName: String`; `CirFlowHelper` gains `includesMutableStateFlow`.
- `CirFlowRenderer.kt`: emit `KotlinMutableStateFlow<T>` after `KotlinStateFlow<T>`; the state-flow
  property/method renderers construct it (with the third `Action<T>` argument) when the flag is set.
- `CirClassRenderer.kt`: emit the `Native_Set{X}Value` `[DllImport]` alongside the existing
  `Native_Get{X}Value` when `isMutableStateFlow`.
- `ClassExports.kt`: inside the existing `if (isStateFlowProperty)` / `if (isStateFlowMethod)`
  blocks, add a `set_value` export when the declared type is in `MUTABLE_STATE_FLOW_TYPES`
  (`buildStateFlowSetValuePropertyBody` / `…MethodBody`, siblings of the existing
  `buildStateFlowValue*Body` at `:513-543`).
- `ForwardAbiContract`'s duplicate-export fail-fast already covers the new export name; no new
  collision class is introduced (`…_set_{prop}_value` cannot collide with an ordinary `var` setter's
  `…_set_{prop}`).

### Behavioural notes for docs (`coroutines-and-flow.md`)

- `.Value = x` is **conflated by `equals`**: assigning a value equal to the current one is a no-op
  and emits nothing to collectors. Verified from kotlinx source; surprising to a C# developer who
  expects a property setter to always "do something".
- `.Value = f(.Value)` is **not atomic** (two crossings). Atomic update needs `CompareAndSet`/`Update`
  (shipped, see the 2026-10-09 atomic-update amendment).
- The setter can throw `KotlinException` (ADR-024 family), because the Kotlin setter calls
  `Any.equals` on the previous value.
- Writing an object element transfers the *Kotlin* object behind the C# wrapper's handle; the C#
  wrapper's own lifetime (ADR-005 new-wrapper-per-access, `IDisposable`) is unchanged and the caller
  still owns it.

### v1 scope

- `MutableStateFlow<T>` as a **public class property** → `KotlinMutableStateFlow<T>` with settable
  `.Value`.
- `MutableStateFlow<T>` as a **non-suspend function return** → the same.
- Element types `T`: **primitives** (the `PrimitiveKind` set `ForwardPropertyKotlinEmitter` already
  handles), **`String`**, and **object types**. This is the minimum that forces every marshalling
  seam to exist on the write path: `Int` needs no conversion, `String` needs conversion, an object
  needs handle unwrapping.
- Setter exception propagation via `errorOut` → `KotlinException` (ADR-024/030 family).
- Everything inherited from ADR-065/067/068 on the read/collect side is unchanged.

### Deferred (each becomes its own ROADMAP sub-item)

- **`CompareAndSet(T expect, T update)`** and **`Update(Func<T,T>)`** (shipped, see the 2026-10-09
  atomic-update amendment): Alternative 4. Additive and
  non-breaking. `Update` is pure C# once `CompareAndSet` exists (Kotlin's own `update` is exactly
  that retry loop).
- **`Emit`/`TryEmit`/`ReplayCache`/`SubscriptionCount`**: the `MutableSharedFlow` half of
  `MutableStateFlow`'s supertype list. SKIE exposes all of them; they belong with the deferred
  `SharedFlow<T>` mapping (shipped as ADR-209), not here.
- **Nullable element writes** (`MutableStateFlow<T?>`; shipped, see the 2026-10-09 amendments): a
  nullable *primitive* element needs the
  two-export `NullableDispatch` shape (verified, `ForwardPropertyPlanner.kt:124-134`); a nullable
  *reference* element needs only a nullable parameter. ADR-067 shipped the nullable **read**; the
  write was deferred; the 2026-10-09 amendment below ships it. Until then it kept ADR-067's read-only
  `KotlinStateFlow<T?>` mapping (no `KotlinMutableStateFlow` is generated); it must **not** silently
  degrade to a non-nullable write.
- **Nullable member writes** (`MutableStateFlow<T>?`): the Kotlin body would be
  `obj.x?.value = value`, a silent no-op when absent. Deferred rather than shipping a write that
  can silently do nothing. Shipped by the 2026-10-09 amendment below with a throwing body.
- **`suspend fun` returning `MutableStateFlow<T>`** (ADR-068's variant): its receiver is a runtime
  flow handle, not the owner handle, so it needs Alternative 3's handle-keyed generic setter (or a
  per-element-type monomorphic shared export such as `nuget_mutablestateflow_set_value_int`). A
  `suspend fun` returning `MutableStateFlow<T>` keeps ADR-068's read-only `KotlinStateFlow<T>`
  mapping in the meantime. The class route shipped with a flow-keyed setter instead (2026-10-09
  amendment below); the generic runtime setter was not needed.
- **Enum element types** (`MutableStateFlow<SomeEnum>`): deferred when written, shipped in the
  2026-10-09 amendment below. The deferral then read: out of scope in both directions. Note
  a pre-existing gap: `NugetMarshal.FromHandle<T>` has no enum branch and would fall through to its
  `Activator.CreateInstance` route (verified, `CirMarshalRenderer.kt:104-259`), so
  `StateFlow<SomeEnum>` is already unsupported/untested on the ADR-065 **read** path. Fixing that is
  its own item; this ADR does not make it worse.
- **Reassigning the whole flow member** (`var x: MutableStateFlow<Int>` in Kotlin →
  `tracker.X = otherFlow` in C#): a `StateFlow` in an input parameter position, already deferred by
  ADR-065 / ROADMAP.md:119.
- **`INotifyPropertyChanged` adapter**: unchanged, still deferred (ROADMAP.md:120).

### Proposed `test-library/` fixture additions

Extend `CatMoodTracker` (it already owns the StateFlow story, and having the read-only and mutable
shapes side by side in one class is exactly the contrast the mapping turns on):

```kotlin
// --- ADR-071: MutableStateFlow<T> declared PUBLICLY -- settable .Value from C#. Contrast with
// [mood]/[energyLevel] above, which are MutableStateFlow-backed but declared as read-only
// StateFlow views and must keep their get-only .Value. ---

/** MutableStateFlow<Int> -- primitive element, no conversion at the write seam. */
val treatCount: MutableStateFlow<Int> = MutableStateFlow(0)

/** MutableStateFlow<String> -- needs conversion (string marshalling) at the write seam. */
val collarColour: MutableStateFlow<String> = MutableStateFlow("red")

/** MutableStateFlow<Cat> -- object element; crosses as a handle in both directions. */
val favouriteToy: MutableStateFlow<Cat> = MutableStateFlow(Cat("Mittens"))

/** MutableStateFlow<T> as a non-suspend function return, sharing [treatCount]'s storage so a
 *  write through one surface position is observable through the other. */
fun treatJar(): MutableStateFlow<Int> = treatCount

/** Kotlin-side read-back: proves a C# write really landed in Kotlin, not just in a C# cache. */
fun treatsGivenSoFar(): Int = treatCount.value

/**
 * An element type whose `equals` throws, so the Kotlin `value` setter itself throws
 * (MutableStateFlow conflates by Any.equals -- StateFlow.kt:332). Forces the ADR-030 errorOut
 * path on the setter export to be genuinely reachable rather than defensive-only.
 */
class Grudge(val reason: String) {
  override fun equals(other: Any?): Boolean = error("Cats never forgive: $reason")
  override fun hashCode(): Int = reason.hashCode()
}

val grudge: MutableStateFlow<Grudge> = MutableStateFlow(Grudge("the vet"))
```

### Expected C# consumer API (the failing-test contract)

`IntegrationTests/MutableStateFlowTests.cs`:

```csharp
// 1. Settable .Value -- primitive element, no conversion
using var tracker = new CatMoodTracker("Mylo");
tracker.TreatCount.Value = 7;
Assert.Equal(7, tracker.TreatCount.Value);
Assert.Equal(7, tracker.TreatsGivenSoFar());     // the write really landed in Kotlin

// 2. Settable .Value -- string element, needs conversion
tracker.CollarColour.Value = "tartan";
Assert.Equal("tartan", tracker.CollarColour.Value);

// 3. Settable .Value -- object element, crosses as a handle
using var mouse = new Cat("Mouse");
tracker.FavouriteToy.Value = mouse;
using var toy = tracker.FavouriteToy.Value;      // fresh wrapper per read (ADR-005)
Assert.Equal("Mouse", toy.Name);

// 4. A write is observed by a live collector (hot, replay-1, conflated)
var seen = new List<int>();
var cts = new CancellationTokenSource();
tracker.TreatCount.Value = 3;
await foreach (var n in tracker.TreatCount.WithCancellation(cts.Token))
{
    seen.Add(n);
    cts.Cancel();                                 // StateFlow never completes on its own
}
Assert.Equal(3, seen[0]);

// 5. Both surface positions share storage
tracker.TreatJar().Value = 11;
Assert.Equal(11, tracker.TreatCount.Value);

// 6. It IS-A KotlinStateFlow<T> / KotlinFlow<T> / IAsyncEnumerable<T>
KotlinStateFlow<int> ro = tracker.TreatCount;
KotlinFlow<int> flow = tracker.TreatCount;
IAsyncEnumerable<int> seq = tracker.TreatCount;
Assert.Equal(tracker.TreatCount.Value, ro.Value); // base-typed read sees the derived write

// 7. A read-only StateFlow member is STILL get-only -- this must not compile:
//    tracker.Mood.Value = "zoomies";             // CS0200 (no setter)
//    asserted by a compile-time-negative note in the test file, not a runtime assert.

// 8. Setter exception propagation (ADR-024/030 family)
using var g = new Grudge("the carrier");
Assert.Throws<KotlinInvalidOperationException>(() => tracker.Grudge.Value = g);
// Corrected post-implementation: `KotlinIllegalStateException` does not exist in this codebase.
// kotlin.IllegalStateException maps to KotlinInvalidOperationException under ADR-029, which is
// what the shipped test (IntegrationTests/MutableStateFlowTests.cs) asserts.

// 9. Write from an arbitrary .NET threadpool thread (pins the one inferred threading claim)
await Task.Run(() => tracker.TreatCount.Value = 99);
Assert.Equal(99, tracker.TreatCount.Value);

// 10. After Dispose the property getter throws (parity with ADR-065)
tracker.Dispose();
Assert.Throws<ObjectDisposedException>(() => { var _ = tracker.TreatCount; });
```

Item 7 is worth writing as an actual commented-out line with the expected compiler error, because the
whole point of the declared-type keying is that `StateFlow`-declared members do **not** gain a setter.

## Amendment (2026-09-11): a `MutableStateFlow` function return holds the flow it was handed

The method half shipped as three lambdas that each re-invoked the Kotlin function: `_collect`,
`_value` and `_set_value` all called `obj.member(params)` and then read or wrote `.value` on
whatever that call returned. That is correct only when the body returns a stable instance, which
every shipped fixture happened to do (`CatMoodTracker.treatJar()` returns the `treatCount`
property, `CatRadio.volume(...)` and `KeywordRoutes.state(...)` memoise via `getOrPut`). A body
that builds a fresh flow per call lost every write: `.Value = 7` landed in one throwaway flow and
the next `.Value` read built another and answered its initial value.

KSP cannot decide "does this function return the same instance" (it exposes no bodies), so the fix
is not detection. It is holding the flow, which is Kotlin's own semantics: the caller keeps the
object the call returned.

For a `MutableStateFlow<T>`-**declared function return** only:

- the Kotlin half exports `${prefix}_${cname}(handle, params): COpaquePointer`, which invokes the
  function exactly once and returns that flow's own handle through `NugetHandles.retain` (never a
  bare `StableRef.create`, so ADR-120's live-handle accounting sees it), plus
  `${prefix}_${cname}_set_value(flowHandle, value, errorOut)` keyed on that handle;
- the per-member `_collect` / `_value` are **not** emitted for that member. Reads go through
  ADR-068's module-wide `nuget_stateflow_collect` / `nuget_stateflow_value`, which already operate
  on a flow handle;
- the C# half acquires once in the method body and passes the handle to all three seams, filling
  ADR-068's `ownedHandle` slot so `KotlinStateFlow<T>.Dispose()` frees it:

```csharp
IntPtr flow = Native_Level(_handle);
IntPtr collectScope = GetOrCreateScope();
return new KotlinMutableStateFlow<int>(
    (onNext, onComplete, onError, userData) =>
        NugetStateFlowNative.Collect(flow, collectScope, onNext, onComplete, onError, userData),
    () => NugetStateFlowNative.Value(flow),
    v =>
    {
        Native_LevelSetValue(flow, v, out IntPtr error);
        if (error != IntPtr.Zero) throw NugetErrorNative.BuildException(error);
    },
    flow);
```

The consumer signature is unchanged (`KotlinMutableStateFlow<int> Level()`); only the semantics and
the `DllImport` set behind it change. A second call runs the body again and is a new flow, exactly
as in Kotlin.

Unchanged, deliberately:

- **The property half.** A `val` getter returning a fresh instance already breaks Kotlin's own
  property convention, and the field-backed case (every real one) has nothing to hold. Its exports
  keep the ADR-065 per-member shape.
- **A read-only `StateFlow`-declared function return** (`CatRadio.nowPlaying`). No data loss there,
  only extra getter calls per access. Holding it too would be a consistency change, not a fix;
  it joins the deferred list above.
- **The element scope.** `isMutableStateFlowElementSupported` still limits the route to
  primitive/`String`/object, so ADR-123's "no projection seam on `nuget_stateflow_value`" caveat
  never applies here.

Pinned by `Tier1MutableStateFlowFunctionTest`, `IntegrationTests/MutableStateFlowFunctionTests.cs`
against the `CatSnackDispenser` fixture (a deliberately fresh-per-call body), and
`LeakTests/LiveHandleTests.cs` row 8f, which is the first row to exercise the `ownedHandle` free
branch: the route is the only one that mints a per-call handle the wrapper owns.

## Amendment (2026-10-09): nullable element write

A `MutableStateFlow<T?>` property, or non-suspend function return, now binds a
`KotlinMutableStateFlow<T?>` whose `.Value` setter accepts `null`. The 2026-09-11 held route
carries the function-return form, so `napLog()` and `napMinutes` share storage.

Rule: the `_set_value` export gets a nullable value slot, spelled per element kind. A `String?`
crosses as a nullable `String?` slot, an object element as a null `COpaquePointer?` handle
(`value?.asStableRef<Q>()?.get()`), and a nullable scalar as a pair, `[MarshalAs(I1)] bool
valueHasValue, T value`, with the Kotlin assignment `if (valueHasValue) value else null`. The pair
is the legacy-route convention the sibling flow and `suspend` parameters already use, so a null is
never a zero. The C# lambda drops the `ArgumentNullException` for a nullable object and passes
`v?._handle ?? NugetKotlinHandle.Null`. `Boolean?`, `Char?` and nullable enum elements stayed
read-only when this shipped, mirroring ADR-067's read side (the 2026-10-10 amendment at the end of
this file ships them); the declared nullable type must not degrade to a non-null write.

Verified: `Tier1MutableStateFlowNullableElementWriteTest`; `IntegrationTests/MutableStateFlowTests.cs`
(`CatMoodTracker.collarTag`, `napMinutes`, `bestFriend`, `napLog()`), including null versus 0 and
a null object handle landing in Kotlin. No LeakTests row: the write borrows its handle and mints
nothing. A null object handle crossing as a zero pointer is verified by the object-element test.

## Amendment (2026-10-09): nullable member write

A `MutableStateFlow<T>?` **property** is settable once present. The getter already returns `null`
after the `_has_value` probe, so a `KotlinMutableStateFlow<T>` only exists once presence was
observed; the setter body is
`(obj.x ?: throw IllegalStateException("x is null")).value = ...`. A write that finds the member
absent again (a getter-backed `val` that flipped between read and write) therefore surfaces as
`KotlinInvalidOperationException` through the existing `errorOut`, never as the silent no-op that
motivated the original deferral.

A **function** returning `MutableStateFlow<T>?` is not covered: it stays on the read-only
`_has_value` route.

Verified: `Tier1MutableStateFlowNullableMemberWriteTest`; `MutableStateFlowTests.cs`
(`CatMoodTracker.diary`, `openDiary`, `closeDiary`), including the throw after `closeDiary()`.

## Amendment (2026-10-09): `suspend fun` returning `MutableStateFlow<T>`

Extends the 2026-09-11 held-route amendment to a **class** `suspend fun (): MutableStateFlow<T>`. It
awaits to a settable `Task<KotlinMutableStateFlow<T>>`. The runtime exports are unchanged: the
`_async` export still mints the flow through `NugetHandles.retain`, reads go through
`nuget_stateflow_collect` / `nuget_stateflow_value`, and the write goes through a per-module,
element-typed `${prefix}_${cname}_set_value(flowHandle, value, errorOut)` emitted beside the
`_async` export (the same body as the held route's). A generic runtime setter was therefore not
needed, and no `NugetRuntimeAbi1` change or new contract hash follows. The awaited holder passes a
third write lambda before its `ownedHandle`, so `Dispose()` still frees the flow.

Still read-only on purpose (`suspend fun (): MutableStateFlow<T?>` is settable since the 2026-10-23 amendment):
`suspend fun (): MutableStateFlow<T>?` (the nullable-suspend-return guard) and the top-level
suspend route. (`Boolean?`, `Char?` and nullable enum elements were held back on the other routes
when this shipped; see the 2026-10-10 amendment at the end of this file.)

Verified: `Tier1SuspendMutableStateFlowTest`; `IntegrationTests/SuspendStateFlowTests.cs`
(`awaitTreatJar`, `awaitFavouriteToy`); LeakTests row 8f-suspend
`SuspendMutableStateFlow_AwaitWriteReadDispose_ReturnsToBaseline`.

## Amendment (2026-10-09): enum elements are settable

Closes the "Enum element types" deferral above. A non-null `MutableStateFlow<SomeEnum>` on a class
property, a held method return and a sealed-arm member binds `KotlinMutableStateFlow<SomeEnum>`.
Because the gate is shared, a class `suspend fun (): MutableStateFlow<SomeEnum>` awaits to a
settable holder as well (processor Tier 1 only; no IntegrationTests fixture awaits one). The read
side needed no change: ADR-094 registered enums in `Factories`, so `.Value` already read an enum.

The write crosses by value as the entry's ordinal, as the synchronous enum setter does: C# sends
`(int)v`, the export takes `value: Int` and assigns `Mood.entries[value]`. The write classifier is
now a sealed three-way (`Scalar`, `Enum`, `Handle`) with two non-writing arms, `RefusedValueClass`
and `ReadOnly`, replacing the old object/non-object boolean, which would have sent an enum down the
handle arm (`v._handle` on a C# enum). An out-of-range ordinal throws `KotlinException` from the
existing `errorOut` slot and the write does not land. A nullable enum element stayed read-only
here (the 2026-10-10 amendment at the end of this file ships it), as did `ByteArray` and the other
cases listed above.

A `MutableStateFlow<ValueClass>` used to pass the gate as an ordinary class and take the handle arm
(`v._handle` on a C# record struct). It was refused by name for a while; the 2026-10-10 value-class
amendment below now maps it. A value class over an underlying no write arm carries still binds the
read-only `KotlinStateFlow<T>` with a named `SKIPPED_UNSUPPORTED_INPUT`: a property carries the
remark on the C# property, a method has no owner for it, so its remark is unowned.

Verified: processor Tier 1 `Tier1MutableStateFlowEnumElementTest`;
`IntegrationTests/MutableStateFlowEnumElementTests.cs` (`CatMoodTracker.outlook`, `outlookDial`,
`currentOutlook`, including the out-of-range write); LeakTests row 8d-enum
`EnumStateFlowElement_RepeatedValueReads_ReturnToBaseline` extended with one write (the ordinal
mints no handle, so no new row). The sibling `StateFlow<Enum?>`-on-suspend question was checked and
is not broken.
## Amendment (2026-10-09): `CompareAndSet` and `Update` (Alternative 4)

`KotlinMutableStateFlow<T>` gains `bool CompareAndSet(T expect, T update)` and the C#-only
`Update(Func<T,T>)`, `UpdateAndGet(Func<T,T>)` and `GetAndUpdate(Func<T,T>)`.

- `CompareAndSet` is backed by a per-member, element-typed `_compare_and_set` export beside the
  `_set_value` export, calling Kotlin `MutableStateFlow.compareAndSet`. It exists on all three
  settable routes: property, held function return and awaited class `suspend` return, including
  nullable elements (same presence-plus-value shape as the setter) and nullable members (an absent
  member throws like the setter).
- Comparison is Kotlin `equals`. A throwing `equals` surfaces through `errorOut` as
  `KotlinInvalidOperationException`, never as `false`, so a failure cannot read as a missed swap.
- `Update`, `UpdateAndGet` and `GetAndUpdate` are CAS retry loops in C#, with no export, as
  Alternative 4 predicted. They never dispose the `prev` value they read, and an exception from the
  transform propagates unchanged without touching the flow.
- No handle is minted on the success path, so there is no LeakTests row.
- Not built, still open under Alternative 4: `Emit`, `TryEmit`, `ReplayCache`, `SubscriptionCount`.
  They shipped on `KotlinMutableSharedFlow<T>` (ADR-209), not on `KotlinMutableStateFlow<T>`.

Verified: `Tier1MutableStateFlowCompareAndSetTest`; `IntegrationTests/MutableStateFlowTests.cs` and
`MutableStateFlowFunctionTests.cs`; processor suite, IntegrationTests, LeakTests and both AOT runs
green.

The inference recorded here that the setter lambda's parameter `v` is not freshly named, so a held
method with a user parameter named `v` may generate non-compiling C#, was wrong; see the 2026-10-10
amendment.

## Amendment (2026-10-10): parameters named after the held setter's lambda names compile

The held branch of `CirFlowRenderer.renderHeldStateFlowMethod` spells the setter lambda's parameter
`v`, its `out IntPtr error` and the callback parameters literally. A held (non-suspend)
`MutableStateFlow` method with a user parameter of any of those names still compiles, so the
spelling needs no change. Those names are declared inside lambdas, and C# 8 and later let a lambda's
parameters shadow an enclosing parameter instead of raising CS0136. Nothing inside those lambdas
reads a user parameter, so the shadowed name is the intended binding. The method-level locals
(`flow_`, `owned_`, `expect_`, `update_`) were already freshly named, a user parameter named `error`
already reaches C# as `error_` (issue #66), and `prev`, `next` and `transform` live on the runtime
`KotlinMutableStateFlow<T>` class, not in the generated method.

Verified: `Tier1HeldMutableStateFlowLocalNamesTest` runs `dotnet build` over the generated C# for
held `MutableStateFlow` methods with `Int`, `String`, enum, object-handle, `String?` and `Int?`
elements, each with parameters named `v`, `error`, `expect`, `update`, `onNext`, `onComplete`,
`onError`, `userData`, `prev`, `next`, `transform`, `flow`, `owned` and `collectScope`.

## Amendment (2026-10-10): value class elements are settable

Closes the mapping left open by the enum amendment's named refusal. A `MutableStateFlow<V>` of an
exported value class binds a settable `KotlinMutableStateFlow<V>` (V is a C# `record struct`) on the
property, held-return and awaited `suspend` routes, with `CompareAndSet` and the `Update` family.
The classifier gains a fourth writable arm, `ValueClass`, beside `Scalar`, `Enum` and `Handle`.

- **Wire.** The underlying crosses and Kotlin re-wraps it, the format of the ordinary value-class
  setter (ADR-077): C# sends `v.Id`, `v.Naps`, `(int)v.Mood` or `v.Cat._handle`, and the export
  assigns `CatId(value)`, `MoodRing(Mood.entries[value])` and so on. The value class's `init`
  re-runs on every write. No `nuget_*` runtime ABI changes; the per-member `_set_value` and
  `_compare_and_set` exports regenerate with their imports.
- **Nullable `V?`.** Settable on the property and held routes. A `String` or handle underlying
  carries the null in its own slot; a primitive or enum underlying uses the has-value pair. The
  awaited route's nullable element stayed read-only for every element kind here (settable since the 2026-10-23 amendment).
- **Admitted underlyings:** a non-null `String`, a primitive other than `Char`, an enum, an exported
  class or `object`. **Declined, named:** `Char`, a nullable underlying, a nested or generic value
  class, and `kotlin.*` classes (`Instant`, `Uuid`, `Throwable`), which the ordinary classifier maps
  to something other than an object handle. These bind the read-only `KotlinStateFlow<V>` and
  the `SKIPPED_UNSUPPORTED_INPUT` reason now names the underlying. Any value class element that is
  not writable is named, whichever arm says so, so a later gate change cannot make one silently
  read-only. (Superseded for a value class with no record struct or no boxed form: that member is
  now skipped, see the last 2026-10-10 amendment.)
- **Equality.** `CompareAndSet` and the `Update` family compare with Kotlin `equals` on the
  underlying, as the 2026-10-09 amendment says for every element. C# record-struct equality takes
  no part.
- **`default(V)`.** For a value class over a `String` or an exported class, `default(V)` has a null
  underlying that no Kotlin slot can take. The C# setter and both `CompareAndSet` slots throw
  `ArgumentException("default(CatId) carries no Id; construct a CatId instead")` before crossing; a
  nullable element does not read `default(V)` as "clear the flow". A primitive or enum underlying
  has a valid `default` and writes it.

Verified: processor Tier 1 `Tier1MutableStateFlowValueClassElementTest` and the flipped cell in
`Tier1MutableStateFlowEnumElementTest`; `IntegrationTests/MutableStateFlowValueClassElementTests.cs`
(`CatMoodTracker.chipId` over a `String`, `naps` over an `Int`, `spareChipId`, `spareNaps`,
`chipReader`, `awaitChipReader`, `currentChipId`): a write lands as a real `CatId`, a freshly built
`CatId` matches the stored one in `CompareAndSet` and a stale one fails, `default(CatId)` throws;
`MutableStateFlowEnumElementTests.ValueClassElement_BindsSettable`; LeakTests row 8d-valueclass
`ValueClassFlowElement_ValueReadsAndEmissions_ReturnToBaseline` extended with property writes, a
`CompareAndSet` and a held-reader write (the `String` underlying mints nothing on the write, so no
new row).

Inferred, not run: reading back a `Flag?` over a `Boolean` underlying is compile-checked only. The
object and enum underlyings are covered by Tier 1 cells, not by an IntegrationTests fixture.

Inferred, not verified: the setter lambda's parameter `v` is not freshly named, so a held method
with a user parameter named `v` may generate non-compiling C#. Recorded as a ROADMAP Phase 6 item.

## Amendment 2026-10-10: the `MutableSharedFlow` half shipped as ADR-209

`Emit`, `TryEmit`, `ReplayCache` and `SubscriptionCount` were built on
`KotlinMutableSharedFlow<T>`, not on `KotlinMutableStateFlow<T>`
([ADR-209](209-shared-flow-surface.md)). `EmitAsync` and `TryEmit` reuse this ADR's write arms
(`mutableStateFlowWrite`, `mutableStateFlowWriteSlot` and `isMutableStateFlowElementWritable`), so a
`MutableSharedFlow<T>` is writable for exactly the elements whose `MutableStateFlow<T>` `.Value`
is settable, and a value-class outcome here lands on both. The four members are still not exposed
on a `MutableStateFlow<T>`.

## Amendment (2026-10-10): the write arm's `default(V)` guard, and a null `string` element

The `MutableStateFlow` value-class write arm refuses `default(V)` through the shared expression
helper `valueClassUnderlyingOrThrow`, defined by
[ADR-077's 2026-10-10 amendment](077-value-classes-at-ordinary-positions.md), in place of a
statement-form guard. It throws the same `ArgumentException` naming the struct, on the setter and
both `CompareAndSet` slots (`(v.Id ?? throw new ArgumentException(...))`).

A non-null `string` element now throws `ArgumentNullException` on the setter and on both
`CompareAndSet` slots, the exception a null object element already threw there. The same guard
reaches a `MutableSharedFlow<String>`'s `EmitAsync` and `TryEmit` (seen in the generated
`Native_TryEmitHeadlines` lambda; no test pins it). Inferred, not
observed: the pre-fix behaviour of a null `string` element, taken from the same wire as the
measured `default(CatId)` crash (a null pointer in a non-null Kotlin `String` slot).

## Amendment (2026-10-10): a generic class instantiation element is settable

A `MutableStateFlow` whose element is a closed generic class instantiation (`MutableStateFlow<Box<String>>`)
or a generic sealed type (`MutableStateFlow<Outcome<Int>>`) is `KotlinMutableStateFlow<Box<string>>`
with a settable `.Value`, `CompareAndSet` and the `Update` family, on the property, held function
return and awaited `suspend` routes. `Box<T>?` takes the object-handle arm's nullable pointer, so it
is settable to a box and back to `null`. This supersedes the read-only mapping ADR-208 gave a generic
instantiation element, which existed only because the write seam could not spell the element.

- **Rule.** The write seam spelled the element by its bare qualified name at three Kotlin sites: the
  write slot's handle arm (`asStableRef<pkg.Box>()`), and the held `_set_value` and
  `_compare_and_set` exports. A generic class has no bare spelling, so that did not compile. All three
  now use `forwardKotlinArgumentSpelling()`, the instantiated spelling of ADR-199 and ADR-208
  (`pkg.Box<kotlin.String>`). A non-generic element renders exactly as before.
- **Borrowed.** The written wrapper is borrowed: its handle crosses, Kotlin keeps its own reference
  and releases nothing, and the caller's `Dispose` is the only release.
- **Equality.** `CompareAndSet` compares with Kotlin `equals`, so a C#-built `Ok(1)` of a data arm
  matches the `Ok(1)` Kotlin holds, and a plain class matches by identity.
- **Still refused.** A generic *value* class element (`MutableStateFlow<VCrate<Int>>`) is no handle
  and declares no record struct. The member is refused whole upstream with
  `SKIPPED_UNSUPPORTED_PROPERTY`; no read-only property survives, so no setter remark applies. Pinned.
- **Consequence, pre-existing for every object-handle element.** The `Update` family's retry loop
  reads `.Value` into a wrapper it never disposes, which the GC releases. The leak row covers set and
  `CompareAndSet`, not `Update`.

Verified: `Tier1MutableStateFlowGenericElementTest` (signatures, the applied spelling in the Kotlin
half, the refused value class, and a `dotnet build` of a consumer that sets, compares and updates);
`IntegrationTests/MutableStateFlowGenericElementTests.cs` run natively against `BoxDisplay`;
LeakTests row `MutableStateFlowGenericElement_Writes_ReturnToBaseline`.

## Amendment (2026-10-10): a struct-less or box-less value class element is a member-level skip

Supersedes the "Declined, named ... bind the read-only `KotlinStateFlow<V>`" sentence in the
value class amendment above. A value class that has no C# record struct (its underlying is a `Char`,
a `kotlin.*` class such as `Instant` or `Uuid`, a `Throwable`, another value class, a `List`, or it
is generic) is no longer classified as a value class at all, so a `Flow`, `StateFlow` or
`MutableStateFlow` over it skips the member by name with `SKIPPED_UNSUPPORTED_TYPE` instead of
binding a read-only holder over a struct that is never declared. A value class that has a record
struct but no box/unbox pair (`Nick(val name: String?)`) has no `Factories` entry, so as a bare
element, an awaited result or a lambda payload it is a named skip too; inside a `List` it still
binds.

- **Write refusal.** The "its setter is not generated ... read-only `KotlinStateFlow`" warning now
  fires only for a member that survives. It used to name a property that was dropped.
- **Rationale and evidence.** See the 2026-10-10 amendment to ADR-077. Verified by
  `Tier1FlowElementValueClassWithoutStructTest` with a real `dotnet build`. The box-less case is
  read from the generated reader (it would have thrown `NotSupportedException`), not executed.

## Amendment (2026-10-10): nullable `Boolean`, `Char` and enum elements are settable; the read-only cases are named

Closes what the wider `MutableStateFlow` surface had left: the three nullable elements the
2026-10-09 amendments held back, and the silence around the cases that stay read-only on purpose.

### Nullable `Boolean?`, `Char?` and enum elements

`MutableStateFlow<Mood?>`, `MutableStateFlow<Boolean?>` and `MutableStateFlow<Char?>` bind a
settable `KotlinMutableStateFlow<T?>` on the property and held-return routes, with `.Value`
(`null` and back), `CompareAndSet` and the `Update` family. The same elements emit through
`MutableSharedFlow` (`KotlinMutableSharedFlow<Mood?>`, `<bool?>`, `<char?>`: `EmitAsync` and
`TryEmit` on property, held and awaited routes), because ADR-209's surface keys on the same element
classifier (`isMutableStateFlowElementWritable`).

- **Wire.** `Boolean?` and `Char?` take the nullable scalar's has-value pair from the first
  2026-10-09 amendment: `[MarshalAs(I1)] bool valueHasValue, [MarshalAs(I1)] bool value` and
  `[MarshalAs(I1)] bool valueHasValue, [MarshalAs(U2)] char value`, assigned
  `if (valueHasValue) value else null`. The widths are pinned on the write slots and the boxed read
  (ADR-069 for `bool`, ADR-098 for `char`), which is what ADR-067's deferral waited on. A nullable
  enum is the same pair over the ordinal slot: C# sends `v.HasValue, (int)v.GetValueOrDefault()` and
  Kotlin assigns `if (valueHasValue) Mood.entries[value] else null`. A null is never ordinal 0.
- **Out-of-range ordinal.** A nullable enum write of an ordinal that names no entry (`(Mood)99`)
  throws `KotlinException` on the setter and on the `CompareAndSet` update slot, and does not land,
  as for a non-null enum.
- **Awaited route.** Unchanged here (settable since the 2026-10-23 amendment): every nullable element stayed read-only on a class
  `suspend fun (): MutableStateFlow<T?>`, now named (below).
- **Gate.** `isMutableStateFlowElementWritable` admits every writable kind's nullable form. Its
  per-kind `when` stays as the one place a kind could be held back again, and the SharedFlow
  refusal arm for a nullable writable element is kept cold for the same reason.

### Declined, named

A declared `MutableStateFlow` or `MutableSharedFlow` binds the read-only holder, with
`SKIPPED_UNSUPPORTED_INPUT` saying why, for:

- a `List`, `Set` or `Map` element, or a `ByteArray`: they cross as a handle to a wire container the
  write seam has no arm to build;
- an interface element: it is read through its ADR-040 backing wrapper, and no forward arm carries a
  C# implementation of an interface into a Kotlin flow.

These were silently read-only before. The property form reads "its setter is not generated because
a List element of a MutableStateFlow has no write arm (the write seam does not build its wire
container), so its `.Value` is not settable from C#"; an interface reads "(a C# implementation
cannot be written into a Kotlin flow on the forward route)". A method return says "its returned
holder's setter" instead. Both flows build the sentence in one function,
`MutableStateFlowReadOnlyElement.noWriteArm(holder)`, so they cannot drift.

Four read-only routes are named the same way ("its returned holder's setter is not generated
because ..."): a nullable `MutableStateFlow` method return (the held route has no null arm), an
awaited `MutableStateFlow` of a nullable element (settable since the 2026-10-23 amendment), an awaited nullable `MutableStateFlow`, and a
top-level `suspend` function's `MutableStateFlow` (the awaited write is keyed on a class member).

A refusal fires only for a member that survives read-only. One the Flow or suspend route refuses
whole (a nullable collection element, an awaited `MutableStateFlow` of a collection, a refused
parameter) carries that refusal's own diagnostic. An interface-owned read-only `MutableStateFlow`
is named on the interface, which matters when its implementer is not exported (it was silent).

### Evidence

Verified natively (`IntegrationTests/MutableStateFlowEnumElementTests.cs`, `MutableStateFlowTests.cs`,
`SharedFlowTests.cs`; AOT included): `CatMoodTracker.hunch` and `hunchDial()` (null versus `Happy`
at ordinal 0, the out-of-range write, `CompareAndSet` and the `Update` family), `purring` (null,
`false` and `true` are three distinct writes) and `initial` (a non-ASCII `char` survives the write
and the read), and four facts on `CatBulletin.hunches`, `purrs` and `initials`. LeakTests row
8d-enum `EnumStateFlowElement_RepeatedValueReads_ReturnToBaseline` gained the nullable enum writes;
the scalar writes mint nothing, so no new row. Tier 1 cells with `dotnet build` cover the
signatures (`Tier1MutableStateFlowEnumElementTest`, `Tier1MutableStateFlowNullableElementWriteTest`,
`Tier1SharedFlowSurfaceTest`).

The collection, `ByteArray`, interface and route refusals are verified by Tier 1 only
(`Tier1MutableStateFlowReadOnlyElementTest`): no `test-library` fixture has those shapes.
Inferred, not run: a refused value class element on an interface is named, but no cell pins it.

## Amendment (2026-10-22): the hot kinds bind on owners with no instance scope

A `StateFlow`, `MutableStateFlow`, `SharedFlow` or `MutableSharedFlow` return or property on the top
level, an `object`, a companion, an enum body and enum companion or a value class was a named skip.
[ADR-230](230-flow-on-static-owners.md) binds it as the same wrapper, static or as an extension, with
the held `Mutable*` kinds taking a null collection scope. The `.Value` write, `CompareAndSet`,
`Update`, `EmitAsync` and `TryEmit` are unchanged.

## Amendment (2026-10-22): wire elements are settable

[ADR-240](240-async-routes-carry-wire-underlyings.md): a `MutableStateFlow` or `MutableSharedFlow`
of a bare `Instant`, `Duration` or `Uuid` (nullable too) is settable, writing ticks or text, and of a
value class over any wire underlying writes through the value class box pair, refusing `default(V)`
with `ArgumentException`. Verified by `SettableHolders_OfNarrowTypesAndWireValueClasses_ReadAndWrite`.

## Amendment 2026-10-23: `Char` underlying

[ADR-234](234-value-class-underlying-widenings.md) gives a value class over `Char` a record struct,
so a `Flow`, `StateFlow` or `MutableStateFlow` over one binds, and the latter is settable.

## Amendment 2026-10-23: an awaited `MutableStateFlow<T?>` is settable

A class `suspend fun (): MutableStateFlow<T?>` awaits to a settable `KotlinMutableStateFlow<T?>` for
every element kind, collection elements included, closing the deferral in the 2026-10-09
"`suspend fun` returning `MutableStateFlow<T>`" and 2026-10-10 nullable-element amendments above.
The awaited write and `CompareAndSet` reuse the held route's flow-keyed exports, and `null` is a
write of its own. The `awaitsSettableMutableStateFlow` gate and the `SKIPPED_UNSUPPORTED_INPUT`
sentence that named the read-only case are gone. A nullable holder (`suspend fun ():
MutableStateFlow<T>?`) stays read-only, as before. A nullable `List`, `Set` or `Map` element is
covered by [ADR-230](230-flow-on-static-owners.md)'s 2026-10-23 amendment. Verified by
`Tier1SuspendMutableStateFlowTest`, `SuspendFlowTests.NullableCollectionElement_YieldsNull` and
`NullableCollectionFlowTests` (`AwaitSocksAsync`, `AwaitPhotoAsync`).
