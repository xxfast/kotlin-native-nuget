package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-202: the runtime-owned routes (a suspend lambda invoked from C#, `nuget_stateflow_collect`,
 * a collection read, a returned lambda) classify with the module's `nugetMappedType` once the
 * generated code installed it. One file initializer installs it, so no export has to remember to:
 * Kotlin/Native runs it before the first call into the file, and every handle those routes read
 * comes out of that file.
 */
class Tier1RuntimeRouteMappedTypeTest {

  private val fixture: String = """
    package tier1.runtimeroutemapping

    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.MutableStateFlow
    import kotlinx.coroutines.flow.StateFlow
    import kotlinx.coroutines.flow.flowOf

    class LitterTruck(val catName: String) {
      val onDeliver: suspend () -> String = { "litter for ${'$'}catName" }
      val onHonk: () -> String = { "honk for ${'$'}catName" }

      suspend fun awaitRoute(): StateFlow<String> = MutableStateFlow("route for ${'$'}catName")
      suspend fun awaitDriver(): String = "driver for ${'$'}catName"
      suspend fun awaitStops(): Flow<String> = flowOf("stop for ${'$'}catName")

      fun gauge(): MutableStateFlow<Int> = MutableStateFlow(3)
      fun manifest(): List<String> = listOf("litter")
    }

    suspend fun watchDepot(): StateFlow<Int> = MutableStateFlow(7)

    suspend fun countDepot(): Int = 7
  """.trimIndent()

  private val result: Tier1Result by lazy {
    Tier1Harness.run(fixture, libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore))
  }

  @Test
  fun `the fixture compiles against the runtime surface`() {
    assertTrue(
      result.compiledClean,
      "expected the install calls to compile; got: ${result.compileErrors} ${result.kspErrors}",
    )
  }

  @Test
  fun `the file every export lives in installs the module classifier once`() {
    val installs: List<String> = result.generated.lines()
      .filter { line -> "nugetInstallMappedType(" in line }
    assertEquals(
      listOf("private val nugetMappedTypeInstall: Unit = nugetInstallMappedType(::nugetMappedType)"),
      installs,
      result.generated,
    )
  }

  @Test
  fun `every handle a runtime-owned route reads comes out of that file`() {
    listOf(
      "_get_onDeliver", "_get_onHonk", "_awaitRoute_async", "_watchDepot_async", "_gauge", "_manifest",
    ).forEach { suffix ->
      assertTrue(Regex("""fun export_\w*$suffix\(""") in result.generated, "$suffix: ${result.generated}")
    }
  }
}
