package io.github.xxfast.kotlin.native.nuget.winrt

import io.github.composefluent.winrt.runtime.ExceptionHelpers
import io.github.composefluent.winrt.runtime.HResult
import io.github.composefluent.winrt.runtime.WinRTRuntimeException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import windows.storage.streams.InMemoryRandomAccessStream

/**
 * ADR-245 slice 7: a WinRT failure inside Kotlin reaches C# as the exception a C# caller of the
 * same WinRT API gets, not as a generic `KotlinException`. Oreo knocks the litter box over: every
 * member here fails on purpose.
 */
object Faults {
  /** C# closed [stream] first, so its read fails inside WinRT with `RO_E_CLOSED`. */
  fun sizeOf(stream: InMemoryRandomAccessStream): Long = stream.size.toLong()

  /** Kotlin closes its own stream (`IClosable.Close`), then reads it. */
  fun closedSize(): Long {
    val stream = InMemoryRandomAccessStream()
    stream.close()
    return stream.size.toLong()
  }

  /** A WinRT failure as the cause of a Kotlin one: the cause maps by its HRESULT too. */
  fun wrappedSize(): Long = try {
    closedSize()
  } catch (failure: RuntimeException) {
    throw IllegalStateException("Oreo knocked the litter box over", failure)
  }

  /** Kotlin drops its own reference, then reads: `kotlin-winrt` throws with no HRESULT at all. */
  fun releasedSize(): Long {
    val stream = InMemoryRandomAccessStream()
    stream.nativeObject.close()
    return stream.size.toLong()
  }

  /** `E_BOUNDS`, which CsWinRT maps to `ArgumentOutOfRangeException` and .NET alone does not. */
  fun outOfBounds() {
    ExceptionHelpers.throwExceptionForHR(E_BOUNDS)
  }

  /** `ERROR_INVALID_STATE`, an HRESULT no table maps to a specific exception. */
  fun invalidState() {
    ExceptionHelpers.throwExceptionForHR(ERROR_INVALID_STATE)
  }

  /** The `RO_E_CLOSED` read through the `suspend` route. */
  suspend fun sizeLater(stream: InMemoryRandomAccessStream): Long = stream.size.toLong()

  /** The `RO_E_CLOSED` read inside a `Flow`, mid-collect. */
  fun sizes(stream: InMemoryRandomAccessStream): Flow<Long> = flow { emit(stream.size.toLong()) }

  /**
   * A WinRT failure with [code] and Kotlin's own [message], as `kotlin-winrt` builds one for a
   * failed call. A success code (`0`, `1`) is legal and is no WinRT failure at all.
   */
  fun fail(code: Int, message: String) {
    throw WinRTRuntimeException(message, HResult(code))
  }

  /** A WinRT failure with a Kotlin cause below it: the mapped exception keeps it as its inner. */
  fun failWithCause(code: Int) {
    throw WinRTRuntimeException(SPILLED, HResult(code), IllegalArgumentException(FULL))
  }

  /** A Kotlin failure over that WinRT failure: the chain survives on both sides of the mapping. */
  fun wrappedWithCause(code: Int) {
    val winrt = WinRTRuntimeException(SPILLED, HResult(code), IllegalArgumentException(FULL))
    throw IllegalStateException("Mylo saw it happen", winrt)
  }

  private const val SPILLED: String = "Oreo tipped the water bowl"
  private const val FULL: String = "the bowl was full"

  private const val E_BOUNDS: Int = 0x8000000B.toInt()
  private const val ERROR_INVALID_STATE: Int = 0x8007139F.toInt()
}

/**
 * A value class over a plain type whose members hand out a WinRT object. Kotlin dropped the
 * reference before it returned, so taking the pointer throws, after the member's own body is done.
 */
value class Shard(val name: String) {
  /** `RO_E_CLOSED`, from a method. */
  fun stream(): InMemoryRandomAccessStream = released()

  /** `RO_E_CLOSED`, from a getter. */
  val spare: InMemoryRandomAccessStream? get() = released()

  private fun released(): InMemoryRandomAccessStream {
    val stream = InMemoryRandomAccessStream()
    stream.nativeObject.close()
    return stream
  }
}
