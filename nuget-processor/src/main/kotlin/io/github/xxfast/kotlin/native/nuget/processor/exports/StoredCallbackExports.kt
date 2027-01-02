package io.github.xxfast.kotlin.native.nuget.processor.exports

import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinIdentifier
import io.github.xxfast.kotlin.native.nuget.processor.asCSymbol
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Visibility
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import io.github.xxfast.kotlin.native.nuget.processor.cir.LAMBDA_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.SUSPEND_LAMBDA_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.expandAliases
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgeTypeClassifier
import io.github.xxfast.kotlin.native.nuget.processor.forward.BridgeType
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticKind
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardWriteClassifier
import io.github.xxfast.kotlin.native.nuget.processor.forward.unwrapNullable
import io.github.xxfast.kotlin.native.nuget.processor.forward.LegacyRefusedInterfaceBridgePair
import io.github.xxfast.kotlin.native.nuget.processor.forward.isEligibleSealedInterface
import io.github.xxfast.kotlin.native.nuget.processor.forward.isForwardLegacyAsyncRoute
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedInterfaceBridgePair
import io.github.xxfast.kotlin.native.nuget.processor.forward.isValueClass
import io.github.xxfast.kotlin.native.nuget.processor.forward.winrtDelegateOrNull
import io.github.xxfast.kotlin.native.nuget.processor.forward.winrtDelegateOrSelf

/**
 * Detects `add{X}`/`remove{X}` (or `subscribe{X}`/`unsubscribe{X}`) method pairs where the
 * paired parameter is a Kotlin interface type (not a lambda). Returns the (add, remove) pairs.
 *
 * @see <a href="https://github.com/xxfast/kotlin-native-nuget/blob/main/docs/adr/039-interface-bridging.md">ADR-039: Interface bridging</a>
 */
internal fun findInterfaceBridgePairs(
  methods: List<KSFunctionDeclaration>,
): List<Pair<KSFunctionDeclaration, KSFunctionDeclaration>> = methods
  .listenerPairs { method ->
    method.listenerParameter { isListenerInterface() }
      ?.type?.resolve()?.expandAliases()?.declaration?.qualifiedName?.asString()
  }
  // Only the last declared `remove{X}` can be the half: an earlier one would pair up members that
  // the routes of an abstract class, a sealed base or an interface can't bind as a subscription.
  .filter { (_, remove) -> remove == methods.last { it.simpleName == remove.simpleName } }

/**
 * Every `add{X}`/`remove{X}` (or `subscribe{X}`/`unsubscribe{X}`) pair in the receiver whose two
 * halves take the same [listener] (null for a method that takes none). A `remove` overload that
 * takes something else belongs to no pair, and neither does a `suspend` or `Flow` member: those
 * bind on their own route.
 */
private fun List<KSFunctionDeclaration>.listenerPairs(
  listener: (KSFunctionDeclaration) -> Any?,
): List<Pair<KSFunctionDeclaration, KSFunctionDeclaration>> = flatMap { add ->
  val name: String = add.simpleName.asString()
  val prefix: String = listOf("add", "subscribe")
    .find { prefix -> name.startsWith(prefix) && name.length > prefix.length }
    ?: return@flatMap emptyList()
  val taken: Any = listener(add) ?: return@flatMap emptyList()
  val removes: List<KSFunctionDeclaration> = listOf("remove", "unsubscribe")
    .map { removePrefix -> removePrefix + name.removePrefix(prefix) }
    .map { removeName -> filter { method -> method.simpleName.asString() == removeName } }
    .firstOrNull { named -> named.isNotEmpty() }
    .orEmpty()
  removes
    .filter { remove -> listener(remove) == taken }
    .map { remove -> add to remove }
    .filterNot { pair -> pair.toList().any { it.isForwardLegacyAsyncRoute() } }
}

/**
 * The parameter a subscription is about: the only one that [matches], first, with every other one
 * optional (a default or a `vararg`). The subscribe export passes the listener and nothing else, so
 * a pair that needs more (`addTap(listener, source)`) is no subscription.
 */
private fun KSFunctionDeclaration.listenerParameter(
  matches: KSType.() -> Boolean,
): KSValueParameter? {
  val listener: KSValueParameter =
    parameters.singleOrNull { parameter -> parameter.type.resolve().matches() } ?: return null
  if (listener !== parameters.first()) return null
  // The classifier reads the default an `actual` or an override cannot restate.
  val defaults: List<Boolean> = ForwardWriteClassifier.current?.memberDefaultFlags(this)
    ?: parameters.map { parameter -> parameter.hasDefault }
  val isAlone: Boolean = parameters.withIndex()
    .all { (index, other) -> other === listener || defaults[index] || other.isVararg }
  return listener.takeIf { isAlone }
}

/** A Kotlin function type, as a stored callback pair takes one. */
private fun KSType.isLambda(): Boolean =
  expandAliases().declaration.qualifiedName?.asString() in LAMBDA_TYPES

/**
 * Whether a C# class can implement [this] for the library to call: an interface C# doesn't have yet.
 * A bound C# interface, a WinRT interface and a WinRT delegate (a Kotlin `fun interface`) are C#'s
 * own types, so a pair over one is two ordinary members.
 */
private fun KSType.isListenerInterface(): Boolean {
  val declaration: KSClassDeclaration? = expandAliases().declaration as? KSClassDeclaration
  if (declaration?.classKind != ClassKind.INTERFACE) return false
  val type: BridgeType = ForwardWriteClassifier.current?.classify(this) ?: return true
  if (type.winrtDelegateOrSelf().winrtDelegateOrNull() != null) return false
  return type.unwrapNullable() !is BridgeType.BoundInterface
}

/** A lambda and what it takes and returns, by name: whether two halves take the same listener. */
private fun KSValueParameter.lambdaSignature(): List<String?> {
  val type: KSType = type.resolve().expandAliases()
  return (listOf(type) + type.arguments.map { it.type?.resolve()?.expandAliases() })
    .map { it?.declaration?.qualifiedName?.asString() }
}

/**
 * Detects `add{X}`/`remove{X}` (or `subscribe{X}`/`unsubscribe{X}`) method pairs that both
 * accept the same single lambda parameter. Returns the (add, remove) pairs.
 *
 * @see <a href="https://github.com/xxfast/kotlin-native-nuget/blob/main/docs/adr/037-stored-callbacks.md">ADR-037: Stored callbacks</a>
 */
internal fun findStoredCallbackPairs(
  methods: List<KSFunctionDeclaration>,
): List<Pair<KSFunctionDeclaration, KSFunctionDeclaration>> = methods
  .listenerPairs { method -> method.listenerParameter { isLambda() }?.lambdaSignature() }
  .distinctBy { (add, _) -> add }

/**
 * Why this half of an `add`/`remove` pair over one lambda does not bind, or null when it is no such
 * half. The pair needs more than its listener ([listenerParameter]), so it is no subscription, and
 * as two per-call members C# would free the delegate when `AddX` returns while Kotlin still holds
 * the listener.
 *
 * Read off the type that declares both halves, so an override of one of them is refused with the
 * other. A pair C# declares on `I<Name>` stays, because every class that implements it has to carry
 * both members. An eligible sealed interface is an abstract class in C#, so its pair is refused.
 */
internal fun KSFunctionDeclaration.refusedStoredCallback(
  classifier: ForwardBridgeTypeClassifier,
): LegacyRefusedInterfaceBridgePair? {
  if (onlyLambda() == null) return null
  val root: KSFunctionDeclaration =
    generateSequence(this) { method -> method.findOverridee() as? KSFunctionDeclaration }.last()
  val owner: KSClassDeclaration = root.parentDeclaration as? KSClassDeclaration ?: return null
  val isDeclaredInterface: Boolean = owner.classKind == ClassKind.INTERFACE &&
      !owner.isEligibleSealedInterface() &&
      owner.qualifiedName?.asString() in classifier.exportedObjectHandles
  if (isDeclaredInterface) return null
  val candidates: List<KSFunctionDeclaration> = owner.getDeclaredFunctions()
    .filter { method -> method.getVisibility() == Visibility.PUBLIC }
    .filter { method -> method.findOverridee() == null }
    .toList()
  // A pair over a lone `suspend` lambda reads as a listener interface, which refuses it by name.
  val subscribed: Set<KSFunctionDeclaration> =
    (findStoredCallbackPairs(candidates) + findInterfaceBridgePairs(candidates))
      .flatMap { pair -> pair.toList() }
      .toSet()
  if (root in subscribed) return null
  val (add: KSFunctionDeclaration, remove: KSFunctionDeclaration) = candidates
    .listenerPairs { method -> method.onlyLambda()?.lambdaSignature() }
    .firstOrNull { pair -> root in pair.toList() }
    ?: return null
  return LegacyRefusedInterfaceBridgePair(
    kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
    reason = "the `${add.simpleName.asString()}` / `${remove.simpleName.asString()}` " +
        "stored-callback pair is not bound: a subscription passes the listener and nothing " +
        "else, and one of the two needs more or does not take it first",
    hint = "take the listener first in both and give every other parameter a default, or rename " +
        "them if the lambda is only called before they return",
  )
}

/** The one lambda this member takes, plain or `suspend`, wherever it sits. */
private fun KSFunctionDeclaration.onlyLambda(): KSValueParameter? =
  parameters.singleOrNull { parameter ->
    val name: String? =
      parameter.type.resolve().expandAliases().declaration.qualifiedName?.asString()
    name in LAMBDA_TYPES || name in SUSPEND_LAMBDA_TYPES
  }

/**
 * Generates two `@CName` exports for a stored-callback pair:
 * - A subscribe export that creates a bridge lambda, registers it with the Kotlin object,
 *   and returns an opaque unregister-closure handle.
 * - An unsubscribe export that invokes and disposes the closure handle.
 *
 * Uses the closure-StableRef approach: no global registry map; the unregister closure
 * captures both the object reference and the bridge lambda by reference.
 *
 * Enum lambda arg types are passed as their ordinal `Int` (not as StableRef handles).
 */
internal fun FileSpec.Builder.addStoredCallbackExports(
  addMethod: KSFunctionDeclaration,
  removeMethod: KSFunctionDeclaration,
  qualifiedClassName: String,
  classPrefix: String,
  // ADR-239: the receiver is a generic owner read erased (`Crate<Any?>`), which only the
  // managed-listener route can carry: it never spells the listener's `T`.
  erasedOwner: Boolean = false,
) {
  val addMethodName: String = addMethod.simpleName.asString()
  val removeMethodName: String = removeMethod.simpleName.asString()

  val lambdaParam = addMethod.parameters.firstOrNull { param ->
    param.type.resolve().expandAliases().declaration.qualifiedName?.asString() in LAMBDA_TYPES
  } ?: return

  val lambdaType: KSType = lambdaParam.type.resolve().expandAliases()
  val lambdaArgTypes: List<KSType> = lambdaType.arguments.dropLast(1)
    .mapNotNull { it.type?.resolve()?.expandAliases() }
  val lambdaArity: Int = lambdaArgTypes.size

  if (erasedOwner || lambdaType.usesManagedListener()) {
    addResultStoredCallbackExports(addMethod, removeMethod, qualifiedClassName, classPrefix)
    return
  }

  // Determine whether each arg is an enum (ordinal Int) or reference type
  data class ArgInfo(val qualifiedName: String, val isEnum: Boolean)
  val argInfos: List<ArgInfo> = lambdaArgTypes.map { argType ->
    val isEnum: Boolean = (argType.declaration as? KSClassDeclaration)
      ?.classKind == ClassKind.ENUM_CLASS
    ArgInfo(
      qualifiedName = argType.declaration.qualifiedName?.asString()
        ?: argType.declaration.simpleName.asString(),
      isEnum = isEnum,
    )
  }

  // CFunction signature: enum args -> Int, reference args -> COpaquePointer?, arity-0 -> userData
  val cfuncArgTypes: String = buildString {
    argInfos.forEach { info ->
      if (info.isEnum) append("Int, ")
      else append("COpaquePointer?, ")
    }
    append("COpaquePointer, ")  // userData is always last
    // ADR-161: the trailing error slot, on every user-code callback half.
    append("COpaquePointer?")
  }
  val cfuncSignature: String = "($cfuncArgTypes) -> Unit"

  // Bridge lambda type annotation (fully qualified so no import needed)
  val bridgeLambdaType: String = if (lambdaArity == 0) {
    "() -> Unit"
  } else {
    val args: String = argInfos.joinToString(", ") { it.qualifiedName }
    "($args) -> Unit"
  }

  // Bridge lambda body
  val lambdaParamDecl: String = if (lambdaArity == 0) "" else {
    " " + argInfos.indices.joinToString(", ") { "arg$it" } + " ->"
  }

  val bridgeBodyLines: String = buildString {
    // Marshal each arg before the fn.invoke call
    argInfos.forEachIndexed { i, info ->
      if (!info.isEnum) {
        val argSimpleName: String = info.qualifiedName.substringAfterLast('.')
        // A `Boolean` rides the handle wire like every other scalar: the `CFunction` slot above is
        // a pointer and the C# half reads it with `FromHandle<bool>`. Passing a `Byte` here did
        // not compile.
        when (argSimpleName) {
          "String" -> appendLine("    val arg${i}Ref = NugetHandles.retain(arg$i as Any)")
          else -> appendLine("    val arg${i}Ref = NugetHandles.retain(arg$i)")
        }
      }
    }

    // Build fn.invoke argument list
    val invokeArgs: String = buildString {
      argInfos.forEachIndexed { i, info ->
        if (info.isEnum) append("arg$i.ordinal, ") else append("arg${i}Ref, ")
      }
      append("userData, nugetErr")
    }
    // ADR-161: a throwing stored listener surfaces as a `NugetManagedException` wherever the Kotlin
    // object invokes its listeners, which is ordinary Kotlin semantics for a throwing listener.
    appendLine("    nugetCallbackCall { nugetErr -> fn.invoke($invokeArgs) }")

    // ADR-036 amendment (2026-09-11): the C# thunk owns a handle-passed argument, exactly as on
    // the per-call and interface-bridge routes. Nothing is released here.
  }

  val subscribeBody: String = buildString {
    appendLine("return try {")
    appendLine("  val obj = handle.asStableRef<$qualifiedClassName>().get()")
    appendLine("  val fn = listenerPtr.reinterpret<CFunction<$cfuncSignature>>()")
    appendLine("  val bridge: $bridgeLambdaType = {$lambdaParamDecl")
    append(bridgeBodyLines)
    appendLine("  }")
    appendLine("  obj.${addMethodName.kotlinIdentifier()}(bridge)")
    val remove: String = removeMethodName.kotlinIdentifier()
    appendLine("  val unregister: () -> Unit = { obj.$remove(bridge) }")
    appendLine("  NugetHandles.retain(unregister)")
    appendLine("} catch (e: Throwable) {")
    appendLine(
      "  if (errorOut != null) errorOut.reinterpret<COpaquePointerVar>().pointed.value = " +
        "NugetHandles.retain(buildError(e, ::nugetMappedType))"
    )
    appendLine("  null")
    append("}")
  }

  addFunction(
    FunSpec.builder("export_${classPrefix}_${addMethodName.asCSymbol()}")
      .addAnnotation(cNameAnnotation("${classPrefix}_$addMethodName", ownedBy(addMethod)))
      .addParameter("handle", cOpaquePointer)
      .addParameter("listenerPtr", cOpaquePointer)
      .addParameter("userData", cOpaquePointer)
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .returns(cOpaquePointer.copy(nullable = true))
      .addCode(subscribeBody)
      .build()
  )

  val unsubscribeBody: String = buildString {
    appendLine("val ref = subscriptionHandle.asStableRef<() -> Unit>()")
    appendLine("ref.get().invoke()")
    append("NugetHandles.release(ref.asCPointer())")
  }

  addFunction(
    FunSpec.builder("export_${classPrefix}_${removeMethodName.asCSymbol()}")
      .addAnnotation(cNameAnnotation("${classPrefix}_$removeMethodName", ownedBy(removeMethod)))
      .addParameter("handle", cOpaquePointer)
      .addParameter("subscriptionHandle", cOpaquePointer)
      .addCode(unsubscribeBody)
      .build()
  )
}

/**
 * ADR-116 amendment (2026-09-13): a sealed arm's **stored-callback** `add`/`remove` pairs
 * (ADR-037), the fourth legacy route re-keyed onto the arm after ADR-118's suspend, ADR-124's flow
 * and the per-call lambda route. One selector for the three halves that must agree on the member
 * set (the Kotlin export loop in `NugetProcessor`, `translateSealedClass` and the
 * `hasStoredCallbackMethods` import gate), shaped after [forwardArmLambdaMethods].
 *
 * Pair detection runs on the structural candidate list and the routability refusals are applied to
 * the pair as a whole: a refused half takes its partner with it, rather than leaving a half-pair
 * whose `Dispose()` would call an export nothing emitted.
 */
internal fun KSClassDeclaration.forwardArmStoredCallbackPairs(
  classifier: ForwardBridgeTypeClassifier,
): List<Pair<KSFunctionDeclaration, KSFunctionDeclaration>> =
  findStoredCallbackPairs(forwardArmCallbackCandidates().filter { it.hasLegacyLambdaParameter() })
    .filter { (add, remove) ->
      add.isArmCallbackRoutable(classifier) && remove.isArmCallbackRoutable(classifier)
    }

/**
 * The interface-bridge (ADR-039) twin of [forwardArmStoredCallbackPairs]: a sealed arm's
 * `add`/`remove` pair whose parameter is a Kotlin interface rather than a lambda, which binds as
 * `IDisposable AddX(IListener listener)` on the arm.
 *
 * Selected from the candidates that carry **no** lambda parameter, the same partition
 * `translateClass` makes for an ordinary class (`normalMethods`), so a pair cannot be claimed by
 * both pair routes.
 */
internal fun KSClassDeclaration.forwardArmInterfaceBridgePairs(
  classifier: ForwardBridgeTypeClassifier,
): List<Pair<KSFunctionDeclaration, KSFunctionDeclaration>> =
  findInterfaceBridgePairs(
    forwardArmCallbackCandidates().filterNot { it.hasLegacyLambdaParameter() },
  )
    .filter { (add, remove) ->
      add.isArmCallbackRoutable(classifier) && remove.isArmCallbackRoutable(classifier)
    }
    // ADR-090 / ADR-039 amendments (2026-09-26): an overloaded listener member, or one whose
    // parameter or return the route cannot carry, is refused by name.
    .filter { (add, _) -> classifier.legacyRefusedInterfaceBridgePair(add) == null }

/**
 * ADR-239: whether a stored listener rides the managed-lambda route rather than the void thunk:
 * it returns something other than `Unit`, or takes a payload the void thunk has no wire for (a
 * nullable, a type parameter, `Char`, `Instant`, `Duration`, `Uuid`, `ByteArray`, a collection or a
 * value class).
 * ADR-245 slice 5: or a bound C# interface or a WinRT object or struct, which the void thunk spelled
 * by its bare name (CS0234) and read as no box at all.
 * The C# half mints the delegate into a Kotlin lambda with `nuget_func_from_managed` (ADR-236's
 * setter mechanism), which reads every payload with `NugetMarshal.FromHandle<T>` and boxes every
 * result with `NugetMarshal.Wrap`, and hands that lambda's handle to the subscribe export.
 */
internal fun KSType.usesManagedListener(): Boolean {
  val components: List<KSType> = arguments.mapNotNull { it.type?.resolve()?.expandAliases() }
  if (components.lastOrNull()?.declaration?.qualifiedName?.asString() != "kotlin.Unit") return true
  return components.dropLast(1).any { payload ->
    val name: String = payload.declaration.qualifiedName?.asString().orEmpty()
    val isValueClassPayload: Boolean =
      (payload.declaration as? KSClassDeclaration)?.isValueClass() == true
    payload.isMarkedNullable || payload.declaration is KSTypeParameter ||
        name in MANAGED_LISTENER_PAYLOADS ||
        name.startsWith("kotlin.collections.") ||
        isValueClassPayload ||
        payload.isBoundPayload()
  }
}

/** ADR-245 slice 5: whether the module's classifier reads [this] as a type C# already has. */
private fun KSType.isBoundPayload(): Boolean {
  val type: BridgeType? = ForwardWriteClassifier.current?.classify(this)?.unwrapNullable()
  return type is BridgeType.BoundInterface || (type as? BridgeType.ValueClass)?.isWinRTValue == true
}

private val MANAGED_LISTENER_PAYLOADS: Set<String> = setOf(
  "kotlin.Char", "kotlin.time.Instant", "kotlin.time.Duration", "kotlin.uuid.Uuid",
  "kotlin.ByteArray",
)

/**
 * ADR-239: the subscribe/unsubscribe exports of a stored pair whose listener has a result. Same
 * ABI as the `Unit` route (`handle, listenerPtr, userData, errorOut`), so the C# imports do not
 * change shape: `listenerPtr` is the retained handle of the Kotlin lambda minted over the C#
 * delegate, consumed here, and `userData` is unused (C# passes null, so it is nullable here).
 * The lambda's own cleaner frees the delegate's key once the owner drops it after `remove`.
 */
private fun FileSpec.Builder.addResultStoredCallbackExports(
  addMethod: KSFunctionDeclaration,
  removeMethod: KSFunctionDeclaration,
  qualifiedClassName: String,
  classPrefix: String,
) {
  val addMethodName: String = addMethod.simpleName.asString()
  val removeMethodName: String = removeMethod.simpleName.asString()
  val subscribeBody: String = buildString {
    appendLine("return try {")
    // Cast by inference at each call, so the listener's type (a generic owner's `T` included) is
    // never spelled here.
    appendLine("  val bridge: Any = try {")
    appendLine("    listenerPtr.asStableRef<Any>().get()")
    appendLine("  } finally {")
    appendLine("    NugetHandles.release(listenerPtr)")
    appendLine("  }")
    appendLine("  val obj = handle.asStableRef<$qualifiedClassName>().get()")
    appendLine("  obj.${addMethodName.kotlinIdentifier()}(nugetUncheckedCast(bridge))")
    val remove: String = removeMethodName.kotlinIdentifier()
    appendLine("  val unregister: () -> Unit = { obj.$remove(nugetUncheckedCast(bridge)) }")
    appendLine("  NugetHandles.retain(unregister)")
    appendLine("} catch (e: Throwable) {")
    appendLine(
      "  if (errorOut != null) errorOut.reinterpret<COpaquePointerVar>().pointed.value = " +
        "NugetHandles.retain(buildError(e, ::nugetMappedType))"
    )
    appendLine("  null")
    append("}")
  }
  addFunction(
    FunSpec.builder("export_${classPrefix}_${addMethodName.asCSymbol()}")
      .addAnnotation(cNameAnnotation("${classPrefix}_$addMethodName", ownedBy(addMethod)))
      .addParameter("handle", cOpaquePointer)
      .addParameter("listenerPtr", cOpaquePointer)
      .addParameter("userData", cOpaquePointer.copy(nullable = true))
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .returns(cOpaquePointer.copy(nullable = true))
      .addCode(subscribeBody)
      .build()
  )
  val unsubscribeBody: String = buildString {
    appendLine("val ref = subscriptionHandle.asStableRef<() -> Unit>()")
    appendLine("ref.get().invoke()")
    append("NugetHandles.release(ref.asCPointer())")
  }
  addFunction(
    FunSpec.builder("export_${classPrefix}_${removeMethodName.asCSymbol()}")
      .addAnnotation(cNameAnnotation("${classPrefix}_$removeMethodName", ownedBy(removeMethod)))
      .addParameter("handle", cOpaquePointer)
      .addParameter("subscriptionHandle", cOpaquePointer)
      .addCode(unsubscribeBody)
      .build()
  )
}
