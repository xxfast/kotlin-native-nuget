package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Backlog `suspend-and-flow-routes-read-arguments-outside-the-try`: the legacy `suspend` and Flow
 * routes lower their arguments on the caller's thread, before the launch (ADR-114), and that
 * lowering used to sit outside any `try`, so a Kotlin throw from it escaped the `@CName` export and
 * aborted the process. It now runs inside a `try` whose `catch` launches the same helper over a
 * body that rethrows, so the throw reaches C# on the call's own error arm. A member with no
 * prelude keeps its shipped text.
 *
 * Oreo tallies the toys before the launch; Mylo's nap takes no arguments at all.
 */
class Tier1LegacyPreludeGuardTest {

  private val fixture: String = """
    package tier1.guard

    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.MutableSharedFlow
    import kotlinx.coroutines.flow.SharedFlow
    import kotlinx.coroutines.flow.flowOf

    suspend fun total(portions: List<Int>): Int = portions.sum()

    class Board {
      suspend fun tally(toys: List<String>): Int = toys.size

      suspend fun nap(): Int = 1

      fun feeding(toys: List<String>): Flow<String> = flowOf(*toys.toTypedArray())

      fun news(topics: List<String>): SharedFlow<String> = MutableSharedFlow(replay = topics.size)
    }
  """.trimIndent()

  private fun run(): Tier1Result = Tier1Harness.run(
    fixture,
    fileName = "Guard.kt",
    processorOptions = mapOf("nuget.rootPackage" to "tier1"),
    libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
  )

  @Test
  fun `a legacy prelude runs inside a try that reports its throw on the error arm`() {
    val result: Tier1Result = run()
    val guarded: List<String> = listOf(
      "library_guard__total_async",
      "library_guard__board_tally_async",
      "library_guard__board_feeding_collect",
      "library_guard__board_news_collect",
    )
    guarded.forEach { export ->
      val body: String = exportFrom(result, export)
      // `return try {`, or `= try {` once a top-level body is folded into an expression body.
      val opened: Int = body.indexOf("try {")
      val lowered: Int = body.indexOf("Arg = ")
      val caught: Int = body.indexOf("} catch (preludeFailure: Throwable) {")
      assertTrue(
        opened in 0 until lowered && lowered < caught,
        "expected the prelude inside the `try`, before its catch; got: $body",
      )
      // The catch launches again, with the `try`'s own launch head, and rethrows inside it: a bare
      // `throw` there would escape the `@CName` export as the prelude's throw used to.
      val catchBody: String = body.substring(caught)
      val relaunch: String = catchBody.lines()[1].trim()
      val rethrow: Int = catchBody.indexOf("throw preludeFailure")
      assertTrue(
        relaunch.isNotEmpty() && relaunch in body.substring(opened, caught) &&
          catchBody.indexOf(relaunch) < rethrow,
        "expected the catch to rethrow inside a launch; got: $body",
      )
    }
    // The SharedFlow mint and replay exports report through their error slot instead.
    val slotted: List<String> =
      listOf("library_guard__board_news_flow", "library_guard__board_news_replay_cache")
    slotted.forEach { export ->
      val body: String = exportFrom(result, export)
      assertTrue(
        body.indexOf("try {") in 0 until body.indexOf("Arg = "),
        "expected the prelude inside the guarded return; got: $body",
      )
    }
    assertTrue(result.compileErrors.isEmpty(), "got: ${result.compileErrors}")
  }

  @Test
  fun `a member with no prelude keeps its shipped launch`() {
    val body: String = exportFrom(run(), "library_guard__board_nap_async")
    assertTrue("return launchForCSharp(" in body, "got: $body")
    assertFalse("preludeFailure" in body, "got: $body")
  }

  private fun exportFrom(result: Tier1Result, export: String): String {
    val generated: String = result.generated
    val start: Int = generated.indexOf("@CName(\"$export\")")
    require(start >= 0) {
      "no @CName(\"$export\") in the generated Kotlin; exports present: " +
        generated.lines().filter { it.contains("@CName(") }.map(String::trim)
    }
    val rest: String = generated.substring(start + 1)
    val next: Int = rest.indexOf("@CName(\"")
    return if (next >= 0) rest.substring(0, next) else rest
  }
}
