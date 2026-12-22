package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.forward.BoundWire
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBridgeInterfacePlan
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardCirHandleStep
import io.github.xxfast.kotlin.native.nuget.processor.forward.OpenSlot
import io.github.xxfast.kotlin.native.nuget.processor.toCSharpName

/**
 * ADR-150 amendment: one inline segment of doc prose. Text, never markup: `renderDoc` escapes each
 * segment and then wraps it, which is the only way a code span holding `<T>` can come out as
 * `<c>&lt;T&gt;</c>` rather than as escaped markup or unescaped text.
 */
internal sealed interface CirDocInline {

  /** Prose exactly as the author wrote it. */
  data class Text(val value: String) : CirDocInline

  /** A backtick span, rendered `<c>`. */
  data class Code(val value: String) : CirDocInline

  /**
   * A KDoc `[link]` nothing has resolved. Rendered `<c>` with the author's own Kotlin spelling: a
   * cref naming a type the generated file does not declare is a CS1574 in a *consumer's* build of
   * a file they cannot edit, so an unresolved link never guesses one.
   */
  data class Link(
    val target: String,
    val label: String? = null,
    /**
     * The dotted type path, relative to the documented declaration's own package, that Kotlin
     * resolves [target] to there (its own class scope, then its package), or null when KSP found
     * no such type. Set, it confines `CirFile.resolveDocLinks()` to that one type in the
     * documented declaration's own namespace: a same-named type elsewhere is never borrowed.
     */
    val scopedPath: String? = null,
  ) : CirDocInline

  /**
   * A link `CirFile.resolveDocLinks()` proved against the declarations the finished file really
   * carries. [cref] is `global::`-qualified, which spike 1 (2026-09-20) verified resolves for a
   * nested class, an interface, an enum, a `readonly record struct` and a static class alike.
   */
  data class TypeRef(val cref: String, val label: String? = null) : CirDocInline
}

/** One run of prose: the inline segments of a paragraph, a tag's text or a summary. */
internal typealias CirDocText = List<CirDocInline>

/** ADR-150 amendment: one block of a `<remarks>` (or of a multi-block `<summary>`). */
internal sealed interface CirDocBlock {

  data class Para(val text: CirDocText) : CirDocBlock

  /** A fenced KDoc block, rendered as a `<code>` element whose content is escaped verbatim. */
  data class Code(val value: String) : CirDocBlock
}

/**
 * ADR-150: the C# XML doc comment of one generated declaration, in tag slots, as plain text.
 *
 * Built once per declaration (from `ForwardKdoc`) and rendered by `renderDoc`, which is the only
 * place any of this becomes markup.
 *
 * [remarks] holds the author's body paragraphs after the first. The generator's own prose
 * (ADR-064's no-public-constructor remark) is NOT here: it lives on the owning declaration as a
 * `remarks: List<String>`, and `renderDoc` takes it as its third argument so that one member always
 * renders exactly one `<remarks>` element -- author paragraphs first, generated ones last.
 */
internal data class CirDoc(
  val summary: CirDocText? = null,
  /** Fenced blocks that sat inside the first body paragraph, rendered inside `<summary>`. */
  val summaryCode: List<String> = emptyList(),
  val remarks: List<CirDocBlock> = emptyList(),
  val params: List<CirDocParam> = emptyList(),
  val returns: CirDocText? = null,
  val throws: List<CirDocThrows> = emptyList(),
  /**
   * ADR-150 amendment: one entry per `@see`. A [CirDocInline.TypeRef] renders `<seealso cref>`;
   * anything else closes the `<remarks>` with a `See also:` paragraph, because `<seealso>` without
   * a cref says nothing.
   */
  val seeAlso: List<CirDocInline> = emptyList(),
)

/**
 * [text] is empty for a parameter the author did not document; the tag is still required (CS1573).
 */
internal data class CirDocParam(val name: String, val text: CirDocText)

/**
 * [cref] is a C# exception type this generator itself emits, so it always resolves (CS1574).
 *
 * ADR-241: [kotlinType] is the Kotlin class the `@throws` resolved to. When the finished file
 * declares that class as a generated exception type, `CirFile.resolveDocLinks()` crefs it instead,
 * with [exportedText] (the author's text without the `T: ` prefix an unmapped type carries).
 */
internal data class CirDocThrows(
  val cref: String,
  val text: CirDocText,
  val kotlinType: String? = null,
  val exportedText: CirDocText = text,
)

internal data class CirFile(
  val usings: List<String> = listOf("System", "System.Runtime.InteropServices"),
  val namespaces: List<CirNamespace>,
  val rootNamespace: String = namespaces.firstOrNull()?.name ?: "Interop",
)

internal data class CirNamespace(
  val name: String,
  val declarations: List<CirDeclaration>,
)

internal sealed interface CirDeclaration

internal data class CirStaticClass(
  val name: String,
  val members: List<CirMember>,
  // ADR-064 amendment (issue #249): generated prose for this declaration's single `<remarks>`,
  // one paragraph per member the bridge dropped from it. Attached by `CirFile.withSkipRemarks`
  // after translation, never during it; text, not markup (`renderDoc` escapes).
  val remarks: List<String> = emptyList(),
) : CirDeclaration

internal data class CirInterface(
  val name: String,
  val typeParameters: List<CirTypeParameter> = emptyList(),
  val properties: List<CirInterfaceProperty>,
  val methods: List<CirInterfaceMethod>,
  // ADR-134: a nested type declared inside a Kotlin `interface` is declared inside the generated
  // `public interface I<Name>` block, which is where Kotlin's own scope puts it. The ADR-040
  // backing wrapper beside it declares nothing: one Kotlin type, one C# declaration.
  val nestedDeclarations: List<CirDeclaration> = emptyList(),
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
  // ADR-064 amendment (issue #249): generated `<remarks>` prose, one paragraph per member the
  // bridge dropped from this declaration. Attached by `CirFile.withSkipRemarks` after translation.
  val remarks: List<String> = emptyList(),
  // Interface super-interfaces: the kept (exported) direct supers, spelled for C# with their type
  // arguments (`INamed`, `IHolder<int>`), rendered ahead of `IDisposable`.
  val superInterfaces: List<String> = emptyList(),
  // ADR-174 ruling 5: `IAsyncDisposable` beside `IDisposable`, when the interface projects a
  // scope-using member.
  val isAsyncDisposable: Boolean = false,
  // ADR-204: a sealed interface reconstructed over its declared arms carries an internal `_handle`,
  // the `get_type` extern and a `FromHandle` switching to each arm's own class. Null otherwise.
  val discriminator: CirInterfaceDiscriminator? = null,
  // ADR-224: a bridged generic interface's bridge state (`KeepsakeBridgeState<T>`), minted by
  // the `INugetBridgeable<IKeepsake<T>>` default method so an erased `Wrap<T>` reaches it.
  val bridgeMint: String? = null,
) : CirDeclaration

/**
 * ADR-204: the discriminator a sealed interface over declared arms carries. [arms] are the C#
 * spellings of the arm classes, under the number the Kotlin `get_type` export answers for each.
 */
internal data class CirInterfaceDiscriminator(
  val libraryName: String,
  val nativePrefix: String,
  val arms: Map<Int, String>,
)

internal data class CirInterfaceProperty(
  val name: String,
  val type: String,
  val hasSetter: Boolean = false,
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
  // Interface super-interfaces: a diamond member two kept supers both declare is redeclared with
  // `new`, which hides both and makes `d.Name` unambiguous (CS0121 / CS0108 otherwise).
  val isNew: Boolean = false,
  // ROADMAP line 28 x issue #249: a partial skip (ADR-075's refused setter) names the property it
  // left get-only, on `IFoo` exactly as on a class.
  val remarks: List<String> = emptyList(),
) {
  init {
    requireUnescaped(name)
  }

  /** The rendered C# identifier: [name], `@`-escaped when it is a keyword. */
  val identifier: String get() = toCSharpName(name)
}

internal data class CirInterfaceMethod(
  val name: String,
  val returnType: String,
  val parameters: List<CirParameter>,
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
  // Interface super-interfaces: see [CirInterfaceProperty.isNew].
  val isNew: Boolean = false,
  // ADR-174: a `suspend` member, declared with the trailing `CancellationToken ... = default` the
  // class route's `Async` method takes, so an implementing class satisfies it.
  val isAsync: Boolean = false,
  // A default interface method body (statements), or null for a signature-only member. Only the
  // `Result<T>` Try twin has one, so a C# class implementing the interface keeps compiling.
  val body: String? = null,
  // The `Result<T>` member's non-throwing `TryX` twin, rendered right after it.
  val tryOverload: CirInterfaceMethod? = null,
) {
  init {
    requireUnescaped(name)
  }

  /** The rendered C# identifier: [name], `@`-escaped when it is a keyword. */
  val identifier: String get() = toCSharpName(name)
}

/**
 * ADR-179: a CIR public member name is always unescaped. It is also the stem of derived names
 * (`Native_...` externs), so only a renderer escapes it, through each member type's `identifier`.
 */
internal fun requireUnescaped(name: String) {
  require(!name.startsWith("@")) {
    "C# member name $name is pre-escaped; CIR holds it unescaped and the renderer escapes it"
  }
}

internal data class CirClass(
  val name: String,
  /** ADR-237: the Kotlin qualified name a boxed instance reports, keying the `object` read. */
  val kotlinName: String? = null,
  /**
   * ADR-147: the class's own declared type parameters, empty for an ordinary class. A generic
   * class is an ordinary [CirClass] with this list filled: it renders `Crate<T>` plus a `where`
   * clause per bounded parameter, and its members carry `T` at every position the plan admitted.
   */
  val typeParameters: List<CirTypeParameter> = emptyList(),
  val libraryName: String,
  val nativePrefix: String,
  val constructor: CirConstructor?,
  val secondaryConstructors: List<CirConstructor> = emptyList(),
  val properties: List<CirProperty>,
  val methods: List<CirMethod>,
  // The data-class `copy()` method when it routes through the shared callable plan (Phase 6);
  // null when it is ineligible for planning (e.g. an object-typed constructor parameter) and
  // falls back to the legacy hand-rolled route in `dataClassNativeImports`/`renderDataClassMethods`.
  val copyMethod: CirMethod? = null,
  val callbackMethods: List<CirCallbackMethod> = emptyList(),
  val storedCallbackMethods: List<CirStoredCallbackMethod> = emptyList(),
  val interfaceBridgeMethods: List<CirInterfaceBridgeMethod> = emptyList(),
  val interfaces: List<String> = emptyList(),
  val superClass: String? = null,
  // ADR-241: the shared-contract exception type a ROOT exported `Throwable` class derives from
  // (only when [superClass] is null). Null for every other class.
  val exceptionBase: String? = null,
  // ADR-241: a `Throwable` class at any depth: its data-class `ToString` is not rendered, because
  // `KotlinException.ToString` carries the Kotlin trace.
  val isException: Boolean = false,
  val isDataClass: Boolean = false,
  val isAbstract: Boolean = false,
  // ADR-101 amendment (2026-09-10): a non-abstract Kotlin `open class`, i.e. one an exported
  // subclass may extend. Only `Dispose()` reads it, to render `virtual` instead of nothing: a
  // subclass always spells its inherited `Dispose` `override`, which is CS0506 against a
  // non-virtual base. An abstract base already renders `abstract void Dispose();` and a final
  // class has nothing that can override it, so both keep their shipped spelling.
  val isOpen: Boolean = false,
  // ADR-040: true for the generated interface backing wrapper (`sealed class Pet : IPet`) — no
  // public constructor, and the `sealed` modifier communicates that consumers should implement
  // `IPet` rather than subclass this handle wrapper.
  val isSealed: Boolean = false,
  // ADR-173: the C# interface (`IPet`) this class is the ADR-040 backing wrapper of, or null for
  // every ordinary class. Drives the interface-keyed `NugetMarshal.Factories` entry.
  val backsInterface: String? = null,
  // ADR-224: the generic interface slots this class's static constructor fills with `??=`
  // (`NugetFactory<IKeepsake<T>>`), so an erased read of a Kotlin-backed `IKeepsake<X>` finds
  // the generic backing wrapper once the consumer touched either the wrapper or an implementer.
  val interfaceSlots: List<OpenSlot> = emptyList(),
  val companionMembers: List<CirMember> = emptyList(),
  // ADR-159: `hasScope` -- this class, or a kept ancestor, owns the one coroutine scope. Drives the
  // scope block in `Dispose()`, which every level below the owner must repeat (a derived `Dispose`
  // replaces the base body rather than chaining into it).
  val hasSuspendMethods: Boolean = false,
  // ADR-159: this class is the scope OWNER, i.e. the root-most class in the kept chain that
  // projects a scope-using member. The owner alone declares `_scopeHandle`, `GetOrCreateScope()`,
  // `DisposeAsync` and the `IAsyncDisposable` base-list entry, wherever in the chain it sits;
  // descendants inherit all four. Split out of [hasSuspendMethods] because deriving one flag from
  // projected members alone would have made a derived class drop the base's scope cleanup silently.
  val ownsScope: Boolean = false,
  // ADR-159: this concrete class carries the `DisposeAsync` BODY as an `override`, because the
  // owner above it is abstract and could only declare it (an abstract class has no
  // `Native_Dispose` import to drain into). `DisposeAsync` follows `Dispose`'s spelling, which is
  // the rule that makes `IAsyncDisposable` satisfiable on an abstract owner at all.
  val overridesDisposeAsync: Boolean = false,
  // ADR-174: the non-generic carrier this class hoists its externs into (`FeedNative`), so a
  // generic implementer's explicit interface implementations can reach the interface's imports.
  // Null keeps the externs private in the class; a generic class always hoists into
  // `{Name}Native` (ADR-147).
  val nativeCarrier: String? = null,
  // ADR-064 amendment (2026-09-10): plain-text prose for the class's `<remarks>` doc comment, set
  // only when WARNING_NO_PUBLIC_CONSTRUCTOR fires, off the same detail string the diagnostic uses.
  // Text, not markup: `renderDoc` owns the XML escaping, because the detail names Kotlin
  // constructors as `<init>`.
  //
  // ADR-150 amendment (2026-09-20): a LIST, and the generator's half of the one `<remarks>` this
  // member renders -- the author's KDoc paragraphs come first, off `doc.remarks`, and every
  // paragraph here follows them.
  val remarks: List<String> = emptyList(),
  // ADR-150: the author's KDoc, as plain text in tag slots. Null when the declaration has none,
  // when it is `@suppress`ed, or when the doc came from a non-KOTLIN origin. `renderDoc` owns the
  // escaping, the same way `renderRemarks` does.
  val doc: CirDoc? = null,
  // ADR-133: public nested `class`/`object`/`interface`/`enum` declared inside this type,
  // rendered inside its block exactly as ADR-009 renders a sealed arm. Empty for a declaration
  // with no nested declarations, which keeps every construction site intact.
  val nestedDeclarations: List<CirDeclaration> = emptyList(),
  // The internal concrete wrapper nested in an abstract class (`abstractBackingName`), or null.
  // C# cannot instantiate the class, so every handle that materialises as it constructs this.
  val backingName: String? = null,
  // Whether the wrapper must implement an abstract `DisposeAsync` (see `translateClass`).
  val backingOverridesDisposeAsync: Boolean = false,
  // The abstract members this class inherits still unimplemented from abstract bases above it,
  // grouped by the base whose call-through exports the wrapper calls (`translateClass`).
  val backingInherited: List<CirBackingInherited> = emptyList(),
  // ADR-204: the sealed interfaces over declared arms this class is an arm of, spelled as its base
  // list spells them. Each takes an explicit `NugetKotlinHandle I<Name>._handle => _handle;`.
  val handleInterfaces: List<String> = emptyList(),
  // ADR-116 amendment (2026-11-09, issue #613): the Kotlin names of the enclosing exported bases
  // whose `private static extern`s this nested subclass sees, so each extern it redeclares with the
  // same signature renders `new` (CS0108 otherwise). Empty for a top-level or generic class.
  val hidesExternsOf: Set<String> = emptySet(),
  // ADR-242: set exactly when the forward classifier admits this data class as a C# value.
  val dataValue: CirDataValue? = null,
) : CirDeclaration

internal data class CirValueClass(
  val name: String,
  /** ADR-237: the Kotlin qualified name a boxed instance reports, keying the `object` read. */
  val kotlinName: String? = null,
  val libraryName: String,
  val nativePrefix: String,
  val underlyingType: String,
  val underlyingName: String,
  val underlyingNativeType: String,
  val underlyingIsReference: Boolean = false,
  val constructors: List<CirValueClassConstructor> = emptyList(),
  val properties: List<CirProperty>,
  val methods: List<CirMethod>,
  /**
   * ADR-229: the members on the static suspend route, each its `[DllImport]` and an instance
   * `XAsync` method that passes the underlying's wire as the receiver.
   */
  val asyncMembers: List<CirMember> = emptyList(),
  /** ADR-240: the content `Equals(V)` / `GetHashCode()` lines of a bytes or collection struct. */
  val contentEquality: List<String> = emptyList(),
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
  /**
   * ADR-150 amendment (2026-09-20): the KDoc of the UNDERLYING property, which is never a
   * [CirProperty] -- each value-class shape renders that member itself, so it has no other slot.
   *
   * Where it lands depends on the shape. A VALUE underlying renders it as the `<summary>` of the
   * `public <T> <Name> { get; }` line. A REFERENCE underlying has no such line -- the positional
   * record header declares the property -- so its summary becomes the `<param name="<Name>">` of
   * the record TYPE, which is the only legal spelling and which the compiler then copies onto the
   * positional property itself (verified 2026-09-20; see `renderReferenceValueClass`).
   */
  val underlyingDoc: CirDoc? = null,
  // ADR-064 amendment (issue #249): generated `<remarks>` prose, one paragraph per member the
  // bridge dropped from this declaration. Attached by `CirFile.withSkipRemarks` after translation.
  val remarks: List<String> = emptyList(),
  /**
   * ADR-171: the box/unbox pair behind `NugetMarshal.Boxers` and this struct's `Factories` entry,
   * or null when the planner planned none (the underlying cannot cross). Both registry lines are
   * gated on it, so a struct with no pair keeps today's erased-position behaviour.
   */
  val boxing: CirValueClassBoxing? = null,
  /**
   * ADR-220: a generic value class's own type parameters, rendered on the positional record
   * header (`Sticker<T>(T Value)`). Empty for every non-generic value class.
   */
  val typeParameters: List<String> = emptyList(),
  /**
   * ADR-225: the members planned on the ordinary route, rendered on the struct with `this` as the
   * receiver: every member and secondary constructor of a generic value class, and a member with
   * its own type parameters on any value class. A generic struct hoists their externs (CS7042).
   */
  val routeMembers: List<CirValueClassRouteMember> = emptyList(),
) : CirDeclaration

/**
 * ADR-225: one ordinary-route member of a value-class struct: its extern, and the C# member that
 * calls it. A [CirValueClassRouteKind.CONSTRUCTOR]'s [method] is the private static
 * `CreateChecked_N` helper the public constructor chains through (`: this(CreateChecked_2(...))`).
 */
internal data class CirValueClassRouteMember(
  val import: CirDllImport,
  val method: CirMethod,
  val kind: CirValueClassRouteKind,
  /** The public constructor's doc, for a [CirValueClassRouteKind.CONSTRUCTOR]. */
  val doc: CirDoc? = null,
)

internal enum class CirValueClassRouteKind { METHOD, PROPERTY, CONSTRUCTOR }

/**
 * ADR-171: the two private externs and the two `internal static` helpers (`NugetBox`,
 * `NugetUnbox`) rendered inside the record struct beside `CreateChecked`.
 *
 * @param boxParameter the `NugetBox` parameter name [boxArguments] read from.
 * @param boxArguments the box extern's input arguments, the value lowered to its underlying wire.
 * @param unboxResult the `NugetUnbox` return expression over the extern's `nativeResult`.
 */
internal data class CirValueClassBoxing(
  val boxImport: CirDllImport,
  val unboxImport: CirDllImport,
  val boxParameter: String,
  val boxArguments: List<String>,
  val unboxResult: String,
  /**
   * ADR-228: a generic value class's own `T` underlying as C# spells it (`T`, `T?`): the box
   * passes its `NugetMarshal.Wrap<T>` box and the unbox reads `FromHandle<T>`. Null for a phantom
   * or non-generic underlying, which crosses on its own wire.
   */
  val ownUnderlying: String? = null,
  /**
   * ADR-226: the unbox's has-value `valueOut` slot for a nullable primitive underlying
   * (`TreatCount(val count: Int?)`), whose export returns `bool`. Null otherwise.
   */
  val unboxValueOut: CirParameter? = null,
  /**
   * ADR-240: an ADR-235 WIRE struct's whole `NugetBox` body (the underlying's handle scope around
   * the extern) and `NugetUnbox` body (the extern over `boxed`, read on the result wire). Null for
   * every other value class, whose pair renders from [boxArguments] and [unboxResult].
   */
  val boxBody: String? = null,
  val unboxBody: String? = null,
)

internal data class CirValueClassConstructor(
  val parameters: List<CirParameter>,
  val nativeName: String,
  val body: String,
  // Distinguishes constructor entry points / C# native methods. Empty for the
  // primary (catid_create / Native_Create); "_2", "_3", … for secondaries. See
  // ADR-035 (aligns value classes with ADR-034's regular-class scheme).
  val nativeSuffix: String = "",
  // ADR-077: wire-typed DllImport parameters and lowered call arguments when the public and
  // native shapes differ (an enum parameter is `Mood` publicly but `int` on the wire, called as
  // `(int)mood`). Null means the public shape is already the wire shape, the pre-existing routes.
  val nativeParameters: List<CirParameter>? = null,
  val nativeArguments: List<String>? = null,
  /**
   * ADR-150 amendment (2026-09-20): the author's KDoc for the `public <Name>(...)` rendered around
   * this. A value-class PRIMARY takes it from the class comment's `@constructor` / `@param` /
   * `@property` tags, since a primary constructor reports no `docString` of its own; a secondary
   * documents itself. A reference-underlying value class has no entry here for its primary at all:
   * ADR-035 leaves that surface to the positional record header (a hand-written twin is CS0111).
   */
  val doc: CirDoc? = null,
  /**
   * The has-value `valueOut` slot of a nullable value-type underlying (`TreatCount(val count: Int?)`):
   * the export returns `bool` and writes the value through it, as every nullable primitive result
   * does. Null for every other underlying, whose result is the underlying's own wire.
   */
  val valueOut: CirParameter? = null,
  /**
   * ADR-245 decision 4: the call-scoped handles [nativeArguments] name (a bound transfer GCHandle,
   * a collection, bytes), built before the native call and released by [cleanup] on every exit.
   */
  val prelude: List<ForwardCirHandleStep> = emptyList(),
  val cleanup: List<String> = emptyList(),
)

internal data class CirEnum(
  val name: String,
  val libraryName: String,
  // ADR-133: the C entry-point prefix, the enclosing chain (`owner_kind`); the enum entry point
  // used to be composed from the simple name alone.
  // ADR-163: no default. It used to fall back to `name.lowercase()`, which is exactly the
  // unqualified spelling two same-named enums in two packages collided on, so a translator that
  // forgot to pass it would silently reintroduce the collision.
  val nativePrefix: String,
  // ADR-133: the C# spelling with its enclosing scope (`Owner.Kind`), used by the extension class,
  // which cannot itself nest (CS1109) and so stays at namespace level as `OwnerKindExtensions`.
  val csName: String = name,
  val entries: List<CirEnumEntry>,
  // ADR-006 amendment: the projected members of the `{Enum}Extensions` class, off the enum's
  // ENUM_MEMBER property plans (`ForwardCirPropertyProjection.enumMember`): imports, the bare
  // getters and any `SetX` setters, in plan order.
  val extensionMembers: List<CirMember> = emptyList(),
  // ADR-064 amendment (issue #249) for the ENUM_MEMBER position: one paragraph per member property
  // the plan named a skip, rendered as `<remarks>` on the enum itself (the extension class is
  // shared with extensions over the enum and has no single owner).
  val remarks: List<String> = emptyList(),
  // ADR-150: the author's KDoc, as plain text in tag slots. Null when the declaration has none,
  // when it is `@suppress`ed, or when the doc came from a non-KOTLIN origin. `renderDoc` owns the
  // escaping, the same way `renderRemarks` does.
  val doc: CirDoc? = null,
  /**
   * ADR-094 (write side): the box import `NugetMarshal.Boxers` calls for this enum at an erased
   * generic slot, or null when the planner planned none. Rendered in `NugetMarshal`, not in the
   * `{Enum}Extensions` class, which exists only for an enum with members of its own.
   */
  val boxImport: CirDllImport? = null,
  /** ADR-237: the Kotlin qualified name a boxed instance reports, keying the `object` read. */
  val kotlinName: String? = null,
) : CirDeclaration

internal data class CirSealedClass(
  val name: String,
  val libraryName: String,
  val nativePrefix: String,
  val subclasses: List<CirSealedSubclass>,
  /**
   * ADR-101 amendment (2026-09-27): the nearest exported base class, spelled for C#, or null when
   * the whole declared chain is outside the export set. When set, the sealed base inherits
   * `_handle`, `INugetHandle` and `IDisposable` from it rather than declaring them.
   */
  val superClass: String? = null,
  // ADR-241: as [CirClass.exceptionBase], for a sealed exception hierarchy root, and the root's
  // Kotlin FQN, the `KotlinType` a C#-constructed (handle-less) instance reports.
  val exceptionBase: String? = null,
  val exceptionKotlinType: String? = null,
  // ADR-241: a `Throwable` base at any depth, so it chains the snapshot constructor its arms call.
  val isException: Boolean = false,
  // ADR-241: the sealed ROOT of an exported exception hierarchy declares an internal concrete
  // wrapper of this name, which `MapExported` constructs for a throwable whose nearest exported
  // class is the root. Null for every other sealed class.
  val exceptionBackingName: String? = null,
  /**
   * ADR-101 amendment (2026-09-27): the exported interfaces the sealed base lists, spelled for C#,
   * so `is`/`as` against them hold. An unexported one is dropped with
   * `SKIPPED_UNEXPORTED_SUPERTYPE` and its members re-home onto [properties] / [methods].
   */
  val interfaces: List<String> = emptyList(),
  /**
   * ADR-111 amendment (2026-09-11): the base's properties, projected from base-keyed ADR-062 plans
   * exactly as an ordinary [CirClass]'s are. ADR-101 amendment (2026-09-27): declared ones plus
   * every inherited one no rendered C# supertype carries (an unexported base's, and any
   * interface's). They render `virtual` rather than `abstract` even when Kotlin declares them
   * `abstract`: the export is keyed to the base type, so Kotlin's own dispatch picks the arm's
   * body, and an `abstract` C# member would force every arm to declare an override, which a
   * covariant arm cannot spell (CS1715 then CS0534).
   */
  val properties: List<CirProperty> = emptyList(),
  /**
   * ADR-116 amendment (2026-09-11): the method half of [properties], on the same membership rule.
   * A base `open fun` an arm does not override lives here and nowhere else, which is what lets
   * the arm inherit it in C# the way it already inherits it in Kotlin.
   */
  val methods: List<CirMethod> = emptyList(),
  /**
   * ADR-175: the base's own `suspend` members on the legacy suspend route, under the base's own
   * prefix (`shape_area_async`), projected by the same `suspendMembers` an ordinary class uses.
   * The export dispatches through `asStableRef<Base>()`, so every arm (the enum-arm box included)
   * inherits the one C# member. The base's Flow/StateFlow *properties* ride [properties] with
   * `isFlow` set.
   */
  val asyncMembers: List<CirMember> = emptyList(),
  /** ADR-175: the base's own Flow/StateFlow-returning methods, the [asyncMembers] twin. */
  val flowMembers: List<CirMember> = emptyList(),
  /**
   * ADR-175 (ADR-159's owner rule): the base declares the one coroutine scope of every instance
   * in the hierarchy (`_scopeHandle`, `GetOrCreateScope()`, `IAsyncDisposable`, an abstract
   * `DisposeAsync`), because it projects a scope-using member. Each arm then overrides
   * `DisposeAsync` instead of owning a scope of its own.
   */
  val ownsScope: Boolean = false,
  /**
   * ADR-134: a type declared inside the sealed base in Kotlin, rendered inside the same
   * `public abstract class` block ADR-009 owns -- after the arm blocks, before `Native_GetType`.
   */
  val nestedDeclarations: List<CirDeclaration> = emptyList(),
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
  // ADR-064 amendment (issue #249): generated `<remarks>` prose, one paragraph per member the
  // bridge dropped from this declaration. Attached by `CirFile.withSkipRemarks` after translation.
  val remarks: List<String> = emptyList(),
  /**
   * ADR-199: a generic sealed type's own parameters. Non-empty renders the generic route: the
   * base `Outcome<T>`, its arms and [nestedDeclarations] on the non-generic holder `Outcome`, and
   * every extern hoisted out of a generic type (CS7042).
   */
  val typeParameters: List<CirTypeParameter> = emptyList(),
  /**
   * ADR-199: the intermediate sealed arms of a generic hierarchy (`Outcome.Fault<T>`), each a
   * generic sealed hierarchy of its own rendered on this one's holder, with [superClass] this base.
   */
  val intermediates: List<CirSealedClass> = emptyList(),
  /**
   * ADR-199: this type's C# name as its holder's parent sees it (`Outcome.Fault`), which is what
   * an arm nested below it spells its base with. Equal to [name] at the top level.
   */
  val scopedName: String = name,
) : CirDeclaration

internal data class CirSealedSubclass(
  /** What the Kotlin `get_type` export answers for this arm; its position when null. */
  val number: Int? = null,
  // ADR-241: as [CirClass.isException].
  val isException: Boolean = false,
  val name: String,
  /** ADR-237: the Kotlin qualified name a boxed instance reports, keying the `object` read. */
  val kotlinName: String? = null,
  val nativePrefix: String,
  val properties: List<CirProperty>,
  /**
   * ADR-148: the arm's own public constructors, projected from the ADR-062 callable plan the way
   * an ordinary [CirClass]'s [CirClass.constructor] / [CirClass.secondaryConstructors] are. Empty
   * for an `object` arm, for an abstract intermediate arm, and for an arm whose every constructor
   * the planner refused -- the last of which also carries [remarks] and a
   * `WARNING_NO_PUBLIC_CONSTRUCTOR`. The internal handle constructor is rendered regardless and is
   * not one of these.
   */
  val constructors: List<CirConstructor> = emptyList(),
  /**
   * ADR-148: the consumer-facing twin of `WARNING_NO_PUBLIC_CONSTRUCTOR` for an arm, the same
   * prose [CirClass.remarks] carries for an ordinary class. Empty whenever the arm either exports a
   * constructor or never declared a public one (an `object` arm declares none).
   */
  val remarks: List<String> = emptyList(),
  /**
   * ADR-116: the arm's own member functions, projected from the ADR-062 callable plan the way an
   * ordinary [CirClass]'s methods are: declared ones, plus those inherited from an interface the
   * sealed type does not carry (ADR-101 amendment 2026-09-27). Empty for an arm with none. A
   * `suspend` member rides [asyncMembers] (ADR-118), a `Flow`-returning one [flowMembers]
   * (ADR-124), and a per-call lambda or an add/remove pair [callbackMembers] (ADR-116 amendments);
   * a generic member or a `suspend` lambda parameter has no arm route at all and is named by a
   * `SKIPPED_UNSUPPORTED_COMBINATION` diagnostic instead.
   */
  val methods: List<CirMethod> = emptyList(),
  /**
   * ADR-118: the arm's own `suspend` members (on the same membership rule as [methods]),
   * projected by the same `suspendMembers` function an ordinary class's `companionMembers` carry
   * -- a [CirDllImport] and an async [CirMethod] per member, which is why they cannot ride
   * [methods].
   */
  val asyncMembers: List<CirMember> = emptyList(),
  /**
   * ADR-124: the arm's Flow/StateFlow-returning **methods**, projected by the same `flowMembers`
   * function an ordinary class's `companionMembers` carry -- a [CirDllImport] set and a
   * `CirMethod(isFlow = true)` per member, which is why they cannot ride [methods] either. The
   * arm's flow *properties* do ride [properties]: a flow property is a [CirProperty] like any
   * other, with `isFlow` set.
   */
  val flowMembers: List<CirMember> = emptyList(),
  /**
   * ADR-116 amendment (2026-09-11): the arm's own **per-call lambda-parameter** methods
   * (ADR-036), projected by the same `translateCallbackMethod` an ordinary class's are. A
   * [CirDllImport] plus a `CirCallbackMethod` per member, which is why they cannot ride [methods]
   * either. Deliberately not folded into [hasSuspendMethods]: the callback route runs
   * synchronously and needs no scope of the arm's own.
   */
  val callbackMembers: List<CirMember> = emptyList(),
  /**
   * Whether the arm owns a coroutine scope, which is what gives it its `_scopeHandle`,
   * `GetOrCreateScope()`, `IAsyncDisposable` and `DisposeAsync`. ADR-118 set it for a suspending
   * arm; ADR-124 widened it to a flow-bearing one (a flow method or a flow property), because the
   * collect protocol needs a scope of the arm's own exactly as an `async` body does. The name is
   * kept: [CirClass.hasSuspendMethods] already carries the same widened meaning, and renaming one
   * half would make the two disagree.
   *
   * Deliberately derived from what actually **projected** rather than from a `getAllFunctions()`
   * scan: a base-declared (`open suspend fun`) or ADR-114 refused member would otherwise give the
   * arm a scope no member on it ever uses. One boolean for both routes, so an arm carrying suspend
   * *and* flow members emits exactly one scope field.
   */
  val hasSuspendMethods: Boolean = false,
  /**
   * ADR-175: whether the scope [hasSuspendMethods] reports is the arm's OWN. False when the sealed
   * base (or its kept base) owns it (ADR-159's root-most rule): the arm then declares no scope
   * field, no `GetOrCreateScope` and no `IAsyncDisposable`, but its `Dispose()` still cleans the
   * inherited scope up and [overridesDisposeAsync] supplies the drain body.
   */
  val ownsScope: Boolean = hasSuspendMethods,
  /** ADR-175: the arm overrides the abstract owner's `DisposeAsync`, not its own `Native_Dispose`. */
  val overridesDisposeAsync: Boolean = false,
  val isDataClass: Boolean = false,
  /**
   * ADR-157: the C# spelling of the enum this arm boxes (`Patch`), or null for every ordinary arm.
   *
   * Set only on a `{Enum}Arm`. It carries exactly two things the renderer cannot derive: that the
   * managed equality block compares over `Value` rather than calling a Kotlin `equals` export (an
   * enum has no data-class members to export), and the type to spell in `Equals`'s pattern.
   */
  val boxedEnumType: String? = null,
  /**
   * Issue #54: whether the subclass is declared *inside* its sealed base in Kotlin. C# follows the
   * Kotlin scope, so a nested one is rendered inside the base's braces (`Shape.Circle`) and a
   * sibling is rendered after them, at namespace level (`Label`). Either way the exports keep the
   * sealed prefix, and either way the sealed route is the only thing that declares the type.
   */
  val isNested: Boolean = true,
  /**
   * ADR-009 amendment (2026-09-11): whether the arm is declared `open` in Kotlin. An open arm
   * renders `public class` instead of `public sealed class`, because a Kotlin subclass of it is
   * collected as an ordinary class with the arm as its base, and `sealed` there is CS0509 on that
   * subclass and CS0549 on every `virtual` member the arm needs. A final arm is unchanged.
   */
  val isOpen: Boolean = false,
  /**
   * Set only for an `abstract` arm: the name of the internal concrete wrapper nested in it
   * (`abstractBackingName`). The arm renders `public abstract class`, and everything that
   * materialises the arm from a handle constructs this wrapper instead, since `new` on the
   * abstract arm is CS0144.
   */
  val backingName: String? = null,
  /**
   * ADR-101 amendment (2026-09-27): the exported interfaces the arm lists after its sealed base,
   * spelled for C#, so `arm is IFoo` holds. Built by the ordinary class's interface rule: one the
   * sealed base already carries (itself, for a sealed interface) is left to the base, and an
   * unexported one is dropped with `SKIPPED_UNEXPORTED_SUPERTYPE` while its members re-home onto
   * the arm. Empty for an ADR-157 enum-arm box.
   */
  val interfaces: List<String> = emptyList(),
  /**
   * ADR-134: a type declared inside the *arm* in Kotlin (`Purr.On.Trace`), rendered inside the
   * arm's own block -- a different function from the base's, which is why it needs its own slot.
   */
  val nestedDeclarations: List<CirDeclaration> = emptyList(),
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
  /** ADR-199: the C# arm's type parameters by the arm rule (`Err<T>` for `Outcome<Nothing>`). */
  val typeParameters: List<CirTypeParameter> = emptyList(),
  /** ADR-199: the C# base the arm derives from, when the sealed base is generic (`Outcome<T>`). */
  val baseType: String? = null,
  /**
   * ADR-199: what the generic base's `FromHandle` evaluates for this arm, with `handle` in scope:
   * `new Outcome.Ok<T>(handle, out _)`, a cast through `object` for an arm that closes an
   * invariant parameter, or an intermediate arm's own `FromHandle`. Null on the ADR-009 route.
   */
  val fromHandle: String? = null,
  /** ADR-199: an intermediate arm, declared by its own [CirSealedClass.intermediates] entry. */
  val isIntermediate: Boolean = false,
  /**
   * ADR-199: what a generic arm's static constructor stores in its `NugetFactory<T>` slot, with
   * `handle` in scope (`new Outcome.Ok<T>(handle, out _)`), so an erased read of an arm
   * instantiation only the consumer chose still materialises. Null for a closed arm.
   */
  val selfFactory: String? = null,
  // ADR-204: as [CirClass.handleInterfaces], for a sealed-class arm.
  val handleInterfaces: List<String> = emptyList(),
)

internal data class CirObject(
  val name: String,
  val libraryName: String,
  val nativePrefix: String,
  val methods: List<CirMember>,
  // ADR-133: an `object` owner carries nested declarations too (`Registry.Entry`).
  val nestedDeclarations: List<CirDeclaration> = emptyList(),
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
  // ADR-064 amendment (issue #249): generated `<remarks>` prose, one paragraph per member the
  // bridge dropped from this declaration. Attached by `CirFile.withSkipRemarks` after translation.
  val remarks: List<String> = emptyList(),
  /**
   * ADR-196: this is no Kotlin `object` but the non-generic holder `Tin` a generic class `Tin<T>`
   * declares its nested types on. It has no members of its own, so the generic class's dropped
   * members are never named on it.
   */
  val isNestedTypeHolder: Boolean = false,
) : CirDeclaration

internal enum class CirVariance { INVARIANT, COVARIANT, CONTRAVARIANT }

/** ADR-147 amendment: C#'s spelling of a Kotlin `T : Any` bound. */
internal const val NOTNULL_CONSTRAINT: String = "notnull"

/**
 * ADR-198: C#'s spelling of a Kotlin `T : Enum<T>` bound, one list entry because `struct` must lead
 * the constraint list. `global::`, because a user type named `Enum` in an enclosing namespace
 * shadows the `System` one a `using` directive imports.
 */
internal const val ENUM_CONSTRAINT: String = "struct, global::System.Enum"

internal data class CirTypeParameter(
  val name: String,
  val bounds: List<String> = emptyList(),
  val variance: CirVariance = CirVariance.INVARIANT,
)

internal data class CirMarshalHelper(
  val libraryName: String,
  // ADR-073: NugetMarshal.CreateMap/CreateSet call into NugetMapNative/NugetSetNative, which are
  // only emitted (as separate CirMapHelper/CirSetHelper declarations) when the tracker actually
  // saw a Map/Set collection anywhere in the file. Gating these two method bodies on the same
  // flags keeps a library with, say, only List parameters (and no Map/Set at all) compiling --
  // otherwise CreateMap/CreateSet would reference a native class that was never emitted, a
  // CS0103 for every such consumer.
  val includesMap: Boolean = false,
  val includesSet: Boolean = false,
  // ADR-099: same gate for CreateList and ReadList, both of which call into NugetListNative.
  val includesList: Boolean = false,
  // ADR-151: the same gate for CreateBytes and ReadBytes, which call into NugetBytesNative.
  val includesBytes: Boolean = false,
  // ADR-084: `HandleOf` falls back to `NugetBridge.HandleFor` for a value with no `_handle` (a
  // C#-implemented Kotlin interface). Gated on the same principle as includesMap/includesSet: the
  // fallback only compiles where a CirBridgeHelper was actually emitted.
  val includesBridge: Boolean = false,
  // ADR-094: one entry per concrete handle wrapper in the whole file, rendered as the
  // `NugetMarshal.Factories` dictionary. `Materialize<T>` looks a type up here instead of calling
  // `Activator.CreateInstance` over the internal `T(IntPtr)` constructor, which AOT-only runtimes
  // (Mac Catalyst, iOS) cannot do.
  val factories: List<CirFactoryEntry> = emptyList(),
  // ADR-171: the write-side twin of [factories], one `NugetMarshal.Boxers` line per value class
  // with a box/unbox pair, as the same `global::`-free qualified name. `Wrap<T>` looks the value's
  // runtime type up here before its `INugetHandle` tail.
  val boxers: List<String> = emptyList(),
  // ADR-094 (write side): one `Boxers` line per enum with a planned box, beside [boxers]. An enum
  // cannot declare members, so its box extern is rendered here, in `NugetMarshal`, with the row.
  val enumBoxers: List<CirEnumBoxer> = emptyList(),
  /**
   * ADR-199: a generic sealed hierarchy exists, so `NugetFactory<T>` is declared beside
   * `NugetMarshal` and `Materialize<T>` reads it after a `Factories` miss.
   */
  val includesFactorySlot: Boolean = false,
  /**
   * ADR-208 part E: the handle-keyed externs every closed flow type argument collects (and, for a
   * state flow, reads its value) through. Rendered here, in `NugetMarshal`, beside the
   * `Factories` lines that call them.
   */
  val flowArgumentImports: List<CirDllImport> = emptyList(),
  /**
   * ADR-215 lane A: the `<lib>__retain_handle` entry point `WrapOwned<T>` calls, or null when no
   * plan hands a `T` from a C# lambda back to Kotlin (then neither is rendered).
   */
  val retainHandleExport: String? = null,
  /**
   * ADR-239: every closed collection a lambda type argument or a boxed callback result carries,
   * read and written through `NugetMarshal.FromHandle<T>` / `Wrap<T>` by its static type.
   */
  val boxedCollections: List<CirBoxedCollection> = emptyList(),
  /**
   * ADR-239: every bound C# interface an erased position carries, read and written through
   * `NugetMarshal.FromHandle<T>` / `Wrap<T>` by its static type over the two generated exports.
   */
  val boundBoxes: List<CirBoundBox> = emptyList(),
  // ADR-239: the (envelope, from-text) exports when a `Throwable` crosses an erased position.
  val throwableEntries: Pair<String, String>? = null,
  // ADR-246: under `nuget.winrtSuperset` a bound box's externs are named for its exports, not its
  // position, so a Windows-only box ahead of a shared one leaves the shared one's tokens alone.
  val stableBoundNames: Boolean = false,
  // ADR-245 decision 5: the `Any` wire's WinRT arms, when the module reached a WinRT type.
  val winrtAny: CirWinRTAny? = null,
  // ADR-245 decisions 7 and 9: every `kotlin-winrt` enum and struct the module reached, read and
  // written at an erased position through its own `Factories`, `Boxers` and `KotlinTypes` rows.
  val winrtValues: List<CirWinRTValue> = emptyList(),
) : CirDeclaration

/**
 * ADR-245 decisions 7 and 9: one `kotlin-winrt` enum or struct at an erased position: the CsWinRT
 * type it is in C# ([csharpType], `global::`-qualified), the Kotlin class a boxed `Any` reports
 * ([kotlinName]), its raw C# type (`int`, or `uint` for a `u4` flags enum; a struct's bytes cross
 * as an `IntPtr` bytes handle) and its two generated exports.
 */
internal data class CirWinRTValue(
  val csharpType: String,
  val kotlinName: String,
  val raw: String,
  val boxEntry: String,
  val unboxEntry: String,
  val struct: Boolean = false,
) {
  val boxName: String get() = "Native_$boxEntry"
  val unboxName: String get() = "Native_$unboxEntry"

  /** The region every line of this type sits in: Windows only, since the type is CsWinRT's. */
  val regionKey: String get() = "helper:winrtValue.$boxEntry"

  /**
   * A `Factories` or `KotlinTypes` body over `handle`, the box released: an enum's raw value cast,
   * a struct's bytes (a handle `ReadBytes` disposes) read.
   */
  val read: String
    get() {
      val raw = "$unboxName(handle.DangerousGetHandle())"
      val value: String =
        if (struct) "NugetWinRT.FromBytes<$csharpType>(ReadBytes($raw))" else "($csharpType)$raw"
      return "{ try { return $value; } finally { handle.Dispose(); } }"
    }

  /** A `Boxers` body over `value`: the raw value boxed, or the bytes handle boxed and released. */
  val write: String
    get() = if (struct) {
      "{ IntPtr bytes = CreateBytes(NugetWinRT.ToBytes(($csharpType)value)); " +
        "try { return $boxName(bytes); } finally { NugetBytesNative.Dispose(bytes); } }"
    } else {
      "$boxName(($raw)($csharpType)value)"
    }
}

/**
 * ADR-245 decision 5: the two exports `ReadAny` and `WrapAnyReference` call for a WinRT object, and
 * the C# spelling of every reached mapped class, matched by type ahead of any CsWinRT object.
 */
internal data class CirWinRTAny(
  val tryUnboxEntry: String,
  val adoptEntry: String,
  val mapped: List<String>,
)

/**
 * ADR-239: one bound C# interface at an erased position: its `typeof` key, its two exports, and
 * the wire its box hands over.
 */
internal data class CirBoundBox(
  val csharpType: String,
  val boxEntry: String,
  val unboxEntry: String,
  val wire: BoundWire,
)

/**
 * ADR-239: one closed collection at an erased position. [type] is the public C# spelling
 * (`IReadOnlyList<string>`), the `typeof` key; [read] builds the C# collection from an owned
 * handle (and disposes it); [write] mints the Kotlin collection from the value, as `object`.
 */
internal data class CirBoxedCollection(val type: String, val read: String, val write: String)

/**
 * ADR-094 (write side): an enum's `Boxers` line. [qualifiedTypeName] is `global::`-free, as in
 * [CirFactoryEntry]; [boxImport] is the plan-projected extern the row calls with the ordinal.
 */
internal data class CirEnumBoxer(
  val qualifiedTypeName: String,
  val boxImport: CirDllImport,
)

// ADR-094: a registry line. [qualifiedTypeName] is the `global::`-free fully qualified C# name
// (`Clinic.ApiResult.Success`); the renderer adds the `global::` prefix, since the registry sits in
// the root namespace and cannot see child-namespace types unqualified.
internal data class CirFactoryEntry(
  val qualifiedTypeName: String,
  /** ADR-237: the Kotlin class this entry materialises, keying `NugetMarshal.KotlinTypes`. */
  val kotlinName: String? = null,
  // ADR-094 / issue #40: a sealed BASE is abstract, so `new Base(handle)` will not compile, but it
  // is still materialisable -- its generated `internal static Base FromHandle(IntPtr)` reads the
  // Kotlin-side discriminator and news up the right subclass. Entries flagged here render as a call
  // to that discriminator instead of a constructor, which is what lets `StateFlow<Sealed>.Value`
  // and `await foreach` over a `Flow<Sealed>` hand back the correct arm.
  val viaFromHandle: Boolean = false,
  // ADR-171: a value class. A record struct has no handle constructor; its generated
  // `NugetUnbox(IntPtr)` reads the boxed Kotlin value's underlying and disposes the handle.
  val viaNugetUnbox: Boolean = false,
  // ADR-094 amendment: an enum. It has no handle constructor; `NugetMarshal.UnwrapEnumOrdinal`
  // reads the Kotlin enum object's ordinal and disposes the handle, and the entry casts it.
  val viaEnumOrdinal: Boolean = false,
  // ADR-173: the type the entry constructs, when it differs from the `typeof` key. An exported
  // interface registers under `typeof(IPet)` and constructs its ADR-040 backing class `Pet`.
  val constructTypeName: String = qualifiedTypeName,
  /** ADR-199: the whole factory body over `handle`, for a closed generic sealed instantiation. */
  val constructExpression: String? = null,
)

// ADR-084: the C#-implemented-interface bridge layer -- `NugetBridge`, `NugetBridgeState`, and one
// `{Iface}BridgeState` per bridgeable interface. Emitted only when at least one interface plans.
internal data class CirBridgeHelper(
  val libraryName: String,
  val interfaces: List<CirBridgeInterface>,
  // ADR-232: the export-name segment `NugetHotFlowNative` imports under, when a slot is a hot flow.
  val hotFlowSegment: String? = null,
) : CirDeclaration

// The bridge layer is emitted into the root namespace while `IPet` lives in the namespace mapped
// from its Kotlin package, so every reference to the projected interface has to be qualified.
internal data class CirBridgeInterface(
  val csNamespace: String,
  val plan: ForwardBridgeInterfacePlan,
  // ADR-222: a generic interface's parameters, declared on its `{Iface}BridgeState<T>`.
  val typeParameters: List<CirTypeParameter> = emptyList(),
) {
  val csQualifiedName: String = "$csNamespace.${plan.csName}"
}

internal data class CirListHelper(
  val libraryName: String,
) : CirDeclaration

/** ADR-151: `NugetBytesNative`, the three `nuget_bytes_*` imports plus `nuget_dispose`. Emitted
 *  only when a `ByteArray` was actually planned somewhere in the file, the same gate
 *  [CirListHelper] rides. */
internal data class CirBytesHelper(
  val libraryName: String,
) : CirDeclaration

internal data class CirMapHelper(
  val libraryName: String,
) : CirDeclaration

internal data class CirSetHelper(
  val libraryName: String,
) : CirDeclaration

internal data class CirFuncNativeHelper(
  val libraryName: String,
  val arities: Set<Int>,
) : CirDeclaration

internal data class CirFuncHelper(
  val libraryName: String,
  val arities: Set<Int>,
  val helperNamespace: String,
) : CirDeclaration

internal data class CirSuspendFuncNativeHelper(
  val libraryName: String,
  val arities: Set<Int>,
) : CirDeclaration

internal data class CirSuspendFuncHelper(
  val libraryName: String,
  val arities: Set<Int>,
  val helperNamespace: String,
) : CirDeclaration

internal data class CirAsyncHelper(
  val libraryName: String,
) : CirDeclaration

internal data class CirScopeHelper(
  val libraryName: String,
) : CirDeclaration

internal data class CirJobHelper(
  val libraryName: String,
) : CirDeclaration

/**
 * ADR-129: the runtime helper, carrying `nuget_runtime_version`. Emitted for every library,
 * including a scalar-only one that needs no marshalling at all. It was once the only helper added
 * outside `CirTranslator`'s `needsMarshalHelper` gate; the 2026-09-20 amendment deleted that gate,
 * so the core helpers ([CirMarshalHelper], [CirErrorHelper]) are now unconditional alongside it,
 * and only the per-feature helpers (list, map, set, bytes, func, async, flow, bridge) stay
 * flag-gated.
 */
internal data class CirRuntimeHelper(
  val libraryName: String,
) : CirDeclaration

internal data class CirErrorHelper(
  val libraryName: String,
  // ADR-241: this library's exported `Throwable` classes, deepest first, and the export that turns
  // a Kotlin handle over one into its ADR-107 envelope (null when [exported] is empty).
  val exported: List<CirExportedException> = emptyList(),
  val envelopeEntry: String? = null,
  // ADR-245 decision 7: some target of this module sees `kotlin-winrt`, so a failure can arrive
  // keyed by its `HRESULT`. Every producer of the package renders the table then, WinRT or not.
  val hresults: Boolean = false,
) : CirDeclaration

/**
 * ADR-241: one arm of the generated `MapExported` switch: the key the Kotlin `nugetMappedType`
 * classified with `is`, and the C# type constructed over a handle to the thrown instance (an
 * abstract class's private concrete backing).
 */
internal data class CirExportedException(
  val key: String,
  val constructed: String,
)



internal data class CirFlowHelper(
  val libraryName: String,
  // ADR-065: also emit the KotlinStateFlow<T> subclass (implies needsFlow -- set by the tracker
  // whenever any StateFlow member is planned).
  val includesStateFlow: Boolean = false,
  // ADR-071: also emit the KotlinMutableStateFlow<T> subclass (implies includesStateFlow -- set by
  // the tracker whenever a publicly-DECLARED MutableStateFlow<T> member/return is planned).
  val includesMutableStateFlow: Boolean = false,
  // ADR-209: also emit KotlinSharedFlow<T> (`ReplayCache`), and KotlinMutableSharedFlow<T>
  // (`SubscriptionCount`, `EmitAsync`, `TryEmit`), which implies includesSharedFlow and
  // includesStateFlow.
  val includesSharedFlow: Boolean = false,
  val includesMutableSharedFlow: Boolean = false,
  // ADR-232: a C#-implemented interface has a hot-flow member, so the two mutable wrappers gain a
  // public `Create` over `NugetHotFlowNative`.
  val includesHotFlowHandles: Boolean = false,
) : CirDeclaration

// ADR-068: the two shared generic exports keyed on an already-obtained StateFlow<*> handle --
// `Collect`/`Value` on the awaited flow's own StableRef, rather than re-invoking a parent member.
// Emitted once per module (like [CirScopeHelper]/[CirJobHelper]), regardless of how many
// suspend-StateFlow members exist across every class.
internal data class CirStateFlowHandleHelper(
  val libraryName: String,
) : CirDeclaration

internal data class CirSubscriptionHelper(
  val libraryName: String,
) : CirDeclaration

internal data class CirCallbackDelegate(
  val name: String,
  val paramList: String,
  val returnType: String,
  // ADR-245: the statement that frees payload slot N (the thunk's `aN`) when the delegate never
  // runs, for a slot that is not a `NugetHandles.retain` box. Every other `IntPtr` slot is one.
  val slotReleases: Map<Int, String> = emptyMap(),
)

/**
 * ADR-210: one Begin thunk per payload WIRE shape of a suspend lambda parameter. [payloadTypes] are
 * the C ABI types of the payloads; the completion callback, the pending ctx, the key and the error
 * slot follow them on every Begin.
 */
internal data class CirAsyncBegin(
  val name: String,
  val payloadTypes: List<String>,
  // ADR-245: as [CirCallbackDelegate.slotReleases], for this Begin's ctx miss.
  val slotReleases: Map<Int, String> = emptyMap(),
)

/** ADR-210: one End thunk per result type; [invocation] reads the task handle `a0`. */
internal data class CirAsyncEnd(
  val name: String,
  val returnType: String,
  val invocation: String,
)

internal data class CirCallbackDelegateHelper(
  val delegates: List<CirCallbackDelegate>,
  // ADR-210: empty unless a bound member takes a suspend lambda parameter.
  val asyncBegins: List<CirAsyncBegin> = emptyList(),
  val asyncEnds: List<CirAsyncEnd> = emptyList(),
  // ADR-210: one Current thunk per `Flow<T>` parameter element type; empty when no bound member
  // takes one, which also keeps the shared enumeration thunks and classes out.
  val asyncCurrents: List<CirAsyncEnd> = emptyList(),
  // ADR-215 lane C: a `suspend` lambda's `T` result or a `Flow<T>` element crosses as an owned
  // box, so `NugetTasks` gains `BeginBoxed`/`EndBoxed` and the enumeration `CurrentBoxed`.
  val boxesObjects: Boolean = false,
  // ADR-231: a plain lambda on a legacy `suspend` or Flow member, whose key Kotlin releases through
  // `NugetAsyncReleaseContext` even when no suspend lambda or `Flow` parameter emits it.
  val includesReleaseContext: Boolean = false,
) : CirDeclaration

internal data class CirEnumEntry(
  val name: String,
  val ordinal: Int,
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
)

internal sealed interface CirMember

internal data class CirDllImport(
  val libraryName: String,
  val entryPoint: String?,
  val returnType: String,
  val name: String,
  val parameters: List<CirParameter>,
  val visibility: CirVisibility = CirVisibility.PUBLIC,
  val hasSyncErrorOut: Boolean = false,
  /**
   * ADR-111/ADR-116 amendment (2026-09-11): `private new static extern`, for a **nested** sealed
   * arm whose extern name collides with one on its base. The arms are declared inside the base
   * (ADR-009 / issue #54), so the base's private externs are accessible to them, and an arm that
   * overrides `sides` mints a `Native_Get_sides` beside the base's own: CS0108, which
   * `GeneratedBindingsCheck` compiles as an error. A sibling arm never sets it (the base's private
   * members are inaccessible there, so nothing is hidden and `new` would be CS0109).
   */
  val isNew: Boolean = false,
) : CirMember

// One interface method entry within a CirInterfaceBridgeMethod.
internal data class CirInterfaceBridgeMethodEntry(
  val methodCsName: String,       // "OnMeow"
  val methodKtName: String,       // "onMeow" (used as variable prefix: onMeowCb, onMeowPtr)
  val delegateName: String,       // "NugetObjectVoidCallback"
  val delegateParamList: String,  // "(IntPtr arg0Ptr, IntPtr _)"
  val callbackBody: String,       // C# inline body: "string arg0 = ...; listener.OnMeow(arg0);"
) {
  init {
    requireUnescaped(methodCsName)
  }
}

// A class method that is the subscribe half of an interface-bridge pair (add*/subscribe*).
// The paired parameter is a Kotlin interface type, not a lambda.
// Generates an IDisposable factory method backed by two native exports with N function pointers.
internal data class CirInterfaceBridgeMethod(
  val csMethodName: String,        // "AddListener", or the add half's `@CSharpName`
  val csAddNativeName: String,     // "Native_AddListener", always from the Kotlin name
  val csRemoveNativeName: String,  // "Native_RemoveListener"
  val subscribeEntryPoint: String, // "cateventsource_addListener"
  val removeEntryPoint: String,    // "cateventsource_removeListener"
  val libraryName: String,
  val interfaceCsName: String,     // "ICatEventListener"
  val className: String,           // "CatEventSource"
  val entries: List<CirInterfaceBridgeMethodEntry>,
  // ADR-246: the pair over the listener's members that name no `kotlin-winrt` type, for a listener
  // that has both kinds: the form a consumer without the projection compiles.
  val shared: CirInterfaceBridgeMethod? = null,
) : CirMember {
  init {
    requireUnescaped(csMethodName)
  }

  /** The rendered C# identifier: [csMethodName], `@`-escaped when it is a keyword. */
  val identifier: String get() = toCSharpName(csMethodName)
}

// A class method that is the subscribe half of a stored-callback pair (add*/subscribe*).
// Generates an IDisposable factory method backed by two native exports.
internal data class CirStoredCallbackMethod(
  val csMethodName: String,           // "AddMoodListener", or the add half's `@CSharpName`
  val csAddNativeName: String,        // "Native_AddMoodListener", always from the Kotlin name
  val csRemoveNativeName: String,     // "Native_RemoveMoodListener"
  val subscribeEntryPoint: String,    // "cat_addMoodListener"
  val removeEntryPoint: String,       // "cat_removeMoodListener"
  val libraryName: String,
  val delegateName: String,           // "NugetIntVoidCallback"
  val delegateParamList: String,      // "(int arg0Ord, IntPtr _)"
  val csParamType: String,            // "Action<Mood>"
  val nativeCallbackBody: String,     // body inside the nativeCallback lambda
  // "Cat": the owner the disposed-receiver check names; a sealed arm's own name, not its base's.
  val className: String,
  // ADR-239: for a managed listener (a result, a widened payload, or a generic owner), the
  // expression minting the Kotlin lambda over `listener` (`NugetManagedLambda.Mint(...)`); the
  // delegate, thunk and callback body are then unused.
  val managedMint: String? = null,
) : CirMember {
  init {
    requireUnescaped(csMethodName)
  }

  /** The rendered C# identifier: [csMethodName], `@`-escaped when it is a keyword. */
  val identifier: String get() = toCSharpName(csMethodName)
}

// A class method that accepts a lambda parameter from C# (phase 7 reverse interop).
internal data class CirCallbackMethod(
  val csMethodName: String,
  // The private extern, always from the Kotlin name ("Native_Fetch").
  val csNativeName: String,
  val nativeEntryPoint: String,
  val libraryName: String,
  val nativeImportReturnType: String,
  val lambdaParamName: String,
  val delegateName: String,
  val delegateParamList: String,
  val csReturnType: String,
  val csParamType: String,
  val callbackBody: String,
  val wrapperBody: String,
) : CirMember {
  init {
    requireUnescaped(csMethodName)
  }

  /** The rendered C# identifier: [csMethodName], `@`-escaped when it is a keyword. */
  val identifier: String get() = toCSharpName(csMethodName)
}

/**
 * ADR-230 amendment: the setter of a static flow `var` ([CirMethod.flowSetter]). [body] is the
 * statements, written against `value`; [receiver] is the `this` parameter of an enum body's
 * `Set<P>` method, null for a `set` accessor.
 */
internal data class CirFlowSetter(
  val body: String,
  val receiver: CirParameter? = null,
)

internal data class CirMethod(
  val name: String,
  val returnType: String,
  val nativeReturnType: String = returnType,
  val nativeName: String = "Native_$name",
  /**
   * ADR-090: the private `[DllImport]` extern's C# name, when it is not `Native_$name`.
   *
   * Two overloads share one public name but must not share one extern (CS0111), so a numbered
   * member carries the numbered extern name here. Null keeps the shipped `Native_$name`.
   */
  val externName: String? = null,
  val parameters: List<CirParameter>,
  val body: String,
  val visibility: CirVisibility = CirVisibility.PUBLIC,
  val isStatic: Boolean = false,
  val isAbstract: Boolean = false,
  val isOverride: Boolean = false,
  // ADR-116 amendment (2026-09-11): the method-side twin of [CirProperty.isNew]. A sealed arm
  // whose Kotlin `override` narrows the base's return type cannot spell a C# `override` for every
  // shape (a value-type covariant return is CS0508), so it hides the base member instead. Without
  // the modifier the hide is a CS0108 warning, which `GeneratedBindingsCheck` compiles as an error.
  val isNew: Boolean = false,
  // ADR-040 fixture gap: a class method that implements an interface member (no CLASS supertype,
  // so `isOverride` is false) but whose Kotlin `override` is not `final` is open for further
  // override by a subclass (Kotlin's default: an `override` member stays open unless marked
  // `final`) — Animal.fetch(item) implementing Pet.fetch, further overridden by Cat.fetch, is
  // exactly this shape. C# requires the base declaration to say `virtual` for that subclass
  // `override` to compile (CS0506 otherwise).
  val isVirtual: Boolean = false,
  val isExtension: Boolean = false,
  val typeParameters: List<CirTypeParameter> = emptyList(),
  val isAsync: Boolean = false,
  /**
   * ADR-229: a value-class member on the static suspend route. Rendered as an instance method of
   * the record struct with no `_handle` and no scope; this argument is passed to the extern first.
   */
  val asyncReceiver: CirParameter? = null,
  val asyncReturnType: String = "",
  /**
   * ADR-216 (second amendment): the `NugetFactory<T>` fills a `suspend` or `Flow` member's body
   * opens with, for every open instantiation its signature nests. The ordinary routes fill through
   * their own body; these two render theirs from this model.
   */
  val openSlotFills: String = "",
  // ADR-119: the C# expression turning the awaited `resultPtr` into [asyncReturnType], for a
  // suspend member returning a collection (`NugetMarshal.ReadList<T>(resultPtr, ...)`). Null keeps
  // the shipped `new T(resultPtr)` / `FromHandle<T>(resultPtr)` selection in `renderAsyncMethod`.
  val asyncResultRead: String? = null,
  val isSyncErrorCheckEnabled: Boolean = false,
  val isFlow: Boolean = false,
  /**
   * ADR-230: a flow member of an owner with no C# instance scope. Its externs take no `_handle` and
   * no scope; a held flow collects with a null scope, an ad-hoc root scope per collection.
   */
  val isStaticFlow: Boolean = false,
  /** ADR-230: the static flow member is a Kotlin property, rendered as a get-only C# property. */
  val isFlowProperty: Boolean = false,
  /**
   * ADR-230: the C# expression a static flow member passes first to every extern (an enum's
   * ordinal, a value class's underlying); null for an owner with no receiver slot.
   */
  val flowReceiverArgument: String? = null,
  /** ADR-230: the local [flowReceiverArgument] is copied to first, so no lambda captures `this`. */
  val flowReceiverLocal: String? = null,
  /** ADR-228: [flowReceiverLocal] holds an unboxed generic value class underlying. */
  val flowReceiverBox: Boolean = false,
  /** [flowReceiverLocal] holds the struct, and each extern call mints this handle from it. */
  val flowReceiverMint: String? = null,
  /** ADR-228: generic value class instantiations the member registers before handing one out. */
  val flowRegistrations: List<String> = emptyList(),
  // ADR-065: true when this is a StateFlow-returning method. Reuses isFlow's whole legacy route
  // (the _collect export + KotlinFlow substrate) and additionally renders a KotlinStateFlow<T>
  // wrapper plus a synchronous `_value` native import (see [stateFlowValueNativeName]).
  val isStateFlow: Boolean = false,
  val flowElementType: String = "",
  // ADR-123: the `read:` argument a collection element passes to KotlinFlow<T>/KotlinStateFlow<T>,
  // the per-member `Func<IntPtr, T>` that materialises one emission through `NugetMarshal.ReadList`
  // and kin. Null leaves the shipped construction untouched, so a non-collection element still
  // reads through the constructors' default `NugetMarshal.FromHandle<T>`.
  val flowElementRead: String? = null,
  // ADR-068, nullable element: an awaited `StateFlow<T?>` reads each `.Value` through the
  // runtime's null-aware `nuget_stateflow_value_or_null` instead of `nuget_stateflow_value`.
  val flowElementNullable: Boolean = false,
  /** ADR-194: collector keyed on the acquired Flow, with no acquisition parameters. */
  val acquiredFlowCollectNativeName: String? = null,
  // ADR-068: the awaited value is a `StateFlow` holder (`KotlinStateFlow<T>` or, ADR-071,
  // `KotlinMutableStateFlow<T>`) over the runtime's handle-keyed pair. A structural flag, so the
  // renderer never reads the route off [asyncReturnType]'s spelling (ADR-209).
  val isAwaitedStateFlow: Boolean = false,
  // ADR-209: the KotlinSharedFlow<T> / KotlinMutableSharedFlow<T> surface of a flow method return
  // or an awaited flow; null for a plain Flow or a StateFlow.
  val sharedFlow: CirSharedFlow? = null,
  // ADR-233 amendment: the `_flow` extern a re-invoked flow method return mints its own Kotlin handle
  // through (`MintHandle`) when C# hands the wrapper back to Kotlin; empty when it has none.
  val flowMintNativeName: String = "",
  /**
   * ADR-230 amendment: a static flow `var`'s setter: a `set` accessor on the static property, or
   * for an enum body's member (an extension property) the `Set<P>` extension method ADR-006 gives
   * an ordinary enum `var`. Null for a get-only member.
   */
  val flowSetter: CirFlowSetter? = null,
  // ADR-026 amendment (2026-10-09): the acquired Flow is a nullable member (`Flow<T>?`), so the
  // task yields `KotlinFlow<T>?` and a zero `resultPtr` completes with null. A flag, never a `?`
  // on [asyncReturnType], which the completion reuses inside `new ...(`.
  val acquiredFlowNullable: Boolean = false,
  // ADR-068, collection element: an awaited `StateFlow<List<T>>` reads through its own
  // flow-handle-keyed `_collect` / `_value` pair instead of `NugetStateFlowNative`. Null for every
  // other awaited `StateFlow`, which keeps the shared runtime pair.
  val awaitedStateFlowCollectNativeName: String? = null,
  val awaitedStateFlowValueNativeName: String? = null,
  // The collect lambda's four parameters (`onNext, onComplete, onError, userData`), minted apart
  // from this method's own parameters (`ForwardLegacyNames`): a lambda parameter spelled like a
  // user parameter would shadow it, and the native call inside the lambda would pass the callback
  // where the user's argument belongs. [body] spells the same names.
  val flowCallbackNames: List<String> = listOf("onNext", "onComplete", "onError", "userData"),
  // The native method name (e.g. "Native_MoodReportValue") of the sibling `_value` DllImport
  // this StateFlow method's companion-member list also carries. Empty unless [isStateFlow].
  val stateFlowValueNativeName: String = "",
  // ADR-071: true when this is a MutableStateFlow-returning method whose element/member is not
  // nullable (v1 scope) -- renders KotlinMutableStateFlow<T> instead of KotlinStateFlow<T> and
  // additionally carries the sibling `_set_value` DllImport named by
  // [stateFlowSetValueNativeName]. Empty (false) unless [isStateFlow].
  val isMutableStateFlow: Boolean = false,
  // The native method name (e.g. "Native_MoodReportSetValue") of the sibling `_set_value`
  // DllImport. Empty unless [isMutableStateFlow].
  val stateFlowSetValueNativeName: String = "",
  // ADR-071: the `_set_value` slots after the flow handle and the C# arguments the write lambda
  // fills them with (by value, an object handle, or a nullable element's wire). Non-null exactly
  // when [isMutableStateFlow].
  val stateFlowWrite: CirStateFlowWrite? = null,
  // ADR-071 Alternative 4: the native method name of the flow-keyed `_compare_and_set` sibling
  // DllImport. Empty unless [isMutableStateFlow].
  val stateFlowCompareAndSetNativeName: String = "",
  // ADR-067: true when the StateFlow member itself is nullable (`StateFlow<T>?` return). Renders
  // the return type as `KotlinStateFlow<T>?` and gates a `_has_value` presence-probe DllImport /
  // null-check before construction. Since 2026-10-09 (ADR-026 amendment) a plain
  // `Flow<T>?` return sets it too, rendering `KotlinFlow<T>?` behind the same probe.
  val isStateFlowNullableMember: Boolean = false,
  // The native method name (e.g. "Native_MoodReportHasValue") of the sibling `_has_value`
  // presence-probe DllImport. Empty unless [isStateFlowNullableMember].
  val stateFlowHasValueNativeName: String = "",
  // Extra raw native (DllImport) parameter declarations spliced in between the method's own
  // parameters and the trailing `out IntPtr error` — e.g. `out int value` for a nullable-
  // primitive return's out-parameter (ADR-061 §5). Empty for every other shape.
  val extraNativeParams: List<String> = emptyList(),
  // When true, `renderMethod` skips `renderSyncErrorCheckMethod`'s auto cast-only cascade (which
  // has no object-wrap / list-materialize / nullable-primitive-out-param branches) and instead
  // renders `body` verbatim via the generic multi-line template, while `isSyncErrorCheckEnabled`
  // still controls the native DllImport's trailing `out IntPtr error` (ADR-061).
  val hasCustomBody: Boolean = false,
  // Overrides the DllImport's native parameter shape when it differs from [parameters] in count
  // or order (e.g. one nullable-primitive public parameter fans out into two adjacent native
  // ones, or a collection parameter's native shape is a single IntPtr list handle rather than its
  // public `IReadOnlyList<T>` type). Null (the default) keeps deriving the DllImport 1:1 from
  // [parameters], the existing behavior for every plain (cast-only) parameter shape. Only
  // consulted for class methods, whose DllImport is derived generically by
  // [CirClass.methodNativeImport]; static/extension methods build their own [CirDllImport]
  // directly and ignore this field.
  val nativeParameters: List<CirParameter>? = null,
  // ADR-150: the author's KDoc, as plain text in tag slots. Null when the declaration has none,
  // when it is `@suppress`ed, or when the doc came from a non-KOTLIN origin. `renderDoc` owns the
  // escaping, the same way `renderRemarks` does.
  val doc: CirDoc? = null,
  // ADR-174: set on a generic implementer's forwarder, the interface spelling (`IFeed`) the member
  // is explicitly implemented for. The renderer drops the modifiers and the `= default` token.
  val explicitInterface: String? = null,
  // The non-throwing `bool TryX(..., out T value, out Exception? failure)` twin of a `Result<T>`
  // member, rendered right after it. It rides on this method rather than beside it in a member
  // list because it shares this method's extern: a second CirMethod would mint a second
  // `[DllImport]` through `methodNativeImport`. Its `override`/`virtual`/`abstract`/`static`
  // modifiers are this method's at render time, since translators adjust those after projection.
  val tryOverload: CirMethod? = null,
  // Issue #610: true when the body passes the owner's `_handle` as its receiver, so the renderer
  // opens it with [disposedOwnerGuard]. Set by the ADR-062 plan route's `classMethod` only: a
  // value-class `boxed` member or an interface default member is non-static with no `_handle`.
  val guardsReceiver: Boolean = false,
) : CirMember {
  init {
    requireUnescaped(name)
  }

  /** The rendered C# identifier: [name], `@`-escaped when it is a keyword. */
  val identifier: String get() = toCSharpName(name)
}

/**
 * ADR-090: the private `[DllImport]` extern's C# name. The numbered name a plan carried, else the
 * shipped `Native_$name`.
 *
 * The fallback serves hand-built CIR only: every production instance method comes from
 * `ForwardCirPlanProjection.classMethod`, which sets [CirMethod.externName]. [CirMethod.name] is
 * never escaped (ADR-179), so the fallback cannot emit `Native_@lock`.
 */
internal val CirMethod.resolvedExternName: String
  get() = externName ?: "Native_$name"

/**
 * ADR-071: how a settable `KotlinMutableStateFlow<T>.Value` write crosses its `_set_value` export,
 * decided once by the translator so the extern and the write lambda cannot disagree.
 *
 * [parameters] are the native slots after the receiver handle: one by-value slot, one object
 * handle, or (nullable element write) the has-value pair of a nullable scalar. [arguments] is the
 * C# argument list that fills them from the lambda's `v`. [rejectsNull] keeps the
 * `ArgumentNullException` guard a non-null object element needs before it reads `v._handle`. A
 * non-null `String` element needs no statement: its argument is the guarded read itself
 * (`nonNullStringOrThrow`).
 */
internal data class CirStateFlowWrite(
  val parameters: List<CirParameter>,
  val arguments: String,
  val rejectsNull: Boolean = false,
  /**
   * ADR-215: the C# `T` of a boxed element (`Brook<T>.Level`). [arguments] is then the bare
   * variable, which the lambda wraps with `NugetMarshal.Wrap<T>` before the call and releases in a
   * `finally` (a minted box disposed, a borrowed wrapper kept alive). Null for every other element.
   */
  val boxedType: String? = null,
  /** ADR-240: the handle a bytes, collection or interface element is minted into for the call. */
  val mint: CirStateFlowMint? = null,
)

/**
 * ADR-240: [create] spells the expression minting `<variable>Box` from a variable, [release] the
 * statement releasing it in the `finally`.
 */
internal class CirStateFlowMint(
  val create: (String) -> String,
  val release: (String) -> String,
)

/**
 * ADR-215: [call] (which spells each boxed [variables] as `<variable>Box`) between the boxes'
 * `Wrap<T>` and their release, one line per entry, at [indent]. [call] alone when nothing is boxed.
 */
internal fun CirStateFlowWrite.boxedCall(
  variables: List<String>,
  call: String,
  indent: String,
): List<String> {
  mint?.let { minted ->
    return buildList {
      variables.forEach { variable ->
        add("${indent}IntPtr ${variable}Box = ${minted.create(variable)};")
      }
      add("${indent}try")
      add("${indent}{")
      add("$indent    $call")
      add("${indent}}")
      add("${indent}finally")
      add("${indent}{")
      variables.forEach { variable -> add("$indent    ${minted.release(variable)}") }
      add("${indent}}")
    }
  }
  val type: String = boxedType ?: return listOf("$indent$call")
  return buildList {
    variables.forEach { variable ->
      add(
        "${indent}IntPtr ${variable}Box = " +
          "NugetMarshal.Wrap<$type>($variable!, out bool ${variable}Owned);",
      )
    }
    add("${indent}try")
    add("${indent}{")
    add("$indent    $call")
    add("${indent}}")
    add("${indent}finally")
    add("${indent}{")
    variables.forEach { variable ->
      add("$indent    if (${variable}Owned) NugetMarshal.Dispose(${variable}Box);")
      add("$indent    else GC.KeepAlive($variable);")
    }
    add("${indent}}")
  }
}

/** ADR-215: the argument a boxed write passes for [variable], else [arguments] as they are. */
internal fun CirStateFlowWrite.boxedArgument(variable: String): String =
  if (boxedType == null && mint == null) arguments else "${variable}Box"

/**
 * ADR-209: the externs a `KotlinSharedFlow<T>` / `KotlinMutableSharedFlow<T>` member's delegates
 * call, by their C# extern names. A generic implementer's forward ([carried]) prefixes each with
 * the interface's carrier, the way ADR-174 carries every other native name.
 */
internal data class CirSharedFlow(
  /** `${stem}ReplayCache`: the list handle of the replay cache, with an `out IntPtr error`. */
  val replayCache: String,
  /** The write surface, or null for a read-only `KotlinSharedFlow<T>`. */
  val mutable: CirMutableSharedFlow? = null,
) {
  val surface: SharedFlowSurface
    get() = if (mutable == null) SharedFlowSurface.READ_ONLY else SharedFlowSurface.MUTABLE

  fun carried(carrier: String): CirSharedFlow = CirSharedFlow(
    replayCache = "$carrier.$replayCache",
    mutable = mutable?.let { write ->
      write.copy(
        subscriptionCount = "$carrier.${write.subscriptionCount}",
        emit = "$carrier.${write.emit}",
        tryEmit = "$carrier.${write.tryEmit}",
      )
    },
  )
}

/** ADR-209: [CirSharedFlow]'s write half, crossing through the ADR-071 setter's [write] slot. */
internal data class CirMutableSharedFlow(
  val subscriptionCount: String,
  val emit: String,
  val tryEmit: String,
  val write: CirStateFlowWrite,
)

/**
 * ADR-071 Alternative 4: [this] write re-labelled for one `compareAndSet` slot, so the
 * `_compare_and_set` extern and its lambda cross `expect` and `update` through the setter's own
 * slots. [stem] renames the native parameters (`value` to `expect`, `valueHasValue` to
 * `expectHasValue`); [variable] is the lambda parameter that replaces the setter lambda's `v`.
 */
internal fun CirStateFlowWrite.relabelled(stem: String, variable: String): CirStateFlowWrite {
  val name = Regex("""(?<![.\w])value(HasValue)?\b""")
  return copy(
    parameters = parameters.map { param ->
      param.copy(name = name.replace(param.name) { "$stem${it.groupValues[1]}" })
    },
    arguments = Regex("""(?<![.\w])v\b""").replace(arguments, variable),
  )
}

internal data class CirProperty(
  val name: String,
  val type: String,
  val nativeReturnType: String,
  val nativeSetterType: String = nativeReturnType,
  val nativeName: String,
  val getter: String,
  val setter: String? = null,
  val extraNatives: List<CirExtraNative> = emptyList(),
  // A value-class getter's trailing `DllImport` out slots after its receiver: the has-value
  // `valueOut` of a nullable value-type result. Empty everywhere else.
  val nativeOutParameters: List<CirParameter> = emptyList(),
  val isStatic: Boolean = false,
  // ADR-040 fixture gap: the property-side twin of [CirMethod.isOverride]/[CirMethod.isVirtual] —
  // a property never carried either concept before this feature, because no prior fixture had a
  // class property implementing an interface member and then a subclass overriding it again
  // (Cat.Nickname overriding Animal.Nickname's implementation of Pet.nickname).
  val isOverride: Boolean = false,
  val isVirtual: Boolean = false,
  // ADR-111 amendment (2026-09-11): the `new` modifier, for a sealed arm whose Kotlin `override`
  // *narrows* the base's declared type (`Empty.sides: Int` over `NestedShape.sides: Int?`). C#
  // forbids a covariant property override (CS1715), so the arm hides the base member instead of
  // overriding it: two C# members over one Kotlin property, each reading through its own export.
  // Only the sealed route sets it; an ordinary class's covariant override is not a shipped shape.
  val isNew: Boolean = false,
  // ROADMAP line 28, case D: the interfaces (spelled for the C# explicit-member name, `ITally` or
  // `global::Ns.ITally`) whose `set` this property implements EXPLICITLY. Non-empty only when the
  // public property must stay get-only (it overrides a get-only base, CS0546); [setter] still
  // holds the body, so the `Native_Set_` import is emitted exactly as for a public setter.
  val explicitSetterInterfaces: List<String> = emptyList(),
  // Issue #610: the property-side twin of [CirMethod.guardsReceiver], set by the planned class
  // property route only. Both accessors open with [disposedOwnerGuard].
  val guardsReceiver: Boolean = false,
  // ADR-075 amendment (2026-09-10): the property-side twin of [CirMethod.isAbstract]: an
  // `abstract val`/`abstract var` the class declares without implementing. Renders bodiless
  // (`public abstract T Name { get; }`) so a subclass `override` compiles instead of CS0506.
  // Wins over [isVirtual]: `abstract virtual` is CS0503, `abstract override` is legal.
  val isAbstract: Boolean = false,
  // ADR-075 amendment (2026-09-11): false when this property is a declaration only, with no
  // Kotlin export behind it: an abstract property the class *inherits* from an exported interface
  // without implementing, spelled from the ADR-113 declaration catalog. The class-own abstract
  // case keeps its plan and therefore its import pair, so this stays true there. A `DllImport` for
  // an export nobody generated is what the ADR-055 contract check refuses.
  val hasNativeImport: Boolean = true,
  val isFlow: Boolean = false,
  // ADR-065: true when this is a StateFlow (or read-only MutableStateFlow view) property. Reuses
  // isFlow's whole legacy route (the _collect export + KotlinFlow substrate) and additionally
  // renders a KotlinStateFlow<T> wrapper plus a synchronous `_value` native import.
  val isStateFlow: Boolean = false,
  val flowElementType: String = "",
  val hasSyncErrorOut: Boolean = false,
  // ADR-067: true when the StateFlow member itself is nullable (`StateFlow<T>?` property). Renders
  // the property type as `KotlinStateFlow<T>?` and gates a `_has_value` presence-probe DllImport /
  // null-check before construction. Since 2026-10-09 (ADR-026 amendment) a plain
  // `Flow<T>?` property sets it too, rendering `KotlinFlow<T>?` behind the same probe.
  val isNullableMember: Boolean = false,
  // ADR-071: true when this is a MutableStateFlow property whose element/member is not nullable
  // (v1 scope) -- renders KotlinMutableStateFlow<T> instead of KotlinStateFlow<T> and additionally
  // carries the sibling `_set_value` DllImport named by [stateFlowSetValueNativeName].
  val isMutableStateFlow: Boolean = false,
  // The native method name (e.g. "Native_SetTreatCountValue") of the sibling `_set_value`
  // DllImport. Empty unless [isMutableStateFlow].
  val stateFlowSetValueNativeName: String = "",
  // ADR-071: the `_set_value` slots after the owner handle and the C# arguments the write lambda
  // fills them with. Non-null exactly when [isMutableStateFlow].
  val stateFlowWrite: CirStateFlowWrite? = null,
  // ADR-209: the KotlinSharedFlow<T> / KotlinMutableSharedFlow<T> surface; null for a plain Flow
  // or a StateFlow. [renderFlowPropertyNativeImports] declares its externs from [nativeStem].
  val sharedFlow: CirSharedFlow? = null,
  // ADR-233 amendment: a cold `Flow` `var`'s `_set_<p>_source` import, which takes a C#-made flow
  // through ADR-210's seam; true exactly when the Kotlin half emits that export.
  val flowSetterSource: Boolean = false,
  // Issue #38: true when this is a sealed-subclass property of a nullable non-String primitive
  // type (`Int?`), which crosses on the ADR-002 two-call pair (`_get_<p>_has_value` +
  // `_get_<p>_value`) instead of a single scalar slot. Read only by [renderSealedClass], which
  // then emits both DllImports in place of the single one. False everywhere else: the top-level
  // property path expresses the same shape through [extraNatives].
  val isNullablePrimitiveTwoCall: Boolean = false,
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
  // ADR-064 amendment (issue #249): the ONE per-member remark in the feature -- ADR-075's
  // partial skip, where the setter alone was refused and the property survives read-only, so the
  // paragraph belongs on the property a consumer can still call rather than on its type.
  val remarks: List<String> = emptyList(),
  // ADR-174: see [CirMethod.explicitInterface].
  val explicitInterface: String? = null,
) : CirMember {
  init {
    requireUnescaped(name)
  }

  /** The rendered C# identifier: [name], `@`-escaped when it is a keyword. */
  val identifier: String get() = toCSharpName(name)
}

/**
 * ADR-188: a Kotlin extension property, rendered as a C# 14 extension member inside its
 * `{Receiver}Extensions` static class:
 *
 * ```csharp
 * extension(Cat receiver)
 * {
 *     public bool IsKitten { get { ... } }
 * }
 * ```
 *
 * The block's parameter is always named `receiver`, which is what [getter] and [setter] reference.
 * The bodies are baked at the extension-method depth (brace at column 8), and the renderer moves
 * them in to the accessor depth. The private `[DllImport]` externs stay ordinary class-level
 * [CirDllImport] members beside this one: an extension block cannot declare an extern.
 */
internal data class CirExtensionProperty(
  val receiverType: String,
  val name: String,
  val type: String,
  val getter: String,
  val setter: String? = null,
  val doc: CirDoc? = null,
  // ADR-238: the block's own type parameters, `extension<T>(Bindle<T> receiver) where T : ...`.
  val typeParameters: List<CirTypeParameter> = emptyList(),
) : CirMember {
  init {
    requireUnescaped(name)
  }

  /** The rendered C# identifier: [name], `@`-escaped when it is a keyword. */
  val identifier: String get() = toCSharpName(name)
}

internal data class CirExtraNative(
  val entryPointSuffix: String,
  val returnType: String,
  val name: String,
  val hasValueParam: Boolean = false,
  val hasSyncErrorOut: Boolean = false,
)

internal data class CirConstructor(
  val parameters: List<CirParameter>,
  val body: String,
  val hasErrorCheck: Boolean = false,
  // Distinguishes secondary constructor entry points / C# native methods from the
  // primary's. Empty for the primary (cat_create / Native_Create); "_2", "_3", …
  // for secondaries (cat_create_2 / Native_Create_2). See ADR-034.
  val nativeSuffix: String = "",
  // Overrides the DllImport's native parameter shape when it differs from [parameters] in count
  // or order (e.g. one nullable-primitive public parameter fans out into two adjacent native
  // ones, or a collection parameter's native shape is a single IntPtr list handle rather than its
  // public `IReadOnlyList<T>` type). Null (the default) keeps deriving the DllImport 1:1 from
  // [parameters], the existing behavior for every plain (cast-only) parameter shape.
  val nativeParameters: List<CirParameter>? = null,
  // ADR-150: the author's KDoc, as plain text in tag slots; `renderDoc` owns the escaping.
  val doc: CirDoc? = null,
)

internal data class CirParameter(
  val name: String,
  val type: String,
  // Native (DllImport) type; differs from type when the public C# type needs a cast
  // at the call site (e.g. enum method params: public type "Mood", native type "int").
  val nativeType: String = type,
  // Whether [type]'s underlying (non-nullable) C# spelling is a reference type. Only
  // constructor parameters currently rely on this (ADR-034's duplicate-constructor check must
  // strip a reference type's trailing "?" before comparing signatures, since C# nullable
  // reference annotations are not part of a method signature — unlike nullable *value* types,
  // where e.g. `int` and `int?` really are distinct overloads). Defaults to true so call sites
  // that never populate it keep today's "compare the raw rendered string" behavior.
  val isReferenceType: Boolean = true,
  // ADR-114: the C# expression building this parameter's native wire handle, for a collection
  // parameter on a legacy Flow/StateFlow or suspend route (`NugetMarshal.CreateList(kinds)`). The
  // renderer emits it immediately before the native call and disposes it in a `finally`; the
  // call passes `<name>Handle` instead of `<name>`. Null for every other parameter shape.
  val collectionCreate: String? = null,
  // ADR-122: the C# expression this parameter is passed to the native call as, when it is not just
  // the parameter name (`observation._handle` for a handle parameter on a legacy Flow/suspend
  // route). Deliberately separate from [collectionCreate]: that one also triggers the
  // create-then-`finally`-dispose block, which a *borrowed* handle must never get, since the
  // wrapper the caller holds owns it. Null for every other parameter shape.
  val nativeArgumentExpression: String? = null,
  // ADR-164: the C# default (`null`, or `default` for an `Optional<T>`) of a defaulted Kotlin
  // parameter in the trailing all-defaulted run. Null for every required parameter.
  val defaultValue: String? = null,
  // Issue #299: the leading `bool` slot a nullable scalar on a legacy Flow/suspend route fans out
  // to (`limitHasValue`), placed before this parameter's own [nativeType] slot by
  // `nativeImportParameters()`. Null for every other parameter.
  val hasValueSlot: String? = null,
  // ADR-164 rule 2 on the legacy routes: the leading `bool` slot an `Optional<T?>` parameter adds
  // (`treatsIsSet`), placed before [hasValueSlot] by `nativeImportParameters()`. Null otherwise.
  val isSetSlot: String? = null,
  // The wire-handle local a [collectionCreate] is built into, minted apart from the member's user
  // parameters (`ForwardLegacyNames.handleLocals`). Null means the unrenamed `<name>Handle`.
  val collectionHandle: String? = null,
  // ADR-210: the `IntPtr` slots a suspend lambda parameter occupies in the `DllImport` instead of
  // one slot of its own (`ForwardLegacyNames.asyncSlots`). Null for every other parameter.
  val nativeSlots: List<String>? = null,
  // ADR-210: the local a suspend lambda's key is registered into, and the registering expression.
  // `collectionScopedCall` owns the pair: it registers inside its `try`, zeroes the local once the
  // native call has returned and unregisters it in the `finally`.
  val asyncKeyLocal: String? = null,
  val asyncKeyRegister: String? = null,
  // ADR-231: a plain lambda on a `suspend` member returning a flow. Its key is also kept in this
  // method-scope local, which the completion closure attaches to the returned flow's handle so the
  // `KotlinFlow` releases it; null for every other parameter.
  val flowHeldKey: String? = null,
  // ADR-211 (#557): the extern's spelling of this parameter when it differs from [name]: a user
  // `value` keeps its name in the public signature while its ABI slot stays `value_`. Read only
  // where an extern is derived from the public parameters ([nativeName]). Null means [name].
  val abiName: String? = null,
  // ADR-214: the `out bool` local a boxed `T`'s `NugetMarshal.Wrap<T>` [collectionCreate] reports
  // a minted box in. Its `finally` disposes the box only when it is set, and otherwise keeps the
  // borrowed wrapper alive past the call. Null for every other parameter.
  val boxOwnedLocal: String? = null,
  // ADR-228: the unboxed C# read a static flow receiver copies into its local before any lambda
  // captures it; the extern call then mints and releases the box around itself. Null otherwise.
  val boxedRead: String? = null,
  // A static flow receiver minted as a handle (a collection, bytes or interface underlying): the
  // mint over the struct copied into the flow's receiver local, run around each extern call so a
  // re-collected flow mints a fresh handle. Null otherwise.
  val flowMint: String? = null,
  // ADR-240: what the `finally` keeps alive past the call instead of the parameter itself, when
  // the parameter is no C# variable (a struct's own member reads its receiver off `this`).
  val keepAlive: String? = null,
  // ADR-245 decision 4: a bound C# interface's transfer handle on a legacy route. Inline in the
  // call ([nativeArgumentExpression]) until the `suspend` and `Flow` routes hoist it
  // ([hoistingBoundTransfers]) so a later argument's throw frees what Kotlin never received.
  val boundTransfer: CirBoundTransfer? = null,
) {
  /** The parameter as an extern derived from the public signature spells it. */
  val nativeName: String get() = abiName ?: name

  /** The parameter as declared in a public C# signature, with its default when it has one. */
  val declaration: String
    get() = if (defaultValue == null) "$type $name" else "$type $name = $defaultValue"
}

/**
 * ADR-245 decision 4: [give] mints a bound value's transfer handle over [wire]. [local] is null
 * while the handle is minted inline in the call; once hoisted it names the local the call passes,
 * which `collectionScopedCall` declares, assigns in its `try`, zeroes once the call returns, and
 * frees in its `finally` while still non-zero.
 */
internal data class CirBoundTransfer(
  val give: String,
  val wire: BoundWire,
  val local: String? = null,
)

internal data class CirConst(
  val name: String,
  val type: String,
  val value: String,
) : CirMember

internal enum class CirVisibility {
  PUBLIC, PRIVATE
}

/**
 * ADR-174: the modifiers a member header opens with. An explicit interface implementation takes
 * none (CS0106), so [modifiers] is dropped when [CirMethod.explicitInterface] is set.
 */
internal fun CirMethod.memberHead(modifiers: String): String =
  if (explicitInterface != null) "" else modifiers

/** ADR-174: `IFeed.FetchAsync` for an explicit implementation, the bare name otherwise. */
internal val CirMethod.explicitName: String
  get() = if (explicitInterface != null) "$explicitInterface.$identifier" else identifier

/** ADR-174: the [CirProperty] twin of [memberHead]. */
internal fun CirProperty.memberHead(modifiers: String): String =
  if (explicitInterface != null) "" else modifiers

/** ADR-174: the [CirProperty] twin of [explicitName]. */
internal val CirProperty.explicitName: String
  get() = if (explicitInterface != null) "$explicitInterface.$identifier" else identifier

/**
 * ADR-179: the stem of a legacy Flow/StateFlow property's private externs
 * (`Native_Get${stem}Collect` and siblings), from the Kotlin name in [CirProperty.nativeName].
 * Never from the public name: a `@CSharpName` renames the C# property, not the externs the
 * getter body calls.
 */
internal val CirProperty.nativeStem: String
  get() = nativeName.replaceFirstChar { it.uppercase() }
