package io.github.xxfast.kotlin.native.nuget.processor.forward

import io.github.xxfast.kotlin.native.nuget.processor.cir.NUGET_MANAGED_EXCEPTION_TYPE
import com.google.devtools.ksp.symbol.KSDeclaration
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.MemberName
import com.squareup.kotlinpoet.AnnotationSpec
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.TypeName
import com.squareup.kotlinpoet.UNIT
import io.github.xxfast.kotlin.native.nuget.processor.exports.cNameAnnotation
import io.github.xxfast.kotlin.native.nuget.processor.exports.cOpaquePointer
import io.github.xxfast.kotlin.native.nuget.processor.exports.cOpaquePointerVar
import io.github.xxfast.kotlin.native.nuget.processor.exports.nugetHandles
import io.github.xxfast.kotlin.native.nuget.processor.freshName
import io.github.xxfast.kotlin.native.nuget.processor.movedOffPackages
import io.github.xxfast.kotlin.native.nuget.processor.spellsPackage

/**
 * KotlinPoet projection for planned ordinary callables. Value-class positions use a dedicated
 * path that preserves reconstruction and the shipped no-errorOut member ABI (ADR-014).
 */
internal fun FileSpec.Builder.addForwardKotlinPlanExport(
  planned: ForwardCallablePlan,
): FileSpec.Builder {
  if (planned.invocation.origin == ForwardCallableOrigin.VALUE_CLASS) {
    return addForwardValueClassPlanExport(planned)
  }
  // ADR-217: every value of a type variable the trampoline declares is read as that variable.
  val typed: ForwardCallablePlan = planned.withTypeVariables()
  typed.validate()
  val plan: ForwardCallablePlan = typed.withPackagesClear()
  require(plan.evaluation == ForwardEvaluation.EXACTLY_ONCE) {
    "Forward Kotlin plan emitter only supports exactly-once callables: ${plan.invocation.symbol}"
  }

  val call: ForwardNativeCall = plan.nativeExports.single()
  val receiver: ForwardAbiParameter? =
    call.parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.RECEIVER }
  val error: ForwardAbiParameter = requireNotNull(plan.errorSlot) {
    "Forward Kotlin plan ${plan.invocation.symbol} is missing its error slot"
  }
  require(call.result == plan.result.wireType) {
    "Forward Kotlin plan ${plan.invocation.symbol} has different native and result wire types"
  }
  require((call.result == ForwardAbiWireType.VOID) == (plan.publicSignature.result == BridgeType.Unit)) {
    "Forward Kotlin plan ${plan.invocation.symbol} has incompatible public and native results"
  }
  require(receiver == null || receiver.direction == ForwardAbiDirection.IN) {
    "Forward Kotlin plan ${plan.invocation.symbol} receiver must be an input"
  }
  require(call.parameters.lastOrNull() == error) {
    "Forward Kotlin plan ${plan.invocation.symbol} must place its error slot last"
  }

  val builder: FunSpec.Builder = FunSpec.builder("export_${call.exportName}")
    // ADR-117: the fine-grained owner of this C entry point, read back at contract-check time.
    .addAnnotation(
      cNameAnnotation(call.exportName, ForwardExportOwnerTag(symbol = plan.invocation.symbol)),
    )

  val nullableKeys: Set<String> = plan.nullableFlowKeys()
  call.parameters.forEach { parameter ->
    // ADR-132 amendment: by role, not index; a fan-out receiver's flag is slot 0.
    val isReceiverSlot: Boolean = parameter.role == ForwardAbiRole.RECEIVER
    val type: TypeName = kotlinType(parameter, isReceiverSlot)
    builder.addParameter(parameter.name, if (parameter.name in nullableKeys) type.copy(nullable = true) else type)
  }

  // ADR-108: a `Result<T>` return was lowered to `T` by the planner; unwrap it here, inside the
  // invocation string every result body drops into its existing `try`, so a `Result.failure(e)`
  // takes exactly the path a thrown `e` takes. The C# `TryX` twin tells the two apart through the
  // failure flag, written from the `Result` itself before it is unwrapped. The invocation is
  // spliced into a KotlinPoet format string, so the flag's var type is spelled in full here.
  val resultFailed: ForwardAbiParameter? =
    call.parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.RESULT_FAILED_OUT }
  val dispatched: String = dispatchedInvocation(plan, receiver)
  val unwrapped: String = when {
    resultFailed != null -> "$dispatched.also { nugetResult -> " +
        "if (${resultFailed.name} != null) ${resultFailed.name}" +
        ".reinterpret<kotlinx.cinterop.BooleanVar>().pointed.value = nugetResult.isFailure }" +
        ".getOrThrow()"
    plan.invocation.unwrapsKotlinResult -> "$dispatched.getOrThrow()"
    else -> dispatched
  }
  // ADR-245 decision 9: a `Result` payload's view applies to what `getOrThrow()` returned.
  val invocation: String = if (plan.invocation.unwrapsKotlinResult) {
    plan.publicSignature.resultView?.kotlinUnwrap(unwrapped) ?: unwrapped
  } else {
    unwrapped
  }
  // The thrown path never reaches the flag write above, and the C# twin reads the flag whenever the
  // error slot is set, so it must not depend on what an unwritten one-byte `out bool` holds: every
  // out slot of such an export is zeroed before the call.
  if (resultFailed != null) builder.addOutSlotZeroing(call)
  // ADR-210: the holder that owns each suspend lambda's C# key is the export's FIRST statement,
  // ahead of the `try`, the receiver read and every other argument's lowering. C# stops owning the
  // key the moment this call returns, so nothing may be able to throw before Kotlin owns it.
  plan.publicSignature.parameters.forEach { parameter ->
    val slots: ForwardAsyncSlots = parameter.asyncSlots ?: return@forEach
    builder.addStatement(
      "val %L = %L", slots.holder,
      asyncCallbackHolderConstruction(slots, nullable = parameter.type.isNullableFlowSource()),
    )
  }
  when (val result: BridgeType = plan.publicSignature.result) {
    BridgeType.Unit -> builder.addCode(
      errorHandlingUnitBody(invocation, error.name),
      cOpaquePointerVar,
      nugetHandles,
    )
    is BridgeType.Primitive, BridgeType.Char -> {
      builder.returns(kotlinResultType(call.result))
      builder.addCode(
        errorHandlingValueBody(invocation, error.name, defaultResult(result)),
        cOpaquePointerVar,
        nugetHandles,
      )
    }

    BridgeType.String -> {
      require(call.result == ForwardAbiWireType.POINTER) {
        "Forward Kotlin String result must use POINTER wire type: ${plan.invocation.symbol}"
      }
      builder.returns(kotlinType("String"))
      builder.addCode(
        errorHandlingValueBody(invocation, error.name, "\"\""),
        cOpaquePointerVar,
        nugetHandles,
      )
    }

    // ADR-106: the String branch with the RFC 9562 text conversion composed in; `toString()` is
    // `Uuid`'s own `toHexDashString()`, which `Guid.Parse` reads verbatim.
    BridgeType.Uuid -> {
      require(call.result == ForwardAbiWireType.POINTER) {
        "Forward Kotlin Uuid result must use POINTER wire type: ${plan.invocation.symbol}"
      }
      builder.returns(kotlinType("String"))
      builder.addCode(
        errorHandlingValueBody("$invocation.toString()", error.name, "\"\""),
        cOpaquePointerVar,
        nugetHandles,
      )
    }

    is BridgeType.Enum -> {
      require(call.result == ForwardAbiWireType.INT32) {
        "Forward Kotlin enum result must use INT32 wire type: ${plan.invocation.symbol}"
      }
      builder.returns(kotlinType("Int"))
      builder.addCode(
        errorHandlingValueBody("$invocation.ordinal", error.name, "0"),
        cOpaquePointerVar,
        nugetHandles,
      )
    }

    // ADR-103: Duration takes the identical branch, its own `toDotNetTicks()` extension resolving
    // on the Duration receiver.
    BridgeType.Instant, BridgeType.Duration -> {
      require(call.result == ForwardAbiWireType.INT64) {
        "Forward Kotlin Instant result must use INT64 wire type: ${plan.invocation.symbol}"
      }
      builder.returns(kotlinResultType(call.result))
      builder.addCode(
        errorHandlingValueBody("$invocation.toDotNetTicks()", error.name, "0L"),
        cOpaquePointerVar,
        nugetHandles,
      )
    }

    // ADR-088: a GCHandle, not a StableRef — the reverse pipeline's own `nuget{Iface}HandleOut`
    // decides between duplicating a wrapper's handle and minting a bridge, so the forward emitter
    // only names it. Same POINTER result and error-slot shape as the handle branch below.
    is BridgeType.BoundInterface -> {
      require(call.result == ForwardAbiWireType.POINTER) {
        "Forward Kotlin bound-interface result must use POINTER wire type: " +
            plan.invocation.symbol
      }
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        errorHandlingValueBody(result.handleOutExpression(invocation), error.name, "null"),
        cOpaquePointerVar,
        nugetHandles,
      )
    }

    // ADR-147: a `T` result is minted by the same `NugetHandles.retain`; C# reads it back with
    // `NugetMarshal.FromHandle<T>`.
    // ADR-151: a ByteArray result is the same mint; C# reads it back with `NugetMarshal.ReadBytes`.
    // ADR-160 amendment: a returned lambda is the same mint, wrapped C#-side by `new KotlinFunc`.
    is BridgeType.ObjectHandle, is BridgeType.DataValue, is BridgeType.Interface,
    is BridgeType.Collection,
    BridgeType.ByteArray, is BridgeType.TypeParameter, is BridgeType.ReturnedLambda -> {
      // ADR-081: a collection with a value-class component boxes a projected copy of itself, so the
      // per-element boxes carry the underlying rather than the value class.
      val boxed: String =
        if (result is BridgeType.Collection) collectionResultProjection(invocation, result)
        // ADR-245 decision 10: a delegate hands out its `invoke`.
        else result.kotlinFunctionOf(invocation)
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        handleResultBody(boxed, error.name), nugetHandles, cOpaquePointerVar, nugetHandles,
      )
    }

    // ADR-201: the ADR-107 envelope, built unconditionally and minted like any handle result.
    is BridgeType.Throwable -> {
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        handleResultBody("buildError($invocation, ::nugetMappedType)", error.name),
        nugetHandles,
        cOpaquePointerVar,
        nugetHandles,
      )
    }

    is BridgeType.Nullable -> addNullableResult(
      builder = builder,
      type = result.type,
      invocation = invocation,
      call = call,
      errorName = error.name,
    )

    is BridgeType.ValueClass ->
      addValueClassOrdinaryResult(
        builder, result, invocation, call.result, error.name, call.valueOutName(),
      )

    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
      -> error("Forward Kotlin plan emitter has no Phase 4 result route for $result")
  }

  // ADR-198: an export that takes a value of an unspellably bounded type parameter.
  if (plan.castsToGenericBound()) builder.addAnnotation(forwardUncheckedCastSuppression)
  // ADR-197 + ADR-198: and a member function's own such parameter, wherever it appears.
  val trampoline: List<Pair<String, List<String>>> =
    plan.trampolineParameters()
      .map { typeParameter -> typeParameter.kotlinName to typeParameter.bounds } +
        plan.publicSignature.typeParameters
          .filter { typeParameter -> typeParameter.trampolineBounds.isNotEmpty() }
          .map { typeParameter -> typeParameter.kotlinName to typeParameter.trampolineBounds }
  addFunction(builder.build().trampolined(trampoline))
  return this
}

/**
 * ADR-014 (ordinary position, ADR-066's fixture gap): a value class returned by an *ordinary*
 * callable is unboxed to its underlying property before crossing the wire — `Newsroom.code():
 * StoryCode` exports `code().value`, not a StableRef of `StoryCode` itself. Scoped to a `String`
 * underlying, matching [ForwardCallablePlanner]'s planner-side scoping.
 */
private fun addValueClassOrdinaryResult(
  builder: FunSpec.Builder,
  type: BridgeType.ValueClass,
  invocation: String,
  nativeResult: ForwardAbiWireType,
  errorName: String?,
  valueOut: String? = null,
) {
  val unboxed = "$invocation.${type.underlyingPropertyName}"
  when (val underlying: BridgeType = type.underlying) {
    BridgeType.String -> {
      require(nativeResult == ForwardAbiWireType.POINTER) {
        "Forward Kotlin value-class String result must use POINTER wire type: $type"
      }
      builder.returns(kotlinType("String"))
      builder.addCode(
        errorHandlingValueBody(unboxed, errorName, "\"\""),
        *errorTypes(errorName),
      )
    }

    // ADR-077 sub-item 4: the underlying's own result emission with the unboxing composed in.
    is BridgeType.Primitive, BridgeType.Char -> {
      builder.returns(kotlinResultType(nativeResult))
      builder.addCode(
        errorHandlingValueBody(unboxed, errorName, defaultResult(underlying)),
        *errorTypes(errorName),
      )
    }

    is BridgeType.Enum -> {
      builder.returns(kotlinType("Int"))
      builder.addCode(
        errorHandlingValueBody("$unboxed.ordinal", errorName, "0"),
        *errorTypes(errorName),
      )
    }

    is BridgeType.ObjectHandle, is BridgeType.DataValue -> {
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        handleResultBody(unboxed, errorName), nugetHandles, *errorTypes(errorName),
      )
    }

    // ADR-220: a member's own `T` inside a generic value class rides the bare-`T` handle result,
    // null in-band for an unconstrained or `T?` underlying.
    is BridgeType.TypeParameter -> {
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        handleResultBody(unboxed, errorName), nugetHandles, *errorTypes(errorName),
      )
    }

    // ADR-228: a nullable String underlying ships the null pointer for a null name.
    is BridgeType.Nullable -> if (underlying.type == BridgeType.String) {
      builder.returns(kotlinType("String").copy(nullable = true))
      builder.addCode(errorHandlingValueBody(unboxed, errorName, "null"), *errorTypes(errorName))
    } else if (underlying.type is BridgeType.Primitive) {
      // ADR-226: a nullable primitive underlying ships its has-value flag and writes `valueOut`.
      builder.returns(kotlinType("Boolean"))
      builder.addCode(
        nullablePrimitiveResultBody(
          unboxed,
          requireNotNull(valueOut) { "Value class $type result has no valueOut" },
          errorName,
        ),
        cVarType((underlying.type as BridgeType.Primitive).kind),
        *errorTypes(errorName),
      )
    } else if (underlying.type == BridgeType.Char) {
      // ADR-234: a `Char?` underlying writes its `.code` as a `UShort`, the bare `Char?`
      // result shape.
      builder.returns(kotlinType("Boolean"))
      builder.addCode(
        nullablePrimitiveResultBody(
          unboxed,
          requireNotNull(valueOut) { "Value class $type result has no valueOut" },
          errorName,
          "result.code.toUShort()",
        ),
        cVarType(PrimitiveKind.USHORT),
        *errorTypes(errorName),
      )
    } else {
      require(underlying.type is BridgeType.TypeParameter) {
        "Forward Kotlin plan emitter has no ordinary value-class result for underlying $underlying"
      }
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        nullableHandleResultBody(unboxed, errorName), nugetHandles, *errorTypes(errorName),
      )
    }

    BridgeType.Unit,
    BridgeType.Instant,
    BridgeType.Duration,
    is BridgeType.Throwable,
    BridgeType.Uuid,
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
      -> error(
      "Forward Kotlin plan emitter has no ordinary value-class result for underlying $underlying",
    )
  }
}

/**
 * Value-class plan projection (Phase 9). Constructors keep errorOut and return the underlying
 * value; properties and methods keep the no-errorOut ABI and reconstruct via
 * `Owner(underlying).member`.
 */
internal fun FileSpec.Builder.addForwardValueClassPlanExport(
  planned: ForwardCallablePlan,
): FileSpec.Builder {
  planned.validate()
  val plan: ForwardCallablePlan = planned.withPackagesClear()
  require(plan.invocation.origin == ForwardCallableOrigin.VALUE_CLASS) {
    "Value-class Kotlin emitter received ${plan.invocation.origin}"
  }
  require(plan.evaluation == ForwardEvaluation.EXACTLY_ONCE) {
    "Value-class plan must be exactly-once: ${plan.invocation.symbol}"
  }

  val call: ForwardNativeCall = plan.nativeExports.single()
  require(call.result == plan.result.wireType) {
    "Value-class plan ${plan.invocation.symbol} has different native and result wire types"
  }

  val target: String = requireNotNull(plan.invocation.target) {
    "Value-class plan ${plan.invocation.symbol} is missing its owner target"
  }
  val owner: String = target.removeSuffix("#property")
  val isProperty: Boolean =
    target.endsWith("#property") || call.exportName.contains("_get_")
  val isConstructor: Boolean = plan.invocation.symbol.contains(".<init>")
  val error: ForwardAbiParameter? = plan.errorSlot
  if (error != null) {
    require(call.parameters.lastOrNull() == error) {
      "Value-class constructor plan ${plan.invocation.symbol} must place its error slot last"
    }
  }

  val builder: FunSpec.Builder = FunSpec.builder("export_${call.exportName}")
    // ADR-117: the fine-grained owner of this C entry point, read back at contract-check time.
    .addAnnotation(
      cNameAnnotation(call.exportName, ForwardExportOwnerTag(symbol = plan.invocation.symbol)),
    )

  val nullableKeys: Set<String> = plan.nullableFlowKeys()
  call.parameters.forEach { parameter ->
    // A RECEIVER role already implies index 0 on any plan that has one (ADR-062 validateRoles),
    // including ADR-141's inner-class constructor.
    val isReceiverSlot: Boolean = parameter.role == ForwardAbiRole.RECEIVER
    val type: TypeName = valueClassKotlinType(parameter, isReceiverSlot)
    builder.addParameter(parameter.name, if (parameter.name in nullableKeys) type.copy(nullable = true) else type)
  }

  val arguments: String = plan.publicSignature.parameters.joinToString(", ") { parameter ->
    loweredArgument(parameter)
  }
  val memberName: String =
    (plan.invocation.member ?: plan.invocation.symbol.substringAfterLast('.')).kotlinIdentifier()
  val declaredInvocation: String = when {
    isConstructor -> {
      val underlyingProp: String = requireNotNull(plan.invocation.receiver) {
        "Value-class constructor plan ${plan.invocation.symbol} is missing underlying property name"
      }
      // ADR-245 decision 4: a bound argument is read before any other argument's lowering.
      plan.readingBoundFirst { lowering ->
        val lowered: String = plan.publicSignature.parameters.joinToString(", ") { lowering(it) }
        "$owner($lowered).$underlyingProp"
      }
    }

    isProperty -> {
      val reconstructed: String = valueClassReconstruction(plan, call)
      "$reconstructed.$memberName"
    }

    else -> {
      val reconstructed: String = valueClassReconstruction(plan, call)
      "$reconstructed.$memberName($arguments)"
    }
  }
  // ADR-235: a WIRE value class result crosses as its underlying.
  // ADR-245 decision 4: a COM argument's transferred reference is released once the call is over.
  val invocation: String = kotlinReleasing(
    plan.publicSignature.parameters.map { parameter -> parameter.ref to parameter.type },
    plan.publicSignature.resultView?.kotlinUnwrap(declaredInvocation) ?: declaredInvocation,
  )

  when (val result: BridgeType = plan.publicSignature.result) {
    BridgeType.Unit -> {
      if (error != null) {
        builder.addCode(
          errorHandlingUnitBody(invocation, error.name), cOpaquePointerVar, nugetHandles,
        )
      } else {
        builder.addStatement("%L", invocation)
      }
    }

    is BridgeType.Primitive, BridgeType.Char -> {
      builder.returns(kotlinResultType(call.result))
      if (error != null) {
        builder.addCode(
          errorHandlingValueBody(invocation, error.name, defaultResult(result)),
          cOpaquePointerVar,
          nugetHandles,
        )
      } else {
        builder.addStatement("return %L", invocation)
      }
    }

    BridgeType.String -> {
      builder.returns(kotlinType("String"))
      if (error != null) {
        builder.addCode(
          errorHandlingValueBody(invocation, error.name, "\"\""),
          cOpaquePointerVar,
          nugetHandles,
        )
      } else {
        builder.addStatement("return %L", invocation)
      }
    }

    is BridgeType.Enum -> {
      builder.returns(kotlinType("Int"))
      if (error != null) {
        builder.addCode(
          errorHandlingValueBody("$invocation.ordinal", error.name, "0"),
          cOpaquePointerVar,
          nugetHandles,
        )
      } else {
        builder.addStatement("return %L.ordinal", invocation)
      }
    }

    // ADR-151: the byte array is retained whole, with no per-element projection.
    // ADR-239: so is a returned lambda.
    // An interface result is the same `NugetHandles.retain` mint the ordinary route uses.
    is BridgeType.ObjectHandle, is BridgeType.DataValue, is BridgeType.Interface,
    is BridgeType.Collection,
    BridgeType.ByteArray, is BridgeType.ReturnedLambda -> {
      // ADR-081: same projected-copy boxing as the ordinary result route above.
      val boxed: String =
        if (result is BridgeType.Collection) collectionResultProjection(invocation, result)
        // ADR-245 decision 10: a delegate hands out its `invoke`.
        else result.kotlinFunctionOf(invocation)
      builder.returns(cOpaquePointer.copy(nullable = true))
      if (error != null) {
        builder.addCode(
          handleResultBody(boxed, error.name), nugetHandles, cOpaquePointerVar, nugetHandles,
        )
      } else {
        builder.addStatement("return %T.retain(%L)", nugetHandles, boxed)
      }
    }

    // A member or getter has no error slot (ADR-014), so the ordinary route's nullable arm renders
    // its `run` form: the same wire per family (the null pointer, or `bool` plus `valueOut`).
    is BridgeType.Nullable -> addNullableResult(
      builder = builder,
      type = result.type,
      invocation = invocation,
      call = call,
      errorName = error?.name,
    )

    // The ordinary route's own wires, with or without an error slot: ticks for a time, the
    // RFC 9562 text for a Uuid, the unboxed underlying for a value class.
    BridgeType.Instant, BridgeType.Duration -> {
      builder.returns(kotlinType("Long"))
      builder.addCode(
        errorHandlingValueBody("$invocation.toDotNetTicks()", error?.name, "0L"),
        *errorTypes(error?.name),
      )
    }

    BridgeType.Uuid -> {
      builder.returns(kotlinType("String"))
      builder.addCode(
        errorHandlingValueBody("$invocation.toString()", error?.name, "\"\""),
        *errorTypes(error?.name),
      )
    }

    is BridgeType.ValueClass ->
      addValueClassOrdinaryResult(
        builder, result, invocation, call.result, error?.name, call.valueOutName(),
      )

    // ADR-201: the ordinary route's envelope result, with or without an error slot.
    is BridgeType.Throwable -> {
      val envelope = "buildError($invocation, ::nugetMappedType)"
      builder.returns(cOpaquePointer.copy(nullable = true))
      if (error != null) {
        builder.addCode(
          handleResultBody(envelope, error.name), nugetHandles, cOpaquePointerVar, nugetHandles,
        )
      } else {
        builder.addStatement("return %T.retain(%L)", nugetHandles, envelope)
      }
    }

    // A bound result is planned on the ordinary route: taking its pointer needs an error slot.
    is BridgeType.BoundInterface,
    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
    is BridgeType.TypeParameter,
      -> error("Value-class Kotlin emitter has no result route for $result")
  }

  addFunction(builder.build())
  return this
}

private fun valueClassKotlinType(parameter: ForwardAbiParameter, isReceiver: Boolean): TypeName {
  if (isReceiver && parameter.transfer.type is BridgeType.ObjectHandle) return cOpaquePointer
  if (parameter.direction == ForwardAbiDirection.OUT && parameter.wireType == ForwardAbiWireType.POINTER) {
    return cOpaquePointer.copy(nullable = true)
  }
  require(parameter.direction == ForwardAbiDirection.IN) {
    "Value-class plan parameter ${parameter.name} has unsupported direction ${parameter.direction}"
  }
  return kotlinInputType(parameter.transfer.type, parameter.wireType)
}

/** `Owner(value)` or `Owner(handle.asStableRef<Underlying>().get())`. */
private fun valueClassReconstruction(plan: ForwardCallablePlan, call: ForwardNativeCall): String {
  val owner: String = requireNotNull(plan.invocation.target?.removeSuffix("#property")) {
    "Value-class plan ${plan.invocation.symbol} is missing its owner target"
  }
  val receiver: ForwardAbiParameter = call.parameters.firstOrNull()
    ?.takeIf { parameter -> parameter.role == ForwardAbiRole.RECEIVER }
    ?: error("Value-class member plan ${plan.invocation.symbol} is missing its receiver parameter")
  return when (val type: BridgeType = receiver.transfer.type) {
    is BridgeType.ObjectHandle ->
      "$owner(${receiver.name}.asStableRef<${type.qualifiedName}>().get())"
    is BridgeType.DataValue ->
      "$owner(${receiver.name}.asStableRef<${type.handle.qualifiedName}>().get())"

    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.String,
    BridgeType.Instant,
    BridgeType.Duration,
    is BridgeType.Throwable,
    BridgeType.Uuid,
    is BridgeType.Enum,
    is BridgeType.Interface,
    is BridgeType.BoundInterface,
    is BridgeType.ValueClass,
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
      -> "$owner(${receiver.name})"
  }
}

internal fun ForwardCallablePlanCatalog.planFor(symbol: String): ForwardCallablePlan? {
  val matches: List<ForwardCallablePlan> = plans.filter { plan -> plan.invocation.symbol == symbol }
  // ADR-074: this invariant must be unreachable once the `allDeclarations` funnel filters
  // `isExpect` (an unfiltered expect/actual pair is what used to trip it). A fresh firing means a
  // *new* source of duplicate qualified names, not this one.
  require(matches.size <= 1) {
    "Forward callable catalog has duplicate plans for $symbol; two declarations share one " +
        "qualified name (an unfiltered expect/actual pair is the usual cause)"
  }
  return matches.singleOrNull()
}

/** ADR-210 amendment: the key slots of this plan's `Flow<T>?` parameters, which may be zero. */
private fun ForwardCallablePlan.nullableFlowKeys(): Set<String> = publicSignature.parameters
  .filter { parameter -> parameter.type.isNullableFlowSource() }
  .mapNotNull { parameter -> parameter.asyncSlots?.key }
  .toSet()

private fun kotlinType(parameter: ForwardAbiParameter, isReceiver: Boolean): TypeName {
  if (isReceiver && parameter.transfer.type is BridgeType.ObjectHandle) return cOpaquePointer
  if (parameter.direction == ForwardAbiDirection.OUT && parameter.wireType == ForwardAbiWireType.POINTER) {
    return cOpaquePointer.copy(nullable = true)
  }
  require(parameter.direction == ForwardAbiDirection.IN) {
    "Forward Kotlin plan parameter ${parameter.name} has unsupported direction ${parameter.direction}"
  }
  return kotlinInputType(parameter.transfer.type, parameter.wireType)
}

private fun elementKotlinTypeName(type: BridgeType): String = when (type) {
  BridgeType.String -> "kotlin.String"
  BridgeType.Char -> "kotlin.Char"
  is BridgeType.Primitive -> "kotlin.${type.kind.simpleKotlinName()}"
  is BridgeType.ObjectHandle -> type.kotlinCastType()
  is BridgeType.DataValue -> type.handle.kotlinCastType()
  is BridgeType.Enum -> type.qualifiedName
  // ADR-176: the box holds the Kotlin object itself (a Kotlin-backed instance, or the ADR-084
  // bridge object `nuget_list_add` dereferenced from a C# transfer handle).
  // ADR-224: a generic interface element is cast at its applied (or type-variable) spelling.
  is BridgeType.Interface -> if (type.readsAsTypeVariable) {
    requireNotNull(type.kotlinTypeVariableReadType)
  } else {
    type.kotlinReadType ?: type.qualifiedName
  }
  // ROADMAP Phase 4 (ADR-151 amendment): the incoming box holds the real `ByteArray` --
  // `nuget_list_add` dereferenced the `nuget_bytes_create` handle before storing it -- so the
  // lowering is the plain cast every other handle-shaped component uses. Without this arm the
  // `else` below crashes `packNuget` outright.
  BridgeType.ByteArray -> "kotlin.ByteArray"
  // ADR-245 slice 5: the box holds the Kotlin value its `BoundBoxers` entry adopted.
  is BridgeType.BoundInterface -> type.qualifiedName
  BridgeType.Unit,
  BridgeType.Instant,
  BridgeType.Duration,
  is BridgeType.Throwable,
  BridgeType.Uuid,
  is BridgeType.ValueClass,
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
    -> error("Forward Kotlin plan emitter has no element type name for $type")
}

/**
 * ADR-226: one value class read out of its own box handle, [read] being the `Any?` the handle
 * holds: `null` for the null pointer, the boxed value class otherwise. A generic one is read back
 * through its star projection and re-wrapped over its checked underlying, since its type arguments
 * have no erased spelling here; an own `T` re-wraps at `Any?`, which every `T` call site infers.
 */
internal fun boxedValueClassRead(
  read: String,
  valueClass: BridgeType.ValueClass,
  parameter: String,
): String {
  if (valueClass.typeArguments.isEmpty()) return "($read as ${valueClass.qualifiedName}?)"
  val star: String = valueClass.typeArguments.joinToString(", ", "<", ">") { "*" }
  val underlying: String = underlyingElementCast(
    "$parameter.${valueClass.underlyingPropertyName}", valueClass.underlying,
  )
  return "($read as ${valueClass.qualifiedName}$star?)?.let { $parameter -> " +
      "${valueClass.qualifiedName}($underlying) }"
}

/** A value class underlying read out of a box as [expression]: an own `T` takes ADR-212's bound
 *  cast, anything else the checked cast to its element spelling. */
private fun underlyingElementCast(expression: String, underlying: BridgeType): String {
  val parameter: BridgeType.TypeParameter? =
    underlying.unwrapNullable() as? BridgeType.TypeParameter
  if (parameter != null) {
    val nullable: Boolean = underlying is BridgeType.Nullable
    return typeParameterElementCast(expression, parameter, nullable)
  }
  // A collection underlying (`MaybeBundle<T>(val items: List<T>?)`) converts per element.
  val collection: BridgeType.Collection? = underlying.unwrapNullable() as? BridgeType.Collection
  if (collection != null) {
    if (underlying !is BridgeType.Nullable) return componentLowering(expression, collection)
    return "($expression)?.let { nugetItems -> ${componentLowering("nugetItems", collection)} }"
  }
  return "$expression as ${underlyingElementTypeName(underlying)}"
}

/** A value class underlying's cast target in a collection box: a nullable underlying
 *  (`Nick(val name: String?)`) casts to the nullable spelling of its own type. */
private fun underlyingElementTypeName(underlying: BridgeType): String =
  if (underlying is BridgeType.Nullable) "${elementKotlinTypeName(underlying.type)}?"
  else elementKotlinTypeName(underlying)

/**
 * ADR-081: one component of an incoming collection, cast out of the `Any?` box and, for a value
 * class, re-wrapped. The box never holds the value class itself: the C# call site projected it to
 * the underlying before boxing, so the cast targets the *underlying's* wire type (an int ordinal
 * for an enum underlying) and the value class is reconstructed here, per element, re-running its
 * own `init` exactly as ADR-077's ordinary-position lowering does.
 */
internal fun componentLowering(
  name: String,
  type: BridgeType,
  depth: Int = 0,
): String = when (type) {
  // ADR-099: the component's box holds the *inner container* the C# side built, so the cast target
  // is the wire container (`MutableList<*>`), not the declared Kotlin element type. The star
  // projection is a checked cast with no UNCHECKED_CAST warning; the elements read back as `Any?`
  // either way, and the conversion below is the same one the top level uses.
  is BridgeType.Collection ->
    "($name as ${type.wireContainerType(star = true)})${type.loweringSuffix(".", depth)}"

  // ADR-097: a bare enum arrived as its int ordinal, projected by the C# call site's
  // `Select(x => (int)x)`. Casting to the enum itself here would compile on both sides and
  // ClassCastException at the first call, so this arm and that projection change together.
  is BridgeType.Enum -> "${type.qualifiedName}.entries[$name as kotlin.Int]"

  // ADR-201 amendment: the box holds the managed-exception text the C# call site projected.
  is BridgeType.Throwable -> managedExceptionLowering("($name as kotlin.String)", nullable = false)

  // ADR-212: the box holds the element itself; it is cast to the bound chain, never to `T`.
  is BridgeType.TypeParameter -> typeParameterElementCast(name, type, nullable = false)

  // ADR-235: the element arrived as its parameter wire, ticks or text, and converts back here.
  BridgeType.Instant, BridgeType.Duration, BridgeType.Uuid ->
    narrowComponentLowering(type, "($name as ${narrowComponentWire(type)})")

  is BridgeType.ValueClass -> when (val underlying: BridgeType = type.underlying) {
    is BridgeType.Enum ->
      "${type.qualifiedName}(${underlying.qualifiedName}.entries[$name as kotlin.Int])"
    // ADR-235: a WIRE underlying is read as the bare underlying is, then re-wrapped.
    BridgeType.Instant,
    BridgeType.Duration,
    BridgeType.Uuid,
    is BridgeType.Interface,
    is BridgeType.ValueClass,
    BridgeType.ByteArray,
    is BridgeType.Collection,
      -> type.kotlinConstruct(componentLowering(name, underlying, depth))

    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.String,
    is BridgeType.Throwable,
    is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.BoundInterface,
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
      -> "${type.qualifiedName}(${underlyingElementCast(name, underlying)})"
  }

  // A nullable value class over a nullable underlying (`Nick?` over `String?`) arrived as the
  // value class's own box handle, so the box already holds the value class: `null` and `Nick(null)`
  // stay apart. A generic one is read back through its star projection and re-wrapped over its
  // checked underlying, since the element's own type arguments have no erased spelling here.
  is BridgeType.Nullable if type.boxedValueClassComponent() != null -> {
    val valueClass: BridgeType.ValueClass = requireNotNull(type.boxedValueClassComponent())
    boxedValueClassRead(name, valueClass, letParameter(depth))
  }

  // ADR-083: a null component arrived as the null pointer and is already `null` in the `Any?` box,
  // so the cast simply goes nullable (`as T?` accepts null). A value class re-wraps under `?.let`
  // so its own `init` runs for the present elements only.
  is BridgeType.Nullable -> when (val inner: BridgeType = type.type) {
    // ADR-097: `List<Mood?>` is admitted by isWrappableComponent's Nullable branch the moment a
    // bare Enum is wrappable, and its box holds a nullable int ordinal.
    // ADR-099: the `let` parameter is named by depth, so a nested level cannot shadow the `v` of a
    // Map destructuring one level out.
    is BridgeType.Enum ->
      "($name as kotlin.Int?)?.let { ${letParameter(depth)} -> " +
          "${inner.qualifiedName}.entries[${letParameter(depth)}] }"

    is BridgeType.ValueClass -> when (val underlying: BridgeType = inner.underlying) {
      is BridgeType.Enum ->
        "($name as kotlin.Int?)?.let { ${letParameter(depth)} -> " +
            "${inner.qualifiedName}(${underlying.qualifiedName}" +
            ".entries[${letParameter(depth)}]) }"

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
        -> if (underlying.unwrapNullable() is BridgeType.TypeParameter) {
        // ADR-226: a `T : Any` own `T` rides the null pointer in-band; the box holds the `T`.
        "($name)?.let { ${letParameter(depth)} -> " +
            "${inner.qualifiedName}(${underlyingElementCast(letParameter(depth), underlying)}) }"
      } else {
        // ADR-235: the underlying's own nullable lowering, so a WIRE underlying converts first.
        "(${componentLowering(name, BridgeType.Nullable(underlying), depth)})?.let { " +
            "${letParameter(depth)} -> ${inner.kotlinConstruct(letParameter(depth))} }"
      }
    }

    // ADR-201 amendment: a null element arrived as the null text and stays null.
    is BridgeType.Throwable ->
      managedExceptionLowering("($name as kotlin.String?)", nullable = true)

    // ADR-235: a null element arrived as the null pointer; a present one converts from its wire.
    BridgeType.Instant, BridgeType.Duration, BridgeType.Uuid ->
      "($name as ${narrowComponentWire(inner)}?)?.let { ${letParameter(depth)} -> " +
          "${narrowComponentLowering(inner, letParameter(depth))} }"

    is BridgeType.TypeParameter -> typeParameterElementCast(name, inner, nullable = true)

    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.String,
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
      -> "$name as ${elementKotlinTypeName(inner)}?"
  }

  BridgeType.Unit,
  is BridgeType.Primitive,
  BridgeType.Char,
  BridgeType.String,
  is BridgeType.ObjectHandle, is BridgeType.DataValue,
  is BridgeType.Interface,
  is BridgeType.BoundInterface,
  BridgeType.ByteArray,
  is BridgeType.Callback,
  is BridgeType.AsyncCallback,
  is BridgeType.FlowSource,
  is BridgeType.ReturnedLambda,
  is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
    -> "$name as ${elementKotlinTypeName(type)}"
}

/**
 * ADR-212: one `T` element of an incoming collection, cast to its bound chain as
 * [forwardBoundedRead] casts a bare `T` box: `as kotlin.Any?` unconstrained, `as Bound` for one,
 * a smart-cast chain on a local for several, each nullable for a nullable element. Never `as T`
 * (unchecked) and never [elementKotlinTypeName], which has no spelling for a type parameter.
 *
 * ADR-217: a trampolined `T` is cast exactly as [forwardBoundedRead] casts its box: the
 * star-projected checks, then `as T`, the type variable the enclosing trampoline declares.
 */
private fun typeParameterElementCast(
  name: String,
  type: BridgeType.TypeParameter,
  nullable: Boolean,
): String {
  val mark: String = if (nullable) "?" else ""
  val bounds: List<String> = type.bounds()
  val typeVariable: String? = type.typeVariable()
  if (typeVariable != null) return typeVariableCast(name, bounds, typeVariable, mark)
  return when (bounds.size) {
    0 -> "$name as kotlin.Any$mark"
    1 -> "($name as ${bounds.single()}$mark)"
    else -> {
      val casts: String = bounds.joinToString("") { bound -> "bounded as $bound$mark; " }
      "$name.let { bounded -> ${casts}bounded }"
    }
  }
}

/**
 * ADR-081, read side: the projection appended to a collection-returning invocation before its
 * result is boxed as one `StableRef`. A value-class component is mapped to its underlying (the int
 * ordinal for an enum underlying, the underlying instance for an ObjectHandle underlying), so the
 * generic `nuget_list_get`/`nuget_set_element_at`/`nuget_map_*_at` boxes a value the C# side's
 * `FromHandle<underlying>` can read; C# re-wraps per element. Boxing the value class itself is what
 * bound-and-broke before this ADR. Returns [invocation] unchanged when no component is a value
 * class, so every other collection result keeps its exact previous body.
 */
internal fun collectionResultProjection(
  invocation: String,
  type: BridgeType.Collection,
  nullable: Boolean = false,
  depth: Int = 0,
): String {
  val dot: String = if (nullable) "?." else "."
  val inner: Int = depth + 1
  return when (type.kind) {
    CollectionKind.LIST, CollectionKind.MUTABLE_LIST -> {
      val element: BridgeType = requireNotNull(type.element) {
        "Forward Kotlin collection result has no element type"
      }
      if (!element.componentNeedsProjection()) invocation
      else "$invocation${dot}map { ${lambdaHeader(inner)}" +
          "${componentRaising(elementParameter(inner), element, inner)} }"
    }

    // mapTo(mutableSetOf()) rather than map: `nuget_set_count`/`nuget_set_element_at` cast the box
    // back to `Set<*>`, so the projected copy must still be a Set.
    CollectionKind.SET, CollectionKind.MUTABLE_SET -> {
      val element: BridgeType = requireNotNull(type.element) {
        "Forward Kotlin collection result has no element type"
      }
      if (!element.componentNeedsProjection()) invocation
      else "$invocation${dot}mapTo(mutableSetOf()) { ${lambdaHeader(inner)}" +
          "${componentRaising(elementParameter(inner), element, inner)} }"
    }

    CollectionKind.MAP, CollectionKind.MUTABLE_MAP -> {
      val key: BridgeType = requireNotNull(type.key) { "Forward Kotlin Map result has no key type" }
      val value: BridgeType =
        requireNotNull(type.value) { "Forward Kotlin Map result has no value type" }
      if (!key.componentNeedsProjection() && !value.componentNeedsProjection()) invocation
      else "$invocation${dot}entries${dot}associate { " +
          "(${keyParameter(inner)}, ${valueParameter(inner)}) -> " +
          "${componentRaising(keyParameter(inner), key, inner)} to " +
          "${componentRaising(valueParameter(inner), value, inner)} }"
    }
  }
}

/** The inverse of [componentLowering]: one outgoing component projected to the wire value the
 *  generic box can carry. Identity for everything but a value class (ADR-083: `?.`-lifted when the
 *  component is a nullable value class -- a plain nullable component stays identity, since the box
 *  already holds `Any?` and the nullable read exports carry the null through). */
private fun componentRaising(name: String, type: BridgeType, depth: Int = 0): String {
  val dot: String = if (type is BridgeType.Nullable) "?." else "."
  // ADR-099: a nested collection is boxed as the container object itself, so the only thing to do
  // is raise ITS components, one level down -- the same projection the top level runs.
  if (type is BridgeType.Collection) return collectionResultProjection(name, type, depth = depth)
  // ADR-097: a bare enum leaves as its int ordinal, so the C# side reads `FromHandle<int>` and
  // casts back. Boxing the `Mood` itself is what bound-and-threw before this ADR.
  // ADR-201: a Throwable leaves as its own ADR-107 envelope, which C# rebuilds per element with
  // `NugetErrorNative.BuildException`; a null element stays the null pointer.
  if (((type as? BridgeType.Nullable)?.type ?: type) is BridgeType.Throwable) {
    return if (type is BridgeType.Nullable) "$name?.let { buildError(it, ::nugetMappedType) }"
    else "buildError($name, ::nugetMappedType)"
  }
  if (type.boxedValueClassComponent() != null) return name
  if (type.componentEnum() != null) return "$name${dot}ordinal"
  // ADR-235: an `Instant`/`Duration` element leaves as its ticks, a `Uuid` as its text.
  val narrow: BridgeType = type.unwrapNullable()
  if (narrow == BridgeType.Instant || narrow == BridgeType.Duration) return "$name${dot}toDotNetTicks()"
  if (narrow == BridgeType.Uuid) return "$name${dot}toString()"
  val valueClass: BridgeType.ValueClass = type.componentValueClass() ?: return name
  // ADR-235: a WIRE underlying is boxed as the bare underlying is, one level of unwrap down.
  if (valueClass.underlying.valueClassUnderlyingRole() == ForwardValueClassUnderlying.WIRE) {
    val underlying: BridgeType = valueClass.underlying
    val unwrapped: String = valueClass.kotlinUnderlyingOf(name, type is BridgeType.Nullable)
    return componentRaising(
      unwrapped, if (type is BridgeType.Nullable) BridgeType.Nullable(underlying) else underlying,
      depth,
    )
  }
  return "$name$dot${valueClass.underlyingPropertyName}" +
      if (valueClass.underlying is BridgeType.Enum) "$dot" + "ordinal" else ""
}

internal fun PrimitiveKind.simpleKotlinName(): String = when (this) {
  PrimitiveKind.BOOLEAN -> "Boolean"
  PrimitiveKind.BYTE -> "Byte"
  PrimitiveKind.UBYTE -> "UByte"
  PrimitiveKind.SHORT -> "Short"
  PrimitiveKind.USHORT -> "UShort"
  PrimitiveKind.INT -> "Int"
  PrimitiveKind.UINT -> "UInt"
  PrimitiveKind.LONG -> "Long"
  PrimitiveKind.ULONG -> "ULong"
  PrimitiveKind.FLOAT -> "Float"
  PrimitiveKind.DOUBLE -> "Double"
}

private fun addNullableResult(
  builder: FunSpec.Builder,
  type: BridgeType,
  invocation: String,
  call: ForwardNativeCall,
  errorName: String?,
) {
  when (type) {
    // ADR-061 (2026-09-16 amendment): a nullable collection rides the nullable-handle body too --
    // `nullableHandleResultBody` returns Kotlin null before it ever builds a StableRef, so the
    // null pointer is the null. ADR-081's per-element projection is `?.`-lifted so a null result
    // never dereferences, exactly as the ADR-075 getter does it.
    // ADR-147: `T?` rides the same null-pointer-then-handle body.
    // ADR-239: and so does a nullable returned lambda.
    // ADR-151: and so does `ByteArray?`.
    is BridgeType.ObjectHandle, is BridgeType.DataValue, is BridgeType.Interface,
    is BridgeType.Collection,
    BridgeType.ByteArray, is BridgeType.TypeParameter, is BridgeType.ReturnedLambda -> {
      val boxed: String =
        if (type is BridgeType.Collection) {
          collectionResultProjection(invocation, type, nullable = true)
        } else {
          BridgeType.Nullable(type).kotlinFunctionOf(invocation)
        }
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        nullableHandleResultBody(boxed, errorName),
        nugetHandles,
        *errorTypes(errorName),
      )
    }

    // ADR-201: the ADR-107 nullable getter body verbatim -- the envelope is built only for a
    // non-null value, and a null result ships the null pointer.
    is BridgeType.Throwable -> {
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        nullableHandleResultBody(
          "$invocation?.let { buildError(it, ::nugetMappedType) }", errorName,
        ),
        nugetHandles,
        *errorTypes(errorName),
      )
    }

    BridgeType.String -> {
      require(call.result == ForwardAbiWireType.POINTER) {
        "Forward Kotlin nullable String result must use POINTER"
      }
      builder.returns(kotlinType("String").copy(nullable = true))
      builder.addCode(
        errorHandlingValueBody(invocation, errorName, "null"), *errorTypes(errorName),
      )
    }

    // ADR-106: `Uuid?` ships the null pointer for null, the text otherwise -- the String shape
    // with a safe-called `toString()`, never Instant's has-value pair.
    BridgeType.Uuid -> {
      require(call.result == ForwardAbiWireType.POINTER) {
        "Forward Kotlin nullable Uuid result must use POINTER"
      }
      builder.returns(kotlinType("String").copy(nullable = true))
      builder.addCode(
        errorHandlingValueBody("$invocation?.toString()", errorName, "null"),
        *errorTypes(errorName),
      )
    }

    // ADR-077 sub-items 3/4: safe-call unboxing; a Kotlin null ships the null pointer, either as
    // a null String pointer or as a null StableRef pointer for an ObjectHandle underlying.
    // ADR-079: a Primitive/Enum underlying has no null pointer to ride, so it takes the ADR-061
    // BOOLEAN + valueOut shape instead, writing the *unboxed* underlying (the ordinal for an enum)
    // through the underlying's own CVar.
    is BridgeType.ValueClass -> {
      val underlying: BridgeType = type.underlying
      val fansOut: Boolean = underlying is BridgeType.Primitive || underlying is BridgeType.Enum ||
          // ADR-234: a `Char` underlying writes its code unit, as a bare `Char?` result does.
          underlying == BridgeType.Char
      if (fansOut) {
        require(call.result == ForwardAbiWireType.BOOLEAN) {
          "Forward Kotlin nullable value-class result over a primitive/enum underlying " +
              "must use BOOLEAN"
        }
        val valueOut: ForwardAbiParameter = requireNotNull(
          call.parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT },
        ) { "Forward Kotlin nullable value-class result is missing valueOut" }
        val written: String = "result.${type.underlyingPropertyName}" +
            if (underlying is BridgeType.Enum) ".ordinal"
            else if (underlying == BridgeType.Char) ".code.toUShort()"
            else ""
        val kind: PrimitiveKind =
          if (underlying is BridgeType.Primitive) underlying.kind
          else if (underlying == BridgeType.Char) PrimitiveKind.USHORT
          else PrimitiveKind.INT
        builder.returns(kotlinType("Boolean"))
        builder.addCode(
          nullablePrimitiveResultBody(invocation, valueOut.name, errorName, written),
          cVarType(kind),
          *errorTypes(errorName),
        )
        return
      }
      require(call.result == ForwardAbiWireType.POINTER) {
        "Forward Kotlin nullable value-class result must use POINTER"
      }
      val unboxed = "$invocation?.${type.underlyingPropertyName}"
      if (underlying is BridgeType.ObjectHandle || underlying is BridgeType.DataValue) {
        builder.returns(cOpaquePointer.copy(nullable = true))
        builder.addCode(
          nullableHandleResultBody(unboxed, errorName),
          nugetHandles,
          *errorTypes(errorName),
        )
      } else {
        builder.returns(kotlinType("String").copy(nullable = true))
        builder.addCode(
          errorHandlingValueBody(unboxed, errorName, "null"),
          *errorTypes(errorName),
        )
      }
    }

    is BridgeType.Primitive -> {
      require(call.result == ForwardAbiWireType.BOOLEAN) {
        "Forward Kotlin nullable primitive result must use BOOLEAN"
      }
      val valueOut: ForwardAbiParameter = requireNotNull(
        call.parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT },
      ) { "Forward Kotlin nullable primitive result is missing valueOut" }
      builder.returns(kotlinType("Boolean"))
      builder.addCode(
        nullablePrimitiveResultBody(invocation, valueOut.name, errorName),
        cVarType(type.kind),
        *errorTypes(errorName),
      )
    }

    // ADR-080: same BOOLEAN + valueOut shape, writing the `int` ordinal into valueOut.
    is BridgeType.Enum -> {
      require(call.result == ForwardAbiWireType.BOOLEAN) {
        "Forward Kotlin nullable enum result must use BOOLEAN"
      }
      val valueOut: ForwardAbiParameter = requireNotNull(
        call.parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT },
      ) { "Forward Kotlin nullable enum result is missing valueOut" }
      builder.returns(kotlinType("Boolean"))
      builder.addCode(
        nullablePrimitiveResultBody(invocation, valueOut.name, errorName, "result.ordinal"),
        cVarType(PrimitiveKind.INT),
        *errorTypes(errorName),
      )
    }

    // ADR-098 amendment (boundary nullability part C): same BOOLEAN + valueOut shape, writing the
    // character's `.code` as a `UShort` through a `UShortVar`. kotlinx.cinterop has no `CharVar`
    // (`unresolved reference`, measured on Kotlin/Native 2.4.10), and the plan's valueOut transfer
    // type is Primitive(USHORT) to match, so C# reads `out ushort` and casts.
    BridgeType.Char -> {
      require(call.result == ForwardAbiWireType.BOOLEAN) {
        "Forward Kotlin nullable Char result must use BOOLEAN"
      }
      val valueOut: ForwardAbiParameter = requireNotNull(
        call.parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT },
      ) { "Forward Kotlin nullable Char result is missing valueOut" }
      builder.returns(kotlinType("Boolean"))
      builder.addCode(
        nullablePrimitiveResultBody(invocation, valueOut.name, errorName, "result.code.toUShort()"),
        cVarType(PrimitiveKind.USHORT),
        *errorTypes(errorName),
      )
    }

    // ADR-076: same BOOLEAN + valueOut shape as the nullable-primitive case above, except the
    // Kotlin Instant result is converted to ticks before it is written into valueOut.
    // ADR-103: Duration rides the identical branch; `toDotNetTicks()` resolves on its own receiver.
    BridgeType.Instant, BridgeType.Duration -> {
      require(call.result == ForwardAbiWireType.BOOLEAN) {
        "Forward Kotlin nullable Instant result must use BOOLEAN"
      }
      val valueOut: ForwardAbiParameter = requireNotNull(
        call.parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT },
      ) { "Forward Kotlin nullable Instant result is missing valueOut" }
      builder.returns(kotlinType("Boolean"))
      builder.addCode(
        nullableInstantResultBody(invocation, valueOut.name, errorName),
        cVarType(PrimitiveKind.LONG),
        *errorTypes(errorName),
      )
    }

    // ADR-245 slice 2: the non-null GCHandle result behind `?.let`, so a null ships the null
    // pointer and mints nothing.
    is BridgeType.BoundInterface -> {
      require(call.result == ForwardAbiWireType.POINTER) {
        "Forward Kotlin nullable bound-interface result must use POINTER"
      }
      builder.returns(cOpaquePointer.copy(nullable = true))
      builder.addCode(
        errorHandlingValueBody(type.nullableHandleOutExpression(invocation), errorName, "null"),
        *errorTypes(errorName),
      )
    }

    BridgeType.Unit,
    is BridgeType.Nullable,
    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
      -> error("Forward Kotlin plan emitter has no nullable result route for $type")
  }
}

private fun kotlinResultType(wireType: ForwardAbiWireType): TypeName = when (wireType) {
  ForwardAbiWireType.BOOLEAN -> kotlinType("Boolean")
  ForwardAbiWireType.INT8 -> kotlinType("Byte")
  ForwardAbiWireType.UINT8 -> kotlinType("UByte")
  ForwardAbiWireType.INT16 -> kotlinType("Short")
  ForwardAbiWireType.UINT16 -> kotlinType("UShort")
  ForwardAbiWireType.INT32 -> kotlinType("Int")
  ForwardAbiWireType.UINT32 -> kotlinType("UInt")
  ForwardAbiWireType.INT64 -> kotlinType("Long")
  ForwardAbiWireType.UINT64 -> kotlinType("ULong")
  ForwardAbiWireType.FLOAT32 -> kotlinType("Float")
  ForwardAbiWireType.FLOAT64 -> kotlinType("Double")
  ForwardAbiWireType.STRING -> kotlinType("String")
  ForwardAbiWireType.CHAR16 -> kotlinType("Char")
  ForwardAbiWireType.VOID,
  ForwardAbiWireType.POINTER,
  ForwardAbiWireType.UNKNOWN,
    -> error("Forward Kotlin plan emitter has no direct-value Kotlin type for $wireType")
}

private fun kotlinType(name: String): ClassName = ClassName("kotlin", name)

private fun cVarType(kind: PrimitiveKind): ClassName = ClassName(
  "kotlinx.cinterop",
  when (kind) {
    PrimitiveKind.BYTE -> "ByteVar"
    PrimitiveKind.UBYTE -> "UByteVar"
    PrimitiveKind.SHORT -> "ShortVar"
    PrimitiveKind.USHORT -> "UShortVar"
    PrimitiveKind.INT -> "IntVar"
    PrimitiveKind.UINT -> "UIntVar"
    PrimitiveKind.LONG -> "LongVar"
    PrimitiveKind.ULONG -> "ULongVar"
    PrimitiveKind.FLOAT -> "FloatVar"
    PrimitiveKind.DOUBLE -> "DoubleVar"
    PrimitiveKind.BOOLEAN -> "BooleanVar"
  },
)

/**
 * ADR-132: an extension receiver lowers **exactly** like a parameter, one slot to the left.
 *
 * The planner already admits a receiver through the same `inputSkipReason()` gate a declared
 * parameter passes and mints it the same wire (`receiverParameter` ->
 * `nativeInputParameters("receiver", ...)`), so re-deriving the expression here is what let
 * `Interface`, `Nullable(ValueClass(..))`, `Enum`, `Collection` and a dozen other admitted shapes
 * fall to a bare-name `else` arm and render an unresolved Kotlin reference. There is no `else` any
 * more: an un-lowerable receiver hits [loweredArgument]'s `error`, i.e. a loud build failure,
 * rather than a name passed through. The ADR-077 value-class and ADR-105 nullable-handle spellings
 * are unchanged: [loweredArgument] emits the same strings those arms did.
 */
private fun receiverExpression(
  plan: ForwardCallablePlan,
  receiver: ForwardAbiParameter,
  lowering: (ForwardPublicParameter) -> String,
): String {
  // ADR-132 amendment: lowered from the plan's public receiver, never from the RECEIVER slot. A
  // has-value fan-out receiver's value slot carries the non-null inner type, so lowering off it
  // spells a bare `receiver.f()` that compiles clean, never reads the flag, and hands Kotlin `0`
  // (or the non-null twin overload) where the caller passed `null`.
  val parameter: ForwardPublicParameter = plan.publicSignature.receiver
    ?: ForwardPublicParameter(receiver.name, receiver.transfer.type)
  val lowered: String = lowering(parameter)
  // A conditional lowering (`if (receiverHasValue) receiver else null`) is not a postfix
  // expression: unparenthesized, the member call would bind to the `else` branch. Every other
  // lowering is already postfix (a name, a call, or a safe-call chain) and is left byte-identical.
  return if (lowered.startsWith("if (")) "($lowered)" else lowered
}

/**
 * ADR-196: the last segment of a (possibly applied) Kotlin type spelling, type arguments included:
 * `Tag<Any?>` of `pkg.Tin<Any?>.Tag<Any?>`, `Tagged<pkg.Pet>` of `pkg.Basket.Tagged<pkg.Pet>`. A
 * plain `substringAfterLast('.')` would split inside a qualified type argument.
 */
private fun String.innerConstructorName(): String {
  var depth = 0
  var start = 0
  forEachIndexed { index, char ->
    when (char) {
      '<' -> depth++
      '>' -> depth--
      '.' -> if (depth == 0) start = index + 1
    }
  }
  return substring(start)
}

/**
 * ADR-147: the Kotlin type a receiver handle is read back as. `asStableRef` takes a *type*
 * argument, so a generic owner must be fully applied (`Crate<Any?>`, `Kennel<Pet>`): the bare
 * qualified name does not compile, and a star projection makes every `T`-typed parameter `Nothing`.
 * The planner stores that applied spelling; everything else keeps the bare qualified name. A
 * multi-bound parameter has no erased argument and is star-projected here; [ownerCall] types the
 * receiver of a member that takes a value of it.
 */
private fun ForwardCallablePlan.ownerTypeName(): String =
  invocation.ownerType?.spelling ?: invocation.symbol.substringBeforeLast('.')

/** ADR-147: every bound a `T` box is cast to, first one first; empty when unconstrained. */
private fun BridgeType.TypeParameter.bounds(): List<String> =
  listOfNotNull(boundQualifiedName) + additionalBounds

/**
 * `@Suppress("UNCHECKED_CAST")` for an export whose checked bound read casts to a generic bound's
 * erased spelling (`as kotlin.Comparable<Any?>`). The cast checks the bound's class at run time;
 * only its arguments are unchecked, and the read's static type is consumed downstream (an
 * argument, a witness, inference), so a star projection does not type-check there. Generated
 * output carries no file-level suppression, so it is added per export, never to the whole file.
 */
internal val forwardUncheckedCastSuppression: AnnotationSpec =
  AnnotationSpec.builder(ClassName("kotlin", "Suppress")).addMember("%S", "UNCHECKED_CAST").build()

/** True when one of [bounds] (an erased bound spelling) is a generic type, so its cast warns. */
internal fun List<String>.castsToGenericBound(): Boolean = any { bound -> '<' in bound }

/** True when this plan reads a non-trampolined `T` through a generic bound's erased spelling. */
private fun ForwardCallablePlan.castsToGenericBound(): Boolean =
  publicSignature.parameters.any { parameter -> parameter.type.castsToGenericBound() }

/** ADR-212: a collection component's element cast is the same bound read, so it is scanned too. */
private fun BridgeType.castsToGenericBound(): Boolean {
  val type: BridgeType = unwrapNullable()
  if (type is BridgeType.Collection) {
    return listOfNotNull(type.element, type.key, type.value).any { it.castsToGenericBound() }
  }
  return type is BridgeType.TypeParameter && !type.trampolined &&
    type.bounds().castsToGenericBound()
}

/** ADR-198: the trampoline type variable a trampolined `T` box is cast to, else null. */
private fun BridgeType.TypeParameter.typeVariable(): String? = kotlinName.takeIf { trampolined }

/**
 * ADR-198: the owner's type parameters this export runs under a trampoline for, in declaration
 * order; empty for every export that keeps its ADR-147 shape. Only a value IN needs the
 * trampoline: a result or a property read leaves the star-projected receiver to type it.
 */
private fun ForwardCallablePlan.trampolineParameters(): List<ForwardGenericOwnerParameter> =
  invocation.ownerType?.typeParameters.orEmpty().filter { typeParameter ->
    needsTypeVariable(typeParameter)
  }

/**
 * ADR-217: the type-variable rule for an owner's `T`. An export that takes a value mentioning it,
 * bare, at any depth of a collection or in an open generic class, needs the trampoline's own
 * type variable when nothing else spells it: a bound with no closed spelling (ADR-198), or an
 * intersection (ADR-147) that no bare parameter witnesses, since a `List<Pet & Trainable>` cannot type `Arena<*>.team`. A member's
 * own `T` takes the same rule in [forwardMethodTypeParameters].
 */
private fun ForwardCallablePlan.needsTypeVariable(
  typeParameter: ForwardGenericOwnerParameter,
): Boolean {
  val parameters: List<ForwardPublicParameter> = publicSignature.parameters
  // ADR-225: a value-class member's receiver is a value in too, re-wrapped as `Doze(read as T)`.
  val receiverMentions: Boolean = invocation.origin == ForwardCallableOrigin.VALUE_CLASS_MEMBER &&
      (publicSignature.receiver?.type as? BridgeType.ValueClass)?.underlying
        ?.mentionsAnywhere(typeParameter) == true
  if (receiverMentions) return typeParameter.trampolined
  // ADR-225: a secondary constructor no parameter witnesses names the type variable itself.
  val constructs: Boolean = invocation.origin == ForwardCallableOrigin.VALUE_CLASS_MEMBER &&
      publicSignature.receiver == null &&
      invocation.valueClassConstruction?.substringAfter('<', "")?.removeSuffix(">")
        ?.split(',')?.any { argument -> argument.trim() == typeParameter.kotlinName } == true
  if (constructs) return true
  if (parameters.none { parameter -> parameter.type.mentionsAnywhere(typeParameter) }) return false
  if (typeParameter.trampolined) return true
  return typeParameter.erased == null && parameters.none { parameter ->
    parameter.mentions(typeParameter)
  }
}

/**
 * ADR-217: [this] plan with every `T` the trampoline declares marked as read through it: a
 * [BridgeType.TypeParameter] (bare, nullable or a collection component) casts to the type
 * variable, and an open generic class over only such variables casts to its declared spelling.
 * Kotlin-only: the C# projection and the ABI contract read the plan as planned.
 */
private fun ForwardCallablePlan.withTypeVariables(): ForwardCallablePlan {
  val variables: Set<String> = trampolineParameters().map { it.kotlinName }.toSet() +
      publicSignature.typeParameters
        .filter { typeParameter -> typeParameter.trampolineBounds.isNotEmpty() }
        .map { typeParameter -> typeParameter.kotlinName }
  if (variables.isEmpty()) return this
  val parameters: List<ForwardPublicParameter> = publicSignature.parameters.map { parameter ->
    parameter.copy(type = parameter.type.readThrough(variables))
  }
  val receiver: ForwardPublicParameter? = publicSignature.receiver
    ?.takeIf { invocation.origin == ForwardCallableOrigin.VALUE_CLASS_MEMBER }
    ?.let { self -> self.copy(type = self.type.readThrough(variables)) }
    ?: publicSignature.receiver
  return copy(publicSignature = publicSignature.copy(parameters = parameters, receiver = receiver))
}

/**
 * This plan with no slot named like a package its body spells ([movedOffPackages]). The packages
 * are looked for in the plan's own text, which holds every declared type the body can name. A match
 * that turns out not to be one costs nothing but the `_`.
 */
private fun ForwardCallablePlan.withPackagesClear(): ForwardCallablePlan {
  val slots: List<String> = nativeExports.flatMap { call -> call.parameters }.map { it.name }
  val names: List<String> = publicSignature.parameters.map { it.name }.filter { it in slots }
  if (names.isEmpty()) return this
  val spelled: String = toString()
  val moved: Map<String, String> =
    names.movedOffPackages(taken = dispatcherNames()) { name -> spelled.spellsPackage(name) }
  if (moved.isEmpty()) return this
  val parameters: List<ForwardPublicParameter> = publicSignature.parameters.map { parameter ->
    parameter.copy(name = moved[parameter.name] ?: parameter.name)
  }
  val exports: List<ForwardNativeCall> = nativeExports.map { call ->
    call.copy(
      parameters = call.parameters.map { slot -> slot.copy(name = moved[slot.name] ?: slot.name) },
    )
  }
  return copy(
    publicSignature = publicSignature.copy(parameters = parameters),
    nativeExports = exports,
  )
}

private fun BridgeType.readThrough(variables: Set<String>): BridgeType = when (this) {
  is BridgeType.TypeParameter -> if (kotlinName in variables) copy(trampolined = true) else this
  is BridgeType.Nullable -> BridgeType.Nullable(type.readThrough(variables))
  // ADR-215 lane C: the generated suspend lambda and flow spell a declared `T` as its variable.
  is BridgeType.AsyncCallback -> copy(
    parameters = parameters.map { parameter -> parameter.readThrough(variables) },
    result = result.readThrough(variables),
  )

  is BridgeType.FlowSource -> copy(element = element.readThrough(variables))
  // ADR-220: a member's own `T` inside a generic value class is unwrapped through the same cast.
  is BridgeType.ValueClass -> copy(underlying = underlying.readThrough(variables))
  is BridgeType.Collection -> copy(
    element = element?.readThrough(variables),
    key = key?.readThrough(variables),
    value = value?.readThrough(variables),
  )

  // ADR-242: a data value is never generic, so it never reads as a type variable.
  is BridgeType.DataValue -> this
  is BridgeType.ObjectHandle ->
    if (open && typeVariables.isNotEmpty() && variables.containsAll(typeVariables)) {
      copy(readsAsTypeVariable = true)
    } else {
      this
    }

  // ADR-222: a generic interface parameter reads as a generic class reference does.
  is BridgeType.Interface ->
    if (open && typeVariables.isNotEmpty() && variables.containsAll(typeVariables)) {
      copy(readsAsTypeVariable = true)
    } else {
      this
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
  is BridgeType.BoundInterface,
  BridgeType.ByteArray,
  is BridgeType.Callback,
  is BridgeType.ReturnedLambda,
  is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
    -> this
}

/** ADR-217: the type a handle box is cast to; the declared spelling inside a trampoline. */
private fun BridgeType.ObjectHandle.kotlinCastType(): String =
  if (readsAsTypeVariable) requireNotNull(kotlinTypeVariableReadType) else
    kotlinReadType ?: qualifiedName

/** ADR-217: the `asStableRef` read of a handle at [ref], through `Any` inside a trampoline. */
private fun BridgeType.ObjectHandle.handleRead(ref: String, nullable: Boolean): String {
  if (!readsAsTypeVariable) {
    val read: String = kotlinReadType ?: qualifiedName
    return if (nullable) "$ref?.asStableRef<$read>()?.get()" else "$ref.asStableRef<$read>().get()"
  }
  // `asStableRef` is reified and a type variable is not: read as `Any`, cast unchecked.
  return if (nullable) "($ref?.asStableRef<Any>()?.get() as ${kotlinCastType()}?)"
  else "($ref.asStableRef<Any>().get() as ${kotlinCastType()})"
}

/**
 * ADR-198: [this] export re-shaped around a trampoline. The export cannot be generic, and no
 * closed type argument is within an unspellable bound, so the whole body moves into a local
 * function that re-declares each of [typeVariables] (name to declared bounds) and is called at
 * `Nothing`. Inside it a `T` is a real type variable: the owner is cast to `Owner<T>` and every
 * box to `T`, unchecked (hence the suppression, on the local function only) after the checked
 * star-projected casts [forwardBoundedRead] emits.
 *
 * The local function returns the export's wire type, never `T`: called at `Nothing`, a `T`
 * result would be typed `Nothing`. A local function rather than a private top-level one, as
 * `nugetTypedOwner` is, so no second top-level name can collide with an export.
 */
internal fun FunSpec.trampolined(typeVariables: List<Pair<String, List<String>>>): FunSpec {
  if (typeVariables.isEmpty()) return this
  val names: String = typeVariables.joinToString(", ") { (name, _) -> name }
  val where: String = typeVariables
    .flatMap { (name, bounds) -> bounds.map { bound -> "$name : $bound" } }
    .joinToString(", ")
  val phantoms: String = typeVariables.joinToString(", ") { "Nothing" }
  val returnsValue: Boolean = returnType != UNIT
  // One literal, so no line wrap can fall inside the header; the return type fully qualified.
  val header: String = "fun <$names> nugetTrampoline()" +
      (if (returnsValue) ": $returnType" else "") +
      (if (where.isEmpty()) "" else " where $where") + " {"
  val call: String = "nugetTrampoline<$phantoms>()"
  val code: CodeBlock = CodeBlock.builder()
    .add("%L\n", "@Suppress(\"UNCHECKED_CAST\")")
    .add("%L\n", header)
    .indent()
    .add(body)
    .unindent()
    .add("\n}\n")
    .add("%L\n", if (returnsValue) "return $call" else call)
    .build()
  return toBuilder().clearBody().addCode(code).build()
}

/**
 * The read of a `T` box at [pointer]: as `Any`, then cast to each of [bounds]. The cast is the
 * bound check. `asStableRef<Bound>()` is a generic, unchecked cast in Kotlin/Native, so a `T`
 * outside a bound C# cannot see (a dropped builtin: `Weigh<uint>` against `T : Number`) used to
 * reach the body unchecked, where `value.toDouble()` dispatches on an object of the wrong class.
 * An `as` to a class is checked (a generic bound checks its erased class, `Comparable<Any?>`
 * checks `Comparable`), so it now fails here as a ClassCastException, inside the export's `try`,
 * and reaches C# as the mapped exception.
 *
 * One bound is a single cast; several (`where T : Comparable<T>, T : Pet`) are smart casts on a
 * local, which Kotlin types as the intersection no single type names. A [nullable] read casts to
 * each bound's nullable form, so null passes through. Unconstrained, it is the plain `Any` read.
 */
internal fun forwardBoundedRead(
  pointer: String,
  bounds: List<String>,
  nullable: Boolean,
  // ADR-198: inside a trampoline, the type parameter the read is finally cast to; [bounds] are
  // then the star-projected checks that run first.
  typeVariable: String? = null,
): String {
  val read: String =
    if (nullable) "$pointer?.asStableRef<Any>()?.get()" else "$pointer.asStableRef<Any>().get()"
  val mark: String = if (nullable) "?" else ""
  if (typeVariable != null) return typeVariableCast(read, bounds, typeVariable, mark)
  return when (bounds.size) {
    0 -> read
    1 -> "($read as ${bounds.single()}$mark)"
    else -> {
      val casts: String = bounds.joinToString("") { bound -> "bounded as $bound$mark; " }
      "$read.let { bounded -> ${casts}bounded }"
    }
  }
}

/**
 * ADR-198 + ADR-217: [subject] checked against each of [bounds] (star-projected spellings for an
 * unspellable bound) and then cast to [typeVariable], the trampoline's own `T`. One string for a
 * bare box ([forwardBoundedRead]) and a collection element ([typeParameterElementCast]).
 */
private fun typeVariableCast(
  subject: String,
  bounds: List<String>,
  typeVariable: String,
  mark: String,
): String {
  val casts: String = bounds.joinToString("") { bound -> "bounded as $bound$mark; " }
  return "$subject.let { bounded -> ${casts}bounded as $typeVariable$mark }"
}

/**
 * ADR-147: [call] on the handle's receiver. A generic owner is read back fully applied, a
 * multi-bound parameter star-projected ([ForwardGenericOwner.spelling]), which is all a member
 * that takes no value of such a parameter needs.
 *
 * A member that does take one (`fun swap(next: T)`) cannot be called on `Arena<*>`, and no type
 * argument spells the intersection. A local generic function re-states the owner's bounds and
 * casts the receiver to the owner applied to its own `T`, inferred from a witness: the decoded
 * argument itself, whose type is the intersection ([forwardBoundedRead]). The witness is only read
 * for its type.
 */
private fun ownerCall(plan: ForwardCallablePlan, call: String): String {
  val owner: ForwardGenericOwner = plan.invocation.ownerType
    ?: return "handle.asStableRef<${plan.ownerTypeName()}>().get().$call"
  // ADR-198: inside the trampoline the owner is applied to the trampoline's own type variables,
  // through a cast (`asStableRef` is reified, and a type variable is not).
  val trampoline: Set<String> = plan.trampolineParameters().map { it.kotlinName }.toSet()
  if (trampoline.isNotEmpty()) {
    val applied: String = owner.applied(
      owner.typeParameters.joinToString(", ") { typeParameter ->
        if (typeParameter.kotlinName in trampoline) typeParameter.kotlinName
        else typeParameter.erased ?: "*"
      },
    )
    return "(handle.asStableRef<Any>().get() as $applied).$call"
  }
  val witnesses: List<Pair<ForwardGenericOwnerParameter, ForwardPublicParameter>> =
    owner.typeParameters
      .filter { typeParameter -> typeParameter.erased == null }
      .mapNotNull { typeParameter ->
        plan.publicSignature.parameters
          .firstOrNull { parameter -> parameter.mentions(typeParameter) }
          ?.let { parameter -> typeParameter to parameter }
      }
  if (witnesses.isEmpty()) return "handle.asStableRef<${owner.spelling}>().get().$call"

  val typed: List<String> = witnesses.map { (typeParameter, _) -> typeParameter.kotlinName }
  val applied: String = owner.applied(
    owner.typeParameters.joinToString(", ") { typeParameter ->
      if (typeParameter.kotlinName in typed) typeParameter.kotlinName else typeParameter.erased ?: "*"
    },
  )
  // A non-null `T`'s witness may still be a null `T?` argument (or an unset default), and a
  // nullable-bounded `T` already admits null.
  val parameters: String = witnesses.mapIndexed { index, (typeParameter, _) ->
    "witness$index: ${typeParameter.kotlinName}" + if (typeParameter.nullableBound) "" else "?"
  }.joinToString(", ")
  val where: String = witnesses.flatMap { (typeParameter, _) ->
    typeParameter.bounds.map { bound -> "${typeParameter.kotlinName} : $bound" }
  }.joinToString(", ")
  val values: String = witnesses.joinToString(", ") { (_, parameter) -> witnessValue(parameter) }
  return buildString {
    appendLine("run {")
    appendLine("  @Suppress(\"UNCHECKED_CAST\")")
    appendLine(
      "  fun <${typed.joinToString(", ")}> nugetTypedOwner(owner: Any, $parameters): $applied " +
          "where $where ="
    )
    appendLine("    owner as $applied")
    appendLine("  nugetTypedOwner(handle.asStableRef<Any>().get(), $values).$call")
    append("}")
  }
}

/**
 * The constructor's owner spelling: [ForwardGenericOwner.spelling], except that a multi-bound
 * parameter is inferred from the arguments (`Kennel<_>`), or is `Nothing` when no parameter
 * mentions it (`Shelf<Nothing>()`): `Nothing` is within every bound, and a constructor that takes
 * no `T` makes no `T` value for it to type.
 */
private fun constructorTypeName(plan: ForwardCallablePlan, owner: ForwardGenericOwner): String {
  if (owner.typeParameters.all { typeParameter -> typeParameter.erased != null }) {
    return owner.spelling
  }
  return owner.applied(
    owner.typeParameters.joinToString(", ") { typeParameter ->
      val mentioned: Boolean =
        plan.publicSignature.parameters.any { parameter -> parameter.mentions(typeParameter) }
      // ADR-198 + ADR-217: a parameter under the trampoline is named by its own type variable.
      val variable: String? =
        typeParameter.kotlinName.takeIf { plan.needsTypeVariable(typeParameter) }
      typeParameter.erased ?: variable ?: if (mentioned) "_" else "Nothing"
    },
  )
}

private fun ForwardPublicParameter.mentions(typeParameter: ForwardGenericOwnerParameter): Boolean =
  (type.unwrapNullable() as? BridgeType.TypeParameter)?.kotlinName == typeParameter.kotlinName

/**
 * ADR-217: [this] mentions [typeParameter] bare, as a component of a collection at any depth, or
 * as an argument of an open generic class.
 * Only the type-variable rule reads it: the ADR-147 witness search in [ownerCall] keeps the bare
 * [mentions], since a list is no `witness0: T?`.
 */
private fun BridgeType.mentionsAnywhere(typeParameter: ForwardGenericOwnerParameter): Boolean {
  val type: BridgeType = unwrapNullable()
  if (type is BridgeType.Collection) {
    return listOfNotNull(type.element, type.key, type.value)
      .any { component -> component.mentionsAnywhere(typeParameter) }
  }
  // An open generic class (`Box<T>`): an invariant `Box<Pet>` cannot type `Arena<*>.swap` either.
  if (type is BridgeType.ObjectHandle) return typeParameter.kotlinName in type.typeVariables
  // ADR-228: a generic value class's box export takes the struct over its own `T`.
  if (type is BridgeType.ValueClass) return type.underlying.mentionsAnywhere(typeParameter)
  return (type as? BridgeType.TypeParameter)?.kotlinName == typeParameter.kotlinName
}

/**
 * A witness's value: the parameter's own lowering, or the ADR-164 local an unset default leaves
 * null, which the witness's `T?` admits.
 */
private fun witnessValue(parameter: ForwardPublicParameter): String = when {
  parameter.default == null -> loweredArgument(parameter)
  parameter.default?.encoding == ForwardDefaultEncoding.PRESENCE -> loweredArgument(parameter)
  else -> parameter.defaultLocal
}

/**
 * ADR-163: a Kotlin package spelled as the receiver-free qualifier of a top-level call, with the
 * trailing `.` included so the root package yields the empty string and the call stays bare.
 *
 * Each segment is backtick-escaped when it is a Kotlin hard keyword: `package in.house` is legal
 * Kotlin, and `in.house.rollCall()` is not.
 */
internal fun kotlinPackageReference(packageName: String): String {
  if (packageName.isEmpty()) return ""
  return packageName.split(".")
    .joinToString(".") { segment ->
      if (segment in KOTLIN_HARD_KEYWORDS) "`$segment`" else segment
    } + "."
}

/**
 * ADR-163: the one import a qualified top-level call still needs.
 *
 * [kotlinPackageReference] returns the empty string for the DEFAULT package, so the call there is a
 * bare simple name, and the generated file lives in its own package: without an import that is an
 * `Unresolved reference`. Every route that spells a top-level call must go through this, or the
 * default package compiles on the plan route and breaks on a legacy one.
 *
 * A root-package declaration cannot collide with a namesake from another package under this scheme,
 * because the other one is spelled qualified, so the single import is unambiguous by construction.
 */
internal fun FileSpec.Builder.importIfDefaultPackage(declaration: KSDeclaration) {
  if (declaration.packageName.asString().isEmpty()) {
    addImport("", declaration.simpleName.asString())
  }
}

/**
 * The alias an extension function named [name] in [packageName] is imported and called under.
 *
 * A pure function of the qualified name, never of the export: KotlinPoet keeps ONE import per
 * qualified name (`FileSpec` keys them by `qualifiedName`), so per-overload aliases would drop all
 * but one, and `import pkg.y as A` already brings every overload of `pkg.y` in under `A`.
 * Injective, so two packages never share an alias: `_` becomes `_u` and `.` becomes `__`.
 */
internal fun forwardExtensionImportAlias(packageName: String, name: String): String {
  val qualified: String = if (packageName.isEmpty()) name else "$packageName.$name"
  // Any other character a plain identifier cannot carry (the space of a backticked `tug hard`)
  // becomes `_x` and its four hex digits, so the alias needs no backticks at its call site. Still
  // injective: a literal `_` is always `_u`, so `_x` only ever comes from this arm.
  return "nuget_ext_" + buildString {
    qualified.forEach { char ->
      when {
        char == '_' -> append("_u")
        char == '.' -> append("__")
        char.isLetterOrDigit() -> append(char)
        else -> append("_x").append(char.code.toString(16).padStart(4, '0'))
      }
    }
  }
}

/**
 * Imports the extension function [name] of [packageName] under [alias].
 *
 * The simple name is backticked on purpose. KotlinPoet keys imports by qualified name, so an
 * aliased `pkg.q` would replace a plain `pkg.q` import another route needs (a top-level `val q`
 * beside `fun Foo.q()`). Kotlin reads `pkg.`q`` and `pkg.q` as the same name; KotlinPoet keys
 * them apart.
 */
internal fun FileSpec.Builder.addForwardExtensionImport(
  packageName: String,
  name: String,
  alias: String,
) {
  addAliasedImport(MemberName(packageName, "`$name`"), alias)
}

/** The Kotlin hard keywords, which a package segment may be and a qualified reference may not. */
private val KOTLIN_HARD_KEYWORDS: Set<String> = setOf(
  "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in",
  "interface", "is", "null", "object", "package", "return", "super", "this", "throw",
  "true", "try", "typealias", "typeof", "val", "var", "when", "while",
)

/**
 * ADR-164: the Kotlin call for [plan], with its defaulted parameters dispatched.
 *
 * Kotlin evaluates a default only at a call site that omits the argument, and no source-level
 * route reaches the compiler's `$default` stub, so "forward only the set arguments" is one literal
 * call per subset: each defaulted parameter's lowered value is bound to a local (inside the `try`
 * the result body wraps this in, so a failing lowering still reaches `errorOut`), a presence mask
 * is computed from them, and `when (mask)` picks the call. Arguments stay positional until the
 * first defaulted parameter and are named from there on. A callable with no defaulted parameter is
 * the single positional call it always was.
 */
private fun dispatchedInvocation(plan: ForwardCallablePlan, receiver: ForwardAbiParameter?): String {
  // A bound extension receiver too: it is read in the call itself, after the defaulted
  // parameters' locals, so a throwing default lowering would otherwise run before it.
  val boundReceiver: ForwardPublicParameter? = plan.publicSignature.receiver
    ?.takeIf { receiver != null && it.type.unwrapNullable() is BridgeType.BoundInterface }
  // A COM pointer is only borrowed by its read, so the transferred reference is released once the
  // call is over, receiver included, success or not.
  val read: ForwardPublicParameter? = receiver?.let { slot ->
    plan.publicSignature.receiver ?: ForwardPublicParameter(slot.name, slot.transfer.type)
  }
  val received: List<Pair<String, BridgeType>> =
    (listOfNotNull(read) + plan.publicSignature.parameters).map { parameter ->
      parameter.ref to parameter.type
    }
  return kotlinReleasing(
    received,
    plan.readingBoundFirst(listOfNotNull(boundReceiver)) { lowering ->
      dispatchedInvocation(plan, receiver, lowering)
    },
  )
}

/**
 * ADR-245 decision 4: [call] with every bound input read first. A bound argument's read takes
 * ownership of its transfer GCHandle, and C# stops owning it once the call returns, so each is
 * read into a `let` around the call and a lowering that throws later (an enum ordinal out of
 * range, a value class's `init`) cannot leave a handle nobody frees. A COM read can throw too (an
 * interface query), and only its own kind is released in the call's `finally`, so the handles come
 * first ([readsLast]). [leading] are the bound inputs outside the declared parameters (an extension
 * receiver).
 */
private fun ForwardCallablePlan.readingBoundFirst(
  leading: List<ForwardPublicParameter> = emptyList(),
  call: ((ForwardPublicParameter) -> String) -> String,
): String {
  val bound: List<ForwardPublicParameter> = (leading + publicSignature.parameters)
    .filter { parameter -> parameter.type.unwrapNullable() is BridgeType.BoundInterface }
    .sortedBy { parameter -> parameter.type.readsLast() }
  if (bound.isEmpty()) return call { parameter -> loweredArgument(parameter) }
  // Minted off every name the body reads (ABI slots, dispatcher locals), so a user parameter
  // spelled `nugetBound0` keeps reaching its own slot.
  val taken: MutableSet<String> = dispatcherNames().toMutableSet()
  val locals: Map<ForwardPublicParameter, String> =
    bound.withIndex().associate { (index, parameter) ->
      parameter to freshName("nugetBound$index", taken).also { taken += it }
    }
  // Each `let` reads the raw underlying only; a value class over one (`CheckedFeed`) is wrapped at
  // the call, so its `init` runs after every handle is taken and cannot strand a later one.
  val inner: String = call { parameter ->
    locals[parameter]?.let { local -> parameter.view?.kotlinWrap(local) ?: local }
      ?: loweredArgument(parameter)
  }
  return bound.foldRight(inner) { parameter, body ->
    "(${underlyingArgument(parameter)}).let { ${locals.getValue(parameter)} -> $body }"
  }
}

/** Every name an export body's call can read: its ABI slots and the ADR-164 dispatcher locals. */
private fun ForwardCallablePlan.dispatcherNames(): Set<String> = buildSet {
  nativeExports.forEach { call -> call.parameters.forEach { parameter -> add(parameter.name) } }
  publicSignature.receiver?.let { parameter -> add(parameter.name) }
  publicSignature.parameters.forEach { parameter ->
    add(parameter.name)
    add(parameter.defaultLocal)
  }
  add(publicSignature.dispatchMask)
}

private fun dispatchedInvocation(
  plan: ForwardCallablePlan,
  receiver: ForwardAbiParameter?,
  loweredArgument: (ForwardPublicParameter) -> String,
): String {
  // ADR-238: a member extension's receiver is its first parameter, called on, never passed.
  val declared: List<ForwardPublicParameter> = plan.publicSignature.parameters
  val extension: String? =
    if (plan.invocation.memberExtension) loweredArgument(declared.first()) else null
  val parameters: List<ForwardPublicParameter> =
    if (extension != null) declared.drop(1) else declared
  val defaulted: List<ForwardPublicParameter> = parameters.filter { it.default != null }
  if (defaulted.isEmpty()) {
    return invocationExpression(
      plan, receiver, parameters.joinToString(", ") { parameter -> loweredArgument(parameter) },
      extension, loweredArgument,
    )
  }
  // The planner minted these apart from every ABI slot of this export, so neither can shadow a
  // user parameter spelled `default_limit` or `mask`.
  fun local(parameter: ForwardPublicParameter): String = parameter.defaultLocal
  val mask: String = plan.publicSignature.dispatchMask
  val arguments: List<ForwardDispatchArgument> = parameters.map { parameter ->
    ForwardDispatchArgument(
      label = parameter.kotlinName,
      defaulted = parameter.default != null,
      value = when {
        parameter.default == null -> loweredArgument(parameter)
        // An `Optional<T>` value is the declared nullable type itself: null is a real argument.
        parameter.isOptional -> local(parameter)
        parameter.default?.encoding == ForwardDefaultEncoding.PRESENCE -> loweredArgument(parameter)
        else -> "${local(parameter)}!!"
      },
    )
  }
  val arms: List<String> = forwardMaskArms(arguments) { call ->
    invocationExpression(plan, receiver, call, extension, loweredArgument)
  }
  return buildString {
    appendLine("run {")
    // ADR-164: a PRESENCE value's slots carry an inert filler when unset, so it gets no local: it
    // is lowered inside the arms that set it, the only place its lambda type can be inferred.
    defaulted.filter { parameter -> parameter.default?.encoding != ForwardDefaultEncoding.PRESENCE }
      .forEach { parameter -> appendLine("  val ${local(parameter)} = ${loweredArgument(parameter)}") }
    appendLine("  var $mask = 0")
    defaulted.forEachIndexed { bit, parameter ->
      val present: String =
        if (parameter.hasPresenceSlot) parameter.presenceSlot else "${local(parameter)} != null"
      appendLine("  if ($present) $mask = $mask or ${1 shl bit}")
    }
    appendLine("  when ($mask) {")
    arms.forEach { arm -> appendLine("    $arm") }
    appendLine("    else -> error(\"unreachable\")")
    appendLine("  }")
    append("}")
  }
}

/**
 * One argument of an ADR-164 dispatched call: its named-argument [label], whether it is
 * [defaulted] (and so present only in the arms whose mask bit sets it), and the Kotlin [value] it
 * is passed as when it is present.
 */
internal class ForwardDispatchArgument(
  val label: String,
  val defaulted: Boolean,
  val value: String,
)

/**
 * ADR-164's `when (mask)` arms, one literal call per subset of the defaulted [arguments] (bit `i`
 * is the `i`-th defaulted one). Arguments stay positional until the first defaulted parameter and
 * are named from there on: an omitted one shifts every later position, and so does an unroutable
 * trailing default a plan dropped, which this list cannot see. Shared by the plan route and the
 * legacy `suspend` / `Flow` routes, which differ only in the call [target] and where the mask
 * lives.
 */
internal fun forwardMaskArms(
  arguments: List<ForwardDispatchArgument>,
  target: (String) -> String,
): List<String> {
  val defaulted: List<ForwardDispatchArgument> = arguments.filter { it.defaulted }
  return (0 until (1 shl defaulted.size)).map { bits ->
    val set: Set<ForwardDispatchArgument> = defaulted
      .filterIndexed { bit, _ -> bits and (1 shl bit) != 0 }
      .toSet()
    var named = false
    val call: String = arguments.mapNotNull { argument ->
      if (argument.defaulted) named = true
      if (argument.defaulted && argument !in set) return@mapNotNull null
      if (named) "${argument.label.kotlinIdentifier()} = ${argument.value}" else argument.value
    }.joinToString(", ")
    "$bits -> ${target(call)}"
  }
}

/** A Kotlin parameter name as a named-argument label, backticked when it is a hard keyword. */
/**
 * A declared Kotlin name spelled so the generated file parses: backticked when it is a hard keyword
 * (`in`) or carries a character an identifier cannot (`tug hard`), and bare otherwise, so every
 * ordinary name is spelled exactly as before.
 */
internal fun String.kotlinIdentifier(): String =
  if (this in KOTLIN_HARD_KEYWORDS || !isPlainKotlinIdentifier()) "`$this`" else this

/** A name Kotlin accepts without backticks, keywords aside. */
internal fun String.isPlainKotlinIdentifier(): Boolean =
  isNotEmpty() && !first().isDigit() && all { char -> char.isLetterOrDigit() || char == '_' }

/** ADR-235: the call, unwrapped to the underlying when the result is a WIRE value class. */
private fun invocationExpression(
  plan: ForwardCallablePlan,
  receiver: ForwardAbiParameter?,
  arguments: String,
  // ADR-238: a member extension's lowered receiver.
  extension: String? = null,
  // Lowers the receiver: a hoisted bound receiver reads its `let` local.
  lowered: (ForwardPublicParameter) -> String,
): String {
  val call: String = declaredInvocationExpression(plan, receiver, arguments, extension, lowered)
  // A `Result` is unwrapped first; its payload's view is applied after (see the export builder).
  if (plan.invocation.unwrapsKotlinResult) return call
  return plan.publicSignature.resultView?.kotlinUnwrap(call) ?: call
}

private fun declaredInvocationExpression(
  plan: ForwardCallablePlan,
  receiver: ForwardAbiParameter?,
  arguments: String,
  extension: String?,
  lowered: (ForwardPublicParameter) -> String,
): String {
  // ADR-090: an overload's symbol carries the `_2` suffix so catalog keys stay unique; the Kotlin
  // call site must say the declared name. `member` is null for every unnumbered callable.
  val declaredName: String =
    (plan.invocation.member ?: plan.invocation.symbol.substringAfterLast('.')).kotlinIdentifier()
  // ADR-197: a member's own type parameters are named at the call, so a `T` only the return
  // mentions (`fun <T> make(): T?`) resolves; `_` lets Kotlin infer a multi-bound one.
  val typeArguments: List<String> =
    plan.publicSignature.typeParameters.map { parameter -> parameter.kotlinTypeArgument }
      // ADR-226: a star projection's synthesized parameter is C#-only.
      .filter { argument -> argument.isNotEmpty() }
  val functionName: String =
    if (typeArguments.isEmpty()) declaredName
    else declaredName + typeArguments.joinToString(", ", "<", ">")
  // ADR-238: a member extension is called on its receiver inside its owner's scope, and a member
  // extension property is read or written there rather than called.
  val scoped: String? = extension?.let { receiverRead ->
    val property: String? = plan.invocation.memberExtensionProperty?.kotlinIdentifier()
    val body: String = when {
      property == null -> "$receiverRead.$functionName($arguments)"
      plan.invocation.memberExtensionSetter -> "($receiverRead).$property = $arguments"
      else -> "($receiverRead).$property"
    }
    "run { $body }"
  }
  return when (plan.invocation.origin) {
    ForwardCallableOrigin.CLASS -> ownerCall(plan, scoped ?: "$functionName($arguments)")

    // ADR-006 amendment: an enum member is called exactly like an extension on the enum value,
    // which is also how Kotlin spells a member call, so per-entry `abstract fun` bodies dispatch.
    ForwardCallableOrigin.ENUM_MEMBER ->
      "${receiverExpression(plan, requireNotNull(receiver), lowered)}." +
        (scoped ?: "$functionName($arguments)")
    // Called through the alias `addForwardExtensionImport` imports it under: the declared name
    // resolves to an applicable member of the same name first (exact, defaulted, vararg, generic,
    // `invoke` property, supertype parameter), which would silently run the member instead.
    ForwardCallableOrigin.EXTENSION -> {
      val alias: String = requireNotNull(plan.invocation.extensionImportAlias) {
        "Forward extension plan ${plan.invocation.symbol} carries no import alias"
      }
      "${receiverExpression(plan, requireNotNull(receiver), lowered)}.$alias($arguments)"
    }
    // ADR-163: fully qualified, never imported by simple name. Two `rollCall()` in two packages
    // both become exported symbols now that the C name is package-qualified, and a bare call with
    // two simple-name imports beside it is an overload-resolution ambiguity in the generated file
    // (verified by spike: `CNameExports.kt:35:3: Overload resolution ambiguity between
    // candidates`).
    // The generated wrapper names are `export_$cname`, so they are already unique.
    // A DEFAULT-package declaration's qualified name carries no `.`, and `substringBeforeLast` on a
    // string without its separator returns the whole string: that spelled `rollCall.rollCall()`.
    ForwardCallableOrigin.TOP_LEVEL -> {
      val symbol: String = plan.invocation.symbol
      val packageName: String = if (symbol.contains('.')) symbol.substringBeforeLast('.') else ""
      "${kotlinPackageReference(packageName)}$functionName($arguments)"
    }
    ForwardCallableOrigin.OBJECT, ForwardCallableOrigin.COMPANION ->
      "${requireNotNull(plan.invocation.target)}.${scoped ?: "$functionName($arguments)"}"

    // ADR-147: a generic owner is constructed fully applied (`Crate<Any?>(item)`), so the handle
    // the caller gets back is the type `asStableRef<Crate<Any?>>()` reads.
    // ADR-141: an `inner class` constructor carries a receiver -- the outer instance -- so the call
    // is receiver-qualified and names the SIMPLE name (`outer...get().Guest(3)`), the only spelling
    // Kotlin accepts there. ADR-196: a generic inner class keeps its OWN erased arguments
    // (`Tagged<Any?>`), while the ones it captures come from the outer read back as applied
    // (`Tin<Any?>`), so only the last segment of the applied owner spelling is the call.
    ForwardCallableOrigin.CONSTRUCTOR -> {
      val owner: ForwardGenericOwner? = plan.invocation.ownerType
      val target: String =
        if (owner != null) constructorTypeName(plan, owner)
        else requireNotNull(plan.invocation.target)
      if (receiver == null) "$target($arguments)"
      else {
        val outer: String = receiverExpression(plan, receiver, lowered)
        "$outer.${target.innerConstructorName()}($arguments)"
      }
    }
    ForwardCallableOrigin.COPY -> ownerCall(plan, "copy($arguments)")

    // ADR-157, the branch finding 1 of the ADR's ledger said might not be needed: it is, and it is
    // one line. The box constructor's invocation is the identity on the lowered enum argument,
    // which `loweredArgument` already spells as `Patch.entries[value]`; the result branch above
    // then mints the handle through `NugetHandles.retain` like any other owned result.
    ForwardCallableOrigin.ENUM_ARM_BOX -> arguments

    // ADR-171: the same identity, for a value class's box/unbox pair. ADR-228: a phantom generic
    // one spells its `Nothing` arguments on the constructor.
    ForwardCallableOrigin.VALUE_CLASS_BOX -> plan.invocation.valueClassConstruction
      ?.let { construction ->
        arguments.replaceFirst("${requireNotNull(plan.invocation.target)}(", "$construction(")
      }
      ?: arguments

    // ADR-094 (write side): the same identity, on the enum's lowered ordinal.
    ForwardCallableOrigin.ENUM_BOX -> arguments

    ForwardCallableOrigin.VALUE_CLASS ->
      error("VALUE_CLASS plans use addForwardValueClassPlanExport, not invocationExpression")

    // ADR-225: the struct's own member. A secondary constructor returns the underlying of the
    // value it builds; a member re-wraps its receiver (running `init`) and calls on it.
    ForwardCallableOrigin.VALUE_CLASS_MEMBER -> {
      val construction: String = requireNotNull(plan.invocation.valueClassConstruction) {
        "Value-class member plan ${plan.invocation.symbol} carries no constructor spelling"
      }
      if (receiver == null) {
        val underlying: String = requireNotNull(plan.invocation.receiver) {
          "Value-class constructor plan ${plan.invocation.symbol} names no underlying property"
        }
        "$construction($arguments).${underlying.kotlinIdentifier()}"
      } else {
        val self: ForwardPublicParameter = requireNotNull(plan.publicSignature.receiver) {
          "Value-class member plan ${plan.invocation.symbol} has no public receiver"
        }
        // ADR-235: a WIRE receiver arrives as its innermost underlying; its own lowering re-wraps
        // the whole value class chain, so each `init` runs inside this export's error slot. A
        // bound underlying was read first into its `let` local ([lowered] names it), and a second
        // read would take the transferred handle twice.
        val rewrapped: String = if (self.view != null) {
          lowered(self)
        } else {
          val type: BridgeType.ValueClass = self.type as BridgeType.ValueClass
          "$construction(${valueClassUnderlyingLowering(self.ref, type.underlying)})"
        }
        if (plan.invocation.target?.endsWith("#property") == true) "$rewrapped.$declaredName"
        else "$rewrapped.${scoped ?: "$functionName($arguments)"}"
      }
    }
  }
}

private fun kotlinInputType(type: BridgeType, wireType: ForwardAbiWireType): TypeName = when (type) {
  is BridgeType.Primitive, BridgeType.Char, is BridgeType.Enum,
  BridgeType.Instant, BridgeType.Duration -> kotlinResultType(wireType)

  // ADR-106: a Uuid parameter arrives as its hex-dash text, parsed by `loweredArgument`.
  // ADR-201: a Throwable parameter arrives as the managed `"{FullName}: {Message}"` text.
  BridgeType.String, BridgeType.Uuid, is BridgeType.Throwable -> kotlinType("String")
  // ADR-147: the boxed handle `NugetMarshal.Wrap<T>` minted.
  // ADR-151: the handle `NugetMarshal.CreateBytes` minted.
  is BridgeType.ObjectHandle, is BridgeType.DataValue, is BridgeType.Interface,
  is BridgeType.Collection,
  BridgeType.ByteArray, is BridgeType.TypeParameter,
  // ADR-245 decision 10: the function handle minted over a WinRT delegate.
  is BridgeType.ReturnedLambda -> cOpaquePointer
  // ADR-088: the transfer GCHandle the C# wrapper allocated.
  is BridgeType.BoundInterface -> cOpaquePointer
  // ADR-210: every slot of a suspend lambda is an opaque address or key.
  is BridgeType.AsyncCallback -> cOpaquePointer
  is BridgeType.FlowSource -> cOpaquePointer
  // ADR-160: both of a callback's two slots are opaque addresses -- the ADR-102 thunk and the
  // GCHandle ctx it dispatches through. Non-null: C# always supplies a real thunk address, and a
  // nullable `CFunction` reinterpret would need a guard at every invocation.
  is BridgeType.Callback -> cOpaquePointer
  // ADR-077 sub-item 1: a value class crosses as its underlying wire value, so the export's
  // parameter is typed as the underlying (String today) and `loweredArgument` re-wraps it.
  // ADR-226: a nullable primitive underlying's value slot is the bare primitive.
  is BridgeType.ValueClass -> kotlinInputType(type.underlying.unwrapNullablePrimitive(), wireType)
  is BridgeType.Nullable -> when (val inner = type.type) {
    BridgeType.String, BridgeType.Uuid, is BridgeType.Throwable ->
      kotlinType("String").copy(nullable = true)
    is BridgeType.ObjectHandle, is BridgeType.DataValue, is BridgeType.Interface,
    is BridgeType.Collection,
    BridgeType.ByteArray, is BridgeType.TypeParameter,
    // ADR-238: the transfer GCHandle, or the null pointer for a null `IFeedable?`.
    is BridgeType.BoundInterface,
    is BridgeType.ReturnedLambda -> cOpaquePointer.copy(nullable = true)

    // ADR-077 sub-item 3: the underlying (String today) with the outer nullability re-applied.
    is BridgeType.ValueClass ->
      kotlinInputType(inner.underlying, wireType).copy(nullable = true)

    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.Instant,
    BridgeType.Duration,
    is BridgeType.Enum,
    is BridgeType.Nullable,
    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
      -> error("Forward Kotlin plan emitter has no input type for nullable $inner")
  }

  BridgeType.Unit,
  is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
    -> error("Forward Kotlin plan emitter has no input type for $type")
}

/**
 * One statement per OUT slot of [call], writing its zero (`false`, `0`, `null`) through the
 * pointer when the caller supplied one. Emitted ahead of the result body, so a slot the body never
 * writes on some path still reads as a defined value.
 */
private fun FunSpec.Builder.addOutSlotZeroing(call: ForwardNativeCall) {
  call.parameters
    .filter { parameter -> parameter.direction == ForwardAbiDirection.OUT }
    .forEach { parameter ->
      val name: String = parameter.name
      val type: BridgeType = parameter.transfer.type
      when {
        parameter.role == ForwardAbiRole.ERROR -> addStatement(
          "if ($name != null) $name.reinterpret<%T>().pointed.value = null",
          cOpaquePointerVar,
        )

        type is BridgeType.Primitive -> addStatement(
          "if ($name != null) $name.reinterpret<%T>().pointed.value = ${defaultResult(type)}",
          cVarType(type.kind),
        )

        else -> error("Forward Kotlin plan emitter has no zero for out slot $name of type $type")
      }
    }
}

private fun errorHandlingUnitBody(invocation: String, errorName: String): String = buildString {
  appendLine("try {")
  appendLine("  $invocation")
  appendLine("} catch (e: Throwable) {")
  appendLine("  if ($errorName != null) {")
  appendLine("    $errorName.reinterpret<%T>().pointed.value = %T.retain(")
  appendLine("      buildError(e, ::nugetMappedType)")
  appendLine("    )")
  appendLine("  }")
  append("}")
}

/**
 * The one result-body skeleton every helper below fills in: `return try { [block] } catch ...`,
 * where the `catch` writes the ADR-024 envelope into [errorName] and evaluates to [fallback]. A
 * value-class member keeps ADR-014's no-errorOut ABI, so with a null [errorName] the same block is
 * `return run { [block] }` and a throw propagates exactly as it always has on that route. The
 * `catch` carries two `%T` placeholders, so a caller passes [errorTypes] after its own.
 */
private fun guardedBody(block: List<String>, errorName: String?, fallback: String): String =
  buildString {
    appendLine(if (errorName == null) "return run {" else "return try {")
    block.forEach { line -> appendLine("  $line") }
    if (errorName != null) {
      appendLine("} catch (e: Throwable) {")
      appendLine("  if ($errorName != null) {")
      appendLine("    $errorName.reinterpret<%T>().pointed.value = %T.retain(")
      appendLine("      buildError(e, ::nugetMappedType)")
      appendLine("    )")
      appendLine("  }")
      appendLine("  $fallback")
    }
    append("}")
  }

/** The `%T` arguments [guardedBody]'s `catch` consumes: none without an error slot. */
private fun errorTypes(errorName: String?): Array<Any> =
  if (errorName == null) emptyArray() else arrayOf(cOpaquePointerVar, nugetHandles)

private fun errorHandlingValueBody(
  invocation: String,
  errorName: String?,
  default: String,
): String = guardedBody(listOf(invocation), errorName, default)

private fun handleResultBody(invocation: String, errorName: String?): String =
  guardedBody(listOf("%T.retain($invocation)"), errorName, "null")

private fun nullableHandleResultBody(invocation: String, errorName: String?): String =
  guardedBody(
    listOf("val result = $invocation", "if (result == null) null else %T.retain(result)"),
    errorName,
    "null",
  )

/** [valueExpression] is what gets written into [valueOutName] once `result` is known non-null; it
 *  is `result` itself for a bare primitive and, per ADR-079, the unboxed underlying
 *  (`result.milligrams`, `result.mood.ordinal`) for a value-class result. */
private fun nullablePrimitiveResultBody(
  invocation: String,
  valueOutName: String,
  errorName: String?,
  valueExpression: String = "result",
): String = guardedBody(
  listOf(
    "val result = $invocation",
    "if (result != null && $valueOutName != null) {",
    "  $valueOutName.reinterpret<%T>().pointed.value = $valueExpression",
    "}",
    "result != null",
  ),
  errorName,
  "false",
)

/** ADR-076: same shape as [nullablePrimitiveResultBody], except the Kotlin `Instant` result is
 *  converted to ticks (via the generated `toDotNetTicks()` helper) before it is written into
 *  [valueOutName] -- the wire payload is a plain `Long`, not the semantic `Instant` itself. */
private fun nullableInstantResultBody(
  invocation: String,
  valueOutName: String,
  errorName: String?,
): String = nullablePrimitiveResultBody(
  invocation, valueOutName, errorName, valueExpression = "result.toDotNetTicks()",
)

private fun defaultResult(type: BridgeType): String = when (type) {
  BridgeType.Char -> "'\\u0000'"
  is BridgeType.Primitive -> when (type.kind) {
    PrimitiveKind.BOOLEAN -> "false"
    PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> "0"
    PrimitiveKind.UBYTE -> "0.toUByte()"
    PrimitiveKind.USHORT -> "0.toUShort()"
    PrimitiveKind.UINT -> "0u"
    PrimitiveKind.ULONG -> "0uL"
    PrimitiveKind.FLOAT -> "0.0f"
    PrimitiveKind.DOUBLE -> "0.0"
  }

  BridgeType.Unit,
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
  is BridgeType.AsyncCallback,
  is BridgeType.FlowSource,
  is BridgeType.ReturnedLambda,
  is BridgeType.SpecializedProtocol,
  is BridgeType.RawKSType,
  is BridgeType.Unsupported,
  is BridgeType.RawCollection,
  is BridgeType.TypeParameter,
    -> error("Forward Kotlin plan emitter has no direct-value default for $type")
}

/**
 * A reference to this parameter's export slot in the body. KotlinPoet backticks the declaration
 * (`` `in`: Int ``) itself, so a keyword-named slot must be referenced backticked too.
 */
private val ForwardPublicParameter.ref: String
  get() = name.kotlinIdentifier()

/** The lowering expression that turns one native ABI value back into the Kotlin argument. */
private fun loweredArgument(parameter: ForwardPublicParameter): String {
  val underlying: String = underlyingArgument(parameter)
  // ADR-235: a WIRE value class is re-wrapped here, so its `init` runs on every crossing.
  return parameter.view?.kotlinWrap(underlying) ?: underlying
}

private fun underlyingArgument(parameter: ForwardPublicParameter): String =
  when (val type: BridgeType = parameter.type) {
    is BridgeType.Primitive, BridgeType.Char, BridgeType.String -> parameter.ref
    // ADR-106: parse the canonical text back into a Uuid. Spelled fully qualified so the generated
    // file needs no `import kotlin.uuid.Uuid`.
    BridgeType.Uuid -> "kotlin.uuid.Uuid.parse(${parameter.ref})"
    // ADR-201: the managed exception, as the ADR-161 runtime type a C# callback throw becomes.
    is BridgeType.Throwable -> managedExceptionLowering(parameter.ref, nullable = false)
    is BridgeType.Enum -> "${type.qualifiedName}.entries[${parameter.ref}]"
    // ADR-076: the wire value is a raw INT64 of ticks; convert it back to an Instant.
    BridgeType.Instant -> "instantFromDotNetTicks(${parameter.ref})"
    // ADR-103: the same, into a Duration.
    BridgeType.Duration -> "durationFromDotNetTicks(${parameter.ref})"
    is BridgeType.ObjectHandle -> type.handleRead(parameter.ref, nullable = false)
    is BridgeType.DataValue -> type.handle.handleRead(parameter.ref, nullable = false)

    is BridgeType.Interface -> type.handleRead(parameter.ref, nullable = false)

    // ADR-147: the box holds whatever `T` was instantiated to, read back as the declared bound
    // (`Any` when the parameter is unconstrained), which is the type the member's `T` accepts
    // under the erased receiver spelling. ADR-015 amendment: through checked casts.
    is BridgeType.TypeParameter ->
      forwardBoundedRead(parameter.ref, type.bounds(), nullable = false, type.typeVariable())

    // ADR-088: the reverse pipeline's own resolver. It frees the incoming transfer handle and
    // returns the ORIGINAL Kotlin object on a token-probe hit; otherwise it wraps the handle in
    // the ADR-070 `{Iface}Handle`, whose cleaner owns it from here on.
    is BridgeType.BoundInterface -> type.valueExpression(parameter.ref)

    is BridgeType.Collection -> loweredCollectionExpression(parameter.ref, type)

    // ADR-160: the Kotlin argument is a real Kotlin lambda that calls back out through the thunk
    // address, so the whole lowering is one expression and the member is invoked exactly as the
    // author wrote it. The reinterpret lives inside the lambda deliberately: it is a cast, it costs
    // nothing per invocation, and it keeps the expression self-contained (a second callback
    // parameter on the same member cannot collide with this one's locals).
    // ADR-210: a real Kotlin `suspend` lambda over `awaitForKotlin`, capturing the holder whose
    // cleaner releases the C# key, so the member may invoke it now or store it.
    // A `Flow<T>` parameter is a cold Kotlin `Flow` over `flowForKotlin`, with the same holder.
    is BridgeType.AsyncCallback, is BridgeType.FlowSource -> asyncParameterExpression(
      parameter.ref, type, requireNotNull(parameter.asyncSlots), holderBuilt = true,
    )

    is BridgeType.Callback -> loweredCallbackExpression(
      parameter.ref, type, parameter.callbackPtrSlot, parameter.callbackUserDataSlot,
    )

    // ADR-151: the handle holds the Kotlin ByteArray `nuget_bytes_create` built from the caller's
    // buffer, so the lowering is the plain handle read an object parameter uses.
    BridgeType.ByteArray -> "${parameter.ref}.asStableRef<kotlin.ByteArray>().get()"

    // ADR-245 decision 10: the function C# minted over a WinRT delegate, behind the delegate's
    // SAM constructor. The only `ReturnedLambda` the planner admits at a parameter.
    is BridgeType.ReturnedLambda -> type.kotlinDelegateOf(kotlinFunctionRead(parameter.ref))

    // ADR-077: re-wrap the underlying wire value (re-running the value class's own `init`), with
    // the underlying's own lowering composed inside the constructor call (sub-item 4).
    // ADR-226: a nullable primitive underlying arrives as the has-value pair.
    is BridgeType.ValueClass -> if (type.underlying.isNullablePrimitive()) {
      "${type.qualifiedName}(if (${parameter.hasValueSlot}) ${parameter.ref} else null)"
    } else {
      "${type.qualifiedName}(${valueClassUnderlyingLowering(parameter.ref, type.underlying)})"
    }

    is BridgeType.Nullable -> when (val inner: BridgeType = type.type) {
      BridgeType.String -> parameter.ref
      // ADR-106: a null incoming pointer stays null; only a real string is parsed.
      BridgeType.Uuid -> "${parameter.ref}?.let(kotlin.uuid.Uuid::parse)"
      // ADR-201: a C# null arrives as the null string pointer and stays null.
      is BridgeType.Throwable -> managedExceptionLowering(parameter.ref, nullable = true)
      is BridgeType.ObjectHandle -> inner.handleRead(parameter.ref, nullable = true)
      is BridgeType.DataValue -> inner.handle.handleRead(parameter.ref, nullable = true)

      is BridgeType.Interface -> inner.handleRead(parameter.ref, nullable = true)

      // ADR-083/147: a null `T?` arrives as the null pointer and stays Kotlin null.
      is BridgeType.TypeParameter ->
        forwardBoundedRead(parameter.ref, inner.bounds(), nullable = true, inner.typeVariable())

      // ADR-098 amendment (boundary nullability part C): `Char?` arrives as the same adjacent pair
      // and needs no conversion -- the by-value slot already IS a Kotlin `Char`.
      is BridgeType.Primitive, BridgeType.Char ->
        "if (${parameter.hasValueSlot}) ${parameter.ref} else null"

      // ADR-080: same HasValue guard, with the ordinal lookup the non-null enum branch uses.
      is BridgeType.Enum ->
        "if (${parameter.hasValueSlot}) ${inner.qualifiedName}.entries[${parameter.ref}] else null"

      // ADR-076: same HasValue-guard shape as the nullable Primitive case above, plus the same
      // TICKS_TO_INSTANT conversion the non-nullable Instant branch above uses.
      BridgeType.Instant ->
        "if (${parameter.hasValueSlot}) instantFromDotNetTicks(${parameter.ref}) else null"

      // ADR-103: the same, into a Duration.
      BridgeType.Duration ->
        "if (${parameter.hasValueSlot}) durationFromDotNetTicks(${parameter.ref}) else null"

      // ADR-075: a nullable collection *parameter* (e.g. a data class's `notes: List<String>?`
      // constructor parameter, mirroring `Visit.notes` as a property) is now planned when its
      // component is eligible (`ForwardCallablePlanner.inputSkipReason()`'s Nullable branch),
      // sharing the same `?.`-guarded lowering the property setter emitter uses.
      is BridgeType.Collection ->
        loweredCollectionExpression(parameter.ref, inner, nullable = true)

      // ADR-151: `IntPtr.Zero` arrives as a Kotlin null pointer and stays null.
      BridgeType.ByteArray -> "${parameter.ref}?.asStableRef<kotlin.ByteArray>()?.get()"

      // ADR-245 decision 10: a C# null delegate arrives as the null pointer.
      is BridgeType.ReturnedLambda -> {
        val delegate: String = inner.kotlinDelegateOf(kotlinFunctionRead("nugetHandle"))
        "${parameter.ref}?.let { nugetHandle -> $delegate }"
      }

      // ADR-077 sub-items 3/4: `?.let` re-wraps only a non-null wire value, so a C# null arrives
      // as a genuine Kotlin null rather than a value class wrapping a default.
      // ADR-079: a Primitive/Enum underlying arrives as the adjacent HasValue pair instead, so the
      // guard is the `${name}HasValue` flag (the value slot's dead default is never re-wrapped).
      is BridgeType.ValueClass ->
        if (inner.underlying.isHasValueUnderlying()) {
          val lowered: String = valueClassUnderlyingLowering(parameter.ref, inner.underlying)
          "if (${parameter.hasValueSlot}) ${inner.qualifiedName}($lowered) else null"
        } else {
          val lowered: String = valueClassUnderlyingLowering("it", inner.underlying)
          "${parameter.ref}?.let { ${inner.qualifiedName}($lowered) }"
        }

      // ADR-238: a C# null arrives as the null pointer; a value resolves like the non-null arm.
      is BridgeType.BoundInterface -> "${parameter.ref}?.let { ${inner.valueExpression("it")} }"

      BridgeType.Unit,
      is BridgeType.Nullable,
      is BridgeType.Callback,
      is BridgeType.AsyncCallback,
      is BridgeType.FlowSource,
      is BridgeType.SpecializedProtocol,
      is BridgeType.RawKSType,
      is BridgeType.Unsupported,
      is BridgeType.RawCollection,
        -> error("Forward Kotlin plan emitter has no argument lowering for nullable $inner")
    }

    BridgeType.Unit,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
      -> error("Forward Kotlin plan emitter has no argument lowering for $type")
  }

/**
 * ADR-160: the Kotlin lambda that forwards an invocation out to the C# delegate, through the
 * ADR-102 thunk address in `${name}Ptr` and the GCHandle ctx echoed in `${name}UserData`.
 *
 * Ownership is ADR-036's, unchanged by the route migration: a `String` or object PAYLOAD is
 * retained on the way out and never released here, because the C# side is what frees it
 * (`NugetMarshal.FromHandle<string>` disposes as it reads; an exported object's wrapper takes the
 * raw handle and its `Dispose()` is the free). A `String` RESULT is the other way round: C# mints
 * the box with `WrapString` and no C# owner ever frees it, so this side releases it after reading.
 * A by-value scalar (and an enum ordinal) mints nothing in either direction.
 */
internal fun loweredCallbackExpression(
  name: String,
  type: BridgeType.Callback,
  // The planner-minted slot names (`ForwardPublicParameter.callbackPtrSlot` / `...UserDataSlot`).
  ptrSlot: String,
  userDataSlot: String,
): String {
  fun wireKotlinType(component: BridgeType): String {
    // ADR-239: a boxed payload ([isBoxedCallbackPayload]) rides the `Object` wire, null for null.
    if (component.isBoxedCallbackPayload() || component is BridgeType.BoundInterface) {
      return "COpaquePointer?"
    }

    return when (component) {
      is BridgeType.Primitive ->
        if (component.kind == PrimitiveKind.BOOLEAN) "Byte" else component.kind.simpleKotlinName()

      is BridgeType.Enum -> "Int"
      BridgeType.String, is BridgeType.ObjectHandle, is BridgeType.DataValue,
      is BridgeType.Interface,
      is BridgeType.Throwable -> "COpaquePointer?"
      // ADR-215: a `T` or `T?` rides the boxed `Object` wire, null for a null `T`.
      is BridgeType.TypeParameter -> "COpaquePointer?"
      // ADR-239: every boxed nullable returned above; what is left is the `Throwable?` envelope.
      is BridgeType.Nullable -> "COpaquePointer?"
      BridgeType.Unit,
      BridgeType.Char,
      BridgeType.Instant,
      BridgeType.Duration,
      BridgeType.Uuid,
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
        -> error("Forward Kotlin plan emitter has no callback wire type for $component")
    }
  }

  val parameterNames: List<String> = type.parameters.indices.map { index -> "${name}Arg$index" }
  // ADR-161: payloads, the echoed ctx, then the trailing error slot every user-code thunk carries.
  val signature: String = (
      type.parameters.map(::wireKotlinType) + "COpaquePointer" + "COpaquePointer?"
      ).joinToString(", ")
  // ADR-239: every boxed result is the owned `Object` box, whatever its payload wire would be.
  val resultWire: String = when {
    type.result == BridgeType.Unit -> "Unit"
    type.result.isBoxedCallbackResult() -> "COpaquePointer?"
    else -> wireKotlinType(type.result)
  }
  // ADR-245 decision 4: each runtime-class payload is an owned (`AddRef`'d) pointer, and taking
  // one can throw (a closed object). Beside another payload, every pointer is taken first into a
  // local, and a failure releases the ones already taken before `invoke` would have handed them
  // over.
  val owned: Map<Int, String> = ownedComPayloads(type.parameters, name)
  val arguments: String = (
      type.parameters.mapIndexed { index, component ->
        val argument: String = parameterNames[index]
        owned[index]?.let { local -> return@mapIndexed local }
        // ADR-239: a bound C# interface goes out as the reverse pipeline's fresh GCHandle.
        if (component is BridgeType.BoundInterface) {
          return@mapIndexed component.handleOutExpression(argument)
        }

        when (component) {
          is BridgeType.Primitive ->
            if (component.kind == PrimitiveKind.BOOLEAN) {
              "if ($argument) 1.toByte() else 0.toByte()"
            } else {
              argument
            }

          is BridgeType.Enum -> "$argument.ordinal"
          // `as Any` so `NugetHandles.retain` takes the String through its object overload, the
          // legacy route's spelling.
          BridgeType.String -> "NugetHandles.retain($argument as Any)"
          // ADR-201 amendment: the ADR-107 envelope; C# reads it with `BuildException`.
          is BridgeType.Throwable -> "NugetHandles.retain(buildError($argument, ::nugetMappedType))"
          // ADR-215: a null `T` mints nothing; C#'s `FromHandle<T>` reads `IntPtr.Zero` as
          // null.
          // ADR-239: a `Throwable?` payload is its ADR-107 envelope; no handle for `null`.
          is BridgeType.Nullable -> if (component.type is BridgeType.Throwable) {
            "$argument?.let { NugetHandles.retain(buildError(it, ::nugetMappedType)) }"
          } else {
            "$argument?.let { NugetHandles.retain(it) }"
          }
          BridgeType.Unit,
          BridgeType.Char,
          BridgeType.Instant,
          BridgeType.Duration,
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
            -> "NugetHandles.retain($argument)"
        }
      } + userDataSlot + "nugetErr"
      ).joinToString(", ")

  val header: String =
    if (parameterNames.isEmpty()) "{" else "{ ${parameterNames.joinToString(", ")} ->"
  return buildString {
    appendLine(header)
    appendLine(
      "  val ${name}Fn = $ptrSlot.reinterpret<CFunction<($signature) -> $resultWire>>()"
    )
    ownedComPayloadTakes(type.parameters, owned, parameterNames, "COpaquePointer")
      .forEach { line -> appendLine("  $line") }
    // ADR-161: the ADR-160 plan route's per-call callback goes through the same error channel as
    // the three legacy routes. The `!!` stays outside `nugetCallbackCall` so the managed exception
    // is read and thrown before a null result can become an NPE (ADR-104's check-before-deref
    // rule).
    val invocation: String = "nugetCallbackCall { nugetErr -> ${name}Fn.invoke($arguments) }"
    // ADR-239: a bound C# interface result is the GCHandle C# minted, taken by `nuget{Iface}Value`.
    if (type.result is BridgeType.BoundInterface) {
      appendLine("  ${type.result.kotlinTakeExpression("$invocation!!")}")
      append("}")
      return toString()
    }
    when (val result: BridgeType = type.result) {
      BridgeType.Unit -> appendLine("  $invocation")
      BridgeType.String -> {
        appendLine("  val ${name}Box = $invocation!!")
        appendLine("  val ${name}Value = ${name}Box.asStableRef<String>().get()")
        appendLine("  NugetHandles.release(${name}Box)")
        appendLine("  ${name}Value")
      }

      // ADR-201 amendment: the managed-exception text C# boxed, as a `NugetManagedException`.
      is BridgeType.Throwable -> {
        appendLine("  val ${name}Box = $invocation!!")
        appendLine("  val ${name}Value = ${name}Box.asStableRef<String>().get()")
        appendLine("  NugetHandles.release(${name}Box)")
        appendLine("  ${managedExceptionLowering("${name}Value", nullable = false)}")
      }

      is BridgeType.Primitive -> if (result.kind == PrimitiveKind.BOOLEAN) {
        appendLine("  $invocation != 0.toByte()")
      } else {
        appendLine("  $invocation")
      }

      // ADR-215 lane A: C# always hands back an owned box (`WrapOwned<T>`), so this side reads it,
      // releases it and casts the value to the bound chain.
      is BridgeType.Nullable if result.type !is BridgeType.TypeParameter ->
        appendLine("  ${boxedCallbackResultRead("${name}Box", invocation)}")

      is BridgeType.TypeParameter, is BridgeType.Nullable -> {
        val nullable: Boolean = result is BridgeType.Nullable
        val parameter: BridgeType.TypeParameter = result.unwrapNullable() as BridgeType.TypeParameter
        val box: String = if (nullable) invocation else "$invocation!!"
        val read: String = forwardBoundedRead(
          "${name}Box", parameter.bounds(), nullable, parameter.typeVariable(),
        )
        appendLine("  val ${name}Box = $box")
        appendLine("  val ${name}Value = $read")
        if (nullable) {
          appendLine("  if (${name}Box != null) NugetHandles.release(${name}Box)")
        } else {
          appendLine("  NugetHandles.release(${name}Box)")
        }
        appendLine("  ${name}Value")
      }

      // ADR-231: an exported class comes back as the same owned box, read at its class.
      is BridgeType.ObjectHandle -> {
        val read: String = result.kotlinReadType ?: result.qualifiedName
        appendLine("  val ${name}Box = $invocation!!")
        appendLine("  val ${name}Value = ${name}Box.asStableRef<Any>().get() as $read")
        appendLine("  NugetHandles.release(${name}Box)")
        appendLine("  ${name}Value")
      }
      is BridgeType.DataValue -> {
        val read: String = result.handle.kotlinReadType ?: result.handle.qualifiedName
        appendLine("  val ${name}Box = $invocation!!")
        appendLine("  val ${name}Value = ${name}Box.asStableRef<Any>().get() as $read")
        appendLine("  NugetHandles.release(${name}Box)")
        appendLine("  ${name}Value")
      }

      // ADR-239: every other erased result is the same owned box, cast to the lambda's declared
      // result by inference (the lowered lambda is always passed where its type is declared).
      BridgeType.Char,
      BridgeType.Instant,
      BridgeType.Duration,
      BridgeType.Uuid,
      is BridgeType.Enum,
      is BridgeType.Interface,
      is BridgeType.ValueClass,
      is BridgeType.Collection,
      BridgeType.ByteArray,
        -> appendLine("  ${boxedCallbackResultRead("${name}Box", invocation)}")

      is BridgeType.BoundInterface,
      is BridgeType.Callback,
      is BridgeType.AsyncCallback,
      is BridgeType.FlowSource,
      is BridgeType.ReturnedLambda,
      is BridgeType.SpecializedProtocol,
      is BridgeType.RawKSType,
      is BridgeType.Unsupported,
      is BridgeType.RawCollection,
        -> error("Forward Kotlin plan emitter has no callback result lowering for $result")
    }
    append("}")
  }
}

/**
 * ADR-245 decision 4: the local each runtime-class payload of [parameters] is taken into, named
 * from [name], by position. Each is an owned (`AddRef`'d) pointer, and taking one can throw (a
 * closed object). Empty for a single payload, whose throw strands nothing.
 */
internal fun ownedComPayloads(parameters: List<BridgeType>, name: String): Map<Int, String> =
  parameters.withIndex()
    .filter { (_, component) -> (component as? BridgeType.BoundInterface)?.wire is BoundWire.Com }
    .associate { (index, _) -> index to "${name}Owned$index" }
    .takeIf { it.isNotEmpty() && parameters.size > 1 }
    .orEmpty()

/**
 * The statements taking every [owned] payload (named [names] by position) into its local, typed
 * [pointer], ahead of the call that hands them over: a failure releases the ones already taken.
 * Every other payload is minted in the call's own arguments, after these, so none of them can be
 * stranded by a failing take either. Shared by the plain callback and the `suspend` lambda's
 * Begin (#631 review 3).
 */
internal fun ownedComPayloadTakes(
  parameters: List<BridgeType>,
  owned: Map<Int, String>,
  names: List<String>,
  pointer: String,
): List<String> {
  if (owned.isEmpty()) return emptyList()
  fun bound(index: Int): BridgeType.BoundInterface = parameters[index] as BridgeType.BoundInterface
  return buildList {
    owned.values.forEach { local -> add("var $local: $pointer? = null") }
    add("try {")
    owned.forEach { (index, local) ->
      add("  $local = ${bound(index).handleOutExpression(names[index])}")
    }
    add("} catch (nugetFailure: Throwable) {")
    owned.forEach { (index, local) ->
      add("  ${requireNotNull(bound(index).kotlinReleaseReceived(local, nullable = true))}")
    }
    add("  throw nugetFailure")
    add("}")
  }
}

/**
 * ADR-077 sub-item 4: the wire-to-underlying step composed inside a value-class re-wrap. Shared by
 * [loweredArgument] and [ForwardPropertyKotlinEmitter]'s setter lowering: the wire carries the
 * *underlying's* representation (int ordinal, StableRef pointer), never the value class itself.
 */
internal fun valueClassUnderlyingLowering(name: String, underlying: BridgeType): String =
  when (underlying) {
    is BridgeType.Enum -> "${underlying.qualifiedName}.entries[$name]"
    is BridgeType.ObjectHandle ->
      "$name.asStableRef<${underlying.kotlinReadType ?: underlying.qualifiedName}>().get()"
    is BridgeType.DataValue -> {
      val handle: BridgeType.ObjectHandle = underlying.handle
      "$name.asStableRef<${handle.kotlinReadType ?: handle.qualifiedName}>().get()"
    }
    // ADR-220: a member's own `T` inside a generic value class, read like a bare `T`.
    is BridgeType.TypeParameter ->
      forwardBoundedRead(name, underlying.bounds(), nullable = false, underlying.typeVariable())
    is BridgeType.Nullable -> {
      val inner: BridgeType.TypeParameter? = underlying.type as? BridgeType.TypeParameter
      if (inner == null) name
      else forwardBoundedRead(name, inner.bounds(), nullable = true, inner.typeVariable())
    }
    BridgeType.Unit,
    is BridgeType.Primitive,
    BridgeType.Char,
    BridgeType.String,
    BridgeType.Instant,
    BridgeType.Duration,
    is BridgeType.Throwable,
    BridgeType.Uuid,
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
      -> name
  }

/**
 * The six-kind collection lowering, shared by [loweredArgument] (a callable parameter) and
 * [ForwardPropertyKotlinEmitter]'s `valueExpression()` (a property setter's value, ADR-075) — the
 * two emitters already diverge in shape elsewhere, so this one shared expression builder is kept
 * rather than risking the two collection lowerings drifting apart. [nullable] renders every step
 * of the chain with `?.` instead of `.`, matching the nullable-`ObjectHandle`/`Interface`
 * lowerings one case above: a null `COpaquePointer` never reaches `asStableRef` because `?.`
 * short-circuits.
 */
internal fun loweredCollectionExpression(
  name: String,
  type: BridgeType.Collection,
  nullable: Boolean = false,
): String {
  val dot: String = if (nullable) "?." else "."
  // ADR-099: split into "dereference the handle" and "convert the container", because a nested
  // component needs only the second half (its box already holds the container object).
  return "$name${dot}asStableRef<${type.wireContainerType()}>()${dot}get()" +
      type.loweringSuffix(dot, depth = 0)
}

/** ADR-099: the container type a collection's own handle dereferences to, and the cast target a
 *  nested component uses. [star] picks the star projection the component cast needs. */
internal fun BridgeType.Collection.wireContainerType(star: Boolean = false): String = when (kind) {
  CollectionKind.LIST, CollectionKind.MUTABLE_LIST ->
    if (star) "MutableList<*>" else "MutableList<Any?>"

  CollectionKind.MAP, CollectionKind.MUTABLE_MAP ->
    if (star) "MutableMap<*, *>" else "MutableMap<Any?, Any?>"

  CollectionKind.SET, CollectionKind.MUTABLE_SET ->
    if (star) "MutableSet<*>" else "MutableSet<Any?>"
}

/**
 * The conversion half of [loweredCollectionExpression]: the container's elements cast (and, when a
 * component projects, re-wrapped) into the declared Kotlin type. Shared by the top level and by
 * [componentLowering]'s nested arm, so every depth converts identically. Lambda parameters are
 * named by [depth] because a nested implicit `it` shadows the enclosing lambda's.
 */
private fun BridgeType.Collection.loweringSuffix(dot: String, depth: Int): String {
  val inner: Int = depth + 1
  val element: String = elementParameter(inner)
  return when (kind) {
    CollectionKind.LIST ->
      "${dot}map { ${lambdaHeader(inner)}" +
          "${componentLowering(element, requireNotNull(this.element), inner)} }"

    CollectionKind.MUTABLE_LIST ->
      "${dot}mapTo(mutableListOf()) { ${lambdaHeader(inner)}" +
          "${componentLowering(element, requireNotNull(this.element), inner)} }"

    // ADR-073: copy-in, mirroring the List/MutableList pair above. Neither map kind writes
    // back -- see the ADR's "no write-back" decision.
    CollectionKind.MAP ->
      "${dot}entries${dot}associate { (${keyParameter(inner)}, ${valueParameter(inner)}) -> " +
          "(${componentLowering(keyParameter(inner), requireNotNull(key), inner)}) " +
          "to (${componentLowering(valueParameter(inner), requireNotNull(value), inner)}) }"

    CollectionKind.MUTABLE_MAP ->
      "${dot}entries${dot}associateTo(mutableMapOf()) { " +
          "(${keyParameter(inner)}, ${valueParameter(inner)}) -> " +
          "(${componentLowering(keyParameter(inner), requireNotNull(key), inner)}) " +
          "to (${componentLowering(valueParameter(inner), requireNotNull(value), inner)}) }"

    // ADR-073: SET and MUTABLE_SET deliberately share one lowering -- mapTo(mutableSetOf())
    // yields a MutableSet<T>, which satisfies a Set<T> parameter too, so there is no reason to
    // split them the way the list pair is split.
    CollectionKind.SET, CollectionKind.MUTABLE_SET ->
      "${dot}mapTo(mutableSetOf()) { ${lambdaHeader(inner)}" +
          "${componentLowering(element, requireNotNull(this.element), inner)} }"
  }
}

/** The element lambda's parameter at nesting level [depth]: the shipped implicit `it` at level 1,
 *  an explicit `e2`/`e3` deeper, where an implicit `it` would shadow the enclosing lambda's. */
private fun elementParameter(depth: Int): String = if (depth <= 1) "it" else "e$depth"

/** The `e2 ->` header a nested element lambda needs; empty at level 1, which keeps `it`. */
private fun lambdaHeader(depth: Int): String =
  if (depth <= 1) "" else "${elementParameter(depth)} -> "

private fun keyParameter(depth: Int): String = if (depth <= 1) "k" else "k$depth"

private fun valueParameter(depth: Int): String = if (depth <= 1) "v" else "v$depth"

private fun letParameter(depth: Int): String = if (depth <= 1) "v" else "v$depth"

/**
 * ADR-201: the Kotlin value of a `Throwable` input (parameter or setter), from the
 * `"{FullName}: {Message}"` text the C# wrapper sends. Split at the FIRST `": "`: a CLR full name
 * never contains one, while the message may. The result is the ADR-161 `NugetManagedException`, a
 * `RuntimeException` whose own message is that same text, so `e.message` round-trips verbatim.
 */
internal fun managedExceptionLowering(ref: String, nullable: Boolean): String {
  val build: (String) -> String = { text ->
    "$NUGET_MANAGED_EXCEPTION_TYPE($text.substringBefore(\": \"), $text.substringAfter(\": \"))"
  }
  return if (nullable) "$ref?.let { ${build("it")} }" else build(ref)
}

/**
 * ADR-222: the `asStableRef` read of an interface handle at [ref]. A generic interface reads at its
 * applied (or erased) spelling, and through `Any` inside a trampoline, as [ObjectHandle] does.
 */
private fun BridgeType.Interface.handleRead(ref: String, nullable: Boolean): String {
  if (!readsAsTypeVariable) {
    val read: String = kotlinReadType ?: qualifiedName
    return if (nullable) "$ref?.asStableRef<$read>()?.get()" else "$ref.asStableRef<$read>().get()"
  }
  val cast: String = requireNotNull(kotlinTypeVariableReadType)
  return if (nullable) "($ref?.asStableRef<Any>()?.get() as $cast?)"
  else "($ref.asStableRef<Any>().get() as $cast)"
}

/**
 * ADR-239: the read of an owned callback-result box C# minted with `WrapOwned<T>`: the boxed value
 * cast to the declared result (by inference from where the lambda is passed), then the box
 * released whatever the cast does. A null box is a null result.
 */
internal fun boxedCallbackResultRead(box: String, invocation: String): String =
  "$invocation.let { $box -> try { nugetUncheckedCast($box?.asStableRef<Any>()?.get()) } " +
    "finally { if ($box != null) NugetHandles.release($box) } }"

/** ADR-226: the has-value `valueOut` slot this call writes, if it has one. */
private fun ForwardNativeCall.valueOutName(): String? =
  parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT }?.name

/** ADR-226: `Int?` read as `Int` for the value slot of a has-value pair. */
private fun BridgeType.unwrapNullablePrimitive(): BridgeType =
  if (isNullablePrimitive()) (this as BridgeType.Nullable).type else this

/** ADR-235: the boxed wire an `Instant`, `Duration` or `Uuid` collection element crosses as. */
private fun narrowComponentWire(type: BridgeType): String =
  if (type == BridgeType.Uuid) "kotlin.String" else "kotlin.Long"

/** ADR-235: [wire] (ticks or text) back into the `Instant`, `Duration` or `Uuid` element. */
private fun narrowComponentLowering(type: BridgeType, wire: String): String {
  if (type == BridgeType.Instant) return "instantFromDotNetTicks($wire)"
  if (type == BridgeType.Duration) return "durationFromDotNetTicks($wire)"
  require(type == BridgeType.Uuid) { "ADR-235: $type is not a narrow collection component" }
  return "kotlin.uuid.Uuid.parse($wire)"
}

/**
 * ADR-240: the ordinary route's lowering of one [planned] wire slot [name] (and its has-value slot,
 * when it fans out), for a legacy `suspend` or `Flow` parameter. The value-class re-wrap is the
 * caller's, inside the launch.
 *
 * ADR-245 slice 5: a bound argument is taken, not only read: the legacy routes have no call-site
 * `finally` ([kotlinReleasing]) to drop the reference C# gave, so the read drops it itself.
 */
internal fun legacyWireLowering(name: String, planned: BridgeType, hasValue: String?): String {
  val bound: BridgeType.BoundInterface? = planned.unwrapNullable() as? BridgeType.BoundInterface
  if (bound != null) {
    val slot: String = name.kotlinIdentifier()
    return if (planned is BridgeType.Nullable) {
      "$slot?.let { ${bound.kotlinTakeExpression("it")} }"
    } else {
      bound.kotlinTakeExpression(slot)
    }
  }
  return underlyingArgument(
    ForwardPublicParameter(name, planned, hasValueSlot = hasValue ?: "${name}HasValue"),
  )
}
