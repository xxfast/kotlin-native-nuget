package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticKind
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-247: `admitCallable(...)` names a top-level extension function in a dependency module by
 * `package.simpleName`, and the function then takes the module-local extension route. The jar is
 * a separate compilation unit ([Tier1DependencyLibrary]), so the function reports
 * `containingFile == null` exactly as a klib one does.
 */
class Tier1DependencyCallableAdmissionTest {

  private val dependencyJar: File = Tier1DependencyLibrary.compile(
    mapOf(
      "Gadget.kt" to """
        package dep.callable

        abstract class Gadget(val label: String)

        fun Gadget.stateCount(): Int = label.length

        fun looseCount(): Int = 2
      """.trimIndent(),
    ),
  )

  private val fixture: String = """
    package tier1.callable

    import dep.callable.Gadget

    class Bench {
      fun gadget(): Gadget = object : Gadget("bench") {}
    }
  """.trimIndent()

  private fun run(admitCallable: String): Tier1Result = Tier1Harness.run(
    fixture,
    processorOptions = mapOf(
      "nuget.namespace" to "Lib",
      "nuget.includePackages" to "tier1.callable",
      "nuget.admit" to "dep.callable",
      "nuget.admitCallable" to admitCallable,
    ),
    libraries = listOf(dependencyJar),
  )

  @Test
  fun `an admitted dependency extension is exported on the extension route`() {
    val result = run("dep.callable.stateCount")

    assertTrue(result.compiledClean, "expected no broken source; got: ${result.compileErrors}")
    assertTrue(
      "import dep.callable.`stateCount`" in result.generated,
      "expected the dependency extension imported; generated=${result.generated}",
    )
    assertTrue(
      "nuget_ext_dep__callable__stateCount(" in result.generated,
      "expected the extension invoked from its export; generated=${result.generated}",
    )
  }

  @Test
  fun `an admitCallable entry that resolves to nothing is an error`() {
    val result = run("dep.callable.Gadget.stateCount")

    assertTrue(
      result.kspErrors.any {
        it.contains(ForwardDiagnosticKind.ERROR_UNRESOLVED_ADMITTED_CALLABLE.name) &&
            it.contains("dep.callable.Gadget.stateCount")
      },
      "expected an unresolved-callable error; got: ${result.kspErrors}",
    )
  }

  @Test
  fun `an admitCallable entry naming a non-extension function skips named`() {
    val result = run("dep.callable.looseCount")

    assertTrue(
      result.kspWarnings.any {
        it.contains(ForwardDiagnosticKind.SKIPPED_ADMITTED_CALLABLE_UNSUPPORTED.name) &&
            it.contains("dep.callable.looseCount")
      },
      "expected a named unsupported-callable skip; got: ${result.kspWarnings}",
    )
    assertTrue(
      "looseCount" !in result.generated,
      "a non-extension dependency function must not be exported; generated=${result.generated}",
    )
  }
}
