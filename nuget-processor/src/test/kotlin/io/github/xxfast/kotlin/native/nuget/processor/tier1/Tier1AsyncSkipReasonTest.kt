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
    return named(
      """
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
      """,
    )
  }

  /** Every message about a member of [declarations], by the member it names. */
  private fun named(declarations: String): Map<String, List<String>> {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          @file:OptIn(tier1.booth.Marker::class)
          package tier1.booth
          import kotlinx.coroutines.flow.*

          @RequiresOptIn annotation class Marker
          @Marker class Hidden
          $declarations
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

  /** A member with a refused parameter or element, the one code it skips with, and why. */
  private data class Refused(val member: String, val code: String, val reason: String)

  /**
   * The plan refuses the parameters of a `Flow` member too. Its message is the one with the reason
   * for most of them, and the async route's list of shapes stands in only where it has none.
   */
  @Test
  fun `a Flow member refused by the plan too is named once, with the reason`() {
    val refused: List<Refused> = listOf(
      Refused(
        "fun nullKey(all: Map<String?, Int>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_INPUT", "a .NET dictionary cannot hold a null key",
      ),
      Refused(
        "fun byteSet(all: Set<ByteArray>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_TYPE", "a `ByteArray` cannot be a `Set` element or a `Map` key",
      ),
      Refused(
        "fun pair(all: Pair<Int, Int>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_TYPE", "its type `kotlin.Pair` is not supported",
      ),
      Refused(
        "fun array(all: Array<Int>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_TYPE", "its type `kotlin.Array` is not supported",
      ),
      Refused(
        "fun sequence(all: Sequence<Int>): StateFlow<Int>",
        "SKIPPED_UNSUPPORTED_TYPE", "its type `kotlin.sequences.Sequence` is not supported",
      ),
      Refused(
        "@Marker fun marked(): Flow<Pair<Int, Int>>",
        "SKIPPED_OPT_IN_MARKER", "it is marked with the opt-in marker `tier1.booth.Marker`",
      ),
      // Whatever the route refuses about it too: admitting or changing the type keeps it skipped.
      Refused(
        "@Marker fun markedHot(all: StateFlow<Int>): Flow<Int>",
        "SKIPPED_OPT_IN_MARKER", "it is marked with the opt-in marker `tier1.booth.Marker`",
      ),
      Refused(
        "@Marker fun markedLambda(act: (Pair<Int, Int>) -> Unit): Unit",
        "SKIPPED_OPT_IN_MARKER", "it is marked with the opt-in marker `tier1.booth.Marker`",
      ),
      // The plan has nothing of its own to say about these, so the parameter is named.
      Refused(
        "fun result(all: Result<Int>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_INPUT", "but not all: Result<Int>",
      ),
      Refused(
        "fun pairs(all: List<Pair<Int, Int>>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_INPUT", "but not all: List<Pair<Int, Int>>",
      ),
      Refused(
        "fun compared(all: Comparable<Int>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_INPUT", "but not all: Comparable<Int>",
      ),
      // The plan blames the `?` here, and a non-null `Pair` is refused as well.
      Refused(
        "fun nullPair(all: Pair<Int, Int>?): Flow<Int>",
        "SKIPPED_UNSUPPORTED_INPUT", "but not all: Pair<Int, Int>?",
      ),
      Refused(
        "fun stars(all: List<*>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_INPUT", "but not all: List<*>",
      ),
      // And these the plan leaves to the async route.
      Refused(
        "fun hot(all: StateFlow<Int>): Flow<Int>",
        "SKIPPED_UNSUPPORTED_INPUT", "a StateFlow, SharedFlow or MutableStateFlow cannot be passed",
      ),
      Refused(
        "fun element(): Flow<Pair<Int, Int>>",
        "SKIPPED_UNSUPPORTED_RETURN", "but not the generic type Pair<Int, Int>",
      ),
      Refused(
        "suspend fun later(all: Pair<Int, Int>): Int",
        "SKIPPED_UNSUPPORTED_INPUT", "but not all: Pair<Int, Int>",
      ),
    )
    val members: String =
      refused.joinToString("\n") { (member, _, _) -> "$member = error(\"\")" }
    // On the base only: an ordinary class and an arm have a second message, for the lambda.
    val asked = Refused(
      "fun asked(ask: () -> Pair<Int, Int>): Flow<Int>",
      "SKIPPED_UNSUPPORTED_INPUT", "but not ask: () -> Pair<Int, Int>",
    )

    val skips: Map<String, List<String>> = named(
      """
      class Booth {
        fun bound(all: List<Int>): Flow<Int> = error("")
        $members
      }
      class Crate<T : Any>(val item: T) {
        $members
      }
      sealed class Shop {
        $members
        ${asked.member} = error("")
        class Corner : Shop()
      }
      sealed class Stall {
        class Corner : Stall() {
          $members
        }
      }
      """,
    )

    val expected: Map<String, Refused> = buildMap {
      listOf("Booth", "Crate", "Shop", "Stall.Corner").forEach { owner ->
        refused.forEach { refusal ->
          val name: String = refusal.member.substringAfter("fun ").substringBefore('(')
          put("$owner.$name", refusal)
        }
      }
      put("Shop.asked", asked)
    }
    assertEquals(
      expected.mapValues { (_, refusal) -> listOf(refusal.code) }.toSortedMap(),
      skips.mapValues { (_, warnings) -> warnings.map(::code) }.toSortedMap(),
    )
    expected.forEach { (member, refusal) ->
      assertContains(skips.getValue(member).single(), refusal.reason, message = member)
    }
  }

  private fun code(message: String): String =
    message.substringAfter("[nuget:").substringBefore(']')
}
