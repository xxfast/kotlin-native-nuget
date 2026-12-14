package io.github.xxfast.kotlin.native.nuget.processor.forward

/**
 * ADR-245 decision 10: the `kotlin-winrt` delegate a [BridgeType.ReturnedLambda] stands for.
 *
 * @param qualifiedName the Kotlin `fun interface`, whose SAM constructor wraps a function.
 * @param csharpType the CsWinRT delegate, `global::` plus the name table's WinRT name.
 */
internal data class WinRTDelegate(val qualifiedName: String, val csharpType: String)

/**
 * ADR-245 decision 10: [this] at a position a delegate crosses at, a parameter, a return or a
 * property of a synchronous member. The classifier answers a delegate as a refusal that carries
 * its lambda handle ([BridgeType.Unsupported.winrtDelegate]), so every other position (a
 * collection, a `Flow`, a `suspend` member, a lambda payload, a receiver) keeps the named skip
 * with nothing to audit; only the three planners that carry it call this.
 */
internal fun BridgeType.winrtDelegateOrSelf(): BridgeType = when (this) {
  is BridgeType.Unsupported -> winrtDelegate ?: this
  is BridgeType.Nullable ->
    (type as? BridgeType.Unsupported)?.winrtDelegate?.let(BridgeType::Nullable) ?: this
  else -> this
}

/** The delegate [this] (possibly nullable) type crosses as, or null for every other type. */
internal fun BridgeType.winrtDelegateOrNull(): BridgeType.ReturnedLambda? =
  (unwrapNullable() as? BridgeType.ReturnedLambda)?.takeIf { lambda -> lambda.delegate != null }

/**
 * Kotlin, out: the function a returned-lambda handle retains for [value]. A delegate hands out its
 * `invoke`, bound to the SAM object, so the handle keeps the delegate alive; a plain lambda is
 * itself.
 */
internal fun BridgeType.kotlinFunctionOf(value: String): String {
  if (winrtDelegateOrNull() == null) return value
  return if (this is BridgeType.Nullable) "($value)?.let { nugetDelegate -> nugetDelegate::invoke }"
  else "($value)::invoke"
}

/**
 * Kotlin, in: the delegate over the function read from a lambda handle, through the `fun
 * interface`'s SAM constructor. The adapter is the only thing that holds the function, so the C#
 * delegate behind it lives exactly as long as whoever keeps the adapter (Kotlin, or WinRT through
 * `kotlin-winrt`'s CCW) does.
 */
internal fun BridgeType.ReturnedLambda.kotlinDelegateOf(function: String): String =
  delegate?.let { delegate -> "${delegate.qualifiedName}($function)" } ?: function

/** Kotlin, in: the function a borrowed lambda handle [pointer] holds, unchecked. */
internal fun kotlinFunctionRead(pointer: String): String =
  "nugetUncheckedCast($pointer.asStableRef<Any>().get())"

/**
 * C#, in: the `NugetKotlinHandle` argument for a delegate-typed [name]. The wrapper's conversion
 * mints a Kotlin function over the delegate's `Invoke` (`NugetManagedLambda.Mint`), whose cleaner
 * owns the C# key; the wrapper itself is a temporary, and releasing it leaves the function to
 * whoever Kotlin gave it to. A non-null position refuses a C# null by name.
 */
internal fun BridgeType.ReturnedLambda.csharpDelegateHandle(
  name: String,
  nullable: Boolean,
  named: String = name,
): String {
  val wrapper: String = lambdaWrapperCsharpType()
  val function: String = lambdaDelegateCsharpType()
  if (nullable) {
    return "($name is null ? NugetKotlinHandle.Null : " +
      "(($wrapper)new $function($name.Invoke!))._handle)"
  }
  val present = "($name ?? throw new ArgumentNullException(nameof($named)))"
  return "(($wrapper)new $function($present.Invoke!))._handle"
}
