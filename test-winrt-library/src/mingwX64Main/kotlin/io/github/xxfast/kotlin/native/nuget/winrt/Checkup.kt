package io.github.xxfast.kotlin.native.nuget.winrt

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.fold
import windows.media.streaming.adaptive.AdaptiveMediaSourceCreationStatus
import windows.security.cryptography.certificates.ChainValidationResult
import windows.storage.FileAttributes
import windows.storage.streams.ByteOrder
import windows.storage.streams.DataWriter

/**
 * ADR-245 slice 7: `kotlin-winrt` enums cross as the CsWinRT enum at every position, a cast both
 * ways, never a wrapper. Oreo's yearly checkup: every verdict is one C# can name and switch on.
 */
class Checkup(var verdict: ChainValidationResult) {
  /** A nullable enum property. */
  var previous: ChainValidationResult? = null

  /** A flags enum (`u4`), combined bits and all. */
  var attributes: FileAttributes = FileAttributes.Normal

  /** The raw value, so C# can check what Kotlin received. */
  fun rawOf(value: ChainValidationResult): Int = value.abiValue

  /** Any raw value Kotlin is handed, named or not. */
  fun fromRaw(raw: Int): ChainValidationResult = ChainValidationResult(raw)

  /** A non-default value made in Kotlin. */
  fun revoked(): ChainValidationResult = ChainValidationResult.Revoked

  /** Combines flags in Kotlin. */
  fun combine(first: FileAttributes, second: FileAttributes): FileAttributes = first or second

  fun bitsOf(value: FileAttributes): Long = value.abiValue.toLong()

  /** A second enum from another namespace. */
  fun status(raw: Int): AdaptiveMediaSourceCreationStatus = AdaptiveMediaSourceCreationStatus(raw)

  /** An enum read back from a real WinRT object, through the COM ABI. */
  fun byteOrder(bigEndian: Boolean): ByteOrder {
    val writer = DataWriter()
    writer.byteOrder = if (bigEndian) ByteOrder.BigEndian else ByteOrder.LittleEndian
    val read: ByteOrder = writer.byteOrder
    writer.close()
    return read
  }

  fun maybe(present: Boolean): ChainValidationResult? = if (present) verdict else null

  fun isPresent(value: ChainValidationResult?): Boolean = value != null

  fun history(): List<ChainValidationResult> =
    listOf(ChainValidationResult.Success, ChainValidationResult.Revoked, ChainValidationResult(99))

  fun count(values: List<ChainValidationResult>): Int =
    values.count { it == ChainValidationResult.Revoked }

  fun maybes(): List<ChainValidationResult?> = listOf(ChainValidationResult.Untrusted, null)

  fun countPresent(values: List<ChainValidationResult?>): Int = values.count { it != null }

  fun distinct(): Set<ChainValidationResult> = setOf(ChainValidationResult.Untrusted)

  fun contains(values: Set<ChainValidationResult>): Boolean =
    ChainValidationResult.Revoked in values

  fun byName(): Map<String, ChainValidationResult> = mapOf("oreo" to ChainValidationResult.Revoked)

  fun tally(): Map<ChainValidationResult, Int> = mapOf(ChainValidationResult.Untrusted to 2)

  fun lookup(values: Map<ChainValidationResult, String>): String? =
    values[ChainValidationResult.Revoked]

  fun masks(): List<FileAttributes> = listOf(FileAttributes.ReadOnly or FileAttributes.Archive)

  /** Flags with bit 31 set, boxed: a `u4` enum keeps its top bit through every erased position. */
  fun highBoxed(): Any = HIGH

  fun bitsOfBoxed(value: Any): Long = (value as FileAttributes).abiValue.toLong()

  fun highMasks(): List<FileAttributes> = listOf(HIGH)

  fun bitsOfAll(values: List<FileAttributes>): Long =
    values.fold(0L) { bits, value -> bits or value.abiValue.toLong() }

  fun highStream(): Flow<FileAttributes> = flow { emit(HIGH) }

  suspend fun bitsOfStream(incoming: Flow<FileAttributes>): Long =
    incoming.fold(0L) { bits, value -> bits or value.abiValue.toLong() }

  suspend fun later(): ChainValidationResult = ChainValidationResult.Revoked

  suspend fun judge(value: ChainValidationResult): Int = value.abiValue

  fun stream(): Flow<ChainValidationResult> = flow {
    emit(ChainValidationResult.Untrusted)
    emit(ChainValidationResult.Revoked)
  }

  suspend fun countRevoked(incoming: Flow<ChainValidationResult>): Int =
    incoming.count { it == ChainValidationResult.Revoked }

  fun attempt(succeed: Boolean): Result<ChainValidationResult> =
    if (succeed) Result.success(ChainValidationResult.Revoked)
    else Result.failure(IllegalStateException("Oreo ran off"))

  fun boxed(): Any = ChainValidationResult.Revoked

  fun rawOfBoxed(value: Any): Int = (value as ChainValidationResult).abiValue

  fun inspect(look: (ChainValidationResult) -> Unit) {
    look(ChainValidationResult.Revoked)
  }

  fun decide(make: () -> ChainValidationResult): Int = make().abiValue

  fun judgeLater(): (ChainValidationResult) -> Int = { it.abiValue }

  /** A hot flow C# reads and writes. */
  val held: MutableStateFlow<ChainValidationResult> =
    MutableStateFlow(ChainValidationResult.Untrusted)

  val state: StateFlow<ChainValidationResult> get() = held

  /** A stored callback, invoked after the setter returned. */
  var listener: ((ChainValidationResult) -> Unit)? = null

  fun announce() {
    listener?.invoke(held.value)
  }
}

private val HIGH: FileAttributes = FileAttributes(0x80000000u or 1u)
