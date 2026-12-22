package io.github.xxfast.kotlin.native.nuget.processor.exports

import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.ParameterizedTypeName
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.TypeVariableName
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract
import io.github.xxfast.kotlin.native.nuget.processor.forward.WINRT_STRUCT_BYTES_OF
import io.github.xxfast.kotlin.native.nuget.processor.forward.WINRT_STRUCT_OF
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinConstruct
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinStructAdapter
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinStructType
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSClassDeclaration
import io.github.xxfast.kotlin.native.nuget.processor.ForwardSymbolTable
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardCallablePlanCatalog
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardExportOwnerTag
import io.github.xxfast.kotlin.native.nuget.processor.forward.objectCallbackResultOwner
import io.github.xxfast.kotlin.native.nuget.processor.forward.retainHandleExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.BridgeType
import io.github.xxfast.kotlin.native.nuget.processor.forward.boundBoxExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.boundUnboxExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.PrimitiveKind
import io.github.xxfast.kotlin.native.nuget.processor.forward.winrtValueBoxExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.winrtValueUnboxExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.handleOutExpression
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinTakeExpression
import io.github.xxfast.kotlin.native.nuget.processor.forward.managedExceptionLowering
import io.github.xxfast.kotlin.native.nuget.processor.forward.throwableEnvelopeExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.throwableFromTextExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinWinRTAdoptAny
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinWinRTTryUnbox
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinPointerOrFail
import io.github.xxfast.kotlin.native.nuget.processor.forward.boxPairReportsFailure
import io.github.xxfast.kotlin.native.nuget.processor.forward.winrtAdoptAnyExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.winrtTryUnboxExport

/**
 * ADR-215 lane A: the Kotlin half of `<lib>__retain_handle`, a fresh StableRef over the object a
 * live handle holds. The caller keeps its own handle; the new one is Kotlin's to release. Emitted
 * only when [objectCallbackResultOwner] names a plan, the same predicate the C# import is gated on.
 */
internal fun FileSpec.Builder.addRetainHandleExport(
  catalog: ForwardCallablePlanCatalog,
  symbols: ForwardSymbolTable,
  // ADR-215 lane C: the legacy suspend route's sighting, when no plan owns the export.
  legacyHost: KSFunctionDeclaration? = null,
  // ADR-233: a C#-implemented interface whose boxed slot result C# hands back through `WrapOwned`.
  bridgeHost: KSClassDeclaration? = null,
) {
  val planOwner: String? = catalog.objectCallbackResultOwner()
  if (planOwner == null && legacyHost == null && bridgeHost == null) return
  val owner: ForwardExportOwnerTag = if (planOwner != null) {
    ForwardExportOwnerTag(symbol = planOwner, role = "lambda result retain")
  } else if (legacyHost == null) {
    ForwardExportOwnerTag(declaration = bridgeHost, role = "bridge slot result retain")
  } else {
    ForwardExportOwnerTag(declaration = legacyHost, role = "lambda result retain")
  }
  val name: String = symbols.retainHandleExport()
  addFunction(
    FunSpec.builder("export_$name")
      .addAnnotation(
        cNameAnnotation(name, owner),
      )
      .addParameter("handle", cOpaquePointer)
      .returns(cOpaquePointer)
      .addCode("return NugetHandles.retain(handle.asStableRef<Any>().get())\n")
      .build(),
  )
}

/**
 * ADR-239: the two exports a bound C# interface needs at an erased position (a stored listener's
 * payload or result, a returned lambda's or a lambda property's type argument). The box takes the
 * GCHandle C# minted and keeps the reverse pipeline's value behind a Kotlin handle; the unbox reads
 * a Kotlin handle (borrowed: the caller still disposes it) and hands out a fresh GCHandle, which
 * the reverse pipeline duplicates or mints exactly as at a return position.
 */
internal fun FileSpec.Builder.addBoundInterfaceBoxExports(
  bounds: Collection<BridgeType.BoundInterface>,
  symbols: ForwardSymbolTable,
) {
  bounds.forEach { bound ->
    val owner = ForwardExportOwnerTag(symbol = bound.qualifiedName, role = "bound interface box")
    val box: String = symbols.boundBoxExport(bound)
    addFunction(
      FunSpec.builder("export_$box")
        .addAnnotation(cNameAnnotation(box, owner))
        .addParameter("gcHandle", cOpaquePointer)
        .addBoxPairReturn(bound, "NugetHandles.retain(${bound.kotlinTakeExpression("gcHandle")})")
        .build(),
    )
    val unbox: String = symbols.boundUnboxExport(bound)
    val unboxed: String = "(handle.asStableRef<Any>().get() as ${bound.qualifiedName})"
    addFunction(
      FunSpec.builder("export_$unbox")
        .addAnnotation(cNameAnnotation(unbox, owner.copy(role = "bound interface unbox")))
        .addParameter("handle", cOpaquePointer)
        .addBoxPairReturn(bound, bound.handleOutExpression(unboxed))
        .build(),
    )
  }
}

/**
 * The bound box or unbox export's return of [pointer]. Where the wire [boxPairReportsFailure], a
 * throw is written to an `errorOut` slot (#631 review 1: a closed reference; review of #632: a
 * failed interface query in the box) instead of escaping `@CName`; a GCHandle read keeps its
 * one-parameter shape.
 */
private fun FunSpec.Builder.addBoxPairReturn(
  bound: BridgeType.BoundInterface,
  pointer: String,
): FunSpec.Builder =
  if (bound.wire.boxPairReportsFailure) {
    addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .returns(cOpaquePointer.copy(nullable = true))
      .addCode(kotlinPointerOrFail(pointer))
  } else {
    returns(cOpaquePointer).addCode("return $pointer\n")
  }

/**
 * ADR-239: the two exports a `Throwable` needs at an erased position (a lambda's type argument, a
 * stored listener's payload or result). The envelope reads a Kotlin handle (borrowed) and mints the
 * ADR-107 envelope C#'s `BuildException` reads; the other builds a `NugetManagedException` from the
 * managed-exception text C# sends, the input rule a `Throwable` parameter already follows
 * (ADR-201).
 */
internal fun FileSpec.Builder.addThrowableBoxExports(symbols: ForwardSymbolTable) {
  val owner = ForwardExportOwnerTag(symbol = "kotlin.Throwable", role = "throwable envelope")
  val envelope: String = symbols.throwableEnvelopeExport()
  addFunction(
    FunSpec.builder("export_$envelope")
      .addAnnotation(cNameAnnotation(envelope, owner))
      .addParameter("handle", cOpaquePointer)
      .returns(cOpaquePointer)
      .addCode(
        "return NugetHandles.retain(" +
          "buildError(handle.asStableRef<Any>().get() as Throwable, ::nugetMappedType))\n",
      )
      .build(),
  )
  val fromText: String = symbols.throwableFromTextExport()
  val lowered: String = managedExceptionLowering("text", nullable = false)
  addFunction(
    FunSpec.builder("export_$fromText")
      .addAnnotation(cNameAnnotation(fromText, owner.copy(role = "throwable from text")))
      .addParameter("text", String::class)
      .returns(cOpaquePointer)
      .addCode("return NugetHandles.retain($lowered)\n")
      .build(),
  )
}

/**
 * ADR-245 decision 5: the two exports an `Any` position needs in a `kotlin-winrt` module, so a
 * WinRT object crosses as itself rather than as a Kotlin box or a managed one. `try_unbox` reads
 * an `Any` box (borrowed: the C# caller disposes it once it has the pointer); `adopt_any` takes
 * one owned COM pointer. Emitted only when [types] (every WinRT type the module reached) is not
 * empty, the same predicate `NugetMarshal`'s two gated arms are rendered on.
 */
internal fun FileSpec.Builder.addWinRTAnyExports(
  types: Collection<BridgeType.BoundInterface>,
  symbols: ForwardSymbolTable,
) {
  if (types.isEmpty()) return
  val owner = ForwardExportOwnerTag(symbol = "kotlin.Any", role = "winrt any unbox")
  val tryUnbox: String = symbols.winrtTryUnboxExport()
  addFunction(
    FunSpec.builder("export_$tryUnbox")
      .addAnnotation(cNameAnnotation(tryUnbox, owner))
      .addParameter("handle", cOpaquePointer)
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .returns(cOpaquePointer.copy(nullable = true))
      // #631 review 1: taking the pointer throws for a closed reference.
      .addCode(kotlinPointerOrFail(kotlinWinRTTryUnbox("handle")))
      .build(),
  )
  val adopt: String = symbols.winrtAdoptAnyExport()
  addFunction(
    FunSpec.builder("export_$adopt")
      .addAnnotation(cNameAnnotation(adopt, owner.copy(role = "winrt any adopt")))
      .addParameter("pointer", cOpaquePointer)
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .returns(cOpaquePointer.copy(nullable = true))
      .addCode(kotlinPointerOrFail(kotlinWinRTAdoptAny("pointer", types)))
      .build(),
  )
}

/**
 * ADR-245 decision 9: the two Kotlin helpers every struct edge calls, the adapter's `read` and
 * `write` over a pinned `ByteArray` of `layout.sizeBytes`. Bytes of any other length are a C#
 * struct of another size, refused before one is read.
 */
private fun FileSpec.Builder.addWinRTStructHelpers() {
  listOf("usePinned", "addressOf", "toLong").forEach { member ->
    addImport("kotlinx.cinterop", member)
  }
  val t = TypeVariableName("T")
  val adapter: ParameterizedTypeName =
    ClassName.bestGuess(KotlinWinRTContract.STRUCT_ADAPTER).parameterizedBy(t)
  val address: String = KotlinWinRTContract.RAW_ADDRESS
  addFunction(
    FunSpec.builder(WINRT_STRUCT_OF)
      .addModifiers(KModifier.PRIVATE)
      .addTypeVariable(t)
      .addParameter("adapter", adapter)
      .addParameter("bytes", ByteArray::class)
      .returns(t)
      .addCode(
        """
        |check(bytes.size.toLong() == adapter.layout.sizeBytes) {
        |  "A WinRT struct of ${'$'}{adapter.layout.sizeBytes} bytes arrived as ${'$'}{bytes.size}"
        |}
        |return bytes.usePinned { pinned -> adapter.read($address(pinned.addressOf(0).toLong())) }
        |""".trimMargin(),
      )
      .build(),
  )
  addFunction(
    FunSpec.builder(WINRT_STRUCT_BYTES_OF)
      .addModifiers(KModifier.PRIVATE)
      .addTypeVariable(t)
      .addParameter("adapter", adapter)
      .addParameter("value", t)
      .returns(ByteArray::class)
      .addCode(
        """
        |val bytes = ByteArray(adapter.layout.sizeBytes.toInt())
        |bytes.usePinned { pinned -> adapter.write(value, $address(pinned.addressOf(0).toLong())) }
        |return bytes
        |""".trimMargin(),
      )
      .build(),
  )
}

/**
 * ADR-245 decision 7: the two exports a `kotlin-winrt` enum needs at an erased position (a
 * collection's `Any`, a `Flow`, a `Result`, a lambda). The box takes the raw value and keeps the
 * enum itself behind a Kotlin handle; the unbox reads a Kotlin handle (borrowed: the C# caller
 * disposes it) and hands back the raw value C# casts to its enum.
 */
internal fun FileSpec.Builder.addWinRTValueBoxExports(
  values: Collection<BridgeType.ValueClass>,
  symbols: ForwardSymbolTable,
) {
  val (structs: List<BridgeType.ValueClass>, enums: List<BridgeType.ValueClass>) =
    values.partition { value -> value.winrtStruct }
  if (structs.isNotEmpty()) addWinRTStructHelpers()
  structs.forEach { struct ->
    val owner = ForwardExportOwnerTag(symbol = struct.qualifiedName, role = "winrt struct box")
    val box: String = symbols.winrtValueBoxExport(struct)
    addFunction(
      FunSpec.builder("export_$box")
        .addAnnotation(cNameAnnotation(box, owner))
        .addParameter("bytes", cOpaquePointer)
        .returns(cOpaquePointer)
        .addCode(
          "return NugetHandles.retain(" +
            "${struct.kotlinConstruct("bytes.asStableRef<kotlin.ByteArray>().get()")})\n",
        )
        .build(),
    )
    val unbox: String = symbols.winrtValueUnboxExport(struct)
    addFunction(
      FunSpec.builder("export_$unbox")
        .addAnnotation(cNameAnnotation(unbox, owner.copy(role = "winrt struct unbox")))
        .addParameter("handle", cOpaquePointer)
        .returns(cOpaquePointer)
        .addCode(
          "val struct = handle.asStableRef<Any>().get() as ${struct.kotlinStructType()}\n" +
            "return NugetHandles.retain($WINRT_STRUCT_BYTES_OF(${struct.kotlinStructAdapter()}, struct))\n",
        )
        .build(),
    )
  }
  enums.forEach { enum ->
    val unsigned: Boolean = enum.underlying == BridgeType.Primitive(PrimitiveKind.UINT)
    val raw = if (unsigned) UInt::class else Int::class
    val owner = ForwardExportOwnerTag(symbol = enum.qualifiedName, role = "winrt enum box")
    val box: String = symbols.winrtValueBoxExport(enum)
    addFunction(
      FunSpec.builder("export_$box")
        .addAnnotation(cNameAnnotation(box, owner))
        .addParameter("value", raw)
        .returns(cOpaquePointer)
        .addCode("return NugetHandles.retain(${enum.qualifiedName}(value))\n")
        .build(),
    )
    val unbox: String = symbols.winrtValueUnboxExport(enum)
    addFunction(
      FunSpec.builder("export_$unbox")
        .addAnnotation(cNameAnnotation(unbox, owner.copy(role = "winrt enum unbox")))
        .addParameter("handle", cOpaquePointer)
        .returns(raw)
        .addCode(
          "return (handle.asStableRef<Any>().get() as ${enum.qualifiedName})" +
            ".${enum.underlyingPropertyName}\n",
        )
        .build(),
    )
  }
}
