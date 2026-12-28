package io.github.xxfast.kotlin.native.nuget.processor.forward

import io.github.xxfast.kotlin.native.nuget.processor.isExceptionMemberName
import io.github.xxfast.kotlin.native.nuget.processor.exceptionCsharpBase
import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.isAbstract
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeArgument
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Variance
import com.google.devtools.ksp.symbol.Visibility
import io.github.xxfast.kotlin.native.nuget.processor.cir.expandAliases
import io.github.xxfast.kotlin.native.nuget.processor.cir.forwardSuperInterfaceSpelling

/**
 * The declared base class, ungated: what the class *says* it extends, whether or not the export
 * set carries it. Read by `CirClassTranslator.translateClass`, to decide whether a
 * `SKIPPED_UNEXPORTED_SUPERTYPE` diagnostic is owed for a base [forwardSuperClass] is about to
 * drop, and by [isSealedSubclass], which asks the same ungated question about sealedness. No other
 * site may read it: asking what a class declares, rather than what the forward pipeline can
 * actually generate, is exactly the CS0246 in issue #42.
 */
internal fun KSClassDeclaration.declaredSuperClass(): KSClassDeclaration? = superTypes
  .map { type -> type.resolve().declaration }
  .filterIsInstance<KSClassDeclaration>()
  .firstOrNull { declaration ->
    declaration.classKind == ClassKind.CLASS &&
        declaration.qualifiedName?.asString() != "kotlin.Any"
  }

/**
 * ADR-112: the one eligibility test for a `sealed interface` taking the ADR-009 sealed-class route,
 * and the reason it is refused when it cannot. `null` means eligible.
 *
 * Only meaningful for a sealed interface; every other declaration answers `null` here and is gated
 * by [isEligibleSealedType] instead.
 *
 * The generated shape is an `abstract class` with `sealed` subclasses and one flat `FromHandle`
 * switch, so the hierarchy has to be expressible as exactly that: no type parameters (the sealed
 * route renders none), no second superclass (a C# arm can only extend the abstract base) and no
 * sub-interface (the discriminator is a flat `when` over `getSealedSubclasses()`, and a
 * sub-interface has no single C# class to construct).
 *
 * ADR-125 (issue #130): where the arm is *declared* is not one of those constraints. This used to
 * require every arm nested in the interface, which is a style rule rather than a C# one: discovery
 * is `getSealedSubclasses()` either way, and `CirSealedRenderer` already outdents a sibling arm to
 * namespace level (shipped for sealed classes since ADR-009's issue-#54 amendment). Nesting was,
 * however, implicitly buying the two refusals below, because a nested declaration has exactly one
 * enclosing declaration and a nested enum is never declared by `rootEnums`:
 * - an `enum class` arm, which a C# enum cannot be (it admits only an integral base, CS1008), and
 * - an arm implementing two sealed interfaces, which C# single inheritance cannot express (the
 *   renderer would outdent one `public sealed class` per base under the same namespace, CS0101).
 *
 * ADR-112 amendment (2026-09-11): *every* refusing arm is named, `; `-joined in
 * `getSealedSubclasses()` order. One refusing arm reads exactly as it did before (a one-element
 * join is the element); two of them now take one rebuild to fix rather than one rebuild each.
 */
internal fun KSClassDeclaration.sealedInterfaceIneligibility(): String? {
  if (!isSealedInterface()) return null
  val reasons: List<String> = getSealedSubclasses().mapNotNull { it.armIneligibility() }.toList()
  return reasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
}

/**
 * Why this arm cannot be an arm of a C# sealed hierarchy, or `null` if it can.
 *
 * The first reason on the arm wins, because every one of them is fixed by the same edit (declare
 * the arm as a plain class or object with this interface as its only parent). Across arms,
 * [sealedInterfaceIneligibility] names them all: two independently refusing arms used to cost the
 * author one rebuild each, because the walk returned the first refusal in `getSealedSubclasses()`
 * order as the whole reason.
 */
private fun KSClassDeclaration.armIneligibility(): String? {
  val name: String = simpleName.asString()
  if (classKind == ClassKind.INTERFACE) return "subclass `$name` is an interface"
  // ADR-157: an `enum class` arm is admitted, boxed as `{Enum}Arm`. A C# enum still admits only an
  // integral base (CS1008), so the enum keeps being declared as an ordinary C# enum and the box is
  // the arm. The one refusal left is the box's own name already being taken, which would be CS0101
  // in the generated file with nothing in the build log to explain it.
  if (classKind == ClassKind.ENUM_CLASS) {
    if (ForwardDeclaredTypeNames.declares(packageName.asString(), enumArmName())) {
      return "subclass `$name` is an enum class, so its arm is boxed as `${enumArmName()}` " +
          "(ADR-157), and a type of that name is already declared in package " +
          "`${packageName.asString()}`"
    }
    return null
  }
  val base: KSClassDeclaration? = declaredSuperClass()
  if (base != null) {
    val baseName: String = base.qualifiedName?.asString() ?: base.simpleName.asString()
    return "subclass `$name` extends another class `$baseName`"
  }
  if (sealedInterfaceSupertypes() > 1) {
    return "subclass `$name` implements more than one sealed interface, and a C# class can " +
        "extend only one base"
  }
  return null
}

/**
 * How many sealed interfaces this declaration lists as a supertype.
 *
 * [isSealedInterface], deliberately, and not [isEligibleSealedInterface]: eligibility is what this
 * count is being asked for, so two interfaces sharing an arm would ask each other for it forever.
 */
private fun KSClassDeclaration.sealedInterfaceSupertypes(): Int = superTypes
  .map { type -> type.resolve().declaration }
  .filterIsInstance<KSClassDeclaration>()
  .count { it.isSealedInterface() }

/**
 * ADR-204: a sealed interface ADR-112 refuses whose every arm is already declared, by its own
 * route, as an instantiable C# handle class that lists `I<Name>`. Such an interface keeps its
 * `I<Name>` declaration and gains a discriminator over those arm classes.
 *
 * Read by the classifier, the interface translator, the arm translators (for the explicit
 * `_handle` line) and the diagnostic only. [isEligibleSealedType], [isSealedSubclass] and the root
 * buckets keep answering as they did: flipping any of them removes the arms from their own routes
 * or renders the interface a second time (CS0101).
 *
 * [exported] is the round's export set, the same one every reader passes, so the classifier and
 * the translator cannot disagree about which arms exist.
 */
internal fun KSClassDeclaration.isSealedInterfaceOverDeclaredArms(exported: Set<String>): Boolean {
  val isRefusedSealedInterface: Boolean = isSealedInterface() && !isEligibleSealedInterface()
  val armsAreDeclared: Boolean = declaredArmsIneligibility(exported) == null
  return isRefusedSealedInterface && armsAreDeclared
}

/**
 * ADR-204: why this ineligible sealed interface cannot be reconstructed over its declared arms, or
 * `null` if it can. Every refusing arm is named, `; `-joined, as [sealedInterfaceIneligibility]
 * does.
 */
internal fun KSClassDeclaration.declaredArmsIneligibility(exported: Set<String>): String? {
  if (typeParameters.isNotEmpty()) {
    return "the interface is generic, so there is no closed type to construct (ADR-199)"
  }
  val arms: List<KSClassDeclaration> = getSealedSubclasses().toList()
  val armNames: Set<String> = arms.mapNotNull { it.qualifiedName?.asString() }.toSet()
  val reasons: List<String> = arms
    .mapNotNull { arm -> arm.declaredArmIneligibility(armNames, exported) }
  return reasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
}

/** ADR-204: one arm's refusal, the first that applies, or `null` when its C# class can be built. */
private fun KSClassDeclaration.declaredArmIneligibility(
  arms: Set<String>,
  exported: Set<String>,
): String? {
  val name: String = simpleName.asString()
  if (classKind == ClassKind.INTERFACE) {
    return "subclass `$name` is an interface, so there is no single class to construct"
  }
  if (classKind == ClassKind.ENUM_CLASS) {
    return "subclass `$name` is an enum class, which has no handle class to construct here"
  }
  if (typeParameters.isNotEmpty()) {
    return "subclass `$name` is generic, so there is no closed type to construct (ADR-199)"
  }
  if (Modifier.SEALED in modifiers) {
    return "subclass `$name` is itself a sealed class, which C# cannot construct directly"
  }
  if (Modifier.ABSTRACT in modifiers) {
    return "subclass `$name` is abstract, which C# cannot construct directly"
  }
  val sealedBase: KSClassDeclaration? =
    declaredSuperClass()?.takeIf { Modifier.SEALED in it.modifiers }
  if (sealedBase != null && sealedBase.typeParameters.isNotEmpty()) {
    return "subclass `$name` is an arm of the generic sealed class " +
        "`${sealedBase.simpleName.asString()}`, so there is no closed type to construct (ADR-199)"
  }
  if (sealedBase == null && classKind == ClassKind.OBJECT) {
    return "subclass `$name` is an object, which C# declares as a static class"
  }
  if (sealedBase == null && parentDeclaration != null) {
    return "subclass `$name` is nested in `${parentDeclaration?.simpleName?.asString()}` with " +
        "no sealed class base, so no route declares a C# class for it"
  }
  val ancestor: KSClassDeclaration? =
    declaredBaseChain().firstOrNull { base -> base.qualifiedName?.asString() in arms }
  if (ancestor != null) {
    return "subclass `$name` extends `${ancestor.simpleName.asString()}`, another subclass of " +
        "the same interface, so the discriminator could not tell them apart"
  }
  if (qualifiedName?.asString() !in exported) {
    return "subclass `$name` is not exported, so there is no C# class to construct"
  }
  return null
}

/** A `sealed interface`, eligible or not. */
internal fun KSClassDeclaration.isSealedInterface(): Boolean =
  classKind == ClassKind.INTERFACE && modifiers.contains(Modifier.SEALED)

/** ADR-112: a sealed interface the ADR-009 sealed-class route can carry. */
internal fun KSClassDeclaration.isEligibleSealedInterface(): Boolean =
  isSealedInterface() && sealedInterfaceIneligibility() == null

/**
 * The sealed types the ADR-009 route owns: a sealed *class*, or (ADR-112) an eligible sealed
 * interface. The single test behind `rootSealedClasses`, the reachability closure's bucket, the
 * classifier's discriminator and [isSealedSubclass], because four hand-copied `classKind == CLASS`
 * conditions are how a sealed interface came to be claimed by two routes and finished by neither.
 */
internal fun KSClassDeclaration.isEligibleSealedType(): Boolean =
  modifiers.contains(Modifier.SEALED) &&
      (classKind == ClassKind.CLASS || isEligibleSealedInterface())

/**
 * Whether this class is a subclass of a sealed class, wherever it is *declared*: nested inside its
 * base (`Shape.Circle`) or beside it at top level (`data class Label : Shape()`).
 *
 * Issue #54: a sibling subclass is a top-level public class in its own right, so the ordinary class
 * route collected it as well as the ADR-009 sealed route did, and one Kotlin type became two
 * unrelated C# types (a namespace-level `Label` with `label_*` exports and a nested `Shape.Label`
 * with `shape_label_*` exports) that no `is` check could agree about. The sealed route is the sole
 * owner of a sealed subclass, so both root collection (`NugetProcessor.rootClasses`) and the
 * dependency-module closure (`ForwardReachabilityClosure`) exclude one from the plain-class bucket
 * and reach it only through its base's `getSealedSubclasses()`.
 *
 * Ungated on purpose ([declaredSuperClass], not [forwardSuperClass]): a base outside the export set
 * still owns its subclasses, and admitting the subclass as a plain class in that case would emit
 * the very duplicate this predicate exists to prevent.
 *
 * ADR-112: a subclass of a sealed *interface* is one too, but only when that interface is
 * [isEligibleSealedInterface] and therefore actually declared by the sealed route.
 * [declaredSuperClass] cannot answer this: it keeps only `CLASS` supertypes, so the interface is
 * invisible to it, and the subclass used to read as an ordinary nested class (refused by the
 * closure, classified `Unsupported`, reported `SKIPPED_NESTED_DECLARATION`). An *ineligible*
 * sealed interface still has no sealed route, so its subclasses keep exactly that handling.
 */
internal fun KSClassDeclaration.isSealedSubclass(): Boolean =
  // ADR-157: an enum arm is NOT a sealed subclass. The ADR-006 enum route keeps owning the enum --
  // it is still declared, exactly once, as a C# `enum` -- and the sealed route only adds the
  // `{Enum}Arm` box beside it. Answering true here would hand the enum to `rootEnums`'s
  // `!isSealedSubclass()` filter and the nested-declaration walk, and the C# enum would vanish.
  !isEnumArm() &&
      (declaredSuperClass()?.modifiers?.contains(Modifier.SEALED) == true ||
          superTypes
            .map { type -> type.resolve().declaration }
            .filterIsInstance<KSClassDeclaration>()
            .any { it.isEligibleSealedInterface() })

/**
 * ADR-157: an `enum class` that is an arm of an eligible sealed hierarchy, i.e. the shape that
 * binds as a boxed `{Enum}Arm` rather than as an ordinary arm class.
 *
 * Read by [isSealedSubclass] (which answers false for one), by every arm *member* walk (the enum's
 * own members belong to `{Enum}Extensions` under ADR-006, and planning them a second time under the
 * arm's prefix would export each of them twice), and by the sealed translators, which give the arm
 * the box constructor and the `Value` getter instead of the arm's own members.
 */
internal fun KSClassDeclaration.isEnumArm(): Boolean =
  classKind == ClassKind.ENUM_CLASS &&
      superTypes
        .map { type -> type.resolve().declaration }
        .filterIsInstance<KSClassDeclaration>()
        .any { it.isEligibleSealedType() }

/** ADR-157: the C# name of this enum arm's box. */
internal fun KSClassDeclaration.enumArmName(): String = "${simpleName.asString()}Arm"

/**
 * ADR-101 amendment (2026-09-27): the sealed type whose arm this is, the one the sealed route
 * renders as the arm's C# base: its direct supertype that [isEligibleSealedType]. Read by the arm
 * member selectors that are not handed the sealed type, so every route binds an arm's members by
 * the planners' own rule, [isForwardMemberOf] with `superClass = sealed`.
 */
internal fun KSClassDeclaration.forwardArmSealedParent(): KSClassDeclaration? = superTypes
  .map { type -> type.resolve().declaration }
  .filterIsInstance<KSClassDeclaration>()
  .firstOrNull { it.isEligibleSealedType() }

/**
 * ADR-101 amendment (2026-09-27): whether [member] belongs to this sealed arm's surface on a
 * legacy route (suspend, Flow, callbacks): declared, or inherited from an interface the sealed
 * type does not carry (listed on the arm, or re-homed onto it when unexported). The sealed base
 * carries its own members and `Any`'s. Never `superClass = null`, which would admit `Any`'s too.
 */
internal fun KSClassDeclaration.isForwardArmMember(member: KSDeclaration): Boolean {
  val sealed: KSClassDeclaration =
    forwardArmSealedParent()
      ?: return member.parentDeclaration == this && member.hasBridgeableName()
  return member.isForwardMemberOf(this, sealed)
}

/**
 * ADR-157: the module's declared type names, by package, so [armIneligibility] can refuse a
 * hierarchy whose `{Enum}Arm` box name is already taken rather than emit a CS0101 the author has to
 * decode from a C# compile. Filled once per KSP round by `NugetProcessor`, exactly as
 * `ForwardDiagnosticSink` is reset there; empty means "nothing known", which refuses nothing.
 *
 * Package-scoped rather than namespace-scoped: package-to-namespace mapping is a `NugetContext`
 * concern this predicate has no access to, and the mapping is injective for every shape that can
 * collide here (two packages mapping onto one namespace is already an ADR-040 collision error).
 */
internal object ForwardDeclaredTypeNames {
  private val byPackage: MutableMap<String, MutableSet<String>> = mutableMapOf()

  fun reset(declarations: Sequence<KSClassDeclaration>) {
    byPackage.clear()
    declarations.forEach { declaration ->
      byPackage
        .getOrPut(declaration.packageName.asString()) { mutableSetOf() }
        .add(declaration.simpleName.asString())
    }
  }

  fun declares(packageName: String, simpleName: String): Boolean =
    byPackage[packageName]?.contains(simpleName) == true
}

/**
 * The C# member names declared by every public class of the round that derives from a given class,
 * read by [abstractBackingName]. A subclass inherits its base's nested wrapper, so a subclass
 * member named like it (`class Dog : Animal() { fun backing() }` beside `Animal.Backing`) hides it
 * (CS0108). The base cannot see its subclasses from its own declaration, so the round's public
 * classes are indexed once, by `NugetProcessor`, before anything asks for a wrapper name. Every
 * public class counts, exported or not: a name avoided needlessly costs nothing, since consumers
 * never name the wrapper.
 */
internal object ForwardSubclassMemberNames {
  private val byBase: MutableMap<String, MutableSet<String>> = mutableMapOf()

  fun reset(classes: Sequence<KSClassDeclaration>) {
    byBase.clear()
    fun KSClassDeclaration.withNested(): Sequence<KSClassDeclaration> = sequenceOf(this) +
        this.declarations.filterIsInstance<KSClassDeclaration>()
          .filter { nested -> nested.getVisibility() == Visibility.PUBLIC }
          .flatMap { nested -> nested.withNested() }
    classes.flatMap { declaration -> declaration.withNested() }.forEach { cls ->
      val names: Set<String> = buildSet {
        cls.declarations.filterIsInstance<KSFunctionDeclaration>().forEach { function ->
          add(function.csharpMemberName())
          if (Modifier.SUSPEND in function.modifiers) add(function.csharpAsyncMemberName())
        }
        cls.declarations.filterIsInstance<KSPropertyDeclaration>()
          .forEach { property -> add(property.csharpMemberName()) }
      }
      if (names.isEmpty()) return@forEach
      cls.getAllSuperTypes()
        .mapNotNull { type -> (type.declaration as? KSClassDeclaration)?.qualifiedName?.asString() }
        .forEach { base -> byBase.getOrPut(base) { mutableSetOf() }.addAll(names) }
    }
  }

  fun of(base: KSClassDeclaration): Set<String> =
    base.qualifiedName?.asString()?.let { qualified -> byBase[qualified] }.orEmpty()
}

/**
 * ADR-112 amendment: an arm of an *ineligible* sealed interface, the half [isSealedSubclass]
 * deliberately does not claim.
 *
 * Such an arm is not a sealed subclass for routing purposes (there is no sealed route to send it
 * to, which is exactly why the eligibility gate above exists), so it keeps plain-class handling and
 * is declared by nobody. Its absence from C# is already explained, once, by its interface's
 * `SKIPPED_INELIGIBLE_SEALED_INTERFACE`, which names the refusing arm and the C# constraint behind
 * it. Naming the arm a second time as `SKIPPED_NESTED_DECLARATION` would hand the author the hint
 * "move it to the top level of its file", and ADR-125 made the declaration position irrelevant to
 * eligibility, so that move fixes nothing.
 *
 * By supertype, not by enclosing declaration: a nested *non*-arm helper inside the same refused
 * interface is skipped for the ordinary nesting reason and still says so, and an arm nested inside
 * some unrelated class is still covered by its interface's warning.
 *
 * Diagnostic-only. No root bucket, closure or planner may read this: admitting an arm of an
 * interface that has no sealed route is the CS0101 duplicate ADR-112 refuses.
 */
internal fun KSClassDeclaration.isArmOfIneligibleSealedInterface(): Boolean = superTypes
  .map { type -> type.resolve().declaration }
  .filterIsInstance<KSClassDeclaration>()
  .any { it.isSealedInterface() && !it.isEligibleSealedInterface() }

/**
 * The one has-superclass predicate the forward direction uses to decide which of a class's
 * `getAll*()` members belong to *its* surface.
 *
 * There used to be two, and they disagreed: `CirClassTranslator` counted only `ClassKind.CLASS`
 * supertypes, while `ForwardPropertyPlanner` counted any non-`Any` supertype (interfaces
 * included). An interface-only class fell into the gap: the translator kept its inherited
 * interface members and rendered `public class Host : IGreeter`, while neither planner ever
 * planned them, so the generated C# declared an interface whose members it did not implement
 * (CS0535 in every consumer). The `ClassKind.CLASS` reading is the one kept, because a C# subclass
 * genuinely inherits its base class's members: re-binding them on the subclass would emit a
 * member that hides the base one (CS0108), while an interface member has no such carrier and has
 * to be bound on the implementing class itself.
 *
 * ADR-101 amendment (2026-09-05), issue #42's base-class half: the answer is now gated on
 * [exportedTypes], the qualified-name-keyed export set. A base outside it has no generated C#
 * class of its own, so naming it in the base list is a guaranteed CS0246 — and, unlike a dropped
 * interface, a dropped base class would otherwise take real callable members with it. Null here
 * means "base-less for every forward consumer", decided in one place: the translator renders no
 * base-list entry, both planners bind the inherited *concrete* members on this class with no
 * `override`, and the Kotlin emitter exports them with this class as the receiver. The set is the
 * translator's `exportedTypes` or, equivalently, the planners'
 * [ForwardBridgeTypeContext.exportedObjectHandles] — the same five buckets under the same key.
 */
internal fun KSClassDeclaration.forwardSuperClass(
  exportedTypes: Set<String>,
): KSClassDeclaration? = declaredBaseChain()
  .firstOrNull { base -> base.qualifiedName?.asString() in exportedTypes }

/**
 * The declared base classes, nearest first: `X`'s own base, then that base's base, up to (but not
 * including) `kotlin.Any`.
 *
 * ADR-101 amendment (2026-09-11): [forwardSuperClass] walks this rather than taking one hop, so
 * `Dinghy : Skiff : Vessel` with only `Skiff` outside the export set renders `Dinghy : Vessel`
 * instead of going base-less. One unexported hop used to cost the consumer every exported base
 * above it, along with the `is`/`as` relation against them, which is exactly what ADR-101's
 * base-class amendment set out to preserve wherever C# can express it.
 *
 * When the direct base is exported the chain's first element answers, so nothing about a shipping
 * class changes: the walk only ever looks past a base that has no generated C# class anyway.
 */
internal fun KSClassDeclaration.declaredBaseChain(): Sequence<KSClassDeclaration> =
  generateSequence(declaredSuperClass()) { base -> base.declaredSuperClass() }

/**
 * The bases between [this] and the base the forward pipeline keeps: the chain prefix that has no
 * generated C# class, and therefore no carrier for its own members other than [this].
 *
 * [keptBase] `null` means base-less, and then the whole chain is dropped. Compared by qualified
 * name rather than declaration identity, because the chain is re-resolved per member.
 */
internal fun KSClassDeclaration.droppedBaseChain(
  keptBase: KSClassDeclaration?,
): List<KSClassDeclaration> {
  val kept: String? = keptBase?.qualifiedName?.asString()
  return declaredBaseChain()
    .takeWhile { base -> base.qualifiedName?.asString() != kept }
    .toList()
}

/**
 * The supertypes the C# declaration of [this] names, by the rules its base list is rendered with:
 * the base [forwardSuperClass] keeps and the exported interfaces declared directly, or for an
 * interface [ForwardInterfaceHierarchy.keptSupers]. An enum, a struct and a static class have no
 * base list, and an interface closed over a type C# cannot spell is on none.
 *
 * The direct supertype stands for a base C# reaches past a dropped one (`Dinghy : Skiff<Int>` over
 * `Skiff<T> : Vessel<T>`). It says too much when the dropped one takes a WinRT type and doesn't pass
 * it on.
 */
internal fun KSClassDeclaration.forwardKeptSupertypes(
  classifier: ForwardBridgeTypeClassifier,
): List<KSType> {
  val isStatic: Boolean = classKind == ClassKind.OBJECT && !isSealedSubclass()
  if (classKind == ClassKind.ENUM_CLASS || isValueClass() || isStatic) return emptyList()
  val exported: Set<String> = classifier.exportedObjectHandles
  val base: KSClassDeclaration? = forwardSuperClass(exported)
  // An interface the base already carries is on the base's list, not on this one.
  val carried: Set<String> = base?.forwardSupertypeNames().orEmpty()
  val kept: List<KSType> =
    if (classKind == ClassKind.INTERFACE && !isEligibleSealedType()) {
      ForwardInterfaceHierarchy(this, exported).keptSupers
    } else {
      superTypes.map { reference -> reference.resolve() }
        .filter { type ->
          val declaration: KSClassDeclaration? = type.declaration as? KSClassDeclaration
          val name: String? = declaration?.qualifiedName?.asString()
          if (declaration?.classKind == ClassKind.CLASS) base != null
          else name in exported && name !in carried
        }
        .toList()
    }
  return kept
    .filter { type -> forwardSuperInterfaceSpelling(type, classifier, from = this) != null }
}

/**
 * Whether [member], as returned by `getAllFunctions()`/`getAllProperties()` on a class whose
 * [forwardSuperClass] is [superClass], is bound on that class.
 *
 * Declared members (including overrides) always are. A member inherited from an *interface* and
 * not overridden (a defaulted `fun greet(): String = ...`, a defaulted `val greeting: String get()
 * = ...`) is bound too: the C# class declares that interface, so it must carry the member, and the
 * Kotlin export reaches the default body by ordinary dynamic dispatch on the instance behind the
 * handle. A member inherited from a base *class* is not: the generated C# subclass extends the
 * generated C# base class, which already carries it.
 *
 * ADR-101 amendment (2026-09-11): the interface arm applies with a kept base too. A base class no
 * longer empties the interface list (`CirClassTranslator`), so `class Ledge : Shelf(), Groomable`
 * renders `: Shelf, IGroomable` and must carry `Groomable`'s defaulted members itself, or the
 * declaration it just made is CS0535. Only an interface the base does *not* already implement
 * counts: one the base implements is carried by the base, and re-binding it here hides the base
 * member (CS0108).
 */
internal fun KSDeclaration.isForwardMemberOf(
  cls: KSClassDeclaration,
  superClass: KSClassDeclaration?,
): Boolean = hasBridgeableName() && !collidesWithExceptionMember(cls) && (
  isDeclaredBy(cls) ||
    superClass == null ||
    isFromInterfaceBeside(superClass) ||
    isFromDroppedBase(cls, superClass)
  )

/**
 * [isForwardMemberOf] narrowed to the members a *plan* can be built for: an inherited interface
 * member with no implementation has nothing to dispatch to, so it stays unplanned and reaches C#
 * through `CirClassTranslator`'s abstract path instead (an abstract C# method or property, which a
 * subclass can then `override`).
 *
 * Note the abstractness test is [KSFunctionDeclaration.isAbstract] / [KSPropertyDeclaration
 * .isAbstract], **not** `Modifier.ABSTRACT`: an interface member without a body carries no
 * `abstract` modifier of its own. Reading the modifier here bound `Animal.Speak()` as a concrete
 * C# method and broke `Cat`'s `override` with CS0506.
 *
 * The gate applies only to inherited members. A class's *own* abstract member keeps whatever the
 * planner already did with it.
 */
internal fun KSDeclaration.isForwardPlannableMemberOf(
  cls: KSClassDeclaration,
  superClass: KSClassDeclaration?,
): Boolean = hasBridgeableName() && !collidesWithExceptionMember(cls) && (
  isDeclaredBy(cls) ||
    ((superClass == null ||
        isFromInterfaceBeside(superClass) ||
        isFromDroppedBase(cls, superClass)) &&
        // An owner with a backing wrapper does have something to dispatch to: the Kotlin object
        // behind the handle implements the member, and the wrapper must override it.
        (hasImplementation() || cls.hasAbstractBacking()))
  )

/**
 * ADR-241: a member of an exported `Throwable` class whose C# name an `Exception` member already
 * carries (`Message`, `InnerException` for `cause`) or would hide (`Data`, `StackTrace`, ...). Not
 * planned on either side, so the two halves agree it is absent.
 */
private fun KSDeclaration.collidesWithExceptionMember(cls: KSClassDeclaration): Boolean =
  csharpMemberName().isExceptionMemberName() && cls.exceptionCsharpBase() != null

/**
 * ADR-101 amendment (2026-09-11): whether this member is inherited from an interface the class
 * lists *beside* its base class, one [superClass] does not itself implement.
 *
 * This is the member-level half of the base list `CirClassTranslator` now renders: `: Base, IFoo`
 * keeps every interface the base does not already carry, and exactly those interfaces' members
 * have no C# carrier other than this class. An interface the base implements is excluded on both
 * sides, so the two never disagree about who binds a member.
 *
 * Export status is deliberately not consulted, matching the base-less rule: an unexported
 * interface is dropped from the base list with `SKIPPED_UNEXPORTED_SUPERTYPE`, and its defaulted
 * members still bind on the class as ordinary methods.
 */
private fun KSDeclaration.isFromInterfaceBeside(superClass: KSClassDeclaration): Boolean {
  val owner: KSClassDeclaration = parentDeclaration as? KSClassDeclaration ?: return false
  if (owner.classKind != ClassKind.INTERFACE) return false
  val qualified: String = owner.qualifiedName?.asString() ?: return false
  return qualified !in superClass.forwardSupertypeNames()
}

/**
 * ADR-101 amendment (2026-09-11): whether this member is declared by one of the *dropped*
 * intermediate bases, the hops between [cls] and the base [forwardSuperClass] kept.
 *
 * Walking up to the nearest exported base is not enough on its own. With `Dinghy : Skiff : Vessel`
 * and `superClass = Vessel`, `Skiff`'s members are parented to `Skiff`, so without this arm they
 * bind on neither `Dinghy` nor `Vessel` and vanish from C# with no diagnostic at all. `Skiff` has
 * no generated class, so `Dinghy` is the only carrier there is, which is the same re-homing rule
 * the base-less case already applies to the whole chain.
 *
 * ADR-101 amendment (2026-10-10): the member must also be *declared* by that dropped base
 * ([isDeclaredBy]), not merely parented to it. Under a kept generic base, KSP parents a base member
 * that mentions `T` to the first class that closes `T`: for `Barge : Keel : Crate<Int>` with `Keel`
 * dropped, `Crate<T>.item` and a non-open `describe(tag: T)` come back parented to `Keel`. The raw
 * parent test re-homed them onto `Barge` as `public override int Item` (CS0506, `Crate<T>.Item` is
 * not virtual) and a second `Describe(int)` (CS0108). This is the dropped-middle twin of the
 * substitution [isDeclaredBy] already filters for a direct subclass; a real override the dropped
 * base declares still answers true and re-homes.
 */
private fun KSDeclaration.isFromDroppedBase(
  cls: KSClassDeclaration,
  superClass: KSClassDeclaration,
): Boolean {
  val owner: KSClassDeclaration = parentDeclaration as? KSClassDeclaration ?: return false
  if (!isDeclaredBy(owner)) return false
  val qualified: String = owner.qualifiedName?.asString() ?: return false
  return cls.droppedBaseChain(superClass).any { it.qualifiedName?.asString() == qualified }
}

/**
 * The qualified names of everything [this] is, itself included: the test for "the base already
 * carries this interface".
 */
internal fun KSClassDeclaration.forwardSupertypeNames(): Set<String> =
  (sequenceOf(asStarProjectedType()) + getAllSuperTypes())
    .mapNotNull { it.declaration.qualifiedName?.asString() }
    .toSet()

/**
 * ADR-101 amendment (2026-09-11): whether this member overrides a member of its class's *base
 * class*, which is the one thing C# `override` may mean.
 *
 * The Kotlin `override` modifier is not that question. `class Ledge : Shelf(), Groomable` declares
 * `override fun groom()` for `Groomable.groom`, and `Shelf` has no `Groom` to override, so C# has
 * to spell it `virtual`: `public override string Groom()` is CS0115. Reading the modifier was safe
 * only while a kept base emptied the interface list, which it no longer does.
 *
 * [KSPropertyDeclaration.findOverridee] / [KSFunctionDeclaration.findOverridee] answer first: for
 * `Cat.vibe` over `Animal.vibe` over `Pet.vibe` the property side returns `Animal.vibe`, the
 * class-chain overridee (Verified by a probe in a Tier 1 run; the function side is the same KSP
 * API, Inferred). The answer is trusted only when it lands on a class, because a base class that
 * does not redeclare the member leaves it abstract and the overridee is then the interface
 * declaration, which says nothing about what the base class renders. The fallback walks the base
 * class's own visible members, which answers that shape too, and answers `Ledge` correctly either
 * way: `Shelf` declares no `groom` under any name.
 *
 * The function fallback compares *signatures*, not simple names. A name was wrong the moment the
 * base overloaded the interface member's name at another arity: `class Post : Perch(), Scratchable`
 * overriding `Scratchable.scratch()` matched `Perch.scratch(Int)` and rendered
 * `public override string Scratch()` against a base whose only `Scratch` takes an `int`, CS0115.
 * The comparison carries ADR-082's wildcard ([forwardInheritedSignatureKey]) rather than the strict
 * key `isDeclaredBy` uses, because the base is read *unsubstituted*: `open class Base<T>` hands
 * back `f(x: T)` while the subclass declares `f(x: String)`, and a strict key would call a real
 * override `virtual` (CS0506 against a `virtual` base member, CS0114 otherwise). Properties stay
 * name-keyed: Kotlin properties cannot overload, so for them the name is the signature.
 */
internal fun KSDeclaration.baseClassOverridee(
  superClass: KSClassDeclaration?,
): KSDeclaration? {
  if (superClass == null || Modifier.OVERRIDE !in modifiers) return null
  val name: String = simpleName.asString()
  val direct: KSDeclaration? = when (this) {
    is KSPropertyDeclaration -> findOverridee()
    is KSFunctionDeclaration -> findOverridee()
    else -> null
  }
  val onBaseClass: Boolean =
    (direct?.parentDeclaration as? KSClassDeclaration)?.classKind == ClassKind.CLASS
  if (onBaseClass) return direct
  return counterpartOn(superClass)
}

/**
 * The member of [superClass] (declared or inherited) this member would override by name for a
 * property, by ADR-082 wildcard signature for a function; null when [superClass] has none.
 */
private fun KSDeclaration.counterpartOn(superClass: KSClassDeclaration): KSDeclaration? =
  when (this) {
    is KSPropertyDeclaration -> {
      val name: String = simpleName.asString()
      superClass.getAllProperties().firstOrNull { it.simpleName.asString() == name }
    }

    is KSFunctionDeclaration -> {
      val key: List<String> = forwardSignatureKey()
      superClass.getAllFunctions()
        .firstOrNull { inherited -> inherited.forwardInheritedSignatureKey().admits(key) }
    }

    else -> null
  }

/**
 * ADR-101 amendment (2026-09-27): whether a sealed arm's member overrides a member of the sealed
 * base's kept exported base class [keptBase], rather than one the sealed base itself declares.
 * The sealed base lists [keptBase] in its C# base list, so the arm's member is a C# `override` of
 * it (CS0114 otherwise), while a member the sealed base declares is matched by signature instead.
 */
internal fun KSDeclaration.overridesKeptBaseOf(
  sealed: KSClassDeclaration,
  keptBase: KSClassDeclaration?,
): Boolean {
  if (keptBase == null) return false
  val overridee: KSDeclaration = baseClassOverridee(keptBase) ?: return false
  return overridee.parentDeclaration?.qualifiedName?.asString() !=
      sealed.qualifiedName?.asString()
}

/**
 * ADR-101 amendment (2026-10-10): the member of the kept [superClass] (declared or inherited) this
 * member overrides *as C# sees it*, which is what the `override` / `virtual` pair and the
 * read-only-base setter guard both have to key on.
 *
 * [baseClassOverridee] is not that on its own: an overridee on a class the C# base list does not
 * carry (a *dropped* base, ADR-101) says nothing about the generated base class.
 * `Dinghy : Skiff(dropped) : Vessel` overriding `Skiff.tack()` re-homes the member onto `Dinghy`,
 * and `Vessel` has no `Tack`: `public override string Tack()` is CS0115, and a `var` overriding
 * `Skiff`'s `val` has no get-only C# base property to lose its setter to. Such an overridee is
 * replaced by the kept base's own member of that name or signature (`Skiff.steer()` itself
 * overriding `Vessel.steer()`), and is null when the kept base has none.
 *
 * [baseClassOverridee] keeps answering with the dropped overridee, since the scope-ownership and
 * lambda-property re-projection rules key on exactly that.
 */
internal fun KSDeclaration.keptBaseOverridee(superClass: KSClassDeclaration?): KSDeclaration? {
  if (superClass == null) return null
  val overridee: KSDeclaration = baseClassOverridee(superClass) ?: return null
  val owner: String? = overridee.parentDeclaration?.qualifiedName?.asString()
  if (owner in superClass.forwardSupertypeNames()) return overridee
  return counterpartOn(superClass)
}

/** [keptBaseOverridee] as the boolean the `override` / `virtual` pair is keyed on. */
internal fun KSDeclaration.overridesBaseClassMember(superClass: KSClassDeclaration?): Boolean =
  keptBaseOverridee(superClass) != null

/**
 * Whether this member is *declared* by [cls], as opposed to inherited into it.
 *
 * `parentDeclaration == cls` is not that question on its own. Verified against KSP while spelling
 * a generic base (ADR-101 amendment, 2026-09-11): when the base is generic, `getAllProperties()` /
 * `getAllFunctions()` hand back the base's member **substituted onto the subclass**, parented to
 * the subclass and carrying `Modifier.OVERRIDE`, so the raw parent test called `Crate<T>.value` a
 * member of `StringCrate`. That re-bound the inherited getter on the subclass and rendered
 * `public override string Value` against a base property that is not `virtual` (CS0506). A
 * non-generic base has no such substitution and is unaffected, which is why the shipped
 * inherited-member behaviour (`Tier1InheritedMemberDiagnosticsTest`) never saw this.
 *
 * The declared list is the ground truth, so a real `override val` in the subclass still answers
 * true and keeps ADR-101's virtual/override pair.
 *
 * ADR-101 amendment (2026-09-13): functions are matched by *signature*, not by simple name. The
 * name-only rule was silently wrong for an overload. `class LabelledCrate : Crate<String>` that
 * declares `describe(tag: Int)` also receives the base's `describe(tag: T)` substituted to
 * `describe(tag: String)`, parented to the subclass and — unlike the property twin above —
 * carrying no `OVERRIDE` modifier, so the name match called it declared and the subclass rendered
 * a second `Describe(string)` plus a wrongly minted `labelledcrate_describe_2` entry point.
 * Comparison is strict (a type-parameter position spells as its own name, with no ADR-082
 * wildcard) because a declared member and a substituted member of *identical* signature never
 * co-exist in `getAllFunctions()` — the declaration replaces the substitution — so a
 * substituted member must never match the declared list. Properties stay name-keyed: Kotlin
 * properties cannot overload, so for them the name *is* the signature.
 */
internal fun KSDeclaration.isDeclaredBy(cls: KSClassDeclaration): Boolean {
  if (parentDeclaration != cls) return false
  return when (this) {
    is KSPropertyDeclaration -> {
      val name: String = simpleName.asString()
      cls.getDeclaredProperties().any { it.simpleName.asString() == name }
    }

    is KSFunctionDeclaration -> {
      val key: List<String> = forwardSignatureKey()
      cls.getDeclaredFunctions().any { declared -> declared.forwardSignatureKey() == key }
    }

    else -> true
  }
}

/**
 * A function's identity for the "is this the same declaration" question: simple name, then the
 * extension receiver if it has one, then one key per parameter position. Arity falls out of the
 * list length.
 *
 * One spelling, shared with ADR-082's supertype-member comparison (`ForwardSupertypeMembers`,
 * which layers its type-parameter wildcard on top of [forwardTypeKey]); this side is strict.
 */
internal fun KSFunctionDeclaration.forwardSignatureKey(): List<String> =
  listOf(simpleName.asString()) +
      listOfNotNull(extensionReceiver?.resolve()?.forwardTypeKey()) +
      parameters.map { parameter -> parameter.type.resolve().forwardTypeKey() }

/**
 * [forwardSignatureKey] read from the *inherited* side: the same positions, with a position that
 * mentions a type parameter spelled `null`, which [admits] treats as matching any type
 * (ADR-082's wildcard).
 *
 * The wildcard belongs to whichever side is read unsubstituted. `open class Base<T>` spells its own
 * `f(x: T)` and `holds(xs: List<T>)` regardless of what `class Sub : Base<String>()` writes, so a
 * strict comparison would call `Sub.f(x: String)` a fresh slot; a supertype in
 * `ForwardSupertypeMembers` spells its members the same way. Both read this key and compare it
 * against the subject's strict [forwardSignatureKey], so the two comparisons cannot drift.
 */
internal fun KSFunctionDeclaration.forwardInheritedSignatureKey(): List<String?> =
  listOf<String?>(simpleName.asString()) +
      listOfNotNull(extensionReceiver?.resolve()).map { it.forwardWildcardTypeKey() } +
      parameters.map { parameter -> parameter.type.resolve().forwardWildcardTypeKey() }

/**
 * [forwardTypeKey], wildcarded: `null` for a position that *mentions* a type parameter anywhere in
 * its arguments, see [mentionsTypeParameter].
 */
internal fun KSType.forwardWildcardTypeKey(): String? =
  if (mentionsTypeParameter()) null else forwardTypeKey()

/**
 * ADR-082's match rule, this side inherited: equal arity, and each position either wildcarded here
 * or equal to the declared one. The name sits in position 0 of both keys and is never wildcarded,
 * so it has to match like any other position.
 */
internal fun List<String?>.admits(declared: List<String>): Boolean =
  size == declared.size &&
      zip(declared).all { (inherited, own) -> inherited == null || inherited == own }

/**
 * One type position, as a comparable string: the alias-expanded declaration's qualified name, its
 * type arguments, and nullability. A type *parameter* spells as its own simple name, so `T` and
 * `kotlin.String` differ, which is exactly what makes a substituted member distinguishable from a
 * declared one.
 *
 * The arguments are part of the key because the outer declaration alone is not an identity: a
 * subclass declaring `describe(tags: List<Int>)` beside the base's substituted
 * `describe(tags: List<String>)` spelled `kotlin.collections.List` both times, so the substituted
 * member matched the declared list and ADR-101's duplicate overload returned one level down (a
 * second `Describe(IReadOnlyList<string>)` on the subclass plus a spurious `_2` export). Kotlin and
 * C# both accept that overload pair, so the declared one is fully bindable; only the key was wrong.
 *
 * ADR-082's supertype-member wildcard layers on top of this and has to stay in step: a position
 * that *mentions* a type parameter anywhere in its arguments wildcards there, see
 * [mentionsTypeParameter] and `ForwardSupertypeMembers`.
 */
internal fun KSType.forwardTypeKey(): String {
  val expanded: KSType = expandAliases()
  val declaration: KSDeclaration = expanded.declaration
  val name: String = declaration.qualifiedName?.asString() ?: declaration.simpleName.asString()
  val arguments: String =
    if (expanded.arguments.isEmpty()) ""
    else expanded.arguments.joinToString(",", "<", ">") { it.forwardTypeKey() }
  val nullable: Boolean = isMarkedNullable || expanded.isMarkedNullable
  return if (nullable) "$name$arguments?" else "$name$arguments"
}

/**
 * One type argument of [forwardTypeKey]: a star projection has no type and spells `*`, anything
 * else spells its variance keyword (when not invariant) followed by the argument type's own key,
 * which carries the argument's nullability along with it.
 */
private fun KSTypeArgument.forwardTypeKey(): String {
  val resolved: KSType = type?.resolve() ?: return "*"
  val prefix: String = when (variance) {
    Variance.COVARIANT -> "out "
    Variance.CONTRAVARIANT -> "in "
    else -> ""
  }
  return prefix + resolved.forwardTypeKey()
}

/**
 * Whether this type is a type parameter, or has one anywhere in its type arguments. ADR-082's
 * wildcard question, asked structurally so that a supertype's `List<T>` keeps matching a subtype's
 * `List<String>` now that [forwardTypeKey] tells the two apart.
 */
internal fun KSType.mentionsTypeParameter(): Boolean {
  val expanded: KSType = expandAliases()
  if (expanded.declaration is KSTypeParameter) return true
  return expanded.arguments.any { argument ->
    argument.type?.resolve()?.mentionsTypeParameter() == true
  }
}

private fun KSDeclaration.hasImplementation(): Boolean = when (this) {
  is KSFunctionDeclaration -> !isAbstract
  is KSPropertyDeclaration -> !isAbstract()
  else -> true
}

/**
 * Kotlin's overridability, as C# `virtual` has to mirror it: an explicit `open`, or an `override`
 * left open (Kotlin's default for an override).
 *
 * ADR-040 only ever needed the second arm: `Animal.fetch(item)` implementing `Pet.fetch` and
 * further overridden by `Cat.fetch` carries `OVERRIDE` and not `FINAL`, and C# needs `virtual` on
 * that declaration for `Cat`'s `override` to compile (CS0506 otherwise). ADR-101's 2026-09-10
 * amendment adds the first: a base class's *own* `open val` / `open var` is overridable too, and
 * had no route to `virtual` at all.
 *
 * An `abstract` member is open as well, but C# spells that `abstract`, never `virtual` (CS0503 on
 * the pair), so it is excluded here and rendered by the abstract path instead.
 */
internal fun Set<Modifier>.isOpenForOverride(): Boolean = !contains(Modifier.ABSTRACT) &&
    (contains(Modifier.OPEN) || (contains(Modifier.OVERRIDE) && !contains(Modifier.FINAL)))

/**
 * [isOpenForOverride] as seen from [owner], the class the member is rendered on.
 *
 * ADR-101 amendment (2026-09-27): an interface default that [owner] inherits without overriding
 * carries neither `open` nor `override` (an interface member never spells `open`), yet it is
 * exactly as overridable as a declared `open fun` once [owner] can be extended. The modifiers
 * alone rendered it non-virtual, so a Kotlin subclass overriding it rendered `override` against a
 * non-virtual member, CS0506. Only an `open` or `abstract` owner counts: a final class's
 * inherited default is final in Kotlin too, and its C# spelling stays unchanged.
 */
internal fun KSDeclaration.isOpenForOverrideOn(owner: KSClassDeclaration): Boolean {
  if (modifiers.isOpenForOverride()) return true
  val fromInterface: Boolean =
    (parentDeclaration as? KSClassDeclaration)?.classKind == ClassKind.INTERFACE
  return fromInterface && owner.isForwardExtensible() && hasImplementation()
}

/**
 * Whether a Kotlin subclass of this class can exist: it is `open` or `abstract`. The C# twin must
 * then not be `sealed` (CS0509 on the subclass) and its overridable members must be `virtual`
 * (CS0506 on the subclass's `override`). Read by the ordinary member rule above and by the sealed
 * route's arm modifiers, so an `abstract` arm is as extensible as an `open` one.
 */
internal fun KSClassDeclaration.isForwardExtensible(): Boolean =
  Modifier.OPEN in modifiers || Modifier.ABSTRACT in modifiers

/**
 * The C# name of the internal concrete wrapper nested in an `abstract` sealed arm, or null for any
 * other class. C# cannot instantiate the abstract arm, yet a Kotlin handle to any subclass of it
 * (exported or not) must still materialise as the arm, so the discriminator, the erased-generic
 * factory and an arm-typed return construct this wrapper instead: the ADR-040 backing-class shape,
 * one level down.
 *
 * `Backing` unless the arm already claims that name in C#, through a type Kotlin nests in it
 * (ADR-134) or one of its members (CS0102 either way), a type nested in a base (CS0108), the
 * wrapper of an abstract base above it (CS0108), or as its own name (CS0542); then the first
 * free `Backing_`-suffixed spelling. Consumers never name the wrapper, so any free name will do,
 * and deriving it from the declaration alone lets the classifier and the CIR translator agree.
 */
internal fun KSClassDeclaration.abstractBackingName(): String? {
  if (!hasAbstractBacking()) return null
  return freeBackingName()
}

/**
 * ADR-241: the C# name of the internal concrete wrapper nested in the sealed ROOT of an exported
 * exception hierarchy, or null for any other class. Kotlin throws an instance whose nearest
 * exported class is the root (an `internal` arm, or any unexported subclass the discriminator does
 * not list), and C# must still catch it as the root, which it cannot instantiate. Named by the
 * same rule as [abstractBackingName], so the abstract arms below it avoid it too.
 */
internal fun KSClassDeclaration.sealedExceptionBackingName(): String? {
  if (Modifier.SEALED !in modifiers || classKind != ClassKind.CLASS) return null
  if (exceptionCsharpBase() == null) return null
  val sealedAbove: Boolean = getAllSuperTypes()
    .mapNotNull { type -> type.declaration as? KSClassDeclaration }
    .any { base -> Modifier.SEALED in base.modifiers }
  if (sealedAbove) return null
  return freeBackingName()
}

private fun KSClassDeclaration.freeBackingName(): String {
  val taken: Set<String> = buildSet {
    add(simpleName.asString())
    declarations.filterIsInstance<KSClassDeclaration>().forEach { add(it.simpleName.asString()) }
    // A type nested in a base class (the sealed base included) is inherited, and hiding it is
    // CS0108.
    val bases: List<KSClassDeclaration> = getAllSuperTypes()
      .map { type -> type.declaration }
      .filterIsInstance<KSClassDeclaration>()
      .toList()
    bases
      .flatMap { base -> base.declarations.filterIsInstance<KSClassDeclaration>() }
      .forEach { add(it.simpleName.asString()) }
    // So is an abstract base's own wrapper (`Puppy : Animal` beside `Animal.Backing`).
    bases.forEach { base ->
      (base.abstractBackingName() ?: base.sealedExceptionBackingName())?.let(::add)
    }
    // And a subclass inherits this one, so its members must not hide it either.
    addAll(ForwardSubclassMemberNames.of(this@freeBackingName))
    getAllFunctions().forEach { add(it.csharpMemberName()) }
    getAllProperties().forEach { add(it.csharpMemberName()) }
  }
  return generateSequence("Backing") { name -> "${name}_" }.first { name -> name !in taken }
}

/**
 * Whether this class gets an [abstractBackingName] wrapper: any `abstract class`, an abstract
 * sealed arm or an ordinary abstract class, generic or not, at any depth.
 *
 * Its wrapper overrides the class's own abstract members and the interface members it leaves
 * unimplemented, both planned on the class itself as call-through exports, and the abstract
 * members an abstract base above it leaves open (`Puppy : Animal`), over the call-through export
 * that base planned (the base has a wrapper of its own, so it planned every one). A sealed base
 * projects its own members as concrete call-throughs, so it leaves nothing open.
 *
 * A generic abstract class's wrapper is generic too (`Trove.Backing<T> : Trove<T>`) and sits on
 * the ADR-196 non-generic holder, since nothing with an extern may nest in a generic type
 * (CS7042). A class below a generic abstract base (`Alcove : Trove<String>`) overrides what the
 * base leaves open over the base's exports, at its closed type arguments.
 */
internal fun KSClassDeclaration.hasAbstractBacking(): Boolean =
  Modifier.ABSTRACT in modifiers && classKind == ClassKind.CLASS

