package io.github.xxfast.kotlin.native.nuget.processor.exports

import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardMemberExtensionAccessors
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardMemberExtensionAccessor
import io.github.xxfast.kotlin.native.nuget.processor.forward.isMemberExtension
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardStaticFlowGetter
import io.github.xxfast.kotlin.native.nuget.processor.forward.isSealedArm
import com.google.devtools.ksp.getAllSuperTypes
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardKotlinDeclaredSpelling
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyFlowElementEnvelope
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardMemberGenericRefusal
import io.github.xxfast.kotlin.native.nuget.processor.forward.asyncTypeParameterNames
import io.github.xxfast.kotlin.native.nuget.processor.forward.kotlinIdentifier
import io.github.xxfast.kotlin.native.nuget.processor.asCSymbol
import io.github.xxfast.kotlin.native.nuget.processor.freshName
import io.github.xxfast.kotlin.native.nuget.processor.cir.SharedFlowSurface
import io.github.xxfast.kotlin.native.nuget.processor.cir.sharedFlowSurface
import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeParameter
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardGenericOwner
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardGenericOwner
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardMethodTypeParameters
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardUncheckedCastSuppression
import io.github.xxfast.kotlin.native.nuget.processor.forward.hasNullableBound
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyBounds
import io.github.xxfast.kotlin.native.nuget.processor.forward.trampolined
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardBoundedRead
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Visibility
import com.squareup.kotlinpoet.BOOLEAN
import com.squareup.kotlinpoet.LONG
import com.squareup.kotlinpoet.STRING
import com.squareup.kotlinpoet.INT
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.TypeName
import io.github.xxfast.kotlin.native.nuget.processor.cir.MUTABLE_STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.SHARED_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.expandAliases
import io.github.xxfast.kotlin.native.nuget.processor.cir.MutableStateFlowElement
import io.github.xxfast.kotlin.native.nuget.processor.cir.writableMutableStateFlowElement
import io.github.xxfast.kotlin.native.nuget.processor.cir.isMutableStateFlowElementWritable
import io.github.xxfast.kotlin.native.nuget.processor.forward.BridgeType
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardAsyncKind
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardAsyncSlots
import io.github.xxfast.kotlin.native.nuget.processor.forward.flowSourceExpression
import io.github.xxfast.kotlin.native.nuget.processor.forward.mintAsyncSlots
import io.github.xxfast.kotlin.native.nuget.processor.forward.asyncKind
import io.github.xxfast.kotlin.native.nuget.processor.forward.mentionsAnyTypeParameter
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyWireLowering
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardKotlinArgumentSpelling
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgeTypeClassifier
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardStaticSuspendReceiver
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardCallablePlanCatalog
import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardArmMemberProjectedByBase
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardLegacyParameterShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.collectionResultProjection
import io.github.xxfast.kotlin.native.nuget.processor.forward.isForwardArmMember
import io.github.xxfast.kotlin.native.nuget.processor.forward.isLegacyLowered
import io.github.xxfast.kotlin.native.nuget.processor.forward.isLegacyNullableSlot
import io.github.xxfast.kotlin.native.nuget.processor.forward.isOptInRefused
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyFlowElementCollection
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyFlowElementWire
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyWireBox
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardLegacyFlowElementShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardLegacyNames
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyCallbackReleased
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyInvocation
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyKotlinNames
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyParameterShapes
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyPrelude
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyArgument
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyParameterShape
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedFlowElement
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedParameter
import io.github.xxfast.kotlin.native.nuget.processor.forward.legacyRefusedReturn
import io.github.xxfast.kotlin.native.nuget.processor.toCName

/**
 * ADR-065/ADR-067/ADR-071's `Flow` and `StateFlow` route, one emitter per member kind.
 *
 * ADR-124 lifted these two emitters out of [addClassExports] so a **sealed arm** can mint the
 * identical exports under its own `${sealed}_${sub}` prefix, which is the same lift ADR-118 made
 * for the suspend route. The callers keep owning membership filtering: which properties and which
 * methods belong to an owner is the caller's rule (all-properties for an arm's properties per
 * ADR-111, the arm's own surface for its methods per ADR-116), and only the per-member emission
 * lives here.
 *
 * @see <a href="https://github.com/xxfast/kotlin-native-nuget/blob/main/docs/adr/065-stateflow-mapping.md">ADR-065: StateFlow mapping</a>
 * @see <a href="https://github.com/xxfast/kotlin-native-nuget/blob/main/docs/adr/124-flow-route-sealed-arm-owners.md">ADR-124: Flow route on sealed-arm owners</a>
 */

/** The Flow/StateFlow family this route owns, on an already alias-expanded type or not. */
internal fun KSType.isForwardFlowType(): Boolean {
  val qualified: String? = expandAliases().declaration.qualifiedName?.asString()
  return qualified in FLOW_TYPES || qualified in STATE_FLOW_TYPES
}

/** Whether the member returns a Flow/StateFlow, i.e. belongs to this route rather than the plan. */
internal fun KSFunctionDeclaration.returnsForwardFlow(): Boolean =
  returnType?.resolve()?.isForwardFlowType() == true

/**
 * ADR-124: a sealed arm's flow properties, the **all-properties** rule ADR-111 fixed for the
 * sealed route (`superClass = null`): the generated C# base is abstract and carries no members, so
 * a flow property the Kotlin base declares has to bind on every arm under that arm's own prefix.
 *
 * One selector for three halves (the Kotlin export loop, the two Kotlin gates and the C#
 * translator), because an import with no export behind it is exactly what a second copy of this
 * rule produces.
 */
internal fun KSClassDeclaration.forwardArmFlowProperties(
  classifier: ForwardBridgeTypeClassifier,
): List<KSPropertyDeclaration> = getAllProperties().filterNot { it.isMemberExtension() }
  .filter { it.getVisibility() == Visibility.PUBLIC }
  .filter { prop -> prop.type.resolve().expandAliases().isForwardFlowType() }
  // Issue #121: a marked declaration must reach neither artifact, legacy route or not.
  .filter { prop -> !prop.isOptInRefused(classifier.exportMarkers) }
  // ADR-123: an element this route cannot marshal drops the property on both halves;
  // `warnRefusedLegacyRouteMembers` names it once.
  .filter { prop -> classifier.legacyRefusedFlowElement(prop.type.resolve()) == null }
  // ADR-175: a flow property the sealed base projects is the base's (ADR-159 rule 4).
  .filter { prop -> !forwardArmMemberProjectedByBase(prop, classifier) }
  .toList()

/**
 * ADR-124: a sealed arm's flow-returning methods, on the arm's own surface ([isForwardArmMember]),
 * which is ADR-116's rule for the arm's method surface and ADR-118's for its suspend members:
 * declared, plus inherited from an interface the sealed type does not carry (ADR-101 amendment
 * 2026-09-27). A base `open fun` returning a Flow that no arm overrides still belongs to no arm.
 */
internal fun KSClassDeclaration.forwardArmFlowMethods(
  classifier: ForwardBridgeTypeClassifier,
): List<KSFunctionDeclaration> = getAllFunctions()
  .filter { it.getVisibility() == Visibility.PUBLIC }
  .filter { isForwardArmMember(it) }
  .filter { !it.modifiers.contains(Modifier.SUSPEND) }
  .filter { it.returnsForwardFlow() }
  // Issue #230: the synthetic-member filter every other member route applies. A `Flow`-typed
  // data class parameter's `componentN` is a duplicate of the property, on both halves.
  .filter { method -> !method.isCompilerOwnedMember(this) }
  // ADR-114 / ADR-119 / ADR-123: the three refusals the ordinary route applies upstream of its own
  // projection. Both halves must agree, or a C# import arrives with no Kotlin export behind it.
  .filter { method -> classifier.legacyRefusedParameter(method.parameters) == null }
  .filter { method -> classifier.legacyRefusedReturn(method) == null }
  // ADR-215: a member's own type parameters route under ADR-197's rules, named otherwise.
  .filter { method -> method.forwardMemberGenericRefusal() == null }
  // ADR-175: an override of a Flow member the sealed base projects stays on the base.
  .filter { method -> !forwardArmMemberProjectedByBase(method, classifier) }
  .toList()
  // ADR-238: a `Flow` typed member extension property, as the flow method it lowers to.
  .plus(forwardMemberExtensionAccessors(flow = true))

/**
 * ADR-071 (2026-09-11): whether this function's return is a `MutableStateFlow<T>` the bridge holds
 * by handle. One predicate for four halves (the Kotlin emitter, the C# translator, and the two
 * gates that emit ADR-068's shared handle-keyed exports on either side), because the held route
 * reads through exports generated once per module: a gate that disagrees with the emitter is an
 * `EntryPointNotFoundException` at the first `.Value`, not a compile error.
 *
 * A `suspend fun` is excluded: ADR-068 already hands its awaited flow back by handle.
 */
internal fun KSFunctionDeclaration.returnsHeldMutableStateFlow(): Boolean {
  if (modifiers.contains(Modifier.SUSPEND)) return false
  val resolved: KSType = returnType?.resolve()?.expandAliases() ?: return false
  if (resolved.declaration.qualifiedName?.asString() !in MUTABLE_STATE_FLOW_TYPES) return false
  // A nullable member stays on the read-only `_has_value` route: the held acquire has no null arm.
  if (resolved.isMarkedNullable) return false
  // ADR-071 amendment: a nullable element is held and settable (bar `Boolean?`/`Char?`).
  val element: KSType? = resolved.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
  // ADR-215: a `T` element is written only through an owner's property; the held route's
  // flow-keyed exports spell the element closed.
  if (element?.declaration is KSTypeParameter) return false
  return isMutableStateFlowElementWritable(element)
}

/**
 * ADR-071 held-route amendment (cross-noted on ADR-068): whether a class `suspend fun`'s awaited
 * `MutableStateFlow<T>` is settable. Its `_async` export already hands the flow back by handle, so
 * the write is the held route's flow-keyed `_set_value` sibling. One predicate for the Kotlin
 * export and the C# translator. A nullable element writes through the held route's nullable arms
 * (a null handle, a nullable string slot or a has-value pair); a nullable member stays read-only,
 * as on the held route, which has no null arm.
 */
internal fun KSFunctionDeclaration.awaitsSettableMutableStateFlow(): Boolean {
  if (!modifiers.contains(Modifier.SUSPEND)) return false
  val resolved: KSType = returnType?.resolve()?.expandAliases() ?: return false
  if (resolved.declaration.qualifiedName?.asString() !in MUTABLE_STATE_FLOW_TYPES) return false
  if (resolved.isMarkedNullable) return false
  val element: KSType? = resolved.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
  if (element?.declaration is KSTypeParameter) return false
  return isMutableStateFlowElementWritable(element)
}

/** Whether the arm owns a coroutine scope through this route (a flow property or a flow method). */
internal fun KSClassDeclaration.declaresOrInheritsFlowMember(
  classifier: ForwardBridgeTypeClassifier,
): Boolean = forwardArmFlowProperties(classifier).isNotEmpty() ||
    forwardArmFlowMethods(classifier).isNotEmpty()

/**
 * ADR-065: the `_collect` export, plus StateFlow's synchronous `_value`, ADR-067's `_has_value`
 * probe and ADR-071's `_set_value` write. [prefix] is the owner's export prefix: an ordinary
 * class's simple name lowercased, or (ADR-124) `${sealed}_${sub}` for a sealed arm.
 */
internal fun FileSpec.Builder.addFlowPropertyExports(
  prop: KSPropertyDeclaration,
  qualifiedName: String,
  prefix: String,
  classifier: ForwardBridgeTypeClassifier,
) {
  val propName: String = prop.simpleName.asString().asCSymbol()
  // The Kotlin spelling of the same name, backticked where it needs it (`in`, `tug hard`).
  val propCall: String = prop.simpleName.asString().kotlinIdentifier()
  val propTypeResolved: KSType = prop.type.resolve().expandAliases()
  val propType: String = propTypeResolved.declaration.qualifiedName?.asString() ?: "Any"
  // ADR-065: StateFlow (and the read-only MutableStateFlow view) is checked before/alongside
  // plain Flow. The `_collect` export is byte-for-byte the same shape for both (StateFlow's
  // `collect` is inherited from Flow); StateFlow additionally gets a synchronous `_value` export.
  val isStateFlowProperty: Boolean = propType in STATE_FLOW_TYPES
  val isFlowProperty: Boolean = propType in FLOW_TYPES
  require(isFlowProperty || isStateFlowProperty) {
    "addFlowPropertyExports is the Flow/StateFlow route; got $propType"
  }

  // ADR-123: an element this route cannot marshal drops the property, matching the C# half.
  // `NugetProcessor` names it once as a SKIPPED_UNSUPPORTED_PROPERTY.
  if (classifier.legacyRefusedFlowElement(propTypeResolved) != null) return

  val flowElementType: KSType? =
    propTypeResolved.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
  val flowElementQualified: String =
    flowElementType?.declaration?.qualifiedName?.asString() ?: "kotlin.Any"
  // ADR-067, widened 2026-09-20: a nullable ELEMENT is threaded on both flow shapes, the C# half's
  // matching change. A plain `Flow<T?>` used to box `value as Any` here, which throws on the first
  // null emission and reaches the consumer as `onError` -- a stream that dies instead of yielding
  // null. Null now crosses as a null item pointer, the encoding `StateFlow<T?>` already used.
  // A nullable MEMBER (`StateFlow<T>?` and, since 2026-10-09, `Flow<T>?`) is the `_has_value`
  // probe pair.
  val elementNullable: Boolean = flowElementType.isFlowElementNullable()
  val memberNullable: Boolean = propTypeResolved.isMarkedNullable
  // ADR-123: a collection element crosses as the ordinary route's boxed wire container, so a
  // component that projects at the seam (a value class to its underlying, an enum to its
  // ordinal) has to leave as that wire value or the C# per-element read decodes the wrong box.
  val flowElementCollection: BridgeType.Collection? =
    classifier.legacyFlowElementCollection(propTypeResolved)
  // ADR-201 amendment: a Throwable element leaves as its ADR-107 envelope.
  val flowElementEnvelope: Boolean = classifier.legacyFlowElementEnvelope(propTypeResolved)

  addFunction(
    FunSpec.builder("export_${prefix}_get_${propName}_collect")
      .addAnnotation(cNameAnnotation("${prefix}_get_${propName}_collect", ownedBy(prop)))
      .addParameter("handle", cOpaquePointer)
      .addParameter("scopeHandle", cOpaquePointer)
      .addParameter("onNextPtr", cOpaquePointer)
      .addParameter("onCompletePtr", cOpaquePointer)
      .addParameter("onErrorPtr", cOpaquePointer)
      .addParameter("userData", cOpaquePointer)
      .returns(cOpaquePointer)
      .addCode(
        buildFlowCollectBody(
          qualifiedName, propCall, flowElementQualified, elementNullable, memberNullable,
          flowElementCollection, flowElementEnvelope,
          classifier.legacyFlowElementWire(propTypeResolved),
        )
      )
      .build()
  )

  // ADR-233: a flow's own handle, which its member-built C# wrapper mints when it is handed back
  // to Kotlin, through a C#-implemented interface slot or a `var` flow setter.
  run {
    addFunction(
      FunSpec.builder("export_${prefix}_get_${propName}_flow")
        .addAnnotation(cNameAnnotation("${prefix}_get_${propName}_flow", ownedBy(prop)))
        .addParameter("handle", cOpaquePointer)
        .returns(cOpaquePointer.copy(nullable = true))
        .addCode(
          "return (handle.asStableRef<$qualifiedName>().get().$propCall as Any?)" +
            "?.let { NugetHandles.retain(it) }\n",
        )
        .build(),
    )
  }

  // ADR-233: a flow `var` takes the Kotlin flow a `KotlinFlow<T>` wraps (or mints), as its handle.
  if (prop.takesFlowSetter()) {
    // A generic owner's export receives it erased (`Trough<Any?>`), so a flow of its `T` is too.
    val erased: Boolean = propTypeResolved.mentionsAnyTypeParameter()
    val flowType: String = if (erased) {
      "$propType<Any?>${if (memberNullable) "?" else ""}"
    } else {
      propTypeResolved.forwardKotlinDeclaredSpelling()
    }
    val read: String = if (memberNullable) {
      "value?.asStableRef<Any>()?.get() as $flowType"
    } else {
      "value!!.asStableRef<Any>().get() as $flowType"
    }
    addFunction(
      FunSpec.builder("export_${prefix}_set_${propName}")
        .addAnnotation(cNameAnnotation("${prefix}_set_${propName}", ownedBy(prop)))
        .addParameter("handle", cOpaquePointer)
        .addParameter("value", cOpaquePointer.copy(nullable = true))
        .addCode("handle.asStableRef<$qualifiedName>().get().$propCall = $read\n")
        .build(),
    )
    // ADR-233 amendment: a flow made in C# wraps no Kotlin flow, so a cold `var` takes it through
    // ADR-210's `flowForKotlin` seam instead, one `GetAsyncEnumerator` per Kotlin `collect`.
    val source: BridgeType.FlowSource? = prop.flowSetterSource(classifier)
    if (source != null) {
      val taken: MutableSet<String> = mutableSetOf("handle")
      val slots: ForwardAsyncSlots = mintAsyncSlots(listOf("value" to ForwardAsyncKind.FLOW)) { base ->
        freshName(base, taken).also { taken += it }
      }.single()!!
      val function: FunSpec.Builder = FunSpec.builder("export_${prefix}_set_${propName}_source")
        .addAnnotation(cNameAnnotation("${prefix}_set_${propName}_source", ownedBy(prop)))
        .addParameter("handle", cOpaquePointer)
      slots.declared.forEach { slot -> function.addParameter(slot, cOpaquePointer) }
      val flow: String = flowSourceExpression("value", source, slots)
      addFunction(
        function
          .addCode("handle.asStableRef<$qualifiedName>().get().$propCall = %L\n", flow)
          .build(),
      )
    }
  }

  // ADR-209: a SharedFlow's `ReplayCache`, and a writable MutableSharedFlow's write surface.
  addSharedFlowPropertyExports(
    prop, qualifiedName, prefix, propName, propCall, propTypeResolved, classifier,
  )

  if (isStateFlowProperty) {
    // ADR-065: synchronous `_value` export -- boxes `stateFlow.value as Any` into a StableRef,
    // structurally identical to a single onNext emission. No errorOut: StateFlow.value cannot
    // throw (a deliberate narrowing of ADR-030's wrap-all-property-getters policy).
    // ADR-067: a nullable element or nullable member widens the return to `COpaquePointer?` and
    // guards the box with `if (v != null) … else null`.
    addFunction(
      FunSpec.builder("export_${prefix}_get_${propName}_value")
        .addAnnotation(cNameAnnotation("${prefix}_get_${propName}_value", ownedBy(prop)))
        .addParameter("handle", cOpaquePointer)
        .returns(
          if (elementNullable || memberNullable) cOpaquePointer.copy(nullable = true)
          else cOpaquePointer
        )
        .addCode(
          buildStateFlowValuePropertyBody(
            qualifiedName, propCall, elementNullable, memberNullable, flowElementCollection,
            flowElementEnvelope, classifier.legacyFlowElementWire(propTypeResolved),
          ),
        )
        .build()
    )

    // ADR-071: a genuinely DECLARED MutableStateFlow<T> (not narrowed through .asStateFlow())
    // additionally gains a settable `.Value`, gated on a writable element (primitive/String/
    // object, a non-null enum as its ordinal; a nullable one bar `Boolean?`/`Char?`/enum). A
    // nullable member is settable too: the write throws when it finds the member absent.
    val isMutableStateFlowProperty: Boolean = propType in MUTABLE_STATE_FLOW_TYPES &&
        isMutableStateFlowElementWritable(flowElementType)
    if (isMutableStateFlowProperty) {
      val slot: MutableStateFlowWriteSlot = mutableStateFlowWriteSlot(flowElementType)
      addFunction(
        FunSpec.builder("export_${prefix}_set_${propName}_value")
          .addAnnotation(cNameAnnotation("${prefix}_set_${propName}_value", ownedBy(prop)))
          .addParameter("handle", cOpaquePointer)
          .addMutableStateFlowWriteSlot(slot)
          .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
          .addCode(
            buildStateFlowSetValuePropertyBody(
              qualifiedName, propCall, slot.assignment, memberNullable,
            ),
            cOpaquePointerVar, nugetHandles,
          )
          .build()
      )
      addStateFlowCompareAndSetPropertyExport(
        prop, qualifiedName, prefix, propName, propCall, flowElementType, memberNullable,
      )
    }
  }

  if (memberNullable) {
    // ADR-067: nullable member -- presence-probe export backing the C# `_has_value` two-call
    // pattern; the getter returns `null` when this is false, else constructs normally. Since
    // 2026-10-09 (ADR-026 amendment) a plain `Flow<T>?` member takes the same probe.
    addFunction(
      FunSpec.builder("export_${prefix}_get_${propName}_has_value")
        .addAnnotation(cNameAnnotation("${prefix}_get_${propName}_has_value", ownedBy(prop)))
        .addParameter("handle", cOpaquePointer)
        .returns(Boolean::class)
        .addCode(buildFlowHasValuePropertyBody(qualifiedName, propCall))
        .build()
    )
  }
}

/**
 * ADR-065: the method half of the same route, `${prefix}_${cname}_collect` and its StateFlow
 * siblings, where `cname` carries the planner's overload number (issue #97) so an arm's overload
 * pair numbers exactly as an ordinary class's does.
 */
internal fun FileSpec.Builder.addFlowMethodExports(
  method: KSFunctionDeclaration,
  qualifiedName: String,
  prefix: String,
  classifier: ForwardBridgeTypeClassifier,
  callableCatalog: ForwardCallablePlanCatalog,
  // ADR-215: the generic class whose own multi-bound `T` a parameter takes, so the export can
  // re-declare it on a trampoline; null for an arm and for every non-generic owner.
  owner: KSClassDeclaration? = null,
  // ADR-230: the static receiver of a member on an owner with no C# instance scope; null for an
  // instance member. The exports then take no `handle`, and a collection no `scopeHandle`.
  static: ForwardStaticFlowCall? = null,
) {
  val methodName: String = method.simpleName.asString()
  // Issue #97: carry the planner's overload number, as the C# side does (ADR-090).
  val cname: String = toCName(methodName) + callableCatalog.overloadSuffix(method)
  // ADR-230: a static member's stem is the planner's, minted beside its owner's sync members.
  val stem: String = static?.stem ?: "${prefix}_$cname"
  val returnType: KSType? = method.returnType?.resolve()?.expandAliases()
  val returnQualified: String? = returnType?.declaration?.qualifiedName?.asString()
  val isStateFlowMethod: Boolean = returnQualified in STATE_FLOW_TYPES
  val flowElementType: KSType? =
    returnType?.arguments?.firstOrNull()?.type?.resolve()?.expandAliases()
  val flowElementQualified: String =
    flowElementType?.declaration?.qualifiedName?.asString() ?: "kotlin.Any"
  // ADR-067 (widened 2026-09-20): nullable ELEMENT threading on both flow shapes, mirroring the
  // property half above, and (2026-10-09) the nullable MEMBER on both shapes too.
  val elementNullable: Boolean = flowElementType.isFlowElementNullable()
  val memberNullable: Boolean = returnType?.isMarkedNullable == true
  // ADR-123: the element-side twin of the parameter lowering below -- a collection element
  // leaves per-element projected, exactly as the ordinary route's collection result does.
  val flowElementCollection: BridgeType.Collection? =
    classifier.legacyFlowElementCollection(returnType)
  // ADR-201 amendment: a Throwable element leaves as its ADR-107 envelope.
  val flowElementEnvelope: Boolean = classifier.legacyFlowElementEnvelope(returnType)

  // ADR-114: a collection parameter is dereferenced and copied out of its wire container
  // eagerly, before `launch`, and the member is called with that local instead of the raw
  // handle. Every other parameter keeps its shipped spelling.
  // ADR-164: defaulted parameters widen and dispatch through `when (mask)`, as on the suspend
  // route.
  val paramShapes: List<ForwardLegacyParameterShape> = classifier.legacyParameterShapes(
    method.parameters, callableCatalog.legacyDefaultFlags(method),
  )
  // ADR-238: a class member extension's receiver is the leading slot of one shared name set, as
  // on the class suspend route; a static owner's receiver crosses on its own slot instead.
  val extensionType: KSType? =
    method.extensionReceiver?.resolve()?.expandAliases()
      ?.takeIf { method.parentDeclaration is KSClassDeclaration }
  val extensionShape: ForwardLegacyParameterShape? =
    extensionType?.let { type -> classifier.legacyParameterShape(type) }
  val declaredNames: List<String> = method.legacyParameterNames()
  val extensionSlot: String? =
    extensionShape?.let {
      val base: String = if (static == null) "receiver" else "extensionReceiver"
      freshName(base, declaredNames.toSet() + "handle")
    }
  val slotNames: List<String> = listOfNotNull(extensionSlot) + declaredNames
  val offset: Int = if (extensionShape == null) 0 else 1
  val names: ForwardLegacyNames = if (extensionShape == null) {
    legacyKotlinNames(method.parameters, paramShapes)
  } else {
    ForwardLegacyNames(slotNames, listOf(extensionShape) + paramShapes)
  }
  // ADR-215: the trampoline (ADR-198) a `T` parameter needs: a trampolined own `T`, or a
  // multi-bound owner `T`, which the erased receiver (`Pride<*>`) cannot be called with.
  val declared: ForwardFlowTrampoline? = flowTrampoline(method, owner, paramShapes)
  // ADR-228: a static value-class receiver's `T` with no erased spelling (`Doze<T : Enum<T>>`)
  // is re-declared on the trampoline too, as the suspend route does, so the receiver reads as `T`.
  val receiverVariable: Pair<String, List<String>>? =
    (static?.receiver as? ForwardStaticSuspendReceiver.Box)
      ?.takeIf { box -> box.trampolineBounds.isNotEmpty() }
      ?.let { box -> box.type.kotlinName to box.trampolineBounds }
  val trampoline: ForwardFlowTrampoline? = when {
    receiverVariable == null -> declared
    declared == null -> ForwardFlowTrampoline(listOf(receiverVariable), emptySet(), null)
    else -> declared.copy(variables = listOf(receiverVariable) + declared.variables)
  }
  names.trampolineVariables = trampoline?.ownerVariables.orEmpty()

  // The whole call on `names.obj`, positional or dispatched; every body below reads it as is.
  // ADR-215: with the member's own type arguments (`<Any?>`), as the suspend route spells them.
  // ADR-230: a static member is called through its owner, or its receiver slot's read.
  val slots: ForwardStaticFlowSlots? = static?.slots(qualifiedName, names, method)
  val callee: String = slots?.callee ?: "${names.obj}."
  // ADR-238: an extension is called through its import alias.
  val called: String = static?.name ?: methodName.kotlinIdentifier()
  val call: String = when {
    method is ForwardStaticFlowGetter -> "$callee$called"
    // ADR-238: a member extension is called on its receiver inside the owner's scope.
    extensionSlot != null -> {
      val extension: String = names.legacyArgument(0, extensionSlot.kotlinIdentifier())
      // A member extension property is read, not called.
      val accessor: ForwardMemberExtensionAccessor? = method as? ForwardMemberExtensionAccessor
      if (accessor != null) {
        val property: String = accessor.propertyName.kotlinIdentifier()
        "${callee.removeSuffix(".")}.run { ($extension).$property }"
      } else {
        val member: String = "$called${method.legacyTypeArguments()}"
        val call: String = names.legacyInvocation("($extension).$member", slotNames, from = 1)
        "${callee.removeSuffix(".")}.run { $call }"
      }
    }
    else -> names.legacyInvocation(
      "$callee$called${method.legacyTypeArguments()}",
      method.legacyParameterNames(),
    )
  }
  val paramPrelude: String = names.legacyPrelude(slotNames, slots?.receiverTake)

  fun FunSpec.Builder.addFlowParameters() {
    if (extensionSlot != null && extensionShape != null && extensionType != null) {
      addLegacySlots(extensionSlot, 0, extensionShape, names) {
        extensionType.legacyScalarTypeName()
      }
    }
    method.parameters.forEachIndexed { declaredIndex, param ->
      val index: Int = declaredIndex + offset
      val shapeIndex: Int = declaredIndex
      val paramName: String = param.name?.asString() ?: "_"
      // ADR-210: a `Flow<T>` parameter's flat thunk and key slots, in the planner's order.
      names.asyncSlots[index]?.let { slots ->
        slots.declared.forEach { slot -> addParameter(slot, names.asyncSlotType(index, slot)) }
        return@forEachIndexed
      }
      // ADR-114: the wire container is a handle to MutableList<Any?>/MutableSet<Any?>, never the
      // declared collection type, so the ABI slot is a COpaquePointer like every other handle.
      // ADR-122: so is a class/object/sealed parameter, which used to declare its real Kotlin
      // type here and cross as a pinned `kref` struct against C#'s `IntPtr` (issue #126).
      // ADR-240: a type riding its ordinary-route wire.
      val wire = paramShapes[shapeIndex] as? ForwardLegacyParameterShape.Wire
      if (wire != null) {
        addLegacyWireParameter(paramName, wire, names.hasValueSlots[index])
        return@forEachIndexed
      }
      if (paramShapes[shapeIndex].isLegacyLowered()) {
        val nullable: Boolean = paramShapes[shapeIndex].isLegacyNullableSlot
        // ADR-164 rule 2: an optional handle's leading `IsSet` slot.
        names.isSetSlots[index]?.let { isSet -> addParameter(isSet, BOOLEAN) }
        addParameter(paramName, cOpaquePointer.copy(nullable = nullable))
        return@forEachIndexed
      }
      val resolved: KSType = param.type.resolve().expandAliases()
      val type: String = resolved.declaration.qualifiedName?.asString()
        ?: resolved.declaration.simpleName.asString()
      addLegacyScalarParameter(
        paramName, paramShapes[shapeIndex], ClassName.bestGuess(type), names.hasValueSlots[index],
        names.isSetSlots[index],
      )
    }
  }

  // ADR-209: a writable `MutableSharedFlow<T>` return is HELD for ADR-071's reason: one acquire,
  // then the acquired flow's own `_collect` and the flow-keyed shared seams.
  if (method.returnsHeldMutableSharedFlow()) {
    val acquireBuilder: FunSpec.Builder = FunSpec
      .builder("export_$stem")
      .addAnnotation(cNameAnnotation(stem, ownedBy(method)))
      .addParameter("handle", cOpaquePointer)
    acquireBuilder.addFlowParameters()
    acquireBuilder
      .returns(cOpaquePointer.copy(nullable = memberNullable))
      .addCode(
        buildSharedFlowAcquireMethodBody(
          qualifiedName, call, paramPrelude, names.obj, memberNullable,
        ),
      )
    addFunction(
      acquireBuilder.build().staticReceived(slots).flowTrampolined(trampoline, qualifiedName),
    )
    addAcquiredFlowCollectExport(method, stem, returnType, classifier)
    addFlowKeyedSharedFlowExports(stem, method, returnType, classifier)
    return
  }

  // ADR-071 (2026-09-11): a `MutableStateFlow<T>`-declared function return is HELD. The call
  // happens exactly once, here, and hands its flow back as that flow's own handle; reads then go
  // through ADR-068's module-wide `nuget_stateflow_collect` / `nuget_stateflow_value` and the write
  // through a flow-handle-keyed `_set_value`. The per-member `_collect` / `_value` are not emitted:
  // they re-invoked the function, so a body that builds a fresh flow per call lost every write.
  if (method.returnsHeldMutableStateFlow()) {
    val acquireBuilder: FunSpec.Builder = FunSpec
      .builder("export_$stem")
      .addAnnotation(cNameAnnotation(stem, ownedBy(method)))
      .addParameter("handle", cOpaquePointer)

    acquireBuilder.addFlowParameters()

    acquireBuilder
      .returns(cOpaquePointer)
      .addCode(
        buildStateFlowAcquireMethodBody(qualifiedName, call, paramPrelude, names.obj)
      )

    addFunction(

      acquireBuilder.build().staticReceived(slots).flowTrampolined(trampoline, qualifiedName),

    )
    addHeldStateFlowSetValueExport(stem, method, flowElementType)
    addHeldStateFlowCompareAndSetExport(stem, method, flowElementType)
    return
  }

  val builder: FunSpec.Builder = FunSpec
    .builder("export_${stem}_collect")
    .addAnnotation(cNameAnnotation("${stem}_collect", ownedBy(method)))
    .addParameter("handle", cOpaquePointer)
    .addParameter(names.scopeHandle, cOpaquePointer)

  builder.addFlowParameters()

  builder
    .addParameter(names.onNext, cOpaquePointer)
    .addParameter(names.onComplete, cOpaquePointer)
    .addParameter(names.onError, cOpaquePointer)
    .addParameter(names.userData, cOpaquePointer)
    .returns(cOpaquePointer)
    .addCode(
      buildFlowMethodCollectBody(
        qualifiedName, call, paramPrelude, flowElementQualified,
        elementNullable, memberNullable, flowElementCollection, names, flowElementEnvelope,
        classifier.legacyFlowElementWire(returnType),
      )
    )
  if (paramShapes.castsGenericBound()) builder.addAnnotation(forwardUncheckedCastSuppression)

  addFunction(builder.build().staticReceived(slots).flowTrampolined(trampoline, qualifiedName))

  // ADR-233 amendment: the re-invoked return's own handle, keyed like the collect, which its C#
  // wrapper mints when it is handed back to Kotlin (a C#-implemented slot or a `var` flow setter).
  if (method.mintsFlowHandle(classifier)) {
    val errorOut: String = freshName("errorOut", method.legacyParameterNames().toMutableSet())
    val mintBuilder: FunSpec.Builder = FunSpec
      .builder("export_${stem}_flow")
      .addAnnotation(cNameAnnotation("${stem}_flow", ownedBy(method)))
      .addParameter("handle", cOpaquePointer)
    mintBuilder.addFlowParameters()
    mintBuilder
      .addParameter(errorOut, cOpaquePointer.copy(nullable = true))
      .returns(cOpaquePointer.copy(nullable = true))
      .addCode("val ${names.obj} = handle.asStableRef<$qualifiedName>().get()\n")
      .addGuardedReturn(
        "($call as Any?)?.let { NugetHandles.retain(it) }", "null", errorOut = errorOut,
        prelude = paramPrelude,
      )
    if (paramShapes.castsGenericBound()) mintBuilder.addAnnotation(forwardUncheckedCastSuppression)
    // ADR-230: a static member mints through its owner, or its receiver slot's read.
    addFunction(
      mintBuilder.build().staticReceived(slots).flowTrampolined(trampoline, qualifiedName),
    )
  }

  // ADR-209: a re-invoked SharedFlow return's `ReplayCache`, keyed like the collect: the owner and
  // the method's own arguments, the method re-run per read.
  if (sharedFlowSurface(returnType) != SharedFlowSurface.NONE) {
    // The error slot moves off a user parameter spelled `errorOut`, as the fixed slots do.
    val errorOut: String = freshName("errorOut", method.legacyParameterNames().toMutableSet())
    val replayBuilder: FunSpec.Builder = FunSpec
      .builder("export_${stem}_replay_cache")
      .addAnnotation(cNameAnnotation("${stem}_replay_cache", ownedBy(method)))
      .addParameter("handle", cOpaquePointer)
    replayBuilder.addFlowParameters()
    val flow: String = if (memberNullable) {
      "($call ?: throw IllegalStateException(\"${methodName} returned null\"))"
    } else {
      call
    }
    replayBuilder
      .addParameter(errorOut, cOpaquePointer.copy(nullable = true))
      .returns(cOpaquePointer.copy(nullable = true))
      .addCode("val ${names.obj} = handle.asStableRef<$qualifiedName>().get()\n")
      .addGuardedReturn(
        classifier.replayCacheExpression(flow, requireNotNull(returnType)), "null",
        errorOut = errorOut, prelude = paramPrelude,
      )
    addFunction(
      replayBuilder.build().staticReceived(slots).flowTrampolined(trampoline, qualifiedName),
    )
  }

  if (isStateFlowMethod) {
    // ADR-065: sibling synchronous `_value` export -- handle + the method's own parameters,
    // no scope/callbacks/errorOut (StateFlow.value cannot throw).
    // ADR-067: a nullable element or nullable member widens the return to `COpaquePointer?` and
    // guards the box with `if (v != null) … else null`.
    val valueBuilder: FunSpec.Builder = FunSpec
      .builder("export_${stem}_value")
      .addAnnotation(cNameAnnotation("${stem}_value", ownedBy(method)))
      .addParameter("handle", cOpaquePointer)

    valueBuilder.addFlowParameters()

    valueBuilder
      .returns(
        if (elementNullable || memberNullable) cOpaquePointer.copy(nullable = true)
        else cOpaquePointer
      )
      .addCode(
        buildStateFlowValueMethodBody(
          qualifiedName, call, paramPrelude, elementNullable, memberNullable,
          flowElementCollection, names.obj, flowElementEnvelope,
          classifier.legacyFlowElementWire(returnType),
        )
      )

    addFunction(

      valueBuilder.build().staticReceived(slots).flowTrampolined(trampoline, qualifiedName),

    )

    // ADR-071 (2026-09-11): the settable half of a function return no longer lands here. A
    // `MutableStateFlow<T>`-declared return is held by handle and returned above, before the
    // `_collect` export is even built; what reaches this point is a read-only `StateFlow<T>`
    // return, which mints nothing per call and keeps its shipped per-member exports.
  }

  if (memberNullable) {
    // ADR-067: nullable member -- presence-probe export backing the C# `_has_value` two-call
    // pattern; the getter returns `null` when this is false, else constructs normally. Since
    // 2026-10-09 (ADR-026 amendment) a plain `Flow<T>?` return takes the same probe.
    val hasValueBuilder: FunSpec.Builder = FunSpec
      .builder("export_${stem}_has_value")
      .addAnnotation(cNameAnnotation("${stem}_has_value", ownedBy(method)))
      .addParameter("handle", cOpaquePointer)

    hasValueBuilder.addFlowParameters()

    hasValueBuilder
      .returns(Boolean::class)
      .addCode(
        buildFlowHasValueMethodBody(qualifiedName, call, paramPrelude, names.obj)
      )

    addFunction(

      hasValueBuilder.build().staticReceived(slots).flowTrampolined(trampoline, qualifiedName),

    )
  }
}

// ADR-067: `?` on the member access when the whole Flow or StateFlow member/return can be null (a
// defensive guard -- the C# side only reaches this after its `_has_value` probe is true, but a
// race should not crash the coroutine); plain `.` (unchanged ADR-065 shape) otherwise.
private fun memberAccessor(receiver: String, memberNullable: Boolean): String =
  if (memberNullable) "$receiver?" else receiver

// ADR-067: the collected/read item expression -- a null-guarded box when the element itself is
// nullable (`StateFlow<T?>` and, since 2026-09-20, `Flow<T?>`), else the original unguarded
// `value as Any` box (ADR-065 unchanged).
// ADR-123: a collection element is boxed per-element projected, so a value class leaves as its
// underlying and an enum as its ordinal, exactly as the ordinary route's collection result does.
// A nullable collection element is projected the same way, behind its null guard.
internal fun itemBoxExpr(
  elementNullable: Boolean,
  collection: BridgeType.Collection?,
  // ADR-201 amendment: a Throwable element leaves as its ADR-107 envelope.
  envelope: Boolean = false,
  // ADR-240: a wire element leaves on its ordinary-route result wire.
  wire: ForwardLegacyFlowElementShape.Wire? = null,
): String = when {
  wire != null && elementNullable ->
    "if (value != null) NugetHandles.retain(${wire.legacyWireBox("value")}) else null"
  wire != null -> "NugetHandles.retain(${wire.legacyWireBox("value")} as Any)"
  envelope && elementNullable ->
    "if (value != null) NugetHandles.retain(buildError(value, ::nugetMappedType)) else null"
  envelope -> "NugetHandles.retain(buildError(value, ::nugetMappedType))"
  collection != null && elementNullable ->
    "if (value != null) NugetHandles.retain(${flowValueExpression("value", collection)}) else null"
  elementNullable -> "if (value != null) NugetHandles.retain(value) else null"
  collection != null -> "NugetHandles.retain(${flowValueExpression("value", collection)} as Any)"
  else -> "NugetHandles.retain(value as Any)"
}

/**
 * ADR-123: one flow emission (or one `.Value` read) projected to what the C# per-element read
 * expects. `collectionResultProjection` returns [invocation] unchanged when no component needs
 * projecting, so a `List<String>` element's emitted Kotlin is byte-identical to the shipped one.
 */
private fun flowValueExpression(invocation: String, collection: BridgeType.Collection?): String =
  if (collection == null) invocation else collectionResultProjection(invocation, collection)

private fun buildFlowCollectBody(
  qualifiedName: String,
  propName: String,
  flowElementQualified: String,
  elementNullable: Boolean = false,
  memberNullable: Boolean = false,
  elementCollection: BridgeType.Collection?,
  envelope: Boolean = false,
  wire: ForwardLegacyFlowElementShape.Wire? = null,
): String = buildString {
  appendLine("val obj = handle.asStableRef<$qualifiedName>().get()")
  // ADR-128: the runtime's `collectForCSharp` owns the three reinterpreted callbacks, the ATOMIC
  // launch and the complete/cancel/error arms. This route keeps the Flow source and the per-item
  // mint -- and the source is read *inside* the body lambda, so a property getter that throws
  // still reaches C# as `onError` instead of escaping the `@CName` export.
  appendLine("val scope = scopeHandle.asStableRef<CoroutineScope>().get()")
  appendLine(
    "return collectForCSharp(scope, onNextPtr, onCompletePtr, onErrorPtr, userData, ::nugetMappedType) { emit ->"
  )
  appendLine("  obj.${memberAccessor(propName, memberNullable)}.collect { value ->")
  appendLine("    val itemRef = ${itemBoxExpr(elementNullable, elementCollection, envelope, wire)}")
  appendLine("    emit(itemRef)")
  appendLine("  }")
  append("}")
}

private fun buildFlowMethodCollectBody(
  qualifiedName: String,
  // The member call on the receiver local (`legacyInvocation`), positional or dispatched.
  call: String,
  // ADR-114: the eager collection copy, emitted before `launch` so the C# side's finally-dispose
  // of the wire handle can never race the coroutine reading it.
  paramPrelude: String,
  flowElementQualified: String,
  elementNullable: Boolean = false,
  memberNullable: Boolean = false,
  elementCollection: BridgeType.Collection?,
  // Every fixed slot and local below is minted apart from the member's own parameter names.
  names: ForwardLegacyNames,
  envelope: Boolean = false,
  wire: ForwardLegacyFlowElementShape.Wire? = null,
): String = buildString {
  val obj: String = names.obj
  val scope: String = names.scope
  val emit: String = names.emit
  appendLine("val $obj = handle.asStableRef<$qualifiedName>().get()")
  // ADR-128: as the property route above, with ADR-114's eager parameter copy still emitted
  // *before* the helper call. The member call itself stays inside the body lambda: a Flow-returning
  // method that throws on the way to its Flow reaches C# as `onError`, which is the shipped
  // behaviour and the reason the helper takes a body rather than a `Flow` argument.
  appendLine("val $scope = ${names.scopeHandle}.asStableRef<CoroutineScope>().get()")
  val launch: String =
    "collectForCSharp($scope, ${names.onNext}, ${names.onComplete}, ${names.onError}, " +
        "${names.userData}, ::nugetMappedType) { $emit ->"
  // ADR-231: a plain callback's key is released when the collection ends, on every arm.
  val collected: String = "${memberAccessor(call, memberNullable)}.collect { value ->\n" +
      "  val itemRef = ${itemBoxExpr(elementNullable, elementCollection, envelope, wire)}\n" +
      "  $emit(itemRef)\n" +
      "}"
  // A prelude that throws reaches C# as `onError`, as a throwing member does.
  appendGuardedLaunch(paramPrelude, launch, collected, names)
}

// ADR-065: the `_value` export body -- boxes `stateFlow.value as Any` into a StableRef, byte-for-
// byte the same shape as a single onNext emission above. No errorOut: StateFlow.value cannot throw.
// ADR-067: a nullable element or nullable member instead reads the value into a local and only
// boxes it when non-null, returning `null` (a widened `COpaquePointer?`) otherwise.
private fun buildStateFlowValuePropertyBody(
  qualifiedName: String,
  propName: String,
  elementNullable: Boolean = false,
  memberNullable: Boolean = false,
  elementCollection: BridgeType.Collection?,
  envelope: Boolean = false,
  // ADR-240: a wire element's `.value` leaves on its result wire.
  wire: ForwardLegacyFlowElementShape.Wire? = null,
): String = buildString {
  appendLine("val obj = handle.asStableRef<$qualifiedName>().get()")
  if (!elementNullable && !memberNullable) {
    val read: String = flowValueExpression("obj.$propName.value", elementCollection)
    val box: String =
      wire?.let { "${it.legacyWireBox(read)} as Any" } ?: stateFlowBox(read, envelope)
    append("return NugetHandles.retain($box)")
  } else {
    appendLine("val v = obj.${memberAccessor(propName, memberNullable)}.value")
    val box: String =
      wire?.legacyWireBox("v") ?: stateFlowNullableBox(envelope, elementCollection)
    append("return if (v != null) NugetHandles.retain($box) else null")
  }
}

private fun buildStateFlowValueMethodBody(
  qualifiedName: String,
  call: String,
  paramPrelude: String,
  elementNullable: Boolean = false,
  memberNullable: Boolean = false,
  elementCollection: BridgeType.Collection?,
  obj: String,
  envelope: Boolean = false,
  wire: ForwardLegacyFlowElementShape.Wire? = null,
): String = buildString {
  appendLine("val $obj = handle.asStableRef<$qualifiedName>().get()")
  append(paramPrelude)
  if (!elementNullable && !memberNullable) {
    val read: String = flowValueExpression("$call.value", elementCollection)
    val box: String =
      wire?.let { "${it.legacyWireBox(read)} as Any" } ?: stateFlowBox(read, envelope)
    append("return NugetHandles.retain($box)")
  } else {
    appendLine("val v = ${memberAccessor(call, memberNullable)}.value")
    val box: String =
      wire?.legacyWireBox("v") ?: stateFlowNullableBox(envelope, elementCollection)
    append("return if (v != null) NugetHandles.retain($box) else null")
  }
}

// ADR-201 amendment: what a `_value` read boxes: the ADR-107 envelope for a Throwable element,
// else the value itself (the shipped `as Any` spelling).
private fun stateFlowBox(read: String, envelope: Boolean): String =
  if (envelope) "buildError($read, ::nugetMappedType)" else "$read as Any"

// A collection element, nullable or under a nullable member, leaves projected as a non-null one.
private fun stateFlowNullableBox(envelope: Boolean, collection: BridgeType.Collection?): String =
  if (envelope) "buildError(v, ::nugetMappedType)" else flowValueExpression("v", collection)

// ADR-067: nullable-member presence probe -- backs the C# `_has_value` two-call pattern. A pure,
// idempotent read of a `val`/getter-backed Flow or StateFlow reference; safe to call before
// subscribing.
private fun buildFlowHasValuePropertyBody(
  qualifiedName: String,
  propName: String,
): String = buildString {
  appendLine("val obj = handle.asStableRef<$qualifiedName>().get()")
  append("return obj.$propName != null")
}

private fun buildFlowHasValueMethodBody(
  qualifiedName: String,
  call: String,
  paramPrelude: String,
  obj: String,
): String = buildString {
  appendLine("val $obj = handle.asStableRef<$qualifiedName>().get()")
  append(paramPrelude)
  append("return $call != null")
}

/**
 * ADR-071: the settable `.Value` write seam's Kotlin parameters (in order, after the receiver
 * handle) and the assignment expression that unwraps them into the element.
 */
internal data class MutableStateFlowWriteSlot(
  val parameters: List<Pair<String, TypeName>>,
  val assignment: String,
)

/**
 * ADR-071: the Kotlin half of the write seam for a (already-[isMutableStateFlowElementWritable])
 * MutableStateFlow<T> element, one arm per [MutableStateFlowElement.Writable]. Primitive/`Char`/
 * `String` cross by value (no conversion, or the one conversion `String` already needs); an enum
 * crosses as its ordinal and is read back with `entries[value]`, byte-for-byte the synchronous
 * enum setter's shape (`ForwardPropertyKotlinEmitter`); an ordinary class/object element crosses
 * as a `COpaquePointer` and is unwrapped via `asStableRef`, the same shape as
 * `ForwardPropertyKotlinEmitter.valueExpression`'s `ObjectHandle` branch. A value class crosses as
 * its underlying and is re-wrapped ([valueClassWriteSlot]).
 *
 * Nullable element write: a `String?` is one nullable slot, an object a nullable pointer unwrapped
 * null-safely, and a scalar the has-value pair `addLegacyScalarParameter` gives every sibling
 * legacy-route slot (`valueHasValue, value`), so a null is never a zero. A nullable enum never
 * reaches here: the gate keeps it read-only.
 */
internal fun mutableStateFlowWriteSlot(elementType: KSType?): MutableStateFlowWriteSlot {
  val declaration = elementType?.expandAliases()?.declaration
  val simpleName: String = declaration?.simpleName?.asString() ?: "Any"
  val nullable: Boolean = elementType?.isMarkedNullable == true
  val element: MutableStateFlowElement.Writable = writableMutableStateFlowElement(elementType)
  return when (element) {
    // ADR-215: the erased box read (`asStableRef<Any>()`), cast to the one bound when there is one;
    // the receiver is the erased owner (`Brook<Any?>`), whose flow takes that type.
    is MutableStateFlowElement.Boxed -> {
      val boxNullable: Boolean = nullable || element.nullable
      MutableStateFlowWriteSlot(
        listOf("value" to cOpaquePointer.copy(nullable = boxNullable)),
        forwardBoundedRead("value", element.bounds, boxNullable),
      )
    }

    is MutableStateFlowElement.Handle -> {
      val unwrap: String = if (nullable) {
        "value?.asStableRef<${element.kotlinType}>()?.get()"
      } else {
        "value.asStableRef<${element.kotlinType}>().get()"
      }
      MutableStateFlowWriteSlot(listOf("value" to cOpaquePointer.copy(nullable = nullable)), unwrap)
    }

    // A nullable enum is the nullable scalar's has-value pair over the ordinal slot, so a null is
    // never ordinal 0; an out-of-range ordinal still throws out of `entries[value]`.
    is MutableStateFlowElement.Enum -> if (nullable) {
      MutableStateFlowWriteSlot(
        listOf("valueHasValue" to BOOLEAN, "value" to INT),
        "if (valueHasValue) ${element.qualifiedName}.entries[value] else null",
      )
    } else {
      MutableStateFlowWriteSlot(listOf("value" to INT), "${element.qualifiedName}.entries[value]")
    }

    MutableStateFlowElement.Scalar -> if (nullable && simpleName != "String") {
      MutableStateFlowWriteSlot(
        listOf("valueHasValue" to BOOLEAN, "value" to ClassName("kotlin", simpleName)),
        "if (valueHasValue) value else null",
      )
    } else {
      MutableStateFlowWriteSlot(
        listOf("value" to ClassName("kotlin", simpleName).copy(nullable = nullable)),
        "value",
      )
    }

    is MutableStateFlowElement.ValueClass -> valueClassWriteSlot(element, nullable)

    // ADR-240: the minted handle, read (a container copied) before the export returns.
    is MutableStateFlowElement.Minted -> MutableStateFlowWriteSlot(
      listOf("value" to cOpaquePointer.copy(nullable = nullable)),
      legacyWireLowering(
        "value", if (nullable) BridgeType.Nullable(element.type) else element.type, hasValue = null,
      ),
    )

    // ADR-240: ticks or text back into the narrow type, as the ordinary setter lowers it.
    is MutableStateFlowElement.Narrow -> {
      val lower: (String) -> String = { wire ->
        when (element.qualifiedName) {
          "kotlin.time.Instant" -> "instantFromDotNetTicks($wire)"
          "kotlin.time.Duration" -> "durationFromDotNetTicks($wire)"
          else -> "kotlin.uuid.Uuid.parse($wire)"
        }
      }
      when {
        element.qualifiedName == "kotlin.uuid.Uuid" -> MutableStateFlowWriteSlot(
          listOf("value" to STRING.copy(nullable = nullable)),
          if (nullable) "value?.let { ${lower("it")} }" else lower("value"),
        )
        nullable -> MutableStateFlowWriteSlot(
          listOf("valueHasValue" to BOOLEAN, "value" to LONG),
          "if (valueHasValue) ${lower("value")} else null",
        )
        else -> MutableStateFlowWriteSlot(listOf("value" to LONG), lower("value"))
      }
    }
  }
}

/**
 * ADR-071 amendment (value-class element write): the Kotlin half, the synchronous value-class
 * setter's re-wrap (`ForwardPropertyKotlinEmitter`, ADR-077): the slot is the underlying's own
 * wire and the assignment rebuilds the value class around it, so its `init` re-runs. A nullable
 * element is null exactly when the underlying slot says so (a null pointer, or the has-value
 * pair's flag).
 */
private fun valueClassWriteSlot(
  element: MutableStateFlowElement.ValueClass,
  nullable: Boolean,
): MutableStateFlowWriteSlot {
  val wrap: (String) -> String = { underlying: String -> "${element.qualifiedName}($underlying)" }
  val hasValuePair: (TypeName, String) -> MutableStateFlowWriteSlot = { wire, unwrapped ->
    MutableStateFlowWriteSlot(
      listOf("valueHasValue" to BOOLEAN, "value" to wire),
      "if (valueHasValue) ${wrap(unwrapped)} else null",
    )
  }
  return when (val underlying: MutableStateFlowElement.Writable = element.underlying) {
    is MutableStateFlowElement.Handle -> if (nullable) {
      MutableStateFlowWriteSlot(
        listOf("value" to cOpaquePointer.copy(nullable = true)),
        "value?.asStableRef<${underlying.kotlinType}>()?.get()?.let { ${wrap("it")} }",
      )
    } else {
      MutableStateFlowWriteSlot(
        listOf("value" to cOpaquePointer),
        wrap("value.asStableRef<${underlying.kotlinType}>().get()"),
      )
    }

    is MutableStateFlowElement.Enum -> if (nullable) {
      hasValuePair(INT, "${underlying.qualifiedName}.entries[value]")
    } else {
      MutableStateFlowWriteSlot(
        listOf("value" to INT),
        wrap("${underlying.qualifiedName}.entries[value]"),
      )
    }

    MutableStateFlowElement.Scalar -> {
      val wire = ClassName("kotlin", element.underlyingSimpleName)
      when {
        element.underlyingSimpleName == "String" -> MutableStateFlowWriteSlot(
          listOf("value" to wire.copy(nullable = nullable)),
          if (nullable) "value?.let { ${wrap("it")} }" else wrap("value"),
        )

        nullable -> hasValuePair(wire, "value")
        else -> MutableStateFlowWriteSlot(listOf("value" to wire), wrap("value"))
      }
    }

    is MutableStateFlowElement.ValueClass ->
      error("value class ${element.qualifiedName} over a value class has no write arm")

    is MutableStateFlowElement.Boxed ->
      error("value class ${element.qualifiedName} over a type parameter has no write arm")

    is MutableStateFlowElement.Narrow, is MutableStateFlowElement.Minted ->
      error("value class ${element.qualifiedName} over a wire type writes as its own box")
  }
}

internal fun FunSpec.Builder.addMutableStateFlowWriteSlot(
  slot: MutableStateFlowWriteSlot,
): FunSpec.Builder = apply {
  slot.parameters.forEach { (name: String, type: TypeName) -> addParameter(name, type) }
}

/**
 * The element of a held `MutableStateFlow<T>` as the flow-keyed write exports read the flow at
 * (`MutableStateFlow<kotlin.Int?>`, `MutableStateFlow<pkg.Box<kotlin.String>>`): the one
 * spelling the write slot's handle arm uses ([MutableStateFlowElement.Handle.kotlinType]), with
 * the element's own nullability.
 */
private fun heldStateFlowElementSpelling(elementType: KSType?): String =
  elementType?.expandAliases()?.forwardKotlinArgumentSpelling() ?: "kotlin.Any"

/**
 * ADR-071 (2026-09-11): the held route's flow-handle-keyed `${stem}_set_value(flowHandle, value,
 * errorOut)` export. Shared by the held function-return route and the suspend route that awaits
 * a `MutableStateFlow<T>`, both of which hand C# the flow's own handle.
 */
internal fun FileSpec.Builder.addHeldStateFlowSetValueExport(
  stem: String,
  owner: KSDeclaration,
  elementType: KSType?,
) {
  val elementQualified: String = heldStateFlowElementSpelling(elementType)
  val slot: MutableStateFlowWriteSlot = mutableStateFlowWriteSlot(elementType)
  addFunction(
    FunSpec.builder("export_${stem}_set_value")
      .addAnnotation(cNameAnnotation("${stem}_set_value", ownedBy(owner)))
      // The owner handle and the method's own parameters are gone: the write is keyed on the flow
      // the call already handed out, which is the whole point of holding it.
      .addParameter("flowHandle", cOpaquePointer)
      .addMutableStateFlowWriteSlot(slot)
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .addCode(
        buildStateFlowHandleSetValueBody(elementQualified, slot.assignment),
        cOpaquePointerVar,
        nugetHandles,
      )
      .build()
  )
}

// ADR-071: the `_set_value` export body -- writes `value` (already unwrapped by [assignment]) into
// the underlying MutableStateFlow's `.value`. MutableStateFlow.value's setter conflates by
// `Any.equals` on the PREVIOUS value (kotlinx.coroutines StateFlow.kt), so a throwing `equals`
// (or a throwing object `equals`/handle dereference) propagates out and is wrapped via `errorOut`,
// the same ADR-030 shape every ordinary `var` property setter already carries.
// Nullable member write: a member found absent throws into the same catch, so it surfaces in C#
// as a `KotlinException` instead of a silent no-op (the C# getter answers null before then).
private fun buildStateFlowSetValuePropertyBody(
  qualifiedName: String,
  propName: String,
  assignment: String,
  memberNullable: Boolean,
): String = buildString {
  val member: String = "handle.asStableRef<$qualifiedName>().get().$propName"
  appendLine("try {")
  if (memberNullable) {
    val name: String = propName.removeSurrounding("`")
    appendLine("  ($member ?: throw IllegalStateException(\"$name is null\")).value = $assignment")
  } else {
    appendLine("  $member.value = $assignment")
  }
  appendLine("} catch (e: Throwable) {")
  appendLine("  if (errorOut != null) {")
  appendLine("    errorOut.reinterpret<%T>().pointed.value = %T.retain(")
  appendLine("      buildError(e, ::nugetMappedType)")
  appendLine("    )")
  appendLine("  }")
  append("}")
}

/**
 * ADR-071 (2026-09-11): the held route's acquire body. The function is invoked exactly once per
 * C# call and its flow is handed back as that flow's own handle, minted through the generated
 * `NugetHandles` table (never a bare `StableRef.create`, which would leave ADR-120's live-handle
 * accounting blind to it). The C# wrapper owns that handle and frees it in `Dispose()`.
 */
private fun buildStateFlowAcquireMethodBody(
  qualifiedName: String,
  call: String,
  paramPrelude: String,
  obj: String,
): String = buildString {
  // ADR-202: the held flow is read through the runtime-owned `nuget_stateflow_collect`.
  appendLine(INSTALL_MODULE_MAPPED_TYPE)
  appendLine("val $obj = handle.asStableRef<$qualifiedName>().get()")
  append(paramPrelude)
  append("return NugetHandles.retain($call as Any)")
}

/**
 * ADR-071 (2026-09-11): the held route's write body. Keyed on the flow handle the acquire export
 * handed out, so the write lands in the flow the caller holds however the function body behaves;
 * the shipped shape re-invoked the function here and lost the write when the body built a fresh
 * flow. `MutableStateFlow.value`'s setter conflates by `Any.equals` on the PREVIOUS value
 * (kotlinx.coroutines StateFlow.kt), so a throwing `equals` still propagates through `errorOut`,
 * the same ADR-030 shape the property half carries.
 */
private fun buildStateFlowHandleSetValueBody(
  flowElementQualified: String,
  assignment: String,
): String = buildString {
  appendLine("try {")
  appendLine(
    "  flowHandle.asStableRef<kotlinx.coroutines.flow.MutableStateFlow<" +
        "$flowElementQualified>>().get().value = $assignment"
  )
  appendLine("} catch (e: Throwable) {")
  appendLine("  if (errorOut != null) {")
  appendLine("    errorOut.reinterpret<%T>().pointed.value = %T.retain(")
  appendLine("      buildError(e, ::nugetMappedType)")
  appendLine("    )")
  appendLine("  }")
  append("}")
}

/**
 * ADR-071 Alternative 4: [this] write slot re-labelled from `value` to [stem], so a
 * `compareAndSet(expect, update)` export crosses each of its two parameters through the setter's
 * own slot (has-value pair, nullable pointer and all) without restating its marshalling.
 */
private fun MutableStateFlowWriteSlot.relabelled(stem: String): MutableStateFlowWriteSlot {
  val name = Regex("""(?<![.\w])value(HasValue)?\b""")
  return MutableStateFlowWriteSlot(
    parameters = parameters.map { (param: String, type: TypeName) ->
      name.replace(param) { "$stem${it.groupValues[1]}" } to type
    },
    assignment = name.replace(assignment) { "$stem${it.groupValues[1]}" },
  )
}

/** ADR-071 Alternative 4: the `expect` slot, the `update` slot, in export order. */
private fun mutableStateFlowCompareAndSetSlots(
  elementType: KSType?,
): Pair<MutableStateFlowWriteSlot, MutableStateFlowWriteSlot> {
  val slot: MutableStateFlowWriteSlot = mutableStateFlowWriteSlot(elementType)
  return slot.relabelled("expect") to slot.relabelled("update")
}

/**
 * ADR-071 Alternative 4: the property route's owner-keyed
 * `${prefix}_compare_and_set_${propName}_value(handle, expect, update, errorOut): Boolean`, the
 * `_set_value` sibling with two write slots. `compareAndSet` conflates by the previous value's
 * `equals` exactly like the setter, so a throw lands in `errorOut` and returns `false`, which the
 * C# side never reads as a missed swap (`NugetErrorNative.Check` throws first).
 */
private fun FileSpec.Builder.addStateFlowCompareAndSetPropertyExport(
  prop: KSPropertyDeclaration,
  qualifiedName: String,
  prefix: String,
  propName: String,
  propCall: String,
  elementType: KSType?,
  memberNullable: Boolean,
) {
  val (expect: MutableStateFlowWriteSlot, update: MutableStateFlowWriteSlot) =
    mutableStateFlowCompareAndSetSlots(elementType)
  val holder: String = "handle.asStableRef<$qualifiedName>().get().$propCall"
  val receiver: String = if (memberNullable) {
    val name: String = propCall.removeSurrounding("`")
    "($holder ?: throw IllegalStateException(\"$name is null\"))"
  } else {
    holder
  }
  addFunction(
    FunSpec.builder("export_${prefix}_compare_and_set_${propName}_value")
      .addAnnotation(
        cNameAnnotation("${prefix}_compare_and_set_${propName}_value", ownedBy(prop)),
      )
      .addParameter("handle", cOpaquePointer)
      .addMutableStateFlowWriteSlot(expect)
      .addMutableStateFlowWriteSlot(update)
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .returns(BOOLEAN)
      .addCode(
        buildStateFlowCompareAndSetBody(
          "$receiver.compareAndSet(${expect.assignment}, ${update.assignment})",
        ),
        cOpaquePointerVar,
        nugetHandles,
      )
      .build()
  )
}

/**
 * ADR-071 Alternative 4: the held route's flow-keyed `${stem}_compare_and_set(flowHandle, expect,
 * update, errorOut): Boolean`, beside [addHeldStateFlowSetValueExport] on every route that calls
 * it (the held function return and the awaited suspend return). [stem] already carries the
 * overload suffix, so two overloads never share one C symbol.
 */
internal fun FileSpec.Builder.addHeldStateFlowCompareAndSetExport(
  stem: String,
  owner: KSDeclaration,
  elementType: KSType?,
) {
  val elementQualified: String = heldStateFlowElementSpelling(elementType)
  val (expect: MutableStateFlowWriteSlot, update: MutableStateFlowWriteSlot) =
    mutableStateFlowCompareAndSetSlots(elementType)
  val flow: String =
    "flowHandle.asStableRef<kotlinx.coroutines.flow.MutableStateFlow<$elementQualified>>().get()"
  addFunction(
    FunSpec.builder("export_${stem}_compare_and_set")
      .addAnnotation(cNameAnnotation("${stem}_compare_and_set", ownedBy(owner)))
      .addParameter("flowHandle", cOpaquePointer)
      .addMutableStateFlowWriteSlot(expect)
      .addMutableStateFlowWriteSlot(update)
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .returns(BOOLEAN)
      .addCode(
        buildStateFlowCompareAndSetBody(
          "$flow.compareAndSet(${expect.assignment}, ${update.assignment})",
        ),
        cOpaquePointerVar,
        nugetHandles,
      )
      .build()
  )
}

// ADR-071 Alternative 4: `return try { <cas> } catch { errorOut; false }`, the `_has_value`-style
// Boolean shape with the setter's ADR-030 error slot.
private fun buildStateFlowCompareAndSetBody(compareAndSet: String): String = buildString {
  appendLine("return try {")
  appendLine("  $compareAndSet")
  appendLine("} catch (e: Throwable) {")
  appendLine("  if (errorOut != null) {")
  appendLine("    errorOut.reinterpret<%T>().pointed.value = %T.retain(")
  appendLine("      buildError(e, ::nugetMappedType)")
  appendLine("    )")
  appendLine("  }")
  appendLine("  false")
  append("}")
}

/**
 * ADR-215: whether a Flow element boxes through the null-guarded arm. An unconstrained `T` (and
 * any `T` whose every bound is nullable) is nullable without a `?`, so `Hot<string?>` emitting
 * null used to throw out of `retain(value as Any)` and end the stream in `onError`.
 */
internal fun KSType?.isFlowElementNullable(): Boolean {
  // ADR-237: no element type is a star projection (`Flow<*>`), whose element is `Any?`.
  if (this == null) return true
  if (isMarkedNullable) return true
  val parameter: KSTypeParameter = declaration as? KSTypeParameter ?: return false
  return parameter.hasNullableBound()
}

/**
 * ADR-215: the ADR-198 trampoline a Flow export wraps its body in. [variables] are re-declared
 * with their bounds; [ownerVariables] are the multi-bound owner parameters among them, for which
 * the receiver is read as [typedReceiver] (`Pride<T>`) instead of the star-projected `Pride<*>`.
 */
internal data class ForwardFlowTrampoline(
  val variables: List<Pair<String, List<String>>>,
  val ownerVariables: Set<String>,
  val typedReceiver: String?,
)

internal fun flowTrampoline(
  method: KSFunctionDeclaration,
  owner: KSClassDeclaration?,
  shapes: List<ForwardLegacyParameterShape>,
): ForwardFlowTrampoline? {
  val boxed: Set<String> = shapes.filterIsInstance<ForwardLegacyParameterShape.Boxed>()
    .map { shape -> shape.type.kotlinName }
    .toSet() +
    // ADR-215 lane C: an owner parameter a suspend lambda or `Flow` names is re-declared too.
    shapes.filterIsInstance<ForwardLegacyParameterShape.Async>()
      .flatMap { shape -> shape.type.asyncTypeParameterNames() }
  val own: List<Pair<String, List<String>>> = method.forwardMethodTypeParameters()
    .filter { parameter -> parameter.trampolineBounds.isNotEmpty() }
    .map { parameter -> parameter.kotlinName to parameter.trampolineBounds }
  val generic: ForwardGenericOwner? = owner?.forwardGenericOwner()
  val ownerParameters = generic?.typeParameters.orEmpty()
    .filter { parameter -> parameter.erased == null && parameter.kotlinName in boxed }
  if (own.isEmpty() && ownerParameters.isEmpty()) return null
  val ownerNames: Set<String> = ownerParameters.map { parameter -> parameter.kotlinName }.toSet()
  val typedReceiver: String? = if (generic == null || ownerNames.isEmpty()) {
    null
  } else {
    generic.applied(
      generic.typeParameters.joinToString(", ") { parameter ->
        if (parameter.kotlinName in ownerNames) parameter.kotlinName else parameter.erased ?: "*"
      },
    )
  }
  return ForwardFlowTrampoline(
    variables = ownerParameters.map { parameter -> parameter.kotlinName to parameter.bounds } + own,
    ownerVariables = ownerNames,
    typedReceiver = typedReceiver,
  )
}

/**
 * ADR-215: [this] export inside [trampoline], its receiver read typed when an owner parameter
 * is re-declared (a cast: `asStableRef` is reified, and a type variable is not).
 */
internal fun FunSpec.flowTrampolined(
  trampoline: ForwardFlowTrampoline?,
  qualifiedName: String,
): FunSpec {
  if (trampoline == null) return this
  val typed: String? = trampoline.typedReceiver
  val spec: FunSpec = if (typed == null) {
    this
  } else {
    val text: String = body.toString().replace(
      "handle.asStableRef<$qualifiedName>().get()",
      "(handle.asStableRef<Any>().get() as $typed)",
    )
    toBuilder().clearBody().addCode(CodeBlock.of("%L", text)).build()
  }
  return spec.trampolined(trampoline.variables)
}

/** ADR-215: whether a boxed `T`'s checked cast names a generic bound (`Comparable<Any?>`). */
private fun List<ForwardLegacyParameterShape>.castsGenericBound(): Boolean =
  filterIsInstance<ForwardLegacyParameterShape.Boxed>()
    .any { shape -> !shape.type.trampolined && shape.type.legacyBounds().any { '<' in it } }

/**
 * ADR-233: a public `var` of any flow (`Flow`, `StateFlow`, `SharedFlow` and the mutable forms)
 * takes a setter, on any owner: generic, sealed base or sealed arm. C# hands the Kotlin flow its
 * `KotlinFlow<T>` wraps, or mints for a member's flow; a cold flow made in C# crosses through
 * [flowSetterSource]'s seam.
 */
internal fun KSPropertyDeclaration.takesFlowSetter(): Boolean {
  val owner: KSClassDeclaration = parentDeclaration as? KSClassDeclaration ?: return false
  // ADR-230: an object, a companion and an enum serve their flows on the static route, which
  // binds the setter itself ([hasPublicFlowSetter]); a value class binds every property get-only.
  // A sealed `object` arm is the arm route's, through its singleton's handle, like any arm.
  val static: Boolean = owner.classKind == ClassKind.OBJECT && !owner.isSealedArm()
  if (static || owner.classKind == ClassKind.ENUM_CLASS) return false
  if (Modifier.VALUE in owner.modifiers || Modifier.INLINE in owner.modifiers) return false
  return hasPublicFlowSetter()
}

/**
 * ADR-233: a public `var` of any flow type, whatever its owner. The instance route reads it
 * through [takesFlowSetter]; ADR-230's static route reads it directly, for a top-level property,
 * an object's, a companion's and an enum body's.
 */
internal fun KSPropertyDeclaration.hasPublicFlowSetter(): Boolean {
  val flow: String? = type.resolve().expandAliases().declaration.qualifiedName?.asString()
  val hidden: Set<Modifier> = setOf(
    Modifier.PRIVATE,
    Modifier.INTERNAL,
    Modifier.PROTECTED,
  )
  return isMutable && setter?.modifiers.orEmpty().none { modifier -> modifier in hidden } &&
    (flow in FLOW_TYPES || flow in STATE_FLOW_TYPES)
}

/**
 * ADR-230 amendment: a static flow `var`'s setter, the instance one's ([addFlowPropertyExports])
 * over the static route's receiver: no `handle`, an enum body's ordinal first, and the owner
 * qualifying the assignment (`pkg.Kennel.source = ...`). [export] is the position's `_set_<p>`;
 * a cold flow also takes a C#-made one on `[export]_source`, through ADR-210's seam. Each carries
 * ADR-030's error slot, as the static getter's `_flow` mint does: the assignment can run an
 * object's or a file's initialiser.
 */
internal fun FileSpec.Builder.addStaticFlowSetterExports(
  prop: KSPropertyDeclaration,
  export: String,
  call: ForwardStaticFlowCall,
  classifier: ForwardBridgeTypeClassifier,
) {
  val type: KSType = prop.type.resolve().expandAliases()
  val flowType: String = type.forwardKotlinDeclaredSpelling()
  val read: String = if (type.isMarkedNullable) {
    "value?.asStableRef<Any>()?.get() as $flowType"
  } else {
    "value!!.asStableRef<Any>().get() as $flowType"
  }
  // An enum body's member is the one owner here with a receiver slot: its ordinal.
  val receiver: ForwardStaticSuspendReceiver.Enum? = when (val slot = call.receiver) {
    null -> null
    is ForwardStaticSuspendReceiver.Enum -> slot
    else -> error("ADR-230: no static flow setter binds over a ${slot::class.simpleName} receiver")
  }
  val receiverRead: String = receiver
    ?.let { enum -> "${enum.kotlinType}.entries[receiver]" }
    .orEmpty()
  val target: String = call.qualifier(receiverRead) + prop.simpleName.asString().kotlinIdentifier()

  // The flow is read before the owner is: a C#-made one's holder takes its key first, so an
  // initialiser that throws on the assignment still leaves the key to the holder's release.
  fun guarded(flow: String): CodeBlock = CodeBlock.of(
    buildString {
      appendLine("try {")
      appendLine("  val nugetFlow = %L")
      appendLine("  $target = nugetFlow")
      appendLine("} catch (e: Throwable) {")
      appendLine("  if (errorOut != null) {")
      appendLine("    errorOut.reinterpret<%T>().pointed.value = %T.retain(")
      appendLine("      buildError(e, ::nugetMappedType)")
      appendLine("    )")
      appendLine("  }")
      appendLine("}")
    },
    flow,
    cOpaquePointerVar,
    nugetHandles,
  )

  val setter: FunSpec.Builder = FunSpec.builder("export_$export")
    .addAnnotation(cNameAnnotation(export, ownedBy(prop)))
  if (receiver != null) setter.addParameter("receiver", INT)
  addFunction(
    setter
      .addParameter("value", cOpaquePointer.copy(nullable = true))
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .addCode(guarded(read))
      .build(),
  )

  // ADR-233 amendment: a flow made in C# wraps no Kotlin flow, so a cold `var` takes it through
  // ADR-210's `flowForKotlin` seam instead, one `GetAsyncEnumerator` per Kotlin `collect`.
  val source: BridgeType.FlowSource = classifier.flowSourceOrNull(type.makeNotNullable()) ?: return
  val taken: MutableSet<String> = mutableSetOf("receiver", "errorOut")
  val slots: ForwardAsyncSlots = mintAsyncSlots(listOf("value" to ForwardAsyncKind.FLOW)) { base ->
    freshName(base, taken).also { taken += it }
  }.single()!!
  val sourced: FunSpec.Builder = FunSpec.builder("export_${export}_source")
    .addAnnotation(cNameAnnotation("${export}_source", ownedBy(prop)))
  if (receiver != null) sourced.addParameter("receiver", INT)
  slots.declared.forEach { slot -> sourced.addParameter(slot, cOpaquePointer) }
  addFunction(
    sourced
      .addParameter("errorOut", cOpaquePointer.copy(nullable = true))
      .addCode(guarded(flowSourceExpression("value", source, slots)))
      .build(),
  )
}

/**
 * ADR-233 amendment: whether a re-invoked flow method return has a `_flow` export its C# wrapper
 * mints a Kotlin handle through. Not for a held return (it owns its handle already) nor for a
 * method taking an ADR-210 asynchronous parameter, whose keys belong to one call. One predicate
 * for both halves.
 */
internal fun KSFunctionDeclaration.mintsFlowHandle(classifier: ForwardBridgeTypeClassifier): Boolean {
  if (returnsHeldMutableStateFlow() || returnsHeldMutableSharedFlow()) return false
  if (modifiers.contains(Modifier.SUSPEND)) return false
  return parameters.none { parameter ->
    classifier.classifyParameter(parameter.type.resolve()).asyncKind() != null
  }
}

/**
 * ADR-233 amendment: the [BridgeType.FlowSource] a cold `Flow` `var` takes a C#-made flow through,
 * or null for a hot flow (C# has nothing to make one from but `Create`, which owns its Kotlin flow)
 * and for an element ADR-210's seam does not read. One predicate for both halves.
 */
internal fun KSPropertyDeclaration.flowSetterSource(
  classifier: ForwardBridgeTypeClassifier,
): BridgeType.FlowSource? {
  if (!takesFlowSetter()) return null
  return classifier.flowSourceOrNull(type.resolve().expandAliases().makeNotNullable())
}
