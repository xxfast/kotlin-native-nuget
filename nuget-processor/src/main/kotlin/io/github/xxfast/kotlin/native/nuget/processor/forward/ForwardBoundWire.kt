package io.github.xxfast.kotlin.native.nuget.processor.forward

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType
import io.github.xxfast.kotlin.native.nuget.processor.cir.expandAliases
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.ACQUIRE_BORROWED
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.ACQUIRE_INTERFACE
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.CREATE_CCW
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.DETACH
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.FIND_OBJECT
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.IID
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.IID_UNKNOWN
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.RAW_ADDRESS
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.RELEASE_RAW
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.RESOLVE_PROXY
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.TO_COM_PTR
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.UNKNOWN_REFERENCE
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.WINRT_OBJECT

/*
 * The one place a bound C# interface's wire is spelled (ADR-088, ADR-136, ADR-245). Every C#
 * expression that hands a bound value across, every `NugetMarshal` helper that does it for an
 * erased position, and every Kotlin helper name the reverse pipeline generates for it lives here,
 * behind an exhaustive `when (wire)`: a new [BoundWire] is a compile error at each spelling, and
 * nowhere else.
 *
 * `ForwardBoundWireTest` holds the rest of `src/main` to that: no `GiveGcHandle`, `TakeGcHandle`,
 * `NugetWinRT.` or bound-type `GCHandle.Alloc(` outside this file.
 */

/**
 * C#: [value] handed into Kotlin inline. The receiving side owns what this mints, so the sender
 * never frees it once the call has it. The COM wire throws `ArgumentNullException` for a null
 * before anything crosses (ADR-245 decision 4).
 */
internal fun BoundWire.csharpGive(value: String): String = when (this) {
  BoundWire.GcHandle -> "GCHandle.ToIntPtr(GCHandle.Alloc($value))"
  is BoundWire.Com -> "NugetWinRT.Give($value)"
}

/**
 * C#: [csharpGive] at a nullable position, a null being the null pointer. [orZero] is the site's
 * own spelling of "give, or `IntPtr.Zero` for null" around the GCHandle give, kept as each site
 * has always written it; the COM wire's helper does the null test itself.
 */
internal fun BoundWire.csharpGiveNullable(value: String, orZero: (String) -> String): String =
  when (this) {
    BoundWire.GcHandle -> orZero(csharpGive(value))
    is BoundWire.Com -> "NugetWinRT.GiveNullable($value)"
  }

/**
 * C#: free what [csharpGive] minted into [handle] when Kotlin never received it (ADR-245 decision
 * 4's throwing sibling: a later argument threw before the native call). Guarded on the zero a
 * hoisted local starts at and is put back to once the call returns, so a call that completed, or
 * a throw before the mint, frees nothing, and `Marshal.Release(IntPtr.Zero)` never masks the real
 * exception.
 */
internal fun BoundWire.csharpReleaseUnsent(handle: String): String = when (this) {
  BoundWire.GcHandle -> "if ($handle != IntPtr.Zero) GCHandle.FromIntPtr($handle).Free();"
  is BoundWire.Com ->
    "if ($handle != IntPtr.Zero) global::System.Runtime.InteropServices.Marshal.Release($handle);"
}

/**
 * A per-call callback delegate's name segment for a payload on this wire (ADR-036: the name is a
 * function of the wire). Neither payload is a `StableRef` box a shared `Object` thunk may dispose
 * (a fresh GCHandle, an owned COM pointer), so each wire has its own segment, and with it its own
 * thunk, whose ctx miss frees the payload by its wire ([csharpReleaseUnsent]). The delegate claims
 * such a slot before its read, so a throw from an earlier read frees it the same way.
 */
internal val BoundWire.callbackSegment: String
  get() = when (this) {
    BoundWire.GcHandle -> "Bound"
    is BoundWire.Com -> "Com"
  }

/**
 * The reason and hint a C# implementer bridge refuses a slot with when it awaits or emits a value
 * on this wire that it cannot carry erased (ADR-245 slice 5): a value class over one ([valueClass],
 * which has no box pair yet, on either wire), or a GCHandle interface with no mint bridge (see
 * [isErasable]). Per wire, so a WinRT runtime class is never called a C# interface.
 */
internal fun BoundWire.asyncSlotRefusal(valueClass: String? = null): Pair<String, String> {
  val noun: String = when (this) {
    BoundWire.GcHandle -> "bound C# interface"
    is BoundWire.Com -> "WinRT object"
  }
  if (valueClass != null) {
    return "awaits or emits `$valueClass`, a value class over a $noun, which has no box pair " +
      "at this position yet" to "expose the $noun itself from that member instead"
  }
  return when (this) {
    BoundWire.GcHandle ->
      "awaits or emits a bound C# interface, which is not marshalled yet" to
        "return the bound interface from a synchronous member instead"
    is BoundWire.Com ->
      "awaits or emits a WinRT object, which is not carried at this position yet" to
        "return the WinRT object from a synchronous member instead"
  }
}

/**
 * The wire the always-emitted `NugetMarshal` text is spelled for when a module has no bound box on
 * the `BoundUnboxers` table: [csharpHelperMembers] and [csharpErasedTakeCall] render it either way,
 * dead or not.
 */
private val UNBOUND_BASELINE: BoundWire = BoundWire.GcHandle

/**
 * C#: [csharpGive] through the C# helper the wire declares. [inMarshal] is a call from inside
 * `NugetMarshal`, so the GCHandle wire's own members go unqualified.
 */
internal fun BoundWire.csharpGiveCall(value: String, inMarshal: Boolean = false): String =
  when (this) {
    BoundWire.GcHandle -> "${if (inMarshal) "" else "NugetMarshal."}GiveGcHandle($value)"
    is BoundWire.Com -> "NugetWinRT.Give($value)"
  }

/** The `NugetWinRT` adoption a COM [kind] goes through (ADR-245 decision 4). */
private fun ComKind.adopt(): String = when (this) {
  // A sealed projected class adopts typed: `MarshalInspectable<T>` uses T's own factory.
  ComKind.RUNTIME_CLASS -> "Adopt"
  // A mapped class's .NET type is not the projection's, so it adopts as an object and casts.
  ComKind.MAPPED_CLASS -> "AdoptObject"
  // An interface's value is any object implementing it: a Kotlin CCW arrives as CsWinRT's
  // `IInspectable`, castable to the interface, never as a `T` factory's object.
  ComKind.INTERFACE -> "AdoptObject"
}

/**
 * C#: the [csharpType] value behind [handle] Kotlin handed out, through the C# helper the wire
 * declares. The helper releases what it read. [inMarshal] as [csharpGiveCall].
 */
internal fun BoundWire.csharpTakeCall(
  csharpType: String,
  handle: String,
  inMarshal: Boolean = false,
): String = when (this) {
  BoundWire.GcHandle -> "${if (inMarshal) "" else "NugetMarshal."}TakeGcHandle<$csharpType>($handle)"
  is BoundWire.Com -> "NugetWinRT.${kind.adopt()}<$csharpType>($handle)"
}

/**
 * Which `NugetMarshal` table an erased read of this wire answers from (ADR-245 decision 3). The
 * GCHandle wire's `BoundUnboxers` returns a GCHandle pointer `FromHandle<T>` takes; a COM pointer
 * must never reach `GCHandle.FromIntPtr`, so the COM wire's `ComUnboxers` adopts it outright.
 */
internal enum class ErasedUnboxTable { BOUND_UNBOXERS, COM_UNBOXERS }

internal val BoundWire.erasedUnboxTable: ErasedUnboxTable
  get() = when (this) {
    BoundWire.GcHandle -> ErasedUnboxTable.BOUND_UNBOXERS
    is BoundWire.Com -> ErasedUnboxTable.COM_UNBOXERS
  }

/**
 * Whether C# spelling this wire only compiles where the Windows Runtime projection does: every
 * region that carries it is tagged `winrt` for the ADR-246 gate, and every member that names it
 * is `[Experimental]` (ADR-245 decision 12).
 */
internal val BoundWire.isWinRT: Boolean
  get() = when (this) {
    BoundWire.GcHandle -> false
    is BoundWire.Com -> true
  }

/**
 * C#: `NugetMarshal.FromHandle<T>`'s read of an erased bound [csharpType] from [handle], the value
 * one of the `BoundUnboxers` (one per bound box on that table, carrying [this] wires) handed back.
 *
 * That branch is shared by every type on the table, so the wires decide it together: each spells
 * its take, and they must agree. With no box on the table `BoundUnboxers` is empty and the branch
 * is dead; it keeps the [UNBOUND_BASELINE] spelling it has always had.
 */
internal fun Collection<BoundWire>.csharpErasedTakeCall(
  csharpType: String,
  handle: String,
): String {
  val takes: List<String> = onBoundUnboxers().ifEmpty { listOf(UNBOUND_BASELINE) }
    .map { wire -> wire.csharpTakeCall(csharpType, handle, inMarshal = true) }
    .distinct()
  return takes.singleOrNull()
    ?: error("FromHandle<T> reads every bound type through one take, but the wires spell $takes")
}

private fun Collection<BoundWire>.onBoundUnboxers(): List<BoundWire> =
  filter { wire -> wire.erasedUnboxTable == ErasedUnboxTable.BOUND_UNBOXERS }

/**
 * C#: a nullable [csharpType] read from [handle], the null pointer being the null (ADR-245 slice 2:
 * a nullable result, the mirror of ADR-238's nullable parameter). One expression, so a getter and a
 * method return compose it into their own exits.
 */
internal fun BoundWire.csharpTakeNullable(csharpType: String, handle: String): String =
  when (this) {
    BoundWire.GcHandle ->
      "$handle == IntPtr.Zero ? null : ${csharpTakeCall(csharpType, handle)}"
    is BoundWire.Com -> "NugetWinRT.${kind.adopt()}Nullable<$csharpType>($handle)"
  }

/**
 * C#: a synchronous return's statements, reading `nativeResult` as a [csharpType] and releasing it
 * before [exit]. `Target!` is safe by construction: Kotlin's `nuget{Iface}HandleOut` never yields a
 * handle over null; a nullable result takes [csharpTakeNullable] instead.
 *
 * The indentation matches `checkedPointerBody`'s own 12-space statement column; only the first
 * line is placed by the caller.
 */
internal fun BoundWire.csharpTakeReturn(csharpType: String, exit: CirBodyExit): String =
  when (this) {
    BoundWire.GcHandle ->
      "GCHandle resultGcHandle = GCHandle.FromIntPtr(nativeResult);\n" +
          "            $csharpType resultValue = ($csharpType)resultGcHandle.Target!;\n" +
          "            resultGcHandle.Free();\n" +
          "            ${exit.returning("resultValue")}"
    is BoundWire.Com ->
      "$csharpType resultValue = ${csharpTakeCall(csharpType, "nativeResult")};\n" +
          "            ${exit.returning("resultValue")}"
  }

/**
 * C#: the `NugetMarshal` members [csharpGiveCall] and [csharpTakeCall] name for the wires on the
 * `BoundUnboxers` table, one line each (ADR-239: a bound C# interface at a callback or erased
 * position). Emitted whether or not such a type is in hand, so a module with none (or only COM
 * types, whose helper is [csharpWinRTHelper]) renders the [UNBOUND_BASELINE] members, which
 * `FromHandle<T>` names either way.
 */
internal fun Collection<BoundWire>.csharpHelperMembers(): List<String> =
  onBoundUnboxers().ifEmpty { listOf(UNBOUND_BASELINE) }.distinct().flatMap { wire ->
    when (wire) {
      BoundWire.GcHandle -> listOf(
        "        internal static T TakeGcHandle<T>(IntPtr handle)",
        "        {",
        "            GCHandle gcHandle = GCHandle.FromIntPtr(handle);",
        "            T value = (T)gcHandle.Target!;",
        "            gcHandle.Free();",
        "            return value;",
        "        }",
        "",
        "        internal static IntPtr GiveGcHandle(object value) => ${wire.csharpGive("value")};",
        "",
      )
      is BoundWire.Com -> emptyList()
    }
  }

/** The region key [csharpHelperMembers]' lines render under (ADR-246), named for the wire. */
internal fun Collection<BoundWire>.csharpHelperMembersKey(): String =
  onBoundUnboxers().ifEmpty { listOf(UNBOUND_BASELINE) }.distinct()
    .joinToString("+") { wire ->
      when (wire) {
        BoundWire.GcHandle -> "helper:NugetMarshal.GcHandle"
        is BoundWire.Com -> "helper:NugetMarshal.Com"
      }
    }

/**
 * C#: the namespace-level `NugetWinRT` helper every COM spelling above calls (ADR-245 decision 4),
 * for both CsWinRT generations: `#if CSWINRT3_0` for 3.0, `#else` for 2.x. Owned transfer both
 * ways: `Give` hands out one owned `IInspectable` pointer (`ThrowIfNull` first, so a `null!` never
 * crosses), and every `Adopt` converts then releases the pointer it was handed, in a `finally`.
 */
internal fun csharpWinRTHelper(): List<String> = listOf(
  "    internal static unsafe class NugetWinRT",
  "    {",
  "        internal static T Adopt<T>(IntPtr abi) where T : class",
  "            => abi != IntPtr.Zero ? Convert<T>(abi) : throw NoValue<T>();",
  "",
  "        internal static T? AdoptNullable<T>(IntPtr abi) where T : class",
  "            => abi == IntPtr.Zero ? null : Convert<T>(abi);",
  "",
  "        internal static T AdoptObject<T>(IntPtr abi) where T : class",
  "            => abi != IntPtr.Zero ? (T)ConvertObject(abi) : throw NoValue<T>();",
  "",
  "        internal static T? AdoptObjectNullable<T>(IntPtr abi) where T : class",
  "            => abi == IntPtr.Zero ? null : (T)ConvertObject(abi);",
  "",
  "        internal static IntPtr Give(object value)",
  "        {",
  "            global::System.ArgumentNullException.ThrowIfNull(value);",
  "#if CSWINRT3_0",
  "            return (IntPtr)global::WindowsRuntime.InteropServices.WindowsRuntimeMarshal" +
    ".ConvertToUnmanaged(value);",
  "#else",
  "            return global::WinRT.MarshalInspectable<object>.FromManaged(value);",
  "#endif",
  "        }",
  "",
  "        internal static IntPtr GiveNullable(object? value) => value is null ? IntPtr.Zero : " +
    "Give(value);",
  "",
  "        private static T Convert<T>(IntPtr abi) where T : class",
  "        {",
  "            try",
  "            {",
  "#if CSWINRT3_0",
  "                return (T?)global::WindowsRuntime.InteropServices.WindowsRuntimeMarshal" +
    ".ConvertToManaged((void*)abi) ?? throw NoValue<T>();",
  "#else",
  "                return global::WinRT.MarshalInspectable<T>.FromAbi(abi) ?? throw NoValue<T>();",
  "#endif",
  "            }",
  "            finally",
  "            {",
  "                global::System.Runtime.InteropServices.Marshal.Release(abi);",
  "            }",
  "        }",
  "",
  "        private static object ConvertObject(IntPtr abi)",
  "        {",
  "            try",
  "            {",
  "#if CSWINRT3_0",
  "                return global::WindowsRuntime.InteropServices.WindowsRuntimeMarshal" +
    ".ConvertToManaged((void*)abi) ?? throw NoValue<object>();",
  "#else",
  "                return global::WinRT.MarshalInspectable<object>.FromAbi(abi) ?? " +
    "throw NoValue<object>();",
  "#endif",
  "            }",
  "            finally",
  "            {",
  "                global::System.Runtime.InteropServices.Marshal.Release(abi);",
  "            }",
  "        }",
  "",
  "        private static global::System.InvalidOperationException NoValue<T>() =>",
  "            new($\"Kotlin returned no {typeof(T).FullName} for a non-null position.\");",
  "",
  // ADR-245 decision 9: a blittable WinRT struct crosses as its ABI bytes, which are the CsWinRT
  // struct's own; a length other than its size is another struct, refused before it is read.
  "        internal static T FromBytes<T>(byte[] bytes) where T : unmanaged",
  "        {",
  "            if (bytes.Length != sizeof(T))",
  "            {",
  "                throw new global::System.InvalidOperationException(",
  "                    $\"Kotlin sent {bytes.Length} bytes for a {typeof(T).FullName} of {sizeof(T)}.\");",
  "            }",
  "            return global::System.Runtime.CompilerServices.Unsafe.ReadUnaligned<T>(ref bytes[0]);",
  "        }",
  "",
  "        internal static byte[] ToBytes<T>(T value) where T : unmanaged",
  "        {",
  "            byte[] bytes = new byte[sizeof(T)];",
  "            global::System.Runtime.CompilerServices.Unsafe.WriteUnaligned(ref bytes[0], value);",
  "            return bytes;",
  "        }",
  "    }",
)

/**
 * Kotlin: [handle] resolved into the Kotlin value, READ ONLY. The GCHandle wire's resolver is the
 * reverse pipeline's own (ADR-088): it frees the incoming transfer handle and returns the ORIGINAL
 * Kotlin object on a token-probe hit, or wraps the handle in the ADR-070 `{Iface}Handle`, whose
 * cleaner owns it from here on. The COM wire's typed `wrap` takes its own reference over the
 * borrowed pointer, so the transferred one is still owed: [kotlinReleaseReceived] drops it, in a
 * `finally` around the read ([kotlinTakeExpression], or [kotlinReleasing] for several).
 *
 * The reverse pipeline generates `nuget{Iface}Value` / `nuget{Iface}HandleOut` beside the interface
 * stub, in the stub's own Kotlin package. Both are `internal`, which is no obstacle: the reverse
 * bindings and this forward output compile into the same module. Fully qualified rather than
 * imported, matching how the plan emitter already names every other cross-package symbol.
 */
internal fun BridgeType.BoundInterface.valueExpression(handle: String): String = when (wire) {
  BoundWire.GcHandle ->
    "${qualifiedName.substringBeforeLast('.')}." +
        "nuget${qualifiedName.substringAfterLast('.')}Value($handle)"
  is BoundWire.Com -> when (wire.kind) {
    ComKind.RUNTIME_CLASS, ComKind.MAPPED_CLASS ->
      "$qualifiedName.wrap($ACQUIRE_BORROWED($RAW_ADDRESS($handle.toLong()))!!)"
    // The proxy Kotlin still holds for the object comes first. Then Kotlin's own object comes back
    // as itself (a CCW's original, or a projected object already wrapped); anything else is the
    // projection over its own queried reference. All borrow, so the transferred reference is still
    // owed.
    ComKind.INTERFACE -> {
      val borrowed: String =
        "$UNKNOWN_REFERENCE($TO_COM_PTR($RAW_ADDRESS($handle.toLong())), " +
          "preventReleaseOnDispose = true)"
      "$RESOLVE_PROXY(" +
        "$ACQUIRE_INTERFACE($borrowed, $IID_UNKNOWN).use { nugetIdentity -> " +
        "nugetIdentity.pointer.value }, $qualifiedName::class, " +
        "{ nugetProxy -> (nugetProxy as? $WINRT_OBJECT)?.nativeObject?.isDisposed == false }) { " +
        "$FIND_OBJECT($RAW_ADDRESS($handle.toLong()), $qualifiedName::class) ?: " +
        "$qualifiedName.wrap($ACQUIRE_INTERFACE($borrowed, $qualifiedName.$IID)) }"
    }
  }
}

/**
 * Kotlin: the statement that drops the reference [valueExpression] borrowed from [handle], owed
 * once the native call has it whatever the read did; null when the wire's read consumes it.
 * [nullable] guards a null pointer, the null of a nullable position.
 */
internal fun BridgeType.BoundInterface.kotlinReleaseReceived(
  handle: String,
  nullable: Boolean,
): String? = when (wire) {
  BoundWire.GcHandle -> null
  is BoundWire.Com -> if (nullable) {
    "$handle?.let { nugetReceived -> $RELEASE_RAW($RAW_ADDRESS(nugetReceived.toLong())) }"
  } else {
    "$RELEASE_RAW($RAW_ADDRESS($handle.toLong()))"
  }
}

/**
 * Kotlin: [valueExpression] for one received [handle] (any expression), with its release in its own
 * `finally`. Every single-pointer site (a setter, a callback or async result, a box export) reads
 * through this; an export with several bound arguments reads each with [valueExpression] and
 * releases them all in one [kotlinReleasing], so a throw from the first read cannot strand the
 * others (ADR-245 decision 4).
 */
internal fun BridgeType.BoundInterface.kotlinTakeExpression(handle: String): String =
  when (wire) {
    BoundWire.GcHandle -> valueExpression(handle)
    is BoundWire.Com -> {
      val release: String = requireNotNull(kotlinReleaseReceived("nugetTaken", nullable = false))
      "($handle).let { nugetTaken -> " +
          "try { ${valueExpression("nugetTaken")} } finally { $release } }"
    }
  }

/**
 * Whether an export reads this bound input after the others. A COM read can throw, and what is owed
 * for the pointers behind it is released there; a `GCHandle` is freed only by its own read, which
 * cannot throw, so it goes first.
 */
internal fun BridgeType.readsLast(): Boolean =
  (unwrapNullable() as? BridgeType.BoundInterface)?.wire is BoundWire.Com

/**
 * Kotlin: [body] with every received bound pointer in [received] (the slot name to its type,
 * nullable included) released in one `finally` after it, success or not. [body] unchanged when no
 * wire owes a release, so a GCHandle-only export keeps its text byte for byte.
 */
internal fun kotlinReleasing(received: List<Pair<String, BridgeType>>, body: String): String {
  val releases: List<String> = kotlinReleases(received)
  if (releases.isEmpty()) return body
  return "(try { $body } finally { ${releases.joinToString("; ")} })"
}

/** [kotlinReleasing] for a [statement] (an assignment), which is not an expression to wrap. */
internal fun kotlinReleasingStatement(
  received: List<Pair<String, BridgeType>>,
  statement: String,
): String {
  val releases: List<String> = kotlinReleases(received)
  if (releases.isEmpty()) return statement
  return "try { $statement } finally { ${releases.joinToString("; ")} }"
}

/**
 * Kotlin: [expression] with every received bound pointer in [pending] released if it throws, then
 * rethrown. A legacy route takes its owned arguments one statement at a time, each releasing its
 * own pointer, so a take that throws (an interface query a C# object fails) must also release the
 * pointers of the takes that never ran (review of #632). [expression] unchanged when none is owed.
 */
internal fun kotlinReleasingOnThrow(
  pending: List<Pair<String, BridgeType>>,
  expression: String,
): String {
  val releases: List<String> = kotlinReleases(pending)
  if (releases.isEmpty()) return expression
  return "(try { $expression } catch (nugetFailure: Throwable) { " +
    "${releases.joinToString("; ")}; throw nugetFailure })"
}

private fun kotlinReleases(received: List<Pair<String, BridgeType>>): List<String> =
  received.mapNotNull { (handle, type) ->
    val bound: BridgeType.BoundInterface =
      type.unwrapNullable() as? BridgeType.BoundInterface ?: return@mapNotNull null
    bound.kotlinReleaseReceived(handle, nullable = type is BridgeType.Nullable)
  }

/** Kotlin: [invocation]'s value handed out to C# as a fresh handle the receiver owns. */
internal fun BridgeType.BoundInterface.handleOutExpression(invocation: String): String =
  when (wire) {
    BoundWire.GcHandle ->
      "${qualifiedName.substringBeforeLast('.')}." +
          "nuget${qualifiedName.substringAfterLast('.')}HandleOut($invocation)"
    // The detached pointer is owned (`AddRef`'d), for the converting thread's context; C# adopts it
    // and releases it, so a borrowed `pointer` never crosses (ADR-245 decision 4). A live object's
    // reference is never the zero address, so the pointer is non-null like the GCHandle wire's.
    is BoundWire.Com -> when (wire.kind) {
      ComKind.RUNTIME_CLASS, ComKind.MAPPED_CLASS ->
        "$DETACH($invocation).value.toCPointer<kotlinx.cinterop.CPointed>()!!"
      // An interface value may be a Kotlin implementation, which has no `nativeObject`: one CCW
      // call serves both, unwrapping a projected object, and `use` closes only its temporary.
      ComKind.INTERFACE ->
        "$CREATE_CCW($invocation, $qualifiedName.$IID).use { nugetCcw -> " +
          "nugetCcw.getRefPointer().value }.toCPointer<kotlinx.cinterop.CPointed>()!!"
    }
  }

/**
 * Whether this wire's erased box and unbox exports can throw, and so report through an error slot
 * rather than letting the throw out of `@CName`, which aborts the host. Both run lazily, outside
 * any route's `try`: the unbox takes a COM pointer, which throws for a reference Kotlin already
 * closed (#631 review 1); the box adopts what C# gave, and for an interface that is a
 * QueryInterface a C# object CsWinRT exposes without the interface fails with `E_NOINTERFACE`
 * (review of #632). A GCHandle read cannot throw and keeps its one-parameter shape.
 */
internal val BoundWire.boxPairReportsFailure: Boolean
  get() = when (this) {
    BoundWire.GcHandle -> false
    is BoundWire.Com -> true
  }

/**
 * Kotlin: the body of an export handing out [pointer], a throw written to its `errorOut` slot as
 * the ADR-107 envelope instead of escaping `@CName`. The slot is written on success too, so C#
 * never reads a stale value (#631 review 1).
 */
internal fun kotlinPointerOrFail(pointer: String): String = listOf(
  "return try {",
  "  ($pointer).also { errorOut?.reinterpret<COpaquePointerVar>()?.pointed?.value = null }",
  "} catch (e: Throwable) {",
  "  errorOut?.reinterpret<COpaquePointerVar>()?.pointed?.value =",
  "    NugetHandles.retain(buildError(e, ::nugetMappedType))",
  "  null",
  "}",
).joinToString("\n", postfix = "\n")

/**
 * C#: a box or unbox import's parameter list, [parameter] (`gcHandle` or `handle`) then an error
 * slot where [boxPairReportsFailure].
 */
internal fun BoundWire.csharpBoxPairParameters(parameter: String): String =
  if (boxPairReportsFailure) "IntPtr $parameter, out IntPtr error" else "IntPtr $parameter"

/**
 * C#: [import] called on [argument], its error slot (where [boxPairReportsFailure]) checked by
 * `NugetMarshal.Reported`, which throws Kotlin's exception before any pointer is used.
 */
internal fun BoundWire.csharpBoxPairCall(import: String, argument: String): String =
  if (boxPairReportsFailure) "Reported($import($argument, out IntPtr error), error)"
  else "$import($argument)"

/** C#: `NugetMarshal.Reported`, the check [csharpBoxPairCall] makes. */
internal val CSHARP_REPORTED: List<String> = listOf(
  "        private static IntPtr Reported(IntPtr pointer, IntPtr error) =>",
  "            error == IntPtr.Zero ? pointer : throw NugetErrorNative.BuildException(error);",
  "",
)

/** Kotlin: [handleOutExpression] for a nullable [invocation], null handing out the null pointer. */
internal fun BridgeType.BoundInterface.nullableHandleOutExpression(invocation: String): String =
  "$invocation?.let { ${handleOutExpression("it")} }"

/** Kotlin: the `kotlinx.cinterop` members [this] wires' Kotlin spellings call, to import. */
internal fun Collection<BoundWire>.kotlinImports(): List<String> = distinct().flatMap { wire ->
  when (wire) {
    BoundWire.GcHandle -> emptyList()
    is BoundWire.Com -> listOf("toLong", "toCPointer")
  }
}.distinct()

/**
 * ADR-245 decision 13: why a bound value skips at a position no route marshals, by wire. A
 * GCHandle value with no mint bridge (ADR-085) cannot go out or erased at all; an implementable
 * one, and a COM value, reach every slice-5 position, so what is left for them is the position
 * itself (a value class over one, which has no box pair).
 */
internal fun BridgeType.BoundInterface.positionSkipReason(): ForwardPlanSkipReason = when (wire) {
  BoundWire.GcHandle ->
    if (implementable) ForwardPlanSkipReason.BOUND_INTERFACE_POSITION
    else ForwardPlanSkipReason.UNIMPLEMENTABLE_BOUND_INTERFACE
  is BoundWire.Com -> ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE
}

/**
 * ADR-245: the reasons a bound or WinRT type's wire refuses with, each read under its own code at
 * every position, a property included, so no skip of one hides behind a generic code.
 */
internal val BOUND_SKIP_REASONS: Set<ForwardPlanSkipReason> = setOf(
  ForwardPlanSkipReason.BOUND_INTERFACE_POSITION,
  ForwardPlanSkipReason.UNIMPLEMENTABLE_BOUND_INTERFACE,
  ForwardPlanSkipReason.WINRT_UNNAMED_TYPE,
  ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE,
  ForwardPlanSkipReason.WINRT_UNDECLARED_PROJECTION,
  ForwardPlanSkipReason.WINRT_NON_BLITTABLE_STRUCT,
  ForwardPlanSkipReason.WINRT_HIDDEN_FROM_CSHARP,
)

/** The refusal of this bound value at [rendered]'s position, named by [positionSkipReason]. */
internal fun BridgeType.BoundInterface.positionRefusal(rendered: String): BridgeType.Unsupported =
  BridgeType.Unsupported(
    rendered = rendered,
    reason = "a bound C# interface is not marshalled at this position",
    boundRefusal = positionSkipReason(),
  )

/**
 * ADR-245: why a value class over a bound type on this wire skips at a position it has no box pair
 * or receiver lowering for. A GCHandle one names the position; a COM value is a WinRT shape no
 * route carries yet.
 */
internal fun BoundWire.valueClassSkipReason(): ForwardPlanSkipReason = when (this) {
  BoundWire.GcHandle -> ForwardPlanSkipReason.BOUND_INTERFACE_POSITION
  is BoundWire.Com -> ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE
}

/** [valueClassSkipReason] for [this] classified type, or null unless it is such a value class. */
internal fun BridgeType.valueClassBoundSkipReason(): ForwardPlanSkipReason? =
  (unwrapNullable() as? BridgeType.ValueClass)?.boundInterfaceComponents()?.firstOrNull()
    ?.wire?.valueClassSkipReason()

/** A value class over a bound type on this wire ([rendered]) refused at a legacy position. */
internal fun BoundWire.valueClassRefusal(rendered: String): BridgeType.Unsupported =
  BridgeType.Unsupported(
    rendered = rendered,
    reason = "a value class over a bound type has no box pair to cross this position yet",
    boundRefusal = valueClassSkipReason(),
  )

/**
 * ADR-245: why a member whose erased type ([this], classified) holds a bound value cannot cross,
 * when that value is the cause: a value class over one (no box pair, whatever the wire), or one
 * that cannot cross erased (a GCHandle value with no mint bridge). Null when every bound value it
 * holds crosses erased, so a skip for another reason (a nullable map key) keeps its own code.
 */
internal fun BridgeType.erasedBoundRefusal(rendered: String): BridgeType.Unsupported? {
  val type: BridgeType = unwrapNullable()
  // A type refused for itself crosses at no position, so its own code is the reason: a WinRT type
  // (a struct with a String field, `IClosable`, a delegate per decision 10) or an opt-in one.
  (type as? BridgeType.Unsupported)
    ?.takeIf { refused -> refused.boundRefusal != null || refused.optInMarker != null }
    ?.let { refused -> return refused }
  if (type is BridgeType.ValueClass) {
    val held: BridgeType.BoundInterface =
      type.boundInterfaceComponents().firstOrNull() ?: return null
    return held.wire.valueClassRefusal(rendered)
  }
  return boundInterfaceComponents().firstOrNull { bound -> !bound.isErasable() }
    ?.positionRefusal(rendered)
}

/**
 * ADR-245 decision 10: [this] when it is a WinRT delegate's own refusal (one that cannot cross at
 * all, or one read at a position no delegate crosses), which carries the delegate and why.
 */
internal fun BridgeType.winrtDelegateRefusalOrNull(): BridgeType.Unsupported? =
  (unwrapNullable() as? BridgeType.Unsupported)?.takeIf { refused ->
    refused.isGenericRefusal &&
      refused.boundRefusal == ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE
  }

/**
 * ADR-245: a hand-written route's refusal of a member whose lambda holds a bound value it cannot
 * carry ([erasedBoundRefusal]), under that wire's own code, reason and hint.
 */
internal fun ForwardBridgeTypeClassifier.boundLambdaRefusal(
  lambda: KSType,
): LegacyRefusedInterfaceBridgePair? {
  val refusal: BridgeType.Unsupported = erasedBoundRefusal(lambda) ?: return null
  val reason: ForwardPlanSkipReason = refusal.skipReason() ?: return null
  val detail: String? = refusal.skipDetail()
  return LegacyRefusedInterfaceBridgePair(
    kind = reason.toDiagnosticKind(ForwardSkipPosition.INPUT),
    reason = reason.diagnosticReason(detail),
    hint = reason.diagnosticHint(detail),
  )
}

/**
 * [erasedBoundRefusal] for the refused erased [type], read at every type argument of it (a `Flow`
 * element, a lambda's payload or result, a collection component) and named by the first bound
 * value that is the cause, as [type] spells it. Only the leaves are classified, so no `Flow` or
 * lambda is minted by asking.
 */
internal fun ForwardBridgeTypeClassifier.erasedBoundRefusal(type: KSType): BridgeType.Unsupported? {
  val expanded: KSType = type.expandAliases()
  // A generic `kotlin-winrt` type is refused as itself (`TypedEventHandler<S, R>`), so it is a
  // leaf here too, whatever its arguments hold.
  val projected: Boolean =
    (expanded.declaration as? KSClassDeclaration)?.isKotlinWinRTDeclaration() == true
  if (expanded.arguments.isEmpty() || projected) {
    return classify(expanded).erasedBoundRefusal(expanded.kotlinSpelling())
  }
  return expanded.arguments.firstNotNullOfOrNull { argument ->
    argument.type?.resolve()?.let { component -> erasedBoundRefusal(component) }
  }
}

/**
 * ADR-245 slice 5: whether this bound type crosses erased (a collection element, a `suspend` or
 * `Flow` value), as a plain Kotlin handle its `BoundBoxers` entry gives and its unboxer takes. A
 * GCHandle value going out needs a mint bridge (ADR-085), so only an implementable one does.
 */
internal fun BridgeType.BoundInterface.isErasable(): Boolean = when (wire) {
  BoundWire.GcHandle -> implementable
  is BoundWire.Com -> true
}

/**
 * Kotlin: ADR-245 decision 5 (out), the owned COM pointer of the WinRT object behind the `Any`
 * box [handle] (borrowed), or null when it holds anything else. The C# caller adopts it.
 */
internal fun kotlinWinRTTryUnbox(handle: String): String =
  "($handle.asStableRef<Any>().get() as? ${KotlinWinRTContract.WINRT_OBJECT})" +
    "?.let { winrt -> $DETACH(winrt).value.toCPointer<kotlinx.cinterop.CPointed>() }"

/**
 * Kotlin: ADR-245 decision 5 (in), the owned COM [pointer] adopted untyped into a Kotlin `Any`
 * handle, null when the runtime yields no object. Every reached projection ([types]) is
 * registered first, so the object arrives as its projected class rather than a generic wrapper; a
 * registration that throws releases the pointer, which nothing has taken yet.
 */
internal fun kotlinWinRTAdoptAny(
  pointer: String,
  types: Collection<BridgeType.BoundInterface>,
): String {
  val handles: String =
    types.joinToString { type -> "${type.qualifiedName}.${KotlinWinRTContract.TYPE_HANDLE}" }
  val raw = "$RAW_ADDRESS($pointer.toLong())"
  return "(try { listOf<Any>($handles) } catch (nugetFailure: Throwable) { " +
    "${KotlinWinRTContract.RELEASE_RAW}($raw); throw nugetFailure }).let { " +
    "${KotlinWinRTContract.ADOPT_UNTYPED}($raw)?.let(NugetHandles::retain) }"
}

/**
 * C#: ADR-245 decision 5 (out), `ReadAny`'s first arm: a Kotlin box over a WinRT object releases
 * the box and adopts the owned pointer [tryUnbox] hands out, as the object's own C# type. A null
 * pointer still means "not a WinRT object", so a throw (a closed reference, #631 review 1) is read
 * from the error slot, and releases the box before it is rethrown.
 */
internal fun csharpWinRTReadAnyArm(tryUnbox: String, dispose: String): List<String> = listOf(
  "            IntPtr winrt = $tryUnbox(handle, out IntPtr winrtError);",
  "            if (winrtError != IntPtr.Zero)",
  "            {",
  "                $dispose(handle);",
  "                throw NugetErrorNative.BuildException(winrtError);",
  "            }",
  "            if (winrt != IntPtr.Zero)",
  "            {",
  "                $dispose(handle);",
  "                return NugetWinRT.AdoptObject<object>(winrt);",
  "            }",
)

/**
 * C#: ADR-245 decision 5 (in), `WrapAnyReference`'s WinRT arm: every reached mapped class by type
 * ([mapped], as CsWinRT never makes it a projected object), then any CsWinRT object, handed to
 * [adopt] as one owned pointer. A null back means Kotlin adopted nothing; a throw comes back in the
 * error slot.
 */
internal fun csharpWinRTWrapAnyArm(mapped: List<String>, adopt: String): List<String> {
  val arm: List<String> = listOf(
    "            {",
    "                IntPtr adopted = $adopt(NugetWinRT.Give(value), out IntPtr winrtError);",
    "                if (winrtError != IntPtr.Zero) throw NugetErrorNative.BuildException(winrtError);",
    "                return adopted != IntPtr.Zero ? adopted : throw new " +
      "InvalidOperationException(\"Kotlin adopted no object for a WinRT value.\");",
    "            }",
  )
  fun test(winrtObject: String): String =
    (mapped + winrtObject).joinToString(" || ") { type -> "value is $type" }
  return listOf(
    "#if CSWINRT3_0",
    "            if (${test("global::WindowsRuntime.WindowsRuntimeObject")})",
    "#else",
    "            if (${test("global::WinRT.IWinRTObject")})",
    "#endif",
  ) + arm
}

/**
 * ADR-245: whether C# can constrain a type parameter by a type on this wire. An interface can be
 * named, and so can a class C# leaves unsealed: `System.Uri`, and a composable WinRT class, which
 * `kotlin-winrt` declares `open`. Every other runtime class is `sealed` in C# (CS0701).
 */
internal fun BoundWire.constrains(open: Boolean): Boolean = when (this) {
  BoundWire.GcHandle -> true
  is BoundWire.Com -> when (kind) {
    ComKind.INTERFACE, ComKind.MAPPED_CLASS -> true
    ComKind.RUNTIME_CLASS -> open
  }
}

/**
 * ADR-245 decision 5: whether `WrapAnyReference` matches a value on this wire by its own C# type,
 * ahead of the CsWinRT object test. A mapped class's .NET type (`System.Uri`) is no projected
 * object, so only its type finds it; a runtime class is one, so the object test does.
 */
internal val BoundWire.matchedByTypeAtAny: Boolean
  get() = when (this) {
    BoundWire.GcHandle -> false
    is BoundWire.Com -> when (kind) {
      ComKind.RUNTIME_CLASS -> false
      ComKind.MAPPED_CLASS -> true
      // A projected object implementing it is a CsWinRT object; a C# implementation is a C#
      // object, boxed as one, as `Any` boxes any C# value (ADR-245 decision 5).
      ComKind.INTERFACE -> false
    }
  }
