package io.github.xxfast.kotlin.native.nuget.processor.forward

import com.google.devtools.ksp.symbol.KSFunctionDeclaration

/**
 * ADR-090 and ADR-095: the number each of [functions] carries on its plan symbol and its export.
 * The first of the namesakes [key] groups keeps the bare name and the n-th further one is `_$n`
 * (n from 2), in declaration order. Every one counts, planned or skipped, so a member that starts
 * to bind never renames another. The suffix composes after `toCName`: `name_2` is never a C
 * reserved word.
 *
 * ADR-246: a namesake that names a `kotlin-winrt` type counts after every one that names none.
 * Only the Windows producer has it, and counted in place it would rename the exports every
 * producer shares (`play` and `play_2` swapped).
 */
internal fun ForwardBridgeTypeClassifier.overloadSuffixes(
  functions: List<KSFunctionDeclaration>,
  key: (KSFunctionDeclaration) -> String = { function -> function.simpleName.asString() },
): Map<KSFunctionDeclaration, String> = functions.groupBy(key).values
  .flatMap { namesakes ->
    namesakes.sharedFirst(this)
      .mapIndexed { index, function -> function to if (index == 0) "" else "_${index + 1}" }
  }
  .toMap()

/**
 * The same numbering for a type's secondary constructors, in their own order: always from `_2`,
 * since the bare `_create` is the primary's whether or not there is one.
 */
internal fun ForwardBridgeTypeClassifier.secondarySuffixes(
  constructors: List<KSFunctionDeclaration>,
): List<String> {
  val numbered: List<KSFunctionDeclaration> = constructors.sharedFirst(this)
  return constructors.map { constructor -> "_${numbered.indexOf(constructor) + 2}" }
}

private fun List<KSFunctionDeclaration>.sharedFirst(
  classifier: ForwardBridgeTypeClassifier,
): List<KSFunctionDeclaration> {
  if (size == 1) return this
  val (winrt: List<KSFunctionDeclaration>, shared: List<KSFunctionDeclaration>) =
    partition { function -> classifier.namesWinRT(function) }
  return shared + winrt
}
