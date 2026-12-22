package io.github.xxfast.kotlin.native.nuget.processor.forward

import io.github.xxfast.kotlin.native.nuget.processor.ForwardSymbolTable

/**
 * ADR-215 "lambda parameter on the plan": the generated per-library export C#'s `NugetMarshal.WrapOwned<T>` calls to turn
 * a borrowed wrapper handle (a live `INugetHandle` the consumer's lambda returned) into a box
 * Kotlin owns. ADR-163's library stem with no package segment: one per library, never a `nuget_*`
 * runtime name, since that ABI is frozen (ADR-201).
 */
internal fun ForwardSymbolTable.retainHandleExport(): String = "${librarySegment}__retain_handle"

/**
 * ADR-215: whether this parameter type hands a `T` from C# INTO Kotlin as an owned box, the one
 * position that needs [retainHandleExport]: a lambda's `T` result (ADR-215, "lambda parameter on the plan"), a `suspend` lambda's
 * `T` result (`EndBoxed()`) and a `Flow<T>` element (`CurrentBoxed()`, both ADR-215, "`T` flowing into Kotlin asynchronously"), and
 * (ADR-231) a lambda's exported class result.
 */
internal fun BridgeType.boxesIntoKotlin(): Boolean = when (this) {
  // ADR-239: every boxed callback result, not only a `T` (ADR-215) or a class (ADR-231).
  is BridgeType.Callback -> result.isBoxedCallbackResult()
  is BridgeType.AsyncCallback -> result.isBoxedCallbackResult()
  // ADR-245 slice 5: a bound element reads through `CurrentBoxed()` too, as the `Current` thunk
  // projects it, so a module whose only boxed route is one still declares it.
  is BridgeType.FlowSource -> element.unwrapNullable().let { inner ->
    inner is BridgeType.TypeParameter || inner is BridgeType.BoundInterface
  }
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
    -> false
}

/**
 * ADR-233: whether C# hands Kotlin this slot's result as an owned box, an ADR-232 `suspend`
 * member's awaited `T` and a `Flow` member's boxed element included. Both halves read this, so the
 * export and its import appear together.
 */
internal fun ForwardBridgeSlot.boxesIntoKotlin(): Boolean {
  if (result.boxed != null) return true
  val boxedElement: Boolean =
    element?.let { it.typeParameter || it.boxed != null || it.star } == true
  return when (async) {
    ForwardBridgeAsync.SYNC -> false
    ForwardBridgeAsync.SUSPEND -> boxedElement || (result.typeParameter && element == null)
    ForwardBridgeAsync.FLOW -> boxedElement
  }
}

/**
 * ADR-215 "lambda parameter on the plan": the symbol of the first plan that hands a `T` from C# back to Kotlin
 * ([boxesIntoKotlin]), or null when none does. It is the export's ADR-117 owner. Both halves
 * read this, so the export and its import appear and disappear together; ADR-215's legacy suspend
 * route adds its own sighting (`ForwardBridgeTypeClassifier.boxedAsyncHost`) on both halves.
 */
internal fun ForwardCallablePlanCatalog.objectCallbackResultOwner(): String? =
  plans.firstOrNull { plan ->
    plan.publicSignature.parameters.any { parameter -> parameter.type.boxesIntoKotlin() }
  }?.invocation?.symbol ?: genericBridgeOwner()

/**
 * ADR-222: a generic interface bridge's `T` slot result is a box C# hands Kotlin through
 * `WrapOwned<T>`, so the first plan taking a generic interface owns the retain export too.
 */
private fun ForwardCallablePlanCatalog.genericBridgeOwner(): String? = plans.firstOrNull { plan ->
  plan.nativeExports.flatMap { call -> call.parameters }.any { parameter ->
    (parameter.transfer.type.unwrapNullable() as? BridgeType.Interface)?.bridgeEntry != null
  }
}?.invocation?.symbol ?: erasedGenericBridgeOwner()

/** ADR-224: a generic bridge reached only at an erased position still needs the retain export. */
private fun ForwardCallablePlanCatalog.erasedGenericBridgeOwner(): String? =
  if (ForwardAsyncInterfaces.bridgesGeneric) plans.firstOrNull()?.invocation?.symbol else null

/**
 * ADR-224: a lambda result typed by a bridged generic interface (`() -> Keepsake<String>`), which
 * C# hands back as an owned box (`WrapOwned<IKeepsake<string>>`): a retained wrapper handle for a
 * Kotlin-backed value, a minted bridge for a C# implementation.
 */
internal fun BridgeType.isBridgedInterfaceResult(): Boolean =
  (unwrapNullable() as? BridgeType.Interface)?.bridgeEntry != null

/**
 * ADR-239: the generated per-library export that turns the GCHandle C# mints over a bound C#
 * interface (ADR-088) into a Kotlin handle over the reverse pipeline's value, so the interface
 * crosses an erased position (`NugetMarshal.Wrap<T>`) like any boxed type.
 */
internal fun ForwardSymbolTable.boundBoxExport(type: BridgeType.BoundInterface): String =
  "${librarySegment}__bound_${type.qualifiedName.replace('.', '_')}_box"

/** ADR-239: the reverse of [boundBoxExport], a fresh GCHandle over a Kotlin handle's value. */
internal fun ForwardSymbolTable.boundUnboxExport(type: BridgeType.BoundInterface): String =
  "${librarySegment}__bound_${type.qualifiedName.replace('.', '_')}_unbox"

/** ADR-239: the export that turns a Kotlin handle over a `Throwable` into its ADR-107 envelope. */
internal fun ForwardSymbolTable.throwableEnvelopeExport(): String = "${librarySegment}__throwable_envelope"

/** ADR-239: the export that builds a `NugetManagedException` from C#'s managed-exception text. */
internal fun ForwardSymbolTable.throwableFromTextExport(): String = "${librarySegment}__throwable_from_text"

/**
 * ADR-245 decision 5 (out): the export `NugetMarshal.ReadAny` probes first in a `kotlin-winrt`
 * module, an owned COM pointer when a Kotlin `Any` box holds a WinRT object, else null.
 */
internal fun ForwardSymbolTable.winrtTryUnboxExport(): String = "${librarySegment}__winrt_try_unbox"

/**
 * ADR-245 decision 5 (in): the export `NugetMarshal.WrapAnyReference` hands a C# WinRT object to,
 * adopting the owned pointer untyped into a Kotlin `Any` handle.
 */
internal fun ForwardSymbolTable.winrtAdoptAnyExport(): String = "${librarySegment}__winrt_adopt_any"

/**
 * ADR-245 decision 7: the export that boxes a raw value as a `kotlin-winrt` enum for an erased
 * position (`Wrap<T>`'s `Boxers` row), so Kotlin reads the enum itself, never an `Int`. A struct
 * (decision 9) is boxed from its ABI bytes the same way.
 */
internal fun ForwardSymbolTable.winrtValueBoxExport(type: BridgeType.ValueClass): String =
  "${winrtValueExportStem(type)}_box"

/** ADR-245 decision 7: the reverse of [winrtValueBoxExport], a boxed enum or struct. */
internal fun ForwardSymbolTable.winrtValueUnboxExport(type: BridgeType.ValueClass): String =
  "${winrtValueExportStem(type)}_unbox"

private fun ForwardSymbolTable.winrtValueExportStem(type: BridgeType.ValueClass): String {
  val kind: String = if (type.winrtStruct) "struct" else "enum"
  return "${librarySegment}__winrt_${kind}_${type.qualifiedName.replace('.', '_')}"
}
