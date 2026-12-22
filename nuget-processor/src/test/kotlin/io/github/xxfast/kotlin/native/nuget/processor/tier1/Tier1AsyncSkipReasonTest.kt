package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * An async member skipped for the type it awaits, emits or takes reads that type's own code and
 * name, once. A WinRT struct with a String field and an opt-in type used to read "but not the
 * generic type SortEntry", which is neither generic nor the reason.
 */
class Tier1AsyncSkipReasonTest {
  private fun members(type: String): String = """
    suspend fun later(): $type = error("")
    suspend fun laterList(): List<$type> = error("")
    suspend fun laterState(): StateFlow<$type> = error("")
    suspend fun take(value: $type): Int = 0
    suspend fun takeList(values: List<$type>): Int = 0
    fun flowOf(): Flow<$type> = error("")
    fun mutableOf(): MutableStateFlow<$type> = error("")
    fun sharedOf(): SharedFlow<$type> = error("")
    fun watch(value: $type): Flow<Int> = error("")
    fun watchAll(values: List<$type>): Flow<Int> = error("")
    val flow: Flow<$type> get() = error("")
    val mutable: MutableStateFlow<$type> get() = error("")
    val mutableList: MutableStateFlow<List<$type>> get() = error("")
    val nullable: MutableStateFlow<$type?> get() = error("")
  """

  private fun skips(type: String): Map<String, List<String>> {
    val extensions: String = members(type).lines()
      .filter { line -> "fun " in line }
      .joinToString("\n") { line ->
        line.replace(Regex("fun (\\w+)")) { match -> "fun Booth.${match.groupValues[1]}Ext" }
      }
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          @file:OptIn(tier1.booth.Marker::class)
          package tier1.booth
          import kotlinx.coroutines.flow.*

          @RequiresOptIn annotation class Marker
          @Marker class Hidden

          class Booth {
            ${members(type)}
          }
          object Kiosk {
            ${members(type)}
          }
          sealed class Shop {
            class Corner : Shop() {
              ${members(type)}
            }
          }
          $extensions
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to Tier1WinRTRuntimeClassTest.nameTable(emptyList()),
      ),
      libraries =
        listOf(Tier1WinRTRuntimeClassTest.winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertEquals(emptyList(), result.kspErrors + result.compileErrors)
    return result.kspWarnings
      .filter { warning -> "[nuget:" in warning }
      .groupBy { warning ->
        warning.substringAfter("Skipping ").substringBefore(':').removePrefix("tier1.booth.")
      }
      .filterKeys { member -> member != "Hidden" && member != "Marker" }
  }

  private fun assertNamedFor(type: String, code: String, propertyCode: String, name: String) {
    val skips: Map<String, List<String>> = skips(type)
    val names: List<String> = Regex("(?:fun|val) (\\w+)").findAll(members(type))
      .map { match -> match.groupValues[1] }
      .toList()
    val expected: Set<String> = buildSet {
      names.forEach { member ->
        add("Booth.$member")
        add("Shop.Corner.$member")
      }
    }
    assertEquals(emptySet(), expected - skips.keys)
    // The object's members and the extensions too, some of them under a bare name.
    skips.forEach { (member, warnings) ->
      assertEquals(1, warnings.size, "$member is named once: $warnings")
      val warning: String = warnings.single()
      assertContains(Regex("\\[nuget:($code|$propertyCode)]"), warning, "$member's own code")
      assertContains(warning, "`$name`", message = "$member names the type")
    }
  }

  private fun assertContains(pattern: Regex, warning: String, message: String) =
    assertEquals(true, pattern in warning, "$message: $warning")

  @Test
  fun `a refused WinRT struct is the reason on every async route`() = assertNamedFor(
    type = "windows.storage.search.SortEntry",
    code = "SKIPPED_WINRT_NON_BLITTABLE_STRUCT",
    propertyCode = "SKIPPED_WINRT_NON_BLITTABLE_STRUCT",
    name = "windows.storage.search.SortEntry",
  )

  @Test
  fun `an opt-in type is the reason on every async route`() = assertNamedFor(
    type = "Hidden",
    code = "SKIPPED_OPT_IN_MARKER",
    // The property channel's own code for a marked type, with the marker's sentence.
    propertyCode = "SKIPPED_UNSUPPORTED_PROPERTY",
    name = "tier1.booth.Hidden",
  )
}
