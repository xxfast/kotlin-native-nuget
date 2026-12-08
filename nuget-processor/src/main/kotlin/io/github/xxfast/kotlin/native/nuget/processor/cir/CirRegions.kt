package io.github.xxfast.kotlin.native.nuget.processor.cir

/**
 * ADR-246 decision 3: the region markers every producer of a `kotlin-winrt` module carries, so the
 * plugin's `nugetStageInterop` can tell which regions exist only on the Windows producer and gate
 * them behind `#if WINDOWS10_0_<B>_0_OR_GREATER`. A key is a declaration identity
 * (`decl:<namespace>.<name>`), a namespace (`namespace:<name>`) or a conditional shared helper
 * (`helper:<class>.<member>`); the optional `winrt` tag before the keys gates unconditionally.
 *
 * The renderer always writes them; [withoutRegionMarkers] removes every marker line when
 * `nuget.winrtSuperset` is off, so a module without `kotlin-winrt` gets today's text byte for byte.
 */
internal const val REGION_OPEN: String = "#region knnuget"
internal const val REGION_CLOSE: String = "#endregion knnuget"

internal fun StringBuilder.region(indent: String, key: String, body: StringBuilder.() -> Unit) {
  appendLine("$indent$REGION_OPEN $key")
  body()
  appendLine("$indent$REGION_CLOSE")
}

/** Every line [region] wrote, removed: the remaining text is the unmarked render, exactly. */
internal fun String.withoutRegionMarkers(): String = split('\n')
  .filterNot { line ->
    val text: String = line.trim()
    text.startsWith("$REGION_OPEN ") || text == REGION_CLOSE
  }
  .joinToString("\n")

/**
 * ADR-246: the key of a namespace-level declaration, the same on every producer that emits it. A
 * helper is named by the first type its [rendered] text declares, because one helper kind renders
 * once per shape (one `Func` class per arity).
 */
internal fun regionKey(namespace: String, declaration: CirDeclaration, rendered: String): String {
  fun helper(): String = "helper:$namespace.${declaredName(rendered)}"
  return when (declaration) {
    is CirMarshalHelper -> helper()
    is CirListHelper -> helper()
    is CirBytesHelper -> helper()
    is CirMapHelper -> helper()
    is CirSetHelper -> helper()
    is CirFuncNativeHelper -> helper()
    is CirFuncHelper -> helper()
    is CirSuspendFuncNativeHelper -> helper()
    is CirSuspendFuncHelper -> helper()
    is CirAsyncHelper -> helper()
    is CirScopeHelper -> helper()
    is CirJobHelper -> helper()
    is CirErrorHelper -> helper()
    is CirRuntimeHelper -> helper()
    is CirFlowHelper -> helper()
    is CirStateFlowHandleHelper -> helper()
    is CirCallbackDelegateHelper -> helper()
    is CirSubscriptionHelper -> helper()
    is CirBridgeHelper -> helper()
    is CirStaticClass -> "decl:$namespace.${declaration.name}"
    is CirInterface -> "decl:$namespace.${declaration.name}"
    is CirClass -> "decl:$namespace.${declaration.name}"
    is CirEnum -> "decl:$namespace.${declaration.name}"
    is CirSealedClass -> "decl:$namespace.${declaration.name}"
    is CirObject -> "decl:$namespace.${declaration.name}"
    is CirValueClass -> "decl:$namespace.${declaration.name}"
  }
}

private val DECLARED_TYPE: Regex =
  Regex("""\b(?:class|struct|interface|enum|delegate\s+\S+)\s+([A-Za-z_][A-Za-z0-9_]*)""")

private fun declaredName(rendered: String): String {
  val name: String? = rendered.lineSequence()
    .filterNot { line -> line.trimStart().startsWith("//") || line.trimStart().startsWith("[") }
    .firstNotNullOfOrNull { line -> DECLARED_TYPE.find(line)?.groupValues?.get(1) }
  return checkNotNull(name) { "A rendered helper declares no type: ${rendered.take(200)}" }
}
