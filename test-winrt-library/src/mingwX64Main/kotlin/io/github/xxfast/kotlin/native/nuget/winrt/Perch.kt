package io.github.xxfast.kotlin.native.nuget.winrt

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.fold
import windows.devices.gpio.GpioChangeRecord
import windows.devices.gpio.GpioPinEdge
import windows.foundation.Point
import windows.foundation.Rect
import windows.foundation.numerics.Matrix3x2
import windows.foundation.numerics.Matrix4x4
import windows.foundation.numerics.Plane
import windows.foundation.numerics.Quaternion
import windows.foundation.numerics.Vector2
import windows.foundation.numerics.Vector3
import windows.foundation.numerics.Vector4
import windows.graphics.SizeInt32
import windows.graphics.directx.DirectXPixelFormat
import windows.graphics.directx.direct3d11.Direct3DMultisampleDescription
import windows.graphics.directx.direct3d11.Direct3DSurfaceDescription
import windows.media.MediaTimeRange
import windows.media.`import`.PhotoImportProgress
import windows.media.core.TimedTextPoint
import windows.media.core.TimedTextUnit
import windows.networking.networkoperators.ProfileUsage
import windows.networking.sockets.BandwidthStatistics
import windows.storage.search.SortEntry
import windows.ui.input.preview.injection.InjectedInputPoint
import windows.ui.input.preview.injection.InjectedInputPointerInfo
import windows.ui.input.preview.injection.InjectedInputPointerOptions
import windows.web.http.HttpProgress
import kotlin.time.Duration.Companion.milliseconds

/**
 * ADR-245 slice 8: blittable `kotlin-winrt` structs cross as the CsWinRT struct, their ABI bytes
 * both ways, never a wrapper. Oreo's perch: where she sits, how big her window is, how long each
 * nap ran. Every value made here has no field at its default, so C# reading one proves the field.
 */
class Perch(var spot: Point) {
  var window: SizeInt32 = SizeInt32(640, 480)

  /** A nullable struct property. */
  var lastNap: MediaTimeRange? = null

  /** A CsWinRT-mapped struct with a second spelling in C# (`_x`, `X`): same bytes. */
  fun describe(spot: Point): String = "${spot.x},${spot.y}"

  fun area(size: SizeInt32): Int = size.width * size.height

  fun grow(size: SizeInt32): SizeInt32 = SizeInt32(size.width * 2, size.height + 1)

  /** Two `TimeSpan` fields: a Kotlin `Duration` is a WinRT `TimeSpan` is a C# `TimeSpan`. */
  fun nap(): MediaTimeRange = MediaTimeRange(1500.milliseconds, 2750.milliseconds)

  fun napLength(range: MediaTimeRange): Long = (range.end - range.start).inWholeMilliseconds

  fun bounds(): Rect = Rect(1f, 2f, 3f, 4f)

  fun perimeter(rect: Rect): Float = 2 * (rect.width + rect.height)

  /** An enum field after two `f8`s, trailing padding included. */
  fun caption(): TimedTextPoint = TimedTextPoint(10.5, 20.25, TimedTextUnit.Percentage)

  fun captionText(point: TimedTextPoint): String = "${point.x}/${point.y}/${point.unit.abiValue}"

  /** A flags enum, a nested struct and an 8-byte field after padding. */
  fun touch(): InjectedInputPointerInfo = InjectedInputPointerInfo(
    7u, InjectedInputPointerOptions(0x11u), InjectedInputPoint(3, -4), 250u, 9_000_000_000UL,
  )

  fun touchText(info: InjectedInputPointerInfo): String =
    "${info.pointerId}/${info.pointerOptions.abiValue}/${info.pixelLocation.positionX}," +
      "${info.pixelLocation.positionY}/${info.timeOffsetInMilliseconds}/${info.performanceCount}"

  /** A nested struct after an enum field. */
  fun surface(): Direct3DSurfaceDescription = Direct3DSurfaceDescription(
    1920, 1080, DirectXPixelFormat(87), Direct3DMultisampleDescription(4, 2),
  )

  fun surfaceText(description: Direct3DSurfaceDescription): String =
    "${description.width}x${description.height}/${description.format.abiValue}/" +
      "${description.multisampleDescription.count}:${description.multisampleDescription.quality}"

  /** `b1` fields: one byte each on both sides. */
  fun bandwidth(): BandwidthStatistics = BandwidthStatistics(1u, 2u, 3u, 4u, true, false)

  fun bandwidthText(stats: BandwidthStatistics): String =
    "${stats.outboundBitsPerSecond}/${stats.inboundBitsPerSecond}/" +
      "${stats.outboundBitsPerSecondInstability}/${stats.inboundBitsPerSecondInstability}/" +
      "${stats.outboundBandwidthPeaked}/${stats.inboundBandwidthPeaked}"

  /** CsWinRT spells these `System.Numerics`. */
  fun heading(): Vector3 = Vector3(1f, 2f, 3f)

  fun headingText(vector: Vector3): String = "${vector.x},${vector.y},${vector.z}"

  fun transform(): Matrix4x4 =
    Matrix4x4(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f, 11f, 12f, 13f, 14f, 15f, 16f)

  /** Every field read by name, so a transposed or reordered read shows. */
  fun matrixText(matrix: Matrix4x4): String = with(matrix) {
    listOf(m11, m12, m13, m14, m21, m22, m23, m24, m31, m32, m33, m34, m41, m42, m43, m44)
  }.joinToString(",")

  fun skew(): Matrix3x2 = Matrix3x2(1f, 2f, 3f, 4f, 5f, 6f)

  fun skewText(matrix: Matrix3x2): String =
    with(matrix) { listOf(m11, m12, m21, m22, m31, m32) }.joinToString(",")

  fun ground(): Plane = Plane(Vector3(1f, 2f, 3f), 4f)

  fun groundText(plane: Plane): String =
    with(plane) { listOf(normal.x, normal.y, normal.z, d) }.joinToString(",")

  fun turn(): Quaternion = Quaternion(1f, 2f, 3f, 4f)

  fun turnText(turn: Quaternion): String = with(turn) { listOf(x, y, z, w) }.joinToString(",")

  fun flat(): Vector2 = Vector2(1f, 2f)

  fun flatText(vector: Vector2): String = "${vector.x},${vector.y}"

  fun wide(): Vector4 = Vector4(1f, 2f, 3f, 4f)

  fun wideText(vector: Vector4): String = with(vector) { listOf(x, y, z, w) }.joinToString(",")

  /** A `TimeSpan` and an enum field. */
  fun edge(): GpioChangeRecord = GpioChangeRecord(1234.milliseconds, GpioPinEdge.RisingEdge)

  /** A package Kotlin spells with a keyword segment, `windows.media.import`. */
  fun importProgress(): PhotoImportProgress = PhotoImportProgress(3u, 9u, 4096uL, 8192uL, 0.5)

  fun importText(progress: PhotoImportProgress): String =
    "${progress.itemsImported}/${progress.totalItemsToImport}/${progress.bytesImported}/" +
      "${progress.totalBytesToImport}/${progress.importProgress}"

  fun maybeSpot(present: Boolean): Point? = if (present) spot else null

  fun isPresent(spot: Point?): Boolean = spot != null

  /** A defaulted struct: C# omits it as `Point? = null`. */
  fun place(at: Point = Point(1f, 2f), label: String = "here"): String = "$label@${at.x},${at.y}"

  /** A defaulted nullable struct: `KotlinOptional<Point?>`, so an explicit null is not unset. */
  fun maybePlace(at: Point? = Point(3f, 4f)): String = at?.let { "${it.x},${it.y}" } ?: "none"

  fun sizes(): List<SizeInt32> = listOf(SizeInt32(1, 2), SizeInt32(3, 4))

  fun totalArea(sizes: List<SizeInt32>): Int = sizes.sumOf { it.width * it.height }

  /** Two equal structs in, one out: Kotlin structs compare by value. */
  fun distinctSizes(): Set<SizeInt32> = setOf(SizeInt32(1, 2), SizeInt32(1, 2), SizeInt32(5, 6))

  fun countDistinct(sizes: Set<SizeInt32>): Int = sizes.size

  fun containsWindow(sizes: Set<SizeInt32>): Boolean = SizeInt32(640, 480) in sizes

  fun named(): Map<String, SizeInt32> = mapOf("oreo" to SizeInt32(11, 12))

  fun lookup(frames: Map<SizeInt32, String>): String? = frames[SizeInt32(640, 480)]

  /** A struct value beside a string key, so the value side mints the handle. */
  fun indexArea(index: Map<String, SizeInt32>): Int = index.values.sumOf { it.width * it.height }

  /** A struct key beside a nested collection value, which can throw after the key is minted. */
  fun frameCount(frames: Map<SizeInt32, List<String>>): Int = frames.values.sumOf { it.size }

  fun maybes(): List<SizeInt32?> = listOf(SizeInt32(7, 8), null)

  fun countPresent(sizes: List<SizeInt32?>): Int = sizes.count { it != null }

  suspend fun later(): SizeInt32 = SizeInt32(13, 14)

  suspend fun areaLater(size: SizeInt32): Int = size.width * size.height

  fun stream(): Flow<SizeInt32> = flow {
    emit(SizeInt32(15, 16))
    emit(SizeInt32(17, 18))
  }

  suspend fun totalOf(incoming: Flow<SizeInt32>): Int =
    incoming.fold(0) { total, size -> total + size.width * size.height }

  fun attempt(succeed: Boolean): Result<SizeInt32> =
    if (succeed) Result.success(SizeInt32(19, 20))
    else Result.failure(IllegalStateException("Oreo fell off the perch"))

  fun boxed(): Any = SizeInt32(21, 22)

  fun areaOfBoxed(value: Any): Int = (value as SizeInt32).let { it.width * it.height }

  fun inspect(look: (SizeInt32) -> Unit) {
    look(SizeInt32(23, 24))
  }

  fun measure(make: () -> SizeInt32): Int = make().let { it.width * it.height }

  fun measurer(): (SizeInt32) -> Int = { it.width * it.height }

  /** A hot flow C# reads and writes. */
  val held: MutableStateFlow<SizeInt32> = MutableStateFlow(SizeInt32(25, 26))

  val state: StateFlow<SizeInt32> get() = held

  /** A stored callback, invoked after the setter returned. */
  var listener: ((SizeInt32) -> Unit)? = null

  fun announce() {
    listener?.invoke(held.value)
  }

  /** Skipped, `WINRT_NON_BLITTABLE_STRUCT`: an `HSTRING` field. */
  fun sortBy(entry: SortEntry): String = entry.propertyName

  /** Skipped, `WINRT_NON_BLITTABLE_STRUCT`: C# widens its `DateTime` to a `DateTimeOffset`. */
  fun usage(): ProfileUsage = error("never bound")

  /** Skipped, `WINRT_NON_BLITTABLE_STRUCT`: two `IReference<UInt64>` fields. */
  fun progress(): HttpProgress = error("never bound")
}

/** A struct as a data class component: the class stays a handle, the component crosses. */
data class Sighting(val at: Point, val name: String)

/** A struct receiver: a C# extension method on the CsWinRT struct. */
fun Point.offset(dx: Float): Point = Point(x + dx, y)

/** Struct receivers of extension properties: C# 14 `extension(Point)` and `extension(Point?)`. */
val Point.horizontal: Float get() = x

val Point?.hasLocation: Boolean get() = this != null
