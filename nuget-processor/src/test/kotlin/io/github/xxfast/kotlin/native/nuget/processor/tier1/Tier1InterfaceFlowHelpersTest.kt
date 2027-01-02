package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-232 amendment (2026-12-23): a module whose only `Flow` is a member of an interface declares
 * every helper that interface's bridge calls. Each fixture is that one interface: with a second
 * flow anywhere else in the module, the helper was already there.
 */
class Tier1InterfaceFlowHelpersTest {
  private fun assertBuilds(source: String) {
    val result: Tier1Result = Tier1Harness.run(
      source.trimIndent(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), result.kspErrors.joinToString("\n"))
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, "")
    assertTrue(build.succeeded, build.log)
  }

  @Test
  fun `a StateFlow on an interface is the module's only flow`() = assertBuilds(
    """
    package tier1.flowhelpers

    import kotlinx.coroutines.flow.StateFlow

    interface Gauge {
      val level: StateFlow<String?>
    }

    class Rack {
      fun read(gauge: Gauge): Int = gauge.level.value?.length ?: 0
    }
    """,
  )

  @Test
  fun `a SharedFlow on an interface is the module's only flow`() = assertBuilds(
    """
    package tier1.flowhelpers

    import kotlinx.coroutines.flow.SharedFlow

    interface Bell {
      val rings: SharedFlow<Int>
    }

    class Porch {
      fun hang(bell: Bell): Int = bell.rings.replayCache.size
    }
    """,
  )

  @Test
  fun `mutable hot flows on an interface are the module's only flows`() = assertBuilds(
    """
    package tier1.flowhelpers

    import kotlinx.coroutines.flow.MutableSharedFlow
    import kotlinx.coroutines.flow.MutableStateFlow

    class Pet(val name: String)

    interface Dial {
      val level: MutableStateFlow<Int>
      val guest: MutableSharedFlow<Pet>
      suspend fun later(): MutableStateFlow<Pet?>
    }

    class Rack {
      fun turn(dial: Dial): Int = dial.level.value
    }
    """,
  )

  @Test
  fun `a Flow of a class on an interface is the module's only box`() = assertBuilds(
    """
    package tier1.flowhelpers

    import kotlinx.coroutines.flow.Flow

    class Pet(val name: String)

    interface Kennel {
      val pets: Flow<Pet>
      val count: Int
    }

    class Vet {
      fun visit(kennel: Kennel): Int = kennel.count
    }
    """,
  )

  @Test
  fun `a suspend member that returns a Flow of a class is the module's only box`() = assertBuilds(
    """
    package tier1.flowhelpers

    import kotlinx.coroutines.flow.Flow

    class Pet(val name: String)

    interface Kennel {
      suspend fun pets(): Flow<Pet>
    }

    class Vet {
      fun visit(kennel: Kennel): Int = 1
    }
    """,
  )
}
