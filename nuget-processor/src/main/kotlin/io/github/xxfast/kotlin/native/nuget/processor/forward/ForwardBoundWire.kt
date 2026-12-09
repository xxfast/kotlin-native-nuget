package io.github.xxfast.kotlin.native.nuget.processor.forward

import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.ACQUIRE_BORROWED
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.OWNED_POINTER
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.RAW_ADDRESS
import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract.RELEASE_RAW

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
 * function of the wire). A GCHandle payload keeps the shared `Object` segment it has always had.
 * A COM payload is an owned pointer no `StableRef` thunk may dispose, so it gets its own segment,
 * and with it its own thunk, whose ctx miss releases it ([csharpReleaseUnsent]).
 */
internal val BoundWire.callbackSegment: String
  get() = when (this) {
    BoundWire.GcHandle -> "Object"
    is BoundWire.Com -> "Com"
  }

/**
 * Whether a callback payload on this wire is freed by its own spelling ([csharpReleaseUnsent])
 * wherever the delegate does not read it: on a ctx miss (its thunk is its own, [callbackSegment]),
 * and on a throw from an earlier payload's read, the delegate claiming each slot before its read
 * ([csharpClaim]) so its `finally` releases only the slots no read reached. A COM conversion can
 * throw. A GCHandle payload shares the `Object` thunk and its text.
 */
internal val BoundWire.ownsCallbackSlot: Boolean
  get() = when (this) {
    BoundWire.GcHandle -> false
    is BoundWire.Com -> true
  }

/**
 * C#: [read] of a callback payload [slot] after zeroing it, through `NugetWinRT.Claim`, so the
 * delegate's `finally` releases only the slots no read reached. Zeroed BEFORE the read: `Adopt`
 * releases its pointer even when its conversion throws. [parameter] names the read's own lambda
 * parameter, minted clear of the delegate's names.
 */
internal fun csharpClaim(slot: String, parameter: String, read: (String) -> String): String =
  "NugetWinRT.Claim(ref $slot, static $parameter => ${read(parameter)})"

/**
 * The reason and hint a C# implementer bridge refuses a slot with when it awaits or emits a value
 * on this wire that it cannot carry erased (ADR-245 slice 5: only a GCHandle interface with no mint
 * bridge, see [isErasable]; every COM type is erasable, so its arm is never reached). Per wire, so
 * a WinRT runtime class is never called a C# interface.
 */
internal fun BoundWire.asyncSlotRefusal(): Pair<String, String> = when (this) {
  BoundWire.GcHandle ->
    "awaits or emits a bound C# interface, which is not marshalled yet" to
      "return the bound interface from a synchronous member instead"
  is BoundWire.Com ->
    "awaits or emits a WinRT runtime class, which is not carried at this position yet" to
      "return the runtime class from a synchronous member instead"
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
 * `Claim` zeroes a callback payload slot before its read ([csharpClaim]).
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
  "        internal static T Claim<T>(ref IntPtr slot, Func<IntPtr, T> read)",
  "        {",
  "            IntPtr claimed = slot;",
  "            slot = IntPtr.Zero;",
  "            return read(claimed);",
  "        }",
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
  is BoundWire.Com -> "$qualifiedName.wrap($ACQUIRE_BORROWED($RAW_ADDRESS($handle.toLong()))!!)"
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
    // `getRefPointer()` is owned (`AddRef`'d), for the converting thread's context; C# adopts it
    // and releases it, so a borrowed `pointer` never crosses (ADR-245 decision 4). A live object's
    // reference is never the zero address, so the pointer is non-null like the GCHandle wire's.
    is BoundWire.Com -> "($invocation).$OWNED_POINTER.toCPointer<kotlinx.cinterop.CPointed>()!!"
  }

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
 * ADR-245 decision 13: why a bound value skips at a position no route marshals, by wire. The
 * GCHandle wire names the position (or the missing mint bridge); a COM value at one is a shape no
 * route carries (a collection nested past one level, a WinRT type no `Any` arm reaches).
 */
internal fun BridgeType.BoundInterface.positionSkipReason(): ForwardPlanSkipReason = when (wire) {
  BoundWire.GcHandle ->
    if (implementable) ForwardPlanSkipReason.BOUND_INTERFACE_POSITION
    else ForwardPlanSkipReason.UNIMPLEMENTABLE_BOUND_INTERFACE
  is BoundWire.Com -> ForwardPlanSkipReason.WINRT_UNSUPPORTED_SHAPE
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
    "?.let { winrt -> winrt.$OWNED_POINTER.toCPointer<kotlinx.cinterop.CPointed>() }"

/**
 * Kotlin: ADR-245 decision 5 (in), the owned COM [pointer] adopted untyped into a Kotlin `Any`
 * handle, null when the runtime yields no object. Every reached projection ([types]) is
 * registered first, so the object arrives as its projected class rather than a generic wrapper.
 */
internal fun kotlinWinRTAdoptAny(
  pointer: String,
  types: Collection<BridgeType.BoundInterface>,
): List<String> {
  val handles: String =
    types.joinToString { type -> "${type.qualifiedName}.${KotlinWinRTContract.TYPE_HANDLE}" }
  return listOf(
    "listOf<Any>($handles)",
    "return ${KotlinWinRTContract.ADOPT_UNTYPED}($RAW_ADDRESS($pointer.toLong()))" +
      "?.let { adopted -> NugetHandles.retain(adopted) }",
  )
}

/**
 * C#: ADR-245 decision 5 (out), `ReadAny`'s first arm: a Kotlin box over a WinRT object releases
 * the box and adopts the owned pointer [tryUnbox] hands out, as the object's own C# type.
 */
internal fun csharpWinRTReadAnyArm(tryUnbox: String, dispose: String): List<String> = listOf(
  "            IntPtr winrt = $tryUnbox(handle);",
  "            if (winrt != IntPtr.Zero)",
  "            {",
  "                $dispose(handle);",
  "                return NugetWinRT.AdoptObject<object>(winrt);",
  "            }",
)

/**
 * C#: ADR-245 decision 5 (in), `WrapAnyReference`'s WinRT arm: every reached mapped class by type
 * ([mapped], as CsWinRT never makes it a projected object), then any CsWinRT object, handed to
 * [adopt] as one owned pointer. A null back means Kotlin adopted nothing.
 */
internal fun csharpWinRTWrapAnyArm(mapped: List<String>, adopt: String): List<String> {
  val give = "                IntPtr adopted = $adopt(NugetWinRT.Give(value));"
  val arm: List<String> = listOf(
    "            {",
    give,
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
    }
  }
