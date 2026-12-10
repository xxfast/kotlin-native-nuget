package io.github.xxfast.kotlin.native.nuget.processor.forward

import io.github.xxfast.kotlin.native.nuget.processor.PLAN_OWNED_NAMES

/**
 * The alias-expanded semantic type seen by the forward marshaller.  This deliberately contains
 * no KSP symbols: a plan must be complete before either source renderer sees it.
 */

/** The [BridgeType.SpecializedProtocol] name prefix the classifier mints for an ADR-009 sealed
 *  hierarchy, and the planner tests to tell a sealed position from any other protocol. */
internal const val SEALED_HELPER_PREFIX: String = "sealed helper "

/**
 * How a [BridgeType.BoundInterface] value crosses the boundary. Every C# and Kotlin spelling of a
 * wire lives in `ForwardBoundWire.kt` behind an exhaustive `when`, so a new wire is a compile error
 * at each of them.
 */
internal sealed interface BoundWire {
  /** ADR-088: a transfer GCHandle `IntPtr`; the receiving side owns and frees it. */
  data object GcHandle : BoundWire

  /**
   * ADR-245: a `kotlin-winrt` object as one owned COM `IInspectable` pointer, the receiving side
   * adopts it and releases the transferred reference. [kind] picks how each side adopts.
   */
  data class Com(val kind: ComKind) : BoundWire
}

/** ADR-245 decision 3: how a COM-wired value is adopted on each side. */
internal enum class ComKind {
  /** A projected runtime class (`Windows.Media.Core.MediaSource`), adopted typed. */
  RUNTIME_CLASS,

  /** A CsWinRT-mapped runtime class (`Windows.Foundation.Uri` as `System.Uri`), adopted as an
   *  object and cast, since the .NET type is not the projection's. */
  MAPPED_CLASS,

  /** A projected interface (`Windows.Storage.Streams.IBuffer`, slice 6), adopted as an object and
   *  cast in C#; in Kotlin a value may be a projected object or a Kotlin implementation, so it is
   *  handed out through a CCW and read back as Kotlin's own object or through `wrap`. */
  INTERFACE,
}

internal sealed interface BridgeType {
  data object Unit : BridgeType

  data class Primitive(val kind: PrimitiveKind) : BridgeType

  data object Char : BridgeType

  data object String : BridgeType

  /**
   * ADR-076: `kotlin.time.Instant`. Wires as a single `INT64` of .NET ticks (100ns since
   * 0001-01-01T00:00:00 UTC); the public C# type is `System.DateTimeOffset` with `Offset` always
   * `TimeSpan.Zero`. Modelled like [Enum]: a semantic type with a required conversion on both
   * sides plus a helper requirement -- a new sealed variant, not a reuse of `Primitive(LONG)`
   * with a flag, so the compiler enumerates every `when` that must change.
   */
  data object Instant : BridgeType

  /**
   * ADR-103: `kotlin.time.Duration`. Wires as a single `INT64` of `System.TimeSpan` ticks (100ns,
   * signed, the full `Int64` domain); the public C# type is `System.TimeSpan`. The second
   * known-scalar branch beside [Instant], and modelled the same way: a sealed variant with a
   * required conversion on both sides plus a helper requirement, so the compiler enumerates every
   * `when` that must change.
   */
  data object Duration : BridgeType

  /**
   * ADR-107 / ADR-201: `kotlin.Throwable` and every unexported subtype of it. Out of Kotlin
   * (a getter, a sync result, a collection component) it wires as the `POINTER` to the very same
   * `StableRef<NugetError>` envelope a *thrown* exception writes into `errorOut`, so C#
   * reconstructs it with `NugetErrorNative.BuildException` and the ADR-028 cause chain and
   * ADR-029 type mapping come for free; the public C# type is `System.Exception`. Into Kotlin
   * (a parameter, a setter) it wires as one `STRING`, `"{FullName}: {Message}"`, and Kotlin
   * receives an ADR-161 `NugetManagedException`, which only a [acceptsManagedException]
   * declaration can hold. A sealed variant, not an [ObjectHandle] with a flag, so the compiler
   * enumerates every `when` that has to decide about it.
   *
   * @param kotlinType the alias-expanded qualified name of the declared type: `kotlin.Exception`
   *   on Native, `java.lang.Exception` where the stdlib aliases it (the JVM Tier 1 harness).
   */
  data class Throwable(val kotlinType: kotlin.String) : BridgeType {
    /** ADR-201: whether a `NugetManagedException` (a `RuntimeException`) is assignable to it. */
    val acceptsManagedException: Boolean get() = kotlinType in MANAGED_EXCEPTION_SUPERTYPES

    private companion object {
      val MANAGED_EXCEPTION_SUPERTYPES: Set<kotlin.String> = setOf(
        "kotlin.Throwable", "kotlin.Exception", "kotlin.RuntimeException",
        "java.lang.Throwable", "java.lang.Exception", "java.lang.RuntimeException",
      )
    }
  }

  /**
   * ADR-106: `kotlin.uuid.Uuid`. Wires exactly as [String] does -- the RFC 9562 lowercase hex-dash
   * text (`Uuid.toString()` / `Uuid.parse`, `Guid.ToString()` / `Guid.Parse`), a `STRING` slot at
   * inputs and a `POINTER` at results, with `Uuid?` riding the null pointer sentinel rather than
   * [Instant]'s has-value channel. The public C# type is `System.Guid`, a value type, so `Uuid?`
   * renders `Guid?` (`Nullable<Guid>`).
   */
  data object Uuid : BridgeType

  /**
   * @param qualifiedName Kotlin FQCN (used by the Kotlin export for `.entries[n]` / `.ordinal`).
   * @param csharpType Public C# type spelling. Cross-namespace enums (e.g. reverse-generated
   *   packages) need `global::Namespace.Name`; same-namespace simple names still work under
   *   `global::` too, so classification always prefers the fully-qualified form when a root
   *   namespace is available.
   */
  data class Enum(
    val qualifiedName: kotlin.String,
    val csharpType: kotlin.String = qualifiedName.substringAfterLast('.'),
  ) : BridgeType

  /**
   * @param qualifiedName Kotlin FQCN.
   * @param csharpType Public C# type spelling. Mirrors [Enum]'s qualification shape exactly:
   *   classification always renders `global::Namespace.Name` when a root namespace is available,
   *   including for a module-local type, because a two-namespace assembly (e.g. `TestLibrary`
   *   referencing `TestLibrary.Issue41`) otherwise fails `CS0246` in generated code the consumer
   *   never wrote (issue #41; ADR-066's narrower "module-local stays bare" rule was the defect).
   *   The default here is a bare simple name for test convenience only — the classifier is the
   *   sole production constructor that computes a public spelling.
   */
  data class ObjectHandle(
    val qualifiedName: kotlin.String,
    val csharpType: kotlin.String = qualifiedName.substringAfterLast('.'),
    /**
     * ADR-105: this handle names an ADR-009 sealed *base*, whose generated C# class is `abstract`.
     * The wire is identical to any other handle (a `StableRef` to the base-typed value, which the
     * `<name>_get_type` discriminator export reads back as `asStableRef<Base>()`), but the C#
     * reconstruction has to go through the generated `internal static Base FromHandle(IntPtr)`
     * discriminator instead of `new Base(handle)`, which is CS0144 on an abstract type.
     *
     * ADR-105 scope (d): the collection *write* side takes the same handle. `Wrap<T>` ends in a
     * runtime `is INugetHandle` test, which an abstract base satisfies like any other wrapper, so
     * a `List<Shape>` parameter and a `var shapes: MutableList<Shape>` setter both bind through
     * the ordinary ADR-073 write path.
     */
    val viaDiscriminator: kotlin.Boolean = false,
    /**
     * ADR-196: the Kotlin type the handle is read back as, when it is not the bare
     * [qualifiedName]. Set only for the outer of an `inner class` flattened off a generic owner,
     * whose `asStableRef` needs the applied spelling (`pkg.Tin<Any?>`); [qualifiedName] stays the
     * declaration's name for every lookup keyed on it.
     */
    val kotlinReadType: kotlin.String? = null,
    /**
     * The C# type a reconstruction `new`s, when it is not [csharpType]: an `abstract` sealed arm
     * renders `public abstract class`, so its handle constructs the arm's nested backing wrapper
     * (`global::Ns.Nap.Deep.Backing`) while every signature still spells the arm. Null otherwise.
     */
    val constructType: kotlin.String? = null,
    /**
     * ADR-216 amendment: the open instantiations of an exported generic class or generic sealed
     * type nested in this one's type arguments (`Basket<T>` inside `Basket<Basket<T>>`), at every
     * depth. Every generated C# body whose signature mentions this type fills each one's
     * `NugetFactory<T>` slot on entry ([openSlots]), since the consumer may never have touched
     * that instantiation. Empty otherwise.
     */
    val openArguments: List<ObjectHandle> = emptyList(),
    /**
     * ADR-228: the open generic value class instantiations nested in this one's type arguments
     * (`Sticker<T>` in `Box<Sticker<T>>`), C#-spelled. A member returning this type calls each
     * one's `NugetFactory<T>` slots first ([openSlots]), since a Kotlin-made value of it may be read before C# ever
     * constructed that instantiation.
     */
    val openValueClasses: List<kotlin.String> = emptyList(),
    /** ADR-216 amendment: an instantiation whose arguments mention a type parameter. */
    val open: kotlin.Boolean = false,
    /**
     * ADR-217: an [open] instantiation spelled with its type parameters as declared
     * (`pkg.Basket<T>`), and the names it mentions. Inside a trampoline declaring every one of
     * [typeVariables], the handle is read as `Any` and cast to this spelling, which no erased
     * [kotlinReadType] (`pkg.Basket<pkg.Furry>`) can stand in for under an intersection bound.
     */
    val kotlinTypeVariableReadType: kotlin.String? = null,
    val typeVariables: List<kotlin.String> = emptyList(),
    /** ADR-217: set by the Kotlin emitter inside a trampoline, never by the classifier. */
    val readsAsTypeVariable: kotlin.Boolean = false,
    /**
     * ADR-238: a star-projected extension receiver (`Bindle<*>`), the C# method type parameters
     * [csharpType] is spelled over (`Bindle<TBindle>`), which the plan declares on the method.
     */
    val starTypeParameters: List<kotlin.String> = emptyList(),
  ) : BridgeType

  /**
   * ADR-242: an immutable, all-scalar data class declared in this module, which C# holds as a
   * value (`sealed class : IEquatable<T>`, no handle). The wire is exactly [handle]'s: one POINTER
   * slot holding a `StableRef`, and every Kotlin export is the handle's. Only the C# half differs:
   * a value crossing into Kotlin mints a transient handle through the create export and releases
   * it after the call, and a handle Kotlin hands out is read component by component.
   *
   * Its own variant, not a flag on [ObjectHandle], so every exhaustive `when` has to decide about
   * it: a site that ignored a flag would hand Kotlin a borrowed handle the value never held.
   *
   * @param components the primary-constructor components, in declaration order.
   */
  data class DataValue(
    val handle: ObjectHandle,
    val components: List<DataValueComponent>,
  ) : BridgeType

  /** One [DataValue] component: the Kotlin property name and its classified type. */
  data class DataValueComponent(val name: kotlin.String, val type: BridgeType)

  /**
   * ADR-040: a Kotlin interface returned or accepted at an ordinary position. Wire-identical to
   * [ObjectHandle] (POINTER, STABLE_REF_TO_HANDLE/HANDLE_TO_STABLE_REF, OWNED_HANDLE +
   * DISPOSE_STABLE_REF for a result), differing only in the two places where the *public C#
   * spelling* ([csharpType], the projected interface `IFoo`) and the *construction expression*
   * ([backingType], the generated concrete handle-backed wrapper `Foo`) diverge.
   *
   * @param qualifiedName Kotlin FQCN of the interface declaration.
   * @param csharpType the public C# interface spelling (`IPet`, or `global::Namespace.IPet` for an
   *   admitted dependency-module interface), mirroring [ObjectHandle.csharpType]'s qualification
   *   rule.
   * @param backingType the generated concrete wrapper class spelling (`Pet`, or
   *   `global::Namespace.Pet`) used only in construction expressions (`new Pet(handle)`).
   */
  data class Interface(
    val qualifiedName: kotlin.String,
    val csharpType: kotlin.String = "I${qualifiedName.substringAfterLast('.')}",
    val backingType: kotlin.String = qualifiedName.substringAfterLast('.'),
    /**
     * ADR-222: a generic interface reference at an input position (`Keepsake<String>`) names the
     * C# entry its call site mints a bridge through (`NugetBridge.KeepsakeHandleOf`). Null for a
     * non-generic interface. The read fields below follow [ObjectHandle]'s rules (ADR-208/217).
     */
    val bridgeEntry: kotlin.String? = null,
    val kotlinReadType: kotlin.String? = null,
    val open: kotlin.Boolean = false,
    val kotlinTypeVariableReadType: kotlin.String? = null,
    val typeVariables: List<kotlin.String> = emptyList(),
    val readsAsTypeVariable: kotlin.Boolean = false,
    /**
     * ADR-224: the open instantiations this generic interface reference nests in its type
     * arguments (`Basket<T>` in `Keepsake<Basket<T>>`, `Keepsake<T>` in `Keepsake<Keepsake<T>>`),
     * each a slot a generated body fills before it reads the reference.
     */
    val openArguments: List<BridgeType> = emptyList(),
  ) : BridgeType

  /**
   * ADR-088: a bound C# interface (an ADR-070 reverse-generated pure stub) at an ordinary forward
   * position. Unlike every other [BridgeType], the forward pipeline does **not** own this type's
   * C# spelling: [csharpType] is the ORIGINAL interface from the consumer's own dependency
   * (`global::Test.Menagerie.IFeedable`), read from the plugin's `bound-types.json` manifest, not
   * a re-projected `IIFeedable`. A value handed back by a forward API therefore composes with the
   * bound reverse API without a conversion layer.
   *
   * Wire: a GCHandle IntPtr, the reverse pipeline's reference wire, NOT a Kotlin StableRef. The
   * receiving side owns the handle and every crossing is a fresh transfer handle (ADR-086's
   * ownership rule), which is why this is its own variant rather than an [Interface] with a flag:
   * the lowering helpers on both sides are entirely different.
   *
   * @param qualifiedName the generated Kotlin stub's FQCN (`test.menagerie.IFeedable`).
   * @param csharpType the original C# spelling, always `global::`-qualified.
   * @param implementable ADR-085 admissibility: a `mint{Iface}Bridge` exists, so a plain Kotlin
   *   implementation can be handed OUT. False means parameter positions only; a return position
   *   takes the named `SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE` skip.
   * @param wire how a value of this type crosses; every spelling of it lives in
   *   `ForwardBoundWire.kt`. No default, so every construction names its wire.
   */
  data class BoundInterface(
    val qualifiedName: kotlin.String,
    val csharpType: kotlin.String,
    val implementable: kotlin.Boolean = true,
    val wire: BoundWire,
  ) : BridgeType

  /**
   * @param underlyingPropertyName the value class's single primary-constructor parameter name,
   *   needed to unbox a value-class *result* at an ordinary (non-value-class-own) position: e.g.
   *   `Newsroom.code(): StoryCode` must call `.value` on the computed `StoryCode` before crossing
   *   the wire as its underlying wire value (ADR-014's "wraps/unwraps at the boundary").
   * @param csharpType mirrors [ObjectHandle.csharpType] (ADR-066): a bare simple name for a
   *   module-local declaration, `global::Namespace.Name` for an admitted dependency-module one.
   */
  data class ValueClass(
    val qualifiedName: kotlin.String,
    val underlying: BridgeType,
    val underlyingPropertyName: kotlin.String = "value",
    val csharpType: kotlin.String = qualifiedName.substringAfterLast('.'),
    /**
     * ADR-108: the classified type arguments of this value class's declaration, in source order;
     * empty for a non-generic value class or a star projection. Read at exactly one seam, the
     * planner's `kotlin.Result<T>` return-position rewrite.
     */
    val typeArguments: List<BridgeType> = emptyList(),
    /**
     * ADR-245 decision 7: a `kotlin-winrt` enum (`value class E(override val abiValue: Int)`),
     * whose C# type is the CsWinRT enum [csharpType] and not a record struct, so C# casts where a
     * struct is spelled `new V(v)` and `v.Value` ([csharpConstruct], [underlyingCs]). A field, not
     * a variant: the Kotlin half is an ordinary value class, and the erased rows stand in for the
     * compile error a missed site would otherwise be.
     */
    val csharpEnum: Boolean = false,
    /**
     * ADR-245 decision 9: a blittable `kotlin-winrt` struct (`class SizeInt32(...)` with a
     * `Metadata : NativeStructAdapter` companion), carried as an ADR-235 WIRE view over
     * [BridgeType.ByteArray]: its ABI bytes, written and read by `Metadata` in Kotlin and by
     * `MemoryMarshal` in C#, where [csharpType] is the CsWinRT struct. A field, as [csharpEnum] is:
     * every position a value class over `ByteArray` reaches it reaches, through the four edges of
     * `ForwardValueClassView` and the erased rows, and a missed site spells a property neither
     * struct has, which does not compile.
     */
    val winrtStruct: Boolean = false,
  ) : BridgeType {
    /**
     * A CsWinRT type rather than a generated record struct: no `NugetBox`/`NugetUnbox`, so an
     * erased position reads and writes it through its gated `Factories` and `Boxers` rows.
     */
    val isWinRTValue: kotlin.Boolean get() = csharpEnum || winrtStruct
  }

  /**
   * ADR-151: `kotlin.ByteArray`, surfacing in C# as `byte[]` (and `ByteArray?` as `byte[]?`).
   *
   * Wires exactly as [Collection] does: one POINTER slot holding a `StableRef` to the Kotlin
   * array, MATERIALIZED ownership, the null pointer for `null`. The per-element `nuget_list_*`
   * loop is replaced by `nuget_bytes_count` plus a single `nuget_bytes_copy` memcpy, so a
   * `byte[]` is a fresh copy on every crossing and never a view into the other side's memory.
   *
   * A sealed variant rather than `Collection(LIST, Primitive(BYTE))` so every `when` that admits
   * a collection has to decide about it: falling through would publish `List<sbyte>`.
   */
  data object ByteArray : BridgeType

  data class Collection(
    val kind: CollectionKind,
    val element: BridgeType? = null,
    val key: BridgeType? = null,
    val value: BridgeType? = null,
  ) : BridgeType

  data class Nullable(val type: BridgeType) : BridgeType

  /**
   * ADR-160: a per-call Kotlin function type (`(Int) -> Int`) at a **parameter** position, the C#
   * caller's own lambda, invoked by Kotlin before the native call returns and never stored.
   *
   * The only [BridgeType] that occupies TWO native slots of its own (`${name}Ptr` and
   * `${name}UserData`, both POINTER/IN), because ADR-102's AOT-safe shape is an
   * `[UnmanagedCallersOnly]` thunk address plus the echoed `GCHandle` ctx of the managed delegate:
   * the fan-out precedent is ADR-080's `${name}HasValue` pair. Both slots carry the *same*
   * [BridgeType.Callback] transfer, BORROWED with no conversion: the lowering is bespoke on both
   * halves (a Kotlin `CFunction` reinterpret plus a wrapper lambda, a C# delegate instance plus
   * `GCHandle.Alloc`/`Free`), not one of the shared [ForwardConversion] steps.
   *
   * Only the component set both halves implement is ever constructed ([parameters] in
   * Primitive/String/ObjectHandle/Interface/Enum, [result] in Unit/Primitive/String); every other
   * shape (a `Char`, a nullable, an object or enum LAMBDA return, a suspend lambda, a
   * lambda-returning-lambda, a collection in the payload) stays a
   * [SpecializedProtocol] at classification and takes the named `CALLBACK_PROTOCOL` skip. A
   * callback at a RESULT position is refused the same way: a Kotlin function handed OUT is a
   * different mechanism, [ReturnedLambda], which the planner constructs itself at a top-level
   * function return.
   */
  data class Callback(
    val parameters: List<BridgeType>,
    val result: BridgeType,
  ) : BridgeType

  /**
   * ADR-210: a Kotlin `suspend (T) -> R` at a **parameter** position, the C# caller's own
   * `Func<T, CancellationToken, Task<R>>`. Unlike [Callback] it may be stored: the generated Kotlin
   * `suspend` lambda captures a holder whose cleaner releases the C# context key, so the lifetime
   * is Kotlin-owned at every position. Fans out to three POINTER slots of its own (Begin thunk,
   * End thunk, key); the first one on an export also carries the three parameter-independent
   * release thunks (task, cancellation, context), so those cross once per export.
   *
   * [parameters] are exactly `isCallbackPayload`, [result] exactly `isCallbackResult` minus
   * `Throwable`.
   */
  data class AsyncCallback(
    val parameters: List<BridgeType>,
    val result: BridgeType,
    // ADR-239: a `(suspend (A) -> R)?` parameter, whose C# `null` crosses as a zero key and reaches
    // Kotlin as `null`, the way a `Flow<T>?` source does.
    val nullable: Boolean = false,
  ) : BridgeType

  /**
   * ADR-210: a Kotlin `Flow<T>` at a **parameter** position, the C# caller's own
   * `IAsyncEnumerable<T>`. Kotlin wraps it with the runtime's `flowForKotlin`: cold, one
   * `GetAsyncEnumerator` per `collect`, one await per element. Like [AsyncCallback] it may be
   * stored (the generated flow captures the holder whose cleaner releases the C# key), fans out to
   * three POINTER slots of its own (Enumerate thunk, Current thunk, key), and shares the
   * parameter-independent thunks once per export.
   *
   * [element] is a primitive or `String`, the v1 set a suspend lambda's result admits.
   *
   * [nullable] (ADR-210 amendment): a `Flow<T>?` parameter, an `IAsyncEnumerable<T>?` in C#. The
   * slots are the same; a C# `null` passes a zero key, which Kotlin reads as a `null` flow.
   */
  data class FlowSource(val element: BridgeType, val nullable: Boolean = false) : BridgeType

  /**
   * ADR-160 amendment: a Kotlin function type (`() -> Pet`, `(Int) -> Int`) handed OUT of Kotlin
   * as a top-level function's RESULT, the other mechanism [Callback] names. Never produced by
   * [ForwardBridgeTypeClassifier.classify], which is position-agnostic; the planner builds it for
   * the `TOP_LEVEL` origin's return only.
   *
   * Erased on the wire: one OWNED handle minted by `NugetHandles.retain(lambda)`, wrapped C#-side
   * as `new KotlinFunc<...>(handle)` (ADR-012), whose `Invoke` boxes through the shared
   * arity-generic `NugetFunctionNative.Invoke{n}` exports. So the admission set is not ADR-160's
   * per-slot table but "every type argument C# can name" (issue #111, ADR-173).
   *
   * @param typeArguments the classified function-type arguments, the lambda's own result last.
   * @param kotlinTypeArguments each argument's Kotlin qualified name, positionally, so the issue
   *   #111 skip can name the one C# cannot spell even when its [BridgeType] carries no name.
   */
  data class ReturnedLambda(
    val typeArguments: List<BridgeType>,
    val kotlinTypeArguments: List<kotlin.String>,
    /**
     * ADR-236: a `suspend` function type, wrapped C#-side as `KotlinSuspendFunc<...>` (or
     * `KotlinSuspendAction<...>`) over the runtime `nuget_suspend_func{n}_invoke` exports.
     */
    val suspend: kotlin.Boolean = false,
    /**
     * ADR-245 decision 10: this function is a `kotlin-winrt` delegate's `invoke`. The handle and
     * every wire are the lambda's; Kotlin wraps the function in the delegate's SAM constructor
     * and hands out `sam::invoke`, and C# spells and builds the CsWinRT delegate over the
     * `KotlinFunc` wrapper. Built only by the classifier's position-specific promotion
     * ([Unsupported.winrtDelegate]), never by `classify`.
     */
    val delegate: WinRTDelegate? = null,
  ) : BridgeType {
    val arity: Int get() = typeArguments.size - 1
  }

  /**
   * Protocols remain on named legacy routes until their dedicated planning adapters exist.
   *
   * @param sealedHandle ADR-105: for a `sealed helper <fqn>` protocol over an exported sealed
   *   *class*, the [ObjectHandle] this type would be if the position could bridge it. Carried so a
   *   position that CAN (today: a property, per ADR-105 scope (c)) unwraps it without the
   *   classifier having to know which position it is classifying for. `null` for every other
   *   protocol, and for a sealed *interface* or an out-of-scope sealed class, neither of which the
   *   ADR-009 renderer gives a `FromHandle` discriminator to reconstruct through.
   */
  data class SpecializedProtocol(
    val name: kotlin.String,
    val sealedHandle: ObjectHandle? = null,
    /**
     * ADR-199: why a generic sealed reference has no spelling at this use site (a projection, an
     * argument the erased wire cannot read, `KotlinNothing` under a bound), named by the
     * `SKIPPED_SEALED_POSITION` it skips with. Null for every other protocol.
     */
    val sealedRefusal: kotlin.String? = null,
  ) : BridgeType

  /** A planning bug: raw KSP types must not leak beyond classification. */
  data class RawKSType(val rendered: kotlin.String) : BridgeType

  /**
   * A type deliberately outside the ordinary synchronous bridgeable subset.
   *
   * @param isUnexportedDependency ADR-066: true when [rendered] is a cross-module (klib)
   *   declaration's qualified name that the reachability closure discovered but did not admit
   *   (its package failed [io.github.xxfast.kotlin.native.nuget.processor.forward
   *   .ForwardBridgeTypeContext.exportedObjectHandles]'s membership test for scope reasons, not
   *   because the shape itself is unsupported). Lets the planner route this specific case to
   *   `SKIPPED_UNEXPORTED_DEPENDENCY_TYPE` instead of the generic `SKIPPED_UNSUPPORTED_TYPE`.
   * @param isActualTypeAliasTarget ADR-074: true when [rendered] is the qualified name (or simple
   *   name, if unqualified) of an `actual typealias`'s erased target that the forward direction
   *   cannot export (a platform-library type, a stdlib type, an out-of-scope package, or a
   *   parameterized target — v1 admits only a redirect to a plain class). Lets the planner route
   *   this case to its own `SKIPPED_ACTUAL_TYPEALIAS_TARGET` diagnostic, whose hint differs from
   *   [isUnexportedDependency]'s: a platform library can never be brought into scope with
   *   `include(...)`.
   * @param actualTypeAliasExpectName ADR-074: the `expect` class's qualified name, when
   *   [isActualTypeAliasTarget] is true; carried for the diagnostic hint's "the actual typealias
   *   for `<expect name>` resolves to..." message.
   * @param unexportedDependencyRefusal why the ADR-066 reachability closure refused the type,
   *   when [isUnexportedDependency] is true and the closure saw it at all. Carried beside the
   *   Boolean rather than replacing it so the other `Unsupported(...)` construction sites stay
   *   untouched; it only selects a different hint (`include(...)` is the wrong advice for an
   *   excluded type and for a dependency `expect`).
   * @param isUndeclaredEnum true when [rendered] is an `enum class` that no route ever declares as
   *   a C# enum, so a member typed with it would otherwise be spelled as a reference to a type
   *   nothing emits (the CS0426/CS0234 class of consumer failure). Two shapes reach it: a *nested*
   *   enum (module-local or cross-module — only top-level enums are declared, and the reachability
   *   closure refuses to admit a nested dependency enum precisely so it lands here), and a
   *   module-local top-level enum whose package fell outside the export scope. Distinct from
   *   [isUnexportedDependency], whose `include(...)` hint is wrong for the nested case: no export
   *   scope can make a nested enum declarable.
   * @param isUndeclaredInterface the interface twin of [isUndeclaredEnum], for the same reason and
   *   with the same consequence: `rootInterfaces` declares only top-level interfaces, so an
   *   `interface` nested inside a class is never emitted as a C# `I{Name}` and a member typed with
   *   it must skip *named*, with the move-to-top-level fix, rather than land in the generic
   *   unsupported bucket. Kept a sibling flag rather than folded into [isUndeclaredEnum] because
   *   the two hints name a different declaration kind, and the enum flag additionally covers a
   *   *top-level* enum outside the export scope, which has no interface counterpart.
   * @param isUndeclaredClass the class/object twin of the two flags above: every root bucket in
   *   `NugetProcessor` filters `parentDeclaration == null`, so a plain nested `class` or `object`
   *   is declared by no route in either module, and the reachability closure now refuses to admit
   *   a nested dependency one for exactly that reason. Sealed subclasses and companion objects are
   *   not covered: ADR-009 declares the first nested under its base and ADR-013 folds the second
   *   into its owner's statics, so both really are declared.
   * @param isUndeclaredValueClass the `value class` twin of the three flags above: since ADR-134 a
   *   nested value class is declared as a C# `readonly record struct` under an admitted owner, so
   *   one missing from `exportedValueClasses` is one the owner walk deferred (a generic or
   *   `enum class` owner) or one whose C# name collided. Spelling it anyway left `Interop.cs` with
   *   a reference to a struct nothing declares. Its own flag, not [isUndeclaredClass], because the
   *   hint names a record struct rather than a nested type and the two remedies read differently.
   * @param optInMarker ADR-115: the fully-qualified name of the `@RequiresOptIn` marker on
   *   [rendered]'s own declaration, when it carries one. A marked type is never declared in C#, so
   *   every member typed with it skips -- with its own reason, because
   *   [isUnexportedDependency]'s `include(...)` hint is actively wrong here (no export scope can
   *   bring a marked type into scope) and the undeclared flags' hint names nesting.
   */
  data class Unsupported(
    val rendered: kotlin.String,
    val reason: kotlin.String,
    // A function type past the arity 0 to 3 rule: the diagnostic is [reason] itself.
    val isArityRefusal: kotlin.Boolean = false,
    val isUnexportedDependency: kotlin.Boolean = false,
    val unexportedDependencyRefusal: ForwardAdmissionRefusal? = null,
    val isActualTypeAliasTarget: kotlin.Boolean = false,
    val actualTypeAliasExpectName: kotlin.String? = null,
    val isUndeclaredEnum: kotlin.Boolean = false,
    val isUndeclaredInterface: kotlin.Boolean = false,
    val isUndeclaredClass: kotlin.Boolean = false,
    val isUndeclaredValueClass: kotlin.Boolean = false,
    /**
     * With [isUndeclaredValueClass]: the underlying that left this value class with no C# record
     * struct at all (`kotlin.Char`, `kotlin.time.Instant`, another value class, a collection), as
     * the author would read it. `null` for the nested value class whose owner walk deferred it:
     * that one has a perfectly good underlying and a different remedy.
     */
    val valueClassUnderlying: kotlin.String? = null,
    /** ADR-133: a Kotlin `object` at a member type position. Declared in C# as a static class,
     *  which cannot be a parameter or return type (CS0722), wherever the object itself lives. */
    val isObjectPosition: kotlin.Boolean = false,
    val optInMarker: kotlin.String? = null,
    /** ADR-208: [rendered] is an exported generic class whose use site has no C# spelling, and
     *  [reason] says why (an argument the erased wire cannot read, a projection). The skip
     *  sentence quotes [reason], which no other refusal surfaces. */
    val isGenericRefusal: kotlin.Boolean = false,
    /** ADR-245: a bound C# interface or `kotlin-winrt` type refused for its wire's limit, not for
     *  its scope: a `WINRT_*` reason, `BOUND_INTERFACE_POSITION` or
     *  `UNIMPLEMENTABLE_BOUND_INTERFACE`, and [reason] says which type and why. Minted only in
     *  `ForwardBoundWire.kt` and the classifier's WinRT refusal. */
    val boundRefusal: ForwardPlanSkipReason? = null,
    /**
     * ADR-245 decision 10: [rendered] is a `kotlin-winrt` delegate that crosses, as this handle,
     * at the positions that promote it ([winrtDelegateOrSelf]): a parameter, a return and a
     * property of a synchronous member. Everywhere else it stays this refusal.
     */
    val winrtDelegate: ReturnedLambda? = null,
  ) : BridgeType

  /** A collection whose component type was lost during classification. */
  data class RawCollection(val kind: CollectionKind) : BridgeType

  /**
   * ADR-147: a class type parameter (`T`) at a top-level position on a generic class's member.
   *
   * Wire-identical to [ObjectHandle]: one opaque boxed handle, whatever `T` is instantiated to.
   * Out of Kotlin it is `NugetHandles.retain(value)`; into Kotlin it is
   * `pointer.asStableRef<Any>().get()` (or the bound, when one is declared). On the C# side the
   * public spelling is the type parameter's own name, and the lowering is
   * `NugetMarshal.Wrap<T>(value, out owned)` in (with the ADR-099 owned dispose in a `finally`)
   * and `NugetMarshal.FromHandle<T>(handle)` out.
   *
   * @param name the type parameter's C# spelling: its simple name, unless a member of the class
   *   renders the same identifier (CS0102), in which case the renamed one (`A` becomes `TA`).
   * @param boundQualifiedName the first upper bound's Kotlin FQCN when it is not `kotlin.Any`,
   *   used for the Kotlin-side `asStableRef<Bound>()` decode and for the applied receiver
   *   spelling. `null` for an unconstrained parameter.
   * @param nullableFromBound ADR-147 amendment: true when this parameter sits inside a
   *   [Nullable] only because its upper bound is nullable (a bare `T` of an unconstrained
   *   parameter), not because the use site wrote `T?`. The Kotlin half carries the null pointer
   *   exactly as for `T?`; the C# half spells it bare `T`, since `Box<string>.Value` is no more
   *   nullable than Kotlin's `Box<String>.value`.
   * @param kotlinName the name the author wrote, which diagnostics quote; differs from [name]
   *   only when the C# spelling was renamed around a member.
   * @param additionalBounds the Kotlin spellings of every further non-`Any` upper bound
   *   (`where T : Comparable<T>, T : Pet` carries `Pet` here). Non-empty means no single type
   *   names the intersection: the decode smart-casts the [boundQualifiedName] read to each of
   *   these, and the owner is no longer spelled by an erased argument (see [ForwardGenericOwner]).
   */
  data class TypeParameter(
    val name: kotlin.String,
    val boundQualifiedName: kotlin.String? = null,
    val nullableFromBound: kotlin.Boolean = false,
    val kotlinName: kotlin.String = name,
    val additionalBounds: List<kotlin.String> = emptyList(),
    /**
     * ADR-198: the bound has no closed spelling, so a box is read inside the trampoline: checked
     * against each bound's star-projected class ([boundQualifiedName], [additionalBounds] are those
     * spellings here) and cast to [kotlinName].
     */
    val trampolined: kotlin.Boolean = false,
    /**
     * ADR-198: the C# parameter is `struct`-constrained (a `kotlin.Enum` bound), so its `T?` is
     * `Nullable<T>`: a nullable position boxes and reads through `T?`, or a null result would read
     * back as the enum's first entry.
     */
    val valueType: kotlin.Boolean = false,
    /**
     * ADR-228: the box carries a value class (`Sticker<int>`, `Nick`) rather than a type parameter:
     * [name] is its C# struct and [boundQualifiedName] its Kotlin spelling, read back by one cast.
     */
    val valueClass: kotlin.Boolean = false,
  ) : BridgeType {
    /** ADR-237: `kotlin.Any` crosses on this wire as C# `object`, at every position. */
    val isAny: kotlin.Boolean get() = kotlinName == ANY.kotlinName

    companion object {
      /**
       * ADR-237: `kotlin.Any`, the box wire of an unconstrained `T` instantiated at `object`. In
       * scope everywhere, since `object` is not a type parameter any C# type declares.
       */
      val ANY: TypeParameter = TypeParameter(name = "object", kotlinName = "kotlin.Any")
    }
  }
}

/**
 * ADR-216 (second amendment): one `NugetFactory<T>` slot a generated C# body fills on entry, so
 * an erased read of an open instantiation (`Basket<T>` read through `Basket<Basket<T>>.Item`)
 * finds a factory even when the consumer never held that instantiation. [factory] is the
 * expression the slot's lambda returns for its `handle` parameter. ADR-228: a [register] slot is an
 * open generic value class instantiation, filled by its own `NugetRegister()` (plain and nullable).
 */
internal data class OpenSlot(
  val csharpType: String,
  val factory: String,
  val register: Boolean = false,
)

/**
 * ADR-216 (second amendment): every open exported generic instantiation this type mentions, at
 * every depth and through every composite: the instantiation itself when it is open, its nested
 * open type arguments, collection components, callback parameters and results, a `Flow` element,
 * a returned lambda's type arguments and a sealed helper's handle. Deduplicated by C# type.
 */
internal fun BridgeType.openSlots(): List<OpenSlot> =
  collectOpenSlots().distinctBy { it.csharpType }

private fun BridgeType.collectOpenSlots(): List<OpenSlot> = when (this) {
  is BridgeType.ObjectHandle -> (if (open) listOf(openSlot()) else emptyList()) +
      openArguments.map { it.openSlot() } + valueClassSlots()
  is BridgeType.DataValue -> handle.collectOpenSlots()
  is BridgeType.Nullable -> type.collectOpenSlots()
  is BridgeType.Collection -> listOfNotNull(element, key, value).flatMap { it.collectOpenSlots() }
  is BridgeType.Callback -> (parameters + result).flatMap { it.collectOpenSlots() }
  is BridgeType.AsyncCallback -> (parameters + result).flatMap { it.collectOpenSlots() }
  is BridgeType.FlowSource -> element.collectOpenSlots()
  is BridgeType.ReturnedLambda -> typeArguments.flatMap { it.collectOpenSlots() }
  is BridgeType.SpecializedProtocol -> sealedHandle?.collectOpenSlots() ?: emptyList()
  // ADR-224: an open generic interface reads back as its generic backing wrapper.
  is BridgeType.Interface -> (if (open) listOf(openSlot()) else emptyList()) +
      openArguments.flatMap { it.collectOpenSlots() }
  BridgeType.Unit, is BridgeType.Primitive, BridgeType.Char, BridgeType.String,
  BridgeType.Instant, BridgeType.Duration, is BridgeType.Throwable, BridgeType.Uuid,
  is BridgeType.Enum, is BridgeType.BoundInterface,
  is BridgeType.ValueClass, BridgeType.ByteArray, is BridgeType.RawKSType,
  is BridgeType.Unsupported, is BridgeType.RawCollection,
    -> emptyList()
  // ADR-226: an open value class box handle (`Sticker<T>?`) is read through its own slot.
  is BridgeType.TypeParameter ->
    if (valueClass && '<' in name) listOf(OpenSlot(name, factory = "", register = true))
    else emptyList()
}

/**
 * A sealed handle reads through its discriminator; a class (an abstract one via its backing) is
 * constructed.
 */
private fun BridgeType.ObjectHandle.openSlot(): OpenSlot = OpenSlot(
  csharpType = csharpType,
  factory = if (viaDiscriminator) {
    "$csharpType.FromHandle(handle)"
  } else {
    "new ${constructType ?: csharpType}(handle, out _)"
  },
)

/**
 * ADR-228: every open generic value class instantiation this handle nests (`Sticker<T>` in
 * `Box<Sticker<T>>`), registered since a Kotlin-made value of it may be read before C# ever
 * constructed that instantiation.
 */
private fun BridgeType.ObjectHandle.valueClassSlots(): List<OpenSlot> =
  openValueClasses.map { struct -> OpenSlot(struct, factory = "", register = true) }

/** ADR-224: a generic interface's slot constructs its generic backing wrapper. */
private fun BridgeType.Interface.openSlot(): OpenSlot =
  OpenSlot(csharpType = csharpType, factory = "new $backingType(handle, out _)")

/**
 * ADR-216 (second amendment): the `??=` lines filling every slot [types] mention, one per C# type,
 * at [indent]. Empty when none is open.
 */
internal fun List<BridgeType>.openSlotFills(indent: String = "            "): String =
  flatMap { it.openSlots() }.fills(indent)

/** The `??=` lines for these slots, one per C# type, at [indent]. */
internal fun List<OpenSlot>.fills(indent: String = "            "): String =
  distinctBy { it.csharpType }.joinToString("") { slot ->
    if (slot.register) "$indent${slot.csharpType}.NugetRegister();\n"
    else "${indent}NugetFactory<${slot.csharpType}>.Create ??= static handle => ${slot.factory};\n"
  }

/**
 * [openSlots] of a value the body reconstructs itself (a planned result or getter) or the consumer
 * handed in (a parameter): a root instantiation is `new`ed, read through its discriminator or
 * already a wrapper, so only what it nests needs a slot. Any other root (a callback, a collection,
 * a returned lambda) reads through `FromHandle` and keeps every slot.
 */
internal fun BridgeType.openSlotsBeneath(): List<OpenSlot> {
  val root: BridgeType = if (this is BridgeType.Nullable) type else this
  // ADR-224: a generic interface root is reconstructed as its backing wrapper.
  if (root is BridgeType.Interface) {
    return root.openArguments.flatMap { it.openSlots() }.distinctBy { it.csharpType }
  }
  val handle: BridgeType.ObjectHandle? = if (root is BridgeType.SpecializedProtocol) {
    root.sealedHandle
  } else {
    root as? BridgeType.ObjectHandle
  }
  if (handle == null) return openSlots()
  return (handle.openArguments.map { it.openSlot() } + handle.valueClassSlots())
    .distinctBy { it.csharpType }
}

internal enum class PrimitiveKind {
  BOOLEAN,
  BYTE,
  UBYTE,
  SHORT,
  USHORT,
  INT,
  UINT,
  LONG,
  ULONG,
  FLOAT,
  DOUBLE,
}

internal enum class CollectionKind { LIST, MUTABLE_LIST, MAP, MUTABLE_MAP, SET, MUTABLE_SET }

/** ADR-239: the `kotlin.collections` simple name this kind is declared with. */
internal fun CollectionKind.kotlinSimpleName(): kotlin.String = when (this) {
  CollectionKind.LIST -> "List"
  CollectionKind.MUTABLE_LIST -> "MutableList"
  CollectionKind.MAP -> "Map"
  CollectionKind.MUTABLE_MAP -> "MutableMap"
  CollectionKind.SET -> "Set"
  CollectionKind.MUTABLE_SET -> "MutableSet"
}

/** The direction of a value over the language boundary, independent of declaration syntax. */
internal enum class ForwardFlow { INTO_KOTLIN, OUT_OF_KOTLIN }

/** The native ABI passing mode, independent of whether the declaration was a method or property. */
internal enum class ForwardPassing { VALUE, OUT, IN_OUT }

/** The number of native invocations that implement a single public callable. */
internal enum class ForwardEvaluation(val nativeCallCount: Int) {
  EXACTLY_ONCE(1),
}

/** Who is responsible for the resource represented by a transferred value. */
internal enum class ForwardOwnership { BORROWED, OWNED_HANDLE, MATERIALIZED }

/** The C ABI wire representation. POINTER is valid only when the typed transfer explains it. */
internal enum class ForwardAbiWireType {
  VOID,
  BOOLEAN,
  INT8,
  UINT8,
  INT16,
  UINT16,
  INT32,
  UINT32,
  INT64,
  UINT64,
  FLOAT32,
  FLOAT64,
  CHAR16,
  STRING,
  POINTER,
  UNKNOWN,
}

internal enum class ForwardAbiDirection { IN, OUT, IN_OUT }

/**
 * Who owns a native ABI slot: the user, or the generator.
 *
 * Everything the two projections used to learn by string-matching a [PLAN_OWNED_NAMES] literal is
 * read off this instead, and the name/role agreement is enforced once, in [ForwardAbiParameter]'s
 * `init`, rather than at each of the read sites.
 */
internal enum class ForwardAbiRole {
  /** A user's declared parameter, or the `${name}HasValue` presence flag fanned out beside it. */
  USER,

  /**
   * The receiver slot: `handle` for an instance, `receiver` for an extension or a value class over
   * a reference underlying, `value` for a value class over any other underlying.
   */
  RECEIVER,

  /** A property setter's `value` argument. */
  SETTER_VALUE,

  /** ADR-061's nullable-primitive `valueOut` out-slot. */
  VALUE_OUT,

  /**
   * The `resultFailedOut` one-byte flag a `Result<T>`-unwrapping export (ADR-108) writes `true`
   * into when the returned `Result` is a failure, directly before [ERROR]. It is what lets the C#
   * `TryX` twin return `false` for a modelled failure and still throw for a thrown exception.
   */
  RESULT_FAILED_OUT,

  /** ADR-024's trailing `errorOut` exception slot. */
  ERROR,
}

/** A source-neutral conversion required to move a semantic [BridgeType] across its wire value. */
internal enum class ForwardConversion {
  DIRECT,
  STRING_TO_UTF8,
  UTF8_TO_STRING,
  ENUM_TO_ORDINAL,
  ORDINAL_TO_ENUM,
  HANDLE_TO_STABLE_REF,
  STABLE_REF_TO_HANDLE,
  BOX_VALUE_CLASS,
  UNBOX_VALUE_CLASS,
  COLLECTION_TO_HANDLE,
  HANDLE_TO_COLLECTION,

  /** ADR-151: a Kotlin `ByteArray` -> a `StableRef` handle, out of Kotlin. */
  BYTES_TO_HANDLE,

  /** ADR-151: a `StableRef` handle -> a Kotlin `ByteArray`, into Kotlin. */
  HANDLE_TO_BYTES,

  /** ADR-076: Kotlin `Instant` -> .NET ticks (`Long`), out of Kotlin. */
  INSTANT_TO_TICKS,

  /** ADR-076: .NET ticks (`Long`) -> Kotlin `Instant`, into Kotlin. */
  TICKS_TO_INSTANT,

  /** ADR-103: Kotlin `Duration` -> `System.TimeSpan` ticks (`Long`), out of Kotlin. */
  DURATION_TO_TICKS,

  /** ADR-103: `System.TimeSpan` ticks (`Long`) -> Kotlin `Duration`, into Kotlin. */
  TICKS_TO_DURATION,

  /** ADR-106: Kotlin `Uuid` -> its RFC 9562 hex-dash `String`, out of Kotlin. */
  UUID_TO_STRING,

  /** ADR-106: an RFC 9562 hex-dash `String` -> Kotlin `Uuid`, into Kotlin. */
  STRING_TO_UUID,

  /**
   * ADR-201: a C# exception's `"{FullName}: {Message}"` string -> a Kotlin
   * `NugetManagedException`, into Kotlin. Out of Kotlin a `Throwable` is the ADR-107 envelope,
   * which is [STABLE_REF_TO_HANDLE].
   */
  STRING_TO_MANAGED_EXCEPTION,

  /** ADR-088: an incoming transfer GCHandle -> the Kotlin value, via `nuget{Iface}Value`. */
  GC_HANDLE_TO_BOUND_VALUE,

  /** ADR-088: a Kotlin value -> a fresh transfer GCHandle, via `nugetHandleOut`. */
  BOUND_VALUE_TO_GC_HANDLE,
}

internal enum class ForwardHelperRequirement {
  UTF8,
  ENUM_ORDINAL,
  STABLE_REF,
  VALUE_CLASS,
  COLLECTION,
  ERROR_TRANSFER,

  /** ADR-151: `NugetBytesNative` plus `NugetMarshal.ReadBytes`/`CreateBytes`. */
  BYTES,

  /** ADR-076: the generated `toDotNetTicks()`/`instantFromDotNetTicks()` conversion pair. */
  INSTANT,

  /** ADR-103: the generated `toDotNetTicks()`/`durationFromDotNetTicks()` conversion pair. */
  DURATION,

  /**
   * ADR-106: `kotlin.uuid.Uuid`'s own stdlib surface (`toString()` / `Uuid.parse`). No generated
   * helper function exists for it -- the generated Kotlin spells `kotlin.uuid.Uuid` in full -- so
   * this requirement exists only so the validator's conversion/helper pairing check holds, exactly
   * as it does for INSTANT/DURATION.
   */
  UUID,

  /**
   * ADR-088: the reverse pipeline's own per-interface helpers (`nuget{Iface}Value`,
   * `nugetHandleOut` + the interface's `dupHandleFn`). Unlike every other requirement here, the
   * forward pipeline does not emit these; they already exist in the same compilation, generated by
   * `nugetGenerateBindings`. Tracked anyway so the plan validator's
   * `requiredConversion.helper() in helperRequirements` check stays uniform.
   */
  BOUND_INTERFACE,
}

internal enum class ForwardCleanupKind { DISPOSE_STABLE_REF, FREE_UTF8, RELEASE_HANDLE }

internal data class ForwardTransfer(
  val subject: String,
  val type: BridgeType,
  val flow: ForwardFlow,
  val passing: ForwardPassing,
  val ownership: ForwardOwnership?,
  val conversion: ForwardConversion?,
)

internal data class ForwardAbiParameter(
  val name: String,
  val wireType: ForwardAbiWireType,
  val direction: ForwardAbiDirection,
  val transfer: ForwardTransfer,
  val role: ForwardAbiRole = ForwardAbiRole.USER,
) {
  init {
    // The single check that used to be spread over every read site: a user slot never spells a
    // generator name (bridgeParameterName shifted it), and a generator slot always does. The
    // default role is USER, so an omitted role on a generator slot fails here rather than
    // silently reading back as user data.
    require((role == ForwardAbiRole.USER) == (name !in PLAN_OWNED_NAMES)) {
      "Forward ABI parameter $name has role $role, which disagrees with PLAN_OWNED_NAMES"
    }
  }
}

internal data class ForwardNativeCall(
  val exportName: String,
  val result: ForwardAbiWireType,
  val parameters: List<ForwardAbiParameter>,
  /**
   * ADR-163: [exportName] without its library and package qualification, the stem the C# side folds
   * its `Native_...` extern name out of. Carried on the call rather than recomputed at render time,
   * so the one place that knows the scheme (`ForwardSymbolTable`) is the only place that strips it.
   * Defaults to [exportName], which is what an already-unqualified hand-built call wants.
   */
  val csharpStem: String = exportName,
)

internal data class ForwardPublicParameter(
  val name: String,
  val type: BridgeType,
  /**
   * ADR-164: set when the Kotlin parameter has a default. [type] is then already the widened
   * (nullable) form for [ForwardDefaultEncoding.NULLABLE], so every encoder downstream reads it as
   * an ordinary nullable input and needs no branch of its own.
   */
  val default: ForwardParameterDefault? = null,
  /**
   * ADR-164: the Kotlin parameter name, for the named arguments of the default dispatch. Differs
   * from [name] only when the bridge name took a `_` suffix off a plan-owned name.
   */
  val kotlinName: String = name,
  /**
   * The generator names derived from [name], minted once by the planner (`freshName`) so a user
   * parameter spelled like one of them keeps its own name and the generator's moves instead. Every
   * reader takes the name from here: rebuilding `"${name}HasValue"` at a read site would resolve to
   * the user's own `limitHasValue` parameter after a rename and compile clean, which is a silent
   * misroute. The defaults are the unrenamed spellings, which is what a hand-built parameter (a
   * receiver re-entering a projection as parameter zero) wants.
   *
   * [hasValueSlot]: the BOOLEAN slot a nullable value-type input fans out to before its value slot
   * (ADR-076/079/080/098/103).
   */
  val hasValueSlot: String = "${name}HasValue",
  /** ADR-164: the BOOLEAN `IsSet` presence slot of an `Optional<T>` or PRESENCE parameter. */
  val presenceSlot: String = "${name}IsSet",
  /** ADR-164: the Kotlin dispatcher's local holding this defaulted parameter's lowered value. */
  val defaultLocal: String = "default_$name",
  /** ADR-164: the C# wrapper's local holding an `Optional<T>` parameter's unwrapped `.Value`. */
  val optionalLocal: String = "${name}Value",
  /** ADR-160: the thunk-address and GCHandle-ctx slots a callback parameter fans out to. */
  val callbackPtrSlot: String = "${name}Ptr",
  val callbackUserDataSlot: String = "${name}UserData",
  /** ADR-210: the slots a suspend lambda parameter fans out to, null for every other type. */
  val asyncSlots: ForwardAsyncSlots? = null,
  /**
   * The stem of the C# wrapper's per-parameter locals (`${stem}Handle`, `${stem}Owned`,
   * `${stem}Box`, `${stem}Ctx`, `${stem}Native`): the name the wrapper reads the value under
   * unless one of those spellings is a sibling user parameter, then shifted by `_` until none is.
   */
  val localStem: String = name,
  /**
   * ADR-213: the public C# spelling when it is not [name] with ADR-211's `value` shift undone. A
   * top-level `fun <T>` takes `handle` back (`handle_` -> `handle`): the width route it replaced
   * shipped that label, and a static wrapper body declares no `handle`. Null means the default.
   */
  val csharpLabel: String? = null,
  /**
   * ADR-235: set when the declared type is a WIRE value class; [type] is then its underlying, which
   * every encoder reads, and only the public spelling and the edge conversions read this.
   */
  val view: ForwardValueClassView? = null,
) {
  val isOptional: Boolean get() = default?.encoding == ForwardDefaultEncoding.OPTIONAL

  /** ADR-164: whether presence crosses as its own `${name}IsSet` slot rather than in the value. */
  val hasPresenceSlot: Boolean
    get() = default?.encoding == ForwardDefaultEncoding.OPTIONAL ||
        default?.encoding == ForwardDefaultEncoding.PRESENCE
}

/** ADR-164: how "not set" crosses for one defaulted parameter. */
internal enum class ForwardDefaultEncoding {
  /** A non-nullable Kotlin type widened to its nullable form: `null` means unset. */
  NULLABLE,

  /** An already-nullable Kotlin type, as C# `Optional<T>` behind an `${name}IsSet` slot. */
  OPTIONAL,

  /**
   * A non-null type with no nullable encoding (a per-call lambda), as its nullable C# form behind
   * an `${name}IsSet` slot; when unset the value slots carry an inert filler Kotlin never reads.
   */
  PRESENCE,
}

/**
 * ADR-164: a defaulted parameter's encoding, and whether it sits in the trailing all-defaulted run
 * so C# can omit it (`= null` / `= default`). A widened parameter before a required one is
 * required-but-nullable.
 */
internal data class ForwardParameterDefault(
  val encoding: ForwardDefaultEncoding,
  val omittable: Boolean,
)

internal data class ForwardPublicSignature(
  val name: String,
  val parameters: List<ForwardPublicParameter>,
  val result: BridgeType,
  /**
   * ADR-090: the C# member modifiers, computed at planning time and carried on the plan.
   *
   * A planned entry does not retain its `KSNode`, and once ordinary-class methods are emitted off
   * the catalog (overload numbering makes the plan symbol per-declaration underivable) the C#
   * translator has no declaration to read `override` / `open` off. Only CLASS-origin class methods
   * and properties set these; every other origin leaves them false.
   */
  val isOverride: Boolean = false,
  val isVirtual: Boolean = false,
  /**
   * A Kotlin abstract member (KSP `isAbstract`, so an inherited bodiless interface member too)
   * planned on an abstract owner that has a backing wrapper (`abstractBackingName`). The export
   * dispatches virtually; C# declares the member `abstract` on the owner and the backing wrapper
   * overrides it with the call-through body.
   */
  val isAbstract: Boolean = false,
  /**
   * Issue #610: the declaration overrides nothing in Kotlin (no `override`) and is not an interface
   * member, so neither a C# base class nor an implemented interface fixes its return type. Not the
   * same as `!isOverride`: an implementation of an interface member is not a C# `override`.
   */
  val overridesNothing: Boolean = false,
  /**
   * ADR-150: the author's KDoc, parsed once at planning time, with `@param` entries keyed by the
   * *bridge* parameter name and the omitted trailing parameters of a synthesized overload already
   * removed. The planner is the only place that holds both the declaration and the omitted count.
   */
  val doc: ForwardKdoc? = null,
  /**
   * ADR-164: the Kotlin dispatcher's presence-bitmask local, `mask` unless a user parameter of this
   * callable is spelled that way (minted with the per-parameter names of [parameters]).
   */
  val dispatchMask: String = "mask",
  /**
   * ADR-132 amendment: the value receiver (an extension's or an enum member's `this`) as the
   * public parameter both halves lower it from, with its DECLARED type and its minted
   * [ForwardPublicParameter.hasValueSlot]. Null for a handle receiver and for a receiver-free
   * callable.
   *
   * It cannot be read back off the RECEIVER slot: a has-value fan-out receiver (`Int?`, `Mood?`,
   * `Instant?`, ...) crosses as the `hasValue` flag then the value, and the value slot carries the
   * non-null inner type, so lowering from that slot compiles clean and drops the caller's `null`.
   */
  val receiver: ForwardPublicParameter? = null,
  /** ADR-235: set when the declared result is a WIRE value class; [result] is its underlying. */
  val resultView: ForwardValueClassView? = null,
  /**
   * ADR-197: the callable's own type parameters, in declaration order (`fun <T, U> pair(...)`).
   * Empty for every callable that declares none, and for every owner but a class, object,
   * companion, sealed base and sealed arm member. The C# half declares them on the member, the
   * Kotlin half names each one's [ForwardMethodTypeParameter.kotlinTypeArgument] at the call.
   */
  val typeParameters: List<ForwardMethodTypeParameter> = emptyList(),
)

/**
 * ADR-197: one of a member function's own type parameters. Every position it appears at crosses on
 * ADR-147's boxed-handle wire as a [BridgeType.TypeParameter] of the same [name].
 *
 * @param name the C# spelling, which the [BridgeType.TypeParameter]s of the signature carry.
 * @param kotlinName the declared name.
 * @param kotlinTypeArgument the explicit type argument the Kotlin call passes: the erased bound
 *   with the bound's nullability (`Any?` when unconstrained), the type each `T` box is read back
 *   as. `_` for a multi-bound parameter, which no single type spells; Kotlin infers it from the
 *   smart-cast argument that mentions it.
 * @param constraints the C# `where` constraints of a declaring (non-`override`) member, from
 *   ADR-015's bound mapping. Filled after planning by the C# half's bound speller, which needs
 *   the export context the planner does not hold.
 * @param trampolineBounds ADR-198: the declared bounds (`kotlin.Enum<T>`) of a parameter whose
 *   bound has no closed spelling, re-declared on the export's trampoline, where
 *   [kotlinTypeArgument] is the trampoline's own type variable. Empty for every other parameter.
 * @param erased ADR-237: an interface member's own parameter, erased to [kotlinTypeArgument] on
 *   both halves. C# declares no type parameter for it (a C# implementation could not be handed
 *   one), so every position it appears at is `object`, or its one bound.
 */
internal data class ForwardMethodTypeParameter(
  val name: String,
  val kotlinName: String,
  val kotlinTypeArgument: String,
  val constraints: List<String> = emptyList(),
  val trampolineBounds: List<String> = emptyList(),
  val erased: Boolean = false,
)

/** Symbol-level invocation information. Renderers decide syntax later. */
internal enum class ForwardCallableOrigin {
  CLASS,
  EXTENSION,
  TOP_LEVEL,
  OBJECT,
  COMPANION,
  CONSTRUCTOR,
  COPY,

  /**
   * ADR-006 amendment: a function declared in an `enum class` body. The receiver is the enum value
   * (`Value(BridgeType.Enum)`), so the Kotlin call is `Mood.entries[mood].isLoudNow()`, a member
   * call that dispatches an `abstract fun` to each entry's own body. C# renders it as an extension
   * method in the enum's `{Enum}Extensions` partial class.
   */
  ENUM_MEMBER,

  /**
   * Value-class constructors, computed properties, and methods. Reconstruction of the value class
   * from its underlying wire value is owned by the VALUE_CLASS emitters (ADR-014 / ADR-035).
   */
  VALUE_CLASS,

  /**
   * ADR-157: the boxed enum arm's constructor, `new PatchArm(Patch.Socks)`. The Kotlin invocation
   * is the *identity* on the lowered enum parameter -- `Patch.entries[value]`, which is exactly
   * what [loweredArgument] already spells for a [BridgeType.Enum] input -- so the result is an
   * ordinary owned handle over the entry and everything else (the error slot, the lowering, the
   * ABI contract) is the ordinary route's.
   */
  ENUM_ARM_BOX,

  /**
   * ADR-171: a value class's box/unbox pair, the erased-generic crossing (`Box<ChartId>`,
   * `KotlinFunc<ChartId, string>`). Like [ENUM_ARM_BOX], the Kotlin invocation is the identity on
   * the lowered argument: the box lowers `V(underlying)` (re-running `init`) and retains it as an
   * opaque [BridgeType.TypeParameter] handle; the unbox reads the handle back as `V` and returns
   * its underlying through the ordinary value-class result emission.
   */
  VALUE_CLASS_BOX,

  /**
   * ADR-225: a generic value class's own member, property or secondary constructor. Planned on the
   * ordinary route (error slot included, so `init` and a throwing member surface in C#), with the
   * receiver crossing as the underlying at the class's own `T` and re-wrapped in Kotlin through
   * [ForwardInvocation.valueClassConstruction]. C# renders it on the struct itself, its externs
   * hoisted out of the generic type (CS7042).
   */
  VALUE_CLASS_MEMBER,

  /**
   * ADR-094 (write side): an exported enum's box, the erased-generic crossing of an enum
   * (`new Box<Mood>(Mood.Calm)`, `Echo<Mood>(...)`). The identity on the lowered ordinal, like
   * [ENUM_ARM_BOX]: `Mood.entries[entry]` retained as an opaque [BridgeType.TypeParameter]
   * handle. The read back needs no twin: `Factories` already reads any enum by its ordinal.
   */
  ENUM_BOX,
}

internal data class ForwardInvocation(
  val symbol: String,
  /**
   * Optional free-form slot. For [ForwardCallableOrigin.VALUE_CLASS] constructors this is the
   * underlying property name used to unbox the constructed value (`CatId(...).id`).
   */
  val receiver: String? = null,
  val origin: ForwardCallableOrigin = ForwardCallableOrigin.CLASS,
  /** Kotlin expression before the final method name for static/object calls. */
  val target: String? = null,
  /**
   * The declared Kotlin member name, when the symbol's last segment is not it. ADR-082's overload
   * numbering suffixes the *symbol* (`ChartId.describe_2`) to keep catalog keys unique; the Kotlin
   * call site still has to say `describe`.
   */
  val member: String? = null,
  /**
   * ADR-108: the declared Kotlin result was a `kotlin.Result<T>` that the plan lowered to `T`, so
   * the Kotlin export appends `.getOrThrow()` to the invocation, inside the `try` the exception
   * channel already wraps it in. A `Result.failure(e)` then reaches C# exactly as `throw e` would.
   */
  val unwrapsKotlinResult: Boolean = false,
  /**
   * ADR-147: a generic owner, which the Kotlin emitter names wherever it spells the owner as a
   * *type*: the receiver read (`handle.asStableRef<Crate<Any?>>()`) and the constructor call. Null
   * for an ordinary class, where the bare qualified name off [symbol] (or [target]) is already a
   * legal type.
   */
  val ownerType: ForwardGenericOwner? = null,
  /**
   * The alias an [ForwardCallableOrigin.EXTENSION] callable is imported under and called through
   * (`receiver.nuget_ext_pkg__y()`), from [forwardExtensionImportAlias]. A plain `receiver.y()`
   * resolves to an applicable MEMBER `y` whenever one exists, so it would silently run the
   * member; an aliased import reaches the extension in every such shape. Null for every other
   * origin.
   */
  val extensionImportAlias: String? = null,
  /**
   * ADR-225: for a [ForwardCallableOrigin.VALUE_CLASS_MEMBER] plan, the Kotlin constructor of the
   * generic value class as the export spells it: bare when Kotlin infers every argument from the
   * underlying (`pkg.Sticker`), with `Nothing` for a phantom one (`pkg.Decal<Nothing>`), or with
   * the erased arguments for a secondary constructor no parameter witnesses (`pkg.Sticker<Any?>`).
   */
  val valueClassConstruction: String? = null,
  /**
   * ADR-238: a [ForwardCallableOrigin.CLASS] member declared with an extension receiver
   * (`class Groomhand { fun Loafer.brush() }`). The receiver is the plan's first public parameter
   * (`hand.Brush(loafer, 3)`, Kotlin/JVM's own lowering), and Kotlin calls it in the owner's scope:
   * `owner.run { receiver.brush(strokes) }`.
   */
  val memberExtension: Boolean = false,
  /**
   * ADR-238: a member extension PROPERTY's Kotlin name (`nick`), read (`receiver.nick`) or, when
   * [memberExtensionSetter], written (`receiver.mood = value`) instead of called.
   */
  val memberExtensionProperty: String? = null,
  val memberExtensionSetter: Boolean = false,
)

/**
 * ADR-147: a generic class as the Kotlin half spells it, one [ForwardGenericOwnerParameter] per
 * declared type parameter, in order.
 */
internal data class ForwardGenericOwner(
  val qualifiedName: String,
  val typeParameters: List<ForwardGenericOwnerParameter>,
  /**
   * ADR-196: for an `inner class` that captures a generic enclosing class's parameters, the
   * enclosing chain applied to the captured parameters' erased arguments (`io.pkg.Tin<Any?>`).
   * The class is then spelled as a member type of it (`io.pkg.Tin<Any?>.Latch`); [typeParameters]
   * stay the class's OWN parameters, possibly none. Null for every class that captures nothing.
   */
  val capturedEnclosing: String? = null,
) {
  /** The class's name before its own type arguments: qualified, or a member type of [capturedEnclosing]. */
  val base: String
    get() = capturedEnclosing?.let { "$it.${qualifiedName.substringAfterLast('.')}" }
      ?: qualifiedName

  /** [base] applied to [arguments], or bare when the class declares no parameter of its own. */
  fun applied(arguments: String): String =
    if (typeParameters.isEmpty()) base else "$base<$arguments>"

  /**
   * The owner applied to each parameter's erased argument (`io.pkg.Crate<Any?>`,
   * `io.pkg.Kennel<io.pkg.Pet>`), a multi-bound one star-projected (`io.pkg.Arena<*>`): no single
   * type is within all of its bounds. Legal as a receiver for every member that takes no value of
   * a star-projected parameter.
   */
  val spelling: String
    get() = applied(typeParameters.joinToString(", ") { it.erased ?: "*" })
}

/**
 * One type parameter of a [ForwardGenericOwner].
 *
 * @param kotlinName the declared name, which [BridgeType.TypeParameter.kotlinName] matches.
 * @param erased the single type argument every instance is read back as: the bound with the
 *   bound's nullability (`io.pkg.Pet`, `Any?` when unconstrained). Null for a multi-bound
 *   parameter, which has no such argument.
 * @param bounds a multi-bound parameter's upper bounds as declared, naming the owner's type
 *   parameters as written (`kotlin.Comparable<T>`, `io.pkg.Pet?`), for a declaration that
 *   re-states them. Empty for every other parameter.
 * @param nullableBound true when every bound is nullable, so a bare `T` may hold null.
 */
internal data class ForwardGenericOwnerParameter(
  val kotlinName: String,
  val erased: String?,
  val bounds: List<String>,
  val nullableBound: Boolean,
  /**
   * ADR-198: a bound with no closed spelling (`T : Enum<T>`, `T : Node<T>`). An export that takes
   * a value of it runs inside a local generic function re-declaring [bounds], called at `Nothing`;
   * [erased] is null, so every other export reads the owner star-projected.
   */
  val trampolined: Boolean = false,
)

internal data class ForwardResultConvention(
  val wireType: ForwardAbiWireType,
  val transfer: ForwardTransfer,
)

/** A declarative conversion step, intentionally not KotlinPoet or CIR source text. */
internal data class ForwardValueOperation(
  val subject: String,
  val type: BridgeType,
  val conversion: ForwardConversion,
)

internal data class ForwardCleanup(
  val subject: String,
  val kind: ForwardCleanupKind,
)

/**
 * Complete, emission-neutral description of one ordinary synchronous forward callable.
 *
 * [nativeExports] and [nativeImports] deliberately remain separate projections: later phases
 * build both from this plan and compare them, rather than inferring one side from the other.
 */
internal data class ForwardCallablePlan(
  val invocation: ForwardInvocation,
  val publicSignature: ForwardPublicSignature,
  val evaluation: ForwardEvaluation,
  val nativeExports: List<ForwardNativeCall>,
  val nativeImports: List<ForwardNativeCall>,
  val result: ForwardResultConvention,
  val errorSlot: ForwardAbiParameter? = null,
  val liftOperations: List<ForwardValueOperation> = emptyList(),
  val lowerOperations: List<ForwardValueOperation> = emptyList(),
  val cleanup: List<ForwardCleanup> = emptyList(),
  val helperRequirements: Set<ForwardHelperRequirement> = emptySet(),
) {
  fun validate(): ForwardCallablePlan {
    ForwardCallablePlanValidator.validate(this)
    return this
  }
}

internal object ForwardCallablePlanValidator {
  fun validate(plan: ForwardCallablePlan) {
    require(plan.invocation.symbol.isNotBlank()) { "Forward plan invocation symbol must not be blank" }
    require(plan.publicSignature.name.isNotBlank()) { "Forward plan public signature name must not be blank" }
    // Escaping is a render concern: the same name is the stem of every `Native_...` extern and
    // entry point, where a verbatim `@` would be invalid. The C# projection escapes the public
    // member name on its way out.
    require(!plan.publicSignature.name.startsWith("@")) {
      "Forward plan ${plan.invocation.symbol} public signature name ${plan.publicSignature.name} " +
          "must not be C#-escaped at plan time"
    }
    validateCallCount(plan)
    require(plan.nativeExports == plan.nativeImports) {
      "Forward plan ${plan.publicSignature.name} has different native export and import ABI projections"
    }

    validateType(plan.publicSignature.result, "public result")
    plan.publicSignature.parameters.forEach { parameter ->
      require(parameter.name.isNotBlank()) {
        "Forward plan ${plan.publicSignature.name} has a blank public parameter name"
      }
      validateType(parameter.type, "public parameter ${parameter.name}")
      // ADR-164: a widened parameter is nullable by construction, and an `Optional<T>` one
      // carries its `IsSet` presence slot on every native call.
      if (parameter.default != null && parameter.default.encoding != ForwardDefaultEncoding.PRESENCE) {
        require(parameter.type is BridgeType.Nullable) {
          "Forward plan ${plan.publicSignature.name} defaulted parameter ${parameter.name} must " +
              "be planned at its nullable form"
        }
      }
      if (parameter.hasPresenceSlot) {
        plan.nativeExports.forEach { call ->
          require(
            call.parameters.any { slot ->
              slot.name == parameter.presenceSlot && slot.wireType == ForwardAbiWireType.BOOLEAN
            }
          ) {
            "Forward plan ${plan.publicSignature.name} defaulted parameter ${parameter.name} is " +
                "missing its ${parameter.presenceSlot} slot on ${call.exportName}"
          }
        }
      }
    }
    plan.nativeExports.forEach { call -> validateCall(plan, call) }
    validateWireType(plan.publicSignature.name, "result", plan.result.wireType)
    validateTransfer(plan, plan.result.transfer)
    plan.errorSlot?.let { slot ->
      require(slot.direction == ForwardAbiDirection.OUT) {
        "Forward plan ${plan.publicSignature.name} error slot ${slot.name} must be OUT"
      }
      require(slot.wireType == ForwardAbiWireType.POINTER) {
        "Forward plan ${plan.publicSignature.name} error slot ${slot.name} must use POINTER wire type"
      }
      require(slot.role == ForwardAbiRole.ERROR) {
        "Forward plan ${plan.publicSignature.name} error slot ${slot.name} must carry the ERROR " +
            "role"
      }
      validateTransfer(plan, slot.transfer)
    }
    (plan.liftOperations + plan.lowerOperations).forEach { operation ->
      require(operation.subject.isNotBlank()) {
        "Forward plan ${plan.publicSignature.name} has a conversion operation without a subject"
      }
      validateType(operation.type, "conversion operation ${operation.subject}")
    }
  }

  private fun validateCallCount(plan: ForwardCallablePlan) {
    val expected: Int = plan.evaluation.nativeCallCount
    require(plan.nativeExports.size == expected && plan.nativeImports.size == expected) {
      "Forward plan ${plan.publicSignature.name} has invalid call count: ${plan.evaluation} requires " +
          "$expected export/import calls, got ${plan.nativeExports.size}/${plan.nativeImports.size}"
    }
  }

  private fun validateCall(plan: ForwardCallablePlan, call: ForwardNativeCall) {
    require(call.exportName.isNotBlank()) {
      "Forward plan ${plan.publicSignature.name} has a native call without an export name"
    }
    validateWireType(plan.publicSignature.name, "native result ${call.exportName}", call.result)
    call.parameters.forEach { parameter ->
      require(parameter.name.isNotBlank()) {
        "Forward plan ${plan.publicSignature.name} has a native parameter without a name"
      }
      require(parameter.direction.passing() == parameter.transfer.passing) {
        "Forward plan ${plan.publicSignature.name} parameter ${parameter.name} has ABI direction " +
            "${parameter.direction} but semantic passing ${parameter.transfer.passing}"
      }
      validateWireType(plan.publicSignature.name, "parameter ${parameter.name}", parameter.wireType)
      validateTransfer(plan, parameter.transfer)
    }
    validateRoles(plan, call)
  }

  /**
   * The positions the projections assume once they read [ForwardAbiParameter.role] instead of a
   * name: a receiver comes first, an error slot comes last, and a value-out slot is written
   * through.
   */
  private fun validateRoles(plan: ForwardCallablePlan, call: ForwardNativeCall) {
    val receivers: List<Int> = call.parameters.indices
      .filter { index -> call.parameters[index].role == ForwardAbiRole.RECEIVER }
    // ADR-132 amendment: a has-value fan-out receiver puts its flag first, so its RECEIVER slot is
    // at index 1, and only when slot 0 is exactly that receiver's minted flag.
    val receiver: ForwardPublicParameter? = plan.publicSignature.receiver
    val flag: ForwardAbiParameter? = call.parameters.firstOrNull()
    val flagged: Boolean = receiver != null && flag != null &&
        flag.name == receiver.hasValueSlot && flag.role == ForwardAbiRole.USER &&
        flag.wireType == ForwardAbiWireType.BOOLEAN && flag.direction == ForwardAbiDirection.IN
    val receiverIndex: Int = if (flagged) 1 else 0
    require(receivers.size <= 1 && receivers.all { index -> index == receiverIndex }) {
      "Forward plan ${plan.publicSignature.name} export ${call.exportName} must declare " +
          "at most one receiver slot, first or after its has-value flag; got $receivers"
    }
    require(receiver == null || receivers.map { index -> call.parameters[index].name } ==
        listOf(receiver.name)) {
      "Forward plan ${plan.publicSignature.name} export ${call.exportName} declares public " +
          "receiver ${receiver?.name} but receiver slots $receivers"
    }
    val errors: List<Int> = call.parameters.indices
      .filter { index -> call.parameters[index].role == ForwardAbiRole.ERROR }
    require(errors.size <= 1 && errors.all { index -> index == call.parameters.lastIndex }) {
      "Forward plan ${plan.publicSignature.name} export ${call.exportName} must declare " +
          "at most one error slot, last; got $errors"
    }
    call.parameters.filter { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT }
      .forEach { parameter ->
        require(parameter.direction == ForwardAbiDirection.OUT) {
          "Forward plan ${plan.publicSignature.name} export ${call.exportName} value-out slot " +
              "${parameter.name} must be OUT"
        }
      }
    // The C# Try twin reads the flag only after the error slot is known set, and both projections
    // thread it positionally, so it has exactly one place: an OUT pointer directly before the
    // error slot, on an export that unwraps a `Result` and has an error slot to pair it with.
    val failedFlags: List<Int> = call.parameters.indices
      .filter { index -> call.parameters[index].role == ForwardAbiRole.RESULT_FAILED_OUT }
    val expectsFlag: Boolean = plan.invocation.unwrapsKotlinResult && errors.isNotEmpty()
    val expectedFlags: List<Int> =
      if (expectsFlag) listOf(call.parameters.lastIndex - 1) else emptyList()
    require(failedFlags == expectedFlags) {
      "Forward plan ${plan.publicSignature.name} export ${call.exportName} must declare one " +
          "result-failed slot directly before its error slot exactly when it unwraps a Result; " +
          "got $failedFlags"
    }
    failedFlags.map { index -> call.parameters[index] }.forEach { parameter ->
      require(
        parameter.direction == ForwardAbiDirection.OUT &&
            parameter.wireType == ForwardAbiWireType.POINTER &&
            parameter.transfer.type == BridgeType.Primitive(PrimitiveKind.BOOLEAN)
      ) {
        "Forward plan ${plan.publicSignature.name} export ${call.exportName} result-failed slot " +
            "${parameter.name} must be an OUT pointer to a Boolean"
      }
    }
  }

  private fun validateTransfer(plan: ForwardCallablePlan, transfer: ForwardTransfer) {
    require(transfer.subject.isNotBlank()) {
      "Forward plan ${plan.publicSignature.name} has a transfer without a subject"
    }
    validateType(transfer.type, "transfer ${transfer.subject}")
    requireNotNull(transfer.ownership) {
      "Forward plan ${plan.publicSignature.name} transfer ${transfer.subject} is missing ownership"
    }
    val requiredConversion: ForwardConversion? = requiredConversion(transfer.type, transfer.flow)
    if (requiredConversion != null) {
      require(transfer.conversion == requiredConversion) {
        "Forward plan ${plan.publicSignature.name} transfer ${transfer.subject} is missing conversion " +
            "$requiredConversion"
      }
      require(requiredConversion.helper() in plan.helperRequirements) {
        "Forward plan ${plan.publicSignature.name} transfer ${transfer.subject} is missing helper " +
            requiredConversion.helper()
      }
    } else {
      require(transfer.conversion == null || transfer.conversion == ForwardConversion.DIRECT) {
        "Forward plan ${plan.publicSignature.name} transfer ${transfer.subject} has an unnecessary conversion"
      }
    }
    if (transfer.ownership == ForwardOwnership.OWNED_HANDLE) {
      require(plan.cleanup.any { cleanup -> cleanup.subject == transfer.subject }) {
        "Forward plan ${plan.publicSignature.name} owned transfer ${transfer.subject} is missing cleanup"
      }
    }
  }

  private fun validateWireType(planName: String, position: String, wireType: ForwardAbiWireType) {
    require(wireType != ForwardAbiWireType.UNKNOWN) {
      "Forward plan $planName $position uses an unknown wire type"
    }
  }

  private fun validateType(type: BridgeType, position: String) {
    when (type) {
      BridgeType.Unit, BridgeType.Char, BridgeType.String, BridgeType.Instant, BridgeType.Duration,
        // ADR-107: valid in a plan, at the property-getter position the property planner admits.
      is BridgeType.Throwable,
        // ADR-106: valid at every ordinary position, over the String wire.
      BridgeType.Uuid,
        // ADR-151: valid at every ordinary position, over the collection handle wire.
      BridgeType.ByteArray,
      is BridgeType.Primitive, is BridgeType.Enum, is BridgeType.ObjectHandle,
      is BridgeType.DataValue,
      is BridgeType.Interface, is BridgeType.BoundInterface,
        // ADR-147: a class type parameter, valid at every top-level position over the boxed wire.
      is BridgeType.TypeParameter,
        -> Unit

      is BridgeType.ValueClass -> validateType(type.underlying, "$position value-class underlying type")
      is BridgeType.Nullable -> {
        require(type.type !is BridgeType.Nullable && type.type != BridgeType.Unit) {
          "Forward plan $position has an invalid nullable type"
        }
        validateType(type.type, "$position nullable type")
      }

      // ADR-160: valid at a parameter position only, which is the only place the classifier mints
      // it; its components are validated so a shape neither half can emit cannot reach a plan.
      is BridgeType.Callback -> {
        type.parameters.forEach { parameter ->
          validateType(parameter, "$position callback parameter")
        }
        validateType(type.result, "$position callback result")
      }

      // ADR-210: valid at a parameter position only, the one place the classifier mints it.
      is BridgeType.AsyncCallback -> {
        type.parameters.forEach { parameter ->
          validateType(parameter, "$position suspend lambda parameter")
        }
        validateType(type.result, "$position suspend lambda result")
      }

      // ADR-210: valid at a parameter position only, like the suspend lambda above.
      is BridgeType.FlowSource -> validateType(type.element, "$position flow element")

      // ADR-160 amendment: valid at a top-level result only, the one place the planner mints it.
      is BridgeType.ReturnedLambda -> type.typeArguments.forEach { argument ->
        validateType(argument, "$position returned lambda type argument")
      }

      is BridgeType.Collection -> validateCollection(type, position)
      is BridgeType.RawCollection -> error("Forward plan $position contains raw ${type.kind} collection")
      is BridgeType.RawKSType -> error("Forward plan $position contains raw KSType ${type.rendered}")
      is BridgeType.SpecializedProtocol -> error(
        "Forward plan $position uses specialized protocol ${type.name}; it requires a named legacy route"
      )

      is BridgeType.Unsupported -> error("Forward plan $position has unsupported type ${type.rendered}: ${type.reason}")
    }
  }

  private fun validateCollection(type: BridgeType.Collection, position: String) {
    val isMap: Boolean = type.kind == CollectionKind.MAP || type.kind == CollectionKind.MUTABLE_MAP
    if (isMap) {
      requireNotNull(type.key) { "Forward plan $position has raw ${type.kind} key type" }
      requireNotNull(type.value) { "Forward plan $position has raw ${type.kind} value type" }
      require(type.element == null) { "Forward plan $position has invalid ${type.kind} element type" }
      validateType(type.key, "$position collection key")
      validateType(type.value, "$position collection value")
    } else {
      requireNotNull(type.element) { "Forward plan $position has raw ${type.kind} element type" }
      require(type.key == null && type.value == null) {
        "Forward plan $position has invalid ${type.kind} key or value type"
      }
      validateType(type.element, "$position collection element")
    }
  }

  private fun requiredConversion(type: BridgeType, flow: ForwardFlow): ForwardConversion? = when (
    type.unwrapNullable()
  ) {
    BridgeType.String -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.STRING_TO_UTF8
    } else {
      ForwardConversion.UTF8_TO_STRING
    }

    is BridgeType.Enum -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.ORDINAL_TO_ENUM
    } else {
      ForwardConversion.ENUM_TO_ORDINAL
    }

    // ADR-147: a `T` position crosses as the same StableRef handle an object does.
    is BridgeType.ObjectHandle, is BridgeType.DataValue, is BridgeType.Interface,
    is BridgeType.TypeParameter,
    is BridgeType.ReturnedLambda,
      ->
      if (flow == ForwardFlow.INTO_KOTLIN) {
        ForwardConversion.HANDLE_TO_STABLE_REF
      } else {
        ForwardConversion.STABLE_REF_TO_HANDLE
      }

    // ADR-088: a GCHandle, never a StableRef — the two directions are the reverse pipeline's
    // helpers, not the forward StableRef pair.
    is BridgeType.BoundInterface -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.GC_HANDLE_TO_BOUND_VALUE
    } else {
      ForwardConversion.BOUND_VALUE_TO_GC_HANDLE
    }

    is BridgeType.ValueClass -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.BOX_VALUE_CLASS
    } else {
      ForwardConversion.UNBOX_VALUE_CLASS
    }

    is BridgeType.Collection -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.HANDLE_TO_COLLECTION
    } else {
      ForwardConversion.COLLECTION_TO_HANDLE
    }

    // ADR-151: the collection row's handle wire, with a memcpy instead of an element loop.
    BridgeType.ByteArray -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.HANDLE_TO_BYTES
    } else {
      ForwardConversion.BYTES_TO_HANDLE
    }

    BridgeType.Instant -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.TICKS_TO_INSTANT
    } else {
      ForwardConversion.INSTANT_TO_TICKS
    }

    BridgeType.Duration -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.TICKS_TO_DURATION
    } else {
      ForwardConversion.DURATION_TO_TICKS
    }

    BridgeType.Uuid -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.STRING_TO_UUID
    } else {
      ForwardConversion.UUID_TO_STRING
    }

    // ADR-107 / ADR-201: the envelope handle out, the managed-exception text in.
    is BridgeType.Throwable -> if (flow == ForwardFlow.INTO_KOTLIN) {
      ForwardConversion.STRING_TO_MANAGED_EXCEPTION
    } else {
      ForwardConversion.STABLE_REF_TO_HANDLE
    }

    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    is BridgeType.Nullable,
    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
      -> null
  }

  private fun BridgeType.unwrapNullable(): BridgeType = if (this is BridgeType.Nullable) type else this

  private fun ForwardAbiDirection.passing(): ForwardPassing = when (this) {
    ForwardAbiDirection.IN -> ForwardPassing.VALUE
    ForwardAbiDirection.OUT -> ForwardPassing.OUT
    ForwardAbiDirection.IN_OUT -> ForwardPassing.IN_OUT
  }
}

/**
 * The generated helper a conversion needs.  Shared by both plan validators: a callable plan
 * ([ForwardCallablePlanValidator]) and a property plan ([ForwardPropertyPlan.validate]) assert the
 * same pairing, so the mapping lives in one place.
 */
internal fun ForwardConversion.helper(): ForwardHelperRequirement = when (this) {
  ForwardConversion.STRING_TO_UTF8,
  ForwardConversion.UTF8_TO_STRING,
    -> ForwardHelperRequirement.UTF8

  ForwardConversion.ENUM_TO_ORDINAL,
  ForwardConversion.ORDINAL_TO_ENUM,
    -> ForwardHelperRequirement.ENUM_ORDINAL

  ForwardConversion.HANDLE_TO_STABLE_REF,
  ForwardConversion.STABLE_REF_TO_HANDLE,
    -> ForwardHelperRequirement.STABLE_REF

  ForwardConversion.BOX_VALUE_CLASS,
  ForwardConversion.UNBOX_VALUE_CLASS,
    -> ForwardHelperRequirement.VALUE_CLASS

  ForwardConversion.COLLECTION_TO_HANDLE,
  ForwardConversion.HANDLE_TO_COLLECTION,
    -> ForwardHelperRequirement.COLLECTION

  ForwardConversion.BYTES_TO_HANDLE,
  ForwardConversion.HANDLE_TO_BYTES,
    -> ForwardHelperRequirement.BYTES

  ForwardConversion.INSTANT_TO_TICKS,
  ForwardConversion.TICKS_TO_INSTANT,
    -> ForwardHelperRequirement.INSTANT

  ForwardConversion.DURATION_TO_TICKS,
  ForwardConversion.TICKS_TO_DURATION,
    -> ForwardHelperRequirement.DURATION

  ForwardConversion.UUID_TO_STRING,
  ForwardConversion.STRING_TO_UUID,
    -> ForwardHelperRequirement.UUID

  ForwardConversion.GC_HANDLE_TO_BOUND_VALUE,
  ForwardConversion.BOUND_VALUE_TO_GC_HANDLE,
    -> ForwardHelperRequirement.BOUND_INTERFACE

  // ADR-201: the ADR-161 runtime type, which every module already links.
  ForwardConversion.STRING_TO_MANAGED_EXCEPTION -> ForwardHelperRequirement.ERROR_TRANSFER

  ForwardConversion.DIRECT -> error("Direct conversion does not require a helper")
}

/**
 * [this] body with [fills] as its first statements. A body leads with a newline so its opening
 * brace stays alone on its line, and the fills go after it.
 */
internal fun String.withOpenSlotFills(fills: String): String =
  if (fills.isEmpty()) this else "\n" + fills + removePrefix("\n")

/**
 * ADR-237: whether this type carries a Kotlin `Any` (C# `object`) at any depth, a position through
 * which a C# implementation of any exported interface can reach Kotlin.
 */
internal fun BridgeType.mentionsAny(): Boolean = when (this) {
  is BridgeType.TypeParameter -> isAny
  is BridgeType.Nullable -> type.mentionsAny()
  is BridgeType.Collection -> listOfNotNull(element, key, value).any { it.mentionsAny() }
  is BridgeType.Callback -> (parameters + result).any { it.mentionsAny() }
  is BridgeType.AsyncCallback -> (parameters + result).any { it.mentionsAny() }
  is BridgeType.FlowSource -> element.mentionsAny()
  is BridgeType.ReturnedLambda -> typeArguments.any { it.mentionsAny() }
  BridgeType.Unit, is BridgeType.Primitive, is BridgeType.ObjectHandle, is BridgeType.DataValue,
  BridgeType.Char,
  BridgeType.String, BridgeType.Instant, BridgeType.Duration, is BridgeType.Throwable,
  BridgeType.Uuid,
  is BridgeType.Enum, is BridgeType.Interface, is BridgeType.BoundInterface,
  is BridgeType.ValueClass, BridgeType.ByteArray, is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType, is BridgeType.Unsupported, is BridgeType.RawCollection,
    -> false
}
