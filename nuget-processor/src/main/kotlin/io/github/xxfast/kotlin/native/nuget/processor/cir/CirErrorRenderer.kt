package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract

// ADR-246: the `BuildException`/`BuildCauses` lines that exist only with an exported exception
// class.
private const val EXPORTS_KEY: String = "helper:NugetErrorNative.exports"

/** ADR-177: how the Kotlin side decides a throwable belongs to a [KotlinExceptionRow]. */
internal enum class KotlinExceptionMatch {
  /** `t is T`: the row's class and every subclass. */
  IS,

  /** `t::class.qualifiedName == T`: the class is `internal` in the stdlib, `is` cannot name it. */
  NAME,
}

/**
 * ADR-177: one row of the Kotlin-exception to C#-exception table. [optional] rows name a class
 * outside the stdlib: the processor adds them to the generated `nugetMappedType` only when KSP
 * resolves that class on the compile classpath; the rest are `nuget-runtime`'s
 * `nugetStdlibMappedType`, in the same order.
 */
internal data class KotlinExceptionRow(
  val kotlinType: String,
  val csharpType: String,
  val match: KotlinExceptionMatch = KotlinExceptionMatch.IS,
  val optional: Boolean = false,
)

/**
 * ADR-150 / ADR-177: the Kotlin-exception to C#-exception table, shared by the generated
 * `nugetMappedType` classifier and the `<exception cref>` an author's `@throws` becomes. ADR-203:
 * the C# half of the table is the shared contract's `KotlinException.CreateMapped` switch, which a
 * processor test pins to these rows, so the documented exception is always the one the consumer
 * actually catches. Order is the Kotlin side's match order, most specific first (NFE before IAE,
 * CancellationException before ISE, its Kotlin/Native superclass). Anything absent is a
 * `KotlinException`.
 */
internal val KOTLIN_EXCEPTION_TYPES: List<KotlinExceptionRow> = listOf(
  KotlinExceptionRow("kotlinx.io.IOException", "KotlinIOException", optional = true),
  KotlinExceptionRow("kotlin.NumberFormatException", "KotlinFormatException"),
  KotlinExceptionRow("kotlin.IllegalArgumentException", "KotlinArgumentException"),
  KotlinExceptionRow(
    "kotlin.coroutines.cancellation.CancellationException",
    "KotlinOperationCanceledException",
  ),
  KotlinExceptionRow("kotlin.IllegalStateException", "KotlinInvalidOperationException"),
  KotlinExceptionRow("kotlin.NoSuchElementException", "KotlinInvalidOperationException"),
  KotlinExceptionRow("kotlin.ConcurrentModificationException", "KotlinInvalidOperationException"),
  KotlinExceptionRow("kotlin.UnsupportedOperationException", "KotlinNotSupportedException"),
  KotlinExceptionRow("kotlin.ClassCastException", "KotlinInvalidCastException"),
  KotlinExceptionRow("kotlin.ArithmeticException", "KotlinArithmeticException"),
  KotlinExceptionRow("kotlin.NullPointerException", "KotlinNullReferenceException"),
  KotlinExceptionRow(
    "kotlin.NoWhenBranchMatchedException",
    "KotlinInvalidOperationException",
    match = KotlinExceptionMatch.NAME,
  ),
)

/**
 * ADR-161: the one type a forward callback's managed failure arrives as on the Kotlin side,
 * declared in `nuget-runtime`. Pinned here because the C# half has to recognise it by name when
 * it decides whether the escaping Kotlin error is the managed exception or an author's wrapper
 * around it.
 */
internal const val NUGET_MANAGED_EXCEPTION_TYPE: String =
  "io.github.xxfast.kotlin.native.nuget.runtime.NugetManagedException"

/**
 * The Kotlin type a cancelled C# callback arrives as (ADR-161 `kind == 1`), with the
 * [NUGET_MANAGED_EXCEPTION_TYPE] as its direct cause.
 */
internal const val KOTLIN_CANCELLATION_TYPE: String =
  "kotlin.coroutines.cancellation.CancellationException"

internal fun StringBuilder.renderErrorHelper(helper: CirErrorHelper) {
  // ADR-241: what a generated exception type's immutable base is built from.
  if (helper.envelopeEntry != null) region("    ", "helper:NugetErrorSnapshot") {
    appendLine(
      "    internal readonly record struct NugetErrorSnapshot(" +
        "string KotlinType, string Message, string KotlinStackTrace, Exception? Inner);",
    )
    appendLine()
  }
  appendLine("    internal static class NugetErrorNative")
  appendLine("    {")
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_type\")]")
  appendLine("        private static extern IntPtr Native_type(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_message\")]")
  appendLine("        private static extern IntPtr Native_message(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_stacktrace\")]")
  appendLine("        private static extern IntPtr Native_stacktrace(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_cause_count\")]")
  appendLine("        private static extern int Native_causeCount(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_cause_type\")]")
  appendLine("        private static extern IntPtr Native_causeType(IntPtr handle, int index);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_cause_message\")]")
  appendLine("        private static extern IntPtr Native_causeMessage(IntPtr handle, int index);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_cause_stacktrace\")]")
  appendLine("        private static extern IntPtr Native_causeStackTrace(IntPtr handle, int index);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_cause_mapped_type\")]")
  appendLine("        private static extern IntPtr Native_causeMappedType(IntPtr handle, int index);")
  appendLine()
  appendLine("        internal static string Type(IntPtr handle) => Marshal.PtrToStringUTF8(Native_type(handle))!;")
  appendLine("        internal static string Message(IntPtr handle) => Marshal.PtrToStringUTF8(Native_message(handle))!;")
  appendLine("        internal static string StackTrace(IntPtr handle) => Marshal.PtrToStringUTF8(Native_stacktrace(handle))!;")
  appendLine("        internal static int CauseCount(IntPtr handle) => Native_causeCount(handle);")
  appendLine("        internal static string CauseType(IntPtr handle, int index) => Marshal.PtrToStringUTF8(Native_causeType(handle, index))!;")
  appendLine("        internal static string CauseMessage(IntPtr handle, int index) => Marshal.PtrToStringUTF8(Native_causeMessage(handle, index))!;")
  appendLine("        internal static string CauseStackTrace(IntPtr handle, int index) => Marshal.PtrToStringUTF8(Native_causeStackTrace(handle, index))!;")
  appendLine("        internal static string CauseMappedType(IntPtr handle, int index) => Marshal.PtrToStringUTF8(Native_causeMappedType(handle, index))!;")
  appendLine()
  // ADR-161: the C# half of the forward callback error channel. It lives here rather than in the
  // `NugetThunks` partial because `NugetErrorNative` is emitted unconditionally, while the thunk
  // block is gated on a callback helper: `BuildException` below has to be able to name the stash
  // even in a library that has no callbacks at all.
  //
  // `CreateManagedError` PUSHES a Kotlin-owned holder instead of reading a `GCHandle` back through
  // registered accessors (the recorded deviation from ADR-104's convergence note): a forward-only
  // library has no init-time registration step to hang accessors off, and the push costs one
  // P/Invoke and no new state. The trailing-slot shape and the single `NugetManagedException`
  // type, which are ADR-104's two stated convergence points, are unchanged.
  appendLine(
    "        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, " +
        "EntryPoint = \"nuget_managed_error_create\")]"
  )
  appendLine("        private static extern IntPtr Native_managedErrorCreate(")
  appendLine("            [MarshalAs(UnmanagedType.LPUTF8Str)] string type,")
  appendLine("            [MarshalAs(UnmanagedType.LPUTF8Str)] string message,")
  appendLine("            int kind);")
  appendLine()
  // The stash is what lets an escaping managed exception reach its C# caller as ITSELF rather than
  // as a `KotlinException` wrapper. `BuildException` only takes it when the escaping Kotlin error
  // IS the managed-exception type AND the message matches exactly, so a stash left behind by a
  // callback whose throw Kotlin caught cannot be mistaken for a fresh one, and a Kotlin author who
  // wraps the exception in their own type keeps their wrapper (the discriminating cell).
  appendLine("        [ThreadStatic] private static Exception? _lastManagedFault;")
  appendLine()
  appendLine("        internal static IntPtr CreateManagedError(Exception ex)")
  appendLine("        {")
  appendLine("            _lastManagedFault = ex;")
  // ADR-153's `kind == 1` mapping, mirrored forward: a cancelled C# callback cancels the Kotlin
  // coroutine that invoked it rather than failing it. Deliberately not covered by a cell.
  appendLine("            int kind = ex is OperationCanceledException ? 1 : 0;")
  appendLine("            return Native_managedErrorCreate(")
  appendLine("                ex.GetType().FullName ?? \"System.Exception\",")
  appendLine("                ex.Message ?? string.Empty,")
  appendLine("                kind);")
  appendLine("        }")
  appendLine()
  appendLine("        private const string ManagedExceptionType =")
  appendLine("            \"$NUGET_MANAGED_EXCEPTION_TYPE\";")
  appendLine()
  appendLine(
    "        private static Exception? TakeOriginalManagedFault(string kotlinType, " +
        "string message)"
  )
  appendLine("        {")
  appendLine("            if (kotlinType != ManagedExceptionType) return null;")
  appendLine("            Exception? fault = _lastManagedFault;")
  appendLine("            if (fault == null) return null;")
  appendLine("            string expected = (fault.GetType().FullName ?? \"System.Exception\")")
  appendLine("                + \": \" + (fault.Message ?? string.Empty);")
  appendLine("            if (expected != message) return null;")
  appendLine("            _lastManagedFault = null;")
  appendLine("            return fault;")
  appendLine("        }")
  appendLine()
  appendLine("        private const string CancellationType =")
  appendLine("            \"$KOTLIN_CANCELLATION_TYPE\";")
  appendLine()
  // A cancelled C# callback reaches Kotlin as `CancellationException` whose direct cause is the
  // managed exception, so the escaping type is never the managed one and the branch above cannot
  // match it. The cause chain the Kotlin side carries decides; the stash only supplies the
  // instance, and only when it IS a cancellation: a Kotlin author who turned an ordinary managed
  // fault into a `CancellationException` keeps their cancellation. When an intermediate successful
  // crossing already cleared the stash, the two framework types are rebuilt from the carried name;
  // anything else (a user subclass the bridge cannot construct without reflection) keeps the
  // ordinary mapping, whose `KotlinOperationCanceledException` is still an
  // `OperationCanceledException`.
  appendLine("        private static Exception? TakeOriginalCancellation(string message)")
  appendLine("        {")
  appendLine("            Exception? fault = TakeOriginalManagedFault(ManagedExceptionType, message);")
  appendLine("            if (fault != null) return fault is OperationCanceledException ? fault : null;")
  appendLine("            int split = message.IndexOf(\": \", StringComparison.Ordinal);")
  appendLine("            if (split < 0) return null;")
  appendLine("            string managedType = message.Substring(0, split);")
  appendLine("            string managedMessage = message.Substring(split + 2);")
  appendLine("            return managedType switch")
  appendLine("            {")
  appendLine("                \"System.Threading.Tasks.TaskCanceledException\" =>")
  appendLine("                    new System.Threading.Tasks.TaskCanceledException(managedMessage),")
  appendLine("                \"System.OperationCanceledException\" => new OperationCanceledException(managedMessage),")
  appendLine("                _ => null,")
  appendLine("            };")
  appendLine("        }")
  appendLine()
  // ADR-129 amendment: `caller` is filled by the compiler at every generated call site, so the
  // forward error trace names the C# member without any call site changing. Spelled fully
  // qualified for the same reason `CirRuntimeRenderer` spells `ModuleInitializer` that way.
  appendLine(
    "        internal static Exception BuildException(IntPtr errorPtr, " +
        "[System.Runtime.CompilerServices.CallerMemberName] string caller = \"\")"
  )
  appendLine("        {")
  appendLine("            int causeCount = CauseCount(errorPtr);")
  val exports: Boolean = helper.exported.isNotEmpty()
  appendLine("            Exception? inner = BuildCauses(errorPtr, causeCount);")
  appendLine("            string kotlinType = Type(errorPtr);")
  appendLine("            string msg = Message(errorPtr);")
  appendLine("            string stackTrace = StackTrace(errorPtr);")
  appendLine("            string mappedType = CauseMappedType(errorPtr, 0);")
  appendLine("            bool cancelledCallback = causeCount >= 2 && kotlinType == CancellationType")
  appendLine("                && CauseType(errorPtr, 1) == ManagedExceptionType")
  appendLine("                && CauseMessage(errorPtr, 1) == msg;")
  // ADR-241: an exported top node is built from this one envelope read, over the cause chain just
  // built, and its handle is minted before the envelope is released.
  if (exports) region("            ", EXPORTS_KEY) {
    appendLine("            Exception? exported = MapExported(errorPtr, 0, mappedType, kotlinType, msg, stackTrace, inner);")
  }
  appendLine("            NugetMarshal.Dispose(errorPtr);")
  // ADR-161: when the escaping Kotlin error IS the managed exception this process threw a moment
  // ago inside a callback thunk, the C# caller gets the ORIGINAL exception back, so
  // `Assert.Throws<InvalidOperationException>` works on `cat.DescribeWith(_ => throw ...)`.
  // Anything else, including a Kotlin author's own wrapper around it, keeps the ordinary mapping.
  appendLine("            Exception? original = cancelledCallback")
  appendLine("                ? TakeOriginalCancellation(msg)")
  appendLine("                : TakeOriginalManagedFault(kotlinType, msg);")
  appendLine("            if (original != null)")
  appendLine("            {")
  if (exports) region("                ", EXPORTS_KEY) {
    appendLine("                (exported as IDisposable)?.Dispose();")
  }
  appendLine("                NugetRuntime.TraceError(caller, kotlinType, mappedType, msg, original);")
  appendLine("                return original;")
  appendLine("            }")
  // ADR-245 decision 7: an HRESULT key builds the exception CsWinRT would, ahead of the rows, over
  // the cause chain. An exported class's key is its FQN, never an HRESULT key, so `exported` is
  // null on this path.
  if (helper.hresults) {
    appendLine("            Exception? hresult = MapHResult(mappedType, kotlinType, msg, stackTrace, inner);")
    appendLine("            if (hresult != null)")
    appendLine("            {")
    appendLine("                NugetRuntime.TraceError(caller, kotlinType, mappedType, msg, hresult);")
    appendLine("                return hresult;")
    appendLine("            }")
  }
  // ADR-177 / ADR-203: keyed on the row the Kotlin side matched with `is`, not the concrete
  // class, so a subclass of a row maps to that row. The switch is the shared contract's
  // `KotlinException.CreateMapped`, whose rows a processor test pins to KOTLIN_EXCEPTION_TYPES.
  val mapped = "global::Kotlin.Native.Interop.KotlinException.CreateMapped(kotlinType, mappedType, msg, stackTrace, inner)"
  regionOrElse(
    "            ",
    EXPORTS_KEY,
    exports,
    primary = { appendLine("            Exception built = exported ?? $mapped;") },
    fallback = { appendLine("            Exception built = $mapped;") },
  )
  appendLine("            NugetRuntime.TraceError(caller, kotlinType, mappedType, msg, built);")
  appendLine("            return built;")
  appendLine("        }")
  appendLine()
  // ADR-203: the one mapper lives in the shared contract; the reverse shim calls the same one.
  // ADR-241: a cause the Kotlin side classified as one of this library's exported classes is
  // constructed as that class's C# type first, over the chain built below it, so no exported
  // instance built for a deeper node is dropped.
  appendLine("        private static Exception? BuildCauses(IntPtr errorPtr, int causeCount)")
  appendLine("        {")
  appendLine("            Exception? inner = null;")
  appendLine("            for (int i = causeCount - 1; i >= 1; i--)")
  appendLine("            {")
  appendLine("                string causeType = CauseType(errorPtr, i);")
  appendLine("                string causeMsg = CauseMessage(errorPtr, i);")
  appendLine("                string causeStack = CauseStackTrace(errorPtr, i);")
  appendLine("                string causeMapped = CauseMappedType(errorPtr, i);")
  // ADR-245 decision 7: a cause with an HRESULT key too, over the chain below it.
  if (helper.hresults) {
    appendLine(
      "                Exception? causeHResult = MapHResult(causeMapped, causeType, causeMsg, causeStack, inner);",
    )
    appendLine("                if (causeHResult != null)")
    appendLine("                {")
    appendLine("                    inner = causeHResult;")
    appendLine("                    continue;")
    appendLine("                }")
  }
  val causeMapped = "global::Kotlin.Native.Interop.KotlinException.CreateMapped(causeType, causeMapped, causeMsg, causeStack, inner)"
  regionOrElse(
    "                ",
    EXPORTS_KEY,
    exports,
    primary = {
      appendLine(
        "                inner = MapExported(errorPtr, i, causeMapped, causeType, causeMsg, causeStack, inner) ?? $causeMapped;",
      )
    },
    fallback = { appendLine("                inner = $causeMapped;") },
  )
  appendLine("            }")
  appendLine("            return inner;")
  appendLine("        }")
  appendLine()
  if (helper.hresults) renderHResultMapping()
  if (helper.envelopeEntry != null) region("        ", "helper:NugetErrorNative.exported") {
    renderExportedExceptionMapping(helper)
  }
  appendLine(
    "        internal static T Check<T>(T result, IntPtr error, " +
        "[System.Runtime.CompilerServices.CallerMemberName] string caller = \"\")"
  )
  appendLine("        {")
  // The caller is forwarded explicitly: left to the attribute, every `Check` site reports "Check".
  appendLine("            if (error != IntPtr.Zero) throw BuildException(error, caller);")
  appendLine("            ClearManagedFault();")
  appendLine("            return result;")
  appendLine("        }")
  appendLine()
  // The success arm of every synchronous crossing calls this once the export returned without an
  // error, so a stash set by a callback whose throw Kotlin caught never outlives the crossing that
  // set it. The error arm keeps consuming it through `TakeOriginalManagedFault` as before.
  appendLine("        internal static void ClearManagedFault() => _lastManagedFault = null;")
  appendLine("    }")
  appendLine()
}

internal fun StringBuilder.renderSyncErrorCheckMethod(
  method: CirMethod,
  className: String = "",
  // Issue #610: the disposed-receiver guard the body opens with, for a `_handle` receiver.
  guard: String? = null,
) {
  val visibility: String =
    method.memberHead(if (method.visibility == CirVisibility.PRIVATE) "private" else "public")
  val static: String = if (method.isStatic) "static " else ""
  val override: String = if (method.isOverride) "override " else if (method.isVirtual) "virtual " else ""
  val paramStr: String = method.parameters.mapIndexed { index, param ->
    if (method.isExtension && index == 0) "this ${param.declaration}"
    else param.declaration
  }.joinToString(", ")

  // For static methods (top-level functions), nativeName is the full native function name.
  // For instance methods (class methods), the extern name is whatever `resolvedExternName` says,
  // the one rule `methodNativeImport` mints the `[DllImport]` from.
  val nativeFuncName: String =
    if (method.isStatic) method.nativeName else method.resolvedExternName

  // When a parameter's native type differs from its public type (e.g. enum -> int), cast it. A
  // parameter that carries its own native argument (a non-null `string`, read through its null
  // guard) passes that instead.
  val nativeArgList: String = method.parameters.joinToString(", ") { param ->
    param.nativeArgumentExpression
      ?: if (param.nativeType != param.type) "(${param.nativeType})${param.name}" else param.name
  }

  val nativeCallArgs: String = when {
    nativeArgList.isEmpty() && !method.isStatic -> "_handle, out IntPtr error"
    nativeArgList.isEmpty() -> "out IntPtr error"
    !method.isStatic -> "_handle, $nativeArgList, out IntPtr error"
    else -> "$nativeArgList, out IntPtr error"
  }

  val isVoid: Boolean = method.returnType == "void"
  val isString: Boolean = method.returnType == "string"
  val nativeReturnType: String = method.nativeReturnType

  // ADR-197: a member's own type parameters, when it declares any.
  val generic: String = method.typeParameterList()
  val where: String = method.whereClauses()
  appendLine(
    "        $visibility ${static}${override}${method.returnType} " +
        "${method.explicitName}$generic($paramStr)$where"
  )
  appendLine("        {")
  if (guard != null) appendLine("            $guard")

  when {
    isVoid -> appendLine("            ${nativeFuncName}($nativeCallArgs);")
    isString -> appendLine("            IntPtr nativeResult = ${nativeFuncName}($nativeCallArgs);")
    else -> appendLine("            $nativeReturnType result = ${nativeFuncName}($nativeCallArgs);")
  }

  appendLine("            if (error != IntPtr.Zero)")
  appendLine("            {")
  appendLine("                throw NugetErrorNative.BuildException(error);")
  appendLine("            }")
  appendLine("            NugetErrorNative.ClearManagedFault();")

  when {
    !isVoid && isString -> appendLine("            return Marshal.PtrToStringUTF8(nativeResult)!;")
    !isVoid && nativeReturnType != method.returnType ->
      appendLine("            return (${method.returnType})result;")

    !isVoid -> appendLine("            return result;")
  }

  appendLine("        }")
  appendLine()
}

/**
 * ADR-245 decision 7: the exception CsWinRT builds for each `HRESULT` it special-cases (2.x
 * `WinRT.ExceptionHelpers.GetExceptionForHR`, 3.0 `WellKnownExceptionMappings`, the same list),
 * by the code, unsigned. Every other code is the `COMException` both fall back to. Left out: the
 * four XAML codes and `ERROR_INVALID_WINDOW_HANDLE`, whose arms are UI-framework specific.
 * Named below `System` and rendered from `global::`: a library class of the same simple name would
 * capture a bare one.
 */
private val HRESULT_EXCEPTIONS: List<Pair<List<String>, String>> = listOf(
  listOf("8000000C", "8000000D", "8000000E", "80000018", "80073D54", "80131509") to
    "InvalidOperationException",
  listOf("80000013") to "ObjectDisposedException",
  listOf("80004003") to "NullReferenceException",
  listOf("80004001") to "NotImplementedException",
  listOf("80070005") to "UnauthorizedAccessException",
  listOf("80070057") to "ArgumentException",
  listOf("80004002") to "InvalidCastException",
  listOf("8007000E") to "OutOfMemoryException",
  listOf("8000000B") to "ArgumentOutOfRangeException",
  listOf("80070032") to "NotSupportedException",
  listOf("80070216") to "ArithmeticException",
  listOf("800700CE") to "IO.PathTooLongException",
  listOf("80070002") to "IO.FileNotFoundException",
  listOf("80070026") to "IO.EndOfStreamException",
  listOf("80070003") to "IO.DirectoryNotFoundException",
  listOf("800703E9") to "StackOverflowException",
  listOf("8007000B") to "BadImageFormatException",
  listOf("800704C7") to "OperationCanceledException",
  listOf("800705B4") to "TimeoutException",
)

/**
 * ADR-245 decision 7: `MapHResult`, the exception for a `winrt:hresult:<decimal>` key: the type
 * CsWinRT gives a C# caller of the same API ([HRESULT_EXCEPTIONS]), built fresh with Kotlin's
 * message, the cause chain below it and the code. Never CsWinRT's own lookup: on both generations
 * it hands back whatever exception the thread's restricted error info holds when the code matches,
 * an object that belongs to some earlier failure. The Kotlin type and trace travel in `Data`.
 *
 * Only a module that sees `kotlin-winrt` sends the key, so only it renders the table
 * ([CirErrorHelper.hresults]). It names no WinRT type, so it sits outside every region: the floor
 * maps a WinRT failure too, and every producer of the package renders the same text.
 */
private fun StringBuilder.renderHResultMapping() {
  val key: String = KotlinWinRTContract.HRESULT_KEY
  appendLine(
    "        private static Exception? MapHResult(string mappedType, string kotlinType, " +
      "string message, string stackTrace, Exception? inner)",
  )
  appendLine("        {")
  appendLine(
    "            if (!mappedType.StartsWith(\"$key\", StringComparison.Ordinal)) return null;",
  )
  appendLine(
    "            int hr = int.Parse(mappedType.AsSpan(${key.length}), " +
      "System.Globalization.CultureInfo.InvariantCulture);",
  )
  appendLine("            Exception mapped = unchecked((uint)hr) switch")
  appendLine("            {")
  HRESULT_EXCEPTIONS.forEach { (codes, type) ->
    val pattern: String = codes.joinToString(" or ") { code -> "0x${code}u" }
    appendLine("                $pattern => new global::System.$type(message, inner),")
  }
  appendLine(
    "                _ => " +
      "new global::System.Runtime.InteropServices.COMException(message, inner),",
  )
  appendLine("            };")
  appendLine("            mapped.HResult = hr;")
  appendLine("            mapped.Data[\"KotlinType\"] = kotlinType;")
  appendLine("            mapped.Data[\"KotlinStackTrace\"] = stackTrace;")
  appendLine("            return mapped;")
  appendLine("        }")
  appendLine()
}

/**
 * ADR-241: the exported half of `NugetErrorNative`. [MapExported] dispatches on the key the Kotlin
 * `nugetMappedType` classified with `is` (not a classification by name) and constructs the class's
 * C# type over a counted handle minted from the envelope node, before the envelope is released,
 * with the node's own type, message, trace and the cause chain the caller already built: one
 * envelope read per node. `Snapshot` reads a handle's own envelope, for a value read only.
 */
private fun StringBuilder.renderExportedExceptionMapping(helper: CirErrorHelper) {
  val envelope: String = requireNotNull(helper.envelopeEntry) {
    "ADR-241: exported exception types need the throwable envelope export"
  }
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_error_cause_throwable\")]")
  appendLine("        private static extern IntPtr Native_causeThrowable(IntPtr handle, int index);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$envelope\")]")
  appendLine("        private static extern IntPtr Native_exceptionEnvelope(IntPtr handle);")
  appendLine()
  if (helper.exported.isNotEmpty()) region("        ", "helper:NugetErrorNative.MapExported") {
    appendLine(
      "        private static Exception? MapExported(IntPtr errorPtr, int index, string key, " +
        "string kotlinType, string msg, string stackTrace, Exception? inner) => key switch",
    )
    appendLine("        {")
    helper.exported.forEach { arm ->
      region("            ", "helper:NugetErrorNative.MapExported.${arm.key}") {
        appendLine(
          "            \"${arm.key}\" => new ${arm.constructed}(" +
          "new NugetKotlinHandle(Native_causeThrowable(errorPtr, index)), " +
          "new NugetErrorSnapshot(kotlinType, msg, stackTrace, inner), out _),",
        )
      }
    }
    appendLine("            _ => null,")
    appendLine("        };")
    appendLine()
  }
  appendLine("        internal static NugetErrorSnapshot Snapshot(NugetKotlinHandle handle, string kotlinType)")
  appendLine("        {")
  appendLine("            if (handle.IsInvalid) return new NugetErrorSnapshot(kotlinType, string.Empty, string.Empty, null);")
  appendLine("            IntPtr errorPtr = Native_exceptionEnvelope(handle.DangerousGetHandle());")
  appendLine("            Exception? inner = BuildCauses(errorPtr, CauseCount(errorPtr));")
  appendLine("            NugetErrorSnapshot snapshot = new(Type(errorPtr), Message(errorPtr), StackTrace(errorPtr), inner);")
  appendLine("            NugetMarshal.Dispose(errorPtr);")
  appendLine("            return snapshot;")
  appendLine("        }")
  appendLine()
}
