package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.forward.fills

internal fun StringBuilder.renderInterface(iface: CirInterface) {
  val typeParamStr: String = if (iface.typeParameters.isNotEmpty()) {
    val params: String = iface.typeParameters.joinToString(", ") { param ->
      val prefix: String = when (param.variance) {
        CirVariance.COVARIANT -> "out "
        CirVariance.CONTRAVARIANT -> "in "
        CirVariance.INVARIANT -> ""
      }
      "$prefix${param.name}"
    }
    "<$params>"
  } else ""

  renderDoc(iface.doc, generated = iface.remarks)
  // ADR-174 ruling 5: `IAsyncDisposable` when the interface projects a scope-using member.
  // ADR-224: a bridged generic interface is its own erased mint, `INugetBridgeable<IKeepsake<T>>`.
  val selfType: String? = iface.bridgeMint?.let {
    iface.name + iface.typeParameters.joinToString(", ", "<", ">") { param -> param.name }
  }
  val bases: String = (iface.superInterfaces + "IDisposable" +
      listOfNotNull("IAsyncDisposable".takeIf { iface.isAsyncDisposable }) +
      listOfNotNull(selfType?.let { self -> "INugetBridgeable<$self>" })).joinToString(", ")
  // ADR-224: a bridged generic interface restates its bridge state's constraints, so the mint
  // compiles (`IPodium<T> ... where T : IComparable<T>`).
  val wheres: String = iface.typeParameters
    .filter { param -> param.bounds.isNotEmpty() }
    .joinToString("") { param -> " where ${param.name} : ${param.bounds.joinToString(", ")}" }
  appendLine("    public interface ${iface.name}$typeParamStr : $bases$wheres")
  appendLine("    {")
  if (selfType != null) {
    appendLine(
      "        IntPtr INugetBridgeable<$selfType>.MintBridge() => " +
          "${iface.bridgeMint}.Create(this).KotlinHandle;",
    )
    appendLine()
  }

  for (prop in iface.properties) {
    renderDoc(prop.doc, "        ", generated = prop.remarks)
    val modifier: String = if (prop.isNew) "new " else ""
    if (prop.hasSetter) {
      appendLine("        $modifier${prop.type} ${prop.identifier} { get; set; }")
    } else {
      appendLine("        $modifier${prop.type} ${prop.identifier} { get; }")
    }
  }

  if (iface.properties.isNotEmpty() && iface.methods.isNotEmpty()) {
    appendLine()
  }

  for (method in iface.methods.flatMap { listOfNotNull(it, it.tryOverload) }) {
    renderDoc(method.doc, "        ")
    // ADR-174: a `suspend` member ends in the class route's own `CancellationToken ... = default`,
    // minted the same way (`CirAsyncLocals`) so an implementing class's `Async` method matches.
    val cancellationToken: String = CirAsyncLocals.of(method.parameters).cancellationToken
    val token: String? =
      if (method.isAsync) "CancellationToken $cancellationToken = default" else null
    val paramStr: String =
      (method.parameters.map { it.declaration } + listOfNotNull(token)).joinToString(", ")
    val modifier: String = if (method.isNew) "new " else ""
    val body: String? = method.body
    if (body == null) {
      appendLine("        $modifier${method.returnType} ${method.identifier}($paramStr);")
    } else {
      appendLine("        $modifier${method.returnType} ${method.identifier}($paramStr)")
      appendLine("        {$body")
      appendLine("        }")
    }
  }

  iface.discriminator?.let { discriminator ->
    renderInterfaceDiscriminator(iface.name, discriminator)
  }

  // ADR-134: a type Kotlin declares inside the interface is declared inside the generated
  // `public interface I<Name>` block (C# spec 19.4.1 admits a type_declaration there).
  renderNestedDeclarations(iface.nestedDeclarations)

  appendLine("    }")
  appendLine()
}

/**
 * ADR-204: the members a sealed interface over its declared arms carries. `_handle` is `internal`,
 * so an implementer outside the hierarchy is CS0535 unless it writes the member on purpose; each
 * arm implements it explicitly over its own handle. `FromHandle` is the ADR-009 discriminator's own
 * pair, switching to each arm's existing `(NugetKotlinHandle, out _)` constructor, so the one
 * handle Kotlin minted is owned by exactly one arm wrapper.
 */
private fun StringBuilder.renderInterfaceDiscriminator(
  name: String,
  discriminator: CirInterfaceDiscriminator,
) {
  appendLine()
  appendLine("        internal NugetKotlinHandle _handle { get; }")
  appendLine()
  appendLine(
    "        [DllImport(\"${discriminator.libraryName}\", CallingConvention = " +
        "CallingConvention.Cdecl, EntryPoint = \"${discriminator.nativePrefix}_get_type\")]",
  )
  appendLine("        private static extern int Native_GetType(NugetKotlinHandle handle);")
  appendLine()
  appendLine("        internal static $name FromHandle(IntPtr handle)")
  appendLine("        {")
  appendLine("            var owned = new NugetKotlinHandle(handle);")
  appendLine("            try { return FromHandle(owned); }")
  appendLine("            catch { owned.Dispose(); throw; }")
  appendLine("        }")
  appendLine()
  appendLine("        internal static $name FromHandle(NugetKotlinHandle handle)")
  appendLine("        {")
  appendLine("            return Native_GetType(handle) switch")
  appendLine("            {")
  discriminator.arms.forEach { (number, arm) ->
    // The arm's own name, as it renders: `global::` and a nested owner included.
    region("                ", "decl:${arm.removePrefix("global::")}") {
      appendLine("                $number => new $arm(handle, out _),")
    }
  }
  appendLine(
    "                _ => throw new InvalidOperationException(\"Unknown sealed interface type\")",
  )
  appendLine("            };")
  appendLine("        }")
}

internal fun StringBuilder.renderStaticClass(cls: CirStaticClass) {
  renderDoc(generated = cls.remarks)
  appendLine("    public static partial class ${cls.name}")
  appendLine("    {")

  for (member in cls.members) {
    renderMember(member)
  }

  appendLine("    }")
}

/**
 * ADR-147: a `[DllImport]` may not be declared inside a generic type (CS7042), so a generic
 * carrier's externs are hoisted into a sibling non-generic `{Name}Native` static class and each
 * in-class declaration becomes a plain forwarding method with the identical signature. The class
 * body is rendered by the ordinary path first and rewritten afterwards, so a generic class and an
 * ordinary one cannot drift: there is exactly one renderer, and the hoist is a mechanical move.
 */
internal fun StringBuilder.renderClass(
  cls: CirClass,
  enclosing: List<CirEnclosingExterns> = emptyList(),
) {
  // ADR-174: an interface's backing wrapper hoists into a named carrier too (`FeedNative`), the
  // same mechanical move, so a generic implementer's explicit interface implementations can reach
  // the interface's imports. One copy of each extern, so the ABI contract still sees it once.
  val carrier: String = cls.nativeCarrier ?: "${cls.name}Native"
  if (cls.typeParameters.isEmpty() && cls.nativeCarrier == null) {
    renderClassDeclaration(cls, enclosing)
    return
  }
  val body: String = StringBuilder().apply { renderClassDeclaration(cls, enclosing) }.toString()
  val hoisted: HoistedDllImports = hoistDllImports(body, carrier)
  if (hoisted.imports.isNotEmpty()) {
    appendLine("    internal static class $carrier")
    appendLine("    {")
    hoisted.imports.forEach { import -> append(import) }
    appendLine("    }")
    appendLine()
  }
  append(hoisted.body)
}

/**
 * The externs lifted out of a generic class's body, and the body with forwarders in their place.
 */
internal class HoistedDllImports(val body: String, val imports: List<String>)

private val DLL_IMPORT_ATTRIBUTE = Regex("""^\s*\[DllImport\(""")
private val EXTERN_DECLARATION =
  Regex("""^(\s*)(?:private|internal|public) (?:new )?static extern (\S+) (\w+)\((.*)\);$""")

internal fun hoistDllImports(body: String, nativeClass: String): HoistedDllImports {
  val lines: List<String> = body.lines()
  val kept: MutableList<String> = mutableListOf()
  val imports: MutableList<String> = mutableListOf()
  var index = 0
  while (index < lines.size) {
    val line: String = lines[index]
    if (!DLL_IMPORT_ATTRIBUTE.containsMatchIn(line)) {
      kept.add(line)
      index++
      continue
    }
    // The block is the attribute(s) plus exactly one extern declaration; everything between is a
    // `[return: MarshalAs(...)]` this renderer emitted itself.
    val block: MutableList<String> = mutableListOf(line)
    var cursor: Int = index + 1
    while (cursor < lines.size && EXTERN_DECLARATION.find(lines[cursor]) == null) {
      block.add(lines[cursor])
      cursor++
    }
    check(cursor < lines.size) { "Unterminated DllImport block while hoisting out of $nativeClass" }
    val declaration = requireNotNull(EXTERN_DECLARATION.find(lines[cursor])) {
      "DllImport block in $nativeClass has no extern declaration"
    }
    val (indent, returnType, name, parameters) = declaration.destructured
    block.add("$indent    internal static extern $returnType $name($parameters);")
    imports.add(block.joinToString("\n", postfix = "\n") { entry -> "    $entry" } + "\n")
    kept.add(
      "${indent}private static $returnType $name($parameters) => " +
          "$nativeClass.$name(${forwardedArguments(parameters)});",
    )
    index = cursor + 1
  }
  return HoistedDllImports(kept.joinToString("\n"), imports)
}

/** `out IntPtr error, [MarshalAs(UnmanagedType.U2)] char c` -> `out error, c`. */
private val LEADING_ATTRIBUTES = Regex("""^(\[[^\]]*]\s*)+""")

private fun forwardedArguments(parameters: String): String {
  if (parameters.isBlank()) return ""
  return parameters.split(',').joinToString(", ") { parameter ->
    val trimmed: String = parameter.trim()
    val name: String = trimmed.substringAfterLast(' ')
    // A marshalling attribute comes first (`[MarshalAs(UnmanagedType.I1)] out bool failed`, an
    // ADR-108 `Result` export's failure flag), and the modifier after it still has to be passed.
    val unattributed: String = trimmed.replace(LEADING_ATTRIBUTES, "")
    val modifier: String = when {
      unattributed.startsWith("out ") -> "out "
      unattributed.startsWith("ref ") -> "ref "
      else -> ""
    }
    "$modifier$name"
  }
}

private fun StringBuilder.renderClassDeclaration(
  cls: CirClass,
  enclosing: List<CirEnclosingExterns> = emptyList(),
) {
  // ADR-116 amendment (2026-11-09, issue #613): every extern this body declares, and the enclosing
  // bases' it hides.
  val externs = CirExternScope(enclosing.hiddenBy(cls.hidesExternsOf))
  // ADR-242: a scalar data class renders as a C# value, in its own renderer.
  cls.dataValue?.let { value -> return renderDataValueClass(cls, value, externs, enclosing) }
  val abstract: String = if (cls.isAbstract) "abstract " else ""
  val sealedModifier: String = if (cls.isSealed) "sealed " else ""

  // ADR-094: a class declares `_handle` (and therefore implements INugetHandle) exactly when it has
  // no superclass; a derived class inherits both the field and the explicit implementation.
  // The disposables ride *beside* the exported interfaces rather than instead of them (ADR-094
  // amendment 2026-09-10): `renderDispose` emits `Dispose()` unconditionally and `DisposeAsync()`
  // whenever the class owns a scope, so the base list has to advertise what the body implements or
  // the class cannot be held as an `IAsyncDisposable`. Same spelling `CirSealedRenderer` gives a
  // suspending arm (ADR-118).
  // ADR-101 amendment (2026-09-11): a derived class lists its own interfaces beside the base. The
  // disposables stay off that list: the base declares `_handle`, implements `INugetHandle` and
  // carries `IDisposable`, and a derived class inherits all three.
  // ADR-159: `IAsyncDisposable` rides on scope OWNERSHIP, not on base-lessness. A derived class
  // that projects the chain's first async member declares the scope and the drain, so it has to
  // advertise them; a class below the owner inherits the interface with the body and must not
  // re-list it.
  val asyncDisposable: List<String> = listOfNotNull("IAsyncDisposable".takeIf { cls.ownsScope })
  val implements: String = if (cls.superClass != null) {
    " : " + (listOf(cls.superClass) + cls.interfaces + asyncDisposable).joinToString(", ")
  } else {
    val disposables: List<String> = listOf("IDisposable") + asyncDisposable
    // ADR-241: a root exported exception class derives from its shared-contract exception base.
    " : " + (listOfNotNull(cls.exceptionBase) + cls.interfaces + disposables + "INugetHandle")
      .distinct().joinToString(", ")
  }

  // ADR-147: the generic carrier. `Crate<T>` plus one `where T : Bound` per bounded parameter,
  // after the base list, which is where C# wants it.
  val typeParameters: String =
    if (cls.typeParameters.isEmpty()) ""
    else cls.typeParameters.joinToString(", ", prefix = "<", postfix = ">") { it.name }
  val constraints: String = cls.typeParameters
    .filter { it.bounds.isNotEmpty() }
    .joinToString(" ") { param -> "where ${param.name} : ${param.bounds.joinToString(", ")}" }
  val whereClause: String = if (constraints.isEmpty()) "" else " $constraints"

  // ADR-150 amendment: one `<remarks>` for both halves -- the author's KDoc paragraphs, then
  // ADR-064's generated prose as the last `<para>`.
  renderDoc(cls.doc, generated = cls.remarks)
  appendLine(
    "    public $sealedModifier${abstract}class ${cls.name}$typeParameters$implements$whereClause",
  )
  appendLine("    {")

  if (cls.superClass == null) {
    appendLine("        internal NugetKotlinHandle _handle = NugetKotlinHandle.Null;")
    if (cls.ownsScope) renderScopeHandleField()
    appendLine()
    appendLine("        IntPtr INugetHandle.Handle => _handle.DangerousGetHandle();")
    appendLine()

    if (cls.ownsScope) {
      renderGetOrCreateScope()
      appendLine()
    }
  } else if (cls.ownsScope) {
    // ADR-159: a derived owner. `_handle` and `INugetHandle` stay on the base (ADR-094), the scope
    // does not: it belongs to the level that projects the first async member.
    renderScopeHandleField()
    appendLine()
    renderGetOrCreateScope()
    appendLine()
  }

  if (cls.constructor != null && !cls.isAbstract) {
    renderClassConstructor(cls, cls.constructor, externs)
  }

  if (!cls.isAbstract) {
    for (secondary in cls.secondaryConstructors) {
      renderClassConstructor(cls, secondary, externs)
    }
  }

  // Every class carries the internal handle constructors the factories and handle reads call.
  appendLine(
    "        internal ${cls.name}(IntPtr handle, out NugetHandleTag tag) : " +
        "this(new NugetKotlinHandle(handle), out tag)",
  )
  appendLine("        {")
  appendLine("        }")
  appendLine()
  if (cls.superClass != null) {
    appendLine(
      "        internal ${cls.name}(NugetKotlinHandle handle, out NugetHandleTag tag) : " +
          "base(handle, out tag)"
    )
    appendLine("        {")
    appendLine("        }")
    if (cls.isException) {
      appendLine()
      renderExceptionSnapshotConstructor(cls.name, "        ", trailingBlank = false)
    }
  } else if (cls.exceptionBase != null) {
    renderExceptionRootConstructors(cls.name, cls.kotlinName ?: cls.name, "        ")
  } else {
    appendLine("        internal ${cls.name}(NugetKotlinHandle handle, out NugetHandleTag tag)")
    appendLine("        {")
    appendLine("            tag = default;")
    appendLine("            _handle = handle;")
    appendLine("        }")
  }
  appendLine()

  // ADR-216 amendment: the ADR-199 `NugetFactory<T>` slot, extended to every exported generic
  // class, so an erased read of an instantiation the consumer has touched finds its factory. An
  // abstract one (second amendment) constructs its backing, held by the non-generic `${cls.name}`.
  if (cls.typeParameters.isNotEmpty() && (!cls.isAbstract || cls.backingName != null)) {
    val constructed: String = if (cls.isAbstract) {
      "${cls.name}.${cls.backingName}$typeParameters"
    } else {
      "${cls.name}$typeParameters"
    }
    appendLine("        static ${cls.name}()")
    appendLine("        {")
    appendLine(
      "            NugetFactory<${cls.name}$typeParameters>.Create = " +
          "static handle => new $constructed(handle, out _);",
    )
    append(cls.interfaceSlots.fills())
    appendLine("        }")
    appendLine()
  }

  // ADR-204: this class is an arm of a sealed interface over declared arms.
  cls.handleInterfaces.forEach { iface ->
    appendLine("        NugetKotlinHandle $iface._handle => _handle;")
    appendLine()
  }

  // ADR-215: a generic class's Flow member names its owner applied (`nameof(Brook<T>)`), since
  // `nameof(Brook)` does not bind inside `Brook<T>` (CS0305). ADR-219: so does a suspend member,
  // and (issue #610) every member that opens with the disposed-receiver guard.
  val owner: String = if (cls.typeParameters.isEmpty()) cls.name
  else cls.name + cls.typeParameters.joinToString(", ", "<", ">") { it.name }

  for (prop in cls.properties) {
    if (!prop.hasNativeImport) {
      // ADR-075 amendment (2026-09-11): a declaration-only abstract property (inherited from an
      // exported interface, never implemented here) has no export to import. Rendered, not
      // imported: the mirror of the abstract-method arm below.
      renderProperty(prop, owner)
    } else if (prop.isFlow) {
      renderFlowPropertyNativeImports(cls.libraryName, cls.nativePrefix, prop, externs)
      renderProperty(prop, owner)
    } else if (prop.usesLegacyNativeImport()) {
      renderLegacyPropertyNativeImports(cls, prop, externs)
      renderProperty(prop, owner)
    } else {
      cls.propertyNativeImports(prop)
        .forEach { nativeImport -> renderDllImport(nativeImport, externs) }
      renderProperty(prop, owner)
    }
  }

  for (method in cls.methods) {
    // ADR-179 amendment (2026-10-03): an async or Flow method rides `companionMembers` beside the
    // `[DllImport]` its legacy route built from the Kotlin `@CName` (`suspendMembers`,
    // `flowMembers`). The arm that used to import one from here spelled its extern from the public
    // name and its entry point from the extern, a shape no export has, so it fails by name instead.
    check(!method.isAsync && !method.isFlow) {
      "${cls.name}.${method.name}: an async or Flow method is carried by companionMembers with " +
          "its own [DllImport], never by CirClass.methods"
    }
    if (!method.isAbstract) renderDllImport(cls.methodNativeImport(method), externs)
    renderMethod(method, owner)
  }

  cls.callbackMethods.forEach { cbMethod ->
    renderCallbackMethod(cbMethod, externs, owner)
  }

  cls.storedCallbackMethods.forEach { scMethod ->
    renderStoredCallbackMethod(scMethod, externs)
  }

  cls.interfaceBridgeMethods.forEach { ibMethod ->
    renderInterfaceBridgeMethod(ibMethod, externs)
  }

  for (member in cls.companionMembers) {
    renderMember(
      member,
      if (member is CirMethod && (member.isFlow || member.isAsync)) owner else cls.name,
      externs,
    )
  }

  if (cls.isDataClass) {
    renderDataClassMethods(cls, externs, owner, withToString = !cls.isException)
  }

  renderDispose(
    nativeImport = cls.disposeNativeImport(),
    isAbstract = cls.isAbstract,
    isOpen = cls.isOpen,
    hasSuperClass = cls.superClass != null,
    hasSuspendMethods = cls.hasSuspendMethods,
    ownsScope = cls.ownsScope,
    overridesDisposeAsync = cls.overridesDisposeAsync,
    externs = externs,
  )

  // An abstract class's backing wrapper, the type every handle that materialises as it constructs.
  // A generic class's wrapper is generic too, and its ADR-196 holder renders it (CS7042).
  val backing: CirBacking? = cls.backing()
  if (backing != null && !backing.isHeld) {
    appendLine()
    append(backingClassBlock(backing).trimEnd()).appendLine()
  }

  // ADR-133: nested declarations render last, inside this block, re-indented one level.
  renderNestedDeclarations(
    cls.nestedDeclarations,
    enclosing + CirEnclosingExterns(cls.kotlinName, externs.externs),
  )

  appendLine("    }")
}

/**
 * ADR-065/ADR-067/ADR-071's flow-property externs: `_collect`, plus StateFlow's `_value`, the
 * nullable member's `_has_value` probe and a declared `MutableStateFlow`'s `_set_value` write.
 *
 * ADR-124 lifted them out of [renderClass], addressed by the two strings a [CirClass] would have
 * supplied, so a sealed subclass mints the identical block for a flow property on an arm. Exactly
 * the lift ADR-111 made for `propertyNativeImports` and ADR-116 for `methodNativeImport`; baked at
 * the ordinary-class depth, so the sealed caller re-indents the whole block.
 */
internal fun StringBuilder.renderFlowPropertyNativeImports(
  libraryName: String,
  nativePrefix: String,
  prop: CirProperty,
  externs: CirExternScope? = null,
) {
  require(prop.isFlow) { "Only a Flow/StateFlow property has collect and value native imports" }
  val collectEntryPoint = "${nativePrefix}_get_${prop.nativeName}_collect"
  appendLine("        [DllImport(\"$libraryName\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$collectEntryPoint\")]")
  appendExtern(
    externs, "IntPtr", "Native_Get${prop.nativeStem}Collect",
    listOf(
      "NugetKotlinHandle handle", "NugetKotlinHandle scopeHandle", "IntPtr onNext",
      "IntPtr onComplete", "IntPtr onError", "IntPtr userData",
    ),
  )
  appendLine()
  // ADR-233: a flow's own Kotlin handle, minted when C# hands the wrapper back to Kotlin.
  appendLine("        [DllImport(\"$libraryName\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${nativePrefix}_get_${prop.nativeName}_flow\")]")
  appendExtern(
    externs, "IntPtr", "Native_Get${prop.nativeStem}Flow",
    listOf("NugetKotlinHandle handle", "out IntPtr error"),
  )
  appendLine()
  // ADR-233: a flow `var`'s setter, handed the Kotlin flow its `KotlinFlow<T>` wraps or mints.
  if (prop.setter != null) {
    appendLine("        [DllImport(\"$libraryName\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${nativePrefix}_set_${prop.nativeName}\")]")
    appendExtern(
      externs, "void", "Native_Set_${prop.nativeName}",
      listOf("NugetKotlinHandle handle", "IntPtr value", "out IntPtr error"),
    )
    appendLine()
  }
  // ADR-233 amendment: and a cold one's C#-made flow, through ADR-210's eight enumeration slots.
  if (prop.flowSetterSource) {
    appendLine("        [DllImport(\"$libraryName\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${nativePrefix}_set_${prop.nativeName}_source\")]")
    appendExtern(
      externs, "void", "Native_Set_${prop.nativeName}Source",
      listOf(
        "NugetKotlinHandle handle", "IntPtr enumerate", "IntPtr current", "IntPtr key",
        "IntPtr releaseTask", "IntPtr moveNextBegin", "IntPtr moveNextEnd",
        "IntPtr disposeEnumeration", "IntPtr releaseContext", "out IntPtr error",
      ),
    )
    appendLine()
  }
  if (prop.isStateFlow) {
    // ADR-065: synchronous `_value` sibling export -- handle and error slot, no scope/callbacks.
    val valueEntryPoint = "${nativePrefix}_get_${prop.nativeName}_value"
    appendLine("        [DllImport(\"$libraryName\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$valueEntryPoint\")]")
    appendExtern(
      externs, "IntPtr", "Native_Get${prop.nativeStem}Value",
      listOf("NugetKotlinHandle handle", "out IntPtr error"),
    )
    appendLine()
  }
  if (prop.isNullableMember) {
    // ADR-067: nullable member -- sibling `_has_value` presence-probe export. Since 2026-10-09
    // (ADR-026 amendment) a plain `Flow<T>?` member takes it too.
    val hasValueEntryPoint = "${nativePrefix}_get_${prop.nativeName}_has_value"
    appendLine("        [DllImport(\"$libraryName\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$hasValueEntryPoint\")]")
    appendLine("        [return: MarshalAs(UnmanagedType.I1)]")
    appendExtern(
      externs, "bool", "Native_Get${prop.nativeStem}HasValue",
      listOf("NugetKotlinHandle handle", "out IntPtr error"),
    )
    appendLine()
  }
  if (prop.isStateFlow) {
    if (prop.isMutableStateFlow) {
      // ADR-071: sibling `_set_value` export -- handle + the element's own wire type + a
      // trailing `out IntPtr error` (the Kotlin setter can throw, MutableStateFlow.value
      // conflates by Any.equals on the previous value).
      val setValueEntryPoint = "${nativePrefix}_set_${prop.nativeName}_value"
      appendLine("        [DllImport(\"$libraryName\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$setValueEntryPoint\")]")
      // ADR-098: a MutableStateFlow<Char> setter slot is a `char` slot like any other, and a
      // nullable scalar's has-value flag a `bool` one (ADR-071 nullable element write).
      val setValueParams: List<String> = requireNotNull(prop.stateFlowWrite).parameters
        .map { narrowParameterMarshal(it.nativeType, it.name) }
      appendExtern(
        externs, "void", "Native_Set${prop.nativeStem}Value",
        listOf("NugetKotlinHandle handle") + setValueParams + "out IntPtr error",
      )
      appendLine()
      renderStateFlowCompareAndSetPropertyImport(libraryName, nativePrefix, prop, externs)
    }
  }
  renderSharedFlowPropertyNativeImports(libraryName, nativePrefix, prop, externs)
}

private fun StringBuilder.renderLegacyPropertyNativeImports(
  cls: CirClass,
  prop: CirProperty,
  externs: CirExternScope,
) {
  val getterErrorParam: List<String> =
    if (prop.hasSyncErrorOut) listOf("out IntPtr error") else emptyList()
  appendLine("        [DllImport(\"${cls.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${cls.nativePrefix}_get_${prop.nativeName}\")]")
  narrowReturnMarshal(prop.nativeReturnType)?.let { appendLine(it) }
  appendExtern(
    externs, prop.nativeReturnType, "Native_Get_${prop.nativeName}",
    listOf("NugetKotlinHandle handle") + getterErrorParam,
  )
  appendLine()
}

// Emits the [DllImport] for a constructor's native create entry point plus the
// C# constructor itself. Used for the primary and every secondary (ADR-034).
private fun StringBuilder.renderClassConstructor(
  cls: CirClass,
  ctor: CirConstructor,
  externs: CirExternScope,
) {
  renderConstructorMember(
    libraryName = cls.libraryName,
    nativePrefix = cls.nativePrefix,
    className = cls.name,
    ctor = ctor,
    hasSuperClass = cls.superClass != null,
    externs = externs,
    chainsToHandle = cls.exceptionBase != null,
    isException = cls.isException,
  )
}

/**
 * ADR-241: the handle constructors of a root exported exception class. The exception base is
 * immutable, so its message, Kotlin type, Kotlin stack trace and cause chain are fixed at
 * construction. A thrown instance gets them from the envelope `NugetErrorNative.MapExported` is
 * already reading (the snapshot constructor, which every class below chains through); a value read
 * (`fun last(): E`) reads the handle's own ADR-107 envelope ([NugetErrorNative.Snapshot]). An
 * invalid handle reads an empty snapshot of [kotlinType].
 */
internal fun StringBuilder.renderExceptionRootConstructors(
  name: String,
  kotlinType: String,
  indent: String,
) {
  appendLine(
    "${indent}internal $name(NugetKotlinHandle handle, out NugetHandleTag tag) : " +
      "this(handle, NugetErrorNative.Snapshot(handle, \"$kotlinType\"), out tag)",
  )
  appendLine("$indent{")
  appendLine("$indent}")
  appendLine()
  appendLine(
    "${indent}internal $name(NugetKotlinHandle handle, NugetErrorSnapshot snapshot, out NugetHandleTag tag)",
  )
  appendLine(
    "$indent    : base(snapshot.KotlinType, snapshot.Message, snapshot.KotlinStackTrace, snapshot.Inner)",
  )
  appendLine("$indent{")
  appendLine("$indent    tag = default;")
  appendLine("$indent    _handle = handle;")
  appendLine("$indent}")
}

/**
 * ADR-241: the snapshot constructor of an exported exception class below the root (an arm, a
 * subclass, a backing wrapper), chained to its base's, so `MapExported` reaches the root's.
 */
internal fun StringBuilder.renderExceptionSnapshotConstructor(
  name: String,
  indent: String,
  trailingBlank: Boolean = true,
) {
  appendLine(
    "${indent}internal $name(NugetKotlinHandle handle, NugetErrorSnapshot snapshot, out NugetHandleTag tag) : " +
      "base(handle, snapshot, out tag)",
  )
  appendLine("$indent{")
  appendLine("$indent}")
  if (trailingBlank) appendLine()
}

/**
 * ADR-148: the extern plus the constructor, addressed by the strings rather than by a [CirClass],
 * so an ADR-009 sealed arm renders its public constructors through the same two lines an ordinary
 * class does. An arm always passes `hasSuperClass = true`: its handle lives on the generated
 * sealed base, which is exactly why `: base(IntPtr.Zero, out _)` then `_handle = handle;` is the
 * shape it needs.
 */
internal fun StringBuilder.renderConstructorMember(
  libraryName: String,
  nativePrefix: String,
  className: String,
  ctor: CirConstructor,
  hasSuperClass: Boolean,
  externs: CirExternScope? = null,
  chainsToHandle: Boolean = false,
  isException: Boolean = false,
) {
  renderDllImport(constructorNativeImport(libraryName, nativePrefix, ctor), externs)
  renderConstructor(className, ctor, hasSuperClass, chainsToHandle, isException)
}

internal fun StringBuilder.renderConstructor(
  className: String,
  ctor: CirConstructor,
  hasSuperClass: Boolean = false,
  // ADR-241: a root exception class has no parameterless base constructor, so a public constructor
  // chains to its own handle constructor over a null handle, as an arm chains to its base's.
  chainsToHandle: Boolean = false,
  // ADR-241: an exported exception class at any depth (see the factory below).
  isException: Boolean = false,
) {
  renderDoc(ctor.doc, "        ")
  val paramStr: String = ctor.parameters.joinToString(", ") { it.declaration }
  // The native argument, not the bare name: a non-null `string` is read through its null guard.
  val paramNames: String = ctor.parameters.joinToString(", ") { it.nativeArgument }
  val nativeCallArgs: String = if (paramNames.isEmpty()) "out IntPtr error" else "$paramNames, out IntPtr error"

  // ADR-241: an exception's base is immutable and must be built from the Kotlin object's own
  // envelope, so the handle has to exist before the base constructor runs: the body moves into a
  // static factory the constructor initializer calls, and the handle constructor reads the
  // snapshot.
  val factory: String? = if (isException) exceptionFactoryBody(ctor) else null
  if (factory != null) {
    val factoryName = "NugetCreate$className${ctor.nativeSuffix}"
    val arguments: String = ctor.parameters.joinToString(", ") { it.name }
    appendLine("        public $className($paramStr) : this($factoryName($arguments), out _)")
    appendLine("        {")
    appendLine("        }")
    appendLine()
    val factoryParameters: String = ctor.parameters.joinToString(", ") { "${it.type} ${it.name}" }
    appendLine("        private static NugetKotlinHandle $factoryName($factoryParameters)")
    appendLine("        {$factory")
    appendLine("        }")
    appendLine()
    return
  }

  if (hasSuperClass) {
    appendLine("        public $className($paramStr) : base(IntPtr.Zero, out _)")
  } else if (chainsToHandle) {
    appendLine("        public $className($paramStr) : this(IntPtr.Zero, out _)")
  } else {
    appendLine("        public $className($paramStr)")
  }

  if (ctor.hasErrorCheck) {
    appendLine("        {")
    appendLine("            IntPtr handle = Native_Create${ctor.nativeSuffix}($nativeCallArgs);")
    appendLine("            if (error != IntPtr.Zero)")
    appendLine("            {")
    appendLine("                throw NugetErrorNative.BuildException(error);")
    appendLine("            }")
    appendLine("            NugetErrorNative.ClearManagedFault();")
    appendLine("            _handle = new NugetKotlinHandle(handle);")
    appendLine("        }")
  } else {
    // ROADMAP:29: the body already carries its own leading newline and its own indent, exactly like
    // a method body (`renderMethod`), so it is appended to the brace rather than indented again --
    // the second indent put the first statement at column 24 and left the rest at 12.
    appendLine("        {${ctor.body}")
    appendLine("        }")
  }

  appendLine()
}

/**
 * ADR-241: the body of an exception constructor's static factory, or null when the constructor's
 * body cannot move out of the instance: it then keeps the shape every other class has, and the
 * instance reads an empty snapshot. A planned body ends in the one `_handle` assignment, which the
 * factory returns instead; anything else touching the instance stays put.
 */
private fun exceptionFactoryBody(ctor: CirConstructor): String? {
  if (ctor.hasErrorCheck) {
    return buildString {
      appendLine()
      appendLine("            IntPtr handle = Native_Create${ctor.nativeSuffix}(${ctor.nativeCallArguments()});")
      appendLine("            if (error != IntPtr.Zero)")
      appendLine("            {")
      appendLine("                throw NugetErrorNative.BuildException(error);")
      appendLine("            }")
      appendLine("            NugetErrorNative.ClearManagedFault();")
      append("            return new NugetKotlinHandle(handle);")
    }
  }
  val assignment = "_handle = new NugetKotlinHandle(handle);"
  val body: String = ctor.body
  val rest: String = body.replace(assignment, "")
  val movable: Boolean = Regex(Regex.escape(assignment)).findAll(body).count() == 1 &&
    "_handle" !in rest && !Regex("""\bthis\b""").containsMatchIn(rest)
  if (!movable) return null
  return body.replace(assignment, "return new NugetKotlinHandle(handle);")
}

private fun CirConstructor.nativeCallArguments(): String {
  val names: String = parameters.joinToString(", ") { it.nativeArgument }
  return if (names.isEmpty()) "out IntPtr error" else "$names, out IntPtr error"
}

internal fun StringBuilder.renderProperty(property: CirProperty, owner: String = "") {
  // Issue #610: ahead of case D below, so its explicit setter carries the guard too.
  val prop: CirProperty = property.withReceiverGuard(owner)
  // ROADMAP line 28, case D: the public property overrides a get-only base property, so it renders
  // get-only (CS0546 otherwise), and the setter the interface declares is implemented explicitly
  // beside it. The `Native_Set_` import still comes off `setter`, so it is emitted either way.
  if (prop.explicitSetterInterfaces.isNotEmpty()) {
    renderProperty(prop.copy(setter = null, explicitSetterInterfaces = emptyList()))
    val setter: String = checkNotNull(prop.setter) {
      "Property ${prop.name} has explicit interface setters but no setter body"
    }
    prop.explicitSetterInterfaces.forEach { iface ->
      appendLine("        ${prop.type} $iface.${prop.identifier}")
      appendLine("        {")
      appendLine("            get => ${prop.identifier};")
      if (setter.contains('\n')) {
        appendLine("            set")
        appendLine("            {$setter")
        appendLine("            }")
      } else {
        appendLine("            set => $setter;")
      }
      appendLine("        }")
      appendLine()
    }
    return
  }
  // ADR-150: above the abstract early return, so both spellings carry the doc. ADR-075's
  // getter/setter pair is one C# property, so it gets one `<summary>`.
  renderDoc(prop.doc, "        ", generated = prop.remarks)
  val static: String = if (prop.isStatic) "static " else ""
  // ADR-075 amendment (2026-09-10): an abstract property is declaration-only, so it takes none of
  // the body-shaped arms below. `isVirtual` is deliberately ignored: `abstract virtual` is CS0503,
  // while `abstract override` (an abstract re-declaration of a base member) is legal C#.
  if (prop.isAbstract) {
    val override: String = if (prop.isOverride) "override " else ""
    val accessors: String = if (prop.setter != null) "{ get; set; }" else "{ get; }"
    appendLine("        public abstract $override${prop.type} ${prop.identifier} $accessors")
    appendLine()
    return
  }
  val modifier: String = if (prop.isOverride) "override " else if (prop.isVirtual) "virtual " else ""
  val isMultiLineGetter: Boolean = prop.getter.contains('\n')
  val isMultiLineSetter: Boolean = prop.setter?.contains('\n') == true
  val head: String = prop.memberHead("public $static$modifier")
  if (isMultiLineGetter && prop.setter != null) {
    appendLine("        $head${prop.type} ${prop.explicitName}")
    appendLine("        {")
    appendLine("            get")
    appendLine("            {${prop.getter}")
    appendLine("            }")
    appendLine("            set")
    appendLine("            {${prop.setter}")
    appendLine("            }")
    appendLine("        }")
  } else if (isMultiLineGetter) {
    appendLine("        $head${prop.type} ${prop.explicitName}")
    appendLine("        {")
    appendLine("            get")
    appendLine("            {${prop.getter}")
    appendLine("            }")
    appendLine("        }")
  } else if (prop.setter == null) {
    appendLine("        $head${prop.type} ${prop.explicitName} => ${prop.getter};")
  } else if (isMultiLineSetter) {
    appendLine("        $head${prop.type} ${prop.explicitName}")
    appendLine("        {")
    appendLine("            get => ${prop.getter};")
    appendLine("            set")
    appendLine("            {${prop.setter}")
    appendLine("            }")
    appendLine("        }")
  } else {
    appendLine("        $head${prop.type} ${prop.explicitName}")
    appendLine("        {")
    appendLine("            get => ${prop.getter};")
    appendLine("            set => ${prop.setter};")
    appendLine("        }")
  }
  appendLine()
}

internal fun StringBuilder.renderMember(
  member: CirMember,
  className: String = "",
  externs: CirExternScope? = null,
) {
  when (member) {
    is CirDllImport -> renderDllImport(member, externs)
    is CirMethod -> renderMethod(member, className)
    is CirProperty -> renderProperty(member, className)
    is CirConst -> renderConst(member)
    is CirCallbackMethod -> renderCallbackMethod(member, externs, className)
    is CirStoredCallbackMethod -> renderStoredCallbackMethod(member, externs)
    is CirInterfaceBridgeMethod -> renderInterfaceBridgeMethod(member, externs)
    is CirExtensionProperty -> renderExtensionProperty(member)
  }
}

/**
 * ADR-188: one C# 14 `extension(Receiver receiver)` block per Kotlin extension property. The bodies
 * arrive at the extension-method depth (brace at column 8), and an accessor brace here sits at
 * column 16, so each body moves in two levels.
 */
internal fun StringBuilder.renderExtensionProperty(prop: CirExtensionProperty) {
  // ADR-238: a generic block, its constraints after the receiver.
  val typeParameters: String = if (prop.typeParameters.isEmpty()) "" else
    prop.typeParameters.joinToString(", ", "<", ">") { parameter -> parameter.name }
  val constraints: String = prop.typeParameters
    .filter { parameter -> parameter.bounds.isNotEmpty() }
    .joinToString("") { parameter ->
      " where ${parameter.name} : ${parameter.bounds.joinToString(", ")}"
    }
  appendLine("        extension$typeParameters(${prop.receiverType} receiver)$constraints")
  appendLine("        {")
  renderDoc(prop.doc, "            ")
  appendLine("            public ${prop.type} ${prop.identifier}")
  appendLine("            {")
  appendLine("                get")
  appendLine("                {${prop.getter.indentNestedBody().indentNestedBody()}")
  appendLine("                }")
  if (prop.setter != null) {
    appendLine("                set")
    appendLine("                {${prop.setter.indentNestedBody().indentNestedBody()}")
    appendLine("                }")
  }
  appendLine("            }")
  appendLine("        }")
  appendLine()
}

internal fun StringBuilder.renderConst(const: CirConst) {
  appendLine("        public const ${const.type} ${const.name} = ${const.value};")
  appendLine()
}

/**
 * The attributed spelling for a narrow `char` or `bool` parameter slot ([nativeType] `"char"`,
 * `"bool"`, `"out bool"`, or `"ref bool"`), or the bare `nativeType name` for everything else.
 *
 * ADR-098: every `char` slot the generator emits carries an explicit UTF-16 width. Kotlin's
 * `KChar` is `unsigned short`; a bare C# `char` marshals as ONE ANSI byte, silently truncating
 * every non-ASCII character on the way in and losing it to U+FFFD on the way out. Same class of
 * bug and same shape of fix as ADR-069's `[MarshalAs(UnmanagedType.I1)]` on `bool`.
 *
 * Applied by native-type text rather than per projection, so that every renderer that mints an
 * extern slot -- the projected [renderDllImport], the legacy method import, the enum-property
 * import -- goes through the same rule and none can mint an unattributed one. Only the by-value
 * `char` shape is matched, and that is now exhaustive: since the ADR-098 amendment gave `Char?`
 * its has-value fan-out, an OUT slot for a character is declared `out ushort` and cast on the C#
 * side (blittable by construction), so no `out char` slot exists anywhere to attribute. A BARE
 * `out char` was measured to narrow every non-ASCII character to one ANSI byte, which is the
 * regression this whole rule exists to prevent.
 *
 * ADR-055 amendment (2026-09-27): the same rule carries ADR-069's `bool`. A bare `bool` slot
 * marshals as the 4-byte Win32 `BOOL` against Kotlin's 1-byte C `bool`, so a by-value `bool` and
 * an `out bool` both gain `[MarshalAs(UnmanagedType.I1)]` here. A `nativeType` that already carries
 * its own attribute (a leading `[`) is left alone, so no slot is attributed twice.
 */
internal fun narrowParameterMarshal(nativeType: String, name: String): String = when (nativeType) {
  "char" -> "[MarshalAs(UnmanagedType.U2)] $nativeType $name"
  "bool", "out bool", "ref bool" -> "[MarshalAs(UnmanagedType.I1)] $nativeType $name"
  else -> "$nativeType $name"
}

/**
 * The `[return: MarshalAs]` line a `char`- or `bool`-returning extern needs, or null. See
 * [narrowParameterMarshal].
 */
internal fun narrowReturnMarshal(returnType: String): String? = when (returnType) {
  "char" -> "        [return: MarshalAs(UnmanagedType.U2)]"
  "bool" -> "        [return: MarshalAs(UnmanagedType.I1)]"
  else -> null
}

internal fun StringBuilder.renderDllImport(import: CirDllImport, externs: CirExternScope? = null) {
  val visibility: String = if (import.visibility == CirVisibility.PRIVATE) "private" else "public"
  val entryPoint: String = if (import.entryPoint != null) ", EntryPoint = \"${import.entryPoint}\"" else ""
  // The DllImport signature always speaks the native type, which differs from the public C#
  // type when a cast is needed at the call site (e.g. enum params: public "CatMood", native
  // "int"). CirParameter.nativeType defaults to type, so this is a no-op for every other param.
  val paramList: MutableList<String> =
    import.parameters.map { narrowParameterMarshal(it.nativeType, it.name) }.toMutableList()
  if (import.hasSyncErrorOut) paramList.add("out IntPtr error")
  val paramStr: String = paramList.joinToString(", ")

  appendLine("        [DllImport(\"${import.libraryName}\", CallingConvention = CallingConvention.Cdecl$entryPoint)]")
  narrowReturnMarshal(import.returnType)?.let { appendLine(it) }
  // ADR-116 amendment (2026-11-09): [externs] records the signature either way.
  val hiddenByScope: String = externs?.declare(import.name, paramList).orEmpty()
  val hides: String = if (import.isNew) "new " else hiddenByScope
  appendLine(
    "        $visibility ${hides}static extern ${import.returnType} ${import.name}($paramStr);",
  )
  appendLine()
}

internal fun StringBuilder.renderMethod(method: CirMethod, className: String = "") {
  renderMethodBody(method, className)
  // A `new` member hides a base member of a different return type; its twin's `out` differs too,
  // so the twin would be an overload, not a hide, and `new` on it is CS0109. The base's own twin
  // already reaches the same Kotlin override through the handle, so the arm renders none.
  val twin: CirMethod = method.tryOverload ?: return
  if (method.isNew) return
  renderMethodBody(
    twin.copy(
      isStatic = method.isStatic,
      isAbstract = method.isAbstract,
      isOverride = method.isOverride,
      isVirtual = method.isVirtual,
      isExtension = method.isExtension,
      visibility = method.visibility,
      // ADR-197: the twin declares the member's own type parameters exactly as it does, override
      // rule included.
      typeParameters = method.typeParameters,
    ),
    className,
  )
}

private fun StringBuilder.renderMethodBody(method: CirMethod, className: String) {
  // ADR-150: above the async/flow/sync-error dispatch, so all four branches carry the same doc.
  renderDoc(method.doc, "        ")
  // ADR-174: `nameof(Crate)` does not bind inside `Crate<T>` (CS0305); an explicit implementation
  // names its interface instead, which always does.
  val disposedName: String = method.explicitInterface ?: className
  if (method.isAsync || method.isFlow) {
    val rendered = StringBuilder()
    val mint: String? = method.flowReceiverMint
    if (method.isAsync) {
      rendered.renderAsyncMethod(method, disposedName)
    } else if (mint != null) {
      // ADR-235: each extern call mints its receiver handle from the struct and releases it after.
      val flow: String = buildString { renderFlowMethod(method, disposedName) }
      rendered.append(boxedReceiverCalls(flow, requireNotNull(method.flowReceiverLocal), mint))
    } else if (!method.flowReceiverBox) {
      rendered.renderFlowMethod(method, disposedName)
    } else {
      // ADR-228: every extern call over the receiver local mints its box and releases it after.
      val flow: String = buildString { renderFlowMethod(method, disposedName) }
      rendered.append(boxedReceiverCalls(flow, requireNotNull(method.flowReceiverLocal)))
    }
    append(rendered.withOpeningFills(method.openSlotFills))
    return
  }

  // Issue #610: a member over the owner's `_handle` opens with the disposed-receiver guard, ahead of
  // every prelude (a callback's null check, a minted argument handle), so a disposed receiver is an
  // `ObjectDisposedException` rather than the zero sentinel Kotlin dereferences.
  val guard: String? = if (method.guardsReceiver && !method.isStatic && !method.isAbstract) {
    check(disposedName.isNotEmpty()) { "Receiver-guarded method ${method.name} has no owner name" }
    disposedOwnerGuard(disposedName)
  } else {
    null
  }

  // A planned abstract member keeps its plan's error slot (its backing override needs it), but is
  // declaration-only here, so it takes the abstract arm below.
  if (method.isSyncErrorCheckEnabled && !method.hasCustomBody && !method.isAbstract) {
    renderSyncErrorCheckMethod(method, className, guard)
    return
  }

  val visibility: String =
    method.memberHead(if (method.visibility == CirVisibility.PRIVATE) "private" else "public")
  val static: String = if (method.isStatic) "static " else ""
  val override: String = when {
    method.isOverride -> "override "
    method.isVirtual -> "virtual "
    // ADR-116 amendment (2026-09-11): a sealed arm hiding a base member it cannot override.
    method.isNew -> "new "
    else -> ""
  }
  val abstract: String = if (method.isAbstract) "abstract " else ""
  val paramStr: String = method.parameters.mapIndexed { index, param ->
    if (method.isExtension && index == 0) "this ${param.declaration}"
    else param.declaration
  }.joinToString(", ")

  // A standalone `T` type-parameter *token* — never a substring match. The old
  // `.contains("T")` matched the letter T anywhere, including inside an ordinary type name like
  // `Toy` (ADR-061 surfaced this: an extension function on `Toy` was rendered as a bogus
  // `ToyExtensions.FindOwner<T>(Toy)`, an uninferable generic method neither side intended).
  val genericTypeToken: Regex = Regex("(?<![A-Za-z0-9_])T(?![A-Za-z0-9_])")
  val hasGenericType: Boolean = method.typeParameters.isNotEmpty() ||
      genericTypeToken.containsMatchIn(method.returnType) ||
      method.parameters.any { genericTypeToken.containsMatchIn(it.type) }

  // ADR-197: an instance method declares its own type parameters too (a member `fun <T>`); the
  // bare-`T` token fallback stays what it was, a static-only legacy spelling.
  val genericDecl: String = when {
    method.typeParameters.isNotEmpty() -> method.typeParameterList()
    hasGenericType && method.isStatic -> "<T>"
    else -> ""
  }

  val whereStr: String = method.whereClauses()

  if (method.isAbstract) {
    appendLine("        $visibility ${abstract}${method.returnType} ${method.explicitName}$genericDecl($paramStr)$whereStr;")
  } else {
    // An expression body takes the guard as a block: the guard is a statement.
    val body: String = when {
      guard == null -> method.body
      method.body.contains('\n') -> guardedBody(method.body, guard)
      method.returnType == "void" -> "\n            $guard\n            ${method.body};"
      else -> "\n            $guard\n            return ${method.body};"
    }
    val isMultiLine: Boolean = body.contains('\n')

    if (isMultiLine) {
      if (method.returnType == "void") {
        appendLine("        $visibility ${static}${override}void ${method.explicitName}$genericDecl($paramStr)$whereStr")
      } else {
        appendLine("        $visibility $static$override${method.returnType} ${method.explicitName}$genericDecl($paramStr)$whereStr")
      }
      appendLine("        {$body")
      appendLine("        }")
    } else {
      if (method.returnType == "void") {
        appendLine("        $visibility $static$override void ${method.explicitName}$genericDecl($paramStr)$whereStr")
        appendLine("            => ${method.body};")
      } else {
        appendLine("        $visibility $static$override${method.returnType} ${method.explicitName}$genericDecl($paramStr)$whereStr")
        appendLine("            => ${method.body};")
      }
    }
  }

  appendLine()
}

/** The method's own `<T, U>` list, empty when it declares none. */
internal fun CirMethod.typeParameterList(): String =
  if (typeParameters.isEmpty()) "" else typeParameters.joinToString(", ", "<", ">") { it.name }

/** Each of the method's own constrained type parameters as ` where T : ...`, in order. */
internal fun CirMethod.whereClauses(): String = typeParameters
  .filter { parameter -> parameter.bounds.isNotEmpty() }
  .joinToString("") { parameter ->
    " where ${parameter.name} : ${parameter.bounds.joinToString(", ")}"
  }

internal fun StringBuilder.renderDataClassMethods(
  cls: CirClass,
  externs: CirExternScope? = null,
  owner: String = cls.name,
  withToString: Boolean = true,
) {
  cls.dataClassNativeImports().forEach { nativeImport -> renderDllImport(nativeImport, externs) }

  if (cls.copyMethod != null) renderMethod(cls.copyMethod, owner)

  // Issue #610: none of the three exports has an error slot, so a disposed receiver reaching
  // Kotlin ends the process; each override opens with the guard instead.
  appendDataClassOverrides(cls.name, owner, "        ", withToString)
}

/**
 * The `Equals` / `GetHashCode` / `ToString` overrides over a data class's (or data arm's)
 * `Native_Equals` / `Native_HashCode` / `Native_ToString` externs, at member [indent], each behind
 * [disposedOwnerGuard] for [owner] (the `nameof(...)` spelling). `ToString` only [withToString].
 */
internal fun StringBuilder.appendDataClassOverrides(
  typeName: String,
  owner: String,
  indent: String,
  withToString: Boolean = true,
) {
  val guard: String = disposedOwnerGuard(owner)
  appendLine("${indent}public override bool Equals(object? obj)")
  appendLine("$indent{")
  appendLine("$indent    $guard")
  appendLine("$indent    if (obj is $typeName other)")
  appendLine("$indent    {")
  // Issue #610: the export has no error slot, so a disposed `other` (the zero sentinel) reaching
  // Kotlin ends the process; it is refused here, after the receiver's own guard.
  appendLine("$indent        if (other._handle.IsInvalid) throw new ObjectDisposedException(nameof($owner));")
  appendLine("$indent        return Native_Equals(_handle, other._handle);")
  appendLine("$indent    }")
  appendLine("$indent    return false;")
  appendLine("$indent}")
  appendLine()
  appendLine("${indent}public override int GetHashCode()")
  appendLine("$indent{")
  appendLine("$indent    $guard")
  appendLine("$indent    return Native_HashCode(_handle);")
  appendLine("$indent}")
  appendLine()
  // ADR-241: an exception keeps `KotlinException.ToString`, which carries the Kotlin trace.
  if (!withToString) return
  appendLine("${indent}public override string ToString()")
  appendLine("$indent{")
  appendLine("$indent    $guard")
  appendLine("$indent    return Marshal.PtrToStringUTF8(Native_ToString(_handle))!;")
  appendLine("$indent}")
  appendLine()
}

/**
 * ADR-118: the scope field, shared by the ordinary-class renderer and the sealed-arm renderer. An
 * arm that declares a `suspend fun` owns its own scope (its `Native_Dispose` is per arm, so the
 * sealed base cannot own one), which is why this is lifted rather than inlined twice.
 */
internal fun StringBuilder.renderScopeHandleField() {
  appendLine("        internal NugetScopeHandle? _scopeHandle;")
}

/**
 * ADR-118: the lazy scope every async body calls, shared by ordinary classes and sealed arms.
 *
 * ADR-159: `internal`, matching `_scopeHandle`. `private` was invisible to a subclass whose own
 * async bodies call it unqualified (CS0122), which is every class below the scope owner.
 *
 * ADR-187: the scope is an owned [NugetScopeHandle], so the import slot it is passed to keeps it
 * alive for the call, and an undisposed wrapper's scope is cancelled and released by the GC.
 */
internal fun StringBuilder.renderGetOrCreateScope() {
  appendLine("        internal NugetScopeHandle GetOrCreateScope()")
  appendLine("        {")
  appendLine("            NugetScopeHandle? existing = _scopeHandle;")
  appendLine("            if (existing != null) return existing;")
  appendLine("            var created = new NugetScopeHandle(NugetScopeNative.Create());")
  appendLine("            NugetScopeHandle? prior = Interlocked.CompareExchange(ref _scopeHandle, created, null);")
  appendLine("            if (prior != null)")
  appendLine("            {")
  appendLine("                created.DisposeWithoutCancel();")
  appendLine("                return prior;")
  appendLine("            }")
  appendLine("            return created;")
  appendLine("        }")
}

internal fun StringBuilder.renderDispose(
  nativeImport: CirDllImport?,
  isAbstract: Boolean = false,
  isOpen: Boolean = false,
  hasSuperClass: Boolean = false,
  hasSuspendMethods: Boolean = false,
  // ADR-159: `hasSuspendMethods` is "a scope exists on this instance" and drives the cleanup
  // block in `Dispose()` at every level; `ownsScope` is "this class declares it" and drives
  // `DisposeAsync`. A sealed arm owns whatever scope it has, so the default keeps
  // `CirSealedRenderer` intact.
  ownsScope: Boolean = hasSuspendMethods,
  overridesDisposeAsync: Boolean = false,
  externs: CirExternScope? = null,
  // ADR-241: a sealed exception root's backing has no `_dispose` export to import; the bodies below
  // never call `Native_Dispose` anyway (ADR-187).
  importsDispose: Boolean = true,
) {
  val abstract: String = if (isAbstract) "abstract " else ""
  // ADR-101 amendment (2026-09-10): a derived class always spells its Dispose `override`, so a
  // base has to be overridable or the subclass is CS0506. An abstract base already is (it renders
  // `abstract void Dispose();`); a concrete `open class` needs `virtual` said out loud. A final
  // class keeps the shipped bare `public void Dispose()`.
  val override: String = if (hasSuperClass) "override " else if (isOpen) "virtual " else ""

  if (isAbstract) {
    // An abstract class below an exported base re-abstracts the inherited slot; a bare `abstract`
    // hides it, and the concrete subclass then cannot implement both (CS0533/CS0114/CS0534).
    val abstractOverride: String = if (hasSuperClass) "override " else ""
    appendLine("        public ${abstract}${abstractOverride}void Dispose();")
    // ADR-159: an abstract scope owner can only DECLARE the drain -- it has no `Native_Dispose`
    // import to call -- so `DisposeAsync` follows `Dispose`'s spelling and each concrete class
    // below renders the body as an `override`. Without this the abstract class advertised
    // `IAsyncDisposable` and implemented nothing (CS0535).
    if (ownsScope) appendLine("        public ${abstract}ValueTask DisposeAsync();")
  } else {
    if (importsDispose) {
      renderDllImport(
        requireNotNull(nativeImport) { "Concrete disposable classes require a native import" },
        externs,
      )
    }
    // ADR-187: the owned handle is swapped for the zero sentinel, so a second `Dispose()` and every
    // disposed check read zero exactly as the raw field did, and the handle object is released once.
    // `Native_Dispose` stays imported for the ABI contract; the shared release is `nuget_dispose`.
    appendLine("        public ${override}void Dispose()")
    appendLine("        {")
    appendLine("            $TAKE_HANDLE")
    appendLine("            if (handle.IsInvalid) return;")
    if (hasSuspendMethods) {
      appendLine("            Interlocked.Exchange(ref _scopeHandle, null)?.Dispose();")
    }
    appendLine("            handle.Dispose();")
    appendLine("        }")
    // ADR-159: the drain is declared once per chain, by the owner, and inherited below (every
    // class's `_dispose` export is `NugetHandles.release`, so the owner's `Native_Dispose` is
    // correct for a derived instance's handle). The one exception is an abstract owner, whose
    // declaration each concrete class overrides with the body.
    if (ownsScope || overridesDisposeAsync) {
      val disposeAsyncModifier: String = if (overridesDisposeAsync) "override " else ""
      appendLine()
      appendLine("        public ${disposeAsyncModifier}ValueTask DisposeAsync()")
      appendLine("        {")
      appendLine("            $TAKE_HANDLE")
      appendLine("            if (handle.IsInvalid) return ValueTask.CompletedTask;")
      appendLine("            NugetScopeHandle? scopeHandle = Interlocked.Exchange(ref _scopeHandle, null);")
      appendLine("            if (scopeHandle == null)")
      appendLine("            {")
      appendLine("                handle.Dispose();")
      appendLine("                return ValueTask.CompletedTask;")
      appendLine("            }")
      appendLine("            return new ValueTask(DrainAndDisposeAsync(handle, scopeHandle));")
      appendLine("        }")
      appendLine()
      // ADR-187: the wrapper is already reading as disposed; the closure holds the two handle
      // objects it took, so neither can be finalized before the drain completes, and it releases
      // them through the same objects, so nothing is released twice.
      appendLine("        private Task DrainAndDisposeAsync(NugetKotlinHandle handle, NugetScopeHandle scopeHandle)")
      appendLine("        {")
      appendLine("            var tcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);")
      appendLine("            NugetAsyncCallback callback = null!;")
      appendLine("            GCHandle callbackHandle = default;")
      // ADR-025 amendment: the drain job is launched `ATOMIC` and an idle scope completes it
      // before `Drain` has returned the handle, the same ADR-019 window `NugetJobCell` closes for
      // the suspend call sites. The callback used to dispose a still-zero local and leak the job.
      appendLine("            var job = new NugetJobCell();")
      // ADR-161: the same containment as every other completion closure. The two disposals are
      // inside it (a failing dispose must fault the returned ValueTask, not the process) and the
      // drain callback has no error arm to contain.
      appendAsyncCompletionClosure(
        "TaskCompletionSource<bool>",
        "t.SetResult(true);",
        cancellationArgument = "",
        prelude = listOf("scopeHandle.DisposeWithoutCancel();", "handle.Dispose();"),
        includesErrorBranch = false,
      )
      appendLine("            callbackHandle = GCHandle.Alloc(callback);")
      // The closure captures both handle objects, so a completion handle stranded by a `Drain`
      // that threw (the marshaller refusing a closed `scopeHandle`, the P/Invoke itself) would
      // root them past their own finalizers, not only leak the closure.
      appendLine("            IntPtr drainJobHandle;")
      appendLine("            try")
      appendLine("            {")
      appendLine(
        "                drainJobHandle = NugetScopeNative.Drain(scopeHandle, " +
            "NugetThunks.NugetAsyncCallbackPtr, GCHandle.ToIntPtr(callbackHandle));"
      )
      appendLine("            }")
      appendCompletionHandleCatch()
      appendLine("            job.PublishFromCaller(drainJobHandle, default);")
      appendLine("            return tcs.Task;")
      appendLine("        }")
    }
  }
}

private fun StringBuilder.renderStoredCallbackMethod(
  method: CirStoredCallbackMethod,
  externs: CirExternScope? = null,
) {
  appendLine("        [DllImport(\"${method.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${method.subscribeEntryPoint}\")]")
  appendExtern(
    externs, "IntPtr", method.csAddNativeName,
    listOf("NugetKotlinHandle handle", "IntPtr listenerPtr", "IntPtr userData", "out IntPtr error"),
  )
  appendLine()
  appendLine("        [DllImport(\"${method.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${method.removeEntryPoint}\")]")
  appendExtern(
    externs, "void", method.csRemoveNativeName,
    listOf("IntPtr handle", "IntPtr subscriptionHandle"),
  )
  appendLine()
  appendLine("        public IDisposable ${method.identifier}(${method.csParamType} listener)")
  appendLine("        {")
  // Unconditional, whatever the Kotlin nullability: the pair never forwards the C# argument (the
  // export builds its own non-null bridge), so a null here would subscribe a live listener that
  // throws on the first emission. Argument validation precedes receiver state, and both precede
  // `RegisterCtx`, so a rejected call mints no ctx key and no Kotlin handle.
  appendLine("            ArgumentNullException.ThrowIfNull(listener);")
  appendLine(
    "            if (_handle.IsInvalid) " +
        "throw new ObjectDisposedException(nameof(${method.className}));"
  )
  val mint: String? = method.managedMint
  if (mint != null) {
    // ADR-239: the export consumes the minted lambda handle whatever happens, so there is nothing
    // to free on the failure path; the lambda's cleaner frees the delegate's key once the owner
    // drops it.
    appendLine("            IntPtr fn = $mint;")
    appendLine("            IntPtr sub = ${method.csAddNativeName}(_handle, fn, IntPtr.Zero, out IntPtr error);")
    appendLine("            if (error != IntPtr.Zero) throw NugetErrorNative.BuildException(error);")
    appendLine("            NugetErrorNative.ClearManagedFault();")
    appendSubscriptionReturn("${method.csRemoveNativeName}(IntPtr.Zero, sub);")
    appendLine("        }")
    appendLine()
    return
  }
  appendLine("            ${method.delegateName} nativeCallback = ${method.delegateParamList} => { ${method.nativeCallbackBody} };")
  // ADR-161 part C: the ctx is a never-reused table key, not a GCHandle. A Kotlin emission that
  // lands after `Dispose()` removed the key is a lookup miss the thunk drops, where a freed
  // GCHandle would have resolved to whatever the next allocation put in its slot.
  appendLine("            IntPtr cbKey = NugetThunks.RegisterCtx(nativeCallback);")
  // ADR-102: the AOT-compiled thunk address plus this delegate's own key as the echoed ctx.
  appendLine(
    "            IntPtr sub = ${method.csAddNativeName}(_handle, " +
        "NugetThunks.${method.delegateName}Ptr, cbKey, out IntPtr error);"
  )
  // The un-registration on the failure path is also the fix for a pre-existing leak: the old code
  // never freed `cbHandle` when subscribe reported an error, so the delegate stayed rooted forever.
  appendLine(
    "            if (error != IntPtr.Zero) { NugetThunks.UnregisterCtx(cbKey); " +
        "throw NugetErrorNative.BuildException(error); }"
  )
  appendLine("            NugetErrorNative.ClearManagedFault();")
  // ADR-187 (gate, 2026-10-02): the token is NOT finalizer-released on its own. A discarded
  // subscription keeps delivering while its owner lives; it is unregistered by an explicit
  // `Dispose()` or, at the latest, when the owner's handle is released (`Attach`).
  appendSubscriptionReturn(
    "${method.csRemoveNativeName}(IntPtr.Zero, sub); NugetThunks.UnregisterCtx(cbKey);",
  )
  appendLine("        }")
  appendLine()
}

private fun StringBuilder.renderInterfaceBridgeMethod(
  method: CirInterfaceBridgeMethod,
  externs: CirExternScope? = null,
) {
  // DllImport for unsubscribe
  appendLine(
    "        [DllImport(\"${method.libraryName}\", CallingConvention = CallingConvention.Cdecl, " +
        "EntryPoint = \"${method.removeEntryPoint}\")]"
  )
  appendExtern(
    externs, "void", method.csRemoveNativeName,
    listOf("IntPtr handle", "IntPtr subscriptionHandle"),
  )
  appendLine()

  val shared: CirInterfaceBridgeMethod? = method.shared
  if (shared == null) {
    renderInterfaceSubscribe(method, externs)
    return
  }
  // ADR-246: the `else` arm is the pair every other producer exports.
  region("        ", "member:${method.className}.${method.csMethodName}", winrt = true) {
    renderInterfaceSubscribe(method, externs)
  }
  appendLine("        $REGION_ELSE")
  renderInterfaceSubscribe(shared, externs)
  appendLine("        $REGION_CLOSE")
  appendLine()
}

/** The subscribe half of a pair: its import and the public `AddXxx`. */
private fun StringBuilder.renderInterfaceSubscribe(
  method: CirInterfaceBridgeMethod,
  externs: CirExternScope?,
) {
  // DllImport for subscribe: handle + per-method (fnPtr, ctx) pairs + error
  val nativeAddParams: List<String> = listOf("NugetKotlinHandle handle") +
    method.entries.flatMap { entry ->
      listOf("IntPtr ${entry.methodKtName}Ptr", "IntPtr ${entry.methodKtName}Ctx")
    } +
    "out IntPtr error"
  appendLine(
    "        [DllImport(\"${method.libraryName}\", CallingConvention = CallingConvention.Cdecl, " +
        "EntryPoint = \"${method.subscribeEntryPoint}\")]"
  )
  appendExtern(externs, "IntPtr", method.csAddNativeName, nativeAddParams)
  appendLine()

  // Public IDisposable method
  appendLine("        public IDisposable ${method.identifier}(${method.interfaceCsName} listener)")
  appendLine("        {")
  // Same guard as the lambda pair, ahead of the disposed check: the argument is named first.
  appendLine("            ArgumentNullException.ThrowIfNull(listener);")
  appendLine(
    "            if (_handle.IsInvalid) throw new ObjectDisposedException(nameof(${method.className}));"
  )

  // Delegate assignments
  method.entries.forEach { entry ->
    appendLine(
      "            ${entry.delegateName} ${entry.methodKtName}Cb = " +
          "${entry.delegateParamList} => { ${entry.callbackBody} };"
    )
  }

  // ADR-161 part C: one never-reused table key per listener method, in place of one GCHandle each.
  method.entries.forEachIndexed { i, entry ->
    appendLine("            IntPtr k$i = NugetThunks.RegisterCtx(${entry.methodKtName}Cb);")
  }

  // Native subscribe call. ADR-102: thunk address + this slot's delegate key as the ctx.
  val nativeCallArgs: String = buildString {
    append("_handle")
    method.entries.forEachIndexed { i, _ ->
      append(", NugetThunks.${method.entries[i].delegateName}Ptr, k$i")
    }
  }
  appendLine("            IntPtr sub = ${method.csAddNativeName}($nativeCallArgs, out IntPtr error);")

  // Error check with key removal
  val freeHandles: String =
    method.entries.indices.joinToString(" ") { "NugetThunks.UnregisterCtx(k$it);" }
  appendLine("            if (error != IntPtr.Zero) { $freeHandles throw NugetErrorNative.BuildException(error); }")
  appendLine("            NugetErrorNative.ClearManagedFault();")

  appendSubscriptionReturn(
    "${method.csRemoveNativeName}(IntPtr.Zero, sub); $freeHandles",
  )
  appendLine("        }")
  appendLine()
}

/**
 * The tail every `AddXxx` shares: the subscription, attached to the owner handle it was made on,
 * so releasing the owner unregisters it. The owner is read once: a concurrent `Dispose()` of the
 * wrapper swaps `_handle` to the never-released `Null`, whose `Attach` unregisters on the spot.
 *
 * The unregister passes `IntPtr.Zero` as the receiver, which the remove export ignores (it
 * invokes the token's own closure), and must not read `_handle`: the C# compiler puts the
 * unregister's captures in the same closure object as the listener delegate the thunk key table
 * holds for good, so a `this` or `owner` capture there would root the owner and its finalizer
 * would never run (LeakTests row 16m measured exactly that: 30 of 30 dropped handles live).
 */
private fun StringBuilder.appendSubscriptionReturn(unregister: String) {
  appendLine("            NugetKotlinHandle owner = _handle;")
  appendLine("            var subscription = new NugetSubscription(() => { $unregister }, owner);")
  appendLine("            owner.Attach(subscription);")
  appendLine("            return subscription;")
}

private fun StringBuilder.renderCallbackMethod(
  method: CirCallbackMethod,
  externs: CirExternScope? = null,
  // Issue #610: the `nameof(...)` spelling of the owner whose `_handle` [CirCallbackMethod.wrapperBody] passes.
  owner: String,
) {
  check(owner.isNotEmpty()) { "Per-call callback method ${method.csMethodName} has no owner name" }
  appendLine("        [DllImport(\"${method.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${method.nativeEntryPoint}\")]")
  narrowReturnMarshal(method.nativeImportReturnType)?.let { appendLine(it) }
  appendExtern(
    externs, method.nativeImportReturnType, method.csNativeName,
    listOf(
      "NugetKotlinHandle handle", "IntPtr ${method.lambdaParamName}Ptr", "IntPtr userData",
      "out IntPtr error",
    ),
  )
  appendLine()
  appendLine("        public ${method.csReturnType} ${method.identifier}(${method.csParamType} ${method.lambdaParamName})")
  appendLine("        {")
  // Boundary nullability part A2, now unconditional: ahead of `RegisterCtx`, which accepts null
  // happily and defers the failure to the managed callback body, where the null delegate is
  // invoked and the resulting `NullReferenceException` crosses back as a Kotlin error that never
  // names the argument. Kotlin nullability does not matter: C# has no "no listener" spelling here.
  appendLine("            ArgumentNullException.ThrowIfNull(${method.lambdaParamName});")
  // Issue #610: receiver state after the argument, both ahead of `RegisterCtx`.
  appendLine("            ${disposedOwnerGuard(owner)}")
  appendLine("            ${method.delegateName} nativeCallback = ${method.delegateParamList} =>")
  appendLine("            {")
  appendLine(method.callbackBody)
  appendLine("            };")
  // ADR-161 part C: a never-reused key, so a lambda that escaped the call (a Kotlin author bug)
  // is a lookup miss reported as ObjectDisposedException, not a read of a reused GCHandle slot.
  appendLine("            IntPtr cbKey = NugetThunks.RegisterCtx(nativeCallback);")
  appendLine("            try")
  appendLine("            {")
  appendLine(method.wrapperBody)
  appendLine("            }")
  appendLine("            finally")
  appendLine("            {")
  appendLine("                NugetThunks.UnregisterCtx(cbKey);")
  appendLine("            }")
  appendLine("        }")
  appendLine()
}


/**
 * ADR-187: takes a wrapper's owned handle out of its field, leaving the zero sentinel behind. Every
 * release path starts here, so a handle object is released exactly once.
 */
internal const val TAKE_HANDLE: String =
  "NugetKotlinHandle handle = Interlocked.Exchange(ref _handle, NugetKotlinHandle.Null);"

/**
 * The guard a generated instance member opens with, as one statement, for a delegate that reads
 * its [owner]'s `_handle` LAZILY (a flow wrapper's collect, `.Value`, `ReplayCache`, ...). The
 * member that built the wrapper checked the owner once; a wrapper that outlives its owner would
 * otherwise pass [TAKE_HANDLE]'s zero sentinel to Kotlin, which dereferences it and ends the
 * process. It goes first in the delegate, before any P/Invoke and before anything is minted (the
 * lazy scope, a collection argument's wire handle).
 */
internal fun disposedOwnerGuard(owner: String): String =
  "if (_handle.IsInvalid) throw new ObjectDisposedException(nameof($owner));"

/**
 * Issue #610: a statement-block [body] (baked with a leading newline, the shape every member body
 * takes) behind [guard], at the body's own first-statement indent. A leading callback
 * `ThrowIfNull` stays ahead of it: argument validation precedes receiver state, the order the
 * listener pairs ship, and neither mints nor crosses.
 */
internal fun guardedBody(body: String, guard: String): String {
  check(body.startsWith("\n")) { "A receiver-guarded body must be a statement block: $body" }
  val lines: List<String> = body.removePrefix("\n").split("\n")
  val validations: Int =
    lines.takeWhile { line -> line.trimStart().startsWith("ArgumentNullException.ThrowIfNull(") }.size
  val indent: String = lines[validations].takeWhile { it == ' ' }
  val guarded: List<String> = lines.take(validations) + "$indent$guard" + lines.drop(validations)
  return "\n" + guarded.joinToString("\n")
}

/**
 * Issue #610: this property with both accessors behind [disposedOwnerGuard] for [owner], the
 * spelling `nameof(...)` binds to at the render site. A planned class property's accessors are
 * always statement blocks (the error slot), so no expression body needs converting.
 */
internal fun CirProperty.withReceiverGuard(owner: String): CirProperty {
  if (!guardsReceiver || isStatic || isAbstract) return this
  check(owner.isNotEmpty()) { "Receiver-guarded property $name has no owner name" }
  val guard: String = disposedOwnerGuard(owner)
  return copy(
    getter = guardedBody(getter, guard),
    setter = setter?.let { body -> guardedBody(body, guard) },
    guardsReceiver = false,
  )
}

/**
 * [call] as a block-bodied lambda body at [indent], behind [guard]: the shape every owner-keyed
 * flow delegate takes. Without a closing separator; the caller appends `,` or `);`.
 */
internal fun guardedLambdaBody(guard: String, call: String, indent: String): String =
  "$indent{\n$indent    $guard\n$indent    return $call;\n$indent}"

/**
 * ADR-071 Alternative 4: the owner-keyed `_compare_and_set` extern beside a property's
 * `_set_value` one: the setter's slot twice (`expect`, `update`), a `bool` result and the same
 * trailing `out IntPtr error`. Hand-rendered like its sibling, so the `[return: MarshalAs]` the
 * 1-byte Kotlin `Boolean` needs is written out here rather than left to [renderDllImport].
 */
private fun StringBuilder.renderStateFlowCompareAndSetPropertyImport(
  libraryName: String,
  nativePrefix: String,
  prop: CirProperty,
  externs: CirExternScope?,
) {
  val write: CirStateFlowWrite = requireNotNull(prop.stateFlowWrite)
  val entryPoint = "${nativePrefix}_compare_and_set_${prop.nativeName}_value"
  val params: List<String> =
    (
      write.relabelled("expect", "expect").parameters +
        write.relabelled("update", "update").parameters
    )
      .map { narrowParameterMarshal(it.nativeType, it.name) }
  appendLine("        [DllImport(\"$libraryName\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$entryPoint\")]")
  appendLine(requireNotNull(narrowReturnMarshal("bool")))
  appendExtern(
    externs, "bool", "Native_CompareAndSet${prop.nativeStem}Value",
    listOf("NugetKotlinHandle handle") + params + "out IntPtr error",
  )
  appendLine()
}

/**
 * ADR-216 (second amendment): [fills] inserted as the first statements of a rendered member, right
 * after its opening brace.
 */
private fun StringBuilder.withOpeningFills(fills: String): String {
  val rendered: String = toString()
  if (fills.isEmpty()) return rendered
  val brace = "\n        {\n"
  val at: Int = rendered.indexOf(brace)
  check(at >= 0) { "A member filling open factory slots renders no opening brace:\n$rendered" }
  val end: Int = at + brace.length
  return rendered.substring(0, end) + fills + rendered.substring(end)
}
