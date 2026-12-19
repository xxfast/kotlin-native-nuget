# Supported features

A scannable index of what maps to what, and in which direction. Look here to find out whether a
Kotlin or C# shape crosses the bridge at all, and what it becomes on the other side.

This page carries neither the how nor the why. How to use a mapping lives in the topic page linked
in the **Docs** column; why it maps that way lives in the
[architecture decision records](https://github.com/xxfast/kotlin-native-nuget/blob/main/docs/adr/README.md).

| Glyph | Meaning |
|---|---|
| `→` | Kotlin → C#: a Kotlin feature you author, surfaced as C# (forward, code generation) |
| `←` | C# → Kotlin: a feature from a consumed C# NuGet package, surfaced as Kotlin (reverse) |
| `⇄` | both directions |
| `⇸` | Kotlin ⇸ C#: a Kotlin feature with no C# projection; the row says why and what the processor does with it |

`⇄` is the target state. Where a row is one way, the **Notes** say whether the gap is fundamental
(the reverse direction reads a compiled assembly you do not own, so some source-only Kotlin
concepts cannot round-trip) or simply not built yet: see
[ROADMAP.md](https://github.com/xxfast/kotlin-native-nuget/blob/main/ROADMAP.md).

<!-- Editors: Notes is one clause of at most 200 characters: what the consumer
gets and the one thing that differs from naive expectation. Asymmetry is written `→ … · ← …`. No
footnotes, no `[n]` markers, no history, no diagnostic-code inventories. `scripts/verify-features.sh`
enforces this and the Docs CI runs it. -->

## Primitives

Primitive types follow the standard [Kotlin/Native C interop mappings](https://kotlinlang.org/docs/mapping-primitive-data-types-from-c.html#inspect-generated-kotlin-apis-for-a-c-library).

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| `Byte` / `Short` / `Int` / `Long` | ⇄ | `sbyte` / `short` / `int` / `long` |  | [Primitives and strings](primitives-and-strings.md) |
| `UByte` / `UShort` / `UInt` / `ULong` | ⇄ | `byte` / `ushort` / `uint` / `ulong` |  | [Primitives and strings](primitives-and-strings.md) |
| `Float` / `Double` | ⇄ | `float` / `double` |  | [Primitives and strings](primitives-and-strings.md) |
| `Boolean` | ⇄ | `bool` |  | [Primitives and strings](primitives-and-strings.md) |
| `Char` | → | `char` | A UTF-16 code unit, at a property, parameter, method return and `List`/`Map`/`Set` component. A lone surrogate does not round-trip and is out of scope. | [Primitives and strings](primitives-and-strings.md) |
| `String` | ⇄ | `string` | UTF-8 marshalling. | [Primitives and strings](primitives-and-strings.md) |
| `T?` (nullable primitive) | → | `T?` | Property getters use a two-call has-value pair; top-level, method and extension returns use one call. `Char?` and `Boolean?` bind at every ordinary position. The reverse direction is not built yet. | [Primitives and strings](primitives-and-strings.md) |
| `String?` | ⇄ | `string?` | → single call, `null` rides a null pointer and a nullable parameter carries `?` · ← nullability read from `NullableAttribute`; oblivious metadata binds non-null, with a warning | [Primitives and strings](primitives-and-strings.md) |
| exported class type, nullable (`Foo?`), as a **parameter** | → | `Foo?` | `null` rides `IntPtr.Zero`, so no has-value pair is needed. Bound on the class-method, constructor and top-level-function routes. | [Classes and objects](classes-and-objects.md) |
| `kotlin.time.Instant` / `Instant?` | → | `System.DateTimeOffset` / `DateTimeOffset?` | Property, parameter, return. Kotlin to C# truncates below 100ns and throws outside years 0001-9999. Also a collection component and a `suspend`/`Flow` parameter or element. | [Primitives and strings](primitives-and-strings.md) |
| `kotlin.uuid.Uuid` / `Uuid?` | → | `System.Guid` / `Guid?` | Crosses as RFC 9562 text on the `String` wire, so `Uuid?` rides a null pointer. Exact both ways, `Guid.Empty` is `Uuid.NIL`. Also a collection component and a `suspend`/`Flow` parameter or element. | [Primitives and strings](primitives-and-strings.md) |
| `kotlin.time.Duration` / `Duration?` | → | `System.TimeSpan` / `TimeSpan?` | Ticks. Kotlin to C# truncates below 100ns and throws for infinite or out-of-range values; C# to Kotlin is exact within ±146y. Also a collection component and a `suspend`/`Flow` parameter or element. | [Primitives and strings](primitives-and-strings.md) |
| `ByteArray` / `ByteArray?` | → | `byte[]` / `byte[]?` | Copied on every crossing, never a view. Binds at a property, parameter, return, `List` element, `Map` value, `suspend` parameter and return, and `Flow` parameter and element. | [Primitives and strings](primitives-and-strings.md) |
| `Any` / `Any?` | → | `object` / `object?` | At every position, the runtime C# value (boxed primitive, wrapper you dispose, struct, collection); `Box<*>` is `Box<object?>`; a C# object Kotlin has no type for stays opaque. | [Primitives and strings](primitives-and-strings.md) |

## OOP constructs

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| `class` | ⇄ | `class` | → `IDisposable` over an opaque handle; nested types stay nested, even a subclass in its own `open` base; an unexported supertype is dropped, its members re-homed · ← `AutoCloseable` over a handle | [Classes and objects](classes-and-objects.md) · [Objects and handles](objects-and-handles.md) |
| wrapper dropped without `Dispose()` | → | released when the .NET GC finalizes it | Eventually, on the finalizer thread, never at process exit; `Dispose()` stays prompt. A discarded `AddX` subscription keeps delivering until its owner is released. | [Classes and objects](classes-and-objects.md) |
| dependency-module type (cross-module export) | → | same class, generated into this module's package | A type your API exposes but a dependency declares is admitted by `include`/`rootPackage` or by an additive `admit(...)`; whatever is left out skips, named. | [NuGet DSL](nuget-dsl.md) |
| constructor | ⇄ | `new Foo(...)` | → defaults widen to one nullable signature, `null` meaning unset; a class with no bridgeable constructor is factory-only and says so · ← each public `.ctor` becomes a secondary constructor | [Classes and objects](classes-and-objects.md) · [Instance members](instance-members.md) |
| `data class` | → | `sealed class : IEquatable<T>` (plain data), `class` (otherwise) | All plain-data components: a value, no handle or `Dispose`, `==` is Kotlin `equals`; members, `Copy` and `init` rerun in Kotlin per call. Otherwise a disposable handle class. | [Data classes](data-classes.md) |
| `interface` | ⇄ | `interface` | → `I`-prefixed, base inherited, `var` gets a setter, async members declared (`IAsyncDisposable`); a return backs a wrapper, a C# impl passes back · ← handle-backed `interface` a class implements | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) · [The bridgeable subset](bridgeable-subset.md) |
| `abstract class` | → | `abstract class` | Subclasses inherit the handle; an unimplemented member renders `public abstract`, an unbridgeable one skips, named. A value typed as the class is an internal subclass, not the Kotlin one. | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `sealed class` | → | `abstract class` | Arms are nested/sibling classes via `FromHandle`; `suspend`/`Flow` members bind on the base, which owns the scope (a generic base: `suspend`/`Flow` on each arm); an unexported supertype re-homes. | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `sealed interface` | → | `abstract class`, or `interface I<Name>` when an arm has a class base or a second sealed parent | Binds at every sealed position; a returned value is the concrete arm. A superclass on one arm flips `Pulse` to `IPulse`; implementing `I<Name>` in C# does not compile. | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `object` | ⇄ | `static class` | → singleton; methods and its own `val`/`var` properties bind as statics, a `const val` becomes a real `const` · ← a consumed static class becomes a Kotlin `object` | [Objects and companions](objects-and-companions.md) · [Static classes and methods](static-classes-and-methods.md) |
| `data object` (in sealed) | → | sealed subclass | Binds `Equals`, `GetHashCode` and `ToString` like a `data class` arm, plus its own properties and declared methods, taking the handle receiver rather than going static. | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `enum class` | ⇄ | `enum` | → extension methods; companion members are statics on `{Enum}Extensions`; `Mood?` binds `Nullable<Mood>` · ← acronym runs stay whole (`HTTPStatus` → `HTTP_STATUS`) | [Enums](enums.md) · [The bridgeable subset](bridgeable-subset.md) |
| `data class` | ← | `struct` (`readonly record struct`, etc.) | Reverse only: the value decomposes onto the wire, so there is no handle and no `close()`. Components come from a state-covering constructor, else from declaration order. | [Structs](structs.md) |
| companion object | → | static members |  | [Objects and companions](objects-and-companions.md) |
| `annotation class` | ⇸ |  | Fundamental: there is no C# projection of a Kotlin annotation. A public one skips once, named, and using it on an exported declaration changes nothing. | [Publishing Kotlin to C#](forward-overview.md) |
| `kotlin.sequences.Sequence<T>` | ⇸ |  | No eager-copy story exists for a lazy sequence, so a parameter, return or property carrying one skips, named, and the C# declaration that lost it says so in `<remarks>`. | [Collections](collections.md) |
| declaration marked with an author's `@RequiresOptIn` marker | ⇸ |  | A marked type is never declared; a marked member skips while its owner still exports. `publish { exportMarkers(...) }` waives a named marker so its declarations keep exporting. | [Publishing Kotlin to C#](forward-overview.md) |
| `expect`/`actual class`/`interface`/`enum class`/`value class`, `fun`, `val`, `object` | → | ordinary declaration | The `actual` is the export root, indistinguishable from a non-`expect` declaration once exported. An `actual typealias` erases to its target. | [Expect and actual](expect-actual.md) |

## Properties and top-level declarations

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| member property (get/set) | ⇄ | property (get/set) | → nullable and handle-typed properties; an inherited unimplemented member renders `abstract`; no public setter, or an override of a base with none, binds get-only · ← `val` read-only, `var` settable | [Classes and objects](classes-and-objects.md) · [Instance members](instance-members.md) |
| `@CSharpName("X")` on a `fun` or property | → | member named `X` | Sets one `fun` or property's exact C# name, verbatim with no `Async` suffix. Overrides inherit it; a keyword is `@`-escaped. | [Instance members](instance-members.md) |
| instance method return (object, `T?`, `List`/`Map`/`Set`, enum, `Char`, `String?`, `Int?`, …) | → | matching C# return type | Same plan cascade as a property getter, except a nullable numeric return uses a single call: a method may have side effects and cannot be invoked twice. | [Classes and objects](classes-and-objects.md) |
| top-level function | → | `static class` method, `PascalCase` | One static class per source file. A file whose every declaration skips emits no class at all, and a name colliding with a same-file top-level property fails generation. | [Top-level declarations](top-level-declarations.md) |
| top-level property | → | static property | get and set, including nullable. | [Top-level declarations](top-level-declarations.md) |
| `const val` | → | `const` | Value is the compiler's evaluated constant, so an expression or a dependency const binds; hex/underscore literal spelling isn't kept. | [Top-level declarations](top-level-declarations.md) |
| extension function | → | static method | A real C# extension method on every receiver a parameter binds as, generic and bare `T` included; `Int?` binds as `this int?`, so a bare `int` call is CS1929. | [Extensions](extensions.md) |
| dependency-module extension function (`fun Gadget.state()`) | → | static extension method, as if declared here | Exported only when named by `admitCallable("pkg.state")`; an unnamed one is silently absent, a plain top-level function skips. | [Extensions](extensions.md#dependency-extensions) |
| extension property | → | C# 14 `extension` property (`cat.IsKitten`) | Same receivers as a function, generic ones as `extension<T>(...)`; `Int?` is `extension(int? receiver)`. A shadowing member or same-named function skips it, named. | [Extensions](extensions.md) |
| bare `T` extension receiver (`fun <T : Pet> T.f()`) | → | `F<T>(this T) where T : IPet` | Homes on the first bound's `{Bound}Extensions`; an unbounded `T` lands on `ObjectExtensions` and shows on every C# type in that namespace. | [Extensions](extensions.md) |
| star-projected extension receiver (`Bindle<*>`, `List<*>`) | → | `IsPacked<TBindle>(this Bindle<TBindle>)` | A synthesized type parameter named after the class; a projection stays refused at every other position. | [Extensions](extensions.md) |
| member extension (`class G { fun Cat.brush() }`) | → | instance method `g.Brush(cat)` | The receiver is the first parameter, named `receiver`; C# cannot declare an extension in a non-static class. | [Extensions](extensions.md) |
| member extension property (`class G { val Cat.nick }`) | → | accessors `g.GetNick(cat)`, `SetNick(cat, v)` | The receiver is the first parameter; a `Flow` typed one is a flow method `Stream(cat)`. | [Extensions](extensions.md) |
| member extension in an `object`, companion, enum, value class, sealed type or interface | → | static, `this`-enum or instance method taking the receiver first | Property or function, `suspend` and `Flow` included; the enum and value class async forms name it `receiver_`. | [Extensions](extensions.md) |

## Generics

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| `class<T>` | ⇄ | `class<T>` | → type-erased wrapper; a bare `T` carries `null` unless bound non-null · ← bound per closed instantiation; BCL ones are diagnosed | [Generics](generics.md) · [Generic types](generic-types.md) |
| a closed `Box<String>` at a property, parameter, return or element | → | `Box<string>` | A returned wrapper is yours to dispose, a passed one is borrowed; a `List` argument skips, named, and `Box<*>` is `Box<object?>`. | [Generics](generics.md) |
| a generic interface at any position (`Keepsake<String>`) | → | `IKeepsake<string>`, implementable in C# | A Kotlin value is the wrapper `Keepsake<T>`, yours to dispose; your own implementation comes back as itself, also in a collection or `Box`. `suspend` and `Flow` members bind, in C# too. | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| generic `sealed class<T>` | → | `abstract class Outcome<T>`, arms on a non-generic `Outcome` | An arm fixing the argument (`Err : Outcome<Nothing>`) is generic too (`Err<T>`); a Kotlin-generic arm binds `suspend`, `Flow`, callbacks and stored pairs over `T`; `Outcome<*>` skips. | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `class<T>(...)` constructor | ⇄ | typed constructors | → typed, `null`-capable arguments, one entry point per `T` · ← one Kotlin constructor per unambiguous instantiation; two that erase alike are both dropped | [Generics](generics.md) · [Generic types](generic-types.md) |
| a method declared on a `class<T>` | → | instance method on the generic carrier | Every `T` position crosses as a handle, `T` in a lambda or a `Flow` included; `suspend` members bind; a generic subclass is refused; `List<T>` binds as `IReadOnlyList<T>`. | [Generics](generics.md) |
| a property declared on a `class<T>` | → | its own C# type | `T`/`T?` properties cross as a handle, a `var` with a setter; every other declared type (`String`, `Cat`, ...) keeps its own C# type, never `T`. | [Generics](generics.md) |
| a type nested in a `class<T>`, or a generic class nested in a class | → | `Box.Lid` on a non-generic static `Box` · `Outer.Inner<T>` | Never `Box<int>.Lid`; an `inner class` of `Box<T>` sits there with `T` first (`Box.Seal<T>(box)`). | [Classes and objects](classes-and-objects.md) |
| top-level `fun <T> f()` | → | static generic method `T F<T>(T value)` | Every `T` crosses boxed, `where` carries bounds; `reified` reifies at its bound (`Any?` if none); a `suspend` lambda or `Flow` signature skips, named. | [Generics](generics.md) |
| `suspend fun <T>` (top-level, class member, sealed arm, `object`, companion) | → | `Task<T> FAsync<T>(T value, CancellationToken)` | `T` boxed as in a generic method, `List`/`Set`/`Map` of `T` too, `T : Enum<T>` included; an out-of-bound `T` faults the `Task`. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend` member of an `object`, companion, extension, enum or value class | → | static or extension `Task<T> FAsync(..., CancellationToken)` | Each call runs on its own scope, so only the token cancels it; a companion and an instance `FAsync` with equal parameters is a build error. | [Coroutines and Flow](coroutines-and-flow.md) |
| `Flow<T>` / `StateFlow<T>` / `MutableStateFlow<T>` member of a `class<T>` | → | `KotlinFlow<T>` / `KotlinStateFlow<T>` / `KotlinMutableStateFlow<T>` | The class is `IAsyncDisposable`; `.Value` is writable for a `T` with at most one bound. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend` member of a `class<T>` or generic sealed arm | → | `Task<T> TakeAsync(CancellationToken)` | The class is `IAsyncDisposable`; `T` boxed, multi-bound `T` and `M : Enum<M>` work. Not an inner class or a generic sealed base. | [Coroutines and Flow](coroutines-and-flow.md) |
| `fun <T>` returning `Flow<T>` (class member) | → | `KotlinFlow<T> F<T>(T value)` | `T` boxed as in a generic method, `where` clauses kept; an out-of-bound `T` faults the stream. Also binds on an `object`, companion, top level, enum and value class (generic too). | [Coroutines and Flow](coroutines-and-flow.md) |
| `fun <T> f(list: List<T>)` (also `Set`, `Map`) | → | `IReadOnlyList<T> F<T>(IReadOnlyList<T> list)` | `T` is inferred, also with `T : Enum<T>` or several bounds; a `Map` key needs a non-null bound (`K : Any`); a returned wrapper element is yours to dispose. | [Generics](generics.md) |
| `fun <T> f()` on a class, `object`, companion or sealed class | → | generic method `T F<T>(T item)` | `T` crosses as a handle, bounds become `where`; binds in `List<T>`, `Box<T>`, a lambda and a `Flow` parameter; interface, enum, value class, `reified` and a class `Flow` return skip, named. | [Generics](generics.md) |
| a C#-implemented interface at an erased generic position (lambda, `fun <T>`, `class<T>`) | ⇄ | the interface itself, not its backing wrapper | → returns the same instance · ← a Kotlin-backed value at `T = IFoo` materialises as `IFoo` | [Generics](generics.md) · [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `<T : Bound>` constraint | → | `where T : ...` | `T : Any` is `where T : notnull`; `Enum<T>` is `struct, global::System.Enum`, also as an element; a stdlib bound (`Comparable<T>`) is dropped, so a `T` outside it throws; several bounds each list. | [Generics](generics.md) |
| `out T` / `in T` variance | → | `out T` / `in T` |  | [Generics](generics.md) |
| `typealias` | → | the underlying type | Use-site `?` and a substituted generic alias (`Box<Int>`) bind as the written-out type on every route; a parameter nested in the RHS stays a named skip. | [Generics](generics.md) |

## Collections

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| `List<T>` | → | `IReadOnlyList<T>`, `KotlinList<T>` (returned list of objects) | Eager copy, settable when every component is wrappable. A returned list of objects is a disposable `KotlinList<T>`: dispose it to release every element, or `Keep` one. | [Collections](collections.md) |
| `MutableList<T>` | → | `IList<T>` | Eager copy; a parameter never writes back to Kotlin. Settable as a property when every component is wrappable; `T` may itself be a collection. | [Collections](collections.md) |
| `Map<K,V>` | → | `IReadOnlyDictionary<K,V>` | Eager copy at a property, return and parameter; a key or value may be a scalar, enum, handle, interface or collection. A nullable key (`Map<K?, V>`) has no route anywhere. | [Collections](collections.md) |
| `MutableMap<K,V>` | → | `IDictionary<K,V>` | Eager copy; a parameter never writes back. Settable as a property when every component is wrappable; `V` may itself be a collection. | [Collections](collections.md) |
| `Set<T>` | → | `IReadOnlySet<T>` | Eager copy at a property, return and parameter, over the same component set as `Map`, interfaces included (compared by reference). | [Collections](collections.md) |
| `MutableSet<T>` | → | `ISet<T>` | Eager copy; a parameter never writes back. Settable as a property when every component is wrappable; `T` may itself be a collection. | [Collections](collections.md) |
| a returned `List`, `Set` or `Map` whose Kotlin read throws | → | a C# exception | Instead of an aborted process; the wrappers already read are released by the failing read. | [Collections](collections.md) |
| `T?` (nullable collection reference) | → | `T?` | `null` crosses as `IntPtr.Zero`, independent of component nullability. Accessors, method and extension returns, `suspend` returns and `Flow`/`MutableStateFlow` elements carry it. | [Collections](collections.md) |
| `List<T>` / `Set<T>` / `Map<K,V>` (always read-only, never `Mutable*`) | ← | `IEnumerable<T>`, `IReadOnlyCollection<T>`, `IReadOnlyList<T>`, `ICollection<T>`, `IList<T>`, `List<T>` (→ `List<T>`); `IReadOnlySet<T>`, `ISet<T>`, `HashSet<T>` (→ `Set<T>`); `IReadOnlyDictionary<K,V>`, `IDictionary<K,V>`, `Dictionary<K,V>` (→ `Map<K,V>`) | Reverse only: an eager copy, so every C# shape binds read-only at every position. A mutable Kotlin type would let an `add` compile and change nothing. Map keys are never nullable. | [Reverse collections](reverse-collections.md) |

## Functions and lambdas

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| `(T) -> R` property (Kotlin → C#) | ⇄ | `Func<>` / `Action<>` property | Every owner, nullable and `suspend` too; a `var` takes any C# delegate. Nothing to dispose; the GC frees the Kotlin handle. | [Lambdas and callbacks](lambdas-and-callbacks.md) |
| function returning a lambda | ⇄ | `Func<>` / `Action<>` return | → every owner, `suspend` and nullable too, nothing to dispose · ← a member of a C# implementation of a Kotlin interface may return a delegate Kotlin calls | [Lambdas and callbacks](lambdas-and-callbacks.md) |
| `(T) -> R` parameter (C# → Kotlin) | → | `Func<>` / `Action<>` | Per-call, arity 0-3; payload and result take `Char`, nullables, collections, value classes, `T`, `Any` and bound interfaces. Throwing lambda is catchable. 4+ parameters, `Pair`, `IntArray` refuse. | [Lambdas and callbacks](lambdas-and-callbacks.md) |
| stored callback parameter | → | `IDisposable` subscription | Subscribe and dispose; `AddX(null!)` throws `ArgumentNullException`. Payload and result as a lambda parameter, on a generic owner or sealed arm too. A refused payload refuses the pair, named. | [Lambdas and callbacks](lambdas-and-callbacks.md) |
| Kotlin lambda at a bound delegate parameter | ← | `Func<>` / `Action<>` / `Predicate<T>` / `Comparison<T>` / `Converter<,>` / package-declared `delegate` parameter | A bound method or constructor's delegate parameter takes a plain Kotlin lambda, `Invoke` arity up to 4. The C# delegate owns its lifetime. Async delegates are not bound yet. | [Reverse delegates](reverse-delegates.md) |
| interface parameter (C# → Kotlin) | → | C# implements `I`-prefixed type | `add`/`remove` paired, `IDisposable`, generic owners too; a `var` write lands on your object; lambda properties bind. An unsupported member refuses the pair, named; a throwing one is catchable. | [Lambdas and callbacks](lambdas-and-callbacks.md) |
| a bound C# interface in a lambda payload or result | ⇄ | the interface itself, `Func<IFeedable, int>` | The lambda receives the object you implemented, and a result you return is the one Kotlin reads; plain, `suspend`, stored, returned and property lambdas. | [Lambdas and callbacks](lambdas-and-callbacks.md) · [The bridgeable subset](bridgeable-subset.md) |
| a bound C# interface at a property, collection, `suspend`, `Flow`, `Result` or `Any` position | → | the interface itself, `IFeedable Tenant { get; set; }`, `IReadOnlyList<IFeedable>` | The same C# object comes back; property, nullable, collection, `suspend`, `Flow`, `Result`, `Any`. A crossed object is two unequal Kotlin proxies, so `Set.contains` and `Map.get` miss. | [The bridgeable subset](bridgeable-subset.md) |
| `inline fun` | → | regular method |  | [Top-level declarations](top-level-declarations.md) |
| `inline fun <reified T>` | → | generic method | Binds at top level, reified at its bound; on a member or with `T : Enum<T>` it skips, named. | [Generics](generics.md) |
| value class (`value`/`inline class`) | → | underlying type / record struct | A `readonly record struct`; members bind, a failing receiver `init` throws. `default(V)` over a `ByteArray`, collection or interface is refused. A `ByteArray` or collection struct compares by content. | [Value classes](value-classes.md) |
| value class at an ordinary position | → | the same record struct | Over a bound underlying (`Char`, sealed, `Instant`, a collection, an interface, a bound C# interface), nullable too; `Nick?` stays apart from `Nick(null)`. Inherited members never bind. | [Value classes](value-classes.md) |
| value class as a `List`/`Map`/`Set` component | → | the same record struct, in `IReadOnlyList<T>`/`IReadOnlyDictionary<K,V>`/`IReadOnlySet<T>` etc. | Element, map key or map value, over a bound underlying; `List<Nick?>` keeps `null` apart from `Nick(null)`. Over a bound C# interface or runtime class it binds in a `List`. | [Value classes](value-classes.md) |
| generic value class (`value class Sticker<T>(val value: T)`, phantom `Decal<T>` too) | → | `readonly record struct Sticker<T>(T Value)` | Binds at every position, over a `List<T>` too (`Bundle<T>`). `Opt<T?>` closed at `Int` is `Opt<int?>`. `Sticker<*>` is a method type parameter. Primary `init` runs on first crossing. | [Value classes](value-classes.md) |
| same-name function overloads | ⇄ | method overload set | → one natural C# overload set per container, the numbering hidden on the export symbol; a pair differing only in reference nullability fails generation · ← each member keeps its Kotlin name | [Classes and objects](classes-and-objects.md) · [The bridgeable subset](bridgeable-subset.md) |
| function/method default parameters | → | one widened signature | Any subset settable by name; nullable params use `KotlinOptional<T>`. Cap of 8; a shorter overload wins; a lambda default stays Kotlin-only. A `ByteArray` value class (struct too) keeps its default. | [Classes and objects](classes-and-objects.md) |

## Exception handling

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| thrown exception | ⇄ | `KotlinException` | → shared identity; mapped types keep BCL bases · ← throws surface as `NugetManagedException`; .NET type mapping, stack and causes are not built | [Exceptions](exceptions.md) · [The bridgeable subset](bridgeable-subset.md) |
| stack trace | → | `KotlinStackTrace` property | Kotlin frames only, host frames trimmed; a cause arrives only as `InnerException`, not as a `Caused by:` section. | [Exceptions](exceptions.md) |
| `e.cause` | → | `InnerException` | The cause chain is preserved. | [Exceptions](exceptions.md) |
| `IllegalArgumentException` etc., `kotlinx.io.IOException`, `NullPointerException` | → | `ArgumentException`, `IOException`, `NullReferenceException` etc. | Subclasses map too; `catch (KotlinException)` no longer catches them, filter `e is IKotlinException`. A null message reads the Kotlin type name. | [Exceptions](exceptions.md) |
| exported `Throwable` subclass | → | a C# exception type mirroring the Kotlin hierarchy | Catchable by type with members readable; it owns a Kotlin handle, so `Dispose()` it. A C# `throw` into Kotlin is not supported. | [Exceptions](exceptions.md) |
| `Throwable` / `Throwable?` in a property, return, `suspend`/`Flow`, `List` or `Map` value, lambda, interface slot or parameter | → | `System.Exception?` | Out: an unthrown exception, a snapshot per read. In: any exception arrives as a `NugetManagedException`, type name and message only. Not bound: `Set` element, `Map` key, `MutableStateFlow`. | [Exceptions](exceptions.md) |
| `Result<T>` return | → | `T`, failure thrown, and `bool TryX(..., out T, out Exception?)` | `TryX` is false for a modelled failure and still throws for a thrown exception, so `runCatching` failures read as false. `Result<Unit>` is `void`; a property, parameter or element skips, named. | [Exceptions](exceptions.md) |
| `suspend` function returning `Result<T>` | → | `Task<T>` | On every `suspend` owner; a failure faults the task with the mapped exception. There is no `TryXAsync` twin. | [Coroutines and Flow](coroutines-and-flow.md) |
| property getter / setter throws | → | propagated |  | [Exceptions](exceptions.md) |
| constructor / `init` throws | → | propagated | Primary, secondary, a data class `copy()`, and generic and value class constructors. | [Exceptions](exceptions.md) |

## Async and coroutines

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| `suspend fun` | → | `async` / `Task<T>` | Two `suspend` overloads, on a class, an interface, a sealed base or arm, or at the top level, collapse into one C# overload set. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend fun` returning `T?` | → | `Task<T?>` | A nullable string, object or primitive return carries its `?` on both sides of the bridge. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend fun` returning or taking a dependency-module type, top-level or on a class | → | the same mapped C# type | Admits like any other position; out-of-scope skips named via `admit(...)`, never an undeclared spelling. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend fun` returning a value class or enum | → | record struct / enum, unboxed or cast on completion | Null-guarded when nullable. A generic value class (`Sticker<Int>`) and a nullable-underlying one (`Nick`) bind too. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend fun` returning an interface type, top-level or nested | ⇄ | `Task<IFoo>` | → completes with the interface itself, nullable included · ← a value stored through a C# implementation comes back as the caller's own instance, not a fresh wrapper | [Coroutines and Flow](coroutines-and-flow.md) · [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `suspend (T) -> R` lambda property or return | ⇄ | `Func<T, CancellationToken, Task<R>>` | The same shape as a `suspend` lambda parameter; nullable, and a `var` takes an async delegate. A returned one is the same delegate. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend (T) -> R` parameter (C# → Kotlin) | → | `Func<T, CancellationToken, Task<R>>` | Arity 0-3, constructors included; payloads as a lambda parameter. Kotlin owns the delegate until a GC round. A nullable lambda binds as `Func<..>?`; a `Throwable` result is a `Task<Exception>`. | [Coroutines and Flow](coroutines-and-flow.md) |
| plain `(T) -> R` parameter on a `suspend` or `Flow`-returning member | → | `Action<>` / `Func<>` on `XAsync(..., CancellationToken)` or the `KotlinFlow<T>` method | Every owner; kept alive until the `Task` ends or the enumeration ends, or until a returned `KotlinFlow` is disposed. Null throws `ArgumentNullException`. | [Coroutines and Flow](coroutines-and-flow.md) · [Lambdas and callbacks](lambdas-and-callbacks.md) |
| `Flow<T>` parameter (C# → Kotlin) | → | `IAsyncEnumerable<T>` | Primitive, `String` or own `T` elements, constructors included. `Flow<T>?` takes `IAsyncEnumerable<T>?`. One enumerator per collect. A `StateFlow` parameter refuses by name. | [Coroutines and Flow](coroutines-and-flow.md) |
| structured concurrency | → | honoured |  | [Coroutines and Flow](coroutines-and-flow.md) |
| coroutine cancellation | → | `CancellationToken` | Suspend lambdas included. | [Coroutines and Flow](coroutines-and-flow.md) |
| in-flight async drain | → | `IAsyncDisposable` | Graceful drain, owned by the first class in the chain, sealed base, or reachable interface that declares a `suspend` or `Flow` member. A refused-only owner gets neither scope nor interface. | [Coroutines and Flow](coroutines-and-flow.md) |
| `Flow<T>` | → | `IAsyncEnumerable<T>` | Cold streams at a method or property return; a `var` on a class, interface, sealed type or generic class takes any flow, one made in C# too. A slow reader stalls the producer one item ahead. | [Coroutines and Flow](coroutines-and-flow.md) |
| `Flow` family member of the top level, an `object`, a companion, an enum, a value class or a sync extension | → | static `KotlinFlow<T>` and its hot variants; `this` extension for an enum body (properties too) or an extension | Each enumeration runs on its own scope; a cold flow needs no `Dispose()`, a held `Mutable*` holder does. A `var` binds its setter: a `set` accessor, or `Set<P>(...)` on an enum body. | [Coroutines and Flow](coroutines-and-flow.md) |
| member types of an interface a C# class implements | → | the member as `I<Name>` declares it | Classes, collections, value classes, nullables, `Instant`, `ByteArray`, lambdas and any flow cross, any arity; a member's own `<R>` is erased to `object?`. | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `suspend` and `Flow` members of an interface a C# class implements | → | `Task<R> FooAsync(.., CancellationToken)`, `KotlinFlow<T> Bar()` | Kotlin awaits and collects them; cancellation reaches your token. `KotlinFlow<T>.From` makes a flow, `Create` a hot one; a `Flow<Throwable>` and a generic `Flow<T>` work. | [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) · [Coroutines and Flow](coroutines-and-flow.md) |
| `Flow<T?>` (nullable element) | → | `KotlinFlow<T?>` | A null emission is a genuine item, not the end of the stream, for an interface, `String?` or `Int?`. | [Coroutines and Flow](coroutines-and-flow.md) |
| `Flow<T>?` (nullable member) | → | `KotlinFlow<T>?` / `Task<KotlinFlow<T>?>` | `null` when the Kotlin member is null: a property, method or `suspend fun`, on every owner. A method is called twice (presence, then collection), so keep it pure. | [Coroutines and Flow](coroutines-and-flow.md) |
| `Flow<T>` of an interface element type (top-level or nested interface, class-method `Flow` positions only) | ⇄ | `KotlinFlow<IFoo>` | → the element is spelled with the interface itself, nullable included · ← a value stored through a C# implementation comes back as the caller's own instance | [Coroutines and Flow](coroutines-and-flow.md) · [Interfaces, abstract and sealed](interfaces-abstract-sealed.md) |
| `StateFlow<T>` / `MutableStateFlow<T>` | → | `KotlinStateFlow<T>` / `KotlinMutableStateFlow<T>` (`.Value` + `IAsyncEnumerable<T>`) | Hot, always current. A declared `MutableStateFlow<T>` (not narrowed to `StateFlow<T>`) gets settable `.Value`, `CompareAndSet` and `Update`; nullable and class `suspend` returns included. | [Coroutines and Flow](coroutines-and-flow.md) |
| `StateFlow<T?>` / `StateFlow<T>?` | → | `KotlinStateFlow<T?>` / `KotlinStateFlow<T>?` | A nullable element and a nullable member, independently or combined. | [Coroutines and Flow](coroutines-and-flow.md) |
| `StateFlow<T>` bound to XAML | → | `flow.AsNotifying()`: `KotlinStateFlowObservable<T>` (`INotifyPropertyChanged`, `IDisposable`) | Opt-in; `Value` raises `PropertyChanged` on the captured context. Dispose it, or it keeps delivering. | [Coroutines and Flow](coroutines-and-flow.md) |
| `SharedFlow<T>` / `MutableSharedFlow<T>` | → | `KotlinSharedFlow<T>` / `KotlinMutableSharedFlow<T>` | `ReplayCache`; a declared `MutableSharedFlow<T>` of a settable element (value classes, nullable collections too) adds `EmitAsync`, `TryEmit`, `SubscriptionCount`. Never ends: bound it. | [Coroutines and Flow](coroutines-and-flow.md) |
| `StateFlow<E>` / `Flow<E>` of an enum or value class element (nullable included) | → | `KotlinStateFlow<E>` / `KotlinFlow<E>` | `.Value` and `await foreach` return the C# enum or record struct. A `MutableStateFlow` of an enum (nullable too), or of a value class over any bound underlying (`Char` and sealed too), is settable. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend fun` returning `StateFlow<T>` | → | `Task<KotlinStateFlow<T>>` | Stays a `Task`. Class, top-level and static owners; nullable element or holder binds as `T?`. A `List`/`Set`/`Map` element binds read-only; a `MutableStateFlow` of one, nullable too, is settable. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend fun` returning `Flow<T>` | → | `Task<KotlinFlow<T>>` | Await acquisition once; dispose the acquired holder separately from its owner. | [Coroutines and Flow](coroutines-and-flow.md) |
| `Flow<E>` / `StateFlow<E>` as the type argument of a generic class (`Box<Flow<E>>`) | → | `Box<KotlinFlow<E>>` / `Box<KotlinStateFlow<E>>` | `box.Value` mints a new holder per read that owns its collection scope; dispose it. Read-only: a `MutableStateFlow` argument is not settable. | [Coroutines and Flow](coroutines-and-flow.md) |
| `List`/`Set`/`Map` parameter (nullable too) on a `Flow`/`StateFlow`-returning or `suspend` member | → | the collection type, never `IntPtr` | `null` crosses as Kotlin `null`. Converted eagerly, before the coroutine starts, so the handle is call-scoped; `.Value` re-marshals per read. Any other generic parameter skips, named. | [Coroutines and Flow](coroutines-and-flow.md) |
| `List`/`Set`/`Map` return on a `suspend` member | → | `Task<IReadOnlyList<T>>` / `Task<IReadOnlySet<T>>` / `Task<IReadOnlyDictionary<K, V>>` | Spelled and read as the property route spells the same type; `?` and a sealed-base element bind. A closed `Box<T>` binds; every other generic `suspend` return skips, named. | [Coroutines and Flow](coroutines-and-flow.md) |
| A class, `object`, sealed base, or sealed subclass parameter on a `Flow`/`StateFlow`-returning or `suspend` member | → | the mapped C# type, spelled exactly as the return position on the same member, passed as `x._handle` | Nullable binds as `T?`, `null` crossing as no handle. | [Coroutines and Flow](coroutines-and-flow.md) |
| An enum parameter on a `Flow`/`StateFlow`-returning or `suspend` member | → | the mapped C# enum type | Bound by ordinal: `(int)x` in C#, `Q.entries[x]` in Kotlin. | [Coroutines and Flow](coroutines-and-flow.md) |
| `Instant`, `Duration`, `Uuid`, `ByteArray`, a plain interface or a value class as a `suspend`/`Flow` parameter, result or element | → | `DateTimeOffset`, `TimeSpan`, `Guid`, `byte[]`, the interface, the record struct | Nullable too. A `default(V)` over a `ByteArray`, collection or interface throws `ArgumentException`; `init` runs in Kotlin. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend` extension or value-class member on a generic, collection, interface, enum, `Uuid`, `Instant`, `Duration`, `ByteArray` or value class receiver | → | `this` extension, or an instance method on the record struct | The receiver is a leading parameter on its own wire, nullable too; the same types bind as a `suspend` parameter. | [Coroutines and Flow](coroutines-and-flow.md) |
| `MutableStateFlow` / `MutableSharedFlow` of `Instant`, `Duration`, `Uuid` or a wire value class | → | `KotlinMutableStateFlow<T>` / `KotlinMutableSharedFlow<T>` | Writes cross as ticks or text, or through the value class box pair. An awaited `StateFlow` of one reads too. | [Coroutines and Flow](coroutines-and-flow.md) |
| A nullable primitive/`Char`/`String` parameter on a `Flow`/`StateFlow`-returning or `suspend` member | → | `int?`/`char?`/`bool?`/`string?` |  | [Coroutines and Flow](coroutines-and-flow.md) |
| A default argument on a scalar/`String`/enum/handle parameter of a `Flow`/`StateFlow`-returning or `suspend` member | → | one widened signature, or required-but-nullable | A non-null collection default stays required, a nullable one widens to `KotlinOptional<...?>`; a same-name shorter `suspend` overload keeps it required-but-nullable rather than risk CS0121. | [Coroutines and Flow](coroutines-and-flow.md) |
| `List`/`Set`/`Map` element on a `Flow`/`StateFlow` property or method return | → | `KotlinFlow<IReadOnlyList<T>>` / `KotlinStateFlow<IReadOnlyList<T>>` / `IReadOnlySet<T>` / `IReadOnlyDictionary<K, V>` | Spelled and read as every other route spells the same Kotlin type. A sealed-base component binds on `Flow`; a nullable collection element binds too; every other generic element skips, named. | [Coroutines and Flow](coroutines-and-flow.md) |
| `suspend fun` returning `Unit`/`T` | ← | `Task`/`Task<T>`, instance or static | A faulted task is a catchable `NugetManagedException` carrying the original .NET type. A trailing `Async` is stripped unless a sibling owns that name; a single `CancellationToken` parameter elides. | [Instance members](instance-members.md) |
| `IAsyncEnumerable<T>` method return, instance or static | ← | `Flow<T>` | Pull-based and cold: the C# method runs at `collect`, not at the call that returned the `Flow`. A mid-stream throw arrives as `NugetManagedException`. | [Instance members](instance-members.md) |

## Documentation comments

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| KDoc (`/** ... */`, `@param`, `@return`, `@throws`, `@property`, `@constructor`, `@see`, `@suppress`) | → | `///` XML doc comment (`<summary>`, `<remarks>`, `<param>`, `<returns>`, `<exception cref>`, `<seealso cref>`) | Every generated declaration mirroring a documented one carries it. The first paragraph is the summary, the rest the remarks; `@param` is all or none. The reverse direction is not built. | [Documentation comments](documentation-comments.md) |

## Windows Runtime (experimental)

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| `kotlin-winrt` runtime class (`MediaSource`) at any position a Kotlin class crosses, `suspend`, `Flow`, collection, `Result` and `Any` included | → | the CsWinRT type, `Windows.Media.Core.MediaSource` | The same COM object, no annotation, `[Experimental]`; only a `-windows` consumer sees it. A C# token cancels an awaited WinRT operation; a crossed `Set` element or `Map` key still matches. | [Windows Runtime objects](winrt.md) |
| value class over a `kotlin-winrt` runtime class | → | `record struct` over the projected type | Crosses as the source's pointer, in a `List` too; `default(Reel)` throws `ArgumentException`. Not at `suspend`, `Flow`, `Result` or `Any` yet. | [Windows Runtime objects](winrt.md) |
| `kotlin-winrt` mapped class (`Windows.Foundation.Uri`) | → | `System.Uri` | Experimental, same positions as a runtime class; every crossing makes a new WinRT object, so compare by value. | [Windows Runtime objects](winrt.md) |
| `kotlin-winrt` enum (`ChainValidationResult`, flags `FileAttributes`) at any position, erased ones included | → | the CsWinRT enum, a cast both ways | Experimental, `-windows` only; unknown raw values and bit 31 survive; a value class over one binds. `Any` carries it only where a bound member names it. | [Windows Runtime objects](winrt.md) |
| `kotlin-winrt` blittable struct (`SizeInt32`, `Point`, `MediaTimeRange`) at any position, erased ones included | → | the CsWinRT struct by value; `Windows.Foundation.Numerics` ones are `System.Numerics` | Experimental, `-windows` only; a copy with nothing to dispose. A string, `IReference`, `Char`, GUID or `DateTime` field skips the struct; `Any` carries it only where a bound member names it. | [Windows Runtime objects](winrt.md) |
| `kotlin-winrt` delegate (`TimerElapsedHandler`) as a parameter, return or property, on every owner | → | the CsWinRT delegate type, `Windows.System.Threading.TimerElapsedHandler` | Experimental, `-windows` only; a C# handler WinRT keeps lives until it drops it. Identity is lost; not in collections, payloads or generics. | [Windows Runtime objects](winrt.md) |
| a WinRT failure thrown in Kotlin (`RO_E_CLOSED`, `E_BOUNDS`, any failure HRESULT) | → | the exception CsWinRT would throw (`ObjectDisposedException`, `ArgumentOutOfRangeException`, `COMException`) | On every branch; Kotlin's message, `HResult`, the cause chain and Kotlin type and trace in `Data`. | [Windows Runtime objects](winrt.md) |
| `kotlin-winrt` interface (`IBuffer`) at any position a runtime class crosses | → | the CsWinRT projected interface, `Windows.Storage.Streams.IBuffer` | Same COM object, `[Experimental]`, `-windows` only; `IClosable` and generic interfaces skip, named. | [Windows Runtime objects](winrt.md) |
| Kotlin class implementing a `kotlin-winrt` interface, typed as that interface | → | a CsWinRT object that casts to it | The same C# object on each crossing; at `Any` it stays a Kotlin object. An exported class's wrapper does not implement it. | [Windows Runtime objects](winrt.md) |
| C# class implementing a projected interface, passed to Kotlin | ← | the same C# object, read and written by Kotlin | Declare the class `partial`; it comes back as itself. Kotlin holds one COM reference per crossing until its collector runs. | [Windows Runtime objects](winrt.md) |
| `kotlin-winrt` type from a declared projection (`projection(namespace = "Microsoft.UI", ...)`), any kind | → | the CsWinRT type, `Microsoft.UI.Xaml.Controls.Button` | Crosses like a Windows SDK type; the package is a Windows-group dependency. Undeclared, it skips. CsWinRT-remapped `Microsoft.UI.Xaml` names skip. | [Windows Runtime objects](winrt.md) |
| `nuget { targetFramework = "net10.0-windows10.0.<build>.0" }` | → | a Windows-only package, or CsWinRT 3.0 with `26100.1` | Opt-in; `net10.0` stays the every-platform default. Only the four-part spelling is accepted; other frameworks get `NU1202`. | [The nuget {} DSL](nuget-dsl.md) |

## Runtime and packaging

| Kotlin | ⇄ | C# | Notes | Docs |
|---|:-:|---|---|---|
| the fixed `nuget_*` ABI (`NugetHandles`, `NugetError`, the scalar wrap/unwrap, collection, callback and coroutine exports, the .NET ticks conversions, `NugetCSharpBridge`, `nuget_runtime_version`) | → | the same `DllImport`s in `Interop.cs`, plus one more | Ships once as a versioned `nuget-runtime` library the plugin adds and exports, so the generator emits only per-declaration code. The C# side is still source-shipped. | [Architecture](architecture.md) |
| Two Kotlin-built NuGet packages in one .NET project | → | package-local generated APIs and native runtimes | Share exception and `KotlinOptional<T>` identity; native names and handle state stay package-specific. | [Exceptions](exceptions.md) · [Publishing Kotlin to C#](publish-kotlin-library-as-nuget.md) |
| the consumer's Kotlin version | ⇸ | no C# projection | Any Kotlin from 2.4.0 up works; below it the build fails at configuration time, above the last tested version it warns. | [Prerequisites](prerequisites.md) |
| `nuget { targetFramework }` | → | the package layout `contentFiles/cs/<tfm>/` | One floor `netX.0` (X >= 10), default `net10.0`; a consumer below it fails restore with `NU1202` instead of silently compiling no generated C#. | [NuGet DSL](nuget-dsl.md) |
| every forward `@CName` export symbol | → | the matching `DllImport` `EntryPoint` | Always the library, then the package relative to `rootPackage`, then the declaration's own name, so same-named declarations in different packages never collide. | [Architecture](architecture.md) |
| every declaration generated by `bind {}` | ← | the bound C# package's API | Marked `@ExperimentalNugetBindingApi`, an error until the module opts in with `@OptIn` or `optIn.add(...)`; reverse may change in 1.x. | [Consuming C# in Kotlin](reverse-overview.md) |
