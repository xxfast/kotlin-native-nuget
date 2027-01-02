package io.github.xxfast.kotlin.native.nuget.processor.forward

import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.Visibility
import io.github.xxfast.kotlin.native.nuget.processor.asCSymbol
import io.github.xxfast.kotlin.native.nuget.processor.exports.isCompilerOwnedMember
import io.github.xxfast.kotlin.native.nuget.processor.exports.returnsForwardFlow
import io.github.xxfast.kotlin.native.nuget.processor.freshName
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Variance
import io.github.xxfast.kotlin.native.nuget.processor.cir.FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.MUTABLE_STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.PLAIN_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.READ_ONLY_STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.SHARED_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.expandAliases

/**
 * ADR-114 / ADR-122: the one place the Flow/StateFlow and suspend *legacy* routes classify a
 * parameter, shared by the Kotlin export builders (`exports/`) and both CIR translators (`cir/`).
 * ADR-123 adds the third position, [ForwardLegacyFlowElementShape], for a flow *element*; all
 * three read the same way, so a change to what these routes admit lands in one file.
 *
 * Those routes spell a parameter by pasting the declaration's own Kotlin type name through
 * `ClassName.bestGuess`, which drops the type arguments, so `fun served(kinds: List<String>):
 * StateFlow<String>` generated `kinds: List` and `packNuget` died at the Kotlin compile of the
 * whole file (issue #109). ADR-122 then found the same fall-through at the non-generic position,
 * where it renders a public `IntPtr` nobody can call (issue #126). Four outcomes, and only these
 * four are safe:
 *
 *  - a scalar is [Plain], the shipped spelling;
 *  - a supported collection is [Marshalled], crossing as a `COpaquePointer` handle to the same
 *    boxed wire container the ordinary synchronous route uses;
 *  - a class, `object` or sealed type is a [Handle], the borrowed `_handle` the ordinary plan
 *    route already passes; and
 *  - everything else is [Refused] by name, so the member skips with a
 *    `SKIPPED_UNSUPPORTED_INPUT` instead of emitting Kotlin that does not compile, or C# that
 *    compiles and cannot be called.
 *
 * Spelling the parameter with its real Kotlin type instead is deliberately not an option: it
 * compiles, and hands a pinned `kref` struct across an ABI whose C# half declares `IntPtr` (see
 * ADR-114, "The trap: fixing only the spelling").
 */
internal sealed interface ForwardLegacyParameterShape {

  /**
   * A scalar parameter: the shipped legacy spelling, unchanged.
   *
   * ADR-122 narrowed this from "no type arguments" to "one of the 13 entries `mapParamType` can
   * actually spell". Everything else it used to cover rendered a public `IntPtr` (issue #126).
   */
  data object Plain : ForwardLegacyParameterShape

  /** A collection the ordinary route's wire container and helpers already cover. */
  data class Marshalled(
    val type: BridgeType.Collection,
    /**
     * ADR-114 amendment: a `List<T>?` / `Set<T>?` / `Map<K, V>?`, still one pointer slot. `null`
     * crosses as `IntPtr.Zero` and Kotlin receives `null`.
     */
    val nullable: Boolean = false,
    /** ADR-164 rule 2: a defaulted nullable collection, `Optional<T?>` behind an `IsSet` slot. */
    val optional: Boolean = false,
  ) : ForwardLegacyParameterShape

  /**
   * ADR-122: a class, `object`, sealed base or sealed arm, crossing as the borrowed handle the
   * ordinary plan route already passes (`x._handle` in C#, `asStableRef<T>().get()` in Kotlin).
   */
  data class Handle(
    val type: BridgeType.ObjectHandle,
    /**
     * Issue #365: a nullable class or sealed handle, still one pointer slot. `null` crosses as
     * `IntPtr.Zero` (`x?._handle ?? IntPtr.Zero` in C#) and Kotlin receives `null`.
     */
    val nullable: Boolean = false,
    /**
     * ADR-164 on the legacy routes: a defaulted non-null handle carried as the nullable slot above,
     * `null` meaning unset. Always paired with [nullable].
     */
    val widened: Boolean = false,
    /** ADR-164 rule 2: a defaulted nullable handle, `Optional<T?>` behind an `IsSet` slot. */
    val optional: Boolean = false,
    /**
     * ADR-242: a C# value, which holds no handle. C# mints one through `NugetMarshal.Wrap<T>`
     * for the call and releases it once the extern returns: Kotlin reads it into a local before
     * the launch ([legacyPrelude]). A defaulted value stays required, as an interface does.
     */
    val value: Boolean = false,
  ) : ForwardLegacyParameterShape

  /**
   * ADR-232: an interface, Kotlin-backed or a C# implementation, crossing as the handle
   * `NugetMarshal.Wrap<I>` mints or borrows (the bridge factory for a C# implementation). Kotlin
   * reads it before the coroutine launches, so C# disposes a minted handle once the extern returns.
   * [kotlinRead] is the cast the read takes: the interface at its closed arguments, a type
   * parameter argument as `kotlin.Any?` (the erased bridge accepts every one).
   */
  data class Interface(
    val type: BridgeType.Interface,
    val kotlinRead: String,
    val nullable: Boolean = false,
  ) : ForwardLegacyParameterShape

  /**
   * Issue #299 (ADR-122 amendment): a nullable primitive, `Char` or `String`, crossing on the plan
   * route's own wire. [type] is the non-null inner type. A primitive or `Char` fans out to a
   * `${name}HasValue` BOOLEAN slot followed by the inner value slot (ADR-098 amendment, ADR-164
   * Context); a `String` stays one nullable pointer slot.
   */
  data class NullableScalar(
    val type: BridgeType,
    /**
     * ADR-164 on the legacy routes: a defaulted NON-null parameter crossing on this nullable wire,
     * where null means "unset, let Kotlin run the default". The member still declares the non-null
     * type, so the set arm passes the raw value (`limit`, `x!!`), never `if (h) limit else null`.
     */
    val widened: Boolean = false,
    /**
     * ADR-164 rule 2 on the legacy routes: a defaulted parameter that is ALREADY nullable, public
     * `Optional<T?>` over a leading `${name}IsSet` BOOLEAN slot before its own nullable wire.
     */
    val optional: Boolean = false,
  ) : ForwardLegacyParameterShape {
    /** Whether this parameter takes the has-value slot pair rather than one nullable slot. */
    val fansOut: Boolean
      get() = type !is BridgeType.String
  }

  /**
   * An exported enum, crossing by ordinal: `(int)x` in C#, `Q.entries[x]` in Kotlin, the plan
   * route's own encoding (ADR-080). Its nullable form is a [NullableScalar] over this type.
   */
  data class Enum(val type: BridgeType.Enum) : ForwardLegacyParameterShape

  /**
   * ADR-201 amendment: a `Throwable`, `Exception` or `RuntimeException` parameter, crossing as the
   * sync route's one nullable `STRING` slot: C# sends `"{FullName}: {Message}"`, Kotlin rebuilds a
   * `NugetManagedException`. A narrower declaration stays [Refused].
   */
  data class ManagedException(val nullable: Boolean) : ForwardLegacyParameterShape

  /**
   * ADR-210: a `suspend (T) -> R` parameter of a `suspend` member, public
   * `Func<T, CancellationToken, Task<R>>`. Lowered eagerly, before the coroutine launches, into a
   * Kotlin `suspend` lambda whose captured holder owns the C# context key; its ABI slots are
   * [ForwardLegacyNames.asyncSlots], the plan route's own fan-out.
   */
  data class Async(val type: BridgeType) : ForwardLegacyParameterShape

  /**
   * ADR-214: a `suspend` member's own type parameter, bare (`T` or `T?`), on ADR-147's boxed-handle
   * wire. One nullable `COpaquePointer` slot (`NugetMarshal.Wrap<T>` sends null as the null
   * pointer). Kotlin reads the box into a prelude local before the coroutine launches, so C# may
   * dispose an owned box the moment the extern returns; the bound check (ADR-015) is the cast at
   * the call, inside the launch, so an out-of-bound argument faults the `Task`.
   */
  data class Boxed(val type: BridgeType.TypeParameter, val nullable: Boolean) :
    ForwardLegacyParameterShape

  /**
   * ADR-240: a type the ordinary route already carries on a wire of its own: a bare `Instant`,
   * `Duration`, `Uuid`, `ByteArray` or plain interface, or a value class over any underlying,
   * nullable or not. [declared] is the classified parameter type. A value class is seen through
   * its [view] to its innermost underlying, [planned], which crosses exactly as the ordinary route
   * crosses it: ticks, hex-dash text, a bytes or collection handle, the interface bridge, or the
   * scalar itself. Kotlin reads the slot into a local before the coroutine launches, so C# may
   * release a minted handle the moment the extern returns; the value class is re-wrapped inside
   * the launch, so a failing `init` faults the `Task` instead of escaping the export.
   */
  data class Wire(val declared: BridgeType) : ForwardLegacyParameterShape {
    val view: ForwardValueClassView?
      get() = if (declared.unwrapNullable() is BridgeType.ValueClass) {
        ForwardValueClassView(declared)
      } else {
        null
      }

    val planned: BridgeType
      get() = view?.planned ?: declared

    /** Whether C# mints a handle for the planned wire before the call and releases it after. */
    val mintsHandle: Boolean
      get() {
        val inner: BridgeType = planned.unwrapNullable()
        return inner == BridgeType.ByteArray ||
          inner is BridgeType.Collection ||
          inner is BridgeType.Interface
      }

    /** Whether the planned wire is the interface bridge, which reports a minted transfer handle. */
    val bridgesInterface: Boolean
      get() = planned.unwrapNullable() is BridgeType.Interface

    /** Whether the planned wire is a nullable value type, which takes the has-value slot pair. */
    val fansOut: Boolean
      get() {
        val inner: BridgeType = (planned as? BridgeType.Nullable)?.type ?: return false
        return inner is BridgeType.Primitive || inner == BridgeType.Char ||
          inner is BridgeType.Enum || inner == BridgeType.Instant || inner == BridgeType.Duration
      }
  }

  /**
   * Any other parameter, named so the skip diagnostic can quote it.
   *
   * [refusal] is the classifier's own [BridgeType.Unsupported] when the parameter is an
   * out-of-scope dependency type (ROADMAP Phase 4 line 23), so the skip names ADR-154's
   * `admit(...)` remedy instead of the route's generic "pass a class" wording.
   */
  data class Refused(
    val description: String,
    val refusal: BridgeType.Unsupported? = null,
    /** ADR-210: a `StateFlow`, `SharedFlow` or `MutableStateFlow`, which has its own sentence. */
    val hotFlow: Boolean = false,
  ) : ForwardLegacyParameterShape
}

/**
 * The refusal [classified] carries that has a sentence of its own, nullable unwrapped, or null: an
 * out-of-scope dependency type (ADR-154's `admit(...)` remedy), or a value class with no C# record
 * struct, itself or as a component of the collection [classified] is. The diagnostic walk names
 * the member with that type's own reason instead of the route's generic wording.
 */
internal fun legacyDependencyRefusal(classified: BridgeType): BridgeType.Unsupported? =
  (classified.unwrapNullable() as? BridgeType.Unsupported)?.takeIf { it.isUnexportedDependency }
    ?: classified.valueClassWithoutStruct()

/**
 * The value class with no C# record struct in [this]: itself, or a component of the collection it
 * is, at any depth. The classifier refuses such a class at every position
 * (`BridgeType.Unsupported.valueClassUnderlying`), so this only finds what is already refused, to
 * name it.
 */
internal fun BridgeType.valueClassWithoutStruct(): BridgeType.Unsupported? =
  when (val unwrapped: BridgeType = unwrapNullable()) {
    is BridgeType.Unsupported -> unwrapped.takeIf { it.valueClassUnderlying != null }
    is BridgeType.Collection ->
      listOfNotNull(unwrapped.element, unwrapped.key, unwrapped.value)
        .firstNotNullOfOrNull { component -> component.valueClassWithoutStruct() }

    else -> null
  }

/**
 * ADR-171: whether a value class has the `NugetBox`/`NugetUnbox` pair generated for it. The
 * planner builds that pair only for these four underlying kinds, and the suspend route's
 * [ForwardLegacyReturnShape.ValueClass] arm reads through `NugetUnbox`, so both read this one rule.
 */
internal fun BridgeType.ValueClass.hasErasedCrossing(): Boolean = underlying.isErasedUnderlying() ||
    // ADR-234: a sealed underlying (an ineligible sealed interface or an eligible sealed base),
    // on the handle of the sealed type it is read back through.
    (underlying as? BridgeType.SpecializedProtocol)?.sealedHandle != null ||
    (underlying as? BridgeType.Nullable)?.type?.let { inner ->
      // ADR-228: a nullable String, primitive or own `T` underlying (`Nick(val name: String?)`).
      inner == BridgeType.String || inner is BridgeType.TypeParameter ||
          // ADR-226: and a nullable primitive (`TreatCount(val count: Int?)`). ADR-234: or `Char?`.
          inner is BridgeType.Primitive || inner == BridgeType.Char
    } == true ||
    // ADR-240: an ADR-235 WIRE underlying (`Instant`, `Duration`, `Uuid`, `ByteArray`, a
    // collection, a plain interface, another value class): its box takes the struct on the
    // underlying's wire, as every ordinary parameter does, and its unbox returns it the same way.
    (qualifiedName != "kotlin.Result" &&
      underlying.valueClassUnderlyingRole() == ForwardValueClassUnderlying.WIRE &&
      // ADR-245: a bound interface underlying (`Reel`, `FeedBox`) has no box pair to mint.
      underlying.boundInterfaceComponents().isEmpty() &&
      legacyWireShape(this) != null)

private fun BridgeType.isErasedUnderlying(): Boolean =
  this == BridgeType.String || this is BridgeType.Primitive || this is BridgeType.Enum ||
      this is BridgeType.ObjectHandle || this is BridgeType.DataValue ||
      // ADR-234: `Char`, on the `char` box.
      this == BridgeType.Char ||
      // ADR-228: a generic value class's own `T`, crossing on the bare-`T` box.
      this is BridgeType.TypeParameter

/**
 * Classifies one legacy-route parameter.
 *
 * ADR-114 classified only *generic* types here and returned [ForwardLegacyParameterShape.Plain]
 * for everything else unread, which meant `mapParamType(simpleName)` handed C# an `IntPtr` for a
 * class, an `object`, a sealed type, an enum, an `Instant`/`Duration`/`Uuid`, a value class and an
 * interface alike (issue #126). ADR-122 classifies the non-generic case too, so the outcomes are
 * marshal it, borrow its handle, cross an enum by ordinal (ADR-164), or refuse it by name. None of
 * them is a public `IntPtr`.
 *
 * A nullable class or sealed handle is a nullable [ForwardLegacyParameterShape.Handle] (issue
 * #365), and a nullable collection (`List<T>?`) is a nullable
 * [ForwardLegacyParameterShape.Marshalled] (ADR-114 amendment). A nullable *scalar* is
 * [ForwardLegacyParameterShape.NullableScalar] (issue #299): it used to stay `Plain`, which bound
 * `Int?` as a non-null `int` on both halves, so a C# caller could not pass `null`.
 */
internal fun ForwardBridgeTypeClassifier.legacyParameterShape(
  type: KSType,
): ForwardLegacyParameterShape {
  val expanded: KSType = type.expandAliases()
  // ADR-105's rewrite, applied here for the same reason the planner applies it at a parameter
  // position: a sealed base crosses as the handle its arms do, and Kotlin discriminates. The
  // `viaDiscriminator` flag only matters for C# reconstruction, which a parameter never does.
  // ADR-245 decision 10 (#635 review 12): a `kotlin-winrt` delegate crosses here as it does at a
  // synchronous parameter, on its lambda handle ([legacyWireShape]).
  val classified: BridgeType = classify(type).winrtDelegateOrSelf().sealedAsHandle()
  // ADR-245: a value class over a bound type (`Reel`, `FeedBox`) has no legacy lowering; its
  // underlying's own wire is the plan route's. Refused by the wire it holds, so it is named.
  classified.valueClassBoundRefusal(expanded)?.let { refusal ->
    return ForwardLegacyParameterShape.Refused(expanded.legacyDescription(), refusal)
  }

  // ADR-232: an interface crosses as the handle `NugetMarshal.Wrap<I>` gives it, a C#
  // implementation's through its bridge factory, at any type arguments.
  val iface: BridgeType.Interface? = classified.unwrapNullable() as? BridgeType.Interface
  if (iface != null) {
    val arguments: String = if (expanded.arguments.isEmpty()) {
      ""
    } else {
      expanded.arguments.joinToString(", ", "<", ">") { argument ->
        val resolved: KSType? = argument.type?.resolve()
        if (resolved == null || resolved.declaration is KSTypeParameter) {
          "kotlin.Any?"
        } else {
          resolved.forwardKotlinDeclaredSpelling()
        }
      }
    }
    return ForwardLegacyParameterShape.Interface(
      iface,
      kotlinRead = iface.qualifiedName + arguments,
      nullable = classified is BridgeType.Nullable,
    )
  }

  // ADR-208: a closed instantiation of an exported generic class (`Box<String>`) is a borrowed
  // handle like any other class; only its Kotlin read is spelled applied. A generic sealed
  // reference keeps the by-name refusal below.
  if (expanded.arguments.isNotEmpty() && !expanded.isGenericSealedReference()) {
    val handle: BridgeType.ObjectHandle? = classified.unwrapNullable() as? BridgeType.ObjectHandle
    if (handle != null) {
      return ForwardLegacyParameterShape.Handle(
        handle,
        nullable = classified is BridgeType.Nullable,
      )
    }
  }

  // ADR-214: a suspend member's own `T`; ADR-215: and a Flow-returning member's, or its generic
  // owner's. Which host takes which (a trampolined one included) is the declared-parameter rule.
  val typeParameter: BridgeType.TypeParameter? =
    classified.unwrapNullable() as? BridgeType.TypeParameter
  if (typeParameter != null) {
    return ForwardLegacyParameterShape.Boxed(
      typeParameter,
      nullable = classified is BridgeType.Nullable,
    )
  }

  // ADR-228: a value class with a box pair crosses as that box, generic or not, on the same
  // boxed wire a `T` takes: C# mints it with `NugetMarshal.Wrap<V>`, Kotlin casts it back to `V`.
  classified.valueClassBoxParameter(expanded)?.let { boxed ->
    return ForwardLegacyParameterShape.Boxed(boxed, nullable = classified is BridgeType.Nullable)
  }
  // ADR-240: a type with a wire of its own on the ordinary route rides that wire here too.
  val wire: ForwardLegacyParameterShape.Wire? = legacyWireShape(classified)
  if (wire != null) return wire

  if (expanded.arguments.isEmpty()) return when {
    classified.isLegacyScalar() -> ForwardLegacyParameterShape.Plain
    classified is BridgeType.ObjectHandle -> ForwardLegacyParameterShape.Handle(classified)
    classified is BridgeType.Nullable && classified.type is BridgeType.ObjectHandle ->
      ForwardLegacyParameterShape.Handle(classified.type, nullable = true)
    // ADR-242: a value crosses on its handle's wire, minted by C# for the call.
    classified is BridgeType.DataValue ->
      ForwardLegacyParameterShape.Handle(classified.handle, value = true)
    classified is BridgeType.Nullable && classified.type is BridgeType.DataValue ->
      ForwardLegacyParameterShape.Handle(
        (classified.type as BridgeType.DataValue).handle, nullable = true, value = true,
      )
    classified is BridgeType.Enum -> ForwardLegacyParameterShape.Enum(classified)
    (classified.unwrapNullable() as? BridgeType.Throwable)?.acceptsManagedException == true ->
      ForwardLegacyParameterShape.ManagedException(nullable = classified is BridgeType.Nullable)
    classified is BridgeType.Nullable &&
        (classified.type.isLegacyScalar() || classified.type is BridgeType.Enum) ->
      ForwardLegacyParameterShape.NullableScalar(classified.type)

    else -> ForwardLegacyParameterShape.Refused(
      expanded.legacyDescription(),
      legacyDependencyRefusal(classified),
    )
  }

  // Deliberately the un-rewritten classification on the parameter side: a `List<Shape>` of a
  // sealed base stays refused here, as ADR-114/ADR-119 decided (the return side now rewrites),
  // rather than being widened by the rewrite above.
  // ADR-114 amendment: a nullable collection unwraps here, the ADR-119 return side's shape.
  val unwritten: BridgeType = classify(type)
  val nullable: Boolean = unwritten is BridgeType.Nullable
  val collection: BridgeType.Collection? =
    (if (unwritten is BridgeType.Nullable) unwritten.type else unwritten) as? BridgeType.Collection
  return if (collection != null && collection.isLegacyMarshallableInput()) {
    ForwardLegacyParameterShape.Marshalled(collection, nullable = nullable)
  } else {
    ForwardLegacyParameterShape.Refused(
      expanded.legacyDescription(),
      unwritten.valueClassWithoutStruct(),
    )
  }
}

/**
 * ADR-240: the [ForwardLegacyParameterShape.Wire] [classified] rides, or null. A bare `Instant`,
 * `Duration`, `Uuid`, `ByteArray` or plain interface, and a value class (not `kotlin.Result`, not
 * one carrying a member's own `T`) whose innermost underlying the legacy routes can lower.
 */
internal fun legacyWireShape(classified: BridgeType): ForwardLegacyParameterShape.Wire? {
  val inner: BridgeType = classified.unwrapNullable()
  val admitted: Boolean = when (inner) {
    BridgeType.Instant, BridgeType.Duration, BridgeType.Uuid, BridgeType.ByteArray -> true
    is BridgeType.Interface -> true
    // ADR-238: a bound C# interface, on the plan route's fresh transfer GCHandle.
    is BridgeType.BoundInterface -> true
    // ADR-245 decision 10: a delegate's minted function handle, read before the launch. A plain
    // lambda keeps the per-call callback shape.
    is BridgeType.ReturnedLambda -> inner.delegate != null
    is BridgeType.ValueClass -> inner.qualifiedName != "kotlin.Result" &&
      ForwardValueClassView(classified).planned.isLegacyWireUnderlying()
    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.String,
    is BridgeType.Throwable,
    is BridgeType.Enum,
    is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.Collection,
    is BridgeType.Nullable,
    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
    is BridgeType.TypeParameter,
      -> false
  }
  return if (admitted) ForwardLegacyParameterShape.Wire(classified) else null
}

/** ADR-240: whether a value class's innermost underlying has a lowering on the legacy routes. */
private fun BridgeType.isLegacyWireUnderlying(): Boolean = when (this) {
  is BridgeType.Primitive, BridgeType.String, is BridgeType.Enum, BridgeType.Instant,
  BridgeType.Duration, BridgeType.Uuid, BridgeType.ByteArray, is BridgeType.Interface,
  is BridgeType.ObjectHandle, is BridgeType.DataValue -> true
  is BridgeType.Collection -> isLegacyMarshallableInput()
  is BridgeType.Nullable -> type.isLegacyWireUnderlying() && type !is BridgeType.Nullable
  BridgeType.Unit,
  BridgeType.Char,
  is BridgeType.Throwable,
  is BridgeType.BoundInterface,
  is BridgeType.ValueClass,
  is BridgeType.Callback,
  is BridgeType.AsyncCallback,
  is BridgeType.FlowSource,
  is BridgeType.ReturnedLambda,
  is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
  is BridgeType.TypeParameter,
    -> false
}

/**
 * [legacyParameterShape] for a declared parameter. ADR-210: on a `suspend` member a suspend lambda
 * is [ForwardLegacyParameterShape.Async]; on a Flow-returning member it stays refused, the
 * suspend route being the only legacy host that lowers it.
 */
internal fun ForwardBridgeTypeClassifier.legacyParameterShape(
  parameter: KSValueParameter,
): ForwardLegacyParameterShape {
  val type: KSType = parameter.type.resolve()
  val host: KSFunctionDeclaration? = parameter.parent as? KSFunctionDeclaration
  if (host != null) {
    val suspends: Boolean = Modifier.SUSPEND in host.modifiers
    val returnsPlainFlow: Boolean =
      host.returnType?.resolve()?.expandAliases()?.declaration?.qualifiedName?.asString() in
          PLAIN_FLOW_TYPES
    if (suspends) {
      asyncCallbackOrNull(type)?.let { callback ->
        if (callback.boxesIntoKotlin()) boxedAsyncHost = boxedAsyncHost ?: host
        return ForwardLegacyParameterShape.Async(callback.readThroughTrampoline(host))
      }
    }
    // A `Flow<T>` binds on a `suspend` member and on a member that itself returns a plain `Flow`,
    // whose collect export lowers it once per C# collect.
    if (suspends || returnsPlainFlow) {
      flowSourceOrNull(type)?.let { flow ->
        if (flow.boxesIntoKotlin()) boxedAsyncHost = boxedAsyncHost ?: host
        return ForwardLegacyParameterShape.Async(flow.readThroughTrampoline(host))
      }
      // ADR-231: a plain lambda rides the same slots, its key released when the coroutine (or the
      // collection) ends rather than by a cleaner.
      (classify(type) as? BridgeType.Callback)?.let { callback ->
        if (callback.boxesIntoKotlin()) boxedAsyncHost = boxedAsyncHost ?: host
        return ForwardLegacyParameterShape.Async(callback.readThroughTrampoline(host))
      }
    }
  }
  val expanded: KSType = type.expandAliases()
  if (expanded.declaration.qualifiedName?.asString() in STATE_FLOW_TYPES + SHARED_FLOW_TYPES) {
    return ForwardLegacyParameterShape.Refused(expanded.legacyDescription(), hotFlow = true)
  }
  val shape: ForwardLegacyParameterShape = legacyParameterShape(type)
  // ADR-214: the suspend route carries a boxed `T`. ADR-215: a Flow-returning member carries every
  // boxed `T`; its export wraps the whole body in the ADR-198 trampoline when one needs it. ADR-219:
  // so does a suspend export, the launch included, so the lambda sees the re-declared variable.
  // Every other legacy host keeps the refusal.
  if (shape is ForwardLegacyParameterShape.Boxed) {
    val suspends: Boolean = host != null && Modifier.SUSPEND in host.modifiers
    val returnsFlow: Boolean = host?.returnsForwardFlow() == true && !suspends
    // ADR-219: and the suspend route wraps its export in the same trampoline.
    val admitted: Boolean = returnsFlow || suspends
    if (!admitted) return ForwardLegacyParameterShape.Refused(expanded.legacyDescription())
  }
  return shape
}

/**
 * ADR-215 lane C: the `T` components of a suspend lambda or `Flow` parameter, each marked
 * `trampolined` exactly when [host]'s export declares it as a type variable: the member's own `T`
 * with trampoline bounds (ADR-198, ADR-217) and an owner's multi-bound `T` (`flowTrampoline`
 * re-declares an owner parameter an asynchronous parameter names). The Kotlin lowering spells a
 * marked `T` as that variable and every other one at its bound.
 */
internal fun BridgeType.readThroughTrampoline(host: KSFunctionDeclaration): BridgeType {
  val own: Set<String> = host.forwardMethodTypeParameters()
    .filter { parameter -> parameter.trampolineBounds.isNotEmpty() }
    .map { parameter -> parameter.kotlinName }
    .toSet()
  val owner: Set<String> = (host.parentDeclaration as? KSClassDeclaration)
    ?.forwardGenericOwner()?.typeParameters.orEmpty()
    .filter { parameter -> parameter.erased == null }
    .map { parameter -> parameter.kotlinName }
    .toSet()
  val variables: Set<String> = own + owner
  fun BridgeType.mark(): BridgeType = when (this) {
    is BridgeType.TypeParameter -> copy(trampolined = kotlinName in variables)
    is BridgeType.Nullable -> BridgeType.Nullable(type.mark())
    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.String,
    BridgeType.Instant,
    BridgeType.Duration,
    is BridgeType.Throwable,
    BridgeType.Uuid,
    is BridgeType.Enum,
    is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.Interface,
    is BridgeType.BoundInterface,
    is BridgeType.ValueClass,
    BridgeType.ByteArray,
    is BridgeType.Collection,
    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.ReturnedLambda,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
      -> this
  }
  return when (this) {
    is BridgeType.AsyncCallback ->
      copy(parameters = parameters.map { parameter -> parameter.mark() }, result = result.mark())
    is BridgeType.FlowSource -> copy(element = element.mark())
    is BridgeType.Callback ->
      BridgeType.Callback(parameters.map { parameter -> parameter.mark() }, result.mark())
    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.String,
    BridgeType.Instant,
    BridgeType.Duration,
    is BridgeType.Throwable,
    BridgeType.Uuid,
    is BridgeType.Enum,
    is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.Interface,
    is BridgeType.BoundInterface,
    is BridgeType.ValueClass,
    BridgeType.ByteArray,
    is BridgeType.Collection,
    is BridgeType.Nullable,
    is BridgeType.ReturnedLambda,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
    is BridgeType.TypeParameter,
      -> this
  }
}

/** ADR-215 lane C: the `T` names a suspend lambda or `Flow` parameter type carries. */
internal fun BridgeType.asyncTypeParameterNames(): Set<String> {
  fun BridgeType.name(): String? = (unwrapNullable() as? BridgeType.TypeParameter)?.kotlinName
  return when (this) {
    is BridgeType.AsyncCallback ->
      (parameters + result).mapNotNull { component -> component.name() }
    is BridgeType.FlowSource -> listOfNotNull(element.name())
    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.String,
    BridgeType.Instant,
    BridgeType.Duration,
    is BridgeType.Throwable,
    BridgeType.Uuid,
    is BridgeType.Enum,
    is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.Interface,
    is BridgeType.BoundInterface,
    is BridgeType.ValueClass,
    BridgeType.ByteArray,
    is BridgeType.Collection,
    is BridgeType.Nullable,
    is BridgeType.Callback,
    is BridgeType.ReturnedLambda,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
    is BridgeType.TypeParameter,
      -> emptyList()
  }.toSet()
}

/**
 * The 13 entries `mapParamType` can spell (`cir/CirTypeMapping.kt`). This is the whole of what
 * [ForwardLegacyParameterShape.Plain] may cover: anything outside it rendered `IntPtr`, which is
 * issue #126.
 */
internal fun BridgeType.isLegacyScalar(): Boolean =
  this is BridgeType.Primitive || this is BridgeType.Char || this is BridgeType.String

/**
 * The Kotlin function types the per-call callback route keys on. Its own copy of the list rather
 * than an import of `LAMBDA_TYPES`, so a member of this file needs nothing from `cir/`.
 */
private val LEGACY_CALLBACK_TYPES: Set<String> = setOf(
  "kotlin.Function0", "kotlin.Function1", "kotlin.Function2", "kotlin.Function3",
)

/** The three outer returns the hand-written per-call route can actually marshal. */
private val LEGACY_CALLBACK_RETURNS: Set<String> = setOf(
  "kotlin.Unit", "kotlin.String", "kotlin.collections.List", "kotlin.collections.MutableList",
)

/**
 * ADR-160 step 4: why the **hand-written** per-call lambda-parameter route cannot carry this
 * member, or null when it can. Read by every selector of that route, on both halves, so a member it
 * cannot carry is a NAMED SKIP instead of the two failure modes it shipped with:
 *
 *  - a non-`Unit`, non-`String`, non-`List` outer return made the C# half declare the extern as
 *    `IntPtr` while the Kotlin half returned the scalar, which the ADR-055 contract turned into
 *    `Forward ABI mismatch for <export>; ... -> pointer, actual ... -> int` and failed the whole
 *    build (ROADMAP line 75's symptom),
 *  - a non-lambda parameter (or a second lambda) was silently dropped by BOTH halves, and the
 *    generated Kotlin then failed to compile with `No value passed for parameter 'x'`.
 *
 * Members whose lambda the ADR-062 plan owns never reach here: the plan carries every outer return
 * its own result matrix carries, mixed parameters included. What is left on this route is the
 * payload shapes the plan's callback lowering declines (`Char`, a sealed base, a value class, a
 * suspend lambda), and those keep working at the returns listed above. A lambda RESULT outside
 * `Unit`/primitive/`String` and a Kotlin-builtin non-scalar payload never reach here: both are
 * refused upstream, before the partition, by `refusedLegacyLambdaShape`.
 */
internal fun legacyRefusedCallbackMember(method: KSFunctionDeclaration): String? {
  val lambdas: List<KSValueParameter> = method.parameters.filter { parameter ->
    parameter.type.resolve().expandAliases().declaration.qualifiedName?.asString() in
        LEGACY_CALLBACK_TYPES
  }
  if (lambdas.size > 1) {
    return "it declares ${lambdas.size} lambda parameters, and this route carries exactly one"
  }
  val other: KSValueParameter? =
    method.parameters.firstOrNull { parameter -> parameter !in lambdas }
  if (other != null) {
    return "it declares the non-lambda parameter `${other.name?.asString() ?: "_"}` beside its " +
        "lambda, which this route drops from both halves"
  }
  val returnType: KSType? = method.returnType?.resolve()?.expandAliases()
  val returnName: String = returnType?.declaration?.qualifiedName?.asString() ?: "kotlin.Unit"
  val nullable: Boolean = method.returnType?.resolve()?.isMarkedNullable == true ||
      returnType?.isMarkedNullable == true
  if (nullable) {
    return "its return type `$returnName?` is nullable, which this route spells non-null on both " +
        "halves"
  }
  if (returnName !in LEGACY_CALLBACK_RETURNS) {
    return "its return type `$returnName` is not one this route can marshal (it carries `Unit`, " +
        "`String` and `List`)"
  }
  return null
}

/**
 * [legacyParameterShape] for every parameter of a member, in declaration order, with ADR-164's
 * widening applied to the defaulted ones ([defaults], positionally, from
 * [ForwardCallablePlanCatalog.legacyDefaultFlags]):
 *
 *  - a defaulted non-null scalar or enum crosses on its nullable wire, null meaning unset
 *    ([ForwardLegacyParameterShape.NullableScalar.widened]);
 *  - a defaulted nullable one gains the `IsSet` slot
 *    ([ForwardLegacyParameterShape.NullableScalar.optional]);
 *  - a defaulted handle does the same on its nullable pointer slot
 *    ([ForwardLegacyParameterShape.Handle.widened] /
 *    [ForwardLegacyParameterShape.Handle.optional]);
 *  - a defaulted nullable collection gains the `IsSet` slot before its nullable pointer slot
 *    ([ForwardLegacyParameterShape.Marshalled.optional]); a defaulted non-null one stays required.
 *
 * At most [MAX_OPTIONAL_DEFAULTS] widen, the last ones in declaration order (ADR-164 rule 6).
 * Both halves call this one function, so they cannot disagree on a slot.
 */
internal fun ForwardBridgeTypeClassifier.legacyParameterShapes(
  parameters: List<KSValueParameter>,
  defaults: List<Boolean> = emptyList(),
): List<ForwardLegacyParameterShape> {
  val shapes: List<ForwardLegacyParameterShape> =
    parameters.map { legacyParameterShape(it) }
  val widened: Set<Int> =
    legacyWidenedIndices(shapes, defaults).takeLast(MAX_OPTIONAL_DEFAULTS).toSet()
  return shapes.mapIndexed { index, shape ->
    if (index !in widened) return@mapIndexed shape
    when (shape) {
      ForwardLegacyParameterShape.Plain -> ForwardLegacyParameterShape.NullableScalar(
        classify(parameters[index].type.resolve()), widened = true,
      )
      is ForwardLegacyParameterShape.Enum ->
        ForwardLegacyParameterShape.NullableScalar(shape.type, widened = true)
      is ForwardLegacyParameterShape.NullableScalar -> shape.copy(optional = true)
      is ForwardLegacyParameterShape.Handle ->
        if (shape.nullable) shape.copy(optional = true)
        else shape.copy(nullable = true, widened = true)
      is ForwardLegacyParameterShape.Marshalled -> shape.copy(optional = true)
      else -> shape
    }
  }
}

/**
 * ADR-164 rule 6 on the legacy routes: the defaulted parameters the cap leaves required, by name,
 * for the `WARNING_DEFAULT_PARAMETER_CAP_EXCEEDED` diagnostic.
 */
internal fun ForwardBridgeTypeClassifier.legacyCappedDefaults(
  parameters: List<KSValueParameter>,
  defaults: List<Boolean>,
): List<String> {
  val shapes: List<ForwardLegacyParameterShape> =
    parameters.map { legacyParameterShape(it) }
  return legacyWidenedIndices(shapes, defaults).dropLast(MAX_OPTIONAL_DEFAULTS)
    .map { index -> parameters[index].name?.asString() ?: "_" }
}

/** The defaulted parameters a nullable encoding exists for, before the cap. */
private fun legacyWidenedIndices(
  shapes: List<ForwardLegacyParameterShape>,
  defaults: List<Boolean>,
): List<Int> = shapes.indices.filter { index ->
  defaults.getOrElse(index) { false } && when (val shape = shapes[index]) {
    ForwardLegacyParameterShape.Plain, is ForwardLegacyParameterShape.Enum,
    is ForwardLegacyParameterShape.NullableScalar -> true
    // ADR-242: a defaulted value stays required; its minted handle has no unset encoding.
    is ForwardLegacyParameterShape.Handle -> !shape.value
    // Only a nullable one: the `IsSet` slot rides the nullable pointer slot.
    is ForwardLegacyParameterShape.Marshalled -> shape.nullable
    // ADR-214: a defaulted `T` stays required; its box has no unset encoding.
    is ForwardLegacyParameterShape.Wire,
    is ForwardLegacyParameterShape.Boxed,
    // ADR-232: a defaulted interface stays required, as a defaulted `T` does.
    is ForwardLegacyParameterShape.Interface,
    is ForwardLegacyParameterShape.ManagedException,
    is ForwardLegacyParameterShape.Async,
    is ForwardLegacyParameterShape.Refused -> false
  }
}

/**
 * ADR-164: the defaulted parameters of this function that must stay REQUIRED because omitting them
 * would leave a real sibling overload's exact parameter list. Kotlin resolves `Foo(name)` to the
 * real `Foo(name)` beside `Foo(name, lives = 9)` (the candidate using no defaults wins), so the
 * dispatcher's "unset" arm could never reach `lives`'s default: it would silently call the
 * sibling. Keeping `lives` required means C# `Foo(name)` binds the sibling too, which is what a
 * Kotlin caller writing `Foo(name)` gets.
 *
 * A sibling of arity `m` shadows index `m` when its parameter types equal this function's first
 * `m`, and every parameter from `m` on is defaulted (a required one there is always passed, so the
 * call never shrinks to the sibling's). [flags] is this function's per-parameter default reading.
 */
internal fun KSFunctionDeclaration.shadowedDefaultIndices(
  flags: List<Boolean>,
  siblings: Sequence<KSFunctionDeclaration>,
): Set<Int> {
  val own: List<String> = parameters.map { parameter -> parameter.type.resolve().overloadKey() }
  return siblings
    .filter { sibling -> sibling !== this && sibling.parameters.size < parameters.size }
    .filter { sibling -> sibling.parameters.none { parameter -> parameter.isVararg } }
    .mapNotNull { sibling ->
      val arity: Int = sibling.parameters.size
      val sameTypes: Boolean = sibling.parameters.indices.all { index ->
        sibling.parameters[index].type.resolve().overloadKey() == own[index]
      }
      val omittable: Boolean =
        (arity until parameters.size).all { index -> flags.getOrElse(index) { false } }
      arity.takeIf { sameTypes && omittable }
    }
    .toSet()
}

/** A structural spelling of a type for overload comparison: qualified, aliases expanded. */
internal fun KSType.overloadKey(): String {
  val expanded: KSType = expandAliases()
  val name: String = expanded.declaration.qualifiedName?.asString()
    ?: expanded.declaration.simpleName.asString()
  val arguments: String =
    if (expanded.arguments.isEmpty()) ""
    else expanded.arguments.joinToString(",", "<", ">") { argument ->
      argument.type?.resolve()?.overloadKey() ?: "*"
    }
  return "$name$arguments${if (expanded.isMarkedNullable) "?" else ""}"
}

/** Whether this parameter is dispatched by the ADR-164 `when (mask)`: set or unset per call. */
internal val ForwardLegacyParameterShape.isLegacyDefaulted: Boolean
  get() = when (this) {
    is ForwardLegacyParameterShape.NullableScalar -> widened || optional
    is ForwardLegacyParameterShape.Handle -> widened || optional
    is ForwardLegacyParameterShape.Marshalled -> optional
    ForwardLegacyParameterShape.Plain,
    is ForwardLegacyParameterShape.Enum,
    is ForwardLegacyParameterShape.ManagedException,
    is ForwardLegacyParameterShape.Async,
    is ForwardLegacyParameterShape.Wire,
    is ForwardLegacyParameterShape.Boxed,
    is ForwardLegacyParameterShape.Interface,
    is ForwardLegacyParameterShape.Refused -> false
  }

/** The first refused parameter of a member, as `name: Type`, or null when every one binds. */
internal fun ForwardBridgeTypeClassifier.legacyRefusedParameter(
  parameters: List<KSValueParameter>,
): String? = legacyRefusedParameterShape(parameters)?.let { (name, shape) ->
  "$name: ${shape.description}"
}

/**
 * ADR-238: a member extension's receiver, when no legacy parameter shape carries it, named
 * `receiver` with its refused shape; null when it binds or the member has none.
 */
internal fun ForwardBridgeTypeClassifier.legacyRefusedExtensionReceiver(
  function: KSFunctionDeclaration,
): Pair<String, ForwardLegacyParameterShape.Refused>? {
  val receiver: KSType = function.extensionReceiver?.resolve() ?: return null
  val shape: ForwardLegacyParameterShape = legacyReceiverShape(receiver)
  return if (shape is ForwardLegacyParameterShape.Refused) {
    "receiver" to namedByBound(shape, receiver)
  } else null
}

/**
 * ADR-238: an extension receiver's legacy shape. A star-projected generic class receiver
 * (`Bindle<*>`) is a borrowed handle spelled over its synthesized method type parameter
 * (`Bindle<TBindle>`) and read back as `Bindle<*>`; every other receiver is a leading parameter.
 */
internal fun ForwardBridgeTypeClassifier.legacyReceiverShape(
  type: KSType,
): ForwardLegacyParameterShape {
  val starred: BridgeType = classifyReceiver(type)
  val handle: BridgeType.ObjectHandle? = (starred.unwrapNullable() as? BridgeType.ObjectHandle)
    ?.takeIf { handle -> handle.starTypeParameters.isNotEmpty() }
  if (handle != null) {
    return ForwardLegacyParameterShape.Handle(handle, nullable = starred is BridgeType.Nullable)
  }
  // A star-projected collection (`List<*>`) crosses as the marshalled container of its boxed
  // synthesized element (`IReadOnlyList<TList>`), as a `List<T>` parameter does (ADR-212).
  val collection: BridgeType.Collection? = starred.unwrapNullable() as? BridgeType.Collection
  if (collection != null && collection.starTypeParameters().isNotEmpty() &&
    collection.isLegacyMarshallableInput()
  ) {
    return ForwardLegacyParameterShape.Marshalled(
      collection,
      nullable = starred is BridgeType.Nullable,
    )
  }
  return legacyParameterShape(type)
}

/** ADR-238: the synthesized C# method type parameters a star-projected receiver shape needs. */
internal fun ForwardLegacyParameterShape.starTypeParameters(): List<String> = when (this) {
  is ForwardLegacyParameterShape.Handle -> type.starTypeParameters
  is ForwardLegacyParameterShape.Marshalled -> type.starTypeParameters()
  else -> emptyList()
}

private fun BridgeType.Collection.starTypeParameters(): List<String> =
  listOfNotNull(element, key, value)
    .mapNotNull { component -> component.unwrapNullable() as? BridgeType.TypeParameter }
    .filter { component -> component.kotlinName == STAR_KOTLIN_NAME }
    .map { component -> component.name }
    .distinct()

/** [legacyRefusedParameter] with the refused shape itself, for the diagnostic walk. */
internal fun ForwardBridgeTypeClassifier.legacyRefusedParameterShape(
  parameters: List<KSValueParameter>,
): Pair<String, ForwardLegacyParameterShape.Refused>? =
  parameters.firstNotNullOfOrNull { parameter ->
    val shape = legacyParameterShape(parameter)
    if (shape is ForwardLegacyParameterShape.Refused) {
      (parameter.name?.asString() ?: "_") to namedByBound(shape, parameter.type.resolve())
    } else null
  }

/**
 * ADR-245: a refusal with no sentence of its own, named by the bound value behind it when that
 * value is the cause ([erasedBoundRefusal]), so the skip reads the wire's code, not the route's.
 */
private fun ForwardBridgeTypeClassifier.namedRefusal(
  refusal: BridgeType.Unsupported?,
  type: KSType?,
): BridgeType.Unsupported? = refusal ?: type?.let { refused -> erasedBoundRefusal(refused) }

private fun ForwardBridgeTypeClassifier.namedByBound(
  shape: ForwardLegacyParameterShape.Refused,
  type: KSType,
): ForwardLegacyParameterShape.Refused = shape.copy(refusal = namedRefusal(shape.refusal, type))

/**
 * ADR-119: the return-side twin of [ForwardLegacyParameterShape], for the suspend route only (the
 * Flow routes own their return). The suspend route spelled a return by its simple name on both
 * halves, so `suspend fun fetch(): List<Member>` pinned the raw `List` in a `StableRef` and
 * rendered `Task<List>`, which is CS0305 in the consumer's build (issue #122). The same two
 * outcomes apply: a supported collection is [Marshalled] as a handle to the same boxed wire
 * container the ordinary route's `List` return uses, and every other generic return is [Refused]
 * by name, so the member skips with a `SKIPPED_UNSUPPORTED_RETURN` instead of emitting C# that
 * cannot compile.
 */
internal sealed interface ForwardLegacyReturnShape {

  /** A non-generic return, or a `StateFlow` (ADR-068 owns that one): the shipped spelling. */
  data object Plain : ForwardLegacyReturnShape

  /**
   * ADR-214: a `suspend` member's own type parameter, bare. The export pins the result as it is
   * (`NugetHandles.retain`, null as the null pointer when [nullable]) and C# reads it back with
   * `NugetMarshal.FromHandle<T>`, the plan route's own read.
   */
  data class Boxed(val type: BridgeType.TypeParameter, val nullable: Boolean) :
    ForwardLegacyReturnShape

  /**
   * A collection the ordinary route's `List`/`Set`/`Map` return already reads back. [nullable] is
   * a `List<T>?` return: the Kotlin half already sends `null` as a null result pointer (issue
   * #108), so only the C# declared type and a guarded read differ (ADR-119 amendment).
   */
  data class Marshalled(
    val type: BridgeType.Collection,
    val nullable: Boolean = false,
  ) : ForwardLegacyReturnShape

  /**
   * ADR-131: an ADR-009 sealed **base** (a sealed class, or an ADR-112 eligible sealed interface)
   * at a suspend return. The wire is unchanged -- the Kotlin half already pins a `StableRef` on
   * the *concrete arm* the body produced -- but the C# completion has to read it back through the
   * generated `internal static Base FromHandle(IntPtr)` discriminator, because ADR-009 renders the
   * base as `public abstract class` and `new Base(resultPtr)` is CS0144.
   *
   * [nullable] carries the `?` from the declaration, so the completion can guard a null result
   * pointer before discriminating, the same guard the shipped nullable-object arm applies.
   */
  data class Discriminated(
    val handle: BridgeType.ObjectHandle,
    val nullable: Boolean,
    // ADR-204: a sealed interface over its declared arms, declared as `I<Name>`, which the
    // routes' `nestedCsName()` fallback cannot spell. Spelled from [handle] instead.
    val isInterface: Boolean = false,
  ) : ForwardLegacyReturnShape {
    /** ADR-204: the declared `I<Name>` spelling, carrying the `?`. */
    fun declaredCsharpType(): String = if (nullable) "${handle.csharpType}?" else handle.csharpType
  }

  /**
   * ADR-040 at a suspend return: an interface that is in the exported set. The wire is unchanged
   * -- the Kotlin half already pins a `StableRef` on whatever object the body produced -- but the
   * C# half has to DECLARE the position with the projected interface (`Task<Aviary.IKeeper>`)
   * while CONSTRUCTING the ADR-040 backing wrapper (`new Aviary.Keeper(resultPtr)`) to read the
   * handle back. The shipped route spelled both with `nestedCsName()`, which for an interface is
   * the wrapper: the one type ADR-040 says a consumer never sees at a declared position.
   *
   * [nullable] carries the `?` from the declaration, so the completion guards a null result
   * pointer before constructing, exactly as the shipped nullable-object arm does.
   */
  data class Interface(
    val type: BridgeType.Interface,
    val nullable: Boolean,
  ) : ForwardLegacyReturnShape

  /**
   * ROADMAP Phase 4 (ADR-151 amendment): a bare `ByteArray` at a suspend return.
   *
   * It carries no type arguments, so it used to reach [Plain] and the route spelled the awaited
   * result with `nestedCsName()` -- `Task<ByteArray>`, against a C# type nothing declares (CS0246
   * in every consumer, ADR-123 / issue #127's shape one position over). The WIRE was already
   * right: the Kotlin half boxes the result with `NugetHandles.retain(result)`, and for a
   * `ByteArray` that StableRef *is* the handle `NugetMarshal.ReadBytes` expects, the same handle
   * `nuget_bytes_create` mints. So only the C# spelling and the read had to change, and no new
   * export exists for this.
   *
   * [nullable] carries the `?` from the declaration, so the completion guards a null result
   * pointer before reading, exactly as the shipped nullable-object arm does.
   */
  data class Bytes(val nullable: Boolean) : ForwardLegacyReturnShape

  /**
   * ADR-201 amendment: a bare `Throwable` result. The export pins the ADR-107 envelope
   * (`buildError(result, ::nugetMappedType)`) and the completion reads it with
   * `NugetErrorNative.BuildException`, which disposes it; a null result is the null pointer.
   */
  data class Envelope(val nullable: Boolean) : ForwardLegacyReturnShape

  /**
   * ROADMAP Phase 4 line 23: an exported class or object handle (not a sealed base, which is
   * [Discriminated]). It used to be [Plain], spelled with the bare `nestedCsName()`, which names
   * nothing once the type lives in another namespace (an admitted dependency type does, as
   * `TestLibrary.Dev.Other.Bysuspend.Mousetoy` inside `namespace TestLibrary.Errand`). The
   * classifier's [BridgeType.ObjectHandle.csharpType] is `global::`-qualified, the spelling every
   * plan-route position and the Flow route already use.
   */
  data class Handle(
    val handle: BridgeType.ObjectHandle,
    val nullable: Boolean,
  ) : ForwardLegacyReturnShape

  /**
   * ROADMAP Phase 4 line 23: a value class with a `NugetBox`/`NugetUnbox` pair (ADR-171). The
   * Kotlin half already pins the boxed value (`NugetHandles.retain(result)`), which is exactly the
   * handle `NugetUnbox` reads and disposes, so only the C# completion changes: it used to be
   * `new T(resultPtr, out _)`, which a `readonly record struct` has no constructor for (CS1729).
   */
  data class ValueClass(
    val type: BridgeType.ValueClass,
    val nullable: Boolean,
  ) : ForwardLegacyReturnShape

  /**
   * ROADMAP Phase 4 line 23 fold-in: an exported enum. It used to be [Plain], which spelled it
   * bare (`Task<Mood>`, unresolvable from another namespace) and completed it with
   * `new Mood(resultPtr, out _)`, which no C# enum has. It now crosses by ordinal, the encoding
   * every other route uses (ADR-080): the Kotlin half boxes `result.ordinal` as an `Int`, and C#
   * reads it back with `NugetMarshal.FromHandle<int>` (which disposes the box) and casts to the
   * `global::`-qualified enum, so the awaited value is the enum, never a bare `int`.
   */
  data class Enum(
    val type: BridgeType.Enum,
    val nullable: Boolean,
  ) : ForwardLegacyReturnShape

  /**
   * ADR-240: a bare `Instant`, `Duration` or `Uuid`, or a value class with no ADR-171 box pair
   * (one over `Instant`, `Duration`, `Uuid`, `ByteArray`, a collection, a plain interface or
   * another value class). The export pins the innermost underlying on the ordinary route's result
   * wire (ticks, hex-dash text, the bytes or collection container, the object), and C# reads it
   * back with that route's read and re-wraps the struct; a null result is the null pointer.
   */
  data class Wire(val declared: BridgeType) : ForwardLegacyReturnShape

  /**
   * Any other generic return, named so the skip diagnostic can quote it. [refusal] carries the
   * out-of-scope dependency type that caused it, so the skip names ADR-154's `admit(...)`.
   */
  data class Refused(
    val description: String,
    val refusal: BridgeType.Unsupported? = null,
  ) : ForwardLegacyReturnShape
}

/** ROADMAP Phase 4 line 23: the `global::`-qualified C# type a handle or value-class async return
 *  is DECLARED with, `?`-suffixed when nullable. */
internal fun ForwardLegacyReturnShape.Handle.declaredCsharpType(): String =
  if (nullable) "${handle.csharpType}?" else handle.csharpType

internal fun ForwardLegacyReturnShape.ValueClass.declaredCsharpType(): String =
  if (nullable) "${type.csharpType}?" else type.csharpType

/** ADR-214: `T`, or `T?` for an explicitly nullable `T?` result. */
internal fun ForwardLegacyReturnShape.Boxed.declaredCsharpType(): String =
  (if (nullable) BridgeType.Nullable(type) else type).forwardPublicCsharpType()

/** ADR-214: the plan route's read of a boxed `T` result, which unwraps a builtin box. */
internal fun ForwardLegacyReturnShape.Boxed.legacyBoxedRead(handle: String): String =
  "NugetMarshal.FromHandle<${declaredCsharpType()}>($handle)"

internal fun ForwardLegacyReturnShape.Enum.declaredCsharpType(): String =
  if (nullable) "${type.csharpType}?" else type.csharpType

/** The boxed ordinal read back and cast; a null result pointer is `null`, never ordinal 0. */
internal fun ForwardLegacyReturnShape.Enum.legacyEnumRead(handle: String): String {
  val cast: String = "(${type.csharpType})NugetMarshal.FromHandle<int>($handle)"
  return if (nullable) "$handle == IntPtr.Zero ? (${type.csharpType}?)null : $cast" else cast
}

/** ...and the completion's read: the handle constructor, null-guarded when nullable. */
internal fun ForwardLegacyReturnShape.Handle.legacyHandleRead(handle: String): String =
  if (nullable) {
    "$handle == IntPtr.Zero ? null : new ${this.handle.constructedType()}($handle, out _)"
  } else {
    "new ${this.handle.constructedType()}($handle, out _)"
  }

/**
 * The C# type a handle reconstruction `new`s: the public spelling, or an abstract sealed arm's
 * backing wrapper ([BridgeType.ObjectHandle.constructType]), since `new` on the arm is CS0144.
 */
internal fun BridgeType.ObjectHandle.constructedType(): String = constructType ?: csharpType

/**
 * `NugetUnbox` reads the box and disposes it; a null result pointer is `null`, never unboxed.
 * ADR-245 decision 7: a `kotlin-winrt` enum is a C# enum with no `NugetUnbox`, so it reads through
 * its gated `Factories` row instead.
 */
internal fun ForwardLegacyReturnShape.ValueClass.legacyValueClassRead(handle: String): String {
  val read: String =
    if (type.isWinRTValue) "NugetMarshal.FromHandle<${type.csharpType}>($handle)"
    else "${type.csharpType}.NugetUnbox($handle)"
  return if (nullable) "$handle == IntPtr.Zero ? (${type.csharpType}?)null : $read" else read
}

/**
 * ROADMAP Phase 4: the C# type a bare-`ByteArray` async position is DECLARED with, and the
 * expression that reads its handle back. Shared by the suspend routes and the flow routes so the
 * four call sites cannot drift.
 */
/** ADR-201 amendment: the public type of a legacy-route Throwable result or element. */
internal fun legacyEnvelopeCsharpType(nullable: Boolean): String =
  if (nullable) "global::System.Exception?" else "global::System.Exception"

/**
 * ADR-201 amendment: `NugetErrorNative.BuildException(h)`, which rebuilds the unthrown exception
 * and disposes the envelope; a nullable position is guarded on the wire pointer first.
 */
internal fun legacyEnvelopeRead(handle: String, nullable: Boolean): String =
  if (nullable) "$handle == IntPtr.Zero ? null : NugetErrorNative.BuildException($handle)"
  else "NugetErrorNative.BuildException($handle)"

/** [legacyEnvelopeRead] in the ADR-123 `read:` slot the flow routes hand their enumerator. */
internal fun legacyEnvelopeElementReadArgument(nullable: Boolean): String =
  "read: static h => ${legacyEnvelopeRead("h", nullable)}"

internal fun legacyBytesCsharpType(nullable: Boolean): String =
  if (nullable) "byte[]?" else "byte[]"

/**
 * `NugetMarshal.ReadBytes(h)`, which copies the Kotlin array out and disposes the handle in its own
 * `finally`. A nullable position is guarded on the wire pointer first: the Kotlin half sends `null`
 * as a null result pointer, and `ReadBytes(IntPtr.Zero)` would call `nuget_bytes_count` on it.
 */
internal fun legacyBytesRead(handle: String, nullable: Boolean): String =
  if (nullable) "$handle == IntPtr.Zero ? null : NugetMarshal.ReadBytes($handle)"
  else "NugetMarshal.ReadBytes($handle)"

/** [legacyBytesRead] in the ADR-123 `read:` slot the flow routes hand their enumerator. */
internal fun legacyBytesElementReadArgument(nullable: Boolean): String =
  "read: static h => ${legacyBytesRead("h", nullable)}"

/**
 * Classifies one suspend member's return. Only a *generic* return is classified at all, so every
 * scalar, string, enum and object return renders exactly as it does today.
 *
 * The admission is the ordinary route's own return-position rule (`isBridgeableComponent`), so
 * the two routes agree on which element types cross. A nullable collection (`List<T>?`) is
 * [ForwardLegacyReturnShape.Marshalled] with `nullable = true`; the parameter side's ADR-114
 * deferral in [legacyParameterShape] is independent (the two positions share no wire).
 */
internal fun ForwardBridgeTypeClassifier.legacyReturnShape(
  type: KSType?,
): ForwardLegacyReturnShape {
  val expanded: KSType = type?.expandAliases() ?: return ForwardLegacyReturnShape.Plain

  // ADR-131: the sealed case is decided *before* the non-generic early return below, because a
  // sealed base carries no type arguments and so was `Plain` -- i.e. `new Job(resultPtr)` against
  // an abstract class. The gate is the declaration's `sealed` modifier, not the classification:
  // an ordinary class return is an `ObjectHandle` too, and must keep its `new T(resultPtr)`.
  if ((expanded.declaration as? KSClassDeclaration)?.modifiers?.contains(Modifier.SEALED) == true) {
    // ADR-105's rewrite, the same one `legacyParameterShape` applies: an *eligible* sealed type
    // carries the `ObjectHandle(viaDiscriminator = true)` its arms cross as. Anything else (an
    // ineligible sealed interface, an out-of-scope sealed class) has a null `sealedHandle`, and is
    // refused by name rather than rendered as C# that cannot compile.
    val unwrapped: BridgeType = classify(type).sealedAsHandle().let {
      if (it is BridgeType.Nullable) it.type else it
    }
    return if (unwrapped is BridgeType.ObjectHandle && unwrapped.viaDiscriminator) {
      val declaration: KSClassDeclaration = expanded.declaration as KSClassDeclaration
      val isInterface: Boolean =
        declaration.classKind == ClassKind.INTERFACE && !declaration.isEligibleSealedInterface()
      ForwardLegacyReturnShape.Discriminated(
        unwrapped,
        expanded.isMarkedNullable,
        isInterface = isInterface,
      )
    } else {
      ForwardLegacyReturnShape.Refused(expanded.legacyDescription())
    }
  }

  // ADR-040: decided before the non-generic early return below, for ADR-131's reason one type
  // shape over -- an interface carries no type arguments either, so it was `Plain`, and `Plain`
  // means "spell the return with `nestedCsName()`", which for an interface is the backing wrapper.
  // Gated on the classification rather than on `classKind == INTERFACE`: only an interface in the
  // exported set has a projected `I...` spelling to declare at all, and one outside it keeps the
  // shipped spelling (its member is refused upstream for its own reason).
  val classified: BridgeType = classify(expanded).let {
    if (it is BridgeType.Nullable) it.type else it
  }
  // ADR-214: a suspend member's own `T` (no trampoline needed: the result reads erased).
  if (classified is BridgeType.TypeParameter) {
    val nullable: Boolean = classify(expanded) is BridgeType.Nullable
    return ForwardLegacyReturnShape.Boxed(classified, nullable)
  }
  if (classified is BridgeType.Interface) {
    return ForwardLegacyReturnShape.Interface(classified, expanded.isMarkedNullable)
  }
  // ADR-245 slice 5: a bound type at an awaited result crosses erased: Kotlin keeps a plain handle
  // and C# reads it through `FromHandle<T>` (its unboxer). Plain spelled it as a type nothing
  // declares (CS0246); a GCHandle value with no mint bridge is refused by name.
  if (classified is BridgeType.BoundInterface) {
    if (!classified.isErasable()) {
      return ForwardLegacyReturnShape.Refused(
        expanded.legacyDescription(),
        classified.positionRefusal(expanded.legacyDescription()),
      )
    }
    recordSlotBoxed(classified)
    return ForwardLegacyReturnShape.Wire(classify(expanded))
  }
  // ADR-245: a value class over a bound type (`Reel`, `FeedBox`) has no awaited-result wire yet:
  // it has no box pair to cross erased. Plain spelled it as a type nothing declares (CS0246).
  classified.valueClassBoundRefusal(expanded)?.let { refusal ->
    return ForwardLegacyReturnShape.Refused(expanded.legacyDescription(), refusal)
  }

  // ROADMAP Phase 4 / ADR-151: a bare `ByteArray` carries no type arguments, so it reached the
  // `Plain` early return below and the route spelled the awaited result `nestedCsName()` --
  // `public Task<ByteArray> SnapshotAsync(...)` against a C# type nothing declares (measured
  // 2026-09-20). Decided here, ahead of that fall-through.
  if (classified == BridgeType.ByteArray) {
    return ForwardLegacyReturnShape.Bytes(expanded.isMarkedNullable)
  }

  // ADR-201: a bare `Throwable` reached the same `Plain` fall-through and rendered
  // `Task<Throwable?>` over `new Throwable(resultPtr, out _)`, a C# type nothing declares. The
  // amendment binds it: the export pins the ADR-107 envelope, the completion reads it.
  if (classified is BridgeType.Throwable) {
    return ForwardLegacyReturnShape.Envelope(expanded.isMarkedNullable)
  }

  // ADR-240: a bare `Instant`, `Duration` or `Uuid` reached the `Plain` fall-through and was
  // spelled by the user-type speller, which refuses a Kotlin builtin.
  if (classified == BridgeType.Instant || classified == BridgeType.Duration ||
    classified == BridgeType.Uuid
  ) {
    return ForwardLegacyReturnShape.Wire(classify(expanded))
  }

  // ROADMAP Phase 4 line 23: `Plain` means "spell it", so a type the classifier refused (an
  // out-of-scope dependency type above all) was spelled as a C# type nothing declares. Refused
  // by name instead, carrying the dependency refusal for the `admit(...)` hint.
  if (classified is BridgeType.Unsupported) {
    return ForwardLegacyReturnShape.Refused(
      expanded.legacyDescription(),
      legacyDependencyRefusal(classified),
    )
  }
  // ...and a value class completes by `NugetUnbox`, never a handle constructor. The
  // `arguments.isEmpty()` guard keeps `kotlin.Result<T>` on the generic refusal below.
  // ADR-228: a generic value class completes the same way, `Sticker<int>.NugetUnbox`.
  if (
    classified is BridgeType.ValueClass &&
    (expanded.arguments.isEmpty() || classified.isDeclaredGeneric())
  ) {
    return if (classified.hasErasedCrossing()) {
      ForwardLegacyReturnShape.ValueClass(classified, expanded.isMarkedNullable)
    } else if (classified.isLegacyWireResult()) {
      // ADR-240: no box pair, so the innermost underlying crosses on its own result wire.
      ForwardLegacyReturnShape.Wire(classify(expanded))
    } else {
      ForwardLegacyReturnShape.Refused(
        "${expanded.legacyDescription()}$VALUE_CLASS_WITHOUT_BOX_REFUSAL",
      )
    }
  }
  // ADR-208: a closed instantiation of an exported generic class (`Box<String>`) is a handle
  // too, declared and constructed at its applied spelling. A generic sealed arm written with
  // arguments keeps the generic refusal below.
  if (classified is BridgeType.ObjectHandle && !classified.viaDiscriminator &&
    (expanded.arguments.isEmpty() || !expanded.isGenericSealedReference())
  ) {
    return ForwardLegacyReturnShape.Handle(classified, expanded.isMarkedNullable)
  }
  // ADR-242: a value reads back through its handle constructor, which copies the components
  // and releases the handle, so the legacy reconstruction is the handle's own.
  if (classified is BridgeType.DataValue) {
    return ForwardLegacyReturnShape.Handle(classified.handle, expanded.isMarkedNullable)
  }
  if (classified is BridgeType.Enum) {
    return ForwardLegacyReturnShape.Enum(classified, expanded.isMarkedNullable)
  }

  if (expanded.arguments.isEmpty()) return ForwardLegacyReturnShape.Plain

  // ADR-194: an acquired plain Flow gets a typed per-member collector. A nullable container
  // (`Flow<T>?`) binds too since 2026-10-09 (ADR-026 amendment): the export already sends a null
  // flow as a zero pointer, which the C# completion tests before owning any handle.
  if (expanded.declaration.qualifiedName?.asString() in FLOW_TYPES) {
    val element = expanded.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
    val shape = legacyFlowElementShape(element)
    return if (shape is ForwardLegacyFlowElementShape.Refused) {
      ForwardLegacyReturnShape.Refused(shape.description, shape.refusal)
    } else ForwardLegacyReturnShape.Plain
  }

  // ADR-068 peels a StateFlow return into its own bucket before the plain-async path sees it.
  // ADR-123 refused a collection element here, since the bucket read every element through the
  // runtime's shared `nuget_stateflow_value`, which has no per-member projection seam. A
  // read-only `StateFlow` of a collection now reads through its own handle-keyed `_value` /
  // `_collect` pair (the seam ADR-202 gave the acquired `Flow`), so it is `Plain` here: the
  // awaited result is still the flow handle, and the element reaches each half through
  // `legacyFlowElementCollection`. A `MutableStateFlow` of a collection reads through the same
  // pair and writes through the held route's flow-keyed setter (ADR-240).
  if (expanded.declaration.qualifiedName?.asString() in STATE_FLOW_TYPES) {
    val element: KSType? = expanded.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
    // A NULLABLE scalar, string, object or sealed element binds: its `.Value` reads through the
    // runtime's null-aware `nuget_stateflow_value_or_null` and `nuget_stateflow_collect` sends a
    // null value as a null item (ADR-067's null-element wire). It was refused by name from
    // 2026-09-20 until the runtime gained that pair. A collection or ByteArray element, nullable
    // or not, reads through its own per-member pair below (a null one as a null handle).
    // ADR-201 amendment: a Throwable element is refused here for the runtime-pair reason first,
    // whatever its nullability, so the diagnostic names the real constraint.
    if (legacyFlowElementShape(element) is ForwardLegacyFlowElementShape.Envelope) {
      return ForwardLegacyReturnShape.Refused(
        "${expanded.legacyDescription()}$THROWABLE_RUNTIME_PAIR_REFUSAL",
      )
    }
    val readOnly: Boolean =
      expanded.declaration.qualifiedName?.asString() in READ_ONLY_STATE_FLOW_TYPES
    val elementShape: ForwardLegacyFlowElementShape = legacyFlowElementShape(element)
    // ADR-240: a wire element reads through the same per-member pair, boxed on its result wire.
    // ADR-240: an awaited `MutableStateFlow` of a collection or `ByteArray` reads through the
    // same pair, and writes its minted handle through the held route's flow-keyed setter.
    val mintedMutable: Boolean = !readOnly &&
      (elementShape is ForwardLegacyFlowElementShape.Marshalled ||
        elementShape is ForwardLegacyFlowElementShape.Bytes)
    val bindsPerMember: Boolean = mintedMutable || readOnly &&
      (elementShape is ForwardLegacyFlowElementShape.Marshalled ||
        elementShape is ForwardLegacyFlowElementShape.Wire)
    return if (elementShape is ForwardLegacyFlowElementShape.Plain || bindsPerMember) {
      ForwardLegacyReturnShape.Plain
    } else {
      // An element refused for a reason of its own (a value class with no record struct, or with
      // no boxed form) keeps that reason, whichever holder awaits it.
      val refused: ForwardLegacyFlowElementShape.Refused? =
        elementShape as? ForwardLegacyFlowElementShape.Refused
      val clause: String = if (
        refused?.description?.endsWith(VALUE_CLASS_WITHOUT_BOX_REFUSAL) == true
      ) {
        VALUE_CLASS_WITHOUT_BOX_REFUSAL
      } else {
        ""
      }
      ForwardLegacyReturnShape.Refused("${expanded.legacyDescription()}$clause", refused?.refusal)
    }
  }

  // ADR-119 amendment: ADR-105's rewrite first, so a `List<Shape>` of an eligible sealed base
  // carries `ObjectHandle(viaDiscriminator)` elements the admission below accepts, exactly as the
  // plan routes classify it; then the nullable wrapper comes off, carried as `nullable`.
  val rewritten: BridgeType = classify(type).sealedAsHandle()
  val collection: BridgeType.Collection? =
    (if (rewritten is BridgeType.Nullable) rewritten.type else rewritten) as? BridgeType.Collection
  return if (collection != null && collection.isBridgeableComponent()) {
    ForwardLegacyReturnShape.Marshalled(collection, nullable = expanded.isMarkedNullable)
  } else {
    ForwardLegacyReturnShape.Refused(
      expanded.legacyDescription(),
      rewritten.valueClassWithoutStruct(),
    )
  }
}

/**
 * ADR-238: the type a `suspend` member's `Task` awaits, alias-expanded: a non-null
 * `kotlin.Result<T>` result awaits its `T` (the call appends [suspendResultUnwrap], so a failure
 * faults the `Task` with the ADR-032 mapped exception); every other result awaits itself.
 */
internal fun KSFunctionDeclaration.suspendAwaitedType(): KSType? {
  val returned: KSType = returnType?.resolve()?.expandAliases() ?: return null
  return returned.suspendResultPayload() ?: returned
}

/** ADR-238: `.getOrThrow()` when [suspendAwaitedType] unwrapped a `Result`, empty otherwise. */
internal fun KSFunctionDeclaration.suspendResultUnwrap(): String {
  val returned: KSType? = returnType?.resolve()?.expandAliases()
  return if (returned?.suspendResultPayload() != null) ".getOrThrow()" else ""
}

private fun KSType.suspendResultPayload(): KSType? {
  if (declaration.qualifiedName?.asString() != "kotlin.Result" || isMarkedNullable) return null
  return arguments.singleOrNull()?.type?.resolve()?.expandAliases()
}

/**
 * A legacy-route member's refused return as the author spelled it, or null when it binds.
 *
 * ADR-123 widens this from `suspend`-only to every legacy async route, so a `Flow`-returning
 * method whose element cannot cross is filtered by the same single call both halves already make
 * for a suspend member.
 */
internal fun ForwardBridgeTypeClassifier.legacyRefusedReturn(func: KSFunctionDeclaration): String? =
  legacyRefusedReturnShape(func)?.first

/**
 * [legacyRefusedReturn] with the dependency refusal behind it, when there is one, for the
 * diagnostic walk's `admit(...)` wording.
 */
internal fun ForwardBridgeTypeClassifier.legacyRefusedReturnShape(
  func: KSFunctionDeclaration,
): Pair<String, BridgeType.Unsupported?>? {
  val returnType: KSType? = func.returnType?.resolve()
  if (!func.modifiers.contains(Modifier.SUSPEND)) return legacyRefusedFlowElementShape(returnType)
  val awaited: KSType? = func.suspendAwaitedType()
  val shape: ForwardLegacyReturnShape = legacyReturnShape(awaited)
  return if (shape is ForwardLegacyReturnShape.Refused) {
    shape.description to namedRefusal(shape.refusal, awaited)
  } else null
}

/**
 * ADR-123: the element-side twin of [ForwardLegacyReturnShape], for the `Flow`/`StateFlow` element
 * position on a property and a method return.
 *
 * Both halves spelled that element with `qualifiedElementCsType`, which runs a Kotlin builtin
 * through the *user-type* namespace mapping and never reads its type arguments, so
 * `StateFlow<Set<NodeId>>` rendered `KotlinStateFlow<global::Demo.Kotlin.Collections.Set>`: a
 * namespace nothing declares (issue #127). The runtime half was broken independently, since
 * `NugetMarshal.FromHandle<T>` has no collection branch and the Kotlin emission boxed the value
 * unprojected. Three outcomes, the same three ADR-114 and ADR-119 use one position over.
 */
internal sealed interface ForwardLegacyFlowElementShape {

  /** An element with no type arguments: the shipped spelling, byte for byte. */
  data object Plain : ForwardLegacyFlowElementShape

  /** A collection the ordinary route's wire container and helpers already cover. */
  data class Marshalled(
    val type: BridgeType.Collection,
    // A nullable collection element (`Flow<List<T>?>`) crosses as a null handle for null, the
    // encoding a nullable `ByteArray` element already uses.
    val nullable: Boolean = false,
  ) : ForwardLegacyFlowElementShape

  /**
   * ROADMAP Phase 4 (ADR-151 amendment): a bare `ByteArray` element, the return shape's twin.
   *
   * This one did not merely lie, it HARD-CRASHED the processor: `qualifiedElementCsType` runs a
   * Kotlin builtin through the *user-type* namespace mapping, and ADR-123's guard there turns that
   * into an `IllegalStateException` that takes `packNuget` down with it. The wire needed nothing:
   * `FlowExports` already boxes each emission with `NugetHandles.retain(value as Any)`, which for
   * a `ByteArray` is exactly the handle `ReadBytes` consumes. It rides ADR-123's per-member `read:`
   * seam, the same one a collection element uses.
   */
  data class Bytes(val nullable: Boolean) : ForwardLegacyFlowElementShape

  /**
   * ADR-201 amendment: a bare `Throwable` element on a per-member route (a property, a
   * `Flow`/`StateFlow` method, an acquired `Flow`): each item and `.Value` read is boxed as its
   * ADR-107 envelope and read with `NugetErrorNative.BuildException`. A route that reads through
   * the runtime's shared `StateFlow` pair refuses it instead ([THROWABLE_RUNTIME_PAIR_REFUSAL]).
   */
  data class Envelope(val nullable: Boolean) : ForwardLegacyFlowElementShape

  /**
   * ADR-240: a bare `Instant`, `Duration` or `Uuid` element, or a value class with no ADR-171 box
   * pair, each emission boxed on the suspend result's wire ([ForwardLegacyReturnShape.Wire]) and
   * read through the per-member `read:` seam. [declared] keeps the element's nullability.
   */
  data class Wire(val declared: BridgeType) : ForwardLegacyFlowElementShape

  /** Any other generic element, named so the skip diagnostic can quote it. */
  data class Refused(
    val description: String,
    // ROADMAP Phase 4 line 23: the out-of-scope dependency type behind the refusal, if any.
    val refusal: BridgeType.Unsupported? = null,
  ) : ForwardLegacyFlowElementShape
}

/**
 * Classifies one `Flow`/`StateFlow` element. Only a *generic* element is classified at all, so
 * every scalar, string, enum, object and sealed element renders exactly as it does today,
 * including ADR-067's nullable scalar element (`StateFlow<String?>`, no type arguments of its own).
 *
 * The admission is the ordinary route's own return-position rule (`isBridgeableComponent`), so an
 * element type crosses here exactly when it crosses on the property route. A nullable collection
 * element is [ForwardLegacyFlowElementShape.Marshalled] with `nullable`: null crosses as a null
 * handle, as a nullable `ByteArray` element does.
 */
internal fun ForwardBridgeTypeClassifier.legacyFlowElementShape(
  type: KSType?,
): ForwardLegacyFlowElementShape {
  val expanded: KSType = type?.expandAliases() ?: return ForwardLegacyFlowElementShape.Plain

  // ROADMAP Phase 4 / ADR-151: a bare `ByteArray` element has no type arguments, so it reached the
  // `Plain` early return and both halves spelled it with `qualifiedElementCsType` -- the user-type
  // speller, which for a Kotlin builtin HARD-CRASHES the processor and therefore `packNuget`
  // ("Kotlin builtin kotlin.ByteArray reached the user-type C# speller", ADR-123). Decided here,
  // ahead of that fall-through.
  val classified: BridgeType = classify(expanded).let {
    if (it is BridgeType.Nullable) it.type else it
  }
  if (classified == BridgeType.ByteArray) {
    return ForwardLegacyFlowElementShape.Bytes(expanded.isMarkedNullable)
  }
  // ADR-201: the same crash for a bare `Throwable` element. The amendment binds it on the
  // per-member routes as its ADR-107 envelope; the runtime-pair routes refuse it (see
  // [legacyRefusedFlowElementShape] and the awaited `StateFlow` arm of [legacyReturnShape]).
  if (classified is BridgeType.Throwable) {
    return ForwardLegacyFlowElementShape.Envelope(expanded.isMarkedNullable)
  }

  // ADR-240: a bare narrow element reached the `Plain` fall-through, which crashed the speller.
  if (classified == BridgeType.Instant || classified == BridgeType.Duration ||
    classified == BridgeType.Uuid
  ) {
    return ForwardLegacyFlowElementShape.Wire(classify(expanded))
  }

  // ROADMAP Phase 4 line 23: an element the classifier refused (an out-of-scope dependency type
  // above all) used to be `Plain`, spelled by `qualifiedElementCsType` as a type nothing declares.
  if (classified is BridgeType.Unsupported) {
    return ForwardLegacyFlowElementShape.Refused(
      expanded.legacyDescription(),
      legacyDependencyRefusal(classified),
    )
  }
  // ADR-245 slice 5: nor a Flow element, on the same erased wire; Plain spelled
  // `global::Interop.IFeedable` (CS0234).
  if (classified is BridgeType.BoundInterface) {
    if (!classified.isErasable()) {
      return ForwardLegacyFlowElementShape.Refused(
        expanded.legacyDescription(),
        classified.positionRefusal(expanded.legacyDescription()),
      )
    }
    recordSlotBoxed(classified)
    return ForwardLegacyFlowElementShape.Wire(classify(expanded))
  }
  // ADR-245: nor a Flow element in a value class; Plain spelled `global::Interop.IFeedable`
  // (CS0234).
  classified.valueClassBoundRefusal(expanded)?.let { refusal ->
    return ForwardLegacyFlowElementShape.Refused(expanded.legacyDescription(), refusal)
  }

  // A sealed element with no discriminator (an ineligible sealed interface ADR-204 cannot admit,
  // an out-of-scope sealed class) has nothing to materialise through: the erased read would find
  // no `Factories` entry, and the bare name used to be spelled as a type nothing declares. Refused
  // by name, as at every other position.
  val isSealedHelper: Boolean = classified is BridgeType.SpecializedProtocol &&
      classified.name.startsWith(SEALED_HELPER_PREFIX)
  val hasNoDiscriminator: Boolean = classified is BridgeType.SpecializedProtocol &&
      classified.sealedHandle == null &&
      classified.sealedRefusal == null
  if (isSealedHelper && hasNoDiscriminator) {
    return ForwardLegacyFlowElementShape.Refused(expanded.legacyDescription())
  }

  // ADR-199: a closed generic sealed element reads through its `Factories` entry, spelled by
  // [legacyGenericElement]; a use site C# cannot spell is refused by name.
  if (expanded.isGenericSealedReference()) {
    return if (legacyGenericElement(expanded, nullable = false) != null) {
      ForwardLegacyFlowElementShape.Plain
    } else {
      ForwardLegacyFlowElementShape.Refused(expanded.legacyDescription())
    }
  }

  // A bare value-class element is read back through `NugetMarshal.Factories`, whose entry is the
  // ADR-171 `NugetUnbox`. A value class that has a record struct but no box/unbox pair (a nullable
  // underlying such as `String?`) has no entry, so its `.Value` and every emission would throw at
  // the first read. Refused by name, on the one rule the planner builds the pair from; the sealed
  // rewrite is the planner's own (`valueClassBoxingEntries`).
  val valueClass: BridgeType.ValueClass? =
    classified.sealedAsHandle() as? BridgeType.ValueClass
  // ADR-240: a value class with no box pair crosses on its innermost underlying's wire. ADR-245
  // decision 7: so does a `kotlin-winrt` enum, whose C# spelling no `Plain` element can name.
  if (valueClass != null && expanded.arguments.isEmpty() &&
    (valueClass.isWinRTValue || !valueClass.hasErasedCrossing() && valueClass.isLegacyWireResult())
  ) {
    return ForwardLegacyFlowElementShape.Wire(classify(expanded))
  }
  if (valueClass != null && expanded.arguments.isEmpty() && !valueClass.hasErasedCrossing()) {
    return ForwardLegacyFlowElementShape.Refused(
      "${expanded.legacyDescription()}$VALUE_CLASS_WITHOUT_BOX_REFUSAL",
    )
  }

  if (expanded.arguments.isEmpty()) return ForwardLegacyFlowElementShape.Plain
  // ADR-228: a generic value class element reads through its box pair like a non-generic one.
  if (valueClass != null && valueClass.isDeclaredGeneric() && valueClass.hasErasedCrossing()) {
    return ForwardLegacyFlowElementShape.Plain
  }

  // ADR-208: a closed instantiation of an exported generic class reads through its `Factories`
  // entry as the generic sealed element above does, spelled by [legacyGenericElement].
  if (classified is BridgeType.ObjectHandle) return ForwardLegacyFlowElementShape.Plain
  // ADR-224: and so does a generic interface, through its token probe first.
  if (classified is BridgeType.Interface) return ForwardLegacyFlowElementShape.Plain

  // ADR-119 amendment: the suspend return's ADR-105 rewrite, so `Flow<List<Shape>>` of an eligible
  // sealed base admits its `ObjectHandle(viaDiscriminator)` elements. A nullable collection element
  // comes off its `Nullable` wrapper and crosses as a null handle for null.
  val rewritten: BridgeType = classify(type).sealedAsHandle()
  val collection: BridgeType.Collection? =
    (if (rewritten is BridgeType.Nullable) rewritten.type else rewritten) as? BridgeType.Collection
  return if (collection != null && collection.isBridgeableComponent()) {
    ForwardLegacyFlowElementShape.Marshalled(collection, nullable = expanded.isMarkedNullable)
  } else {
    ForwardLegacyFlowElementShape.Refused(
      expanded.legacyDescription(),
      rewritten.valueClassWithoutStruct(),
    )
  }
}

/**
 * The clause appended to a refused value-class `Flow`/`StateFlow` element or awaited result that
 * HAS a C# record struct but no ADR-171 box/unbox pair, so the skip says what is actually missing.
 */
internal const val VALUE_CLASS_WITHOUT_BOX_REFUSAL: String =
  " (a value class is a Flow or StateFlow element, or an awaited result, only over a String, a " +
    "primitive, a Char, an enum, an exported class or sealed type, or a nullable String, " +
    "primitive or Char: those are the underlyings it has a boxed form for)"

/**
 * ADR-123: the element of a `Flow`/`StateFlow` type, or null when [type] is neither. The one place
 * the element is peeled off, so the two halves cannot disagree about which argument it is.
 */
internal fun legacyFlowElement(type: KSType?): KSType? {
  val expanded: KSType = type?.expandAliases() ?: return null
  val qualified: String? = expanded.declaration.qualifiedName?.asString()
  if (qualified !in FLOW_TYPES && qualified !in STATE_FLOW_TYPES) return null
  return expanded.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
}

/** The refused element of a `Flow`/`StateFlow` member, or null when it binds (or is not one). */
internal fun ForwardBridgeTypeClassifier.legacyRefusedFlowElement(type: KSType?): String? =
  legacyRefusedFlowElementShape(type)?.first

/**
 * [legacyRefusedFlowElement] with the out-of-scope dependency type behind the refusal, when there
 * is one, so a Flow method or property can name ADR-154's `admit(...)` remedy (ROADMAP Phase 4
 * line 23).
 */
internal fun ForwardBridgeTypeClassifier.legacyRefusedFlowElementShape(
  type: KSType?,
): Pair<String, BridgeType.Unsupported?>? {
  val element: KSType = legacyFlowElement(type) ?: return null
  val shape: ForwardLegacyFlowElementShape = legacyFlowElementShape(element)
  // ADR-201 amendment: a held or settable `MutableStateFlow` reads (and writes) through the
  // runtime's shared `StateFlow` pair and the ADR-071 write seam, neither of which has an envelope
  // arm, so a Throwable element is refused there; a read-only `StateFlow` binds per member.
  val mutable: Boolean =
    type?.expandAliases()?.declaration?.qualifiedName?.asString() in MUTABLE_STATE_FLOW_TYPES
  if (shape is ForwardLegacyFlowElementShape.Envelope && mutable) {
    val described: String = requireNotNull(type).expandAliases().legacyDescription()
    return "$described$THROWABLE_RUNTIME_PAIR_REFUSAL" to null
  }
  return if (shape is ForwardLegacyFlowElementShape.Refused) {
    shape.description to namedRefusal(shape.refusal, element)
  } else null
}

/** ADR-240: the wire element of a `Flow` member, or null for every other element. */
internal fun ForwardBridgeTypeClassifier.legacyFlowElementWire(
  type: KSType?,
): ForwardLegacyFlowElementShape.Wire? {
  val element: KSType = legacyFlowElement(type) ?: return null
  return legacyFlowElementShape(element) as? ForwardLegacyFlowElementShape.Wire
}

/** ADR-240: the Kotlin box of one emitted [value] of a wire element. */
internal fun ForwardLegacyFlowElementShape.Wire.legacyWireBox(value: String): String =
  ForwardLegacyReturnShape.Wire(declared).legacyWireBox(value)

/** ADR-240: the C# type of a wire element. */
internal fun ForwardLegacyFlowElementShape.Wire.declaredCsharpType(): String =
  declared.forwardPublicCsharpType()

/** ADR-240: the planned innermost type of a wire element. */
internal val ForwardLegacyFlowElementShape.Wire.planned: BridgeType
  get() = ForwardLegacyReturnShape.Wire(declared).planned

/** ADR-240: the `read:` argument a flow holder reads a wire element through. */
internal fun ForwardLegacyFlowElementShape.Wire.legacyWireReadArgument(): String =
  "read: static h => ${ForwardLegacyReturnShape.Wire(declared).legacyWireRead("h")}"

/**
 * ADR-201 amendment: the clause appended to a refused `StateFlow<Throwable>`'s description: the
 * element reads through the runtime's shared `nuget_stateflow_value`/`nuget_stateflow_collect` (or
 * the ADR-071 write seam), which box the value itself with no envelope arm, and the frozen runtime
 * ABI gets no new export for it.
 */
internal const val THROWABLE_RUNTIME_PAIR_REFUSAL: String =
  " (a Throwable element of an awaited StateFlow or a MutableStateFlow reads through the " +
    "runtime's shared StateFlow exports, which have no envelope seam; expose a read-only " +
    "StateFlow property or method instead)"

/** ADR-201 amendment: whether a `Flow`/`StateFlow` member's element is a bare `Throwable`. */
internal fun ForwardBridgeTypeClassifier.legacyFlowElementEnvelope(type: KSType?): Boolean {
  val element: KSType = legacyFlowElement(type) ?: return false
  return legacyFlowElementShape(element) is ForwardLegacyFlowElementShape.Envelope
}

/** The marshalled collection a `Flow`/`StateFlow` member's element is, or null for every other. */
internal fun ForwardBridgeTypeClassifier.legacyFlowElementCollection(
  type: KSType?,
): BridgeType.Collection? {
  val element: KSType = legacyFlowElement(type) ?: return null
  return (legacyFlowElementShape(element) as? ForwardLegacyFlowElementShape.Marshalled)?.type
}

/**
 * ADR-119: the C# expression reading a suspend member's awaited collection handle back into its
 * public type. `NugetMarshal.ReadList`/`ReadSet`/`ReadMap` are the same `nuget_list_*` /
 * `nuget_set_*` / `nuget_map_*` helpers the property route reads through, behind a `finally` that
 * disposes the handle, so the two routes agree at runtime as well as in the signature.
 */
internal fun legacyCollectionRead(handle: String, type: BridgeType.Collection): String =
  componentCollectionRead(handle, type, csharpType = { it.forwardPublicCsharpType() })

/** ADR-119 amendment: the `Task<...>` argument a collection return is DECLARED with. */
internal fun ForwardLegacyReturnShape.Marshalled.declaredCsharpType(): String =
  if (nullable) "${type.forwardPublicCsharpType()}?" else type.forwardPublicCsharpType()

/**
 * ...and its completion read, guarded on the wire pointer: `ReadList(IntPtr.Zero)` would call
 * `nuget_list_count(null)`, so a null result must short-circuit to `null` first.
 */
internal fun ForwardLegacyReturnShape.Marshalled.legacyMarshalledRead(handle: String): String =
  if (nullable) "$handle == IntPtr.Zero ? null : ${legacyCollectionRead(handle, type)}"
  else legacyCollectionRead(handle, type)

/**
 * ADR-131: the C# expression reading a suspend member's awaited **sealed base** handle back into
 * its public type. The Kotlin half pins a `StableRef` on the concrete arm the body produced, so
 * the generated `internal static Base FromHandle(IntPtr)` discriminator (ADR-009, the same one
 * the ordinary plan route reads a sealed return through) resolves the arm and takes ownership of
 * that handle. `new Base(resultPtr)`, the shipped spelling, is CS0144 against an abstract class.
 *
 * [csharpType] is passed in already spelled by the caller's own `nestedCsName()`, the one the
 * route spells `Task<...>` with, so the declared type and the read can never drift apart.
 *
 * A nullable base is guarded on the wire pointer first: the Kotlin half sends `null` as a null
 * result pointer, and `FromHandle` would otherwise discriminate on `IntPtr.Zero`.
 */
internal fun legacyDiscriminatedRead(
  handle: String,
  csharpType: String,
  nullable: Boolean,
): String =
  if (nullable) "$handle == IntPtr.Zero ? null : $csharpType.FromHandle($handle)"
  else "$csharpType.FromHandle($handle)"

/**
 * ADR-040: the C# type a suspend member's **interface** return is DECLARED with -- the projected
 * interface, fully qualified and owner-chained by the classifier, never the backing wrapper.
 */
internal fun ForwardLegacyReturnShape.Interface.declaredCsharpType(): String =
  if (nullable) "${type.csharpType}?" else type.csharpType

/**
 * ...and the expression the completion READS the awaited handle back with: ADR-136's resolve-then-
 * wrap, the same expression the synchronous plan return uses, against the completion's own handle
 * local. A handle over a C#-implemented pet resolves to the caller's original object; anything else
 * falls back to the ADR-040 backing wrapper, which is the only type that has a handle constructor
 * (`new IKeeper(ptr)` is CS0144). Both spellings convert implicitly to the declared interface, so
 * they coexist in one statement.
 *
 * A nullable return is guarded on the wire pointer first, for the shipped nullable-object arm's
 * reason: `new Wrapper(IntPtr.Zero)` would hand out a live wrapper over a null handle.
 */
internal fun ForwardLegacyReturnShape.Interface.legacyInterfaceRead(handle: String): String {
  val read: String = interfaceReturnExpression(type.csharpType, type.backingType, handle)
  return if (nullable) "$handle == IntPtr.Zero ? null : $read" else read
}

/**
 * ADR-123: the same read as a named `Func<IntPtr, T>` argument, for the flow routes.
 * `KotlinFlowEnumerator<T>` and `KotlinStateFlow<T>` are shared by every member in the generated
 * file, so a collection element cannot specialise them; it hands them this per-member delegate
 * instead of the default `NugetMarshal.FromHandle<T>`. `h` never collides:
 * `componentCollectionRead` names its own lambdas from nesting level 1 (`h1`) down.
 *
 * The trailing `release:` is the abandoned half (LeakTests row 16l): an element the enumerator
 * read but could not hand out is a collection nobody can reach, so the wrappers inside it are
 * released through `NugetMarshal.ReleaseAbandoned`. Both slots are named and trail every other
 * constructor argument, so the one string fits every flow construction site.
 *
 * A [nullable] element is guarded on the item pointer first: the enumerator hands `IntPtr.Zero`
 * to the read for a null item, and `ReadList(IntPtr.Zero)` would call `nuget_list_count` on it.
 */
internal fun legacyFlowElementReadArgument(
  type: BridgeType.Collection,
  nullable: Boolean = false,
): String {
  val read: String = legacyCollectionRead("h", type)
  val guarded: String = if (nullable) "h == IntPtr.Zero ? null : $read" else read
  return "read: static h => $guarded, release: static v => NugetMarshal.ReleaseAbandoned(v)"
}

/** The C# type a collection `Flow` element is declared with, `?` when [nullable]. */
internal fun legacyFlowElementCollectionCsharpType(
  type: BridgeType.Collection,
  nullable: Boolean,
): String = if (nullable) "${type.forwardPublicCsharpType()}?" else type.forwardPublicCsharpType()

/**
 * ADR-040 at a `Flow`/`StateFlow` **element**: the projected interface the element is declared
 * with, or null for every other element (which keeps `qualifiedElementCsType`'s spelling).
 *
 * The classifier is the speller, not `qualifiedElementCsType`: it is the one place that carries
 * BOTH spellings an interface needs (the `I...` projection to declare and the backing wrapper to
 * construct), already `global::`-qualified and owner-chained, and already gated on the exported
 * set -- so an interface no C# declaration exists for falls through unchanged.
 */
internal fun ForwardBridgeTypeClassifier.legacyFlowElementInterface(
  type: KSType?,
): BridgeType.Interface? {
  val expanded: KSType = type?.expandAliases() ?: return null
  val classified: BridgeType = classify(expanded).let {
    if (it is BridgeType.Nullable) it.type else it
  }
  return classified as? BridgeType.Interface
}

/**
 * The element materialiser an interface element needs, in the same `read:` slot ADR-123 added for
 * a collection element. ADR-136: it reads with the same resolve-then-wrap expression as every
 * other interface read, so a stored C#-implemented element is emitted as the caller's own object.
 * Without it the stream is read through `NugetMarshal.FromHandle<T>`, which has no factory for an
 * interface and falls through to its `Activator.CreateInstance` branch: the wrong spelling
 * COMPILES and dies at the first emission.
 */
internal fun legacyInterfaceElementReadArgument(
  type: BridgeType.Interface,
  nullable: Boolean,
): String {
  val read: String = interfaceReturnExpression(type.csharpType, type.backingType, "h")
  return if (nullable) {
    "read: static h => h == IntPtr.Zero ? null : $read"
  } else {
    "read: static h => $read"
  }
}

/**
 * The same admission the ordinary synchronous route applies to a collection *input*: every
 * component has to be one the C# write side can box (`isWrappableComponent`), with ADR-083's
 * non-null map key rule. Deliberately re-stated rather than reaching into the planner, which
 * builds a whole `ForwardCallablePlan` these routes never carry.
 */
private fun BridgeType.Collection.isLegacyMarshallableInput(): Boolean = when {
  !isBridgeableComponent() -> false

  kind == CollectionKind.MAP || kind == CollectionKind.MUTABLE_MAP ->
    key?.let { it !is BridgeType.Nullable && it.isWrappableComponent() } == true &&
        value?.isWrappableComponent() == true

  else -> element?.isWrappableComponent() == true
}

/**
 * `Pair<String, Int>`, `Map<String?, Int>`, `List<String>?`: the declared type with every alias
 * expanded and every `?` it carries, head and type arguments, so a skip diagnostic names the shape
 * being refused. ADR-122: the `?` matters for a non-generic refusal too, since a nullable object is
 * refused *for* its nullability.
 */
private fun KSType.legacyDescription(): String = kotlinSpelling()

/**
 * ADR-245: the refusal for a value class over a bound type (`Reel` over a runtime class, `FeedBox`
 * over a bound C# interface) at a legacy position, which has no box pair to cross it; null for any
 * other type. Named by the wire it holds: a COM value as `WINRT_UNSUPPORTED_SHAPE`, a GCHandle one
 * as its bound position.
 */
private fun BridgeType.valueClassBoundRefusal(expanded: KSType): BridgeType.Unsupported? =
  if (unwrapNullable() is BridgeType.ValueClass) erasedBoundRefusal(expanded.legacyDescription())
  else null

/**
 * The generator names one legacy-route member derives from its parameters, minted once per member
 * by `freshName` so a user parameter spelled like one of them keeps its name and the generator's
 * moves instead (the plan route's `ForwardPublicParameter.hasValueSlot` rule, on a route that has
 * no plan to carry it). Every builder of either half takes its names from here, never rebuilds
 * them: a rebuilt `"${name}HasValue"` would resolve to the user's own `limitHasValue` after a
 * rename and compile clean.
 *
 * Each half builds its own instance from its own spelling of the parameter names (Kotlin from the
 * declaration, C# from `csharpParameterName`), because each declares these names in its own
 * signature. The ABI is positional and ADR-055 compares wire types, so the two can never disagree
 * on the wire.
 *
 * Only a name a parameter actually uses is minted.
 */
internal class ForwardLegacyNames(
  parameters: List<String>,
  /** The member's effective shapes (ADR-164 widening applied), read by the dispatch below. */
  val shapes: List<ForwardLegacyParameterShape>,
  // Which half this instance names: the two spell their callback slots differently (`onNextPtr`
  // in the Kotlin export, `onNext` in the `DllImport` and the collect lambda) and each has locals
  // the other lacks.
  csharp: Boolean = false,
) {
  private val taken: MutableSet<String> = parameters.toMutableSet()

  /**
   * ADR-215: the type variables a Flow export's trampoline re-declares for a multi-bound owner
   * `T` (`Pride<T> where T : Furry, T : Tricky`), whose boxed arguments are cast to that variable.
   * Empty everywhere else.
   */
  var trampolineVariables: Set<String> = emptySet()

  /**
   * ADR-231: a `suspend` member returning a flow. Its plain callbacks' keys go back to C# with the
   * flow on success (the returned `KotlinFlow` releases them when it is disposed), so Kotlin
   * releases them only on a fault or a cancellation.
   */
  var handsCallbacksBack: Boolean = false

  private fun mint(base: String): String = freshName(base, taken).also { taken += it }

  /**
   * Issue #299: per parameter, the BOOLEAN slot a fanned-out
   * [ForwardLegacyParameterShape.NullableScalar] adds before its value slot, or null.
   * `${name}HasValue` unless taken, the same spelling the plan route gives the same wire.
   */
  val hasValueSlots: List<String?> = parameters.mapIndexed { index, name ->
    val shape: ForwardLegacyParameterShape = shapes[index]
    val fansOut: Boolean = (shape is ForwardLegacyParameterShape.NullableScalar && shape.fansOut) ||
      (shape is ForwardLegacyParameterShape.Wire && shape.fansOut)
    if (fansOut) mint("${name}HasValue") else null
  }

  /**
   * ADR-164 rule 2: per parameter, the leading BOOLEAN slot an `Optional<T?>` parameter adds before
   * its own nullable wire (`${name}IsSet` unless taken), or null.
   */
  val isSetSlots: List<String?> = parameters.mapIndexed { index, name ->
    val shape: ForwardLegacyParameterShape = shapes[index]
    val scalarOptional: Boolean =
      shape is ForwardLegacyParameterShape.NullableScalar && shape.optional
    val handleOptional: Boolean = shape is ForwardLegacyParameterShape.Handle && shape.optional
    val collectionOptional: Boolean =
      shape is ForwardLegacyParameterShape.Marshalled && shape.optional
    val optional: Boolean = scalarOptional || handleOptional || collectionOptional
    if (optional) mint("${name}IsSet") else null
  }

  /**
   * ADR-210: per parameter, the slots a suspend lambda fans out to, or null. Both halves mint the
   * same stems in the same order, so the positional ABI agrees.
   */
  val asyncSlots: List<ForwardAsyncSlots?> = mintAsyncSlots(
    parameters.mapIndexed { index, name ->
      name to (shapes[index] as? ForwardLegacyParameterShape.Async)?.type?.legacyAsyncKind()
    },
  ) { base -> mint(base) }

  /**
   * Kotlin only: the ADR-164 presence-mask local (`mask` unless taken), or null when no parameter
   * is defaulted. Bound in the prelude, before the coroutine launches, and read by `when (mask)`.
   */
  val mask: String? =
    if (!csharp && shapes.any { shape -> shape.isLegacyDefaulted }) mint("mask") else null

  /**
   * Per parameter, the Kotlin local a lowered shape is bound to (`${name}Arg` unless taken), or
   * null. Named apart from the parameter so the export still names its ABI slot after the
   * declaration.
   */
  val loweredLocals: List<String?> = parameters.mapIndexed { index, name ->
    if (!csharp && shapes[index].isLegacyLowered()) mint("${name.asCSymbol()}Arg") else null
  }

  /**
   * C# only: per parameter, the wire-handle local a marshalled collection is built into
   * (`${name}Handle` unless taken), or null.
   */
  val handleLocals: List<String?> = parameters.mapIndexed { index, name ->
    // ADR-232: an interface is wrapped the same way, into a handle that may be minted.
    val boxed: Boolean = shapes[index] is ForwardLegacyParameterShape.Boxed ||
      shapes[index] is ForwardLegacyParameterShape.Interface ||
      (shapes[index] as? ForwardLegacyParameterShape.Handle)?.value == true
    // ADR-240: a bytes, collection or interface wire is minted into a local as well.
    val minted: Boolean = (shapes[index] as? ForwardLegacyParameterShape.Wire)?.mintsHandle == true
    val marshalled: Boolean = csharp &&
      (shapes[index] is ForwardLegacyParameterShape.Marshalled || boxed || minted)
    if (marshalled) mint(if (boxed) "${name}Box" else "${name}Handle") else null
  }

  /**
   * C# only, ADR-214: per parameter, the `out bool` local `NugetMarshal.Wrap<T>` reports a minted
   * box in (`${name}Owned` unless taken), or null.
   */
  val ownedLocals: List<String?> = parameters.mapIndexed { index, name ->
    val wire = shapes[index] as? ForwardLegacyParameterShape.Wire
    val bridged: Boolean = wire?.bridgesInterface == true
    val wrapped: Boolean = shapes[index] is ForwardLegacyParameterShape.Boxed ||
      shapes[index] is ForwardLegacyParameterShape.Interface || bridged ||
      (shapes[index] as? ForwardLegacyParameterShape.Handle)?.value == true
    if (csharp && wrapped) mint("${name}Owned") else null
  }

  /** The member routes' class-scope slot. */
  val scopeHandle: String = mint("scopeHandle")

  /**
   * The Flow routes' three callback slots: `onNextPtr` / ... in the Kotlin export, `onNext` / ...
   * in the `DllImport` and as the C# collect lambda's parameters. A lambda parameter spelled like a
   * user parameter would shadow it, and the user's argument would silently become the callback.
   */
  val onNext: String = mint(if (csharp) "onNext" else "onNextPtr")
  val onComplete: String = mint(if (csharp) "onComplete" else "onCompletePtr")
  val onError: String = mint(if (csharp) "onError" else "onErrorPtr")

  /** The suspend routes' completion-callback slot: `callbackPtr` in Kotlin, `callback` in C#. */
  val callback: String = mint(if (csharp) "callback" else "callbackPtr")

  /**
   * The suspend and Flow routes' trailing callback-context slot (and C# collect-lambda parameter).
   */
  val userData: String = mint("userData")

  /** Kotlin only: the export body's receiver and scope locals. */
  val obj: String = if (csharp) "obj" else mint("obj")
  val scope: String = if (csharp) "scope" else mint("scope")

  /**
   * Kotlin only: the Flow body's `collectForCSharp { emit -> ... }` lambda parameter, which the
   * member call sits inside: spelled like a user parameter it would shadow the argument.
   */
  val emit: String = if (csharp) "emit" else mint("emit")

  /** Kotlin only: the throw a guarded prelude caught (`appendGuardedLaunch`), rethrown launched. */
  val preludeFailure: String = if (csharp) "preludeFailure" else mint("preludeFailure")
}

/**
 * ADR-114 alternative 1: the eager Kotlin copy. Emitted *before* `scope.launch`, so the wire
 * container has been copied out by the time the export returns and the C# side's `finally`-dispose
 * can never be a use-after-free. Reuses the ordinary route's lowering verbatim.
 */
internal fun legacyLoweringStatement(
  parameter: String,
  local: String,
  type: BridgeType.Collection,
  nullable: Boolean = false,
): String = "val $local = ${loweredCollectionExpression(parameter, type, nullable)}"

/**
 * ADR-122: the eager dereference of a borrowed handle parameter, the same expression the ordinary
 * plan route emits. Emitted in the same prelude as [legacyLoweringStatement] and for a related
 * reason read the other way round: the coroutine captures a strong Kotlin reference, so a C#
 * consumer disposing its wrapper mid-flow cannot invalidate what the coroutine is still reading.
 * Inlined at the call site it would instead be evaluated inside `scope.launch`, after the export
 * has returned, which is exactly the lifetime hazard ADR-114 designed out.
 */
internal fun legacyHandleStatement(
  parameter: String,
  local: String,
  type: BridgeType.ObjectHandle,
  nullable: Boolean = false,
): String {
  // ADR-208: a generic class reads at its applied type (`pkg.Box<kotlin.String>`).
  val read: String = type.kotlinReadType ?: type.qualifiedName
  return if (nullable) {
    "val $local = $parameter?.asStableRef<$read>()?.get()"
  } else {
    "val $local = $parameter.asStableRef<$read>().get()"
  }
}

/**
 * Whether this lowered parameter's `COpaquePointer` slot is nullable: a nullable handle (issue
 * #365) or a nullable collection (ADR-114 amendment).
 */
internal val ForwardLegacyParameterShape.isLegacyNullableSlot: Boolean
  get() = (this is ForwardLegacyParameterShape.Handle && nullable) ||
    (this is ForwardLegacyParameterShape.Marshalled && nullable) ||
    this is ForwardLegacyParameterShape.Boxed ||
    (this is ForwardLegacyParameterShape.Interface && nullable)

/**
 * Whether the Kotlin export binds this parameter to an eagerly-evaluated local rather than calling
 * the member with the ABI slot directly. True for both lowered shapes, so the export builders name
 * one rule instead of testing two variants in five places.
 */
internal fun ForwardLegacyParameterShape.isLegacyLowered(): Boolean = when (this) {
  is ForwardLegacyParameterShape.Marshalled, is ForwardLegacyParameterShape.Handle,
  is ForwardLegacyParameterShape.Async,
  is ForwardLegacyParameterShape.Wire,
  is ForwardLegacyParameterShape.Boxed,
  is ForwardLegacyParameterShape.Interface -> true
  ForwardLegacyParameterShape.Plain,
  is ForwardLegacyParameterShape.Enum,
  is ForwardLegacyParameterShape.NullableScalar,
  is ForwardLegacyParameterShape.ManagedException,
  is ForwardLegacyParameterShape.Refused -> false
}

/**
 * The Kotlin expression the member is called with for parameter [index], spelled [parameter]: a
 * lowered shape reads its eagerly-built local, a fanned-out nullable scalar is rebuilt from its
 * has-value pair (the plan route's `ForwardKotlinPlanEmitter` text), everything else is the
 * parameter itself.
 */
internal fun ForwardLegacyNames.legacyArgument(index: Int, parameter: String): String {
  val shape: ForwardLegacyParameterShape = shapes[index]
  // ADR-231: a plain callback is one self-contained lambda over its two slots, built at the call so
  // the member's own parameter type types it; it mints and owns nothing.
  val asyncType: BridgeType? = (shape as? ForwardLegacyParameterShape.Async)?.type
  val callback: BridgeType.Callback? = asyncType as? BridgeType.Callback
  if (callback != null) {
    val slots: ForwardAsyncSlots = requireNotNull(asyncSlots[index])
    return loweredCallbackExpression(parameter.trim('`'), callback, slots.begin, slots.key)
  }
  loweredLocals[index]?.let { local ->
    // ADR-214: ADR-015's checked bound cast, evaluated inside the launch so it faults the Task.
    if (shape is ForwardLegacyParameterShape.Boxed) {
      val variable: String? = shape.type.kotlinName
        .takeIf { name -> shape.type.trampolined || name in trampolineVariables }
      return legacyBoxedCast(local, shape, variable)
    }
    // ADR-240: the value class is re-wrapped at the call, inside the launch, so `init` faults the
    // `Task`.
    if (shape is ForwardLegacyParameterShape.Wire) return shape.view?.kotlinWrap(local) ?: local
    // ADR-164: a widened handle's local is `T?` off its nullable slot, but it is only passed in
    // the arms that set it, where the member declares `T`.
    val widened: Boolean = shape is ForwardLegacyParameterShape.Handle && shape.widened
    return if (widened) "$local!!" else local
  }
  if (shape is ForwardLegacyParameterShape.Enum) return legacyEnumValue(shape.type, parameter)
  // ADR-201 amendment: the sync route's lowering of the managed-exception text.
  if (shape is ForwardLegacyParameterShape.ManagedException) {
    return managedExceptionLowering(parameter, shape.nullable)
  }
  val scalar: ForwardLegacyParameterShape.NullableScalar =
    shape as? ForwardLegacyParameterShape.NullableScalar ?: return parameter
  val value: String = (scalar.type as? BridgeType.Enum)
    ?.let { enum -> legacyEnumValue(enum, parameter) } ?: parameter
  val hasValue: String? = hasValueSlots[index]
  return when {
    // ADR-164: a widened non-null parameter is only ever passed in the arms that set it, where
    // the member declares the non-null type: the raw value, not the `Int?` it was carried as.
    scalar.widened && hasValue != null -> value
    scalar.widened -> "$parameter!!"
    hasValue != null -> "if ($hasValue) $value else null"
    else -> parameter
  }
}

/**
 * ADR-214: the checked cast of a boxed `T` [local] to its bounds (ADR-015), the cast half of
 * [forwardBoundedRead]. Unconstrained, it is the local itself.
 */
internal fun legacyBoxedCast(
  local: String,
  shape: ForwardLegacyParameterShape.Boxed,
  // ADR-215: inside a trampoline (ADR-198), the type variable the checked value is finally cast
  // to: a trampolined `T`'s own, or a multi-bound owner `T` the trampoline re-declares.
  typeVariable: String? = null,
): String {
  val bounds: List<String> = shape.type.legacyBounds()
  val mark: String = if (shape.nullable) "?" else ""
  if (typeVariable != null) {
    val casts: String = bounds.joinToString("") { bound -> "bounded as $bound$mark; " }
    return "$local.let { bounded -> ${casts}bounded as $typeVariable$mark }"
  }
  return when (bounds.size) {
    // A non-null `T` (`T : Any`) asserts here, inside the launch, so a C# null faults the Task.
    0 -> if (shape.nullable) local else "$local!!"
    1 -> "($local as ${bounds.single()}$mark)"
    else -> {
      val casts: String = bounds.joinToString("") { bound -> "bounded as $bound$mark; " }
      "$local.let { bounded -> ${casts}bounded }"
    }
  }
}

/** ADR-214: the bounds a boxed `T` is checked against, in declaration order. */
internal fun BridgeType.TypeParameter.legacyBounds(): List<String> =
  listOfNotNull(boundQualifiedName) + additionalBounds

/** ADR-080's ordinal lowering, the plan route's text: `Hunger.entries[asked]`. */
private fun legacyEnumValue(type: BridgeType.Enum, parameter: String): String =
  "${type.qualifiedName}.entries[$parameter]"

/**
 * ADR-164: the Kotlin test for whether defaulted parameter [index] was set by the C# caller: the
 * `IsSet` slot of an `Optional`, the has-value slot of a widened value, or the widened `String?`
 * or handle pointer slot being non-null.
 */
private fun ForwardLegacyNames.legacyPresence(index: Int, parameter: String): String =
  isSetSlots[index] ?: hasValueSlots[index] ?: "$parameter != null"

/**
 * The member called with its arguments, as one Kotlin expression. With no defaulted parameter it
 * is the positional `target(a, b)` it always was. With some it is ADR-164's `when (mask)` of named
 * calls (the plan route's [forwardMaskArms]), parenthesized so a caller can hang `.collect`,
 * `.value` or `?.` off it; [mask] is bound by [legacyPrelude], before any coroutine launches.
 */
internal fun ForwardLegacyNames.legacyInvocation(
  target: String,
  parameters: List<String>,
  // The declared names of the arguments, for ADR-164's named calls: a slot may have moved off one.
  labels: List<String>,
  // ADR-238: the leading slots that are not arguments (an extension receiver the target reads).
  from: Int = 0,
): String {
  val arguments: List<ForwardDispatchArgument> = parameters.mapIndexedNotNull { index, parameter ->
    if (index < from) return@mapIndexedNotNull null
    ForwardDispatchArgument(
      label = labels[index - from],
      defaulted = shapes[index].isLegacyDefaulted,
      // The slot is declared through KotlinPoet, which backticks a keyword name; so is this.
      value = legacyArgument(index, parameter.kotlinIdentifier()),
    )
  }
  val mask: String = mask ?: return "$target(${arguments.joinToString(", ") { it.value }})"
  val arms: List<String> = forwardMaskArms(arguments) { call -> "$target($call)" }
  return buildString {
    appendLine("(when ($mask) {")
    arms.forEach { arm -> appendLine("  $arm") }
    appendLine("  else -> error(\"unreachable\")")
    append("})")
  }
}

/**
 * Every statement the export body runs before it calls (or launches the call of) the member: the
 * eager ADR-114/ADR-122 lowerings, then ADR-164's presence mask. Evaluated on the caller's thread,
 * so a coroutine only ever captures values.
 */
internal fun ForwardLegacyNames.legacyPrelude(
  parameters: List<String>,
  // Review of #632: a bound receiver's take (ADR-240), given the pointers it must release if it
  // throws. It runs after the suspend lambda lowerings and ahead of the parameters' bound takes.
  receiverTake: ((List<Pair<String, BridgeType>>) -> String)? = null,
): String = buildString {
  // ADR-210: the suspend lambda lowerings lead, because each builds the holder that takes
  // ownership of a C# key: no other lowering may be able to throw before Kotlin owns every key.
  // ADR-245 slice 5: the bound takes come next, for the same reason: each drops or adopts the
  // reference C# gave, which a throw from an earlier lowering would otherwise strand. A GCHandle
  // take cannot throw and nothing releases one that never ran, so those precede the COM takes, the
  // receiver's included.
  val ordered: List<Int> = parameters.indices.sortedBy { index ->
    when {
      asyncSlots[index] != null -> 0
      !shapes[index].takesBound() -> 3
      shapes[index].boundPlanned().readsLast() -> 2
      else -> 1
    }
  }
  // Review of #632: the takes run one statement at a time, so each releases, if it throws, the
  // pointers of the takes after it, which would otherwise never run.
  val bound: List<Int> = ordered.filter { index -> shapes[index].takesBound() }
  val received: List<Pair<String, BridgeType>> =
    bound.map { index -> parameters[index].kotlinIdentifier() to shapes[index].boundPlanned() }
  var receiverTaken: Boolean = receiverTake == null
  fun takeReceiver() {
    if (receiverTaken) return
    receiverTaken = true
    appendLine(requireNotNull(receiverTake)(received))
  }
  ordered.forEach { index ->
    val handle: Boolean = shapes[index].takesBound() && !shapes[index].boundPlanned().readsLast()
    if (asyncSlots[index] == null && !handle) takeReceiver()
    val parameter: String = parameters[index]
    val position: Int = bound.indexOf(index)
    val pending: List<Pair<String, BridgeType>> =
      if (position < 0) emptyList() else received.drop(position + 1)
    shapes[index]
      .legacyPrelude(
        parameter.kotlinIdentifier(), loweredLocals[index], asyncSlots[index], hasValueSlots[index],
        pending,
      )
      ?.let { line -> appendLine(line) }
  }
  takeReceiver()
  val mask: String = mask ?: return@buildString
  var bit = 0
  val terms: List<String> = parameters.mapIndexedNotNull { index, parameter ->
    if (!shapes[index].isLegacyDefaulted) return@mapIndexedNotNull null
    "(if (${legacyPresence(index, parameter.kotlinIdentifier())}) ${1 shl bit++} else 0)"
  }
  appendLine("val $mask = ${terms.joinToString(" or ")}")
}

/** Whether this parameter's prelude takes a bound argument C# gave ([legacyWireLowering]). */
internal fun ForwardLegacyParameterShape.takesBound(): Boolean =
  this is ForwardLegacyParameterShape.Wire && planned.unwrapNullable() is BridgeType.BoundInterface

/** The planned type of a parameter [takesBound] is true for. */
private fun ForwardLegacyParameterShape.boundPlanned(): BridgeType =
  (this as ForwardLegacyParameterShape.Wire).planned

/**
 * ADR-210 / ADR-231: the legacy route's [ForwardAsyncKind] for an asynchronous parameter's type. A
 * plain callback is [ForwardAsyncKind.CALLBACK] here only; the plan route keeps it off
 * [asyncKind], since an ordinary member's callback is call-scoped (ADR-160).
 */
internal fun BridgeType.legacyAsyncKind(): ForwardAsyncKind? =
  if (this is BridgeType.Callback) ForwardAsyncKind.CALLBACK else asyncKind()

/** ADR-231: the slots of every plain callback parameter, in declaration order. */
internal val ForwardLegacyNames.callbackSlots: List<ForwardAsyncSlots>
  get() = asyncSlots.filterNotNull().filter { slots -> slots.kind == ForwardAsyncKind.CALLBACK }

/**
 * ADR-231: [body], the statements a `suspend` export launches or a Flow export collects, wrapped so
 * every plain callback's C# key is released when they end. C# owned the key until the export
 * returned; from then on Kotlin does. The launch is `CoroutineStart.ATOMIC`, so the `finally` runs
 * on completion, on a fault and on cancellation, and always before the completion callback tells
 * C# the `Task` is done. A key C# already removed is a no-op (`TryRemove`). The last statement of
 * [body] stays the block's value. `null` in the error slot is the cleaner's convention: the release
 * cannot throw.
 */
internal fun ForwardLegacyNames.legacyCallbackReleased(body: String): String {
  val slots: List<ForwardAsyncSlots> = callbackSlots
  if (slots.isEmpty()) return body
  val release: String = slots.first().releaseContext
  val function: String =
    "kotlinx.cinterop.CFunction<(kotlinx.cinterop.COpaquePointer, " +
      "kotlinx.cinterop.COpaquePointer?) -> Unit>"
  return buildString {
    appendLine("try {")
    body.trimEnd().lines().forEach { line -> appendLine("  $line") }
    // A returned flow hands the keys back to C# on success; only a fault or a cancel releases here.
    appendLine(if (handsCallbacksBack) "} catch (nuget: Throwable) {" else "} finally {")
    slots.forEach { callback ->
      appendLine("  $release.reinterpret<$function>().invoke(${callback.key}, null)")
    }
    if (handsCallbacksBack) appendLine("  throw nuget")
    appendLine("}")
  }
}

/**
 * Issue #299: the C# arguments a fanned-out nullable scalar [name] is passed to the native call as,
 * matching its two slots (the plan route's `ForwardCirPlanProjection` text). An enum's value half
 * is its ordinal (ADR-080).
 */
internal fun legacyNullableScalarArgument(name: String, enum: Boolean = false): String =
  "$name.HasValue, ${if (enum) "(int)" else ""}$name.GetValueOrDefault()"

/**
 * ADR-164 rule 2: the C# arguments an `Optional<T?>` parameter [name] is passed as: its `IsSet`
 * slot, then its nullable wire read off `.Value` (the has-value pair, or the one `string?` slot).
 */
internal fun legacyOptionalArgument(name: String, fansOut: Boolean, enum: Boolean): String =
  if (fansOut) "$name.HasValue, ${legacyNullableScalarArgument("$name.Value", enum)}"
  else "$name.HasValue, $name.Value"

/**
 * The prelude line this parameter contributes, or null when it is passed through as-is. [local] is
 * its [ForwardLegacyNames.loweredLocals] entry, non-null exactly when this shape is lowered.
 */
internal fun ForwardLegacyParameterShape.legacyPrelude(
  parameter: String,
  local: String?,
  async: ForwardAsyncSlots? = null,
  // ADR-240: a fanned-out [ForwardLegacyParameterShape.Wire]'s has-value slot.
  hasValue: String? = null,
  // Review of #632: the bound pointers a throwing take must release, its later takes'.
  pending: List<Pair<String, BridgeType>> = emptyList(),
): String? = when (this) {
  // ADR-210: built on the calling thread, so Kotlin owns the C# key before the coroutine launches.
  // ADR-231: a plain callback is lowered at the call instead ([legacyArgument]).
  is ForwardLegacyParameterShape.Async -> if (type is BridgeType.Callback) null else {
    val expression: String =
      asyncParameterExpression(parameter.trim('`'), type, requireNotNull(async))
    "val ${requireNotNull(local)}: ${asyncParameterKotlinType(type)} = $expression"
  }
  is ForwardLegacyParameterShape.Marshalled ->
    legacyLoweringStatement(parameter, requireNotNull(local), type, nullable)
  is ForwardLegacyParameterShape.Handle ->
    legacyHandleStatement(parameter, requireNotNull(local), type, nullable)
  is ForwardLegacyParameterShape.Wire ->
    "val ${requireNotNull(local)} = " +
      kotlinReleasingOnThrow(pending, legacyWireLowering(parameter.trim('`'), planned, hasValue))
  // ADR-214: the erased read only; the bound cast is [legacyArgument]'s, inside the launch.
  is ForwardLegacyParameterShape.Boxed ->
    "val ${requireNotNull(local)} = ${forwardBoundedRead(parameter, emptyList(), nullable = true)}"
  // ADR-232: read before the launch, so C# may dispose a minted bridge handle once the extern
  // returns; the Kotlin reference is what keeps the bridge alive from here on.
  is ForwardLegacyParameterShape.Interface -> if (nullable) {
    "val ${requireNotNull(local)} = $parameter?.asStableRef<Any>()?.get() as $kotlinRead?"
  } else {
    "val ${requireNotNull(local)} = $parameter.asStableRef<Any>().get() as $kotlinRead"
  }
  ForwardLegacyParameterShape.Plain,
  is ForwardLegacyParameterShape.Enum,
  is ForwardLegacyParameterShape.NullableScalar,
  is ForwardLegacyParameterShape.ManagedException,
  is ForwardLegacyParameterShape.Refused -> null
}

/**
 * The C# expression that builds [source]'s native wire handle, with per-element projection. A
 * [nullable] one is `IntPtr.Zero` for `null`, the sync route's `collectionPrelude` text; [source]
 * is the parameter, or `tags.Value` for an `Optional`.
 */
internal fun legacyCollectionCreate(
  source: String,
  type: BridgeType.Collection,
  nullable: Boolean = false,
  // ADR-240: the parameter a refused null element names, when [source] is an unwrap expression.
  root: String = source.substringBefore('.'),
): String {
  val factory: String = when (type.kind) {
    CollectionKind.LIST, CollectionKind.MUTABLE_LIST -> "CreateList"
    CollectionKind.MAP, CollectionKind.MUTABLE_MAP -> "CreateMap"
    CollectionKind.SET, CollectionKind.MUTABLE_SET -> "CreateSet"
  }
  val argument: String =
    collectionCreateArgument(source, type, root = root) { it.forwardPublicCsharpType() }
  val create = "NugetMarshal.$factory($argument)"
  return if (nullable) "$source != null ? $create : IntPtr.Zero" else create
}

/**
 * Whether a member takes one of the two legacy async routes ADR-114 covers: a `suspend` member
 * (the `_async` export) or a `Flow`/`StateFlow`-returning one (`_collect`, plus the synchronous
 * `_value` / `_has_value` / `_set_value` siblings). Neither carries a `ForwardCallablePlan`.
 */
internal fun KSFunctionDeclaration.isForwardLegacyAsyncRoute(): Boolean {
  if (modifiers.contains(Modifier.SUSPEND)) return true
  val returnQualified: String? = returnType?.resolve()
    ?.expandAliases()?.declaration?.qualifiedName?.asString()
  return returnQualified in FLOW_TYPES || returnQualified in STATE_FLOW_TYPES
}

/**
 * ADR-090 amendment (2026-09-26): why the ADR-039 `add*`/`remove*` subscription route cannot
 * carry the pair whose add half is [addMethod], or null when it can. That route names one
 * function-pointer slot per listener member by its simple name (`onMeowPtr`, `onMeowFn`), so a
 * listener interface declaring a member name twice generated Kotlin that did not compile
 * (`Conflicting declarations: onMeowFn`). The route is legacy, so it is not numbered: both halves
 * drop the pair and `warnRefusedLegacyRouteMembers` names it.
 */
internal fun ForwardBridgeTypeClassifier.legacyRefusedInterfaceBridgePair(
  addMethod: KSFunctionDeclaration,
): LegacyRefusedInterfaceBridgePair? {
  val listenerType: KSType = addMethod.parameters.firstNotNullOfOrNull { parameter ->
    parameter.type.resolve().expandAliases().takeIf { type ->
      (type.declaration as? KSClassDeclaration)?.classKind == ClassKind.INTERFACE
    }
  } ?: return null
  val listener: KSClassDeclaration = listenerType.declaration as KSClassDeclaration
  undeclaredListener(listenerType)?.let { return it }
  val listenerName: String = listener.simpleName.asString()
  val members: List<KSFunctionDeclaration> = listener.getAllFunctions()
    .filter { method -> method.getVisibility() == Visibility.PUBLIC }
    .filter { method -> !method.isCompilerOwnedMember(listener) }
    .toList()
  val repeated: String? = members
    .groupBy { method -> method.simpleName.asString() }
    .entries
    .firstOrNull { (_, named) -> named.size > 1 }
    ?.key
  if (repeated != null) {
    return LegacyRefusedInterfaceBridgePair(
      kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
      reason = "its listener interface `$listenerName` declares `$repeated` more than once, and " +
          "this subscription route binds one callback slot per member name",
      hint = "give each listener member its own name (`onMeow()` / `onMeowTimes(times)`)",
    )
  }
  // The bridge must override every listener member, and a backticked `tug hard` with no
  // `@CSharpName` has no C# member a listener could implement.
  val unnamed: KSDeclaration? = (listenerProperties(listener) + members)
    .firstOrNull { member -> !member.hasBridgeableName() }
  if (unnamed != null) {
    return LegacyRefusedInterfaceBridgePair(
      kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
      reason = "its listener interface `$listenerName` declares " +
          "`${unnamed.simpleName.asString()}`, whose name is not an identifier",
      hint = "annotate that listener member with @CSharpName(\"<a C# identifier>\"), or rename " +
          "it to an identifier",
    )
  }
  listenerProperties(listener)
    .firstNotNullOfOrNull { property -> refusedListenerProperty(listener, property) }
    ?.let { return it }
  members.firstNotNullOfOrNull { member -> refusedListenerMember(listener, member) }
    ?.let { return it }
  // ADR-246: no other producer has the exports of a pair the Windows `actual` adds, and the pack
  // fails on them. A listener with no WinRT member cannot be told apart from a shared one here.
  val root: KSFunctionDeclaration =
    generateSequence(addMethod) { method -> method.findOverridee() as? KSFunctionDeclaration }.last()
  val isAddedToActual: Boolean = winrtSuperset && !root.isActual &&
      (root.parentDeclaration as? KSClassDeclaration)?.isActual == true
  val listenerNamesWinRT: Boolean =
    members.any { member -> namesWinRT(member) } ||
        listenerProperties(listener).any { property -> namesWinRT(property) }
  if (isAddedToActual && listenerNamesWinRT) {
    return LegacyRefusedInterfaceBridgePair(
      kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
      reason = "the `expect` class does not declare the pair, so it counts as only on Windows",
      hint = "declare the pair in the `expect` class if every target has it, or move it to a " +
          "Windows-only class",
    )
  }
  // A getter slot C# answers with a box hands that box INTO Kotlin.
  val boxes: Boolean = listenerMembers(listener).slots.any { slot -> slot.boxesIntoKotlin() }
  if (boxes) boxedAsyncHost = boxedAsyncHost ?: addMethod
  return null
}

/** The listener's public properties the subscription route must implement, in KSP order. */
private fun listenerProperties(listener: KSClassDeclaration): List<KSPropertyDeclaration> =
  listener.getAllProperties()
    .filter { property -> property.getVisibility() == Visibility.PUBLIC }
    .filter { property -> !property.isCompilerOwnedMember(listener) }
    .toList()

/**
 * The getter slots (and, for a `var`, the setter slot directly after) of [listener]'s properties,
 * in the order both halves of the ADR-039 subscription export list them (ahead of the function
 * slots, as on the ADR-084 bridge factory).
 * The anonymous `object : Listener` the Kotlin half builds must override every property, so a
 * listener `val` crosses as the same getter slot [ForwardInterfaceBridgePlanner] gives it when a
 * C# implementation is passed at a plain parameter. Only called for a pair the gate admitted, so
 * every property has a slot.
 *
 * Both halves name a listener function's pair after the function (`nameGetPtr` for
 * `fun nameGet()`), so a getter slot whose prefix a function already holds moves to `_2`
 * ([withUniqueSlotPrefixes]); the gate has already refused a repeated function name.
 */
private fun ForwardBridgeTypeClassifier.listenerPropertySlots(
  properties: List<KSPropertyDeclaration>,
  functions: List<KSFunctionDeclaration>,
): List<ForwardBridgeSlot> {
  val functionNames: Set<String> =
    functions.map { method -> method.simpleName.asString() }.toSet()
  return properties
    .flatMap { property ->
      requireNotNull(ForwardInterfaceBridgePlanner.slotsOf(property, this)) {
        "ADR-039: the subscription pair gate admitted `${property.simpleName.asString()}`, " +
            "which has no getter slot"
      }
    }
    .withUniqueSlotPrefixes(functionNames)
}

/** The members of a listener one ADR-039 subscribe export takes a function pointer for. */
internal class ForwardListenerMembers(
  val slots: List<ForwardBridgeSlot>,
  val functions: List<KSFunctionDeclaration>,
)

/** Every public member of [listener], in the order both halves of the subscription list them. */
internal fun ForwardBridgeTypeClassifier.listenerMembers(
  listener: KSClassDeclaration,
): ForwardListenerMembers {
  val functions: List<KSFunctionDeclaration> = listenerFunctions(listener)
  return ForwardListenerMembers(
    listenerPropertySlots(listenerProperties(listener), functions), functions,
  )
}

/**
 * ADR-246: [listenerMembers] without the ones that name a `kotlin-winrt` type: what every other
 * producer's subscribe export takes, and what a consumer without the projection can implement.
 * Null when that is the same list, and for a listener that is itself Windows-only.
 */
internal fun ForwardBridgeTypeClassifier.sharedListenerMembers(
  listener: KSClassDeclaration,
): ForwardListenerMembers? {
  if (namesWinRT(listener)) return null
  val properties: List<KSPropertyDeclaration> = listenerProperties(listener)
  val functions: List<KSFunctionDeclaration> = listenerFunctions(listener)
  val sharedProperties: List<KSPropertyDeclaration> =
    properties.filterNot { property -> namesWinRT(property) }
  val sharedFunctions: List<KSFunctionDeclaration> =
    functions.filterNot { function -> namesWinRT(function) }
  val all: Int = properties.size + functions.size
  if (sharedProperties.size + sharedFunctions.size == all) return null
  return ForwardListenerMembers(
    listenerPropertySlots(sharedProperties, sharedFunctions), sharedFunctions,
  )
}

private fun listenerFunctions(listener: KSClassDeclaration): List<KSFunctionDeclaration> =
  listener.getAllFunctions()
    .filter { method -> method.getVisibility() == Visibility.PUBLIC }
    .filter { method -> !method.isCompilerOwnedMember(listener) }
    .toList()

/**
 * Why the subscription route cannot carry one listener property, or null when it can: it is
 * carried exactly when the ADR-084 bridge factory gives it slots (a `String`, `String?`, non-null
 * primitive or non-null enum, as a `val` or a `var`), and refused when it is inherited, for the
 * reason [refusedListenerMember] gives.
 */
private fun ForwardBridgeTypeClassifier.refusedListenerProperty(
  listener: KSClassDeclaration,
  property: KSPropertyDeclaration,
): LegacyRefusedInterfaceBridgePair? {
  val listenerName: String = listener.simpleName.asString()
  val name: String = property.simpleName.asString()
  val type: KSType = property.type.resolve()
  val keyword: String = if (property.isMutable) "var" else "val"
  val signature: String = "`$listenerName.$keyword $name: ${type.kotlinSpelling()}`"
  val owner: KSClassDeclaration? = property.parentDeclaration as? KSClassDeclaration
  if (owner != null && owner.qualifiedName?.asString() != listener.qualifiedName?.asString()) {
    return LegacyRefusedInterfaceBridgePair(
      kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
      reason = "its listener property $signature is inherited from " +
          "`${owner.simpleName.asString()}`, and the generated `I$listenerName` declares only " +
          "`$listenerName`'s own members",
      hint = "redeclare the property on `$listenerName` (`override $keyword $name`) so " +
          "`I$listenerName` declares it",
    )
  }
  // ADR-084 amendment (2026-10-22): a `var` crosses as its getter and setter slot pair.
  if (ForwardInterfaceBridgePlanner.slotsOf(property, this) != null) return null
  return LegacyRefusedInterfaceBridgePair(
    kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_RETURN,
    reason = "its listener property $signature has a type a C# listener cannot return (it " +
        "returns a `String`, `String?`, non-null primitive, or non-null enum)",
    hint = "give `$listenerName` properties only those types, or move the property that " +
        "needs one off the listener interface",
  )
}

/**
 * ADR-039 amendment (2026-09-28): the refusal for a listener interface with no C# declaration
 * (nested under an owner ADR-133 defers, dropped by its CS0102 collision gate, or outside the
 * export scope), or null when the classifier declares it. The pairing test only reads the
 * declaration's kind, so a nullable listener is unwrapped first, exactly as
 * [legacyFlowElementInterface] does. The kind, sentence and hint come off the same
 * [ForwardPlanSkipReason] the planner gives that type at an ordinary member, so an undeclared
 * listener reads the same as an undeclared interface parameter.
 */
private fun ForwardBridgeTypeClassifier.undeclaredListener(
  listenerType: KSType,
): LegacyRefusedInterfaceBridgePair? {
  val classified: BridgeType = classify(listenerType).let {
    if (it is BridgeType.Nullable) it.type else it
  }
  if (classified !is BridgeType.Unsupported) return null
  val reason: ForwardPlanSkipReason = classified.skipReason() ?: ForwardPlanSkipReason.UNSUPPORTED
  val detail: String? = classified.skipDetail()
  val kind: ForwardDiagnosticKind =
    if (reason.droppedFromCSharp) reason.toDiagnosticKind(ForwardSkipPosition.INPUT)
    else ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT
  val listenerName: String = listenerType.declaration.qualifiedName?.asString()
    ?: listenerType.declaration.simpleName.asString()
  return LegacyRefusedInterfaceBridgePair(
    kind = kind,
    reason = if (reason.ownsSentence(detail)) reason.diagnosticReason(detail)
    else "its listener interface `$listenerName` has no C# declaration",
    hint = reason.diagnosticHint(detail),
  )
}

/**
 * ADR-039 amendment (2026-09-26): why the subscription route cannot carry one listener member, or
 * null when it can. The route has one `Void` delegate per member and wires each parameter by
 * value, as an ordinal, or over a handle, so a member is carried only when every parameter is in
 * ADR-160's callback payload set or is C#'s own type, and it returns `Unit`. A member inherited from a super-interface
 * is refused too: the generated `IFoo` has no base list, so the C# half would call a member the
 * implementer's interface does not declare (CS1061).
 */
private fun ForwardBridgeTypeClassifier.refusedListenerMember(
  listener: KSClassDeclaration,
  member: KSFunctionDeclaration,
): LegacyRefusedInterfaceBridgePair? {
  val listenerName: String = listener.simpleName.asString()
  val signature: String = "`$listenerName.${member.simpleName.asString()}(" +
      member.parameters.joinToString(", ") { parameter ->
        "${parameter.name?.asString() ?: "_"}: ${parameter.type.resolve().kotlinSpelling()}"
      } + ")`"
  val owner: KSClassDeclaration? = member.parentDeclaration as? KSClassDeclaration
  if (owner != null && owner.qualifiedName?.asString() != listener.qualifiedName?.asString()) {
    return LegacyRefusedInterfaceBridgePair(
      kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
      reason = "its listener member $signature is inherited from `${owner.simpleName.asString()}`" +
          ", and the generated `I$listenerName` declares only `$listenerName`'s own members",
      hint = "redeclare the member on `$listenerName` (`override fun " +
          "${member.simpleName.asString()}(...)`) so `I$listenerName` declares it",
    )
  }
  member.parameters.forEach { parameter ->
    val type: KSType = parameter.type.resolve()
    val payload: BridgeType = classify(type)
    if (parameter.isVararg || !(payload.isCallbackPayload() || payload.isBoundListenerPayload())) {
      val spelled: String = (if (parameter.isVararg) "vararg " else "") + type.kotlinSpelling()
      return LegacyRefusedInterfaceBridgePair(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
        reason = "its listener member $signature takes `$spelled`, which an interface callback " +
            "cannot carry (it carries a non-null primitive, String, enum, or exported " +
            "class/interface)",
        hint = "give `$listenerName` members only those parameter types (a collection, a " +
            "nullable, `Char`, `Any` or an array has no crossing on this route), or split the " +
            "member that needs one into a separate listener",
      )
    }
    recordSlotBoxed(payload)
  }
  val returned: KSType? = member.returnType?.resolve()
  if (returned != null && classify(returned) != BridgeType.Unit) {
    return LegacyRefusedInterfaceBridgePair(
      kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_RETURN,
      reason = "its listener member $signature returns `${returned.kotlinSpelling()}`, and this " +
          "subscription route only calls back members that return `Unit`",
      hint = "make `$listenerName`'s members return `Unit`; hand a result back through a method " +
          "on the subscribing class instead",
    )
  }
  return null
}

/**
 * ADR-245: a payload that is C#'s own type, carried in the same box a class parameter's is: the
 * `FromHandle<T>` read finds it on its unboxer table ([recordSlotBoxed]).
 */
private fun BridgeType.isBoundListenerPayload(): Boolean =
  (this is BridgeType.BoundInterface && isErasable()) ||
    (this is BridgeType.ValueClass && isWinRTValue)

/**
 * A Kotlin source spelling for a diagnostic: simple names, type arguments and every `?` kept, head
 * and arguments alike. Aliases are expanded at every level (ADR-018 amendment), so `Names?` reads
 * `List<String>?` and `Map<Name?, Int>` reads `Map<String?, Int>`: the shape being refused, not the
 * alias hiding it. A function type is spelled in arrow syntax at every arity, a `kotlin.FunctionN`
 * as `(Int) -> Unit` and a `kotlin.coroutines.SuspendFunctionN` as `suspend (Int) -> Unit`, and a
 * nullable one keeps its parentheses (`(suspend (Int) -> Unit)?`): the class name a
 * `KSType.toString()` prints (`SuspendFunction1<Int, Unit>`) is not something the author wrote.
 *
 * [keepProjections] keeps a use-site `in`/`out`, for a message about the projection itself and for
 * a site that printed the raw `KSType` before; the default drops it, as this always has.
 */
internal fun KSType.kotlinSpelling(keepProjections: Boolean = false): String {
  val type: KSType = expandAliases()
  val keyword: String? = functionTypeKeyword(type.declaration.qualifiedName?.asString())
  if (keyword != null && type.arguments.isNotEmpty()) {
    val spelled: List<String> = type.arguments.map { argument ->
      argument.type?.resolve()?.kotlinSpelling(keepProjections) ?: "*"
    }
    val lambda: String =
      "$keyword(${spelled.dropLast(1).joinToString(", ")}) -> ${spelled.last()}"
    return if (type.isMarkedNullable) "($lambda)?" else lambda
  }
  val arguments: String =
    if (type.arguments.isEmpty()) ""
    else type.arguments.joinToString(", ", "<", ">") { argument ->
      val spelled: String =
        argument.type?.resolve()?.kotlinSpelling(keepProjections) ?: return@joinToString "*"
      when {
        !keepProjections -> spelled
        argument.variance == Variance.STAR -> "*"
        argument.variance == Variance.COVARIANT -> "out $spelled"
        argument.variance == Variance.CONTRAVARIANT -> "in $spelled"
        else -> spelled
      }
    }
  val nullable: String = if (type.isMarkedNullable) "?" else ""
  return "${type.declaration.simpleName.asString()}$arguments$nullable"
}

private val FUNCTION_TYPE_NAME = Regex("""kotlin\.Function\d+""")

private val SUSPEND_FUNCTION_TYPE_NAME = Regex("""kotlin\.coroutines\.SuspendFunction\d+""")

/**
 * The keyword a function type's arrow spelling opens with: empty for a `kotlin.FunctionN`,
 * `suspend ` for a `kotlin.coroutines.SuspendFunctionN`, null for anything else. Spelling only, at
 * any arity: which function types a route BINDS is `LEGACY_CALLBACK_TYPES` and
 * `SUSPEND_LAMBDA_TYPES`.
 */
private fun functionTypeKeyword(qualifiedName: String?): String? = when {
  qualifiedName == null -> null
  FUNCTION_TYPE_NAME.matches(qualifiedName) -> ""
  SUSPEND_FUNCTION_TYPE_NAME.matches(qualifiedName) -> "suspend "
  else -> null
}

/**
 * Why an ADR-039 subscription pair is refused: the diagnostic kind (a refused parameter or a
 * refused return), the reason naming the listener member and type, and the author's way out.
 * `warnRefusedLegacyRouteMembers` reports it on both halves of the pair.
 */
internal data class LegacyRefusedInterfaceBridgePair(
  val kind: ForwardDiagnosticKind,
  val reason: String,
  val hint: String,
)

/**
 * ADR-039 amendment (2026-09-26): how one admitted listener parameter crosses the subscription
 * route. Read by both halves (`exports/InterfaceBridgeExports.kt`, `cir/CirClassTranslator.kt`)
 * off one classification, so the wire cannot drift from the gate above.
 */
internal enum class InterfaceBridgeWire {
  BOOL, BY_VALUE, ORDINAL, HANDLE,

  /** ADR-201 amendment: a `Throwable`, as its ADR-107 envelope (`BuildException` in C#). */
  ENVELOPE,
}

internal fun BridgeType.interfaceBridgeWire(): InterfaceBridgeWire = when (this) {
  is BridgeType.Primitive ->
    if (kind == PrimitiveKind.BOOLEAN) InterfaceBridgeWire.BOOL else InterfaceBridgeWire.BY_VALUE
  is BridgeType.Enum -> InterfaceBridgeWire.ORDINAL
  BridgeType.String, is BridgeType.ObjectHandle, is BridgeType.DataValue, is BridgeType.Interface,
  is BridgeType.BoundInterface, is BridgeType.ValueClass ->
    InterfaceBridgeWire.HANDLE
  is BridgeType.Throwable -> InterfaceBridgeWire.ENVELOPE
  BridgeType.Unit,
  BridgeType.Char,
  BridgeType.Instant,
  BridgeType.Duration,
  BridgeType.Uuid,
  BridgeType.ByteArray,
  is BridgeType.Collection,
  is BridgeType.Nullable,
  is BridgeType.Callback,
  is BridgeType.AsyncCallback,
  is BridgeType.FlowSource,
  is BridgeType.ReturnedLambda,
  is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
  is BridgeType.TypeParameter,
    -> error("ADR-039: the subscription pair gate admitted $this, which has no wire")
}

/**
 * ADR-199: a generic sealed element's C# spelling (`global::Ns.Outcome<int>`), and (ADR-208) a
 * closed generic class instantiation's (`global::Ns.Box<string>`), or null for any other element
 * and for a generic use site C# cannot spell. `qualifiedElementCsType` drops type arguments, so
 * every legacy Flow element speller asks this first.
 */
internal fun ForwardBridgeTypeClassifier.legacyGenericElement(
  type: KSType?,
  nullable: Boolean,
): String? {
  val expanded: KSType = type?.expandAliases() ?: return null
  if (!expanded.isGenericSealedReference() && expanded.arguments.isEmpty()) return null
  val classified: BridgeType = classify(expanded.makeNotNullable()).sealedAsHandle()
  // ADR-224: a generic interface element reads through its token probe and `Factories` key.
  val csharpType: String = (classified as? BridgeType.ObjectHandle)?.csharpType
    ?: (classified as? BridgeType.Interface)?.csharpType
    ?: return null
  return csharpType + if (nullable) "?" else ""
}

/**
 * [legacyGenericElement] for a generic sealed reference only: the lambda and `KotlinFunc` type
 * argument spellers (`csTypeArgument`) admit that one and still refuse a plain generic class.
 */
internal fun ForwardBridgeTypeClassifier.legacyGenericSealedElement(
  type: KSType?,
  nullable: Boolean,
): String? {
  if (type?.expandAliases()?.isGenericSealedReference() != true) return null
  return legacyGenericElement(type, nullable)
}

/** ADR-199: a reference to a generic-route sealed type or one of its arms. */
private fun KSType.isGenericSealedReference(): Boolean {
  val declaration: KSClassDeclaration = declaration as? KSClassDeclaration ?: return false
  // An ADR-157 enum arm is still the enum at an element position.
  if (declaration.isEnumArm()) return false
  return declaration.isGenericSealedType() ||
      declaration.forwardArmSealedParent()?.isGenericSealedType() == true
}

/**
 * ADR-228: a use of a declared generic value class (`Sticker<Int>`), as opposed to the
 * `kotlin.Result<T>` value class ADR-108 classifies with type arguments too.
 */
internal fun BridgeType.ValueClass.isDeclaredGeneric(): Boolean =
  typeArguments.isNotEmpty() && qualifiedName != "kotlin.Result"

/**
 * ADR-228: a value class (generic or not) with a box/unbox pair, as the boxed `T` the
 * asynchronous routes already carry: spelled as its C# struct, read back in Kotlin as [type]'s
 * applied spelling. Null for anything else, and for a value class with no pair. The underlying
 * kinds a pair exists for are [hasErasedCrossing]'s, so widening that rule widens this shape.
 */
internal fun BridgeType.valueClassBoxParameter(type: KSType): BridgeType.TypeParameter? {
  val valueClass: BridgeType.ValueClass = unwrapNullable() as? BridgeType.ValueClass ?: return null
  if (valueClass.qualifiedName == "kotlin.Result" || !valueClass.hasErasedCrossing()) return null
  return BridgeType.TypeParameter(
    name = valueClass.csharpType,
    boundQualifiedName = type.makeNotNullable().forwardKotlinArgumentSpelling(),
    valueClass = true,
  )
}

/** ADR-240: the value-class view of a wire result's non-null form, or null for a bare type. */
private fun ForwardLegacyReturnShape.Wire.view(): ForwardValueClassView? {
  val bare: BridgeType = declared.unwrapNullable()
  return if (bare is BridgeType.ValueClass) ForwardValueClassView(bare) else null
}

/** ADR-240: the innermost non-null type a wire result crosses on. */
internal val ForwardLegacyReturnShape.Wire.planned: BridgeType
  get() = (view()?.planned ?: declared).unwrapNullable()

/** ADR-240: the `Task<...>` argument a wire result is declared with. */
internal fun ForwardLegacyReturnShape.Wire.declaredCsharpType(): String =
  declared.forwardPublicCsharpType()

/** ADR-240: the Kotlin value the export pins for a non-null [result]. */
internal fun ForwardLegacyReturnShape.Wire.legacyWireBox(result: String): String {
  val value: String = view()?.kotlinUnwrap(result) ?: result
  return legacyWireValueBox(value, planned)
}

/**
 * ADR-240: the ordinary route's result-wire value of [value], a non-null [planned]. An `Instant`,
 * `Duration` or `Uuid` is boxed as itself, the ADR-239 erased box `NugetMarshal.FromHandle` reads
 * through `nuget_unwrap_instant`/`_duration`/`_uuid`, so a holder with no `read:` seam and a
 * lambda's type argument read one encoding.
 */
internal fun legacyWireValueBox(value: String, planned: BridgeType): String = when (planned) {
  BridgeType.Instant, BridgeType.Duration, BridgeType.Uuid -> value
  // ADR-245 slice 5: the bound value itself, which `FromHandle<T>`'s unboxer takes.
  is BridgeType.BoundInterface -> value
  is BridgeType.Enum -> "$value.ordinal"
  is BridgeType.Collection -> collectionResultProjection(value, planned)
  is BridgeType.Primitive, BridgeType.String, BridgeType.ByteArray, is BridgeType.Interface,
  is BridgeType.ObjectHandle, is BridgeType.DataValue -> value
  BridgeType.Unit,
  BridgeType.Char,
  is BridgeType.Throwable,
  is BridgeType.ValueClass,
  is BridgeType.Nullable,
  is BridgeType.Callback,
  is BridgeType.AsyncCallback,
  is BridgeType.FlowSource,
  is BridgeType.ReturnedLambda,
  is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
  is BridgeType.TypeParameter,
    -> error("ADR-240: no legacy result wire for $planned")
}

/** ADR-240: the C# read of a wire result's [handle], re-wrapped, null-guarded when nullable. */
internal fun ForwardLegacyReturnShape.Wire.legacyWireRead(handle: String): String {
  val read: String = legacyWireValueRead(handle, planned)
  val wrapped: String = view()?.csharpWrap(read) ?: read
  if (declared !is BridgeType.Nullable) return wrapped
  return "$handle == IntPtr.Zero ? (${declared.forwardPublicCsharpType()})null : $wrapped"
}

/** ADR-240: the ordinary route's read of a non-null [planned] result-wire [handle]. */
internal fun legacyWireValueRead(handle: String, planned: BridgeType): String = when (planned) {
  // The ADR-239 erased box [legacyWireValueBox] pins.
  BridgeType.Instant -> "NugetMarshal.FromHandle<global::System.DateTimeOffset>($handle)"
  BridgeType.Duration -> "NugetMarshal.FromHandle<global::System.TimeSpan>($handle)"
  BridgeType.Uuid -> "NugetMarshal.FromHandle<global::System.Guid>($handle)"
  // ADR-245 slice 5: the bound type's unboxer (`BoundUnboxers`, or the gated `ComUnboxers`).
  is BridgeType.BoundInterface -> "NugetMarshal.FromHandle<${planned.csharpType}>($handle)"
  BridgeType.ByteArray -> "NugetMarshal.ReadBytes($handle)"
  is BridgeType.Collection -> legacyCollectionRead(handle, planned)
  is BridgeType.Interface ->
    ForwardLegacyReturnShape.Interface(planned, nullable = false).legacyInterfaceRead(handle)
  is BridgeType.ObjectHandle -> "new ${planned.constructedType()}($handle, out _)"
  is BridgeType.DataValue -> "new ${planned.handle.constructedType()}($handle, out _)"
  is BridgeType.Enum -> "(${planned.csharpType})NugetMarshal.FromHandle<int>($handle)"
  is BridgeType.Primitive, BridgeType.String ->
    "NugetMarshal.FromHandle<${planned.forwardPublicCsharpType()}>($handle)"
  BridgeType.Unit,
  BridgeType.Char,
  is BridgeType.Throwable,
  is BridgeType.ValueClass,
  is BridgeType.Nullable,
  is BridgeType.Callback,
  is BridgeType.AsyncCallback,
  is BridgeType.FlowSource,
  is BridgeType.ReturnedLambda,
  is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
  is BridgeType.TypeParameter,
    -> error("ADR-240: no legacy result read for $planned")
}

/**
 * ADR-240: [legacyWireShape], plus a bare collection the legacy routes marshal: the receiver of a
 * value class's own member over a collection underlying.
 */
internal fun legacyWireUnderlyingShape(classified: BridgeType): ForwardLegacyParameterShape.Wire? {
  val wire: ForwardLegacyParameterShape.Wire? = legacyWireShape(classified)
  if (wire != null) return wire
  val collection: BridgeType.Collection = classified as? BridgeType.Collection ?: return null
  return if (collection.isLegacyMarshallableInput()) ForwardLegacyParameterShape.Wire(collection)
  else null
}

/**
 * ADR-240: whether a value class with no box pair rides the result wire: its view must be
 * admitted, and its innermost underlying non-null, since the pinned underlying of a present value
 * cannot be the null pointer that means an absent one.
 */
private fun BridgeType.ValueClass.isLegacyWireResult(): Boolean =
  legacyWireShape(this) != null && ForwardValueClassView(this).planned !is BridgeType.Nullable
