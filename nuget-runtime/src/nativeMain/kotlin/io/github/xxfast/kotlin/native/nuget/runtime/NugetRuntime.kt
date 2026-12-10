@file:OptIn(
  ExperimentalForeignApi::class,
  ExperimentalNativeApi::class,
  DelicateCoroutinesApi::class,
  ExperimentalCoroutinesApi::class,
  NugetRuntimeApi::class,
)

package io.github.xxfast.kotlin.native.nuget.runtime

import kotlin.concurrent.AtomicLong
import kotlin.concurrent.AtomicReference
import kotlin.coroutines.SuspendFunction0
import kotlin.coroutines.SuspendFunction1
import kotlin.coroutines.SuspendFunction2
import kotlin.coroutines.SuspendFunction3
import kotlin.coroutines.cancellation.CancellationException
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.CName
import kotlin.native.runtime.GC
import kotlin.native.ref.createCleaner
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import platform.posix.memcpy

// ADR-127: this file is the fixed block that `NugetProcessor` used to regenerate into every
// consumer module, moved here verbatim with `internal` dropped to `public`. Every `@CName` name
// and every body is unchanged, which is why `Interop.cs` needed no change at all.

@NugetRuntimeApi
public object NugetHandles {
  public val live: AtomicLong = AtomicLong(0L)

  public fun retain(`value`: Any): COpaquePointer {
    live.incrementAndGet()
    return StableRef.create(value).asCPointer()
  }

  public fun release(handle: COpaquePointer) {
    handle.asStableRef<Any>().dispose()
    live.decrementAndGet()
  }
}

/**
 * `int64_t nuget_live_handles(void)`: frozen 1.0 `nuget_*` ABI (ADR-186).
 *
 * Frozen contract: in a process where nothing else crosses concurrently, a balanced sequence of
 * crossings (every minted handle disposed, pending cleaner rounds flushed) returns this value
 * to its prior reading. Process-global per native library.
 *
 * Not frozen: the absolute value and which handle kinds are counted. A later ADR may count a new
 * kind in a minor release, so compare deltas within one process, never absolutes across versions.
 */
@NugetRuntimeApi
@CName("nuget_live_handles")
public fun export_nuget_live_handles(): Long = NugetHandles.live.value

@NugetRuntimeApi
@CName("nuget_unwrap_string")
public fun export_nuget_unwrap_string(handle: COpaquePointer): String =
  handle.asStableRef<Any>().get() as String

@NugetRuntimeApi
@CName("nuget_unwrap_byte")
public fun export_nuget_unwrap_byte(handle: COpaquePointer): Byte =
  handle.asStableRef<Any>().get() as Byte

@NugetRuntimeApi
@CName("nuget_unwrap_ubyte")
public fun export_nuget_unwrap_ubyte(handle: COpaquePointer): UByte =
  handle.asStableRef<Any>().get() as UByte

@NugetRuntimeApi
@CName("nuget_unwrap_short")
public fun export_nuget_unwrap_short(handle: COpaquePointer): Short =
  handle.asStableRef<Any>().get() as Short

@NugetRuntimeApi
@CName("nuget_unwrap_ushort")
public fun export_nuget_unwrap_ushort(handle: COpaquePointer): UShort =
  handle.asStableRef<Any>().get() as UShort

@NugetRuntimeApi
@CName("nuget_unwrap_int")
public fun export_nuget_unwrap_int(handle: COpaquePointer): Int =
  handle.asStableRef<Any>().get() as Int

@NugetRuntimeApi
@CName("nuget_unwrap_uint")
public fun export_nuget_unwrap_uint(handle: COpaquePointer): UInt =
  handle.asStableRef<Any>().get() as UInt

@NugetRuntimeApi
@CName("nuget_unwrap_long")
public fun export_nuget_unwrap_long(handle: COpaquePointer): Long =
  handle.asStableRef<Any>().get() as Long

@NugetRuntimeApi
@CName("nuget_unwrap_ulong")
public fun export_nuget_unwrap_ulong(handle: COpaquePointer): ULong =
  handle.asStableRef<Any>().get() as ULong

@NugetRuntimeApi
@CName("nuget_unwrap_float")
public fun export_nuget_unwrap_float(handle: COpaquePointer): Float =
  handle.asStableRef<Any>().get() as Float

@NugetRuntimeApi
@CName("nuget_unwrap_double")
public fun export_nuget_unwrap_double(handle: COpaquePointer): Double =
  handle.asStableRef<Any>().get() as Double

@NugetRuntimeApi
@CName("nuget_unwrap_bool")
public fun export_nuget_unwrap_bool(handle: COpaquePointer): Boolean =
  handle.asStableRef<Any>().get() as Boolean

@NugetRuntimeApi
@CName("nuget_unwrap_char")
public fun export_nuget_unwrap_char(handle: COpaquePointer): Char =
  handle.asStableRef<Any>().get() as Char

// ADR-094 amendment: an enum at an erased generic position (`Flow<E>`, `StateFlow<E>`, `Box<E>`)
// crosses as a StableRef of the Kotlin enum object; the C# `Factories` entry reads its ordinal here
// and casts it to the mapped C# enum, whose members carry explicit ordinals. The caller disposes.
@NugetRuntimeApi
@CName("nuget_unwrap_enum_ordinal")
public fun export_nuget_unwrap_enum_ordinal(handle: COpaquePointer): Int =
  (handle.asStableRef<Any>().get() as Enum<*>).ordinal

@NugetRuntimeApi
@CName("nuget_dispose")
public fun export_nuget_dispose(handle: COpaquePointer) {
  NugetHandles.release(handle)
}

/**
 * ADR-245 slice 5: a collection read runs the library's own `size`, `get` or iterator, which can
 * throw. The throw is written to [errorOut] as an error envelope (the stdlib rows, or the
 * module's once it installed them) and [failed] is returned, so C# raises it as an exception
 * instead of the uncaught throw aborting the host. A good read writes null there, so the slot
 * never depends on what the caller left in it.
 */
private inline fun <T> nugetReadOrFail(errorOut: COpaquePointer?, failed: T, read: () -> T): T {
  val slot: COpaquePointerVar? = errorOut?.reinterpret<COpaquePointerVar>()?.pointed
  return try {
    read().also { slot?.value = null }
  } catch (e: Throwable) {
    slot?.value = NugetHandles.retain(buildError(e, ::nugetRuntimeMappedType))
    failed
  }
}

/** [nugetReadOrFail] for one element, boxed as its own handle (null stays the null pointer). */
private inline fun nugetElementOrFail(
  errorOut: COpaquePointer?,
  read: () -> Any?,
): COpaquePointer? =
  nugetReadOrFail(errorOut, null) { read()?.let { element -> NugetHandles.retain(element) } }

@NugetRuntimeApi
@CName("nuget_list_count")
public fun export_nuget_list_count(handle: COpaquePointer, errorOut: COpaquePointer?): Int =
  nugetReadOrFail(errorOut, 0) { handle.asStableRef<List<*>>().get().size }

@NugetRuntimeApi
@CName("nuget_list_get")
public fun export_nuget_list_get(
  handle: COpaquePointer,
  index: Int,
  errorOut: COpaquePointer?,
): COpaquePointer? = nugetElementOrFail(errorOut) { handle.asStableRef<List<*>>().get()[index] }

@NugetRuntimeApi
@CName("nuget_list_create")
public fun export_nuget_list_create(): COpaquePointer = NugetHandles.retain(mutableListOf<Any?>())

@NugetRuntimeApi
@CName("nuget_list_add")
public fun export_nuget_list_add(handle: COpaquePointer, element: COpaquePointer?) {
  handle.asStableRef<MutableList<Any?>>().get().add(element?.asStableRef<Any>()?.get())
}

/**
 * ADR-151: mint a Kotlin `ByteArray` from the caller's buffer. The C# side passes a blittable
 * `byte[]` the marshaller pinned for the duration of the call, so the copy has to happen here:
 * the pin ends when this returns. `count == 0` (and a null `src`) is a real, empty value, never
 * a null.
 */
@NugetRuntimeApi
@CName("nuget_bytes_create")
public fun export_nuget_bytes_create(src: CPointer<ByteVar>?, count: Int): COpaquePointer =
  NugetHandles.retain(if (src == null || count == 0) ByteArray(0) else src.readBytes(count))

@NugetRuntimeApi
@CName("nuget_bytes_count")
public fun export_nuget_bytes_count(handle: COpaquePointer): Int =
  handle.asStableRef<ByteArray>().get().size

/**
 * ADR-151: copy the array behind [handle] into the caller's buffer, which C# sized from
 * `nuget_bytes_count`. The `isEmpty()` guard is load-bearing, not tidiness: `addressOf(0)` on an
 * empty `ByteArray` throws `ArrayIndexOutOfBoundsException` (verified with konanc 2.4.10), so
 * without it an empty `byte[]` crossing out of Kotlin fails at the read.
 */
@NugetRuntimeApi
@CName("nuget_bytes_copy")
public fun export_nuget_bytes_copy(handle: COpaquePointer, dest: CPointer<ByteVar>?) {
  val bytes: ByteArray = handle.asStableRef<ByteArray>().get()
  if (bytes.isEmpty() || dest == null) return
  bytes.usePinned { pinned -> memcpy(dest, pinned.addressOf(0), bytes.size.convert()) }
}

@NugetRuntimeApi
@CName("nuget_set_count")
public fun export_nuget_set_count(handle: COpaquePointer, errorOut: COpaquePointer?): Int =
  nugetReadOrFail(errorOut, 0) { handle.asStableRef<Set<*>>().get().size }

@NugetRuntimeApi
@CName("nuget_set_element_at")
public fun export_nuget_set_element_at(
  handle: COpaquePointer,
  index: Int,
  errorOut: COpaquePointer?,
): COpaquePointer? =
  nugetElementOrFail(errorOut) { handle.asStableRef<Set<*>>().get().toList()[index] }

@NugetRuntimeApi
@CName("nuget_set_create")
public fun export_nuget_set_create(): COpaquePointer = NugetHandles.retain(mutableSetOf<Any?>())

@NugetRuntimeApi
@CName("nuget_set_add")
public fun export_nuget_set_add(handle: COpaquePointer, element: COpaquePointer?) {
  handle.asStableRef<MutableSet<Any?>>().get().add(element?.asStableRef<Any>()?.get())
}

@NugetRuntimeApi
@CName("nuget_map_count")
public fun export_nuget_map_count(handle: COpaquePointer, errorOut: COpaquePointer?): Int =
  nugetReadOrFail(errorOut, 0) { handle.asStableRef<Map<*, *>>().get().size }

@NugetRuntimeApi
@CName("nuget_map_key_at")
public fun export_nuget_map_key_at(
  handle: COpaquePointer,
  index: Int,
  errorOut: COpaquePointer?,
): COpaquePointer? =
  nugetElementOrFail(errorOut) { handle.asStableRef<Map<*, *>>().get().keys.toList()[index] }

@NugetRuntimeApi
@CName("nuget_map_value_at")
public fun export_nuget_map_value_at(
  handle: COpaquePointer,
  index: Int,
  errorOut: COpaquePointer?,
): COpaquePointer? =
  nugetElementOrFail(errorOut) { handle.asStableRef<Map<*, *>>().get().values.toList()[index] }

@NugetRuntimeApi
@CName("nuget_map_create")
public fun export_nuget_map_create(): COpaquePointer =
  NugetHandles.retain(mutableMapOf<Any?, Any?>())

@NugetRuntimeApi
@CName("nuget_map_put")
public fun export_nuget_map_put(
  handle: COpaquePointer,
  key: COpaquePointer?,
  `value`: COpaquePointer?,
) {
  handle.asStableRef<MutableMap<Any?, Any?>>().get()[key?.asStableRef<Any>()?.get()] =
    value?.asStableRef<Any>()?.get()
}

@NugetRuntimeApi
@CName("nuget_wrap_string")
public fun export_nuget_wrap_string(`value`: String): COpaquePointer =
  NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_byte")
public fun export_nuget_wrap_byte(`value`: Byte): COpaquePointer = NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_ubyte")
public fun export_nuget_wrap_ubyte(`value`: UByte): COpaquePointer =
  NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_short")
public fun export_nuget_wrap_short(`value`: Short): COpaquePointer =
  NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_ushort")
public fun export_nuget_wrap_ushort(`value`: UShort): COpaquePointer =
  NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_int")
public fun export_nuget_wrap_int(`value`: Int): COpaquePointer = NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_uint")
public fun export_nuget_wrap_uint(`value`: UInt): COpaquePointer = NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_long")
public fun export_nuget_wrap_long(`value`: Long): COpaquePointer = NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_ulong")
public fun export_nuget_wrap_ulong(`value`: ULong): COpaquePointer =
  NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_float")
public fun export_nuget_wrap_float(`value`: Float): COpaquePointer =
  NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_double")
public fun export_nuget_wrap_double(`value`: Double): COpaquePointer =
  NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_bool")
public fun export_nuget_wrap_bool(`value`: Boolean): COpaquePointer =
  NugetHandles.retain(value as Any)

@NugetRuntimeApi
@CName("nuget_wrap_char")
public fun export_nuget_wrap_char(`value`: Char): COpaquePointer = NugetHandles.retain(value as Any)

// ADR-239: the three known scalars at an erased position (a lambda's type argument, a callback's
// boxed result), boxed and read over the wires their ordinary positions use: .NET ticks for an
// `Instant` and a `Duration`, the RFC 9562 text for a `Uuid`. The caller disposes the handle.
@NugetRuntimeApi
@CName("nuget_wrap_instant")
public fun export_nuget_wrap_instant(ticks: Long): COpaquePointer =
  NugetHandles.retain(instantFromDotNetTicks(ticks) as Any)

@NugetRuntimeApi
@CName("nuget_unwrap_instant")
public fun export_nuget_unwrap_instant(handle: COpaquePointer): Long =
  (handle.asStableRef<Any>().get() as Instant).toDotNetTicks()

@NugetRuntimeApi
@CName("nuget_wrap_duration")
public fun export_nuget_wrap_duration(ticks: Long): COpaquePointer =
  NugetHandles.retain(durationFromDotNetTicks(ticks) as Any)

@NugetRuntimeApi
@CName("nuget_unwrap_duration")
public fun export_nuget_unwrap_duration(handle: COpaquePointer): Long =
  (handle.asStableRef<Any>().get() as Duration).toDotNetTicks()

@OptIn(ExperimentalUuidApi::class)
@NugetRuntimeApi
@CName("nuget_wrap_uuid")
public fun export_nuget_wrap_uuid(text: String): COpaquePointer =
  NugetHandles.retain(Uuid.parse(text) as Any)

@OptIn(ExperimentalUuidApi::class)
@NugetRuntimeApi
@CName("nuget_unwrap_uuid")
public fun export_nuget_unwrap_uuid(handle: COpaquePointer): String =
  (handle.asStableRef<Any>().get() as Uuid).toString()

@NugetRuntimeApi
@CName("nuget_func0_invoke")
public fun export_nuget_func0_invoke(handle: COpaquePointer): COpaquePointer? {
  val fn = handle.asStableRef<Function0<*>>().get()
  // Boundary nullability part A1: a lambda that legitimately returns null ships the null pointer,
  // the ADR-083 in-band null every other pointer-shaped wire already uses. The shipped
  // `retain(result as Any)` threw an uncaught `NullPointerException` inside an export with no error
  // slot, which terminates the host process (exit code 3, measured at a scratch mirror). The C
  // signature is unchanged: Kotlin/Native emits `void*` for both spellings.
  return fn.invoke()?.let(NugetHandles::retain)
}

@NugetRuntimeApi
@CName("nuget_func1_invoke")
public fun export_nuget_func1_invoke(
  handle: COpaquePointer,
  // Boundary nullability part A1: `IntPtr.Zero` IS the argument's null, so the slot is nullable
  // and the deref is safe-called. The shipped non-null spelling did
  // `arg0.asStableRef<Any>().get()` on a zero pointer, an uncaught NPE that killed the host
  // process.
  arg0: COpaquePointer?,
): COpaquePointer? {
  val fn = handle.asStableRef<Function1<Any?, Any?>>().get()
  val param0 = arg0?.asStableRef<Any>()?.get()
  return fn.invoke(param0)?.let(NugetHandles::retain)
}

@NugetRuntimeApi
@CName("nuget_func2_invoke")
public fun export_nuget_func2_invoke(
  handle: COpaquePointer,
  arg0: COpaquePointer?,
  arg1: COpaquePointer?,
): COpaquePointer? {
  val fn = handle.asStableRef<Function2<Any?, Any?, Any?>>().get()
  val param0 = arg0?.asStableRef<Any>()?.get()
  val param1 = arg1?.asStableRef<Any>()?.get()
  return fn.invoke(param0, param1)?.let(NugetHandles::retain)
}

@NugetRuntimeApi
@CName("nuget_func3_invoke")
public fun export_nuget_func3_invoke(
  handle: COpaquePointer,
  arg0: COpaquePointer?,
  arg1: COpaquePointer?,
  arg2: COpaquePointer?,
): COpaquePointer? {
  val fn = handle.asStableRef<Function3<Any?, Any?, Any?, Any?>>().get()
  val param0 = arg0?.asStableRef<Any>()?.get()
  val param1 = arg1?.asStableRef<Any>()?.get()
  val param2 = arg2?.asStableRef<Any>()?.get()
  return fn.invoke(param0, param1, param2)?.let(NugetHandles::retain)
}

@NugetRuntimeApi
@CName("nuget_suspend_func0_invoke")
public fun export_nuget_suspend_func0_invoke(
  handle: COpaquePointer,
  callbackPtr: COpaquePointer,
  userData: COpaquePointer,
): COpaquePointer {
  val fn = handle.asStableRef<SuspendFunction0<*>>().get()
  // ADR-128: the launch shape lives in `launchForCSharp`; this site owns only the call and
  // how its value becomes a handle. The `== Unit` test and the mint order are unchanged.
  return launchForCSharp(
    CoroutineScope(Dispatchers.Default),
    callbackPtr,
    userData,
    ::nugetRuntimeMappedType,
  ) {
    val result = fn.invoke()
    // Boundary nullability part A1: a null result rides the same null pointer `Unit` already does,
    // instead of `retain(null as Any)`, which was an uncaught NPE that killed the host.
    if (result == Unit) null else result?.let(NugetHandles::retain)
  }
}

@NugetRuntimeApi
@CName("nuget_suspend_func1_invoke")
public fun export_nuget_suspend_func1_invoke(
  handle: COpaquePointer,
  arg0: COpaquePointer?,
  callbackPtr: COpaquePointer,
  userData: COpaquePointer,
): COpaquePointer {
  val fn = handle.asStableRef<SuspendFunction1<Any?, Any?>>().get()
  // LOAD-BEARING: this `get()` runs SYNCHRONOUSLY, before `launchForCSharp` below, and that is the
  // only reason the C# caller may dispose the argument box as soon as the native call returns.
  // Moving it inside the launch block is a use-after-free.
  val param0 = arg0?.asStableRef<Any>()?.get()
  // ADR-128: the launch shape lives in `launchForCSharp`; this site owns only the call and
  // how its value becomes a handle. The `== Unit` test and the mint order are unchanged.
  return launchForCSharp(
    CoroutineScope(Dispatchers.Default),
    callbackPtr,
    userData,
    ::nugetRuntimeMappedType,
  ) {
    val result = fn.invoke(param0)
    // Boundary nullability part A1: a null result rides the same null pointer `Unit` already does,
    // instead of `retain(null as Any)`, which was an uncaught NPE that killed the host.
    if (result == Unit) null else result?.let(NugetHandles::retain)
  }
}

@NugetRuntimeApi
@CName("nuget_suspend_func2_invoke")
public fun export_nuget_suspend_func2_invoke(
  handle: COpaquePointer,
  arg0: COpaquePointer?,
  arg1: COpaquePointer?,
  callbackPtr: COpaquePointer,
  userData: COpaquePointer,
): COpaquePointer {
  val fn = handle.asStableRef<SuspendFunction2<Any?, Any?, Any?>>().get()
  // LOAD-BEARING, see `nuget_suspend_func1_invoke`: read synchronously, before the launch.
  val param0 = arg0?.asStableRef<Any>()?.get()
  val param1 = arg1?.asStableRef<Any>()?.get()
  // ADR-128: the launch shape lives in `launchForCSharp`; this site owns only the call and
  // how its value becomes a handle. The `== Unit` test and the mint order are unchanged.
  return launchForCSharp(
    CoroutineScope(Dispatchers.Default),
    callbackPtr,
    userData,
    ::nugetRuntimeMappedType,
  ) {
    val result = fn.invoke(param0, param1)
    // Boundary nullability part A1: a null result rides the same null pointer `Unit` already does,
    // instead of `retain(null as Any)`, which was an uncaught NPE that killed the host.
    if (result == Unit) null else result?.let(NugetHandles::retain)
  }
}

@NugetRuntimeApi
@CName("nuget_suspend_func3_invoke")
public fun export_nuget_suspend_func3_invoke(
  handle: COpaquePointer,
  arg0: COpaquePointer?,
  arg1: COpaquePointer?,
  arg2: COpaquePointer?,
  callbackPtr: COpaquePointer,
  userData: COpaquePointer,
): COpaquePointer {
  val fn = handle.asStableRef<SuspendFunction3<Any?, Any?, Any?, Any?>>().get()
  // LOAD-BEARING, see `nuget_suspend_func1_invoke`: read synchronously, before the launch.
  val param0 = arg0?.asStableRef<Any>()?.get()
  val param1 = arg1?.asStableRef<Any>()?.get()
  val param2 = arg2?.asStableRef<Any>()?.get()
  // ADR-128: the launch shape lives in `launchForCSharp`; this site owns only the call and
  // how its value becomes a handle. The `== Unit` test and the mint order are unchanged.
  return launchForCSharp(
    CoroutineScope(Dispatchers.Default),
    callbackPtr,
    userData,
    ::nugetRuntimeMappedType,
  ) {
    val result = fn.invoke(param0, param1, param2)
    // Boundary nullability part A1: a null result rides the same null pointer `Unit` already does,
    // instead of `retain(null as Any)`, which was an uncaught NPE that killed the host.
    if (result == Unit) null else result?.let(NugetHandles::retain)
  }
}

@NugetRuntimeApi
@CName("nuget_scope_create")
public fun export_nuget_scope_create(): COpaquePointer =
  NugetHandles.retain(CoroutineScope(SupervisorJob() + Dispatchers.Default))

@NugetRuntimeApi
@CName("nuget_scope_cancel")
public fun export_nuget_scope_cancel(handle: COpaquePointer?) {
  if (handle == null) {
    return
  }
  handle.asStableRef<CoroutineScope>().get().cancel()
}

@NugetRuntimeApi
@CName("nuget_scope_dispose")
public fun export_nuget_scope_dispose(handle: COpaquePointer?) {
  if (handle == null) {
    return
  }
  NugetHandles.release(handle)
}

@NugetRuntimeApi
@CName("nuget_scope_drain")
public fun export_nuget_scope_drain(
  scopeHandle: COpaquePointer,
  callbackPtr: COpaquePointer,
  userData: COpaquePointer,
): COpaquePointer {
  val scope = scopeHandle.asStableRef<CoroutineScope>().get()
  val callback = callbackPtr.reinterpret<CFunction<
        (COpaquePointer?, COpaquePointer?, Byte, COpaquePointer) -> Unit>>()
  val drainJob = scope.launch(scope.forgetful(), CoroutineStart.ATOMIC) {
    val self = coroutineContext[Job]
    val children: List<Job> = scope.coroutineContext[Job]
      ?.children
      ?.filter { it != self }
      ?.toList()
      .orEmpty()
    // ADR-207: a Flow collection parks on a credit only its reader returns. An enumerator nobody
    // reads or disposes would park it forever and hang this join, so collections are cancelled
    // first; each still reaches its cancel arm. The suspend calls are waited for, as before.
    children.filter(NugetFlowCollections::isCollection).forEach { it.cancel() }
    children.forEach { it.join() }
    callback.invoke(null, null, 0.toByte(), userData)
  }
  return NugetHandles.retain(drainJob)
}

@NugetRuntimeApi
@CName("nuget_job_cancel")
public fun export_nuget_job_cancel(handle: COpaquePointer?) {
  if (handle == null) {
    return
  }
  handle.asStableRef<Job>().get().cancel()
}

/**
 * ADR-207: returns the one credit a Flow collection's next `emit` parks on. The generated C#
 * `MoveNextAsync` calls it after each item it hands out. A full credit channel makes a repeated
 * call a silent no-op, and a finished collection simply never takes the credit.
 */
@NugetRuntimeApi
@CName("nuget_flow_resume")
public fun export_nuget_flow_resume(handle: COpaquePointer?) {
  if (handle == null) {
    return
  }
  handle.asStableRef<NugetFlowCollection>().get().credits.trySend(Unit)
}

@NugetRuntimeApi
@CName("nuget_job_dispose")
public fun export_nuget_job_dispose(handle: COpaquePointer?) {
  if (handle == null) {
    return
  }
  NugetHandles.release(handle)
}

@NugetRuntimeApi
public data class NugetError(
  public val type: String,
  /**
   * ADR-177: the Kotlin FQN of the first mapping row this node IS-A (most specific first), or
   * `null` when no row matches. [type] stays the concrete class.
   */
  public val mappedType: String?,
  public val message: String,
  public val stackTrace: String,
  public val cause: NugetError? = null,
) {
  /**
   * ADR-241: the node's own `Throwable`, outside the constructor so the data-class equality of the
   * fields above is unchanged. `nuget_error_cause_throwable` mints a counted handle to it for a
   * library's generated exception type; null for an envelope not built by [buildError].
   */
  public var throwable: Throwable? = null
    internal set
}

/**
 * ADR-177: [mappedType] is required, with no default, so a call site that has not been converted
 * to the per-module classifier fails to compile instead of silently losing its optional rows.
 * A null Kotlin message becomes the concrete type name rather than a generic placeholder.
 * ADR-200: each node's trace is its own [nugetTrimFrames] frames with no `Caused by:` section;
 * the cause crosses as [NugetError.cause].
 */
@NugetRuntimeApi
public fun buildError(e: Throwable, mappedType: (Throwable) -> String?): NugetError {
  val seen = mutableSetOf<Throwable>()
  fun build(t: Throwable): NugetError? {
    if (!seen.add(t)) return null
    val type: String = t::class.qualifiedName ?: t::class.simpleName ?: "UnknownException"
    return NugetError(
      type = type,
      mappedType = mappedType(t),
      message = t.message ?: type,
      stackTrace = buildString {
        append(t.toString())
        for (frame in nugetTrimFrames(t.getStackTrace())) {
          append("\n    at ").append(frame.trimEnd())
        }
      },
      cause = t.cause?.let(::build),
    ).also { node -> node.throwable = t }
  }
  return build(e)!!
}

/** ADR-200: a `kn_<stem>_...` module export or a `nuget_...` runtime export, `_` on Mach-O. */
private val NUGET_EXPORT_FRAME: Regex = Regex("""\s_?(kn_[a-z0-9_]+_|nuget_)\S* \+ \d+""")

private val FRAME_SYMBOL_OFFSET: Regex = Regex("""\s(\S+) \+ (\d+)(?=\s|\(|$)""")

/** ADR-200: no function body is 1 MiB; mingwX64 host frames show offsets of 22 million and up. */
private const val HOST_FRAME_MIN_OFFSET: Long = 1L shl 20

private fun isHostFrame(frame: String): Boolean {
  val match: MatchResult = FRAME_SYMBOL_OFFSET.find(frame) ?: return false
  val symbol: String = match.groupValues[1]
  val offset: Long? = match.groupValues[2].toLongOrNull()
  return symbol == "0x0" || offset == null || offset >= HOST_FRAME_MIN_OFFSET
}

/**
 * ADR-200: the Kotlin frames of one `Throwable.getStackTrace()`. Keeps frames up to and including
 * the first export frame, and always stops before the first frame that is unsymbolized (`0x0`) or
 * carries an implausible offset, which is how the host's CLR and OS frames print on mingwX64. A
 * worker-thread trace has no export frame, so only the second cut applies. A trace the rule would
 * empty is returned unchanged: under-trimming is the safe failure.
 */
internal fun nugetTrimFrames(frames: Array<String>): List<String> {
  val anchor: Int = frames.indexOfFirst { frame -> NUGET_EXPORT_FRAME.containsMatchIn(frame) }
  val bound: Int = if (anchor >= 0) anchor + 1 else frames.size
  val firstHost: Int = (0 until bound).firstOrNull { index -> isHostFrame(frames[index]) } ?: bound
  val kept: List<String> = frames.take(firstHost)
  return kept.ifEmpty { frames.toList() }
}

/**
 * ADR-177: the stdlib mapping rows, most specific first. Order is load-bearing:
 * `NumberFormatException : IllegalArgumentException` and, on Kotlin/Native,
 * `CancellationException : IllegalStateException`, so first `is` match wins only in this order.
 * `NoWhenBranchMatchedException` is `internal` in the stdlib and is matched by exact name.
 * The keys are the processor's non-optional `KOTLIN_EXCEPTION_TYPES` rows (a Tier 1 test pins it).
 */
@NugetRuntimeApi
public fun nugetStdlibMappedType(t: Throwable): String? = when {
  t is NumberFormatException -> "kotlin.NumberFormatException"
  t is IllegalArgumentException -> "kotlin.IllegalArgumentException"
  t is CancellationException -> "kotlin.coroutines.cancellation.CancellationException"
  t is IllegalStateException -> "kotlin.IllegalStateException"
  t is NoSuchElementException -> "kotlin.NoSuchElementException"
  t is ConcurrentModificationException -> "kotlin.ConcurrentModificationException"
  t is UnsupportedOperationException -> "kotlin.UnsupportedOperationException"
  t is ClassCastException -> "kotlin.ClassCastException"
  t is ArithmeticException -> "kotlin.ArithmeticException"
  t is NullPointerException -> "kotlin.NullPointerException"
  t::class.qualifiedName == "kotlin.NoWhenBranchMatchedException" ->
    "kotlin.NoWhenBranchMatchedException"
  else -> null
}

/**
 * ADR-202: the classifier this library's generated module installed, or null until it installs
 * one. One per linked library by construction: each Kotlin library statically links its own copy
 * of this runtime (ADR-127, ADR-178), so two libraries in one process never share it.
 */
internal val nugetModuleMappedType: AtomicReference<((Throwable) -> String?)?> =
  AtomicReference(null)

/**
 * ADR-202: installs the generated module's `nugetMappedType`, so the runtime-owned routes
 * (`nuget_suspend_func{0..3}_invoke`, `nuget_stateflow_collect`) classify with the module's
 * optional rows too. Idempotent. The generated code calls it, synchronously, in every export that
 * hands C# a handle one of those routes can later be invoked on, so it has always run first.
 */
@NugetRuntimeApi
public fun nugetInstallMappedType(classifier: (Throwable) -> String?) {
  nugetModuleMappedType.value = classifier
}

/**
 * ADR-202: what the runtime-owned routes classify with: the installed module classifier, or the
 * stdlib rows alone when nothing has been installed.
 */
@NugetRuntimeApi
public fun nugetRuntimeMappedType(t: Throwable): String? {
  val installed: ((Throwable) -> String?)? = nugetModuleMappedType.value
  return if (installed != null) installed(t) else nugetStdlibMappedType(t)
}

private tailrec fun NugetError.at(index: Int): NugetError =
  if (index == 0) this else cause!!.at(index - 1)

/**
 * ADR-129: the 67th export. Returns the version of this `nuget-runtime` klib, so a process can say
 * which runtime its `.dylib`/`.dll` actually carries instead of that being an `nm`-plus-cache-walk
 * question. Wire shape is the one every string-returning export above already uses: Kotlin/Native
 * hands out a `const char*` valid for the immediate call and C# copies it with
 * `Marshal.PtrToStringUTF8` (ADR-003).
 */
@NugetRuntimeApi
@CName("nuget_runtime_version")
public fun export_nuget_runtime_version(): String = NUGET_RUNTIME_VERSION

/**
 * ADR-161: the exception a Kotlin caller sees when the C# callback it invoked threw.
 *
 * Public, and thrown by [nugetCallbackCall], so a library author can `catch` it at the Kotlin call
 * site of the lambda. The message carries the managed type first so a `catch (e: Exception)` that
 * only prints `e.message` still names what actually failed on the other side.
 *
 * Deliberately not `@NugetRuntimeApi`: the marker fences what generated code calls, and this type
 * exists for the author's `catch` (ADR-127, 2026-10-22 amendment).
 */
public class NugetManagedException(
  public val managedType: String,
  public val managedMessage: String,
) : RuntimeException("$managedType: $managedMessage")

/**
 * ADR-161: the Kotlin-owned holder a C# thunk pushes through [export_nuget_managed_error_create]
 * and [nugetCallbackCall] reads back. Deliberately a raw [StableRef], not `NugetHandles.retain`:
 * the holder lives for the length of one callback return and never reaches a consumer, so counting
 * it would move every `nuget_live_handles` baseline for a thing no test can observe.
 */
internal class NugetManagedError(
  val type: String,
  val message: String,
  val kind: Int,
)

/**
 * ADR-161: the 71st export, and the only one part B adds. A generated `[UnmanagedCallersOnly]`
 * thunk calls this from inside its `catch` and stores the returned pointer in the trailing
 * `IntPtr* errOut` slot the Kotlin side supplied.
 *
 * [kind] is `1` for a managed cancellation (`OperationCanceledException`), `0` otherwise, mirroring
 * ADR-153's reverse-direction mapping so a cancelled C# callback cancels the Kotlin coroutine that
 * invoked it rather than failing it.
 */
@NugetRuntimeApi
@CName("nuget_managed_error_create")
public fun export_nuget_managed_error_create(
  type: String,
  message: String,
  kind: Int,
): COpaquePointer = StableRef.create(NugetManagedError(type, message, kind)).asCPointer()

/**
 * ADR-161: the Kotlin half of the forward callback error channel. Every generated invocation of a
 * user-code callback goes through here.
 *
 * The slot is allocated and zeroed by the caller (this function), which is ADR-104's structural
 * rule: the error is checked **before** the return value is touched, so a `!!` or an `asStableRef`
 * on the callback's result can never fire ahead of the managed exception that explains why the
 * result is absent. The holder is disposed here, by the side that owns it.
 */
@NugetRuntimeApi
public fun <R> nugetCallbackCall(block: (COpaquePointer) -> R): R = memScoped {
  val slot: COpaquePointerVar = alloc()
  slot.value = null
  val result: R = block(slot.ptr)
  val raw: COpaquePointer? = slot.value
  if (raw == null) return@memScoped result
  val ref: StableRef<NugetManagedError> = raw.asStableRef()
  val error: NugetManagedError = ref.get()
  ref.dispose()
  if (error.kind == 1) {
    throw CancellationException(
      "${error.type}: ${error.message}",
      NugetManagedException(error.type, error.message),
    )
  }
  throw NugetManagedException(error.type, error.message)
}

@NugetRuntimeApi
@CName("nuget_error_type")
public fun export_nuget_error_type(handle: COpaquePointer): String =
  handle.asStableRef<NugetError>().get().type

@NugetRuntimeApi
@CName("nuget_error_message")
public fun export_nuget_error_message(handle: COpaquePointer): String =
  handle.asStableRef<NugetError>().get().message

@NugetRuntimeApi
@CName("nuget_error_stacktrace")
public fun export_nuget_error_stacktrace(handle: COpaquePointer): String =
  handle.asStableRef<NugetError>().get().stackTrace

@NugetRuntimeApi
@CName("nuget_error_cause_count")
public fun export_nuget_error_cause_count(handle: COpaquePointer): Int {
  var e: NugetError? = handle.asStableRef<NugetError>().get()
  var n = 0
  while (e != null) {
    n++; e = e.cause
  }
  return n
}

@NugetRuntimeApi
@CName("nuget_error_cause_type")
public fun export_nuget_error_cause_type(handle: COpaquePointer, index: Int): String =
  handle.asStableRef<NugetError>().get().at(index).type

@NugetRuntimeApi
@CName("nuget_error_cause_message")
public fun export_nuget_error_cause_message(handle: COpaquePointer, index: Int): String =
  handle.asStableRef<NugetError>().get().at(index).message

@NugetRuntimeApi
@CName("nuget_error_cause_stacktrace")
public fun export_nuget_error_cause_stacktrace(handle: COpaquePointer, index: Int): String =
  handle.asStableRef<NugetError>().get().at(index).stackTrace

/**
 * ADR-177: the matched mapping row of node [index] (0 is the top), `""` when no row matched.
 * Additive: no `NugetRuntimeAbi` bump, a new generator against an old runtime already fails to
 * compile on the `buildError` call.
 */
@NugetRuntimeApi
@CName("nuget_error_cause_mapped_type")
public fun export_nuget_error_cause_mapped_type(handle: COpaquePointer, index: Int): String =
  handle.asStableRef<NugetError>().get().at(index).mappedType.orEmpty()

/**
 * ADR-241: a counted handle to node [index]'s `Throwable` (0 is the top), which the caller owns.
 * C# calls it only inside an exported-class arm of its generated `MapExported`, so a stdlib or
 * unexported-only exception mints no handle. Additive, as `nuget_error_cause_mapped_type`.
 */
@NugetRuntimeApi
@CName("nuget_error_cause_throwable")
public fun export_nuget_error_cause_throwable(handle: COpaquePointer, index: Int): COpaquePointer {
  val throwable: Throwable = requireNotNull(handle.asStableRef<NugetError>().get().at(index).throwable) {
    "nuget_error_cause_throwable: node $index of this envelope carries no Throwable"
  }
  return NugetHandles.retain(throwable)
}

private const val TICKS_UNIX_EPOCH: Long = 621_355_968_000_000_000L

private const val EPOCH_SECONDS_MIN: Long = -62_135_596_800L

private const val EPOCH_SECONDS_MAX: Long = 253_402_300_799L

@NugetRuntimeApi
public fun Instant.toDotNetTicks(): Long {
  require(epochSeconds in EPOCH_SECONDS_MIN..EPOCH_SECONDS_MAX) {
    "Instant $this is outside System.DateTimeOffset's range " +
        "(0001-01-01T00:00:00Z..9999-12-31T23:59:59.9999999Z)"
  }
  return TICKS_UNIX_EPOCH + epochSeconds * 10_000_000L + nanosecondsOfSecond / 100
}

@NugetRuntimeApi
public fun instantFromDotNetTicks(ticks: Long): Instant {
  require(ticks in 0L..3_155_378_975_999_999_999L) {
    "Tick value $ticks is not a valid System.DateTimeOffset"
  }
  val sinceEpoch: Long = ticks - TICKS_UNIX_EPOCH
  return Instant.fromEpochSeconds(
    epochSeconds = sinceEpoch / 10_000_000L,
    nanosecondAdjustment = ((sinceEpoch % 10_000_000L) * 100L).toInt(),
  )
}

private const val TIMESPAN_MAX_SECONDS: Long = 922_337_203_685L

private const val TIMESPAN_MAX_FRAC_TICKS: Long = 4_775_807L

private const val TIMESPAN_MIN_FRAC_TICKS: Long = -4_775_808L

@NugetRuntimeApi
public fun Duration.toDotNetTicks(): Long {
  require(isFinite()) {
    "Duration $this is infinite and cannot be represented as a System.TimeSpan"
  }
  return toComponents { seconds, nanoseconds ->
    require(seconds in -TIMESPAN_MAX_SECONDS..TIMESPAN_MAX_SECONDS) {
      "Duration $this is outside System.TimeSpan's range (about 10675199 days either side of zero)"
    }
    val frac: Long = nanoseconds / 100L
    require(!(seconds == TIMESPAN_MAX_SECONDS && frac > TIMESPAN_MAX_FRAC_TICKS)) {
      "Duration $this is outside System.TimeSpan's range (about 10675199 days either side of zero)"
    }
    require(!(seconds == -TIMESPAN_MAX_SECONDS && frac < TIMESPAN_MIN_FRAC_TICKS)) {
      "Duration $this is outside System.TimeSpan's range (about 10675199 days either side of zero)"
    }
    seconds * 10_000_000L + frac
  }
}

@NugetRuntimeApi
public fun durationFromDotNetTicks(ticks: Long): Duration =
  if (ticks in -92_233_720_368_547_758L..92_233_720_368_547_758L) (ticks * 100L).nanoseconds
  else (ticks / 10_000L).milliseconds

/**
 * ADR-102: the identity marker a generated C#-implemented bridge class carries, so a handle that
 * came from C# in the first place comes back as the original object rather than as a second
 * wrapper over its own bridge.
 */
@NugetRuntimeApi
public interface NugetCSharpBridge {
  public val nugetToken: COpaquePointer
}

@NugetRuntimeApi
@CName("nuget_csharp_token")
public fun export_nuget_csharp_token(handle: COpaquePointer): COpaquePointer? =
  (handle.asStableRef<Any>().get() as? NugetCSharpBridge)?.nugetToken

/**
 * ADR-237: the runtime kind of the value a box handle holds, which the C# `object` read
 * dispatches on. [OBJECT] is any other Kotlin object; C# then asks [export_nuget_box_type_name]
 * for its class and constructs the generated wrapper registered under that name, or an opaque
 * wrapper that hands the same object back.
 */
@NugetRuntimeApi
public object NugetBoxKind {
  public const val OBJECT: Int = 0
  public const val STRING: Int = 1
  public const val BOOL: Int = 2
  public const val BYTE: Int = 3
  public const val UBYTE: Int = 4
  public const val SHORT: Int = 5
  public const val USHORT: Int = 6
  public const val INT: Int = 7
  public const val UINT: Int = 8
  public const val LONG: Int = 9
  public const val ULONG: Int = 10
  public const val FLOAT: Int = 11
  public const val DOUBLE: Int = 12
  public const val CHAR: Int = 13
  public const val LIST: Int = 14
  public const val SET: Int = 15
  public const val MAP: Int = 16
  public const val CSHARP: Int = 17
  public const val BYTES: Int = 18

  public fun of(value: Any): Int = when (value) {
    is NugetCSharpBridge -> CSHARP
    is String -> STRING
    is Boolean -> BOOL
    is Byte -> BYTE
    is UByte -> UBYTE
    is Short -> SHORT
    is UShort -> USHORT
    is Int -> INT
    is UInt -> UINT
    is Long -> LONG
    is ULong -> ULONG
    is Float -> FLOAT
    is Double -> DOUBLE
    is Char -> CHAR
    is ByteArray -> BYTES
    is List<*> -> LIST
    is Set<*> -> SET
    is Map<*, *> -> MAP
    else -> OBJECT
  }
}

/** ADR-237: `int32_t nuget_box_kind(void* handle)`, a [NugetBoxKind] tag for the boxed value. */
@NugetRuntimeApi
@CName("nuget_box_kind")
public fun export_nuget_box_kind(handle: COpaquePointer): Int =
  NugetBoxKind.of(handle.asStableRef<Any>().get())

/**
 * ADR-237: `int32_t nuget_box_type_name(void* handle, uint8_t* buffer, int32_t capacity)`, the
 * UTF-8 Kotlin qualified name of the boxed value's class, the key the generated C# wrapper table is
 * registered under. Copies it into [buffer] when it fits in [capacity] bytes and returns its byte
 * length either way, so the caller retries with a larger buffer; -1 for a class with no qualified
 * name (a local or anonymous one). The caller owns the buffer, so nothing is allocated per read.
 */
@NugetRuntimeApi
@CName("nuget_box_type_name")
public fun export_nuget_box_type_name(
  handle: COpaquePointer,
  buffer: CPointer<ByteVar>?,
  capacity: Int,
): Int {
  val name: ByteArray = handle.asStableRef<Any>().get()::class.qualifiedName?.encodeToByteArray()
    ?: return -1
  if (buffer != null && name.size <= capacity && name.isNotEmpty()) {
    name.usePinned { pinned -> memcpy(buffer, pinned.addressOf(0), name.size.convert()) }
  }
  return name.size
}

/**
 * ADR-237: a C# object with no Kotlin counterpart, held as a `GCHandle` [nugetToken]. It reads back
 * in C# as the same instance through `nuget_csharp_token`, and the C# [release] function frees the
 * `GCHandle` once Kotlin collects the box.
 */
@NugetRuntimeApi
public class NugetManagedObject(
  override val nugetToken: COpaquePointer,
  release: CPointer<CFunction<(COpaquePointer) -> Unit>>,
) : NugetCSharpBridge {
  @Suppress("unused")
  private val cleaner = createCleaner(release to nugetToken) { (free, token) -> free.invoke(token) }
}

/** ADR-237: boxes a C# `GCHandle` [token] as a [NugetManagedObject], freed by [release]. */
@NugetRuntimeApi
@CName("nuget_box_managed")
public fun export_nuget_box_managed(
  token: COpaquePointer,
  release: COpaquePointer,
): COpaquePointer =
  NugetHandles.retain(NugetManagedObject(token, release.reinterpret()))

/**
 * `void nuget_gc_collect(void)`: frozen 1.0 `nuget_*` ABI (ADR-186).
 *
 * Frozen contract: performs one Kotlin GC round before returning. Cleaner-driven releases
 * (ADR-084) are not guaranteed complete on return; callers loop.
 *
 * The body depends on the experimental `GC.collect()`. If a future Kotlin/Native removes it, this
 * export calls the replacement; with no replacement, a no-op body is a documented minor change.
 * Removing the symbol is a major change.
 */
@NugetRuntimeApi
@CName("nuget_gc_collect")
@OptIn(NativeRuntimeApi::class)
public fun export_nuget_gc_collect() {
  GC.collect()
}

@NugetRuntimeApi
@CName("nuget_stateflow_collect")
public fun export_nuget_stateflow_collect(
  flowHandle: COpaquePointer,
  scopeHandle: COpaquePointer?,
  onNextPtr: COpaquePointer,
  onCompletePtr: COpaquePointer,
  onErrorPtr: COpaquePointer,
  userData: COpaquePointer,
): COpaquePointer {
  val flow = flowHandle.asStableRef<StateFlow<*>>().get()
  // ADR-068 (2026-09-27 amendment): a top-level `suspend fun` returning `StateFlow<T>` has no
  // parent class scope and passes null. The collection then launches on an ad-hoc scope, the
  // same one the top-level suspend call itself launches on; the returned job is still the only
  // cancellation handle, and the C# enumerator cancels and frees it.
  val scope = scopeHandle?.asStableRef<CoroutineScope>()?.get()
    ?: CoroutineScope(Dispatchers.Default)
  // ADR-128: `collectForCSharp` owns the trio of callbacks and the launch; the flow handle is
  // still dereferenced before the launch, as today, and only `.collect` moves into the body.
  return collectForCSharp(
    scope,
    onNextPtr,
    onCompletePtr,
    onErrorPtr,
    userData,
    ::nugetRuntimeMappedType,
  ) { emit ->
    // A null value (a `StateFlow<T?>` element) crosses as a null item with `isCancelled = 0`,
    // ADR-067's null-element wire, instead of faulting the channel with a NullPointerException.
    // A non-null value is boxed exactly as before.
    flow.collect { value -> emit(value?.let { NugetHandles.retain(it) }) }
  }
}

@NugetRuntimeApi
@CName("nuget_stateflow_value")
public fun export_nuget_stateflow_value(flowHandle: COpaquePointer): COpaquePointer =
  NugetHandles.retain(flowHandle.asStableRef<StateFlow<*>>().get().value as Any)

/**
 * The 68th export: the null-aware sibling of [export_nuget_stateflow_value], for a
 * `suspend fun (): StateFlow<T?>`. A null `.value` returns a null handle, which C#'s
 * `FromHandle<T?>` reads as null; a non-null value is boxed exactly as the sibling boxes it. A
 * sibling rather than a widened return: `nuget_stateflow_value` keeps its "never returns NULL"
 * contract byte for byte for anything that already binds it.
 */
@NugetRuntimeApi
@CName("nuget_stateflow_value_or_null")
public fun export_nuget_stateflow_value_or_null(flowHandle: COpaquePointer): COpaquePointer? =
  flowHandle.asStableRef<StateFlow<*>>().get().value?.let { NugetHandles.retain(it) }

/**
 * ADR-236: a lambda property setter's read of the lambda handle C# passed. The handle is erased to
 * `Any` (a `KotlinFunc` carries either the Kotlin lambda it was read from or the one
 * `nuget_func{n}_from_managed` minted over a C# delegate), and the property's own function type is
 * the expected type at the assignment, so the cast is unchecked by construction.
 */
@NugetRuntimeApi
@Suppress("UNCHECKED_CAST")
public fun <T> nugetUncheckedCast(value: Any?): T = value as T
