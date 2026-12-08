package io.github.xxfast.kotlin.native.nuget.processor.forward

/*
 * The one place a bound C# interface's wire is spelled (ADR-088, ADR-136). Every C# expression
 * that hands a bound value across, every `NugetMarshal` helper that does it for an erased position,
 * and every Kotlin helper name the reverse pipeline generates for it lives here, behind an
 * exhaustive `when (wire)`: a new [BoundWire] is a compile error at each spelling, and nowhere
 * else.
 *
 * `ForwardBoundWireTest` holds the rest of `src/main` to that: no `GiveGcHandle`,
 * `TakeGcHandle` or bound-type `GCHandle.Alloc(` outside this file.
 */

/**
 * C#: [value] handed into Kotlin inline. The receiving side owns what this mints, so the sender
 * never frees it.
 */
internal fun BoundWire.csharpGive(value: String): String = when (this) {
  BoundWire.GcHandle -> "GCHandle.ToIntPtr(GCHandle.Alloc($value))"
}

/**
 * C#: free what [csharpGive] minted into [handle] when Kotlin never received it (ADR-245 decision
 * 4's throwing sibling: a later argument threw before the native call). Guarded on the zero a
 * hoisted local starts at and is put back to once the call returns, so a call that completed, or
 * a throw before the mint, frees nothing.
 */
internal fun BoundWire.csharpReleaseUnsent(handle: String): String = when (this) {
  BoundWire.GcHandle -> "if ($handle != IntPtr.Zero) GCHandle.FromIntPtr($handle).Free();"
}

/**
 * The wire the always-emitted `NugetMarshal` text is spelled for when a module has no bound box:
 * [csharpHelperMembers] and [csharpErasedTakeCall] render it either way, dead or not.
 */
private val UNBOUND_BASELINE: BoundWire = BoundWire.GcHandle

/**
 * C#: [csharpGive] through the C# helper [csharpHelperMembers] declares. [inMarshal] is a call
 * from inside the class that declares it, so the wire picks whether to qualify.
 */
internal fun BoundWire.csharpGiveCall(value: String, inMarshal: Boolean = false): String =
  when (this) {
    BoundWire.GcHandle -> "${if (inMarshal) "" else "NugetMarshal."}GiveGcHandle($value)"
  }

/**
 * C#: the [csharpType] value behind [handle] Kotlin handed out, through the C# helper
 * [csharpHelperMembers] declares. The helper releases what it read. [inMarshal] as
 * [csharpGiveCall].
 */
internal fun BoundWire.csharpTakeCall(
  csharpType: String,
  handle: String,
  inMarshal: Boolean = false,
): String = when (this) {
  BoundWire.GcHandle -> "${if (inMarshal) "" else "NugetMarshal."}TakeGcHandle<$csharpType>($handle)"
}

/**
 * C#: `NugetMarshal.FromHandle<T>`'s read of an erased bound [csharpType] from [handle], the value
 * one of the `BoundUnboxers` (one per bound box, carrying [this] wires) handed back.
 *
 * That branch is shared by every bound type, so the wires decide it together: each spells its
 * take, and they must agree. With no bound box `BoundUnboxers` is empty and the branch is dead; it
 * keeps the [UNBOUND_BASELINE] spelling it has always had.
 */
internal fun Collection<BoundWire>.csharpErasedTakeCall(
  csharpType: String,
  handle: String,
): String {
  val takes: List<String> = ifEmpty { listOf(UNBOUND_BASELINE) }
    .map { wire -> wire.csharpTakeCall(csharpType, handle, inMarshal = true) }
    .distinct()
  return takes.singleOrNull()
    ?: error("FromHandle<T> reads every bound type through one take, but the wires spell $takes")
}

/**
 * C#: a nullable [csharpType] read from [handle], the null pointer being the null (ADR-245 slice 2:
 * a nullable result, the mirror of ADR-238's nullable parameter). One expression, so a getter and a
 * method return compose it into their own exits.
 */
internal fun BoundWire.csharpTakeNullable(csharpType: String, handle: String): String =
  when (this) {
    BoundWire.GcHandle ->
      "$handle == IntPtr.Zero ? null : ${csharpTakeCall(csharpType, handle)}"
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
  }

/**
 * C#: the `NugetMarshal` members [csharpGiveCall] and [csharpTakeCall] name for [this] wires in
 * play, one line each (ADR-239: a bound C# interface at a callback or erased position). Emitted
 * whether or not a bound type is in hand, so no wire at all renders the [UNBOUND_BASELINE] members.
 */
internal fun Collection<BoundWire>.csharpHelperMembers(): List<String> =
  ifEmpty { listOf(UNBOUND_BASELINE) }.distinct().flatMap { wire ->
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
    }
  }

/**
 * Kotlin: [handle] resolved by the reverse pipeline (ADR-088). The resolver frees the handle and
 * returns the ORIGINAL Kotlin object on a token-probe hit; otherwise it wraps the handle in the
 * ADR-070 `{Iface}Handle`, whose cleaner owns it from here on.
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
}

/** Kotlin: [invocation]'s value handed out to C# as a fresh handle the receiver owns. */
internal fun BridgeType.BoundInterface.handleOutExpression(invocation: String): String =
  when (wire) {
    BoundWire.GcHandle ->
      "${qualifiedName.substringBeforeLast('.')}." +
          "nuget${qualifiedName.substringAfterLast('.')}HandleOut($invocation)"
  }

/** Kotlin: [handleOutExpression] for a nullable [invocation], a null handing out the null pointer. */
internal fun BridgeType.BoundInterface.nullableHandleOutExpression(invocation: String): String =
  "$invocation?.let { ${handleOutExpression("it")} }"
