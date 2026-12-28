package io.github.xxfast.kotlin.native.nuget.processor.forward

import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.getDeclaredProperties
import io.github.xxfast.kotlin.native.nuget.processor.ExpectIndex
import io.github.xxfast.kotlin.native.nuget.processor.ForwardSymbolTable
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeArgument
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Variance
import io.github.xxfast.kotlin.native.nuget.processor.cir.FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.LAMBDA_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.MUTABLE_STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.PLAIN_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.STATE_FLOW_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.SUSPEND_LAMBDA_TYPES
import io.github.xxfast.kotlin.native.nuget.processor.cir.expandAliases
import io.github.xxfast.kotlin.native.nuget.processor.cir.extensionNamespace
import io.github.xxfast.kotlin.native.nuget.processor.cir.mapPackageToNamespace
import io.github.xxfast.kotlin.native.nuget.processor.cir.nestedCsName
import io.github.xxfast.kotlin.native.nuget.processor.cir.nestedInterfaceCsName

/** The declarations whose StableRef handles are part of this forward export set. */
internal data class ForwardBridgeTypeContext(
  val exportedObjectHandles: Set<String>,
  /** The value classes the renderer declares as a C# `readonly record struct`, which since ADR-134
   *  includes the nested ones under an admitted owner. Its own set rather than a widening of
   *  [exportedObjectHandles]: that set answers "does this type have a StableRef handle", and it is
   *  read by `forwardSuperClass` and the legacy `csTypeArguments` route, neither of which may start
   *  seeing a struct. */
  val exportedValueClasses: Set<String> = emptySet(),
  val rootPackage: String = "",
  val rootNamespace: String = "",
  /** ADR-074 Decision 2: `actual typealias` targets, keyed by the `expect` class's qualified name.
   *  A type reference to such a name resolves to the `expect` class declaration itself, never to
   *  the alias (spike finding 8), so the classifier must redirect by name before it ever reaches
   *  the [exportedObjectHandles] membership check. */
  val actualTypeAliasTargets: Map<String, KSClassDeclaration> = emptyMap(),
  /** ADR-088: the plugin's `bound-types.json`, keyed by the generated stub's Kotlin FQCN. The
   *  forward pipeline cannot derive a bound interface's original C# spelling from anything else
   *  it holds: `nuget.boundPackages` is a flat package list, and the namespace-alias map that
   *  produced the Kotlin package is not invertible. */
  val boundInterfaces: Map<String, ForwardBoundInterface> = emptyMap(),
  /** ADR-066's reachability closure keeps why it refused each discovered dependency declaration;
   *  the classifier only sees "not in [exportedObjectHandles], and no containing file", which
   *  cannot tell an `exclude(...)` apart from a missing `include(...)`. */
  val refusedDependencyTypes: Map<String, ForwardAdmissionRefusal> = emptyMap(),
  /** ADR-115 amendment: the `@RequiresOptIn` marker FQNs `publish { exportMarkers(...) }` waives.
   *  Carried here rather than read from a process-global set so two publishers in one Gradle
   *  daemon cannot see each other's list (the ADR-054 lesson). */
  val exportMarkers: Set<String> = emptySet(),
  /** ADR-222: names a generic interface's `NugetBridge` entry, the bridge planner's own rule. */
  val symbols: ForwardSymbolTable? = null,
  /** ADR-245 decision 1: the plugin's `kotlin-winrt` name table (`nuget.winrtNames`), keyed by
   *  Kotlin FQN. Null for every module that does not resolve `kotlin-winrt`, which then recognises
   *  no WinRT type at all: its output is what it was before slice 4. */
  val winrtNames: Map<String, WinRTName>? = null,
  /** ADR-246: `nuget.winrtSuperset`, on for every target of a module that has a name table on one. */
  val winrtSuperset: Boolean = false,
  /** ADR-246 decision 6: the WinRT namespaces whose C# projection package the build declares
   *  (`nuget.winrtProjections`), each spelled like a Windows SDK type. Empty declares none. */
  val winrtProjections: Set<String> = emptySet(),
  /** ADR-074: the `expect` half of every `actual`, the only one that states a parameter default. */
  val expects: ExpectIndex = ExpectIndex(),
)

/**
 * Classifies resolved, alias-expanded KSP types once, before planning decides how they move over
 * the ABI. The classifier is intentionally strict: an ordinary class is a handle only when its
 * declaration is in the export set, and every collection must retain all of its type arguments.
 */
internal class ForwardBridgeTypeClassifier(
  private val context: ForwardBridgeTypeContext,
) {
  /**
   * The export set, exposed so the planners can answer `forwardSuperClass(exportedTypes)` (ADR-101
   * amendment) with the same membership test this classifier uses for a handle. Identical, bucket
   * for bucket, to `CirClassTranslator`'s `exportedTypes`, which is how the translator and both
   * planners cannot disagree about whether a class has a forward base class.
   */
  internal val exportedObjectHandles: Set<String> get() = context.exportedObjectHandles

  /** ADR-115 amendment: exposed for the same reason [exportedObjectHandles] is. The planners and
   *  the legacy export arms hold this classifier, not the [ForwardBridgeTypeContext], and every
   *  opt-in marker read has to consult the identical waiver list this classifier does. */
  internal val exportMarkers: Set<String> get() = context.exportMarkers

  /**
   * ADR-199: every closed generic sealed instantiation (ADR-208: and every closed instantiation of
   * an exported generic class) classified at a position, by C# spelling
   * (`TestLibrary.Outcome.Outcome<int>`, no `global::`), each with the expression body that reads
   * it from a `NugetKotlinHandle handle`. One static `NugetMarshal.Factories` entry each, so an
   * erased read (`List<Outcome<Int>>`) finds its key.
   */
  internal val closedInstantiations: MutableMap<String, String> = sortedMapOf()

  /**
   * ADR-208 part E: every closed `Flow<E>` / `StateFlow<E>` classified as a type argument of an
   * exported generic class, by its C# spelling (`global::Root.KotlinFlow<int>`). Each gets one
   * generated handle-keyed collect export and one `NugetMarshal.Factories` line.
   */
  internal val closedFlowArguments: MutableMap<String, ForwardFlowArgument> = sortedMapOf()

  /**
   * ADR-210: every suspend lambda parameter shape [asyncCallbackOrNull] minted. The generated
   * Kotlin file reads it to decide whether the holder class and its imports are needed.
   */
  internal val asyncCallbacks: MutableSet<BridgeType.AsyncCallback> = linkedSetOf()

  /** ADR-210: every `Flow<T>` parameter shape [flowSourceOrNull] minted, read the same way. */
  internal val flowSources: MutableSet<BridgeType.FlowSource> = linkedSetOf()

  /**
   * ADR-239: every closed collection a lambda type argument or a callback result carries, so the
   * C# half renders its `NugetMarshal` read and write table entries. Recorded at classification,
   * which every route (the plan, the legacy callback routes, the bridge) goes through.
   */
  internal val boxedCollections: MutableSet<BridgeType.Collection> = linkedSetOf()

  /** ADR-239: whether a `Throwable` crosses an erased position (the two throwable exports). */
  internal var boxesThrowable: Boolean = false
    private set

  /**
   * ADR-239: the simple names two bound C# interfaces share ([boundNamesakes]), over every bound
   * interface this classifier can mint. Complete before the first type is classified, which is
   * what the async End thunk names need: they are rendered mid-translation.
   */
  internal val boundAsyncEndNamesakes: Set<String> by lazy {
    // ADR-245: and every WinRT type the name table can resolve, which crosses on the COM wire
    // through the same End thunks (`Windows.Media` and `Windows.Media.PlayTo` share a name).
    val winrt: List<String> = context.winrtNames?.values?.map { name -> name.name }.orEmpty()
    boundNamesakes(context.boundInterfaces.values.map { bound -> bound.csharpName } + winrt)
  }

  /** ADR-239: every bound C# interface a callback component or lambda type argument carries. */
  internal val boundInterfaces: MutableSet<BridgeType.BoundInterface> = linkedSetOf()

  /** ADR-245: every bound wire a classified type carries, for the Kotlin imports its spellings
   *  call ([kotlinImports]). */
  internal val classifiedWires: MutableSet<BoundWire> = linkedSetOf()

  /** ADR-245 decision 12: the C# spelling of every WinRT type classified onto the COM wire, which
   *  the C# post-pass marks experimental and gates wherever a member names one. */
  internal val winrtSpellings: MutableSet<String> = linkedSetOf()

  /** ADR-245 decision 5: every WinRT type classified onto the COM wire, which an `Any` position
   *  may carry: registered before an untyped adoption, and a mapped one matched by type. */
  internal val winrtTypes: MutableSet<BridgeType.BoundInterface> = linkedSetOf()

  /** ADR-245 decision 7: every `kotlin-winrt` enum or struct classified, each with its box and
   *  unbox exports and its gated erased rows. */
  internal val winrtValues: MutableSet<BridgeType.ValueClass> = linkedSetOf()

  /**
   * ADR-245 decision 1: every `kotlin-winrt` type whose name-table row disagrees with its own
   * `guidSignature`, by Kotlin FQN, to the table's name and the signature's. A stale or foreign
   * table would spell a C# type that is not the object's, so the processor fails the build on any.
   */
  internal val winrtNameMismatches: MutableMap<String, Pair<String, String>> = sortedMapOf()

  /**
   * ADR-239: whether any callback component boxes a `ByteArray`, so `NugetMarshal` must render its
   * `byte[]` read and write (`ReadBytes` / `CreateBytes` exist only in a file that needs them).
   */
  internal var boxesBytes: Boolean = false
    private set

  /**
   * ADR-245: an interface-bridge slot boxes its value through `NugetMarshal.Wrap<T>` /
   * `FromHandle<T>` too, so a bound interface it carries needs the same box and unbox a lambda's
   * does, whether or not any lambda in the module mentions it.
   */
  internal fun recordSlotBoxed(type: BridgeType) {
    boundInterfaces += type.boundInterfaceComponents()
  }

  private fun recordBoxed(types: List<BridgeType>) {
    types.forEach { type ->
      boxedCollections += type.boxedCollections()
      boundInterfaces += type.boundInterfaceComponents()
    }
    if (types.any { type -> type.boxesBytes() }) boxesBytes = true
    if (types.any { type -> type.boxesThrowable() }) boxesThrowable = true
  }

  /**
   * ADR-215 lane C: the first legacy-route member whose `Flow<T>` element, `suspend` lambda
   * result or listener property hands a box INTO Kotlin, the owner of `<lib>__retain_handle` when no plan is.
   */
  internal var boxedAsyncHost: KSFunctionDeclaration? = null

  /**
   * ADR-208 part E: every declared `MutableStateFlow<E>` type argument, by its Kotlin spelling,
   * with the generic class first seen holding it. It binds as a read-only `KotlinStateFlow<E>`
   * (ADR-071's write seam is keyed on a member), so its dropped setter is named once.
   */
  internal val readOnlyMutableStateFlowArguments: MutableMap<String, KSClassDeclaration> =
    sortedMapOf()

  /** The root C# namespace, where the `KotlinFlow<T>` holders are declared; empty when none. */
  internal val rootNamespace: String get() = context.rootNamespace

  /**
   * The C# namespace [declaration] is rendered into, by the same mapping [interfaceType] qualifies
   * with; null when there is no root namespace to qualify against. Exposed for the base-list
   * spellings, which name a type bare only when it shares the referencing type's namespace.
   */
  internal fun csharpNamespaceOf(declaration: KSDeclaration): String? {
    if (context.rootNamespace.isEmpty()) return null
    return mapPackageToNamespace(
      declaration.packageName.asString(),
      context.rootPackage,
      context.rootNamespace,
    )
  }

  /**
   * ADR-188 amendment: the namespace an extension on [receiver] declared by [declaring] lands in,
   * by the translator's own ADR-126 rule ([extensionNamespace]) over the identical export set.
   */
  internal fun extensionNamespaceOf(receiver: KSDeclaration, declaring: KSDeclaration): String =
    extensionNamespace(receiver, declaring, context.exportedObjectHandles) { pkg ->
      mapPackageToNamespace(pkg, context.rootPackage, context.rootNamespace)
    }

  fun classify(type: KSType): BridgeType {
    val expanded: KSType = type.expandAliases()
    val classified: BridgeType = classifyNonNullable(expanded)
    // Since the ADR-018 amendment `expandAliases()` carries an alias use site's `?` itself, so the
    // expanded side alone is sufficient; the unexpanded read is kept as a belt-and-braces OR.
    val isNullable: Boolean = type.isMarkedNullable || expanded.isMarkedNullable
    if (!isNullable) return classified
    // ADR-237: an erased interface member `R` with a nullable bound is already `object?`.
    val wrapped: BridgeType? = (classified as? BridgeType.Nullable)?.type
    val wrapsNullableBound: Boolean = wrapped is BridgeType.TypeParameter && wrapped.nullableFromBound
    if (classified is BridgeType.Nullable && !wrapsNullableBound) return classified
    // ADR-147 amendment: a nullable-bounded `T` is already wrapped; a `T?` use site keeps the
    // wrap and drops the bare-`T` C# spelling rather than wrapping twice.
    val boundNullable: BridgeType.TypeParameter? =
      ((classified as? BridgeType.Nullable)?.type as? BridgeType.TypeParameter)
        ?.takeIf { parameter -> parameter.nullableFromBound }
    return if (boundNullable != null) {
      BridgeType.Nullable(boundNullable.copy(nullableFromBound = false))
    } else {
      BridgeType.Nullable(classified)
    }
  }

  private fun classifyNonNullable(type: KSType): BridgeType {
    val declaration = type.declaration
    // ADR-147: a *class's* type parameter is a first-class kind now, carrying its declared bound
    // so both halves can spell the boxed wire. Scoped to a class deliberately: an interface's own
    // type parameter (issue #112) and a top-level or extension function's own keep the named
    // legacy refusal, because neither route spells an applied receiver and both have their own
    // open questions. A class-like member function's own is admitted below (ADR-197).
    if (declaration is KSTypeParameter) {
      val owner: KSDeclaration? = declaration.parentDeclaration
      // ADR-224: a generic interface's own `T` crosses on the same wire, since its members plan
      // over the erased receiver a generic class's do.
      val onGenericClass: Boolean = owner is KSClassDeclaration &&
          (owner.classKind == ClassKind.CLASS || owner.isPlannableGenericInterface())
      // ADR-237: an interface member's own `R` is erased to its one bound, or `Any?` (`object?`).
      if (owner is KSFunctionDeclaration && owner.isErasedInterfaceMember()) {
        val refusal: String? = owner.forwardErasedMemberRefusal()
        if (refusal != null) {
          return BridgeType.Unsupported(declaration.simpleName.asString(), refusal)
        }
        val bound: KSType? = declaration.bounds.map { it.resolve() }
          .firstOrNull { it.declaration.qualifiedName?.asString() != "kotlin.Any" }
        val erased: BridgeType =
          if (bound == null) BridgeType.TypeParameter.ANY
          else classifyNonNullable(bound.expandAliases())
        return if (declaration.hasNullableBound()) BridgeType.Nullable(erased) else erased
      }
      // ADR-197: a member function's own `T` crosses on the same boxed wire. The planner decides
      // which member shapes route (`forwardMemberGenericRefusal`); this only spells the kind.
      if (owner is KSFunctionDeclaration && owner.isForwardGenericMemberOwner()) {
        // ADR-198: as a class's parameter, a bound with no closed spelling reads in the trampoline.
        val trampolined: Boolean = declaration.hasUnspellableBound()
        val bounds: List<String> =
          if (trampolined) declaration.forwardStarBoundSpellings()
          else declaration.forwardBoundSpellings()
        val parameter = BridgeType.TypeParameter(
          name = owner.forwardCsharpMethodTypeParameterName(declaration),
          boundQualifiedName = bounds.firstOrNull(),
          kotlinName = declaration.simpleName.asString(),
          additionalBounds = bounds.drop(1),
          trampolined = trampolined,
          valueType = declaration.hasEnumConstraint(),
        )
        return if (declaration.hasNullableBound()) {
          BridgeType.Nullable(parameter.copy(nullableFromBound = true))
        } else {
          parameter
        }
      }
      // ADR-238: an extension property's own `T` (`val <T> Bindle<T>.peek: T`) crosses on the same
      // boxed wire, named as declared, its block declaring it (`extension<T>(Bindle<T> receiver)`).
      if (owner is KSPropertyDeclaration && owner.extensionReceiver != null &&
        !declaration.hasUnspellableBound()
      ) {
        val bounds: List<String> = declaration.forwardBoundSpellings()
        val parameter = BridgeType.TypeParameter(
          name = declaration.simpleName.asString(),
          boundQualifiedName = bounds.firstOrNull(),
          kotlinName = declaration.simpleName.asString(),
          additionalBounds = bounds.drop(1),
          valueType = declaration.hasEnumConstraint(),
        )
        return if (declaration.hasNullableBound()) {
          BridgeType.Nullable(parameter.copy(nullableFromBound = true))
        } else {
          parameter
        }
      }
      // ADR-199: an own parameter of a generic sealed arm that never reaches the base (`U` in
      // `Both<T, U> : Outcome<T>`) has no C# declaration, since the arm is declared without it.
      if (declaration.isUnrecoverableArmParameter()) {
        val arm: String = (owner as KSClassDeclaration).simpleName.asString()
        return BridgeType.Unsupported(
          declaration.simpleName.asString(),
          "C# declares the generic sealed arm `$arm` without " +
              "`${declaration.simpleName.asString()}`, which never reaches its sealed base and " +
              "so cannot be recovered from a handle",
        )
      }
      return if (onGenericClass) {
        // ADR-198: a bound with no closed spelling is read inside the trampoline, checked against
        // each bound's star-projected class and then cast to the trampoline's own `T`.
        val trampolined: Boolean = declaration.isTrampolined()
        val bounds: List<String> =
          if (trampolined) declaration.forwardStarBoundSpellings()
          else declaration.forwardBoundSpellings()
        val parameter = BridgeType.TypeParameter(
          name = (owner as KSClassDeclaration).forwardCsharpTypeParameterName(declaration),
          boundQualifiedName = bounds.firstOrNull(),
          kotlinName = declaration.simpleName.asString(),
          additionalBounds = bounds.drop(1),
          trampolined = trampolined,
          valueType = declaration.hasEnumConstraint(),
        )
        // ADR-147 amendment: an unconstrained `T` has upper bound `Any?`, so a bare `T` is as
        // nullable as `T?` on the Kotlin half and crosses on the same null-pointer wire (ADR-083).
        if (declaration.hasNullableBound()) {
          BridgeType.Nullable(parameter.copy(nullableFromBound = true))
        } else {
          parameter
        }
      } else {
        BridgeType.Unsupported(
          declaration.simpleName.asString(),
          "type parameters require the named generic legacy route",
        )
      }
    }

    val classDeclaration: KSClassDeclaration = declaration as? KSClassDeclaration
      ?: return BridgeType.RawKSType(
        declaration.qualifiedName?.asString() ?: declaration.simpleName.asString(),
      )
    val qualifiedName: String = classDeclaration.qualifiedName?.asString()
      ?: return BridgeType.Unsupported(
        classDeclaration.simpleName.asString(),
        "local and anonymous declarations are not bridgeable",
      )

    // ADR-074 Decision 2: a reference to an `actual typealias`-actualized `expect class` resolves
    // to the `expect` declaration itself, from every source set, never to the alias (spike finding
    // 8) -- `expandAliases()` (ADR-018) structurally cannot see through it, since `KSType
    // .declaration` here is a class, not a `KSTypeAlias`. Applied before every other branch below,
    // including the `exportedObjectHandles` membership check, so the C# type this produces is
    // always the target's.
    if (classDeclaration.isExpect) {
      context.actualTypeAliasTargets[qualifiedName]?.let { target ->
        return classifyActualTypeAliasTarget(qualifiedName, target)
      }
    }

    // ADR-088: checked before the exportedObjectHandles membership test (and before every other
    // shape branch) — a bound stub is deliberately kept OUT of the forward root buckets so it is
    // never re-projected as a duplicate `IIFeedable`, which means it would otherwise fall straight
    // through to `SKIPPED_UNSUPPORTED_TYPE`.
    context.boundInterfaces[qualifiedName]?.let { bound ->
      return BridgeType.BoundInterface(
        qualifiedName = qualifiedName,
        csharpType = "global::${bound.csharpName}",
        implementable = bound.implementable,
        wire = BoundWire.GcHandle,
      ).also { classifiedWires += it.wire }
    }
    // ADR-245: a `kotlin-winrt` projected type, by the plugin's name table. Ahead of every scope
    // test below: a projected type is never in the export set, and no `include(...)` repairs it.
    winrtType(classDeclaration, qualifiedName)?.let { return it }

    // ADR-237: `kotlin.Any` is C# `object`, crossing on the box wire of an unconstrained `T`.
    if (qualifiedName == "kotlin.Any") return BridgeType.TypeParameter.ANY
    knownScalarType(qualifiedName)?.let { return it }
    if (qualifiedName == "kotlin.Char") return BridgeType.Char
    if (qualifiedName == "kotlin.String") return BridgeType.String
    // ADR-076: kotlin.time.Instant is a known stdlib type, in the same category as Char/String --
    // recognized here, before the exportedObjectHandles membership check below, so it never falls
    // through to SKIPPED_UNEXPORTED_DEPENDENCY_TYPE with an unactionable include(...) hint.
    if (qualifiedName == "kotlin.time.Instant") return BridgeType.Instant
    // ADR-103: kotlin.time.Duration, same known-stdlib category as Instant. This line MUST stay
    // ahead of the isValueClass() branch below: Duration *is* a value class over a private
    // `rawValue` Long with an internal constructor, so the shape branch would otherwise win and
    // bind an encoding the generated Kotlin cannot even compile against.
    if (qualifiedName == "kotlin.time.Duration") return BridgeType.Duration
    // ADR-106: kotlin.uuid.Uuid, the third known stdlib type. A plain class (not a value class),
    // so ordering against isValueClass() is irrelevant; it stays in this block by convention.
    if (qualifiedName == "kotlin.uuid.Uuid") return BridgeType.Uuid
    // ADR-151: kotlin.ByteArray, the fourth known stdlib type, mapped to C# `byte[]` over the
    // collection handle wire. A plain final class (UByteArray is the value class, and is out of
    // scope), so ordering against isValueClass() below is irrelevant.
    if (qualifiedName == "kotlin.ByteArray") return BridgeType.ByteArray
    // ADR-064 (2026-09-11): kotlin.sequences.Sequence is the first known stdlib type recognized
    // here to be *refused* rather than bound. It is an interface with one type parameter, so
    // without this line the generic-interface arm below claims it as
    // SpecializedProtocol("generic declaration ..."), which the planner maps to the
    // droppedFromCSharp = false GENERIC deferral -- but no legacy route is keyed on a parameter's
    // or return's type, so the member vanished from C# with no diagnostic at all. Named here so
    // every position skips loudly. Sequence only: Iterable/Iterator/Collection are supertypes of
    // List and a line for them would mask the collection route.
    if (qualifiedName == "kotlin.sequences.Sequence") {
      return BridgeType.Unsupported(
        rendered = qualifiedName,
        reason = "a lazy Sequence has no bridge shape; expose a List instead",
      )
    }
    // ADR-160: a plain Kotlin function type whose payload and result are both shapes the plan's
    // two callback lowerings implement becomes a first-class [BridgeType.Callback]. Ahead of
    // `specializedProtocol`, which is what every other (and every non-parameter) function-type
    // spelling still falls through to, so the legacy per-call route keeps exactly the shapes the
    // plan does not carry.
    if (qualifiedName in LAMBDA_TYPES) {
      callbackType(type)?.let { return it }
    }
    // A function type past the shipped arity rule (0 to 3 parameters) is named as one, not left to
    // the generic-interface arm below, whose sentence is about generic classes.
    val arity: Int? = OVERSIZED_FUNCTION_TYPE.matchEntire(qualifiedName)
      ?.groupValues?.get(1)?.toInt()
    if (arity != null && arity > MAX_CALLBACK_ARITY) {
      return BridgeType.Unsupported(
        rendered = type.kotlinSpelling(),
        reason = "`${type.kotlinSpelling()}` takes $arity parameters, and a lambda crosses " +
            "with at most $MAX_CALLBACK_ARITY on every callback route",
        isArityRefusal = true,
      )
    }
    specializedProtocol(qualifiedName)?.let { return it }
    // ADR-245 slice 5: a bound element crosses erased, through its `BoundBoxers` entry.
    collectionType(qualifiedName, type.arguments)?.let { collection ->
      boundInterfaces += collection.boundInterfaceComponents().filter { it.isErasable() }
      return collection
    }

    // ADR-115: a class/object/interface/enum/value class carrying a `@RequiresOptIn` marker is
    // never declared in C#, so every member typed with it skips -- ahead of every membership test
    // below, whose `include(...)`/move-to-top-level hints cannot repair a marked type.
    val marker: String? = classDeclaration.optInMarker(context.exportMarkers)
    if (marker != null) {
      return BridgeType.Unsupported(
        qualifiedName,
        "marked with the opt-in marker `$marker`, so no C# type is declared for it",
        optInMarker = marker,
      )
    }
    // ADR-107: kotlin.Throwable and every subtype of it (Exception, IllegalStateException, ...).
    // ADR-201: any origin, a module-local unexported class included; after the ADR-115 marker gate
    // above, so a marked exception still skips under its marker. Supertype-aware, because the
    // declared type is usually a subtype; ahead of the exportedObjectHandles membership test
    // below, so a throwable stops being an "unexported dependency". A user exception class that
    // IS in the export set keeps its ObjectHandle binding (decision 3), which is why the
    // membership test guards this line.
    if (qualifiedName !in context.exportedObjectHandles && classDeclaration.isThrowable()) {
      return BridgeType.Throwable(qualifiedName)
    }

    if (classDeclaration.classKind == ClassKind.ENUM_CLASS) {
      // The membership gate the enum branch never had. `exportedObjectHandles` holds exactly the
      // enums the renderer declares (NugetProcessor's `enums` list feeds both), so an enum outside
      // it has no C# declaration and spelling it — which [csharpTypeNameFor] happily does, nesting
      // and all — leaves a dangling reference the consumer cannot compile (CS0426/CS0234). Skip
      // named instead, exactly as the class branch below does for an unexported handle.
      if (qualifiedName !in context.exportedObjectHandles) {
        // A nested enum ADR-133 cannot declare is not out of scope but undeclarable, and the
        // `include(...)` hint would be actively wrong for it, so the nested test runs ahead of the
        // scope-widening route — but only for a nested enum the closure did NOT refuse on scope
        // grounds (see [scopeRefusal]): when the enum, or its owner, is outside the export scope,
        // widening the scope is exactly the fix and the nested wording would hide it.
        val scopeRefusal: ForwardAdmissionRefusal? = scopeRefusal(qualifiedName)
        val isNested: Boolean = classDeclaration.parentDeclaration != null && scopeRefusal == null
        if (!isNested && classDeclaration.containingFile == null) {
          // ADR-151: a stdlib type that reaches this gate is merely unmapped, not out of
          // scope: no include(...) repairs it, so it is refused as plainly unsupported and the
          // skip reads SKIPPED_UNSUPPORTED_TYPE with the stdlib hint.
          if (qualifiedName.isStdlibPackage()) return unmappedStdlibType(qualifiedName)
          return BridgeType.Unsupported(
            qualifiedName,
            "declared in a dependency module whose package is outside the export scope",
            isUnexportedDependency = true,
            // The class and interface branches always passed the closure's refusal here; the enum
            // branch dropped it, so an excluded or cross-module-disabled enum was told to widen
            // the scope, the one remedy that cannot work for it.
            unexportedDependencyRefusal = scopeRefusal,
          )
        }
        return BridgeType.Unsupported(
          qualifiedName,
          if (isNested) {
            "a nested enum class with no C# nested enum declared for it"
          } else {
            "enum class is not in the exported object-handle set"
          },
          isUndeclaredEnum = true,
        )
      }
      // Identical spelling rule to [csharpTypeNameFor], so it goes through the same helper rather
      // than repeating it — the two must never drift.
      return BridgeType.Enum(qualifiedName, csharpTypeNameFor(classDeclaration))
    }
    if (classDeclaration.isValueClass()) {
      return valueClass(classDeclaration, qualifiedName, type)
    }
    if (classDeclaration.modifiers.contains(Modifier.SEALED)) {
      // ADR-105: the protocol still names the legacy route (every position that had one keeps it,
      // unchanged), but it now also carries the ObjectHandle this type WOULD be, so a position
      // that can bridge a sealed base -- today a property -- unwraps it without the classifier
      // becoming position-aware.
      //
      // Kind-aware it must be, though, which ADR-105 does not say: only a sealed type
      // `rootSealedClasses` admits reaches the ADR-009 renderer and gets a `FromHandle`
      // discriminator to reconstruct through, which since ADR-112 is a sealed class or an
      // ELIGIBLE sealed interface; and this branch fires ahead of `objectHandle()`'s
      // `exportedObjectHandles` membership test (:150), so an out-of-scope sealed type would
      // otherwise be handed a C# spelling nothing generates. Both keep the bare protocol and skip
      // exactly as before.
      val discriminated: Boolean = classDeclaration.isEligibleSealedType() &&
          qualifiedName in context.exportedObjectHandles
      // ADR-199: a generic sealed type reads through `Outcome<int>.FromHandle`, spelled with the
      // use site's arguments, or names why it cannot.
      val genericArm: Boolean =
        classDeclaration.forwardArmSealedParent()?.isGenericSealedType() == true
      if (discriminated && (classDeclaration.isGenericSealedType() || genericArm)) {
        return genericReference(type, classDeclaration, qualifiedName)
      }
      // ADR-204: an ineligible sealed interface whose arms are all declared handle classes keeps
      // its `I<Name>` spelling and reconstructs through the interface's own `FromHandle`.
      val overArms: Boolean = !discriminated &&
          classDeclaration.isSealedInterfaceOverDeclaredArms(context.exportedObjectHandles)
      val interfaceSpelling: String? = if (overArms) {
        (interfaceType(classDeclaration, qualifiedName) as? BridgeType.Interface)?.csharpType
      } else {
        null
      }
      if (interfaceSpelling != null) {
        return BridgeType.SpecializedProtocol(
          "$SEALED_HELPER_PREFIX$qualifiedName",
          sealedHandle = BridgeType.ObjectHandle(
            qualifiedName,
            csharpType = interfaceSpelling,
            viaDiscriminator = true,
          ),
        )
      }
      return BridgeType.SpecializedProtocol(
        "$SEALED_HELPER_PREFIX$qualifiedName",
        sealedHandle = if (discriminated) {
          BridgeType.ObjectHandle(
            qualifiedName,
            csharpType = csharpTypeNameFor(classDeclaration),
            viaDiscriminator = true,
          )
        } else {
          null
        },
      )
    }
    // ADR-224: a generic interface reference binds at every position through the one classifier
    // entry ADR-222 gave its input positions. A sealed generic interface keeps its own route.
    if (classDeclaration.classKind == ClassKind.INTERFACE && classDeclaration.typeParameters.isNotEmpty()) {
      return genericInterfaceOrNull(type.makeNotNullable(), input = false)
        ?: BridgeType.SpecializedProtocol("generic declaration $qualifiedName")
    }
    if (classDeclaration.classKind == ClassKind.INTERFACE) {
      return interfaceType(classDeclaration, qualifiedName)
    }
    // ADR-199: an arm of a generic sealed type is generic in C# (`Outcome.Err<T>`), whether or not
    // Kotlin declares it so.
    val armParent: KSClassDeclaration? =
      classDeclaration.forwardArmSealedParent()?.takeIf { it.isGenericSealedType() }
    if (armParent != null && qualifiedName in context.exportedObjectHandles &&
      classDeclaration.classKind != ClassKind.ENUM_CLASS
    ) {
      return genericReference(type, classDeclaration, qualifiedName)
    }
    // ADR-208: a closed (or open) instantiation of an exported generic class (`Box<String>`) is
    // the same applied-spelling handle ADR-199 gives a generic sealed reference, at every position.
    // An `inner` class keeps the ADR-196 branch below: its C# spelling carries the owner's `T`.
    val isPlainGenericClass: Boolean = classDeclaration.typeParameters.isNotEmpty() &&
        classDeclaration.classKind == ClassKind.CLASS &&
        Modifier.INNER !in classDeclaration.modifiers
    if (isPlainGenericClass && qualifiedName in context.exportedObjectHandles) {
      return genericReference(type, classDeclaration, qualifiedName)
    }
    // ADR-196: an inner class that captures a generic owner's `T` is the generic `Tin.Latch<T>` in
    // C#, so a reference to it is a generic reference too, though it declares no parameter itself.
    // ADR-208: a plain generic class the module does not export (`kotlin.Pair`, a dependency's
    // `Box<T>`) is not deferred here any more. No route is left to defer it to, so it falls
    // through to the unexported-class refusals below, which name it and its remedy.
    if (classDeclaration.forwardTypeParametersInScope().isNotEmpty() && !isPlainGenericClass) {
      return BridgeType.SpecializedProtocol("generic declaration $qualifiedName")
    }
    val isClassOrObject: Boolean =
      classDeclaration.classKind == ClassKind.CLASS ||
          classDeclaration.classKind == ClassKind.OBJECT
    if (!isClassOrObject) {
      return BridgeType.Unsupported(
        qualifiedName,
        "${classDeclaration.classKind} declarations are not bridgeable",
      )
    }
    if (qualifiedName !in context.exportedObjectHandles) {
      // The enum/interface branches' rule verbatim: since ADR-133/134 the owner walk is the sole
      // declarer of a nested type, so a nested name missing from `exportedObjectHandles` is one
      // that walk deferred (an `inner`, generic or sealed shape, or an owner that cannot carry a
      // nested type) or one whose C# name collided, and the `include(...)` hint would be actively
      // wrong for either. The nested test therefore runs FIRST, and only a top-level cross-module
      // declaration takes the scope-widening route below.
      //
      // A sealed subclass is not nested in this sense (ADR-009 declares it under its base, which
      // is exactly how every reference spells it) and neither is a companion object (ADR-013 folds
      // it into its owner's statics), so both are left to the membership test.
      //
      // ADR-066 amendment: "FIRST" now means first among the UNDECLARABLE cases only. A nested
      // declaration the closure refused on SCOPE grounds — its own package outside the scope, or
      // its owner excluded by name — takes the dependency route below, because `include(...)` is
      // what repairs that build and "move it to the top level of its file" repairs nothing in a
      // module the author does not own.
      val isUndeclaredNested: Boolean = classDeclaration.parentDeclaration != null &&
          !classDeclaration.isCompanionObject &&
          !classDeclaration.isSealedSubclass() &&
          scopeRefusal(qualifiedName) == null
      if (isUndeclaredNested) {
        return BridgeType.Unsupported(
          qualifiedName,
          "a nested ${if (classDeclaration.classKind == ClassKind.OBJECT) "object" else "class"} " +
              "with no C# nested type declared for it",
          isUndeclaredClass = true,
        )
      }
      // ADR-066: a declaration read straight off a klib dependency (never seen by
      // `resolver.getAllFiles()`) carries no containing file — verified in the ADR's spike. A
      // module-local declaration that simply fell outside the ADR-063 package filter still keeps
      // the old, generic message; only the cross-module case gets the closure's own diagnostic.
      val isUnexportedDependency: Boolean = classDeclaration.containingFile == null
      // ADR-151: same gate as the enum branch above, for the class/object fall-through this
      // issue's `ByteArray` actually landed in.
      if (isUnexportedDependency && qualifiedName.isStdlibPackage()) {
        return unmappedStdlibType(qualifiedName)
      }
      return BridgeType.Unsupported(
        qualifiedName,
        if (isUnexportedDependency) {
          "declared in a dependency module whose package is outside the export scope"
        } else {
          "declaration is not in the exported object-handle set"
        },
        isUnexportedDependency = isUnexportedDependency,
        unexportedDependencyRefusal = context.refusedDependencyTypes[qualifiedName],
      )
    }
    // ADR-133: a Kotlin `object` renders as a C# STATIC class, which cannot be a member type
    // (CS0722: "cannot convert to/from a static type", and a static type is illegal as a
    // parameter or return type at all). Before this ADR every nested object was refused one line
    // up by the nested gate and every top-level object return emitted uncompilable C#. Skipped
    // named at the position instead, so `fun single(): Marker` says why it vanished.
    if (classDeclaration.classKind == ClassKind.OBJECT && !classDeclaration.isSealedSubclass()) {
      return BridgeType.Unsupported(
        qualifiedName,
        "`${classDeclaration.simpleName.asString()}` is a Kotlin `object`, declared in C# as a " +
            "static class, which cannot appear at a parameter or return position (CS0722)",
        isObjectPosition = true,
      )
    }
    val csharpType: String = csharpTypeNameFor(classDeclaration)
    val handle = BridgeType.ObjectHandle(
      qualifiedName,
      csharpType = csharpType,
      constructType = classDeclaration.abstractBackingName()?.let { "$csharpType.$it" },
    )
    // ADR-242: an immutable all-scalar data class crosses as a C# value over the same handle wire.
    return dataValueOrNull(classDeclaration, handle) ?: handle
  }

  /** ADR-242: the memoised predicate verdict per class, `null` for a class that stays a handle. */
  private val dataValues: MutableMap<String, BridgeType.DataValue?> = mutableMapOf()

  /** ADR-242: the classes being evaluated, so a cyclic type graph stays a handle. */
  private val dataValuesInProgress: MutableSet<String> = mutableSetOf()

  /**
   * ADR-242: whether [declaration] is a scalar data class, by its qualified name. Exposed so the C#
   * class translator renders the value shape for exactly the classes this classifier admits.
   */
  internal fun isDataValue(declaration: KSClassDeclaration): Boolean {
    val qualifiedName: String = declaration.qualifiedName?.asString() ?: return false
    if (qualifiedName !in context.exportedObjectHandles) return false
    // Ahead of `classify`, which records every generic instantiation it meets: a star-projected
    // generic class would register an erased closed instantiation nothing else asked for.
    if (Modifier.DATA !in declaration.modifiers || declaration.typeParameters.isNotEmpty()) {
      return false
    }
    return classify(declaration.asStarProjectedType()) is BridgeType.DataValue
  }

  private fun dataValueOrNull(
    declaration: KSClassDeclaration,
    handle: BridgeType.ObjectHandle,
  ): BridgeType.DataValue? {
    val qualifiedName: String = handle.qualifiedName
    if (qualifiedName in dataValues) return dataValues[qualifiedName]
    if (qualifiedName in dataValuesInProgress) return null
    dataValuesInProgress += qualifiedName
    val verdict: BridgeType.DataValue? = try {
      dataValueComponents(declaration)
        ?.let { components -> BridgeType.DataValue(handle, components) }
    } finally {
      dataValuesInProgress -= qualifiedName
    }
    dataValues[qualifiedName] = verdict
    return verdict
  }

  /** ADR-242's admission predicate: the ordered components, or `null` when any clause fails. */
  private fun dataValueComponents(
    declaration: KSClassDeclaration,
  ): List<BridgeType.DataValueComponent>? {
    if (Modifier.DATA !in declaration.modifiers) return null
    if (declaration.classKind != ClassKind.CLASS) return null
    // In-module only: a klib declaration's modifiers and backing-field answers are unpinned.
    if (declaration.containingFile == null) return null
    if (declaration.isExpect || declaration.typeParameters.isNotEmpty()) return null
    if (declaration.forwardTypeParametersInScope().isNotEmpty()) return null
    if (declaration.isSealedSubclass() || declaration.isThrowable()) return null
    // No superclass other than `Any`, and no exported or sealed interface.
    val supersAdmissible: Boolean = declaration.superTypes.all { reference ->
      val superDeclaration = reference.resolve().expandAliases().declaration as? KSClassDeclaration
        ?: return@all false
      val superName: String? = superDeclaration.qualifiedName?.asString()
      when {
        superName == "kotlin.Any" -> true
        superDeclaration.classKind != ClassKind.INTERFACE -> false
        Modifier.SEALED in superDeclaration.modifiers -> false
        else -> superName !in context.exportedObjectHandles
      }
    }
    if (!supersAdmissible) return null
    val constructor: KSFunctionDeclaration = declaration.primaryConstructor ?: return null
    if (!constructor.isPublicDeclaration()) return null
    if (constructor.optInMarker(context.exportMarkers) != null) return null
    val properties: Map<String, KSPropertyDeclaration> =
      declaration.getDeclaredProperties().associateBy { it.simpleName.asString() }
    val components: List<BridgeType.DataValueComponent> = constructor.parameters.map { parameter ->
      if (!parameter.isVal || parameter.isVar) return null
      val name: String = parameter.name?.asString() ?: return null
      val property: KSPropertyDeclaration = properties[name] ?: return null
      if (!property.isPublicDeclaration()) return null
      if (property.optInMarker(context.exportMarkers) != null) return null
      val type: BridgeType = classify(parameter.type.resolve())
      if (!type.isDataValueComponent()) return null
      BridgeType.DataValueComponent(name, type)
    }
    // No stored body state: every non-component property is a getter-only computed `val`.
    val componentNames: Set<String> = components.map { it.name }.toSet()
    val bodyState: Boolean = properties.values
      .filter { property -> property.simpleName.asString() !in componentNames }
      .any { property ->
        property.hasBackingField || property.isDelegated() || property.isMutable ||
            Modifier.LATEINIT in property.modifiers
      }
    if (bodyState) return null
    return components
  }

  private fun KSDeclaration.isPublicDeclaration(): Boolean =
    Modifier.PRIVATE !in modifiers && Modifier.INTERNAL !in modifiers &&
        Modifier.PROTECTED !in modifiers

  /** ADR-242: the component types a value can carry with no handle anywhere inside it. */
  private fun BridgeType.isDataValueComponent(): Boolean = when (this) {
    is BridgeType.Primitive, BridgeType.Char, BridgeType.String, is BridgeType.Enum,
    BridgeType.Instant, BridgeType.Duration, BridgeType.Uuid, is BridgeType.DataValue -> true
    // ADR-245 decision 7: not a `kotlin-winrt` enum, which only the Windows branch can spell. A
    // value's whole shape is its components, so one gated component would leave a floor class
    // without its equality; the class stays a handle, its enum member gated alone.
    is BridgeType.ValueClass ->
      !isWinRTValue && typeArguments.isEmpty() && underlying.isDataValueComponent()
    is BridgeType.Nullable -> type.isDataValueComponent()
    is BridgeType.Collection -> when (kind) {
      CollectionKind.LIST, CollectionKind.SET, CollectionKind.MAP ->
        listOfNotNull(element, key, value).let { parts ->
          parts.isNotEmpty() && parts.all { it.isDataValueComponent() }
        }
      CollectionKind.MUTABLE_LIST, CollectionKind.MUTABLE_SET, CollectionKind.MUTABLE_MAP -> false
    }
    BridgeType.Unit, is BridgeType.Throwable, is BridgeType.ObjectHandle, is BridgeType.Interface,
    is BridgeType.BoundInterface, BridgeType.ByteArray, is BridgeType.Callback,
    is BridgeType.AsyncCallback, is BridgeType.FlowSource, is BridgeType.ReturnedLambda,
    is BridgeType.SpecializedProtocol, is BridgeType.RawKSType, is BridgeType.Unsupported,
    is BridgeType.RawCollection, is BridgeType.TypeParameter -> false
  }

  /**
   * ADR-096 amendment (2026-09-11): per-parameter "has a default" for a **class member**,
   * positionally, read through the override chain.
   *
   * Kotlin forbids an override from restating a default, but KSP still reports `hasDefault = true`
   * on the override's own parameter (measured on Kotlin 2.4.10 / KSP 2.3.10, 2026-09-19, for a
   * same-module interface, a klib interface and a klib open class alike). The chain walk is
   * therefore a **defensive read**, not the thing that makes the bit appear: dropping it changes
   * no current output. It is kept because the flags matter once ADR-101 drops the base and the
   * subclass has to synthesize for itself, and nothing pins the raw bit as API.
   *
   * The chain is walked to its **root**, not to the nearest `findOverridee()`, so a two-deep chain
   * still answers if an intermediate override ever did lose the bit.
   *
   * The `expect`/`actual` erasure, by contrast, is genuine (Kotlin forbids an `actual` from
   * restating a default, and the exported `actual` reports `hasDefault = false`), so the bit is
   * also read off the `expect` of the method and of its root via [expectDefaultFlags]: the root's
   * is the only way an arm declared on the `actual` side of an `expect sealed class` reaches the
   * default its base's `expect` member declares.
   */
  fun memberDefaultFlags(method: KSFunctionDeclaration): List<Boolean> {
    val root: KSFunctionDeclaration? = generateSequence(
      method.findOverridee() as? KSFunctionDeclaration,
    ) { overridee -> overridee.findOverridee() as? KSFunctionDeclaration }.lastOrNull()
    val own: List<Boolean> = expectDefaultFlags(method)
    val inherited: List<Boolean> = root?.let(::expectDefaultFlags).orEmpty()
    return own.mapIndexed { index, flag -> flag || inherited.getOrNull(index) == true }
  }

  /**
   * ADR-096 / ADR-074 amendment (2026-09-27): per-parameter "has a default", positionally, for a
   * top-level function or a member alike: the declaration's own bit, or the bit on its `expect`.
   *
   * Kotlin forbids an `actual` from restating a default, so every parameter of an exported
   * `actual` reports `hasDefault = false`. [ExpectIndex.expectFunctionOrNull] resolves the
   * pairing by signature (through the owner's `expect class` for a member) and answers `null`
   * when it is ambiguous, which degrades to "no defaults" rather than attributing one namesake's
   * defaults to another.
   */
  fun expectDefaultFlags(function: KSFunctionDeclaration): List<Boolean> {
    val expect: KSFunctionDeclaration? = context.expects.expectFunctionOrNull(function)
    return function.parameters.mapIndexed { index, parameter ->
      parameter.hasDefault || expect?.parameters?.getOrNull(index)?.hasDefault == true
    }
  }

  /** ADR-246: whether a producer without `kotlin-winrt` ships the same C# as this one. */
  val winrtSuperset: Boolean get() = context.winrtSuperset

  /**
   * Whether [function]'s signature names a `kotlin-winrt` type, at any depth: only a Windows
   * producer compiles such a declaration.
   */
  fun namesWinRT(function: KSFunctionDeclaration): Boolean = namesWinRT(
    listOfNotNull(function.extensionReceiver, function.returnType) +
      function.parameters.map { parameter -> parameter.type } +
      function.typeParameters.flatMap { parameter -> parameter.bounds },
  )

  /** The same question of [property]'s type. */
  fun namesWinRT(property: KSPropertyDeclaration): Boolean =
    namesWinRT(listOfNotNull(property.extensionReceiver, property.type))

  /** The same question of [cls] itself: what its C# declaration names, not its members. */
  fun namesWinRT(cls: KSClassDeclaration): Boolean =
    context.winrtNames != null && declarationNamesWinRT(cls, mutableSetOf())

  private fun namesWinRT(references: List<KSTypeReference>): Boolean {
    if (context.winrtNames == null) return false
    val seen: MutableSet<KSDeclaration> = mutableSetOf()
    return references.any { reference -> namesWinRT(reference.resolve(), seen) }
  }

  /**
   * What declares [cls] counts, not what it holds: its bounds, the supertypes its C# base list
   * keeps and the type it is nested in. `actual class Crate : IMediaPlaybackSource` is a plain
   * `Crate` on every producer, and `actual class Queue : Iterable<MediaSource>` a plain `Queue`.
   *
   * [encloses] asks it for a type nested in [cls], where the bounds don't count: C# drops most of
   * them (`Tin<T : MediaSource>` is `Tin<T> where T : notnull`), and gates neither type then.
   */
  private fun declarationNamesWinRT(
    cls: KSClassDeclaration,
    seen: MutableSet<KSDeclaration>,
    encloses: Boolean = false,
  ): Boolean {
    if (cls.isWinRT()) return true
    val bounds: List<KSTypeReference> =
      if (encloses) emptyList() else cls.typeParameters.flatMap { parameter -> parameter.bounds }
    // A value class is a C# struct over its underlying, so it goes where the underlying goes.
    val underlying: List<KSTypeReference> =
      if (cls.isValueClass()) cls.primaryConstructor?.parameters.orEmpty().map { it.type }
      else emptyList()
    // Spelled by a classifier of its own: this one records what it classifies for the module.
    val supertypes: List<KSType> = cls.forwardKeptSupertypes(ForwardBridgeTypeClassifier(context))
    val named: List<KSType> = (bounds + underlying).map { it.resolve() } + supertypes
    if (named.any { type -> namesWinRT(type, seen) }) return true
    val owner: KSClassDeclaration = cls.parentDeclaration as? KSClassDeclaration ?: return false
    return declarationNamesWinRT(owner, seen, encloses = true)
  }

  private fun KSType.argumentsNameWinRT(seen: MutableSet<KSDeclaration>): Boolean =
    arguments.any { argument -> argument.type?.resolve()?.let { namesWinRT(it, seen) } == true }

  private fun KSClassDeclaration.isWinRT(): Boolean =
    context.winrtNames?.containsKey(qualifiedName?.asString()) == true ||
      winrtSignature() != null || isProjectedDelegate()

  /**
   * ADR-009 and ADR-204: the arms of [sealed] under the number its `_get_type` export answers and
   * the C# `FromHandle` switches on: each one's position. ADR-246: in a `kotlin-winrt` module it is
   * the hash of the arm's name instead, so an arm only the Windows producer has moves no other
   * arm's number. The native library and the C# compute it from the same name.
   */
  fun sealedArms(sealed: KSClassDeclaration): Map<Int, KSClassDeclaration> {
    val arms: List<KSClassDeclaration> = sealed.getSealedSubclasses().toList()
    val numbered: Map<Int, KSClassDeclaration> = arms.withIndex().associate { (index, arm) ->
      val name: String? = arm.qualifiedName?.asString()
      (if (context.winrtSuperset && name != null) name.hashCode() else index) to arm
    }
    check(numbered.size == arms.size) {
      "Two arms of ${sealed.qualifiedName?.asString()} share a name hash; rename one of them"
    }
    return numbered
  }

  private fun namesWinRT(type: KSType, seen: MutableSet<KSDeclaration>): Boolean {
    val expanded: KSType = type.expandAliases()
    if (expanded.argumentsNameWinRT(seen)) return true
    val declaration: KSDeclaration = expanded.declaration
    if (!seen.add(declaration)) return false
    if (declaration is KSTypeParameter) {
      return declaration.bounds.any { bound -> namesWinRT(bound.resolve(), seen) }
    }
    val cls: KSClassDeclaration = declaration as? KSClassDeclaration ?: return false
    return declarationNamesWinRT(cls, seen)
  }

  /**
   * ADR-245 decisions 1 and 6: a `kotlin-winrt` projected type, or null for every other one (and
   * for every type at all when the module has no name table). A projected type is one the table
   * lists or one carrying `@WindowsRuntimeType`; its `guidSignature` decides the kind where it is
   * readable and the table's kind otherwise. Slice 4 carries a non-generic runtime class whose
   * WinRT name has a C# spelling: a Windows SDK class as `global::` plus its name, a CsWinRT-mapped
   * one as its .NET class. Slice 6 carries a non-generic interface the same way, named by the
   * table alone. Every other WinRT type is refused with its own skip code.
   */
  private fun winrtType(declaration: KSClassDeclaration, qualifiedName: String): BridgeType? {
    val names: Map<String, WinRTName> = context.winrtNames ?: return null
    val signature: String? = declaration.winrtSignature()
    val row: WinRTName? = names[qualifiedName]
    if (signature == null && row == null) {
      // `EventHandler<T>` and `TypedEventHandler<S, R>` live in the runtime jar with no annotation
      // and no table row, and only the kotlin-winrt compiler plugin can lower a lambda into one.
      if (!declaration.isProjectedDelegate()) return null
      return BridgeType.Unsupported(
        rendered = qualifiedName,
        reason = "only the kotlin-winrt compiler plugin can build a generic WinRT delegate",
        boundRefusal = ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE,
        isGenericRefusal = true,
      )
    }

    fun refuse(reason: ForwardPlanSkipReason, why: String): BridgeType =
      BridgeType.Unsupported(rendered = qualifiedName, reason = why, boundRefusal = reason)

    val runtimeClass: Boolean =
      signature?.startsWith(KotlinWinRTContract.RUNTIME_CLASS_PREFIX)
        ?: (row?.kind == RUNTIME_CLASS)
    // Slice 6: an interface's signature is its IID alone, so only the table names it.
    val projectedInterface: Boolean = signature?.startsWith(KotlinWinRTContract.INTERFACE_PREFIX)
      ?: (row?.kind == INTERFACE)
    // Slice 7: an enum names itself in its signature, as a runtime class does.
    val projectedEnum: Boolean =
      signature?.startsWith(KotlinWinRTContract.ENUM_PREFIX) ?: (row?.kind == ENUM)
    // Slice 8: a struct names itself in its signature too, and has no name-table row at all.
    val projectedStruct: Boolean = signature?.startsWith(KotlinWinRTContract.STRUCT_PREFIX) == true
    if (projectedStruct && declaration.typeParameters.isEmpty()) {
      // Review of #632: the table may still list a struct to mark it hidden from C#. ACTIVATION
      // refuses here, as it does for every kind; ABSENT waits for the struct's own refusals.
      if (row?.hidden != KotlinWinRTContract.ABSENT_REASON) {
        row?.hiddenFromCSharp()?.let { why ->
          return refuse(ForwardPlanSkipReason.WINRT_HIDDEN_FROM_CSHARP, why)
        }
      }
      return winrtStruct(declaration, qualifiedName, requireNotNull(signature), row)
    }
    // Slice 9: a delegate's signature is its IID alone, as an interface's is.
    val projectedDelegate: Boolean = signature?.startsWith(KotlinWinRTContract.DELEGATE_PREFIX)
      ?: (row?.kind == DELEGATE)
    val crossable: Boolean =
      runtimeClass || projectedInterface || projectedEnum || projectedDelegate
    if (!crossable || declaration.typeParameters.isNotEmpty()) {
      val why: String =
        "only a non-generic WinRT runtime class, interface, enum, struct or delegate crosses yet"
      // #635 review 8: a delegate's refusal carries its reason to every position that names it. A
      // generic one signs as a `pinterface`, so the declaration says it is a delegate.
      return BridgeType.Unsupported(
        rendered = qualifiedName,
        reason = why,
        boundRefusal = ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE,
        isGenericRefusal = declaration.isProjectedDelegate(),
      )
    }
    if (row == null) {
      return refuse(ForwardPlanSkipReason.WINRT_UNNAMED_TYPE, "the name table does not list it")
    }
    // Review of #632: ACTIVATION refuses here, where it did before ABSENT existed; ABSENT waits
    // until every refusal below has had its say (the gate at the end).
    if (row.hidden != KotlinWinRTContract.ABSENT_REASON) {
      row.hiddenFromCSharp()?.let { why ->
        return refuse(ForwardPlanSkipReason.WINRT_HIDDEN_FROM_CSHARP, why)
      }
    }
    val prefix: String? = when {
      runtimeClass -> KotlinWinRTContract.RUNTIME_CLASS_PREFIX
      projectedEnum -> KotlinWinRTContract.ENUM_PREFIX
      else -> null
    }
    val signed: String? = prefix
      ?.let { named -> signature?.removePrefix(named)?.substringBefore(';') }
    if (signed != null && signed != row.name) {
      winrtNameMismatches[qualifiedName] = row.name to signed
      return refuse(ForwardPlanSkipReason.WINRT_UNNAMED_TYPE, "the name table disagrees with it")
    }
    if (!KotlinWinRTContract.isProjected(row.name, context.winrtProjections)) {
      return refuse(
        ForwardPlanSkipReason.WINRT_UNDECLARED_PROJECTION,
        "`${row.name}` is outside the Windows SDK projection",
      )
    }
    // ADR-246 decision 6: under a declared projection, a name CsWinRT maps to a .NET type or
    // leaves out of C# altogether.
    if (row.name in KotlinWinRTContract.UNNAMEABLE_TYPES) {
      return refuse(
        ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE,
        "CsWinRT does not project `${row.name}` under its WinRT name",
      )
    }
    // Review of #632: ABSENT last for a delegate too, after every refusal of its own.
    if (projectedDelegate) {
      return winrtDelegate(declaration, qualifiedName, row.name, row.hiddenFromCSharp())
    }
    // `IClosable` is projected with neither (and CsWinRT maps it to `IDisposable`): nothing on
    // the Kotlin side to read one through.
    if (projectedInterface && !declaration.hasInterfaceProjection()) {
      return refuse(
        ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE,
        "kotlin-winrt projects `${row.name}` with no TYPE_HANDLE or wrap to adopt it through",
      )
    }
    // Slice 7: an enum's own refusal comes ahead of the hidden gate, so it keeps its code.
    val enumAbi: Pair<BridgeType, String>? = if (projectedEnum) declaration.winrtEnumAbi() else null
    if (projectedEnum && enumAbi == null) {
      return refuse(
        ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE,
        "kotlin-winrt projects `${row.name}` without the `abiValue: Int` or `UInt` it crosses as",
      )
    }
    // Review of #632: the one check for a type the consumer's C# cannot name, whatever its kind
    // (`IAppInfoStatics` is internal for 26100 and in CsWinRT 3, `IStorageProviderUICommand` is
    // absent from the 19041 reference). The table marks it, not the kind. ABSENT last, so every
    // refusal above keeps its own code.
    row.hiddenFromCSharp()?.let { why ->
      return refuse(ForwardPlanSkipReason.WINRT_HIDDEN_FROM_CSHARP, why)
    }
    if (enumAbi != null) return winrtEnum(qualifiedName, row.name, enumAbi)
    val mapped: String? = KotlinWinRTContract.MAPPED_CLASSES[row.name]
    val kind: ComKind = when {
      projectedInterface -> ComKind.INTERFACE
      mapped != null -> ComKind.MAPPED_CLASS
      else -> ComKind.RUNTIME_CLASS
    }
    return BridgeType.BoundInterface(
      qualifiedName = qualifiedName,
      csharpType = "global::${mapped ?: row.name}",
      implementable = true,
      wire = BoundWire.Com(kind),
    ).also { bound ->
      classifiedWires += bound.wire
      winrtSpellings += bound.csharpType
      winrtTypes += bound
    }
  }

  /** #635 review 9: the delegates whose signature is being classified, by qualified name. */
  private val winrtDelegatesInFlight: MutableSet<String> = mutableSetOf()

  /**
   * ADR-245 decision 10: a `kotlin-winrt` delegate, a `fun interface` over
   * `WinRTProjectedDelegate` named by the table, spelled as the CsWinRT delegate. It rides the
   * returned-lambda handle over its `invoke`'s signature, whose parameters and result cross erased
   * like any lambda's, so a delegate of more than [MAX_WINRT_DELEGATE_ARITY] parameters, or with
   * one no erased position carries, is refused by name.
   *
   * The answer is always a refusal: a delegate that can cross carries its handle in
   * [BridgeType.Unsupported.winrtDelegate], which only a parameter, a return and a property of a
   * synchronous member promote ([winrtDelegateOrSelf]). Every other position reads the refusal.
   */
  private fun winrtDelegate(
    declaration: KSClassDeclaration,
    qualifiedName: String,
    name: String,
    hidden: String?,
  ): BridgeType {
    fun refuse(why: String, lambda: BridgeType.ReturnedLambda? = null): BridgeType =
      BridgeType.Unsupported(
        rendered = qualifiedName,
        reason = why,
        boundRefusal = ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE,
        isGenericRefusal = true,
        winrtDelegate = lambda,
      )

    val invoke: KSFunctionDeclaration = declaration.declarations
      .filterIsInstance<KSFunctionDeclaration>()
      .singleOrNull { function ->
        val isInvoke: Boolean = function.simpleName.asString() == "invoke"
        function.isAbstract && isInvoke
      }
      ?: return refuse("kotlin-winrt projects the delegate `$name` with no `invoke` to call")
    val parameters: List<KSValueParameter> = invoke.parameters
    if (parameters.size > MAX_WINRT_DELEGATE_ARITY) {
      return refuse(
        "the WinRT delegate `$name` takes ${parameters.size} parameters, and a delegate crosses " +
          "with at most $MAX_WINRT_DELEGATE_ARITY",
      )
    }
    val resolved: List<KSType?> =
      parameters.map { parameter -> parameter.type.resolve() } + invoke.returnType?.resolve()
    // #635 review 9: a signature that names its own delegate, directly or through another one,
    // would classify it again without end. The inner occurrence is refused, which refuses the
    // delegate that holds it.
    if (!winrtDelegatesInFlight.add(qualifiedName)) return refuse(SELF_REFERENTIAL_DELEGATE)
    val lambda: BridgeType.ReturnedLambda = try {
      lambdaHandle(resolved, suspend = false)
        .copy(delegate = WinRTDelegate(qualifiedName, "global::$name"))
    } finally {
      winrtDelegatesInFlight -= qualifiedName
    }
    val unnameable: Int? = lambda.unnameableTypeArgumentIndex()
    if (unnameable != null) {
      val refused: BridgeType = lambda.typeArguments[unnameable].unwrapNullable()
      val self: Boolean = refused is BridgeType.Unsupported &&
        refused.rendered == qualifiedName && refused.reason == SELF_REFERENTIAL_DELEGATE
      if (self) return refuse("the WinRT delegate `$name` $SELF_REFERENTIAL_DELEGATE")
      val type: String = lambda.kotlinTypeArguments[unnameable]
      val slot: String = parameters.getOrNull(unnameable)?.name?.asString()
        ?.let { parameter -> "parameter `$parameter` (`$type`)" } ?: "result `$type`"
      return refuse("the $slot of the WinRT delegate `$name` has no crossing")
    }
    if (hidden != null) {
      return BridgeType.Unsupported(
        rendered = qualifiedName,
        reason = hidden,
        boundRefusal = ForwardPlanSkipReason.WINRT_HIDDEN_FROM_CSHARP,
      )
    }
    recordBoxed(lambda.typeArguments)
    winrtSpellings += "global::$name"
    return refuse(
      "a WinRT delegate crosses only as a parameter, a return or a property of a synchronous " +
        "member of a class, an object or a file",
      lambda,
    )
  }

  /**
   * ADR-245 decision 9: a `kotlin-winrt` struct, a plain class whose `Metadata` companion is its
   * `NativeStructAdapter`. Named from its `struct(<WinRT name>;...)` signature (no struct has a
   * name-table row) and spelled as the CsWinRT struct, or its `System.Numerics` twin. It is a WIRE
   * value class over `ByteArray` (ADR-235): its ABI bytes cross, written and read by `Metadata` in
   * Kotlin and by `MemoryMarshal` in C#, so only a blittable one crosses.
   */
  private fun winrtStruct(
    declaration: KSClassDeclaration,
    qualifiedName: String,
    signature: String,
    row: WinRTName?,
  ): BridgeType {
    fun refuse(reason: ForwardPlanSkipReason, why: String): BridgeType =
      BridgeType.Unsupported(rendered = qualifiedName, reason = why, boundRefusal = reason)

    val name: String = signature.removePrefix(KotlinWinRTContract.STRUCT_PREFIX)
      .substringBefore(';').substringBefore(')')
    if (!KotlinWinRTContract.isProjected(name, context.winrtProjections)) {
      return refuse(
        ForwardPlanSkipReason.WINRT_UNDECLARED_PROJECTION,
        "`$name` is outside the Windows SDK projection",
      )
    }
    // An API contract marker (`struct(Windows.Foundation.FoundationContract;)`) has no fields and
    // no adapter: there is no value to carry.
    val adapter: Boolean = declaration.declarations
      .filterIsInstance<KSClassDeclaration>()
      .filter { nested -> nested.isCompanionObject }
      .any { companion ->
        companion.getAllSuperTypes().any { supertype ->
          supertype.declaration.qualifiedName?.asString() == KotlinWinRTContract.STRUCT_ADAPTER
        }
      }
    if (!adapter) {
      return refuse(
        ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE,
        "kotlin-winrt projects `$name` with no Metadata adapter to read it through",
      )
    }
    if (!isBlittableWinRTStruct(signature)) {
      return BridgeType.Unsupported(
        rendered = qualifiedName,
        reason = "the WinRT struct `$name` has a field C# does not read as its own bytes",
        boundRefusal = ForwardPlanSkipReason.WINRT_NON_BLITTABLE_STRUCT,
      )
    }
    // Review of #632: ABSENT last, so every refusal above keeps its own code.
    row?.hiddenFromCSharp()?.let { why ->
      return refuse(ForwardPlanSkipReason.WINRT_HIDDEN_FROM_CSHARP, why)
    }
    return BridgeType.ValueClass(
      qualifiedName = qualifiedName,
      underlying = BridgeType.ByteArray,
      underlyingPropertyName = WINRT_STRUCT_BYTES,
      csharpType = "global::${KotlinWinRTContract.MAPPED_STRUCTS[name] ?: name}",
      winrtStruct = true,
    ).also { struct ->
      winrtSpellings += struct.csharpType
      winrtValues += struct
    }
  }

  /**
   * ADR-245 decision 7: a `kotlin-winrt` enum, `value class E(override val abiValue: Int)` (or
   * `UInt` for a `u4` flags enum), is ADR-014's value class over that underlying, spelled as the
   * CsWinRT enum [name] in C#. Any raw value crosses: the public constructor takes one, and a C#
   * enum holds any value of its underlying type. [abi] is the underlying and its property name,
   * from [winrtEnumAbi]; the enum is recorded only here, once every refusal has passed.
   */
  private fun winrtEnum(
    qualifiedName: String,
    name: String,
    abi: Pair<BridgeType, String>,
  ): BridgeType {
    val (underlying: BridgeType, property: String) = abi
    return BridgeType.ValueClass(
      qualifiedName = qualifiedName,
      underlying = underlying,
      underlyingPropertyName = property,
      csharpType = "global::$name",
      csharpEnum = true,
    ).also { enum ->
      winrtSpellings += enum.csharpType
      winrtValues += enum
    }
  }

  /** A `kotlin-winrt` enum's `Int` or `UInt` underlying and its property name, or null if not. */
  private fun KSClassDeclaration.winrtEnumAbi(): Pair<BridgeType, String>? {
    val parameter: KSValueParameter = primaryConstructor?.parameters?.singleOrNull() ?: return null
    val underlying: BridgeType = classify(parameter.type.resolve())
    val wide: Boolean = underlying == BridgeType.Primitive(PrimitiveKind.INT) ||
      underlying == BridgeType.Primitive(PrimitiveKind.UINT)
    val property: String? = parameter.name?.asString()
    return if (wide && property != null) underlying to property else null
  }

  /**
   * ADR-074 Decision 2 (2a): erase an `actual typealias` to its target and classify that instead
   * — the C# type is always the target's, never the `expect`'s, exactly as an ordinary
   * `typealias` is erased under ADR-018. v1 admits only a redirect to a plain, non-generic class
   * (Consequences, "deferred" list); anything else, including a target the forward direction
   * cannot otherwise export, takes the `SKIPPED_ACTUAL_TYPEALIAS_TARGET` path via
   * [BridgeType.Unsupported.isActualTypeAliasTarget] rather than the generic
   * `SKIPPED_UNEXPORTED_DEPENDENCY_TYPE`/`SKIPPED_UNSUPPORTED_TYPE` messages, since a platform
   * library or stdlib type can never be brought into scope with `include(...)`.
   */
  private fun classifyActualTypeAliasTarget(
    expectQualifiedName: String,
    target: KSClassDeclaration,
  ): BridgeType {
    val targetQualifiedName: String? = target.qualifiedName?.asString()
    if (targetQualifiedName == null || target.typeParameters.isNotEmpty()) {
      return BridgeType.Unsupported(
        targetQualifiedName ?: target.simpleName.asString(),
        "actual typealias target is not a plain, non-generic class",
        isActualTypeAliasTarget = true,
        actualTypeAliasExpectName = expectQualifiedName,
      )
    }
    val classified: BridgeType = classifyNonNullable(target.asStarProjectedType())
    // ADR-107 does not extend to an `expect class` actualized onto a stdlib throwable: the
    // envelope binds a Throwable-typed *value* (ADR-201), not a whole type, so this stays ADR-074's
    // named actual-typealias-target skip rather than silently becoming a System.Exception.
    if (classified is BridgeType.Throwable) {
      return BridgeType.Unsupported(
        targetQualifiedName,
        "actual typealias target is a Kotlin throwable, which binds only as a value, never as a " +
            "declared C# type",
        isActualTypeAliasTarget = true,
        actualTypeAliasExpectName = expectQualifiedName,
      )
    }
    if (classified is BridgeType.Unsupported) {
      return classified.copy(
        isActualTypeAliasTarget = true,
        actualTypeAliasExpectName = expectQualifiedName,
      )
    }
    return classified
  }

  /**
   * ADR-066 amendment: the closure's refusal for this name when it is a refusal an author can act
   * on by changing the export SCOPE, rather than the "declared by its owner's walk, if at all"
   * marker. The class, enum and interface membership gates consult this ahead of their nested
   * test, so a nested dependency declaration outside the scope reports the `include(...)` remedy
   * that repairs the build instead of a move-to-the-top-level one that cannot.
   *
   * [ForwardAdmissionRefusal.NESTED_DECLARATION] is deliberately the only value filtered out: it
   * is the closure saying "not admitted here, ask ADR-133's owner walk", which is precisely what
   * the nested gates already report.
   */
  private fun scopeRefusal(qualifiedName: String): ForwardAdmissionRefusal? =
    context.refusedDependencyTypes[qualifiedName]
      ?.takeIf { refusal -> refusal != ForwardAdmissionRefusal.NESTED_DECLARATION }

  /**
   * ADR-040: an interface at an ordinary (non ADR-039 add/remove-pair) position. Mirrors the
   * [ObjectHandle] membership check exactly, but the public spelling is `I$simpleName` (the
   * projected interface) and the construction spelling is `$simpleName` (the generated backing
   * wrapper class) — both qualified together under the same unconditional rule
   * [csharpTypeNameFor] applies to a class/object handle (issue #41).
   */
  private fun interfaceType(declaration: KSClassDeclaration, qualifiedName: String): BridgeType {
    if (qualifiedName !in context.exportedObjectHandles) {
      // Issue #54, the enum branch's rule verbatim: ADR-133/134's owner walk is the sole declarer
      // of a nested interface, so a nested name missing here is one that walk deferred or one
      // whose C# name collided, and the `include(...)` hint would be actively wrong for it. The
      // nested test therefore runs FIRST, and only a top-level cross-module interface takes the
      // scope-widening route, with the ADR-066 amendment's one exception, shared with the class
      // and enum branches: a nested interface the closure refused on SCOPE grounds wants the scope
      // remedy, not this one.
      if (declaration.parentDeclaration != null && scopeRefusal(qualifiedName) == null) {
        return BridgeType.Unsupported(
          qualifiedName,
          "a nested interface with no C# nested interface declared for it",
          isUndeclaredInterface = true,
        )
      }
      val isUnexportedDependency: Boolean = declaration.containingFile == null
      // ADR-151: the interface twin of the class fall-through's stdlib gate.
      if (isUnexportedDependency && qualifiedName.isStdlibPackage()) {
        return unmappedStdlibType(qualifiedName)
      }
      return BridgeType.Unsupported(
        qualifiedName,
        if (isUnexportedDependency) {
          "declared in a dependency module whose package is outside the export scope"
        } else {
          "declaration is not in the exported object-handle set"
        },
        isUnexportedDependency = isUnexportedDependency,
        unexportedDependencyRefusal = context.refusedDependencyTypes[qualifiedName],
      )
    }
    // ADR-133: the enclosing scope, with the `I` on the LAST segment only (`Owner.IListener`).
    // `I` + nestedCsName() would give the nonexistent `IOwner.Listener`, and the bare simple name
    // would give a namespace-root `IListener` nothing declares (CS0246).
    val simpleName: String = declaration.nestedCsName()
    val interfaceName: String = declaration.nestedInterfaceCsName()
    if (context.rootNamespace.isEmpty()) {
      return BridgeType.Interface(
        qualifiedName,
        csharpType = interfaceName,
        backingType = simpleName,
      )
    }
    val namespace: String = mapPackageToNamespace(
      declaration.packageName.asString(),
      context.rootPackage,
      context.rootNamespace,
    )
    return BridgeType.Interface(
      qualifiedName,
      csharpType = "global::$namespace.$interfaceName",
      backingType = "global::$namespace.$simpleName",
    )
  }

  /**
   * The public C# spelling of a class/object handle or a value class, always fully qualified as
   * `global::{namespace}.{Name}` — the enum branch's shape, verbatim.
   *
   * ADR-066 originally kept a *module-local* declaration bare and qualified only an admitted
   * dependency-module type, on the reasoning that a module-local type always shares its
   * referencing class's namespace. Issue
   * [#41](https://github.com/xxfast/kotlin-native-nuget/issues/41) disproved that: a module's own
   * sub-package maps to a sub-namespace (`TestLibrary.Issue41`), so a root-namespace class
   * referencing it emitted a bare `Issue41Thing` in its property, constructor-parameter,
   * `new List<T>(count)`, `FromHandle<T>`, `new T(handle)` and `Copy` positions and `Interop.cs`
   * failed `CS0246` — reported in the field against `joreilly/PeopleInSpace#503`. The classifier
   * is deliberately position-agnostic (it never sees which namespace the *referencing*
   * declaration lands in), so "same namespace stays bare" is not a decision it can make
   * correctly; qualifying unconditionally is. `global::` is legal everywhere a [BridgeType]'s
   * `csharpType` is rendered — every one of those positions is a type reference (parameter and
   * return types, casts, `new T(...)`, `out T x`, generic arguments), never an identifier.
   *
   * The one bare case left is an empty [ForwardBridgeTypeContext.rootNamespace], where there is
   * no namespace to qualify against at all.
   */
  /**
   * ADR-199: a reference to a generic sealed type or one of its arms, spelled with the use site's
   * arguments (`global::Ns.Outcome<int>`, `global::Ns.Outcome.Err<global::...KotlinNothing>`) and
   * read back in Kotlin at its applied type (`pkg.Outcome<kotlin.Int>`), or a named refusal.
   * ADR-208: and a reference to any exported generic class (`global::Ns.Box<string>`), whose
   * refusal is an unsupported type rather than a sealed position.
   */
  private fun genericReference(
    type: KSType,
    declaration: KSClassDeclaration,
    qualifiedName: String,
    // ADR-222: a generic interface spells its `I` name and has no `new` to register.
    path: String = csharpTypeNameFor(declaration),
    register: Boolean = true,
  ): BridgeType {
    val isSealed: Boolean = declaration.isGenericSealedType()
    // The C# arm's parameters, each with the Kotlin type it is instantiated at and the Kotlin
    // parameter whose bound it must satisfy.
    val parent: KSClassDeclaration? =
      declaration.forwardArmSealedParent()?.takeIf { it.isGenericSealedType() }
    fun refused(why: String): BridgeType = if (isSealed || parent != null) {
      BridgeType.SpecializedProtocol("$SEALED_HELPER_PREFIX$qualifiedName", sealedRefusal = why)
    } else {
      BridgeType.Unsupported(qualifiedName, why, isGenericRefusal = true)
    }

    val arguments: List<KSTypeArgument> = type.arguments
    // ADR-237: a star projection reads at its parameter's bound, `Any?` (C# `object?`) when it has
    // none, so `Satchel<*>` is `Satchel<object?>`. A use-site `in` or `out` projection is refused.
    val hasProjection: Boolean = arguments.any { argument ->
      argument.variance != Variance.STAR &&
        (argument.variance != Variance.INVARIANT || argument.type == null)
    }
    if (hasProjection) {
      return refused(
        "`${type.kotlinSpelling(keepProjections = true)}` is a use-site projection, and C# has " +
            "no projection of a generic class",
      )
    }
    val shape: ForwardSealedArmShape? = parent?.let { declaration.forwardSealedArmShape(it) }
    val own: Map<String, KSType> = declaration.typeParameters
      .zip(arguments)
      .associate { (parameter, argument) ->
        val resolved: KSType = if (argument.variance == Variance.STAR) {
          parameter.bounds.firstOrNull()?.resolve()
            ?: return refused("`${parameter.name.asString()}` has no bound to read `*` at")
        } else {
          checkNotNull(argument.type).resolve()
        }
        parameter.name.asString() to resolved
      }
    val slots: List<Pair<KSType, KSTypeParameter>> = if (shape == null) {
      declaration.typeParameters.map { parameter ->
        own.getValue(parameter.name.asString()) to parameter
      }
    } else {
      shape.parameters.map { slot ->
        val ownParameter: KSTypeParameter? = slot.own
        if (ownParameter != null) {
          own.getValue(ownParameter.name.asString()) to ownParameter
        } else {
          val fixed: KSType = slot.fixed
            ?: return refused("its arm `${declaration.simpleName.asString()}` fixes no argument " +
                "for `${slot.csharpName}`")
          fixed to slot.source
        }
      }
    }
    var closed = true
    val openArguments: MutableList<BridgeType.ObjectHandle> = mutableListOf()
    val openValueClasses: MutableList<String> = mutableListOf()
    val spelled: List<String> = slots.map { (argument, parameter) ->
      if (argument.isNothing()) {
        // C6: the marker is a plain class, so it fails any bound but `notnull`.
        val bound: KSType? = parameter.bounds.map { it.resolve() }
          .firstOrNull { bound -> bound.declaration.qualifiedName?.asString() != "kotlin.Any" }
        if (bound != null) {
          val constraint: String = runCatching {
            classifyNonNullable(bound.makeNotNullable()).sealedAsHandle().forwardPublicCsharpType()
          }.getOrElse { bound.declaration.simpleName.asString() }
          return refused("`KotlinNothing` does not satisfy `where ${parameter.name.asString()} : " +
              "$constraint`, the bound C# restates for `Nothing`")
        }
        return@map KOTLIN_NOTHING_CSHARP
      }
      // ADR-208 part E: a closed flow argument of a plain generic class materialises through its
      // own generated collect export. A generic sealed reference keeps the refusal below.
      if (!isSealed && parent == null && argument.isFlowTypeArgument()) {
        return@map when (val reading = flowArgument(argument.makeNotNullable(), declaration)) {
          is ForwardFlowArgumentReading.Refused -> return refused(reading.why)
          is ForwardFlowArgumentReading.Bound -> {
            val flow: ForwardFlowArgument = reading.argument
            closedFlowArguments.getOrPut(flow.csharpType) { flow }
            val flowName: String? = argument.expandAliases().declaration.qualifiedName?.asString()
            if (flowName in MUTABLE_STATE_FLOW_TYPES) {
              val spelling: String = argument.makeNotNullable().forwardKotlinArgumentSpelling()
              readOnlyMutableStateFlowArguments.getOrPut(spelling) { declaration }
            }
            flow.csharpType + if (argument.isMarkedNullable) "?" else ""
          }
        }
      }
      val classified: BridgeType = classify(argument).sealedAsHandle()
      if (!classified.isErasedTypeArgument()) {
        return refused("the erased wire cannot read its type argument " +
            "`${argument.kotlinSpelling(keepProjections = true)}`")
      }
      if (argument.mentionsAnyTypeParameter()) {
        closed = false
        // ADR-216 amendment: an open nested instantiation the member fills the slot for. A
        // generic sealed handle counts too (second amendment): its slot reads `FromHandle`.
        val nested: BridgeType =
          if (classified is BridgeType.Nullable) classified.type else classified
        if (nested is BridgeType.ObjectHandle) {
          openArguments += nested.openArguments
          if (nested.open) openArguments += nested
        }
        if (nested is BridgeType.ObjectHandle) openValueClasses += nested.openValueClasses
        if (nested is BridgeType.ValueClass && nested.isDeclaredGeneric()) {
          openValueClasses += nested.csharpType
        }
      }
      classified.forwardPublicCsharpType()
    }
    val csharpType: String =
      if (spelled.isEmpty()) path else "$path<${spelled.joinToString(", ")}>"
    val kotlinReadType: String? = if (declaration.typeParameters.isEmpty()) {
      null
    } else {
      "$qualifiedName<${own.values.joinToString(", ") { it.forwardKotlinArgumentSpelling() }}>"
    }
    val backing: String? = declaration.abstractBackingName()
    val constructType: String? = backing?.let { name ->
      if (spelled.isEmpty()) "$path.$name" else "$path.$name<${spelled.joinToString(", ")}>"
    }
    if (closed && register) {
      val key: String = csharpType.removePrefix("global::")
      closedInstantiations[key] = if (isSealed) {
        "$csharpType.FromHandle(handle)"
      } else {
        "new ${constructType ?: csharpType}(handle, out _)"
      }
    }
    val handle = BridgeType.ObjectHandle(
      qualifiedName,
      csharpType = csharpType,
      viaDiscriminator = isSealed,
      kotlinReadType = kotlinReadType,
      constructType = constructType,
      openArguments = openArguments.distinctBy { it.csharpType },
      openValueClasses = openValueClasses.distinct(),
      open = !closed,
      kotlinTypeVariableReadType =
        if (closed) null else type.makeNotNullable().forwardKotlinDeclaredSpelling(),
      typeVariables = if (closed) emptyList() else type.mentionedTypeParameterNames(),
    )
    return if (isSealed) {
      BridgeType.SpecializedProtocol("$SEALED_HELPER_PREFIX$qualifiedName", sealedHandle = handle)
    } else {
      handle
    }
  }

  private fun csharpTypeNameFor(classDeclaration: KSClassDeclaration): String {
    // The name carries its enclosing scope ([nestedCsName]): a sealed subclass is *declared* as a
    // nested C# class under ADR-009 (`Shape.Circle`), so spelling it `Circle` at a member type
    // position names a type that does not exist and fails Interop.cs with CS0234.
    val nestedName: String = classDeclaration.nestedCsName()
    if (context.rootNamespace.isEmpty()) return nestedName
    val namespace: String = mapPackageToNamespace(
      classDeclaration.packageName.asString(),
      context.rootPackage,
      context.rootNamespace,
    )
    return "global::$namespace.$nestedName"
  }

  /**
   * ADR-107 / ADR-201: whether this declaration is `kotlin.Throwable` or inherits from it, from
   * the stdlib, a dependency klib or this module alike. Only asked of a type outside
   * `exportedObjectHandles` (the caller's guard), so an exported user exception class keeps its
   * ObjectHandle binding (ADR-107 decision 3) and a module-local unexported one binds as the
   * envelope instead of skipping as an undeclared type. A failure to resolve leaves the type on
   * the membership test below rather than mis-binding.
   */
  private fun KSClassDeclaration.isThrowable(): Boolean {
    if (qualifiedName?.asString() == "kotlin.Throwable") return true
    return getAllSuperTypes().any { supertype ->
      supertype.declaration.qualifiedName?.asString() == "kotlin.Throwable"
    }
  }

  private fun valueClass(
    declaration: KSClassDeclaration,
    qualifiedName: String,
    useSite: KSType,
  ): BridgeType {
    val arguments: List<KSTypeArgument> = useSite.arguments
    // The membership gate the value-class branch never had, ahead of the underlying checks: since
    // ADR-134 a nested value class IS declared as a `readonly record struct` under an admitted
    // owner, so a nested one missing from `exportedValueClasses` is one the owner walk deferred (a
    // generic or `enum class` owner) or one whose C# name collided -- and [csharpTypeNameFor]
    // spells it `Owner.Name` regardless, leaving `Interop.cs` referring to a struct nothing
    // declares (CS0426/CS0234). Skip named instead, exactly as the enum, interface and class
    // branches do.
    //
    // Deliberately NOT the full membership test those three use: `kotlin.Result` is a top-level
    // value class that is in no export set and must keep classifying as a `ValueClass` for
    // ADR-108's return-position rewrite, so only a nested value class is gated here. A top-level
    // one outside the set is spelled exactly as it was before.
    val isUndeclaredNestedValueClass: Boolean = declaration.parentDeclaration != null &&
        qualifiedName !in context.exportedValueClasses
    if (isUndeclaredNestedValueClass) {
      // ADR-066 amendment, the class branch's rule verbatim: a nested declaration the closure
      // refused on SCOPE grounds wants `include(...)`, not "move it to the top level".
      val scopeRefusal: ForwardAdmissionRefusal? = scopeRefusal(qualifiedName)
      if (scopeRefusal != null) {
        return BridgeType.Unsupported(
          qualifiedName,
          "declared in a dependency module whose package is outside the export scope",
          isUnexportedDependency = true,
          unexportedDependencyRefusal = scopeRefusal,
        )
      }
      return BridgeType.Unsupported(
        qualifiedName,
        "a nested value class with no C# nested record struct declared for it",
        isUndeclaredValueClass = true,
      )
    }

    // ROADMAP line 38, folded into ADR-154 §4: the TOP-LEVEL dependency value class. Until this
    // gate, a value class the closure refused on scope grounds was still spelled
    // `global::Ns.Eartag` at every position (and `new global::Ns.Eartag(...)` at a return), with no
    // diagnostic at all, against a struct nothing ever declared: CS0246 in the consumer's build,
    // from a member the author was never told about. Per-type `admit(...)` makes it far easier to
    // reach, since a dependency class's members routinely mention sibling value classes.
    //
    // Keyed on the closure's SCOPE refusal, never on "absent from `exportedValueClasses`": that
    // wider test would refuse `kotlin.Result`, which is a top-level value class in no export set
    // and must keep classifying as a `ValueClass` for ADR-108's payload rewrite. `Result` is
    // recorded refused `NOT_INCLUDED` (it is not an INTRINSIC_TERMINAL of the closure), so the
    // carve-out is explicit rather than incidental. `Duration` and `Uuid` ARE terminals and never
    // reach here; if another stdlib value class ever does, it lands on this named skip rather than
    // on an undeclared spelling, which is the safe direction.
    val topLevelScopeRefusal: ForwardAdmissionRefusal? = scopeRefusal(qualifiedName)
      ?.takeIf { declaration.parentDeclaration == null && qualifiedName != RESULT_QUALIFIED_NAME }
    if (topLevelScopeRefusal != null) {
      return BridgeType.Unsupported(
        qualifiedName,
        "declared in a dependency module whose package is outside the export scope",
        isUnexportedDependency = true,
        unexportedDependencyRefusal = topLevelScopeRefusal,
      )
    }
    val underlyingParam = declaration.primaryConstructor?.parameters?.singleOrNull()
      ?: return BridgeType.Unsupported(
        qualifiedName,
        "value class must have exactly one underlying property",
      )
    val underlyingPropertyName: String = underlyingParam.name?.asString()
      ?: return BridgeType.Unsupported(
        qualifiedName,
        "value class underlying parameter must be named",
      )
    // A top-level value class the processor declares no record struct for: its underlying is one
    // no value-class wire carries (`Char`, `Instant`, another value class, a collection), so
    // `NugetProcessor` named it once and kept it out of `exportedValueClasses`, the set the
    // renderer declares from. Classifying it as a `ValueClass` anyway let every position that asks
    // "can the component cross" spell a struct nothing declares: a `List<Initial>` component, a
    // `Flow`/`StateFlow` element, an erased generic argument (CS0234 in the consumer's build). It
    // is the same answer the nested gate above gives, on the same set, so "is it spelled" and "is
    // it declared" cannot disagree at any position. `kotlin.Result` is in no export set and keeps
    // classifying as a `ValueClass` for ADR-108's rewrite, as above.
    val hasNoRecordStruct: Boolean = declaration.parentDeclaration == null &&
        qualifiedName != RESULT_QUALIFIED_NAME && qualifiedName !in context.exportedValueClasses
    if (hasNoRecordStruct) {
      val underlying: KSType = underlyingParam.type.resolve()
      val underlyingName: String = underlying.declaration.qualifiedName?.asString()
        ?: underlying.declaration.simpleName.asString()
      return BridgeType.Unsupported(
        qualifiedName,
        "a value class with no C# record struct declared for it",
        isUndeclaredValueClass = true,
        valueClassUnderlying = underlyingName + if (underlying.isMarkedNullable) "?" else "",
      )
    }
    // ADR-108: carry the classified type arguments so the planner can see `Result<T>`'s payload.
    // A star projection (`type == null`) contributes nothing, which is what keeps `Result<*>` on
    // its named skip.
    val typeArguments: List<BridgeType> = arguments.mapNotNull { argument ->
      argument.type?.let { reference -> classify(reference.resolve()) }
    }
    if (declaration.typeParameters.isNotEmpty() && qualifiedName != RESULT_QUALIFIED_NAME) {
      return genericValueClass(
        declaration,
        qualifiedName,
        useSite,
        underlyingParam.type.resolve(),
        underlyingPropertyName,
      )
    }
    // `kotlin.Result`'s underlying `value: Any?` is internal, so no value-class wire may read or
    // construct it: only ADR-108's rewrite (which reads [typeArguments]) carries a `Result`. It is
    // refused explicitly, since `Any?` itself now crosses (ADR-237).
    val classifiedUnderlying: BridgeType = if (qualifiedName == RESULT_QUALIFIED_NAME) {
      BridgeType.Unsupported(qualifiedName, "`kotlin.Result` has an internal underlying value")
    } else {
      classify(underlyingParam.type.resolve())
    }
    return BridgeType.ValueClass(
      qualifiedName,
      classifiedUnderlying,
      underlyingPropertyName,
      csharpType = csharpTypeNameFor(declaration),
      typeArguments = typeArguments,
    )
  }

  /**
   * ADR-220: a use of a declared generic value class. The matching use-site argument is
   * substituted into an own-`T` underlying, so `Sticker<Int>` is a value class over `Int` to every
   * planner and emitter downstream; a phantom underlying (`Decal<T>(val serial: Long)`) is
   * classified as declared. Only the C# spelling carries the arguments (`Sticker<int>`).
   */
  private fun genericValueClass(
    declaration: KSClassDeclaration,
    qualifiedName: String,
    useSite: KSType,
    underlying: KSType,
    underlyingPropertyName: String,
  ): BridgeType {
    val arguments: List<KSTypeArgument> = useSite.arguments
    val resolved: List<KSType> = arguments.map { argument ->
      val reference = argument.type
      if (argument.variance != Variance.INVARIANT || reference == null) {
        return BridgeType.Unsupported(
          qualifiedName,
          "a use-site projection of a generic value class has no C# spelling",
        )
      }
      reference.resolve()
    }
    val index: Int = declaration.typeParameters.indexOfFirst { parameter ->
      underlying.declaration is KSTypeParameter &&
          parameter.name.asString() == underlying.declaration.simpleName.asString()
    }
    val substituted: KSType = when {
      index >= 0 -> {
        val argument: KSType = resolved[index]
        if (underlying.isMarkedNullable) argument.makeNullable() else argument
      }
      // A collection of its own `T` (`Bundle<T>(val items: List<T>)`): the underlying property read
      // as a member of the use site substitutes every argument, at any depth (`List<Int>`).
      underlying.arguments.isNotEmpty() -> declaration.getDeclaredProperties()
        .first { property -> property.simpleName.asString() == underlyingPropertyName }
        .asMemberOf(useSite.makeNotNullable())
      else -> underlying
    }
    val classifiedUnderlying: BridgeType = classify(substituted)
    // An own-`T` instantiation over an underlying no value-class wire carries (`Sticker<Char>`,
    // `Sticker<List<Int>>`) is exactly the non-generic refusal, so it skips the same way.
    val isOwnTypeParameter: Boolean = classifiedUnderlying is BridgeType.TypeParameter ||
        (classifiedUnderlying as? BridgeType.Nullable)?.type is BridgeType.TypeParameter
    val role: ForwardValueClassUnderlying = classifiedUnderlying.valueClassUnderlyingRole()
    if (!isOwnTypeParameter && role == ForwardValueClassUnderlying.REFUSED) {
      return BridgeType.Unsupported(
        qualifiedName,
        "a value class with no C# record struct declared for it",
        isUndeclaredValueClass = true,
        valueClassUnderlying = substituted.kotlinSpelling(keepProjections = true),
      )
    }
    // A `T?` underlying (`Opt<T>(val value: T?)`) or a collection of `T?` (`Gappy<T>(val items:
    // List<T?>)`): C# reads an unconstrained `T?` as `T` for a value type, so `Opt<Int>` is spelled
    // `Opt<int?>` to keep its null. A reference type keeps its spelling (`Opt<string>`).
    val nullableUses: List<Boolean> = declaration.typeParameters.mapIndexed { position, parameter ->
      val name: String = parameter.name.asString()
      val usedNullable: Boolean = if (index >= 0) position == index && underlying.isMarkedNullable
      else underlying.mentionsNullableTypeParameter(name)
      usedNullable && classify(resolved[position].makeNullable()).isNullableValueTypeReceiver()
    }
    val spelled: List<String> = resolved.mapIndexed { position, argument ->
      val classified: BridgeType =
        classify(if (nullableUses[position]) argument.makeNullable() else argument).sealedAsHandle()
      val unspellable: Boolean = classified is BridgeType.SpecializedProtocol ||
          classified is BridgeType.RawKSType || classified is BridgeType.Unsupported ||
          classified is BridgeType.RawCollection
      if (unspellable) {
        return BridgeType.Unsupported(
          qualifiedName,
          "its type argument `${argument.kotlinSpelling(keepProjections = true)}` has no C# " +
              "spelling",
        )
      }
      classified.forwardPublicCsharpType()
    }
    val classifiedArguments: List<BridgeType> = resolved.map { argument -> classify(argument) }
    val csharpType = "${csharpTypeNameFor(declaration)}<${spelled.joinToString(", ")}>"
    // ADR-228: a closed instantiation reads back at an erased position through one static
    // `Factories` line, so a Kotlin-made value is readable before C# ever touched its struct type.
    val declaredUnderlying = BridgeType.ValueClass(qualifiedName, classify(underlying))
    val open: Boolean = classifiedArguments.any { argument ->
      argument.unwrapNullable() is BridgeType.TypeParameter
    }
    if (!open && declaredUnderlying.hasErasedCrossing()) {
      closedInstantiations[csharpType.removePrefix("global::")] = "$csharpType.NugetUnbox(handle)"
    }
    return BridgeType.ValueClass(
      qualifiedName,
      classifiedUnderlying,
      underlyingPropertyName,
      csharpType = csharpType,
      typeArguments = classifiedArguments,
    )
  }

  private fun collectionType(
    qualifiedName: String,
    arguments: List<KSTypeArgument>,
  ): BridgeType? {
    val kind: CollectionKind = when (qualifiedName) {
      "kotlin.collections.List" -> CollectionKind.LIST
      "kotlin.collections.MutableList" -> CollectionKind.MUTABLE_LIST
      "kotlin.collections.Map" -> CollectionKind.MAP
      "kotlin.collections.MutableMap" -> CollectionKind.MUTABLE_MAP
      "kotlin.collections.Set" -> CollectionKind.SET
      "kotlin.collections.MutableSet" -> CollectionKind.MUTABLE_SET
      else -> return null
    }
    val isMap: Boolean = kind == CollectionKind.MAP || kind == CollectionKind.MUTABLE_MAP
    if (arguments.any { argument -> argument.type == null }) return BridgeType.RawCollection(kind)
    if (isMap) {
      if (arguments.size != 2) return BridgeType.RawCollection(kind)
      val key: KSType = arguments[0].type?.resolve() ?: return BridgeType.RawCollection(kind)
      val value: KSType = arguments[1].type?.resolve() ?: return BridgeType.RawCollection(kind)
      return BridgeType.Collection(kind, key = classify(key), value = classify(value))
    }
    if (arguments.size != 1) return BridgeType.RawCollection(kind)
    val element: KSType = arguments.single().type?.resolve()
      ?: return BridgeType.RawCollection(kind)
    return BridgeType.Collection(kind, element = classify(element))
  }

  private fun knownScalarType(qualifiedName: String): BridgeType? = when (qualifiedName) {
    "kotlin.Boolean" -> BridgeType.Primitive(PrimitiveKind.BOOLEAN)
    "kotlin.Byte" -> BridgeType.Primitive(PrimitiveKind.BYTE)
    "kotlin.UByte" -> BridgeType.Primitive(PrimitiveKind.UBYTE)
    "kotlin.Short" -> BridgeType.Primitive(PrimitiveKind.SHORT)
    "kotlin.UShort" -> BridgeType.Primitive(PrimitiveKind.USHORT)
    "kotlin.Int" -> BridgeType.Primitive(PrimitiveKind.INT)
    "kotlin.UInt" -> BridgeType.Primitive(PrimitiveKind.UINT)
    "kotlin.Long" -> BridgeType.Primitive(PrimitiveKind.LONG)
    "kotlin.ULong" -> BridgeType.Primitive(PrimitiveKind.ULONG)
    "kotlin.Float" -> BridgeType.Primitive(PrimitiveKind.FLOAT)
    "kotlin.Double" -> BridgeType.Primitive(PrimitiveKind.DOUBLE)
    "kotlin.Unit" -> BridgeType.Unit
    else -> null
  }

  /**
   * ADR-160: the [BridgeType.Callback] for a `kotlin.FunctionN` type, or null when either half of
   * the plan's callback lowering cannot carry one of its components, in which case the caller falls
   * through to the `lambda <fqn>` [BridgeType.SpecializedProtocol] and the member takes the named
   * `CALLBACK_PROTOCOL` skip (or keeps its legacy route where one exists).
   *
   * The admitted payload set is exactly ADR-036's table minus what has no crossing convention on
   * any callback route: a primitive by value (`Boolean` over its `Byte` wire), a `String` or an
   * exported object/interface over a handle, an enum over its ordinal. The admitted result set is
   * narrower still, because a value coming OUT of the C# lambda has an ownership question ADR-160
   * left to a sibling item: `Unit`, a primitive by value, or a `String` over the box C# mints and
   * Kotlin releases.
   */
  private fun callbackType(type: KSType): BridgeType.Callback? {
    val arguments: List<KSTypeArgument> = type.arguments
    if (arguments.isEmpty()) return null
    val components: List<BridgeType> = arguments.map { argument ->
      val resolved: KSType = argument.type?.resolve() ?: return null
      // ADR-199: a generic sealed component has no legacy lambda route to fall back to (that route
      // spells a type argument by its bare name), so it rides the plan's callback as its handle.
      val generic: Boolean =
        (resolved.expandAliases().declaration as? KSClassDeclaration)?.isGenericSealedType() == true
      val classified: BridgeType =
        if (generic) classify(resolved).sealedAsHandle() else classify(resolved)
      // ADR-228: a generic value class with a box pair rides the boxed `T` wire as its own box,
      // read back by one cast to its applied spelling. A non-generic one stays a value class,
      // which ADR-239's erased vocabulary carries over the same pair.
      val genericValueClass: Boolean =
        (classified.unwrapNullable() as? BridgeType.ValueClass)?.isDeclaredGeneric() == true
      if (!genericValueClass) return@map classified
      classified.valueClassBoxParameter(resolved.expandAliases())
        ?.let { boxed ->
          if (classified is BridgeType.Nullable) BridgeType.Nullable(boxed) else boxed
        }
        ?: classified
    }
    val parameters: List<BridgeType> = components.dropLast(1)
    val result: BridgeType = components.last()
    val payloads: Boolean = parameters.all { parameter ->
      parameter.isCallbackPayload() || parameter.isBoxedTypeParameter() ||
        parameter.isBoxedCallbackPayload() || parameter.isBoundCallbackPayload() ||
        parameter.isNullableThrowablePayload()
    }
    if (!payloads) return null
    // ADR-224: a bridged generic interface result rides the same owned box a `T` result does.
    val carriesResult: Boolean = result.isCallbackResult() || result.isBoxedTypeParameter() ||
      result.isBridgedInterfaceResult() || result is BridgeType.BoundInterface
    if (!carriesResult) return null
    recordBoxed(components)
    return BridgeType.Callback(parameters, result)
  }

  /**
   * ADR-239: [classify] at a RESULT position. A function type handed out of Kotlin is the
   * [BridgeType.ReturnedLambda] handle on every owner, `suspend` and nullable included, exactly as
   * a lambda property is (ADR-236); every other type is its [classify]. Position-specific because
   * [classify] answers a parameter-position `Callback` or a `lambda` protocol for the same type.
   *
   * Every argument is classified, never refused here: whether C# can spell it is the plan's
   * question ([BridgeType.ReturnedLambda.unnameableTypeArgument]), so an unspellable one is a
   * named skip rather than a fall-through to a protocol with no route. An ADR-009 sealed class
   * argument is carried as its [BridgeType.ObjectHandle], the same unwrap a sealed result takes.
   *
   * ADR-234: a star- or `out`-projected generic value class takes the same caller-supplied method
   * type parameter a star-projected parameter does.
   */
  fun classifyResult(type: KSType): BridgeType = lambdaPropertyOrNull(type)
    ?: starProjectedValueClassOrNull(type, admitsCovariant = true)
    ?: classify(type)

  /**
   * ADR-236: the lambda handle a PROPERTY of function type crosses as, on every owner: the
   * [classifyResult] wire, a `suspend` function type included, and a nullable one wrapped in
   * [BridgeType.Nullable] (the null pointer is the null). Null for any other type.
   */
  fun lambdaPropertyOrNull(type: KSType): BridgeType? {
    val expanded: KSType = type.expandAliases()
    val lambda: BridgeType.ReturnedLambda = lambdaHandleOrNull(expanded) ?: return null
    return if (type.isMarkedNullable || expanded.isMarkedNullable) BridgeType.Nullable(lambda)
    else lambda
  }

  private fun lambdaHandleOrNull(expanded: KSType): BridgeType.ReturnedLambda? {
    val qualifiedName: String = expanded.declaration.qualifiedName?.asString() ?: return null
    val suspend: Boolean = qualifiedName in SUSPEND_LAMBDA_TYPES
    if (qualifiedName !in LAMBDA_TYPES && !suspend) return null
    val resolved: List<KSType?> = expanded.arguments.map { argument -> argument.type?.resolve() }
    if (resolved.isEmpty()) return null
    return lambdaHandle(resolved, suspend).also { lambda -> recordBoxed(lambda.typeArguments) }
  }

  /**
   * The lambda handle over [resolved], a function's parameter types then its result: a function
   * type's arguments (ADR-236), or a `kotlin-winrt` delegate's `invoke` (ADR-245 decision 10).
   */
  private fun lambdaHandle(resolved: List<KSType?>, suspend: Boolean): BridgeType.ReturnedLambda {
    val typeArguments: List<BridgeType> = resolved.map { argument ->
      if (argument == null) {
        BridgeType.Unsupported("an unresolved type argument", "unresolved")
      } else {
        when (val classified: BridgeType = classify(argument)) {
          is BridgeType.SpecializedProtocol -> classified.sealedHandle ?: classified
          is BridgeType.Nullable -> (classified.type as? BridgeType.SpecializedProtocol)
            ?.sealedHandle?.let(BridgeType::Nullable) ?: classified
          // ADR-236: a value class over an exported sealed class crosses through its box pair, the
          // handle its underlying's classification carries (ADR-171).
          is BridgeType.ValueClass -> classified.sealedAsHandle()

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
          is BridgeType.RawKSType,
          is BridgeType.Unsupported,
          is BridgeType.RawCollection,
          is BridgeType.TypeParameter,
            -> classified
        }
      }
    }
    val kotlinTypeArguments: List<String> = resolved.map { argument ->
      val declaration = argument?.expandAliases()?.declaration
      declaration?.qualifiedName?.asString() ?: declaration?.simpleName?.asString()
      ?: "an unresolved type argument"
    }
    return BridgeType.ReturnedLambda(typeArguments, kotlinTypeArguments, suspend)
  }

  /**
   * ADR-210: the [BridgeType.AsyncCallback] for a non-nullable `suspend (T) -> R` of arity 0 to 3,
   * or null for any other type. Position-specific, so [classify] never calls it and a suspend
   * lambda everywhere else stays the `suspend lambda` protocol: the planner and the legacy suspend
   * route ask only at a PARAMETER.
   *
   * Payloads are exactly [isCallbackPayload]. The result is `Unit`, a primitive or `String`:
   * [isCallbackResult] minus `Throwable`, which the ADR leaves refusable in v1 because the End
   * thunk casts the `Task<R>` it names.
   */
  fun asyncCallbackOrNull(type: KSType): BridgeType.AsyncCallback? {
    val expanded: KSType = type.expandAliases()
    // ADR-239: a nullable suspend lambda is the same callback, its C# `null` a zero key.
    val nullable: Boolean = type.isMarkedNullable || expanded.isMarkedNullable
    val qualifiedName: String = expanded.declaration.qualifiedName?.asString() ?: return null
    if (qualifiedName !in SUSPEND_LAMBDA_TYPES) return null
    val arguments: List<KSTypeArgument> = expanded.arguments
    if (arguments.isEmpty() || arguments.size > MAX_ASYNC_CALLBACK_ARITY + 1) return null
    val components: List<BridgeType> = arguments.map { argument ->
      classify(argument.type?.resolve() ?: return null)
    }
    val parameters: List<BridgeType> = components.dropLast(1)
    val result: BridgeType = components.last()
    // ADR-215 lane C: a `T` payload rides lane A's boxed payload, a `T` result an owned box.
    val boxed: Boolean = parameters.all { parameter ->
      parameter.isCallbackPayload() || parameter.isAsyncBoxed() ||
        parameter.isBoxedCallbackPayload() || parameter.isBoundCallbackPayload()
    }
    if (!boxed) return null
    val carriesResult: Boolean = result.isCallbackResult() || result.isAsyncBoxed() ||
      result is BridgeType.BoundInterface
    if (!carriesResult) return null
    recordBoxed(components)
    return BridgeType.AsyncCallback(parameters, result, nullable).also { minted ->
      asyncCallbacks += minted
    }
  }

  /**
   * ADR-210: the [BridgeType.FlowSource] for a non-nullable plain `Flow<T>` whose element is a
   * non-nullable primitive or `String`, or null for any other type. Position-specific like
   * [asyncCallbackOrNull]: a `Flow` everywhere else stays the `flow` protocol. A `StateFlow`, a
   * `SharedFlow` and a `MutableStateFlow` are never this: C# has nothing to make one from.
   */
  fun flowSourceOrNull(type: KSType): BridgeType.FlowSource? {
    val expanded: KSType = type.expandAliases()
    // ADR-210 amendment: a `Flow<T>?` is the same source, a C# `null` crossing as a zero key.
    val nullable: Boolean = type.isMarkedNullable || expanded.isMarkedNullable
    val qualifiedName: String = expanded.declaration.qualifiedName?.asString() ?: return null
    if (qualifiedName !in PLAIN_FLOW_TYPES) return null
    val projection: KSTypeArgument = expanded.arguments.singleOrNull() ?: return null
    // ADR-237: a star-projected element is a Kotlin `Any?`, C# `object?`.
    val element: BridgeType = if (projection.variance == Variance.STAR) {
      BridgeType.Nullable(BridgeType.TypeParameter.ANY)
    } else {
      val argument: KSType = projection.type?.resolve() ?: return null
      val classified: BridgeType = classify(argument)
      // ADR-228: a value class element crosses as its own box, the boxed `T` wire.
      classified.valueClassBoxParameter(argument.expandAliases())
        ?.let { boxed ->
          if (classified is BridgeType.Nullable) BridgeType.Nullable(boxed) else boxed
        }
        ?: classified
    }
    // ADR-215 lane C: a `T` element is read as an owned box (`CurrentBoxed()`).
    // ADR-245 slice 5: a bound element rides the same owned box, given by its `BoundBoxers` entry.
    val bound: BridgeType.BoundInterface? = element.unwrapNullable() as? BridgeType.BoundInterface
    val readsAsScalar: Boolean = element == BridgeType.String || element is BridgeType.Primitive
    val readsAsBox: Boolean = element.isAsyncBoxed() || bound?.isErasable() == true
    val readable: Boolean = readsAsScalar || readsAsBox
    if (bound != null && readable) boundInterfaces += bound
    if (!readable) return null
    return BridgeType.FlowSource(element, nullable).also { minted -> flowSources += minted }
  }

  /**
   * ADR-238: [classify] at an extension RECEIVER. A receiver is an input, so it takes
   * [classifyParameter]'s generic interface; and a star-projected exported generic class or
   * collection (`Bindle<*>`, `List<*>`) gets one synthesized C# method type parameter per star
   * (`IsPacked<TBindle>(this Bindle<TBindle> receiver)`), as ADR-226's star-projected value class
   * parameter does. The projection refusal stays at every other position.
   */
  fun classifyReceiver(type: KSType): BridgeType =
    genericInterfaceOrNull(type)
      ?: starProjectedReceiverOrNull(type)
      ?: classify(type)

  private fun starProjectedReceiverOrNull(type: KSType): BridgeType? {
    val expanded: KSType = type.expandAliases()
    val declaration: KSClassDeclaration = expanded.declaration as? KSClassDeclaration ?: return null
    val arguments: List<KSTypeArgument> = expanded.arguments
    if (arguments.isEmpty() || arguments.any { argument -> argument.variance != Variance.STAR }) {
      return null
    }
    val qualifiedName: String = declaration.qualifiedName?.asString() ?: return null
    val simpleName: String = declaration.simpleName.asString()
    val names: List<String> = arguments.indices.map { index ->
      STAR_TYPE_PARAMETER_PREFIX + simpleName + if (arguments.size == 1) "" else "${index + 1}"
    }
    val stars: List<BridgeType> = names.map { name ->
      BridgeType.Nullable(
        BridgeType.TypeParameter(name, nullableFromBound = true, kotlinName = STAR_KOTLIN_NAME),
      )
    }
    val kind: CollectionKind? = when (qualifiedName) {
      "kotlin.collections.List" -> CollectionKind.LIST
      "kotlin.collections.MutableList" -> CollectionKind.MUTABLE_LIST
      "kotlin.collections.Map" -> CollectionKind.MAP
      "kotlin.collections.MutableMap" -> CollectionKind.MUTABLE_MAP
      "kotlin.collections.Set" -> CollectionKind.SET
      "kotlin.collections.MutableSet" -> CollectionKind.MUTABLE_SET
      else -> null
    }
    val projected: BridgeType = when {
      kind == CollectionKind.MAP || kind == CollectionKind.MUTABLE_MAP ->
        BridgeType.Collection(kind, key = stars.first(), value = stars.last())

      kind != null -> BridgeType.Collection(kind, element = stars.single())
      declaration.classKind == ClassKind.CLASS && Modifier.INNER !in declaration.modifiers &&
          qualifiedName in context.exportedObjectHandles &&
          !declaration.isGenericSealedType() && declaration.forwardArmSealedParent() == null ->
        BridgeType.ObjectHandle(
          qualifiedName,
          csharpType = "${csharpTypeNameFor(declaration)}<${names.joinToString(", ")}>",
          kotlinReadType = "$qualifiedName<${names.joinToString(", ") { "*" }}>",
          starTypeParameters = names,
        )

      else -> return null
    }
    return if (expanded.isMarkedNullable) BridgeType.Nullable(projected) else projected
  }

  /** [classify] at a parameter position: ADR-210's two asynchronous shapes first. */
  fun classifyParameter(type: KSType): BridgeType =
    erasedBridgeRefusal(type)
      ?: asyncCallbackOrNull(type)
      ?: flowSourceOrNull(type)
      ?: genericInterfaceOrNull(type)
      ?: starProjectedValueClassOrNull(type)
      ?: classify(type)

  /**
   * ADR-226: a star-projected generic value class PARAMETER (`Sticker<*>`) over its own `T`
   * underlying, as a C# method type parameter the caller picks
   * (`string Starred<TSticker>(Sticker<TSticker> sticker)`), named
   * [STAR_TYPE_PARAMETER_PREFIX] plus the class. Kotlin re-wraps the boxed underlying as
   * `Sticker<Any?>`, which is a `Sticker<*>`. The planner declares the synthesized parameter on
   * the C# method. Null for anything else.
   */
  private fun starProjectedValueClassOrNull(
    type: KSType,
    admitsCovariant: Boolean = false,
  ): BridgeType? {
    val expanded: KSType = type.expandAliases()
    val declaration: KSClassDeclaration = expanded.declaration as? KSClassDeclaration ?: return null
    if (!declaration.isValueClass() || declaration.typeParameters.size != 1) return null
    val argument: KSTypeArgument = expanded.arguments.singleOrNull() ?: return null
    val projected: Boolean = argument.variance == Variance.STAR ||
        (admitsCovariant && argument.variance == Variance.COVARIANT)
    if (!projected) return null
    val qualifiedName: String = declaration.qualifiedName?.asString() ?: return null
    if (qualifiedName !in context.exportedValueClasses) return null
    val underlying = declaration.primaryConstructor?.parameters?.singleOrNull() ?: return null
    val underlyingType: KSType = underlying.type.resolve()
    if (underlyingType.declaration !is KSTypeParameter) return null
    val name: String = STAR_TYPE_PARAMETER_PREFIX + declaration.simpleName.asString()
    val parameter = BridgeType.Nullable(
      BridgeType.TypeParameter(name, nullableFromBound = true, kotlinName = STAR_KOTLIN_NAME),
    )
    val valueClass = BridgeType.ValueClass(
      qualifiedName,
      parameter,
      underlying.name?.asString() ?: return null,
      csharpType = "${csharpTypeNameFor(declaration)}<$name>",
      typeArguments = listOf(parameter),
    )
    return if (expanded.isMarkedNullable) BridgeType.Nullable(valueClass) else valueClass
  }

  /**
   * ADR-224 (open question 2): an input type that hands Kotlin a C# implementation of a generic
   * interface whose bridge is refused, at the top or erased inside it, as a named refusal. The
   * top-level case is [genericInterfaceOrNull]'s own; this one names the erased ones (a collection
   * component, a generic class argument, a nested interface argument, a lambda result), which would
   * otherwise bind and throw `NotSupportedException` in `Wrap<T>` at the first C# implementation.
   */
  private fun erasedBridgeRefusal(type: KSType): BridgeType.Unsupported? {
    if (genericInterfaceOrNull(type) != null) return null
    val why: String = refusedBridgeInput(type) ?: return null
    return BridgeType.Unsupported(
      type.expandAliases().kotlinSpelling(keepProjections = true),
      why,
      isGenericRefusal = true,
    )
  }

  /**
   * ADR-224: why [type], read as an INPUT, cannot carry a C# implementation of a generic interface
   * it mentions (that interface's bridge refusal), or null when every one it mentions is bridged.
   * A lambda's payloads are outputs, so only its result is walked.
   */
  fun refusedBridgeInput(type: KSType): String? {
    val expanded: KSType = type.expandAliases()
    val declaration: KSClassDeclaration = expanded.declaration as? KSClassDeclaration ?: return null
    val qualifiedName: String = declaration.qualifiedName?.asString() ?: return null
    val isLambda: Boolean = qualifiedName in LAMBDA_TYPES ||
        qualifiedName in SUSPEND_LAMBDA_TYPES ||
        expanded.isFunctionType || expanded.isSuspendFunctionType
    if (isLambda) {
      return expanded.arguments.lastOrNull()?.type?.resolve()
        ?.let { result -> refusedBridgeInput(result) }
    }
    val bridged: Boolean = declaration.isPlannableGenericInterface() &&
        qualifiedName in context.exportedObjectHandles
    val symbols: ForwardSymbolTable? = context.symbols
    if (bridged && symbols != null) {
      val outcome: ForwardBridgePlanOutcome? = genericBridgeOutcomes.getOrPut(qualifiedName) {
        ForwardInterfaceBridgePlanner.planOrRefuse(declaration, this, symbols)
      }
      if (outcome is ForwardBridgePlanOutcome.Refused) {
        return bridgeRefusalSentence(declaration, outcome)
      }
    }
    return expanded.arguments.firstNotNullOfOrNull { argument ->
      argument.type?.resolve()?.let { inner -> refusedBridgeInput(inner) }
    }
  }

  /** ADR-222: the one sentence a refused generic interface bridge is named with. */
  private fun bridgeRefusalSentence(
    declaration: KSClassDeclaration,
    outcome: ForwardBridgePlanOutcome.Refused,
  ): String {
    val members: String = outcome.refusals.joinToString("; ") { "`${it.member}` ${it.reason}" }
    val name: String = declaration.nestedInterfaceCsName()
    return "a C# implementation of `$name` cannot cross to Kotlin, because $members"
  }

  /**
   * ADR-222 / ADR-224: a generic interface reference (`Keepsake<String>`, `Keepsake<T>`) at any
   * position, spelled as ADR-208 spells a generic class reference. An input reads a C#
   * implementation through the interface's erased bridge; an output reads a Kotlin implementation
   * back as the generic backing wrapper (`Keepsake<string>`) and a C# one as itself. Null when
   * [type] is not an exported, non-sealed generic interface.
   */
  private val genericBridgeOutcomes: MutableMap<String, ForwardBridgePlanOutcome?> = mutableMapOf()

  fun genericInterfaceOrNull(
    type: KSType,
    // ADR-224: an output position binds even when the bridge is refused, since only a C#
    // implementation needs the bridge and a refused one can never reach Kotlin to come back.
    input: Boolean = true,
  ): BridgeType? {
    val expanded: KSType = type.expandAliases()
    val declaration: KSClassDeclaration = expanded.declaration as? KSClassDeclaration ?: return null
    val isGenericInterface: Boolean = declaration.classKind == ClassKind.INTERFACE &&
        declaration.typeParameters.isNotEmpty() && Modifier.SEALED !in declaration.modifiers
    if (!isGenericInterface) return null
    val qualifiedName: String = declaration.qualifiedName?.asString() ?: return null
    if (qualifiedName !in context.exportedObjectHandles) return null
    val plain: BridgeType.Interface =
      interfaceType(declaration, qualifiedName) as? BridgeType.Interface ?: return null
    val path: String = plain.csharpType
    val reference: BridgeType = genericReference(
      expanded.makeNotNullable(),
      declaration,
      qualifiedName,
      path,
      register = false,
    )
    val handle: BridgeType.ObjectHandle = reference as? BridgeType.ObjectHandle ?: return reference
    // A C# implementation the bridge cannot carry (a member's own `<R>`, a suspend member) skips
    // the position by name, rather than binding an entry nothing declares.
    val symbols: ForwardSymbolTable = requireNotNull(context.symbols) {
      "ADR-222: classifying generic interface $qualifiedName needs the symbol table"
    }
    val outcome: ForwardBridgePlanOutcome? = genericBridgeOutcomes.getOrPut(qualifiedName) {
      ForwardInterfaceBridgePlanner.planOrRefuse(declaration, this, symbols)
    }
    if (outcome is ForwardBridgePlanOutcome.Refused && input) {
      return BridgeType.Unsupported(
        expanded.kotlinSpelling(keepProjections = true),
        bridgeRefusalSentence(declaration, outcome),
        isGenericRefusal = true,
      )
    }
    // ADR-224: the Kotlin-backed side reads back as the generic backing wrapper at the same
    // arguments (`global::Ns.Keepsake<string>`), and a closed instantiation registers it under the
    // interface key so an erased position materialises it.
    val backingType: String = plain.backingType + handle.csharpType.removePrefix(path)
    if (!handle.open) {
      closedInstantiations[handle.csharpType.removePrefix("global::")] =
        "new $backingType(handle, out _)"
    }
    val entry: String = genericBridgeEntryName(declaration, context.symbols)
    // ADR-224: a nested generic interface argument (`Keepsake<Keepsake<T>>`) carries its own slot.
    val nestedInterfaces: List<BridgeType.Interface> = expanded.arguments
      .mapNotNull { argument -> argument.type?.resolve() }
      .mapNotNull { argument -> classify(argument).unwrapNullable() as? BridgeType.Interface }
      .filter { nested -> nested.open || nested.openArguments.isNotEmpty() }
    val bridged = BridgeType.Interface(
      qualifiedName,
      csharpType = handle.csharpType,
      backingType = backingType,
      bridgeEntry = "NugetBridge.$entry".takeIf { outcome !is ForwardBridgePlanOutcome.Refused },
      kotlinReadType = handle.kotlinReadType,
      open = handle.open,
      kotlinTypeVariableReadType = handle.kotlinTypeVariableReadType,
      typeVariables = handle.typeVariables,
      openArguments = handle.openArguments + nestedInterfaces,
    )
    return if (expanded.isMarkedNullable) BridgeType.Nullable(bridged) else bridged
  }

  /**
   * ADR-215 lane A: a `T` or `T?` (explicit or from an unconstrained bound, trampolined included)
   * as a plan callback's payload or result, on the boxed `Object` wire. Admitted by [callbackType]
   * only: the interface-bridge listener and the suspend lambda read [isCallbackPayload] and keep
   * their own sets (lane C widens the suspend one).
   */
  private fun BridgeType.isBoxedTypeParameter(): Boolean = unwrapNullable() is BridgeType.TypeParameter

  /**
   * ADR-215 lane C: a `T` or `T?` a `suspend` lambda or a `Flow<T>` parameter carries on the boxed
   * `Object` wire, trampolined or bounded however. The generated lambda and flow
   * declare their component: a `T` with one closed spelling as its bound, any other one as the
   * trampoline's own type variable (ADR-198, ADR-217's rule, ADR-219's suspend trampoline).
   */
  private fun BridgeType.isAsyncBoxed(): Boolean = unwrapNullable() is BridgeType.TypeParameter

  /** ADR-239: a `Throwable?` payload, its ADR-107 envelope or no handle for `null`. */
  private fun BridgeType.isNullableThrowablePayload(): Boolean =
    this is BridgeType.Nullable && type is BridgeType.Throwable

  /**
   * ADR-239: a bound C# interface payload goes out as the reverse pipeline's GCHandle, which
   * needs a Kotlin implementation to be mintable (ADR-085) when the value is not a C#-backed
   * handle.
   */
  private fun BridgeType.isBoundCallbackPayload(): Boolean =
    this is BridgeType.BoundInterface && implementable

  /** The payload shapes both callback halves lower, in. See [callbackType]. */
  internal fun BridgeType.isCallbackPayload(): Boolean = when (this) {
    is BridgeType.Primitive, BridgeType.String, is BridgeType.Enum -> true
    // ADR-199: a generic sealed base reads through its closed `Factories` entry or its
    // `NugetFactory<T>` slot (`FromHandle<Outcome<int>>`); it alone carries a [kotlinReadType].
    is BridgeType.ObjectHandle -> !viaDiscriminator || kotlinReadType != null
    is BridgeType.DataValue -> !handle.viaDiscriminator || handle.kotlinReadType != null
    is BridgeType.Interface -> true
    // ADR-201 amendment: the ADR-107 envelope, read (and disposed) by `BuildException`.
    is BridgeType.Throwable -> true
    BridgeType.Unit,
    BridgeType.Char,
    BridgeType.Instant,
    BridgeType.Duration,
    BridgeType.Uuid,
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
      -> false
  }

  /**
   * The result shapes both callback halves lower, out. See [callbackType]. `Unit`, a primitive and
   * a `String` keep their by-value and string-box wires; every other ERASED type (ADR-239: an
   * enum, `Char`, `Instant`, `Duration`, `Uuid`, a class or interface, a value class, a closed
   * collection, and a nullable of each) crosses as the owned box C# mints with `WrapOwned<T>`,
   * which Kotlin reads back and releases.
   */
  private fun BridgeType.isCallbackResult(): Boolean = when (this) {
    BridgeType.Unit, is BridgeType.Primitive, BridgeType.String -> true
    // ADR-201 amendment: the managed-exception text over the `String` result box, so only a
    // declaration that can hold a `NugetManagedException`.
    is BridgeType.Throwable -> acceptsManagedException
    // ADR-215: a `T` is asked for separately ([isBoxedTypeParameter], [isAsyncBoxed]).
    is BridgeType.TypeParameter -> false
    BridgeType.Char,
    BridgeType.Instant,
    BridgeType.Duration,
    BridgeType.Uuid,
    is BridgeType.Enum,
    is BridgeType.ObjectHandle, is BridgeType.DataValue,
    is BridgeType.Interface,
    is BridgeType.ValueClass,
    BridgeType.ByteArray,
    is BridgeType.Collection,
    is BridgeType.Nullable,
      -> isErasedBoxable() && unwrapNullable() !is BridgeType.TypeParameter

    is BridgeType.BoundInterface,
    is BridgeType.Callback,
    is BridgeType.AsyncCallback,
    is BridgeType.FlowSource,
    is BridgeType.ReturnedLambda,
    is BridgeType.SpecializedProtocol,
    is BridgeType.RawKSType,
    is BridgeType.Unsupported,
    is BridgeType.RawCollection,
      -> false
  }

  private fun specializedProtocol(qualifiedName: String): BridgeType.SpecializedProtocol? = when {
    // ADR-065: StateFlow is checked before plain Flow -- it is-a Flow, and this is an exact
    // qualifiedName match (not isAssignableFrom), so there is no risk of a StateFlow falling
    // through to the plain-flow branch below and losing its `.Value` legacy-route handling.
    qualifiedName in STATE_FLOW_TYPES -> BridgeType.SpecializedProtocol("state flow $qualifiedName")
    qualifiedName in FLOW_TYPES -> BridgeType.SpecializedProtocol("flow $qualifiedName")
    qualifiedName in LAMBDA_TYPES -> BridgeType.SpecializedProtocol("lambda $qualifiedName")
    qualifiedName in SUSPEND_LAMBDA_TYPES ->
      BridgeType.SpecializedProtocol("suspend lambda $qualifiedName")

    else -> null
  }
}

/** ADR-210: the widest `suspend` lambda a parameter binds, `suspend (A, B, C) -> R`. */
private const val MAX_ASYNC_CALLBACK_ARITY: Int = 3

/** The widest plain or `suspend` lambda any callback route binds (arity 0 to 3). */
private const val MAX_CALLBACK_ARITY: Int = 3

private val OVERSIZED_FUNCTION_TYPE: Regex =
  Regex("""kotlin\.(?:coroutines\.Suspend)?Function(\d+)""")

internal fun KSType.toBridgeType(context: ForwardBridgeTypeContext): BridgeType =
  ForwardBridgeTypeClassifier(context).classify(this)

/**
 * ADR-066 verified spike finding: a cross-module (klib) `value class` reports `Modifier.INLINE`,
 * never `Modifier.VALUE` — only an in-module one reports `VALUE`. Every classification site that
 * tested `Modifier.VALUE` alone would misclassify an admitted dependency value class as an
 * ordinary class and export it as an opaque `IDisposable` handle instead of an unwrapped value:
 * valid-compiling, silently wrong. This is the single shared helper the ADR asks for so a fourth
 * `Modifier.VALUE`-only site can never be added later against the in-module-only test.
 */
internal fun KSClassDeclaration.isValueClass(): Boolean =
  modifiers.contains(Modifier.VALUE) || modifiers.contains(Modifier.INLINE)

/** ADR-108's carrier, carved out of ADR-154 §4's top-level value-class scope gate: it is a
 *  top-level stdlib value class the closure records refused (`NOT_INCLUDED`, since it is not an
 *  intrinsic terminal), yet it must keep classifying as a `ValueClass` so the planner can rewrite a
 *  `Result<T>` return to its payload. It has no C# type of its own, so the gate would amputate the
 *  whole Result route rather than skip one undeclared spelling. */
private const val RESULT_QUALIFIED_NAME: String = "kotlin.Result"

/**
 * ADR-147: every upper bound's Kotlin spelling as a concrete type argument
 * ([forwardKotlinBoundSpelling]), empty when the parameter is unconstrained. `kotlin.Any` is not a
 * bound for this purpose: it is what an unconstrained parameter's implicit `Any?` resolves to, and
 * `asStableRef<Any>()` is already the unconstrained decode.
 *
 * The first entry is the one a `T` is read back as (`asStableRef<First>()`); a multi-bound
 * parameter's value is then smart-cast to each of the rest. A generic bound goes first: the
 * `asStableRef` read is the one place its arguments cost no unchecked cast.
 */
internal fun KSTypeParameter.forwardBoundSpellings(): List<String> = bounds.toList()
  .map { bound -> bound.resolve() }
  .filter { resolved ->
    val name: String? = resolved.declaration.qualifiedName?.asString()
    name != null && name != "kotlin.Any"
  }
  .sortedBy { resolved -> resolved.arguments.isEmpty() }
  .map { resolved -> resolved.forwardKotlinBoundSpelling() }

/**
 * ADR-198: every non-`Any` bound as its star-projected class (`kotlin.Enum<*>`, `io.pkg.Pet`), the
 * casts that check a trampolined `T` box. A star-projected cast is checked and unwarned; the
 * cast to `T` that follows it carries the static type.
 */
internal fun KSTypeParameter.forwardStarBoundSpellings(): List<String> = bounds.toList()
  .map { bound -> bound.resolve() }
  .filter { resolved ->
    val name: String? = resolved.declaration.qualifiedName?.asString()
    name != null && name != "kotlin.Any"
  }
  .sortedBy { resolved -> resolved.arguments.isEmpty() }
  .map { resolved ->
    val name: String = resolved.declaration.qualifiedName?.asString()
      ?: resolved.declaration.simpleName.asString()
    if (resolved.arguments.isEmpty()) name
    else "$name<${resolved.arguments.joinToString(", ") { "*" }}>"
  }

/**
 * ADR-198: true when one of this parameter's bounds has no closed spelling, because it names the
 * parameter itself somewhere other than a contravariant position (`T : Enum<T>`, `T : Node<T>`).
 *
 * The erased spelling replaces the parameter with `Any?`, which is within the bound only when every
 * occurrence is contravariant: `Comparable<Any?>` is a `Comparable<Comparable<Any?>>` because
 * `Comparable` is `in`, while `Enum<Any?>` is no `Enum<Enum<Any?>>`. A nested occurrence composes
 * the variance of every argument it sits under (`Comparable<List<T>>` is still contravariant).
 */
internal fun KSTypeParameter.hasUnspellableBound(): Boolean = bounds.toList().any { bound ->
  bound.resolve().namesOutsideContravariance(this, contravariant = false)
}

/** A type argument names [parameter] at a position whose composed variance is not `in`. */
private fun KSType.namesOutsideContravariance(
  parameter: KSTypeParameter,
  contravariant: Boolean,
): Boolean {
  val declared: List<KSTypeParameter> =
    (declaration as? KSClassDeclaration)?.typeParameters.orEmpty()
  return arguments.withIndex().any { (index, argument) ->
    val type: KSType = argument.type?.resolve() ?: return@any false
    if (argument.variance == Variance.STAR) return@any false
    val declaredVariance: Variance = declared.getOrNull(index)?.variance ?: Variance.INVARIANT
    val variance: Variance =
      if (argument.variance != Variance.INVARIANT) argument.variance else declaredVariance
    // An invariant position is unspellable outright; `in` flips the polarity, `out` keeps it.
    val composed: Boolean? = when (variance) {
      Variance.CONTRAVARIANT -> !contravariant
      Variance.COVARIANT -> contravariant
      else -> null
    }
    val named: KSTypeParameter? = type.declaration as? KSTypeParameter
    if (named != null && named.isSameParameter(parameter)) composed != true
    else if (composed == null) type.mentionsParameter(parameter)
    else type.namesOutsideContravariance(parameter, composed)
  }
}

private fun KSType.mentionsParameter(parameter: KSTypeParameter): Boolean {
  val named: KSTypeParameter? = declaration as? KSTypeParameter
  if (named != null) return named.isSameParameter(parameter)
  return arguments.any { argument ->
    argument.type?.resolve()?.mentionsParameter(parameter) == true
  }
}

private fun KSTypeParameter.isSameParameter(other: KSTypeParameter): Boolean =
  name.asString() == other.name.asString() &&
      parentDeclaration?.qualifiedName?.asString() ==
      other.parentDeclaration?.qualifiedName?.asString()

/**
 * ADR-198: whether a `T` box is read inside the trampoline. Every parameter with an unspellable
 * bound is; so is a multi-bound one on the same class, since the trampoline's casts to `T` and the
 * witness-typed receiver of ADR-147's multi-bound read cannot meet in one call.
 */
internal fun KSTypeParameter.isTrampolined(): Boolean {
  if (hasUnspellableBound()) return true
  if (forwardBoundSpellings().size < 2) return false
  val owner: KSClassDeclaration = parentDeclaration as? KSClassDeclaration ?: return false
  return owner.typeParameters.any { sibling -> sibling.hasUnspellableBound() }
}

/**
 * ADR-198: a non-null `kotlin.Enum` bound, the one builtin bound C# spells as a constraint
 * (`struct, global::System.Enum`). Under it a C# `T?` is `Nullable<T>`, so a nullable `T`
 * position reads and boxes through `T?` rather than `T`.
 */
internal fun KSTypeParameter.hasEnumConstraint(): Boolean = bounds.toList().any { bound ->
  val resolved: KSType = bound.resolve()
  !resolved.isMarkedNullable &&
      resolved.expandAliases().declaration.qualifiedName?.asString() == "kotlin.Enum"
}

/**
 * A bound as its declaration wrote it, for a declaration that re-states it: type parameters keep
 * their names (`kotlin.Comparable<T>`), projections and nullability are kept as written. Unlike
 * [forwardKotlinBoundSpelling], which erases them to spell a concrete type argument.
 */
internal fun KSType.forwardKotlinDeclaredSpelling(): String {
  val nullable: String = if (isMarkedNullable) "?" else ""
  val declaration: KSDeclaration = declaration
  if (declaration is KSTypeParameter) return declaration.name.asString() + nullable
  val name: String = declaration.qualifiedName?.asString() ?: declaration.simpleName.asString()
  if (arguments.isEmpty()) return name + nullable
  val spelled: String = arguments.joinToString(", ") { argument ->
    val argumentType: KSType? = argument.type?.resolve()
    when {
      argumentType == null || argument.variance == Variance.STAR -> "*"
      argument.variance == Variance.CONTRAVARIANT ->
        "in ${argumentType.forwardKotlinDeclaredSpelling()}"

      argument.variance == Variance.COVARIANT ->
        "out ${argumentType.forwardKotlinDeclaredSpelling()}"

      else -> argumentType.forwardKotlinDeclaredSpelling()
    }
  }
  return "$name<$spelled>$nullable"
}

/**
 * The Kotlin spelling of a type-parameter bound as a concrete type argument: its qualified name,
 * then its arguments with every type-parameter reference erased to `Any?`. The bare
 * `kotlin.Comparable` of `T : Comparable<T>` is not a type, so `Sorted<kotlin.Comparable>` and
 * `asStableRef<kotlin.Comparable>()` did not compile. `kotlin.Comparable<Any?>` satisfies that
 * F-bound, nullable or not, because `Comparable` is contravariant (`Comparable<Any?>` is a
 * `Comparable<Comparable<Any?>?>`). An invariant F-bound (`T : Enum<T>`) has no such spelling;
 * ADR-198 reads it through the trampoline instead ([hasUnspellableBound]).
 */
internal fun KSType.forwardKotlinBoundSpelling(): String {
  val name: String = declaration.qualifiedName?.asString() ?: declaration.simpleName.asString()
  if (arguments.isEmpty()) return name
  val spelled: String = arguments.joinToString(", ") { argument ->
    val argumentType: KSType? = argument.type?.resolve()
    when {
      argumentType == null -> "*"
      argumentType.declaration is KSTypeParameter -> "Any?"
      else -> argumentType.forwardKotlinBoundSpelling() +
          if (argumentType.isMarkedNullable) "?" else ""
    }
  }
  return "$name<$spelled>"
}

/**
 * ADR-147: a generic owner as the Kotlin half spells it, or null for an ordinary class. Each
 * parameter erases to its bound (`io.pkg.Crate<Any?>`, `io.pkg.Kennel<io.pkg.Pet>`): `asStableRef`
 * takes a type argument, so the bare qualified name does not compile for a generic owner, and a
 * star projection would type every `T` parameter as `Nothing`.
 *
 * A multi-bound parameter (`where T : Comparable<T>, T : Pet`) has no erased argument: its first
 * bound is not within the others. It keeps its declared bounds instead, so the emitter can type a
 * receiver through a declaration that re-states them, and is star-projected everywhere else.
 */
internal fun KSClassDeclaration.forwardGenericOwner(): ForwardGenericOwner? {
  val captured: List<KSClassDeclaration> = capturedTypeParameterOwners()
  if (typeParameters.isEmpty() && captured.isEmpty()) return null
  val owner: String = qualifiedName?.asString() ?: return null
  return ForwardGenericOwner(
    qualifiedName = owner,
    typeParameters = forwardGenericOwnerParameters(),
    capturedEnclosing = if (captured.isEmpty()) null else capturedEnclosingSpelling(captured),
  )
}

/**
 * ADR-196: the enclosing chain of an `inner class` that captures [captured], with the erased
 * arguments on every captured segment (`pkg.Tin<Any?>`, so the class reads `pkg.Tin<Any?>.Latch`).
 * A non-inner segment above the captured run takes none: Kotlin rejects them there ("type
 * arguments for outer class are redundant"). A multi-bound captured parameter would star-project
 * here, but `NugetProcessor` refuses that shape before it is planned.
 */
private fun KSClassDeclaration.capturedEnclosingSpelling(
  captured: List<KSClassDeclaration>,
): String {
  val chain: List<KSClassDeclaration> =
    generateSequence(parentDeclaration as? KSClassDeclaration) {
      it.parentDeclaration as? KSClassDeclaration
    }.toList().asReversed()
  val packagePrefix: String = packageName.asString().let { if (it.isEmpty()) "" else "$it." }
  return packagePrefix + chain.joinToString(".") { segment ->
    val name: String = segment.simpleName.asString()
    if (segment in captured) {
      val arguments: String = segment.forwardGenericOwnerParameters()
        .joinToString(", ") { it.erased ?: "*" }
      "$name<$arguments>"
    } else {
      name
    }
  }
}

/**
 * ADR-196: the captured owner and the name of the first multi-bound parameter (`where T :
 * Comparable<T>, T : Pet`) this `inner class` captures, or null. Such a parameter has no erased
 * argument, so the inner class could only be read back star-projected (`Arena<*>.Lane`), where
 * Kotlin forbids every member that takes a `T` ("star projection prohibits the use of").
 */
internal fun KSClassDeclaration.capturedMultiBoundTypeParameter(): Pair<KSClassDeclaration, String>? =
  capturedTypeParameterOwners().firstNotNullOfOrNull { owner ->
    owner.forwardGenericOwnerParameters()
      .firstOrNull { parameter -> parameter.erased == null }
      ?.let { parameter -> owner to parameter.kotlinName }
  }

private fun KSClassDeclaration.forwardGenericOwnerParameters(): List<ForwardGenericOwnerParameter> =
  typeParameters.map { parameter ->
    val bounds: List<String> = parameter.forwardBoundSpellings()
    val nullable: Boolean = parameter.hasNullableBound()
    // ADR-198: an unspellable bound has no erased argument either; it re-states its bounds on the
    // trampoline instead.
    val trampolined: Boolean = parameter.isTrampolined()
    val multiBound: Boolean = bounds.size > 1 || trampolined
    ForwardGenericOwnerParameter(
      kotlinName = parameter.name.asString(),
      // ADR-147 amendment: the erased argument carries the bound's nullability. An unconstrained
      // parameter erases to `Any?`, so a bare `T` member substitutes to `Any?` and takes the
      // nullable lowering and result body the classifier gives it; a `T : Any` erases to `Any`
      // and keeps the non-null `retain`.
      erased = if (multiBound) {
        null
      } else {
        (bounds.firstOrNull() ?: "Any") + if (nullable) "?" else ""
      },
      bounds = if (multiBound) {
        parameter.bounds.map { bound -> bound.resolve().forwardKotlinDeclaredSpelling() }.toList()
      } else {
        emptyList()
      },
      nullableBound = nullable,
      trampolined = trampolined,
    )
  }

/**
 * ADR-196: the generic enclosing classes whose type parameters this `inner class` captures,
 * outermost first. The walk climbs while the current declaration is `inner`, so a non-inner link
 * ends it (`Tin<T> { class Shelf { inner class Hinge } }` captures nothing). Empty for every
 * non-inner class and for an inner class of non-generic owners only.
 */
internal fun KSClassDeclaration.capturedTypeParameterOwners(): List<KSClassDeclaration> {
  val owners: MutableList<KSClassDeclaration> = mutableListOf()
  var current: KSClassDeclaration = this
  while (Modifier.INNER in current.modifiers) {
    val outer: KSClassDeclaration = current.parentDeclaration as? KSClassDeclaration ?: break
    if (outer.typeParameters.isNotEmpty()) owners += outer
    current = outer
  }
  return owners.asReversed()
}

/**
 * ADR-196: every type parameter the C# declaration of this class declares, with the Kotlin class
 * that declares each one: the captured ones first, outermost owner first, then its own. Equal to
 * its own `typeParameters` for every class that captures nothing.
 */
internal fun KSClassDeclaration.forwardTypeParametersInScope():
  List<Pair<KSClassDeclaration, KSTypeParameter>> =
  capturedTypeParameterOwners().flatMap { owner -> owner.typeParameters.map { owner to it } } +
      typeParameters.map { this to it }

/**
 * ADR-196: the captured owner and the name of the first of this class's own type parameters that
 * reuses a captured one's name, or null. Kotlin allows the shadowing (`inner class Echo<T>` in
 * `Tin<T>`); the flattened C# `Tin.Echo<T, T>` is CS0692.
 */
internal fun KSClassDeclaration.shadowedCapturedTypeParameter(): Pair<KSClassDeclaration, String>? {
  val captured: List<KSClassDeclaration> = capturedTypeParameterOwners()
  typeParameters.forEach { own ->
    val name: String = own.simpleName.asString()
    captured.firstOrNull { owner -> owner.typeParameters.any { it.simpleName.asString() == name } }
      ?.let { owner -> return owner to name }
  }
  return null
}

/** The receiver spelling of [forwardGenericOwner], or null for an ordinary class. */
internal fun KSClassDeclaration.forwardOwnerTypeName(): String? = forwardGenericOwner()?.spelling

/**
 * ADR-147 amendment: Kotlin's rule for whether a bare `T` may hold null -- every upper bound is
 * nullable, an unconstrained parameter (implicit `Any?`, or no reported bound at all) included.
 * `T : Any` and `T : Pet` are non-null; `T : Pet?` is nullable.
 */
internal fun KSTypeParameter.hasNullableBound(): Boolean =
  bounds.all { bound -> bound.resolve().isMarkedNullable }

/**
 * The C# spelling of one of this class's type parameters. Its own name, unless a member of the
 * class renders the same PascalCase identifier (`class Duo<A, B>(val a: A)` renders property `A`),
 * which C# refuses (CS0102). The member names are the consumer-facing API, so the type parameter
 * gives way: `A` becomes `TA`, prefixed again until it clashes with nothing. Over-inclusive on
 * purpose (every property and function, inherited ones too): a spurious rename is harmless, a
 * missed one breaks the build.
 */
internal fun KSClassDeclaration.forwardCsharpTypeParameterName(parameter: KSTypeParameter): String {
  val name: String = parameter.simpleName.asString()
  return forwardCsharpTypeParameterNames()[name] ?: name
}

/** Every type parameter's C# spelling, keyed by its Kotlin name, assigned in declaration order so
 *  two renamed parameters can never land on the same spelling. */
private fun KSClassDeclaration.forwardCsharpTypeParameterNames(): Map<String, String> {
  val names: List<String> = typeParameters.map { it.simpleName.asString() }
  val members: Set<String> = buildSet {
    getAllProperties().forEach { property ->
      add(property.csharpMemberName())
    }
    getAllFunctions().forEach { function ->
      add(function.csharpMemberName())
    }
    declarations.filterIsInstance<KSClassDeclaration>().forEach { nested ->
      add(nested.simpleName.asString())
    }
    add(simpleName.asString())
  }
  if (names.none { name -> name in members }) return names.associateWith { it }
  val taken: MutableSet<String> = (members + names).toMutableSet()
  return names.associateWith { name ->
    if (name !in members) return@associateWith name
    var candidate: String = "T$name"
    while (candidate in taken) candidate = "T$candidate"
    taken.add(candidate)
    candidate
  }
}

/**
 * ADR-151: a `kotlin.*`/`kotlinx.*` type with no first-class mapping, refused as plainly
 * unsupported rather than as an out-of-scope dependency. Nothing third-party is in the signature
 * and no `include(...)` can repair it, so `SKIPPED_UNEXPORTED_DEPENDENCY_TYPE` named the wrong
 * defect; the stdlib sentence it used to carry now rides
 * [io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardPlanSkipReason.UNSUPPORTED]'s
 * hint instead.
 */
private fun unmappedStdlibType(qualifiedName: String): BridgeType.Unsupported =
  BridgeType.Unsupported(
    rendered = qualifiedName,
    reason = "a Kotlin stdlib type with no first-class C# mapping yet",
  )

/** ADR-224: a non-sealed generic interface, whose members plan over the erased receiver. */
private fun KSClassDeclaration.isPlannableGenericInterface(): Boolean =
  classKind == ClassKind.INTERFACE && typeParameters.isNotEmpty() && Modifier.SEALED !in modifiers

/** ADR-226: the prefix of a star projection's synthesized C# method type parameter (`TSticker`). */
internal const val STAR_TYPE_PARAMETER_PREFIX: String = "T"

/** ADR-226: the Kotlin name a synthesized star-projection type parameter carries. */
internal const val STAR_KOTLIN_NAME: String = "*"

/** Whether [name] appears as `T?` anywhere among this type's arguments (`List<T?>`). */
private fun KSType.mentionsNullableTypeParameter(name: String): Boolean =
  arguments.any { argument ->
    val type: KSType = argument.type?.resolve() ?: return@any false
    val named: Boolean = (type.declaration as? KSTypeParameter)?.name?.asString() == name
    (named && type.isMarkedNullable) || type.mentionsNullableTypeParameter(name)
  }

/** ADR-245 decision 1: the name table's kind for a runtime class. */
private const val RUNTIME_CLASS: String = "RUNTIME_CLASS"

/** ADR-245 decision 1: the name table's kind for an interface (slice 6). */
private const val INTERFACE: String = "INTERFACE"

/** ADR-245 decision 1: the name table's kind for an enum (slice 7). */
private const val ENUM: String = "ENUM"

/** ADR-245 decision 1: the name table's kind for a delegate (slice 9). */
private const val DELEGATE: String = "DELEGATE"

/** #635 review 9: why a delegate whose signature reaches itself is refused. */
private const val SELF_REFERENTIAL_DELEGATE: String = "names itself in its own signature"

/**
 * ADR-245 decision 10: the most parameters a WinRT delegate crosses with, the arities
 * `nuget_func_from_managed` and the `KotlinFunc`/`KotlinAction` wrappers carry.
 */
private const val MAX_WINRT_DELEGATE_ARITY: Int = 3

/**
 * ADR-245 decision 10: whether this is a `kotlin-winrt` delegate, a `fun interface` over
 * [KotlinWinRTContract.PROJECTED_DELEGATE], the runtime jar's unannotated generic ones included.
 */
internal fun KSClassDeclaration.isProjectedDelegate(): Boolean =
  classKind == ClassKind.INTERFACE && Modifier.FUN in modifiers &&
    getAllSuperTypes().any { supertype ->
      supertype.declaration.qualifiedName?.asString() == KotlinWinRTContract.PROJECTED_DELEGATE
    }

/**
 * ADR-245 slice 6: whether this `kotlin-winrt` interface's companion declares every member the
 * wire reads it through ([KotlinWinRTContract.INTERFACE_MEMBERS]); `IClosable`'s does not.
 */
private fun KSClassDeclaration.hasInterfaceProjection(): Boolean {
  val companion: KSClassDeclaration = declarations
    .filterIsInstance<KSClassDeclaration>()
    .firstOrNull { nested -> nested.isCompanionObject } ?: return false
  val members: Set<String> = companion.declarations
    .map { member -> member.simpleName.asString() }
    .toSet()
  return KotlinWinRTContract.INTERFACE_MEMBERS.all { member -> member in members }
}

/**
 * ADR-245 decision 1: this declaration's `@WindowsRuntimeType(guidSignature)`, or null when it
 * carries none (or KSP cannot read the argument, which leaves the kind to the name table). The
 * short name is tested first so an unrelated annotation is never resolved.
 */
internal fun KSClassDeclaration.winrtSignature(): String? = annotations
  .firstOrNull { annotation ->
    annotation.shortName.asString() == KotlinWinRTContract.ANNOTATION.substringAfterLast('.') &&
      annotation.annotationType.resolve().declaration.qualifiedName?.asString() ==
      KotlinWinRTContract.ANNOTATION
  }
  ?.arguments
  ?.firstOrNull { argument -> argument.name?.asString() == KotlinWinRTContract.SIGNATURE_ARGUMENT }
  ?.value as? String

/**
 * ADR-245 decision 1: a declaration `kotlin-winrt` owns, which crosses as its CsWinRT projected
 * type and never as a generated wrapper: one carrying `@WindowsRuntimeType`, one in the runtime's
 * own package, and any `IWinRTObject` (a projected class, or a user subclass of one).
 */
internal fun KSClassDeclaration.isKotlinWinRTDeclaration(): Boolean {
  val pkg: String = packageName.asString()
  val runtime: String = KotlinWinRTContract.RUNTIME_PACKAGE
  if (pkg == runtime || pkg.startsWith("$runtime.")) return true
  val annotated: Boolean = annotations.any { annotation ->
    annotation.shortName.asString() == KotlinWinRTContract.ANNOTATION.substringAfterLast('.') &&
      annotation.annotationType.resolve().declaration.qualifiedName?.asString() ==
      KotlinWinRTContract.ANNOTATION
  }
  return annotated || getAllSuperTypes().any { supertype ->
    supertype.declaration.qualifiedName?.asString() == KotlinWinRTContract.WINRT_OBJECT
  } || isProjectedDelegate()
}
