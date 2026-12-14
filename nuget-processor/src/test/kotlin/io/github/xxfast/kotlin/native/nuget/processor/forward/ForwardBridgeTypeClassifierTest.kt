package io.github.xxfast.kotlin.native.nuget.processor.forward

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSName
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.KSTypeArgument
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ForwardBridgeTypeClassifierTest {
  private val classifier = ForwardBridgeTypeClassifier(
    // `sample.State` is here because the enum branch is gated on membership exactly as the class
    // branch is: only an enum the renderer actually declares may be spelled as a C# enum.
    ForwardBridgeTypeContext(
      exportedObjectHandles = setOf("sample.Patient", "sample.Record", "sample.State"),
      // `sample.Crate.Weight` is an ADR-134 admitted NESTED value class: the value-class gate
      // refuses a nested one only when the renderer declares no record struct for it, so one that
      // IS declared has to keep its `Crate.Weight` spelling.
      exportedValueClasses = setOf("sample.Record", "sample.Crate.Weight"),
    ),
  )

  private val interfaceClassifier = ForwardBridgeTypeClassifier(
    ForwardBridgeTypeContext(exportedObjectHandles = setOf("sample.Pet")),
  )

  /** ADR-088: a bound stub is deliberately NOT in [ForwardBridgeTypeContext.exportedObjectHandles]
   *  (it is excluded from the forward root buckets so it is never re-projected as `IIFeedable`),
   *  so the manifest branch has to win before the membership check. */
  private val boundClassifier = ForwardBridgeTypeClassifier(
    ForwardBridgeTypeContext(
      exportedObjectHandles = setOf("sample.Pet"),
      boundInterfaces = mapOf(
        "test.menagerie.IFeedable" to
            ForwardBoundInterface("test.menagerie.IFeedable", "Test.Menagerie.IFeedable", true),
        "test.menagerie.ICrowded" to
            ForwardBoundInterface("test.menagerie.ICrowded", "Test.Menagerie.ICrowded", false),
      ),
    ),
  )

  @Test
  fun `classifies a manifest-listed interface as BoundInterface with the ORIGINAL C# name`() {
    assertEquals(
      BridgeType.BoundInterface(
        "test.menagerie.IFeedable",
        csharpType = "global::Test.Menagerie.IFeedable",
        implementable = true,
        wire = BoundWire.GcHandle,
      ),
      boundClassifier.classify(type("test.menagerie.IFeedable", classKind = ClassKind.INTERFACE)),
    )
  }

  /**
   * ADR-239: the async End thunk name a manifest entry gets, through the classifier that holds
   * the manifest, installed as the processor installs it.
   */
  private fun asyncEndName(kotlinName: String, vararg manifest: Pair<String, String>): String {
    val bound: Map<String, ForwardBoundInterface> = manifest.associate { (kotlin, csharp) ->
      kotlin to ForwardBoundInterface(kotlin, csharp, implementable = true)
    }
    val classifier = ForwardBridgeTypeClassifier(
      ForwardBridgeTypeContext(exportedObjectHandles = emptySet(), boundInterfaces = bound),
    )
    val previous: ForwardBridgeTypeClassifier? = ForwardWriteClassifier.current
    ForwardWriteClassifier.current = classifier
    return try {
      val result: BridgeType = classifier.classify(type(kotlinName, classKind = ClassKind.INTERFACE))
      BridgeType.AsyncCallback(emptyList(), result).forwardAsyncEndName()
    } finally {
      ForwardWriteClassifier.current = previous
    }
  }

  @Test
  fun `a bound async End keeps its simple name without a namesake`() {
    val name: String = asyncEndName(
      "test.menagerie.IFeedable",
      "test.menagerie.IFeedable" to "Test.Menagerie.IFeedable",
      "test.menagerie.ITagged" to "Test.Menagerie.ITagged",
    )

    assertEquals("NugetAsyncBoundIFeedableEnd", name)
  }

  @Test
  fun `namesake bound async Ends spell their full C# names`() {
    val manifest: Array<Pair<String, String>> = arrayOf(
      "test.menagerie.IFeedable" to "Test.Menagerie.IFeedable",
      "test.kennel.IFeedable" to "Test.Kennel.IFeedable",
    )

    assertEquals(
      listOf("NugetAsyncBoundTest_0Menagerie_0IFeedableEnd", "NugetAsyncBoundTest_0Kennel_0IFeedableEnd"),
      listOf(
        asyncEndName("test.menagerie.IFeedable", *manifest),
        asyncEndName("test.kennel.IFeedable", *manifest),
      ),
    )
  }

  @Test
  fun `namesake full names that differ only around underscores stay distinct`() {
    val manifest: Array<Pair<String, String>> = arrayOf(
      "a.b.IFoo" to "A.B.IFoo",
      "a_b.IFoo" to "A_B.IFoo",
      "a._b.IFoo" to "A._B.IFoo",
      "a_.b.IFoo" to "A_.B.IFoo",
    )

    val names: List<String> = manifest.map { (kotlin, _) -> asyncEndName(kotlin, *manifest) }

    assertEquals(manifest.size, names.distinct().size, "$names")
  }

  @Test
  fun `a global-namespace bound async End drops the global qualifier`() {
    val name: String = asyncEndName("dotnet.IGlobal", "dotnet.IGlobal" to "IGlobal")

    assertEquals("NugetAsyncBoundIGlobalEnd", name)
  }

  @Test
  fun `carries the manifest implementable flag through classification`() {
    assertEquals(
      BridgeType.BoundInterface(
        "test.menagerie.ICrowded",
        csharpType = "global::Test.Menagerie.ICrowded",
        implementable = false,
        wire = BoundWire.GcHandle,
      ),
      boundClassifier.classify(type("test.menagerie.ICrowded", classKind = ClassKind.INTERFACE)),
    )
  }

  @Test
  fun `classifies an exported interface as BridgeType Interface with I-prefixed csharpType`() {
    assertEquals(
      BridgeType.Interface("sample.Pet", csharpType = "IPet", backingType = "Pet"),
      interfaceClassifier.classify(type("sample.Pet", classKind = ClassKind.INTERFACE)),
    )
  }

  @Test
  fun `classifies a nullable exported interface as Nullable of BridgeType Interface`() {
    assertEquals(
      BridgeType.Nullable(BridgeType.Interface("sample.Pet", csharpType = "IPet", backingType = "Pet")),
      interfaceClassifier.classify(type("sample.Pet", classKind = ClassKind.INTERFACE, nullable = true)),
    )
  }

  @Test
  fun `classifies an unexported interface as Unsupported not silently dropped as a specialized protocol`() {
    val unexported = assertIs<BridgeType.Unsupported>(
      interfaceClassifier.classify(type("sample.Stranger", classKind = ClassKind.INTERFACE)),
    )
    assertEquals("declaration is not in the exported object-handle set", unexported.reason)
  }

  /** ADR-064 amendment (2026-09-11): `kotlin.sequences.Sequence` is shaped exactly like a generic
   *  interface (an `INTERFACE` with one type parameter), so it used to answer the generic
   *  legacy route and vanish silently. The known-stdlib block claims it first, as a named
   *  [BridgeType.Unsupported]. */
  @Test
  fun `classifies a Sequence as a named Unsupported stdlib type not the generic legacy route`() {
    val sequence = classDeclaration(
      qualifiedName = "kotlin.sequences.Sequence",
      classKind = ClassKind.INTERFACE,
    )
    val withTypeParameter = Proxy.newProxyInstance(
      KSClassDeclaration::class.java.classLoader,
      arrayOf(KSClassDeclaration::class.java),
    ) { _, method, _ ->
      when (method.name) {
        "getTypeParameters" -> listOf(proxy<KSTypeParameter>("getSimpleName" to name("T")))
        else -> method.invoke(sequence)
      }
    } as KSClassDeclaration
    val unsupported = assertIs<BridgeType.Unsupported>(classifier.classify(type(withTypeParameter)))
    assertEquals("kotlin.sequences.Sequence", unsupported.rendered)
  }

  @Test
  fun `classifies alias-expanded primitives nullable strings and Char`() {
    val stringAlias = alias("sample.Nickname", type("kotlin.String"))

    assertEquals(BridgeType.Unit, classifier.classify(type("kotlin.Unit")))
    assertEquals(BridgeType.Primitive(PrimitiveKind.INT), classifier.classify(type("kotlin.Int")))
    assertEquals(BridgeType.Char, classifier.classify(type("kotlin.Char")))
    assertEquals(BridgeType.String, classifier.classify(type(stringAlias)))
    assertEquals(BridgeType.Nullable(BridgeType.String), classifier.classify(type(stringAlias, nullable = true)))
    assertEquals(BridgeType.Nullable(BridgeType.String), classifier.classify(type("kotlin.String", nullable = true)))
  }

  @Test
  fun `classifies enums and only exported classes as object handles`() {
    assertEquals(
      BridgeType.Enum("sample.State"),
      classifier.classify(type("sample.State", classKind = ClassKind.ENUM_CLASS)),
    )
    assertEquals(BridgeType.ObjectHandle("sample.Patient"), classifier.classify(type("sample.Patient")))

    val unexported = assertIs<BridgeType.Unsupported>(classifier.classify(type("sample.Secret")))
    assertEquals("declaration is not in the exported object-handle set", unexported.reason)
  }

  /**
   * The three ways an enum can fail the membership gate, and the two different flags they carry:
   * a nested enum is undeclarable in any module (no export scope can fix it), while a *top-level*
   * cross-module one is merely out of scope and keeps ADR-066's `include(...)` route. Before the
   * gate all three were spelled as C# enum references to types nothing declares.
   */
  @Test
  fun `an enum outside the exported set is unsupported rather than spelled`() {
    val nested = assertIs<BridgeType.Unsupported>(
      classifier.classify(
        type(
          classDeclaration(
            "sample.Owner.Mode",
            classKind = ClassKind.ENUM_CLASS,
            parentDeclaration = classDeclaration("sample.Owner"),
          ),
        ),
      ),
    )
    assertEquals(true, nested.isUndeclaredEnum)
    assertEquals(false, nested.isUnexportedDependency)
    assertEquals("sample.Owner.Mode", nested.rendered)

    val outOfScope = assertIs<BridgeType.Unsupported>(
      classifier.classify(type("sample.Hidden", classKind = ClassKind.ENUM_CLASS)),
    )
    assertEquals(true, outOfScope.isUndeclaredEnum)

    val dependency = assertIs<BridgeType.Unsupported>(
      classifier.classify(
        type(
          classDeclaration(
            "dep.outside.Airwave",
            classKind = ClassKind.ENUM_CLASS,
            containingFile = null,
          ),
        ),
      ),
    )
    assertEquals(true, dependency.isUnexportedDependency)
    assertEquals(false, dependency.isUndeclaredEnum)
  }

  @Test
  fun `classifies value classes by their recursively classified underlying type`() {
    val valueClass = classDeclaration(
      qualifiedName = "sample.Record",
      modifiers = setOf(Modifier.VALUE),
      primaryConstructor = constructor(type("kotlin.String")),
    )

    assertEquals(
      BridgeType.ValueClass("sample.Record", BridgeType.String),
      classifier.classify(type(valueClass)),
    )
  }

  /**
   * The value-class twin of the enum gate above. A `value class` nested under an owner ADR-134
   * still defers (an `enum class` or generic `interface` owner) is declared as no C# record struct
   * at all, and
   * `valueClass()` used to spell it anyway (`Box.Seal`), leaving `Interop.cs` with a dangling
   * reference and the member with no diagnostic. A nested value class the renderer DOES declare
   * keeps its binding, which is what the membership set is for.
   */
  @Test
  fun `a nested value class outside the exported set is unsupported rather than spelled`() {
    val undeclared = assertIs<BridgeType.Unsupported>(
      classifier.classify(
        type(
          classDeclaration(
            "sample.Box.Seal",
            modifiers = setOf(Modifier.VALUE),
            primaryConstructor = constructor(type("kotlin.Int")),
            parentDeclaration = classDeclaration("sample.Box"),
          ),
        ),
      ),
    )
    assertEquals(true, undeclared.isUndeclaredValueClass)
    assertEquals(false, undeclared.isUnexportedDependency)
    assertEquals("sample.Box.Seal", undeclared.rendered)

    val declared = classifier.classify(
      type(
        classDeclaration(
          "sample.Crate.Weight",
          modifiers = setOf(Modifier.VALUE),
          primaryConstructor = constructor(type("kotlin.Int")),
          parentDeclaration = classDeclaration("sample.Crate"),
        ),
      ),
    )
    assertEquals(
      BridgeType.ValueClass(
        "sample.Crate.Weight",
        BridgeType.Primitive(PrimitiveKind.INT),
        csharpType = "Crate.Weight",
      ),
      declared,
    )
  }

  @Test
  fun `classifies every collection kind recursively`() {
    assertEquals(
      BridgeType.Collection(
        CollectionKind.LIST,
        element = BridgeType.Nullable(BridgeType.Primitive(PrimitiveKind.INT)),
      ),
      classifier.classify(
        type(
          "kotlin.collections.List",
          arguments = listOf(argument(type("kotlin.Int", nullable = true)))
        )
      ),
    )
    assertEquals(
      BridgeType.Collection(
        CollectionKind.MUTABLE_LIST,
        element = BridgeType.String,
      ),
      classifier.classify(type("kotlin.collections.MutableList", arguments = listOf(argument(type("kotlin.String"))))),
    )
    assertEquals(
      BridgeType.Collection(
        CollectionKind.MAP,
        key = BridgeType.String,
        value = BridgeType.ObjectHandle("sample.Patient"),
      ),
      classifier.classify(
        type(
          "kotlin.collections.Map",
          arguments = listOf(argument(type("kotlin.String")), argument(type("sample.Patient"))),
        )
      ),
    )
    assertEquals(
      BridgeType.Collection(
        CollectionKind.MUTABLE_MAP,
        key = BridgeType.Primitive(PrimitiveKind.INT),
        value = BridgeType.String,
      ),
      classifier.classify(
        type(
          "kotlin.collections.MutableMap",
          arguments = listOf(argument(type("kotlin.Int")), argument(type("kotlin.String"))),
        )
      ),
    )
    assertEquals(
      BridgeType.Collection(CollectionKind.SET, element = BridgeType.Char),
      classifier.classify(type("kotlin.collections.Set", arguments = listOf(argument(type("kotlin.Char"))))),
    )
    assertEquals(
      BridgeType.Collection(CollectionKind.MUTABLE_SET, element = BridgeType.String),
      classifier.classify(type("kotlin.collections.MutableSet", arguments = listOf(argument(type("kotlin.String"))))),
    )
  }

  @Test
  fun `classifies raw collections type parameters and named legacy protocols explicitly`() {
    assertEquals(BridgeType.RawCollection(CollectionKind.LIST), classifier.classify(type("kotlin.collections.List")))

    // ADR-147: a parameter with no owning declaration (and, in the corpus, an interface's or a
    // function's own) keeps the named legacy refusal; only a CLASS parameter is the new kind.
    val typeParameter = proxy<KSTypeParameter>(
      "getSimpleName" to name("T"),
      "getParentDeclaration" to null,
    )
    val generic = assertIs<BridgeType.Unsupported>(classifier.classify(type(typeParameter)))
    assertEquals("type parameters require the named generic legacy route", generic.reason)

    // ADR-147: the same parameter declared on a generic CLASS is a TypeParameter. Unconstrained,
    // its upper bound is `Any?`, so a bare `T` is nullable on the wire (ADR-147 amendment) but
    // keeps its bare C# spelling; a `T?` use site is the same wrap without the bare spelling.
    val classParameter = proxy<KSTypeParameter>(
      "getSimpleName" to name("T"),
      "getParentDeclaration" to classDeclaration("sample.Crate"),
      "getBounds" to emptySequence<Nothing>(),
    )
    assertEquals(
      BridgeType.Nullable(BridgeType.TypeParameter("T", nullableFromBound = true)),
      classifier.classify(type(classParameter)),
    )
    assertEquals(
      BridgeType.Nullable(BridgeType.TypeParameter("T")),
      classifier.classify(type(classParameter, nullable = true)),
    )
    assertEquals(
      "T",
      BridgeType.Nullable(BridgeType.TypeParameter("T", nullableFromBound = true))
        .forwardPublicCsharpType(),
    )
    assertEquals(
      "T?",
      BridgeType.Nullable(BridgeType.TypeParameter("T")).forwardPublicCsharpType(),
    )

    // `T : Any` is non-null: the bare use stays a plain TypeParameter.
    val anyBound: KSType = type("kotlin.Any")
    val nonNullParameter = proxy<KSTypeParameter>(
      "getSimpleName" to name("T"),
      "getParentDeclaration" to classDeclaration("sample.Tin"),
      "getBounds" to sequenceOf(typeReference(anyBound)),
    )
    assertEquals(
      BridgeType.TypeParameter("T"),
      classifier.classify(type(nonNullParameter)),
    )

    assertEquals(
      BridgeType.SpecializedProtocol("flow kotlinx.coroutines.flow.Flow"),
      classifier.classify(type("kotlinx.coroutines.flow.Flow", arguments = listOf(argument(type("kotlin.String"))))),
    )
    assertEquals(
      BridgeType.SpecializedProtocol("lambda kotlin.Function1"),
      classifier.classify(type("kotlin.Function1")),
    )
    assertEquals(
      BridgeType.SpecializedProtocol("suspend lambda kotlin.coroutines.SuspendFunction1"),
      classifier.classify(type("kotlin.coroutines.SuspendFunction1")),
    )
  }

  private fun type(
    qualifiedName: String,
    nullable: Boolean = false,
    classKind: ClassKind = ClassKind.CLASS,
    arguments: List<KSTypeArgument> = emptyList(),
  ): KSType = type(classDeclaration(qualifiedName, classKind = classKind), nullable, arguments)

  private fun type(
    declaration: KSDeclaration,
    nullable: Boolean = false,
    arguments: List<KSTypeArgument> = emptyList(),
  ): KSType = proxy(
    "getDeclaration" to declaration,
    "isMarkedNullable" to nullable,
    "getArguments" to arguments,
    // ADR-018 amendment: `expandAliases()` applies an alias use site's `?` to the expanded type.
    "makeNullable" to lazy { type(declaration, nullable = true, arguments) },
  )

  private fun argument(type: KSType?): KSTypeArgument = proxy("getType" to type?.let(::typeReference))

  private fun typeReference(type: KSType): KSTypeReference = proxy("resolve" to type)

  private fun alias(qualifiedName: String, expanded: KSType): KSTypeAlias = proxy(
    "getQualifiedName" to name(qualifiedName),
    "getSimpleName" to name(qualifiedName.substringAfterLast('.')),
    "getType" to typeReference(expanded),
  )

  private fun classDeclaration(
    qualifiedName: String,
    classKind: ClassKind = ClassKind.CLASS,
    modifiers: Set<Modifier> = emptySet(),
    primaryConstructor: KSFunctionDeclaration? = null,
    // Both default to the module-local, top-level shape every other fixture here wants; the
    // undeclared-enum gate is the one test that varies them.
    parentDeclaration: KSDeclaration? = null,
    containingFile: com.google.devtools.ksp.symbol.KSFile? =
      proxy<com.google.devtools.ksp.symbol.KSFile>(),
  ): KSClassDeclaration = proxy(
    "getQualifiedName" to name(qualifiedName),
    "getSimpleName" to name(qualifiedName.substringAfterLast('.')),
    "getClassKind" to classKind,
    "getModifiers" to modifiers,
    "getPrimaryConstructor" to primaryConstructor,
    "getTypeParameters" to emptyList<Any>(),
    // ADR-066: every fixture here represents a module-local declaration (`containingFile != null`
    // is the verified cross-module/klib signal the classifier now branches on), so a non-null
    // stand-in keeps these tests on the pre-existing "declaration is not in the exported
    // object-handle set" message rather than the new dependency-module one.
    "getContainingFile" to containingFile,
    // ADR-074: every fixture here is an ordinary (non-`expect`) declaration; the classifier now
    // reads this before anything else in `classifyNonNullable`.
    "isExpect" to false,
    // ADR-115: the classifier reads the declaration's own annotations to recognise a
    // `@RequiresOptIn` marker. Every fixture here is unmarked.
    "getAnnotations" to emptySequence<com.google.devtools.ksp.symbol.KSAnnotation>(),
    // The C# spelling walks enclosing declarations (`nestedCsName`, so a sealed subclass reads
    // `Shape.Circle`); every fixture here is top-level, so the walk stops immediately.
    "getParentDeclaration" to parentDeclaration,
    // A class type parameter's C# spelling checks the class's member names for a CS0102 clash;
    // every fixture here declares no members.
    "getAllProperties" to emptySequence<Any>(),
    "getAllFunctions" to emptySequence<Any>(),
    "getDeclarations" to emptySequence<Any>(),
    // ADR-107's `isStdlibThrowable` walks the supertypes of any declaration with no containing
    // file; no fixture here stands in for a stdlib throwable, so the walk finds nothing.
    "getSuperTypes" to emptySequence<KSTypeReference>(),
  )

  private fun constructor(underlying: KSType): KSFunctionDeclaration = proxy(
    "getParameters" to listOf(valueParameter(underlying)),
  )

  private fun valueParameter(type: KSType): KSValueParameter = proxy(
    "getType" to typeReference(type),
    // ADR-066: `BridgeType.ValueClass.underlyingPropertyName` needs the parameter's name to
    // unbox a value-class *result* at an ordinary position; every real fixture in this repo
    // names it `value`, matching `BridgeType.ValueClass`'s own default.
    "getName" to name("value"),
  )

  private fun name(value: String): KSName = proxy("asString" to value)

  private inline fun <reified T> proxy(vararg values: Pair<String, Any?>): T {
    val methods: Map<String, Any?> = values.toMap()
    return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
      when (method.name) {
        "toString" -> T::class.simpleName ?: "proxy"
        "hashCode" -> System.identityHashCode(methods)
        "equals" -> false
        // A stub whose value is deliberately `null` (an absent parent declaration, an absent
        // primary constructor) is a stub, not a gap: key presence decides, not the value.
        in methods -> methods[method.name].let { if (it is Lazy<*>) it.value else it }
        else -> error("Unexpected ${T::class.simpleName}.${method.name} call")
      }
    } as T
  }
}
