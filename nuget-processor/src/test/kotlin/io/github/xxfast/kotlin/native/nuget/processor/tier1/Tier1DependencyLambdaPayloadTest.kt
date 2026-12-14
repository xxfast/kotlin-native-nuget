package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticKind
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A lambda whose payload is a dependency-module type. The per-call lambda route spelled the payload
 * by its simple name (`Action<Pet>`), which only resolves for a type declared in the module's own
 * file: a dependency type lives under its own C# namespace, so the consumer saw CS0246. The route
 * now spells it the way every other position does (`Action<global::Interop.Pet>`), and a payload
 * that has no C# declaration at all (a dependency nothing admits) skips with the export-scope
 * diagnostic instead of naming a type nothing emits.
 */
class Tier1DependencyLambdaPayloadTest {

  private val dependencyJar: File = Tier1DependencyLibrary.compile(
    "package dep.pets\n\nclass Pet(val name: String)\n",
    fileName = "Pet.kt",
  )

  @Test
  fun `an admitted dependency payload is spelled qualified at every lambda position`() {
    val result = Tier1Harness.run(
      """
      package tier1.lambdadep

      import dep.pets.Pet

      class Kennel {
        fun adopt(): Pet = Pet("Oreo")
        fun inspect(look: (Pet) -> Unit) {}
        fun nullable(look: (Pet?) -> Unit) {}
        fun listen(look: (Pet) -> Unit, other: Int) {}
      }

      object Vet {
        fun inspect(look: (Pet) -> Unit) {}
      }

      interface Groomer {
        fun groom(look: (Pet) -> Unit)
      }

      fun walk(look: (Pet) -> Unit) {}
      """.trimIndent(),
      processorOptions = mapOf("nuget.admit" to "dep.pets"),
      libraries = listOf(dependencyJar),
    )

    assertTrue(result.compiledClean, "expected no broken source; got: ${result.compileErrors}")
    listOf(
      "public void Inspect(Action<global::Interop.Pet> look)",
      "public void Nullable(Action<global::Interop.Pet?> look)",
      "public void Listen(Action<global::Interop.Pet> look, int other)",
      "public static void Inspect(Action<global::Interop.Pet> look)",
      "void Groom(Action<global::Interop.Pet> look);",
      "public static void Walk(Action<global::Interop.Pet> look)",
    ).forEach { spelling -> assertContains(result.generatedCSharp, spelling) }
    assertFalse(
      result.generatedCSharp.contains("Action<Pet>"),
      "expected no unqualified payload; generatedCSharp=" +
          "${result.generatedCSharp.lines().filter { it.contains("Action<") }}",
    )
    Tier1CSharpCompile.assertCompiles(result, "")
  }

  @Test
  fun `an undeclared dependency payload skips with the export-scope hint`() {
    val result = Tier1Harness.run(
      """
      package tier1.lambdabare

      import dep.pets.Pet

      class Crate {
        fun inspect(look: (Pet) -> Unit) {}
        fun title(): String = ""
      }
      """.trimIndent(),
      libraries = listOf(dependencyJar),
    )

    assertTrue(result.compiledClean, "expected no broken source; got: ${result.compileErrors}")
    val diagnostic: String = requireNotNull(
      result.kspWarnings.firstOrNull {
        it.contains(ForwardDiagnosticKind.SKIPPED_UNEXPORTED_DEPENDENCY_TYPE.name) &&
            it.contains("Crate.inspect")
      },
    ) { "expected Crate.inspect to skip naming the dependency; kspWarnings=${result.kspWarnings}" }
    assertContains(diagnostic, "dep.pets.Pet")
    assertFalse(
      result.generatedCSharp.withoutDocComments().contains("Pet"),
      "expected no reference to the undeclared payload; generatedCSharp=" +
          "${result.generatedCSharp.lines().filter { it.contains("Pet") }}",
    )
    assertContains(result.generatedCSharp, "public string Title()")
    Tier1CSharpCompile.assertCompiles(result, "")
  }
}
