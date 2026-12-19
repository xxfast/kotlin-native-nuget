package io.github.xxfast.kotlin.native.nuget.processor

import io.github.xxfast.kotlin.native.nuget.processor.forward.getAllPlainProperties
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinImports
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedExtensionReceiver
import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.findActualType
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Visibility
import com.google.devtools.ksp.symbol.Variance
import com.squareup.kotlinpoet.AnnotationSpec
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.ksp.writeTo
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirFile
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirMarshalHelper
import io.github.xxfast.kotlin.native.nuget.processor.cir.KOTLIN_EXCEPTION_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.KotlinExceptionRow
import io.github.xxfast.kotlin.native.nuget.processor.cir.withMethodTypeParameterConstraints
import io.github.xxfast.kotlin.native.nuget.processor.cir.withoutRegionMarkers
import io.github.xxfast.kotlin.native.nuget.processor.cir.withWinRTMembers
import io.github.xxfast.kotlin.native.nuget.processor.cir.withoutUnboundWinRTValues
import io.github.xxfast.kotlin.native.nuget.processor.exports.addFlowArgumentExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addBoundInterfaceBoxExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addWinRTAnyExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addWinRTValueBoxExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addThrowableBoxExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addRetainHandleExport
import io.github.xxfast.kotlin.native.nuget.processor.exports.moduleClassifierInstall
import io.github.xxfast.kotlin.native.nuget.processor.exports.nugetMappedTypeFunction
import io.github.xxfast.kotlin.native.nuget.processor.exports.nugetRowTypeFunction
import io.github.xxfast.kotlin.native.nuget.processor.cir.nativePrefix
import io.github.xxfast.kotlin.native.nuget.processor.cir.CirRenderer
import io.github.xxfast.kotlin.native.nuget.processor.cir.resolveDocLinks
import io.github.xxfast.kotlin.native.nuget.processor.cir.withSkipRemarks
import io.github.xxfast.kotlin.native.nuget.processor.cir.withoutEmptyStaticClasses
import io.github.xxfast.kotlin.native.nuget.processor.cir.withoutCollidingResultTries
import io.github.xxfast.kotlin.native.nuget.processor.cir.mapPackageToNamespace
import io.github.xxfast.kotlin.native.nuget.processor.cir.NugetContext
import io.github.xxfast.kotlin.native.nuget.processor.cir.FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.MUTABLE_STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.MutableStateFlowElement
import io.github.xxfast.kotlin.native.nuget.processor.cir.classifyMutableStateFlowElement
import io.github.xxfast.kotlin.native.nuget.processor.cir.MUTABLE_SHARED_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.SharedFlowSurface
import io.github.xxfast.kotlin.native.nuget.processor.cir.sharedFlowSurface
import io.github.xxfast.kotlin.native.nuget.processor.cir.MutableStateFlowReadOnlyElement
import io.github.xxfast.kotlin.native.nuget.processor.cir.readOnlyMutableStateFlowElement
import io.github.xxfast.kotlin.native.nuget.processor.cir.expandAliases
import io.github.xxfast.kotlin.native.nuget.processor.cir.isMutableStateFlowElementWritable
import io.github.xxfast.kotlin.native.nuget.processor.cir.translate
import io.github.xxfast.kotlin.native.nuget.processor.exports.addClassExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addCompanionExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addEnumExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.isCompilerOwnedMember
import io.github.xxfast.kotlin.native.nuget.processor.exports.publicCompanion
import io.github.xxfast.kotlin.native.nuget.processor.exports.refusedLegacyLambdaShape
import io.github.xxfast.kotlin.native.nuget.processor.exports.addFlowMethodExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.hasLegacyFlowReturn
import io.github.xxfast.kotlin.native.nuget.processor.exports.addFlowPropertyExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.declaresOrInheritsFlowMember
import io.github.xxfast.kotlin.native.nuget.processor.exports.forwardArmFlowMethods
import io.github.xxfast.kotlin.native.nuget.processor.exports.forwardArmLambdaMethods
import io.github.xxfast.kotlin.native.nuget.processor.exports.forwardArmStoredCallbackPairs
import io.github.xxfast.kotlin.native.nuget.processor.exports.forwardArmInterfaceBridgePairs
import io.github.xxfast.kotlin.native.nuget.processor.exports.forwardArmFlowProperties
import io.github.xxfast.kotlin.native.nuget.processor.exports.addInterfaceBridgeFactoryExport
import io.github.xxfast.kotlin.native.nuget.processor.exports.addHotFlowHandleExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addInterfaceExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addLambdaParamMethodExport
import io.github.xxfast.kotlin.native.nuget.processor.exports.addStoredCallbackExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addInterfaceBridgeExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.findStoredCallbackPairs
import io.github.xxfast.kotlin.native.nuget.processor.exports.findInterfaceBridgePairs
import io.github.xxfast.kotlin.native.nuget.processor.exports.hasLegacyLambdaParameter
import io.github.xxfast.kotlin.native.nuget.processor.exports.addExtensionFunctionExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addExtensionPropertyExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addObjectExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.NUGET_RUNTIME_MEMBERS
import io.github.xxfast.kotlin.native.nuget.processor.exports.NUGET_RUNTIME_PACKAGE
import io.github.xxfast.kotlin.native.nuget.processor.exports.addPropertyExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addSealedClassExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addSealedDiscriminatorExport
import io.github.xxfast.kotlin.native.nuget.processor.exports.addSuspendClassMethodExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addSuspendFunctionExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addStaticSuspendExports
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardStaticSuspendMember
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardStaticSuspendOwner
import io.github.xxfast.kotlin.native.nuget.processor.forward.staticSuspendRouteMembers
import io.github.xxfast.kotlin.native.nuget.processor.forward.staticSuspendCandidates
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardStaticFlowMember
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardStaticFlowOwner
import io.github.xxfast.kotlin.native.nuget.processor.forward.staticFlowCandidates
import io.github.xxfast.kotlin.native.nuget.processor.forward.staticFlowRouteMembers
import io.github.xxfast.kotlin.native.nuget.processor.exports.addStaticFlowExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.addValueClassExports
import io.github.xxfast.kotlin.native.nuget.processor.exports.isCompilerOwnedDeclaration
import io.github.xxfast.kotlin.native.nuget.processor.forward.BOUND_SKIP_REASONS
import io.github.xxfast.kotlin.native.nuget.processor.forward.BridgeType
import io.github.xxfast.kotlin.native.nuget.processor.forward.COMPANION_OWNER_INTERFACE
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardCarrierlessCompanion
import io.github.xxfast.kotlin.native.nuget.processor.forward.carrierlessCompanionDrops
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpAsyncMemberName
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpMemberName
import io.github.xxfast.kotlin.native.nuget.processor.forward.NUGET_BINDING_MARKER
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardValueClassUnderlying
import io.github.xxfast.kotlin.native.nuget.processor.forward.validateCSharpNames
import io.github.xxfast.kotlin.native.nuget.processor.forward.valueClassUnderlying
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgeTypeContext
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgeTypeClassifier
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardWriteClassifier
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardAbiRole
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardCallableCatalogEntry
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardNativeCall
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardCallablePlan
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardCallablePlanCatalog
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardCallablePlanner
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnostic
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticOwner
import io.github.xxfast.kotlin.native.nuget.processor.forward.ownedBy
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardDiagnosticOwner
import io.github.xxfast.kotlin.native.nuget.processor.forward.isKotlinWinRTDeclaration
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardFileClassOwner
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticKind
import io.github.xxfast.kotlin.native.nuget.processor.forward.MAX_OPTIONAL_DEFAULTS
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardExportOwners
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardPlanSkipReason
import io.github.xxfast.kotlin.native.nuget.processor.forward.diagnosticHint
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticSeverity
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticSink
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardGuardName
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardMemberGenericRefusal
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardOwnerTypeName
import io.github.xxfast.kotlin.native.nuget.processor.forward.guarded
import io.github.xxfast.kotlin.native.nuget.processor.forward.internalFailureDetail
import io.github.xxfast.kotlin.native.nuget.processor.forward.wholeRoundFailureDiagnostic
import io.github.xxfast.kotlin.native.nuget.processor.forward.PackageScope
import io.github.xxfast.kotlin.native.nuget.processor.forward.matchesDeclaration
import io.github.xxfast.kotlin.native.nuget.processor.forward.escalatedForStrictDependencyTypes
import io.github.xxfast.kotlin.native.nuget.processor.forward.renderForwardDiagnosticsJson
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticTrackingLogger
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardPropertyPlan
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgeInterfacePlan
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgeAsync
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgePlanOutcome
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardInterfaceBridgePlanner
import io.github.xxfast.kotlin.native.nuget.processor.forward.unimplementableInterfaceDiagnostic
import io.github.xxfast.kotlin.native.nuget.processor.forward.unwrapNullable
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardPropertyPlanner
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardReachabilityBucket
import io.github.xxfast.kotlin.native.nuget.processor.forward.isArmOfIneligibleSealedInterface
import io.github.xxfast.kotlin.native.nuget.processor.forward.isErasedInterfaceMember
import io.github.xxfast.kotlin.native.nuget.processor.forward.mentionsAny
import io.github.xxfast.kotlin.native.nuget.processor.forward.isSealedInterfaceOverDeclaredArms
import io.github.xxfast.kotlin.native.nuget.processor.forward.declaredArmsIneligibility
import io.github.xxfast.kotlin.native.nuget.processor.forward.isEligibleSealedInterface
import io.github.xxfast.kotlin.native.nuget.processor.forward.isEligibleSealedType
import io.github.xxfast.kotlin.native.nuget.processor.forward.intermediateGenericSealedArms
import io.github.xxfast.kotlin.native.nuget.processor.forward.isSealedInterface
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardAsyncInterfaces
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardInterfaceFlowProperties
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardInterfaceFlowMethods
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardInterfaceSuspendMethods
import io.github.xxfast.kotlin.native.nuget.processor.exports.returnsForwardFlow
import io.github.xxfast.kotlin.native.nuget.processor.exports.isForwardFlowType
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDeclaredTypeNames
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardSubclassMemberNames
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardUnroutedMembers
import io.github.xxfast.kotlin.native.nuget.processor.forward.isEnumArm
import io.github.xxfast.kotlin.native.nuget.processor.forward.isForwardArmMember
import io.github.xxfast.kotlin.native.nuget.processor.forward.isSealedSubclass
import io.github.xxfast.kotlin.native.nuget.processor.forward.sealedInterfaceIneligibility
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardReachabilityClosure
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardReachabilityResult
import io.github.xxfast.kotlin.native.nuget.processor.forward.addForwardKotlinPlanExport
import io.github.xxfast.kotlin.native.nuget.processor.forward.calls
import io.github.xxfast.kotlin.native.nuget.processor.forward.diagnosticReason
import io.github.xxfast.kotlin.native.nuget.processor.forward.isForwardLegacyAsyncRoute
import io.github.xxfast.kotlin.native.nuget.processor.forward.isValueClass
import io.github.xxfast.kotlin.native.nuget.processor.forward.isReifiedWithUnspellableBound
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyFlowElement
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyFlowElementInterface
import io.github.xxfast.kotlin.native.nuget.processor.cir.LAMBDA_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedFlowElement
import io.github.xxfast.kotlin.native.nuget.processor.forward.LegacyRefusedInterfaceBridgePair
import io.github.xxfast.kotlin.native.nuget.processor.forward.boxesIntoKotlin
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedInterfaceBridgePair
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedParameter
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedReturn
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedReturnShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedFlowElementShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedParameterShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardLegacyParameterShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.asyncCallbackHolderType
import io.github.xxfast.kotlin.native.nuget.processor.forward.asyncKind
import io.github.xxfast.kotlin.native.nuget.processor.forward.HOT_FLOW_INPUT_HINT
import io.github.xxfast.kotlin.native.nuget.processor.forward.HOT_FLOW_INPUT_REASON
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardSkipPosition
import io.github.xxfast.kotlin.native.nuget.processor.forward.skipReason
import io.github.xxfast.kotlin.native.nuget.processor.forward.skipDetail
import io.github.xxfast.kotlin.native.nuget.processor.forward.optInMarker
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardSuperClass
import io.github.xxfast.kotlin.native.nuget.processor.forward.hasBridgeableName
import io.github.xxfast.kotlin.native.nuget.processor.forward.isForwardMemberOf
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardSuspendRouteMethods
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardSealedBaseAsyncMethods
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardSealedBaseFlowProperties
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardClassFlowMethods
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardClassFlowProperties
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardInterfaceHierarchy
import io.github.xxfast.kotlin.native.nuget.processor.forward.ownsMessage
import io.github.xxfast.kotlin.native.nuget.processor.forward.ownsSentence
import io.github.xxfast.kotlin.native.nuget.processor.forward.planFor
import io.github.xxfast.kotlin.native.nuget.processor.forward.toDiagnosticKind
import io.github.xxfast.kotlin.native.nuget.processor.forward.capturedTypeParameterOwners
import io.github.xxfast.kotlin.native.nuget.processor.forward.shadowedCapturedTypeParameter
import io.github.xxfast.kotlin.native.nuget.processor.forward.capturedMultiBoundTypeParameter
import io.github.xxfast.kotlin.native.nuget.processor.forward.hasUnspellableBound
import io.github.xxfast.kotlin.native.nuget.processor.cir.nestedCsName
import io.github.xxfast.kotlin.native.nuget.processor.cir.nestedInterfaceCsName

// A `@kotlin.native.CName`-annotated function is already a C-ABI export by definition (its native
// export name is fixed by the annotation itself). It must never be picked up by the forward
// exporter's own top-level-function scan and re-wrapped in another `export_*` C-ABI wrapper: the
// reverse-direction generator (`NugetGenerateBindingsTask`, ADR-048) emits exactly this shape for
// its registration functions — `@CName("nuget_..._register") public fun nuget_..._register(...)`
// — and those raw `COpaquePointer` parameters do not round-trip through this translator, which
// expects ordinary Kotlin-authored public API. Excluding any `@CName` function here is the general,
// robust fix: it protects against this exact class of bug for any future generated C export, not
// just this one registration function.
// ADR-062/ADR-064: ordinary synchronous callables the planner cannot plan and no named legacy
// route re-emits simply disappear from the generated C# API (never as an `IntPtr` / `"0"`
// fallback). Warn once per dropped callable through the named ForwardDiagnostic sink, naming the
// symbol and the specific kind, so a consumer whose `fun f(m: Map<K, V>)` vanishes from C# learns
// why. Every one of these is `SKIPPED_*` (warning), never `ERROR_*`: existing fixtures
// intentionally contain such declarations and generation must keep succeeding.
/** The nested declaration kinds [ForwardDiagnosticKind.SKIPPED_NESTED_DECLARATION] names. An
 *  `annotation class` is excluded: it is not declared in C# wherever it lives, and
 *  [ForwardDiagnosticKind.SKIPPED_ANNOTATION_CLASS] already says so. Shared with the ADR-066
 *  reachability closure, whose edge-B descent walks exactly the kinds ADR-133 can declare. */
internal val NESTED_DECLARATION_KINDS: Set<ClassKind> = setOf(
  ClassKind.CLASS,
  ClassKind.OBJECT,
  ClassKind.INTERFACE,
  ClassKind.ENUM_CLASS,
)

private fun KSClassDeclaration.nestedDeclarationKind(): String = when {
  // A `value class` is ClassKind.CLASS, so it is tested before the kind dispatch.
  isValueClass() -> "value class"
  classKind == ClassKind.ENUM_CLASS -> "enum class"
  classKind == ClassKind.OBJECT -> "object"
  classKind == ClassKind.INTERFACE -> "interface"
  else -> "class"
}

// ADR-064 amendment (2026-09-11): "once per public nested declaration" holds at any depth, so the
// walk recurses instead of reading one level of `declarations`. A non-public child is not reachable
// API and is not descended into, which matches the public filter the candidates already carry.
private fun KSClassDeclaration.nestedClassDeclarations(): Sequence<KSClassDeclaration> =
  declarations
    .filterIsInstance<KSClassDeclaration>()
    // Issue #223, widened by issue #235: a declaration a compiler wrote is neither declared nor
    // descended into. The predicate is shared with every member walk (`exports/Helpers.kt`), so a
    // synthesized declaration cannot come back through another route the way `$serializer` did.
    .filter { !it.isCompilerOwnedDeclaration() }
    // Kind before visibility, verified: `getVisibility()` on an enum entry read from a dependency
    // klib/jar throws `Internal KSP Error` out of its `modifiers` delegate, and an entry is never a
    // nested-declaration candidate anyway.
    .filter { it.classKind in NESTED_DECLARATION_KINDS }
    .filter { it.getVisibility() == Visibility.PUBLIC }
    .flatMap { nested ->
      // ADR-133: the walk descends into an `enum class` too. An enum owner stays DEFERRED (it has
      // no C# declaration block to nest into), but the deferred set is named, not silent, so
      // `Season.Almanac` has to be reached to be reported at all.
      sequenceOf(nested) + nested.nestedClassDeclarations()
    }

// ADR-133: the enclosing declaration chain, innermost-first, of a nested declaration.
private fun KSClassDeclaration.enclosingClassChain(): List<KSClassDeclaration> =
  generateSequence<KSDeclaration>(this) { it.parentDeclaration }
    .drop(1)
    .takeWhile { it is KSClassDeclaration }
    .filterIsInstance<KSClassDeclaration>()
    .toList()

/**
 * ADR-133: why this declaration cannot OWN a C# nested type, or null when it can.
 *
 * v1 declares children under a non-generic `class` or `object` (root or admitted
 * dependency) at any depth. Every other shape keeps ADR-064's named skip, with this text as the
 * reason, so a deferred nested declaration still says why instead of vanishing.
 */
internal fun KSClassDeclaration.unsupportedNestedOwnerReason(): String? = when {
  classKind == ClassKind.ENUM_CLASS ->
    "an `enum class` owner has no C# declaration block to nest a type into"
  // ADR-134: an `interface` owner and a sealed base/arm owner are admitted, so their arms are
  // gone from here. The kind arm admits INTERFACE beside CLASS and OBJECT; the generic arm below
  // is what keeps a variant type parameter's scope free of nested types (C# spec 19.4.9).
  classKind != ClassKind.CLASS && classKind != ClassKind.OBJECT &&
      classKind != ClassKind.INTERFACE ->
    "only a `class`, `object` or `interface` owner carries nested declarations"
  // ADR-196: a generic `class` owner's children live on a non-generic static holder beside it.
  // An interface has no such holder (it would be a static class named like an interface), and
  // the kind arm above admits INTERFACE, so this arm is what keeps `Feed<T> { class Entry }` out.
  classKind == ClassKind.INTERFACE && typeParameters.isNotEmpty() ->
    "a generic `interface` owner has no non-generic C# type to hold its nested declarations"
  // ADR-196: a captured inner class is the generic `Tin.Latch<T>` in C#, and a type nested in a
  // generic C# class can hold no `[DllImport]` (CS7042). Kotlin lets it own only inner classes.
  capturedTypeParameterOwners().isNotEmpty() ->
    "an `inner class` that captures a generic owner's type parameters is itself generic in C#"
  // ADR-141: no `inner` arm. An inner class owns only inner classes (Kotlin: "'Class' is
  // prohibited here" for anything else), and each one's receiver is its immediately enclosing
  // inner instance, so inner-of-inner is the same constructor shape one level down.
  isValueClass() -> "a `value class` owner has no nested-type slot"
  isCompanionObject -> "a companion object is folded into its owner's statics (ADR-013)"
  parentDeclaration is KSClassDeclaration && !isSealedSubclass() ->
    unsupportedNestedCandidateReason()
  else -> null
}

/** ADR-133: why this nested candidate itself is deferred, or null when it is declared. */
internal fun KSClassDeclaration.unsupportedNestedCandidateReason(): String? = when {
  // ADR-141: no `inner` arm here any more -- an inner class IS declared, with the outer instance as
  // its constructor's first parameter, at any depth. ADR-196: no generic arm either: a generic
  // nested class is `Outer.Inner<T>`, and an inner class of a generic owner is flattened onto the
  // owner's holder with the captured parameters first (`Tin.Tag<T, U>`), which C# cannot declare
  // when one of its own parameters reuses a captured name (CS0692).
  shadowedCapturedTypeParameter() != null -> {
    val (owner: KSClassDeclaration, name: String) = shadowedCapturedTypeParameter()!!
    "its type parameter `$name` shadows the captured type parameter of " +
        "`${owner.qualifiedName?.asString() ?: owner.simpleName.asString()}`"
  }
  capturedMultiBoundTypeParameter() != null -> {
    val (owner: KSClassDeclaration, name: String) = capturedMultiBoundTypeParameter()!!
    // ADR-198: a self-referencing bound (`T : Enum<T>`) has no erased type either.
    val selfReferencing: Boolean =
      owner.typeParameters.firstOrNull { it.name.asString() == name }?.hasUnspellableBound() == true
    val kind: String =
      if (selfReferencing) {
        "self-referencing-bounded"
      } else {
        "multi-bound"
      }
    "it captures the $kind type parameter `$name` of " +
        "`${owner.qualifiedName?.asString() ?: owner.simpleName.asString()}`, which has no " +
        "single erased type to read the outer instance back as"
  }
  modifiers.contains(Modifier.SEALED) ->
    "a nested sealed hierarchy is deferred (its arms would have to nest twice)"
  else -> null
}

/**
 * ADR-133: the whole deferral reason for a nested candidate -- its own shape first, then the
 * nearest enclosing declaration that cannot own it. Null means "declare it as `Owner.Nested`".
 */
internal fun KSClassDeclaration.nestedDeclarationDeferral(): String? {
  unsupportedNestedCandidateReason()?.let { return it }
  enclosingClassChain().forEach { owner ->
    owner.unsupportedNestedOwnerReason()?.let { reason ->
      val ownerName: String = owner.qualifiedName?.asString() ?: owner.simpleName.asString()
      return "its enclosing declaration `$ownerName` cannot own one: $reason"
    }
  }
  return null
}

/**
 * ADR-133 surface 6: what a nested type's name collides with in its owner, as the reason fragment
 * naming the other party and the remedy that fits it. The hint is per arm because only CS0102 has
 * a colliding member to rename; on CS0542 the other party is the owner type itself.
 */
internal sealed interface NestedOwnerScopeCollision {
  val reason: String
  val hint: String

  data object OwnerName : NestedOwnerScopeCollision {
    override val reason: String = "its owner's own name (CS0542)"
    override val hint: String =
      "rename the nested declaration, or its owner, so the two names differ"
  }

  data class Member(val name: String) : NestedOwnerScopeCollision {
    override val reason: String = "the member `$name` of the same C# type (CS0102)"
    override val hint: String =
      "rename the nested declaration, or the colliding member, or give the member a different " +
          "`@CSharpName`, so the two C# names differ"
  }
}

/**
 * ADR-133 surface 6: the owner-scope name this nested type collides with, or null. C# forbids a
 * member and a nested type sharing a name in the same declaring type (CS0102), and forbids a
 * nested type named like its owner (CS0542); Kotlin permits both, so `class Config` beside
 * `val config: Config` would otherwise generate uncompilable C#.
 */
internal fun KSClassDeclaration.nestedOwnerScopeCollision(): NestedOwnerScopeCollision? {
  val owner: KSClassDeclaration = parentDeclaration as? KSClassDeclaration ?: return null
  val name: String = simpleName.asString()
  // CS0542 compares the C# names, not the Kotlin ones: ADR-134 declares an `interface` owner's
  // child inside `public interface ICage`, so `interface Cage { class Cage }` is the legal
  // `ICage.Cage`. An ADR-112 eligible sealed interface renders as `public abstract class Beam` with
  // no `I` (issue #54), so `Beam.Beam` is still the error this arm exists for.
  val segments: List<String> = nestedCsName().split('.')
  if (segments.size >= 2 && segments[segments.size - 2] == segments.last()) {
    return NestedOwnerScopeCollision.OwnerName
  }
  // ADR-196: a generic class owner's children are declared on its non-generic holder, which has no
  // members, so a member of `Tin<T>` named like `Tin.Lid` shares no scope with it (no CS0102).
  // ADR-199: a generic sealed base or arm has one too, carrying its arms and nothing else.
  val ownerHasHolder: Boolean = owner.typeParameters.isNotEmpty() &&
      (owner.classKind == ClassKind.CLASS || owner.isEligibleSealedType())
  if (ownerHasHolder) return null
  // ADR-013 folds a companion's public members into the owner's C# class as statics (`const val`
  // included, see `CirClassTranslator`), so they share the one member-name scope the nested type is
  // declared in: `companion object { fun config(): Config }` beside `class Config` is CS0102 just
  // as an instance `val config` is. Static-ness is not part of a C# member name.
  val companion: KSClassDeclaration? = owner.publicCompanion()
  val companionMemberNames: List<String> = if (companion == null) {
    emptyList()
  } else {
    companion.getAllProperties()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .map { it.nestedScopeMemberName() }
      .toList() +
        companion.getAllFunctions()
          .filter { it.getVisibility() == Visibility.PUBLIC }
          .map { it.nestedScopeMemberName() }
          .toList()
  }
  val memberNames: List<String> =
    owner.getAllProperties().map { it.nestedScopeMemberName() }.toList() +
        owner.getAllFunctions().map { it.nestedScopeMemberName() }.toList() +
        companionMemberNames
  return if (name in memberNames) NestedOwnerScopeCollision.Member(name) else null
}

/**
 * The C# member name a nested type's name is compared with (ADR-133 surface 6): the rendered one,
 * so a `@CSharpName` that takes the nested type's name collides and one that renames away does not
 * (ADR-179), and a `suspend fun` is compared as the `{Name}Async` it renders. Compared unescaped,
 * like every collision key.
 */
private fun KSPropertyDeclaration.nestedScopeMemberName(): String =
  if (modifiers.contains(Modifier.CONST)) {
    simpleName.asString().replaceFirstChar { c -> c.uppercase() }
  } else {
    csharpMemberName()
  }

private fun KSFunctionDeclaration.nestedScopeMemberName(): String =
  if (modifiers.contains(Modifier.SUSPEND)) csharpAsyncMemberName() else csharpMemberName()

internal fun warnDroppedForwardCallables(
  catalog: ForwardCallablePlanCatalog,
  logger: KSPLogger,
  // ROADMAP line 37 / ADR-154: the author's own `exclude(...)` entries, so an excluded-type hint
  // quotes the entry that matched. Replaces the issue #55 `include(...)` scope list, which the
  // additive `admit(...)` hint no longer needs (ADR-154 §5).
  excludeEntries: List<String> = emptyList(),
  // ADR-154 §6: opt-in escalation of the two actionable dependency-scope refusals.
  strictDependencyTypes: Boolean = false,
  // The members [warnRefusedLegacyRouteMembers] named, each with the owner it named: a
  // Flow-returning one with a refused parameter is dropped here too, and is named once.
  named: Set<Pair<KSNode?, ForwardDiagnosticOwner?>> = emptySet(),
) {
  val unnamed: List<ForwardCallableCatalogEntry.Skipped> = catalog.droppedCallables
    .filter { dropped -> dropped.node to dropped.owner !in named }
  val diagnostics: List<ForwardDiagnostic> = unnamed.map { dropped ->
    ForwardDiagnostic(
      kind = dropped.diagnosticKind(strictDependencyTypes),
      symbol = dropped.node,
      declaration = dropped.symbol,
      // ADR-064's 2026-09-10 amendment: the sentence lives on the reason, beside the hint it
      // reads with, so a drop that is not a type combination adds a `when` arm there rather than
      // a sixth special case here.
      reason = dropped.reason.diagnosticReason(
        dropped.detail, dropped.parameter, returnType = dropped.returnType,
      ) + dropped.memberGenericRefusalClause(),
      hint = dropped.reason.diagnosticHint(
        dropped.detail, dropped.parameter, excludeEntries, returnType = dropped.returnType,
      ),
      // Issue #249: stamped on the catalog entry by the walk that planned it, so an inherited
      // member's owner is the class being planned rather than the supertype its node reports.
      owner = dropped.owner,
      member = dropped.memberName,
    )
  }
  ForwardDiagnosticSink.emit(diagnostics + cappedDefaultDiagnostics(catalog), logger)
}

private fun ForwardCallableCatalogEntry.Skipped.diagnosticKind(
  strictDependencyTypes: Boolean,
): ForwardDiagnosticKind = reason.toDiagnosticKind(position, structural)
  .escalatedForStrictDependencyTypes(reason, strictDependencyTypes)

/**
 * ADR-197: the specific shape rule a structural `GENERIC` drop broke (`(here, its type parameter
 * is nested in `List<T>`)`), read off the declaration, so the sentence says which rule and the
 * hint stays the general remedy. Empty for every other drop, a type-based GENERIC one included
 * (a member with no type parameters of its own has no refusal).
 */
private fun ForwardCallableCatalogEntry.Skipped.memberGenericRefusalClause(): String {
  if (detail != ForwardPlanSkipReason.GENERIC.name) return ""
  val routed: Set<ForwardPlanSkipReason> = setOf(
    ForwardPlanSkipReason.UNROUTED_POSITION,
    ForwardPlanSkipReason.SEALED_SUBCLASS_UNROUTED,
  )
  if (reason !in routed) return ""
  val refusal: String = (node as? KSFunctionDeclaration)?.forwardMemberGenericRefusal() ?: return ""
  return " (here, $refusal)"
}

/**
 * ADR-164: the callables whose defaulted parameters outnumber [MAX_OPTIONAL_DEFAULTS]. Ownerless:
 * the C# member exists and nothing on it is missing, so there is no hole to name in `<remarks>`.
 */
private fun cappedDefaultDiagnostics(catalog: ForwardCallablePlanCatalog): List<ForwardDiagnostic> =
  catalog.entries
    .mapNotNull { entry ->
      // ADR-164 on the legacy routes: a `suspend` / `Flow` member carries its capped names on its
      // skip entry, since it never gets a plan.
      val capped: List<String> = when (entry) {
        is ForwardCallableCatalogEntry.Planned -> entry.cappedDefaults
        is ForwardCallableCatalogEntry.Skipped -> entry.cappedDefaults
      }
      if (capped.isEmpty()) null else entry to capped
    }
    .map { (entry, capped) ->
      val names: String = capped.joinToString { name -> "`$name`" }
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.WARNING_DEFAULT_PARAMETER_CAP_EXCEEDED,
        symbol = entry.node,
        declaration = entry.symbol,
        reason = "it has more than $MAX_OPTIONAL_DEFAULTS defaulted parameters, so only the last " +
            "$MAX_OPTIONAL_DEFAULTS are optional in C# and $names stay required",
        hint = "pass the required ones explicitly from C#, or split the callable so no more than " +
            "$MAX_OPTIONAL_DEFAULTS of its parameters have defaults",
        owner = null,
      )
    }

/**
 * ADR-064 amendment (2026-09-13): the top-level generic functions the planner never sees, so the
 * catalog cannot name their skip.
 *
 * ADR-213: every non-suspend `fun <T>` is planned and the width-variant route is gone, so this
 * sees only the ADR-198 reified unspellable case and a `suspend fun <T>` (ROADMAP Phase 4). The
 * position is the RETURN, the one the suspend route cannot carry a `T` through.
 */
internal fun warnUnroutedGenericFunctions(
  genericFunctions: List<KSFunctionDeclaration>,
  logger: KSPLogger,
) {
  val diagnostics: List<ForwardDiagnostic> = genericFunctions
    .map { function ->
      val declaration: String =
        "${function.packageName.asString()}.${function.simpleName.asString()}"
      // ADR-198: the route's own gate refused it for its reified type parameter, not its shape.
      if (function.isReifiedWithUnspellableBound()) {
        return@map ForwardDiagnostic(
          kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_COMBINATION,
          symbol = function,
          declaration = declaration,
          reason = "its reified type parameter has a bound with no closed Kotlin spelling " +
              "(such as `T : Enum<T>`), so no type the generated export can name is a legal " +
              "reified argument",
          hint = "declare the type parameter without `reified` (and the function without " +
              "`inline` if nothing else needs it), or export a non-generic overload per type",
          owner = function.forwardFileClassOwner(),
          member = function.simpleName.asString(),
        )
      }
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_RETURN,
        symbol = function,
        declaration = declaration,
        reason = ForwardPlanSkipReason.UNROUTED_POSITION
          .diagnosticReason(ForwardPlanSkipReason.GENERIC.name),
        hint = ForwardPlanSkipReason.UNROUTED_POSITION
          .diagnosticHint(ForwardPlanSkipReason.GENERIC.name),
        // A top-level declaration, so the hole is on its ADR-007 file holder.
        owner = function.forwardFileClassOwner(),
        member = function.simpleName.asString(),
      )
    }
  ForwardDiagnosticSink.emit(diagnostics, logger)
}

// ADR-075 Decision 2/Question C: a mutable collection property whose element (or map key/value)
// fails `isWrappableComponent()` still plans -- get-only -- so this is a *partial* skip, not the
// callable-style "this member vanished entirely" one above. Wording says so explicitly: the C#
// property survives read-only, it was not dropped.
internal fun warnDroppedForwardPropertySetters(
  catalog: ForwardCallablePlanCatalog,
  logger: KSPLogger,
) {
  val diagnostics: List<ForwardDiagnostic> = catalog.droppedPropertySetters.map { dropped ->
    ForwardDiagnostic(
      kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
      symbol = dropped.node,
      declaration = dropped.symbol,
      reason = "its setter is not generated because " +
          (dropped.reason ?: "the ${dropped.componentDescription} cannot be written into a " +
          "Kotlin collection"),
      hint = "the C# property ${dropped.publicName} is read-only" +
          (dropped.remedy?.let { remedy -> "; $remedy" } ?: ""),
      // Issue #249: the property SURVIVES read-only, so the remark belongs on the generated C#
      // property and never on its type -- a type-level "not available" paragraph would report a
      // member as absent that a consumer can call.
      owner = dropped.owner?.let { container ->
        ForwardDiagnosticOwner.Property(container, dropped.publicName)
      },
      member = dropped.memberName,
    )
  }
  ForwardDiagnosticSink.emit(diagnostics, logger)
}

// The whole-property counterpart to the partial setter skip above: the property planner had no
// getter or setter shape for the declared type at all, so nothing of the member reaches C#. The
// hint names the property's own type rather than a fixed example, so it stays accurate for every
// type that lands here.
internal fun warnDroppedForwardProperties(
  catalog: ForwardCallablePlanCatalog,
  logger: KSPLogger,
  // ROADMAP line 37 / ADR-154: the callable route's parameter, verbatim — the author's own
  // `exclude(...)` entries, so both routes quote the matched entry identically.
  excludeEntries: List<String> = emptyList(),
  // ADR-154 §6: the property position takes the SAME escalation, even though its kind
  // (`SKIPPED_UNSUPPORTED_PROPERTY`) is positional and names no dependency at all. That is exactly
  // why strict mode keys on the reason and never on the kind.
  strictDependencyTypes: Boolean = false,
) {
  val diagnostics: List<ForwardDiagnostic> = catalog.droppedProperties.map { dropped ->
    // ADR-115: the author's own signal, named as such. Checked first: the property's type is
    // typically fine, so every message below would send the author after the wrong declaration.
    if (dropped.optInMarker != null) {
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_OPT_IN_MARKER,
        symbol = dropped.node,
        declaration = dropped.symbol,
        reason = ForwardPlanSkipReason.OPT_IN_MARKER.diagnosticReason(dropped.optInMarker),
        hint = ForwardPlanSkipReason.OPT_IN_MARKER.diagnosticHint(dropped.optInMarker),
        owner = dropped.owner,
        member = dropped.memberName,
      )
    } else if (dropped.boundInterface) {
      // ADR-245 slice 2: a bound interface property binds, so the one left here is a getter with
      // no `mint{Iface}Bridge` to hand a Kotlin implementation out through.
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE,
        symbol = dropped.node,
        declaration = dropped.symbol,
        reason = "its getter would return the bound C# interface ${dropped.typeDescription}, " +
            "which Kotlin cannot implement",
        hint = ForwardPlanSkipReason.UNIMPLEMENTABLE_BOUND_INTERFACE.diagnosticHint(),
        owner = dropped.owner,
        member = dropped.memberName,
      )
    } else if (dropped.nullableFunctionType != null) {
      // The owner binds this function type non-null, so its nullability is what has no route.
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY,
        symbol = dropped.node,
        declaration = dropped.symbol,
        reason = "its type is a nullable function type, which has no property route on this " +
            "owner; only the non-null ${dropped.nullableFunctionType} binds here",
        hint = "declare the property as the non-null ${dropped.nullableFunctionType}, with a " +
            "no-op lambda in place of null",
        owner = dropped.owner,
        member = dropped.memberName,
      )
    } else if (dropped.reason?.ownsSentence(dropped.detail) == true) {
      // ADR-064's 2026-09-11 amendment: the reason the property planner classified already has a
      // sentence and a remedy that agree with each other, and the shipped pair below contradicts
      // both (a nested enum is not fixed by "expose a property whose type is not Mode").
      //
      // The KIND stays the position one: `SKIPPED_UNSUPPORTED_PROPERTY` names *where* the drop
      // happened, which is still true, nine Tier 1 tests and the kind's own KDoc define it that
      // way, and `toDiagnosticKind()` deliberately `error()`s on the legacy-route reasons a
      // property can genuinely hold. ADR-245: a bound or WinRT refusal is the exception, since
      // the position kind would hide which wire failed; it reads its own code.
      ForwardDiagnostic(
        kind = if (dropped.reason in BOUND_SKIP_REASONS) {
          dropped.reason.toDiagnosticKind(ForwardSkipPosition.RETURN)
        } else {
          ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY
            .escalatedForStrictDependencyTypes(dropped.reason, strictDependencyTypes)
        },
        symbol = dropped.node,
        declaration = dropped.symbol,
        reason = dropped.reason.diagnosticReason(dropped.detail),
        hint = dropped.reason.diagnosticHint(dropped.detail, excludeEntries = excludeEntries),
        owner = dropped.owner,
        member = dropped.memberName,
      )
    } else if (dropped.genericInterface) {
      // ADR-222: ADR-208's skip, unchanged, with the remedy a generic interface has.
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY,
        symbol = dropped.node,
        declaration = dropped.symbol,
        reason = "its type is a generic interface, which binds only as a parameter or an " +
            "extension receiver; a property getter would need a generic C# backing wrapper",
        hint = "type the property with a non-generic interface, or pass the value as a direct " +
            "parameter",
        owner = dropped.owner,
        member = dropped.memberName,
      )
    } else {
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY,
        symbol = dropped.node,
        declaration = dropped.symbol,
        reason = "its type ${dropped.typeDescription} has no property getter or setter shape",
        hint = "expose a bridgeable property (or a getter function) whose type is not " +
            "${dropped.typeDescription}, and export that instead",
        owner = dropped.owner,
        member = dropped.memberName,
      )
    }
  }
  ForwardDiagnosticSink.emit(diagnostics, logger)
}

// Second producer for the same kind (the established `SKIPPED_UNSUPPORTED_INPUT` pattern, fed by
// both setter drops and input skips): an extension property dropped for its *receiver* type rather
// than its own. The wording says receiver explicitly, because the property's declared type is
// typically supported and naming it would send the author after the wrong declaration.
internal fun warnDroppedForwardExtensionReceivers(
  catalog: ForwardCallablePlanCatalog,
  logger: KSPLogger,
) {
  val diagnostics: List<ForwardDiagnostic> = catalog.droppedExtensionReceivers.map { dropped ->
    if (dropped.reason?.ownsSentence(dropped.detail) == true) {
      // ADR-064 amendment (2026-09-20): exactly the shape `warnDroppedForwardProperties` already
      // uses for a classified property drop. The planner named the refusal (a shadowing member or
      // extension function, a nullable-receiver twin), that reason owns a sentence and a remedy
      // that agree with each other, and the generic receiver pair below would contradict both.
      //
      // The KIND stays this route's position kind, per ADR-064's rule that a kind names WHERE the
      // drop happened: the identical Kotlin shape reports `SKIPPED_UNSUPPORTED_INPUT` on the
      // extension-function route and `SKIPPED_UNSUPPORTED_PROPERTY` here, reading one sentence.
      ForwardDiagnostic(
        // ADR-188 amendment: the nullable-receiver twin is the one refusal on this route that
        // fails generation; it reads its ERROR kind off the reason.
        // ADR-245: and a bound or WinRT refusal reads its own code, as on the property route.
        kind = if (
          dropped.reason == ForwardPlanSkipReason.NULLABLE_RECEIVER_TWIN ||
          dropped.reason in BOUND_SKIP_REASONS
        ) {
          dropped.reason.toDiagnosticKind()
        } else {
          ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY
        },
        symbol = dropped.node,
        declaration = dropped.symbol,
        reason = dropped.reason.diagnosticReason(dropped.detail),
        hint = dropped.reason.diagnosticHint(dropped.detail),
        // Issue #249: no owner. The C# hole would be on the `{Receiver}Extensions` static class,
        // which may never be generated at all, so there is nothing to attach a paragraph to.
        owner = null,
      )
    } else {
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY,
        symbol = dropped.node,
        declaration = dropped.symbol,
        reason = "its extension receiver type ${dropped.receiverDescription} is not a supported " +
            "extension-property receiver",
        // ADR-132 (2026-09-20): the list tracks `ForwardPropertyPlanner.isSupportedReceiver`, which
        // reaches extension-function receiver parity. ADR-132 amendment (2026-10-04): the has-value
        // fan-out class (`Int?`, `Mood?`, `Instant?`, `Duration?`, `Char?`, a nullable value class
        // over a primitive or enum underlying) and a bare `Char` bind too now, so what lands here
        // is a receiver this route has no lowering for at any width. ADR-238: a type parameter, a
        // generic class, a `ByteArray` and the nullable handle-minting receivers bind too, so what
        // is left is an unexported type, an inner class of a generic owner or a raw collection.
        hint = "declare the property on a class, interface, generic class, type parameter, " +
            "String, primitive, Char, enum, value class, collection, ByteArray, Uuid, Instant, " +
            "Duration or bound C# interface receiver, each nullable or not, or expose a " +
            "top-level getter function instead",
        // Issue #249: no owner. The C# hole would be on the `{Receiver}Extensions` static class,
        // which may never be generated at all, so there is nothing to attach a paragraph to.
        owner = null,
      )
    }
  }
  ForwardDiagnosticSink.emit(diagnostics, logger)
}

/**
 * ADR-064's named skip for a `const val` declared in an enum's `companion object`. Since the
 * ADR-006 amendment a companion `val`/`var` binds as a static property of `{Enum}Extensions` on
 * the forward property plan, but the constants route (`translateConstProperty`) is keyed to a
 * class companion only, so a `const val` there would vanish from both halves. Emitted from this
 * one place, so the two halves cannot double-report.
 *
 * The kind is the position one, [ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY], per ADR-064's
 * rule that a kind names where the drop happened.
 */
internal fun warnEnumCompanionProperties(
  enums: List<KSClassDeclaration>,
  logger: KSPLogger,
) {
  val diagnostics: List<ForwardDiagnostic> = enums.flatMap { enum ->
    listOfNotNull(enum.publicCompanion())
      .flatMap { companion ->
        companion.declarations
          .filterIsInstance<KSPropertyDeclaration>()
          .filter { it.getVisibility() == Visibility.PUBLIC }
          .filter { it.modifiers.contains(Modifier.CONST) }
          .filter { !it.isCompilerOwnedMember(companion) }
          .map { prop -> companion to prop }
      }
      .map { (companion, prop) ->
        val name: String = prop.qualifiedName?.asString()
          ?: "${enum.simpleName.asString()}.${companion.simpleName.asString()}." +
              prop.simpleName.asString()
        ForwardDiagnostic(
          kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY,
          symbol = prop.takeIf { it.containingFile != null },
          declaration = name,
          reason = "it is a `const val` declared in the companion object of enum class " +
              "`${enum.simpleName.asString()}`, and the constants route renders a class " +
              "companion's constants only; an enum companion's `val`/`var` binds as a static " +
              "property of `${enum.simpleName.asString()}Extensions` (ADR-006)",
          hint = "drop the `const` modifier, or move it to a top-level `const val` or into an " +
              "`object`",
          // No owner: the constant has no C# home at all to leave a hole in.
          owner = null,
        )
      }
      .toList()
  }
  ForwardDiagnosticSink.emit(diagnostics, logger)
}

/**
 * ADR-114: the refusal arm of the legacy Flow/StateFlow and suspend routes. Those routes marshal a
 * *collection* parameter, and refuse every other generic one by name rather than emitting the
 * `entry: Pair` that breaks the generated file's compile outright (issue #109). Emitted from one
 * place, so the Kotlin export builders and the CIR translators, which both drop the same members
 * silently, cannot double-report or disagree about which member vanished.
 *
 * ADR-119: the same walk names a suspend member's refused *return* (`Pair<String, Int>`,
 * `List<String>?`, `Flow<T>`), which used to render `Task<Pair>` and fail the consumer's compile
 * (issue #122). A member with both a refused parameter and a refused return is named once, for
 * the parameter: one skip per member, whichever gate it hit first.
 */
internal fun warnRefusedLegacyRouteMembers(
  classes: List<KSClassDeclaration>,
  // ADR-118: a sealed arm's suspend member is on the legacy route now, so a refused parameter is
  // filtered silently by both halves exactly as an ordinary class's is, and this walk is the only
  // thing left that names it. Before ADR-118 it was named as SEALED_SUBCLASS_UNROUTED instead.
  sealedClasses: List<KSClassDeclaration>,
  suspendFunctions: List<KSFunctionDeclaration>,
  classifier: ForwardBridgeTypeClassifier,
  logger: KSPLogger,
  // ADR-209: the reachable interfaces, whose flow members bind on `I<Name>` (ADR-174).
  interfaces: List<KSClassDeclaration> = emptyList(),
  // ROADMAP Phase 4 line 23: an out-of-scope dependency type on a legacy route is named with the
  // plan route's own `SKIPPED_UNEXPORTED_DEPENDENCY_TYPE` wording, so it needs the same two inputs.
  excludeEntries: List<String> = emptyList(),
  strictDependencyTypes: Boolean = false,
  // ADR-229: every member the planner handed the static suspend route, refused or not.
  staticSuspend: List<ForwardStaticSuspendMember> = emptyList(),
  // ADR-230: the static flow route's candidates, named as the static suspend route's are.
  staticFlow: List<ForwardStaticFlowMember.Function> = emptyList(),
  // ADR-237: the members the plan route carries. A per-call lambda over `Any` binds there, so the
  // hand-written routes' refusal of the same shape names nothing that is actually dropped.
  planned: Set<KSNode> = emptySet(),
  // What the plan drops, so a member both see is named once.
  dropped: List<ForwardCallableCatalogEntry.Skipped> = emptyList(),
): Set<Pair<KSNode?, ForwardDiagnosticOwner?>> {
  // The members named here with only the shapes their route takes.
  val unexplained: MutableSet<Pair<KSNode?, ForwardDiagnosticOwner?>> = mutableSetOf()

  // ROADMAP Phase 4 line 23: the plan route's diagnostic for a dependency type the closure
  // refused (reason, `admit(...)` / `exclude(...)` hint, ADR-154 strict escalation), so a suspend
  // or Flow member names the remedy a synchronous one does.
  fun refusedDependency(
    member: KSDeclaration,
    declaration: String,
    refusal: BridgeType.Unsupported,
    position: ForwardSkipPosition,
    owner: ForwardDiagnosticOwner?,
  ): ForwardDiagnostic? {
    val reason: ForwardPlanSkipReason = refusal.skipReason() ?: return null
    val detail: String? = refusal.skipDetail()
    return ForwardDiagnostic(
      kind = reason.toDiagnosticKind(position)
        .escalatedForStrictDependencyTypes(reason, strictDependencyTypes),
      symbol = member,
      declaration = declaration,
      reason = reason.diagnosticReason(detail),
      hint = reason.diagnosticHint(detail, excludeEntries = excludeEntries),
      owner = owner,
      member = member.simpleName.asString(),
    )
  }

  fun refusedParameter(
    member: KSFunctionDeclaration,
    declaration: String,
    refused: String,
    // Issue #249: the declaration being walked, never `member.parentDeclaration` -- this walk is
    // over `getAllFunctions()`, so an inherited member reports the supertype while the C# hole is
    // on the class (or arm) whose generated type would have carried it.
    owner: ForwardDiagnosticOwner?,
  ): ForwardDiagnostic = ForwardDiagnostic(
    kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
    symbol = member,
    declaration = declaration,
    // ADR-122 widened this from generic-only: an enum, Instant/Duration/Uuid, value class,
    // interface or unexported class parameter used to render a public `IntPtr` here (a
    // nullable handle binds since issue #365), so the wording names what the route CAN take
    // rather than only what it cannot. A nullable List/Set/Map binds too since the ADR-114
    // amendment, so "nullable or not" covers both the collections and the handles.
    reason = "a Flow-returning or suspend member can take a primitive/String, or a List/Set/Map " +
        "or a class/object/sealed-type handle or an interface, each nullable or not, but not $refused",
    hint = "pass a class, object, sealed type or interface, a List/Set/Map, or a " +
        "primitive/String, or expose the values as separate parameters",
    owner = owner,
    member = member.simpleName.asString(),
  )

  fun refusedReturn(
    member: KSFunctionDeclaration,
    declaration: String,
    refused: String,
    owner: ForwardDiagnosticOwner?,
  ): ForwardDiagnostic = ForwardDiagnostic(
    kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_RETURN,
    symbol = member,
    declaration = declaration,
    // ADR-123 widened this from the suspend return to the Flow/StateFlow element, which is the
    // same refusal one position over: `Flow<Pair<String, Int>>` has no more wire shape than
    // `Pair<String, Int>` does.
    reason = "a suspend member can return, and a Flow or StateFlow element can be, a " +
        "List/Set/Map, but not ${refused.asRefusedType()}",
    hint = "return a List/Set/Map, nullable or not, or ${refused.asRefusedTypeRemedy()}",
    owner = owner,
    member = member.simpleName.asString(),
  )

  // ADR-123: the property half of the same refusal. A flow property has no `KSFunctionDeclaration`
  // to hang the return diagnostic on, and SKIPPED_UNSUPPORTED_PROPERTY is what every other
  // dropped-property route already uses.
  fun refusedFlowProperty(
    property: KSPropertyDeclaration,
    declaration: String,
    refused: Pair<String, BridgeType.Unsupported?>,
    owner: ForwardDiagnosticOwner?,
  ): ForwardDiagnostic = refused.second?.let {
    // ROADMAP Phase 4 line 23 fold-in: an out-of-scope dependency element names the `admit(...)`
    // remedy, exactly as a synchronous member of that type does.
    refusedDependency(property, declaration, it, ForwardSkipPosition.RETURN, owner)
  } ?: ForwardDiagnostic(
    kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY,
    symbol = property,
    declaration = declaration,
    reason = "a Flow or StateFlow element can be a List/Set/Map, but not " +
        refused.first.asRefusedType(),
    hint = "make the element a List/Set/Map, nullable or not, or " +
        refused.first.asRefusedTypeRemedy(),
    owner = owner,
    member = property.simpleName.asString(),
  )

  fun MutableList<ForwardDiagnostic>.nameRefused(
    member: KSFunctionDeclaration,
    declaration: String,
    owner: ForwardDiagnosticOwner?,
  ) {
    // ADR-214: a suspend member's own type parameters route under ADR-197/211's rules; a shape
    // they refuse is named with the plan's structural GENERIC sentence and its `(here, ...)` rule,
    // never as an input the route cannot take.
    val generic: String? =
      member.forwardMemberGenericRefusal()
        // ADR-215: and a Flow-returning member's, on the legacy Flow route.
        .takeIf { Modifier.SUSPEND in member.modifiers || member.hasLegacyFlowReturn() }
    if (generic != null) {
      add(
        ForwardDiagnostic(
          kind = ForwardPlanSkipReason.UNROUTED_POSITION.toDiagnosticKind(structural = true),
          symbol = member,
          declaration = declaration,
          reason = ForwardPlanSkipReason.UNROUTED_POSITION
            .diagnosticReason(ForwardPlanSkipReason.GENERIC.name) + " (here, $generic)",
          hint = ForwardPlanSkipReason.UNROUTED_POSITION
            .diagnosticHint(ForwardPlanSkipReason.GENERIC.name),
          owner = owner,
          member = member.simpleName.asString(),
        ),
      )
      return
    }
    // ADR-238: a member extension's receiver is its leading parameter.
    val parameter: Pair<String, ForwardLegacyParameterShape.Refused>? =
      classifier.legacyRefusedExtensionReceiver(member)
        ?: classifier.legacyRefusedParameterShape(member.parameters)
    if (parameter != null) {
      val (name, shape) = parameter
      if (shape.refusal == null) unexplained += member to owner
      add(
        shape.refusal?.let {
          refusedDependency(member, declaration, it, ForwardSkipPosition.INPUT, owner)
        } ?: refusedParameter(member, declaration, "$name: ${shape.description}", owner)
          .let { named ->
            // ADR-210: a hot flow at a parameter has its own sentence and remedy.
            if (shape.hotFlow) {
              named.copy(reason = HOT_FLOW_INPUT_REASON, hint = HOT_FLOW_INPUT_HINT)
            } else {
              named
            }
          },
      )
      return
    }
    val (returned: String, refusal: BridgeType.Unsupported?) =
      classifier.legacyRefusedReturnShape(member) ?: return
    if (refusal == null) unexplained += member to owner
    add(
      refusal?.let {
        refusedDependency(member, declaration, it, ForwardSkipPosition.RETURN, owner)
      } ?: refusedReturn(member, declaration, returned, owner),
    )
  }

  // Boundary nullability part A2: the callback routes' own refusal, named. Both halves filter a
  // nullable- or builtin-payload lambda member (or one whose lambda result neither route can
  // marshal) out before they partition, so this walk is the only thing that tells the author the
  // member is gone -- and before the refusal existed, nothing did: the member either aborted their
  // `packNuget` (inside generated Kotlin, or inside the generator itself) or crossed and killed
  // the process.
  fun refusedCallbackPayload(
    member: KSFunctionDeclaration,
    declaration: String,
    refused: LegacyRefusedInterfaceBridgePair,
    owner: ForwardDiagnosticOwner?,
  ): ForwardDiagnostic = ForwardDiagnostic(
    kind = refused.kind,
    symbol = member,
    declaration = declaration,
    reason = refused.reason,
    hint = refused.hint,
    owner = owner,
    member = member.simpleName.asString(),
  )

  // ADR-115 / issue #121: a pair with an opt-in-marked half is refused after pair detection on
  // both halves (the marked half takes its partner with it), and the planner's CALLBACK_PROTOCOL
  // skip is suppressed for pair members before its own opt-in check runs, so nothing else names
  // either half. Named on both, as every other pair refusal is: the unmarked `removeX` is gone too.
  // Returns whether the pair was named, so a pair gets one reason, not two.
  fun MutableList<ForwardDiagnostic>.nameMarkedPair(
    addMethod: KSFunctionDeclaration,
    removeMethod: KSFunctionDeclaration,
    route: String,
    owner: String,
    ownerDeclaration: ForwardDiagnosticOwner?,
  ): Boolean {
    val (marked: KSFunctionDeclaration, marker: String) = listOf(addMethod, removeMethod)
      .firstNotNullOfOrNull { half ->
        half.optInMarker(classifier.exportMarkers)?.let { marker -> half to marker }
      }
      ?: return false
    listOf(addMethod, removeMethod).forEach { member ->
      add(
        ForwardDiagnostic(
          kind = ForwardDiagnosticKind.SKIPPED_OPT_IN_MARKER,
          symbol = member,
          declaration = "$owner.${member.simpleName.asString()}",
          reason = "the `${addMethod.simpleName.asString()}` / " +
              "`${removeMethod.simpleName.asString()}` $route pair is not bound: " +
              "`${marked.simpleName.asString()}` is marked with the opt-in marker `$marker`",
          hint = ForwardPlanSkipReason.OPT_IN_MARKER.diagnosticHint(marker),
          owner = ownerDeclaration,
          member = member.simpleName.asString(),
        ),
      )
    }
    return true
  }

  // ADR-115 / issue #121: a stored-callback pair with a marked half is dropped whole, and the
  // planner's CALLBACK_PROTOCOL skip is suppressed for these members, so this walk names both.
  // ADR-239: a listener's result no longer refuses a pair (see `addStoredCallbackExports`).
  fun MutableList<ForwardDiagnostic>.nameRefusedStoredPairs(
    members: List<KSFunctionDeclaration>,
    owner: String,
    ownerDeclaration: ForwardDiagnosticOwner?,
  ) {
    findStoredCallbackPairs(
      members
        .filter { it.hasLegacyLambdaParameter() }
        .filter { it.refusedLegacyLambdaShape(classifier) == null },
    ).forEach { (addMethod, removeMethod) ->
      nameMarkedPair(addMethod, removeMethod, "stored-callback", owner, ownerDeclaration)
    }
  }

  // ADR-090 amendment (2026-09-26): the ADR-039 subscription route refuses a pair whose listener
  // interface declares a member name twice (it names one callback slot per member name). Both
  // halves drop the pair silently and the planner's CALLBACK_PROTOCOL skip is not named, so this
  // walk is the only thing that tells the author `addX` / `removeX` are gone. The ADR-039
  // amendment (2026-09-26) adds the listener members the route cannot carry (a parameter outside
  // ADR-160's payload set, a non-`Unit` return, an inherited member), named with the member and
  // the type, as SKIPPED_UNSUPPORTED_INPUT / SKIPPED_UNSUPPORTED_RETURN.
  fun MutableList<ForwardDiagnostic>.nameRefusedSubscriptionPairs(
    members: List<KSFunctionDeclaration>,
    owner: String,
    ownerDeclaration: ForwardDiagnosticOwner?,
  ) {
    findInterfaceBridgePairs(members.filterNot { it.hasLegacyLambdaParameter() })
      .forEach { (addMethod, removeMethod) ->
        if (nameMarkedPair(addMethod, removeMethod, "subscription", owner, ownerDeclaration)) {
          return@forEach
        }
        val refused: LegacyRefusedInterfaceBridgePair =
          classifier.legacyRefusedInterfaceBridgePair(addMethod) ?: return@forEach
        listOf(addMethod, removeMethod).forEach { member ->
          add(
            ForwardDiagnostic(
              kind = refused.kind,
              symbol = member,
              declaration = "$owner.${member.simpleName.asString()}",
              reason = "the `${addMethod.simpleName.asString()}` / " +
                  "`${removeMethod.simpleName.asString()}` subscription pair is not bound: " +
                  refused.reason,
              hint = refused.hint,
              owner = ownerDeclaration,
              member = member.simpleName.asString(),
            ),
          )
        }
      }
  }

  // ADR-071: a declared `MutableStateFlow` of a collection, a `ByteArray` or an interface binds the
  // read-only `KotlinStateFlow<T>` on purpose: the first two cross as a wire container the write
  // seam has no arm to build, and no forward arm carries a C# implementation of an interface into
  // a Kotlin flow. Named here, on the value-class refusal's path below, because it used to be
  // silent: the author wrote `MutableStateFlow` and got a holder with no setter and no word why.
  // Only a member that SURVIVES read-only is named. One the Flow route refuses whole (a nullable
  // collection element) or the suspend route refuses whole (an awaited `MutableStateFlow` of
  // either kind) already carries that refusal's own diagnostic.
  fun MutableList<ForwardDiagnostic>.nameReadOnlyElementWrite(
    member: KSDeclaration,
    declaration: String,
    owner: ForwardDiagnosticOwner?,
  ) {
    val property: KSPropertyDeclaration? = member as? KSPropertyDeclaration
    val function: KSFunctionDeclaration? = member as? KSFunctionDeclaration
    val type: KSType = (property?.type ?: function?.returnType)?.resolve()?.expandAliases()
      ?: return
    if (type.declaration.qualifiedName?.asString() !in MUTABLE_STATE_FLOW_TYPES) return
    val element: KSType? = type.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
    val readOnly: MutableStateFlowReadOnlyElement =
      readOnlyMutableStateFlowElement(element) ?: return
    // The value-class refusal's own two conditions below: a holder that was never a write
    // candidate (a nullable member on a method, a nullable element on the awaited route).
    if (function != null && type.isMarkedNullable) return
    val awaited: Boolean = function?.modifiers?.contains(Modifier.SUSPEND) == true
    if (awaited && element?.isMarkedNullable == true) return
    val refusedWhole: Boolean = if (function != null) {
      classifier.legacyRefusedReturnShape(function) != null
    } else {
      classifier.legacyRefusedFlowElementShape(type) != null
    }
    if (refusedWhole) return
    val reason: String =
      "${readOnly.noWriteArm("MutableStateFlow")}, so its `.Value` is not settable from C#"
    val publicName: String = member.csharpMemberName()
    val diagnostic: ForwardDiagnostic = if (property != null) {
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
        symbol = property,
        declaration = declaration,
        reason = "its setter is not generated because $reason",
        hint = "the C# property $publicName is a read-only KotlinStateFlow; expose a function " +
            "taking the new value to write it, or declare it StateFlow if it is read-only by " +
            "design",
        owner = owner?.let { container -> ForwardDiagnosticOwner.Property(container, publicName) },
        member = property.simpleName.asString(),
      )
    } else {
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
        symbol = member,
        declaration = declaration,
        reason = "its returned holder's setter is not generated because $reason",
        hint = "$publicName returns a read-only KotlinStateFlow; expose a function taking the " +
            "new value to write it, or return StateFlow if it is read-only by design",
        owner = null,
      )
    }
    add(diagnostic)
  }

  // ADR-071: the ROUTES a declared `MutableStateFlow` return is read-only on whatever its element
  // is: a nullable member on a method, a nullable member on the awaited route, and a
  // top-level `suspend fun`. Each used to bind `KotlinStateFlow<T>` in silence, and each is named
  // now, with the route in the reason. Only for a member that survives read-only: one the route
  // refuses whole (a refused parameter or return) carries that refusal's own diagnostic.
  // [topLevel] is the one caller that walks top-level suspend functions.
  fun MutableList<ForwardDiagnostic>.nameReadOnlyRouteWrite(
    member: KSDeclaration,
    declaration: String,
  ) {
    val function: KSFunctionDeclaration = member as? KSFunctionDeclaration ?: return
    val type: KSType = function.returnType?.resolve()?.expandAliases() ?: return
    if (type.declaration.qualifiedName?.asString() !in MUTABLE_STATE_FLOW_TYPES) return
    val awaited: Boolean = Modifier.SUSPEND in function.modifiers
    // ADR-230: the top-level and static suspend routes write an awaited MutableStateFlow too, so
    // they share the class route's arms.
    val route: String = when {
      awaited && type.isMarkedNullable -> "an awaited nullable MutableStateFlow has no write arm"
      !awaited && type.isMarkedNullable ->
        "a nullable MutableStateFlow method return has no write arm (the held route has no " +
            "null arm)"

      else -> return
    }
    if (classifier.legacyRefusedParameterShape(function.parameters) != null) return
    if (classifier.legacyRefusedReturnShape(function) != null) return
    val publicName: String = member.csharpMemberName()
    add(
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
        symbol = member,
        declaration = declaration,
        reason = "its returned holder's setter is not generated because $route, so its " +
            "`.Value` is not settable from C#",
        hint = "$publicName returns a read-only KotlinStateFlow; expose a function taking the " +
            "new value to write it, or return StateFlow if it is read-only by design",
        owner = null,
      ),
    )
  }

  // ADR-071 amendment (value-class element write): a `MutableStateFlow<ValueClass>` member is
  // settable when the value class's underlying is one the synchronous value-class setter carries.
  // Any other value class binds the read-only `KotlinStateFlow<T>`, because no write arm carries
  // its underlying. Before the write classifier went exhaustive a value class passed the gate as an
  // ordinary class and took the handle arm (`v._handle` on a C# record struct); a refused one is
  // named now, with its underlying, never silent.
  // The property SURVIVES read-only, so its remark goes on the C# property (ADR-075's partial
  // skip); a method has no such owner, and a type-level remark would call a callable member absent.
  fun MutableList<ForwardDiagnostic>.nameRefusedValueClassWrite(
    member: KSDeclaration,
    declaration: String,
    owner: ForwardDiagnosticOwner?,
  ) {
    // The collection / ByteArray / interface twin and the read-only routes ride this walk: one
    // call each, every owner this is called for.
    nameReadOnlyElementWrite(member, declaration, owner)
    nameReadOnlyRouteWrite(member, declaration)
    val property: KSPropertyDeclaration? = member as? KSPropertyDeclaration
    val function: KSFunctionDeclaration? = member as? KSFunctionDeclaration
    val type: KSType = (property?.type ?: function?.returnType)?.resolve()?.expandAliases()
      ?: return
    if (type.declaration.qualifiedName?.asString() !in MUTABLE_STATE_FLOW_TYPES) return
    // Only a member that SURVIVES read-only is named here. One the flow route dropped altogether
    // (a value class with no C# record struct, or with no boxed form) has no C# property or holder
    // to call read-only, and its own skip already names it.
    val dropped: Boolean = when {
      property != null -> classifier.legacyRefusedFlowElement(property.type.resolve()) != null
      function != null -> classifier.legacyRefusedParameterShape(function.parameters) != null ||
          classifier.legacyRefusedReturn(function) != null

      else -> false
    }
    if (dropped) return
    val element: KSType? = type.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
    // Any value-class element that is not writable is named, whichever arm says so, so a gate
    // that narrows later cannot reintroduce a silent read-only value class.
    val refused: MutableStateFlowElement.RefusedValueClass =
      when (val classified: MutableStateFlowElement = classifyMutableStateFlowElement(element)) {
        is MutableStateFlowElement.RefusedValueClass -> classified
        is MutableStateFlowElement.ValueClass ->
          if (isMutableStateFlowElementWritable(element)) return
          else MutableStateFlowElement.RefusedValueClass(
            classified.qualifiedName, "${classified.underlyingSimpleName} as a nullable element",
          )

        is MutableStateFlowElement.Minted,
        is MutableStateFlowElement.Narrow,
        MutableStateFlowElement.Scalar,
        is MutableStateFlowElement.Enum,
        is MutableStateFlowElement.Handle,
        is MutableStateFlowElement.Boxed,
        MutableStateFlowElement.ReadOnly,
          -> return
      }
    // A held or awaited method holder is settable only with a non-null member (and, awaited, a
    // non-null element); outside that it was never a write candidate, so there is nothing to name.
    if (function != null && type.isMarkedNullable) return
    val awaited: Boolean = function?.modifiers?.contains(Modifier.SUSPEND) == true
    if (awaited && element?.isMarkedNullable == true) return
    val reason: String = "a MutableStateFlow element of value class ${refused.qualifiedName} " +
        "over ${refused.underlying} has no write arm (a value class writes as a non-null " +
        "String, a primitive, a Char, an enum, or an exported class or object), so its " +
        "`.Value` is not settable from C#"
    val publicName: String = member.csharpMemberName()
    val diagnostic: ForwardDiagnostic = if (property != null) {
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
        symbol = property,
        declaration = declaration,
        reason = "its setter is not generated because $reason",
        hint = "the C# property $publicName is a read-only KotlinStateFlow; expose a function " +
            "taking ${refused.qualifiedName} to write it",
        owner = owner?.let { container -> ForwardDiagnosticOwner.Property(container, publicName) },
        member = property.simpleName.asString(),
      )
    } else {
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
        symbol = member,
        declaration = declaration,
        reason = "its returned holder's setter is not generated because $reason",
        hint = "$publicName returns a read-only KotlinStateFlow; expose a function taking " +
            "${refused.qualifiedName} to write it",
        owner = null,
      )
    }
    add(diagnostic)
  }

  // ADR-209: a declared `MutableSharedFlow<T>` whose element has no ADR-071 write arm binds the
  // read-only `KotlinSharedFlow<T>`. The member survives, so the absent writes are named, in the
  // MutableStateFlow setter refusal's family and wording, never silent. A member whose element the
  // collect refuses is dropped whole and already named by the flow walk.
  fun MutableList<ForwardDiagnostic>.nameRefusedSharedFlowWrite(
    member: KSDeclaration,
    declaration: String,
    owner: ForwardDiagnosticOwner?,
  ) {
    val property: KSPropertyDeclaration? = member as? KSPropertyDeclaration
    val function: KSFunctionDeclaration? = member as? KSFunctionDeclaration
    val type: KSType = (property?.type ?: function?.returnType)?.resolve()?.expandAliases()
      ?: return
    if (type.declaration.qualifiedName?.asString() !in MUTABLE_SHARED_FLOW_TYPES) return
    if (sharedFlowSurface(type) != SharedFlowSurface.READ_ONLY) return
    if (classifier.legacyRefusedFlowElement(type) != null) return
    val element: KSType? = type.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
    val spelled: String = element?.declaration?.qualifiedName?.asString()
      ?: element?.declaration?.simpleName?.asString()
      ?: "Any"
    val classified: MutableStateFlowElement = classifyMutableStateFlowElement(element)
    val why: String = when (classified) {
      // The ADR-071 value-class arm's refusal, in its wording: the underlying is what decides.
      is MutableStateFlowElement.RefusedValueClass ->
        "a MutableSharedFlow element of value class ${classified.qualifiedName} over " +
            "${classified.underlying} has no write arm (a value class emits as a non-null " +
            "String, a primitive, a Char, an enum, or an exported class or object)"

      // No kind's nullable form is held back today ([isMutableStateFlowElementWritable] admits
      // every one, nullable enum, `Boolean?` and `Char?` included), so this arm is cold. It stays
      // as the named refusal for the day that gate holds one back again, never a silent holder.
      is MutableStateFlowElement.Writable ->
        "a MutableSharedFlow element of nullable $spelled has no write arm"

      // A collection, a `ByteArray` or an interface: the MutableStateFlow setter's own sentence
      // ([MutableStateFlowReadOnlyElement.noWriteArm]), so the two holders cannot drift.
      MutableStateFlowElement.ReadOnly ->
        readOnlyMutableStateFlowElement(element)?.noWriteArm("MutableSharedFlow")
          ?: "a MutableSharedFlow element of $spelled has no write arm"
    }
    val publicName: String = member.csharpMemberName()
    val reason: String =
      "its EmitAsync, TryEmit and SubscriptionCount are not generated because $why"
    val remedy: String =
      "a read-only KotlinSharedFlow; expose a function taking $spelled to emit it"
    val hint: String = if (property != null) {
      "the C# property $publicName is $remedy"
    } else {
      "$publicName returns $remedy"
    }
    add(
      ForwardDiagnostic(
        kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
        symbol = member,
        declaration = declaration,
        reason = reason,
        hint = hint,
        owner = if (property != null) {
          owner?.let { container -> ForwardDiagnosticOwner.Property(container, publicName) }
        } else {
          null
        },
        member = property?.simpleName?.asString(),
      ),
    )
  }

  fun MutableList<ForwardDiagnostic>.nameRefusedWrites(
    member: KSDeclaration,
    declaration: String,
    owner: ForwardDiagnosticOwner?,
  ) {
    nameRefusedValueClassWrite(member, declaration, owner)
    nameRefusedSharedFlowWrite(member, declaration, owner)
  }

  val diagnostics: List<ForwardDiagnostic> = buildList {
    // ADR-209 / ADR-071: a reachable interface's flow members bind on `I<Name>` (ADR-174), so a
    // refused write there is named too, shared-flow emit and state-flow setter alike. The
    // implementer may not be exported, and then this is the only owner that can say it.
    interfaces.forEach { iface ->
      val owner: String = iface.simpleName.asString()
      val ownerDeclaration: ForwardDiagnosticOwner = iface.forwardDiagnosticOwner()
      val members: List<KSDeclaration> = iface.forwardInterfaceFlowProperties(classifier) +
          iface.forwardInterfaceFlowMethods(classifier) +
          iface.forwardInterfaceSuspendMethods(classifier)
      members.forEach { member ->
        nameRefusedWrites(
          member, "$owner.${member.simpleName.asString()}", ownerDeclaration,
        )
      }
      // ADR-245: `I<Name>` drops a member that awaits or emits a bound C# interface or a WinRT
      // runtime class. Only that refusal is named here; the interface's other legacy refusals keep
      // their existing owners.
      iface.getAllFunctions()
        .filter { method -> method.getVisibility() == Visibility.PUBLIC }
        .forEach { method ->
          fun BridgeType.Unsupported.named(): Boolean = boundRefusal != null
          // A parameter first, as the class walk reads them (a `suspend fun take(box: FeedBox)`).
          val input: BridgeType.Unsupported? = classifier
            .legacyRefusedParameterShape(method.parameters)
            ?.second?.refusal?.takeIf { method.isForwardLegacyAsyncRoute() && it.named() }
          val refusal: BridgeType.Unsupported = input
            ?: classifier.legacyRefusedReturnShape(method)?.second?.takeIf { it.named() }
            ?: return@forEach
          val position: ForwardSkipPosition =
            if (input != null) ForwardSkipPosition.INPUT else ForwardSkipPosition.RETURN
          val declaration = "$owner.${method.simpleName.asString()}"
          refusedDependency(method, declaration, refusal, position, ownerDeclaration)?.let(::add)
        }
      iface.getAllProperties()
        .filter { property -> property.getVisibility() == Visibility.PUBLIC }
        .forEach { property ->
          val refused: Pair<String, BridgeType.Unsupported?> =
            classifier.legacyRefusedFlowElementShape(property.type.resolve()) ?: return@forEach
          val position: BridgeType.Unsupported = refused.second ?: return@forEach
          if (position.boundRefusal == null) return@forEach
          add(
            refusedFlowProperty(
              property, "$owner.${property.simpleName.asString()}", refused, ownerDeclaration,
            ),
          )
        }
    }
    classes.forEach { cls ->
      val owner: String = cls.simpleName.asString()
      val ownerDeclaration: ForwardDiagnosticOwner = cls.forwardDiagnosticOwner()
      cls.getAllFunctions()
        .filter { method -> method.getVisibility() == Visibility.PUBLIC }
        .filter { method -> method.isForwardLegacyAsyncRoute() }
        .forEach { method ->
          nameRefused(method, "$owner.${method.simpleName.asString()}", ownerDeclaration)
        }
      cls.getAllFunctions()
        .filter { method -> method.getVisibility() == Visibility.PUBLIC }
        .forEach { method ->
          if (method in planned) return@forEach
          val refused: LegacyRefusedInterfaceBridgePair =
            method.refusedLegacyLambdaShape(classifier) ?: return@forEach
          add(
            refusedCallbackPayload(
              method, "$owner.${method.simpleName.asString()}", refused, ownerDeclaration,
            ),
          )
        }
      nameRefusedSubscriptionPairs(
        cls.getAllFunctions().filter { it.getVisibility() == Visibility.PUBLIC }.toList(),
        owner,
        ownerDeclaration,
      )
      nameRefusedStoredPairs(
        cls.getAllFunctions().filter { it.getVisibility() == Visibility.PUBLIC }.toList(),
        owner,
        ownerDeclaration,
      )
      // ADR-123: a Flow/StateFlow *property* whose element cannot cross. Both halves drop it
      // silently, exactly as they drop a method, so this walk is the only thing that names it.
      cls.getAllPlainProperties()
        .filter { property -> property.getVisibility() == Visibility.PUBLIC }
        .forEach { property ->
          val refused: Pair<String, BridgeType.Unsupported?> =
            classifier.legacyRefusedFlowElementShape(property.type.resolve()) ?: return@forEach
          add(
            refusedFlowProperty(
              property, "$owner.${property.simpleName.asString()}", refused, ownerDeclaration,
            ),
          )
        }
      cls.getAllPlainProperties()
        .filter { property -> property.getVisibility() == Visibility.PUBLIC }
        .forEach { property ->
          nameRefusedWrites(
            property, "$owner.${property.simpleName.asString()}", ownerDeclaration,
          )
        }
      cls.getAllFunctions()
        .filter { method -> method.getVisibility() == Visibility.PUBLIC }
        .filter { method -> method.isForwardLegacyAsyncRoute() }
        .forEach { method ->
          nameRefusedWrites(
            method, "$owner.${method.simpleName.asString()}", ownerDeclaration,
          )
        }
    }
    sealedClasses.forEach { sealed ->
      val sealedName: String = sealed.simpleName.asString()
      // ADR-175: the sealed base's own suspend and Flow members are on the legacy routes now, so
      // the planner no longer relabels one as SEALED_BASE_UNROUTED, and a refused one is named here
      // with the refusal's own reason. A generic base keeps the planner's unrouted name (ADR-147).
      // A refused Flow *property* on the base is already named once per arm by the arm walk below
      // (all-properties), so it is not repeated here.
      if (sealed.typeParameters.isEmpty()) {
        val keptBase: KSClassDeclaration? =
          sealed.forwardSuperClass(classifier.exportedObjectHandles)
        sealed.getAllFunctions()
          .filter { method -> method.getVisibility() == Visibility.PUBLIC }
          .filter { method -> !method.isCompilerOwnedMember(sealed) }
          .filter { method -> method.isForwardMemberOf(sealed, keptBase) }
          .filter { method -> method.isForwardLegacyAsyncRoute() }
          .forEach { method ->
            nameRefused(
              method,
              "$sealedName.${method.simpleName.asString()}",
              sealed.forwardDiagnosticOwner(),
            )
          }
      }
      sealed.getSealedSubclasses().forEach { subclass ->
        // ADR-157: a boxed enum arm declares no members of this route's kind, and what it does
        // declare belongs to `{Enum}Extensions`. Naming one here would report a hole in a C# type
        // that carries the member perfectly well.
        if (subclass.isEnumArm()) return@forEach
        val owner: String = "$sealedName.${subclass.simpleName.asString()}"
        // ADR-009 declares an arm under its base, nested or not, so the arm is its own C# owner.
        val ownerDeclaration: ForwardDiagnosticOwner = subclass.forwardDiagnosticOwner()
        subclass.getAllFunctions()
          .filter { method -> method.getVisibility() == Visibility.PUBLIC }
          // The arm's own surface, as everywhere else on the sealed route (ADR-101 amendment
          // 2026-09-27: declared, plus what it inherits from an interface the sealed type lacks).
          .filter { method -> subclass.isForwardArmMember(method) }
          // ADR-124: the Flow half of the same route joins the suspend half here. Both are routed
          // on an arm now, so both halves drop a refused member silently and this walk is the only
          // thing left that names it.
          .filter { method -> method.isForwardLegacyAsyncRoute() }
          .forEach { method ->
            nameRefused(method, "$owner.${method.simpleName.asString()}", ownerDeclaration)
          }
        // Boundary nullability part A2, the sealed-arm twin of the class walk above: the arm's
        // callback routes refuse a nullable payload through `isArmCallbackRoutable`, silently, so
        // this is the only thing that names it. ADR-116's amendment re-keyed the per-call and stored
        // callback routes onto the arm, and the arm's CALLBACK_PROTOCOL skip is deliberately not
        // named by the planner, so nothing else would tell the author the member is gone.
        subclass.getAllFunctions()
          .filter { method -> method.getVisibility() == Visibility.PUBLIC }
          .filter { method -> subclass.isForwardArmMember(method) }
          .forEach { method ->
            if (method in planned) return@forEach
            val refused: LegacyRefusedInterfaceBridgePair =
              method.refusedLegacyLambdaShape(classifier) ?: return@forEach
            add(
              refusedCallbackPayload(
                method, "$owner.${method.simpleName.asString()}", refused, ownerDeclaration,
              ),
            )
          }
        val armMembers: List<KSFunctionDeclaration> = subclass.getAllFunctions()
          .filter { it.getVisibility() == Visibility.PUBLIC }
          .filter { method -> subclass.isForwardArmMember(method) }
          .toList()
        nameRefusedSubscriptionPairs(armMembers, owner, ownerDeclaration)
        nameRefusedStoredPairs(armMembers, owner, ownerDeclaration)
        // ADR-124: and the arm's flow *properties*, whose refused element has no
        // `KSFunctionDeclaration` to hang a return diagnostic on. All-properties, ADR-111's rule.
        subclass.getAllPlainProperties()
          .filter { property -> property.getVisibility() == Visibility.PUBLIC }
          .forEach { property ->
            val refused: Pair<String, BridgeType.Unsupported?> =
              classifier.legacyRefusedFlowElementShape(property.type.resolve()) ?: return@forEach
            add(
              refusedFlowProperty(
                property, "$owner.${property.simpleName.asString()}", refused, ownerDeclaration,
              ),
            )
          }
        subclass.getAllPlainProperties()
          .filter { property -> property.getVisibility() == Visibility.PUBLIC }
          .forEach { property ->
            nameRefusedWrites(
              property, "$owner.${property.simpleName.asString()}", ownerDeclaration,
            )
          }
        armMembers
          .filter { method -> method.isForwardLegacyAsyncRoute() }
          .forEach { method ->
            nameRefusedWrites(
              method, "$owner.${method.simpleName.asString()}", ownerDeclaration,
            )
          }
      }
    }
    suspendFunctions.forEach { func ->
      nameRefused(func, func.simpleName.asString(), func.forwardFileClassOwner())
      nameRefusedSharedFlowWrite(func, func.simpleName.asString(), func.forwardFileClassOwner())
      nameReadOnlyRouteWrite(func, func.simpleName.asString())
    }
    // ADR-229: the static suspend route's refusals, named as the top-level route's are.
    staticSuspend.forEach { member ->
      val func: KSFunctionDeclaration = member.function
      val owner: ForwardDiagnosticOwner? = when (val static = member.owner) {
        is ForwardStaticSuspendOwner.Object -> static.obj.forwardDiagnosticOwner()
        is ForwardStaticSuspendOwner.Companion -> static.owner.forwardDiagnosticOwner()
        is ForwardStaticSuspendOwner.EnumMember -> static.enum.forwardDiagnosticOwner()
        is ForwardStaticSuspendOwner.ValueClass -> static.valueClass.forwardDiagnosticOwner()
        is ForwardStaticSuspendOwner.Extension -> func.forwardFileClassOwner()
      }
      nameRefused(func, func.simpleName.asString(), owner)
      nameReadOnlyRouteWrite(func, func.simpleName.asString())
    }
    // ADR-230: the static flow route's refusals.
    staticFlow.forEach { member ->
      val func: KSFunctionDeclaration = member.function
      val owner: ForwardDiagnosticOwner? = when (val static = member.owner) {
        is ForwardStaticFlowOwner.TopLevel -> func.forwardFileClassOwner()
        is ForwardStaticFlowOwner.Object -> static.obj.forwardDiagnosticOwner()
        is ForwardStaticFlowOwner.Companion -> static.owner.forwardDiagnosticOwner()
        is ForwardStaticFlowOwner.EnumMember -> static.enum.forwardDiagnosticOwner()
        is ForwardStaticFlowOwner.ValueClass -> static.valueClass.forwardDiagnosticOwner()
        is ForwardStaticFlowOwner.Extension -> func.forwardFileClassOwner()
      }
      nameRefused(func, func.simpleName.asString(), owner)
    }
  }
  // The plan names an unexplained member instead where it has the reason, and every member its
  // message fails the build for: a warning in its place would let a strict build pass. A marked
  // member is always the plan's: it stays skipped whatever happens to the types it takes.
  val planNamed: Set<Pair<KSNode?, ForwardDiagnosticOwner?>> = dropped
    .filter { skipped ->
      val marked: Boolean = skipped.reason == ForwardPlanSkipReason.OPT_IN_MARKER
      val explained: Boolean = skipped.node to skipped.owner in unexplained &&
          skipped.reason.ownsMessage(skipped.detail)
      val kind: ForwardDiagnosticKind = skipped.diagnosticKind(strictDependencyTypes)
      marked || explained || kind.severity == ForwardDiagnosticSeverity.ERROR
    }
    .mapTo(mutableSetOf()) { skipped -> skipped.node to skipped.owner }
  val named: List<ForwardDiagnostic> = diagnostics
    .filter { diagnostic -> diagnostic.symbol to diagnostic.owner !in planNamed }
  ForwardDiagnosticSink.emit(named, logger)
  return named.mapTo(mutableSetOf()) { diagnostic -> diagnostic.symbol to diagnostic.owner }
}

/**
 * ADR-118: whether a sealed subclass carries a `suspend fun` on its own surface. The arm rule is
 * the sealed route's everywhere (the planner's `sealedSubclassEntries`, the C# translator and the
 * Kotlin export builder): declared, plus inherited from an interface the sealed type does not
 * carry (ADR-101 amendment 2026-09-27), so the sealed base's `open suspend fun` belongs to no arm.
 */
private fun KSClassDeclaration.declaresSuspendMember(): Boolean = getAllFunctions().any { method ->
  method.getVisibility() == Visibility.PUBLIC &&
      isForwardArmMember(method) &&
      method.modifiers.contains(Modifier.SUSPEND)
}

/** A type an async route refused, as a sentence names it: only one with arguments is generic. */
private fun String.asRefusedType(): String =
  if (isGenericSpelling()) "the generic type $this" else this

private fun String.asRefusedTypeRemedy(): String =
  if (isGenericSpelling()) "a non-generic type" else "a class, an interface or a primitive/String"

// A function type is spelled with an arrow and keeps the generic wording.
private fun String.isGenericSpelling(): Boolean = '<' in this || "->" in this

private fun KSAnnotated.hasCNameAnnotation(): Boolean =
  annotations.any { annotation ->
    val name: String? = annotation.annotationType.resolve().declaration.qualifiedName?.asString()
    name == "kotlin.native.CName"
  }

/**
 * The generated C# in both the forms the ABI contract check needs: the CIR nodes for the ordinary
 * universe, and the rendered text that was written to Interop.cs for the legacy one (ADR-078).
 * Rendered once, so what is checked is what ships.
 */
private data class CsharpBindings(val cir: CirFile, val rendered: String)

/** A rendered `DllImport` entry point, whatever renderer printed it. */
private val RENDERED_ENTRY_POINT: Regex = Regex("EntryPoint = \"([^\"]*)\"")

internal class NugetProcessor(
  private val codeGenerator: CodeGenerator,
  logger: KSPLogger,
  private val context: NugetContext,
  // ADR-162: runs first inside every Kotlin-half per-declaration guard in `generateCNameWrappers`.
  // A no-op in every real build; a test passes one that throws for a named declaration, which is
  // the only way to reach the guards' failure arm without planting a throw in the generator.
  private val declarationStep: (KSDeclaration) -> Unit = {},
) : SymbolProcessor {

  private var processed = false

  private val renderer = CirRenderer()

  // ADR-064: every `logger.error(...)` this class makes (directly, or transitively through the
  // CIR translators it passes this to) routes through this wrapper, so `process()` can tell
  // whether an ERROR_* diagnostic (e.g. ERROR_CSHARP_SIGNATURE_COLLISION) fired during
  // generation, in time to skip writing `cNameExports.kt` for a construct that must never
  // compile — `logger.error` itself returns nothing, and KSP's own round-failure detection only
  // surfaces after `process()` returns.
  private val logger: ForwardDiagnosticTrackingLogger = ForwardDiagnosticTrackingLogger(logger)

  /**
   * ADR-162: the last line of containment. The per-declaration guards cover the loops, but the
   * round also does whole-file work no declaration owns — the ADR-066 closure, the post-passes,
   * and the single `CirRenderer.render` call, which cannot name a declaration without threading
   * `KSNode` through the whole CIR model (deferred). A failure there used to leave KSP printing one
   * bare `e: [ksp] java.lang.IllegalStateException: ...` with no `[nuget:...]` kind to grep for;
   * now it is labelled, at the cost of having no source location to attach.
   *
   * `Exception` only, so an `OutOfMemoryError` or a `StackOverflowError` still aborts the round.
   */
  override fun process(resolver: Resolver): List<KSAnnotated> = try {
    processRound(resolver)
  } catch (failure: Exception) {
    ForwardDiagnosticSink.emit(
      listOf(wholeRoundFailureDiagnostic(detail = internalFailureDetail(failure))),
      logger,
    )
    emptyList()
  }

  private fun processRound(resolver: Resolver): List<KSAnnotated> {
    if (processed) return emptyList()
    processed = true

    // ADR-100: the sink is a singleton inside a long-lived Gradle daemon; start this round empty so
    // NugetDiagnostics.json describes this compilation and no earlier one.
    ForwardDiagnosticSink.reset()

    // ADR-179: an invalid or override-disagreeing `@CSharpName` is fatal before anything renders.
    validateCSharpNames(resolver, logger)

    // ADR-163: every forward symbol this round mints starts with the sanitised library name, so a
    // library literally called `nuget` would mint into ADR-127's reserved runtime ABI space.
    // Checked before anything is planned, because there is no per-declaration fix for it: the
    // option is wrong, not the code.
    if (context.symbols.librarySegment == RESERVED_LIBRARY_SEGMENT) {
      ForwardDiagnosticSink.emit(
        listOf(
          ForwardDiagnostic(
            kind = ForwardDiagnosticKind.ERROR_RESERVED_LIBRARY_NAME,
            symbol = null,
            declaration = context.libraryName,
            reason = "The library name '${context.libraryName}' sanitises to " +
                "'$RESERVED_LIBRARY_SEGMENT', the leading segment ADR-127 reserves for the " +
                "nuget-runtime ABI. Every C entry point this build would mint " +
                "('${RESERVED_LIBRARY_SEGMENT}_...') could collide with a runtime export.",
            hint = "Rename the library: set `nuget { libraryName = \"...\" }` (or the " +
                "Kotlin/Native binary's base name) to anything whose lowercased, " +
                "`[a-z0-9_]`-sanitised form is not '$RESERVED_LIBRARY_SEGMENT'.",
            owner = null,
          ),
        ),
        logger,
      )
      return emptyList()
    }

    // ADR-063: the effective include set is the explicit `include` when non-empty, else
    // `[rootPackage]` when `rootPackage` is set, else empty (= all). Mirrors the reverse side's
    // `IsNamespaceIncluded` predicate exactly (exclude wins; empty include = all; prefix match).
    val effectiveInclude: List<String> = when {
      context.includePackages.isNotEmpty() -> context.includePackages
      context.rootPackage.isNotBlank() -> listOf(context.rootPackage)
      else -> emptyList()
    }

    // ADR-109: this module's own ADR-063 predicate as a value, so the identical matching rules
    // (exclude wins, by package prefix or by qualified declaration name per issue #53; empty
    // include = everything; otherwise a package-prefix test) can be applied to ANOTHER
    // publisher's scope without a second, drifting copy of them.
    val ownScope = PackageScope(include = effectiveInclude, exclude = context.excludePackages)

    // ADR-247: dependency callable roots. KSP cannot enumerate a klib package, so each
    // `admitCallable(...)` entry is resolved by `package.simpleName` (verified by spike: a
    // receiver-qualified spelling resolves to nothing). Every public, top-level, non-expect
    // extension hit is a root; module-local hits are already roots and are not duplicated.
    // An entry with no hit at all is fatal; one that resolves only to something v1 does not
    // admit is a named skip.
    val admittedCallables: List<KSFunctionDeclaration> = context.admitCallable.flatMap { entry ->
      val hits: List<KSFunctionDeclaration> = resolver
        .getFunctionDeclarationsByName(resolver.getKSNameFromString(entry), includeTopLevel = true)
        .toList()
      val dependencyHits: List<KSFunctionDeclaration> = hits.filter { it.containingFile == null }
      val admitted: List<KSFunctionDeclaration> = dependencyHits.filter { fn ->
        fn.getVisibility() == Visibility.PUBLIC &&
            fn.parentDeclaration == null &&
            fn.extensionReceiver != null &&
            !fn.isExpect
      }
      val unresolved: Boolean = hits.none { it.getVisibility() == Visibility.PUBLIC }
      if (unresolved) {
        ForwardDiagnosticSink.emit(
          listOf(
            ForwardDiagnostic(
              kind = ForwardDiagnosticKind.ERROR_UNRESOLVED_ADMITTED_CALLABLE,
              symbol = null,
              declaration = entry,
              reason = "admitCallable(\"$entry\") matched no public top-level function on the " +
                  "compile classpath.",
              hint = "Spell it as package + \".\" + simple name, without the receiver " +
                  "(\"com.example.lib.state\", not \"com.example.lib.Gadget.state\"), and check " +
                  "the declaring module is a dependency of this one.",
              // Build configuration, not a member: nothing was resolved to carry a remark.
              owner = null,
            ),
          ),
          logger,
        )
      }
      val unsupported: List<KSFunctionDeclaration> =
        if (unresolved) emptyList() else dependencyHits.filter { it !in admitted }
      ForwardDiagnosticSink.emit(
        unsupported.map { fn ->
          ForwardDiagnostic(
            kind = ForwardDiagnosticKind.SKIPPED_ADMITTED_CALLABLE_UNSUPPORTED,
            // ADR-066, verified: a klib declaration has no `containingFile`, so there is no
            // source location to point the author at.
            symbol = fn.takeIf { it.containingFile != null },
            declaration = fn.qualifiedName?.asString() ?: entry,
            reason = "admitCallable(\"$entry\") resolved to " +
                "${fn.qualifiedName?.asString() ?: entry} in package " +
                "${fn.packageName.asString()}, which is not a public top-level extension function",
            hint = "v1 admits top-level extension functions only; declare a module-local " +
                "wrapper for this callable, or move it to an extension.",
            // Nothing is generated for it and no C# declaration lost a member.
            owner = null,
          )
        },
        logger,
      )
      admitted
    }

    fun isExported(declaration: KSDeclaration): Boolean {
      val pkg: String = declaration.packageName.asString()
      val qualifiedName: String? = declaration.qualifiedName?.asString()

      // ADR-063 "Reverse-bound packages are always in scope": checked first, before exclude and
      // before include. A module that both publishes forward and consumes via `bind {}` returns
      // reverse-bound types from its own forward code; dropping the bound stub's declaration
      // while the forward-generated C# still references it is a dangling-reference build break,
      // not a scoping choice the user asked for.
      if (context.boundPackages.any { isUnderPackage(pkg, it) }) return true
      return ownScope.covers(pkg, qualifiedName)
    }

    // ADR-115: an opt-in-marked declaration is refused at the same place a package-scope refusal
    // is, so no C# type is declared for it and nothing in `CNameExports.kt` names it -- which is
    // the half of issue #113 that broke the generated file's own compile. Applied on top of the
    // scope predicate rather than inside it, so the marked declarations stay enumerable for the
    // diagnostic below. The reachability closure takes the composed predicate too, so a marked
    // dependency-module type is never admitted either.
    fun isMarkedOptIn(declaration: KSDeclaration): Boolean =
      declaration.optInMarker(context.exportMarkers) != null

    // A backticked top-level name with no `@CSharpName` (`fun \`tug hard\`()`) has no C# or C
    // spelling, so it leaves the export set here, once, for every route; named below.
    fun isExportedAndUnmarked(declaration: KSDeclaration): Boolean =
      (isExported(declaration) || declaration in admittedCallables) &&
        !isMarkedOptIn(declaration) &&
        declaration.hasBridgeableName()

    // ADR-154 §1: the additive `admit(...)` matcher — the exact by-package-or-by-qualified-name
    // rule `exclude` uses (issue #53), so one entry can name a single type or a whole package.
    fun admitEntry(declaration: KSDeclaration): String? = context.admit.matchesDeclaration(
      declaration.packageName.asString(),
      declaration.qualifiedName?.asString(),
    )

    // ADR-154 §2: the closure's admission predicate for a CROSS-MODULE declaration.
    //
    // `effectiveInclude.isNotEmpty()` on the first disjunct is load-bearing, not defensive:
    // `PackageScope.covers` answers `true` for every non-excluded package when its include list is
    // empty (`ForwardPublishedScope.kt`), and today that never reaches a klib declaration only
    // because admission rule 4 shuts the gate first. `admit(...)` opens that gate (see
    // `crossModuleAdmissionAllowed` below), so without the guard a build with no `rootPackage`, no
    // `include` and one `admit("io.ktor.http.Url")` would admit EVERY reachable klib declaration
    // and walk the whole compile classpath — ADR-066 Alternative 3, silently.
    //
    // `exclude` still wins (the closure tests it before this predicate) and ADR-115's opt-in
    // markers still refuse, on both disjuncts.
    fun isAdmitted(declaration: KSDeclaration): Boolean {
      if (effectiveInclude.isNotEmpty() && isExportedAndUnmarked(declaration)) return true
      return admitEntry(declaration) != null && !isMarkedOptIn(declaration)
    }

    // ADR-074: for a native compilation `getAllFiles()` returns both halves of every
    // `expect`/`actual` pair as two files of one compilation (Verified, spike finding 1), so this
    // raw list is the shared input for the `isExpect` filter below, the by-name expect index, and
    // Decision 2's `actual typealias` target map.
    //
    // Ordering invariant: every generated file (`Interop.cs`, `CNameExports.kt`, `ForwardAbi.json`)
    // takes its declaration order from this list, so files are sorted by path here, once, and
    // nothing downstream depends on the order KSP enumerated them. KSP hands files over in
    // directory-listing order, which is hash-based on ext4, so without this a Linux pack ordered a
    // RID's `actual` files differently from a Windows or macOS pack and the cross-RID contract
    // check failed. Within a file, declarations keep source order. Separators are normalised so
    // the order is the same on every host, not merely stable on each.
    val allFilesDeclarations: List<KSDeclaration> = resolver.getAllFiles()
      .sortedBy { file -> file.filePath.replace('\\', '/') }
      .flatMap { it.declarations }
      .toList()

    val candidateDeclarations: List<KSDeclaration> = (allFilesDeclarations + admittedCallables)
      .filter { it.packageName.asString() != "io.github.xxfast.kotlin.native.nuget.generated" }
      // ADR-074: the `actual` is the export root. Without this every pair is planned twice under
      // one qualified name and trips a catalog duplicate guard. Same rule, same three declaration
      // kinds, as Kotlin/Native's own C export (`CAdapterGenerator`) and ObjC export. No
      // diagnostic: filtering an `expect` is normal and every Kotlin backend does it silently.
      .filter { !it.isExpect }
      .toList()

    // ADR-245 decision 1: a module's own `kotlin-winrt` object (a subclass of a projected class,
    // an `IWinRTObject` implementer) has no CsWinRT projection to cross as, and a generated
    // wrapper would hide the COM object it is. Never a root; named below.
    fun isOwnWinRTObject(declaration: KSDeclaration): Boolean =
      declaration is KSClassDeclaration && declaration.isKotlinWinRTDeclaration()

    val allDeclarations: List<KSDeclaration> =
      candidateDeclarations.filter(::isExportedAndUnmarked).filterNot(::isOwnWinRTObject)

    ForwardDiagnosticSink.emit(
      candidateDeclarations.filter { declaration ->
        isExportedAndUnmarked(declaration) && isOwnWinRTObject(declaration)
      }.map { declaration -> winrtObjectDiagnostic(declaration as KSClassDeclaration, own = true) },
      logger,
    )

    // ADR-157: the name index `armIneligibility` reads, so a `{Enum}Arm` box whose name is already
    // taken refuses its hierarchy by name instead of emitting a CS0101 nothing explains. Every
    // declared class in the module, not just the exported ones: a C# type this build does not emit
    // still cannot collide, but an internal Kotlin class is not the hazard -- the hazard is a
    // *public* sibling, and this filter is the same one the roots use.
    ForwardDeclaredTypeNames.reset(
      allDeclarations.asSequence().filterIsInstance<KSClassDeclaration>(),
    )
    // The members of every public subclass, so a base's backing wrapper is named past them.
    ForwardSubclassMemberNames.reset(
      allDeclarations.asSequence().filterIsInstance<KSClassDeclaration>(),
    )

    ForwardDiagnosticSink.emit(
      nonIdentifierNameDiagnostics(
        topLevel = candidateDeclarations.filter { declaration ->
          isExported(declaration) && !isMarkedOptIn(declaration)
        },
      ),
      logger,
    )

    // ADR-115: named once, where the author wrote the marker. A marked *member* of an exported
    // class skips per-callable in the planner instead; only a declaration the scope would
    // otherwise have exported is reported here, so an out-of-scope marked declaration stays silent
    // exactly as an unmarked one does.
    ForwardDiagnosticSink.emit(
      candidateDeclarations
        .filter { declaration -> isExported(declaration) && isMarkedOptIn(declaration) }
        .map { declaration ->
          ForwardDiagnostic(
            kind = ForwardDiagnosticKind.SKIPPED_OPT_IN_MARKER,
            symbol = declaration,
            declaration = declaration.qualifiedName?.asString()
              ?: declaration.simpleName.asString(),
            reason = ForwardPlanSkipReason.OPT_IN_MARKER
              .diagnosticReason(declaration.optInMarker(context.exportMarkers)),
            hint = ForwardPlanSkipReason.OPT_IN_MARKER
              .diagnosticHint(declaration.optInMarker(context.exportMarkers)),
            // Issue #249: a marked top-level function or property leaves a hole in its ADR-007
            // file holder and is named there. A marked TYPE has no C# owner at all -- nothing is
            // generated for it and nothing else lost a member -- so it stays ownerless.
            // An EXTENSION is ownerless for the same reason a dropped extension receiver is: its
            // holder is `{Receiver}Extensions`, which this declaration may have been the only
            // member of.
            owner = when (declaration) {
              is KSFunctionDeclaration ->
                declaration.forwardFileClassOwner().takeIf { declaration.extensionReceiver == null }

              is KSPropertyDeclaration ->
                declaration.forwardFileClassOwner().takeIf { declaration.extensionReceiver == null }

              else -> null
            },
            member = declaration.simpleName.asString(),
          )
        },
      logger,
    )

    // Issue #55: scoping that admits nothing used to be indistinguishable from a module with no
    // public API at all: `packNuget` stayed green with no `Interop.cs` in the package. Say so
    // once, naming the scope that did it, before the `hasNothingToProcess` early return below.
    if (allDeclarations.isEmpty() && candidateDeclarations.isNotEmpty()) {
      val scope: String = buildList {
        if (context.includePackages.isNotEmpty()) {
          add("include(${context.includePackages.joinToString { "\"$it\"" }})")
        }
        if (context.excludePackages.isNotEmpty()) {
          add("exclude(${context.excludePackages.joinToString { "\"$it\"" }})")
        }
        // ADR-154: listed for completeness, never as the cause — `admit(...)` is dependency-only
        // and cannot empty the module's OWN export set, which is what this diagnostic is about.
        if (context.admit.isNotEmpty()) {
          add("admit(${context.admit.joinToString { "\"$it\"" }})")
        }
        if (context.rootPackage.isNotBlank()) add("rootPackage = \"${context.rootPackage}\"")
      }.joinToString()
      val packages: String = candidateDeclarations
        .map { it.packageName.asString() }
        .distinct()
        .sorted()
        .joinToString { "\"$it\"" }
      ForwardDiagnosticSink.emit(
        listOf(
          ForwardDiagnostic(
            kind = ForwardDiagnosticKind.SKIPPED_ALL_DECLARATIONS,
            symbol = null,
            declaration = context.libraryName,
            reason = "the export scope ($scope) admits none of the module's " +
                "${candidateDeclarations.size} public declaration(s) in package(s) $packages, " +
                "so no Interop.cs is generated",
            hint = "an explicit include replaces the rootPackage default rather than adding to " +
                "it: list your own package(s) in include(...) as well, or drop include(...) to " +
                "fall back to rootPackage",
            // Build configuration, not a member: no `Interop.cs` is generated at all here, so
            // there is no declaration to carry a remark.
            owner = null,
          ),
        ),
        logger,
      )
    }

    // ADR-074: kept because the `actual` is structurally complete but metadata-poor (no KDoc, no
    // annotations, no parameter defaults). `findExpects()` is Verified empty on KSP 2.3.10, so the
    // qualified name is the only available link. Consumed by Decision 2 (actual typealias target
    // redirect) and Decision 3 (per-file C# static class naming). ADR-096: overloaded `expect fun`s
    // share one qualified name, so the index resolves functions by signature rather than by name.
    val expects = ExpectIndex(allFilesDeclarations) { name ->
      resolver.getClassDeclarationByName(resolver.getKSNameFromString(name))
    }

    // ADR-074 Decision 2: collected from the same funnel input, before the `isExpect` filter drops
    // the paired expect class. `findActualType()` resolves the alias to its target
    // KSClassDeclaration (Verified, spike finding 8); keyed by the alias's own qualified name,
    // which is always the *expect*'s qualified name (Kotlin requires an `actual typealias` to
    // share the expect's package and simple name), since a type reference to that name is exactly
    // what the classifier/reachability-closure redirect needs to intercept.
    val actualTypeAliasTargets: Map<String, KSClassDeclaration> = allFilesDeclarations
      .filterIsInstance<KSTypeAlias>()
      .filter { it.isActual }
      .mapNotNull { alias -> alias.qualifiedName?.asString()?.let { it to alias.findActualType() } }
      .toMap()

    val allFunctions: List<KSFunctionDeclaration> = allDeclarations
      .filterIsInstance<KSFunctionDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.parentDeclaration == null }
      .filter { it.extensionReceiver == null }
      .filter { !it.hasCNameAnnotation() }

    val extensionFunctions: List<KSFunctionDeclaration> = allDeclarations
      .filterIsInstance<KSFunctionDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.parentDeclaration == null }
      .filter { it.extensionReceiver != null }
      .filter { !it.hasCNameAnnotation() }

    // ADR-213: every top-level `fun <T>` is planned like any other top-level function, as a static
    // generic method, except ADR-198's reified unspellable case. The suspend partition comes
    // first: ADR-214, a `suspend fun <T>` takes the suspend route, never the plan's sync route.
    val (suspendCandidates, regularCandidates) = allFunctions
      .partition { it.modifiers.contains(Modifier.SUSPEND) }
    val suspendFunctions: List<KSFunctionDeclaration> = suspendCandidates
      .filter { it.isPlannedTopLevelFunction() }
    val functions: List<KSFunctionDeclaration> = regularCandidates
      .filter { it.isPlannedTopLevelFunction() }
    val genericFunctions: List<KSFunctionDeclaration> =
      allFunctions.filterNot { it.isPlannedTopLevelFunction() }

    val allProperties: List<KSPropertyDeclaration> = allDeclarations
      .filterIsInstance<KSPropertyDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.parentDeclaration == null }
      .filter { it.extensionReceiver == null }

    val extensionProperties: List<KSPropertyDeclaration> = allDeclarations
      .filterIsInstance<KSPropertyDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.parentDeclaration == null }
      .filter { it.extensionReceiver != null }

    val properties: List<KSPropertyDeclaration> = allProperties
      .filter { !it.modifiers.contains(Modifier.CONST) }
    val constProperties: List<KSPropertyDeclaration> = allProperties
      .filter { it.modifiers.contains(Modifier.CONST) }

    val rootClasses: List<KSClassDeclaration> = allDeclarations
      .filterIsInstance<KSClassDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.classKind == ClassKind.CLASS }
      .filter { it.parentDeclaration == null }
      .filter { !it.modifiers.contains(Modifier.SEALED) }
      // Issue #54: a subclass declared *beside* its sealed base is a top-level class too, so
      // without this it was collected twice -- once here as a plain namespace-level class with
      // `label_*` exports, once by the ADR-009 sealed route as `Shape.Label` with `shape_label_*`
      // exports. The sealed route owns it.
      .filter { !it.isSealedSubclass() }
      .filter { !it.isValueClass() }

    val rootValueClasses: List<KSClassDeclaration> = allDeclarations
      .filterIsInstance<KSClassDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.classKind == ClassKind.CLASS }
      .filter { it.parentDeclaration == null }
      .filter { it.isValueClass() }

    // ADR-112: the kind test used to be `classKind == CLASS`, so a sealed INTERFACE fell through
    // to `rootInterfaces` below and was declared as a bare `IShape` nothing could be typed with.
    // An eligible one (`isEligibleSealedType`) enters here instead and renders exactly like a
    // sealed class; an ineligible one stays on the interface route and says why.
    val rootSealedClasses: List<KSClassDeclaration> = allDeclarations
      .filterIsInstance<KSClassDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.parentDeclaration == null }
      .filter { it.isEligibleSealedType() }

    val rootObjects: List<KSClassDeclaration> = allDeclarations
      .filterIsInstance<KSClassDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.classKind == ClassKind.OBJECT }
      .filter { it.parentDeclaration == null }
      // Issue #110, the object half of the issue #54 rule above: an `object` declared *beside* its
      // sealed base is a top-level object too, so without this it was declared twice -- once by the
      // ADR-009 sealed route as `FlatShape.Loaf`, and once here as an empty namespace-level
      // `public static class Loaf` (CS0101 against the sealed arm, and CS0722 at every position
      // that returns the concrete arm). The sealed route owns it.
      .filter { !it.isSealedSubclass() }

    val rootEnums: List<KSClassDeclaration> = allDeclarations
      .filterIsInstance<KSClassDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.classKind == ClassKind.ENUM_CLASS }
      .filter { it.parentDeclaration == null }
      // ADR-125: the enum half of the same rule, and the reason this bucket used to be the only
      // one without it. An `enum class` arm is refused by `sealedInterfaceIneligibility()`, so
      // nothing reaches this filter today; it stays because it is what turns a future widening
      // mistake into a missing type rather than CS0101 in every consumer's build.
      .filter { !it.isSealedSubclass() }

    val rootInterfaces: List<KSClassDeclaration> = allDeclarations
      .filterIsInstance<KSClassDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.classKind == ClassKind.INTERFACE }
      .filter { it.parentDeclaration == null }
      // ADR-112: an eligible sealed interface is declared by `rootSealedClasses` above as an
      // abstract class. Declaring it here as well would emit both that class and the ADR-040
      // backing wrapper under the same name (CS0101 in every consumer).
      .filter { !it.isEligibleSealedInterface() }
      // ADR-088: a bound interface's ADR-070 stub is now `public`, so without this it would enter
      // the forward export scan and be re-projected as a DUPLICATE `IIFeedable` + backing wrapper
      // (the shipped enum-duplication precedent, deliberately not extended). The classifier maps
      // it to the ORIGINAL `Test.Menagerie.IFeedable` instead, which is only coherent if this
      // pipeline never mints a second managed type for the same concept.
      .filter { it.qualifiedName?.asString() !in context.boundInterfaces }

    // ADR-064 (2026-09-07 amendment): every bucket above keys on CLASS/OBJECT/ENUM_CLASS/
    // INTERFACE, so a public `annotation class` passed `isExported`, landed in `allDeclarations`
    // and was then matched by nothing -- absent from the generated C# with no diagnostic at all.
    // There is no C# projection of a Kotlin annotation worth generating, so it stays absent; it
    // just says so now. Emitted here, before the `hasNothingToProcess` early return below, so a
    // module whose only public declaration is an annotation class still writes it into
    // NugetDiagnostics.json. An `expect annotation class` is dropped by the `isExpect` filter and
    // its `actual` is named here, the same "the actual is the export root" rule ADR-074 uses.
    val rootAnnotationClasses: List<KSClassDeclaration> = allDeclarations
      .filterIsInstance<KSClassDeclaration>()
      .filter { it.getVisibility() == Visibility.PUBLIC }
      .filter { it.classKind == ClassKind.ANNOTATION_CLASS }
      .filter { it.parentDeclaration == null }
    ForwardDiagnosticSink.emit(
      rootAnnotationClasses.map { annotation ->
        ForwardDiagnostic(
          kind = ForwardDiagnosticKind.SKIPPED_ANNOTATION_CLASS,
          symbol = annotation,
          declaration = annotation.qualifiedName?.asString() ?: annotation.simpleName.asString(),
          reason = "annotation classes are not bridged; there is no C# projection of a Kotlin " +
              "annotation, so nothing is generated for it",
          hint = "usages of it on exported declarations are unaffected. Make it internal, or " +
              "exclude(...) its package, if the warning is unwanted",
          // A whole-type skip: nothing is generated for the annotation and no other declaration
          // lost a member, so there is no owner to name it on.
          owner = null,
        )
      },
      logger,
    )

    // ADR-066: the reachability closure discovers dependency-module (klib) declarations reachable
    // from these module-local roots — the only way in, since `getDeclarationsFromPackage` returns
    // empty for a klib dependency (verified). A discovered declaration is admitted iff it passes
    // the same `isExported` predicate the roots already did, and only when the module
    // crosses into `include`/`rootPackage` scope at all (admission rule 4).
    val reachability: ForwardReachabilityResult = ForwardReachabilityClosure(
      isExported = { declaration -> isExportedAndUnmarked(declaration) && !isOwnWinRTObject(declaration) },
      isExcluded = { declaration ->
        ownScope.excludes(declaration.packageName.asString(), declaration.qualifiedName?.asString())
      },
      isAdmitted = ::isAdmitted,
      // ADR-154 §2: `admit(...)` opens rule 4's gate too. Neither set still means "never cross the
      // module boundary"; the per-type predicate above is what keeps the crossing bounded.
      crossModuleAdmissionAllowed = effectiveInclude.isNotEmpty() || context.admit.isNotEmpty() ||
        context.admitCallable.isNotEmpty(),
      actualTypeAliasTargets = actualTypeAliasTargets,
    ).walk(
      classes = rootClasses,
      valueClasses = rootValueClasses,
      sealedClasses = rootSealedClasses,
      objects = rootObjects,
      enums = rootEnums,
      interfaces = rootInterfaces,
      functions = functions + genericFunctions + suspendFunctions,
      extensionFunctions = extensionFunctions,
      properties = properties + constProperties,
      extensionProperties = extensionProperties,
    )
    ForwardDiagnosticSink.emit(
      reachability.winrtDeclined.map { declaration -> winrtObjectDiagnostic(declaration, own = false) },
      logger,
    )
    if (reachability.admitted.isNotEmpty()) {
      ForwardDiagnosticSink.emit(
        listOf(
          ForwardDiagnostic(
            kind = ForwardDiagnosticKind.INFO_EXPORTED_FROM_DEPENDENCY,
            symbol = null,
            declaration = context.className,
            reason = "the export closure admitted ${reachability.admitted.size} type(s) from " +
                "dependency modules: " +
                reachability.admitted.keys.sorted().joinToString(", "),
            hint = "these are generated exactly like module-local types; " +
                "narrow with exclude(...) if any of them should not be part of the public API",
            // Nothing is skipped: a run-level manifest of what WAS exported.
            owner = null,
          ),
        ),
        logger,
      )
    }

    // ADR-109: the same admitted set, matched against every OTHER forward publisher's export
    // scope in this Gradle build (`nuget.publishedScopes`; this module's own entry was dropped at
    // parse time). ADR-066 generates an admitted dependency type into THIS module's package, over
    // its own opaque handle — so if another published package's scope also covers that type's
    // package, that package declares its own unrelated copy and a consumer referencing both sees
    // two C# types for one Kotlin type. By package, or by the qualified name another publisher
    // passed to ADR-154's `admit(...)`, is the only match available: a cross-module
    // declaration carries no module identity at all.
    //
    // Nothing is skipped: the type still exports, the generated output is byte-identical, and the
    // remedy is structural. One line per (admitted type, covering publisher).
    val duplicated: List<ForwardDiagnostic> = reachability.admitted.values
      .sortedBy { requireNotNull(it.qualifiedName).asString() }
      .flatMap { cls ->
        val pkg: String = cls.packageName.asString()
        val qualifiedName: String = requireNotNull(cls.qualifiedName).asString()
        context.publishedScopes
          .mapNotNull { scope -> scope.matchedBy(pkg, qualifiedName)?.let { scope to it } }
          .map { (scope, admitted) ->
            // ADR-154 meets ADR-109: an empty match is the other publisher's include scope, the
            // original package match, kept byte-identical; otherwise it is the `admit(...)` entry
            // (a package or this very type by name) that reaches it, quoted with the type.
            val byAdmit: Boolean = admitted.isNotEmpty()
            val covering: String =
              if (byAdmit) "(admit \"$admitted\") also covers $qualifiedName"
              else "(rootPackage/include ${scope.scope.include.joinToString { "\"$it\"" }}) also " +
                "covers it"
            val excluded: String = if (byAdmit) qualifiedName else pkg
            ForwardDiagnostic(
              kind = ForwardDiagnosticKind.WARNING_DUPLICATED_DEPENDENCY_TYPE,
              // ADR-066, verified: a klib declaration has no `containingFile`, so there is no
              // source location to point the author at.
              symbol = null,
              declaration = qualifiedName,
              reason = "the export closure admitted it from a dependency module, and the " +
                  "${scope.packageId} NuGet package's export scope $covering, so " +
                  "${scope.packageId} declares its own copy (certainly if it is " +
                  "one of ${scope.packageId}'s own types, otherwise whenever " +
                  "${scope.packageId}'s API reaches it) and a consumer referencing both packages " +
                  "sees two unrelated C# " +
                  "types for one Kotlin type, with no conversion between them",
              // ADR-109 is explicit that a shared models NuGet is NOT a remedy and must never be
              // suggested: two published modules are two native libraries in one process, each
              // with its own Kotlin runtime and heap, so an ADR-003 StableRef handle minted in one
              // is meaningless to the other's exports.
              hint = "Kotlin objects cannot cross between two native libraries, so export it " +
                  "from exactly one package: publish a single umbrella module that depends on " +
                  "both, or add exclude(\"$excluded\") to nuget { publish { } } here so only " +
                  "${scope.packageId} declares it (callables reaching it are then skipped with " +
                  "${ForwardDiagnosticKind.SKIPPED_UNEXPORTED_DEPENDENCY_TYPE.name})",
              // Nothing is skipped and the generated output is byte-identical (the verb says so),
              // so there is no hole to report on a declaration.
              owner = null,
            )
          }
      }
    if (duplicated.isNotEmpty()) ForwardDiagnosticSink.emit(duplicated, logger)

    val dependencyByBucket: Map<ForwardReachabilityBucket, List<KSClassDeclaration>> =
      reachability.admitted.values.groupBy { cls ->
        reachability.bucketOf.getValue(requireNotNull(cls.qualifiedName).asString())
      }

    fun dependenciesIn(bucket: ForwardReachabilityBucket): List<KSClassDeclaration> =
      dependencyByBucket[bucket] ?: emptyList()

    // ADR-133: the root+dependency sets. The nested walk below appends to them, so a nested
    // declaration reaches `exportedObjectHandles`, the planner catalog, the Kotlin export
    // generators and the CIR translator exactly like a top-level one.
    val declaredClasses: List<KSClassDeclaration> =
      rootClasses + dependenciesIn(ForwardReachabilityBucket.CLASS)
    val declaredValueClasses: List<KSClassDeclaration> =
      rootValueClasses + dependenciesIn(ForwardReachabilityBucket.VALUE_CLASS)
    // ADR-199: a generic sealed class is declared like any other, on the ADR-009 route, with its
    // arms on the ADR-196 non-generic holder.
    // An intermediate sealed arm of a generic hierarchy (`sealed class Fault<T> : Outcome<T>()`)
    // is a generic sealed hierarchy of its own, declared on its parent's holder, so it is planned,
    // exported and discriminated like any other.
    val sealedClasses: List<KSClassDeclaration> =
      (rootSealedClasses + dependenciesIn(ForwardReachabilityBucket.SEALED_CLASS))
        .flatMap { sealed -> listOf(sealed) + sealed.intermediateGenericSealedArms() }
    val declaredObjects: List<KSClassDeclaration> =
      rootObjects + dependenciesIn(ForwardReachabilityBucket.OBJECT)
    val declaredEnums: List<KSClassDeclaration> =
      rootEnums + dependenciesIn(ForwardReachabilityBucket.ENUM)
    val declaredInterfaces: List<KSClassDeclaration> =
      rootInterfaces + dependenciesIn(ForwardReachabilityBucket.INTERFACE)

    // ADR-133: the owner walk is the SOLE declarer of a nested type. Every root bucket filters
    // `parentDeclaration == null` and the ADR-066 closure feeds a nested dependency declaration to
    // no root list, so a nested declaration enters the pipeline here and nowhere else: declaring it
    // twice would be CS0101 in every consumer (the issue #54/#110 lesson).
    //
    // Excluded before any decision: a sealed subclass (ADR-009 declares it nested under its base),
    // a companion object (ADR-013 folds it into its owner's statics), and an arm of an ineligible
    // sealed interface (ADR-112 warns once for the whole hierarchy).
    val nestedCandidates: List<KSClassDeclaration> =
      (declaredClasses + declaredValueClasses + sealedClasses + declaredObjects +
          declaredInterfaces + declaredEnums)
        .flatMap { owner -> owner.nestedClassDeclarations() }
        .filter { it.getVisibility() == Visibility.PUBLIC }
        .filter { !it.isCompanionObject }
        .filter { !it.isSealedSubclass() }
        .filter { !it.isArmOfIneligibleSealedInterface() }
        .filter { it.classKind in NESTED_DECLARATION_KINDS }
        .distinctBy { it.qualifiedName?.asString() ?: it.simpleName.asString() }
        .sortedBy { it.qualifiedName?.asString() ?: it.simpleName.asString() }

    // ADR-133 surface 6: Kotlin permits `class Config` beside `val config: Config`; C# does not
    // (CS0102), and it permits a nested type named like its owner, which C# rejects too (CS0542).
    // Fatal and skipped, never emitted: the alternative is C# the consumer cannot compile, with no
    // KSP message naming the Kotlin shape that caused it.
    val nestedCollisions: Map<String, NestedOwnerScopeCollision> = nestedCandidates
      .filter { it.nestedDeclarationDeferral() == null }
      .mapNotNull { nested ->
        val collision: NestedOwnerScopeCollision =
          nested.nestedOwnerScopeCollision() ?: return@mapNotNull null
        (nested.qualifiedName?.asString() ?: nested.simpleName.asString()) to collision
      }
      .toMap()
    // ADR-133: deferred, not emitted here. `NugetProcessor` stops before writing `CNameExports.kt`
    // once any ERROR_* has fired (ADR-064's gate), and that gate exists for a construct that must
    // never compile. This one is different: the colliding nested type is SKIPPED, so both halves of
    // the generated output are valid and the ABI contract check should still run over them. The
    // error is an authoring failure, so it still fails the consumer's build -- it just fires after
    // the two files are written.
    val nestedCollisionDiagnostics: List<ForwardDiagnostic> = nestedCandidates
      .filter { (it.qualifiedName?.asString() ?: it.simpleName.asString()) in nestedCollisions }
      .map { nested ->
        val name: String = nested.qualifiedName?.asString() ?: nested.simpleName.asString()
        val collision: NestedOwnerScopeCollision = nestedCollisions.getValue(name)
        ForwardDiagnostic(
          kind = ForwardDiagnosticKind.ERROR_CSHARP_SIGNATURE_COLLISION,
          symbol = nested.takeIf { it.containingFile != null },
          declaration = name,
          reason = "nested ${nested.nestedDeclarationKind()} `$name` is declared in C# as " +
              "`${nested.nestedCsName()}`, whose name collides with ${collision.reason}",
          hint = collision.hint,
          // ERROR_*: the build fails, so no consumer ever reads a generated file for it.
          owner = null,
        )
      }

    val (nestedDeclared: List<KSClassDeclaration>, nestedDeferred: List<KSClassDeclaration>) =
      nestedCandidates
        .filter { (it.qualifiedName?.asString() ?: it.simpleName.asString()) !in nestedCollisions }
        .partition { it.nestedDeclarationDeferral() == null }

    // ADR-064's named skip survives for exactly the owner and candidate shapes ADR-133 defers, and
    // the reason now names WHICH shape rather than "only top-level declarations are declared".
    ForwardDiagnosticSink.emit(
      nestedDeferred.map { nested ->
        val name: String = nested.qualifiedName?.asString() ?: nested.simpleName.asString()
        ForwardDiagnostic(
          kind = ForwardDiagnosticKind.SKIPPED_NESTED_DECLARATION,
          // ADR-066, verified: a klib declaration has no containing file, so an admitted
          // dependency type's nested declaration has no source location to point at.
          symbol = nested.takeIf { it.containingFile != null },
          declaration = name,
          reason = "nested ${nested.nestedDeclarationKind()} `$name` is not declared in C#: " +
              "${nested.nestedDeclarationDeferral()}",
          // An `inner class` reads `this@Outer`, so moving it as it stands does not compile; its
          // remedy has to say where the outer instance goes instead.
          hint = if (Modifier.INNER in nested.modifiers) {
            "drop `inner`, take the outer instance as a constructor parameter, and move it to " +
                "the top level of its file"
          } else {
            "move it to the top level of its file"
          },
          // A whole-declaration skip (ADR-133 defers the nested TYPE, not a member of one): the
          // owner would be the enclosing type, and the memo's deferred list keeps it there until
          // a fixture asks for it.
          owner = null,
        )
      },
      logger,
    )

    val allClasses: List<KSClassDeclaration> =
      // ADR-134: a nested `value class` is a CLASS too, and belongs to the value-class bucket
      // below. Declaring it here as well would emit a handle class beside the record struct.
      declaredClasses +
          nestedDeclared.filter { it.classKind == ClassKind.CLASS && !it.isValueClass() }
    // ADR-134: the nested `value class` candidate, declared as a nested `readonly record struct`
    // under any admitted owner. One list from here on, so the KotlinPoet exports, the plan catalog
    // and the CIR translator cannot disagree about which value classes exist.
    // Narrowed to `valueClasses` below, once a classifier exists to read each underlying.
    val valueClassCandidates: List<KSClassDeclaration> =
      declaredValueClasses + nestedDeclared.filter { it.isValueClass() }
    val objects: List<KSClassDeclaration> =
      declaredObjects + nestedDeclared.filter { it.classKind == ClassKind.OBJECT }
    val enums: List<KSClassDeclaration> =
      declaredEnums + nestedDeclared.filter { it.classKind == ClassKind.ENUM_CLASS }
    val interfaces: List<KSClassDeclaration> =
      declaredInterfaces + nestedDeclared.filter { it.classKind == ClassKind.INTERFACE }

    // ADR-147: generic classes are ordinary classes now; one bucket, one route.
    val classes: List<KSClassDeclaration> = allClasses

    val hasNothingToProcess: Boolean = functions.isEmpty() && genericFunctions.isEmpty() &&
        extensionFunctions.isEmpty() && extensionProperties.isEmpty() &&
        classes.isEmpty() && enums.isEmpty() &&
        interfaces.isEmpty() && sealedClasses.isEmpty() && objects.isEmpty() &&
        properties.isEmpty() && constProperties.isEmpty() && valueClassCandidates.isEmpty() &&
        suspendFunctions.isEmpty()
    // ADR-177: the optional mapping rows (kotlinx-io) whose class KSP resolved on the classpath.
    val presentOptionalExceptionRows: List<KotlinExceptionRow> =
      KOTLIN_EXCEPTION_TYPES.filter { row ->
        row.optional && expects.classByName(row.kotlinType) != null
      }

    // ADR-241: the exported `Throwable` classes, deepest first, with their C# exception base.
    val exportedExceptionTypes: List<ExportedExceptionType> =
      exportedExceptionTypes(allClasses, sealedClasses)
    ForwardDiagnosticSink.emit(exceptionMemberCollisions(exportedExceptionTypes), logger)

    if (hasNothingToProcess) {
      // Issue #55: the diagnostics file is what `nugetReportDiagnostics` re-emits, so the
      // SKIPPED_ALL_DECLARATIONS warning above has to reach it even though nothing else is written.
      writeForwardDiagnostics(Dependencies.ALL_FILES)
      // ADR-203: the plugin-generated reverse envelope (`nugetKotlinError`) classifies with this
      // module's `nugetMappedType`, so a module that exports nothing but binds a NuGet package
      // still needs the classifier. Only the classifier: no export, no `Interop.cs`.
      FileSpec
        .builder("io.github.xxfast.kotlin.native.nuget.generated", "CNameExports")
        .addImport(NUGET_RUNTIME_PACKAGE, "nugetStdlibMappedType")
        .addAnnotation(
          AnnotationSpec.builder(ClassName("kotlin", "OptIn"))
            .addMember("%T::class", ClassName(NUGET_RUNTIME_PACKAGE, "NugetRuntimeApi"))
            .build()
        )
        .addFunction(nugetMappedTypeFunction(emptyList()))
        .addFunction(nugetRowTypeFunction(presentOptionalExceptionRows))
        .build()
        .writeTo(codeGenerator, Dependencies.ALL_FILES)
      return emptyList()
    }

    // This processor is whole-module by construction: every round rescans
    // resolver.getAllFiles() and rewrites one Interop.cs and one CNameExports.kt from
    // everything. A narrower dependency set (e.g. only the files backing the declaration
    // buckets above) has never been correct here, since it silently drops any bucket an
    // agent forgets to list (see ROADMAP.md Tier 1 suspendFunctions). ALL_FILES gives every
    // incremental round the same semantics as a clean build, the only configuration known
    // to be correct.
    val deps = Dependencies.ALL_FILES

    // Phase 2 shadow migration: construct the source-neutral catalog once while KSP symbols are
    // still available, before either legacy emitter runs. It remains observational for now.
    val exportedObjectHandles: Set<String> = buildSet {
      allClasses.forEach { cls -> cls.qualifiedName?.asString()?.let(::add) }
      enums.forEach { enum -> enum.qualifiedName?.asString()?.let(::add) }
      interfaces.forEach { iface -> iface.qualifiedName?.asString()?.let(::add) }
      sealedClasses.forEach { sealed ->
        sealed.qualifiedName?.asString()?.let(::add)
        sealed.getSealedSubclasses().forEach { subclass ->
          subclass.qualifiedName?.asString()?.let(::add)
        }
      }
      objects.forEach { obj -> obj.qualifiedName?.asString()?.let(::add) }
    }

    // ADR-112: an ineligible sealed interface is still declared as `I<Name>`, and every member
    // typed with it still skips as SKIPPED_SEALED_POSITION, but that skip can only say there is no
    // discriminator -- never why. Named here, once, at the declaration, with the disqualifying
    // reason. ADR-204: after the export set, because whether the arms are declared handle classes
    // is answered against it, and the classifier and translator answer against the same set; an
    // ineligible sealed interface is in `interfaces`, so `hasNothingToProcess` never returns first.
    ForwardDiagnosticSink.emit(
      interfaces
        .filter { it.isSealedInterface() }
        .mapNotNull { iface ->
          val reason: String = iface.sealedInterfaceIneligibility() ?: return@mapNotNull null
          val overArms: String =
            iface.declaredArmsIneligibility(exportedObjectHandles) ?: return@mapNotNull null
          val name: String = iface.qualifiedName?.asString() ?: iface.simpleName.asString()
          ForwardDiagnostic(
            kind = ForwardDiagnosticKind.SKIPPED_INELIGIBLE_SEALED_INTERFACE,
            // ADR-066, verified: a klib declaration has no containing file.
            symbol = iface.takeIf { it.containingFile != null },
            declaration = name,
            reason = "sealed interface `$name` is declared as " +
                "`I${iface.simpleName.asString()}` but cannot be reconstructed in C#: it is not " +
                "an abstract class because $reason; and not over its declared arms because " +
                overArms,
            // ADR-125: the reason now always names a C# constraint, so the hint names the
            // constraints too. ADR-204: two shapes bind, so the hint names both.
            hint = "either every subclass is a class or object, or an enum class (boxed as " +
                "`{Enum}Arm`, ADR-157), with no other superclass, no sub-interface and no second " +
                "sealed interface; or every subclass is an exported, non-abstract, non-generic " +
                "top-level class or an arm of a non-generic sealed class, none extending " +
                "another. Or declare it as a sealed class",
            // The interface IS declared (as `I<Name>`); what is missing is the discriminator, and
            // every member typed with it is named on its own owner by its own position skip.
            owner = null,
          )
        },
      logger,
    )
    // ADR-134: the value classes the renderer declares, nested ones included. Kept out of
    // `exportedObjectHandles` above: a record struct is not a handle, and that set answers a
    // different question for `forwardSuperClass` and the legacy `csTypeArguments` route.
    fun classifierFor(exportedValueClasses: Set<String>) = ForwardBridgeTypeClassifier(
      ForwardBridgeTypeContext(
        exportedObjectHandles = exportedObjectHandles,
        exportedValueClasses = exportedValueClasses,
        rootPackage = context.rootPackage,
        rootNamespace = context.rootNamespace,
        actualTypeAliasTargets = actualTypeAliasTargets,
        boundInterfaces = context.boundInterfaces,
        refusedDependencyTypes = reachability.refused,
        exportMarkers = context.exportMarkers,
        symbols = context.symbols,
        winrtNames = context.winrtNames,
        winrtSuperset = context.winrtSuperset,
        winrtProjections = context.winrtProjections,
        expects = expects,
      ),
    )
    // A value class whose underlying neither wire implements (`Char`, a plain interface,
    // `Instant`, a collection, ...) is not declared at all, and says so here, once, by name. The
    // planner and the Kotlin export builder read the same rule, so it can no longer reach them as
    // half a constructor and abort KSP. Members typed with it then skip as an undeclared value
    // class on their own owners.
    val candidateClassifier: ForwardBridgeTypeClassifier = classifierFor(
      valueClassCandidates.mapNotNullTo(mutableSetOf()) { it.qualifiedName?.asString() },
    )
    val (valueClasses: List<KSClassDeclaration>, refusedValueClasses: List<KSClassDeclaration>) =
      valueClassCandidates.partition { cls ->
        candidateClassifier.valueClassUnderlying(cls) != ForwardValueClassUnderlying.REFUSED
      }
    ForwardDiagnosticSink.emit(
      refusedValueClasses.map { cls ->
        val name: String = cls.qualifiedName?.asString() ?: cls.simpleName.asString()
        val underlying: String = cls.primaryConstructor?.parameters?.singleOrNull()
          ?.type?.resolve()?.declaration?.qualifiedName?.asString() ?: "its underlying"
        ForwardDiagnostic(
          kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_TYPE,
          symbol = cls.takeIf { it.containingFile != null },
          declaration = name,
          reason = "value class `$name` wraps `$underlying`, which no value-class wire carries " +
              "(a value class crosses as a String, a primitive, a Char, an enum, an exported " +
              "class or sealed type, an `Instant`, a `Duration`, a `Uuid`, a `ByteArray`, a " +
              "collection, a plain interface or another value class), so no C# record struct " +
              "is declared for it",
          hint = "change the underlying to one of those, or make the value class internal",
          owner = null,
        )
      },
      logger,
    )
    val exportedValueClasses: Set<String> = buildSet {
      valueClasses.forEach { cls -> cls.qualifiedName?.asString()?.let(::add) }
    }
    val forwardClassifier = classifierFor(exportedValueClasses)
    // ADR-240: the `MutableStateFlow` write seam classifies a minted element through this one.
    ForwardWriteClassifier.current = forwardClassifier
    val forwardPlanner = ForwardCallablePlanner(forwardClassifier, context.symbols, expects)
    val forwardPropertyPlanner = ForwardPropertyPlanner(forwardClassifier, context.symbols, expects)
    // ROADMAP line 29 (ADR-118 amendment): the planner sees every non-generic top-level function,
    // suspend ones included and in declaration order, so a `suspend` overload consumes its ADR-095
    // number from the same counter as its ordinary namesakes (`staticEntry` skips it as SUSPEND)
    // and the suspend route reads that number back. `functions` itself stays non-suspend: it also
    // feeds the synchronous translate loop.
    val topLevelCatalogFunctions: List<KSFunctionDeclaration> =
      allFunctions.filter { it.isPlannedTopLevelFunction() }
    val ordinaryCatalog: ForwardCallablePlanCatalog = forwardPlanner.catalog(
      classes, topLevelCatalogFunctions, extensionFunctions, objects, properties,
      extensionProperties, valueClasses, sealedClasses, enums,
    ).withMethodTypeParameterConstraints(context, logger)

    // ADR-040 sub-decision C.1 (reachability-driven): a Kotlin interface gets a concrete backing
    // class + `foo_*` dispatch exports only when it actually appears in a planned *position*
    // (method result, property type, method parameter, extension receiver, including nullable)
    // among the *ordinary* plans built above.
    // Computed before the interface's own members are planned, so there is no ordering cycle: an
    // interface's own members never mention that same interface as their receiver's result type.
    fun BridgeType.interfaceQualifiedNameOrNull(): String? {
      val unwrapped: BridgeType = if (this is BridgeType.Nullable) type else this
      // ADR-224: a generic interface gets its generic backing wrapper and dispatch exports too.
      return (unwrapped as? BridgeType.Interface)?.qualifiedName
    }

    // ADR-214 / ADR-217: a non-generic interface that is only the bound of a `T` IN position
    // (`fun <T : Snoozer> tuckIn(snoozer: T)`, a suspend member's or a plan parameter's, bare or
    // inside a collection) is spelled `where T : ISnoozer`, and a C#-implemented snoozer crosses
    // through `Wrap<T>`'s `NugetBridge.HandleFor`, which needs that interface's bridge arm (found by
    // the red integration runs: `NotSupportedException` from `HandleFor`). Parameters only: a `T`
    // result reads back through `FromHandle<T>` at the caller's own type and needs no bridge.
    // A generic interface (`Node<T>`) is never bridged (ADR-084), so it is not promoted here.
    val interfaceNames: Set<String> = interfaces
      .filter { iface -> iface.typeParameters.isEmpty() }
      .mapNotNullTo(mutableSetOf()) { iface -> iface.qualifiedName?.asString() }

    fun BridgeType.boundInterfaceQualifiedNames(): Set<String> = when (this) {
      is BridgeType.TypeParameter -> (listOfNotNull(boundQualifiedName) + additionalBounds)
        .map { bound -> bound.substringBefore('<') }
        .filterTo(mutableSetOf()) { bound -> bound in interfaceNames }
      is BridgeType.Nullable -> type.boundInterfaceQualifiedNames()
      is BridgeType.Collection -> listOfNotNull(element, key, value)
        .flatMapTo(mutableSetOf()) { component -> component.boundInterfaceQualifiedNames() }
      BridgeType.Unit,
      is BridgeType.Primitive,
      BridgeType.Char,
      BridgeType.String,
      BridgeType.Instant,
      BridgeType.Duration,
      is BridgeType.Throwable,
      BridgeType.Uuid,
      is BridgeType.Enum,
      is BridgeType.ValueClass,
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
        -> emptySet()
    }

    // ADR-176: every interface a type carries inside a collection component (element, map key,
    // map value), recursively through nested collections and `Nullable`. A SET, not the first hit:
    // `Map<Pet, Owner>` needs both backing wrappers, and a key-only `Map<Scent, String>` needs its
    // key walked, or the member binds and throws at the first Kotlin-backed element
    // (`Materialize<IScent>` finds no `Factories` key).
    fun BridgeType.componentInterfaceQualifiedNames(): Set<String> = when (this) {
      is BridgeType.Nullable -> type.componentInterfaceQualifiedNames()
      is BridgeType.Collection -> listOfNotNull(element, key, value)
        .flatMapTo(mutableSetOf()) { component ->
          listOfNotNull(component.interfaceQualifiedNameOrNull()) +
              component.componentInterfaceQualifiedNames()
        }

      // ADR-160: a per-call lambda payload (`(Drummer) -> Unit`) is read C#-side with
      // `FromHandle<IDrummer>`, so an interface reachable only there needs the same backing
      // wrapper, `Factories` key and bridge arm. Parameters only: an interface is not an admitted
      // lambda result.
      is BridgeType.Callback -> parameters.flatMapTo(mutableSetOf()) { parameter ->
        listOfNotNull(parameter.interfaceQualifiedNameOrNull()) +
            parameter.componentInterfaceQualifiedNames()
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
      is BridgeType.Callback,
      is BridgeType.AsyncCallback,
      is BridgeType.FlowSource,
      is BridgeType.ReturnedLambda,
      is BridgeType.SpecializedProtocol,
      is BridgeType.RawKSType,
      is BridgeType.Unsupported,
      is BridgeType.RawCollection,
      is BridgeType.TypeParameter,
        -> emptySet()
    }

    // ADR-040 top-level position plus ADR-176 components, the whole planned-type walk.
    fun BridgeType.interfaceQualifiedNames(): Set<String> =
      setOfNotNull(interfaceQualifiedNameOrNull()) + componentInterfaceQualifiedNames()

    // ADR-135's open question, settled by reading the planner: an ADR-132 extension receiver is
    // NOT in `publicSignature.parameters` (`ForwardCallablePlanner` builds `declared` from the
    // value parameters alone and carries the receiver as a separate RECEIVER-role ABI slot), so a
    // receiver-only interface needs this walk over the native calls or it stays unbridged.
    fun List<ForwardNativeCall>.receiverInterfaceQualifiedNames(): List<String> = flatMap { call ->
      call.parameters
        .filter { parameter -> parameter.role == ForwardAbiRole.RECEIVER }
        .mapNotNull { parameter -> parameter.transfer.type.interfaceQualifiedNameOrNull() }
    }

    // ADR-135: the walk covers parameter positions too, which is what ADR-084's Detection rule
    // always claimed ("reachable at a return or parameter position") but the return-only walk
    // never did. Without it, a C# class implementing a parameter-only interface reaches
    // `NugetBridge.HandleFor`'s NotSupportedException arm at runtime instead of a bridge.
    // ADR-173: the one erased-position predicate. A type whose own type arguments reach C# through
    // `csTypeArgument` (a lambda `KotlinFunc<...>`, or an exported generic class `Box<...>`)
    // contributes each argument the classifier calls an interface -- the SAME classification
    // `csTypeArgument` spells `IFoo` with, so an interface is spelled at an erased position exactly
    // when this walk makes it reachable.
    // ADR-208: a generic class carrier is walked through, since its instantiation binds nested
    // (`Box<Box<Squeaker>>`) and over a flow argument (`Box<Flow<Squeaker>>`, part E), whose
    // element is read through the same backing wrapper. [lambdas] is off at the positions only a
    // generic class reaches ([genericInstancePositionTypes]).
    fun erasedInterfaceArguments(type: KSType?, lambdas: Boolean = true): List<String> {
      val expanded: KSType = type?.expandAliases() ?: return emptyList()
      val declaration: KSDeclaration = expanded.declaration
      val qualifiedName: String? = declaration.qualifiedName?.asString()
      val isLambda: Boolean = lambdas && qualifiedName in LAMBDA_TYPES
      val isGenericClass: Boolean = declaration is KSClassDeclaration &&
          declaration.typeParameters.isNotEmpty() && qualifiedName in exportedObjectHandles
      if (!isLambda && !isGenericClass) return emptyList()
      return expanded.arguments.flatMap { argument ->
        val resolved: KSType? = argument.type?.resolve()
        val direct: String? = forwardClassifier.legacyFlowElementInterface(resolved)?.qualifiedName
        if (!isGenericClass) return@flatMap listOfNotNull(direct)
        val flowElement: KSType? = legacyFlowElement(resolved)
        listOfNotNull(
          direct,
          forwardClassifier.legacyFlowElementInterface(flowElement)?.qualifiedName,
        ) + erasedInterfaceArguments(resolved, lambdas = false)
      }
    }

    // A superset of the erased positions `csTypeArgument` spells: a top-level function's return
    // (the lambda- and generic-return routes), a top-level property (over-inclusion), and a public
    // property of a class, object or sealed subclass (the lambda-typed property routes). A member
    // function's lambda return is skipped named upstream, so walking it would only mint an unused
    // wrapper.
    fun erasedPositionTypes(): Sequence<KSType?> = sequence {
      allFunctions.forEach { function -> yield(function.returnType?.resolve()) }
      properties.forEach { property -> yield(property.type.resolve()) }
      val owners: List<KSClassDeclaration> = classes + objects +
          sealedClasses.flatMap { sealed -> sealed.getSealedSubclasses().toList() }
      owners.forEach { owner ->
        owner.getDeclaredProperties()
          .filter { property -> property.getVisibility() == Visibility.PUBLIC }
          .forEach { property -> yield(property.type.resolve()) }
      }
    }

    // ADR-208: a generic class instantiation binds at every member position, so an interface it
    // carries (`fun seen(): Box<Sighting>`, `fun put(box: Box<Nest>)`) is spelled `ISighting` and
    // read through `FromHandle<ISighting>` from positions [erasedPositionTypes] never walked: a
    // function's parameters, and a member function's (and constructor's) whole signature. Walked
    // for the generic-class carrier only, so a lambda there mints no wrapper it did not before.
    fun genericInstancePositionTypes(): Sequence<KSType?> = sequence {
      fun signatureOf(function: KSFunctionDeclaration): List<KSType?> =
        listOf(function.returnType?.resolve()) +
            function.parameters.map { parameter -> parameter.type.resolve() }

      (allFunctions + extensionFunctions).forEach { function -> yieldAll(signatureOf(function)) }
      val owners: List<KSClassDeclaration> = classes + objects + sealedClasses +
          sealedClasses.flatMap { sealed -> sealed.getSealedSubclasses().toList() }
      (owners + owners.flatMap { owner -> owner.nestedClassDeclarations().toList() })
        .forEach { owner ->
          owner.getDeclaredFunctions()
            .filter { function -> function.getVisibility() == Visibility.PUBLIC }
            .forEach { function -> yieldAll(signatureOf(function)) }
        }
    }

    // ADR-176 (research Finding 7, verified by spike): the legacy suspend and Flow routes never
    // become plans, yet `ForwardLegacyRouteCollections` admits a collection result, input or
    // element through the same `isBridgeableComponent` gate, so `suspend fun pets(): List<Pet>` and
    // `fun stream(): Flow<List<Pet>>` bind `Task<IReadOnlyList<IPet>>` / `KotlinFlow<...>`. The
    // interface inside that collection needs its backing wrapper and `Factories` key exactly as a
    // planned position gives it. Issue #487: the BARE interface too (`Flow<Sighting>`,
    // `StateFlow<Nest>`, `suspend fun one(): Beak`). No route owns it: C# spells `ISighting` and
    // reads it through `new Interop.Sighting(h, out _)`, so unless this walk makes it reachable no
    // backing class is declared and the consumer fails `CS0234`. Over-inclusive by design (a
    // member the legacy route later skips for an unrelated reason, or an interface at a suspend
    // parameter the route refuses, only mints an unused wrapper, the trade `erasedPositionTypes`
    // already accepts).
    fun legacyCarriedInterfaceNames(type: KSType?): Set<String> {
      val expanded: KSType = type?.expandAliases() ?: return emptySet()
      val carried: KSType = legacyFlowElement(expanded) ?: expanded
      val classified: BridgeType = forwardClassifier.classify(carried)
      return classified.interfaceQualifiedNames() + classified.boundInterfaceQualifiedNames()
    }

    fun legacyPositionTypes(): Sequence<KSType?> = sequence {
      fun positionsOf(function: KSFunctionDeclaration): List<KSType?> {
        val isSuspend: Boolean = Modifier.SUSPEND in function.modifiers
        val result: KSType? = function.returnType?.resolve()
        return buildList {
          if (isSuspend || legacyFlowElement(result) != null) add(result)
          if (isSuspend) function.parameters.forEach { parameter -> add(parameter.type.resolve()) }
        }
      }

      fun flowTypesOf(declared: Sequence<KSPropertyDeclaration>): List<KSType> = declared
        .filter { property -> property.getVisibility() == Visibility.PUBLIC }
        .map { property -> property.type.resolve() }
        .filter { type -> legacyFlowElement(type) != null }
        .toList()

      (allFunctions + extensionFunctions).forEach { function -> yieldAll(positionsOf(function)) }
      yieldAll(flowTypesOf(properties.asSequence()))
      val owners: List<KSClassDeclaration> = classes + objects + sealedClasses +
          sealedClasses.flatMap { sealed -> sealed.getSealedSubclasses().toList() }
      owners.forEach { owner ->
        owner.getDeclaredFunctions()
          .filter { function -> function.getVisibility() == Visibility.PUBLIC }
          .forEach { function -> yieldAll(positionsOf(function)) }
        yieldAll(flowTypesOf(owner.getDeclaredProperties()))
      }
    }

    val reachableInterfaceNames: Set<String> = buildSet {
      ordinaryCatalog.plans.forEach { plan ->
        addAll(plan.publicSignature.result.interfaceQualifiedNames())
        plan.publicSignature.parameters.forEach { parameter ->
          addAll(parameter.type.interfaceQualifiedNames())
          addAll(parameter.type.boundInterfaceQualifiedNames())
        }
        plan.nativeExports.receiverInterfaceQualifiedNames().forEach(::add)
      }
      legacyPositionTypes().forEach { type -> addAll(legacyCarriedInterfaceNames(type)) }
      ordinaryCatalog.propertyPlans.forEach { plan ->
        addAll(plan.type.interfaceQualifiedNames())
        // Same receiver reasoning for an extension property over an interface receiver.
        plan.calls().receiverInterfaceQualifiedNames().forEach(::add)
      }
      // ADR-173: an ERASED type-argument position reaches an interface too. A lambda return
      // (`(Squeaker) -> Squeaker`, plan-owned since the ADR-160 amendment but erased: its arguments
      // are not a planned position) or a generic-class carrier (`Box<Squeaker>`, ADR-208)
      // never names the interface as a plan position, yet C# spells the interface there and the
      // consumer hands its own implementation through `Wrap<T>` and reads it back through
      // `Materialize<T>`. So the interface needs its backing wrapper, its `Factories` entry and
      // its `NugetBridge` arm exactly as a planned position would give it.
      erasedPositionTypes().forEach { type -> erasedInterfaceArguments(type).forEach(::add) }
      genericInstancePositionTypes().forEach { type ->
        erasedInterfaceArguments(type, lambdas = false).forEach(::add)
      }
      // ADR-237: a module carrying `Any` anywhere can be handed a C# implementation of any of its
      // interfaces through it, so each one needs its bridge and `NugetBridge` arm.
      val plansCarryAny: Boolean = ordinaryCatalog.plans.any { plan ->
        plan.publicSignature.result.mentionsAny() ||
          plan.publicSignature.parameters.any { it.type.mentionsAny() }
      }
      val propertiesCarryAny: Boolean =
        ordinaryCatalog.propertyPlans.any { plan -> plan.type.mentionsAny() }
      val legacyCarryAny: Boolean =
        legacyPositionTypes().any { type -> type?.mentionsAnyType() == true }
      val carriesAny: Boolean = plansCarryAny || propertiesCarryAny || legacyCarryAny
      if (carriesAny) {
        interfaces.filter { iface -> iface.typeParameters.isEmpty() && !iface.isSealedInterface() }
          .mapNotNull { iface -> iface.qualifiedName?.asString() }
          .forEach(::add)
      }
      // ADR-237: an interface declaring a member whose own `R` is erased, implemented by an
      // exported class: that class forwards the erased member through the interface's dispatch
      // export.
      classes.forEach { cls ->
        cls.getAllSuperTypes()
          .mapNotNull { type -> type.declaration as? KSClassDeclaration }
          .filter { iface -> iface.getDeclaredFunctions().any { it.isErasedInterfaceMember() } }
          .mapNotNull { iface -> iface.qualifiedName?.asString() }
          .forEach(::add)
      }
    }
    // ADR-174 amendment: an async member inherited through a reachable `IDerived` is declared on
    // its super's `IBase`, as the sync route places it, so that super must carry it, i.e. be
    // reachable. Only a super with an admitted async member is promoted (a sync-only hierarchy
    // keeps its output), and only one `carries` would accept (non-generic, non-sealed): promoting
    // anything else would mint a backing wrapper, factory entry and bridge arm for nothing. The
    // class-route selectors are called directly because `carries` is empty until `reset` below.
    fun KSClassDeclaration.carriesInheritedAsync(): Boolean =
      typeParameters.isEmpty() && !isSealedInterface() && (
        forwardSuspendRouteMethods(forwardClassifier, superClass = null).isNotEmpty() ||
          forwardClassFlowMethods(forwardClassifier, superClass = null).isNotEmpty() ||
          forwardClassFlowProperties(forwardClassifier, superClass = null).isNotEmpty())

    fun KSClassDeclaration.promotedAsyncSuperNames(): List<String> =
      ForwardInterfaceHierarchy(this, forwardClassifier.exportedObjectHandles).keptSupers
        .mapNotNull { type -> type.declaration as? KSClassDeclaration }
        .filter { base -> base.carriesInheritedAsync() }
        .mapNotNull { base -> base.qualifiedName?.asString() }

    // ADR-176: reaching `Groomer` plans its members, so `fun brushes(): List<Brush>` (or a
    // suspend / Flow member) binds `IReadOnlyList<IBrush>`; if `Brush` is reachable nowhere else it
    // would have no backing wrapper and no `Factories` key and throw at the first Kotlin-backed
    // element. Issue #487: a bare member (`fun brush(): Brush`, `fun combs(): Flow<Comb>`) is
    // spelled `IBrush` and read through `new Interop.Brush(h, out _)` the same way, so it is walked
    // too, not just collection components. Own AND inherited members (over-inclusive by design: an
    // inherited member may be declared on a super's `IBase` instead, and an unused wrapper is the
    // cheap failure).
    fun KSClassDeclaration.memberInterfaceNames(): Set<String> {
      val memberTypes: List<KSType?> = buildList {
        getAllFunctions()
          .filter { function -> function.getVisibility() == Visibility.PUBLIC }
          .forEach { function ->
            add(function.returnType?.resolve())
            function.parameters.forEach { parameter -> add(parameter.type.resolve()) }
          }
        getAllProperties()
          .filter { property -> property.getVisibility() == Visibility.PUBLIC }
          .forEach { property -> add(property.type.resolve()) }
      }
      return memberTypes.flatMapTo(mutableSetOf()) { type -> legacyCarriedInterfaceNames(type) }
    }

    // The JOINT fixed point of both closures, over one worklist, so they feed each other: a super
    // promoted for its async members can name a new interface in a member, and an
    // interface found through a member can have async-carrying supers of its own.
    // Whatever either rule adds is itself walked by both rules, until neither grows the set.
    val interfacesByName: Map<String, KSClassDeclaration> =
      interfaces.associateBy { iface -> iface.qualifiedName?.asString().orEmpty() }
    val closedInterfaceNames: Set<String> = buildSet {
      addAll(reachableInterfaceNames)
      val pending: ArrayDeque<String> = ArrayDeque(reachableInterfaceNames)
      while (pending.isNotEmpty()) {
        val iface: KSClassDeclaration = interfacesByName[pending.removeFirst()] ?: continue
        (iface.promotedAsyncSuperNames() + iface.memberInterfaceNames())
          .filter { name -> add(name) }
          .forEach { name -> pending.addLast(name) }
      }
    }
    val reachableInterfaces: List<KSClassDeclaration> = interfaces
      .filter { iface -> iface.qualifiedName?.asString() in closedInterfaceNames }
    // ADR-222: a generic interface at a parameter or receiver gets an erased bridge factory only.
    val genericBridgeNames: Set<String> = buildSet {
      fun BridgeType.genericBridgeName(): String? =
        (unwrapNullable() as? BridgeType.Interface)
          ?.takeIf { it.bridgeEntry != null }
          ?.qualifiedName
      ordinaryCatalog.plans.forEach { plan ->
        plan.publicSignature.parameters.mapNotNullTo(this) { it.type.genericBridgeName() }
        plan.nativeExports.flatMap { call -> call.parameters }
          .filter { parameter -> parameter.role == ForwardAbiRole.RECEIVER }
          .mapNotNullTo(this) { parameter -> parameter.transfer.type.genericBridgeName() }
      }
    }
    // ADR-224: a reachable generic interface is bridged through the reachable set already.
    val genericBridgeInterfaces: List<KSClassDeclaration> = interfaces
      .filter { iface -> iface.qualifiedName?.asString() in genericBridgeNames }
      .filter { iface -> iface.qualifiedName?.asString() !in closedInterfaceNames }
    // ADR-174: the reachable set is the one that carries interface async members; every selector
    // (Kotlin exports, `I<Name>`, the backing wrapper, a generic implementer's forwards) reads it.
    ForwardAsyncInterfaces.reset(reachableInterfaces, genericBridgeInterfaces, interfaces)

    // ADR-162: the interface planning loops are guarded per interface for the same reason the
    // callable planner's `planOrSkip` is: an interface whose planning throws used to abort the
    // round before any other interface was even looked at. A contained one contributes no
    // entries, which is safe here precisely because the round is going to fail at the gate anyway.
    val interfaceEntries: List<ForwardCallableCatalogEntry> = reachableInterfaces.flatMap { iface ->
      guarded(iface.forwardGuardName(), iface, logger) {
        // Issue #249: a REACHABLE interface's entries are stamped here too, not only on the
        // declaration catalog. This catalog is the one that reports for a reachable interface (the
        // declaration catalog's copy carries the same symbol and is suppressed by the symbol
        // guard below), so leaving it unstamped would silently leave `IFoo` with no `<remarks>` in
        // exactly the shape a consumer meets: an interface something returns.
        forwardPlanner.interfaceEntries(iface).ownedBy(iface.forwardDiagnosticOwner())
      }.orEmpty()
    }
    val interfacePropertyPlans: List<ForwardPropertyPlan> = reachableInterfaces.flatMap { iface ->
      guarded(iface.forwardGuardName(), iface, logger) {
        forwardPropertyPlanner.interfaceProperties(iface)
      }.orEmpty()
    }
    val callableCatalog: ForwardCallablePlanCatalog = ForwardCallablePlanCatalog(
      entries = ordinaryCatalog.entries + interfaceEntries,
      propertyPlans = ordinaryCatalog.propertyPlans + interfacePropertyPlans,
      // ADR-075: `ordinaryCatalog`'s own planner already folded the class/top-level/extension
      // property setter drops in; `forwardPropertyPlanner` here is the second, separate instance
      // (interface dispatch properties only), so its drops need adding explicitly.
      droppedPropertySetters = ordinaryCatalog.droppedPropertySetters +
          forwardPropertyPlanner.droppedPropertySetters,
      // Same two-instance merge as the setter drops above, for the whole-property channel.
      droppedProperties = ordinaryCatalog.droppedProperties +
          forwardPropertyPlanner.droppedProperties,
      // The interface-dispatch instance has no extension properties of its own, so this merge is
      // only ever the ordinary planner's list today; it is written as a merge anyway so a future
      // second producer does not silently lose its drops.
      droppedExtensionReceivers = ordinaryCatalog.droppedExtensionReceivers +
          forwardPropertyPlanner.droppedExtensionReceivers,
      genericBridgeInterfaces = genericBridgeInterfaces,
      staticFlowProperties = ordinaryCatalog.staticFlowProperties,
    )

    // ADR-113: a SECOND catalog, planned over every exported interface rather than the reachable
    // subset above, used only to shape the generated `IFoo` declarations. ADR-040 keeps `IFoo`
    // unconditional, so projecting it from `callableCatalog` would empty every interface that is
    // only implemented and never returned. Fresh planner instances: their drop channels are
    // deliberately NOT merged below, or every reachable interface's skip would be reported twice
    // (a reachable interface is planned by both).
    val declarationPlanner = ForwardCallablePlanner(forwardClassifier, context.symbols, expects)
    val declarationPropertyPlanner =
      ForwardPropertyPlanner(forwardClassifier, context.symbols, expects)

    // ADR-075 amendment (2026-09-13): the UNEXPORTED supertypes of exported classes, planned onto
    // the same declaration catalog. ADR-101 drops `: INesting` from the base list, but the members
    // it declares and the class never implements still have to be spelled on the C# class itself,
    // or the class's own generated subclass renders `public override` against nothing (CS0115
    // inside the generated file). Planning them here means `inheritedAbstractProperty` reads base
    // and override off ONE plan, so the type spelling and the setter's presence cannot drift
    // (CS1715 / CS0534 / CS0546).
    //
    // ADR-075 amendment (2026-09-19): an unexported abstract BASE CLASS, not only an interface.
    // ADR-101 drops `: Cushion()` the same way and re-homes the base's members onto the exported
    // subclass, so an unimplemented `abstract val` there needs the same plan to be spelled from,
    // and a miss then means the planner genuinely refused the type. `kotlin.Any` yields no
    // properties, and `interfaceProperties` keys on `parentDeclaration`, so a concrete base member
    // planned here is simply never looked up (only an unimplemented ABSTRACT member reaches
    // `inheritedAbstractProperty`).
    //
    // Transitive on purpose (`getAllSuperTypes`): an unexported supertype extending another
    // unexported one declares the grandparent's members on the class too, and a dropped
    // INTERMEDIATE base (`Dinghy : Skiff : Vessel`, only `Skiff` unexported) is reached through a
    // kept hop. The lookup key is built from the member's own `parentDeclaration`.
    //
    // Nothing is *rendered* for these supertypes: `translateInterface` is driven by `interfaces`
    // alone, and this catalog reaches only the C# translation, never `generateCNameWrappers` and
    // never the ADR-055 contract check, so no `DllImport` and no Kotlin export follows.
    val unexportedSupertypes: List<KSClassDeclaration> = allClasses
      .asSequence()
      .flatMap { cls -> cls.getAllSuperTypes() }
      .map { it.declaration }
      .filterIsInstance<KSClassDeclaration>()
      .filter { it.classKind == ClassKind.INTERFACE || it.classKind == ClassKind.CLASS }
      .filter { it.qualifiedName?.asString() !in exportedObjectHandles }
      .distinctBy { it.qualifiedName?.asString() }
      .toList()
    // A THIRD planner instance, for the same reason the declaration planner above is a second one:
    // its drop channel must not be merged, or every declared member of an unexported supertype the
    // class implements concretely would be warned about on every build.
    val supertypePropertyPlanner =
      ForwardPropertyPlanner(forwardClassifier, context.symbols, expects)
    // ADR-064 amendment: an interface's `companion object` has no C# carrier (the generated
    // `IFoo` declares no statics), and the nested-declaration walk skips companions on ADR-013's
    // premise that they fold into the owner, which is untrue here. Each member is named once.
    val interfaceCompanions: List<ForwardCarrierlessCompanion> = interfaces.map { iface ->
      iface.carrierlessCompanionDrops(COMPANION_OWNER_INTERFACE)
    }
    val interfaceDeclarationCatalog = ForwardCallablePlanCatalog(
      // Issue #249: the interface is the C# owner of whatever `IFoo` loses.
      // ADR-162: guarded per interface, same reasoning as the reachable loops above.
      entries = interfaces.flatMap { iface ->
        guarded(iface.forwardGuardName(), iface, logger) {
          declarationPlanner.interfaceEntries(iface).ownedBy(iface.forwardDiagnosticOwner())
        }.orEmpty()
      } + interfaceCompanions.flatMap { companion -> companion.callables },
      propertyPlans = interfaces.flatMap { iface ->
        guarded(iface.forwardGuardName(), iface, logger) {
          declarationPropertyPlanner.interfaceProperties(iface)
        }.orEmpty()
      } + unexportedSupertypes.flatMap { supertype ->
        guarded(supertype.forwardGuardName(), supertype, logger) {
          supertypePropertyPlanner.interfaceProperties(supertype, inherited = false)
        }.orEmpty()
      },
      // `docs/backlog/interface-own-dropped-member-diagnosed-nowhere.md`: this planner's own drop
      // channel was built and thrown away, so an interface property `IFoo` silently lost was
      // named in no channel at all.
      droppedProperties = declarationPropertyPlanner.droppedProperties +
          interfaceCompanions.flatMap { companion -> companion.properties },
      // ROADMAP line 28: the setter half of the same hole. `IFoo` now renders `{ get; set; }` off
      // this catalog, so a refused setter on a merely-implemented interface has to be named here.
      droppedPropertySetters = declarationPropertyPlanner.droppedPropertySetters,
    )

    val refused: Set<Pair<KSNode?, ForwardDiagnosticOwner?>> = warnRefusedLegacyRouteMembers(
      classes, sealedClasses, suspendFunctions, forwardClassifier, logger, reachableInterfaces,
      context.excludePackages, context.strictDependencyTypes,
      staticSuspend = callableCatalog.staticSuspendCandidates(),
      staticFlow = callableCatalog.staticFlowCandidates(),
      planned = callableCatalog.entries
        .filterIsInstance<ForwardCallableCatalogEntry.Planned>()
        .mapNotNull { entry -> entry.node }
        .toSet(),
      dropped = callableCatalog.droppedCallables,
    )
    warnDroppedForwardCallables(
      callableCatalog, logger, context.excludePackages, context.strictDependencyTypes,
      named = refused,
    )
    warnDroppedForwardPropertySetters(callableCatalog, logger)
    warnDroppedForwardProperties(
      callableCatalog, logger, context.excludePackages, context.strictDependencyTypes,
    )
    warnDroppedForwardExtensionReceivers(callableCatalog, logger)
    warnEnumCompanionProperties(enums, logger)
    // ADR-064 amendment (2026-09-13): the structural generic functions, which never reach the
    // planner (see the function's own KDoc).
    warnUnroutedGenericFunctions(genericFunctions, logger)
    // The per-owner drops `SKIPPED_UNEXPORTED_SUPERTYPE` reads, so it names the inherited members
    // that do not bind rather than claiming they all do. Before any class is translated.
    ForwardUnroutedMembers.reset(listOf(callableCatalog, interfaceDeclarationCatalog))
    // ADR-064 amendment (2026-09-13): an interface's own declared members are planned onto
    // `callableCatalog` only when the interface is REACHABLE (ADR-040), so an unrouted member of
    // an interface that is merely implemented would be named nowhere -- and `classEntries`
    // deliberately defers to the declaration rather than warning once per implementing class.
    // `interfaceDeclarationCatalog` plans every interface, so it is the one producer that sees
    // them all.
    //
    // Issue #249 widened this from `UNROUTED_POSITION` to every genuine drop, which is the
    // backlog item `interface-own-dropped-member-diagnosed-nowhere.md`: `Pounceable.rankTargets`
    // (`Map<String?, Int>`, ADR-083) was dropped from `IPounceable` by `translateInterface` with
    // ZERO records in any channel -- no console line, no JSON entry, and so no remark either. The
    // narrowing this replaces was about double reporting, which the symbol filter below handles:
    // a REACHABLE interface is planned into both catalogs under the SAME symbol, so it is named
    // once. An implementing CLASS reports under its own symbol and keeps doing so -- a different
    // owner is a different hole, and ADR-113's re-report is what a consumer of the class reads.
    val warnedCallableSymbols: Set<String> =
      callableCatalog.droppedCallables.map { it.symbol }.toSet()
    warnDroppedForwardCallables(
      ForwardCallablePlanCatalog(
        entries = interfaceDeclarationCatalog.entries.filter { entry ->
          entry is ForwardCallableCatalogEntry.Skipped &&
              entry.reason.droppedFromCSharp &&
              entry.symbol !in warnedCallableSymbols
        },
      ),
      logger,
      context.excludePackages,
      context.strictDependencyTypes,
    )
    // The property half of the same hole, under the same symbol guard.
    val warnedPropertySymbols: Set<String> =
      callableCatalog.droppedProperties.map { it.symbol }.toSet()
    warnDroppedForwardProperties(
      ForwardCallablePlanCatalog(
        entries = emptyList(),
        droppedProperties = interfaceDeclarationCatalog.droppedProperties
          .filter { dropped -> dropped.symbol !in warnedPropertySymbols },
      ),
      logger,
      context.excludePackages,
      context.strictDependencyTypes,
    )
    // ROADMAP line 28: and the setter-only half, under the same symbol guard, so a reachable
    // interface's refused setter is named once and a merely-implemented one is named at all.
    val warnedSetterSymbols: Set<String> =
      callableCatalog.droppedPropertySetters.map { it.symbol }.toSet()
    warnDroppedForwardPropertySetters(
      ForwardCallablePlanCatalog(
        entries = emptyList(),
        droppedPropertySetters = interfaceDeclarationCatalog.droppedPropertySetters
          .filter { dropped -> dropped.symbol !in warnedSetterSymbols },
      ),
      logger,
    )

    val cNameExports: FileSpec = generateCNameWrappers(
      functions, extensionFunctions, extensionProperties,
      classes, enums, sealedClasses, objects, properties,
      valueClasses, suspendFunctions, callableCatalog, deps, reachableInterfaces,
      exportedObjectHandles, forwardClassifier,
      presentOptionalExceptionRows,
      exportedExceptionTypes.map { it.kotlinType },
      candidateDeclarations
        .filter { declaration -> declaration is KSClassDeclaration || declaration is KSTypeAlias }
        .filter { declaration -> declaration.packageName.asString().isEmpty() }
        .map { declaration -> declaration.simpleName.asString() }
        .toSet(),
      interfaces.filter { it.isSealedInterfaceOverDeclaredArms(exportedObjectHandles) },
    )
    val bindings: CsharpBindings = generateCSharpBindings(
      functions, extensionFunctions, extensionProperties,
      allClasses, enums, interfaces, sealedClasses, objects, properties,
      constProperties, valueClasses, suspendFunctions, callableCatalog, deps, reachableInterfaces,
      expects, forwardClassifier, interfaceDeclarationCatalog,
    )

    // ADR-064: an ERROR_* diagnostic (e.g. ERROR_CSHARP_SIGNATURE_COLLISION, ADR-034) already
    // failed this KSP round via logger.error above. Stop here rather than also running the ABI
    // contract checks and writing cNameExports.kt for a construct that must never compile.
    if (logger.hasFatalDiagnostic) return emptyList()

    // ADR-078: the ordinary universe comes off the CIR nodes, the specialized legacy protocols off
    // the same rendered text that was just written to Interop.cs, so both halves of every route are
    // compared rather than only the planned ones.
    val ordinaryContracts: List<ForwardAbiSignature> = ForwardAbiContract.csharp(bindings.cir)
    // ADR-117: which Kotlin declaration composed each export, so a duplicate entry point names its
    // owners rather than only the mangled C symbol.
    val exportOwners: ForwardExportOwners =
      ForwardExportOwners.build(cNameExports, callableCatalog)
    val legacyContracts: ForwardAbiLegacyContracts = ForwardAbiContract.csharpLegacy(
      bindings.rendered,
      ordinaryContracts.map { signature -> signature.exportName }.toSet(),
      exportOwners,
    )
    // A collision is an authoring mistake, not a generator bug: report every owner and stop before
    // the remaining generator-bug `require`s (which would throw on the same duplicates) and before
    // `CNameExports.kt` is written.
    if (legacyContracts.collisions.isNotEmpty()) {
      reportEntryPointCollisions(legacyContracts.collisions)
      return emptyList()
    }
    val csharpContracts: List<ForwardAbiSignature> = ordinaryContracts + legacyContracts.signatures
    val collisions: List<ForwardAbiCollision> = ForwardAbiContract.assertMatches(
      csharp = csharpContracts,
      kotlin = ForwardAbiContract.kotlin(cNameExports, csharpContracts.map { it.exportName }.toSet()),
      owners = exportOwners,
    )
    if (collisions.isNotEmpty()) {
      reportEntryPointCollisions(collisions)
      return emptyList()
    }
    ForwardAbiContract.assertMatchesPlan(
      catalog = callableCatalog,
      csharp = csharpContracts,
      kotlin = ForwardAbiContract.kotlin(
        cNameExports,
        (
            callableCatalog.plans.flatMap { plan -> plan.nativeExports.map { call -> call.exportName } } +
                callableCatalog.propertyPlans.flatMap { plan -> plan.calls().map { call -> call.exportName } }
            ).toSet(),
      ),
    )
    codeGenerator.createNewFile(deps, "", "ForwardAbi", "json").writer().use { writer ->
      val abi = csharpContracts.canonicalText().lines().filter { it.isNotBlank() }
      writer.write("{\n  \"schemaVersion\": 1,\n  \"abi\": [" +
        abi.joinToString(",") { "\"$it\"" } + "]\n}\n")
    }
    cNameExports.writeTo(codeGenerator, deps)
    // ADR-133: the owner-scope collisions, after both files are written. The colliding nested type
    // was skipped, so the output compiles; the ERROR still fails the consumer build by name.
    if (nestedCollisionDiagnostics.isNotEmpty()) {
      ForwardDiagnosticSink.emit(nestedCollisionDiagnostics, logger)
    }
    writeForwardDiagnostics(deps)

    logger.info(
      "Generated bindings for ${functions.size} functions" +
          ", ${genericFunctions.size} generic functions" +
          ", ${extensionFunctions.size} extension functions" +
          ", ${extensionProperties.size} extension properties" +
          ", ${classes.size} classes" +
          ", ${enums.size} enums" +
          ", ${interfaces.size} interfaces" +
          ", ${sealedClasses.size} sealed classes" +
          ", ${objects.size} objects" +
          ", ${properties.size} properties" +
          ", ${constProperties.size} const properties" +
          ", and ${valueClasses.size} value classes"
    )

    return emptyList()
  }

  /**
   * ADR-100: the delivery channel for forward diagnostics. `KSPLogger.warn` output never reaches
   * the console (KSP runs the processor on a Worker API thread and its stdout is dropped), and a
   * normal `packNuget` does not even run the KSP task (`FROM-CACHE`, then `UP-TO-DATE`), so a
   * transport that only speaks during the task action is silent on most builds. A *declared KSP
   * output file* survives both: it is restored on a cache hit and present on an up-to-date run, and
   * `NugetReportDiagnosticsTask` re-emits it through Gradle's own `Task.logger`.
   *
   * `json` lands in the KSP resources dir (`CodeGeneratorImpl.extensionToDirectory` routes every
   * extension but `class`/`java`/`kt` there), beside `Interop.cs`, which is exactly where the
   * plugin already looks. Written unconditionally, empty array included, so "no file" unambiguously
   * means "KSP never ran for this target" rather than "no skips".
   */
  private fun writeForwardDiagnostics(deps: Dependencies) {
    val json: String = renderForwardDiagnosticsJson(ForwardDiagnosticSink.recorded())
    codeGenerator
      .createNewFile(
        dependencies = deps,
        packageName = "",
        fileName = "NugetDiagnostics",
        extensionName = "json",
      )
      .writer()
      .use { writer -> writer.write(json) }
  }

  private fun generateCSharpBindings(
    functions: List<KSFunctionDeclaration>,
    extensionFunctions: List<KSFunctionDeclaration>,
    extensionProperties: List<KSPropertyDeclaration>,
    classes: List<KSClassDeclaration>,
    enums: List<KSClassDeclaration>,
    interfaces: List<KSClassDeclaration>,
    sealedClasses: List<KSClassDeclaration>,
    objects: List<KSClassDeclaration>,
    properties: List<KSPropertyDeclaration>,
    constProperties: List<KSPropertyDeclaration>,
    valueClasses: List<KSClassDeclaration>,
    suspendFunctions: List<KSFunctionDeclaration>,
    callableCatalog: ForwardCallablePlanCatalog,
    deps: Dependencies,
    reachableInterfaces: List<KSClassDeclaration>,
    expects: ExpectIndex,
    // ADR-114: the same instance the Kotlin half classifies with.
    forwardClassifier: ForwardBridgeTypeClassifier,
    // ADR-113: shapes the `IFoo` declarations only; see the construction site.
    interfaceDeclarationCatalog: ForwardCallablePlanCatalog,
  ): CsharpBindings {
    val translated: CirFile = translate(
      context,
      logger,
      functions,
      classes,
      enums,
      interfaces,
      sealedClasses,
      objects,
      properties,
      constProperties,
      extensionFunctions,
      extensionProperties,
      valueClasses,
      suspendFunctions,
      callableCatalog,
      reachableInterfaces,
      expects,
      forwardClassifier,
      interfaceDeclarationCatalog,
    )

    // ADR-064 amendment (issue #249): every member-level skip, named on the declaration it left a
    // hole in, from the SAME recorded list `NugetDiagnostics.json` is written from -- so the two
    // cannot name different members. A pure post-pass, beside the ADR-150 link resolver below.
    //
    // The ADR-064 husk sweep (2026-09-07, "an absent declaration leaves no husk") runs AFTER it
    // rather than inside `translate`, and spares a holder that carries a remark: a husk with a
    // REASON is no longer indistinguishable from "members still to come", which was that
    // amendment's whole objection. A file with nothing declared and nothing dropped still renders
    // no holder.
    val cirFile: CirFile = translated
      // Before the remark pass reads the recorded diagnostics, so the drop is recorded with them.
      .withoutCollidingResultTries(logger)
      .withSkipRemarks(ForwardDiagnosticSink.recorded()) { pkg ->
        mapPackageToNamespace(pkg, context.rootPackage, context.rootNamespace)
      }
      .withoutEmptyStaticClasses()

    // ADR-150 amendment: the one place a KDoc `[link]` can be checked against the types this file
    // really declares, which is what keeps a CS1574 out of a consumer's build. Post-pass, so no
    // planner, projection or renderer signature knows about link resolution at all.
    // Every `EntryPoint` through `asCSymbol`, the twin of `cNameAnnotation` on the Kotlin half:
    // routes that compose a symbol from a `@CSharpName`d backticked name (`tug hard`) render it
    // in a dozen places, and this is the one every one of them passes. The identity otherwise.
    val marked: String = renderer.renderMarked(cirFile.resolveDocLinks())
      .replace(RENDERED_ENTRY_POINT) { match ->
        "EntryPoint = \"${match.groupValues[1].asCSymbol()}\""
      }
      // ADR-245 decisions 7 and 9: an enum or struct's erased rows only with a member naming it.
      .withoutUnboundWinRTValues(
        cirFile.namespaces.flatMap { namespace -> namespace.declarations }
          .filterIsInstance<CirMarshalHelper>()
          .flatMap { helper -> helper.winrtValues },
      )
      // ADR-245 decision 12 / ADR-246 rule (a): the identity for a module with no WinRT member.
      .withWinRTMembers(forwardClassifier.winrtSpellings, context.rootNamespace)
    // ADR-246: only a kotlin-winrt module's file carries the markers. The contracts below read what
    // is written: an `else` arm imports the bridge factory every other producer exports.
    val written: String = if (context.winrtSuperset) marked else marked.withoutRegionMarkers()

    val file = codeGenerator.createNewFile(
      dependencies = deps,
      packageName = "",
      fileName = "Interop",
      extensionName = "cs",
    )

    file.writer().use { writer -> writer.write(written) }
    return CsharpBindings(cirFile, written)
  }

  /**
   * ADR-117: each collision becomes one `ERROR_C_ENTRY_POINT_COLLISION`, pointing at the first
   * owner's own Kotlin source and naming every owner in its body.
   */
  private fun reportEntryPointCollisions(collisions: List<ForwardAbiCollision>) {
    ForwardDiagnosticSink.emit(
      collisions.map { collision ->
        ForwardDiagnostic(
          kind = ForwardDiagnosticKind.ERROR_C_ENTRY_POINT_COLLISION,
          symbol = collision.symbol,
          declaration = collision.declaration,
          reason = collision.reason,
          hint = collision.hint,
          // ERROR_*: the round fails before `CNameExports.kt` is written.
          owner = null,
        )
      },
      logger,
    )
  }

  /**
   * ROADMAP Phase 4: a type declared in the DEFAULT package has the qualified name `Leash`, and
   * every route spells a type by its qualified name (`asStableRef<Leash>()`, `Leash()`,
   * `Mood.entries`). The generated file lives in its own package, so without an import each of
   * those is an `Unresolved reference`. Kotlin can import a root-package declaration by its simple
   * name, so one import per root-package type the finished file mentions covers every route at
   * once, instead of each emitter remembering to (`importIfDefaultPackage` does the same for the
   * top-level callables, whose call sites are bare). Read off the drafted text so a type no
   * export mentions leaves no dead import behind.
   */
  /**
   * One `NON_IDENTIFIER_NAME` record per declaration the shared filters refuse for its name
   * (`hasBridgeableName`): an in-scope top-level declaration ([topLevel]), and a member of an
   * in-scope class, object or sealed hierarchy, whose every route reads the class membership
   * predicates. Enum, value-class and companion members are not walked here: their planner walks
   * do not read those predicates and name the same refusal themselves (`planOrSkipUnguarded`,
   * `ForwardPropertyPlanner.propertyPlan`). Declared members only, so an inherited member is named
   * once, on the type that wrote it.
   */
  private fun nonIdentifierNameDiagnostics(
    topLevel: List<KSDeclaration>,
  ): List<ForwardDiagnostic> {
    fun diagnostic(
      declaration: KSDeclaration,
      owner: ForwardDiagnosticOwner?,
    ): ForwardDiagnostic {
      val name: String = declaration.simpleName.asString()
      val reason: ForwardPlanSkipReason = ForwardPlanSkipReason.NON_IDENTIFIER_NAME
      return ForwardDiagnostic(
        kind = if (declaration is KSPropertyDeclaration) {
          ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_PROPERTY
        } else {
          reason.toDiagnosticKind()
        },
        symbol = declaration,
        declaration = declaration.qualifiedName?.asString() ?: name,
        reason = reason.diagnosticReason(name),
        hint = reason.diagnosticHint(name),
        owner = owner,
        member = name,
      )
    }

    fun KSClassDeclaration.walksMembership(): Boolean =
      classKind != ClassKind.ENUM_CLASS && classKind != ClassKind.INTERFACE &&
        !isCompanionObject && Modifier.VALUE !in modifiers && Modifier.INLINE !in modifiers

    fun members(owner: KSClassDeclaration): List<ForwardDiagnostic> = buildList {
      if (!owner.walksMembership()) return@buildList
      owner.declarations
        .filter { member -> member is KSFunctionDeclaration || member is KSPropertyDeclaration }
        .filter { member -> member.getVisibility() == Visibility.PUBLIC }
        .filterNot { member -> member.hasBridgeableName() }
        .forEach { member -> add(diagnostic(member, owner.forwardDiagnosticOwner())) }
      owner.declarations.filterIsInstance<KSClassDeclaration>()
        .filter { nested -> nested.getVisibility() == Visibility.PUBLIC }
        .forEach { nested -> addAll(members(nested)) }
    }

    return buildList {
      topLevel.filterNot { declaration -> declaration.hasBridgeableName() }
        .forEach { declaration ->
          val owner: ForwardDiagnosticOwner? = when (declaration) {
            is KSFunctionDeclaration ->
              declaration.forwardFileClassOwner().takeIf { declaration.extensionReceiver == null }

            is KSPropertyDeclaration ->
              declaration.forwardFileClassOwner().takeIf { declaration.extensionReceiver == null }

            else -> null
          }
          add(diagnostic(declaration, owner))
        }
      topLevel.filter { declaration -> declaration.hasBridgeableName() }
        .filterIsInstance<KSClassDeclaration>()
        .forEach { owner -> addAll(members(owner)) }
    }
  }

  private fun importReferencedRootPackageTypes(
    builder: FileSpec.Builder,
    rootPackageTypes: Set<String>,
  ) {
    if (rootPackageTypes.isEmpty()) return
    val draft: List<String> = builder.build().toString().lines()
      .filterNot { line -> line.startsWith("import ") }
    rootPackageTypes.sorted().forEach { name ->
      val reference = Regex("(?<![\\w.`])${Regex.escape(name)}(?![\\w`])")
      if (draft.any { line -> reference.containsMatchIn(line) }) builder.addImport("", name)
    }
  }

  private fun generateCNameWrappers(
    functions: List<KSFunctionDeclaration>,
    extensionFunctions: List<KSFunctionDeclaration>,
    extensionProperties: List<KSPropertyDeclaration>,
    classes: List<KSClassDeclaration>,
    enums: List<KSClassDeclaration>,
    sealedClasses: List<KSClassDeclaration>,
    objects: List<KSClassDeclaration>,
    properties: List<KSPropertyDeclaration>,
    valueClasses: List<KSClassDeclaration>,
    suspendFunctions: List<KSFunctionDeclaration>,
    callableCatalog: ForwardCallablePlanCatalog,
    deps: Dependencies,
    reachableInterfaces: List<KSClassDeclaration>,
    // ADR-101 amendment: `exportedObjectHandles`, threaded so `addClassExports` can ask the gated
    // `forwardSuperClass(exportedTypes)` predicate — the same set, bucket for bucket, the two
    // planners ask, so the Kotlin half cannot drift from the C# half about a dropped base class.
    exportedTypes: Set<String>,
    // ADR-114: the legacy Flow/suspend export builders classify their own generic parameters.
    forwardClassifier: ForwardBridgeTypeClassifier,
    // ADR-177: the optional mapping rows (kotlinx-io) whose class KSP resolved on the classpath.
    presentOptionalExceptionRows: List<KotlinExceptionRow>,
    // ADR-241: this module's exported `Throwable` classes, FQNs deepest first.
    exportedExceptions: List<String>,
    // ROADMAP Phase 4: the simple names of the DEFAULT-package class-like declarations (and
    // typealiases) in this module, which the generated file can only reference through an import.
    rootPackageTypes: Set<String>,
    // ADR-204: the sealed interfaces reconstructed over their declared arms.
    discriminatedInterfaces: List<KSClassDeclaration>,
  ): FileSpec {
    val builder: FileSpec.Builder = FileSpec
      .builder("io.github.xxfast.kotlin.native.nuget.generated", "CNameExports")
      .addImport("kotlinx.cinterop", "asStableRef")
      .addImport("kotlinx.cinterop", "COpaquePointerVar")
      .addImport("kotlinx.cinterop", "reinterpret")
      .addImport("kotlinx.cinterop", "pointed")
      .addImport("kotlinx.cinterop", "value")
      .addImport("kotlinx.cinterop", "StableRef")

    // ADR-127: the fixed `nuget_*` block lives in the `nuget-runtime` klib. The generated file
    // calls into it by name, so the imports are added here, unconditionally, for every module.
    // Unconditional is the point: the `needs*` gating these used to sit behind is the defect
    // class (ADR-068, ADR-071, ADR-075, ADR-124) that moving the block removes by construction.
    NUGET_RUNTIME_MEMBERS.forEach { member -> builder.addImport(NUGET_RUNTIME_PACKAGE, member) }

    // ADR-127's skew guard: one line naming the runtime's ABI major. A runtime with a different
    // major renames the object, and the consumer's compile fails with an unresolved reference
    // naming it, which is earlier and cheaper than any startup check.
    builder.addProperty(
      PropertySpec
        .builder(
          "nugetRuntimeAbi",
          ClassName(NUGET_RUNTIME_PACKAGE, "NugetRuntimeAbi2"),
          KModifier.PRIVATE,
        )
        .addAnnotation(
          AnnotationSpec.builder(ClassName("kotlin", "Suppress"))
            .addMember("%S", "unused")
            .build()
        )
        .initializer("%T", ClassName(NUGET_RUNTIME_PACKAGE, "NugetRuntimeAbi2"))
        .build()
    )
    builder.addProperty(moduleClassifierInstall())

    // ADR-245 decision 7: a module that sees `kotlin-winrt` keys its WinRT failures by `HRESULT`.
    builder.addFunction(
      nugetMappedTypeFunction(exportedExceptions, winrtHResult = context.winrtNames != null),
    )
    builder.addFunction(nugetRowTypeFunction(presentOptionalExceptionRows))

    // ADR-162: the Kotlin half's containment seam. One guard per declaration per adder call, which
    // is exactly the granularity the `exports/*` builders iterate at: an emitter invariant that a
    // legal shape reaches is reported against that declaration's own source location and the loop
    // keeps going, so every offending declaration of the round is named in ONE build. The round
    // still stops at the fatal-diagnostic gate before this FileSpec is written, so a half-built
    // export set never ships. `declarationStep` runs inside the guard, never ahead of it.
    fun <T> guardDeclaration(declaration: KSDeclaration, block: () -> T): T? =
      guarded(declaration.forwardGuardName(), declaration, logger) {
        declarationStep(declaration)
        block()
      }

    functions.forEach { func ->
      guardDeclaration(func) {
        // ADR-095: node identity, not a name-derived symbol — top-level overloads number per
        // (package, name), so the n-th namesake's plan is keyed `..._$n`.
        val planned: ForwardCallablePlan? = callableCatalog.planFor(func)
        // ADR-064: the import goes behind the gate, never ahead of it. A skipped function used to
        // leave a line importing a symbol the generated file never mentions.
        if (planned != null) {
          // ADR-163: no simple-name import. The plan emitter spells a top-level call fully
          // qualified, because two same-named functions in two packages now both export and an
          // import pair would make the generated call ambiguous.
          //
          // The DEFAULT package is the exception: there is no qualifier to spell, and the generated
          // file lives in its own package, so the bare call is an `Unresolved reference` without an
          // import. A root-package declaration cannot collide with a namesake from another package
          // under this scheme anyway (the other one is spelled qualified), so the one import is
          // safe.
          if (func.packageName.asString().isEmpty()) {
            builder.addImport("", func.simpleName.asString())
          }
          builder.addForwardKotlinPlanExport(planned)
        }
        // ADR-208: no else. The generic-return legacy adapter is gone; an unplanned top-level
        // function exports nothing and its skip is already named.
      }
    }

    classes.forEach { cls ->
      guardDeclaration(cls) {
        builder.addClassExports(
          cls, callableCatalog, forwardClassifier, exportedTypes, context.symbols,
        )
      }
    }
    classes.forEach { cls ->
      guardDeclaration(cls) { builder.addCompanionExports(cls, callableCatalog) }
    }
    enums.forEach { enum ->
      guardDeclaration(enum) { builder.addEnumExports(enum, callableCatalog) }
    }
    sealedClasses.forEach { sealed ->
      guardDeclaration(sealed) {
        builder.addSealedClassExports(
          sealed, callableCatalog, context.exportMarkers, context.symbols, forwardClassifier,
        )
      }
    }
    objects.forEach { obj ->
      guardDeclaration(obj) { builder.addObjectExports(obj, callableCatalog) }
    }
    valueClasses.forEach { cls ->
      guardDeclaration(cls) {
        builder.addValueClassExports(cls, callableCatalog, forwardClassifier)
      }
    }
    reachableInterfaces.forEach { iface ->
      guardDeclaration(iface) {
        builder.addInterfaceExports(iface, callableCatalog, context.symbols, forwardClassifier)
      }
    }
    // ADR-204: a sealed interface over its declared arms exports only its discriminator. It never
    // joins `reachableInterfaces` (it never classifies as `BridgeType.Interface`), so it has no
    // backing wrapper, bridge plan or interface exports.
    discriminatedInterfaces.forEach { iface ->
      guardDeclaration(iface) {
        builder.addSealedDiscriminatorExport(
          iface, iface.nativePrefix(context.symbols), forwardClassifier.sealedArms(iface),
        )
      }
    }
    // ADR-084 stage 1: the per-interface bridge factory, projected from the same slot plan the C#
    // `{Iface}BridgeState` is projected from (see `ForwardInterfaceBridgePlanner`).
    // The one guarded planner walk per interface: its outcome feeds both the factory below and the
    // named skip after it, so a refusal is never re-derived (and never re-guarded).
    val bridgeOutcomes: List<Pair<KSClassDeclaration, ForwardBridgePlanOutcome>> =
      (reachableInterfaces + callableCatalog.genericBridgeInterfaces).mapNotNull { iface ->
        guardDeclaration(iface) {
          ForwardInterfaceBridgePlanner.planOrRefuse(iface, forwardClassifier, context.symbols)
        }?.let { outcome -> iface to outcome }
      }
    val bridgePlans: List<ForwardBridgeInterfacePlan> = bridgeOutcomes.mapNotNull { (_, outcome) ->
      (outcome as? ForwardBridgePlanOutcome.Planned)?.plan
    }
    bridgePlans.flatMap { plan -> listOfNotNull(plan, plan.shared) }
      .forEach { plan -> builder.addInterfaceBridgeFactoryExport(plan) }
    // ADR-232: the handle-keyed hot-flow exports a C# implementation's hot-flow slot reads through.
    bridgePlans.firstOrNull { plan -> plan.slots.any { slot -> slot.result.hotFlow } }
      ?.let { plan -> builder.addHotFlowHandleExports(context.symbols, plan.declaration) }
    // ADR-084 / ADR-064: a null bridge plan used to be silent, a C# implementation then failing at
    // runtime in `NugetMarshal.HandleOf` with a message naming only its own type. Every reachable
    // unplanned interface is now named once, from the planner's own walk (so the reason cannot
    // drift from the decision), listing every disqualifying member. ADR-201 amendment: when the
    // only refusals are slot results declared narrower than `RuntimeException`, the shipped
    // `SKIPPED_UNSUPPORTED_RETURN` line is kept exactly.
    ForwardDiagnosticSink.emit(
      bridgeOutcomes
        .mapNotNull { (iface, outcome) ->
          val refused: ForwardBridgePlanOutcome.Refused =
            outcome as? ForwardBridgePlanOutcome.Refused ?: return@mapNotNull null
          val qualifiedName: String = iface.qualifiedName?.asString() ?: return@mapNotNull null
          val narrow: Pair<String, String>? =
            ForwardInterfaceBridgePlanner.throwableRefusal(refused)
          if (narrow == null) {
            return@mapNotNull unimplementableInterfaceDiagnostic(
              symbol = iface,
              qualifiedName = qualifiedName,
              csName = iface.nestedInterfaceCsName(),
              refusals = refused.refusals,
            )
          }
          val (member, declared) = narrow
          ForwardDiagnostic(
            kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_RETURN,
            symbol = iface,
            declaration = "$qualifiedName.$member",
            reason = "a C# implementation of it cannot be handed to Kotlin: its result is " +
                "declared `$declared`, which cannot hold the `NugetManagedException` a C# " +
                "exception arrives as",
            hint = "declare the result Throwable, Exception or RuntimeException so a C# class " +
                "can implement the interface; Kotlin-backed implementations are unaffected",
            owner = null,
          )
        },
      logger,
    )
    // ADR-127: `nuget_gc_collect`, `nuget_csharp_token` and the `NugetCSharpBridge` marker moved
    // to the `nuget-runtime` klib, which exports all three unconditionally. The generated bridge
    // objects still implement the marker; it is imported, not declared, now.

    val suspendLambdaTypes: Set<String> = setOf(
      "kotlin.coroutines.SuspendFunction0",
      "kotlin.coroutines.SuspendFunction1",
      "kotlin.coroutines.SuspendFunction2",
      "kotlin.coroutines.SuspendFunction3",
    )

    fun KSType.isSuspendLambdaType(): Boolean =
      expandAliases().declaration.qualifiedName?.asString() in suspendLambdaTypes

    fun KSType.suspendLambdaArity(): Int =
      expandAliases().arguments.size - 1

    val suspendLambdaArities: MutableSet<Int> = mutableSetOf()

    classes.forEach { cls ->
      cls.getAllProperties().forEach { prop ->
        val propType: KSType = prop.type.resolve()
        if (propType.isSuspendLambdaType()) suspendLambdaArities.add(propType.suspendLambdaArity())
      }
    }

    val needsSuspendLambdaSupport: Boolean = suspendLambdaArities.isNotEmpty()

    val classesHaveSuspendFunctions: Boolean = classes.any { cls ->
      cls.getAllFunctions().any { it.modifiers.contains(Modifier.SUSPEND) }
    }

    // ADR-118: an arm's suspend export needs the same coroutine/cinterop imports a class's does,
    // and without it an arm's `GetOrCreateScope()` calls a `nuget_scope_create` that was never
    // exported -- an EntryPointNotFoundException at the first await.
    val armsHaveSuspendMethods: Boolean = sealedClasses.any { sealed ->
      sealed.getSealedSubclasses().any { subclass -> subclass.declaresSuspendMember() }
    }

    // ADR-175: a sealed base projecting its own async members needs them too, even when no arm
    // declares a suspend or flow member of its own.
    val sealedBasesHaveAsyncMembers: Boolean = sealedClasses.any { sealed ->
      sealed.forwardSealedBaseAsyncMethods(forwardClassifier).isNotEmpty() ||
          sealed.forwardSealedBaseFlowProperties(forwardClassifier).isNotEmpty()
    }

    // ADR-174 / ADR-176: a reachable interface's own suspend members are exported on the same
    // coroutine surface (`launchForCSharp`, `CoroutineScope`) a class's are. Without this a module
    // whose ONLY suspend member sits on an interface generated Kotlin that did not compile. Read
    // through the same selector the export builder uses, so the two cannot disagree.
    val interfacesHaveSuspendMethods: Boolean = reachableInterfaces.any { iface ->
      iface.forwardInterfaceSuspendMethods(forwardClassifier).isNotEmpty()
    }

    // ADR-229: the static owners' suspend members ride the top-level route's coroutine surface.
    val staticSuspendMembers: List<ForwardStaticSuspendMember> =
      callableCatalog.staticSuspendRouteMembers(forwardClassifier)
    val hasSuspendFunctions: Boolean = suspendFunctions.isNotEmpty() ||
        staticSuspendMembers.isNotEmpty() ||
        needsSuspendLambdaSupport ||
        classesHaveSuspendFunctions ||
        armsHaveSuspendMethods ||
        sealedBasesHaveAsyncMembers ||
        interfacesHaveSuspendMethods

    val classesHaveFlowPropertiesForImports: Boolean = classes.any { cls ->
      cls.getAllProperties().any { prop ->
        val qualified: String? =
          prop.type.resolve().expandAliases().declaration.qualifiedName?.asString()
        qualified in FLOW_TYPES || qualified in STATE_FLOW_TYPES
      }
    }

    val classesHaveFlowMethodsForImports: Boolean = classes.any { cls ->
      cls.getAllFunctions().any { method ->
        val qualified: String? =
          method.returnType?.resolve()?.expandAliases()?.declaration?.qualifiedName?.asString()
        qualified in FLOW_TYPES || qualified in STATE_FLOW_TYPES
      }
    }

    // ADR-124: an arm's flow surface needs the same coroutines/cinterop imports a class's does.
    val armsHaveFlowMembers: Boolean = sealedClasses.any { sealed ->
      sealed.getSealedSubclasses().any { subclass ->
        subclass.declaresOrInheritsFlowMember(forwardClassifier)
      }
    }

    // ADR-174 / ADR-176: the Flow half of [interfacesHaveSuspendMethods].
    val interfacesHaveFlowMembers: Boolean = reachableInterfaces.any { iface ->
      iface.forwardInterfaceFlowMethods(forwardClassifier).isNotEmpty() ||
          iface.forwardInterfaceFlowProperties(forwardClassifier).isNotEmpty()
    }

    // ADR-230: the static owners' flow members collect on the same runtime surface.
    val staticFlowMembers: List<ForwardStaticFlowMember> =
      callableCatalog.staticFlowRouteMembers(forwardClassifier)
    val needsFlowImports: Boolean = classesHaveFlowPropertiesForImports ||
        classesHaveFlowMethodsForImports || armsHaveFlowMembers || sealedBasesHaveAsyncMembers ||
        interfacesHaveFlowMembers || staticFlowMembers.isNotEmpty()

    // The coroutines opt-in is gated on the SAME condition as the coroutines imports below: every
    // emission that names anything from `kotlinx.coroutines` (suspend functions and suspend
    // lambdas, `Flow`/`StateFlow`, the scope helpers) sits under it. Naming the marker
    // unconditionally forced a library with no suspend/`Flow` surface to depend on
    // `kotlinx-coroutines-core` just to resolve an annotation it never otherwise needed.
    val optIns: List<ClassName> = buildList {
      add(ClassName("kotlin.experimental", "ExperimentalNativeApi"))
      add(ClassName("kotlinx.cinterop", "ExperimentalForeignApi"))
      // ADR-127: every runtime declaration the generated file calls is behind this marker.
      add(ClassName(NUGET_RUNTIME_PACKAGE, "NugetRuntimeApi"))
      // ADR-181: an author function whose signature names a bound reverse type still needs its
      // caller to opt in, even when the function itself opted in. Unconditional, like
      // `NugetRuntimeApi`: `nuget-annotations` is always on the classpath (`commonMainApi`).
      add(ClassName.bestGuess(NUGET_BINDING_MARKER))
      if (hasSuspendFunctions || needsFlowImports) {
        add(ClassName("kotlinx.coroutines", "ExperimentalCoroutinesApi"))
      }
      // ADR-115 amendment: a waived marker puts a marked declaration back into `CNameExports.kt`,
      // and at `RequiresOptIn.Level.ERROR` reading one without opting in does not compile. That is
      // issue #113's original failure, so waiving a marker has to carry the opt-in with it. Every
      // configured marker is named, whether or not a declaration behind it survived the export
      // scope: an unused opt-in is a warning at most, a missing one is a build break.
      context.exportMarkers.forEach { marker -> add(ClassName.bestGuess(marker)) }
    }

    builder.addAnnotation(
      AnnotationSpec.builder(ClassName("kotlin", "OptIn"))
        .addMember(
          optIns.joinToString(", ") { "%T::class" },
          *optIns.toTypedArray(),
        )
        .build()
    )

    val lambdaTypeSet: Set<String> = setOf(
      "kotlin.Function0", "kotlin.Function1", "kotlin.Function2", "kotlin.Function3",
    )

    // ADR-116 amendment (2026-09-11): a sealed arm owns the per-call callback route too, and a
    // sealed class is not in `classes` (ADR-009). Without the arm walk a module whose only
    // callback owner is an arm generates `fn.invoke(...)` with no `invoke`/`CFunction`/
    // `COpaquePointer` import: a compile error in the generated file, invisible in `test-library`
    // only because its suspend and flow surface imports the same three names anyway.
    val armsHaveLambdaParamMethods: Boolean = sealedClasses.any { sealed ->
      sealed.getSealedSubclasses().any { subclass ->
        subclass.forwardArmLambdaMethods(forwardClassifier).isNotEmpty()
      }
    }

    val classesHaveLambdaParamMethods: Boolean = classes.any { cls ->
      cls.getAllFunctions().any { method ->
        method.parameters.any { param ->
          param.type.resolve().expandAliases().declaration.qualifiedName?.asString() in lambdaTypeSet
        }
      }
    }

    // ADR-160: the plan owns per-call callbacks at owners `classes` does not list (a sealed arm, a
    // top-level function, an extension), and the arm selector above no longer sees a planned member
    // at all, so the three imports are gated on the CATALOG as well. Same defect class the ADR-116
    // amendment above fixed for the arm: without this a module whose only callback owner is a
    // planned arm or top-level member emits `reinterpret<CFunction<...>>` with no import.
    val plansHaveCallbackParameters: Boolean = callableCatalog.plans.any { plan ->
      plan.publicSignature.parameters.any { parameter -> parameter.type is BridgeType.Callback }
    }

    val hasLambdaParamMethods: Boolean = armsHaveLambdaParamMethods ||
        classesHaveLambdaParamMethods || plansHaveCallbackParameters

    // ADR-116 amendment (2026-09-13): the arm half of both gates below. A sealed class is not in
    // `classes` (ADR-009), so a module whose only callback owner is a pair-bearing arm would emit
    // `fn.invoke(...)` with no `invoke`/`CFunction`/`COpaquePointer` import — a compile error in
    // the generated file, and `armsHaveLambdaParamMethods` above cannot stand in for it because
    // its selector excludes the pairs on purpose.
    val armsHaveStoredCallbackPairs: Boolean = sealedClasses.any { sealed ->
      sealed.getSealedSubclasses().any { subclass ->
        subclass.forwardArmStoredCallbackPairs(forwardClassifier).isNotEmpty()
      }
    }

    val armsHaveInterfaceBridgePairs: Boolean = sealedClasses.any { sealed ->
      sealed.getSealedSubclasses().any { subclass ->
        subclass.forwardArmInterfaceBridgePairs(forwardClassifier).isNotEmpty()
      }
    }

    // Stored-callback pairs also need invoke/CFunction/COpaquePointer (the bridge lambda calls fn.invoke).
    val hasStoredCallbackMethods: Boolean = armsHaveStoredCallbackPairs || classes.any { cls ->
      val lambdaParamMethods: List<KSFunctionDeclaration> = cls.getAllFunctions()
        .filter { method ->
          method.parameters.any { param ->
            param.type.resolve().expandAliases().declaration.qualifiedName?.asString() in lambdaTypeSet
          }
        }.toList()
      findStoredCallbackPairs(lambdaParamMethods).isNotEmpty()
    }

    // Interface-bridge pairs also need invoke/CFunction/COpaquePointer (each method's fn.invoke).
    val hasInterfaceBridgeMethods: Boolean = armsHaveInterfaceBridgePairs || classes.any { cls ->
      val allMethods: List<KSFunctionDeclaration> = cls.getAllFunctions().toList()
      // ADR-039 amendment (2026-09-26): a refused pair emits nothing, so it imports nothing.
      findInterfaceBridgePairs(allMethods).any { (addMethod, _) ->
        forwardClassifier.legacyRefusedInterfaceBridgePair(addMethod) == null
      }
    }

    // ADR-084: every bridge factory slot is a `fn.invoke(...)` on a reinterpreted CFunction too.
    val hasBridgeFactories: Boolean = bridgePlans.isNotEmpty()

    // ADR-084 stage 2: the bridge object's cleaner.
    if (hasBridgeFactories) builder.addImport("kotlin.native.ref", "createCleaner")

    val needsCallbackImports: Boolean = hasLambdaParamMethods || hasStoredCallbackMethods ||
        hasInterfaceBridgeMethods || hasBridgeFactories
    // ADR-128: the callback route owns these three itself now. It used to be gated on the suspend
    // block *not* running, i.e. it relied on that block to supply `CFunction`/`invoke`/
    // `COpaquePointer` whenever a suspend or Flow member happened to be present. The suspend block
    // no longer needs them for its own text (the launch shape moved into the runtime helper), so
    // the coupling has to go first; KotlinPoet de-duplicates an import added twice.
    if (needsCallbackImports) {
      builder.addImport("kotlinx.cinterop", "invoke")
      builder.addImport("kotlinx.cinterop", "CFunction")
      builder.addImport("kotlinx.cinterop", "COpaquePointer")
    }

    if (hasSuspendFunctions || needsFlowImports) {
      builder.addImport("kotlinx.cinterop", "reinterpret")
      builder.addImport("kotlinx.cinterop", "invoke")
      builder.addImport("kotlinx.cinterop", "CFunction")
      builder.addImport("kotlinx.cinterop", "COpaquePointer")
      builder.addImport("kotlinx.cinterop", "StableRef")
      // ADR-128: the two runtime helpers the suspend and Flow bodies now call. Gated with the rest
      // of the coroutine surface rather than added to `NUGET_RUNTIME_MEMBERS`: both name
      // `CoroutineScope`, and a module with no suspend/Flow surface must keep compiling with
      // `kotlinx-coroutines-core` absent entirely (`Tier1CoroutineFreeModuleTest`).
      builder.addImport(NUGET_RUNTIME_PACKAGE, "launchForCSharp")
      builder.addImport(NUGET_RUNTIME_PACKAGE, "collectForCSharp")
      builder.addImport("kotlinx.coroutines", "CoroutineScope")
      builder.addImport("kotlinx.coroutines", "Dispatchers")
      builder.addImport("kotlinx.coroutines", "ExperimentalCoroutinesApi")
    }

    if (needsSuspendLambdaSupport) {
      builder.addImport("kotlin.coroutines", "SuspendFunction0")
      builder.addImport("kotlin.coroutines", "SuspendFunction1")
      builder.addImport("kotlin.coroutines", "SuspendFunction2")
      builder.addImport("kotlin.coroutines", "SuspendFunction3")
    }

    suspendFunctions.forEach { func ->
      // The import lives inside addSuspendFunctionExports, behind its legacy-refusal gates
      // (ADR-064): a refused suspend function used to leave a dead import behind.
      guardDeclaration(func) {
        builder.addSuspendFunctionExports(func, context.symbols, forwardClassifier, callableCatalog)
      }
    }

    // ADR-229: the static suspend route's members, read through the selector the C# half reads.
    staticSuspendMembers.forEach { member ->
      guardDeclaration(member.function) {
        builder.addStaticSuspendExports(member, forwardClassifier, callableCatalog)
      }
    }

    // ADR-230: the static flow route's members, read through the selector the C# half reads.
    staticFlowMembers.forEach { member ->
      guardDeclaration(member.function) {
        builder.addStaticFlowExports(member, forwardClassifier, callableCatalog)
      }
    }

    classes.forEach { cls ->
      guardDeclaration(cls) {
        // ADR-159: the same selector the export builder and the C# half read, so this gate cannot
        // admit a class whose suspend members all belong to a kept base (which is how
        // `paddedwindowseat_settle_async` used to be exported with no C# import behind it).
        val hasSuspendRouteMethods: Boolean = cls.forwardSuspendRouteMethods(
          forwardClassifier,
          cls.forwardSuperClass(exportedTypes),
        ).isNotEmpty()
        if (hasSuspendRouteMethods) {
          builder.addSuspendClassMethodExports(
            cls,
            forwardClassifier,
            callableCatalog,
            context.symbols,
            exportedTypes = exportedTypes,
          )
        }
      }
    }

    // ADR-175: the sealed base is an owner of the legacy suspend and Flow routes too, under its
    // own prefix (`shape_area_async`), receiver `asStableRef<Base>()`, so Kotlin's dispatch reaches
    // an arm override, a default body and an enum entry alike. The selectors are the ones
    // `translateSealedClass` and the arm filter (`forwardArmMemberProjectedByBase`) read.
    sealedClasses.forEach { sealed ->
      guardDeclaration(sealed) {
        val qualifiedName: String = sealed.qualifiedName?.asString() ?: return@guardDeclaration
        val basePrefix: String = sealed.nativePrefix(context.symbols)
        val baseMethods: List<KSFunctionDeclaration> =
          sealed.forwardSealedBaseAsyncMethods(forwardClassifier)
        if (baseMethods.any { it.modifiers.contains(Modifier.SUSPEND) }) {
          builder.addSuspendClassMethodExports(
            sealed,
            forwardClassifier,
            callableCatalog,
            context.symbols,
            exportedTypes = exportedTypes,
          )
        }
        baseMethods.filterNot { it.modifiers.contains(Modifier.SUSPEND) }.forEach { method ->
          builder.addFlowMethodExports(
            method, qualifiedName, basePrefix, forwardClassifier, callableCatalog,
          )
        }
        sealed.forwardSealedBaseFlowProperties(forwardClassifier).forEach { prop ->
          builder.addFlowPropertyExports(prop, qualifiedName, basePrefix, forwardClassifier)
        }
      }
    }

    // ADR-118: a sealed arm is an owner of the legacy suspend route too, under the export prefix
    // its getters and `_dispose` already use. The arm's own surface, the same rule the planner's
    // `sealedSubclassEntries` and `translateSealedClass` apply, so all three halves agree on which
    // members exist.
    sealedClasses.forEach { sealed ->
      val sealedPrefix: String = sealed.nativePrefix(context.symbols)
      sealed.getSealedSubclasses().forEach { subclass ->
        // ADR-162: guarded on the ARM, which is the declaration the author would have to change.
        guardDeclaration(subclass) {
          if (!subclass.declaresSuspendMember()) return@guardDeclaration
          builder.addSuspendClassMethodExports(
            cls = subclass,
            classifier = forwardClassifier,
            callableCatalog = callableCatalog,
            symbols = context.symbols,
            prefix = "${sealedPrefix}_${subclass.simpleName.asString().lowercase()}",
            isArm = true,
          )
        }
      }
    }

    // ADR-124: the sealed arm is an owner of the legacy Flow/StateFlow route too, under the same
    // export prefix its getters and `_dispose` use. Properties are all-properties (ADR-111's
    // `superClass = null`: the generated C# base is abstract and carries no members, so a
    // base-declared flow property has to bind on every arm), methods the arm's own surface
    // (ADR-116/118).
    // Both rules live in `FlowExports`, so this loop, the two gates below and `translateSealedClass`
    // cannot drift about which members exist.
    sealedClasses.forEach { sealed ->
      val sealedPrefix: String = sealed.nativePrefix(context.symbols)
      sealed.getSealedSubclasses().forEach { subclass ->
        guardDeclaration(subclass) {
          val subQualifiedName: String =
            subclass.qualifiedName?.asString() ?: return@guardDeclaration
          val armPrefix: String =
            "${sealedPrefix}_${subclass.simpleName.asString().lowercase()}"
          val armFlowProperties: List<KSPropertyDeclaration> =
            subclass.forwardArmFlowProperties(forwardClassifier)
          val armFlowMethods: List<KSFunctionDeclaration> =
            subclass.forwardArmFlowMethods(forwardClassifier)
          if (armFlowProperties.isEmpty() && armFlowMethods.isEmpty()) return@guardDeclaration
          // ADR-199: a generic arm (`Hot<T>`) has no bare spelling, so the receiver read takes the
          // erased one the arm's planned getters already read (`asStableRef<Dish.Hot<Any?>>()`).
          // The flow emitters use the name as receiver-cast text only.
          val armReceiver: String = subclass.forwardOwnerTypeName() ?: subQualifiedName
          armFlowProperties.forEach { prop ->
            builder.addFlowPropertyExports(prop, armReceiver, armPrefix, forwardClassifier)
          }
          armFlowMethods.forEach { method ->
            builder.addFlowMethodExports(
              method, armReceiver, armPrefix, forwardClassifier, callableCatalog,
            )
          }
        }
      }
    }

    // ADR-116 amendment (2026-09-11): and the third legacy route on the arm, the per-call
    // lambda-parameter one (ADR-036), under the same `${sealedPrefix}_${sub}` prefix.
    // `addLambdaParamMethodExport` is already prefix-keyed, so the arm needs no export shape of
    // its own; `forwardArmLambdaMethods` is the single selector this loop, the import gate above
    // and `translateSealedClass` all read.
    sealedClasses.forEach { sealed ->
      val sealedPrefix: String = sealed.nativePrefix(context.symbols)
      sealed.getSealedSubclasses().forEach { subclass ->
        guardDeclaration(subclass) {
          val subQualifiedName: String =
            subclass.qualifiedName?.asString() ?: return@guardDeclaration
          val armPrefix: String = "${sealedPrefix}_${subclass.simpleName.asString().lowercase()}"
          val armLambdaMethods: List<KSFunctionDeclaration> =
            subclass.forwardArmLambdaMethods(forwardClassifier)
          if (armLambdaMethods.isEmpty()) return@guardDeclaration
          // ADR-199: the erased receiver of a generic arm, as on the arm flow route above.
          val armReceiver: String = subclass.forwardOwnerTypeName() ?: subQualifiedName
          armLambdaMethods.forEach { method ->
            builder.addLambdaParamMethodExport(method, armReceiver, armPrefix)
          }
        }
      }
    }

    // ADR-116 amendment (2026-09-13): the fourth legacy route on the arm, the stored-callback
    // (ADR-037) and interface-bridge (ADR-039) `addX`/`removeX` **pairs**, under the same
    // `${sealedPrefix}_${sub}` prefix. Both builders are already `(add, remove, qualifiedName,
    // prefix)`-keyed and mint their own `ownedBy(...)` owner, so the arm needs no export shape of
    // its own; `forwardArmStoredCallbackPairs` / `forwardArmInterfaceBridgePairs` are the two
    // selectors this loop, the import gates below and `translateSealedClass` all read.
    sealedClasses.forEach { sealed ->
      val sealedPrefix: String = sealed.nativePrefix(context.symbols)
      sealed.getSealedSubclasses().forEach { subclass ->
        guardDeclaration(subclass) {
          val subQualifiedName: String =
            subclass.qualifiedName?.asString() ?: return@guardDeclaration
          val armPrefix: String = "${sealedPrefix}_${subclass.simpleName.asString().lowercase()}"
          val storedPairs: List<Pair<KSFunctionDeclaration, KSFunctionDeclaration>> =
            subclass.forwardArmStoredCallbackPairs(forwardClassifier)
          val bridgePairs: List<Pair<KSFunctionDeclaration, KSFunctionDeclaration>> =
            subclass.forwardArmInterfaceBridgePairs(forwardClassifier)
          if (storedPairs.isEmpty() && bridgePairs.isEmpty()) return@guardDeclaration
          // ADR-199: the erased receiver of a generic arm, as on the arm flow route above.
          val armReceiver: String = subclass.forwardOwnerTypeName() ?: subQualifiedName
          storedPairs.forEach { (addMethod, removeMethod) ->
            builder.addStoredCallbackExports(
              addMethod, removeMethod, armReceiver, armPrefix,
              erasedOwner = subclass.forwardOwnerTypeName() != null,
            )
          }
          bridgePairs.forEach { (addMethod, removeMethod) ->
            builder.addInterfaceBridgeExports(
              addMethod, removeMethod, armReceiver, armPrefix, forwardClassifier,
            )
          }
        }
      }
    }

    properties.forEach { prop ->
      // The import lives inside addPropertyExports, behind the plan gate (ADR-064), so the gate
      // and the import cannot drift apart.
      guardDeclaration(prop) { builder.addPropertyExports(prop, callableCatalog) }
    }

    extensionFunctions.forEach { func ->
      // The import lives inside addExtensionFunctionExports, behind the plan gate (ADR-064).
      guardDeclaration(func) { builder.addExtensionFunctionExports(func, callableCatalog) }
    }

    // The import lives inside addExtensionPropertyExports, behind the plan gate: adding it here
    // left a dead import for every dropped extension property.
    extensionProperties.forEach { prop ->
      guardDeclaration(prop) { builder.addExtensionPropertyExports(prop, callableCatalog) }
    }


    val flowTypes: Set<String> = FLOW_TYPES + STATE_FLOW_TYPES

    fun KSType.isFlowType(): Boolean =
      expandAliases().declaration.qualifiedName?.asString() in flowTypes

    val classesHaveFlowProperties: Boolean = classes.any { cls ->
      cls.getAllProperties().any { prop -> prop.type.resolve().isFlowType() }
    }

    val classesHaveFlowMethods: Boolean = classes.any { cls ->
      cls.getAllFunctions().any { method ->
        method.returnType?.resolve()?.isFlowType() == true
      }
    }

    // ADR-124: `armsHaveFlowMembers` carries the arm half. Without it an arm's
    // `GetOrCreateScope()` calls a `nuget_scope_create` that was never exported, which is an
    // EntryPointNotFoundException at the first collect.
    val needsFlowSupport: Boolean = classesHaveFlowProperties || classesHaveFlowMethods ||
        armsHaveFlowMembers

    if (needsFlowSupport) builder.addImport("kotlinx.coroutines.flow", "collect")

    // ADR-127: `nuget_stateflow_collect` / `nuget_stateflow_value` moved to the runtime klib.

    // ADR-208 part E: one handle-keyed collect export per closed flow type argument. Last, so
    // every route above has classified its types; a sighting only the C# half makes fails the
    // forward ABI contract (an import with no export) rather than a consumer's first collect.
    builder.addFlowArgumentExports(forwardClassifier.closedFlowArguments.values, context.symbols)
    // ADR-215 lane A: the retain a lambda's `T` result needs, when some plan carries one.
    builder.addRetainHandleExport(
      callableCatalog, context.symbols, legacyHost = forwardClassifier.boxedAsyncHost,
      bridgeHost = bridgePlans
        .firstOrNull { plan -> plan.slots.any { slot -> slot.boxesIntoKotlin() } }
        ?.declaration,
    )
    // ADR-239: a bound C# interface at an erased position, once the routes above recorded it.
    builder.addBoundInterfaceBoxExports(forwardClassifier.boundInterfaces, context.symbols)
    // ADR-245 decision 5: a WinRT object at an `Any` position, once any WinRT type was reached.
    builder.addWinRTAnyExports(forwardClassifier.winrtTypes, context.symbols)
    // ADR-245 decision 7: a `kotlin-winrt` enum at an erased position, once any was reached.
    builder.addWinRTValueBoxExports(forwardClassifier.winrtValues, context.symbols)
    if (forwardClassifier.boxesThrowable || exportedExceptions.isNotEmpty()) {
      builder.addThrowableBoxExports(context.symbols)
    }
    // ADR-210: the holder a generated `suspend` lambda captures, and the two cinterop extensions
    // its lambda and cleaner call. Last for the same reason as the line above: the legacy suspend
    // routes record their sightings on the classifier as they emit. Everything else the lambda
    // names is spelled fully qualified, so a module with no suspend lambda parameter gains nothing.
    val legacyRoutesTakeAsyncParameters: Boolean =
      forwardClassifier.asyncCallbacks.isNotEmpty() || forwardClassifier.flowSources.isNotEmpty()
    val plansTakeAsyncParameters: Boolean = callableCatalog.plans.any { plan ->
      plan.publicSignature.parameters.any { parameter ->
        parameter.type.asyncKind() != null
      }
    }
    // ADR-232: a C#-implemented interface's `Flow` member reads through the same holder.
    // ADR-233: and a slot returning a C# lambda, whose key the same holder owns.
    val bridgesTakeFlows: Boolean = bridgePlans.any { plan ->
      plan.slots.any { slot -> slot.element != null || slot.result.boxed is BridgeType.Callback }
    }
    val hasAsyncCallbackParameters: Boolean =
      legacyRoutesTakeAsyncParameters || plansTakeAsyncParameters || bridgesTakeFlows
    if (hasAsyncCallbackParameters) {
      builder.addImport("kotlinx.cinterop", "reinterpret")
      builder.addImport("kotlinx.cinterop", "invoke")
      builder.addImport("kotlinx.cinterop", "asStableRef")
      builder.addType(asyncCallbackHolderType())
    }
    ForwardDiagnosticSink.emit(
      forwardClassifier.readOnlyMutableStateFlowArguments.map { (spelling, holder) ->
        ForwardDiagnostic(
          kind = ForwardDiagnosticKind.SKIPPED_UNSUPPORTED_INPUT,
          symbol = holder.takeIf { declaration -> declaration.containingFile != null },
          declaration = spelling,
          reason = "its `.Value` setter is not generated because a MutableStateFlow held as a " +
              "type argument of `${holder.simpleName.asString()}` has no write seam (the setter " +
              "export is keyed on a member)",
          hint = "the boxed flow is a read-only KotlinStateFlow; expose a function that writes " +
              "the value instead",
          // No owner: the holder class is declared whole, there is no C# hole to remark on.
          owner = null,
        )
      },
      logger,
    )
    // ADR-245: the `kotlinx.cinterop` members a COM wire's spellings call, once some type has one.
    forwardClassifier.classifiedWires.kotlinImports()
      .forEach { member -> builder.addImport("kotlinx.cinterop", member) }
    // ADR-245 decision 1: a name table that disagrees with a type's own signature would spell a C#
    // type that is not the object's. Failed here, once, naming both names.
    forwardClassifier.winrtNameMismatches.forEach { (kotlin, names) ->
      val (table: String, signed: String) = names
      logger.error(
        "[nuget] The kotlin-winrt name table names `$kotlin` `$table`, but its own " +
          "@WindowsRuntimeType signature names it `$signed`: the table is stale or from another " +
          "kotlin-winrt version. Re-run nugetExtractWinRTNames against the klibs this module " +
          "compiles with.",
      )
    }

    importReferencedRootPackageTypes(builder, rootPackageTypes)
    return builder.build()
  }

}

/**
 * ADR-213: whether this top-level function goes through the ADR-062 catalog: every one but
 * ADR-198's reified unspellable bound, which [warnUnroutedGenericFunctions] names.
 */
private fun KSFunctionDeclaration.isPlannedTopLevelFunction(): Boolean =
  typeParameters.isEmpty() || !isReifiedWithUnspellableBound()

/** ADR-237: whether this type is `kotlin.Any` or a star projection, at any depth. */
private fun KSType.mentionsAnyType(): Boolean {
  val isAny: Boolean = declaration.qualifiedName?.asString() == "kotlin.Any"
  val argumentsMentionAny: Boolean = arguments.any { argument ->
    argument.variance == Variance.STAR || argument.type?.resolve()?.mentionsAnyType() == true
  }
  return isAny || argumentsMentionAny
}

/**
 * ADR-245 decision 1: a `kotlin-winrt` declaration is never a generated wrapper. [own] names a
 * module's own subclass or `IWinRTObject` implementer, skipped; otherwise one an `include(...)` or
 * `admit(...)` reached, declined, which still crosses as its CsWinRT projected type.
 */
private fun winrtObjectDiagnostic(declaration: KSClassDeclaration, own: Boolean): ForwardDiagnostic {
  val name: String = requireNotNull(declaration.qualifiedName).asString()
  return ForwardDiagnostic(
    kind = ForwardDiagnosticKind.SKIPPED_WINRT_UNSUPPORTED_SHAPE,
    symbol = declaration,
    declaration = name,
    reason = if (own) {
      "`$name` is a kotlin-winrt object of this module's own, with no CsWinRT projection to " +
        "cross as, and a generated wrapper would hide the COM object it is"
    } else {
      "`$name` is a kotlin-winrt declaration: it crosses as its CsWinRT projected type, never " +
        "as a generated wrapper, so include(...) and admit(...) leave it out"
    },
    hint = if (own) {
      "expose the projected runtime class it wraps, or a plain Kotlin class, instead"
    } else {
      "drop the include(...) or admit(...) entry that names it; nothing else changes"
    },
    owner = null,
  )
}
