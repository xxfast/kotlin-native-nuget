package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.forward.BoundWire
import io.github.xxfast.kotlin.native.nuget.processor.forward.ErasedUnboxTable
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpErasedTakeCall
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpGiveCall
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpHelperMembers
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpHelperMembersKey
import io.github.xxfast.kotlin.native.nuget.processor.forward.CSHARP_REPORTED
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpTakeCall
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpBoxPairCall
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpBoxPairParameters
import io.github.xxfast.kotlin.native.nuget.processor.forward.erasedUnboxTable
import io.github.xxfast.kotlin.native.nuget.processor.forward.isWinRT
import io.github.xxfast.kotlin.native.nuget.processor.forward.boxPairReportsFailure
import io.github.xxfast.kotlin.native.nuget.processor.nonNullStringOrThrow

internal fun StringBuilder.renderMarshalHelper(helper: CirMarshalHelper) {
  appendLine("    internal static class NugetMarshal")
  appendLine("    {")
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_string\")]")
  appendLine("        private static extern IntPtr Native_unwrap_string(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_byte\")]")
  appendLine("        private static extern sbyte nuget_unwrap_byte(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_ubyte\")]")
  appendLine("        private static extern byte nuget_unwrap_ubyte(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_short\")]")
  appendLine("        private static extern short nuget_unwrap_short(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_ushort\")]")
  appendLine("        private static extern ushort nuget_unwrap_ushort(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_int\")]")
  appendLine("        private static extern int Native_unwrap_int(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_uint\")]")
  appendLine("        private static extern uint nuget_unwrap_uint(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_long\")]")
  appendLine("        private static extern long Native_unwrap_long(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_ulong\")]")
  appendLine("        private static extern ulong nuget_unwrap_ulong(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_float\")]")
  appendLine("        private static extern float Native_unwrap_float(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_double\")]")
  appendLine("        private static extern double Native_unwrap_double(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_bool\")]")
  appendLine("        [return: MarshalAs(UnmanagedType.I1)]")
  appendLine("        private static extern bool Native_unwrap_bool(IntPtr handle);")
  appendLine()
  // ADR-098 part B: a bare `char` return marshals as one ANSI byte, which loses every non-ASCII
  // character outright (U+FFFD). Kotlin's `KChar` is `unsigned short`, so the explicit U2 width
  // is what makes the two sides agree -- ADR-069's `[MarshalAs(UnmanagedType.I1)]` on `bool`,
  // same class of bug, same shape of fix.
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_char\")]")
  appendLine("        [return: MarshalAs(UnmanagedType.U2)]")
  appendLine("        private static extern char nuget_unwrap_char(IntPtr handle);")
  appendLine()
  // ADR-094 amendment: the enum `Factories` entries read the Kotlin enum object's ordinal and
  // release the handle, success or failure, since the entry owns what `Materialize<T>` hands it.
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_enum_ordinal\")]")
  appendLine("        private static extern int nuget_unwrap_enum_ordinal(IntPtr handle);")
  appendLine()
  // ADR-239: Instant, Duration and Uuid at an erased position, over their ordinary wires (.NET
  // ticks, ticks, RFC 9562 text).
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_instant\")]")
  appendLine("        private static extern long nuget_unwrap_instant(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_duration\")]")
  appendLine("        private static extern long nuget_unwrap_duration(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_unwrap_uuid\")]")
  appendLine("        private static extern IntPtr nuget_unwrap_uuid(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_instant\")]")
  appendLine("        private static extern IntPtr nuget_wrap_instant(long ticks);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_duration\")]")
  appendLine("        private static extern IntPtr nuget_wrap_duration(long ticks);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_uuid\")]")
  appendLine("        private static extern IntPtr nuget_wrap_uuid(string text);")
  appendLine()
  appendLine("        internal static int UnwrapEnumOrdinal(IntPtr handle)")
  appendLine("            => UnwrapEnumOrdinal(new NugetKotlinHandle(handle));")
  appendLine()
  appendLine("        internal static int UnwrapEnumOrdinal(NugetKotlinHandle handle)")
  appendLine("        {")
  appendLine("            try { return nuget_unwrap_enum_ordinal(handle.DangerousGetHandle()); }")
  appendLine("            finally { handle.Dispose(); }")
  appendLine("        }")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_dispose\")]")
  appendLine("        private static extern void Native_dispose(IntPtr handle);")
  appendLine()
  // ADR-120: the live `StableRef` count the Kotlin side keeps behind `NugetHandles`. `internal`,
  // matching `NugetBridgeState.ReleasedCount`; the shim compiles into the consumer, so its own
  // code and its tests can read it. Baseline is whatever the process already holds: compare
  // deltas, not absolutes.
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_live_handles\")]")
  appendLine("        private static extern long Native_live_handles();")
  appendLine()
  appendLine("        /// <summary>The number of Kotlin StableRef handles the forward bridge currently holds.</summary>")
  appendLine("        internal static long LiveHandles => Native_live_handles();")
  appendLine()
  // ADR-186: frozen `nuget_*` ABI, rendered for every library beside `LiveHandles` (it used to sit
  // on `NugetBridge`, which only renders when a C#-implementable interface exists, so a consumer
  // following the leak-check docs got CS0103). ADR-084's release is cleaner-driven and lands on a
  // *later* Kotlin GC round, so callers loop.
  appendLine(
    "        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, " +
      "EntryPoint = \"nuget_gc_collect\")]",
  )
  appendLine("        private static extern void Native_GcCollect();")
  appendLine()
  appendLine(
    "        /// <summary>Runs one Kotlin GC round. Cleaner-driven releases may land on a later " +
      "round.</summary>",
  )
  appendLine("        internal static void GcCollect() => Native_GcCollect();")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_string\")]")
  appendLine("        private static extern IntPtr nuget_wrap_string(string value);")
  appendLine()
  // The reverse of a string argument: a callback's or a C#-implemented interface member's non-null
  // `String` result, boxed for Kotlin. A null there used to reach `nuget_wrap_string`, which reads
  // a non-null Kotlin `String`, and the `NullPointerException` it raised inside the callback was
  // uncaught and took the process down. The guard throws on the managed side instead, where the
  // callback's own fault path carries it back to the C# caller.
  appendLine(
    "        public static IntPtr WrapString(string value) => " +
      "nuget_wrap_string(${nonNullStringOrThrow("value")});",
  )
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_int\")]")
  appendLine("        private static extern IntPtr nuget_wrap_int(int value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_long\")]")
  appendLine("        private static extern IntPtr nuget_wrap_long(long value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_float\")]")
  appendLine("        private static extern IntPtr nuget_wrap_float(float value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_double\")]")
  appendLine("        private static extern IntPtr nuget_wrap_double(double value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_bool\")]")
  appendLine("        private static extern IntPtr nuget_wrap_bool([MarshalAs(UnmanagedType.I1)] bool value);")
  appendLine()
  // ADR-098 part A: the write half of the six narrow primitives `FromHandle<T>` has always read.
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_byte\")]")
  appendLine("        private static extern IntPtr nuget_wrap_byte(sbyte value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_ubyte\")]")
  appendLine("        private static extern IntPtr nuget_wrap_ubyte(byte value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_short\")]")
  appendLine("        private static extern IntPtr nuget_wrap_short(short value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_ushort\")]")
  appendLine("        private static extern IntPtr nuget_wrap_ushort(ushort value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_uint\")]")
  appendLine("        private static extern IntPtr nuget_wrap_uint(uint value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_ulong\")]")
  appendLine("        private static extern IntPtr nuget_wrap_ulong(ulong value);")
  appendLine()
  // ADR-098 part B: same U2 width directive as the unwrap side, on a by-value parameter.
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_wrap_char\")]")
  appendLine("        private static extern IntPtr nuget_wrap_char([MarshalAs(UnmanagedType.U2)] char value);")
  appendLine()
  // ADR-094: the reflection-free materialisation table. One statically written line per concrete
  // wrapper, so the trimmer keeps each constructor and the AOT compiler pre-compiles it. A plain
  // static field initializer is enough: the CLR runs the type initializer before the first access
  // to any static member of NugetMarshal, and every read goes through Materialize<T> below.
  appendLine(
    "        internal static readonly System.Collections.Generic.Dictionary<Type, " +
        "Func<NugetKotlinHandle, object>> Factories =",
  )
  appendLine(
    "            new System.Collections.Generic.Dictionary<Type, " +
        "Func<NugetKotlinHandle, object>>",
  )
  appendLine("        {")
  for (entry in helper.factories) {
    // Issue #40: a sealed base has no handle constructor, so it routes through the discriminator
    // the sealed renderer already emits for it rather than through `new`.
    // ADR-171: a value class is a record struct with no handle constructor; its `NugetUnbox` reads
    // the boxed Kotlin value back and disposes the handle.
    // ADR-246: each row keyed as its declaration, so a Windows-only type gates its row too.
    region("            ", "decl:${entry.qualifiedTypeName}") {
      appendLine(
        "            [typeof(global::${entry.qualifiedTypeName})] = " +
            "static handle => ${entry.construct()},",
      )
    }
  }
  // ADR-245 decision 7: a `kotlin-winrt` enum, its raw value read and cast to the CsWinRT enum.
  helper.winrtEnums.forEach { enum ->
    region("            ", enum.regionKey, winrt = true) {
      appendLine("            [typeof(${enum.csharpType})] = static handle => ${enum.read},")
    }
  }
  appendLine("        };")
  appendLine()
  // ADR-171: the write-side twin of `Factories`, one statically written line per value class, so
  // it is trimmer- and AOT-safe on the same argument. Keyed on the value's RUNTIME type by
  // `Wrap<T>`, so one entry covers `T = V`, `T = V?` and `T = object`.
  appendLine("        internal static readonly System.Collections.Generic.Dictionary<Type, Func<object, IntPtr>> Boxers =")
  appendLine("            new System.Collections.Generic.Dictionary<Type, Func<object, IntPtr>>")
  appendLine("        {")
  helper.boxers.forEach { boxer ->
    region("            ", "decl:$boxer") {
      appendLine(
        "            [typeof(global::$boxer)] = static value => " +
            "global::$boxer.NugetBox((global::$boxer)value),",
      )
    }
  }
  // ADR-094 (write side): an enum unboxes to itself, lowers to its ordinal, and crosses through
  // its own box export; an out-of-range ordinal (`(Mood)99`) throws through the error slot.
  helper.enumBoxers.forEach { boxer ->
    val type: String = "global::${boxer.qualifiedTypeName}"
    region("            ", "decl:${boxer.qualifiedTypeName}") {
      appendLine(
        "            [typeof($type)] = static value => NugetErrorNative.Check(" +
            "${boxer.boxImport.name}((int)($type)value, out IntPtr error), error),",
      )
    }
  }
  // ADR-245 decision 7: a `kotlin-winrt` enum boxes its raw value, any value, named or not.
  helper.winrtEnums.forEach { enum ->
    region("            ", enum.regionKey, winrt = true) {
      appendLine(
        "            [typeof(${enum.csharpType})] = static value => " +
          "${enum.boxName}((${enum.raw})(${enum.csharpType})value),",
      )
    }
  }
  appendLine("        };")
  appendLine()
  helper.enumBoxers.forEach { boxer ->
    region("        ", "decl:${boxer.qualifiedTypeName}.box") { renderDllImport(boxer.boxImport) }
  }
  helper.winrtEnums.forEach { enum ->
    region("        ", enum.regionKey, winrt = true) {
      val dllImport = "        [DllImport(\"${helper.libraryName}\", " +
        "CallingConvention = CallingConvention.Cdecl, EntryPoint = "
      appendLine("$dllImport\"${enum.boxEntry}\")]")
      appendLine("        private static extern IntPtr ${enum.boxName}(${enum.raw} value);")
      appendLine()
      appendLine("$dllImport\"${enum.unboxEntry}\")]")
      appendLine("        private static extern ${enum.raw} ${enum.unboxName}(IntPtr handle);")
      appendLine()
    }
  }
  helper.flowArgumentImports.forEach { import ->
    region("        ", "helper:import.${import.entryPoint}") { renderDllImport(import) }
  }
  // ADR-239: a bound C# interface at an erased position: the GCHandle wire (ADR-088) behind a
  // Kotlin handle, through the two generated exports per interface.
  // ADR-245: a COM box's regions are tagged `winrt`, since its type only compiles where the
  // projection does.
  // #631 review 1 / review of #632: a wire whose box or unbox can throw reports through an error
  // slot ([boxPairReportsFailure]), checked by `Reported` before any pointer is used.
  helper.boundBoxes.forEachIndexed { index, bound ->
    region("        ", boundKey(bound), winrt = bound.wire.isWinRT) {
      appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${bound.boxEntry}\")]")
      appendLine("        private static extern IntPtr ${boundBoxName(helper, index, bound)}(${bound.wire.csharpBoxPairParameters("gcHandle")});")
      appendLine()
      appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"${bound.unboxEntry}\")]")
      appendLine("        private static extern IntPtr ${boundUnboxName(helper, index, bound)}(${bound.wire.csharpBoxPairParameters("handle")});")
      appendLine()
    }
  }
  // ADR-239: a `Throwable` at an erased position, over the two generated throwable exports.
  helper.throwableEntries?.let { (envelope, fromText) ->
    region("        ", "helper:NugetMarshal.throwable") {
      appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$envelope\")]")
      appendLine("        private static extern IntPtr Native_throwable_envelope(IntPtr handle);")
      appendLine()
      appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$fromText\")]")
      appendLine("        private static extern IntPtr Native_throwable_from_text([MarshalAs(UnmanagedType.LPUTF8Str)] string text);")
      appendLine()
    }
  }
  appendLine("        internal static readonly System.Collections.Generic.Dictionary<Type, Func<object, IntPtr>> BoundBoxers =")
  appendLine("            new System.Collections.Generic.Dictionary<Type, Func<object, IntPtr>>")
  appendLine("        {")
  helper.boundBoxes.forEachIndexed { index, bound ->
    val given: String = bound.wire.csharpGiveCall("value", inMarshal = true)
    val boxed: String = bound.wire.csharpBoxPairCall(boundBoxName(helper, index, bound), given)
    region("            ", boundKey(bound), winrt = bound.wire.isWinRT) {
      appendLine("            [typeof(${bound.csharpType})] = static value => $boxed,")
    }
  }
  appendLine("        };")
  appendLine()
  appendLine("        internal static readonly System.Collections.Generic.Dictionary<Type, Func<IntPtr, IntPtr>> BoundUnboxers =")
  appendLine("            new System.Collections.Generic.Dictionary<Type, Func<IntPtr, IntPtr>>")
  appendLine("        {")
  helper.boundBoxes.forEachIndexed { index, bound ->
    if (bound.wire.erasedUnboxTable != ErasedUnboxTable.BOUND_UNBOXERS) return@forEachIndexed
    region("            ", boundKey(bound)) {
      appendLine("            [typeof(${bound.csharpType})] = static handle => ${boundUnboxName(helper, index, bound)}(handle),")
    }
  }
  appendLine("        };")
  appendLine()
  // ADR-245 decision 3: a COM value read at an erased position is adopted outright, so its pointer
  // never reaches `BoundUnboxers`' GCHandle read. Rendered only once a COM box exists.
  val comBoxes: List<IndexedValue<CirBoundBox>> = helper.boundBoxes.withIndex()
    .filter { (_, bound) -> bound.wire.erasedUnboxTable == ErasedUnboxTable.COM_UNBOXERS }
  if (comBoxes.isNotEmpty()) region("        ", "helper:NugetMarshal.ComUnboxers", winrt = true) {
    appendLine("        internal static readonly System.Collections.Generic.Dictionary<Type, Func<IntPtr, object>> ComUnboxers =")
    appendLine("            new System.Collections.Generic.Dictionary<Type, Func<IntPtr, object>>")
    appendLine("        {")
    comBoxes.forEach { (index, bound) ->
      val adopted: String =
        bound.wire.csharpTakeCall(
          bound.csharpType,
          bound.wire.csharpBoxPairCall(boundUnboxName(helper, index, bound), "handle"),
        )
      appendLine("            [typeof(${bound.csharpType})] = static handle => $adopted,")
    }
    appendLine("        };")
    appendLine()
    // The check every COM box and unbox call makes; the COM entries of `BoundBoxers` share it.
    if (comBoxes.any { (_, bound) -> bound.wire.boxPairReportsFailure }) {
      CSHARP_REPORTED.forEach(::appendLine)
    }
  }
  // ADR-239: the closed collections an erased position carries, keyed by their static type. Indexer
  // initialisers, so two Kotlin spellings with one C# type (`List<String>` and `List<String?>`)
  // write one entry instead of throwing at type initialisation.
  appendLine("        internal static readonly System.Collections.Generic.Dictionary<Type, Func<IntPtr, object>> CollectionReaders =")
  appendLine("            new System.Collections.Generic.Dictionary<Type, Func<IntPtr, object>>")
  appendLine("        {")
  helper.boxedCollections.forEach { collection ->
    region("            ", "helper:collection.${collection.type}") {
      appendLine("            [typeof(${collection.type})] = static handle => ${collection.read},")
    }
  }
  appendLine("        };")
  appendLine()
  appendLine("        internal static readonly System.Collections.Generic.Dictionary<Type, Func<object, IntPtr>> CollectionWriters =")
  appendLine("            new System.Collections.Generic.Dictionary<Type, Func<object, IntPtr>>")
  appendLine("        {")
  helper.boxedCollections.forEach { collection ->
    region("            ", "helper:collection.${collection.type}") {
      appendLine("            [typeof(${collection.type})] = static value => ${collection.write},")
    }
  }
  appendLine("        };")
  appendLine()
  // ADR-239: a bound C# interface at a callback position crosses as a GCHandle (ADR-088): the
  // receiving side takes the target and frees the handle; the sending side allocates a fresh one.
  // ADR-246: one wire renders the same members on every producer (a baseline with no box at all),
  // so the region is keyed by the wire and never gated by rule (b).
  val wires: List<BoundWire> = helper.boundBoxes.map { bound -> bound.wire }
  region("        ", wires.csharpHelperMembersKey()) {
    wires.csharpHelperMembers().forEach { line -> appendLine(line) }
  }
  renderAnyWire(helper)
  appendLine("        internal static T Materialize<T>(IntPtr handle)")
  appendLine("        {")
  // ADR-171: `T = V?` is `Nullable<V>`, which never equals the `typeof(V)` key.
  appendLine("            Type key = Nullable.GetUnderlyingType(typeof(T)) ?? typeof(T);")
  // ADR-173: a C#-implemented interface came back through an erased route. Probe the token BEFORE
  // the interface's own `Factories` entry, or a C# `Dog` returns as a fresh backing `Pet`; probe on
  // a `Factories` miss too (`T = Dog`, `T = object`). A value class (ADR-171) is a value type and
  // never pays the P/Invoke, and `T = Cat` (a non-interface hit) is unchanged. The probe disposes
  // the transfer handle on a hit.
  appendLine("            if (!key.IsValueType && (key.IsInterface || !Factories.ContainsKey(key))")
  appendLine("                && TryResolveCSharpObject(handle, out object original))")
  appendLine("                return (T)original;")
  appendLine("            var owned = new NugetKotlinHandle(handle);")
  appendLine("            try")
  appendLine("            {")
  appendLine(
    "                if (Factories.TryGetValue(key, out " +
        "Func<NugetKotlinHandle, object>? factory)) return (T)factory(owned);",
  )
  // ADR-199: an instantiation only the consumer chose (`Crate<Outcome<long>>`) has no static
  // entry; its generated static constructor filled this slot the first time it was used.
  if (helper.includesFactorySlot) region(
    "                ",
    "helper:NugetMarshal.Materialize.factorySlot",
  ) {
    appendLine("                Func<NugetKotlinHandle, object>? slot = NugetFactory<T>.Create;")
    appendLine("                if (slot != null) return (T)slot(owned);")
  }
  appendLine(
    "                throw new NotSupportedException($\"No generated factory materialises " +
        "{typeof(T)} from a Kotlin handle\");",
  )
  appendLine("            }")
  // A factory can throw before or after constructing a wrapper. Both share this owner, so
  // cleanup releases exactly once even if that wrapper is subsequently disposed or finalized.
  appendLine("            catch { owned.Dispose(); throw; }")
  appendLine("        }")
  appendLine()
  appendLine("        public static T FromHandle<T>(IntPtr handle)")
  appendLine("        {")
  appendLine("            if (handle == IntPtr.Zero) return default!;")
  // ADR-237: `T = object` is a Kotlin `Any`, read by the box's runtime kind.
  appendLine("            if (typeof(T) == typeof(object)) return (T)ReadAny(handle)!;")
  // ADR-239: the three known scalars, on the underlying so `DateTimeOffset?` takes the same read,
  // then a closed collection by its static type.
  appendLine("            Type scalar = Nullable.GetUnderlyingType(typeof(T)) ?? typeof(T);")
  appendLine("            if (scalar == typeof(DateTimeOffset))")
  appendLine("            {")
  appendLine("                long ticks = nuget_unwrap_instant(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)new DateTimeOffset(ticks, TimeSpan.Zero);")
  appendLine("            }")
  appendLine("            if (scalar == typeof(TimeSpan))")
  appendLine("            {")
  appendLine("                long ticks = nuget_unwrap_duration(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)new TimeSpan(ticks);")
  appendLine("            }")
  appendLine("            if (scalar == typeof(Guid))")
  appendLine("            {")
  appendLine("                Guid uuid = Guid.Parse(Marshal.PtrToStringUTF8(nuget_unwrap_uuid(handle))!);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)uuid;")
  appendLine("            }")
  // ADR-239: a Kotlin `ByteArray` box, copied out (and disposed) by `ReadBytes`.
  if (helper.includesBytes) region("            ", "helper:NugetMarshal.FromHandle.bytes") {
    appendLine("            if (typeof(T) == typeof(byte[])) return (T)(object)ReadBytes(handle);")
  }
  if (helper.throwableEntries != null) region(
    "            ",
    "helper:NugetMarshal.FromHandle.throwable",
  ) {
    appendLine("            if (typeof(Exception).IsAssignableFrom(typeof(T)))")
    appendLine("            {")
    appendLine("                IntPtr envelope = Native_throwable_envelope(handle);")
    appendLine("                Native_dispose(handle);")
    appendLine("                return (T)(object)NugetErrorNative.BuildException(envelope);")
    appendLine("            }")
  }
  // ADR-245 decision 3: ahead of `BoundUnboxers`, so a COM type never reaches its GCHandle read.
  // The Kotlin box is disposed whatever the adopt does; the adopt releases the pointer itself.
  if (comBoxes.isNotEmpty()) region(
    "            ",
    "helper:NugetMarshal.FromHandle.com",
    winrt = true,
  ) {
    appendLine("            if (ComUnboxers.TryGetValue(typeof(T), out Func<IntPtr, object>? unboxCom))")
    appendLine("            {")
    appendLine("                try")
    appendLine("                {")
    appendLine("                    return (T)unboxCom(handle);")
    appendLine("                }")
    appendLine("                finally")
    appendLine("                {")
    appendLine("                    Native_dispose(handle);")
    appendLine("                }")
    appendLine("            }")
  }
  appendLine("            if (BoundUnboxers.TryGetValue(typeof(T), out Func<IntPtr, IntPtr>? unboxBound))")
  appendLine("            {")
  appendLine("                IntPtr boundGcHandle = unboxBound(handle);")
  appendLine("                Native_dispose(handle);")
  val taken: String = helper.boundBoxes.map { bound -> bound.wire }
    .csharpErasedTakeCall("T", "boundGcHandle")
  appendLine("                return $taken;")
  appendLine("            }")
  appendLine("            if (CollectionReaders.TryGetValue(typeof(T), out Func<IntPtr, object>? readCollection))")
  appendLine("                return (T)readCollection(handle);")
  appendLine("            // ADR-067: a nullable VALUE element (e.g. StateFlow<int?>) instantiates T as")
  appendLine("            // Nullable<int>; typeof(T) never equals typeof(int) for that T, so the plain")
  appendLine("            // per-primitive dispatch below would fall through to the Activator branch and")
  appendLine("            // throw MissingMethodException. Dispatch on the underlying type first, reusing")
  appendLine("            // the same box readers; a null reference element needs no such branch (its")
  appendLine("            // `default!` is already null and its non-null path constructs normally below).")
  appendLine("            Type? nullableUnderlying = Nullable.GetUnderlyingType(typeof(T));")
  appendLine("            if (nullableUnderlying != null)")
  appendLine("            {")
  appendLine("                if (nullableUnderlying == typeof(sbyte))")
  appendLine("                {")
  appendLine("                    sbyte result = nuget_unwrap_byte(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(byte))")
  appendLine("                {")
  appendLine("                    byte result = nuget_unwrap_ubyte(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(short))")
  appendLine("                {")
  appendLine("                    short result = nuget_unwrap_short(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(ushort))")
  appendLine("                {")
  appendLine("                    ushort result = nuget_unwrap_ushort(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(int))")
  appendLine("                {")
  appendLine("                    int result = Native_unwrap_int(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(uint))")
  appendLine("                {")
  appendLine("                    uint result = nuget_unwrap_uint(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(long))")
  appendLine("                {")
  appendLine("                    long result = Native_unwrap_long(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(ulong))")
  appendLine("                {")
  appendLine("                    ulong result = nuget_unwrap_ulong(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(float))")
  appendLine("                {")
  appendLine("                    float result = Native_unwrap_float(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(double))")
  appendLine("                {")
  appendLine("                    double result = Native_unwrap_double(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("                if (nullableUnderlying == typeof(bool))")
  appendLine("                {")
  appendLine("                    bool result = Native_unwrap_bool(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  // ADR-098 part B: the one kind FromHandle never dispatched, which made a `List<char>` return
  // fall through to Materialize<char> and throw NotSupportedException.
  appendLine("                if (nullableUnderlying == typeof(char))")
  appendLine("                {")
  appendLine("                    char result = nuget_unwrap_char(handle);")
  appendLine("                    Native_dispose(handle);")
  appendLine("                    return (T)(object)result;")
  appendLine("                }")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(string))")
  appendLine("            {")
  appendLine("                IntPtr strPtr = Native_unwrap_string(handle);")
  appendLine("                string result = Marshal.PtrToStringUTF8(strPtr)!;")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(sbyte))")
  appendLine("            {")
  appendLine("                sbyte result = nuget_unwrap_byte(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(byte))")
  appendLine("            {")
  appendLine("                byte result = nuget_unwrap_ubyte(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(short))")
  appendLine("            {")
  appendLine("                short result = nuget_unwrap_short(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(ushort))")
  appendLine("            {")
  appendLine("                ushort result = nuget_unwrap_ushort(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(int))")
  appendLine("            {")
  appendLine("                int result = Native_unwrap_int(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(uint))")
  appendLine("            {")
  appendLine("                uint result = nuget_unwrap_uint(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(long))")
  appendLine("            {")
  appendLine("                long result = Native_unwrap_long(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(ulong))")
  appendLine("            {")
  appendLine("                ulong result = nuget_unwrap_ulong(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(float))")
  appendLine("            {")
  appendLine("                float result = Native_unwrap_float(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(double))")
  appendLine("            {")
  appendLine("                double result = Native_unwrap_double(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(bool))")
  appendLine("            {")
  appendLine("                bool result = Native_unwrap_bool(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            if (typeof(T) == typeof(char))")
  appendLine("            {")
  appendLine("                char result = nuget_unwrap_char(handle);")
  appendLine("                Native_dispose(handle);")
  appendLine("                return (T)(object)result;")
  appendLine("            }")
  appendLine("            return Materialize<T>(handle);")
  appendLine("        }")
  appendLine()
  appendLine("        public static void Dispose(IntPtr handle) => Native_dispose(handle);")
  appendLine()
  // ADR-228: one extern call over a freshly minted box of [value], released after the call.
  appendLine(
    "        internal static TResult WithBox<TValue, TResult>(" +
      "TValue value, Func<IntPtr, TResult> call)"
  )
  appendLine("        {")
  appendLine("            IntPtr box = Wrap<TValue>(value, out bool owned);")
  appendLine("            try { return call(box); }")
  appendLine("            finally { if (owned && box != IntPtr.Zero) Dispose(box); }")
  appendLine("        }")
  appendLine()
  appendLine("        internal delegate TResult BoxedCall<TResult>(IntPtr box, out IntPtr error);")
  appendLine()
  appendLine(
    "        internal static TResult WithBox<TValue, TResult>(" +
      "TValue value, BoxedCall<TResult> call, out IntPtr error)"
  )
  appendLine("        {")
  appendLine("            IntPtr box = Wrap<TValue>(value, out bool owned);")
  appendLine("            try { return call(box, out error); }")
  appendLine("            finally { if (owned && box != IntPtr.Zero) Dispose(box); }")
  appendLine("        }")
  appendLine()
  // One extern call over a handle minted for it (a struct's collection, bytes or interface
  // underlying), released after the call.
  appendLine(
    "        internal static TResult WithHandle<TResult>(IntPtr handle, Func<IntPtr, TResult> call)"
  )
  appendLine("        {")
  appendLine("            try { return call(handle); }")
  appendLine("            finally { if (handle != IntPtr.Zero) Dispose(handle); }")
  appendLine("        }")
  appendLine()
  appendLine(
    "        internal static TResult WithHandle<TResult>(" +
      "IntPtr handle, BoxedCall<TResult> call, out IntPtr error)"
  )
  appendLine("        {")
  appendLine("            try { return call(handle, out error); }")
  appendLine("            finally { if (handle != IntPtr.Zero) Dispose(handle); }")
  appendLine("        }")
  appendLine()
  // ADR-073: the boxing switch shared by CreateList/CreateSet/CreateMap, so a future component
  // type is added in exactly one place.
  // ADR-245 slice 2: [minted] is evaluated before this runs, so `owned` turns true only once the
  // producing call has returned a handle.
  appendLine("        private static IntPtr Owning(IntPtr minted, out bool owned)")
  appendLine("        {")
  appendLine("            owned = true;")
  appendLine("            return minted;")
  appendLine("        }")
  appendLine()
  // ADR-099: `owned` reports whether this call MINTED the box. A freshly wrapped primitive/string
  // and a nested collection's handle are the caller's to dispose the instant `Add`/`Put` has
  // dereferenced them; an INugetHandle's `Handle` is the C# wrapper's own live handle and disposing
  // it would be a use-after-free on the next use of that wrapper.
  appendLine("        internal static IntPtr Wrap<T>(T value, out bool owned)")
  appendLine("        {")
  // ADR-083: the null pointer is the null component, for every component kind. The dispatch below
  // is on the *underlying* type because typeof(int?) != typeof(int), so without the normalization
  // a T of `int?` would miss every branch and fall into the reflective _handle fallback.
  appendLine("            owned = false;")
  appendLine("            if (value == null) return IntPtr.Zero;")
  // ADR-237: `T = object` is a Kotlin `Any`, written by the value's runtime type.
  appendLine("            if (typeof(T) == typeof(object)) return WrapAny(value, out owned);")
  appendLine("            var type = Nullable.GetUnderlyingType(typeof(T)) ?? typeof(T);")
  // ADR-099: a nested collection component arrives already boxed -- its handle IS the box, minted
  // by this call site's own projection, so this factory owns it.
  // ADR-245 slice 2: every minting arm below reports `owned` through [Owning], which runs only once
  // the producing call has returned. `owned` is an `out`, so an early `owned = true` reached the
  // caller's `finally` even when a boxer, a nested writer or a `nuget_wrap_*` export threw, and it
  // disposed the IntPtr.Zero it never received (the `Boxers` arm's rule, ADR-171).
  appendLine("            if (type == typeof(IntPtr)) return Owning((IntPtr)(object)value!, out owned);")
  appendLine("            if (type == typeof(string)) return Owning(nuget_wrap_string((string)(object)value!), out owned);")
  // ADR-239: the three known scalars and a closed collection by its static type, each minted here.
  appendLine("            if (type == typeof(DateTimeOffset)) return Owning(nuget_wrap_instant(((DateTimeOffset)(object)value!).UtcTicks), out owned);")
  appendLine("            if (type == typeof(TimeSpan)) return Owning(nuget_wrap_duration(((TimeSpan)(object)value!).Ticks), out owned);")
  appendLine("            if (type == typeof(Guid)) return Owning(nuget_wrap_uuid(((Guid)(object)value!).ToString()), out owned);")
  appendLine("            if (CollectionWriters.TryGetValue(typeof(T), out Func<object, IntPtr>? writeCollection)) return Owning(writeCollection(value!), out owned);")
  appendLine("            if (BoundBoxers.TryGetValue(typeof(T), out Func<object, IntPtr>? boxBound)) return Owning(boxBound(value!), out owned);")
  if (helper.throwableEntries != null) region(
    "            ",
    "helper:NugetMarshal.Wrap.throwable",
  ) {
    // ADR-241: an exported exception type is an Exception AND a Kotlin-backed wrapper; its handle
    // (the `INugetHandle` arm below) keeps the Kotlin object's identity, so only a managed
    // exception crosses as text.
    appendLine("            if (value is Exception exception && value is not INugetHandle) return Owning(Native_throwable_from_text((exception.GetType().FullName ?? \"System.Exception\") + \": \" + exception.Message), out owned);")
  }
  // ADR-239: a `byte[]` at an erased position, copied into a fresh Kotlin `ByteArray`.
  if (helper.includesBytes) region("            ", "helper:NugetMarshal.Wrap.bytes") {
    appendLine("            if (type == typeof(byte[])) return Owning(CreateBytes((byte[])(object)value!), out owned);")
  }
  appendLine("            if (type == typeof(int)) return Owning(nuget_wrap_int((int)(object)value!), out owned);")
  appendLine("            if (type == typeof(long)) return Owning(nuget_wrap_long((long)(object)value!), out owned);")
  appendLine("            if (type == typeof(float)) return Owning(nuget_wrap_float((float)(object)value!), out owned);")
  appendLine("            if (type == typeof(double)) return Owning(nuget_wrap_double((double)(object)value!), out owned);")
  appendLine("            if (type == typeof(bool)) return Owning(nuget_wrap_bool((bool)(object)value!), out owned);")
  // ADR-098: the six narrow kinds FromHandle<T> has always read back, now writable too, plus
  // (part B) char. The dispatch variable is the *underlying* type, so `short?` rides the same
  // branch as `short` with no extra work.
  appendLine("            if (type == typeof(sbyte)) return Owning(nuget_wrap_byte((sbyte)(object)value!), out owned);")
  appendLine("            if (type == typeof(byte)) return Owning(nuget_wrap_ubyte((byte)(object)value!), out owned);")
  appendLine("            if (type == typeof(short)) return Owning(nuget_wrap_short((short)(object)value!), out owned);")
  appendLine("            if (type == typeof(ushort)) return Owning(nuget_wrap_ushort((ushort)(object)value!), out owned);")
  appendLine("            if (type == typeof(uint)) return Owning(nuget_wrap_uint((uint)(object)value!), out owned);")
  appendLine("            if (type == typeof(ulong)) return Owning(nuget_wrap_ulong((ulong)(object)value!), out owned);")
  appendLine("            if (type == typeof(char)) return Owning(nuget_wrap_char((char)(object)value!), out owned);")
  // ADR-171: a value class crosses as a real boxed Kotlin value, minted per call. The runtime type,
  // not `type`: a boxed `Nullable<V>` and a `V` held as `object` both report `V`. `owned` is an
  // `out`, so it writes through to the caller's local immediately: it must read false while the
  // box export can still throw (a value class's `init`), or the caller's `finally` disposes the
  // IntPtr.Zero it never received and `nuget_dispose` NPEs, uncatchably, in Kotlin.
  // ADR-228: a generic value class struct, under the same `owned` rule as the Boxers arm below.
  appendLine("            if (value is INugetGenericValue generic) return Owning(generic.NugetBox(), out owned);")
  appendLine("            if (Boxers.TryGetValue(((object)value!).GetType(), out Func<object, IntPtr>? box)) return Owning(box(value!), out owned);")
  // ADR-094: every Kotlin-backed wrapper implements INugetHandle explicitly, so the handle comes
  // out of a type test instead of a private-field read. Borrowed: `owned` stays false.
  appendLine("            if (value is INugetHandle wrapper) return wrapper.Handle;")
  // ADR-173: a C#-implemented interface mints a bridge transfer handle through the same
  // `HandleOf` every interface parameter uses (`NugetBridge.HandleFor`, or the ADR-040 throw when
  // the module has no bridge layer). `typeof(T)`, not `type`, so `T = IPet` picks the `IPet`
  // bridge first. `owned` is assigned only after the mint (ADR-135).
  // ADR-224: a C# implementation of a bridged generic interface mints its own bridge, at the
  // instantiation `T` names (`NugetBridge.HandleFor` has no generic-interface arm).
  if (helper.includesBridge) region("            ", "helper:NugetMarshal.Wrap.bridge") {
    appendBridgeableMint()
  }
  appendLine("            return Owning(HandleOf((object)value!, typeof(T)), out owned);")
  appendLine("        }")
  appendLine()
  // ADR-215 lane A: a C# lambda's `T` result has no "after the call" for C# to dispose in, so
  // Kotlin always receives a box it owns. A borrowed wrapper handle is retained first, and the
  // wrapper is kept alive past that retain so its finalizer cannot release the handle under it.
  val retain: String? = helper.retainHandleExport
  if (retain != null) region("        ", "helper:NugetMarshal.WrapOwned") {
    appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"$retain\")]")
    appendLine("        private static extern IntPtr Native_retain_handle(IntPtr handle);")
    appendLine()
    appendLine("        internal static IntPtr WrapOwned<T>(T value)")
    appendLine("        {")
    appendLine("            IntPtr handle = Wrap(value, out bool owned);")
    appendLine("            if (!owned && handle != IntPtr.Zero) handle = Native_retain_handle(handle);")
    appendLine("            GC.KeepAlive(value);")
    appendLine("            return handle;")
    appendLine("        }")
    appendLine()
  }
  // ADR-151: gated on helper.includesBytes for the same CS0103 reason as the list/map/set bodies
  // below -- NugetBytesNative only exists in a file that planned a ByteArray somewhere.
  if (helper.includesBytes) region("        ", "helper:NugetMarshal.ReadBytes") {
    appendLine("        /// <summary>Copies a Kotlin ByteArray handle into a fresh byte[], disposing the handle.</summary>")
    appendLine("        public static byte[] ReadBytes(IntPtr handle)")
    appendLine("        {")
    appendLine("            try")
    appendLine("            {")
    appendLine("                int count = NugetBytesNative.Count(handle);")
    appendLine("                byte[] result = new byte[count];")
    // The Kotlin side guards `addressOf(0)` on an empty array, but skipping the call outright
    // keeps an empty crossing to one P/Invoke instead of two.
    appendLine("                if (count > 0) NugetBytesNative.Copy(handle, result);")
    appendLine("                return result;")
    appendLine("            }")
    appendLine("            finally { NugetBytesNative.Dispose(handle); }")
    appendLine("        }")
    appendLine()
    appendLine("        /// <summary>Copies a byte[] into a fresh Kotlin ByteArray, returning its handle.</summary>")
    appendLine("        public static IntPtr CreateBytes(byte[] value) => NugetBytesNative.Create(value, value.Length);")
    appendLine()
  }

  // Gated on helper.includesList, mirroring includesSet/includesMap below: NugetListNative is only
  // emitted when the tracker actually saw a List/MutableList collection in the file, so this body
  // must not exist unconditionally.
  if (helper.includesList) region("        ", "helper:NugetMarshal.CreateList") {
    appendLine("        public static IntPtr CreateList<T>(IEnumerable<T> values)")
    appendLine("        {")
    appendLine("            IntPtr listHandle = NugetListNative.Create();")
    // A `catch`, not a `finally`: the happy path hands the live handle to the caller. An element's
    // own Wrap/enumeration can throw halfway through, and the partially built Kotlin collection is
    // a rooted StableRef nobody else has a reference to. `throw;` rethrows the original, preserving
    // the stack -- callers (and the ROADMAP:130 tests) see the consumer's exception, not a wrapper.
    appendCollectionFactoryGuard(
      "NugetListNative",
      "listHandle",
      elementLoop("NugetListNative", "Add(listHandle, element)"),
    )
    appendLine("            return listHandle;")
    appendLine("        }")
    appendLine()
  }
  // Gated on helper.includesSet: NugetSetNative is only emitted when the tracker actually saw a
  // Set/MutableSet collection somewhere in the file, so this body must not exist unconditionally.
  if (helper.includesSet) region("        ", "helper:NugetMarshal.CreateSet") {
    appendLine("        public static IntPtr CreateSet<T>(IEnumerable<T> values)")
    appendLine("        {")
    appendLine("            IntPtr setHandle = NugetSetNative.Create();")
    appendCollectionFactoryGuard(
      "NugetSetNative",
      "setHandle",
      elementLoop("NugetSetNative", "Add(setHandle, element)"),
    )
    appendLine("            return setHandle;")
    appendLine("        }")
    appendLine()
  }
  // Gated on helper.includesMap, mirroring includesSet above.
  if (helper.includesMap) region("        ", "helper:NugetMarshal.CreateMap") {
    appendLine("        public static IntPtr CreateMap<TKey, TValue>(IEnumerable<KeyValuePair<TKey, TValue>> values)")
    appendLine("        {")
    appendLine("            IntPtr mapHandle = NugetMapNative.Create();")
    appendCollectionFactoryGuard(
      "NugetMapNative",
      "mapHandle",
      listOf(
        "foreach (var pair in values)",
        "{",
        "    IntPtr key = IntPtr.Zero;",
        "    bool keyOwned = false;",
        "    IntPtr value = IntPtr.Zero;",
        "    bool valueOwned = false;",
        "    try",
        "    {",
        "        key = Wrap(pair.Key, out keyOwned);",
        "        value = Wrap(pair.Value, out valueOwned);",
        "        NugetMapNative.Put(mapHandle, key, value);",
        "    }",
        "    finally",
        "    {",
        // ADR-099: both boxes were minted by this loop iteration, and nuget_map_put has already
        // stored the dereferenced objects into a map the outer StableRef roots.
        "        if (keyOwned) NugetMapNative.Dispose(key);",
        "        else GC.KeepAlive(pair.Key);",
        "        if (valueOwned) NugetMapNative.Dispose(value);",
        "        else GC.KeepAlive(pair.Value);",
        "    }",
        "}",
      ),
    )
    appendLine("            return mapHandle;")
    appendLine("        }")
    appendLine()
  }
  // ADR-099: the read side of a component collection. The shipped materialization was inlined
  // codegen with fixed local names (`listHandle`, `count`, `result`, `i`) that cannot nest, so an
  // inner level went through these helpers instead; ADR-120 routes the OUTER level through them
  // too, so every nesting level releases its handle on the throwing path as well as the happy one.
  // The `finally` is what closed the "result handle leaks if materialization throws mid-loop"
  // leak ADR-120's red run measured; the handle was minted by the call or the
  // Get/KeyAt/ValueAt that produced it, so this helper owns it.
  //
  // ADR-120: the `catch` disposes what has already been materialized. Every element read mints its
  // own box, and a wrapper built around one owns it, so a wrapper stranded in a half-built
  // collection nobody can reach is a leak of the same shape as the handle above. The re-throw
  // preserves the original exception and its stack.
  if (helper.includesList) region("        ", "helper:NugetMarshal.ReadList") {
    appendLine("        public static List<T> ReadList<T>(IntPtr handle, Func<IntPtr, T> read)")
    appendLine("        {")
    appendLine("            var result = new List<T>();")
    appendLine("            try")
    appendLine("            {")
    appendLine("                int count = NugetListNative.Count(handle);")
    appendLine("                result.Capacity = count;")
    appendLine("                for (int i = 0; i < count; i++) result.Add(read(NugetListNative.Get(handle, i)));")
    appendLine("                return result;")
    appendLine("            }")
    appendLine("            catch { DisposeMaterialized(result); throw; }")
    appendLine("            finally { NugetListNative.Dispose(handle); }")
    appendLine("        }")
    appendLine()
    renderReadOwnedList()
  }
  if (helper.includesSet) region("        ", "helper:NugetMarshal.ReadSet") {
    appendLine("        public static HashSet<T> ReadSet<T>(IntPtr handle, Func<IntPtr, T> read)")
    appendLine("        {")
    appendLine("            var result = new HashSet<T>();")
    appendLine("            try")
    appendLine("            {")
    appendLine("                int count = NugetSetNative.Count(handle);")
    appendLine("                for (int i = 0; i < count; i++) result.Add(read(NugetSetNative.ElementAt(handle, i)));")
    appendLine("                return result;")
    appendLine("            }")
    appendLine("            catch { DisposeMaterialized(result); throw; }")
    appendLine("            finally { NugetSetNative.Dispose(handle); }")
    appendLine("        }")
    appendLine()
  }
  if (helper.includesMap) region("        ", "helper:NugetMarshal.ReadMap") {
    appendLine("        public static Dictionary<TKey, TValue> ReadMap<TKey, TValue>(")
    appendLine("            IntPtr handle, Func<IntPtr, TKey> readKey, Func<IntPtr, TValue> readValue) where TKey : notnull")
    appendLine("        {")
    appendLine("            var result = new Dictionary<TKey, TValue>();")
    appendLine("            try")
    appendLine("            {")
    appendLine("                int count = NugetMapNative.Count(handle);")
    appendLine("                for (int i = 0; i < count; i++)")
    appendLine("                {")
    // A key read before its value throws is in no collection the catch below releases.
    appendLine("                    TKey key = readKey(NugetMapNative.KeyAt(handle, i));")
    appendLine(
      "                    try { result[key] = readValue(NugetMapNative.ValueAt(handle, i)); }",
    )
    appendLine("                    catch { ReleaseAbandoned(key); throw; }")
    appendLine("                }")
    appendLine("                return result;")
    appendLine("            }")
    appendLine("            catch")
    appendLine("            {")
    appendLine("                DisposeMaterialized(result.Keys);")
    appendLine("                DisposeMaterialized(result.Values);")
    appendLine("                throw;")
    appendLine("            }")
    appendLine("            finally { NugetMapNative.Dispose(handle); }")
    appendLine("        }")
    appendLine()
  }
  // ADR-176: the throw-path cleanup disposes only what the marshaller built (every generated
  // wrapper is an `INugetHandle`, ADR-094). With interface components an element built before the
  // throw can be a token-resolved C#-implemented original the consumer owns, which must survive.
  val includesCollection: Boolean = helper.includesList || helper.includesSet || helper.includesMap
  if (includesCollection) region("        ", "helper:NugetMarshal.DisposeMaterialized") {
    appendLine("        private static void DisposeMaterialized<T>(System.Collections.Generic.IEnumerable<T> materialized)")
    appendLine("        {")
    // Issue #610: through `ReleaseAbandoned`, the same ownership rule, so a nested collection the
    // throwing read already built (an inner owned list included) releases its elements too.
    appendLine("            foreach (T item in materialized) ReleaseAbandoned(item);")
    appendLine("        }")
    appendLine()
    // LeakTests row 16l: a flow collection element read but never handed to the consumer. Same
    // ownership rule as above (only what the marshaller built, never a token-resolved C# original),
    // walked through every nesting level and both halves of a map. A string or `byte[]` holds no
    // handle, so it is not walked element by element.
    appendLine("        internal static void ReleaseAbandoned(object? value)")
    appendLine("        {")
    // Issue #610: a nested owned list releases through its own `Dispose()`, honouring its `Keep`.
    if (helper.includesList) region(
      "            ",
      "helper:NugetMarshal.DisposeMaterialized.list",
    ) {
      appendLine("            if (value is INugetOwnedList && value is IDisposable owned) { owned.Dispose(); return; }")
    }
    appendLine("            if (value is INugetHandle && value is IDisposable disposable) { disposable.Dispose(); return; }")
    appendLine("            if (value is string || value is byte[]) return;")
    appendLine("            if (value is System.Collections.IDictionary map)")
    appendLine("            {")
    appendLine("                foreach (System.Collections.DictionaryEntry entry in map)")
    appendLine("                {")
    appendLine("                    ReleaseAbandoned(entry.Key);")
    appendLine("                    ReleaseAbandoned(entry.Value);")
    appendLine("                }")
    appendLine("                return;")
    appendLine("            }")
    appendLine("            if (value is System.Collections.IEnumerable items)")
    appendLine("                foreach (object? item in items) ReleaseAbandoned(item);")
    appendLine("        }")
    appendLine()
  }
  // ADR-040 sub-decision B: the one shared reflective helper for an interface-typed parameter
  // (e.g. `Cat.Befriend(IPet pet)`). The static parameter type is the projected interface, which
  // does not carry `_handle` (only the generated backing wrapper class does), so extraction is
  // reflective here rather than a direct field read.
  //
  // ADR-084 facet 3: no `_handle` means the value is C#-implemented, and the bridge factory turns
  // it into a Kotlin-side `object : Foo` handle so the ordinary handle path below it is reused
  // unchanged. Without a bridge layer in this module there is nothing to fall back to, so the
  // ADR-040 boundary exception stands.
  //
  // Interface super-interfaces: `declared` is the parameter's static type, so with
  // `IHouseCat : IPet : INamed` a C# object crossing at an `INamed` parameter gets the `INamed`
  // bridge, not whichever interface it happens to implement first in generation order.
  appendLine("        internal static IntPtr HandleOf(object value, Type declared)")
  appendLine("        {")
  appendLine("            if (value is INugetHandle wrapper) return wrapper.Handle;")
  regionOrElse(
    "            ",
    "helper:NugetMarshal.HandleOf.bridge",
    helper.includesBridge,
    primary = { appendLine("            return NugetBridge.HandleFor(value, declared);") },
    fallback = {
      appendLine("            throw new NotSupportedException(")
      // ADR-084: names the declared interface and where the build said why, never only the C# type.
      appendLine("                $\"{value.GetType().Name} is not a Kotlin-backed object, \" +")
      appendLine("                $\"and {declared.Name} has no bridge for C# implementations; \" +")
      appendLine("                \"the Kotlin build names the members that keep it out \" +")
      appendLine("                \"(SKIPPED_* in NugetDiagnostics.json).\");")
    },
  )
  appendLine("        }")
  appendLine()
  // ADR-084 stage 3: the same extraction, reporting whether it *minted* a transfer handle. A
  // Kotlin-backed wrapper's `_handle` belongs to that wrapper and must never be disposed here; a
  // bridge handle is a one-crossing transfer the call site frees once the native call returns.
  // Generic so the call site's static parameter type reaches `HandleFor` as `typeof(T)` with no
  // call-site change: every call site passes the declared-typed parameter itself.
  appendLine("        internal static IntPtr HandleOf<T>(T value, out bool owned)")
  appendLine("        {")
  appendLine("            if (value is INugetHandle wrapper)")
  appendLine("            {")
  appendLine("                owned = false;")
  appendLine("                return wrapper.Handle;")
  appendLine("            }")
  // ADR-135: `owned` is assigned only *after* a handle was actually minted. The inner HandleOf
  // throws NotSupportedException for a C# object implementing no bridgeable Kotlin interface, and
  // the call site reads `owned` in its `finally`: assigning it first meant a failed mint ran
  // `NugetMarshal.Dispose(IntPtr.Zero)`, whose non-nullable `COpaquePointer` export took the host
  // down with a Kotlin NullPointerException instead of surfacing the managed throw.
  if (helper.includesBridge) region("            ", "helper:NugetMarshal.WrapHandle.bridge") {
    appendBridgeableMint()
  }
  appendLine("            IntPtr handle = HandleOf((object)value!, typeof(T));")
  appendLine("            owned = true;")
  appendLine("            return handle;")
  appendLine("        }")
  appendLine()
  appendLine("        internal static IntPtr HandleOfOrZero<T>(T value, out bool owned)")
  appendLine("        {")
  appendLine("            if (value == null)")
  appendLine("            {")
  appendLine("                owned = false;")
  appendLine("                return IntPtr.Zero;")
  appendLine("            }")
  appendLine("            return HandleOf(value, out owned);")
  appendLine("        }")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_csharp_token\")]")
  appendLine("        private static extern IntPtr Native_csharp_token(IntPtr handle);")
  appendLine()
  // ADR-084 facet 5: ask the handle whether a C# object is already behind it before wrapping it in
  // a second bridge. A Kotlin-backed object answers IntPtr.Zero and the caller wraps as before.
  appendLine("        internal static bool TryResolveCSharp<T>(IntPtr handle, out T original) where T : class")
  appendLine("        {")
  appendLine("            IntPtr token = Native_csharp_token(handle);")
  appendLine("            if (token == IntPtr.Zero)")
  appendLine("            {")
  appendLine("                original = null!;")
  appendLine("                return false;")
  appendLine("            }")
  // The returned StableRef was minted for this crossing only; the original object is reached
  // through the token, so the fresh handle would otherwise leak.
  appendLine("            Native_dispose(handle);")
  appendLine("            original = (T)GCHandle.FromIntPtr(token).Target!;")
  appendLine("            return true;")
  appendLine("        }")
  appendLine()
  // ADR-173: the unconstrained entry `Materialize<T>` calls (its `T` has no `class` constraint).
  // Delegates at `T = object` so the token read stays in exactly one body.
  appendLine(
    "        internal static bool TryResolveCSharpObject(IntPtr handle, out object original) =>",
  )
  appendLine("            TryResolveCSharp<object>(handle, out original);")
  appendLine("    }")
  appendLine()
  renderKotlinObject()
  if (helper.includesFactorySlot) region("    ", "helper:NugetMarshal.NugetFactory") {
    // ADR-199: one slot per closed type, set by the static constructor of a generic sealed base
    // or arm. No reflection, so it holds under trimming and NativeAOT as `Factories` does.
    appendLine("    internal static class NugetFactory<T>")
    appendLine("    {")
    appendLine("        internal static Func<NugetKotlinHandle, object>? Create;")
    appendLine("    }")
    appendLine()
  }
}

/**
 * The `try { fill } catch { Dispose(handle); throw; }` guard shared by CreateList/CreateSet/
 * CreateMap. [native] is the per-kind static class the ADR-073 discipline requires: all three
 * `Dispose` members bind to the same `nuget_dispose` entry point, but a file that only ever saw a
 * Map never emits NugetListNative at all, so naming the wrong one is a CS0103.
 */
// ADR-246: a bound box's region key and extern names. Under `nuget.winrtSuperset` the names come
// from its exports, so they read the same on every producer that has the box; otherwise they stay
// positional, as every module without `kotlin-winrt` has always rendered them.
private fun boundKey(bound: CirBoundBox): String = "helper:bound.${bound.boxEntry}"

private fun boundBoxName(helper: CirMarshalHelper, index: Int, bound: CirBoundBox): String =
  if (helper.stableBoundNames) "Native_${bound.boxEntry}" else "Native_bound_box_$index"

private fun boundUnboxName(helper: CirMarshalHelper, index: Int, bound: CirBoundBox): String =
  if (helper.stableBoundNames) "Native_${bound.unboxEntry}" else "Native_bound_unbox_$index"

private fun StringBuilder.appendCollectionFactoryGuard(
  native: String,
  handle: String,
  fill: List<String>,
) {
  appendLine("            try")
  appendLine("            {")
  fill.forEach { line -> appendLine("                $line") }
  appendLine("            }")
  appendLine("            catch")
  appendLine("            {")
  appendLine("                $native.Dispose($handle);")
  appendLine("                throw;")
  appendLine("            }")
}

/**
 * ADR-099: the per-element fill shared by CreateList and CreateSet. `Wrap` reports whether it
 * minted the box; when it did, this loop disposes it the instant `Add` returns, because
 * `nuget_list_add`/`nuget_set_add` store the *dereferenced object* into a container the outer
 * StableRef already roots (verified by execution, ADR-099 spike 1). So at most one inner handle is
 * ever alive, and it is inside a `finally`.
 */
private fun elementLoop(native: String, add: String): List<String> = listOf(
  "foreach (T value in values)",
  "{",
  "    IntPtr element = IntPtr.Zero;",
  "    bool owned = false;",
  "    try",
  "    {",
  "        element = Wrap(value, out owned);",
  "        $native.$add;",
  "    }",
  // ADR-187: a borrowed element is a live wrapper's raw `Handle`, kept alive past the `Add`.
  "    finally { if (owned) $native.Dispose(element); else GC.KeepAlive(value); }",
  "}",
)

/**
 * ADR-151: the byte-array native class. Three imports plus the shared `nuget_dispose`.
 * `Create` takes a blittable `byte[]`, which the marshaller pins for the duration of the call
 * (no copy on this side; Kotlin copies with `readBytes`). `Copy` is `[Out]`, so the callee's
 * `memcpy` is visible in the managed array when the call returns.
 */
internal fun StringBuilder.renderBytesHelper(helper: CirBytesHelper) {
  appendLine("    internal static class NugetBytesNative")
  appendLine("    {")
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_bytes_create\")]")
  appendLine("        internal static extern IntPtr Create(byte[] src, int count);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_bytes_count\")]")
  appendLine("        internal static extern int Count(IntPtr handle);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_bytes_copy\")]")
  appendLine("        internal static extern void Copy(IntPtr handle, [Out] byte[] dest);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_dispose\")]")
  appendLine("        internal static extern void Dispose(IntPtr handle);")
  appendLine("    }")
  appendLine()
}

/**
 * ADR-245 slice 5: a runtime collection read ([entry]) runs the library's own `size`, `get` or
 * iterator, which can throw. The extern takes the trailing error slot, and [name], the wrapper
 * every caller reads through, throws the Kotlin error, so a marshal helper's `catch` releases
 * what it already read instead of the throw aborting the process.
 */
private fun StringBuilder.appendCheckedRead(
  library: String,
  entry: String,
  returns: String,
  name: String,
  index: Boolean,
) {
  val parameters: String = if (index) "IntPtr handle, int index" else "IntPtr handle"
  val arguments: String = if (index) "handle, index" else "handle"
  appendLine(
    "        [DllImport(\"$library\", CallingConvention = CallingConvention.Cdecl, " +
      "EntryPoint = \"$entry\")]",
  )
  appendLine("        private static extern $returns ${name}OrFail($parameters, out IntPtr error);")
  appendLine()
  appendLine("        internal static $returns $name($parameters)")
  appendLine("        {")
  // Zeroed here too, so `[module: SkipLocalsInit]` cannot leave a stale slot behind.
  appendLine("            IntPtr error = IntPtr.Zero;")
  appendLine("            $returns value = ${name}OrFail($arguments, out error);")
  appendLine("            if (error != IntPtr.Zero) throw NugetErrorNative.BuildException(error);")
  appendLine("            NugetErrorNative.ClearManagedFault();")
  appendLine("            return value;")
  appendLine("        }")
  appendLine()
}

internal fun StringBuilder.renderListHelper(helper: CirListHelper) {
  appendLine("    internal static class NugetListNative")
  appendLine("    {")
  appendCheckedRead(helper.libraryName, "nuget_list_count", "int", "Count", index = false)
  appendCheckedRead(helper.libraryName, "nuget_list_get", "IntPtr", "Get", index = true)
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_list_create\")]")
  appendLine("        internal static extern IntPtr Create();")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_list_add\")]")
  appendLine("        internal static extern void Add(IntPtr handle, IntPtr element);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_dispose\")]")
  appendLine("        internal static extern void Dispose(IntPtr handle);")
  appendLine("    }")
  appendLine()
  renderKotlinList()
}

internal fun StringBuilder.renderMapHelper(helper: CirMapHelper) {
  appendLine("    internal static class NugetMapNative")
  appendLine("    {")
  appendCheckedRead(helper.libraryName, "nuget_map_count", "int", "Count", index = false)
  appendCheckedRead(helper.libraryName, "nuget_map_key_at", "IntPtr", "KeyAt", index = true)
  appendCheckedRead(helper.libraryName, "nuget_map_value_at", "IntPtr", "ValueAt", index = true)
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_map_create\")]")
  appendLine("        internal static extern IntPtr Create();")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_map_put\")]")
  appendLine("        internal static extern void Put(IntPtr handle, IntPtr key, IntPtr value);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_dispose\")]")
  appendLine("        internal static extern void Dispose(IntPtr handle);")
  appendLine("    }")
  appendLine()
}

internal fun StringBuilder.renderSetHelper(helper: CirSetHelper) {
  appendLine("    internal static class NugetSetNative")
  appendLine("    {")
  appendCheckedRead(helper.libraryName, "nuget_set_count", "int", "Count", index = false)
  appendCheckedRead(helper.libraryName, "nuget_set_element_at", "IntPtr", "ElementAt", index = true)
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_set_create\")]")
  appendLine("        internal static extern IntPtr Create();")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_set_add\")]")
  appendLine("        internal static extern void Add(IntPtr handle, IntPtr element);")
  appendLine()
  appendLine("        [DllImport(\"${helper.libraryName}\", CallingConvention = CallingConvention.Cdecl, EntryPoint = \"nuget_dispose\")]")
  appendLine("        internal static extern void Dispose(IntPtr handle);")
  appendLine("    }")
  appendLine()
}

/**
 * ADR-224: `value is INugetBridgeable<T>` mints a bridged generic interface's own bridge. `owned`
 * is assigned only after the mint (ADR-135), through `Owning`.
 */
private fun StringBuilder.appendBridgeableMint() {
  appendLine("            if (value is INugetBridgeable<T> bridgeable) return Owning(bridgeable.MintBridge(), out owned);")
}
