# ADR-039: Interface bridging — C# implementing Kotlin interfaces via N flat function pointers

## Status

Accepted

> **Amended (2026-09-14).** The `AddListener(ICatEventListener listener)` shape shown throughout
> this ADR spelled the listener parameter bare, which only compiled because every fixture pair sat
> in the same package as its interface. A nested or cross-package listener is CS0246. The listener
> parameter is now always fully qualified (`global::TestLibrary.Cat.ICatEventListener`), the same
> qualify-everywhere rule issue #41 applies elsewhere. See [Lambdas and callbacks: C# implementing a
> Kotlin interface as a
> parameter](https://github.com/xxfast/kotlin-native-nuget/blob/main/docs/topics/lambdas-and-callbacks.md#c-implementing-a-kotlin-interface-as-a-parameter),
> discovered alongside [ADR-133](133-nested-types.md).

> **Amended (2026-09-26): refusing a pair the route cannot carry.** The Detection rule below only
> checked the `add`/`remove` naming, arity, and interface parameter type; it never checked whether
> the listener's members could actually cross this route. The generator's `isPrimitive` test
> (`pQualified.startsWith("kotlin.") && pSimple != "String"`) admitted `List`, `Map`, `Pair`, `Any`
> and arrays, and dropped nullability outright; the route has only `Void` delegates, so a member
> with any non-`Unit` return still generated `override fun count() { ... }`. Every one of those
> shapes broke the build, on one half or both, with an error naming generated code instead of the
> author's declaration (Kotlin "One type argument expected"; C# `CS1503`/`CS1061`).
>
> Now the whole `add`/`remove` pair is refused, named on both halves, when any listener member has:
> a parameter outside [ADR-160](160-callback-parameter-on-the-forward-plan.md)'s callback payload
> set (a non-null primitive other than `Char`, `String`, an enum, or an exported class/interface;
> a collection, `Any`, an array, a nullable, or `Char` itself is refused); a vararg parameter; a
> non-`Unit` return; or a member inherited from a super-interface (the generated `IFoo` has no base
> list, so the C# half would call a member the implementer's own interface never declares, `CS1061`).
> `Char` is newly refused here: it used to wire as a by-value `char`, unverified against
> Kotlin/Native, and no fixture used it.
>
> The refusal covers the whole pair, never one member, because the Kotlin bridge builds
> `object : Foo { ... }`, which must override every abstract member of `Foo`, and the C#
> implementer must implement every member of `IFoo`; one member the route cannot carry makes the
> whole pair unbindable regardless of the rest. The pair stays claimed by
> `findInterfaceBridgePairs` rather than falling through to ordinary parameter planning: an
> un-selected pair would still fail, only later and worse, as a runtime `NotSupportedException`
> from `HandleOf` (or from `NugetBridge.HandleFor`'s fallthrough) instead of a build-time named
> skip. Both halves report the reason through the same walk that already names a repeated-member
> pair (`warnRefusedLegacyRouteMembers`), as `SKIPPED_UNSUPPORTED_INPUT` (a refused parameter or an
> inherited member) or `SKIPPED_UNSUPPORTED_RETURN` (a non-`Unit` return), naming the member and its
> type.
>
> Alternatives rejected: narrowing the old `isPrimitive` test to `simple in KOTLIN_TO_CSHARP_PARAM`
> fixes `List`/`Any` spelling only, leaves `Map`, `Pair`, nullable parameters, arrays and non-`Unit`
> returns failing unnamed, and is a fourth hand-written predicate beside the ones this change
> replaces. Dropping the pair from `findInterfaceBridgePairs` was rejected for the reason above.
> Reusing [ADR-084](084-csharp-implemented-interfaces.md)'s bridge-factory planner as the gate was
> rejected: its vocabulary is narrower (no object or interface slots, at most two parameters) and
> would refuse shapes this route already ships, such as `CatEventListener`'s `String` parameter.
>
> See [Lambdas and callbacks: C# implementing a Kotlin interface as a
> parameter](https://github.com/xxfast/kotlin-native-nuget/blob/main/docs/topics/lambdas-and-callbacks.md#c-implementing-a-kotlin-interface-as-a-parameter).

> **Amended (2026-09-28): a null listener is rejected unconditionally, ahead of the disposed
> check.** `AddX(IFoo listener)` had no null guard: a null listener registered successfully (the
> Kotlin bridge object closes over the C# function pointers regardless), and the failure surfaced
> later as a `NullReferenceException` at whatever call next fired the listener. `AddX` now starts
> with `ArgumentNullException.ThrowIfNull(listener)`, before the existing `_handle == IntPtr.Zero`
> disposed check — argument validation before receiver state, so a null listener on a disposed
> receiver still names the argument. The guard is unconditional regardless of the Kotlin interface
> parameter's own nullability, for the same reason ADR-037's stored-callback pair is: the Kotlin
> export never forwards the C# argument through as null. See [Lambdas and
> callbacks](https://github.com/xxfast/kotlin-native-nuget/blob/main/docs/topics/lambdas-and-callbacks.md#c-implementing-a-kotlin-interface-as-a-parameter).

## Context

ADR-036 introduced reverse interop for single-lambda parameters (`(T) -> R`) and explicitly deferred
its **Alternative 3** — "vtable-of-function-pointers for interface bridging":

> *"For Kotlin interfaces (not just single-function lambdas), passing a C#-implemented object to Kotlin
> requires representing the full interface as a set of callable function pointers. [...] This is a
> genuinely separate design problem from single-lambda parameters; it warrants its own ADR when
> interface bridging is implemented."*

ADR-037 added stored single-lambda callbacks via `add*/remove*` pair detection and the
`IDisposable`-subscription pattern.

### What is missing

When a Kotlin API has a non-generic interface parameter — not `T : Listener` (generic constraint)
but a plain `fun register(listener: Listener)` — and the consumer wants to pass a **C#-implemented
object** that satisfies the interface, neither the existing handle-extraction path (for Kotlin-backed
objects) nor the single-lambda path (ADR-036/037) applies. The consumer needs to write a C# class
implementing the generated `IListener` and hand it to Kotlin, which then calls multiple methods on it
over its lifetime.

The `BidirectionalTests.cs` file already shows this intent with a `Dog : IPet` class that compiles
but cannot currently be passed to any Kotlin function that stores the object, because the generated
bridge only extracts `_handle` (which `Dog` does not have).

### How Kotlin/Native represents interfaces at the C boundary

Kotlin/Native's `@CName` export mechanism only supports flat C-compatible parameter types:
`COpaquePointer`, primitives, and `CPointer<CFunction<...>>`. There is no way to pass a struct
pointer typed to a Kotlin interface — Kotlin has no ABI type for "an object implementing Listener"
at the C level. Everything goes through `COpaquePointer`.

A Kotlin export can receive any number of `COpaquePointer` parameters and `reinterpret` each as
`CPointer<CFunction<...>>` to obtain a callable function pointer. This is the same mechanism already
used by `addMoodListener` in ADR-037 (one function pointer per stored-callback pair) and by Flow
and async exports in ADR-026/019 (three function pointers for `onNext`/`onComplete`/`onError`).

Source: [Kotlin/Native C interop — Callbacks](https://kotlinlang.org/docs/native-c-interop.html#callbacks)

### How other Kotlin interop targets handle this direction

#### ObjC/Swift Export (built-in)

Kotlin interfaces are exported as Objective-C `@protocol` declarations. An Objective-C class can
conform to the protocol and be passed back to Kotlin — the ObjC runtime dispatches method calls via
`objc_msgSend` (its own vtable mechanism). ARC handles lifetime. No explicit function pointers are
involved: the ObjC runtime IS the vtable and dispatch table.

Source: [Kotlin/Native ObjC interop — Subclassing](https://kotlinlang.org/docs/native-objc-interop.html)

This is the closest analogue: N function pointers exposed through `objc_msgSend` per method. At a
raw C boundary we must make these explicit.

#### JVM / Java

Kotlin interfaces compile to JVM interfaces. A Java class can implement the interface and be passed
to Kotlin because both sides share the JVM heap and GC. No function pointer or pinning is needed.
Not applicable at a C boundary.

#### Kotlin/JS

Uses `external interface` for structural typing of JavaScript objects. The JS GC manages both sides.
No vtable or function pointer at all.

#### Kotlin/Wasm

`JsReference<T>` wraps Kotlin objects as opaque references for JS consumption; the reverse
(JS-implemented Kotlin interface) is not supported — only `external` interfaces describe JS objects
structurally.

#### SKIE (Touchlab)

SKIE generates additional Swift wrappers on top of ObjC headers. The reverse direction (Swift
implementing Kotlin protocol) is handled the same way as plain ObjC/Swift export: via `objc_msgSend`.
SKIE does not add a custom vtable mechanism.

#### Summary for C boundary

Every other target benefits from a shared runtime (JVM GC, JS GC) or a compiler-managed dispatch
mechanism (ObjC `objc_msgSend`). The C boundary has neither. The only way to cross it is with raw
function pointers per method. The N-flat-function-pointers design is the direct equivalent of
`objc_msgSend` but made explicit.

### What's idiomatic in C#

C# consumers expect to write a class implementing a generated interface and pass an instance of that
class. This mirrors the COM Callable Wrapper (CCW) pattern: when a .NET object is exposed to COM,
the CLR generates a CCW that exposes the object's interface as a vtable — one function pointer per
method. The bridge generator does the same thing by hand, generating one delegate per method and
pinning each with `GCHandle.Alloc`.

The `IDisposable` subscription token (introduced in ADR-037) is the standard .NET pattern for
controlling the lifetime of a registered observer. It extends naturally to interface registrations.

Source: [COM callable wrapper (CCW)](https://learn.microsoft.com/en-us/dotnet/standard/native-interop/com-callable-wrapper)
Source: [IDisposable](https://learn.microsoft.com/en-us/dotnet/api/system.idisposable)

### The reconciliation question: same `IListener` for both directions?

The existing Kotlin→C# interface mapping produces `public interface ICatEventListener : IDisposable`
backed by a Kotlin handle. When Kotlin returns a `CatEventListener`, C# wraps it in an
`ICatEventListener`-implementing class that holds `_handle`.

A C#-implemented class like `class MyCatListener : ICatEventListener` does NOT have `_handle`. The
generated bridge for generic-constrained parameters (`fun <T : CatEventListener> process(listener: T)`)
currently uses reflection to extract `_handle`, which fails for `MyCatListener`.

This ADR resolves the split by keeping the **same generated `ICatEventListener` interface for both
directions** but generating two distinct export paths:

- `fun <T : CatEventListener> process(listener: T)` → **handle-extraction path** (existing): generic
  constraint; the bridge extracts `_handle` via reflection. Only Kotlin-backed objects should be
  passed via this path.
- `fun addListener(listener: CatEventListener)` / `fun removeListener(listener: CatEventListener)` →
  **function-pointer path** (new): non-generic interface parameter with paired add/remove naming;
  detects C#-implemented objects and creates per-method delegates.

The two paths are **different Kotlin function signatures** and therefore different generated C# methods.
The consumer passes their `MyCatListener` to `AddListener()` (function-pointer path), not to the
generic `Process<T>()` (handle-extraction path). No runtime dispatch between the two paths is needed
in v1.

A C#-implemented `MyCatListener` CAN be passed to the function-pointer path. A Kotlin-backed
`ICatEventListener` wrapper technically can also be passed, but this creates double-bridging (Kotlin
calls C# thunk which calls Kotlin object). This is correct but inefficient. In v1, document it as a
known limitation and recommend the generic-constraint path for Kotlin-backed objects.

## Alternatives Considered

### 1. N flat function pointers + shared context per method (chosen)

For a Kotlin interface with M methods, the generated Kotlin export takes 2M flat `COpaquePointer`
parameters (one fnPtr + one context per method) alongside the usual object handle and error-out
parameters.

```kotlin
// For interface CatEventListener { fun onMeow(message: String); fun onPurr() }
@CName("catEventSource_addListener")
fun export_catEventSource_addListener(
    handle: COpaquePointer,
    onMeowPtr: COpaquePointer,
    onMeowCtx: COpaquePointer,
    onPurrPtr: COpaquePointer,
    onPurrCtx: COpaquePointer,
    errorOut: COpaquePointer?,
): COpaquePointer? = try {
    val obj = handle.asStableRef<CatEventSource>().get()
    val onMeowFn = onMeowPtr.reinterpret<CFunction<(COpaquePointer?, COpaquePointer) -> Unit>>()
    val onPurrFn = onPurrPtr.reinterpret<CFunction<(COpaquePointer) -> Unit>>()

    val bridge = object : CatEventListener {
        override fun onMeow(message: String) {
            val ref = StableRef.create(message).asCPointer()
            onMeowFn.invoke(ref, onMeowCtx)
            ref.asStableRef<String>().dispose()
        }
        override fun onPurr() {
            onPurrFn.invoke(onPurrCtx)
        }
    }

    obj.addListener(bridge)
    val unregister: () -> Unit = { obj.removeListener(bridge) }
    StableRef.create(unregister).asCPointer()
} catch (e: Throwable) {
    if (errorOut != null)
        errorOut.reinterpret<COpaquePointerVar>().pointed.value = StableRef.create(buildError(e)).asCPointer()
    null
}

@CName("catEventSource_removeListener")
fun export_catEventSource_removeListener(handle: COpaquePointer, subscriptionHandle: COpaquePointer) {
    val ref = subscriptionHandle.asStableRef<() -> Unit>()
    ref.get().invoke()
    ref.dispose()
}
```

The Kotlin bridge object is an anonymous `object : CatEventListener` — a real Kotlin object that
satisfies the interface and can be passed to `addListener`/`removeListener` by reference. The
`unregister` lambda closes over the bridge object (preserving referential identity for list removal)
and is stored as a `StableRef` returned as the subscription handle. This is identical to the pattern
generated for `addMoodListener` in ADR-037, extended from one function pointer to M function pointers.

**C# side (generated):**

```csharp
[UnmanagedFunctionPointer(CallingConvention.Cdecl)]
internal delegate void NugetStringVoidCallback(IntPtr arg0Ptr, IntPtr userData);

[UnmanagedFunctionPointer(CallingConvention.Cdecl)]
internal delegate void NugetVoidCallback(IntPtr userData);

[DllImport("sample", CallingConvention = CallingConvention.Cdecl, EntryPoint = "catEventSource_addListener")]
private static extern IntPtr Native_AddListener(
    IntPtr handle,
    IntPtr onMeowPtr, IntPtr onMeowCtx,
    IntPtr onPurrPtr, IntPtr onPurrCtx,
    out IntPtr error);

[DllImport("sample", CallingConvention = CallingConvention.Cdecl, EntryPoint = "catEventSource_removeListener")]
private static extern void Native_RemoveListener(IntPtr handle, IntPtr subscriptionHandle);

public IDisposable AddListener(ICatEventListener listener)
{
    if (_handle == IntPtr.Zero) throw new ObjectDisposedException(nameof(CatEventSource));

    NugetStringVoidCallback onMeowCb = (msgPtr, _) =>
    {
        string message = NugetMarshal.FromHandle<string>(msgPtr);
        NugetMarshal.Dispose(msgPtr);
        listener.OnMeow(message);
    };
    NugetVoidCallback onPurrCb = _ => listener.OnPurr();

    GCHandle h1 = GCHandle.Alloc(onMeowCb);
    GCHandle h2 = GCHandle.Alloc(onPurrCb);

    IntPtr sub = Native_AddListener(
        _handle,
        Marshal.GetFunctionPointerForDelegate(onMeowCb), IntPtr.Zero,
        Marshal.GetFunctionPointerForDelegate(onPurrCb), IntPtr.Zero,
        out IntPtr error);

    if (error != IntPtr.Zero) { h1.Free(); h2.Free(); throw NugetErrorNative.BuildException(error); }

    return new NugetSubscription(() =>
    {
        Native_RemoveListener(_handle, sub);
        h1.Free();
        h2.Free();
    });
}
```

**Consumer API (what C# developers write):**

```csharp
private class ConsoleCatListener : ICatEventListener
{
    public void OnMeow(string message) => Console.WriteLine(message);
    public void OnPurr() => Console.WriteLine("Purr...");
    public void Dispose() { } // no-op; this is a C# object
}

using var source = new CatEventSource("Oreo");
using IDisposable sub = source.AddListener(new ConsoleCatListener());
source.Trigger(); // Kotlin calls OnMeow then OnPurr via function pointers
// sub.Dispose() → unregisters the listener
```

**Pros:**
- Direct extension of the existing `addMoodListener` stored-callback pattern (ADR-037). The only new
  element is M function pointers instead of 1.
- No struct layout definition, no struct pinning. Each function pointer is an independent
  `GCHandle.Alloc` with the same well-understood lifetime as existing callbacks.
- Kotlin bridge is a real anonymous `object` — idiomatic Kotlin, no raw pointer manipulation inside
  the Kotlin body.
- Detection logic for `add*/remove*` pairing reuses the same KSP detector as ADR-037.
- The delegate type naming convention (`NugetStringVoidCallback`, `NugetVoidCallback`) reuses the
  existing convention from ADR-036 — if the same signature is already generated for a lambda
  parameter, no new delegate type is needed.
- Per-call interface parameters (no `remove*` pair) also work: treat as per-call callbacks, free all
  GCHandles in `finally`, return the method's actual return type.

**Cons:**
- The Kotlin export parameter count grows as 2M (function count of the interface grows). An interface
  with 5 methods generates a 13-parameter export (handle + 10 fn+ctx pairs + errorOut). This is
  verbose but not incorrect — C does not limit the number of parameters.
- When M > ~4 the flat-parameter list becomes harder to read in the generated Kotlin. Acceptable as
  generated code.

### 2. Vtable struct (a C struct with one function pointer per method)

A C-compatible struct is defined with one `IntPtr` field per interface method plus a shared context
field. The Kotlin export takes a single `COpaquePointer` (pointer to the struct) and reinterprets
each field as a `CPointer<CFunction<...>>`.

```c
// Conceptual C definition (not actually generated, Kotlin side reads fields by offset)
typedef struct {
    void (*onMeow)(const char* message, void* ctx);
    void (*onPurr)(void* ctx);
    void* ctx;
} CatEventListenerVtable;
```

```csharp
[StructLayout(LayoutKind.Sequential)]
internal struct CatEventListenerVtable
{
    public IntPtr OnMeow;
    public IntPtr OnPurr;
    public IntPtr Context;
}
```

The struct must be pinned in memory (`GCHandle.Alloc(vtable, GCHandleType.Pinned)`) so Kotlin can
hold a stable pointer to it for the lifetime of the subscription.

**Pros:**
- Single extra parameter on the export regardless of method count (vtablePtr + one possible context).
- More COM-like: mirrors how the CLR's COM callable wrapper exposes .NET objects to native code.

**Cons:**
- The C# struct layout must match exactly what Kotlin reads by pointer arithmetic. Changing method
  order or adding fields breaks binary compatibility silently. The N-flat-params approach has no such
  fragility: each function pointer is an explicit named parameter.
- Pinning a struct with `GCHandleType.Pinned` is a heavier operation than a normal `GCHandle.Alloc`
  (it physically pins the struct in the managed heap). Each delegate still needs its own
  `GCHandle.Alloc(delegate)` to keep the delegates alive. Total: 1 struct pin + M delegate pins.
  The N-flat-params approach has M delegate pins only.
- A new C# struct type per interface is a new category of generated types. The N-flat-params approach
  reuses the existing `[UnmanagedFunctionPointer]` delegate types.
- Kotlin must read the struct fields by index using `reinterpret` + pointer arithmetic or a cinterop
  def-file struct mapping. Without a def-file, field access by offset requires manual `pointed.memberX`
  navigation that is fragile and not verifiable at compile time.
- Not simpler for the common case (M = 2–4 methods). The simplicity argument applies only for very
  large interfaces which are rare.

### 3. Separate adapter class (`ListenerAdapter`) — consumer wraps delegates explicitly

Generate a concrete `CatEventListenerAdapter` class (not the `ICatEventListener` interface) whose
constructor takes one `Action<string>` and one `Action`:

```csharp
// Generated
public sealed class CatEventListenerAdapter : IDisposable
{
    private readonly Action<string> _onMeow;
    private readonly Action _onPurr;
    internal CatEventListenerAdapter(Action<string> onMeow, Action onPurr)
    {
        _onMeow = onMeow; _onPurr = onPurr;
    }
    internal void OnMeow(string message) => _onMeow(message);
    internal void OnPurr() => _onPurr();
    public void Dispose() { }
}

// Consumer
using IDisposable sub = source.AddListener(new CatEventListenerAdapter(
    onMeow: msg => Console.WriteLine(msg),
    onPurr: () => Console.WriteLine("Purr...")));
```

**Pros:**
- Adapter class holds the delegates cleanly; no C#-class-implementing-interface needed.
- Clear ownership: the adapter IS the lifetime token (or wraps it).

**Cons:**
- Consumer cannot use their own class hierarchy. A `class MyService : ICatEventListener` cannot be
  passed directly; it must be wrapped in an adapter. This is a worse API than Alternative 1.
- Introduces a second distinct type (`CatEventListenerAdapter`) alongside the generated `ICatEventListener`.
  Two types for one Kotlin interface is confusing for IntelliSense.
- The existing `BidirectionalTests.cs` expectation (`class Dog : IPet`) is not satisfied — Dog cannot
  be passed to a function that takes `CatEventListenerAdapter`.
- Delegates inside the adapter still need `GCHandle.Alloc` to stay alive, so the lifetime complexity
  is the same as Alternative 1 without the API benefit.

## Decision

Use **Alternative 1: N flat function pointers + shared context per method**.

This extends the existing stored-callback pattern from ADR-037 (which already uses 1 fnPtr + 1 context
for single-lambda callbacks) to M function pointers for M-method interfaces. The Kotlin bridge
generates an anonymous `object : Interface` that delegates each method to its function pointer. The
C# bridge creates one `[UnmanagedFunctionPointer]` delegate per interface method, pins each with
`GCHandle.Alloc`, and keeps them alive via `NugetSubscription`.

### Detection rule (parallel to ADR-037)

The KSP processor identifies an interface-bridging pair when all three conditions hold in the same
class:

1. A public method `add{X}` (or `subscribe{X}`) with exactly one parameter of a Kotlin interface type
   `I` and return type `Unit`.
2. A public method `remove{X}` (or `unsubscribe{X}`) with exactly one parameter of the same interface
   type `I` and return type `Unit`.
3. `{X}` is the same suffix.

If no matching `remove*` method exists, the interface parameter is treated as **per-call** (all GCHandles
freed in `finally`, method returns the Kotlin function's actual return type rather than `IDisposable`).

Libraries that do not follow this naming convention can opt in explicitly with the
`@NugetStoredCallback(removeFunction = "...")` annotation (same as ADR-037).

### Kotlin export pattern (generated, for `add{X}` / `remove{X}` pair)

```kotlin
// Bridge object anonymous class — created once per registration
// Stored-callback export (returns subscription handle StableRef)
@CName("{prefix}_add{X}")
fun export_{prefix}_add{X}(
    handle: COpaquePointer,
    // For each method m with arity-0: mPtr: COpaquePointer, mCtx: COpaquePointer
    // For each method m with arity-1 (String/object): mPtr: COpaquePointer, mCtx: COpaquePointer
    // For each method m with arity-1 (primitive): mPtr: COpaquePointer, mCtx: COpaquePointer
    errorOut: COpaquePointer?,
): COpaquePointer? = try {
    val obj = handle.asStableRef<{ClassName}>().get()
    // Reinterpret each fnPtr to its typed CFunction
    val bridge = object : {Interface} {
        // override each method: marshal args → invoke fn → unmarshal
    }
    obj.add{X}(bridge)
    val unregister: () -> Unit = { obj.remove{X}(bridge) }
    StableRef.create(unregister).asCPointer()
} catch (e: Throwable) {
    if (errorOut != null)
        errorOut.reinterpret<COpaquePointerVar>().pointed.value = StableRef.create(buildError(e)).asCPointer()
    null
}

@CName("{prefix}_remove{X}")
fun export_{prefix}_remove{X}(handle: COpaquePointer, subscriptionHandle: COpaquePointer) {
    val ref = subscriptionHandle.asStableRef<() -> Unit>()
    ref.get().invoke()
    ref.dispose()
}
```

### Argument marshalling for interface method parameters (callback direction: Kotlin→C#)

Same table as ADR-036 and ADR-037:

| Kotlin type | C# callback param  | Kotlin wraps as          | C# unwraps with                          |
|-------------|-------------------|--------------------------|------------------------------------------|
| `String`    | `IntPtr`          | `StableRef.create(str)`  | `NugetMarshal.FromHandle<string>(ptr)` + `NugetMarshal.Dispose(ptr)` |
| Primitive   | Corresponding primitive | Passed by value      | Passed by value                          |
| Object `T`  | `IntPtr`          | `StableRef.create(obj)`  | `NugetMarshal.FromHandle<T>(ptr)`        |
| `Boolean`   | `byte`            | `if (b != 0.toByte())`   | `b != 0`                                 |
| `Unit`      | (void, no return) | (no return)              | (no return)                              |

### Reconciliation with existing Kotlin→C# interface mapping

The generated `ICatEventListener` interface remains **unchanged** in its declaration. It continues to
be implemented by Kotlin-backed wrapper classes (the existing Kotlin→C# direction).

The distinction is at the **method signature level** in the Kotlin source:

- `fun <T : CatEventListener> wrap(l: T): T` (generic constraint) → handle-extraction path exists,
  unchanged.
- `fun addListener(l: CatEventListener)` + `fun removeListener(l: CatEventListener)` (non-generic,
  paired) → function-pointer path (this ADR).

C# consumers implementing `ICatEventListener` and passing instances to `AddListener` are the primary
target. Passing a Kotlin-backed `ICatEventListener` wrapper to `AddListener` works but incurs
double-bridging (Kotlin → C# thunk → Kotlin object); this is a documented v1 limitation.

### Sample Kotlin API (to add to sample-library)

New file `CatEventListener.kt` in `sample/cat`:

```kotlin
interface CatEventListener {
    fun onMeow(message: String)
    fun onPurr()
}
```

New file `CatEventSource.kt` in `sample/cat`:

```kotlin
class CatEventSource(val name: String) {
    private val listeners: MutableList<CatEventListener> = mutableListOf()

    fun addListener(listener: CatEventListener) { listeners.add(listener) }
    fun removeListener(listener: CatEventListener) { listeners.remove(listener) }

    fun trigger() {
        val msg = "$name says meow!"
        listeners.forEach { it.onMeow(msg) }
        listeners.forEach { it.onPurr() }
    }
}
```

The `add*/remove*` naming follows the convention already established in `Cat.kt` for
`addMoodListener`/`removeMoodListener`. The interface has two methods (arity-0 and arity-1) to
exercise the multi-method case that single-lambda callbacks cannot cover.

### Expected C# consumer API

```csharp
// Consumer's C#-implemented class
private class ConsoleCatListener : ICatEventListener
{
    private readonly string _prefix;
    public ConsoleCatListener(string prefix) { _prefix = prefix; }
    public void OnMeow(string message) => Console.WriteLine($"{_prefix}: {message}");
    public void OnPurr() => Console.WriteLine($"{_prefix}: Purr...");
    public void Dispose() { } // no-op: C# object, no native resource
}

// Usage
using var source = new CatEventSource("Oreo");

// Register with IDisposable subscription
using IDisposable sub = source.AddListener(new ConsoleCatListener("Listener1"));
source.Trigger();  // → "Listener1: Oreo says meow!" + "Listener1: Purr..."

sub.Dispose();     // unregisters; no more callbacks
source.Trigger();  // → (no output)
```

## Consequences

### New CIR nodes needed

- `CirInterfaceMethod` already exists in `CirModel.kt`. No new model types are needed.
- `CirInterfaceBridgeMethod` — represents one side of an interface-bridging pair with fields:
  `interfaceName`, `addEntryPoint`, `removeEntryPoint`, `methods: List<CirInterfaceMethod>`.
  Similar to `CirStoredCallbackMethod` (ADR-037) but iterates over the interface's method list
  rather than a single function pointer.
- No new C# shared helper types are needed: `NugetSubscription` (ADR-037) is reused.

### New Kotlin export pattern

`InterfaceBridgeExports.kt` (new file, parallel to `StoredCallbackExports.kt`):
- Detects `add*/remove*` pairs where the parameter type is a Kotlin interface (not a lambda type).
- Emits 2 exports per pair: `_add{X}` (returns StableRef to unregister lambda) and `_remove{X}`
  (identical to ADR-037's `_remove`).
- The bridge anonymous object is an `object : {Interface}` that reinterprets each `COpaquePointer`
  parameter as the appropriate `CFunction<...>` type.
- Per-call interface parameters (no `remove*`) emit a single export with all GCHandles freed in the
  try-finally block.

### New C# patterns

- `public IDisposable Add{X}(I{Interface} listener)` — generated per detected bridge pair.
- Delegate type reuse: the delegate types for interface methods (`NugetStringVoidCallback`,
  `NugetVoidCallback`, etc.) follow the same naming convention as ADR-036/037 and may reuse
  already-generated types if the signatures match.
- The `Native_Remove{X}` pattern is identical to ADR-037's `Native_Remove*` — the subscription
  handle is the opaque StableRef from the add export.

### Breaking changes

None. All existing generated outputs are unchanged. Interface-bridging pairs produce new C# methods
(`AddListener`) only for Kotlin functions that follow the `add*/remove*` convention with an interface
parameter type (previously not mapped at all).

### Scope

**In v1:**
- Stored interface bridging with `add{X}(listener: I)` / `remove{X}(listener: I)` pairing.
- `subscribe{X}` / `unsubscribe{X}` naming variant (parallel to ADR-037).
- Per-call interface parameters (no paired remove): treated as per-call; GCHandles freed in `finally`.
- Interface methods: arity 0 and 1, Unit-returning only.
- Method parameter types: `String`, primitives (`Int`, `Long`, `Float`, `Double`, `Boolean`), and
  object handles — same set as ADR-036/037.
- Generated `ICatEventListener` serves both directions (Kotlin→C# wrapping and C#→Kotlin bridging).

**Deferred:**
- Interface methods returning non-Unit values — requires marshalling the return value from C# back to
  Kotlin through the function pointer (reverse of the forward direction); adds complexity and a new
  "C#-to-Kotlin return" marshalling path; deferred.
- Interface methods with 2+ parameters — straightforward extension of the N-flat-params pattern but
  widens the tested matrix; deferred until arity-1 is proven.
- Interface properties (getter/setter) — each property generates 1–2 function pointers; the
  detection rule needs to be extended to cover property-bearing interfaces; deferred. A getter-only
  `val` shipped on 2026-10-04 and a `var` on 2026-10-22 (see the amendments at the end).
- `suspend` interface methods — require composing with the coroutine bridge (ADR-019); deferred.
- Interfaces with no paired `remove*` where Kotlin stores the object indefinitely — requires an
  explicit annotation (`@NugetInterfaceParam(lifetime = Stored)`) so the generator knows it cannot
  use the per-call pattern; deferred.
- C# passing a Kotlin-backed `ICatEventListener` wrapper to `AddListener` without double-bridging
  — requires detecting `_handle` at runtime and using a separate export path; deferred.
- Exception propagation from C# interface method back to Kotlin — mirror of ADR-024 for callbacks;
  explicitly tracked on ROADMAP line 103; deferred.
- `@NugetStoredCallback(removeFunction = "...")` annotation support for non-standard naming —
  straightforward once the base case is proven; deferred.

## Amendment (2026-09-28): a listener with no C# declaration refuses the pair by name

An `add*/remove*` pair whose listener interface has no C# declaration at all (nested under an
owner ADR-133 defers, dropped by its own CS0102 collision gate, or outside the export scope, in
any module) used to still emit `AddWatcher(IWatcher listener)` against an `IWatcher` nothing
declares, so only the consumer's C# build failed, with CS0246 and no warning naming the cause. The
first arm of `legacyRefusedInterfaceBridgePair` now classifies the listener parameter's type
(unwrapping `BridgeType.Nullable` first) and refuses the pair when the classifier reports it
`Unsupported`; both halves drop, and each member is named with the same `SKIPPED_UNSUPPORTED_TYPE`
kind, sentence and hint an ordinary parameter of that type gets from the plan (`UNDECLARED_INTERFACE`
for a nested listener under a deferred owner, `UNEXPORTED_DEPENDENCY_TYPE`/`EXCLUDED_DEPENDENCY_TYPE`
for one outside the export scope). `CirClassTranslator.kt`'s `?: "I$ifaceName"` fallback, the source
of the bare undeclared name, is now unreachable and returns `null` instead. See
[ADR-133](133-nested-types.md)'s 2026-09-14 amendment for the sibling bare-name fixes this
completes.

A listener reached from a separate klib dependency, outside its own export scope, is expected to
take the same refusal (same `Unsupported` classification), but is untested; tracked on the
ROADMAP.

## Amendment (2026-10-04): a listener `val` crosses as its ADR-084 getter slot

A listener interface that declared a property inside an `add*/remove*` pair used to fail the Kotlin
compile of the generated `CNameExports.kt`: the route enumerated `getAllFunctions` only, so the
anonymous `object : Listener` the subscribe export builds did not override the property. The
deferred "interface properties" bullet above is now closed for the read-only case.

The rule: each public `val` the listener itself declares crosses as the same getter slot
[ADR-084](084-csharp-implemented-interfaces.md) gives it on the bridge factory
(`ForwardInterfaceBridgePlanner.slotOf(property)`). The subscribe export takes one
`<name>GetPtr`/`<name>GetCtx` pair per property, ahead of the function slots, and the Kotlin
`object : Listener` overrides the property by calling that pointer and releasing the returned
`String` handle after reading it, exactly as the factory's override does (`appendSlotOverride` is
shared). The C# half builds the matching getter delegate from the same `slotBody` the factory uses,
reading `listener.Name` on every call, so a Kotlin read sees the implementer's current value, not a
snapshot taken at subscribe. A property's slot is carried exactly when the factory would carry it:
`String`, `String?`, `Boolean`, `Int`, `Long`, `Float`, `Double`, or a non-null enum.

The gate stays whole-pair. After the existing undeclared-listener and repeated-member arms,
`legacyRefusedInterfaceBridgePair` now checks each listener property before the member arm and
refuses the pair, named on both `add` and `remove`, when the property is:

- inherited from a super-interface (a `var` was refused here until the 2026-10-22 amendment):
  `SKIPPED_UNSUPPORTED_INPUT`;
- of any other type, such as a collection, a class, a nullable primitive or enum, or `Char`:
  `SKIPPED_UNSUPPORTED_RETURN`.

Each message carries the property signature and a hint (declare it `val` on the listener, or give
the listener only supported types). The `val` fixture is `PurrBox.kt` in `test-library`, with one
property for each of `String`, `String?`, `Int`, `Boolean` and an enum.

Evidence, verified: `Tier1InterfaceBridgeListenerPropertyTest` compiles both halves (the generated
Kotlin and the generated C#) and pins each refusal on both `add` and `remove`; against the native
pipeline `IntegrationTests/ListenerPropertyTests.cs` reads every property live from Kotlin (3040
`IntegrationTests` green), and `LeakTests` row 8j-val,
`InterfaceBridge_ListenerStringProperty_ReturnsToBaseline`, returns to baseline (165 `LeakTests`
green).

Two residuals were left open here, both fixed the same day (see the last amendment below): a
listener declaring both `val name` and `fun nameGet()` clashed on a generated parameter name
(`nameGetPtr`), and a member-less listener skipped the Kotlin export while the C# `DllImport` was
still generated.

## Amendment (2026-10-04): slot names are unique, and a member-less listener binds

Closes the two residuals the previous amendment listed as inferred. Both are now reproduced and
fixed.

**Unique slot names.** The subscription export names each callback pair after its member
(`nameGetPtr`/`nameGetCtx` for `fun nameGet()`), and a listener `val name` takes the same prefix as
its getter slot. A listener declaring both generated `nameGetPtr` twice, on the Kotlin export
(`Conflicting declarations`) and on the C# `DllImport`. `listenerPropertySlots` now runs the property
slots through `withUniqueSlotPrefixes` (`ForwardInterfaceBridgePlanner.kt`), with the listener's
function names as the reserved set. The function keeps its name and the getter slot becomes
`nameGet_2` on both halves. A listener whose slots do not clash generates exactly what it did.

**A member-less listener binds.** `addInterfaceBridgeExports` returned early when the listener had
no function and no property slots, so the Kotlin export was never written while the C# half still
declared its import; the ADR-055 contract check then failed the build with
`ERROR_INTERNAL_GENERATOR_FAILURE` ("missing Kotlin export"). The early return is gone. The export
takes only the receiver and builds an empty `object : Listener`, which is the import the C# half
already declared, so `AddX(new Quiet())` subscribes and `Dispose()` releases it.

Evidence, verified: `Tier1InterfaceBridgeSlotNameTest` compiles both generated halves and a C#
consumer for the `val name` plus `fun nameGet()` listener and for a member-less listener (it also
asserts no skip warning for the pair), and `IntegrationTests/MarkerInterfaceTests.cs` subscribes and
unsubscribes a C# member-less listener on the native pipeline. Full `:nuget-processor:test`: 1698
passed; native pipeline `IntegrationTests` 3069, `LeakTests` 169, 7 AOT shapes. The slot-name
clash is verified by the Tier 1 cell only, not on the native pipeline.

## Amendment (2026-10-22): a listener `var` crosses as a getter and a setter slot

The 2026-10-04 amendment's `var` refusal is lifted. A `var` on the listener carries its ADR-084
getter slot followed by the `<name>Set` slot added by that ADR's 2026-10-22 amendment, so Kotlin
writing `listener.tag = value` lands on the C# object the listener was subscribed with, and the next
read sees it. The gate stays whole-pair and keeps refusing an inherited property
(`SKIPPED_UNSUPPORTED_INPUT`) and a type outside the slot vocabulary (`SKIPPED_UNSUPPORTED_RETURN`).
Evidence: `NameTagBoard` in `test-library`, `ListenerPropertyTests`, LeakTests row 8j-listener-var.

## Amendment (2026-10-23): a lambda-typed listener property

A listener's `val`/`var` of a lambda type, nullable and `suspend` included, is in the property
vocabulary. The C# property is the BCL delegate; Kotlin reads it through the subscription's bridge,
calls it, and writes a `var` back to your object ([ADR-236](236-lambda-properties-on-every-owner.md)).
Evidence: `Stopwatch`/`LapListener` in `test-library`, `LambdaPropertyOwnerTests`.

## Amendment (2026-12-23): a pair passes its listener and nothing else

Pair detection, here and for ADR-037's lambdas, asked only that one parameter be a listener. The
subscribe export calls `add{X}(listener)`, so `addTap(listener, litres)` failed the Kotlin compile of
the generated file, and so did a listener behind a defaulted parameter. A pair is a subscription now
only when the listener is the first parameter and every other one has a default or is a `vararg`.
A default counts wherever Kotlin lets it be written: on the member, on its `expect` half, or on the
root it overrides (`ForwardBridgeTypeClassifier.memberDefaultFlags`, the planner's own answer). With
`remove{X}` overloaded, the half is the last one declared, and when that takes something else there is
no pair. An overload beside a `remove{X}` that takes a lambda can then fail with
`ERROR_C_ENTRY_POINT_COLLISION`: give it a name of its own.

Any other interface pair is two ordinary members, `AddTap(ITapListener listener, int litres)` and
`RemoveTap(ITapListener listener)`. The second can't find the C# listener the first stored: each call
mints a new bridge object, which has no equality. Any other lambda pair (ADR-037) of a class or a
sealed arm is refused by name on both halves, `SKIPPED_UNSUPPORTED_INPUT`, because C# frees a per-call
delegate when `AddDrip` returns while Kotlin still holds it. A lambda pair an exported interface
declares is the exception: it stays two ordinary members, because `I<Name>` declares both and its
implementations have to carry them. Two limits: a class that gets the pair from such an interface and from a base class that refuses it
doesn't compile in C# (CS0535), and a pair that takes two lambdas is not refused.

A pair an `actual` class adds to its `expect` is refused too, when a listener member names a WinRT type
(ADR-246): it counts as Windows-only, and no other producer has its exports. One that needs more than
its listener is two ordinary members, and still fails the pack. So does a Windows-only pair on a sealed
arm or on a class with no `expect`: nothing here says whether the other targets have that class too.
Evidence: `Tier1ListenerPairParametersTest`, `Tier1WinRTListenerPairTest`, `Tier1SharedAbiStagingTest`.
