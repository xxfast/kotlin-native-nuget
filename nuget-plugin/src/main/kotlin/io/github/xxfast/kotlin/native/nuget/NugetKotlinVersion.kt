package io.github.xxfast.kotlin.native.nuget

// ADR-195: one plugin release supports Kotlin from KOTLIN_FLOOR up to KOTLIN_TESTED. Below the
// floor the compiler cannot read the published klibs; above the last tested version it is
// expected to work but is unproven.
internal sealed interface KotlinSupport {
  data object Supported : KotlinSupport
  data class BelowFloor(val message: String) : KotlinSupport
  data class AboveTested(val message: String) : KotlinSupport
  data class Unrecognised(val message: String) : KotlinSupport
}

private val NUMERIC_VERSION = Regex("""^(\d+)\.(\d+)\.(\d+)""")

// Only the leading numeric major.minor.patch counts, so `2.4.0-RC2` compares as `2.4.0`.
private fun parse(version: String): List<Int>? =
  NUMERIC_VERSION.find(version)?.groupValues?.drop(1)?.map(String::toInt)

private fun compare(left: List<Int>, right: List<Int>): Int =
  left.zip(right).map { (l, r) -> l.compareTo(r) }.firstOrNull { it != 0 } ?: 0

internal fun kotlinSupport(current: String, floor: String, tested: String): KotlinSupport {
  val floorParts: List<Int> = requireNotNull(parse(floor)) { "[nuget] Kotlin floor '$floor' is not major.minor.patch" }
  val testedParts: List<Int> = requireNotNull(parse(tested)) { "[nuget] Kotlin tested '$tested' is not major.minor.patch" }
  val currentParts: List<Int> = parse(current) ?: return KotlinSupport.Unrecognised(
    "[nuget] Could not read the Kotlin version '$current'; kotlin-native-nuget $PLUGIN_VERSION supports " +
      "Kotlin $floor to $tested and did not check this build.",
  )

  val abi = "${floorParts[0]}.${floorParts[1]}"
  if (compare(currentParts, floorParts) < 0) return KotlinSupport.BelowFloor(
    "[nuget] Kotlin $current is not supported. kotlin-native-nuget $PLUGIN_VERSION needs Kotlin $floor or newer: " +
      "its nuget-runtime and nuget-annotations klibs are built at klib ABI $abi, which an older Kotlin/Native " +
      "compiler cannot read. Update the Kotlin Gradle plugin to $floor or newer.",
  )

  if (compare(currentParts, testedParts) > 0) return KotlinSupport.AboveTested(
    "[nuget] Kotlin $current is newer than the last version kotlin-native-nuget $PLUGIN_VERSION was tested " +
      "with ($tested). It is expected to work. If it does not, update the plugin.",
  )

  return KotlinSupport.Supported
}

/**
 * ADR-245: the warning for a resolved `kotlin-winrt` runtime [current] outside [floor] to
 * [tested], or null inside it. Never an error, below the floor included: `kotlin-winrt` is 0.x and
 * the plugin reads only its klib names, so an untested version usually still crosses.
 */
internal fun kotlinWinRTWarning(current: String, floor: String, tested: String): String? {
  val floorParts: List<Int> = requireNotNull(parse(floor)) { "[nuget] kotlin-winrt floor '$floor' is not major.minor.patch" }
  val testedParts: List<Int> = requireNotNull(parse(tested)) { "[nuget] kotlin-winrt tested '$tested' is not major.minor.patch" }
  val range: String = if (floor == tested) floor else "$floor to $tested"
  val currentParts: List<Int> = parse(current)
    ?: return "w: [nuget] Could not read the kotlin-winrt version '$current'; kotlin-native-nuget " +
      "$PLUGIN_VERSION was built against kotlin-winrt $range and did not check this build."

  if (compare(currentParts, floorParts) < 0) {
    return "w: [nuget] kotlin-winrt $current is older than the oldest version kotlin-native-nuget " +
      "$PLUGIN_VERSION was built against ($floor). A WinRT type may be skipped or cross wrongly. " +
      "Update kotlin-winrt to $floor or newer."
  }
  if (compare(currentParts, testedParts) > 0) {
    return "w: [nuget] kotlin-winrt $current is newer than the last version kotlin-native-nuget " +
      "$PLUGIN_VERSION was tested with ($tested). It is expected to work. If a WinRT type is " +
      "skipped or does not compile, update the plugin."
  }
  return null
}
