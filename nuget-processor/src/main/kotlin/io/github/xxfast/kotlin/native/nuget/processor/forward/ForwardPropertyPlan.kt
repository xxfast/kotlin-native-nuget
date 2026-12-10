package io.github.xxfast.kotlin.native.nuget.processor.forward

import com.google.devtools.ksp.symbol.KSClassDeclaration
import io.github.xxfast.kotlin.native.nuget.processor.cir.nestedCsName
import io.github.xxfast.kotlin.native.nuget.processor.csharpParameterName

/**
 * The declaration position determines the receiver and export naming, not marshalling semantics.
 *
 * [OBJECT] (ADR-075's positions list, ROADMAP Phase 4): an `object`'s own property, a static
 * position planned by the same `propertyPlan` [COMPANION] uses, so getter/setter independence
 * applies unchanged. It is a position of its own rather than a reuse of [COMPANION] because no
 * legacy adapter re-emits a flow, state-flow or lambda typed property for a static owner, so it
 * must NOT inherit the silence `ForwardPropertyPlanner.recordDropped` grants a class property.
 *
 * [ENUM_MEMBER] (ADR-006 amendment): an `enum class`'s own member property. The receiver is the
 * entry's `int` ordinal ([ForwardPropertyReceiver.Value] over [BridgeType.Enum]), the one ADR-132
 * already lowers for an extension property over an enum; it is a position of its own because the
 * C# spelling differs: ADR-006's bare `Description()` rather than the extension route's
 * `GetDescription()`.
 */
internal enum class ForwardPropertyPosition {
  CLASS,
  TOP_LEVEL,
  EXTENSION,
  COMPANION,
  OBJECT,
  ENUM_MEMBER,
}

/** ADR-006: `Enum<E>`'s own members, never bridged as enum member properties. */
internal val ENUM_OWN_MEMBERS: Set<String> = setOf("name", "ordinal", "declaringJavaClass")

/**
 * ADR-006 amendment: the [ForwardPropertyPosition.ENUM_MEMBER] plans of the enum [qualifiedName],
 * in planning order. Both halves select through this one predicate, off the catalog, rather than
 * re-walking the enum's properties and re-spelling each symbol.
 */
internal fun List<ForwardPropertyPlan>.enumMembersOf(
  qualifiedName: String,
): List<ForwardPropertyPlan> =
  filter { plan ->
    plan.position == ForwardPropertyPosition.ENUM_MEMBER &&
        plan.symbol.substringBeforeLast('.') == qualifiedName
  }

/**
 * ADR-006 amendment: the `this` parameter name every `{Enum}Extensions` member of [this] enum takes
 * (`mood` for `Mood`, `aviarykind` for `Aviary.Kind`). One derivation for the member-property
 * projection, the member-function plan and the collision gate, so they cannot disagree.
 */
internal fun KSClassDeclaration.enumReceiverName(): String =
  nestedCsName().lowercase().replace(".", "").csharpParameterName()

/** ADR-157: the catalog-key and Kotlin-side member name of a boxed enum arm's `Value`. */
internal const val ENUM_ARM_VALUE_MEMBER: String = "value"

/**
 * ADR-079: the inner type of a nullable that needs the out-of-band has-value channel (ADR-002's
 * `LegacyTwoCall` getter / `NullableDispatch` setter), or `null` when this type does not. A bare
 * primitive, an [BridgeType.Instant] (ADR-076) and a Primitive/Enum-underlying value class all
 * qualify: none of their wires has a spare null.
 *
 * ADR-132 amendment (2026-10-04): the same set at an extension property's RECEIVER, where it is
 * the two-slot [RECEIVER_HAS_VALUE] + value pair. One predicate for the planner and both
 * renderers, so they cannot disagree about which receivers carry the flag.
 */
internal fun BridgeType.hasValueFanOutInner(): BridgeType? {
  if (this !is BridgeType.Nullable) return null
  return when (type) {
    // ADR-080: a bare enum wires as its `int` ordinal, which has no spare null either.
    // ADR-098 amendment (boundary nullability part C): `Char` wires as CHAR16 (`unsigned short`),
    // which has no spare null either -- U+0000 is a legitimate character. It is its own
    // `BridgeType` rather than a `PrimitiveKind`, which is the only reason it was not already in
    // this set; before this arm existed the getter planned `Direct` and the Kotlin emitter threw
    // out of `KotlinSymbolProcessing.execute`, aborting generation for the whole module.
    is BridgeType.Primitive, BridgeType.Char, BridgeType.Instant, BridgeType.Duration,
    is BridgeType.Enum -> type
    is BridgeType.ValueClass ->
      if (type.underlying.isHasValueUnderlying()) type
      else null

    BridgeType.Unit,
    BridgeType.String,
    is BridgeType.Throwable,
    BridgeType.Uuid,
    is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.Interface,
    is BridgeType.BoundInterface,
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
      -> null
  }
}

/**
 * ADR-132 amendment (2026-10-04): the has-value flag slot in front of a fan-out extension property
 * receiver, the name the extension-FUNCTION route mints for its `receiver` too.
 */
internal const val RECEIVER_HAS_VALUE: String = "receiverHasValue"

/**
 * ADR-132 amendment (2026-10-04): a nullable extension receiver whose C# spelling is a
 * `Nullable<T>` over a VALUE type (`int?`, `char?`, an enum, `DateTimeOffset?`, `TimeSpan?`,
 * `Guid?`, a value class's `record struct`). C# tells `T` from `T?` for such a receiver, so it
 * declares an `extension(T)` member beside an `extension(T?)` one, and member lookup never
 * confuses them (no implicit nullable conversion applies to an extension receiver). For a
 * REFERENCE type `T?` is an annotation on `T`, one type to C#. Superset of [hasValueFanOutInner]:
 * a `Guid?` or a nullable value class over a `String` rides its null in-band and is still a struct.
 */
internal fun BridgeType.isNullableValueTypeReceiver(): Boolean {
  if (this !is BridgeType.Nullable) return false
  return when (type) {
    is BridgeType.Primitive, BridgeType.Char, is BridgeType.Enum, BridgeType.Instant,
    BridgeType.Duration, BridgeType.Uuid, is BridgeType.ValueClass -> true

    BridgeType.Unit,
    BridgeType.String,
    is BridgeType.Throwable,
    is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.Interface,
    is BridgeType.BoundInterface,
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
      -> false
  }
}

/** The inner type a fan-out [ForwardPropertyReceiver.Value] carries in its value slot, or null. */
internal fun ForwardPropertyReceiver.Value.fanOutInner(): BridgeType? = type.hasValueFanOutInner()

internal sealed interface ForwardPropertyReceiver {
  /**
   * [generic]: ADR-218, the generic owner [owner] spells, when it has one. A setter whose value is
   * a parameter with no single erased argument (ADR-198 trampolined, or multi-bound) assigns
   * through the trampoline, which re-applies the owner to its own type variable.
   */
  data class Handle(
    val owner: String,
    val generic: ForwardGenericOwner? = null,
  ) : ForwardPropertyReceiver
  /**
   * [view]: ADR-245 decision 9, set for a WinRT struct receiver. [type] is then the bytes it is
   * planned as, which every encoder reads; only the public spelling and the edge conversions read
   * the view, as a parameter's does.
   */
  data class Value(
    val type: BridgeType,
    val view: ForwardValueClassView? = null,
  ) : ForwardPropertyReceiver
  data class Static(val owner: String?) : ForwardPropertyReceiver

  /**
   * ADR-157: the boxed enum arm's `Value` getter. The handle is read back as the sealed [base] --
   * the same type the ADR-009 discriminator reads it as -- and downcast to the arm's [enum], with
   * no member access after it: the property *is* the receiver. Every other receiver appends the
   * Kotlin property name, which an enum entry has nothing to answer with.
   */
  data class EnumArm(val base: String, val enum: String) : ForwardPropertyReceiver
}

internal sealed interface ForwardPropertyGetter {
  data class Direct(val call: ForwardNativeCall) : ForwardPropertyGetter

  /** ADR-002: inspect presence, then read the value only when present. */
  data class LegacyTwoCall(
    val presence: ForwardNativeCall,
    val value: ForwardNativeCall,
  ) : ForwardPropertyGetter
}

internal sealed interface ForwardPropertySetter {
  data class Direct(val call: ForwardNativeCall) : ForwardPropertySetter

  /** Nullable values dispatch to exactly one of these exports. */
  data class NullableDispatch(
    val value: ForwardNativeCall,
    val nullValue: ForwardNativeCall,
  ) : ForwardPropertySetter
}

/**
 * Source-neutral ABI description for one Kotlin property.  It is deliberately separate from
 * [ForwardCallablePlan]: a nullable setter has two mutually-exclusive exports, whereas a normal
 * callable has one ordered invocation sequence.
 */
internal data class ForwardPropertyPlan(
  val symbol: String,
  val position: ForwardPropertyPosition,
  val receiver: ForwardPropertyReceiver,
  val kotlinName: String,
  val publicName: String,
  val type: BridgeType,
  val getter: ForwardPropertyGetter,
  val setter: ForwardPropertySetter? = null,
  /**
   * ROADMAP line 28, case D: qualified Kotlin names of the exported interfaces the [setter] is
   * rendered through as an EXPLICIT implementation (`T ITally.Count { get; set; }`), because the
   * public C# property overrides a get-only base property and cannot carry it (CS0546). Empty for
   * every ordinary property. The export itself is unchanged: the Kotlin half mints `_set_` either
   * way.
   */
  val explicitSetterInterfaces: List<String> = emptyList(),
  val helperRequirements: Set<ForwardHelperRequirement> = emptySet(),
  /** ADR-150: the author's KDoc, parsed once at planning time. `@param` never applies here. */
  val doc: ForwardKdoc? = null,
  /** ADR-235: set when the declared type is a WIRE value class; [type] is then its underlying. */
  val view: ForwardValueClassView? = null,
  /**
   * ADR-238: an extension property's C# block type parameters: its own (`val <T> Bindle<T>.peek`)
   * then one per star of a star-projected receiver (`val Bindle<*>.packed`). Constraints are
   * spelled by the C# translator, which holds the declaration.
   */
  val typeParameters: List<ForwardMethodTypeParameter> = emptyList(),
) {
  fun validate(): ForwardPropertyPlan {
    require(symbol.isNotBlank()) { "Forward property plan symbol must not be blank" }
    require(kotlinName.isNotBlank() && publicName.isNotBlank()) {
      "Forward property plan $symbol has a blank name"
    }
    validateType(type)
    getter.calls().forEach(::validateCall)
    setter?.calls()?.forEach(::validateCall)
    calls().flatMap { call -> call.parameters }.forEach(::validateHelper)
    // ADR-076: Instant shares the nullable-primitive LegacyTwoCall/NullableDispatch shape exactly.
    // ADR-079: so does a value class whose underlying is a Primitive or an Enum -- neither wire
    // has a spare null, so both need the out-of-band has-value channel.
    val nullableInner: BridgeType? = (type as? BridgeType.Nullable)?.type
    val underlying: BridgeType? = (nullableInner as? BridgeType.ValueClass)?.underlying
    // ADR-080: a bare nullable enum rides the same shapes, its `int` ordinal in the value slot.
    // ADR-098 amendment (boundary nullability part C): `Char?` joins the same set -- CHAR16 has no
    // spare null, so the has-value channel is out of band exactly as it is for a primitive.
    val isNullableLegacyPrimitive: Boolean = nullableInner is BridgeType.Primitive ||
        nullableInner == BridgeType.Char ||
        nullableInner == BridgeType.Instant || nullableInner == BridgeType.Duration ||
        nullableInner is BridgeType.Enum ||
        underlying?.isHasValueUnderlying() == true
    if (getter is ForwardPropertyGetter.LegacyTwoCall) {
      require(isNullableLegacyPrimitive) {
        "Forward property plan $symbol uses LegacyTwoCall for non-nullable primitive $type"
      }
      require(getter.presence.result == ForwardAbiWireType.BOOLEAN) {
        "Forward property plan $symbol LegacyTwoCall presence export must return BOOLEAN"
      }
    }
    if (setter is ForwardPropertySetter.NullableDispatch) {
      require(isNullableLegacyPrimitive) {
        "Forward property plan $symbol uses nullable setter dispatch for $type"
      }
    }
    return this
  }

  fun calls(): List<ForwardNativeCall> = getter.calls() + (setter?.calls() ?: emptyList())

  private fun validateCall(call: ForwardNativeCall) {
    require(call.exportName.isNotBlank()) { "Forward property plan $symbol has a blank export" }
    require(call.parameters.lastOrNull()?.role == ForwardAbiRole.ERROR) {
      "Forward property plan $symbol export ${call.exportName} must end in errorOut"
    }
  }

  /**
   * The callable side's pairing check ([ForwardCallablePlanValidator]'s `validateTransfer`), at
   * every ABI slot a property plan owns: a receiver, a setter value, and the error slot. A
   * transfer that names a conversion the plan does not claim a helper for is a plan whose
   * [helperRequirements] was computed from something narrower than its own ABI.
   */
  private fun validateHelper(parameter: ForwardAbiParameter) {
    val conversion: ForwardConversion = parameter.transfer.conversion ?: return
    if (conversion == ForwardConversion.DIRECT) return
    require(conversion.helper() in helperRequirements) {
      "Forward property plan $symbol transfer ${parameter.transfer.subject} is missing helper " +
          conversion.helper()
    }
  }

  private fun validateType(type: BridgeType) {
    when (type) {
      BridgeType.Unit, BridgeType.Char, BridgeType.String, BridgeType.Instant, BridgeType.Duration,
      is BridgeType.Primitive, is BridgeType.Enum, is BridgeType.ObjectHandle,
      is BridgeType.DataValue,
      is BridgeType.Interface, is BridgeType.Collection,
        // ADR-151: valid at a property, getter and setter alike, over the collection handle wire.
      BridgeType.ByteArray -> Unit

      // ADR-107: valid at a property, getter-only (the setter is refused in the planner, so a
      // plan carrying one never reaches here).
      is BridgeType.Throwable -> Unit

      // ADR-106: valid at a property, getter and setter alike, over the String wire.
      BridgeType.Uuid -> Unit

      // ADR-147: valid at a generic class's property, getter-only (the planner refuses the
      // setter, so a plan carrying one never reaches here).
      is BridgeType.TypeParameter -> Unit

      // ADR-236: valid at a property on every owner, getter and setter, over the lambda handle.
      is BridgeType.ReturnedLambda -> Unit

      // ADR-077 sub-item 2: a value-class property is valid exactly when its underlying is.
      is BridgeType.ValueClass -> validateType(type.underlying)
      is BridgeType.Nullable -> validateType(type.type)
      // ADR-245 slice 2: valid at a property on every owner, getter and setter, over the
      // GCHandle wire; the planner admits only a type with a `mint{Iface}Bridge`.
      is BridgeType.BoundInterface -> check(type.implementable) {
        "Forward property plan $symbol hands out unimplementable bound interface $type"
      }
      is BridgeType.Callback,
      is BridgeType.AsyncCallback,
      is BridgeType.FlowSource,
      is BridgeType.SpecializedProtocol,
      is BridgeType.RawKSType,
      is BridgeType.Unsupported,
      is BridgeType.RawCollection,
        -> error("Forward property plan $symbol has unsupported type $type")
    }
  }
}

internal fun ForwardPropertyGetter.calls(): List<ForwardNativeCall> = when (this) {
  is ForwardPropertyGetter.Direct -> listOf(call)
  is ForwardPropertyGetter.LegacyTwoCall -> listOf(presence, value)
}

internal fun ForwardPropertySetter.calls(): List<ForwardNativeCall> = when (this) {
  is ForwardPropertySetter.Direct -> listOf(call)
  is ForwardPropertySetter.NullableDispatch -> listOf(value, nullValue)
}
