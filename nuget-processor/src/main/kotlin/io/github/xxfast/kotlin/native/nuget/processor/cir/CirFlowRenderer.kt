package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.freshName

/**
 * One flow thunk: unlike every other shape the ctx is not the delegate itself but the shared
 * [NugetFlowCallbacks] state, so the thunk selects [member] out of it.
 */
private fun StringBuilder.appendFlowThunk(name: String, paramList: String, member: String) {
  val types: List<String> = thunkParameterTypes(paramList)
  val parameters: String = types.mapIndexed { index, type -> "$type a$index" }.joinToString(", ")
  val arguments: String = types.indices.joinToString(", ") { index -> "a$index" }
  val ctx: String = "a${types.size - 1}"
  appendThunkBody(
    name,
    parameters,
    "void",
    "((NugetFlowCallbacks)GCHandle.FromIntPtr($ctx).Target!).$member($arguments)",
  )
  appendThunkPointer(name, types, "void")
}

internal fun StringBuilder.renderFlowHelper(helper: CirFlowHelper) {
  appendLine("    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]")
  appendLine("    internal delegate void NugetFlowOnNextCallback(IntPtr itemPtr, byte isCancelled, IntPtr userData);")
  appendLine()
  appendLine("    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]")
  appendLine("    internal delegate void NugetFlowOnCompleteCallback(IntPtr userData);")
  appendLine()
  appendLine("    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]")
  appendLine("    internal delegate void NugetFlowOnErrorCallback(IntPtr errorPtr, IntPtr userData);")
  appendLine()
  appendLine("    internal delegate IntPtr NugetFlowCollectDelegate(IntPtr onNext, IntPtr onComplete, IntPtr onError, IntPtr userData);")
  appendLine()
  // ADR-102 (corrected at the red step): the flow ABI threads ONE shared trailing userData that
  // Kotlin echoes into all three callbacks -- there are no per-callback ctx slots -- so the shared
  // ctx is a GCHandle to this one state object and each thunk pulls its own delegate out of it.
  appendLine("    internal sealed class NugetFlowCallbacks")
  appendLine("    {")
  appendLine("        internal NugetFlowOnNextCallback OnNext = null!;")
  appendLine("        internal NugetFlowOnCompleteCallback OnComplete = null!;")
  appendLine("        internal NugetFlowOnErrorCallback OnError = null!;")
  appendLine()
  appendLine("        private GCHandle _self;")
  appendLine("        private int _parties;")
  appendLine()
  appendLine("        internal IntPtr Root()")
  appendLine("        {")
  appendLine("            _self = GCHandle.Alloc(this);")
  appendLine("            return GCHandle.ToIntPtr(_self);")
  appendLine("        }")
  appendLine()
  // Measured, not theorised: freeing the ctx in DisposeAsync alone crashed the whole C# suite
  // after the last flow test, because `NugetJobNative.Cancel` is asynchronous -- Kotlin delivers
  // the cancellation `onNext(isCancelled: 1)` after DisposeAsync has returned. Under the old
  // GetFunctionPointerForDelegate mechanism the stale call landed on a still-live marshaller stub
  // and was harmless; keyed off a freed GCHandle it is a use-after-free. So the handle is released
  // by whichever of the two parties -- the enumerator's disposal and Kotlin's terminal callback --
  // arrives second, and by neither before.
  appendLine("        internal void Release()")
  appendLine("        {")
  appendLine("            if (Interlocked.Increment(ref _parties) != 2) return;")
  appendLine("            if (_self.IsAllocated) _self.Free();")
  appendLine("        }")
  appendLine("    }")
  appendLine()
  renderThunkClass {
    appendFlowThunk(
      "NugetFlowOnNext", "(IntPtr itemPtr, byte isCancelled, IntPtr userData)", "OnNext",
    )
    appendFlowThunk("NugetFlowOnComplete", "(IntPtr userData)", "OnComplete")
    appendFlowThunk("NugetFlowOnError", "(IntPtr errorPtr, IntPtr userData)", "OnError")
  }
  // ADR-123: `read` is how a *collection* element crosses. These two types are shared by every
  // flow member in the file, so an element that `NugetMarshal.FromHandle<T>` cannot materialise
  // (it has no collection branch) supplies its own per-member materialiser instead. Trailing,
  // optional and on an `internal` constructor, so every shipped member's generated text is
  // byte-identical and no consumer-visible surface moves.
  // `release` is the same per-member slot for the abandoned half: a collection element that was
  // read but never reaches the consumer (queued at `DisposeAsync`, or refused by `TryWrite`
  // after it) holds wrappers nobody else can reach, so the member that knows the element is a
  // collection also says how to release one. Every other element passes nothing, keeping row 16c's
  // wrapper-typed item on the GC (ADR-187).
  appendLine("    public class KotlinFlow<T> : IAsyncEnumerable<T>, IDisposable")
  appendLine("    {")
  appendLine("        private readonly NugetFlowCollectDelegate _startCollect;")
  appendLine("        internal readonly Func<IntPtr, T> _read;")
  appendLine("        private readonly Action<T>? _release;")
  appendLine("        private NugetKotlinHandle _ownedHandle;")
  // ADR-208 part E: a flow materialised from a type argument (`box.Value`) has no producing
  // owner in hand, so it owns the scope its collections run on. A `NugetScopeHandle`, whose
  // release cancels the scope first; every other construction passes none.
  appendLine("        private NugetKotlinHandle _ownedScope;")
  appendLine()
  appendLine("        internal KotlinFlow(NugetFlowCollectDelegate startCollect, Func<IntPtr, T>? read = null, NugetKotlinHandle? ownedHandle = null, Action<T>? release = null, NugetKotlinHandle? ownedScope = null)")
  appendLine("        {")
  appendLine("            _ownedHandle = ownedHandle ?? NugetKotlinHandle.Null;")
  appendLine("            _ownedScope = ownedScope ?? NugetKotlinHandle.Null;")
  appendLine("            _startCollect = startCollect;")
  appendLine("            _read = read ?? NugetMarshal.FromHandle<T>;")
  appendLine("            _release = release;")
  appendLine("        }")
  appendLine()
  // ADR-232: a C#-made flow, which a C# implementation of a Kotlin interface returns from a `Flow`
  // member. Enumerating it enumerates the source; handed to Kotlin, the bridge reads it through the
  // runtime's `flowForKotlin` pull seam, one `GetAsyncEnumerator` per Kotlin `collect`.
  appendLine("        private readonly IAsyncEnumerable<T>? _source;")
  appendLine()
  appendLine("        internal IntPtr KotlinHandle => _ownedHandle.IsInvalid ? IntPtr.Zero : _ownedHandle.DangerousGetHandle();")
  // ADR-233: a member-built hot flow re-reads its owner and owns no handle; this mints a fresh one.
  appendLine("        internal Func<IntPtr>? MintHandle { get; init; }")
  appendLine()
  appendLine("        private KotlinFlow(IAsyncEnumerable<T> source)")
  appendLine("            : this(static (_, _, _, _) => throw new NotSupportedException(\"a C#-made KotlinFlow has no Kotlin collector\"))")
  appendLine("        {")
  appendLine("            _source = source;")
  appendLine("        }")
  appendLine()
  appendLine("        /// <summary>A <see cref=\"KotlinFlow{T}\"/> over a C# <see cref=\"IAsyncEnumerable{T}\"/>, for a C# implementation of a Kotlin interface's <c>Flow</c> member. Cold: each collection enumerates <paramref name=\"source\"/> afresh.</summary>")
  appendLine("        public static KotlinFlow<T> From(IAsyncEnumerable<T> source)")
  appendLine("        {")
  appendLine("            ArgumentNullException.ThrowIfNull(source);")
  appendLine("            return new KotlinFlow<T>(source);")
  appendLine("        }")
  appendLine()
  appendLine("        public IAsyncEnumerator<T> GetAsyncEnumerator(CancellationToken cancellationToken = default)")
  appendLine("            => _source != null ? _source.GetAsyncEnumerator(cancellationToken) : new KotlinFlowEnumerator<T>(_startCollect, cancellationToken, _read, _release);")
  appendLine()
  appendLine("        public void Dispose()")
  appendLine("        {")
  // The scope first: its collections are cancelled before the flow they read is released.
  appendLine("            NugetKotlinHandle scope = Interlocked.Exchange(ref _ownedScope, NugetKotlinHandle.Null);")
  appendLine("            if (!scope.IsInvalid) scope.Dispose();")
  appendLine("            NugetKotlinHandle handle = Interlocked.Exchange(ref _ownedHandle, NugetKotlinHandle.Null);")
  appendLine("            if (!handle.IsInvalid) handle.Dispose();")
  appendLine("        }")
  appendLine("    }")
  appendLine()
  appendLine("    internal class KotlinFlowEnumerator<T> : IAsyncEnumerator<T>")
  appendLine("    {")
  appendLine("        private readonly Channel<T> _channel;")
  appendLine("        private readonly CancellationTokenRegistration _cancelReg;")
  appendLine("        private IntPtr _jobHandle;")
  appendLine("        private NugetFlowCallbacks? _callbacks;")
  appendLine("        private bool _done;")
  // ADR-161: set by the onNext closure when an ITEM failed to materialise, read by the
  // constructor straight after `startCollect` returns. A flow whose first emission is synchronous
  // can fault before `_jobHandle` has been assigned, in which case the closure has no handle to
  // cancel and the constructor does it instead.
  appendLine("        private volatile bool _faulted;")
  // ADR-187: the collect delegate captures the wrapper that started the collection (it reads its
  // `_handle` and its scope), and `KotlinFlow` is dropped as soon as the enumerator exists. Holding
  // the delegate here roots that wrapper, and so its scope, for as long as the enumerator is rooted
  // by its callbacks, so an undisposed wrapper is never finalized mid-collection.
  appendLine("        private readonly NugetFlowCollectDelegate _startCollect;")
  appendLine("        private readonly Func<IntPtr, T> _read;")
  appendLine("        private readonly Action<T>? _release;")
  appendLine()
  appendLine("        public T Current { get; private set; } = default!;")
  appendLine()
  appendLine("        internal KotlinFlowEnumerator(NugetFlowCollectDelegate startCollect, CancellationToken cancellationToken, Func<IntPtr, T>? read = null, Action<T>? release = null)")
  appendLine("        {")
  appendLine("            _startCollect = startCollect;")
  appendLine("            _read = read ?? NugetMarshal.FromHandle<T>;")
  appendLine("            _release = release;")
  appendLine("            _channel = Channel.CreateUnbounded<T>(new UnboundedChannelOptions { SingleReader = true, SingleWriter = true });")
  appendLine()
  appendLine("            var callbacks = new NugetFlowCallbacks();")
  appendLine("            _callbacks = callbacks;")
  appendLine()
  appendLine("            NugetFlowOnNextCallback onNext = (itemPtr, isCancelled, userData) =>")
  appendLine("            {")
  // The three TERMINAL arms (this cancelled one, `onComplete`, `onError`) clear the managed-fault
  // stash, as the suspend completion closure does (`appendAsyncCompletionClosure`): a C# callback
  // that threw on this Kotlin emitter thread and was caught by Kotlin (a `catch { }` operator)
  // left its exception in the thread's `_lastManagedFault`, and no synchronous export returns
  // here to clear it. Never the per-item arm, which is not the end of anything.
  appendLine(
    "                if (isCancelled != 0) { _channel.Writer.TryComplete(); " +
        "NugetErrorNative.ClearManagedFault(); callbacks.Release(); return; }"
  )
  // ADR-161: the read is a managed-to-native call plus a materialisation (`new T(handle)`, a
  // collection read, or `FromHandle<T>`, which has no branch for every element kind). It runs
  // inside the NugetFlowOnNext thunk, whose catch-all is `Environment.FailFast` (ADR-102), so a
  // failed item used to end the host process. It now faults the channel -- which `MoveNextAsync`
  // already rethrows out of `await foreach` -- and cancels the Kotlin collector, so the consumer
  // sees the materialisation exception on the stream it was enumerating. The item handle whose
  // read failed is released by the read itself, never here: each read owns its handle on its own
  // failure branch (`Materialize<T>`'s single owner, `ReadList`'s `finally`), so a dispose here
  // would be the second release (LeakTests row 14d).
  // A value `TryWrite` refuses (the channel completed by `DisposeAsync` or by an earlier fault)
  // reaches no consumer, so a collection element is released on the spot (row 16l).
  appendLine("                try")
  appendLine("                {")
  appendLine("                    T value = _read(itemPtr);")
  appendLine("                    if (!_channel.Writer.TryWrite(value)) _release?.Invoke(value);")
  appendLine("                }")
  appendLine("                catch (Exception ex)")
  appendLine("                {")
  appendLine("                    _channel.Writer.TryComplete(ex);")
  appendLine("                    _faulted = true;")
  appendLine("                    IntPtr job = Volatile.Read(ref _jobHandle);")
  appendLine("                    if (job != IntPtr.Zero) NugetJobNative.Cancel(job);")
  appendLine("                }")
  appendLine("            };")
  appendLine()
  appendLine("            NugetFlowOnCompleteCallback onComplete = (userData) =>")
  appendLine("            {")
  appendLine("                _channel.Writer.TryComplete();")
  appendLine("                NugetErrorNative.ClearManagedFault();")
  appendLine("                callbacks.Release();")
  appendLine("            };")
  appendLine()
  appendLine("            NugetFlowOnErrorCallback onError = (errorPtr, userData) =>")
  appendLine("            {")
  // ADR-161: `BuildException` reads the error handle across the wire and can itself fail; the
  // channel must still complete, with whatever failure actually happened, or the collector hangs.
  appendLine("                try")
  appendLine("                {")
  appendLine(
    "                    _channel.Writer.TryComplete(" +
        "NugetErrorNative.BuildException(errorPtr));"
  )
  appendLine("                }")
  appendLine("                catch (Exception ex)")
  appendLine("                {")
  appendLine("                    _channel.Writer.TryComplete(ex);")
  appendLine("                }")
  // After `BuildException`, which reads the stash to hand the original exception back (ADR-161);
  // outside the `try`, so a failed materialisation clears it too.
  appendLine("                NugetErrorNative.ClearManagedFault();")
  appendLine("                callbacks.Release();")
  appendLine("            };")
  appendLine()
  appendLine("            callbacks.OnNext = onNext;")
  appendLine("            callbacks.OnComplete = onComplete;")
  appendLine("            callbacks.OnError = onError;")
  appendLine()
  appendLine("            IntPtr job;")
  appendLine("            try")
  appendLine("            {")
  appendLine("                job = startCollect(")
  appendLine("                NugetThunks.NugetFlowOnNextPtr,")
  appendLine("                NugetThunks.NugetFlowOnCompletePtr,")
  appendLine("                NugetThunks.NugetFlowOnErrorPtr,")
  appendLine("                callbacks.Root());")
  appendLine("            }")
  appendLine("            catch")
  appendLine("            {")
  appendLine("                callbacks.Release();")
  appendLine("                callbacks.Release();")
  appendLine("                throw;")
  appendLine("            }")
  // ADR-161: the publication half of the ordering window part A left open. The onNext closure
  // reads this field from the Kotlin emitter's thread with a `Volatile.Read`, so the store has to
  // be a release, not a plain write, or the reader can see `IntPtr.Zero` after the handle exists
  // and skip its cancel. Paired with the local below, which is what this frame cancels through:
  // re-reading the field would be a second race for no gain.
  appendLine("            Interlocked.Exchange(ref _jobHandle, job);")
  appendLine()
  // ADR-161: a synchronous first emission runs onNext before the store above, so the closure's own
  // cancel had no handle to use. Whoever sees the fault with a handle in hand cancels; Cancel is
  // idempotent, so both doing it is harmless.
  appendLine("            if (_faulted && job != IntPtr.Zero) NugetJobNative.Cancel(job);")
  appendLine()
  appendLine("            if (cancellationToken.CanBeCanceled)")
  appendLine("                _cancelReg = cancellationToken.Register(() => NugetJobNative.Cancel(_jobHandle));")
  appendLine("        }")
  appendLine()
  appendLine("        public async ValueTask<bool> MoveNextAsync()")
  appendLine("        {")
  appendLine("            if (_done) return false;")
  appendLine()
  appendLine("            try")
  appendLine("            {")
  appendLine("                if (await _channel.Reader.WaitToReadAsync())")
  appendLine("                {")
  appendLine("                    if (_channel.Reader.TryRead(out T? item))")
  appendLine("                    {")
  appendLine("                        Current = item;")
  // ADR-207: hand the credit back once the item is out, so the Kotlin producer may emit the next
  // one. Through the published handle, which `DisposeAsync` zeroes only after the loop is over.
  appendLine("                        IntPtr job = Volatile.Read(ref _jobHandle);")
  appendLine("                        if (job != IntPtr.Zero) NugetJobNative.Resume(job);")
  appendLine("                        return true;")
  appendLine("                    }")
  appendLine("                }")
  appendLine("            }")
  appendLine("            catch (ChannelClosedException)")
  appendLine("            {")
  appendLine("                _done = true;")
  appendLine("                if (_channel.Reader.Completion.IsFaulted)")
  appendLine("                {")
  appendLine("                    var ex = _channel.Reader.Completion.Exception?.InnerException;")
  appendLine("                    if (ex != null) throw ex;")
  appendLine("                }")
  appendLine("                return false;")
  appendLine("            }")
  appendLine()
  appendLine("            _done = true;")
  appendLine()
  appendLine("            if (_channel.Reader.Completion.IsFaulted)")
  appendLine("            {")
  appendLine("                var ex = _channel.Reader.Completion.Exception?.InnerException;")
  appendLine("                if (ex != null) throw ex;")
  appendLine("            }")
  appendLine()
  appendLine("            return false;")
  appendLine("        }")
  appendLine()
  appendLine("        public ValueTask DisposeAsync()")
  appendLine("        {")
  appendLine("            _cancelReg.Dispose();")
  appendLine("            if (_jobHandle != IntPtr.Zero)")
  appendLine("            {")
  appendLine("                NugetJobNative.Cancel(_jobHandle);")
  appendLine("                NugetJobNative.Dispose(_jobHandle);")
  appendLine("                _jobHandle = IntPtr.Zero;")
  appendLine("            }")
  appendLine(
    "            NugetFlowCallbacks? callbacks = Interlocked.Exchange(ref _callbacks, null);"
  )
  appendLine("            callbacks?.Release();")
  appendLine("            _channel.Writer.TryComplete();")
  // Row 16l: what is still queued was read but never handed out. Completing the writer first
  // splits the two abandoned positions cleanly: a write that landed before it is drained here, a
  // write after it is refused and released by onNext, so no element is released twice. Drained
  // with no release delegate too (#631 review 9): a direct element (a WinRT object) holds its
  // reference until it is collected, and a disposed enumerator that is still reachable must not
  // keep it rooted.
  appendLine(
    "            while (_channel.Reader.TryRead(out T? abandoned)) _release?.Invoke(abandoned);",
  )
  appendLine("            GC.KeepAlive(_startCollect);")
  appendLine("            return ValueTask.CompletedTask;")
  appendLine("        }")
  appendLine("    }")
  appendLine()

  if (helper.includesStateFlow) region("    ", "helper:KotlinStateFlow") {
    // ADR-065: KotlinStateFlow<T> IS-A KotlinFlow<T> -- it inherits the entire collect/enumerator/
    // cancellation/error machinery above unchanged and adds only a synchronous `Value` read.
    // ADR-068: an optional `ownedHandle` -- set only for the awaited-suspend variant, where this
    // wrapper owns the flow's own StableRef and must dispose it. The ADR-065 property/method
    // variants pass no owned handle (they hold none) and are unchanged; `Dispose()` no-ops for
    // them.
    appendLine("    public class KotlinStateFlow<T> : KotlinFlow<T>")
    appendLine("    {")
    appendLine("        private readonly Func<IntPtr> _readValue;")
    // ADR-187: the owned flow handle is the same `NugetKotlinHandle` the read and write lambdas
    // pass, so a dropped flow is released by the GC and a live one is kept alive by every call.
    appendLine()
    appendLine("        internal KotlinStateFlow(NugetFlowCollectDelegate startCollect, Func<IntPtr> readValue, NugetKotlinHandle? ownedHandle = null, Func<IntPtr, T>? read = null, Action<T>? release = null, NugetKotlinHandle? ownedScope = null)")
    appendLine("            : base(startCollect, read, ownedHandle, release, ownedScope)")
    appendLine("        {")
    appendLine("            _readValue = readValue;")
    appendLine("        }")
    appendLine()
    appendLine("        public T Value => _read(_readValue());")
    appendLine()
    appendLine("    }")
    appendLine()
    renderStateFlowObservable()

    if (helper.includesMutableStateFlow) region("    ", "helper:KotlinMutableStateFlow") {
      // ADR-071: settable `.Value`. `new`, not `override` -- KotlinStateFlow<T>.Value has no
      // overridable set accessor, so C# rejects `override` with CS0546 (verified by spike, see
      // ADR-071 "Spikes run for this ADR"). The base and derived getters read the same
      // `_readValue` delegate, so a base-typed reference observes a write made through the
      // derived setter.
      appendLine("    public class KotlinMutableStateFlow<T> : KotlinStateFlow<T>")
      appendLine("    {")
      appendLine("        private readonly Action<T> _writeValue;")
      appendLine("        private readonly Func<T, T, bool> _compareAndSet;")
      appendLine()
      // ADR-071 Alternative 4: `compareAndSet` is required, so a construction site that misses
      // it fails to compile instead of shipping a `CompareAndSet` that throws at first use.
      appendLine("        internal KotlinMutableStateFlow(")
      appendLine("            NugetFlowCollectDelegate startCollect,")
      appendLine("            Func<IntPtr> readValue,")
      appendLine("            Action<T> writeValue,")
      appendLine("            Func<T, T, bool> compareAndSet,")
      // ADR-240: the per-member element read a bytes, collection or interface element needs.
      appendLine("            NugetKotlinHandle? ownedHandle = null,")
      appendLine("            Func<IntPtr, T>? read = null,")
      appendLine("            Action<T>? release = null,")
      // ADR-233: a `Create`d flow owns its scope, released by `Dispose` rather than the finalizer.
      appendLine("            NugetKotlinHandle? ownedScope = null)")
      appendLine("            : base(startCollect, readValue, ownedHandle, read, release, ownedScope)")
      appendLine("        {")
      appendLine("            _writeValue = writeValue;")
      appendLine("            _compareAndSet = compareAndSet;")
      appendLine("        }")
      val create: String = "helper:KotlinMutableStateFlow.Create"
      if (helper.includesHotFlowHandles) region("        ", create) {
        appendLine()
        appendLine("        /// <summary>A Kotlin <c>MutableStateFlow</c> holding <paramref name=\"initial\"/>, which a C# implementation of a Kotlin interface may hand to Kotlin.</summary>")
        appendLine("        public static KotlinMutableStateFlow<T> Create(T initial) => NugetHotFlowNative.CreateState(initial);")
      }
      appendLine()
      appendLine("        public new T Value")
      appendLine("        {")
      appendLine("            get => base.Value;")
      appendLine("            set => _writeValue(value);")
      appendLine("        }")
      renderMutableStateFlowCompareAndSetMembers()
      appendLine("    }")
      appendLine()
    }
  }

  renderSharedFlowTemplates(helper)
}

/**
 * ADR-206: the opt-in `INotifyPropertyChanged` adapter over `KotlinStateFlow<T>`, emitted beside it
 * under the same `includesStateFlow` gate. Per module, not in the contract library, because only
 * this file can name `KotlinStateFlow<T>` and an adapter needs no cross-package identity (ADR-178).
 * `System.ComponentModel` is spelled `global::` rather than added to the file's usings, so no
 * consumer type name can become ambiguous with one of its many simple names.
 */
private fun StringBuilder.renderStateFlowObservable() {
  val componentModel: String = "global::System.ComponentModel"
  appendLine("    /// <summary>")
  appendLine(
    "    /// Opt-in XAML data-binding view of a <see cref=\"KotlinStateFlow{T}\"/> (ADR-206)."
  )
  appendLine("    /// </summary>")
  appendLine("    public static class KotlinStateFlowExtensions")
  appendLine("    {")
  appendLine("        /// <summary>")
  appendLine(
    "        /// Starts one collection of <paramref name=\"flow\"/> and exposes its latest " +
      "element as an"
  )
  appendLine(
    "        /// <c>INotifyPropertyChanged</c> <c>Value</c>. Dispose the result to stop the " +
      "collection."
  )
  appendLine("        /// </summary>")
  appendLine("        /// <param name=\"flow\">The state flow to observe.</param>")
  appendLine(
    "        /// <param name=\"context\">Where <c>PropertyChanged</c> is raised. Defaults to " +
      "<see cref=\"SynchronizationContext.Current\"/>"
  )
  appendLine(
    "        /// at this call; when that is also null the event is raised inline on the thread " +
      "that delivered the element.</param>"
  )
  appendLine("        public static KotlinStateFlowObservable<T> AsNotifying<T>(")
  appendLine("            this KotlinStateFlow<T> flow, SynchronizationContext? context = null)")
  appendLine(
    "            => new KotlinStateFlowObservable<T>(flow, context ?? " +
      "SynchronizationContext.Current);"
  )
  appendLine("    }")
  appendLine()
  appendLine("    /// <summary>")
  appendLine(
    "    /// An <c>INotifyPropertyChanged</c> adapter over a <see cref=\"KotlinStateFlow{T}\"/>, " +
      "made by <c>AsNotifying()</c> (ADR-206)."
  )
  appendLine(
    "    /// <c>Value</c> is seeded from the flow's current value and then holds the last " +
      "delivered element;"
  )
  appendLine(
    "    /// <c>PropertyChanged(\"Value\")</c> is posted to the captured " +
      "<see cref=\"SynchronizationContext\"/>, or raised inline"
  )
  appendLine("    /// on the delivering thread when there is none.")
  appendLine("    /// </summary>")
  appendLine("    /// <remarks>")
  appendLine(
    "    /// Call <see cref=\"Dispose\"/> when the binding goes away. Until then the running " +
      "collection keeps the Kotlin collect job,"
  )
  appendLine(
    "    /// this adapter and the flow's owner rooted for the life of the process, and it keeps " +
      "delivering; there is no finalizer"
  )
  appendLine(
    "    /// because the running collection itself roots the adapter. A replaced wrapper-typed " +
      "element is not disposed here."
  )
  appendLine(
    "    /// <see cref=\"Completion\"/> completes after <see cref=\"Dispose\"/> and faults if " +
      "the Kotlin collection fails."
  )
  appendLine("    /// </remarks>")
  appendLine(
    "    public sealed class KotlinStateFlowObservable<T> : " +
      "$componentModel.INotifyPropertyChanged, IDisposable"
  )
  appendLine("    {")
  appendLine("        private readonly SynchronizationContext? _context;")
  appendLine(
    "        private readonly CancellationTokenSource _cts = new CancellationTokenSource();"
  )
  appendLine()
  appendLine("        public event $componentModel.PropertyChangedEventHandler? PropertyChanged;")
  appendLine()
  appendLine("        public T Value { get; private set; }")
  appendLine()
  appendLine("        public Task Completion { get; }")
  appendLine()
  appendLine(
    "        internal KotlinStateFlowObservable(KotlinStateFlow<T> flow, " +
      "SynchronizationContext? context)"
  )
  appendLine("        {")
  appendLine("            _context = context;")
  appendLine("            Value = flow.Value;")
  appendLine("            Completion = RunAsync(flow);")
  appendLine("        }")
  appendLine()
  appendLine("        private async Task RunAsync(KotlinStateFlow<T> flow)")
  appendLine("        {")
  appendLine("            try")
  appendLine("            {")
  appendLine(
    "                await foreach (T item in " +
      "flow.WithCancellation(_cts.Token).ConfigureAwait(false))"
  )
  appendLine("                {")
  appendLine("                    SynchronizationContext? context = _context;")
  appendLine("                    if (context == null) Deliver(item);")
  appendLine("                    else context.Post(static state =>")
  appendLine("                    {")
  appendLine(
    "                        (KotlinStateFlowObservable<T> self, T value) = " +
      "((KotlinStateFlowObservable<T>, T))state!;"
  )
  appendLine("                        self.Deliver(value);")
  appendLine("                    }, (this, item));")
  appendLine("                }")
  appendLine("            }")
  appendLine(
    "            catch (OperationCanceledException) when (_cts.IsCancellationRequested) { }"
  )
  appendLine("        }")
  appendLine()
  appendLine("        private void Deliver(T item)")
  appendLine("        {")
  appendLine("            if (_cts.IsCancellationRequested) return;")
  appendLine("            Value = item;")
  appendLine(
    "            PropertyChanged?.Invoke(this, " +
      "new $componentModel.PropertyChangedEventArgs(nameof(Value)));"
  )
  appendLine("        }")
  appendLine()
  appendLine("        public void Dispose()")
  appendLine("        {")
  appendLine("            if (_cts.IsCancellationRequested) return;")
  appendLine("            _cts.Cancel();")
  appendLine("        }")
  appendLine("    }")
  appendLine()
}

// ADR-068: shared static class holding the two generic exports keyed on an already-obtained
// StateFlow<*> handle -- `Collect`/`Value` operate directly on the awaited flow's own StableRef,
// unlike every ADR-065 per-member `_collect`/`_value` DllImport, which is scoped to one class.
internal fun StringBuilder.renderStateFlowHandleHelper(helper: CirStateFlowHandleHelper) {
  appendLine("    internal static class NugetStateFlowNative")
  appendLine("    {")
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_stateflow_collect\")]")
  appendLine("        internal static extern IntPtr Collect(NugetKotlinHandle flowHandle, NugetKotlinHandle scopeHandle, IntPtr onNext, IntPtr onComplete, IntPtr onError, IntPtr userData);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_stateflow_value\")]")
  appendLine("        internal static extern IntPtr Value(NugetKotlinHandle flowHandle);")
  appendLine()
  // The null-aware sibling: `IntPtr.Zero` for a null value, read as null by `FromHandle<T?>`.
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_stateflow_value_or_null\")]")
  appendLine("        internal static extern IntPtr ValueOrNull(NugetKotlinHandle flowHandle);")
  appendLine("    }")
  appendLine()
}

/** ADR-230: the head line of a flow member: a method, or a get-only property for a static one. */
private fun CirMethod.flowHead(type: String, paramStr: String): String {
  val modifiers: String = memberHead(if (isStatic) "public static " else "public ")
  // An enum member's flow property is a C# 14 extension property over the entry (ADR-188's shape).
  if (isFlowProperty && isExtension) {
    return "        extension(${parameters.first().declaration})\n        {\n" +
        "        public $type $explicitName"
  }
  if (isFlowProperty) return "        $modifiers$type $explicitName"
  return "        $modifiers$type $explicitName${typeParameterList()}($paramStr)" + whereClauses()
}

/** The declared parameters; an enum member's static flow takes its ordinal as `this`. */
private fun CirMethod.flowParameterList(): String =
  parameters.mapIndexed { index, parameter ->
    if (isExtension && index == 0) "this ${parameter.declaration}" else parameter.declaration
  }.joinToString(", ")

/** ADR-230: opens the member body, and the getter of a static flow property. */
private fun StringBuilder.openFlowBody(method: CirMethod) {
  appendLine("        {")
  if (method.isFlowProperty) appendLine("            get {")
  // A struct's lambdas cannot capture `this` (CS1673), so the underlying is read once, here.
  if (method.flowReceiverLocal != null) {
    appendLine("            var ${method.flowReceiverLocal} = ${method.flowReceiverArgument};")
  }
  method.flowRegistrations.forEach { struct -> appendLine("            $struct.NugetRegister();") }
}

/** ADR-230: the [openFlowBody] twin, and (amended) a static flow `var`'s setter after it. */
private fun StringBuilder.closeFlowBody(method: CirMethod) {
  if (method.isFlowProperty) appendLine("            }")
  val setter: CirFlowSetter? = method.flowSetter
  if (setter != null && setter.receiver == null) {
    appendLine(method.flowSetterHead())
    appendLine(setter.body)
    appendLine("            }")
  }
  appendLine("        }")
  if (method.isFlowProperty && method.isExtension) appendLine("        }")
  if (setter != null && setter.receiver != null) {
    appendLine()
    appendLine(method.flowSetterHead())
    appendLine("        {")
    appendLine(setter.body)
    appendLine("        }")
  }
}

/**
 * ADR-230 amendment: the first line of a static flow `var`'s setter: a `set` accessor, or an enum
 * body member's `Set<P>(this E receiver, ...)` method, which ADR-006 gives an ordinary enum `var`.
 */
private fun CirMethod.flowSetterHead(): String {
  val receiver: CirParameter = flowSetter?.receiver ?: return "            set {"
  return "        public static void Set$name(this ${receiver.declaration}, $returnType value)"
}

/** The owner's disposed check ahead of the body; a static flow member has no owner to check. */
private fun StringBuilder.appendOwnerCheck(method: CirMethod, className: String) {
  if (method.isStaticFlow) return
  appendLine("            if (_handle.IsInvalid)")
  appendLine("                throw new ObjectDisposedException(nameof($className));")
}

/** [disposedOwnerGuard] for an instance member; nothing for a static flow member. */
private fun CirMethod.flowOwnerGuard(className: String): String =
  if (isStaticFlow) "" else disposedOwnerGuard(className)

/**
 * The leading extern arguments before a re-invoked member's own: the owner's `_handle`, or a
 * static flow member's receiver slot (none for an owner without one).
 */
internal fun CirMethod.flowOwnerArguments(paramNames: String): String {
  val receiver: String? = if (isStaticFlow) flowReceiverLocal else "_handle"
  return listOfNotNull(receiver, paramNames.ifEmpty { null }).joinToString(", ")
}

/** The scope a held flow's collect passes: the owner's, or null for a static flow member. */
private fun CirMethod.heldCollectScope(): Pair<String, String> =
  if (isStaticFlow) "NugetKotlinHandle" to "NugetKotlinHandle.Null"
  else "NugetScopeHandle" to "GetOrCreateScope()"

internal fun StringBuilder.renderFlowMethod(method: CirMethod, className: String) {
  // ADR-233 amendment: a re-invoked return holds no Kotlin handle of its own; it mints one on
  // demand when C# hands it back to Kotlin, re-running the method with the same arguments.
  if (method.flowMintNativeName.isNotEmpty()) {
    val plain = StringBuilder()
    plain.renderFlowMethod(method.copy(flowMintNativeName = ""), className)
    val rendered: String = plain.toString()
    // The getter's construction is the last `);` ahead of a static flow `var`'s setter.
    val getterEnd: Int = method.flowSetter
      ?.let { rendered.indexOf(method.flowSetterHead()) }
      ?.takeIf { index -> index >= 0 }
      ?: rendered.length
    val close: Int = rendered.lastIndexOf(");", getterEnd)
    val mint: String = reinvokedReplayArgument(
      method, method.flowMintNativeName, "                ", method.flowOwnerGuard(className),
    ).trimStart()
    append(rendered.substring(0, close) + ") { MintHandle = $mint };" + rendered.substring(close + 2))
    return
  }
  if (method.isStateFlow) {
    renderStateFlowMethod(method, className)
    return
  }

  // ADR-209: a writable MutableSharedFlow return is held, like ADR-071's MutableStateFlow one.
  if (method.sharedFlow?.mutable != null) {
    renderHeldSharedFlowMethod(method, className)
    return
  }

  val paramStr: String = method.flowParameterList()
  val nativeName: String = method.nativeName
  // ADR-026 amendment (2026-10-09): a nullable member (`Flow<T>?` return) is `KotlinFlow<T>?`,
  // probed exactly as ADR-067's `StateFlow<T>?` return is.
  val nullableSuffix: String = if (method.isStateFlowNullableMember) "?" else ""
  // ADR-209: a read-only SharedFlow return is `KotlinSharedFlow<T>`, re-invoked like the collect.
  val holder: String = method.sharedFlow?.surface?.csharpHolder() ?: "KotlinFlow"

  appendLine(method.flowHead("$holder<${method.flowElementType}>$nullableSuffix", paramStr))
  openFlowBody(method)
  appendOwnerCheck(method, className)
  appendHasValueProbe(method)
  appendLine("            return new $holder<${method.flowElementType}>((${method.flowCallbackNames.joinToString(", ")}) =>")
  // ADR-114: the collect delegate runs per subscription, so the wire container is built inside it
  // and disposed the moment the native call returns. Kotlin has already copied it out.
  // ADR-123: a collection element adds its own materialiser after the delegate; every other
  // element passes nothing and keeps the shipped single-argument construction.
  val read: String? = method.flowElementRead
  // The delegates read the owner's `_handle` on each use, long after the check above.
  val ownerGuard: String = method.flowOwnerGuard(className)
  val replay: String? = method.sharedFlow?.let { shared ->
    reinvokedReplayArgument(method, shared.replayCache, "                ", ownerGuard)
  }
  val trailing: List<String> = listOfNotNull(replay, read?.let { "                $it" })
  appendScopedNativeCall(
    method, "                ", "$nativeName(${method.body})",
    if (trailing.isEmpty()) ");" else ",", ownerGuard,
  )
  if (trailing.isNotEmpty()) appendLine(trailing.joinToString(",\n") + ");")
  closeFlowBody(method)
  appendLine()
}

/**
 * ADR-209: a writable `MutableSharedFlow<T>`-declared function return, HELD for ADR-071's reason
 * (`renderHeldStateFlowMethod`): the acquire call runs once and its result IS the flow's own
 * handle, which the wrapper owns. Every seam keys on it, and the collect and `EmitAsync` launch
 * on the parent's scope captured here. A nullable return answers null for a null flow.
 */
private fun StringBuilder.renderHeldSharedFlowMethod(method: CirMethod, className: String) {
  val paramStr: String = method.flowParameterList()
  val element: String = method.flowElementType
  val nullable: Boolean = method.isStateFlowNullableMember
  val shared: CirSharedFlow = requireNotNull(method.sharedFlow)
  appendLine(
    method.flowHead("KotlinMutableSharedFlow<$element>${if (nullable) "?" else ""}", paramStr),
  )
  openFlowBody(method)
  appendOwnerCheck(method, className)
  val acquire: String = "${method.nativeName}(${method.body})"
  val taken: MutableSet<String> = method.parameters.localScopeNames()
  val flow: String = freshName("flow", taken).also { taken += it }
  val owned: String = freshName("owned", taken).also { taken += it }
  val collectScope: String = freshName("collectScope", taken).also { taken += it }
  val scoped: List<String>? =
    method.parameters.collectionScopedCall("            ", "$flow = $acquire", returns = false)
  if (scoped == null) {
    appendLine("            IntPtr $flow = $acquire;")
  } else {
    appendLine("            IntPtr $flow = IntPtr.Zero;")
    scoped.forEach { appendLine(it) }
  }
  if (nullable) {
    appendLine("            if ($flow == IntPtr.Zero)")
    appendLine("                return null;")
  }
  appendLine("            var $owned = new NugetKotlinHandle($flow);")
  val (scopeType: String, scopeValue: String) = method.heldCollectScope()
  appendLine("            $scopeType $collectScope = $scopeValue;")
  appendLine("            return new KotlinMutableSharedFlow<$element>(")
  appendLine("                (onNext, onComplete, onError, userData) =>")
  appendLine("                    ${method.acquiredFlowCollectNativeName}($owned, $collectScope, onNext, onComplete, onError, userData),")
  val indent = "                "
  val arguments: List<String> =
    sharedFlowArguments(shared, owned, collectScope, indent, taken) +
        listOfNotNull(method.flowElementRead?.let { "$indent$it" }) +
        "${indent}ownedHandle: $owned"
  appendLine(arguments.joinToString(",\n") + ");")
  closeFlowBody(method)
  appendLine()
}

/**
 * ADR-114: [call] rendered either as the shipped single expression or, when a parameter carries a
 * collection wire handle, as a block that builds every handle, calls, and disposes in a `finally`.
 * [terminator] closes whatever construct the call sits inside (`);`, `,`).
 */
private fun StringBuilder.appendScopedNativeCall(
  method: CirMethod,
  indent: String,
  call: String,
  terminator: String,
  // [disposedOwnerGuard]: every caller is a delegate over the owner's lazily read `_handle`, and
  // the guard goes ahead of the wire handles too, so a disposed owner mints nothing.
  ownerGuard: String,
) {
  val scoped: List<String>? = method.parameters.collectionScopedCall(indent, call)
  if (scoped == null) {
    appendLine(guardedLambdaBody(ownerGuard, call, indent) + terminator)
    return
  }
  scoped.forEachIndexed { index, line ->
    appendLine(if (index == scoped.lastIndex) "$line$terminator" else line)
    // After the block's opening brace.
    if (index == 0) appendLine("$indent    $ownerGuard")
  }
}

// ADR-065: StateFlow<T> as a non-suspend function return. Identical to renderFlowMethod's
// `_collect` wiring, plus a synchronous `_value` read passed as the second KotlinStateFlow<T>
// constructor argument (the method's own parameters, re-read on each `.Value` access).
// ADR-067: a nullable member (`StateFlow<T>?` return) additionally probes `_has_value` before
// constructing and returns `null` when absent.
// ADR-071: a genuinely DECLARED MutableStateFlow<T> return additionally passes a third
// `Action<T>` write lambda, backed by the sibling `_set_value` export, and constructs
// KotlinMutableStateFlow<T> instead of KotlinStateFlow<T>.
internal fun StringBuilder.renderStateFlowMethod(method: CirMethod, className: String) {
  if (method.isMutableStateFlow) {
    renderHeldStateFlowMethod(method, className)
    return
  }

  val paramStr: String = method.flowParameterList()
  // ADR-114: the native call passes the wire handle, not the public collection.
  val paramNames: String = method.parameters.joinToString(", ") { it.nativeArgument }
  val nativeName: String = method.nativeName
  val valueNativeName: String = method.stateFlowValueNativeName
  val valueCallArgs: String = method.flowOwnerArguments(paramNames)
  val nullableSuffix: String = if (method.isStateFlowNullableMember) "?" else ""

  appendLine(
    method.flowHead("KotlinStateFlow<${method.flowElementType}>$nullableSuffix", paramStr),
  )
  openFlowBody(method)
  appendOwnerCheck(method, className)
  appendHasValueProbe(method)
  appendLine("            return new KotlinStateFlow<${method.flowElementType}>((${method.flowCallbackNames.joinToString(", ")}) =>")
  // The delegates read the owner's `_handle` on each use, long after the check above.
  val ownerGuard: String = method.flowOwnerGuard(className)
  appendScopedNativeCall(
    method, "                ", "$nativeName(${method.body})", ",", ownerGuard,
  )
  // ADR-123: `read:` is named, so it skips the optional `ownedHandle` slot only the ADR-068
  // awaited-suspend variant fills. A non-collection element passes nothing at all.
  val read: String? = method.flowElementRead
  appendValueLambda(
    method, valueNativeName, valueCallArgs, if (read == null) ");" else ",", ownerGuard,
  )
  if (read != null) appendLine("                $read);")
  closeFlowBody(method)
  appendLine()
}

// ADR-067: a nullable member's `_has_value` presence probe, ahead of construction; returns null
// when absent. Shared by the `StateFlow<T>?` and (2026-10-09) `Flow<T>?` method returns. Nothing
// is emitted for a non-null member.
private fun StringBuilder.appendHasValueProbe(method: CirMethod) {
  if (!method.isStateFlowNullableMember) return
  // ADR-114: the native call passes the wire handle, not the public collection.
  val paramNames: String = method.parameters.joinToString(", ") { it.nativeArgument }
  val callArgs: String = method.flowOwnerArguments(paramNames)
  val probe: String = "${method.stateFlowHasValueNativeName}($callArgs)"
  // ADR-114: the presence probe is a synchronous call like any other, so it gets its own
  // call-scoped handle rather than sharing one with the collect delegate below.
  val scoped: List<String>? = method.parameters
    .collectionScopedCall("            ", "hasValue = $probe", returns = false)
  if (scoped == null) {
    appendLine("            if (!$probe)")
    appendLine("                return null;")
  } else {
    appendLine("            bool hasValue;")
    scoped.forEach { appendLine(it) }
    appendLine("            if (!hasValue)")
    appendLine("                return null;")
  }
}

/**
 * ADR-071 (2026-09-11): a `MutableStateFlow<T>`-declared function return, HELD. The acquire call
 * runs once, in the method body, and its result IS the flow's own handle; the wrapper then keys
 * every seam on that one handle -- ADR-068's shared `nuget_stateflow_collect` /
 * `nuget_stateflow_value` for the reads, the flow-keyed `_set_value` for the write, and
 * `ownedHandle` so `Dispose()` frees it. The shipped shape passed three lambdas that each
 * re-invoked the Kotlin function, so a write landed in one throwaway flow and the next read built
 * another.
 */
private fun StringBuilder.renderHeldStateFlowMethod(method: CirMethod, className: String) {
  val paramStr: String = method.flowParameterList()
  val element: String = method.flowElementType

  appendLine(method.flowHead("KotlinMutableStateFlow<$element>", paramStr))
  openFlowBody(method)
  appendOwnerCheck(method, className)
  // ADR-114: a collection argument's wire handle lives only for the acquire call, which is the
  // one call that reads it; the flow the call returns owns nothing of it.
  val acquire: String = "${method.nativeName}(${method.body})"
  // The body's own locals share the method scope with the user's parameters, so they move off a
  // parameter spelled like either; only this renderer declares or reads them.
  val taken: MutableSet<String> = method.parameters.localScopeNames()
  val flow: String = freshName("flow", taken).also { taken += it }
  val owned: String = freshName("owned", taken).also { taken += it }
  val collectScope: String = freshName("collectScope", taken)
  val scoped: List<String>? =
    method.parameters.collectionScopedCall("            ", "$flow = $acquire", returns = false)
  if (scoped == null) {
    appendLine("            IntPtr $flow = $acquire;")
  } else {
    appendLine("            IntPtr $flow = IntPtr.Zero;")
    scoped.forEach { appendLine(it) }
  }
  // ADR-187: the lambdas capture the owned flow handle and the parent's scope handle OBJECTS, not
  // raw pointers, so neither can be finalized while the flow is reachable, and each call keeps the
  // one it passes alive. A parent disposed first leaves a closed scope, which the collect call
  // rejects (`ObjectDisposedException`) instead of handing Kotlin a released pointer.
  appendLine("            var $owned = new NugetKotlinHandle($flow);")
  val (scopeType: String, scopeValue: String) = method.heldCollectScope()
  appendLine("            $scopeType $collectScope = $scopeValue;")
  appendLine("            return new KotlinMutableStateFlow<$element>(")
  appendLine("                (onNext, onComplete, onError, userData) =>")
  appendLine("                    NugetStateFlowNative.Collect($owned, $collectScope, onNext, onComplete, onError, userData),")
  // A nullable element reads through the null-aware sibling: `nuget_stateflow_value` has no null
  // arm and would throw out of the `@CName` on a null current value.
  val valueRead: String = if (method.flowElementNullable) "ValueOrNull" else "Value"
  appendLine("                () => NugetStateFlowNative.$valueRead($owned),")
  appendLine("                v =>")
  appendLine("                {")
  val write: CirStateFlowWrite = requireNotNull(method.stateFlowWrite)
  if (write.rejectsNull) {
    appendLine("                    if (v is null) throw new ArgumentNullException(nameof(v));")
  }
  // ADR-228: a boxed element (a generic value class) wraps `v` around the call.
  write.boxedCall(
    listOf("v"),
    "${method.stateFlowSetValueNativeName}(" +
      "$owned, ${write.boxedArgument("v")}, out IntPtr error); " +
      "if (error != IntPtr.Zero) throw NugetErrorNative.BuildException(error); " +
      "NugetErrorNative.ClearManagedFault();",
    "                    ",
  ).forEach { line -> appendLine(line) }
  appendLine("                },")
  appendLine(
    stateFlowCompareAndSetLambda(
      method.stateFlowCompareAndSetNativeName, owned, write,
      taken = method.parameters.localScopeNames() + owned, indent = "                ",
    ) + ",",
  )
  // ADR-240: a bytes, collection or interface element reads through its per-member `read:`.
  val read: String = method.flowElementRead?.let { ",\n                $it" }.orEmpty()
  appendLine("                $owned$read);")
  closeFlowBody(method)
  appendLine()
}

/**
 * ADR-065's `.Value` read lambda, with ADR-114's per-read wire handle. The lambda is re-invoked on
 * every `.Value` access, so a collection parameter is re-marshalled per read; the handle is still
 * call-scoped, which is what keeps the ownership model uniform across all four exports.
 */
private fun StringBuilder.appendValueLambda(
  method: CirMethod,
  valueNativeName: String,
  valueCallArgs: String,
  terminator: String,
  ownerGuard: String,
) {
  val call: String = "$valueNativeName($valueCallArgs)"
  if (!method.parameters.hasCollectionHandles()) {
    appendLine("                () => { $ownerGuard return $call; }$terminator")
    return
  }
  appendLine("                () =>")
  appendScopedNativeCall(method, "                ", call, terminator, ownerGuard)
}

/**
 * ADR-071 Alternative 4: the `compareAndSet` delegate every `KotlinMutableStateFlow<T>`
 * construction passes, over the member's `_compare_and_set` export keyed on [receiver]. Both
 * arguments cross through the setter's own [write] slot, re-labelled per parameter. The lambda's
 * parameter names are minted against [taken] (the enclosing method's own parameters), so a user
 * parameter spelled `expect` is never shadowed. `NugetErrorNative.Check` throws a set error
 * before the `bool` is read, so a throwing Kotlin `equals` never reads as a missed swap. Rendered
 * without a trailing separator; the caller appends `,` or `)`.
 */
internal fun stateFlowCompareAndSetLambda(
  nativeName: String,
  receiver: String,
  write: CirStateFlowWrite,
  taken: Set<String>,
  indent: String,
  // [disposedOwnerGuard] when [receiver] is the owner's lazily read `_handle` (the property
  // route); null for a held or awaited flow, keyed on its own handle.
  ownerGuard: String? = null,
): String = buildString {
  val names: MutableSet<String> = taken.toMutableSet()
  val expect: String = freshName("expect", names).also { names += it }
  val update: String = freshName("update", names)
  val expectSlot: CirStateFlowWrite = write.relabelled("expect", expect)
  val updateSlot: CirStateFlowWrite = write.relabelled("update", update)
  appendLine("$indent($expect, $update) =>")
  appendLine("$indent{")
  // Receiver state first: on a disposed owner the swap is refused whatever was passed.
  if (ownerGuard != null) appendLine("$indent    $ownerGuard")
  if (write.rejectsNull) {
    appendLine("$indent    if ($expect is null) throw new ArgumentNullException(nameof($expect));")
    appendLine("$indent    if ($update is null) throw new ArgumentNullException(nameof($update));")
  }
  // ADR-215: a boxed `T` wraps both values first and releases them after the call.
  val call: String = "return NugetErrorNative.Check($nativeName($receiver, " +
      "${expectSlot.boxedArgument(expect)}, ${updateSlot.boxedArgument(update)}, " +
      "out IntPtr error), error);"
  write.boxedCall(listOf(expect, update), call, "$indent    ").forEach { line -> appendLine(line) }
  append("$indent}")
}

/**
 * ADR-071 Alternative 4: the flow-keyed `_compare_and_set` extern beside a held or awaited
 * `_set_value` one: the flow handle, the setter's slot twice, `bool` plus `out IntPtr error`.
 */
internal fun heldStateFlowCompareAndSetImport(
  libraryName: String,
  stem: String,
  name: String,
  write: CirStateFlowWrite,
): CirDllImport = CirDllImport(
  libraryName = libraryName,
  entryPoint = "${stem}_compare_and_set",
  returnType = "bool",
  name = name,
  parameters = listOf(CirParameter("flowHandle", KOTLIN_HANDLE)) +
      write.relabelled("expect", "expect").parameters +
      write.relabelled("update", "update").parameters,
  visibility = CirVisibility.PRIVATE,
  hasSyncErrorOut = true,
)

/**
 * ADR-071 Alternative 4: `CompareAndSet` over the generated delegate, and Kotlin's `update`,
 * `updateAndGet` and `getAndUpdate` as the same C# retry loops kotlinx writes inline. No export
 * backs the loops. `prev` is never disposed (the transform may return or capture it; ADR-187
 * releases an undisposed wrapper on GC), and a throw from `transform` propagates unchanged.
 */
private fun StringBuilder.renderMutableStateFlowCompareAndSetMembers() {
  appendLine()
  appendLine("        /// <summary>")
  appendLine("        /// Atomically sets <c>Value</c> to <paramref name=\"update\"/> if it currently")
  appendLine("        /// equals <paramref name=\"expect\"/> by Kotlin <c>equals</c>. A Kotlin <c>equals</c> that")
  appendLine("        /// throws surfaces as an exception, never as <c>false</c>.")
  appendLine("        /// </summary>")
  appendLine("        public bool CompareAndSet(T expect, T update) => _compareAndSet(expect, update);")
  val loops: List<Triple<String, String, String>> = listOf(
    Triple("void", "Update", "return;"),
    Triple("T", "UpdateAndGet", "return next;"),
    Triple("T", "GetAndUpdate", "return prev;"),
  )
  loops.forEach { (returnType: String, name: String, result: String) ->
    appendLine()
    appendLine("        /// <summary>")
    appendLine("        /// Kotlin's <c>${name.replaceFirstChar { it.lowercase() }}</c>: a retry loop over")
    appendLine("        /// <see cref=\"CompareAndSet\"/>, so <paramref name=\"transform\"/> may run more than once.")
    appendLine("        /// </summary>")
    appendLine("        public $returnType $name(Func<T, T> transform)")
    appendLine("        {")
    appendLine("            while (true)")
    appendLine("            {")
    appendLine("                T prev = Value;")
    appendLine("                T next = transform(prev);")
    appendLine("                if (CompareAndSet(prev, next)) $result")
    appendLine("            }")
    appendLine("        }")
  }
}

/**
 * ADR-228: [text] with every extern call that passes [local] first rewritten to run inside
 * `NugetMarshal.WithBox`, which mints the generic value class underlying's box for that one call
 * and releases it once the export returns. A static flow export reads its receiver before it
 * launches anything, so the box never outlives the call. With [mint] (a handle-wired receiver,
 * `NugetMarshal.CreateList(...)` over the struct in [local]) the call runs inside
 * `NugetMarshal.WithHandle` over that freshly minted handle instead.
 */
internal fun boxedReceiverCalls(text: String, local: String, mint: String? = null): String {
  val carrier: String = if (mint == null) "WithBox($local" else "WithHandle($mint"
  val call = Regex("""([A-Za-z_][A-Za-z0-9_]*)\(${Regex.escape(local)}\b""")
  val out = StringBuilder()
  var cursor = 0
  while (true) {
    val match: MatchResult = call.find(text, cursor) ?: break
    val open: Int = match.range.first + match.groupValues[1].length
    var depth = 0
    var close: Int = open
    while (close < text.length) {
      when (text[close]) {
        '(' -> depth++
        ')' -> depth--
      }
      if (depth == 0) break
      close++
    }
    check(close < text.length) { "unbalanced extern call over $local in a static flow member" }
    val arguments: String = text.substring(open + 1, close).replaceFirst(local, "${local}Box")
    out.append(text, cursor, match.range.first)
    // A call with an error slot keeps it: the box call reports it through `WithBox`'s own `out`.
    val error: MatchResult? = Regex("""out IntPtr (\w+)""").find(arguments)
    if (error == null) {
      out.append("NugetMarshal.$carrier, ${local}Box => ${match.groupValues[1]}($arguments))")
    } else {
      val name: String = error.groupValues[1]
      val inner: String = arguments.replaceRange(error.range, "out ${name}Boxed")
      out.append(
        "NugetMarshal.$carrier, (IntPtr ${local}Box, out IntPtr ${name}Boxed) => " +
          "${match.groupValues[1]}($inner), out IntPtr $name)",
      )
    }
    cursor = close + 1
  }
  out.append(text, cursor, text.length)
  return out.toString()
}
