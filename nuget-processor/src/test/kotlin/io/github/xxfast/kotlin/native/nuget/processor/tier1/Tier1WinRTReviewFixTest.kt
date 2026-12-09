package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.CONSUMER_FEEDABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.GATE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.boundRun
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTAsyncCollectionTest.Companion.staged
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.winrtStubs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 slice 5, the PR #631 review: generated-code findings, each on a module that holds only
 * the shape the finding names, so no other member can mask it.
 */
class Tier1WinRTReviewFixTest {

  /**
   * Review item 4: a bound `Flow` input is the module's only boxed async route. Its `Current` thunk
   * reads `NugetAsyncEnumeration.CurrentBoxed`, so the helper must declare it on both wires, for a
   * nullable element too.
   */
  @Test
  fun `a WinRT Flow input alone still declares CurrentBoxed`() {
    val com: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to flowInputOnly(
          "MediaSource", "import windows.media.core.MediaSource", "tier1.flowincom",
        ),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(TABLE),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(winrtStubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(com.kspErrors.isEmpty(), "expected no error; kspErrors=${com.kspErrors}")
    val windows: Tier1CSharpBuild = Tier1CSharpCompile.compile(staged(com), CSWINRT_STUBS, GATE)
    assertTrue(windows.succeeded, "expected the COM wire to compile under the gate: ${windows.log}")
  }

  /** Review item 4 on the GCHandle wire: a bound C# interface `Flow` input alone. */
  @Test
  fun `a bound interface Flow input alone still declares CurrentBoxed`() {
    val bound: Tier1Result = boundRun(
      flowInputOnly("IFeedable", "import bound.menagerie.IFeedable", "tier1.flowinbound"),
      implementable = true,
    )
    assertTrue(bound.kspErrors.isEmpty(), "expected no error; kspErrors=${bound.kspErrors}")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(bound, CONSUMER_FEEDABLE)
    assertTrue(build.succeeded, "expected the GCHandle wire to compile: ${build.log}")
  }

  private companion object {
    /** A module whose only async route is a `Flow` of [type] passed in, plain and nullable. */
    fun flowInputOnly(type: String, imports: String, pkg: String): String = """
      package $pkg

      $imports
      import kotlinx.coroutines.flow.Flow

      class Counter {
        suspend fun count(input: Flow<$type>): Int = 0
        suspend fun countMaybe(input: Flow<$type?>): Int = 0
      }
    """.trimIndent()
  }
}
