package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.forward.forwardCirHandleScope

internal fun StringBuilder.renderObject(obj: CirObject, held: CirBacking? = null) {
  renderDoc(obj.doc, generated = obj.remarks)
  appendLine("    public static class ${obj.name}")
  appendLine("    {")

  obj.methods.forEach { method -> renderMember(method) }
  // A generic abstract class's wrapper (`Trove.Backing<T>`). It is generic, so its externs move
  // onto this non-generic holder (CS7042), the move `renderClass` makes for the class itself.
  if (held != null) {
    val hoisted: HoistedDllImports = hoistDllImports(backingClassBlock(held), obj.name)
    hoisted.imports.forEach { import -> append(import) }
    appendLine()
    append(hoisted.body.trimEnd()).appendLine()
  }
  // ADR-133: an `object` owner nests its declarations exactly as a class owner does.
  renderNestedDeclarations(obj.nestedDeclarations)
  // Every member renderer ends with a separating blank line, which leaves one dangling before the
  // closing brace. Most visible on a `const val`-only object, whose whole body was one line of
  // code and one blank; dropped here so the body ends at its last member.
  dropTrailingBlankLine()

  appendLine("    }")
}

/** Removes one trailing blank line, if the builder ends with one. */
private fun StringBuilder.dropTrailingBlankLine() {
  val separator: String = System.lineSeparator()
  when {
    endsWith(separator + separator) -> setLength(length - separator.length)
    endsWith("\n\n") -> setLength(length - 1)
  }
}

internal fun StringBuilder.renderValueClass(cls: CirValueClass) {
  // ADR-225, ADR-237: a generic struct cannot declare an extern (CS7042), so its members' and box pair's imports move to
  // a sibling `{Name}Native`, the mechanical move `renderClass` makes for a generic class.
  if (cls.typeParameters.isNotEmpty() &&
    (cls.routeMembers.isNotEmpty() || cls.asyncMembers.isNotEmpty() || cls.boxing != null)) {
    val carrier = "${cls.name}Native"
    val body: String = StringBuilder().apply { renderReferenceValueClass(cls) }.toString()
    val hoisted: HoistedDllImports = hoistDllImports(body, carrier)
    appendLine("    internal static class $carrier")
    appendLine("    {")
    hoisted.imports.forEach { import -> append(import) }
    appendLine("    }")
    appendLine()
    append(hoisted.body)
    return
  }
  if (cls.underlyingIsReference) {
    renderReferenceValueClass(cls)
    return
  }

  // ADR-035: hand-written record struct so the primary constructor's `init` runs
  // across the bridge. The underlying is a get-only property assigned from a
  // validating CreateChecked* helper, blocking object-initializer / `with` bypass.
  renderDoc(cls.doc, generated = cls.remarks)
  appendLine("    public readonly record struct ${cls.name}")
  appendLine("    {")
  // ADR-150 amendment: the underlying property is written here rather than projected as a
  // `CirProperty`, so its KDoc rides `underlyingDoc` and is rendered at this one site.
  renderDoc(cls.underlyingDoc, "        ")
  appendLine("        public ${cls.underlyingType} ${cls.underlyingName} { get; }")
  appendLine()

  cls.constructors.forEach { ctor ->
    val paramStr: String = renderValueClassCreateChecked(cls, ctor)
    // ADR-150 amendment: the doc belongs on the public constructor, not on the private
    // `CreateChecked` helper above it, which is the surface a C# caller never sees.
    renderDoc(ctor.doc, "        ")
    appendLine("        public ${cls.name}($paramStr)")
    appendLine("        {")
    appendLine("            ${cls.underlyingName} = ${ctor.body};")
    appendLine("        }")
    appendLine()
  }

  renderValueClassMembers(cls)

  appendLine("    }")
}

// ADR-035: a reference-underlying value class keeps the positional record struct over its
// underlying handle as its primary (a hand-written second `Wrapper(Cat)` would be CS0111, so that
// one stays deferred). Its secondaries run in Kotlin and delegate to that positional constructor,
// rebuilding the handle the export minted: `: this(new Cat(CreateChecked_2(name)))`.
private fun StringBuilder.renderReferenceValueClass(cls: CirValueClass) {
  // ADR-150 amendment: this shape rendered NO class doc at all before (the early return in
  // `renderValueClass` skipped `renderDoc`), so a reference-underlying value class silently lost
  // its `<summary>`. Fixed here, together with the underlying property's only legal spelling.
  renderDoc(cls.recordHeaderDoc(), generated = cls.remarks)
  val typeParameters: String =
    if (cls.typeParameters.isEmpty()) "" else cls.typeParameters.joinToString(", ", "<", ">")
  // ADR-228: `NugetMarshal.Wrap<T>` reaches a generic struct's box through this interface.
  val generic: String =
    if (cls.typeParameters.isNotEmpty() && cls.boxing != null) " : INugetGenericValue" else ""
  val header: String =
    "${cls.name}$typeParameters(${cls.underlyingType} ${cls.underlyingName})$generic"
  appendLine("    public readonly record struct $header")
  appendLine("    {")
  // ADR-240: a bytes or collection payload compares by content.
  cls.contentEquality.forEach { line -> appendLine("        $line") }
  if (cls.contentEquality.isNotEmpty()) appendLine()

  cls.constructors.forEach { ctor ->
    val paramStr: String = renderValueClassCreateChecked(cls, ctor)
    // ADR-150 amendment: only the SECONDARIES reach here. ADR-035 leaves a reference-underlying
    // value class's primary to the positional record header, so its `@constructor` has no
    // constructor surface of its own and stays unrendered.
    renderDoc(ctor.doc, "        ")
    appendLine("        public ${cls.name}($paramStr) : this(${ctor.body})")
    appendLine("        {")
    appendLine("        }")
    appendLine()
  }

  renderValueClassMembers(cls)

  appendLine("    }")
}

/**
 * ADR-150 amendment: the type doc of a reference-underlying value class, with the underlying
 * property's summary folded in as the record header's one `<param>`.
 *
 * That is the ONLY legal spelling for a positional record's property: a `<summary>` cannot attach
 * to it (there is no declaration to attach to), while a `<param name="Underlying">` on the type
 * is accepted and is copied by the compiler onto the type, onto the synthesized constructor and
 * onto the property itself (verified 2026-09-20). The three ways that fails are all fatal under
 * `GeneratedBindingsCheck`: a name that is not the positional parameter is CS1572, a second tag
 * for the same name is CS1571, and tagging none of several positional parameters while tagging
 * one is CS1573. There is exactly one positional parameter here, and the guard below refuses to
 * add a tag the class doc already carries, so none of the three is reachable.
 */
private fun CirValueClass.recordHeaderDoc(): CirDoc? {
  val summary: CirDocText = underlyingDoc?.summary ?: return doc
  if (doc?.params.orEmpty().any { it.name == underlyingName }) return doc
  return (doc ?: CirDoc()).copy(params = listOf(CirDocParam(underlyingName, summary)))
}

/**
 * The import + validating helper shared by both value-class shapes: the wire call, the ADR-033
 * error check, and the underlying it returns. Returns the public parameter list, which the caller
 * repeats on the constructor it renders around this.
 */
private fun StringBuilder.renderValueClassCreateChecked(
  cls: CirValueClass,
  ctor: CirValueClassConstructor,
): String {
  val paramStr: String = ctor.parameters.joinToString(", ") { "${it.type} ${it.name}" }
  val paramNames: String = ctor.parameters.joinToString(", ") { it.nativeArgument }
  // ADR-077: the native call lowers each argument to its wire shape when the projection
  // supplied one ((int)mood for an enum parameter); public and wire coincide otherwise.
  val nativeArgs: String = ctor.nativeArguments?.joinToString(", ") ?: paramNames
  val nativeReturnType: String =
    if (cls.underlyingType.removeSuffix("?") == "string") "IntPtr" else cls.underlyingNativeType
  val suffix: String = ctor.nativeSuffix
  // A nullable value-type underlying returns its has-value flag and writes the value out.
  val valueOut: CirParameter? = ctor.valueOut
  // ADR-234: a `Char?` underlying's value slot is the `ushort` code unit, cast back to `char`.
  val isChar: Boolean = cls.underlyingType == "char?"
  val helperType: String = when {
    valueOut == null -> nativeReturnType
    isChar -> "char?"
    else -> "${valueOut.type}?"
  }
  val call: String = if (valueOut == null) {
    "$nativeReturnType underlying = Native_Create$suffix($nativeArgs, out IntPtr error);"
  } else {
    "bool hasValue = Native_Create$suffix($nativeArgs, ${valueOut.nativeType} ${valueOut.name}, " +
        "out IntPtr error);"
  }
  val returned: String = when {
    valueOut == null -> "underlying"
    isChar -> "hasValue ? (char)${valueOut.name} : null"
    else -> "hasValue ? ${valueOut.name} : null"
  }

  renderDllImport(cls.constructorNativeImport(ctor))
  val core: String = listOf(
    call,
    "if (error != IntPtr.Zero)",
    "{",
    "    throw NugetErrorNative.BuildException(error);",
    "}",
    "NugetErrorNative.ClearManagedFault();",
    "return $returned;",
  ).joinToString("\n") { line -> "            $line" }
  appendLine("        private static $helperType CreateChecked$suffix($paramStr)")
  append("        {")
  // ADR-245 decision 4: the handles the call names are declared before it and released after.
  appendLine(forwardCirHandleScope(ctor.prelude, ctor.cleanup, core))
  appendLine("        }")
  appendLine()
  return paramStr
}

/**
 * ADR-171: the erased-generic crossing, beside `CreateChecked`. The externs are private like every
 * other value-class import; the helpers are `internal` because `NugetMarshal.Boxers` and
 * `Factories` call them from outside the struct. `NugetUnbox` owns the incoming handle, as every
 * other `Factories` entry does, and disposes it whether or not the read succeeds.
 */
private fun StringBuilder.renderValueClassBoxing(cls: CirValueClass) {
  val boxing: CirValueClassBoxing = cls.boxing ?: return
  if (boxing.boxBody != null && boxing.unboxBody != null) {
    renderWireValueClassBoxing(cls, boxing, boxing.unboxBody)
    return
  }
  if (cls.typeParameters.isNotEmpty()) {
    renderGenericValueClassBoxing(cls, boxing)
    return
  }
  val wire: String = boxing.unboxImport.returnType
  renderDllImport(boxing.boxImport)
  renderDllImport(boxing.unboxImport)
  appendLine("        internal static IntPtr NugetBox(${cls.name} ${boxing.boxParameter})")
  appendLine("        {")
  // ADR-242: a value underlying is minted around the box export, the ordinary route's body.
  val boxBody: String? = boxing.boxBody
  if (boxBody != null) appendLine(boxBody) else {
  appendLine(
    "            IntPtr boxed = ${boxing.boxImport.name}(" +
        "${boxing.boxArguments.joinToString(", ")}, out IntPtr error);",
  )
  appendLine("            if (error != IntPtr.Zero)")
  appendLine("            {")
  appendLine("                throw NugetErrorNative.BuildException(error);")
  appendLine("            }")
  appendLine("            NugetErrorNative.ClearManagedFault();")
  appendLine("            return boxed;")
  }
  appendLine("        }")
  appendLine()
  appendLine("        internal static ${cls.name} NugetUnbox(IntPtr boxed)")
  appendLine("            => NugetUnbox(new NugetKotlinHandle(boxed));")
  appendLine()
  appendLine("        internal static ${cls.name} NugetUnbox(NugetKotlinHandle boxed)")
  appendLine("        {")
  appendLine("            $wire nativeResult;")
  // ADR-226: the has-value slot a nullable primitive underlying writes.
  val valueOut: CirParameter? = boxing.unboxValueOut
  if (valueOut != null) appendLine("            ${valueOut.type} ${valueOut.name};")
  val out: String = if (valueOut == null) "" else "out ${valueOut.name}, "
  appendLine("            try")
  appendLine("            {")
  appendLine(
    "                nativeResult = ${boxing.unboxImport.name}(" +
        "boxed.DangerousGetHandle(), ${out}out IntPtr error);",
  )
  appendLine("                if (error != IntPtr.Zero)")
  appendLine("                {")
  appendLine("                    throw NugetErrorNative.BuildException(error);")
  appendLine("                }")
  appendLine("                NugetErrorNative.ClearManagedFault();")
  appendLine("            }")
  appendLine("            finally")
  appendLine("            {")
  appendLine("                boxed.Dispose();")
  appendLine("            }")
  appendLine("            return ${boxing.unboxResult};")
  appendLine("        }")
  appendLine()
}

/**
 * ADR-240: an ADR-235 WIRE struct's pair, each body the ordinary route's own. `NugetUnbox` owns
 * the incoming box and disposes it whether or not the read succeeds.
 */
private fun StringBuilder.renderWireValueClassBoxing(
  cls: CirValueClass,
  boxing: CirValueClassBoxing,
  unboxBody: String,
) {
  renderDllImport(boxing.boxImport)
  renderDllImport(boxing.unboxImport)
  // A generic one (`Bundle<T>`) registers each closed type for erased reads, as ADR-228's pair.
  val generic: Boolean = cls.typeParameters.isNotEmpty()
  val self: String =
    if (generic) "${cls.name}${cls.typeParameters.joinToString(", ", "<", ">")}" else cls.name
  if (generic) renderGenericValueClassRegistration(self)
  appendLine("        internal static IntPtr NugetBox($self ${boxing.boxParameter})")
  appendLine("        {")
  if (generic) appendLine("            NugetRegister();")
  appendLine(requireNotNull(boxing.boxBody))
  appendLine("        }")
  appendLine()
  appendLine("        internal static $self NugetUnbox(IntPtr boxed)")
  appendLine("            => NugetUnbox(new NugetKotlinHandle(boxed));")
  appendLine()
  appendLine("        internal static $self NugetUnbox(NugetKotlinHandle boxedHandle)")
  appendLine("        {")
  appendLine("            IntPtr boxed = boxedHandle.DangerousGetHandle();")
  appendLine("            try")
  appendLine("            {")
  unboxBody.lines().forEach { line -> appendLine("    $line") }
  appendLine("            }")
  appendLine("            finally")
  appendLine("            {")
  appendLine("                boxedHandle.Dispose();")
  appendLine("            }")
  appendLine("        }")
  appendLine()
}

private fun StringBuilder.renderValueClassMembers(cls: CirValueClass) {
  renderValueClassBoxing(cls)
  cls.routeMembers.forEach { member -> renderValueClassRouteMember(cls, member) }
  cls.properties.forEach { prop ->
    renderDllImport(cls.propertyNativeImport(prop))
    renderDoc(prop.doc, "        ", generated = prop.remarks)
    if (prop.getter.isValueClassBlockBody()) {
      appendLine("        public ${prop.type} ${prop.identifier}")
      appendLine("        {")
      appendLine("            get")
      appendLine("            {")
      prop.getter.lines().forEach { line -> appendLine("    $line") }
      appendLine("            }")
      appendLine("        }")
    } else {
      appendLine("        public ${prop.type} ${prop.identifier} => ${prop.getter};")
    }
    appendLine()
  }

  cls.methods.forEach { method ->
    renderDllImport(cls.methodNativeImport(method))
    renderDoc(method.doc, "        ")
    val paramStr: String = method.parameters.joinToString(", ") { it.declaration }
    if (method.body.isValueClassBlockBody()) {
      appendLine("        public ${method.returnType} ${method.identifier}($paramStr)")
      appendLine("        {")
      appendLine(method.body)
      appendLine("        }")
    } else if (method.returnType == "void") {
      appendLine("        public void ${method.identifier}($paramStr) => ${method.body};")
    } else {
      appendLine("        public ${method.returnType} ${method.identifier}($paramStr) => ${method.body};")
    }
    appendLine()
  }
  // ADR-229: the static suspend route's members, rendered as any class's async members are.
  cls.asyncMembers.forEach { member -> renderMember(member) }
}

/**
 * ADR-225: an ordinary-route member of the struct, after its extern. A method renders through the
 * shared [renderMethod]; a property wraps the same block body in a getter; a secondary constructor
 * is its private static `CreateChecked_N` helper plus the public constructor chaining through it.
 */
private fun StringBuilder.renderValueClassRouteMember(
  cls: CirValueClass,
  member: CirValueClassRouteMember,
) {
  renderDllImport(member.import)
  val method: CirMethod = member.method
  when (member.kind) {
    CirValueClassRouteKind.METHOD -> renderMethod(method, cls.name)
    CirValueClassRouteKind.PROPERTY -> {
      renderDoc(method.doc, "        ")
      appendLine("        public ${method.returnType} ${method.identifier}")
      appendLine("        {")
      appendLine("            get")
      append("            {")
      method.body.lines().forEach { line -> appendLine(if (line.isBlank()) line else "    $line") }
      appendLine("            }")
      appendLine("        }")
      appendLine()
    }

    CirValueClassRouteKind.CONSTRUCTOR -> {
      // Rendered here, not through [renderMethod]: its static-only `<T>` fallback would declare a
      // second `T` on the helper (CS0693) that the constructor initializer cannot infer.
      val parameters: String = method.parameters.joinToString(", ") { it.declaration }
      appendLine("        private static ${method.returnType} ${method.name}($parameters)")
      appendLine("        {${method.body}")
      appendLine("        }")
      appendLine()
      val arguments: String = method.parameters.joinToString(", ") { it.name }
      renderDoc(member.doc, "        ")
      appendLine("        public ${cls.name}($parameters) : this(${method.name}($arguments))")
      appendLine("        {")
      appendLine("        }")
      appendLine()
    }
  }
}

/**
 * A value-class member body is one expression, except when the native result has to be held in a
 * local to be tested and then read (`ForwardCirPlanProjection.valueClassMemberExpression`): those
 * are statement lines at method-body indentation, rendered as a block.
 */
private fun String.isValueClassBlockBody(): Boolean = '\n' in this

/**
 * ADR-228: a generic value class's one box/unbox pair, shared by every instantiation because
 * Kotlin boxes them all as one runtime class. `NugetRegister` fills ADR-199's per-closed-type
 * `NugetFactory` slot for this instantiation and its nullable, so an erased read finds it: the
 * static constructor and `NugetBox` cover a C#-made value, and every generated member that hands
 * one out at an erased position calls it first, for a Kotlin-made value C# never constructed.
 */
private fun StringBuilder.renderGenericValueClassRegistration(self: String) {
  val name: String = self.substringBefore('<')
  appendLine("        static $name() => NugetRegister();")
  appendLine()
  appendLine("        internal static void NugetRegister()")
  appendLine("        {")
  appendLine("            NugetFactory<$self>.Create ??= static handle => NugetUnbox(handle);")
  appendLine("            NugetFactory<$self?>.Create ??= static handle => NugetUnbox(handle);")
  appendLine("        }")
  appendLine()
  appendLine("        IntPtr INugetGenericValue.NugetBox() => NugetBox(this);")
  appendLine()
}

private fun StringBuilder.renderGenericValueClassBoxing(
  cls: CirValueClass,
  boxing: CirValueClassBoxing,
) {
  val generic: Boolean = cls.typeParameters.isNotEmpty()
  val self: String =
    if (generic) "${cls.name}${cls.typeParameters.joinToString(", ", "<", ">")}" else cls.name
  val wire: String = boxing.unboxImport.returnType
  renderDllImport(boxing.boxImport)
  renderDllImport(boxing.unboxImport)
  // A non-generic one (a nullable primitive underlying) keeps ADR-171's `Boxers` and `Factories`.
  if (generic) renderGenericValueClassRegistration(self)
  appendLine("        internal static IntPtr NugetBox($self ${boxing.boxParameter})")
  appendLine("        {")
  if (generic) appendLine("            NugetRegister();")
  val own: String? = boxing.ownUnderlying
  val indent: String = if (own == null) "            " else "                "
  if (own != null) {
    appendLine(
      "            IntPtr inner = NugetMarshal.Wrap<$own>(" +
          "${boxing.boxParameter}.${cls.underlyingName}, out bool owned);",
    )
    appendLine("            try")
    appendLine("            {")
  }
  val arguments: String = if (own == null) boxing.boxArguments.joinToString(", ") else "inner"
  appendLine("${indent}IntPtr boxed = ${boxing.boxImport.name}($arguments, out IntPtr error);")
  appendLine("${indent}if (error != IntPtr.Zero)")
  appendLine("$indent{")
  appendLine("$indent    throw NugetErrorNative.BuildException(error);")
  appendLine("$indent}")
  appendLine("${indent}NugetErrorNative.ClearManagedFault();")
  appendLine("${indent}return boxed;")
  if (own != null) {
    appendLine("            }")
    appendLine("            finally")
    appendLine("            {")
    appendLine("                if (owned && inner != IntPtr.Zero) NugetMarshal.Dispose(inner);")
    appendLine("            }")
  }
  appendLine("        }")
  appendLine()
  appendLine("        internal static $self NugetUnbox(IntPtr boxed)")
  appendLine("            => NugetUnbox(new NugetKotlinHandle(boxed));")
  appendLine()
  appendLine("        internal static $self NugetUnbox(NugetKotlinHandle boxed)")
  appendLine("        {")
  appendLine("            $wire nativeResult;")
  appendLine("            try")
  appendLine("            {")
  appendLine(
    "                nativeResult = ${boxing.unboxImport.name}(" +
        "boxed.DangerousGetHandle(), out IntPtr error);",
  )
  appendLine("                if (error != IntPtr.Zero)")
  appendLine("                {")
  appendLine("                    throw NugetErrorNative.BuildException(error);")
  appendLine("                }")
  appendLine("                NugetErrorNative.ClearManagedFault();")
  appendLine("            }")
  appendLine("            finally")
  appendLine("            {")
  appendLine("                boxed.Dispose();")
  appendLine("            }")
  appendLine("            return ${boxing.unboxResult};")
  appendLine("        }")
  appendLine()
}
