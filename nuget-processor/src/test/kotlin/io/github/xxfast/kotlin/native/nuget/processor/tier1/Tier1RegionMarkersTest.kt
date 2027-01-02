package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.cir.withoutRegionMarkers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ADR-246 decision 3: under `nuget.winrtSuperset=true` every producer marks each namespace-level
 * declaration, each namespace and each conditionally emitted shared helper with
 * `#region knnuget <key>` / `#endregion knnuget`, so the plugin can compare keys across producers.
 * Without the option the output is byte-identical to today, and with it only marker lines and
 * fallback arms (`#region knnuget else`) differ. An interface wrapper is the one exception, and
 * `refill` keeps it out of this fixture: without an async member the option moves its imports to a
 * carrier class, where a Windows-only async member would put them.
 */
class Tier1RegionMarkersTest {
  private val fixture: String = """
    package tier1.regions

    enum class Mood { CALM, ZOOMY }

    interface Feeder {
      fun feed(): Int
      suspend fun refill(): Int
    }

    class Bag {
      fun names(): List<String> = listOf("a")
      fun tags(): Set<String> = setOf("a")
      fun ages(): Map<String, Int> = mapOf("a" to 1)
      fun bytes(): ByteArray = byteArrayOf(1)
      fun anything(): Any = "x"
      fun mood(): Mood = Mood.CALM
      fun moods(): List<Mood> = listOf(Mood.CALM)
      fun fed(feeder: Feeder): Int = feeder.feed()
    }
  """.trimIndent()

  private fun generate(options: Map<String, String> = emptyMap()): Tier1Result = Tier1Harness.run(
    fixture,
    processorOptions = mapOf("nuget.rootPackage" to "tier1.regions") + options,
    libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
  )

  @Test
  fun `without the option the output carries no marker and matches an explicit false`() {
    val absent: Tier1Result = generate()
    val off: Tier1Result = generate(mapOf("nuget.winrtSuperset" to "false"))
    assertFalse("knnuget" in absent.generatedCSharp, absent.generatedCSharp)
    assertEquals(absent.generatedCSharp, off.generatedCSharp)
    assertEquals(absent.generated, off.generated)
  }

  /** The `HRESULT` table comes with WinRT itself, so a module that sees it is the one to compare. */
  @Test
  fun `with the option only marker lines and fallback arms differ`() {
    val off: Tier1Result = generate()
    val seesWinRT: Tier1Result =
      generate(mapOf("nuget.winrtNames" to Tier1WinRTRuntimeClassTest.nameTable(emptyList())))
    val on: Tier1Result = generate(mapOf("nuget.winrtSuperset" to "true"))
    assertEquals(seesWinRT.generatedCSharp, on.generatedCSharp.withoutRegionMarkers())
    assertEquals(off.generated, on.generated, "the Kotlin half never carries markers")
    val opens: Int = on.generatedCSharp.lines().count { it.trim().startsWith("#region knnuget ") }
    val closes: Int = on.generatedCSharp.lines().count { it.trim() == "#endregion knnuget" }
    assertEquals(opens, closes)
  }

  @Test
  fun `declarations namespaces and conditional helpers each carry a key`() {
    val marked: String = generate(mapOf("nuget.winrtSuperset" to "true")).generatedCSharp
    listOf(
      "#region knnuget helper:usings",
      "#region knnuget namespace:",
      "#region knnuget decl:",
      "#region knnuget helper:NugetMarshal.ReadAny.list",
      "#region knnuget helper:NugetMarshal.ReadAny.bytes",
      "#region knnuget helper:NugetMarshal.ReadBytes",
      "#region knnuget helper:NugetMarshal.CreateList",
      "#region knnuget helper:NugetMarshal.ReadSet",
      "#region knnuget helper:NugetMarshal.ReadMap",
    ).forEach { marker -> assertTrue(marker in marked, "missing `$marker` in:\n$marked") }
    assertTrue(Regex("#region knnuget decl:\\S+\\.Mood\\b").containsMatchIn(marked), marked)
  }
}
