package io.github.xxfast.kotlin.native.nuget.processor.forward

/*
 * The one place a bound C# interface's wire is spelled (ADR-088, ADR-136). Every C# expression
 * that hands a bound value across, every `NugetMarshal` helper that does it for an erased position,
 * and every Kotlin helper name the reverse pipeline generates for it lives here, behind an
 * exhaustive `when (wire)`: a new [BoundWire] is a compile error at each spelling, and nowhere else.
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
 * C#: [csharpGive] through the `NugetMarshal` helper [csharpHelperMembers] declares. [owner] is the
 * qualifier, empty inside `NugetMarshal` itself.
 */
internal fun BoundWire.csharpGiveCall(value: String, owner: String = "NugetMarshal."): String =
  when (this) {
    BoundWire.GcHandle -> "${owner}GiveGcHandle($value)"
  }

/**
 * C#: the [csharpType] value behind [handle] Kotlin handed out, through the `NugetMarshal` helper
 * [csharpHelperMembers] declares. The helper releases what it read. [owner] as [csharpGiveCall].
 */
internal fun BoundWire.csharpTakeCall(
  csharpType: String,
  handle: String,
  owner: String = "NugetMarshal.",
): String = when (this) {
  BoundWire.GcHandle -> "${owner}TakeGcHandle<$csharpType>($handle)"
}

/**
 * C#: `Materialize<T>`'s read of an erased bound [csharpType] from [handle], the value one of the
 * `BoundUnboxers` (one per bound box, over [this] wires) handed back. Inside `NugetMarshal`.
 *
 * That branch is shared by every bound type, so the wires decide it together. With no bound box
 * `BoundUnboxers` is empty and the branch is dead; it keeps the spelling it has always had. Two
 * different wires cannot share one take, so mixing them fails here until the unboxers split.
 */
internal fun Collection<BoundWire>.csharpErasedTakeCall(csharpType: String, handle: String): String {
  val wires: List<BoundWire> = distinct()
  val wire: BoundWire = when (wires.size) {
    0 -> BoundWire.GcHandle
    1 -> wires.single()
    else -> error("Materialize<T> reads every bound type through one take; split it per wire: $wires")
  }
  return wire.csharpTakeCall(csharpType, handle, owner = "")
}

/**
 * C#: a synchronous return's statements, reading `nativeResult` as a [csharpType] and releasing it
 * before [exit]. `Target!` is safe by construction: Kotlin's `nuget{Iface}HandleOut` never yields a
 * handle over null, and v1 does not marshal a nullable bound interface result.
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
 * C#: the `NugetMarshal` members [csharpGiveCall] and [csharpTakeCall] name, one line each (ADR-239:
 * a bound C# interface at a callback or erased position).
 */
internal fun BoundWire.csharpHelperMembers(): List<String> = when (this) {
  BoundWire.GcHandle -> listOf(
    "        internal static T TakeGcHandle<T>(IntPtr handle)",
    "        {",
    "            GCHandle gcHandle = GCHandle.FromIntPtr(handle);",
    "            T value = (T)gcHandle.Target!;",
    "            gcHandle.Free();",
    "            return value;",
    "        }",
    "",
    "        internal static IntPtr GiveGcHandle(object value) => ${csharpGive("value")};",
    "",
  )
}

/**
 * Kotlin: the reverse pipeline's resolver for an incoming handle (ADR-088). It frees the handle and
 * returns the ORIGINAL Kotlin object on a token-probe hit; otherwise it wraps the handle in the
 * ADR-070 `{Iface}Handle`, whose cleaner owns it from here on.
 *
 * The reverse pipeline generates `nuget{Iface}Value` / `nuget{Iface}HandleOut` beside the interface
 * stub, in the stub's own Kotlin package. Both are `internal`, which is no obstacle: the reverse
 * bindings and this forward output compile into the same module. Fully qualified rather than
 * imported, matching how the plan emitter already names every other cross-package symbol.
 */
internal fun BridgeType.BoundInterface.valueHelper(): String = when (wire) {
  BoundWire.GcHandle ->
    "${qualifiedName.substringBeforeLast('.')}.nuget${qualifiedName.substringAfterLast('.')}Value"
}

/** Kotlin: [invocation]'s value handed out to C# as a fresh handle the receiver owns. */
internal fun BridgeType.BoundInterface.handleOutExpression(invocation: String): String =
  when (wire) {
    BoundWire.GcHandle ->
      "${qualifiedName.substringBeforeLast('.')}." +
          "nuget${qualifiedName.substringAfterLast('.')}HandleOut($invocation)"
  }
