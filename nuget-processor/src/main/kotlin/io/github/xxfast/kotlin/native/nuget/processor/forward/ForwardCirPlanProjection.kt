package io.github.xxfast.kotlin.native.nuget.processor.forward

import io.github.xxfast.kotlin.native.nuget.processor.cir.csLambdaType
import io.github.xxfast.kotlin.native.nuget.processor.RESULT_FAILED_SLOT
import io.github.xxfast.kotlin.native.nuget.processor.asCSymbol
import io.github.xxfast.kotlin.native.nuget.processor.csharpParameterName
import io.github.xxfast.kotlin.native.nuget.processor.freshName
import io.github.xxfast.kotlin.native.nuget.processor.nonNullStringOrThrow
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirDoc
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirDllImport
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirConstructor
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirInterfaceMethod
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirMember
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirMethod
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirParameter
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirProperty
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirTypeParameter
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirValueClassBoxing
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirValueClassConstructor
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirValueClassRouteKind
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirValueClassRouteMember
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirVisibility
import io.github.xxfast.kotlin.native.nuget.processor.cir.KOTLIN_HANDLE

/** Projects the direct-value migration slice of a callable plan into CIR. */
internal object ForwardCirPlanProjection {
  /**
   * Value-class constructor: public parameters map 1:1, CreateChecked body unwraps String via
   * PtrToStringUTF8 when the underlying type is String (ADR-014 / ADR-035).
   */
  fun valueClassConstructor(
    plan: ForwardCallablePlan,
    nativeSuffix: String,
    underlyingIsString: Boolean,
  ): CirValueClassConstructor {
    require(plan.invocation.origin == ForwardCallableOrigin.VALUE_CLASS) {
      "Forward CIR value-class constructor projection received ${plan.invocation.origin}"
    }
    val publicParams: List<CirParameter> = plan.publicParameters()
    val paramNames: String = publicParams.joinToString(", ") { it.name }
    val result: BridgeType = plan.publicSignature.result
    val body: String = when {
      underlyingIsString -> "Marshal.PtrToStringUTF8(CreateChecked$nativeSuffix($paramNames))!"
      // ADR-077: an enum underlying crosses as its int ordinal; cast it back to the enum for the
      // struct member assignment.
      result is BridgeType.Enum -> "(${result.csharpType})CreateChecked$nativeSuffix($paramNames)"
      // ADR-035's 2026-09-11 amendment: a reference underlying comes back as a fresh handle, so
      // the secondary rebuilds it (ADR-105's `new T(...)` / `T.FromHandle(...)`) and hands it to
      // the positional record constructor it delegates to.
      result is BridgeType.ObjectHandle ->
        result.handleReconstruction("CreateChecked$nativeSuffix($paramNames)")
      // ADR-242: a value underlying reads its components off the fresh handle and releases it.
      result is BridgeType.DataValue ->
        result.handle.handleReconstruction("CreateChecked$nativeSuffix($paramNames)")
      else -> "CreateChecked$nativeSuffix($paramNames)"
    }
    val nativeCall: ForwardNativeCall = plan.nativeExports.single()
    return CirValueClassConstructor(
      parameters = publicParams,
      nativeName = nativeCall.exportName,
      body = body,
      nativeSuffix = nativeSuffix,
      // ADR-077: the DllImport and its call site follow the plan's wire shape, so an enum
      // parameter imports as `int` and is passed as `(int)name`, matching the Kotlin export.
      nativeParameters = plan.nativeInCirParameters(nativeCall.parameters),
      nativeArguments = plan.publicSignature.parameters.flatMap { plan.callArgument(it) },
      // ADR-245 decision 4: the handles those arguments name, declared and released here.
      prelude = plan.constructorPrelude(plan.publicSignature.parameters),
      cleanup = plan.constructorCleanup(plan.publicSignature.parameters),
      // ADR-150 amendment: the same `cirDoc()` every other planned callable projects, so a value
      // class's constructor documents itself exactly as an ordinary class's does.
      doc = plan.publicSignature.cirDoc(),
      // The plan's has-value result: `bool` plus the `valueOut` slot the Kotlin export writes.
      valueOut = nativeCall.parameters
        .firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT }
        ?.let { parameter ->
          val type: String = parameter.transfer.type.csharpType()
          CirParameter(parameter.csharpName, type, "out $type")
        },
    )
  }

  /**
   * ADR-171: the box/unbox externs and helper bodies, both off the plans so the DllImports carry
   * exactly the wire the Kotlin exports declare. The box lowers the struct to its underlying wire
   * the way an ordinary value-class parameter does ([callArgument]); the unbox rebuilds it the way
   * an ordinary value-class result does ([valueClassReconstructionCs], so a sealed-base underlying
   * goes through its `FromHandle` discriminator).
   */
  fun valueClassBoxing(
    box: ForwardCallablePlan,
    unbox: ForwardCallablePlan,
    libraryName: String,
  ): CirValueClassBoxing {
    require(
      box.invocation.origin == ForwardCallableOrigin.VALUE_CLASS_BOX &&
          unbox.invocation.origin == ForwardCallableOrigin.VALUE_CLASS_BOX
    ) { "Forward CIR value-class boxing projection received ${box.invocation.origin}" }
    val type: BridgeType.ValueClass = unbox.publicSignature.result as BridgeType.ValueClass
    val boxCall: ForwardNativeCall = box.singleNativeImport()
    val unboxCall: ForwardNativeCall = unbox.singleNativeImport()
    // ADR-226: a nullable primitive underlying unboxes on the has-value result.
    val hasValue: Boolean = type.underlying.isNullablePrimitive()
    val unboxValueOut: CirParameter? = unboxCall.parameters
      .firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT }
      ?.let { parameter ->
        val outType: String = parameter.transfer.type.csharpType()
        CirParameter(parameter.csharpName, outType, "out $outType")
      }
    val unboxWire: String = if (hasValue) "bool" else valueClassUnderlyingWireCs(type.underlying)
    val boxParameter: ForwardPublicParameter = box.publicSignature.parameters.single()
    return CirValueClassBoxing(
      boxImport = CirDllImport(
        libraryName = libraryName,
        entryPoint = boxCall.exportName,
        returnType = "IntPtr",
        name = "Native_NugetBox",
        parameters = box.nativeInCirParameters(boxCall.parameters),
        visibility = CirVisibility.PRIVATE,
        hasSyncErrorOut = box.errorSlot != null,
      ),
      unboxImport = CirDllImport(
        libraryName = libraryName,
        entryPoint = unboxCall.exportName,
        returnType = unboxWire,
        name = "Native_NugetUnbox",
        parameters = unbox.nativeInCirParameters(unboxCall.parameters) +
          listOfNotNull(unboxValueOut),
        visibility = CirVisibility.PRIVATE,
        hasSyncErrorOut = unbox.errorSlot != null,
      ),
      boxParameter = boxParameter.csharpName,
      boxArguments = box.callArgument(boxParameter),
      // ADR-242: a value underlying is minted for the box export and released after it.
      boxBody =
        if (type.underlying is BridgeType.DataValue) box.wireBoxBody("Native_NugetBox") else null,
      unboxResult = if (hasValue) {
        "new ${type.csharpType}(nativeResult ? " +
            "${type.underlying.hasValueSlotRead(requireNotNull(unboxValueOut).name)} : null)"
      } else {
        valueClassReconstructionCs(type, "nativeResult")
      },
      unboxValueOut = unboxValueOut,
    )
  }

  /**
   * ADR-240: the box/unbox pair of an ADR-235 WIRE value class. The box takes the struct on its
   * innermost underlying's ordinary parameter wire (a bytes, collection or interface handle minted
   * before the extern and released after it, ticks, text), so its body is the ordinary route's
   * handle scope; the unbox passes the incoming box as the leading native argument and reads the
   * result on the ordinary result wire, re-wrapped through the struct's view.
   */
  fun wireValueClassBoxing(
    box: ForwardCallablePlan,
    unbox: ForwardCallablePlan,
    libraryName: String,
  ): CirValueClassBoxing {
    val boxCall: ForwardNativeCall = box.singleNativeImport()
    val unboxCall: ForwardNativeCall = unbox.singleNativeImport()
    val boxParameter: ForwardPublicParameter = box.publicSignature.parameters.single()
    val boxBody: String = box.wireBoxBody("Native_NugetBox")
    val unboxed: CirResultProjection = unbox.resultProjection(
      nativeName = "Native_NugetUnbox",
      parameters = emptyList(),
      receiverArgument = "boxed",
      forceCustomBody = true,
    )
    return CirValueClassBoxing(
      boxImport = CirDllImport(
        libraryName = libraryName,
        entryPoint = boxCall.exportName,
        returnType = "IntPtr",
        name = "Native_NugetBox",
        parameters = box.nativeInCirParameters(boxCall.parameters),
        visibility = CirVisibility.PRIVATE,
        hasSyncErrorOut = box.errorSlot != null,
      ),
      unboxImport = CirDllImport(
        libraryName = libraryName,
        entryPoint = unboxCall.exportName,
        returnType = unboxed.nativeReturnType,
        name = "Native_NugetUnbox",
        parameters = unbox.nativeInCirParameters(unboxCall.parameters),
        visibility = CirVisibility.PRIVATE,
        hasSyncErrorOut = unbox.errorSlot != null,
      ),
      boxParameter = boxParameter.csharpName,
      boxArguments = emptyList(),
      unboxResult = "",
      boxBody = boxBody,
      unboxBody = unboxed.body,
    )
  }

  /** ADR-240: the box export's call inside the ordinary route's handle scope, returning the box. */
  private fun ForwardCallablePlan.wireBoxBody(nativeName: String): String {
    val parameters: List<ForwardPublicParameter> = publicSignature.parameters
    val prelude: List<ForwardCirHandleStep> =
      parameters.flatMap { parameter -> parameter.optionalPrelude() } +
        parameters.unwrapped().zip(parameters).mapNotNull { (parameter, declared) ->
          dataValuePrelude(parameter)
            ?: bytesPrelude(parameter)
            ?: collectionPrelude(parameter, named = declared.csharpName)
            ?: interfacePrelude(parameter)
        }
    val cleanup: List<String> = parameters.unwrapped().mapNotNull { parameter ->
      dataValueCleanup(parameter) ?: bytesCleanup(parameter) ?: collectionCleanup(parameter) ?:
        interfaceCleanup(parameter)
    }
    val arguments: String = (parameters.flatMap { parameter -> inputArguments(parameter) } +
      "out IntPtr error").joinToString(", ")
    return checkedPointerBody(nativeName, arguments, "return nativeResult;", prelude, cleanup)
  }

  /**
   * ADR-094 (write side): an enum's box extern, off its plan so the `DllImport` carries exactly
   * the wire the Kotlin export declares (the ordinal as `int`, the error slot). Named after its
   * entry point, which is unique by construction, because every enum's row shares `NugetMarshal`.
   */
  fun enumBox(plan: ForwardCallablePlan, libraryName: String): CirDllImport {
    require(plan.invocation.origin == ForwardCallableOrigin.ENUM_BOX) {
      "Forward CIR enum box projection received ${plan.invocation.origin}"
    }
    val call: ForwardNativeCall = plan.singleNativeImport()
    return CirDllImport(
      libraryName = libraryName,
      entryPoint = call.exportName,
      returnType = "IntPtr",
      name = call.exportName,
      parameters = plan.nativeInCirParameters(call.parameters),
      visibility = CirVisibility.PRIVATE,
      hasSyncErrorOut = plan.errorSlot != null,
    )
  }

  /** Value-class computed property getter — no errorOut (shipped ABI). */
  fun valueClassProperty(plan: ForwardCallablePlan, nativeReceiverArg: String): CirProperty {
    require(plan.invocation.origin == ForwardCallableOrigin.VALUE_CLASS) {
      "Forward CIR value-class property projection received ${plan.invocation.origin}"
    }
    val nativeName: String = "Native_Get${plan.publicSignature.name}"
    val propName: String = plan.invocation.symbol.substringAfterLast('.').asCSymbol()
    val member: ValueClassMemberBody = plan.valueClassMemberExpression(
      nativeName = nativeName,
      callArguments = nativeReceiverArg,
    )
    return CirProperty(
      name = plan.publicSignature.name,
      type = member.returnType,
      nativeReturnType = member.nativeReturnType,
      nativeName = propName,
      getter = member.body,
      nativeOutParameters = member.nativeOuts,
      doc = plan.publicSignature.cirDoc(),
    )
  }

  /** Value-class method — parameters included; no errorOut (shipped ABI). */
  fun valueClassMethod(plan: ForwardCallablePlan, nativeReceiverArg: String): CirMethod {
    require(plan.invocation.origin == ForwardCallableOrigin.VALUE_CLASS) {
      "Forward CIR value-class method projection received ${plan.invocation.origin}"
    }
    val publicParams: List<CirParameter> = plan.publicParameters()
    // ADR-235: a WIRE value class argument is unwrapped inline; the member route has no prelude.
    val argumentList: List<String> = listOf(nativeReceiverArg) +
        plan.publicSignature.parameters.flatMap { parameter ->
          val view: ForwardValueClassView? = parameter.view
          if (view == null) {
            plan.callArgument(parameter)
          } else {
            plan.callArgument(
              parameter.copy(csharpLabel = view.csharpUnwrap(parameter.csharpName), view = null),
              named = parameter.csharpName,
            )
          }
        }
    // ADR-082 overload numbering: the symbol's last segment carries the `_2` suffix, the public
    // name does not (the C# surface is one natural overload set). The `DllImport` name must follow
    // the *numbered* name, or two overloads that happen to share a wire shape would declare the
    // same extern twice (CS0111). Unsuffixed members render exactly as before.
    val methodName: String = plan.invocation.symbol.substringAfterLast('.').asCSymbol()
    val nativeName: String = "Native_${methodName.replaceFirstChar { it.uppercase() }}"
    val member: ValueClassMemberBody = plan.valueClassMemberExpression(
      nativeName = nativeName,
      callArguments = argumentList.joinToString(", "),
    )
    val needsCustomParams: Boolean = member.nativeOuts.isNotEmpty() ||
        plan.publicSignature.parameters.any { parameter -> !parameter.type.isTrivialInput() }
    val nativeParams: List<CirParameter>? = if (needsCustomParams) {
      plan.nativeInCirParameters(
        plan.nativeExports.single().parameters.filter { parameter ->
          parameter.role == ForwardAbiRole.USER &&
              parameter.direction == ForwardAbiDirection.IN
        },
      ) + member.nativeOuts
    } else {
      null
    }
    return CirMethod(
      name = plan.publicSignature.name,
      returnType = member.returnType,
      nativeReturnType = member.nativeReturnType,
      nativeName = methodName,
      parameters = publicParams,
      body = member.body,
      isSyncErrorCheckEnabled = plan.errorSlot != null,
      nativeParameters = nativeParams,
      doc = plan.publicSignature.cirDoc(),
    )
  }

  /**
   * ADR-225: a value-class member on the ordinary route, rendered on the struct. The receiver is
   * `this`, copied into a local (a struct's `this` cannot be captured, CS1673) and entered into
   * [resultProjection] as parameter zero, so it shares `callArgument`, the `T` box prelude and its
   * cleanup with every declared parameter, and the `default(V)` guard of a non-null slot. A
   * secondary constructor has no receiver: it is a private static helper returning the underlying.
   */
  fun valueClassRouteMember(
    plan: ForwardCallablePlan,
    libraryName: String,
  ): CirValueClassRouteMember {
    require(plan.invocation.origin == ForwardCallableOrigin.VALUE_CLASS_MEMBER) {
      "Forward CIR value-class route projection received ${plan.invocation.origin}"
    }
    val nativeCall: ForwardNativeCall = plan.singleNativeImport()
    val declared: String = plan.invocation.symbol.substringAfterLast('.')
    val kind: CirValueClassRouteKind = when {
      declared.startsWith("<init>") -> CirValueClassRouteKind.CONSTRUCTOR
      plan.invocation.target?.endsWith("#property") == true -> CirValueClassRouteKind.PROPERTY
      else -> CirValueClassRouteKind.METHOD
    }
    val suffix: String = declared.removePrefix("<init>")
    val externName: String = when (kind) {
      CirValueClassRouteKind.CONSTRUCTOR -> "Native_Create$suffix"
      CirValueClassRouteKind.PROPERTY -> "Native_Get${plan.publicSignature.name}"
      CirValueClassRouteKind.METHOD ->
        "Native_${declared.asCSymbol().replaceFirstChar { it.uppercase() }}"
    }
    val self: List<ForwardPublicParameter> = plan.publicSignature.receiver
      ?.let { receiver ->
        // ADR-235: a WIRE receiver keeps its view, so `this` is unwrapped (and its handle minted
        // and released) exactly as a parameter of the same value class is.
        listOf(ForwardPublicParameter(VALUE_CLASS_SELF, receiver.type, view = receiver.view))
      }
      .orEmpty()
    val selfLocal: String =
      if (self.isEmpty()) "" else "\n            var $VALUE_CLASS_SELF = this;"
    val result: CirResultProjection = plan.resultProjection(
      nativeName = externName,
      parameters = self + plan.publicSignature.parameters,
      forceCustomBody = true,
    )
    val method = CirMethod(
      name = if (kind == CirValueClassRouteKind.CONSTRUCTOR) "CreateChecked$suffix"
      else plan.publicSignature.name,
      returnType = result.returnType,
      nativeReturnType = result.nativeReturnType,
      nativeName = externName,
      parameters = plan.publicParameters()
        .map { parameter -> parameter.copy(nativeType = parameter.type) },
      body = selfLocal + result.body,
      isStatic = kind == CirValueClassRouteKind.CONSTRUCTOR,
      visibility = if (kind == CirValueClassRouteKind.CONSTRUCTOR) CirVisibility.PRIVATE
      else CirVisibility.PUBLIC,
      typeParameters = plan.cirTypeParameters(isOverride = false),
      isSyncErrorCheckEnabled = false,
      hasCustomBody = true,
      doc = if (kind == CirValueClassRouteKind.CONSTRUCTOR) null else plan.publicSignature.cirDoc(),
    )
    val tryOverload: CirMethod? = plan.resultTry(method) { names ->
      val twin: CirResultProjection = plan.resultProjection(
        externName, self + plan.publicSignature.parameters, forceCustomBody = true,
        tryNames = names,
      )
      twin.copy(body = selfLocal + twin.body)
    }
    return CirValueClassRouteMember(
      import = CirDllImport(
        libraryName = libraryName,
        entryPoint = nativeCall.exportName,
        returnType = result.nativeReturnType,
        name = externName,
        parameters = plan.nativeInCirParameters(nativeCall.parameters) +
            plan.nativeOutCirParameters(nativeCall),
        visibility = CirVisibility.PRIVATE,
        hasSyncErrorOut = plan.errorSlot != null,
      ),
      method = method.copy(tryOverload = tryOverload),
      kind = kind,
      doc = if (kind == CirValueClassRouteKind.CONSTRUCTOR) plan.publicSignature.cirDoc() else null,
    )
  }

  /**
   * A value-class member's public type, `DllImport` return type, and body: one expression, or a
   * statement block (when the native result is held to be tested and then read) that the renderer
   * emits as a block body. [nativeOuts] are the `DllImport`'s trailing out slots: the has-value
   * `valueOut` of a nullable value-type result.
   */
  private data class ValueClassMemberBody(
    val returnType: String,
    val nativeReturnType: String,
    val body: String,
    val nativeOuts: List<CirParameter> = emptyList(),
  )

  /**
   * The value-class member route has no error slot (ADR-014), so a result is read straight off the
   * native call on the ordinary member route's own wire per family: the reconstruction a handle,
   * collection, bytes, time, Uuid or value-class result takes there; the null pointer for a
   * nullable reference result (held in `nativeResult` and tested); and the `bool` result plus the
   * `valueOut` out slot for a nullable value-type result.
   */
  private fun ForwardCallablePlan.valueClassMemberExpression(
    nativeName: String,
    callArguments: String,
  ): ValueClassMemberBody {
    val member: ValueClassMemberBody = valueClassMemberUnderlying(nativeName, callArguments)
    // ADR-235: a WIRE value class result is read as its underlying, then wrapped in its struct.
    val view: ForwardValueClassView = publicSignature.resultView ?: return member
    val marker = "return "
    val body: String = if (member.body.contains(marker)) {
      val head: String = member.body.substringBeforeLast(marker)
      val read: String = member.body.substringAfterLast(marker).removeSuffix(";")
      "$head$marker${view.csharpWrap(read)};"
    } else {
      view.csharpWrap(member.body)
    }
    return member.copy(returnType = view.declared.csharpType(), body = body)
  }

  private fun ForwardCallablePlan.valueClassMemberUnderlying(
    nativeName: String,
    callArguments: String,
  ): ValueClassMemberBody {
    val result: BridgeType = publicSignature.result
    val valueOut: ForwardAbiParameter? = nativeExports.single().parameters
      .firstOrNull { parameter -> parameter.role == ForwardAbiRole.VALUE_OUT }
    val outs: List<CirParameter> = listOfNotNull(valueOut).map { parameter ->
      val outType: String = parameter.transfer.type.csharpType()
      CirParameter(parameter.csharpName, outType, "out $outType")
    }
    val outArguments: List<String> = outs.map { out -> "${out.nativeType} ${out.name}" }
    val call = "$nativeName(${(listOf(callArguments) + outArguments).joinToString(", ")})"
    val type: String = result.csharpType()

    // Held, because the handle is read twice: a null test, or `TryResolveCSharp` then a backing.
    fun held(read: String): ValueClassMemberBody = ValueClassMemberBody(
      returnType = type,
      nativeReturnType = "IntPtr",
      body = "            IntPtr nativeResult = $call;\n            return $read;",
    )

    fun hasValue(lift: (String) -> String): ValueClassMemberBody {
      val slot: String = requireNotNull(valueOut) { "Value-class $result result has no valueOut" }
        .csharpName
      val inner: String = (result as BridgeType.Nullable).type.csharpType()
      return ValueClassMemberBody(type, "bool", "$call ? ${lift(slot)} : ($inner?)null", outs)
    }

    return when (result) {
      BridgeType.Unit -> ValueClassMemberBody("void", "void", call)
      BridgeType.String ->
        ValueClassMemberBody("string", "IntPtr", "Marshal.PtrToStringUTF8($call)!")
      is BridgeType.Enum -> ValueClassMemberBody(type, "int", "($type)$call")
      // ADR-201: the ADR-107 envelope, rebuilt (and disposed) by `BuildException`.
      is BridgeType.Throwable ->
        ValueClassMemberBody(type, "IntPtr", "NugetErrorNative.BuildException($call)")
      BridgeType.Instant -> ValueClassMemberBody(type, "long", instantLiftCs(call))
      BridgeType.Duration -> ValueClassMemberBody(type, "long", durationLiftCs(call))
      BridgeType.Uuid -> ValueClassMemberBody(
        type, "IntPtr", "global::System.Guid.Parse(Marshal.PtrToStringUTF8($call)!)",
      )
      is BridgeType.ObjectHandle ->
        ValueClassMemberBody(type, "IntPtr", result.handleReconstruction(call))
      is BridgeType.DataValue ->
        ValueClassMemberBody(type, "IntPtr", result.handle.handleReconstruction(call))
      // ADR-239: a delegate bound to the wrapper that owns the returned lambda handle.
      is BridgeType.ReturnedLambda -> ValueClassMemberBody(
        result.forwardPublicCsharpType(), "IntPtr", result.lambdaDelegateRead(call),
      )
      is BridgeType.Interface -> held(interfaceReturnExpression(type, result.backingType))
      // Planned on the ordinary route: taking its pointer needs an error slot (ADR-245).
      is BridgeType.BoundInterface ->
        error("Forward CIR value-class member has no slot for the bound result $result")
      is BridgeType.Collection -> ValueClassMemberBody(
        type, "IntPtr", componentCollectionRead(call, result, csharpType = { it.csharpType() }),
      )
      BridgeType.ByteArray ->
        ValueClassMemberBody(type, "IntPtr", "NugetMarshal.ReadBytes($call)")
      is BridgeType.ValueClass -> ValueClassMemberBody(
        type,
        valueClassUnderlyingWireCs(result.underlying),
        valueClassReconstructionCs(result, call),
      )

      is BridgeType.Nullable -> {
        val present = "nativeResult == IntPtr.Zero ? null : "
        when (val inner: BridgeType = result.type) {
          BridgeType.String ->
            ValueClassMemberBody(type, "IntPtr", "Marshal.PtrToStringUTF8($call)")
          BridgeType.Uuid ->
            held(present + "global::System.Guid.Parse(Marshal.PtrToStringUTF8(nativeResult)!)")
          is BridgeType.ObjectHandle -> held(present + inner.handleReconstruction())
          is BridgeType.DataValue -> held(present + inner.handle.handleReconstruction())
          is BridgeType.ReturnedLambda -> held(present + inner.lambdaDelegateRead("nativeResult"))
            .copy(returnType = "${inner.forwardPublicCsharpType()}?")
          is BridgeType.Interface ->
            held(present + interfaceReturnExpression(inner.csharpType(), inner.backingType))
          is BridgeType.Collection -> held(
            present +
                componentCollectionRead("nativeResult", inner, csharpType = { it.csharpType() }),
          )
          BridgeType.ByteArray -> held(present + "NugetMarshal.ReadBytes(nativeResult)")
          is BridgeType.Throwable ->
            held(present + "NugetErrorNative.BuildException(nativeResult)")
          is BridgeType.Primitive -> hasValue { slot -> slot }
          is BridgeType.Enum -> hasValue { slot -> "(${inner.csharpType()})$slot" }
          BridgeType.Char -> hasValue { slot -> "(char)$slot" }
          BridgeType.Instant -> hasValue(::instantLiftCs)
          BridgeType.Duration -> hasValue(::durationLiftCs)
          is BridgeType.ValueClass ->
            if (inner.underlying.isHasValueUnderlying()) {
              hasValue { slot -> valueClassReconstructionCs(inner, slot) }
            } else {
              held(present + valueClassReconstructionCs(inner, "nativeResult"))
            }

          BridgeType.Unit,
          is BridgeType.BoundInterface,
          is BridgeType.Nullable,
          is BridgeType.Callback,
          is BridgeType.AsyncCallback,
          is BridgeType.FlowSource,
          is BridgeType.SpecializedProtocol,
          is BridgeType.RawKSType,
          is BridgeType.Unsupported,
          is BridgeType.RawCollection,
          is BridgeType.TypeParameter,
            -> error("Forward CIR value-class member has no nullable result for $inner")
        }
      }

      is BridgeType.Primitive,
      BridgeType.Char,
      is BridgeType.Callback,
      is BridgeType.AsyncCallback,
      is BridgeType.FlowSource,
      is BridgeType.SpecializedProtocol,
      is BridgeType.RawKSType,
      is BridgeType.Unsupported,
      is BridgeType.RawCollection,
      is BridgeType.TypeParameter,
        -> ValueClassMemberBody(type, this.result.wireType.csharpType(), call)
    }
  }

  fun constructor(plan: ForwardCallablePlan, nativeSuffix: String = ""): CirConstructor {
    // ADR-157: a boxed enum arm's constructor is a constructor here in every respect -- one
    // public parameter, an owned handle result, `_handle = ...` -- and differs only in the Kotlin
    // invocation, which this half never sees.
    require(
      plan.invocation.origin == ForwardCallableOrigin.CONSTRUCTOR ||
          plan.invocation.origin == ForwardCallableOrigin.ENUM_ARM_BOX,
    ) {
      "Forward CIR constructor projection received ${plan.invocation.origin}"
    }
    val nativeCall: ForwardNativeCall = plan.singleNativeImport()
    // ADR-141: an inner class's constructor is receiver-carrying, exactly like [extension]'s. The
    // receiver becomes public parameter zero (`Hearth outer`) AND rides at the head of the input
    // list every projection step below walks. Both, never only the first: with the receiver in
    // `publicParams` alone, a primitive-only inner constructor stays on the trivial path and
    // `renderConstructor` hands `Native_Create` the `Hearth` itself where an `IntPtr` slot is
    // (CS1503 at the consumer's compile). Sharing the list is also what gives the receiver its
    // `outer._handle` lowering through `callArgument`.
    val receiver: ForwardAbiParameter? = nativeCall.parameters.firstOrNull()
      ?.takeIf { parameter -> parameter.role == ForwardAbiRole.RECEIVER }
    val receiverInput: List<ForwardPublicParameter> = listOfNotNull(receiver)
      .map { parameter -> ForwardPublicParameter(parameter.name, parameter.transfer.type) }
    val inputs: List<ForwardPublicParameter> = receiverInput + plan.publicSignature.parameters
    val publicParams: List<CirParameter> = listOfNotNull(receiver).map { parameter ->
      CirParameter(
        parameter.csharpName,
        parameter.transfer.type.csharpType(),
        parameter.wireType.csharpType(),
      )
    } + plan.publicParameters()
    val needsCustomParams: Boolean =
      inputs.any { parameter -> !parameter.isTrivialInput() }
    if (!needsCustomParams) {
      return CirConstructor(
        parameters = publicParams,
        body = "",
        hasErrorCheck = true,
        nativeSuffix = nativeSuffix,
        doc = plan.publicSignature.cirDoc(),
      )
    }
    val prelude: List<ForwardCirHandleStep> = plan.constructorPrelude(inputs)
    val cleanup: List<String> = plan.constructorCleanup(inputs)
    val argumentList: List<String> = inputs.flatMap { plan.inputArguments(it) }
    val callArgs: String = (argumentList + "out IntPtr error").joinToString(", ")
    val body: String = forwardCirHandleScope(
      prelude,
      cleanup,
      core = buildString {
        appendLine("            IntPtr handle = Native_Create$nativeSuffix($callArgs);")
        appendErrorCheck()
        append("            _handle = new NugetKotlinHandle(handle);")
      },
    )
    return CirConstructor(
      parameters = publicParams,
      body = body,
      hasErrorCheck = false,
      nativeSuffix = nativeSuffix,
      nativeParameters = plan.nativeInCirParameters(nativeCall.parameters),
      doc = plan.publicSignature.cirDoc(),
    )
  }

  /**
   * The call-scoped handles a constructor builds before its native call: an ordinary class's and
   * (ADR-245 decision 4) a value class's `CreateChecked`, which named them without declaring any.
   */
  private fun ForwardCallablePlan.constructorPrelude(
    inputs: List<ForwardPublicParameter>,
  ): List<ForwardCirHandleStep> =
    inputs.flatMap { parameter -> parameter.optionalPrelude() } +
      inputs.unwrapped().zip(inputs).mapNotNull { (parameter, declared) ->
        dataValuePrelude(parameter)
          ?: bytesPrelude(parameter)
          ?: collectionPrelude(parameter, named = declared.csharpName)
          ?: interfacePrelude(parameter)
          ?: boundInterfacePrelude(parameter)
          ?: typeParameterPrelude(parameter)
          ?: asyncPrelude(parameter)
      }

  /** Releases what [constructorPrelude] built, on every exit path. */
  private fun ForwardCallablePlan.constructorCleanup(
    inputs: List<ForwardPublicParameter>,
  ): List<String> = inputs.unwrapped().mapNotNull {
    dataValueCleanup(it) ?: bytesCleanup(it) ?: collectionCleanup(it)
      ?: interfaceCleanup(it)
      ?: boundInterfaceCleanup(it)
      ?: typeParameterCleanup(it)
      ?: asyncCleanup(it)
  }

  fun static(plan: ForwardCallablePlan, libraryName: String): List<CirMember> {
    require(
      plan.invocation.origin in setOf(
        ForwardCallableOrigin.TOP_LEVEL,
        ForwardCallableOrigin.OBJECT,
        ForwardCallableOrigin.COMPANION,
      )
    ) { "Forward CIR static projection received ${plan.invocation.origin}" }
    val nativeCall: ForwardNativeCall = plan.singleNativeImport()
    val publicParams: List<CirParameter> = plan.publicParameters()
    val identifier: String = plan.publicSignature.name + plan.overloadSuffix()
    val nativeName: String = if (plan.invocation.origin == ForwardCallableOrigin.COMPANION) {
      "Native_Companion_$identifier"
    } else {
      "Native_$identifier"
    }
    val result: CirResultProjection = plan.resultProjection(
      nativeName = nativeName,
      parameters = plan.publicSignature.parameters,
      // Issue #610: a static member is never implemented or overridden from C#.
      narrowsReturn = true,
    )
    val method = CirMethod(
      name = plan.publicSignature.name,
      returnType = result.returnType,
      nativeReturnType = result.nativeReturnType,
      nativeName = nativeName,
      parameters = publicParams.map { parameter -> parameter.copy(nativeType = parameter.type) },
      body = result.body,
      isStatic = true,
      typeParameters = plan.cirTypeParameters(isOverride = false),
      isSyncErrorCheckEnabled = !result.hasCustomBody && plan.errorSlot != null,
      hasCustomBody = result.hasCustomBody,
      doc = plan.publicSignature.cirDoc(),
    )
    return listOf(
      CirDllImport(
        libraryName = libraryName,
        entryPoint = nativeCall.exportName,
        returnType = result.nativeReturnType,
        name = nativeName,
        parameters = plan.nativeInCirParameters(nativeCall.parameters) + plan.nativeOutCirParameters(nativeCall),
        visibility = CirVisibility.PRIVATE,
        hasSyncErrorOut = plan.errorSlot != null,
      ),
      method.copy(
        tryOverload = plan.resultTry(method) { names ->
          plan.resultProjection(nativeName, plan.publicSignature.parameters, tryNames = names)
        },
      ),
    )
  }

  fun classMethod(
    plan: ForwardCallablePlan,
    nativePrefix: String,
    isOverride: Boolean,
    isVirtual: Boolean = false,
    // ADR-237: the carrier (`SnifferNative`) an explicit forward calls the interface's extern on.
    externCarrier: String? = null,
  ): CirMethod {
    val nativeCall: ForwardNativeCall = plan.singleNativeImport()
    val receiver: ForwardAbiParameter = nativeCall.parameters.firstOrNull()
      ?: error("Forward CIR plan ${plan.invocation.symbol} has no receiver")
    val isHandleReceiver: Boolean =
      receiver.role == ForwardAbiRole.RECEIVER && receiver.wireType == ForwardAbiWireType.POINTER
    require(isHandleReceiver) {
      "Forward CIR class plan ${plan.invocation.symbol} must begin with a handle receiver"
    }

    val publicParams: List<CirParameter> = plan.publicParameters()
    val nativeName: String = nativeCall.exportName.removePrefix("${nativePrefix}_")
    require(nativeName != nativeCall.exportName) {
      "Forward CIR class plan ${plan.invocation.symbol} export ${nativeCall.exportName} " +
          "does not begin with $nativePrefix"
    }

    // ADR-090 overload numbering: the symbol's last segment carries the `_2` suffix, the public
    // name does not (the C# surface is one natural overload set). The `DllImport` name must follow
    // the *numbered* name, or two overloads that happen to share a wire shape (an `Int` and an
    // enum parameter both cross as `int`) would declare the same extern twice (CS0111). Unsuffixed
    // members render exactly as before.
    val externBase: String =
      "Native_" + plan.invocation.symbol.substringAfterLast('.').asCSymbol()
        .replaceFirstChar { it.uppercase() }
    val externName: String = if (externCarrier == null) externBase else "$externCarrier.$externBase"
    val result: CirResultProjection = plan.resultProjection(
      nativeName = externName,
      parameters = plan.publicSignature.parameters,
      receiverArgument = "_handle",
      narrowsReturn = plan.publicSignature.narrowsMemberReturn(),
    )
    val needsCustomParams: Boolean =
      plan.publicSignature.parameters.any { parameter -> !parameter.isTrivialInput() }
    val nativeParams: List<CirParameter>? = if (needsCustomParams) {
      plan.nativeInCirParameters(nativeCall.parameters.drop(1))
    } else {
      null
    }
    val method = CirMethod(
      name = plan.publicSignature.name,
      returnType = result.returnType,
      nativeReturnType = result.nativeReturnType,
      nativeName = nativeName,
      externName = externName,
      parameters = publicParams,
      body = result.body,
      isOverride = isOverride,
      isVirtual = isVirtual,
      typeParameters = plan.cirTypeParameters(isOverride),
      // Unlike static/extension (which hand-build their own CirDllImport), the DllImport here is
      // derived generically by CirClass.methodNativeImport from this CirMethod, and its trailing
      // `out IntPtr error` must be present whether or not the *body* is hand-written, so this is
      // deliberately not gated by `!result.hasCustomBody` the way static/extension are.
      isSyncErrorCheckEnabled = plan.errorSlot != null,
      extraNativeParams = plan.nativeOutDeclarationParameters(nativeCall),
      hasCustomBody = result.hasCustomBody,
      nativeParameters = nativeParams,
      doc = plan.publicSignature.cirDoc(),
      // Issue #610: the body passes `_handle`, so it opens with the disposed-receiver guard; the
      // `TryX` twin inherits the flag through `copy`.
      guardsReceiver = true,
    )
    // The twin rides on the method rather than beside it in the member list, so the one extern
    // this method's import is derived from stays the only one (a second CirMethod would mint a
    // second `[DllImport]` through `methodNativeImport`).
    return method.copy(
      tryOverload = plan.resultTry(method) { names ->
        plan.resultProjection(
          externName, plan.publicSignature.parameters, receiverArgument = "_handle",
          tryNames = names,
        )
      },
    )
  }

  fun extension(
    plan: ForwardCallablePlan,
    libraryName: String,
    // ADR-006 amendment: the C#-only spelling of the `this` parameter (`mood` on an enum member
    // function, matching the enum's member properties). The ABI keeps the plan-owned `receiver`,
    // so only the C# half renames it, and a declared parameter already spelled that way keeps the
    // plan's name instead of a duplicate.
    receiverName: String? = null,
  ): List<CirMember> {
    val nativeCall: ForwardNativeCall = plan.singleNativeImport()
    val receiver: ForwardAbiParameter =
      nativeCall.parameters.firstOrNull { parameter -> parameter.role == ForwardAbiRole.RECEIVER }
        ?: error("Forward CIR extension plan ${plan.invocation.symbol} has no receiver")
    val declared: List<CirParameter> = plan.publicParameters()
    val publicReceiverName: String = receiverName
      ?.takeIf { name -> declared.none { parameter -> parameter.name == name } }
      ?: receiver.name
    // ADR-132 amendment: the public receiver comes off the plan, which keeps its declared
    // (`int?`, `Mood?`, ...) type and minted flag; the value slot carries only the inner type.
    val publicReceiver: ForwardPublicParameter = plan.publicSignature.receiver
      ?: ForwardPublicParameter(receiver.name, receiver.transfer.type)
    // ADR-245 decision 9: a struct receiver is spelled as the struct and unwrapped to its bytes.
    val receiverDeclared: BridgeType = publicReceiver.view?.declared ?: publicReceiver.type
    val receiverType: String = receiverDeclared.csharpType()
    val receiverParam = CirParameter(
      publicReceiverName.csharpParameterName(),
      receiverType,
      receiver.wireType.csharpType(),
      // ADR-034: `int?` is `Nullable<int>`, a distinct C# signature from `int`, so the ADR-095
      // `Int` / `Int?` receiver twin must not be normalized into a collision.
      isReferenceType = receiverDeclared.isCSharpReferenceType(),
      // A non-null `String` receiver is read through its null guard by the generic renderer too.
      nativeArgumentExpression = if (publicReceiver.type == BridgeType.String) {
        nonNullStringOrThrow(publicReceiverName.csharpParameterName())
      } else {
        null
      },
    )
    val publicParams: List<CirParameter> = listOf(receiverParam) + declared
    val nativeName: String = "Native_${plan.publicSignature.name}${plan.overloadSuffix()}"
    // ADR-132: the receiver is parameter zero. Instead of a hand-rolled `receiverArgument` string
    // (which had an `else -> "receiver"` arm that handed the extern an `IPet`/`CatId?` where it
    // wanted an `IntPtr`/`string`, CS1503) and a hand-listed `needsCustomParams` gate, it enters
    // [resultProjection] as a [ForwardPublicParameter] at the head of the input list. That makes it
    // share `callArgument` (including two-slot fan-outs), all three preludes and both cleanups with
    // every declared parameter — so an interface receiver finally gets its ADR-084 stage-3
    // `HandleOf` / `Dispose` lifecycle, and a collection receiver its `CreateList` handle. The
    // custom-body gate now follows from the same list: `parameters.any { !isTrivialInput() }`
    // inside [resultProjection] covers the receiver too, so no `forceCustomBody` is needed here.
    // The three shapes the old `when` handled render byte-identically: `callArgument` emits the
    // same `receiver._handle`, value-class unwrap, and `receiver?._handle ?? IntPtr.Zero`.
    val receiverInput = ForwardPublicParameter(
      publicReceiverName, publicReceiver.type, hasValueSlot = publicReceiver.hasValueSlot,
      view = publicReceiver.view,
    )
    val result: CirResultProjection = plan.resultProjection(
      nativeName = nativeName,
      parameters = listOf(receiverInput) + plan.publicSignature.parameters,
      // Issue #610: an extension method is static, so nothing overrides it.
      narrowsReturn = true,
    )

    val nativeImport = CirDllImport(
      libraryName = libraryName,
      entryPoint = nativeCall.exportName,
      returnType = result.nativeReturnType,
      name = nativeName,
      parameters = plan.nativeInCirParameters(nativeCall.parameters) + plan.nativeOutCirParameters(nativeCall),
      visibility = CirVisibility.PRIVATE,
      hasSyncErrorOut = plan.errorSlot != null,
    )
    val wrapper = CirMethod(
      name = plan.publicSignature.name,
      returnType = result.returnType,
      nativeReturnType = result.nativeReturnType,
      nativeName = nativeName,
      parameters = publicParams.map { parameter -> parameter.copy(nativeType = parameter.type) },
      body = result.body,
      isStatic = true,
      isExtension = true,
      isSyncErrorCheckEnabled = !result.hasCustomBody && plan.errorSlot != null,
      hasCustomBody = result.hasCustomBody,
      // ADR-238: a generic receiver's own `T`, with its constraints (`where T : IDozer`).
      typeParameters = plan.cirTypeParameters(isOverride = false),
      // ADR-150: the `this` receiver is a C# parameter of this member but not of the plan, so it
      // has to be named here or a documented parameter beside it is CS1573.
      doc = plan.publicSignature.cirDoc(listOf(receiverParam.name)),
    )
    val tryOverload: CirMethod? = plan.resultTry(wrapper) { names ->
      plan.resultProjection(
        nativeName, listOf(receiverInput) + plan.publicSignature.parameters, tryNames = names,
      )
    }
    return listOf(nativeImport, wrapper.copy(tryOverload = tryOverload))
  }

  /**
   * The non-throwing `TryX` twin of [method], or null when the plan does not unwrap a `Result`
   * (ADR-108). It shares [method]'s extern and its preludes, cleanups and call; only the error
   * check and the exits differ ([CirTryNames]): a set error slot with the failure flag set returns
   * `false` with the exception, one with the flag clear (the Kotlin body threw) still throws.
   *
   * Leading parameters lose their C# defaults: an `out` parameter after an optional one is
   * CS1737. Inheritance modifiers are read off the parent at render time, because translators
   * adjust those after projection.
   */
  private fun ForwardCallablePlan.resultTry(
    method: CirMethod,
    body: (CirTryNames) -> CirResultProjection,
  ): CirMethod? {
    if (!invocation.unwrapsKotlinResult || errorSlot == null) return null
    val result: BridgeType = publicSignature.result
    val leading: List<CirParameter> = method.parameters.map { it.copy(defaultValue = null) }
    val names: CirTryNames =
      CirTryNames.of(leading.map { it.name }, hasValue = result != BridgeType.Unit)
    val projection: CirResultProjection = body(names)
    return method.copy(
      name = "Try${method.name}",
      returnType = "bool",
      parameters = leading + resultTryOutParameters(names, method.returnType, result),
      body = projection.body,
      isSyncErrorCheckEnabled = false,
      hasCustomBody = true,
      doc = null,
      tryOverload = null,
    )
  }

  /**
   * The interface declaration's `TryX` twin, as a default interface method over the throwing
   * member: an implementing Kotlin-backed class declares its own (which reads the failure flag),
   * and a C#-implemented interface keeps compiling without one. There, nothing models a
   * `Result.failure`, so any exception the C# implementation throws propagates, as on a thrown
   * Kotlin exception.
   */
  fun interfaceResultTry(
    plan: ForwardCallablePlan,
    method: CirInterfaceMethod,
  ): CirInterfaceMethod? {
    if (!plan.invocation.unwrapsKotlinResult || plan.errorSlot == null) return null
    val result: BridgeType = plan.publicSignature.result
    val leading: List<CirParameter> = method.parameters.map { it.copy(defaultValue = null) }
    val names: CirTryNames =
      CirTryNames.of(leading.map { it.name }, hasValue = result != BridgeType.Unit)
    val call = "${method.identifier}(${leading.joinToString(", ") { it.name }})"
    val exit = CirBodyExit(names)
    val statements: String =
      if (names.value == null) "$call;\n            ${exit.completing()}" else exit.returning(call)
    val body: String = "\n            $statements"
    return method.copy(
      name = "Try${method.name}",
      returnType = "bool",
      parameters = leading + resultTryOutParameters(names, method.returnType, result),
      doc = null,
      body = body,
      tryOverload = null,
    )
  }

  /**
   * The abstract `TryX` twin of an abstract `Result<T>` member, which has no plan (the planner
   * skips abstract members): [payload] is the unwrapped `T`, [method] the abstract declaration.
   */
  fun abstractResultTry(method: CirMethod, payload: BridgeType): CirMethod {
    val names: CirTryNames =
      CirTryNames.of(method.parameters.map { it.name }, hasValue = payload != BridgeType.Unit)
    return method.copy(
      name = "Try${method.name}",
      returnType = "bool",
      parameters = method.parameters + resultTryOutParameters(names, method.returnType, payload),
      tryOverload = null,
    )
  }

  /**
   * The `out T value` (absent for `Unit`) and `out Exception? failure` a `TryX` twin ends with.
   * `value` takes `[MaybeNullWhen(false)]` when [valueType] is a non-nullable reference (or an
   * unconstrained `T`), so a caller's true arm reads it without a null check.
   */
  fun resultTryOutParameters(
    names: CirTryNames,
    valueType: String,
    result: BridgeType,
  ): List<CirParameter> = buildList {
    val value: String? = names.value
    if (value != null) {
      // A nullable-bounded bare `T` is spelled `T` but may hold null like `T?` (ADR-147
      // amendment), so its failure path's `default` needs the attribute too (CS8601 otherwise).
      val nullableInner: BridgeType? = (result as? BridgeType.Nullable)?.type
      val bareNullableBound: Boolean =
        nullableInner is BridgeType.TypeParameter && nullableInner.nullableFromBound
      val maybeNull: Boolean = bareNullableBound || result !is BridgeType.Nullable &&
          (result.isCSharpReferenceType() || result is BridgeType.TypeParameter)
      val attribute: String = if (maybeNull) "$MAYBE_NULL_WHEN_FALSE " else ""
      add(CirParameter(value, "${attribute}out $valueType"))
    }
    add(CirParameter(names.failure, "$NOT_NULL_WHEN_FALSE out global::System.Exception?"))
  }

  /**
   * ADR-197: the member's own type parameters as C# declares them. A declaring member carries
   * ADR-015's constraints. An `override` restates none (CS0460: they are inherited), except that
   * a type parameter it spells `T?` says `where T : default`, without which C# reads `T?` in an
   * override as `Nullable<T>` (CS0115, CS0453).
   */
  private fun ForwardCallablePlan.cirTypeParameters(isOverride: Boolean): List<CirTypeParameter> =
    // ADR-237: an erased interface member parameter has no C# declaration.
    publicSignature.typeParameters.filterNot { it.erased }.map { parameter ->
      val constraints: List<String> = when {
        !isOverride -> parameter.constraints
        spellsNullable(parameter.name) -> listOf("default")
        else -> emptyList()
      }
      CirTypeParameter(parameter.name, constraints)
    }

  /** Whether any public position of this plan spells the type parameter [name] as `T?`. */
  private fun ForwardCallablePlan.spellsNullable(name: String): Boolean {
    fun BridgeType.spells(): Boolean = when (this) {
      is BridgeType.Nullable -> {
        val inner: BridgeType = type
        (inner is BridgeType.TypeParameter && inner.name == name && !inner.nullableFromBound) ||
            inner.spells()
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
    return publicSignature.parameters.any { parameter -> parameter.type.spells() } ||
        publicSignature.result.spells()
  }

  /**
   * ADR-095: the `_$n` an overload's plan symbol carries, or "" for the first (or only) namesake.
   *
   * The private extern name must carry it as well as the DllImport EntryPoint: two overloads can
   * share one wire shape (an `Int` and an enum parameter both cross as `int`), and one extern name
   * declared twice is CS0111. Derived from the symbol tail minus the bare declared name, so an
   * unnumbered callable renders byte-identically to before.
   */
  private fun ForwardCallablePlan.overloadSuffix(): String {
    val member: String = invocation.member ?: return ""
    val tail: String = invocation.symbol.substringAfterLast('.')
    return if (tail.startsWith(member)) tail.substring(member.length) else ""
  }

  private fun ForwardCallablePlan.singleNativeImport(): ForwardNativeCall {
    require(evaluation == ForwardEvaluation.EXACTLY_ONCE && nativeImports.size == 1) {
      "Forward CIR projection only supports exactly-once plans: ${invocation.symbol}"
    }
    return nativeImports.single()
  }

  /** The public C# parameter list, one entry per declared [ForwardPublicParameter] — independent
   * of the native ABI's shape (which may fan a single public parameter into several native ones,
   * or dispose of a materialized handle the public type never mentions).
   */
  /** ADR-164: the public parameters, for the interface declaration, which renders no body. */
  fun interfaceParameters(plan: ForwardCallablePlan): List<CirParameter> = plan.publicParameters()

  private fun ForwardCallablePlan.publicParameters(): List<CirParameter> =
    publicSignature.parameters.map { parameter ->
      // ADR-164: a widened parameter's type is already its nullable form; an already-nullable one
      // is wrapped in the generated `Optional<T>` struct, a value type.
      val type: String = (parameter.view?.declared ?: parameter.type).csharpType()
      CirParameter(
        name = parameter.csharpName,
        type = when (parameter.default?.encoding) {
          ForwardDefaultEncoding.OPTIONAL -> "global::Kotlin.Native.Interop.KotlinOptional<$type>"
          ForwardDefaultEncoding.PRESENCE -> "$type?"
          else -> type
        },
        isReferenceType = !parameter.isOptional &&
            (parameter.view?.declared ?: parameter.type).isCSharpReferenceType(),
        // C# can pass `null!` where a `string` is declared; the generic renderers read a non-null
        // one through the guard, the spelling [callArgument] gives a hand-built call site.
        nativeArgumentExpression = if (parameter.view == null && parameter.type == BridgeType.String) {
          nonNullStringOrThrow(parameter.csharpName)
        } else {
          null
        },
        defaultValue = when {
          parameter.default?.omittable != true -> null
          parameter.isOptional -> "default"
          else -> "null"
        },
        abiName = parameter.name.csharpParameterName().takeIf { name -> name != parameter.csharpName },
      )
    }

  /**
   * ADR-164: an `Optional<T>` parameter's value, read once into a local named after the parameter
   * so every existing prelude, argument and cleanup works on it unchanged, and its `IsSet` slot
   * argument. The local is declared before any `try`, since reading `.Value` cannot fail. Its name
   * is the planner's [ForwardPublicParameter.optionalLocal], so a sibling user parameter spelled
   * `limitValue` keeps its name and the local moves.
   */
  private fun ForwardPublicParameter.optionalValue(): ForwardPublicParameter =
    copy(name = optionalLocal, default = null)

  private fun ForwardPublicParameter.optionalPrelude(): List<ForwardCirHandleStep> {
    fun step(local: String): ForwardCirHandleStep =
      ForwardCirHandleStep(flat = local, declarations = listOf(local), statement = "")
    val optional: ForwardCirHandleStep? =
      step("var ${optionalValue().csharpName} = $csharpName.Value;").takeIf { isOptional }
    val view: ForwardValueClassView = view ?: return listOfNotNull(optional)
    // A `default(V)` receiver is refused without a `nameof`: the caller passed no such parameter.
    val named: String? = csharpName.takeIf { it != VALUE_CLASS_SELF }
    // An `Optional<V?>` unwraps the value it carries, read into its local first.
    val source: String = if (isOptional) optionalValue().csharpName else csharpName
    return listOfNotNull(
      optional,
      step("var ${viewValue().csharpName} = ${view.csharpUnwrap(source, named)};"),
    )
  }

  /** ADR-164: [parameters] as the preludes and cleanups see them, each `Optional<T>` unwrapped. */
  private fun List<ForwardPublicParameter>.unwrapped(): List<ForwardPublicParameter> =
    map { parameter ->
      when {
        parameter.view != null -> parameter.viewValue()
        parameter.isOptional -> parameter.optionalValue()
        else -> parameter
      }
    }

  /**
   * ADR-235: a WIRE value class parameter's underlying, read once into a local beside it so every
   * prelude, argument and cleanup of the underlying works on it unchanged, as ADR-164's
   * `Optional<T>` local does.
   */
  private fun ForwardPublicParameter.viewValue(): ForwardPublicParameter =
    copy(name = "${name}Underlying", csharpLabel = null, view = null)

  /** ADR-164: an `Optional<T>` never passes straight through, whatever its inner type. */
  private fun ForwardPublicParameter.isTrivialInput(): Boolean =
    view == null && !isOptional && type.isTrivialInput()

  /** ADR-164: the call arguments of [parameter], led by the `IsSet` slot when it is optional. */
  private fun ForwardCallablePlan.inputArguments(parameter: ForwardPublicParameter): List<String> =
    when (parameter.default?.encoding) {
      // The value crosses from its unwrapped local, but a guard on it names what the caller wrote.
      ForwardDefaultEncoding.OPTIONAL -> listOf("${parameter.csharpName}.HasValue") +
          callArgument(parameter.optionalValue(), named = parameter.csharpName)
      // Unset, the callback's own slots still carry the static thunk and a zero ctx.
      ForwardDefaultEncoding.PRESENCE ->
        listOf("${parameter.csharpName} is not null") + callArgument(parameter)

      else ->
        if (parameter.view != null) callArgument(parameter.viewValue(), named = parameter.csharpName)
        else callArgument(parameter)
    }

  /** The DllImport-only native parameter list: every native ABI IN parameter in [nativeParameters]
   * (already positioned correctly by the planner, including any nullable-primitive fan-out),
   * rendered at its wire type for both `type` and `nativeType` since DllImport declarations never
   * need a public/native distinction of their own — except a nullable String, whose wire type
   * (`STRING`) carries no nullability of its own: the DllImport parameter must be annotated
   * `string?` too, or passing the (correctly nullable) public value into it is a CS8604 under
   * nullable-reference analysis, even though the underlying marshaling is identical either way.
   */
  private fun ForwardCallablePlan.nativeInCirParameters(
    nativeParameters: List<ForwardAbiParameter>,
  ): List<CirParameter> = nativeParameters
    .filter { parameter -> parameter.direction == ForwardAbiDirection.IN }
    .map { native -> CirParameter(native.csharpName, native.nativeCsharpType()) }

  // ADR-077 sub-items 3/4 / ADR-106: the nullable-string-wire rule lives in `isNullableStringWire`,
  // shared with the property route's receiver import (ADR-132 2026-09-20) rather than copied.
  // ADR-187: a wrapper-handle slot is typed as the owned handle, so the call keeps it alive.
  private fun ForwardAbiParameter.nativeCsharpType(): String = when {
    transfer.type.isNullableStringWire() -> "string?"
    transfer.type.isKotlinHandleWire() -> KOTLIN_HANDLE
    else -> wireType.csharpType()
  }

  /** A parameter shape whose native ABI representation is identical to its public C# type — no
   * cast, fan-out, or prelude/cleanup statement required at the call site, so it can still flow
   * through the pre-existing generic (non-custom-body) rendering paths.
   */
  private fun BridgeType.isTrivialInput(): Boolean = when (this) {
    // A non-null `String` stays trivial: its null guard rides the parameter itself
    // (`CirParameter.nativeArgumentExpression`, set by [publicParameters]), so the generic
    // renderers write it and the member keeps its shipped layout.
    is BridgeType.Primitive, BridgeType.Char, BridgeType.String -> true
    is BridgeType.Nullable -> type == BridgeType.String
    BridgeType.Unit,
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
    is BridgeType.TypeParameter,
      -> false
  }

  /** The call-site argument(s) for one public parameter. Every shape contributes exactly one
   * argument except a nullable primitive, which contributes two (`x.HasValue`,
   * `x.GetValueOrDefault()`) matching the planner's adjacent native fan-out. A collection
   * parameter's argument is the local handle variable built by [collectionPrelude], not the
   * parameter itself.
   *
   * [named] is the public parameter a thrown `ArgumentException` reports through `nameof`. It is
   * [parameter] itself except for an `Optional<T>`, whose value is read from its
   * [ForwardPublicParameter.optionalLocal] while the caller only ever wrote the parameter.
   */
  private fun ForwardCallablePlan.callArgument(
    parameter: ForwardPublicParameter,
    named: String = parameter.csharpName,
  ): List<String> =
    when (val type = parameter.type) {
      is BridgeType.Primitive, BridgeType.Char -> listOf(parameter.csharpName)
      // C# can pass `null!` where a `string` is declared; the read refuses it before it crosses.
      BridgeType.String -> listOf(nonNullStringOrThrow(parameter.csharpName, named))
      // ADR-106: the default "D" format is the lowercase hex-dash text `Uuid.parse` reads. Never
      // pass a format string here: "N" would still parse, "B"/"P"/"X" would not.
      BridgeType.Uuid -> listOf("${parameter.csharpName}.ToString()")
      // ADR-201: the managed type name and message, joined the way ADR-161 joins them.
      is BridgeType.Throwable ->
        listOf(managedExceptionTextCs(parameter.csharpName, nullable = false))
      is BridgeType.Enum -> listOf("(int)${parameter.csharpName}")
      // ADR-076: UtcTicks is load-bearing (verified) -- a consumer holding a non-UTC
      // DateTimeOffset must not send its wall-clock ticks.
      BridgeType.Instant -> listOf("${parameter.csharpName}.UtcTicks")
      // ADR-103: TimeSpan has one tick domain, so the plain `.Ticks` is unambiguous.
      BridgeType.Duration -> listOf("${parameter.csharpName}.Ticks")
      is BridgeType.ObjectHandle -> listOf("${parameter.csharpName}._handle")
      // ADR-242: the transient instance [dataValuePrelude] minted; [dataValueCleanup] releases it.
      is BridgeType.DataValue -> listOf("${parameter.csharpLocal}Handle!")
      // ADR-147: the box [typeParameterPrelude] minted; the `finally` disposes it when owned.
      is BridgeType.TypeParameter -> listOf("${parameter.csharpLocal}Box")
      // ADR-040 sub-decision B: an interface-typed parameter's public static type is `IFoo`, which
      // does not carry `._handle` (that is only true of the generated `Foo` backing class). The
      // one shared reflective helper extracts it regardless of which concrete type implements
      // `IFoo`, and throws NotSupportedException for a C#-implemented (non-Kotlin-backed) one.
      // ADR-084 stage 3: the extraction moved into the prelude, because a C#-implemented value
      // mints a transfer handle that [interfaceCleanup] disposes once the crossing is done.
      is BridgeType.Interface -> listOf("${parameter.csharpLocal}Handle")
      // ADR-088: the transfer GCHandle allocated by [boundInterfacePrelude]. No `HandleOf`
      // reflection here: a bound interface's implementations are ordinary managed objects on this
      // side, Kotlin-backed or not, so the handle is simply an alloc over whatever came in.
      is BridgeType.BoundInterface -> listOf("${parameter.csharpLocal}Handle")
      is BridgeType.Collection -> listOf("${parameter.csharpLocal}Handle")
      // ADR-151: the handle [bytesPrelude] minted with `NugetMarshal.CreateBytes`.
      BridgeType.ByteArray -> listOf("${parameter.csharpLocal}Handle")
      // ADR-160: the two-slot ADR-102 pair -- the link-time thunk address, then the ADR-161 table
      // key [forwardCallbackPrelude] registered the managed delegate under.
      is BridgeType.Callback -> forwardCallbackArguments(parameter.csharpLocal, type)
      // ADR-210: the Begin and End thunk addresses and the key minted for the delegate, then (once
      // per export) the three release thunks. The key is the local [asyncPrelude] registered into:
      // C# owns it until the call returns, the Kotlin holder from then on.
      is BridgeType.AsyncCallback, is BridgeType.FlowSource -> forwardAsyncArguments(
        type,
        "${parameter.csharpLocal}AsyncKey",
        requireNotNull(parameter.asyncSlots),
      )
      // ADR-077: the generated `readonly record struct` capitalizes the Kotlin underlying
      // property (`value` -> `Value`, CirClassTranslator); the unwrapped value is lowered to its
      // wire form per underlying (sub-item 4), and Kotlin re-wraps it on the other side.
      is BridgeType.ValueClass -> {
        // A String or handle underlying refuses `default(V)` in the unwrap itself.
        // ADR-220: a member's own `T` inside a generic value class, the box the prelude minted.
        if (type.ownTypeParameterUnderlying() != null) return listOf("${parameter.csharpLocal}Box")
        // ADR-226: a nullable primitive underlying crosses as its own has-value pair.
        if (type.underlying.isNullablePrimitive()) {
          val prop: String = type.underlyingPropertyName.replaceFirstChar { it.uppercase() }
          val name: String = parameter.csharpName
          return listOf("$name.$prop.HasValue", "$name.$prop.GetValueOrDefault()")
        }
        val unwrapped: String = type.underlyingCs(parameter.csharpName, named)
        listOf(
          when (type.underlying) {
            is BridgeType.Enum -> "(int)$unwrapped"
            is BridgeType.ObjectHandle -> "$unwrapped._handle"
            // ADR-242: the transient instance [dataValuePrelude] minted from the struct.
            is BridgeType.DataValue -> "${parameter.csharpLocal}Handle!.DangerousGetHandle()"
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
              -> unwrapped
          }
        )
      }

      is BridgeType.Nullable -> when (val inner = type.type) {
        BridgeType.String -> listOf(parameter.csharpName)
        // ADR-106: `Guid?` -- a null stays a null string, so the wire's null pointer is the null.
        BridgeType.Uuid -> listOf("${parameter.csharpName}?.ToString()")
        // ADR-201: a C# null crosses as the null string pointer.
        is BridgeType.Throwable ->
          listOf(managedExceptionTextCs(parameter.csharpName, nullable = true))
        is BridgeType.ObjectHandle ->
          listOf("${parameter.csharpName}?._handle ?? NugetKotlinHandle.Null")
        is BridgeType.DataValue ->
          listOf("${parameter.csharpLocal}Handle ?? NugetKotlinHandle.Null")
        is BridgeType.Interface -> listOf("${parameter.csharpLocal}Handle")
        // ADR-083/147: `Wrap<T>` already maps a null to `IntPtr.Zero`, so `T?` needs no guard.
        is BridgeType.TypeParameter -> listOf("${parameter.csharpLocal}Box")

        // ADR-098 amendment (boundary nullability part C): `char?` contributes the identical pair;
        // the value half stays a `char`, so the by-value slot keeps ADR-098's U2 marshalling.
        is BridgeType.Primitive, BridgeType.Char -> listOf(
          "${parameter.csharpName}.HasValue", "${parameter.csharpName}.GetValueOrDefault()",
        )
        // ADR-080: same HasValue/GetValueOrDefault pair, the value half lowered to the ordinal.
        is BridgeType.Enum -> listOf(
          "${parameter.csharpName}.HasValue", "(int)${parameter.csharpName}.GetValueOrDefault()",
        )

        // ADR-076: same HasValue/GetValueOrDefault pair as the nullable Primitive case above,
        // with the ticks conversion applied to the value half.
        BridgeType.Instant -> listOf(
          "${parameter.csharpName}.HasValue",
          "${parameter.csharpName}.GetValueOrDefault().UtcTicks",
        )

        // ADR-103: the same pair, the value half lowered to TimeSpan ticks.
        BridgeType.Duration -> listOf(
          "${parameter.csharpName}.HasValue", "${parameter.csharpName}.GetValueOrDefault().Ticks",
        )

        // ADR-075: a nullable collection *parameter* (e.g. a data class's `notes: List<String>?`
        // constructor parameter) shares [ForwardPropertyPlan]'s setter route exactly: the local
        // handle variable [collectionPrelude] built already folds the null check in, so the call
        // argument itself is unconditional either way.
        is BridgeType.Collection -> listOf("${parameter.csharpLocal}Handle")
        // ADR-151: the prelude folds the null into `IntPtr.Zero`, same as the collection arm.
        BridgeType.ByteArray -> listOf("${parameter.csharpLocal}Handle")
        // ADR-077 sub-items 3/4: null propagation into the pointer-shaped marshalling; a C# null
        // ships the null pointer (null string reference, or IntPtr.Zero for a handle underlying).
        // ADR-079: a Primitive/Enum underlying has no null pointer, so it contributes the same
        // HasValue/GetValueOrDefault pair as the nullable Primitive case above, with the value
        // half unwrapped to the underlying. `GetValueOrDefault()` on an empty Nullable<Dosage>
        // yields `default(Dosage)` (the validating constructor is bypassed), and Kotlin never
        // reads that dead value because HasValue is false.
        is BridgeType.ValueClass -> {
          if (inner.underlying.isHasValueUnderlying()) {
            val unwrapped =
              inner.csharpUnderlyingAccess("${parameter.csharpName}.GetValueOrDefault()")
            listOf(
              "${parameter.csharpName}.HasValue",
              if (inner.underlying is BridgeType.Enum) "(int)$unwrapped" else unwrapped,
            )
          } else if (inner.hasNullDefault()) {
            // A null stays the null pointer; a PRESENT `default(V)` is refused, since `?.` would
            // read its null underlying as "no value" and hand Kotlin a null it was never given.
            val name: String = parameter.csharpName
            val present: String = inner.underlyingCs("$name.Value", named)
            listOf(
              if (inner.underlying is BridgeType.DataValue) {
                "${parameter.csharpLocal}Handle?.DangerousGetHandle() ?? IntPtr.Zero"
              } else if (inner.underlying is BridgeType.ObjectHandle) {
                "$name.HasValue ? $present._handle : NugetKotlinHandle.Null"
              } else {
                "$name.HasValue ? $present : null"
              }
            )
          } else {
            listOf(inner.csharpUnderlyingAccess(parameter.csharpName, nullable = true))
          }
        }

        // ADR-238: the transfer GCHandle [boundInterfacePrelude] allocated, or the null pointer.
        is BridgeType.BoundInterface -> listOf("${parameter.csharpLocal}Handle")

        // ADR-245 decision 10: a null delegate is the null handle.
        is BridgeType.ReturnedLambda ->
          listOf(inner.csharpDelegateHandle(parameter.csharpName, nullable = true))

        BridgeType.Unit,
        is BridgeType.Nullable,
        is BridgeType.Callback,
        is BridgeType.AsyncCallback,
        is BridgeType.FlowSource,
        is BridgeType.SpecializedProtocol,
        is BridgeType.RawKSType,
        is BridgeType.Unsupported,
        is BridgeType.RawCollection,
          -> error("Forward CIR plan projection has no call argument for nullable $inner")
      }

      // ADR-245 decision 10: the Kotlin function minted over a WinRT delegate, the only
      // `ReturnedLambda` the planner admits at a parameter. Its temporary wrapper owns the handle
      // for the call; Kotlin's adapter keeps the function after it.
      is BridgeType.ReturnedLambda ->
        listOf(type.csharpDelegateHandle(parameter.csharpName, nullable = false, named = named))

      BridgeType.Unit,
      is BridgeType.SpecializedProtocol,
      is BridgeType.RawKSType,
      is BridgeType.Unsupported,
      is BridgeType.RawCollection,
        -> error("Forward CIR plan projection has no call argument for $type")
    }

  /** [type] with one `Nullable` layer removed only when it wraps a `Collection`, alongside
   *  whether that layer was present — the same collection factory/dispose call applies either
   *  way, but a nullable source value needs the `!= null ? ... : IntPtr.Zero` guard around it. */
  private fun BridgeType.asNullableAwareCollection(): Pair<BridgeType.Collection, Boolean>? =
    when (this) {
      is BridgeType.Collection -> this to false
      is BridgeType.Nullable -> (type as? BridgeType.Collection)?.let { it to true }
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

  /**
   * ADR-151: a `byte[]` argument crosses as one Kotlin-side handle, minted before the call by
   * `NugetMarshal.CreateBytes` (one `nuget_bytes_create` P/Invoke that copies the pinned managed
   * array) and disposed by [bytesCleanup] after it. `byte[]?` folds the null into `IntPtr.Zero`,
   * exactly as [collectionPrelude] does.
   */
  /**
   * ADR-160: the managed delegate plus its ADR-161 table key, declared before the `try` so
   * [callbackCleanup]'s `finally` can remove the key on every exit path (including a Kotlin
   * exception rethrown by the error check, which is exactly the leak the ADR-099 handle scope was
   * built for). Removing it on exit is also what makes a call that outlives this frame a lookup
   * MISS.
   */
  private fun ForwardCallablePlan.callbackPrelude(
    parameter: ForwardPublicParameter,
  ): ForwardCirHandleStep? {
    val type: BridgeType.Callback = parameter.type as? BridgeType.Callback ?: return null
    return forwardCallbackPrelude(
      parameter.csharpName, type,
      omittable = parameter.default?.encoding == ForwardDefaultEncoding.PRESENCE,
      local = parameter.csharpLocal,
    )
  }

  /**
   * A non-omittable callback is required: C# `null` has no Kotlin meaning, and left unchecked it
   * registers and surfaces as a `NullReferenceException` rethrown from inside the callback. The
   * guard leads the whole prelude (a declaration, so it lands before the `try` and before any
   * other parameter's handle is minted); an exception there leaves nothing to clean up. A
   * defaulted (ADR-164) lambda keeps `null` as "unset" under every encoding and takes no guard.
   */
  private fun callbackNullGuard(parameter: ForwardPublicParameter): ForwardCirHandleStep? {
    if (parameter.type !is BridgeType.Callback) return null
    if (parameter.default != null) return null
    val guard = "ArgumentNullException.ThrowIfNull(${parameter.csharpName});"
    return ForwardCirHandleStep(flat = guard, declarations = listOf(guard), statement = "")
  }

  /**
   * ADR-210: the guarded span that owns a suspend lambda's key until the native call returns. The
   * registration is a statement inside the `try`, the hand-over the statement after the call, and
   * [asyncCleanup]'s `finally` unregisters whatever was not handed over.
   */
  private fun asyncPrelude(parameter: ForwardPublicParameter): ForwardCirHandleStep? {
    if (parameter.type.asyncKind() == null) return null
    return forwardAsyncPrelude(
      parameter.csharpName, parameter.type, "${parameter.csharpLocal}AsyncKey",
    )
  }

  private fun asyncCleanup(parameter: ForwardPublicParameter): String? {
    if (parameter.type.asyncKind() == null) return null
    return forwardAsyncCallbackCleanup("${parameter.csharpLocal}AsyncKey")
  }

  private fun ForwardCallablePlan.callbackCleanup(parameter: ForwardPublicParameter): String? {
    if (parameter.type !is BridgeType.Callback) return null
    return forwardCallbackCleanup(parameter.csharpLocal)
  }

  /**
   * ADR-242: a value parameter mints a transient Kotlin instance from its components for the call,
   * the Kotlin half reading it exactly as it reads any handle. [dataValueCleanup] releases it.
   */
  private fun dataValuePrelude(parameter: ForwardPublicParameter): ForwardCirHandleStep? {
    val nullable: Boolean = parameter.type is BridgeType.Nullable
    val name: String = parameter.csharpName
    val local: String = parameter.csharpLocal
    val inner: BridgeType = parameter.type.unwrapNullable()
    val minted: String = when {
      inner is BridgeType.DataValue -> if (nullable) "$name?.NugetMint()" else "$name.NugetMint()"
      // A value class over a value: the struct holds the C# value, minted from its underlying.
      inner.isValueClassOverDataValue() -> {
        val valueClass = inner as BridgeType.ValueClass
        if (nullable) {
          "$name.HasValue ? ${valueClass.underlyingCs("$name.Value", name)}.NugetMint() : null"
        } else {
          "${valueClass.underlyingCs(name, name)}.NugetMint()"
        }
      }
      else -> return null
    }
    return ForwardCirHandleStep(
      flat = "NugetKotlinHandle? ${local}Handle = $minted;",
      declarations = listOf("NugetKotlinHandle? ${local}Handle = null;"),
      statement = "${local}Handle = $minted;",
    )
  }

  private fun dataValueCleanup(parameter: ForwardPublicParameter): String? {
    val inner: BridgeType = parameter.type.unwrapNullable()
    if (inner !is BridgeType.DataValue && !inner.isValueClassOverDataValue()) return null
    return "${parameter.csharpLocal}Handle?.Dispose();"
  }

  private fun ForwardCallablePlan.bytesPrelude(
    parameter: ForwardPublicParameter,
  ): ForwardCirHandleStep? {
    if (parameter.type.unwrapNullable() != BridgeType.ByteArray) return null
    val nullable: Boolean = parameter.type is BridgeType.Nullable
    val name: String = parameter.csharpName
    val local: String = parameter.csharpLocal
    val value: String = if (nullable) {
      "$name != null ? NugetMarshal.CreateBytes($name) : IntPtr.Zero"
    } else {
      "NugetMarshal.CreateBytes($name)"
    }
    return ForwardCirHandleStep(
      flat = "IntPtr ${local}Handle = $value;",
      declarations = listOf("IntPtr ${local}Handle = IntPtr.Zero;"),
      statement = "${local}Handle = $value;",
    )
  }

  /** ADR-151: the mirror of [collectionCleanup], with the same unconditional zero guard (the
   *  `finally` is reached by a throw from the mint itself, and `nuget_dispose` is not
   *  null-safe). */
  private fun ForwardCallablePlan.bytesCleanup(parameter: ForwardPublicParameter): String? {
    if (parameter.type.unwrapNullable() != BridgeType.ByteArray) return null
    return "if (${parameter.csharpLocal}Handle != IntPtr.Zero) { " +
        "NugetBytesNative.Dispose(${parameter.csharpLocal}Handle); }"
  }

  private fun ForwardCallablePlan.collectionPrelude(
    parameter: ForwardPublicParameter,
    // The public parameter a refused null element is reported against (`nameof`): [parameter]
    // itself except for an `Optional<T>`, read from its unwrapped local.
    named: String = parameter.csharpName,
  ): ForwardCirHandleStep? {
    val (type, nullable) = parameter.type.asNullableAwareCollection() ?: return null
    val factory: String = when (type.kind) {
      CollectionKind.LIST, CollectionKind.MUTABLE_LIST -> "CreateList"
      CollectionKind.MAP, CollectionKind.MUTABLE_MAP -> "CreateMap"
      CollectionKind.SET, CollectionKind.MUTABLE_SET -> "CreateSet"
    }
    // ADR-081: a value-class component is projected to its underlying per element before boxing.
    val source: String =
      collectionCreateArgument(parameter.csharpName, type, root = named) { it.csharpType() }
    val value: String = if (nullable) {
      "${parameter.csharpName} != null ? NugetMarshal.$factory($source) : IntPtr.Zero"
    } else {
      "NugetMarshal.$factory($source)"
    }
    return ForwardCirHandleStep(
      flat = "IntPtr ${parameter.csharpLocal}Handle = $value;",
      declarations = listOf("IntPtr ${parameter.csharpLocal}Handle = IntPtr.Zero;"),
      statement = "${parameter.csharpLocal}Handle = $value;",
    )
  }

  /**
   * ADR-084 stage 3: an interface-typed argument is extracted before the call, reporting whether
   * `HandleOf` *minted* a bridge transfer handle (a C#-implemented object) or read a Kotlin-backed
   * wrapper's own `_handle`.
   */
  private fun ForwardCallablePlan.interfacePrelude(
    parameter: ForwardPublicParameter,
  ): ForwardCirHandleStep? {
    val nullable: Boolean = parameter.type is BridgeType.Nullable
    if (!parameter.type.isInterfaceInput()) return null
    // ADR-222: a generic interface names its own `NugetBridge` entry, which infers `T` from the
    // parameter's declared `IKeepsake<T>` type; a null guard stands in for `HandleOfOrZero`.
    val entry: String? = (parameter.type.unwrapNullable() as BridgeType.Interface).bridgeEntry
    if (entry != null) {
      val name: String = parameter.csharpName
      val local: String = parameter.csharpLocal
      val mint: String = if (nullable) {
        "$name is null ? IntPtr.Zero : $entry($name, out ${local}Owned)"
      } else {
        "$entry($name, out ${local}Owned)"
      }
      return ForwardCirHandleStep(
        flat = "bool ${local}Owned = false; IntPtr ${local}Handle = $mint;",
        declarations = listOf(
          "IntPtr ${local}Handle = IntPtr.Zero;",
          "bool ${local}Owned = false;",
        ),
        statement = "${local}Handle = $mint;",
      )
    }
    val helper: String = if (nullable) "HandleOfOrZero" else "HandleOf"
    return ForwardCirHandleStep(
      flat = "IntPtr ${parameter.csharpLocal}Handle = " +
          "NugetMarshal.$helper(${parameter.csharpName}, out bool ${parameter.csharpLocal}Owned);",
      declarations = listOf(
        "IntPtr ${parameter.csharpLocal}Handle = IntPtr.Zero;",
        "bool ${parameter.csharpLocal}Owned = false;",
      ),
      statement = "${parameter.csharpLocal}Handle = " +
          "NugetMarshal.$helper(${parameter.csharpName}, out ${parameter.csharpLocal}Owned);",
    )
  }

  /**
   * The transfer handle was only ever a vehicle for the crossing: Kotlin has taken its own
   * reference to the bridge by now, and holding this StableRef would root the bridge forever
   * (which is what stops the ADR-084 facet 4 cleaner from ever running). A wrapper's `_handle` is
   * owned by that wrapper and is never disposed here.
   */
  private fun ForwardCallablePlan.interfaceCleanup(parameter: ForwardPublicParameter): String? {
    if (!parameter.type.isInterfaceInput()) return null
    // ADR-135: the same zero guard `collectionCleanup` carries, for the same reason. This
    // `finally` is also reached by a throw from the mint itself, where the handle is still Zero,
    // and `nuget_dispose` is not null-safe.
    // ADR-187: a borrowed handle is the wrapper's raw `Handle`, so the wrapper is kept alive past
    // the call that read it.
    return "if (${parameter.csharpLocal}Owned && ${parameter.csharpLocal}Handle != IntPtr.Zero) " +
        "{ NugetMarshal.Dispose(${parameter.csharpLocal}Handle); } GC.KeepAlive(${parameter.csharpName});"
  }

  /** ADR-147: a `T` argument's box, the shared [forwardCirTypeParameterBox]. */
  private fun ForwardCallablePlan.typeParameterPrelude(
    parameter: ForwardPublicParameter,
  ): ForwardCirHandleStep? =
    forwardCirTypeParameterBox(parameter.type, parameter.csharpName, parameter.csharpLocal)
      ?: valueClassTypeParameterBox(parameter)

  /** ADR-220: the box of a member's own `T` inside a generic value class, read off `.Value`. */
  private fun valueClassTypeParameterBox(parameter: ForwardPublicParameter): ForwardCirHandleStep? {
    val type: BridgeType.ValueClass = parameter.type as? BridgeType.ValueClass ?: return null
    if (type.ownTypeParameterUnderlying() == null) return null
    val unwrapped: String = type.underlyingCs(parameter.csharpName, parameter.csharpName)
    return forwardCirTypeParameterBox(type.underlying, unwrapped, parameter.csharpLocal)
  }

  /** ADR-099/147: the shared [forwardCirTypeParameterCleanup]. */
  private fun ForwardCallablePlan.typeParameterCleanup(parameter: ForwardPublicParameter): String? =
    forwardCirTypeParameterCleanup(parameter.type, parameter.csharpName, parameter.csharpLocal)
      ?: (parameter.type as? BridgeType.ValueClass)
        ?.takeIf { type -> type.ownTypeParameterUnderlying() != null }
        ?.let { type ->
          forwardCirTypeParameterCleanup(
            type.underlying,
            parameter.csharpName,
            parameter.csharpLocal,
          )
        }

  /**
   * ADR-088: a bound C# interface argument crosses as a fresh transfer GCHandle the RECEIVING side
   * owns once the native call has it: Kotlin's `nuget{Iface}Value` either frees the handle itself
   * (token-probe hit) or hands it to the ADR-070 wrapper's cleaner, so freeing it after the call
   * would double-free.
   *
   * ADR-245 decision 4 (the throwing sibling): until then it is C#'s. A later argument's
   * conversion can throw first (`name ?? throw` sits inside the call expression), so the local is
   * hoisted, zeroed the moment the call returns ([ForwardCirHandleStep.afterCall], ADR-210's
   * hand-over) and freed in the `finally` ([boundInterfaceCleanup]) only while still non-zero.
   * Zeroing after the call, not a `sent` flag set before it: the inline guards throw from inside
   * the call statement, after any "before the call" line has run.
   */
  private fun ForwardCallablePlan.boundInterfacePrelude(
    parameter: ForwardPublicParameter,
  ): ForwardCirHandleStep? {
    val type: BridgeType = parameter.type
    val bound: BridgeType.BoundInterface =
      type.unwrapNullable() as? BridgeType.BoundInterface ?: return null
    val nullable: Boolean = type is BridgeType.Nullable
    val name: String = parameter.csharpName
    // ADR-238: a null `IFeedable?` ships the null pointer and allocates nothing.
    val built: String = if (nullable) {
      bound.wire.csharpGiveNullable(name) { alloc -> "$name != null ? $alloc : IntPtr.Zero" }
    } else {
      bound.wire.csharpGive(name)
    }
    val handle = "${parameter.csharpLocal}Handle"
    return ForwardCirHandleStep(
      flat = "IntPtr $handle = $built;",
      declarations = listOf("IntPtr $handle = IntPtr.Zero;"),
      statement = "$handle = $built;",
      afterCall = "$handle = IntPtr.Zero;",
    )
  }

  /** ADR-245 decision 4: [boundInterfacePrelude]'s handle, freed only if Kotlin never got it. */
  private fun boundInterfaceCleanup(parameter: ForwardPublicParameter): String? {
    val bound: BridgeType.BoundInterface =
      parameter.type.unwrapNullable() as? BridgeType.BoundInterface ?: return null
    return bound.wire.csharpReleaseUnsent("${parameter.csharpLocal}Handle")
  }

  // ADR-073: load-bearing, not cosmetic. All three Dispose members bind to the same
  // `nuget_dispose` entry point, so emitting NugetListNative.Dispose for a map/set handle would be
  // *runtime*-correct, but a callable whose only collection is a Map/Set never causes
  // NugetMapNative/NugetSetNative to be tracked as needed for List, so NugetListNative is never
  // emitted at all, and the mismatched call is a CS0103 compile error, not a runtime bug.
  private fun ForwardCallablePlan.collectionCleanup(parameter: ForwardPublicParameter): String? {
    val (type, _) = parameter.type.asNullableAwareCollection() ?: return null
    val native: String = when (type.kind) {
      CollectionKind.LIST, CollectionKind.MUTABLE_LIST -> "NugetListNative"
      CollectionKind.MAP, CollectionKind.MUTABLE_MAP -> "NugetMapNative"
      CollectionKind.SET, CollectionKind.MUTABLE_SET -> "NugetSetNative"
    }
    // ADR-075: a null source value never built a handle above (it stayed IntPtr.Zero), and
    // `nuget_dispose`'s `handle.asStableRef<Any>().dispose()` is not null-safe. ROADMAP:130: the
    // guard is now unconditional rather than keyed on [nullable], because this runs in a `finally`
    // that a throw *from the creation itself* also reaches, where any handle is still Zero.
    return "if (${parameter.csharpLocal}Handle != IntPtr.Zero) { " +
        "$native.Dispose(${parameter.csharpLocal}Handle); }"
  }

  // ADR-069: default P/Invoke `out bool` marshalling reads 4 bytes; Kotlin's `BooleanVar` writes 1
  // (`putByte`). Every `out`-parameter Boolean nullable-result slot needs this on the DllImport
  // *declaration*; the call-site local variable declaration ([nativeOutParameters]) needs no
  // attribute (MarshalAs is a declaration-only concern).
  private fun outParameterMarshalPrefix(type: BridgeType): String =
    if (type == BridgeType.Primitive(PrimitiveKind.BOOLEAN)) {
      "[MarshalAs(UnmanagedType.I1)] "
    } else {
      ""
    }

  private fun ForwardCallablePlan.nativeOutParameters(nativeCall: ForwardNativeCall): List<String> =
    nativeCall.parameters
      .filter { parameter -> parameter != errorSlot && parameter.direction == ForwardAbiDirection.OUT }
      .map { parameter -> "out ${parameter.transfer.type.csharpType()} ${parameter.csharpName}" }

  private fun ForwardCallablePlan.nativeOutDeclarationParameters(
    nativeCall: ForwardNativeCall,
  ): List<String> = nativeCall.parameters
    .filter { parameter ->
      parameter != errorSlot && parameter.direction == ForwardAbiDirection.OUT
    }
    .map { parameter ->
      val marshal: String = outParameterMarshalPrefix(parameter.transfer.type)
      "${marshal}out ${parameter.transfer.type.csharpType()} ${parameter.csharpName}"
    }

  private fun ForwardCallablePlan.nativeOutCirParameters(
    nativeCall: ForwardNativeCall,
  ): List<CirParameter> = nativeCall.parameters
    .filter { parameter -> parameter != errorSlot && parameter.direction == ForwardAbiDirection.OUT }
    .map { parameter ->
      val type: String = parameter.transfer.type.csharpType()
      val marshal: String = outParameterMarshalPrefix(parameter.transfer.type)
      CirParameter(parameter.csharpName, type, "${marshal}out $type")
    }

  private fun ForwardCallablePlan.resultProjection(
    nativeName: String,
    parameters: List<ForwardPublicParameter>,
    receiverArgument: String? = null,
    forceCustomBody: Boolean = false,
    // Set for the `TryX` twin's body: the error check and every exit take the Try spelling.
    tryNames: CirTryNames? = null,
    // Issue #610: a direct return C# cannot implement or override, spelled `KotlinList<E>` for an
    // owned handle list ([forwardReturnCsharpType]).
    narrowsReturn: Boolean = false,
  ): CirResultProjection {
    val nativeCall: ForwardNativeCall = singleNativeImport()
    val exit = CirBodyExit(tryNames, publicSignature.resultView)
    val prelude: List<ForwardCirHandleStep> =
      parameters.mapNotNull { parameter -> callbackNullGuard(parameter) } +
          parameters.flatMap { parameter -> parameter.optionalPrelude() } +
          parameters.unwrapped().zip(parameters).mapNotNull { (parameter, declared) ->
            dataValuePrelude(parameter)
              ?: bytesPrelude(parameter)
              ?: collectionPrelude(parameter, named = declared.csharpName)
              ?: interfacePrelude(parameter)
              ?: boundInterfacePrelude(parameter)
              ?: typeParameterPrelude(parameter)
              ?: callbackPrelude(parameter)
              ?: asyncPrelude(parameter)
          }
    val cleanup: List<String> =
      parameters.unwrapped().mapNotNull { parameter ->
        dataValueCleanup(parameter)
          ?: bytesCleanup(parameter)
          ?: collectionCleanup(parameter)
          ?: interfaceCleanup(parameter)
          ?: boundInterfaceCleanup(parameter)
          ?: typeParameterCleanup(parameter)
          ?: callbackCleanup(parameter)
          ?: asyncCleanup(parameter)
      }
    val argumentList: List<String> =
      listOfNotNull(receiverArgument) + parameters.flatMap { parameter -> inputArguments(parameter) }
    val callArguments: String = (argumentList + nativeOutParameters(nativeCall) + "out IntPtr error").joinToString(", ")
    // A `Result`-unwrapping export carries the failure flag, an out slot the generic pass-through
    // renderer would not pass, so both of its C# members take a hand-built body.
    val result: BridgeType = publicSignature.result
    // ADR-216 (second amendment): the body fills every open slot its signature mentions, so a
    // filling member always takes a custom body.
    val fills: String =
      (result.openSlotsBeneath() + parameters.flatMap { it.type.openSlotsBeneath() }).fills()
    val needsCustomParams: Boolean = forceCustomBody || fills.isNotEmpty() ||
        invocation.unwrapsKotlinResult ||
        // ADR-235: a WIRE value class result is wrapped in its struct by a custom body.
        publicSignature.resultView != null ||
        parameters.any { parameter -> !parameter.isTrivialInput() }
    val projection: CirResultProjection = when (result) {
      is BridgeType.ObjectHandle -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "IntPtr",
        body = checkedPointerBody(
          nativeName, callArguments, exit.returning(result.handleReconstruction()), prelude,
          cleanup, exit,
        ),
      )
      is BridgeType.DataValue -> CirResultProjection(
        returnType = result.handle.csharpType(),
        nativeReturnType = "IntPtr",
        body = checkedPointerBody(
          nativeName, callArguments, exit.returning(result.handle.handleReconstruction()), prelude,
          cleanup, exit,
        ),
      )

      // ADR-147: `FromHandle<T>` reads the box back and disposes it, the same decode the generic
      // property getter has always used.
      is BridgeType.TypeParameter -> CirResultProjection(
        returnType = result.name,
        nativeReturnType = "IntPtr",
        body = checkedPointerBody(
          nativeName,
          callArguments,
          exit.returning("NugetMarshal.FromHandle<${result.name}>(nativeResult)"),
          prelude,
          cleanup,
          exit,
        ),
      )

      // ADR-239: the OWNED lambda handle becomes ADR-012's `KotlinFunc<...>` (or sibling), and the
      // caller gets the BCL delegate bound to its `Invoke`: the wrapper owns the handle from here
      // and releases it when the delegate (its only reference) is collected.
      is BridgeType.ReturnedLambda -> CirResultProjection(
        returnType = result.forwardPublicCsharpType(),
        nativeReturnType = "IntPtr",
        body = checkedPointerBody(
          nativeName, callArguments, exit.returning(result.lambdaDelegateRead("nativeResult")),
          prelude, cleanup, exit,
        ),
      )

      // ADR-040: the public return type is the projected interface (`IPet`); construction uses
      // the generated backing wrapper class (`Pet`) instead.
      is BridgeType.Interface -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "IntPtr",
        body = checkedPointerBody(
          nativeName,
          callArguments,
          exit.returning(interfaceReturnExpression(result.csharpType(), result.backingType)),
          prelude,
          cleanup,
          exit,
        ),
      )

      // ADR-088: the returned pointer is a FRESH transfer GCHandle (Kotlin either duplicated a
      // wrapper's handle or minted a bridge), so this side resolves the target and frees the
      // duplicate. Freeing is not optional: the handle is ours, and the object itself stays rooted
      // by whatever managed reference already held it.
      is BridgeType.BoundInterface -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "IntPtr",
        body = checkedPointerBody(
          nativeName,
          callArguments,
          result.wire.csharpTakeReturn(result.csharpType(), exit),
          prelude,
          cleanup,
          exit,
        ),
      )

      is BridgeType.Collection -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "IntPtr",
        body = checkedCollectionBody(
          nativeName, callArguments, result, prelude, cleanup, exit = exit,
        ),
      )

      // ADR-151: one handle out, materialized (and disposed) by `NugetMarshal.ReadBytes`.
      BridgeType.ByteArray -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "IntPtr",
        body = checkedBytesBody(nativeName, callArguments, prelude, cleanup, exit = exit),
      )

      // ADR-201: the ADR-107 envelope, rebuilt as an unthrown exception by `BuildException`, which
      // disposes the handle.
      is BridgeType.Throwable -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "IntPtr",
        body = checkedPointerBody(
          nativeName,
          callArguments,
          exit.returning("NugetErrorNative.BuildException(nativeResult)"),
          prelude,
          cleanup,
          exit,
        ),
      )

      // ADR-014 (ordinary position, ADR-066's fixture gap): always a custom body, regardless of
      // `needsCustomParams` — a value class's zero-parameter own getter (`Newsroom.Code()`) would
      // otherwise fall through to the generic pass-through renderer, which has no wrap-in-struct
      // case. ADR-077 sub-item 4 dispatches per underlying: the wire carries the underlying's
      // representation and the reconstruction composes the underlying's own step.
      // ADR-226: a nullable primitive underlying returns its has-value flag and `valueOut`.
      is BridgeType.ValueClass if result.underlying.isNullablePrimitive() -> CirResultProjection(
        returnType = result.csharpType,
        nativeReturnType = "bool",
        body = checkedNullableValueBody(
          nativeName, callArguments, prelude, cleanup,
          "new ${result.csharpType}(" +
              "hasValue ? ${result.underlying.hasValueSlotRead("valueOut")} : null)",
          exit,
        ),
      )

      is BridgeType.ValueClass -> {
        val wire: String = valueClassUnderlyingWireCs(result.underlying)
        CirResultProjection(
          returnType = result.csharpType,
          nativeReturnType = wire,
          body = checkedTypedBody(
            nativeName,
            callArguments,
            wire,
            exit.returning(valueClassReconstructionCs(result, "nativeResult")),
            prelude,
            cleanup,
            exit,
          ),
        )
      }

      // ADR-076: always a custom body, regardless of `needsCustomParams` -- same reasoning as
      // ValueClass above: a raw `long -> DateTimeOffset` C# cast is illegal, so this can never go
      // through directOrCustomResultProjection's no-custom-body cast route.
      BridgeType.Instant -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "long",
        body = checkedTicksBody(nativeName, callArguments, ::instantLiftCs, prelude, cleanup, exit),
      )

      // ADR-103: the same custom-body route, lifting the ticks into a TimeSpan.
      BridgeType.Duration -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "long",
        body = checkedTicksBody(
          nativeName, callArguments, ::durationLiftCs, prelude, cleanup, exit,
        ),
      )

      // ADR-106: the String result body with `Guid.Parse` composed onto the decoded text. Always a
      // custom body for the same reason as Instant/Duration: `IntPtr -> Guid` is not a C# cast.
      BridgeType.Uuid -> CirResultProjection(
        returnType = result.csharpType(),
        nativeReturnType = "IntPtr",
        body = checkedPointerBody(
          nativeName,
          callArguments,
          exit.returning("global::System.Guid.Parse(Marshal.PtrToStringUTF8(nativeResult)!)"),
          prelude,
          cleanup,
          exit,
        ),
      )

      is BridgeType.Nullable -> when (val type: BridgeType = result.type) {
        // ADR-239: the null pointer is a null delegate.
        is BridgeType.ReturnedLambda -> CirResultProjection(
          returnType = "${type.forwardPublicCsharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName,
            callArguments,
            exit.returning(
              "nativeResult == IntPtr.Zero ? null : ${type.lambdaDelegateRead("nativeResult")}",
            ),
            prelude,
            cleanup,
            exit,
          ),
        )

        is BridgeType.ObjectHandle -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName,
            callArguments,
            exit.returning("nativeResult == IntPtr.Zero ? null : ${type.handleReconstruction()}"),
            prelude,
            cleanup,
            exit,
          ),
        )
        is BridgeType.DataValue -> CirResultProjection(
          returnType = "${type.handle.csharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName,
            callArguments,
            exit.returning(
              "nativeResult == IntPtr.Zero ? null : ${type.handle.handleReconstruction()}",
            ),
            prelude,
            cleanup,
            exit,
          ),
        )

        // ADR-083/147: `FromHandle<T>` already answers `default!` for the null pointer, which is
        // the null of whatever `T` was instantiated to.
        is BridgeType.TypeParameter -> CirResultProjection(
          // ADR-147 amendment: bare `T` when only the bound made it nullable.
          returnType = if (type.nullableFromBound) type.name else "${type.name}?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName,
            callArguments,
            exit.returning("NugetMarshal.FromHandle<${type.nullableRead()}>(nativeResult)"),
            prelude,
            cleanup,
            exit,
          ),
        )

        is BridgeType.Interface -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName,
            callArguments,
            exit.returning(
              "nativeResult == IntPtr.Zero ? null : " +
                  interfaceReturnExpression(type.csharpType(), type.backingType),
            ),
            prelude,
            cleanup,
            exit,
          ),
        )

        BridgeType.String -> CirResultProjection(
          returnType = "string?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName, callArguments, exit.returning("Marshal.PtrToStringUTF8(nativeResult)"),
            prelude, cleanup, exit,
          ),
        )

        // ADR-106: `Guid?` over the same single pointer slot -- a null pointer is the null, and
        // `Guid` is a value type, so the public spelling is `Nullable<Guid>`.
        BridgeType.Uuid -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName,
            callArguments,
            exit.returning(
              "nativeResult == IntPtr.Zero ? null : " +
                  "global::System.Guid.Parse(Marshal.PtrToStringUTF8(nativeResult)!)",
            ),
            prelude,
            cleanup,
            exit,
          ),
        )

        // ADR-077 sub-items 3/4: `ChartId?` is Nullable<ChartId> automatically (the record struct
        // is a value type); reconstruct only for a non-zero pointer, the ADR-075 null-handle
        // guard. Both admissible underlyings (String, ObjectHandle) ride an IntPtr wire.
        // ADR-079: a Primitive/Enum underlying takes the ADR-061 BOOLEAN + valueOut shape
        // instead; valueOut is declared at the *bare* underlying wire (`double`, `int` ordinal,
        // and `bool` with ADR-069's [MarshalAs(UnmanagedType.I1)]), reconstructed here.
        is BridgeType.ValueClass ->
          if (type.underlying.isHasValueUnderlying()) {
            CirResultProjection(
              returnType = "${type.csharpType}?",
              nativeReturnType = "bool",
              body = checkedNullableValueBody(
                nativeName,
                callArguments,
                prelude,
                cleanup,
                "hasValue ? ${valueClassReconstructionCs(type, "valueOut")} : " +
                    "(${type.csharpType}?)null",
                exit,
              ),
            )
          } else {
            CirResultProjection(
              returnType = "${type.csharpType}?",
              nativeReturnType = "IntPtr",
              body = checkedPointerBody(
                nativeName,
                callArguments,
                exit.returning(
                  "nativeResult == IntPtr.Zero ? null : " +
                      valueClassReconstructionCs(type, "nativeResult"),
                ),
                prelude,
                cleanup,
                exit,
              ),
            )
          }

        is BridgeType.Primitive -> {
          val valueType: String = type.csharpType()
          CirResultProjection(
            returnType = "$valueType?",
            nativeReturnType = "bool",
            body = checkedNullableValueBody(
              nativeName, callArguments, prelude, cleanup, exit = exit,
            ),
          )
        }

        // ADR-080: same BOOLEAN + valueOut shape; valueOut is a plain `int` ordinal (its transfer
        // type is Primitive(INT), see ForwardCallablePlanner.valueOutTransferType), cast back to
        // the enum here. The `(Mood?)null` cast keeps the ternary's two arms unifiable.
        is BridgeType.Enum -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "bool",
          body = checkedNullableValueBody(
            nativeName, callArguments, prelude, cleanup,
            "hasValue ? (${type.csharpType()})valueOut : (${type.csharpType()}?)null",
            exit,
          ),
        )

        // ADR-098 amendment (boundary nullability part C): the Enum arm's shape with `.code` in
        // place of the ordinal. `valueOut` is declared `out ushort` (its transfer type is
        // Primitive(USHORT), blittable under NativeAOT by construction) and cast back to `char`
        // here; an `out char` slot is never minted, bare or U2-decorated.
        BridgeType.Char -> CirResultProjection(
          returnType = "char?",
          nativeReturnType = "bool",
          body = checkedNullableValueBody(
            nativeName, callArguments, prelude, cleanup,
            "hasValue ? (char)valueOut : (char?)null",
            exit,
          ),
        )

        // ADR-076: same BOOLEAN + valueOut shape as the nullable Primitive case above; valueOut
        // itself is declared as a raw `long` (its transfer type is Primitive(LONG), not Instant --
        // see ForwardCallablePlanner.nullableResultShape), converted to DateTimeOffset here.
        BridgeType.Instant -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "bool",
          body = checkedNullableTicksValueBody(
            nativeName, callArguments, type.csharpType(), ::instantLiftCs, prelude, cleanup, exit,
          ),
        )

        // ADR-103: the same, lifting the `valueOut` ticks into a TimeSpan.
        BridgeType.Duration -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "bool",
          body = checkedNullableTicksValueBody(
            nativeName, callArguments, type.csharpType(), ::durationLiftCs, prelude, cleanup, exit,
          ),
        )

        // ADR-061 (2026-09-16 amendment): the non-nullable collection body with the ADR-075
        // null-handle guard in front of it, the same guard the nullable ObjectHandle arm above
        // applies. A null handle is Kotlin `null`; anything else materializes unchanged.
        is BridgeType.Collection -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedCollectionBody(
            nativeName, callArguments, type, prelude, cleanup, nullable = true, exit = exit,
          ),
        )

        // ADR-151: the same body with the null-handle guard in front, after the error check.
        BridgeType.ByteArray -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedBytesBody(
            nativeName, callArguments, prelude, cleanup, nullable = true, exit = exit,
          ),
        )

        // ADR-201: a null pointer is the null; anything else is the envelope.
        is BridgeType.Throwable -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName,
            callArguments,
            exit.returning(
              "nativeResult == IntPtr.Zero ? null : NugetErrorNative.BuildException(nativeResult)",
            ),
            prelude,
            cleanup,
            exit,
          ),
        )

        // ADR-245 slice 2: a null pointer is the null; anything else is the transfer GCHandle the
        // non-null return reads and frees.
        is BridgeType.BoundInterface -> CirResultProjection(
          returnType = "${type.csharpType()}?",
          nativeReturnType = "IntPtr",
          body = checkedPointerBody(
            nativeName,
            callArguments,
            exit.returning(type.wire.csharpTakeNullable(type.csharpType(), "nativeResult")),
            prelude,
            cleanup,
            exit,
          ),
        )

        BridgeType.Unit,
        is BridgeType.Nullable,
        is BridgeType.Callback,
        is BridgeType.AsyncCallback,
        is BridgeType.FlowSource,
        is BridgeType.ReturnedLambda,
        is BridgeType.SpecializedProtocol,
        is BridgeType.RawKSType,
        is BridgeType.Unsupported,
        is BridgeType.RawCollection,
          -> directOrCustomResultProjection(
          result, nativeCall.result, needsCustomParams, nativeName, callArguments, prelude, cleanup,
          exit,
        )
      }

      BridgeType.Unit,
      is BridgeType.Primitive,
      BridgeType.Char,
      BridgeType.String,
      is BridgeType.Enum,
      is BridgeType.Callback,
      is BridgeType.AsyncCallback,
      is BridgeType.FlowSource,
      is BridgeType.SpecializedProtocol,
      is BridgeType.RawKSType,
      is BridgeType.Unsupported,
      is BridgeType.RawCollection,
        -> directOrCustomResultProjection(
        result, nativeCall.result, needsCustomParams, nativeName, callArguments, prelude, cleanup,
        exit,
      )
    }
    val narrowed: CirResultProjection =
      if (narrowsReturn) projection.copy(returnType = result.forwardReturnCsharpType()) else projection
    return narrowed.viewing(publicSignature.resultView).fillingOpenSlots(fills)
  }

  /** ADR-235: a WIRE value class result, read as its underlying, then wrapped in its struct. */
  private fun CirResultProjection.viewing(view: ForwardValueClassView?): CirResultProjection {
    if (view == null) return this
    check(hasCustomBody) { "A value-class view result needs a custom body" }
    return copy(returnType = view.declared.csharpType())
  }

  /**
   * ADR-216 amendment: fill the `NugetFactory<T>` slot of every open generic instantiation the
   * signature nests (`Basket<T>` in `Basket<Basket<T>>`, a `List<Basket<T>>` element, a callback
   * argument) before the body reads one through an erased `T`. The class's static constructor
   * fills it too, but only once the consumer has touched that instantiation.
   */
  private fun CirResultProjection.fillingOpenSlots(fills: String): CirResultProjection {
    if (fills.isEmpty()) return this
    check(hasCustomBody) { "An open factory slot fill needs a custom body:\n$fills" }
    return copy(body = body.withOpenSlotFills(fills))
  }

  private fun directOrCustomResultProjection(
    result: BridgeType,
    wireType: ForwardAbiWireType,
    needsCustomParams: Boolean,
    nativeName: String,
    callArguments: String,
    prelude: List<ForwardCirHandleStep>,
    cleanup: List<String>,
    exit: CirBodyExit,
  ): CirResultProjection = if (!needsCustomParams) {
    directResultProjection(result, wireType)
  } else {
    CirResultProjection(
      returnType = result.csharpType(),
      nativeReturnType = wireType.csharpType(),
      body = directCustomBody(nativeName, callArguments, result, wireType, prelude, cleanup, exit),
    )
  }

  private fun directResultProjection(result: BridgeType, wireType: ForwardAbiWireType): CirResultProjection =
    CirResultProjection(
      returnType = result.csharpType(),
      nativeReturnType = wireType.csharpType(),
      body = "",
      hasCustomBody = false,
    )

  /**
   * ADR-077 sub-item 4: the C# spelling of a value-class underlying's wire ("double", "int"
   * ordinal, "IntPtr" for String/ObjectHandle).
   */
  private fun valueClassUnderlyingWireCs(underlying: BridgeType): String = when (underlying) {
    BridgeType.String, is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.TypeParameter -> "IntPtr"
    // ADR-220: an own `T?` inside a generic value class, the same null-pointer box wire.
    is BridgeType.Nullable ->
      // ADR-228: and a nullable String underlying (`Nick(val name: String?)`), null in-band.
      if (underlying.type is BridgeType.TypeParameter || underlying.type == BridgeType.String)
        "IntPtr"
      else error("Forward CIR plan projection has no value-class underlying wire for $underlying")
    is BridgeType.Enum -> "int"
    is BridgeType.Primitive -> underlying.kind.csharpType()
    // ADR-234: a `Char` underlying crosses as the `char` a bare `Char` does.
    BridgeType.Char -> "char"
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
      -> error("Forward CIR plan projection has no value-class underlying wire for $underlying")
  }

  /**
   * ADR-077 sub-item 4: rebuild the record struct from its wire value, composing the underlying's
   * own step (UTF-8, enum cast, handle wrapper) inside the constructor call.
   *
   * ADR-105: the handle step is [handleReconstruction], not a bare `new`, so a value class over a
   * sealed base takes the `FromHandle` discriminator (the base is `abstract`, `new` is CS0144).
   */
  private fun valueClassReconstructionCs(type: BridgeType.ValueClass, wireValue: String): String {
    val inner: String = when (val underlying: BridgeType = type.underlying) {
      BridgeType.String -> "Marshal.PtrToStringUTF8($wireValue)!"
      is BridgeType.Enum -> "(${underlying.csharpType})$wireValue"
      is BridgeType.ObjectHandle -> underlying.handleReconstruction(wireValue)
      is BridgeType.DataValue -> underlying.handle.handleReconstruction(wireValue)
      is BridgeType.Primitive -> wireValue
      // ADR-234: a `Char` result is `char`; a `Char` valueOut is the `ushort` code unit.
      BridgeType.Char -> "(char)$wireValue"
      // ADR-220: a member's own `T` inside a generic value class, read like a bare `T` result.
      is BridgeType.TypeParameter -> "NugetMarshal.FromHandle<${underlying.name}>($wireValue)"
      // ADR-228: a nullable String underlying, the null pointer read back as null.
      is BridgeType.Nullable -> if (underlying.type == BridgeType.String) {
        "Marshal.PtrToStringUTF8($wireValue)"
      } else {
        val inner: BridgeType.TypeParameter = underlying.type as? BridgeType.TypeParameter
          ?: error("Forward CIR plan projection has no value-class reconstruction for $underlying")
        "NugetMarshal.FromHandle<${inner.nullableRead()}>($wireValue)"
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
        -> error("Forward CIR plan projection has no value-class reconstruction for $underlying")
    }
    return type.csharpConstruct(inner)
  }

  private fun checkedTypedBody(
    nativeName: String,
    arguments: String,
    wireCs: String,
    result: String,
    prelude: List<ForwardCirHandleStep> = emptyList(),
    cleanup: List<String> = emptyList(),
    exit: CirBodyExit = CirBodyExit.THROWING,
  ): String = forwardCirHandleScope(
    prelude,
    cleanup,
    buildString {
      appendLine("            $wireCs nativeResult = $nativeName($arguments);")
      appendErrorCheck(exit)
      append("            $result")
    },
  )

  private fun checkedPointerBody(
    nativeName: String,
    arguments: String,
    result: String,
    prelude: List<ForwardCirHandleStep> = emptyList(),
    cleanup: List<String> = emptyList(),
    exit: CirBodyExit = CirBodyExit.THROWING,
  ): String = forwardCirHandleScope(
    prelude,
    cleanup,
    buildString {
      appendLine("            IntPtr nativeResult = $nativeName($arguments);")
      appendErrorCheck(exit)
      append("            $result")
    },
  )

  private fun StringBuilder.appendErrorCheck(exit: CirBodyExit = CirBodyExit.THROWING) {
    appendLine("            if (error != IntPtr.Zero)")
    appendLine("            {")
    val names: CirTryNames? = exit.names
    if (names == null) {
      appendLine("                throw NugetErrorNative.BuildException(error);")
    } else {
      // The flag tells a modelled `Result.failure` from an exception the Kotlin body threw; the
      // export zeroes it on entry, so the thrown path reads `false` and still throws.
      val exception: String = names.exception
      appendLine(
        "                global::System.Exception $exception = " +
            "NugetErrorNative.BuildException(error);",
      )
      appendLine("                if (!$RESULT_FAILED_SLOT) throw $exception;")
      names.value?.let { value -> appendLine("                $value = default;") }
      appendLine("                ${names.failure} = $exception;")
      appendLine("                return false;")
    }
    appendLine("            }")
    appendLine("            NugetErrorNative.ClearManagedFault();")
  }

  /** [returnExpression] defaults to the bare `valueOut` a nullable primitive returns; ADR-079's
   *  value-class results pass the reconstruction (`hasValue ? new Dosage(valueOut) : ...`). */
  private fun checkedNullableValueBody(
    nativeName: String,
    arguments: String,
    prelude: List<ForwardCirHandleStep> = emptyList(),
    cleanup: List<String> = emptyList(),
    returnExpression: String = "hasValue ? valueOut : null",
    exit: CirBodyExit = CirBodyExit.THROWING,
  ): String = forwardCirHandleScope(
    prelude,
    cleanup,
    buildString {
      appendLine("            bool hasValue = $nativeName($arguments);")
      appendErrorCheck(exit)
      append("            ${exit.returning(returnExpression)}")
    },
  )

  /** ADR-076 / ADR-103: same shape as [checkedNullableValueBody], except `valueOut` is a raw
   *  `long` of ticks (its own transfer stays `Primitive(LONG)`, never `Instant`/`Duration`) and
   *  must be lifted into the semantic C# type in the return expression. [lift] renders that lift
   *  for the given wire expression; [csharpType] is the type the `null` arm is cast to so the
   *  ternary's two arms unify. */
  private fun checkedNullableTicksValueBody(
    nativeName: String,
    arguments: String,
    csharpType: String,
    lift: (String) -> String,
    prelude: List<ForwardCirHandleStep> = emptyList(),
    cleanup: List<String> = emptyList(),
    exit: CirBodyExit = CirBodyExit.THROWING,
  ): String = forwardCirHandleScope(
    prelude,
    cleanup,
    buildString {
      appendLine("            bool hasValue = $nativeName($arguments);")
      appendErrorCheck(exit)
      append("            ${exit.returning("hasValue ? ${lift("valueOut")} : ($csharpType?)null")}")
    },
  )

  /** ADR-076 / ADR-103: non-nullable Instant/Duration result -- the native call returns a raw
   *  `long` of ticks, which must be lifted into the semantic C# type in the return expression.
   *  Always a custom body (see the `BridgeType.Instant`/`BridgeType.Duration` branches in
   *  [resultProjection]): a raw `long ->` value-type cast is illegal C#. */
  private fun checkedTicksBody(
    nativeName: String,
    arguments: String,
    lift: (String) -> String,
    prelude: List<ForwardCirHandleStep> = emptyList(),
    cleanup: List<String> = emptyList(),
    exit: CirBodyExit = CirBodyExit.THROWING,
  ): String = forwardCirHandleScope(
    prelude,
    cleanup,
    buildString {
      appendLine("            long nativeResult = $nativeName($arguments);")
      appendErrorCheck(exit)
      append("            ${exit.returning(lift("nativeResult"))}")
    },
  )

  /** ADR-151: the result-side read of a byte-array handle. `NugetMarshal.ReadBytes` counts,
   *  allocates, copies and disposes the handle in its own `finally`, so this body is the call,
   *  the error check, the optional null-handle guard, and the read. */
  private fun checkedBytesBody(
    nativeName: String,
    arguments: String,
    prelude: List<ForwardCirHandleStep> = emptyList(),
    cleanup: List<String> = emptyList(),
    nullable: Boolean = false,
    exit: CirBodyExit = CirBodyExit.THROWING,
  ): String = forwardCirHandleScope(
    prelude,
    cleanup,
    buildString {
      // ADR-233: `nativeResult`, as every sibling body names it: a `bytes` parameter's own
      // prelude declares `bytesHandle`, which this local used to redeclare (CS0128).
      appendLine("            IntPtr nativeResult = $nativeName($arguments);")
      appendErrorCheck(exit)
      if (nullable) appendNullHandleExit("nativeResult", exit)
      append("            ${exit.returning("NugetMarshal.ReadBytes(nativeResult)")}")
    },
  )

  /** The ADR-075 null-handle guard, after the error check: a null handle is Kotlin `null`. */
  private fun StringBuilder.appendNullHandleExit(handle: String, exit: CirBodyExit) {
    if (exit.names == null) {
      // A non-null struct over a nullable underlying (`MaybeBundle<T>(val items: List<T>?)`) wraps
      // the null: `return new MaybeBundle<int>(null);`.
      appendLine("            if ($handle == IntPtr.Zero) ${exit.returning("null")}")
      return
    }
    appendLine("            if ($handle == IntPtr.Zero)")
    appendLine("            {")
    appendLine("                ${exit.returning("null").replace("\n    ", "\n        ")}")
    appendLine("            }")
  }

  private fun checkedCollectionBody(
    nativeName: String,
    arguments: String,
    type: BridgeType.Collection,
    prelude: List<ForwardCirHandleStep> = emptyList(),
    cleanup: List<String> = emptyList(),
    nullable: Boolean = false,
    exit: CirBodyExit = CirBodyExit.THROWING,
  ): String = forwardCirHandleScope(
    prelude,
    cleanup,
    collectionMaterializingCore(nativeName, arguments, type, nullable, exit),
  )

  /** The result-side read of a collection handle: the call, the error check, and the
   *  materialization, which runs through ADR-099's `finally`-guarded `ReadList`/`ReadSet`/`ReadMap`
   *  helpers. The *parameter* handles it may have been given are released by the
   *  [forwardCirHandleScope] around it; the result handle is released by the helper, on the
   *  throwing path as well as the happy one (ADR-120: the shipped inlined loop put that `Dispose`
   *  after the loop, so an element read that threw mid-loop leaked the handle). */
  private fun collectionMaterializingCore(
    nativeName: String,
    arguments: String,
    type: BridgeType.Collection,
    nullable: Boolean,
    exit: CirBodyExit,
  ): String {
    val kindHandle: String = when (type.kind) {
      CollectionKind.LIST, CollectionKind.MUTABLE_LIST -> "listHandle"
      CollectionKind.MAP, CollectionKind.MUTABLE_MAP -> "mapHandle"
      CollectionKind.SET, CollectionKind.MUTABLE_SET -> "setHandle"
    }
    // A collection parameter named `list` already declares `listHandle` (CS0136), so the result
    // handle shifts past every name the arguments use.
    var handle: String = kindHandle
    while (Regex("\\b$handle\\b").containsMatchIn(arguments)) handle = "${handle}_"
    return buildString {
      appendLine("            IntPtr $handle = $nativeName($arguments);")
      appendErrorCheck(exit)
      // ADR-061 (2026-09-16 amendment): after the error check, so a throw is still reported as a
      // throw rather than silently read as a null result.
      if (nullable) appendNullHandleExit(handle, exit)
      val read: String = componentCollectionRead(handle, type, csharpType = { it.csharpType() })
      append("            ${exit.returning(read)}")
    }
  }

  /** A direct (no object/list/nullable materialization) result whose call site still needs to be
   * hand-built because one of its *parameters* — not its result — requires a raising expression a
   * plain nativeType-diff cast cannot express (an object handle's `._handle`, a collection's
   * prelude-built local, or a nullable primitive's two-argument fan-out).
   */
  private fun directCustomBody(
    nativeName: String,
    arguments: String,
    result: BridgeType,
    wireType: ForwardAbiWireType,
    prelude: List<ForwardCirHandleStep>,
    cleanup: List<String>,
    exit: CirBodyExit = CirBodyExit.THROWING,
  ): String = forwardCirHandleScope(
    prelude,
    cleanup,
    buildString {
      if (result == BridgeType.Unit) {
        appendLine("            $nativeName($arguments);")
      } else {
        appendLine("            ${wireType.csharpType()} nativeResult = $nativeName($arguments);")
      }
      appendErrorCheck(exit)
      val returned: String? = when {
        result is BridgeType.Enum -> "(${result.csharpType()})nativeResult"
        result == BridgeType.String -> "Marshal.PtrToStringUTF8(nativeResult)!"
        result != BridgeType.Unit -> "nativeResult"
        else -> null
      }
      val exitStatement: String? =
        if (returned != null) exit.returning(returned) else exit.completing()
      if (exitStatement != null) append("            $exitStatement")
    },
  )

  private data class CirResultProjection(
    val returnType: String,
    val nativeReturnType: String,
    val body: String,
    val hasCustomBody: Boolean = true,
  )

  /**
   * ADR-105 (issue #54): the C# expression that turns a returned handle back into its declared
   * type. An ordinary handle-backed class takes its `internal T(IntPtr, out NugetHandleTag)`
   * constructor; an ADR-009 sealed *base* is `abstract`, so `new` is CS0144 and the reconstruction
   * goes through the generated `internal static T FromHandle(IntPtr)` discriminator instead.
   * Mirrors [ForwardCirPropertyProjection]'s reconstruction of the same name, so a property
   * getter and a method returning the same sealed base render one idiom.
   */
  private fun BridgeType.ObjectHandle.handleReconstruction(
    wireValue: String = "nativeResult",
  ): String = if (viaDiscriminator) {
    "${csharpType()}.FromHandle($wireValue)"
  } else {
    "new ${constructType ?: csharpType()}($wireValue, out _)"
  }

  // ADR-114: the shared spelling, so the legacy Flow/suspend routes render a collection
  // parameter exactly as this projection does.
  private fun BridgeType.csharpType(): String = forwardPublicCsharpType()

  /**
   * Whether this type's rendered [csharpType] spelling is a C# reference type, i.e. whether a
   * nullable annotation on it is erased from the method signature (ADR-034's duplicate-
   * constructor check relies on this to know when it may strip a trailing "?" before comparing
   * rendered signatures). [BridgeType.Enum] and [BridgeType.ValueClass] are C# value types
   * (`readonly record struct`, `enum`), so `T` and `T?` really are distinct overloads for them —
   * unlike [BridgeType.String], [BridgeType.ObjectHandle], and [BridgeType.Collection], which
   * render as classes/interfaces.
   */
  private fun BridgeType.isCSharpReferenceType(): Boolean = when (this) {
    is BridgeType.Nullable -> type.isCSharpReferenceType()
    // ADR-151: `byte[]` is a C# array, a reference type, so `ByteArray?` renders `byte[]?`.
    BridgeType.String, is BridgeType.ObjectHandle, is BridgeType.DataValue, is BridgeType.Interface,
    is BridgeType.BoundInterface, is BridgeType.Collection, BridgeType.ByteArray,
    // ADR-201: `System.Exception` is a class.
    is BridgeType.Throwable,
      // ADR-160: `Action<>`/`Func<>` are delegate types, which are C# reference types.
    is BridgeType.Callback -> true
    // ADR-210: a `Func<>` over a `Task`, a delegate type like the one above.
    is BridgeType.AsyncCallback -> true
    is BridgeType.FlowSource -> true
    // ADR-245 decision 10: a WinRT delegate parameter, a delegate type as well.
    is BridgeType.ReturnedLambda -> true
    // ADR-076: DateTimeOffset is a C# value type, same as Enum/ValueClass.
    // ADR-103: so is TimeSpan.
    // ADR-106: Guid is a C# value type too, so `Uuid?` renders Nullable<Guid> ("Guid?").
    // ADR-147: an unconstrained `T` can be instantiated at a value type, so `T` and `T?` are
    // distinct overloads and the trailing "?" must not be stripped before comparing signatures.
    BridgeType.Unit, is BridgeType.Primitive, BridgeType.Char, BridgeType.Instant,
    BridgeType.Duration, BridgeType.Uuid, is BridgeType.TypeParameter,
    is BridgeType.Enum, is BridgeType.ValueClass -> false

    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
      -> error("Forward CIR direct-value projection cannot classify public type $this")
  }

  private fun PrimitiveKind.csharpType(): String = when (this) {
    PrimitiveKind.BOOLEAN -> "bool"
    PrimitiveKind.BYTE -> "sbyte"
    PrimitiveKind.UBYTE -> "byte"
    PrimitiveKind.SHORT -> "short"
    PrimitiveKind.USHORT -> "ushort"
    PrimitiveKind.INT -> "int"
    PrimitiveKind.UINT -> "uint"
    PrimitiveKind.LONG -> "long"
    PrimitiveKind.ULONG -> "ulong"
    PrimitiveKind.FLOAT -> "float"
    PrimitiveKind.DOUBLE -> "double"
  }

  private fun ForwardAbiWireType.csharpType(): String = when (this) {
    ForwardAbiWireType.VOID -> "void"
    ForwardAbiWireType.BOOLEAN -> "bool"
    ForwardAbiWireType.INT8 -> "sbyte"
    ForwardAbiWireType.UINT8 -> "byte"
    ForwardAbiWireType.INT16 -> "short"
    ForwardAbiWireType.UINT16 -> "ushort"
    ForwardAbiWireType.CHAR16 -> "char"
    ForwardAbiWireType.INT32 -> "int"
    ForwardAbiWireType.UINT32 -> "uint"
    ForwardAbiWireType.INT64 -> "long"
    ForwardAbiWireType.UINT64 -> "ulong"
    ForwardAbiWireType.FLOAT32 -> "float"
    ForwardAbiWireType.FLOAT64 -> "double"
    ForwardAbiWireType.STRING -> "string"
    ForwardAbiWireType.POINTER -> "IntPtr"
    ForwardAbiWireType.UNKNOWN -> error("Forward CIR projection cannot render an unknown wire type")
  }
}

/**
 * ADR-084 facet 5: ask the returned handle whether a C# object is already behind it before wrapping
 * it in the generated backing class. A Kotlin-backed handle carries no token, so the wrapper
 * construction is unchanged; a bridge handle resolves to the original C#-implemented instance, so
 * `Assert.Same(dog, oreo.ClosestFriend())` holds and no read round-trips through two bridges.
 *
 * ADR-136: [handle] names the local the read is spelled against, so the suspend completion
 * (`resultPtr`) and the `Flow` element delegate (`h`) share this one expression instead of spelling
 * a bare wrapper construction. `TryResolveCSharp` disposes the resolved transfer handle itself, so
 * every route frees what Kotlin minted for the crossing.
 */
internal fun interfaceReturnExpression(
  csharpType: String,
  backingType: String,
  handle: String = "nativeResult",
): String =
  "(NugetMarshal.TryResolveCSharp($handle, out $csharpType csharpOriginal) " +
      "? csharpOriginal : new $backingType($handle, out _))"

/**
 * The C# names a `Result<T>` `TryX` twin adds: its `out T value` (null for `Result<Unit>`), its
 * `out Exception? failure`, and the local holding the built exception. `value` and `failure` move
 * off a user parameter of the same spelling with a trailing underscore, the rule `error` already
 * takes; the local moves off all of them.
 */
internal data class CirTryNames(val value: String?, val failure: String, val exception: String) {
  companion object {
    fun of(parameters: List<String>, hasValue: Boolean): CirTryNames {
      val taken: Set<String> = parameters.toSet()
      val value: String? = if (hasValue) freshName("value", taken) else null
      val failure: String = freshName("failure", taken + listOfNotNull(value))
      val exception: String = freshName("exception", taken + listOfNotNull(value, failure))
      return CirTryNames(value, failure, exception)
    }
  }
}

/**
 * How a checked body leaves: the throwing member's `throw` / `return`, or, with [names], the
 * `TryX` twin's `value = ...; failure = null; return true;`. Each statement after the first starts
 * at the bodies' own 12-space column, so a caller places only the first.
 */
internal class CirBodyExit(
  val names: CirTryNames?,
  // ADR-235: the struct a WIRE value class result is wrapped in on the way out.
  private val view: ForwardValueClassView? = null,
) {
  fun returning(read: String): String {
    val expression: String = view?.csharpWrap(read) ?: read
    val names: CirTryNames = names ?: return "return $expression;"
    val value: String = requireNotNull(names.value) { "A Result<Unit> Try has no value to return" }
    return "$value = $expression;\n            ${names.failure} = null;\n            return true;"
  }

  /** The exit of a `void` body: nothing for the throwing member, `failure = null; return true;`. */
  fun completing(): String? {
    val names: CirTryNames = names ?: return null
    return "${names.failure} = null;\n            return true;"
  }

  companion object {
    val THROWING: CirBodyExit = CirBodyExit(null)
  }
}

/** The nullable-flow attributes of a `TryX` twin's out parameters, spelled without a `using`. */
internal const val MAYBE_NULL_WHEN_FALSE: String =
  "[global::System.Diagnostics.CodeAnalysis.MaybeNullWhen(false)]"
internal const val NOT_NULL_WHEN_FALSE: String =
  "[global::System.Diagnostics.CodeAnalysis.NotNullWhen(false)]"

/**
 * ADR-076: lift a wire expression of .NET ticks into the public `DateTimeOffset`. Always UTC, so
 * the offset is `TimeSpan.Zero`.
 */
internal fun instantLiftCs(ticks: String): String =
  "new global::System.DateTimeOffset($ticks, global::System.TimeSpan.Zero)"

/**
 * ADR-103: lift a wire expression of `TimeSpan` ticks into the public `TimeSpan`. Unlike
 * [instantLiftCs] this needs no guard: `new TimeSpan(long)` never throws, for any tick value.
 */
internal fun durationLiftCs(ticks: String): String = "new global::System.TimeSpan($ticks)"

/** True for `IFoo` and `IFoo?` alike: both cross as one handle argument. */
private fun BridgeType.isInterfaceInput(): Boolean =
  this is BridgeType.Interface || (this is BridgeType.Nullable && type is BridgeType.Interface)

/**
 * The C# spelling of a public parameter, at both its declaration and every use site.
 *
 * ADR-211 (#557): the plan shifts a user `value` to `value_` for the property-setter ABI slot, but
 * no C# wrapper body declares `value`, so the public parameter takes the source name back by
 * undoing that one shift (`value_` -> `value`, `value__` -> `value_`, still injective). The extern
 * reads [ForwardAbiParameter.csharpName] and keeps `value_`. The other plan-owned names keep the
 * shift here too, since the wrapper body does declare them.
 */
internal val ForwardPublicParameter.csharpName: String
  get() = csharpLabel ?: name.unshiftedValue().csharpParameterName()

/** `value_`, `value__`, ... back to the source `value`, `value_`, ...; any other name as is. */
private fun String.unshiftedValue(): String =
  if (startsWith("value_") && substring("value".length).all { it == '_' }) dropLast(1) else this

/**
 * The C# stem of a parameter's wrapper locals (`${csharpLocal}Handle`, `...Owned`, `...Box`,
 * `...Ctx`, `...Native`), from the planner's [ForwardPublicParameter.localStem]: the same as
 * [csharpName] unless one of those locals is spelled like a sibling user parameter.
 */
internal val ForwardPublicParameter.csharpLocal: String get() = localStem.csharpParameterName()

/**
 * ADR-150: this signature's KDoc as the C# tags of the member being rendered: `@param` entries
 * re-keyed to the C# parameter spellings the renderer prints, `<returns>` dropped on a `void`
 * member, everything else as parsed.
 */
internal fun ForwardPublicSignature.cirDoc(
  // ADR-150: C# parameters of the rendered member that the *plan* does not carry, in the order
  // they are declared — today the extension route's generated `this` receiver. `toCirDoc` is
  // all-or-none (once one `@param` matches, every parameter needs a tag), so leaving the receiver
  // out of this list made a documented `fun Foo.bar(x: Int)` render `<param name="x">` and nothing
  // for `receiver`: CS1573, fatal under `GeneratedBindingsCheck`. The suspend `Async` route already
  // solved the same problem for its `cancellationToken` slot the same way.
  leadingParameters: List<String> = emptyList(),
): CirDoc? {
  val kdoc: ForwardKdoc = doc ?: return null
  val named: Map<String, String> = parameters
    .mapNotNull { parameter -> kdoc.params[parameter.name]?.let { parameter.csharpName to it } }
    .toMap()
  return kdoc.copy(params = named).toCirDoc(
    leadingParameters + parameters.map { it.csharpName },
    hasResult = result != BridgeType.Unit,
  )
}

/**
 * The same escape for an ABI slot's name. Generator-minted slots (`handle`, `value`, `receiver`,
 * `errorOut`, `valueOut`, `hasValue`) are never keywords, so this is the identity for them and the
 * hand-written body text that references those locals raw stays in agreement; it matters only for
 * the slots whose names are copied from the Kotlin parameter.
 */
internal val ForwardAbiParameter.csharpName: String get() = name.csharpParameterName()

/**
 * ADR-198: the type argument a nullable `T` position reads back through. Under a `struct`
 * constraint `T?` is `Nullable<T>`, and `FromHandle<T>` would answer the null pointer with
 * `default(T)`, the enum's first entry, where Kotlin returned null.
 */
internal fun BridgeType.TypeParameter.nullableRead(): String = if (valueType) "$name?" else name

/**
 * ADR-226: the C# read of a nullable primitive underlying's has-value [slot]. ADR-234: a `Char?`
 * slot is the `ushort` code unit, cast back to `char`.
 */
internal fun BridgeType.hasValueSlotRead(slot: String): String =
  if ((this as? BridgeType.Nullable)?.type == BridgeType.Char) "(char)$slot" else slot

/**
 * Issue #610 / ADR-243: whether a class member's return may narrow to `KotlinList<E>`. Not an
 * `override`, `virtual` or `abstract` C# member, and not one an interface fixes the type of.
 */
internal fun ForwardPublicSignature.narrowsMemberReturn(): Boolean =
  overridesNothing && !isOverride && !isVirtual && !isAbstract

/** ADR-242: a value class whose underlying is a C# value, minted per call like the value itself. */
internal fun BridgeType.isValueClassOverDataValue(): Boolean =
  this is BridgeType.ValueClass && underlying is BridgeType.DataValue
