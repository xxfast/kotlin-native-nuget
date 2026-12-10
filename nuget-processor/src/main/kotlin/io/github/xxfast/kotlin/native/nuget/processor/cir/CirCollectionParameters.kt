package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.nonNullStringOrThrow
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSValueParameter
import io.github.xxfast.kotlin.native.nuget.processor.csharpParameterName
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgeTypeClassifier
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardAsyncSlots
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardLegacyParameterShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardAsyncArguments
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardAsyncRegistration
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardAsyncCallbackCleanup
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardAsyncCallbackHandOver
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardLegacyNames
import io.github.xxfast.kotlin.native.nuget.processor.forward.managedExceptionTextCs
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyNullableScalarArgument
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyOptionalArgument
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyParameterShapes
import io.github.xxfast.kotlin.native.nuget.processor.forward.isLegacyDefaulted
import io.github.xxfast.kotlin.native.nuget.processor.forward.BridgeType
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpDelegateHandle
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpGive
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpGiveNullable
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpReleaseUnsent
import io.github.xxfast.kotlin.native.nuget.processor.freshName
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardPublicCsharpType
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyCollectionCreate
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyParameterShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.simpleKotlinName
import io.github.xxfast.kotlin.native.nuget.processor.forward.unwrapNullable

/**
 * ADR-114: the C# half of a collection parameter on a legacy Flow/StateFlow or suspend route.
 *
 * The ownership model is the ordinary synchronous route's, unchanged, moved one lexical level
 * inwards: the wire container is built immediately before the native call and disposed in a
 * `finally` immediately after it returns. That is safe on these routes only because the Kotlin
 * export copies the container out *before* `scope.launch` (see `legacyLoweringStatement`), so no
 * coroutine, callback or cancellation path can ever observe the handle.
 *
 * The native call itself lives inside a closure on every one of these routes (the collect
 * delegate, the `.Value` read lambda, the `MutableStateFlow` write lambda) or inside the async
 * method body, so the create/dispose pair is emitted around whichever of those makes the call.
 */
internal val CirParameter.nativeArgument: String
  get() = when {
    // ADR-122: a borrowed handle (`observation._handle`), passed straight through with no
    // call-scoped allocation, so it deliberately does not reach the create/dispose block below.
    nativeArgumentExpression != null -> nativeArgumentExpression
    collectionCreate != null -> collectionHandleLocal
    else -> name
  }

/**
 * The C# local a [CirParameter.collectionCreate] is built into and disposed from. Apart from
 * [nativeArgument] because an `Optional` collection passes `tags.HasValue, tagsHandle`.
 */
internal val CirParameter.collectionHandleLocal: String
  get() = collectionHandle ?: "${name}Handle"

/**
 * The `DllImport` slots these parameters occupy, in order. Issue #299: a nullable scalar on a
 * legacy route takes two (`bool xHasValue, int x`), matching its two [nativeArgument]s; every
 * other parameter takes the one slot it is.
 */
internal fun List<CirParameter>.nativeImportParameters(): List<CirParameter> =
  flatMap { parameter ->
    // ADR-210: a suspend lambda's flat thunk and key slots, in the planner's order.
    parameter.nativeSlots?.let { slots ->
      return@flatMap slots.map { slot -> CirParameter(slot, "IntPtr") }
    }
    if (parameter.hasValueSlot == null && parameter.isSetSlot == null) {
      return@flatMap listOf(parameter)
    }
    // ADR-164 rule 2: an `Optional<T?>` parameter's `IsSet` slot leads its own nullable wire.
    listOfNotNull(
      parameter.isSetSlot?.let { slot -> CirParameter(slot, "bool") },
      parameter.hasValueSlot?.let { slot -> CirParameter(slot, "bool") },
      CirParameter(parameter.name, parameter.nativeType),
    )
  }

/**
 * Every name these parameters already occupy in a wrapper method's scope: the parameters
 * themselves (without a verbatim `@`) and the wire-handle locals built for them. A renderer's own
 * locals mint against this with `freshName`, so they move off a user parameter rather than
 * colliding with it.
 */
internal fun List<CirParameter>.localScopeNames(): MutableSet<String> =
  (map { parameter -> parameter.name.removePrefix("@") } +
      filter { parameter -> parameter.collectionCreate != null }
        .map { parameter -> parameter.collectionHandleLocal } +
      mapNotNull { parameter -> parameter.boundTransfer?.local }).toMutableSet()

/** Whether any parameter needs a wire handle built before the native call. */
internal fun List<CirParameter>.hasCollectionHandles(): Boolean =
  any { it.collectionCreate != null || it.asyncKeyLocal != null || it.boundTransfer?.local != null }

/**
 * ADR-245 decision 4 on the legacy `suspend` route: every bound transfer handle (the receiver's
 * included) moves out of the call expression into a local [collectionScopedCall] owns, so a later
 * argument that throws (`name ?? throw`, inline in the same call) frees the handle Kotlin never
 * received.
 */
internal fun CirMethod.hoistingBoundTransfers(): CirMethod {
  val all: List<CirParameter> = listOfNotNull(asyncReceiver) + parameters
  if (all.none { parameter -> parameter.boundTransfer != null }) return this
  val taken: MutableSet<String> = all.localScopeNames()
  return copy(
    asyncReceiver = asyncReceiver?.hoistedBoundTransfer(taken),
    parameters = parameters.map { parameter -> parameter.hoistedBoundTransfer(taken) },
  )
}

/**
 * The legacy `Flow`/`StateFlow`/`SharedFlow` routes' twin of [CirMethod.hoistingBoundTransfers]:
 * applied where the translator spells the call arguments, because those routes bake them into the
 * member's body before any renderer runs. Every call site on those routes goes through
 * [collectionScopedCall], which declares, gives, hands over and frees the hoisted local.
 */
internal fun List<CirParameter>.hoistingBoundTransfers(): List<CirParameter> {
  if (none { parameter -> parameter.boundTransfer != null }) return this
  val taken: MutableSet<String> = localScopeNames()
  return map { parameter -> parameter.hoistedBoundTransfer(taken) }
}

private fun CirParameter.hoistedBoundTransfer(taken: MutableSet<String>): CirParameter {
  val transfer: CirBoundTransfer = boundTransfer ?: return this
  val local: String = freshName("${name.removePrefix("@")}Handle", taken).also { taken += it }
  return copy(nativeArgumentExpression = local, boundTransfer = transfer.copy(local = local))
}

/**
 * The native call [call] wrapped in create-then-`finally`-dispose for every collection parameter,
 * as a block-bodied lambda or statement block at [indent]. Returns null when nothing needs a
 * handle, so every existing call site keeps its exact previous single-expression rendering.
 */
internal fun List<CirParameter>.collectionScopedCall(
  indent: String,
  call: String,
  returns: Boolean = true,
): List<String>? {
  val handles: List<CirParameter> = filter { it.collectionCreate != null }
  // ADR-210: a suspend lambda's key is C#'s until the native call has returned. It is registered
  // inside the `try`, zeroed as the statement after the call (the Kotlin holder owns it from
  // there) and unregistered in the `finally`, where a zero key is a no-op: so a later argument
  // that throws, a second registration that throws and a P/Invoke that throws before reaching
  // Kotlin all release every key registered so far.
  val keys: List<CirParameter> = filter { it.asyncKeyLocal != null }
  // ADR-245 decision 4: a hoisted bound transfer handle, the same hand-over over a GCHandle.
  val transfers: List<CirBoundTransfer> = mapNotNull { parameter ->
    parameter.boundTransfer?.takeIf { transfer -> transfer.local != null }
  }
  if (handles.isEmpty() && keys.isEmpty() && transfers.isEmpty()) return null
  // A returning call holds its result across the hand-over (the Flow-return route's shape).
  val handsOver: Boolean = returns && (keys.isNotEmpty() || transfers.isNotEmpty())
  val body: String = when {
    handsOver -> "var nugetResult = $call;"
    returns -> "return $call;"
    else -> "$call;"
  }
  return buildList {
    add("$indent{")
    // Every handle is declared zero ahead of the `try` and built inside it, so a later build that
    // throws (a null element, a second `Wrap<T>`) still reaches the `finally` that frees the
    // earlier ones. A box's `owned` flag is declared here too, for the `finally` to read.
    handles.forEach { parameter ->
      add("$indent    IntPtr ${parameter.collectionHandleLocal} = IntPtr.Zero;")
      parameter.boxOwnedLocal?.let { owned -> add("$indent    bool $owned = false;") }
    }
    keys.forEach { parameter -> add("$indent    IntPtr ${parameter.asyncKeyLocal} = IntPtr.Zero;") }
    transfers.forEach { transfer -> add("$indent    IntPtr ${transfer.local} = IntPtr.Zero;") }
    add("$indent    try")
    add("$indent    {")
    handles.forEach { parameter ->
      val create: String = requireNotNull(parameter.collectionCreate).let { create ->
        val owned: String = parameter.boxOwnedLocal ?: return@let create
        create.replace("out bool $owned", "out $owned")
      }
      add("$indent        ${parameter.collectionHandleLocal} = $create;")
    }
    keys.forEach { parameter ->
      add("$indent        ${parameter.asyncKeyLocal} = ${parameter.asyncKeyRegister};")
    }
    transfers.forEach { transfer -> add("$indent        ${transfer.local} = ${transfer.give};") }
    add("$indent        $body")
    keys.forEach { parameter ->
      add("$indent        ${forwardAsyncCallbackHandOver(requireNotNull(parameter.asyncKeyLocal))}")
    }
    // Kotlin owns the handle once the call has returned; zeroed, the `finally` leaves it alone.
    transfers.forEach { transfer -> add("$indent        ${transfer.local} = IntPtr.Zero;") }
    if (handsOver) add("$indent        return nugetResult;")
    add("$indent    }")
    add("$indent    finally")
    add("$indent    {")
    // ADR-114 amendment: a null collection's handle is `IntPtr.Zero`, and `nuget_dispose` takes a
    // non-null pointer. Unconditional, as the sync route's guard is: a real handle is never zero.
    handles.forEach { parameter ->
      val handle: String = parameter.collectionHandleLocal
      // ADR-214: a boxed `T` disposes only a box `Wrap<T>` minted; a borrowed wrapper's own handle
      // is kept alive past the call instead (ADR-187).
      val owned: String? = parameter.boxOwnedLocal
      if (owned != null) {
        add("$indent        if ($owned) NugetMarshal.Dispose($handle);")
        add("$indent        else GC.KeepAlive(${parameter.keepAlive ?: parameter.name});")
        return@forEach
      }
      add("$indent        if ($handle != IntPtr.Zero) NugetMarshal.Dispose($handle);")
    }
    keys.forEach { parameter ->
      add("$indent        ${forwardAsyncCallbackCleanup(requireNotNull(parameter.asyncKeyLocal))}")
    }
    transfers.forEach { transfer ->
      add("$indent        ${transfer.wire.csharpReleaseUnsent(requireNotNull(transfer.local))}")
    }
    add("$indent    }")
    add("$indent}")
  }
}

/**
 * The C# parameters of a legacy Flow/StateFlow or suspend member: the public signature takes the
 * collection, the `DllImport` takes the `IntPtr` handle it is projected to. `CirParameter` already
 * carried that split for enum parameters (`Mood` public, `int` native), so the two halves need no
 * model change beyond the create expression.
 *
 * Registering the kind with [tracker] is not optional: it is what emits the `NugetListNative` /
 * `NugetSetNative` / `NugetMapNative` classes the create call binds to. These members carry no
 * `ForwardCallablePlan`, so `trackPlan` never sees them.
 */
internal fun legacyRouteParameters(
  parameters: List<KSValueParameter>,
  classifier: ForwardBridgeTypeClassifier,
  tracker: CollectionHelperTracker,
  // ADR-164 on the legacy routes: [ForwardCallablePlanCatalog.legacyDefaultFlags] for the member.
  defaults: List<Boolean> = emptyList(),
  // ...and, for a `suspend` member only, [ForwardCallablePlanCatalog.legacySuspendSiblingArities].
  siblingArities: Set<Int> = emptySet(),
): List<CirParameter> {
  val names: ForwardLegacyNames = legacyCsharpNames(parameters, classifier, defaults)
  val optional: List<Boolean> = legacyCsharpDefaults(names.shapes, siblingArities)
  return parameters.mapIndexed { index, param ->
    legacyRouteParameter(
      (param.name?.asString() ?: "_").csharpParameterName(),
      param.type.resolve(),
      index, names.shapes[index], tracker, names, optional[index],
    )
  }
}

/**
 * ADR-164 rule 5 plus the legacy CS0121 guard: per parameter, whether its widened C# form also
 * gets a C# default (`= null` / `= default`). Only when every later parameter does too (C# puts
 * optionals last), and never at or before an arity a same-name `suspend` sibling stops at: with
 * the trailing `CancellationToken` both would bind that call, so the parameter there stays
 * required-but-nullable, which is what keeps `CountAsync()` resolving to `count()`.
 */
private fun legacyCsharpDefaults(
  shapes: List<ForwardLegacyParameterShape>,
  siblingArities: Set<Int>,
): List<Boolean> {
  val required: List<Int> = shapes.indices.filter { index ->
    !shapes[index].isLegacyDefaulted || index in siblingArities
  }
  val last: Int = required.maxOrNull() ?: -1
  return shapes.indices.map { index -> shapes[index].isLegacyDefaulted && index > last }
}

/**
 * ADR-238: an extension receiver [type] as the leading legacy-route parameter [name], slot zero of
 * its own name set, through the declared parameters' own lowering.
 */
internal fun legacyReceiverParameter(
  name: String,
  type: KSType,
  classifier: ForwardBridgeTypeClassifier,
  tracker: CollectionHelperTracker,
): CirParameter {
  val shape: ForwardLegacyParameterShape = classifier.legacyParameterShape(type)
  val names = ForwardLegacyNames(listOf(name), listOf(shape), csharp = true)
  return legacyRouteParameter(name, type, 0, shape, tracker, names, optional = false)
}

/**
 * [ForwardLegacyNames] for a legacy member's parameters in their C# spelling, which is what the
 * `DllImport` declares its slots under. The translators read the fixed `scopeHandle` / `userData`
 * slot names off this same instance, so a user parameter spelled like either keeps its name.
 */
internal fun legacyCsharpNames(
  parameters: List<KSValueParameter>,
  classifier: ForwardBridgeTypeClassifier,
  defaults: List<Boolean> = emptyList(),
): ForwardLegacyNames = ForwardLegacyNames(
  parameters.map { param -> (param.name?.asString() ?: "_").csharpParameterName() },
  classifier.legacyParameterShapes(parameters, defaults),
  csharp = true,
)

/**
 * The C# parameter of legacy-route slot [index] of [names], spelled [name], of [declared] type.
 * ADR-238: an extension receiver is lowered here too, as slot zero.
 */
internal fun legacyRouteParameter(
  name: String,
  declared: KSType,
  index: Int,
  shape: ForwardLegacyParameterShape,
  tracker: CollectionHelperTracker,
  names: ForwardLegacyNames,
  optional: Boolean,
): CirParameter {
  return when (shape) {
    is ForwardLegacyParameterShape.Marshalled -> {
      tracker.trackCollection(shape.type)
      // ADR-114 amendment: a nullable collection is public `IReadOnlyList<T>?`, `null` crossing as
      // `IntPtr.Zero`; a defaulted one is `Optional<IReadOnlyList<T>?>` over a leading `IsSet`
      // slot.
      val public: String = shape.type.forwardPublicCsharpType()
      val type: String = if (shape.nullable) "$public?" else public
      val handle: String = requireNotNull(names.handleLocals[index])
      CirParameter(
        name,
        type = if (shape.optional) "global::Kotlin.Native.Interop.KotlinOptional<$type>" else type,
        nativeType = "IntPtr",
        isReferenceType = !shape.optional,
        collectionCreate = legacyCollectionCreate(
          if (shape.optional) "$name.Value" else name,
          shape.type,
          shape.nullable,
        ),
        nativeArgumentExpression = if (shape.optional) "$name.HasValue, $handle" else null,
        defaultValue = if (optional && shape.optional) "default" else null,
        isSetSlot = names.isSetSlots[index],
        collectionHandle = handle,
      )
    }

    // ADR-122: the public type is the mapped C# spelling the return and property routes on this
    // same class already use, and the native argument is the `internal IntPtr _handle` the wrapper
    // (or, for a sealed arm, the base it inherits from) already declares. Nothing is allocated
    // here, so nothing is disposed here either.
    // ADR-164 on the legacy routes: a widened handle default is this same nullable wire, null
    // meaning unset; an already-nullable one is `Optional<T?>` over a leading `IsSet` slot.
    is ForwardLegacyParameterShape.Handle -> {
      // Issue #365: a nullable handle is public `T?`, `null` crossing as `IntPtr.Zero`.
      val type: String = if (shape.nullable) {
        BridgeType.Nullable(shape.type).forwardPublicCsharpType()
      } else {
        shape.type.forwardPublicCsharpType()
      }
      // ADR-242: a value holds no handle, so `Wrap<T>` mints one through its `NugetBox` (owned,
      // released once the extern returns), exactly as an interface parameter is wrapped (ADR-232).
      if (shape.value) {
        return CirParameter(
          name,
          type = type,
          nativeType = "IntPtr",
          isReferenceType = true,
          collectionCreate = "NugetMarshal.Wrap<$type>($name, " +
            "out bool ${requireNotNull(names.ownedLocals[index])})",
          collectionHandle = requireNotNull(names.handleLocals[index]),
          boxOwnedLocal = requireNotNull(names.ownedLocals[index]),
        )
      }
      CirParameter(
        name,
        type = if (shape.optional) "global::Kotlin.Native.Interop.KotlinOptional<$type>" else type,
        // ADR-187: typed as the owned handle, so the call keeps it alive; null is the zero value.
        nativeType = KOTLIN_HANDLE,
        isReferenceType = !shape.optional,
        nativeArgumentExpression = when {
          shape.optional -> "$name.HasValue, $name.Value?._handle ?? NugetKotlinHandle.Null"
          shape.nullable -> "$name?._handle ?? NugetKotlinHandle.Null"
          else -> "$name._handle"
        },
        defaultValue = when {
          !optional -> null
          shape.optional -> "default"
          else -> "null"
        },
        isSetSlot = names.isSetSlots[index],
      )
    }

    // Issue #299: the plan route's wire. A nullable primitive or `Char` is public `int?` / `char?`
    // over a `bool` has-value slot plus the inner value slot (`char` keeps its U2 marshalling,
    // keyed on the native type); a nullable `String` is one `string?` slot.
    // ADR-164 on the legacy routes: a widened non-null default takes this same wire, null meaning
    // unset; an already-nullable default is `Optional<T?>` over an extra leading `IsSet` slot.
    is ForwardLegacyParameterShape.NullableScalar -> {
      val enum: BridgeType.Enum? = shape.type as? BridgeType.Enum
      val inner: String = enum?.csharpType
        ?: mapParamType(declared.expandAliases().declaration.simpleName.asString())
      val public: String = if (shape.optional) "global::Kotlin.Native.Interop.KotlinOptional<$inner?>" else "$inner?"
      val defaultValue: String? = when {
        !optional -> null
        shape.optional -> "default"
        else -> "null"
      }
      if (shape.fansOut) {
        CirParameter(
          name,
          type = public,
          nativeType = if (enum != null) "int" else inner,
          isReferenceType = false,
          nativeArgumentExpression =
            if (shape.optional) legacyOptionalArgument(name, fansOut = true, enum = enum != null)
            else legacyNullableScalarArgument(name, enum = enum != null),
          defaultValue = defaultValue,
          hasValueSlot = names.hasValueSlots[index],
          isSetSlot = names.isSetSlots[index],
        )
      } else {
        CirParameter(
          name,
          type = public,
          nativeType = "$inner?",
          isReferenceType = !shape.optional,
          nativeArgumentExpression =
            if (shape.optional) legacyOptionalArgument(name, fansOut = false, enum = false)
            else null,
          defaultValue = defaultValue,
          isSetSlot = names.isSetSlots[index],
        )
      }
    }

    // ADR-210: the consumer's `Func<T, CancellationToken, Task<R>>`. The key is registered into a
    // local `collectionScopedCall` guards: C# owns it until the native call returns, the Kotlin
    // holder's cleaner from then on. Tracked so `Interop.cs` renders this shape's thunks.
    is ForwardLegacyParameterShape.Async -> {
      (shape.type as? BridgeType.AsyncCallback)?.let { callback ->
        tracker.asyncCallbacks += callback
      }
      (shape.type as? BridgeType.FlowSource)?.let { flow -> tracker.flowSources += flow }
      // ADR-231: a plain lambda, key released by Kotlin when the coroutine or collection ends.
      (shape.type as? BridgeType.Callback)?.let { callback ->
        tracker.asyncPlainCallbacks += callback
      }
      val slots: ForwardAsyncSlots = requireNotNull(names.asyncSlots[index])
      CirParameter(
        name,
        type = shape.type.forwardPublicCsharpType(),
        nativeType = "IntPtr",
        isReferenceType = true,
        nativeArgumentExpression =
          forwardAsyncArguments(shape.type, slots.csharpKey, slots).joinToString(", "),
        nativeSlots = slots.declared,
        asyncKeyLocal = slots.csharpKey,
        asyncKeyRegister = forwardAsyncRegistration(name, shape.type),
        flowHeldKey = if (shape.type is BridgeType.Callback) "${slots.csharpKey}Held" else null,
      )
    }

    // ADR-214: a suspend member's own `T`, boxed by the ONE erased write function the plan route
    // uses. Built before the extern and released in its `finally`: Kotlin read the box in the
    // export's prelude, before the coroutine launched. `!`: `Wrap<T>` answers a null itself.
    is ForwardLegacyParameterShape.Boxed -> {
      val boxed: BridgeType = if (shape.nullable) BridgeType.Nullable(shape.type) else shape.type
      val type: String = boxed.forwardPublicCsharpType()
      val handle: String = requireNotNull(names.handleLocals[index])
      val owned: String = requireNotNull(names.ownedLocals[index])
      CirParameter(
        name,
        type = type,
        nativeType = "IntPtr",
        isReferenceType = false,
        collectionCreate = "NugetMarshal.Wrap<$type>($name!, out bool $owned)",
        collectionHandle = handle,
        boxOwnedLocal = owned,
      )
    }

    // ADR-232: an interface, through the same erased write: a Kotlin-backed value lends its own
    // handle, a C# implementation mints its bridge (`HandleFor`, or a generic interface's
    // `MintBridge`), disposed in the `finally` once Kotlin has read it in the export's prelude.
    is ForwardLegacyParameterShape.Interface -> {
      val declared: BridgeType = if (shape.nullable) BridgeType.Nullable(shape.type) else shape.type
      val type: String = declared.forwardPublicCsharpType()
      val handle: String = requireNotNull(names.handleLocals[index])
      val owned: String = requireNotNull(names.ownedLocals[index])
      CirParameter(
        name,
        type = type,
        nativeType = "IntPtr",
        isReferenceType = true,
        collectionCreate = "NugetMarshal.Wrap<${shape.type.forwardPublicCsharpType()}>($name!, out bool $owned)",
        collectionHandle = handle,
        boxOwnedLocal = owned,
      )
    }

    is ForwardLegacyParameterShape.Wire -> legacyWireParameter(
      name, shape, tracker,
      hasValue = names.hasValueSlots[index],
      handle = names.handleLocals[index],
      owned = names.ownedLocals[index],
    )

    // ADR-201 amendment: the sync route's wire, one `string` slot of managed-exception text.
    is ForwardLegacyParameterShape.ManagedException -> CirParameter(
      name,
      type = if (shape.nullable) "global::System.Exception?" else "global::System.Exception",
      nativeType = if (shape.nullable) "string?" else "string",
      isReferenceType = true,
      nativeArgumentExpression = managedExceptionTextCs(name, shape.nullable),
    )

    // An exported enum crosses by ordinal, as it does on the plan route (ADR-080).
    is ForwardLegacyParameterShape.Enum -> CirParameter(
      name,
      type = shape.type.csharpType,
      nativeType = "int",
      isReferenceType = false,
      nativeArgumentExpression = "(int)$name",
    )

    // A scalar keeps the shipped spelling. A refused parameter never reaches here: both halves
    // filter its member out first, and `warnRefusedLegacyRouteMembers` names it once.
    // A `Plain` string is non-null (a nullable or defaulted one is `NullableScalar`), so its read
    // refuses the `null!` C# can always pass, as every other non-null string crossing does.
    ForwardLegacyParameterShape.Plain, is ForwardLegacyParameterShape.Refused -> {
      val csharp: String = mapParamType(declared.expandAliases().declaration.simpleName.asString())
      CirParameter(
        name,
        csharp,
        nativeArgumentExpression = if (csharp == "string") nonNullStringOrThrow(name) else null,
      )
    }
  }
}

/**
 * ADR-240: the C# half of a [ForwardLegacyParameterShape.Wire] parameter. The public type is the
 * declared one (`DateTimeOffset`, `byte[]`, `IDoorbell`, `PostPrint?`); a value class is unwrapped
 * to its innermost underlying first (refusing a reference-typed `default(V)`), and that underlying
 * crosses on the ordinary route's wire. A bytes, collection or interface handle is minted before
 * the extern and released in its `finally` by [collectionScopedCall].
 */
internal fun legacyWireParameter(
  name: String,
  shape: ForwardLegacyParameterShape.Wire,
  tracker: CollectionHelperTracker?,
  hasValue: String?,
  handle: String?,
  owned: String?,
  // The C# expression the value is read from (`this` for a struct's own member), and the
  // parameter a refused `default(V)` names, null for none.
  source: String = name,
  named: String? = name,
  // What a refused null collection element names: a parameter, or a struct's own property.
  root: String = named ?: name,
): CirParameter {
  val public: String = shape.declared.forwardPublicCsharpType()
  val value: String = shape.view?.csharpUnwrap(source, named) ?: source
  val planned: BridgeType = shape.planned
  val nullable: Boolean = planned is BridgeType.Nullable
  // Only a bare `byte[]` or interface is a C# reference type; a struct or `Nullable<T>` is not.
  val declared: BridgeType = shape.declared.unwrapNullable()
  val reference: Boolean = declared == BridgeType.ByteArray || declared is BridgeType.Interface ||
    declared is BridgeType.BoundInterface || declared is BridgeType.ReturnedLambda
  fun scalar(nativeType: String, argument: String): CirParameter = CirParameter(
    name,
    type = public,
    nativeType = nativeType,
    isReferenceType = reference,
    nativeArgumentExpression = argument,
    hasValueSlot = hasValue,
  )
  fun pair(lowered: String): String = "($value).HasValue, ($value).GetValueOrDefault()$lowered"
  fun minted(create: String, owned: String? = null): CirParameter = CirParameter(
    name,
    type = public,
    nativeType = "IntPtr",
    isReferenceType = reference,
    collectionCreate = create,
    collectionHandle = requireNotNull(handle),
    boxOwnedLocal = owned,
    keepAlive = source.takeIf { source != name },
  )
  return when (val inner: BridgeType = planned.unwrapNullable()) {
    is BridgeType.Primitive -> {
      val type: String = mapParamType(inner.kind.simpleKotlinName())
      if (nullable) scalar(type, pair("")) else scalar(type, value)
    }
    is BridgeType.Enum ->
      if (nullable) scalar("int", "($value).HasValue, (int)($value).GetValueOrDefault()")
      else scalar("int", "(int)$value")
    BridgeType.Instant -> if (nullable) scalar("long", pair(".UtcTicks"))
    else scalar("long", "$value.UtcTicks")
    BridgeType.Duration -> if (nullable) scalar("long", pair(".Ticks"))
    else scalar("long", "$value.Ticks")
    BridgeType.String -> if (nullable) scalar("string?", value)
    else scalar("string", nonNullStringOrThrow(value, named ?: name))
    BridgeType.Uuid -> if (nullable) scalar("string?", "($value)?.ToString()")
    else scalar("string", "$value.ToString()")
    is BridgeType.ObjectHandle, is BridgeType.DataValue -> CirParameter(
      name,
      type = public,
      nativeType = KOTLIN_HANDLE,
      isReferenceType = reference,
      nativeArgumentExpression = if (nullable) "($value)?._handle ?? NugetKotlinHandle.Null"
      else "$value._handle",
    )
    BridgeType.ByteArray -> {
      tracker?.needsBytes = true
      val bytes = "${name}Bytes"
      minted(
        if (nullable) "($value) is { } $bytes ? NugetMarshal.CreateBytes($bytes) : IntPtr.Zero"
        else "NugetMarshal.CreateBytes($value)",
      )
    }
    is BridgeType.Collection -> {
      tracker?.trackCollection(inner)
      // A nullable source binds to a local first, so the null-state analysis sees it non-null.
      if (nullable) {
        val items = "${name}Items"
        val create = legacyCollectionCreate(items, inner, root = root)
        minted("($value) is { } $items ? $create : IntPtr.Zero")
      } else {
        minted(legacyCollectionCreate(value, inner, root = root))
      }
    }
    is BridgeType.Interface -> {
      val owned: String = requireNotNull(owned)
      val entry: String? = inner.bridgeEntry
      val create: String = when {
        entry != null && nullable ->
          "($value) is null ? IntPtr.Zero : $entry($value, out bool $owned)"
        entry != null -> "$entry($value, out bool $owned)"
        nullable -> "NugetMarshal.HandleOfOrZero($value, out bool $owned)"
        else -> "NugetMarshal.HandleOf($value, out bool $owned)"
      }
      minted(create, owned)
    }
    // ADR-238: a fresh transfer GCHandle Kotlin's `nuget{Iface}Value` takes ownership of once the
    // call has it (the plan route's `boundInterfacePrelude`). ADR-245 decision 4: until then it is
    // C#'s, which the `suspend` and `Flow` routes act on by hoisting [CirParameter.boundTransfer].
    is BridgeType.BoundInterface -> {
      val give: String = if (nullable) {
        inner.wire.csharpGiveNullable(value) { alloc -> "($value) is null ? IntPtr.Zero : $alloc" }
      } else {
        inner.wire.csharpGive(value)
      }
      scalar("IntPtr", give).copy(boundTransfer = CirBoundTransfer(give, inner.wire))
    }
    // ADR-245 decision 10: the function C# mints over the delegate, as a synchronous parameter
    // passes it. Kotlin keeps the function it reads before the launch; the wrapper is a temporary.
    is BridgeType.ReturnedLambda -> {
      tracker?.lambdaArities?.add(inner.arity)
      scalar(KOTLIN_HANDLE, inner.csharpDelegateHandle(value, nullable, named ?: name))
    }
    BridgeType.Unit,
    BridgeType.Char,
    is BridgeType.Throwable,
    is BridgeType.ValueClass,
    is BridgeType.Nullable,
    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
    is BridgeType.TypeParameter,
      -> error("ADR-240: no legacy wire argument for $planned")
  }
}
