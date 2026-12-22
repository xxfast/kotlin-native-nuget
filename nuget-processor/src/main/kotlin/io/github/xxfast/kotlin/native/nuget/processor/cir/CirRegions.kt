package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.asCSymbol

/**
 * ADR-246 decision 3: the region markers every producer of a `kotlin-winrt` module carries, so the
 * plugin's `nugetStageInterop` can tell which regions exist only on the Windows producer and gate
 * them behind `#if WINDOWS10_0_<B>_0_OR_GREATER`. A key is a declaration identity
 * (`decl:<namespace>.<name>`), a namespace (`namespace:<name>`) or a conditional shared helper
 * (`helper:<class>.<member>`); the optional `winrt` tag before the keys gates unconditionally, and
 * an `abi:<symbol>` word names an export the region owns without importing it (ADR-043). A
 * `#region knnuget else` region right after a marked one is its fallback arm: what a producer
 * without the region renders in its place.
 *
 * The renderer always writes them; [withoutRegionMarkers] removes every marker line and every
 * fallback arm when `nuget.winrtSuperset` is off, so a module without `kotlin-winrt` gets today's
 * text byte for byte.
 */
internal const val REGION_OPEN: String = "#region knnuget"
internal const val REGION_ELSE: String = "#region knnuget else"
internal const val REGION_CLOSE: String = "#endregion knnuget"

// A key is one marker word: a closed generic's `", "` would split it into bogus keys.
private fun markerWord(word: String): String = word.filterNot { it.isWhitespace() }

internal fun StringBuilder.region(
  indent: String,
  key: String,
  owns: List<String> = emptyList(),
  // ADR-246 rule (a): the region names a WinRT type, so it only compiles where the projection does.
  winrt: Boolean = false,
  body: StringBuilder.() -> Unit,
) {
  appendLine(regionOpen(indent, key, owns, winrt))
  body()
  appendLine("$indent$REGION_CLOSE")
}

/** The `#region knnuget` line [region] opens with: the `winrt` tag first, then `abi:` words. */
internal fun regionOpen(
  indent: String,
  key: String,
  owns: List<String> = emptyList(),
  winrt: Boolean = false,
): String {
  val tag: String = if (winrt) " $REGION_WINRT_TAG" else ""
  val tags: String = owns.joinToString("") { " abi:${markerWord(it)}" }
  return "$indent$REGION_OPEN$tag$tags ${markerWord(key)}"
}

internal const val REGION_WINRT_TAG: String = "winrt"

/**
 * ADR-246: [primary] under [key] when [condition] holds, else [fallback]. With the condition, the
 * fallback renders too, as the region's `else` arm, so a gated [primary] still leaves the
 * fallback on a consumer without the gate; [withoutRegionMarkers] drops that arm again.
 */
internal fun StringBuilder.regionOrElse(
  indent: String,
  key: String,
  condition: Boolean,
  primary: StringBuilder.() -> Unit,
  fallback: StringBuilder.() -> Unit,
) {
  if (!condition) {
    fallback()
    return
  }
  region(indent, key, body = primary)
  appendLine("$indent$REGION_ELSE")
  fallback()
  appendLine("$indent$REGION_CLOSE")
}

/** Every line [region] wrote and every fallback arm removed: the unmarked render, exactly. */
internal fun String.withoutRegionMarkers(): String {
  val kept = mutableListOf<String>()
  var fallbackDepth = 0
  split('\n').forEach { line ->
    val text: String = line.trim()
    val open: Boolean = text.startsWith("$REGION_OPEN ")
    if (fallbackDepth > 0) {
      if (open) fallbackDepth++
      if (text == REGION_CLOSE) fallbackDepth--
      return@forEach
    }
    if (text == REGION_ELSE) {
      fallbackDepth = 1
      return@forEach
    }
    if (open || text == REGION_CLOSE) return@forEach
    kept += line
  }
  return kept.joinToString("\n")
}

/**
 * ADR-246: the key of a namespace-level declaration, the same on every producer that emits it. A
 * helper is keyed by its model kind, never its rendered text, so the key cannot vary with content
 * and rendering never fails on a module without `kotlin-winrt`. A generic type carries its arity,
 * as C# names it (`Foo`1`), so `Foo<T>` and its non-generic ADR-196 holder `Foo` never share one.
 */
internal fun regionKey(namespace: String, declaration: CirDeclaration): String {
  fun helper(): String = "helper:$namespace.${declaration::class.simpleName}"
  fun decl(name: String, arity: Int): String =
    "decl:$namespace.$name" + (if (arity > 0) "`$arity" else "")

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
    is CirStaticClass -> decl(declaration.name, 0)
    is CirInterface -> decl(declaration.name, declaration.typeParameters.size)
    is CirClass -> decl(declaration.name, declaration.typeParameters.size)
    is CirEnum -> decl(declaration.name, 0)
    is CirSealedClass -> decl(declaration.name, declaration.typeParameters.size)
    is CirObject -> decl(declaration.name, 0)
    is CirValueClass -> decl(declaration.name, declaration.typeParameters.size)
  }
}

/**
 * The namespace of a [regionKey] for a declaration nested in another, whose own path is not known
 * where it renders: [inside] puts the owner's in its place, one level at a time.
 */
internal const val NESTED: String = "@"

/** The [regionKey] of a sealed arm, nested in its base's. */
internal fun CirSealedSubclass.regionKey(): String =
  "decl:$NESTED.$name" + (if (typeParameters.isEmpty()) "" else "`${typeParameters.size}")

/** One arm's [rendered] block in its own region, so a producer may have the base without it. */
internal fun StringBuilder.armRegion(
  indent: String,
  arm: CirSealedSubclass,
  rendered: String,
) {
  val key: String = arm.regionKey()
  region(indent, key, listOf(disposal(arm.nativePrefix))) { append(rendered.inside(key)) }
}

/** This rendered text with every nested region named inside [owner] (`decl:Interop.Deck`). */
internal fun String.inside(owner: String): String =
  replace(" decl:$NESTED.", " ${owner.substringBefore('`')}.")

/**
 * ADR-246 and ADR-043: the `_dispose` export a declaration's region owns. The Kotlin side exports
 * one per type while the C# may release the handle through the shared `nuget_dispose` and never
 * import it, so the marker names it for the gate. A nested type and a sealed arm have a region of
 * their own, so the other producer may have the owner without them.
 */
internal fun regionOwns(declaration: CirDeclaration): List<String> = when (declaration) {
  is CirClass -> listOf(disposal(declaration.nativePrefix))
  is CirValueClass -> listOf(disposal(declaration.nativePrefix))
  is CirEnum -> listOf(disposal(declaration.nativePrefix))
  is CirObject -> listOf(disposal(declaration.nativePrefix))
  is CirSealedClass -> listOf(disposal(declaration.nativePrefix))
  is CirInterface -> emptyList()
  is CirStaticClass, is CirMarshalHelper, is CirListHelper, is CirBytesHelper, is CirMapHelper,
  is CirSetHelper, is CirFuncNativeHelper, is CirFuncHelper, is CirSuspendFuncNativeHelper,
  is CirSuspendFuncHelper, is CirAsyncHelper, is CirScopeHelper, is CirJobHelper, is CirErrorHelper,
  is CirRuntimeHelper, is CirFlowHelper, is CirStateFlowHandleHelper, is CirCallbackDelegateHelper,
  is CirSubscriptionHelper, is CirBridgeHelper -> emptyList()
}

// Spelled as the `@CName` the export carries (ADR-117), not as a marker word.
internal fun disposal(nativePrefix: String): String = "${nativePrefix}_dispose".asCSymbol()
