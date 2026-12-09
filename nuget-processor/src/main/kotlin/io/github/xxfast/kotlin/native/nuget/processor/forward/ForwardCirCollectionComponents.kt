package io.github.xxfast.kotlin.native.nuget.processor.forward

import io.github.xxfast.kotlin.native.nuget.processor.nonNullStringOrThrow

/**
 * ADR-081: the C# half of "a value-class collection component crosses as its underlying".
 *
 * Both CIR projections ([ForwardCirPlanProjection] for callables, [ForwardCirPropertyProjection]
 * for properties) need the same two per-element steps, so they live here once rather than in two
 * copies that can drift:
 *
 *  - [collectionCreateArgument]: the write side, projecting each component to its underlying
 *    *before* `NugetMarshal.Wrap<T>` is instantiated, so `Wrap<T>` only ever sees a type it already
 *    boxes (`string`, the five wide primitives, or a class carrying `_handle`).
 *  - [collectionComponentRead]: the read side, unwrapping the underlying's box and re-wrapping the
 *    record struct per element.
 *
 * Both take the caller's own `csharpType` projection as a function rather than duplicating it: the
 * two projections each keep a private copy with slightly different error messages.
 *
 * `Select` is spelled fully qualified because `System.Linq` is deliberately *not* among the
 * generated file's usings (`CirTranslator`'s `usings` list), and adding it there would mean
 * threading one more flag through the tracker for a single expression.
 */
private const val SELECT: String = "global::System.Linq.Enumerable.Select"

/**
 * The argument handed to `NugetMarshal.CreateList`/`CreateSet`/`CreateMap` for [name], projected
 * per element when a component is a value class. Returns [name] unchanged otherwise, so every
 * pre-ADR-081 call site keeps its exact previous rendering.
 */
internal fun collectionCreateArgument(
  name: String,
  type: BridgeType.Collection,
  depth: Int = 0,
  // The collection the caller passed, which a refused null element is reported against
  // (`nameof`): [name] itself at depth 0, where it may be a member access (`value.Value`).
  root: String = name.substringBefore('.'),
  csharpType: (BridgeType) -> String,
): String = when (type.kind) {
  CollectionKind.MAP, CollectionKind.MUTABLE_MAP -> {
    val key: BridgeType = requireNotNull(type.key) { "Forward CIR Map input has no key type" }
    val value: BridgeType = requireNotNull(type.value) { "Forward CIR Map input has no value type" }
    if (!key.componentNeedsWireProjection() && !value.componentNeedsWireProjection()) {
      name
    } else {
      // The key and value slots project independently: either side may need the projection.
      val keyType: String = componentWireCsharpType(key, csharpType)
      val valueType: String = componentWireCsharpType(value, csharpType)
      val lambda: String = lambdaParameter(depth)
      val keyWire: String = componentWireExpression("$lambda.Key", key, csharpType, depth, root)
      val valueWire: String =
        componentWireExpression("$lambda.Value", value, csharpType, depth, root)
      // A key that mints a handle (bytes, a struct's bytes, a nested collection) is minted before
      // the value's own guard or nested build runs; a throw there never reaches `CreateMap`, whose
      // fill loop is what releases a pair's handles, so the key is released here.
      val mintsKey: Boolean = keyType == "IntPtr" || keyType == "IntPtr?"
      if (mintsKey && valueWire != "$lambda.Value") {
        val minted = "${lambda}Key"
        val owned = "${lambda}Owned"
        val release: String = if (keyType == "IntPtr") "NugetMapNative.Dispose($minted);"
        else "if ($minted is IntPtr $owned) NugetMapNative.Dispose($owned);"
        "$SELECT($name, $lambda => { $keyType $minted = $keyWire; " +
          "try { return new KeyValuePair<$keyType, $valueType>($minted, $valueWire); } " +
          "catch { $release throw; } })"
      } else {
        "$SELECT($name, $lambda => new KeyValuePair<$keyType, $valueType>($keyWire, $valueWire))"
      }
    }
  }

  else -> {
    val element: BridgeType =
      requireNotNull(type.element) { "Forward CIR collection input has no element type" }
    val lambda: String = lambdaParameter(depth)
    if (!element.componentNeedsWireProjection()) name
    else {
      val projected: String = componentWireExpression(lambda, element, csharpType, depth, root)
      "$SELECT($name, $lambda => $projected)"
    }
  }
}

/**
 * ADR-099: the `Select` lambda parameter for nesting level [depth]. Level 0 keeps the shipped `x`
 * spelling; a nested level needs its own name because C# forbids a lambda parameter that shadows
 * an enclosing one (CS0136).
 */
private fun lambdaParameter(depth: Int): String = if (depth == 0) "x" else "x$depth"

/** ADR-099: the `NugetMarshal` factory that builds [kind]'s native handle. */
private fun collectionFactory(kind: CollectionKind): String = when (kind) {
  CollectionKind.LIST, CollectionKind.MUTABLE_LIST -> "CreateList"
  CollectionKind.MAP, CollectionKind.MUTABLE_MAP -> "CreateMap"
  CollectionKind.SET, CollectionKind.MUTABLE_SET -> "CreateSet"
}

/**
 * One component read out of its native box, as an optional local [declaration] to emit before the
 * read plus the [expression] that produces the component value.
 *
 * ADR-083: only a *nullable* component needs the declaration. Its handle has to be tested against
 * `IntPtr.Zero` and then read, and the handle expression cannot simply be repeated: every
 * `Get`/`KeyAt`/`ValueAt` call mints a fresh `StableRef` on the Kotlin side. A non-nullable
 * component keeps its exact pre-ADR-083 single-expression rendering, with no declaration.
 */
internal class CirComponentRead(val declaration: String?, val expression: String)

/** Reads one component out of its native box: `FromHandle<T>` for an ordinary component, and for a
 *  value class `FromHandle<underlying>` with the record struct reconstructed around it (re-running
 *  the value class's own `init`, per element, exactly as ADR-077 does at ordinary positions).
 *  [local] names the handle local a nullable component needs; it is unused otherwise. */
internal fun collectionComponentRead(
  local: String,
  handle: String,
  component: BridgeType,
  depth: Int = 0,
  csharpType: (BridgeType) -> String,
): CirComponentRead {
  if (component !is BridgeType.Nullable) {
    return CirComponentRead(null, componentReadExpression(handle, component, csharpType, depth))
  }
  // ADR-212: `FromHandle<T>` already returns `default!` on `IntPtr.Zero`, which is `null` for every
  // instantiation a null element can reach; `(T)null` would not compile for an unconstrained `T`.
  // ADR-217: except under `struct, Enum`, where `T?` is `Nullable<T>` and `FromHandle<T>` would
  // read a null element back as the first entry; ADR-198's bare `T?` rule, per element.
  val typeParameter: BridgeType? = component.type
  if (typeParameter is BridgeType.TypeParameter) {
    val read: String =
      if (typeParameter.valueType) "NugetMarshal.FromHandle<${typeParameter.name}?>($handle)"
      else componentReadExpression(handle, typeParameter, csharpType, depth)
    return CirComponentRead(null, read)
  }
  // ADR-083: the null pointer *is* the null component. The cast on the null arm is what gives the
  // conditional a common type when the present arm is a value type (`int`, a record struct).
  val nullArm: String = "(${csharpType(component)})null"
  // A nullable value class over a nullable underlying crossed as its own box handle: the null
  // pointer is `null`, and a live handle unboxes (and is disposed) through the class's own pair.
  val boxed: BridgeType.ValueClass? = component.boxedValueClassComponent()
  if (boxed != null) {
    return CirComponentRead(
      "IntPtr $local = $handle;",
      "$local == IntPtr.Zero ? $nullArm : ${csharpType(boxed)}.NugetUnbox($local)",
    )
  }
  val present: String = componentReadExpression(local, component.type, csharpType, depth)
  return CirComponentRead(
    "IntPtr $local = $handle;",
    "$local == IntPtr.Zero ? $nullArm : $present",
  )
}

/** The non-null half of [collectionComponentRead]: [handle]'s box unwrapped, and re-wrapped when
 *  the component is a value class. */
private fun componentReadExpression(
  handle: String,
  component: BridgeType,
  csharpType: (BridgeType) -> String,
  depth: Int = 0,
): String {
  // ADR-235: a WIRE value class element is read as its bare underlying, then wrapped.
  val wire: BridgeType.ValueClass? = (component as? BridgeType.ValueClass)?.wireOrNull()
  if (wire != null) {
    val read: String = componentReadExpression(handle, wire.underlying, csharpType, depth)
    // ADR-245 decision 9: a CsWinRT struct is read from its bytes, never constructed.
    if (wire.winrtStruct) return "NugetWinRT.FromBytes<${csharpType(wire)}>($read)"
    return "new ${csharpType(wire)}($read)"
  }
  // ADR-099: a nested component's box IS the inner collection's own handle, so the read recurses
  // through the `ReadList`/`ReadSet`/`ReadMap` helpers. They are helpers rather than inlined loops
  // because the shipped read uses fixed local names (`listHandle`, `count`, `result`, `i`) that
  // cannot nest, and because their `finally` makes every inner level leak-free by construction.
  if (component is BridgeType.Collection) {
    return componentCollectionRead(handle, component, csharpType, depth)
  }
  // ROADMAP Phase 4 (ADR-151 amendment): the per-element box IS a StableRef to the `ByteArray`
  // (`nuget_list_get` and the map/set readers all mint one with the same `NugetHandles.retain` that
  // `nuget_bytes_create` uses), so the read is the standalone one, and it disposes that box in its
  // own `finally`. Decided BEFORE `componentWireCsharpType` below, which would otherwise hand this
  // handle to `FromHandle<IntPtr>` -- a spelling that compiles and throws at the first element.
  if (component == BridgeType.ByteArray) return "NugetMarshal.ReadBytes($handle)"
  // ADR-235: an `Instant`/`Duration` element is boxed as its ticks, a `Uuid` as its text.
  if (component == BridgeType.Instant) return instantLiftCs("NugetMarshal.FromHandle<long>($handle)")
  if (component == BridgeType.Duration) return durationLiftCs("NugetMarshal.FromHandle<long>($handle)")
  if (component == BridgeType.Uuid) {
    return "global::System.Guid.Parse(NugetMarshal.FromHandle<string>($handle)!)"
  }
  // ADR-201: the box IS the element's ADR-107 envelope, and `BuildException` disposes it.
  if (component is BridgeType.Throwable) return "NugetErrorNative.BuildException($handle)"
  val wireType: String = componentWireCsharpType(component, csharpType)
  val raw: String = "NugetMarshal.FromHandle<$wireType>($handle)"
  // ADR-097: a bare enum crossed as its int ordinal, so the cast back to the C# enum is the whole
  // of its read projection; `FromHandle<int>` has a real branch, unlike `FromHandle<Mood>`.
  if (component is BridgeType.Enum) return "(${csharpType(component)})$raw"
  if (component !is BridgeType.ValueClass) return raw
  // An enum underlying rides the int-ordinal wire, so the cast back to the C# enum is what makes
  // the record struct's own constructor applicable.
  val argument: String = if (component.underlying is BridgeType.Enum) {
    "(${csharpType(component.underlying)})$raw"
  } else {
    raw
  }
  // ADR-245 decision 7: a CsWinRT enum has no constructor; its wire value is cast to it.
  if (component.csharpEnum) return "(${csharpType(component)})$raw"
  return "new ${csharpType(component)}($argument)"
}

/** The static C# type actually crossing the wire for [component]: the value class's underlying
 *  (`int` for an enum underlying), `int` for a bare enum (ADR-097), or the component's own public
 *  type. ADR-083: a nullable component rides the nullable spelling of that same wire type
 *  (`string?`, `int?`). */
private fun componentWireCsharpType(
  component: BridgeType,
  csharpType: (BridgeType) -> String,
): String {
  // ADR-099: a nested collection crosses as its own native handle, in the same pointer-shaped slot
  // every other component already uses.
  if (component is BridgeType.Collection) return "IntPtr"
  val suffix: String = if (component is BridgeType.Nullable) "?" else ""
  // ROADMAP Phase 4 (ADR-151 amendment): a bytes component crosses as its own handle, in the same
  // pointer-shaped slot. The nullable spelling is `IntPtr?` rather than `IntPtr` with a zero
  // sentinel, and that is load-bearing: `Wrap<IntPtr>(IntPtr.Zero)` reports `owned = true` and the
  // fill loop would then call `Dispose(IntPtr.Zero)`, whose non-nullable `COpaquePointer` export
  // takes the host process down. `Wrap<IntPtr?>(null)` returns at its `value == null` guard with
  // `owned = false` instead, and a present value still reaches the `IntPtr` branch through
  // `Nullable.GetUnderlyingType`.
  if (component.unwrapNullable() == BridgeType.ByteArray) return "IntPtr$suffix"
  // ADR-201 amendment: an input `Throwable` component crosses as its managed-exception text.
  if (component.boxedValueClassComponent() != null) return csharpType(component)
  if (component.unwrapNullable() is BridgeType.Throwable) return "string$suffix"
  // ADR-235: the parameter wires, ticks for `Instant`/`Duration` and text for `Uuid`.
  val narrow: BridgeType = component.unwrapNullable()
  if (narrow == BridgeType.Instant || narrow == BridgeType.Duration) return "long$suffix"
  if (narrow == BridgeType.Uuid) return "string$suffix"
  if (component.componentEnum() != null) return "int$suffix"
  val valueClass: BridgeType.ValueClass =
    component.componentValueClass() ?: return csharpType(component)
  // ADR-235: a WIRE value class element crosses on its underlying's wire.
  if (valueClass.wireOrNull() != null) {
    val underlying: BridgeType = valueClass.underlying
    return componentWireCsharpType(
      if (component is BridgeType.Nullable) BridgeType.Nullable(underlying) else underlying,
      csharpType,
    )
  }
  return if (valueClass.underlying is BridgeType.Enum) "int$suffix"
  else "${csharpType(valueClass.underlying)}$suffix"
}

/** One outgoing component projected to its wire value: `x.Value`, `(int)x.Mood`, `x.Patient`,
 *  (ADR-097) `(int)x` for a bare enum, and (ADR-083) their `?.`-lifted forms when the component is
 *  nullable. */
private fun componentWireExpression(
  access: String,
  component: BridgeType,
  csharpType: (BridgeType) -> String,
  depth: Int = 0,
  root: String = access,
): String {
  // ADR-099: the inner collection is built by the *same* factory the outer one uses, one level
  // down, and its handle is the component's wire value. Arbitrary depth is this one arm.
  if (component is BridgeType.Collection) {
    val factory: String = collectionFactory(component.kind)
    val argument: String =
      collectionCreateArgument(access, component, depth + 1, root, csharpType)
    return "NugetMarshal.$factory($argument)"
  }
  // ROADMAP Phase 4 (ADR-151 amendment): one `nuget_bytes_create` handle per element, minted here
  // and owned by this call site -- `Wrap` reports `owned = true` for it and the fill loop disposes
  // it right after `Add`/`Put` has dereferenced it into the Kotlin container. The nullable arm
  // projects `IntPtr?` so a null element never becomes an owned zero handle (see
  // [componentWireCsharpType]).
  if (component.unwrapNullable() == BridgeType.ByteArray) {
    return if (component is BridgeType.Nullable) {
      "$access == null ? (IntPtr?)null : NugetMarshal.CreateBytes($access)"
    } else {
      "NugetMarshal.CreateBytes($access)"
    }
  }
  // ADR-201 amendment: the parameter encoding, per element; a null element stays the null text.
  if (component.unwrapNullable() is BridgeType.Throwable) {
    return managedExceptionTextCs(access, nullable = component is BridgeType.Nullable)
  }
  // ADR-235: an `Instant`/`Duration` element crosses as its ticks, a `Uuid` as its text.
  val narrow: BridgeType = component.unwrapNullable()
  if (narrow == BridgeType.Instant || narrow == BridgeType.Duration) {
    val ticks: String = if (narrow == BridgeType.Instant) "UtcTicks" else "Ticks"
    return if (component is BridgeType.Nullable) {
      "$access == null ? (long?)null : $access.Value.$ticks"
    } else {
      "$access.$ticks"
    }
  }
  if (narrow == BridgeType.Uuid) {
    return if (component is BridgeType.Nullable) "$access?.ToString()" else "$access.ToString()"
  }
  if (component.componentEnum() != null) {
    return if (component is BridgeType.Nullable) {
      "$access == null ? (int?)null : (int)$access.Value"
    } else {
      "(int)$access"
    }
  }
  // A non-null `String` element is read through the null guard, reported against the collection
  // the caller passed: a null element used to reach Kotlin and surface as its
  // `NullPointerException`. A `String?` element is a legitimate null and passes through.
  if (component == BridgeType.String) return nonNullStringOrThrow(access, root)
  // ADR-245 slice 5: a non-null bound element too, so a null never reaches Kotlin's element cast
  // (the COM wire's `Give` refuses one the same way at a direct position, decision 4).
  if (component is BridgeType.BoundInterface) return nonNullStringOrThrow(access, root)
  if (component.boxedValueClassComponent() != null) return access
  val valueClass: BridgeType.ValueClass = component.componentValueClass() ?: return access
  val property: String = valueClass.underlyingPropertyName.replaceFirstChar { it.uppercase() }
  // ADR-235: a WIRE value class element is unwrapped, then projected as its bare underlying.
  if (valueClass.wireOrNull() != null) {
    // A reference-typed underlying refuses `default(V)` in the unwrap itself, as above.
    val view = ForwardValueClassView(component)
    val underlying: BridgeType = view.chain.last().underlying
    // ADR-245 decision 9: a nullable struct's bytes are minted from its present value only, read
    // once; the bytes arm's `== null` test would read them twice, through a nullable C# cannot see.
    if (view.isNullable && view.chain.last().winrtStruct) {
      val present: String =
        ForwardValueClassView(component.unwrapNullable()).csharpUnwrap("$access.Value", null)
      return "$access.HasValue ? NugetMarshal.CreateBytes($present) : (IntPtr?)null"
    }
    return componentWireExpression(
      view.csharpUnwrap(access, parameter = null),
      if (view.isNullable) BridgeType.Nullable(underlying) else underlying,
      csharpType, depth, root,
    )
  }
  val isEnum: Boolean = valueClass.underlying is BridgeType.Enum
  // A String or handle underlying refuses `default(V)` in the unwrap itself: the element sits in
  // a `Select` lambda, so there is no parameter to name, and `CreateList`/`CreateSet`/`CreateMap`
  // dispose the half-built container when the throw unwinds through them.
  if (component !is BridgeType.Nullable) {
    return if (isEnum) "(int)$access.$property" else valueClass.underlyingCs(access, null)
  }
  // A `Nullable<T>` of a record struct still projects its underlying through `?.`; the enum
  // ordinal needs the explicit conditional because the `(int)` cast is not itself lifted. A
  // guarded underlying keeps null as null and refuses only a PRESENT default.
  return when {
    // ADR-245 decision 7: the lifted cast keeps a null element null.
    valueClass.csharpEnum -> "(${valueClass.underlying.forwardPublicCsharpType()}?)$access"
    isEnum -> "$access == null ? (int?)null : (int)$access.Value.$property"
    valueClass.hasNullDefault() ->
      "$access.HasValue ? ${valueClass.underlyingCs("$access.Value", null)} : null"

    else -> "$access?.$property"
  }
}

/**
 * A nullable value class whose underlying can itself be null (`Nick?` over `String?`, a closed
 * `Sticker<String?>?`), as a collection component. Projecting it to its underlying would send
 * `null` and `Nick(null)` as the same null pointer, so it crosses as the value class's own box
 * handle instead: the null pointer is `null`, a live handle is the boxed value. Only a class with
 * the ADR-228 box/unbox pair qualifies; `null` otherwise.
 */
internal fun BridgeType.boxedValueClassComponent(): BridgeType.ValueClass? {
  val valueClass: BridgeType.ValueClass =
    (this as? BridgeType.Nullable)?.type as? BridgeType.ValueClass ?: return null
  return valueClass.takeIf { it.underlying is BridgeType.Nullable && it.hasErasedCrossing() }
}

/** The value class a component projects through, seeing past ADR-083's nullable spelling; `null`
 *  when the component needs no value-class projection at all. */
internal fun BridgeType.componentValueClass(): BridgeType.ValueClass? = when (this) {
  is BridgeType.ValueClass -> this
  is BridgeType.Nullable -> type as? BridgeType.ValueClass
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
  is BridgeType.TypeParameter,
    -> null
}

/** ADR-097: the bare enum a component projects through, seeing past ADR-083's nullable spelling;
 *  `null` when the component is not a bare enum. A value class *over* an enum is not this: it
 *  keeps ADR-081's own projection, which additionally reconstructs the record struct. */
internal fun BridgeType.componentEnum(): BridgeType.Enum? = when (this) {
  is BridgeType.Enum -> this
  is BridgeType.Nullable -> type as? BridgeType.Enum
  BridgeType.Unit,
  is BridgeType.Primitive,
  BridgeType.Char,
  BridgeType.String,
  BridgeType.Instant,
  BridgeType.Duration,
  is BridgeType.Throwable,
  BridgeType.Uuid,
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
  is BridgeType.TypeParameter,
    -> null
}

/** ADR-081/097: whether a component crosses as something other than itself, and therefore needs a
 *  per-element projection on both sides of the seam. ADR-099: a nested collection needs one only
 *  when something *inside* it does: the Kotlin side boxes the inner container object as-is. */
internal fun BridgeType.componentNeedsProjection(): Boolean = when {
  // A nullable value class over a nullable underlying crosses as its own box handle, untouched.
  boxedValueClassComponent() != null -> false
  componentValueClass() != null || componentEnum() != null -> true
  // ADR-201: a Throwable crosses as its envelope, never as itself.
  unwrapNullable() is BridgeType.Throwable -> true
  // ADR-235: an `Instant`, `Duration` or `Uuid` crosses as its ticks or text.
  unwrapNullable() == BridgeType.Instant || unwrapNullable() == BridgeType.Duration ||
      unwrapNullable() == BridgeType.Uuid -> true
  this is BridgeType.Collection -> element?.componentNeedsProjection() == true ||
      key?.componentNeedsProjection() == true || value?.componentNeedsProjection() == true

  else -> false
}

/**
 * ADR-099: the C# write side's stronger form of [componentNeedsProjection]. A nested collection
 * always needs a `Select` at the call site, whatever its own components do, because the wire value
 * is a handle this call site has to mint. The Kotlin raising side keeps the weaker predicate: it
 * hands the inner container over untouched unless a leaf converts.
 */
private fun BridgeType.componentNeedsWireProjection(): Boolean =
  this is BridgeType.Collection || unwrapNullable() == BridgeType.ByteArray ||
      // A non-null `String` crosses as itself, but its read is the null guard.
      this == BridgeType.String || componentNeedsProjection() ||
      // ADR-245 slice 5: and so is a non-null bound element's.
      this is BridgeType.BoundInterface

/**
 * ADR-099, read side: one nested component read back through the `ReadList`/`ReadSet`/`ReadMap`
 * helper for its kind, with the inner component's own read as the per-element lambda.
 * `.AsReadOnly()` is appended for the immutable `LIST` kind so an inner list matches the outer's
 * shipped rendering.
 *
 * ADR-119 also reads a suspend member's *top-level* collection result through it (depth 0): the
 * awaited handle arrives inside a callback closure, where the shipped inline loop's fixed local
 * names would collide with the closure's own, and the `finally` is exactly the leak guard that
 * position needs.
 */
internal fun componentCollectionRead(
  handle: String,
  component: BridgeType.Collection,
  csharpType: (BridgeType) -> String,
  depth: Int = 0,
): String {
  val inner: Int = depth + 1
  return when (component.kind) {
    CollectionKind.LIST, CollectionKind.MUTABLE_LIST, CollectionKind.SET,
    CollectionKind.MUTABLE_SET,
      -> {
      val element: BridgeType =
        requireNotNull(component.element) { "Forward CIR nested collection has no element type" }
      // Issue #610 / ADR-243: a read-only list of handles is a `KotlinList<T>` that owns them.
      val owned: Boolean = component.isOwnedHandleList()
      val helper: String =
        if (component.kind == CollectionKind.SET || component.kind == CollectionKind.MUTABLE_SET) {
          "ReadSet"
        } else if (owned) {
          "ReadOwnedList"
        } else {
          "ReadList"
        }
      val lambda: String =
        componentReadLambda("h$inner", "elementHandle$inner", element, csharpType, inner)
      val suffix: String = if (component.kind == CollectionKind.LIST && !owned) ".AsReadOnly()" else ""
      "NugetMarshal.$helper<${csharpType(element)}>($handle, $lambda)$suffix"
    }

    CollectionKind.MAP, CollectionKind.MUTABLE_MAP -> {
      val key: BridgeType =
        requireNotNull(component.key) { "Forward CIR nested Map has no key type" }
      val value: BridgeType =
        requireNotNull(component.value) { "Forward CIR nested Map has no value type" }
      val readKey: String =
        componentReadLambda("k$inner", "keyHandle$inner", key, csharpType, inner)
      val readValue: String =
        componentReadLambda("v$inner", "valueHandle$inner", value, csharpType, inner)
      val keyType: String = csharpType(key)
      val valueType: String = csharpType(value)
      "NugetMarshal.ReadMap<$keyType, $valueType>($handle, $readKey, $readValue)"
    }
  }
}

/** One `Func<IntPtr, T>` handed to a `Read*` helper. Block-bodied when the component carries a
 *  declaration (ADR-083's nullable read), expression-bodied otherwise. */
private fun componentReadLambda(
  parameter: String,
  local: String,
  component: BridgeType,
  csharpType: (BridgeType) -> String,
  depth: Int,
): String {
  val read: CirComponentRead =
    collectionComponentRead(local, parameter, component, depth, csharpType)
  if (read.declaration == null) return "static $parameter => ${read.expression}"
  return "static $parameter => { ${read.declaration} return ${read.expression}; }"
}

/**
 * ADR-226: a nullable value class at an ordinary position whose underlying can itself be null
 * (`Nick?`, `TreatCount?`, a closed `Sticker<String?>?`, an own-`T` `Sticker<T>?`) crosses as the
 * value class's own box handle: the null pointer is `null`, a live handle is the boxed value, so
 * `null` and `Nick(null)` stay apart. Rewritten here, once, into ADR-228's value-class `T` box, so
 * every position (parameter, result, property, constructor, receiver) inherits the `Wrap<T>` /
 * `FromHandle<T>` wire. An own `T : Any` takes the same box: its null is the null pointer either
 * way. Returns [this] unchanged for every other type.
 */
internal fun BridgeType.asValueClassBoxHandle(): BridgeType {
  val valueClass: BridgeType.ValueClass =
    (this as? BridgeType.Nullable)?.type as? BridgeType.ValueClass ?: return this
  if (valueClass.qualifiedName == "kotlin.Result" || !valueClass.hasErasedCrossing()) return this
  val underlying: BridgeType = valueClass.underlying
  if (underlying !is BridgeType.Nullable && underlying !is BridgeType.TypeParameter) return this
  return BridgeType.Nullable(
    BridgeType.TypeParameter(
      name = valueClass.csharpType,
      boundQualifiedName = valueClass.kotlinBoxSpelling(),
      valueType = true,
      valueClass = true,
    ),
  )
}

/**
 * ADR-234: [asValueClassBoxHandle] at a property, where a NON-null value class over a nullable
 * underlying (`TreatCount`, `MaybeMonogram`, `Nick`) takes the same box too: the property route has
 * no has-value pair for an underlying's own null, and the box carries it in-band.
 */
internal fun BridgeType.asPropertyValueClassBoxHandle(): BridgeType {
  val valueClass: BridgeType.ValueClass = this as? BridgeType.ValueClass
    ?: return asValueClassBoxHandle()
  if (valueClass.underlying !is BridgeType.Nullable) return this
  val boxed: BridgeType = BridgeType.Nullable(valueClass).asValueClassBoxHandle()
  return if (boxed is BridgeType.Nullable && boxed.type is BridgeType.TypeParameter) boxed.type
  else this
}

/**
 * ADR-226: the Kotlin spelling a value class box is cast back to: closed arguments spelled, an
 * own `T` as its erased bound (the explicit argument the call passes), anything unspellable `*`.
 */
private fun BridgeType.ValueClass.kotlinBoxSpelling(): String {
  if (typeArguments.isEmpty()) return qualifiedName
  return typeArguments.joinToString(", ", "$qualifiedName<", ">") { argument ->
    argument.kotlinArgumentSpelling() ?: "*"
  }
}

private fun BridgeType.kotlinArgumentSpelling(): String? = when (this) {
  BridgeType.String -> "kotlin.String"
  BridgeType.Char -> "kotlin.Char"
  is BridgeType.Primitive -> "kotlin.${kind.simpleKotlinName()}"
  is BridgeType.Enum -> qualifiedName
  is BridgeType.Nullable -> type.kotlinArgumentSpelling()?.let { "$it?" }
  // An own `T` is the explicit argument the call site passes: its erased bound.
  is BridgeType.TypeParameter -> boundQualifiedName ?: "kotlin.Any"
  is BridgeType.ValueClass -> if (typeArguments.isEmpty()) qualifiedName else null
  BridgeType.Unit,
  BridgeType.Instant,
  BridgeType.Duration,
  is BridgeType.Throwable,
  BridgeType.Uuid,
  is BridgeType.ObjectHandle, is BridgeType.DataValue,
  is BridgeType.Interface,
  is BridgeType.BoundInterface,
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
    -> null
}

/**
 * ADR-226: `Int?` and other nullable primitives, an underlying with no in-band null. ADR-234: and
 * `Char?`, which ADR-098 part C already fans out to the same has-value pair.
 */
internal fun BridgeType.isNullablePrimitive(): Boolean =
  this is BridgeType.Nullable && (type is BridgeType.Primitive || type == BridgeType.Char)
