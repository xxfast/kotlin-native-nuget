package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A parameter named like a root package (`windows` beside `windows.foundation.Uri`). The export's
 * body spells its types fully qualified, and a slot of that name takes the package's place, so the
 * generated Kotlin stopped resolving `tabby.den.Mood`. Kotlin has no `global::`, so the slot moves.
 *
 * One member per route, because each route declares and reads its slots from its own code.
 */
class Tier1PackageNamedParameterTest {
  private fun run(name: String): Tier1Result = Tier1Harness.run(
    sources = mapOf("Den.kt" to fixture.replace("NAME", name), "Coat.kt" to coat),
    libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
  )

  // A package only a value class's underlying reaches.
  private val coat: String = """
    package manx.coat

    enum class Coat { SHORT, LONG }
  """.trimIndent()

  private val fixture: String = """
    package tabby.den

    import manx.coat.Coat
    import kotlin.uuid.ExperimentalUuidApi
    import kotlin.uuid.Uuid
    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.MutableStateFlow
    import kotlinx.coroutines.flow.StateFlow
    import kotlinx.coroutines.flow.flowOf

    enum class Mood { CALM, GRUMPY }

    enum class Size(val kilos: Int) {
      SMALL(3);

      fun grow(NAME: Int, mood: Mood): Size = SMALL
    }

    @kotlin.jvm.JvmInline
    value class Tag(val text: String) {
      fun stamp(NAME: Int, mood: Mood): Mood = mood
    }

    @kotlin.jvm.JvmInline
    value class Fur(val coat: Coat)

    @kotlin.jvm.JvmInline
    value class Label(val NAME: String)

    class Cat(val NAME: List<Mood>, val mood: Mood) {
      fun nap(NAME: Int = 1, mood: Mood = Mood.CALM): Mood = mood
      fun swat(NAME: Mood, make: (Mood) -> Mood): Mood = make(NAME)
      fun chip(NAME: Int?, mood: Mood?): Mood? = mood
      suspend fun fetch(NAME: Mood, mood: Mood): Mood = NAME
      suspend fun groom(NAME: Int, fur: Fur): Fur = fur
      fun brush(NAME: Int, fur: Fur): Fur = fur
      suspend fun wait(NAME: Int = 1, mood: Mood = Mood.CALM): List<Mood> = listOf(mood)
      fun watch(NAME: Int, moods: List<Mood>): Flow<Mood> = flowOf(moods.first())

      companion object {
        fun adopt(NAME: Int, mood: Mood): Mood = mood
      }
    }

    class Box<T : Any>(val it: T) {
      fun swap(NAME: T, mood: Mood): Mood = mood
    }

    interface Sitter {
      fun feed(NAME: Int, mood: Mood): Mood
      suspend fun walk(NAME: Mood, mood: Mood): Mood
    }

    class House {
      fun hire(sitter: Sitter): Mood = sitter.feed(1, Mood.CALM)
    }

    object Den {
      fun open(NAME: Int, mood: Mood): Mood = mood
      suspend fun close(NAME: Int, mood: Mood): Mood = mood
      fun state(NAME: Int, mood: Mood): StateFlow<Mood> = MutableStateFlow(mood)
    }

    fun tile(NAME: Mood, mood: Mood): Mood = NAME
    fun <T : Any> keep(NAME: T, mood: Mood): T = NAME
    fun Mood.blend(NAME: Int, mood: Mood): Mood = mood
    suspend fun call(NAME: Mood, mood: Mood): Mood = NAME
    fun purrs(NAME: Int, mood: Mood): Flow<Mood> = flowOf(mood)

    @OptIn(ExperimentalUuidApi::class)
    fun chip(NAME: Uuid): Uuid = NAME
  """.trimIndent()

  private fun assertCompiles(name: String) {
    val result: Tier1Result = run(name)
    assertEquals(emptyList(), result.kspErrors, "`$name` must bind")
    assertEquals(emptyList(), result.compileErrors, "the export of `$name` must compile")
  }

  @Test
  fun `a parameter named like a root package of the library compiles`(): Unit =
    listOf("tabby", "manx").forEach { name -> assertCompiles(name) }

  @Test
  fun `a parameter named like a package the generator spells compiles`(): Unit =
    listOf("kotlin", "kotlinx", "io").forEach { name -> assertCompiles(name) }

  /** ADR-245: the name this was found under, beside the types the export wraps by full name. */
  @Test
  fun `a parameter named windows compiles beside a WinRT type`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Ledge.kt" to """
          package tabby.ledge

          import kotlinx.coroutines.flow.Flow
          import kotlinx.coroutines.flow.flowOf
          import windows.foundation.Uri

          class Ledge(val windows: Int, val home: Uri) {
            fun face(windows: Int, home: Uri): Uri = home
            suspend fun find(windows: Uri, home: Uri?): Uri = windows
            fun views(windows: Int, homes: List<Uri>): Flow<Uri> = flowOf(homes.first())
          }

          fun open(windows: Uri, home: Uri): Uri = windows
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(TABLE)),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )

    assertEquals(emptyList(), result.kspErrors)
    assertEquals(emptyList(), result.compileErrors)
    assertContains(result.generated, Regex("""\bwindows_\b"""))
  }

  @Test
  fun `only the private slot moves`() {
    val result: Tier1Result = run("tabby")

    val ordinary: String = run("paws").generatedCSharp
    assertEquals(
      ordinary.replace("paws", "tabby").replace("Paws", "Tabby"),
      result.generatedCSharp,
      "C# keeps the declared name",
    )
    // ADR-164's named call passes the moved slot under the declared label.
    assertContains(result.generated, "tabby = ")
  }

  @Test
  fun `a parameter that is no package keeps its slot`() {
    val generated: String = run("paws").generated

    assertContains(generated, Regex("""\bpaws: """))
    assertEquals(false, "paws_" in generated, "nothing to move off")
  }
}
