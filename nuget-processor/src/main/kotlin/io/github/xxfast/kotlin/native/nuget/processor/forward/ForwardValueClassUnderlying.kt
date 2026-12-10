package io.github.xxfast.kotlin.native.nuget.processor.forward

import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Visibility
import io.github.xxfast.kotlin.native.nuget.processor.valueClassUnderlyingOrThrow

/**
 * How a value class's underlying crosses the wire, decided once for both halves.
 *
 * The planner and the Kotlin export builder used to decide this separately: the planner by
 * [BridgeType] (a handle is a reference, anything else a value), `ValueClassExports.kt` by
 * qualified name (a listed scalar is a value, anything else a reference). They disagreed on every
 * underlying that is neither a listed scalar nor a handle (`Char`, a plain interface, `Instant`, a
 * collection), so the planner planned a `_create` export the Kotlin half never emitted and KSP
 * aborted with `ERROR_INTERNAL_GENERATOR_FAILURE`. The planner reads this now, and the Kotlin half
 * emits exactly what the planner planned.
 */
internal enum class ForwardValueClassUnderlying {
  /** Crosses as its own wire value; the record struct is hand-written and runs `init` in C#. */
  VALUE,

  /** Crosses as a Kotlin handle; the record struct is positional over the C# wrapper (ADR-035). */
  REFERENCE,

  /**
   * ADR-220: a generic value class whose underlying is one of its own type parameters (`T` or
   * `T?`) or a phantom one (`val raw: Long`, VALUE or REFERENCE). Declared once as a positional
   * `readonly record struct V<T>(T Value)`: no `_create`, no box pair, no members. A closed
   * instantiation crosses as its substituted underlying (the classifier substitutes it).
   */
  GENERIC,

  /**
   * ADR-235: an underlying that already has a C# spelling and a wire at every ordinary position
   * (`Instant`, `Duration`, `Uuid`, `ByteArray`, a collection, another value class, a plain
   * interface). Declared as a positional record struct over that spelling; a position typed with
   * the value class is planned as its innermost underlying, so it crosses on that wire, and the
   * value class is unwrapped in C# and re-wrapped (running `init`) in Kotlin. See
   * [ForwardValueClassView]. A generic value class over a collection of its own type parameter
   * (`Bundle<T>(val items: List<T>)`, a nullable collection included) is WIRE too: one
   * `readonly record struct Bundle<T>(IReadOnlyList<T> Items)`, each use site crossing on its
   * substituted collection's wire (`List<Int>` for `Bundle<Int>`, the boxed `T` element at an
   * own `T`).
   */
  WIRE,

  /** Neither wire implements it: the value class is not declared, and is refused by name. */
  REFUSED,
}

/** The value-class underlying's [ForwardValueClassUnderlying] role, see there. */
internal fun ForwardBridgeTypeClassifier.valueClassUnderlying(
  cls: KSClassDeclaration,
): ForwardValueClassUnderlying {
  val parameter: KSValueParameter = cls.primaryConstructor?.parameters?.singleOrNull()
    ?: return ForwardValueClassUnderlying.REFUSED
  val underlying: KSType = parameter.type.resolve()
  val role: ForwardValueClassUnderlying = classify(underlying).valueClassUnderlyingRole()
  if (cls.typeParameters.isEmpty()) return role
  // A collection of its own `T` (`val items: List<T>`) rides the collection wire a non-generic
  // WIRE value class rides, over the use site's substituted components.
  val isCollection: Boolean = classify(underlying).unwrapNullable() is BridgeType.Collection
  if (role == ForwardValueClassUnderlying.WIRE && isCollection) {
    return ForwardValueClassUnderlying.WIRE
  }
  // ADR-220: a bare own type parameter, or a phantom `T` over an underlying that already crosses.
  val isOwnTypeParameter: Boolean = underlying.declaration is KSTypeParameter &&
      cls.typeParameters.any { it.name.asString() == underlying.declaration.simpleName.asString() }
  val isPhantom: Boolean = role == ForwardValueClassUnderlying.VALUE ||
      role == ForwardValueClassUnderlying.REFERENCE
  return if (isOwnTypeParameter || isPhantom) ForwardValueClassUnderlying.GENERIC
  else ForwardValueClassUnderlying.REFUSED
}

internal fun BridgeType.valueClassUnderlyingRole(): ForwardValueClassUnderlying = when (this) {
  // ADR-234: `Char` crosses on its own `char` wire, like a primitive.
  BridgeType.String, is BridgeType.Primitive, BridgeType.Char, is BridgeType.Enum ->
    ForwardValueClassUnderlying.VALUE
  is BridgeType.ObjectHandle, is BridgeType.DataValue -> ForwardValueClassUnderlying.REFERENCE
  // ADR-105: a sealed underlying crosses as the base's handle on the shipped ABI.
  is BridgeType.SpecializedProtocol ->
    if (name.startsWith(SEALED_HELPER_PREFIX)) ForwardValueClassUnderlying.REFERENCE
    else ForwardValueClassUnderlying.REFUSED
  // A nullable scalar underlying (`value class MaybeId(val value: String?)`) is a value.
  is BridgeType.Nullable ->
    if (type == BridgeType.String || type is BridgeType.Primitive || type == BridgeType.Char) {
      ForwardValueClassUnderlying.VALUE
    } else if (type is BridgeType.Collection) {
      // A nullable collection (`val items: List<T>?`) rides the collection wire, null included.
      ForwardValueClassUnderlying.WIRE
    } else {
      ForwardValueClassUnderlying.REFUSED
    }
  // ADR-235: each already crosses on its own wire; the value class rides it as a view.
  BridgeType.Instant,
  BridgeType.Duration,
  BridgeType.Uuid,
  is BridgeType.Interface,
  // ADR-245: a bound C# interface or a WinRT runtime class, on its own wire at every position the
  // value class reaches, so its preludes and releases are the underlying's.
  is BridgeType.BoundInterface,
  is BridgeType.ValueClass,
  BridgeType.ByteArray,
  is BridgeType.Collection,
    -> ForwardValueClassUnderlying.WIRE
  BridgeType.Unit,
  is BridgeType.Throwable,
  is BridgeType.Callback,
  is BridgeType.AsyncCallback,
  is BridgeType.FlowSource,
  is BridgeType.ReturnedLambda,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
  is BridgeType.TypeParameter,
    -> ForwardValueClassUnderlying.REFUSED
}

/**
 * Whether `default(V)` of this value class's C# record struct carries a null that no non-null
 * Kotlin slot can take: a String or an exported-class underlying. A primitive or enum default is a
 * real value, and a nullable underlying's null is one too, so neither is refused.
 */
internal fun BridgeType.ValueClass.hasNullDefault(): Boolean =
  underlying == BridgeType.String || underlying is BridgeType.ObjectHandle ||
      underlying is BridgeType.DataValue ||
      // ADR-220: a bound own `T` (`T : Any`) inside a generic value class is a non-null slot, but a
      // `struct`-constrained one (`T : Enum<T>`) defaults to a real value, its first entry.
      underlying is BridgeType.TypeParameter && !underlying.valueType

/**
 * ADR-220: the member's own type parameter this generic value class instantiation carries as its
 * underlying (`Sticker<T>` inside `fun <T> stick`), either nullability, or null for any other.
 */
internal fun BridgeType.ValueClass.ownTypeParameterUnderlying(): BridgeType.TypeParameter? =
  underlying as? BridgeType.TypeParameter
    ?: (underlying as? BridgeType.Nullable)?.type as? BridgeType.TypeParameter

/**
 * [struct]'s underlying property in C#, the unwrap every C# to Kotlin crossing of a value class
 * starts from. A [hasNullDefault] struct is unwrapped through [valueClassUnderlyingOrThrow], so a
 * `default(V)` throws before anything crosses; [parameter] is its `nameof` target, when it has one.
 */
internal fun BridgeType.ValueClass.underlyingCs(struct: String, parameter: String?): String {
  // ADR-245 decision 7: a CsWinRT enum is its own wire value, cast to its underlying.
  if (csharpEnum) return "(${underlying.forwardPublicCsharpType()})$struct"
  // ADR-245 decision 9: a CsWinRT struct is its ABI bytes; its `default` is a real value.
  if (winrtStruct) return "NugetWinRT.ToBytes($struct)"
  val property: String = underlyingPropertyName.replaceFirstChar { it.uppercase() }
  if (!hasNullDefault()) return "$struct.$property"
  val structName: String = qualifiedName.substringAfterLast('.')
  val explicit: String? = parameter.takeIf { it != VALUE_CLASS_SELF }
  return valueClassUnderlyingOrThrow(struct, property, structName, explicit)
}

/**
 * ADR-245 decision 7: the C# read of the underlying of a non-null [access] that does not refuse
 * `default(V)`: a cast for a CsWinRT enum, its own wire value, else the struct's property.
 * [nullable] lifts it, so a null [access] reads as null.
 */
internal fun BridgeType.ValueClass.csharpUnderlyingAccess(
  access: String,
  nullable: Boolean = false,
): String {
  val lift: String = if (nullable) "?" else ""
  if (csharpEnum) return "(${underlying.forwardPublicCsharpType()}$lift)$access"
  val property: String = underlyingPropertyName.replaceFirstChar { it.uppercase() }
  return "$access$lift.$property"
}

/**
 * The C# value of this value class over its underlying's wire value [raw]: the record struct's
 * constructor, (ADR-245 decision 7) a cast to the CsWinRT enum, which has none, or (decision 9) a
 * CsWinRT struct read from its ABI bytes.
 */
internal fun BridgeType.ValueClass.csharpConstruct(raw: String): String = when {
  csharpEnum -> "($csharpType)($raw)"
  // ADR-245 decision 9: a CsWinRT struct is read from its ABI bytes, never constructed: a mapped
  // struct's fields are not its WinRT ones (`Point` has `_x`), its bytes are.
  winrtStruct -> "NugetWinRT.FromBytes<$csharpType>($raw)"
  else -> "new $csharpType($raw)"
}

/**
 * ADR-245 decision 9: the sentinel [BridgeType.ValueClass.underlyingPropertyName] of a struct,
 * which has no underlying property. Never spelled: every edge reads
 * [BridgeType.ValueClass.winrtStruct] first, and a site that does not would spell a member no
 * struct has, which does not compile.
 */
internal const val WINRT_STRUCT_BYTES: String = "nugetWinRTStructBytes"

/** Kotlin: a struct's ABI bytes, `nugetWinRTBytesOf(adapter, value)` (generated once). */
internal const val WINRT_STRUCT_BYTES_OF: String = "nugetWinRTBytesOf"

/** Kotlin: a struct read from its ABI bytes, `nugetWinRTStructOf(adapter, bytes)` (once). */
internal const val WINRT_STRUCT_OF: String = "nugetWinRTStructOf"

/** Kotlin: the struct's `Metadata` adapter. */
internal fun BridgeType.ValueClass.kotlinStructAdapter(): String = "${kotlinStructType()}.Metadata"

/**
 * Kotlin: the struct's type, a hard-keyword segment of its FQN backticked. `import` (in
 * `windows.media.import`) is a soft keyword, so it stays bare and compiles.
 */
internal fun BridgeType.ValueClass.kotlinStructType(): String =
  qualifiedName.split('.').joinToString(".") { segment -> segment.kotlinIdentifier() }

/**
 * Kotlin: the underlying of the value class [value] (a `?.` read when [nullable]), or a struct's
 * ABI bytes, which it has no property for.
 */
internal fun BridgeType.ValueClass.kotlinUnderlyingOf(value: String, nullable: Boolean): String {
  if (!winrtStruct) {
    return "$value${if (nullable) "?." else "."}${underlyingPropertyName.kotlinIdentifier()}"
  }
  if (!nullable) return "$WINRT_STRUCT_BYTES_OF(${kotlinStructAdapter()}, $value)"
  val bytesOf: String = "$WINRT_STRUCT_BYTES_OF(${kotlinStructAdapter()}, nugetStruct)"
  return "$value?.let { nugetStruct -> $bytesOf }"
}

/** Kotlin: this value class over its underlying [inner], running `init`, or a struct's read. */
internal fun BridgeType.ValueClass.kotlinConstruct(inner: String): String =
  if (winrtStruct) "$WINRT_STRUCT_OF(${kotlinStructAdapter()}, $inner)"
  else "$qualifiedName($inner)"

/**
 * ADR-225: the C# local a value-class struct member copies `this` into, its receiver. A
 * `default(V)` receiver is refused without a `nameof`: it is no parameter the caller passed.
 */
internal const val VALUE_CLASS_SELF: String = "nugetSelf"

/**
 * ADR-235: a position typed with a [ForwardValueClassUnderlying.WIRE] value class (or its nullable
 * form), seen through to its innermost underlying. The plan carries [planned] at the position, so
 * the ABI slot, the preludes, the cleanups and the result read are exactly the underlying's; only
 * the public C# spelling stays [declared], and both halves convert at the edge: C# unwraps the
 * struct before the underlying's own lowering ([csharpUnwrap]) and wraps the read result
 * ([csharpWrap]); Kotlin re-wraps the lowered argument ([kotlinWrap], running each `init` from the
 * innermost out) and unwraps the call's result ([kotlinUnwrap]).
 */
internal data class ForwardValueClassView(val declared: BridgeType) {
  val isNullable: Boolean get() = declared is BridgeType.Nullable

  /** The value classes from the outermost in; a nested value class has more than one. */
  val chain: List<BridgeType.ValueClass>
    get() = generateSequence(declared.unwrapNullable() as BridgeType.ValueClass) { outer ->
      outer.underlying as? BridgeType.ValueClass
    }.toList()

  /** The type the plan carries at this position. */
  val planned: BridgeType
    get() {
      val innermost: BridgeType = chain.last().underlying
      return if (isNullable) BridgeType.Nullable(innermost) else innermost
    }

  fun kotlinWrap(lowered: String): String {
    fun wrap(value: String): String =
      chain.foldRight(value) { valueClass, inner -> valueClass.kotlinConstruct(inner) }
    return if (isNullable) "($lowered)?.let { nugetUnderlying -> ${wrap("nugetUnderlying")} }"
    else wrap(lowered)
  }

  fun kotlinUnwrap(call: String): String {
    // ADR-245 decision 9: a struct has no underlying property; its bytes are written for it.
    return chain.fold("($call)") { outer, valueClass ->
      valueClass.kotlinUnderlyingOf(outer, isNullable)
    }
  }

  /**
   * The struct's underlying. A reference-typed innermost underlying (`byte[]`, a collection, an
   * interface) refuses `default(V)`, whose underlying is a null no non-null Kotlin slot takes, as
   * the String and handle underlyings do; a nullable struct's own null stays null.
   */
  fun csharpUnwrap(value: String, parameter: String? = value): String {
    // ADR-245 decision 9: a struct is the innermost link and a C# struct, so `default` is a real
    // value; the outer links' properties lead to it, and its bytes are what crosses.
    if (chain.last().winrtStruct) {
      val outer: String = chain.dropLast(1).joinToString("") { valueClass ->
        "." + valueClass.underlyingPropertyName.replaceFirstChar { it.uppercase() }
      }
      if (!isNullable) return "NugetWinRT.ToBytes($value$outer)"
      return "($value.HasValue ? NugetWinRT.ToBytes($value.Value$outer) : null)"
    }
    // ADR-245 decision 7: a CsWinRT enum innermost has no property of its own; the struct around
    // it unwraps to the enum, which is cast to its underlying.
    val enum: BridgeType.ValueClass? = chain.last().takeIf { it.csharpEnum }
    val properties: String = chain.filterNot { it.csharpEnum }.joinToString(".") { valueClass ->
      valueClass.underlyingPropertyName.replaceFirstChar { it.uppercase() }
    }
    val innermost: BridgeType = chain.last().underlying
    val arrayLike: Boolean = innermost == BridgeType.ByteArray || innermost is BridgeType.Collection
    val handleLike: Boolean =
        innermost is BridgeType.Interface || innermost is BridgeType.BoundInterface
    val guarded: Boolean = arrayLike || handleLike
    if (!guarded) {
      val read: String = if (isNullable) "($value?.$properties)" else "$value.$properties"
      return enum?.csharpUnderlyingAccess(read, isNullable) ?: read
    }
    val structName: String = chain.first().qualifiedName.substringAfterLast('.')
    if (!isNullable) return valueClassUnderlyingOrThrow(value, properties, structName, parameter)
    val present: String = valueClassUnderlyingOrThrow("$value.Value", properties, structName, parameter)
    return "($value.HasValue ? $present : null)"
  }

  fun csharpWrap(read: String): String {
    fun wrap(value: String): String =
      chain.foldRight(value) { valueClass, inner -> valueClass.csharpConstruct(inner) }
    if (!isNullable) return wrap(read)
    if (read == "null") return read
    val underlying: String = chain.last().underlying.forwardPublicCsharpType()
    return "(($underlying?)($read)) is { } nugetUnderlying ? ${wrap("nugetUnderlying")} : " +
        "(${chain.first().csharpType}?)null"
  }
}

/** ADR-235: the view of this position when it is a [ForwardValueClassUnderlying.WIRE] value class. */
internal fun BridgeType.valueClassViewOrNull(): ForwardValueClassView? {
  val valueClass: BridgeType.ValueClass = unwrapNullable() as? BridgeType.ValueClass ?: return null
  if (valueClass.qualifiedName == "kotlin.Result") return null
  if (valueClass.underlying.valueClassUnderlyingRole() != ForwardValueClassUnderlying.WIRE) {
    return null
  }
  return ForwardValueClassView(this)
}

/**
 * ADR-245 decision 9: the view of a position whose innermost value class is a WinRT struct, the one
 * WIRE view an extension receiver and a `Result` payload take (a user WIRE value class does not).
 */
internal fun BridgeType.winrtStructViewOrNull(): ForwardValueClassView? =
  valueClassViewOrNull()?.takeIf { view -> view.chain.last().winrtStruct }

/** ADR-235: this value class when its underlying is a WIRE one, so it rides that wire as a view. */
internal fun BridgeType.ValueClass.wireOrNull(): BridgeType.ValueClass? =
  takeIf { underlying.valueClassUnderlyingRole() == ForwardValueClassUnderlying.WIRE }

/**
 * ADR-079: a value-class underlying with no in-band null, so a nullable value class over it rides
 * the has-value pair. ADR-234: `Char` is one, on the `char` slot (`ushort` valueOut).
 */
internal fun BridgeType.isHasValueUnderlying(): Boolean =
  this is BridgeType.Primitive || this is BridgeType.Enum || this == BridgeType.Char

/**
 * ADR-228: a generic value class as its own declaration spells it, `Sticker<T>` over its own `T`
 * (or a phantom's plain underlying, or `Bundle<T>` over its `List<T>`): the one type its box/unbox
 * pair and its members' receiver carry for every instantiation, since Kotlin boxes them all as one
 * runtime class. A non-generic value class is its star-projected type.
 */
internal fun ForwardBridgeTypeClassifier.valueClassSelf(cls: KSClassDeclaration): BridgeType? {
  if (cls.typeParameters.isEmpty()) return classify(cls.asStarProjectedType())
  val owner: String = cls.qualifiedName?.asString() ?: return null
  val underlyingParam: KSValueParameter = cls.primaryConstructor?.parameters?.firstOrNull()
    ?: return null
  val name: String = underlyingParam.name?.asString() ?: return null
  val underlying: BridgeType = classify(underlyingParam.type.resolve())
  val parameters: List<String> = cls.typeParameters.map { it.simpleName.asString() }
  return BridgeType.ValueClass(
    qualifiedName = owner,
    underlying = underlying,
    underlyingPropertyName = name,
    csharpType = "${cls.simpleName.asString()}${parameters.joinToString(", ", "<", ">")}",
    typeArguments = parameters.map { BridgeType.TypeParameter(it) },
  )
}

/**
 * The value class's own type parameters its underlying mentions (`T` in `T`, `T?` and `List<T>`):
 * the ones a re-wrap infers. Any other is a phantom, spelled `Nothing`.
 */
internal fun KSClassDeclaration.underlyingTypeParameterNames(): Set<String> {
  val underlying: KSType = primaryConstructor?.parameters?.singleOrNull()?.type?.resolve()
    ?: return emptySet()
  return typeParameters.map { it.simpleName.asString() }
    .filter { name -> underlying.mentionsTypeParameter(name) }
    .toSet()
}

/**
 * A value class over a nullable collection (`MaybeBundle<T>(val items: List<T>?)`) with a box pair:
 * as a nullable collection element it crosses as its box (ADR-226), so `null` and `V(null)` stay
 * apart, and no projection to the nullable collection is ever written.
 */
internal fun BridgeType.isNullableCollectionValueClass(): Boolean {
  val valueClass: BridgeType.ValueClass = this as? BridgeType.ValueClass ?: return false
  val underlying: BridgeType.Nullable =
    valueClass.underlying as? BridgeType.Nullable ?: return false
  return underlying.type is BridgeType.Collection && valueClass.hasErasedCrossing()
}
