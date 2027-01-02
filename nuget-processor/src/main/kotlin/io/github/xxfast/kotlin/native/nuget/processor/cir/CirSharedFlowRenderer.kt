package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.freshName

/**
 * ADR-209: `KotlinSharedFlow<T>` and `KotlinMutableSharedFlow<T>`, generated per module beside
 * `KotlinStateFlow<T>` (the Flow family is per module, ADR-178/206). Both inherit the whole
 * `KotlinFlow<T>` collect machinery. The templates own the machinery of each added member (the
 * `ReadList`, the `KotlinStateFlow<int>` construction, the `EmitAsync` completion); the member
 * supplies small delegates over its own externs, as `KotlinFlow<T>` takes `startCollect`.
 *
 * Every added delegate is a required constructor parameter placed BEFORE `KotlinFlow<T>`'s
 * optional `read`, `ownedHandle`, `release` tail, in that order, so a construction site that
 * passes `read` positionally (the acquired flow does) lands it on the same slot it always has.
 */
internal fun StringBuilder.renderSharedFlowTemplates(helper: CirFlowHelper) {
  if (!helper.includesSharedFlow) return
  // ADR-246: each template keyed on its own, so a flow kind only Windows uses is gated alone.
  region("    ", "helper:KotlinSharedFlow") { renderSharedFlowTemplate() }
  if (helper.includesMutableSharedFlow) region("    ", "helper:KotlinMutableSharedFlow") {
    renderMutableSharedFlowTemplate(helper)
  }
}

private fun StringBuilder.renderSharedFlowTemplate() {
  appendLine("    public class KotlinSharedFlow<T> : KotlinFlow<T>")
  appendLine("    {")
  appendLine("        private readonly Func<IntPtr> _readReplayCache;")
  appendLine()
  appendLine("        internal KotlinSharedFlow(NugetFlowCollectDelegate startCollect, Func<IntPtr> readReplayCache, Func<IntPtr, T>? read = null, NugetKotlinHandle? ownedHandle = null, Action<T>? release = null, NugetKotlinHandle? ownedScope = null)")
  appendLine("            : base(startCollect, read, ownedHandle, release, ownedScope)")
  appendLine("        {")
  appendLine("            _readReplayCache = readReplayCache;")
  appendLine("        }")
  appendLine()
  // The flow's own element read, so an element collect admits replays exactly as it collects:
  // `nuget_list_get` mints one box per item, the read consumes it, `ReadList` disposes the list.
  appendLine("        /// <summary>A snapshot of Kotlin's <c>replayCache</c>, oldest first.</summary>")
  appendLine("        public IReadOnlyList<T> ReplayCache => NugetMarshal.ReadList(_readReplayCache(), _read);")
  appendLine("    }")
  appendLine()
}

private fun StringBuilder.renderMutableSharedFlowTemplate(helper: CirFlowHelper) {
  appendLine("    public class KotlinMutableSharedFlow<T> : KotlinSharedFlow<T>")
  appendLine("    {")
  appendLine("        private readonly Func<NugetKotlinHandle> _scope;")
  appendLine("        private readonly Func<IntPtr> _subscriptionCount;")
  appendLine("        private readonly Func<T, IntPtr, IntPtr, IntPtr> _startEmit;")
  appendLine("        private readonly Func<T, bool> _tryEmit;")
  appendLine()
  appendLine("        internal KotlinMutableSharedFlow(")
  appendLine("            NugetFlowCollectDelegate startCollect,")
  appendLine("            Func<IntPtr> readReplayCache,")
  appendLine("            Func<NugetKotlinHandle> scope,")
  appendLine("            Func<IntPtr> subscriptionCount,")
  appendLine("            Func<T, IntPtr, IntPtr, IntPtr> startEmit,")
  appendLine("            Func<T, bool> tryEmit,")
  appendLine("            Func<IntPtr, T>? read = null,")
  appendLine("            NugetKotlinHandle? ownedHandle = null,")
  appendLine("            Action<T>? release = null,")
  // ADR-233: a `Create`d flow owns its scope, released by `Dispose` rather than the finalizer.
  appendLine("            NugetKotlinHandle? ownedScope = null)")
  appendLine("            : base(startCollect, readReplayCache, read, ownedHandle, release, ownedScope)")
  appendLine("        {")
  appendLine("            _scope = scope;")
  appendLine("            _subscriptionCount = subscriptionCount;")
  appendLine("            _startEmit = startEmit;")
  appendLine("            _tryEmit = tryEmit;")
  appendLine("        }")
  if (helper.includesHotFlowHandles) region("        ", "helper:KotlinMutableSharedFlow.Create") {
    appendLine()
    appendLine("        /// <summary>A Kotlin <c>MutableSharedFlow</c> replaying <paramref name=\"replay\"/> values, with an unbounded buffer, which a C# implementation of a Kotlin interface may hand to Kotlin.</summary>")
    appendLine("        public static KotlinMutableSharedFlow<T> Create(int replay = 0) => NugetHotFlowNative.CreateShared<T>(replay);")
  }
  appendLine()
  // A new owned `StateFlow<Int>` handle per read, collected on the scope this flow's own collect
  // uses, read through ADR-068's handle-keyed runtime pair. Disposing it frees the handle; an
  // abandoned one is released by the GC (ADR-187).
  appendLine("        /// <summary>")
  appendLine("        /// Kotlin's <c>subscriptionCount</c>: a new <see cref=\"KotlinStateFlow{T}\"/> on every read,")
  appendLine("        /// which the caller owns and disposes.")
  appendLine("        /// </summary>")
  appendLine("        public KotlinStateFlow<int> SubscriptionCount")
  appendLine("        {")
  appendLine("            get")
  appendLine("            {")
  appendLine("                var owned = new NugetKotlinHandle(_subscriptionCount());")
  appendLine("                return new KotlinStateFlow<int>(")
  appendLine("                    (onNext, onComplete, onError, userData) =>")
  appendLine("                        NugetStateFlowNative.Collect(owned, _scope(), onNext, onComplete, onError, userData),")
  appendLine("                    () => NugetStateFlowNative.Value(owned),")
  appendLine("                    owned);")
  appendLine("            }")
  appendLine("        }")
  appendLine()
  // ADR-209: launched on the scope the owner's collect uses, so the owner's `Dispose()` cancels a
  // parked emit and its `DisposeAsync()` drain joins one. The completion is every suspend
  // member's (ADR-019's `NugetJobCell`, ADR-161's containment).
  appendLine("        /// <summary>")
  appendLine("        /// Kotlin's suspending <c>emit</c>: completes once every subscriber has taken")
  appendLine("        /// <paramref name=\"value\"/>, or it is buffered or replayed.")
  appendLine("        /// </summary>")
  appendLine("        public Task EmitAsync(T value, CancellationToken cancellationToken = default)")
  appendLine("        {")
  appendLine("            if (cancellationToken.IsCancellationRequested)")
  appendLine("                return Task.FromCanceled(cancellationToken);")
  appendLine("            var tcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);")
  appendLine("            NugetAsyncCallback callback = null!;")
  appendLine("            GCHandle callbackHandle = default;")
  appendLine("            var job = new NugetJobCell();")
  appendAsyncCompletionClosure(
    "TaskCompletionSource<bool>",
    "t.SetResult(true);",
    prelude = listOf("GC.KeepAlive(this);"),
  )
  appendLine("            callbackHandle = GCHandle.Alloc(callback);")
  appendLine("            IntPtr jobHandle;")
  appendLine("            try")
  appendLine("            {")
  appendLine("                jobHandle = _startEmit(value, NugetThunks.NugetAsyncCallbackPtr, GCHandle.ToIntPtr(callbackHandle));")
  appendLine("            }")
  appendCompletionHandleCatch()
  appendLine("            CancellationTokenRegistration reg = cancellationToken.CanBeCanceled")
  appendLine("                ? cancellationToken.Register(() => NugetJobNative.Cancel(jobHandle))")
  appendLine("                : default;")
  appendLine("            job.PublishFromCaller(jobHandle, reg);")
  appendLine("            return tcs.Task;")
  appendLine("        }")
  appendLine()
  appendLine("        /// <summary>")
  appendLine("        /// Kotlin's non-suspending <c>tryEmit</c>: false when the emit would have to suspend.")
  appendLine("        /// </summary>")
  appendLine("        public bool TryEmit(T value) => _tryEmit(value);")
  appendLine("    }")
  appendLine()
}

/**
 * ADR-209: the constructor arguments a shared flow takes after `startCollect`, one entry each,
 * without separators, at [indent]. [receiver] is the first argument of every extern (`_handle` for
 * an owner-keyed member, the owned flow handle for a held or awaited one); [scope] is the scope
 * expression the member's own collect passes, re-evaluated on each use.
 */
internal fun sharedFlowArguments(
  shared: CirSharedFlow,
  receiver: String,
  scope: String,
  indent: String,
  // Every name in scope where the arguments are rendered: the lambdas' own names move off them,
  // so none shadows a user parameter or an enclosing closure's.
  taken: Set<String> = emptySet(),
  // [disposedOwnerGuard] when [receiver] is the owner's lazily read `_handle`; null for a flow
  // keyed on its own handle, which a disposed owner cannot zero.
  ownerGuard: String? = null,
): List<String> {
  val names: MutableSet<String> = taken.toMutableSet()
  fun mint(base: String): String = freshName(base, names).also { names += it }
  val error: String = mint("error")
  val receiverState: String = if (ownerGuard == null) "" else "$ownerGuard "
  fun read(call: String): String {
    if (ownerGuard == null) return "$indent() => $call"
    return "$indent() => { ${receiverState}return $call; }"
  }
  val replay: String =
    read("NugetErrorNative.Check(${shared.replayCache}($receiver, out IntPtr $error), $error)")
  val mutable: CirMutableSharedFlow = shared.mutable ?: return listOf(replay)
  val v: String = mint("v")
  val callback: String = mint("callback")
  val userData: String = mint("userData")
  val write: CirStateFlowWrite = mutable.write.relabelled("value", v)
  // Receiver state first (a disposed owner refuses the write whatever was passed), then the
  // ADR-071 null check. The value-class `default(V)` refusal is no statement of its own: it is
  // the unwrap inside [CirStateFlowWrite.arguments] (`valueClassUnderlyingOrThrow`), whose `v`
  // [relabelled] already moved onto this lambda's parameter. It throws while the extern's
  // arguments are evaluated, so after both statements and before the extern is entered.
  val guard: String = listOfNotNull(
    ownerGuard,
    "if ($v is null) throw new ArgumentNullException(nameof($v));".takeIf { write.rejectsNull },
  ).joinToString("") { statement -> "$statement " }
  return listOf(
    replay,
    // The scope feeds `SubscriptionCount`'s collect, which must not mint one on a disposed owner.
    read(scope),
    read(
      "NugetErrorNative.Check(${mutable.subscriptionCount}($receiver, out IntPtr $error), " +
          "$error)",
    ),
    // ADR-228: a boxed element (a generic value class) wraps `v` around each call.
    "$indent($v, $callback, $userData) => { $guard" + write.boxedCall(
      listOf(v),
      "return ${mutable.emit}($receiver, $scope, ${write.boxedArgument(v)}, $callback, $userData);",
      "",
    ).joinToString(" ") + " }",
    "$indent$v => { $guard" + write.boxedCall(
      listOf(v),
      "return NugetErrorNative.Check(${mutable.tryEmit}($receiver, ${write.boxedArgument(v)}, " +
        "out IntPtr $error), $error);",
      "",
    ).joinToString(" ") + " }",
  )
}

/**
 * A re-invoked method return's synchronous read, over [native]: `Value` (ADR-065), `ReplayCache`
 * (ADR-209) or `MintHandle` (ADR-233). It re-runs the Kotlin function with the method's own
 * arguments on every read, so a collection argument's wire handle is built and disposed per read
 * (ADR-114), and a throw from the function comes back through its error slot (ADR-030).
 */
internal fun reinvokedReadArgument(
  method: CirMethod,
  native: String,
  indent: String,
  // The owner's [disposedOwnerGuard]: the delegate reads `_handle` on every call.
  ownerGuard: String,
): String {
  val names: MutableSet<String> = method.parameters.localScopeNames()
  val error: String = freshName("error", names)
  val paramNames: String = method.parameters.joinToString(", ") { it.nativeArgument }
  val args: String = method.flowOwnerArguments(paramNames)
  if (!method.parameters.hasCollectionHandles()) {
    val leading: String = if (args.isEmpty()) "" else "$args, "
    return "$indent() => { $ownerGuard return NugetErrorNative.Check(" +
        "$native(${leading}out IntPtr $error), $error); }"
  }
  val result: String = freshName("read", names)
  val call = "$result = $native(${if (args.isEmpty()) "" else "$args, "}out $error)"
  val scoped: List<String> =
    requireNotNull(method.parameters.collectionScopedCall("$indent    ", call, returns = false))
  return buildString {
    appendLine("$indent() =>")
    appendLine("$indent{")
    appendLine("$indent    $ownerGuard")
    appendLine("$indent    IntPtr $result = IntPtr.Zero;")
    appendLine("$indent    IntPtr $error = IntPtr.Zero;")
    scoped.forEach { line -> appendLine(line) }
    append("$indent    return NugetErrorNative.Check($result, $error);\n$indent}")
  }
}

/**
 * ADR-209: the C# externs of a flow keyed on its own handle (a held method return or an awaited
 * `suspend` return), named off [nativeStem] and entered at `${stem}_...`. A `_collect` keyed on
 * the same handle is the caller's: the awaited route already has one (ADR-194).
 */
internal fun flowKeyedSharedFlowImports(
  libraryName: String,
  stem: String,
  nativeStem: String,
  shared: CirSharedFlow,
): List<CirDllImport> {
  val flowHandle = CirParameter("flowHandle", KOTLIN_HANDLE)
  val replay = CirDllImport(
    libraryName = libraryName,
    entryPoint = "${stem}_replay_cache",
    returnType = "IntPtr",
    name = "${nativeStem}ReplayCache",
    parameters = listOf(flowHandle),
    visibility = CirVisibility.PRIVATE,
    hasSyncErrorOut = true,
  )
  val mutable: CirMutableSharedFlow = shared.mutable ?: return listOf(replay)
  return listOf(replay) + sharedFlowWriteImports(
    libraryName,
    receiver = flowHandle,
    subscriptionCount = "${stem}_subscription_count" to "${nativeStem}SubscriptionCount",
    emit = "${stem}_emit" to "${nativeStem}Emit",
    tryEmit = "${stem}_try_emit" to "${nativeStem}TryEmit",
    write = mutable.write,
  )
}

/** ADR-209: [flowKeyedSharedFlowImports]' extern names, without a carrier. */
internal fun flowKeyedSharedFlow(nativeStem: String, write: CirStateFlowWrite?): CirSharedFlow =
  CirSharedFlow(
    replayCache = "${nativeStem}ReplayCache",
    mutable = write?.let {
      CirMutableSharedFlow(
        subscriptionCount = "${nativeStem}SubscriptionCount",
        emit = "${nativeStem}Emit",
        tryEmit = "${nativeStem}TryEmit",
        write = it,
      )
    },
  )

/**
 * ADR-209: the write half's three externs, entry point to extern name: `_subscription_count`
 * (`IntPtr` plus error), `_emit` (the scope, the write slot, the completion callback; reports
 * through the callback) and `_try_emit` (`bool` plus error).
 */
private fun sharedFlowWriteImports(
  libraryName: String,
  receiver: CirParameter,
  subscriptionCount: Pair<String, String>,
  emit: Pair<String, String>,
  tryEmit: Pair<String, String>,
  write: CirStateFlowWrite,
): List<CirDllImport> = listOf(
  CirDllImport(
    libraryName = libraryName,
    entryPoint = subscriptionCount.first,
    returnType = "IntPtr",
    name = subscriptionCount.second,
    parameters = listOf(receiver),
    visibility = CirVisibility.PRIVATE,
    hasSyncErrorOut = true,
  ),
  CirDllImport(
    libraryName = libraryName,
    entryPoint = emit.first,
    returnType = "IntPtr",
    name = emit.second,
    parameters = listOf(receiver, CirParameter("scopeHandle", KOTLIN_HANDLE)) +
        write.parameters +
        listOf(CirParameter("callback", "IntPtr"), CirParameter("userData", "IntPtr")),
    visibility = CirVisibility.PRIVATE,
  ),
  CirDllImport(
    libraryName = libraryName,
    entryPoint = tryEmit.first,
    returnType = "bool",
    name = tryEmit.second,
    parameters = listOf(receiver) + write.parameters,
    visibility = CirVisibility.PRIVATE,
    hasSyncErrorOut = true,
  ),
)

/**
 * ADR-209: an owner-keyed shared flow property's externs, beside its `_collect` in
 * [renderFlowPropertyNativeImports]: `_get_<p>_replay_cache`, and for a mutable one
 * `_get_<p>_subscription_count`, `_emit_<p>` and `_try_emit_<p>`.
 */
internal fun StringBuilder.renderSharedFlowPropertyNativeImports(
  libraryName: String,
  nativePrefix: String,
  prop: CirProperty,
  externs: CirExternScope? = null,
) {
  val shared: CirSharedFlow = prop.sharedFlow ?: return
  val handle = CirParameter("handle", KOTLIN_HANDLE)
  renderDllImport(
    CirDllImport(
      libraryName = libraryName,
      entryPoint = "${nativePrefix}_get_${prop.nativeName}_replay_cache",
      returnType = "IntPtr",
      name = "Native_Get${prop.nativeStem}ReplayCache",
      parameters = listOf(handle),
      visibility = CirVisibility.PRIVATE,
      hasSyncErrorOut = true,
    ),
    externs,
  )
  val mutable: CirMutableSharedFlow = shared.mutable ?: return
  sharedFlowWriteImports(
    libraryName,
    receiver = handle,
    subscriptionCount = "${nativePrefix}_get_${prop.nativeName}_subscription_count" to
        "Native_Get${prop.nativeStem}SubscriptionCount",
    emit = "${nativePrefix}_emit_${prop.nativeName}" to "Native_Emit${prop.nativeStem}",
    tryEmit = "${nativePrefix}_try_emit_${prop.nativeName}" to "Native_TryEmit${prop.nativeStem}",
    write = mutable.write,
  ).forEach { import -> renderDllImport(import, externs) }
}

/** ADR-209: [renderSharedFlowPropertyNativeImports]' extern names, prefixed by [carrier]. */
internal fun propertySharedFlow(
  nativeStem: String,
  carrier: String,
  write: CirStateFlowWrite?,
): CirSharedFlow = CirSharedFlow(
  replayCache = "${carrier}Native_Get${nativeStem}ReplayCache",
  mutable = write?.let {
    CirMutableSharedFlow(
      subscriptionCount = "${carrier}Native_Get${nativeStem}SubscriptionCount",
      emit = "${carrier}Native_Emit$nativeStem",
      tryEmit = "${carrier}Native_TryEmit$nativeStem",
      write = it,
    )
  },
)
