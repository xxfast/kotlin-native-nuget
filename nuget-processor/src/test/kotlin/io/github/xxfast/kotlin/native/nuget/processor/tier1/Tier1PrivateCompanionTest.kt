package io.github.xxfast.kotlin.native.nuget.processor.tier1

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The members of a `private` or `internal companion object` are
 * public in name only, and the generated file is another file. A `const val` was folded into the C#
 * class anyway, where `private const val TAG` beside `val tag` failed the build as a name collision,
 * and anything else got an export that doesn't compile.
 */
class Tier1PrivateCompanionTest {
  private val result: Tier1Result by lazy {
    Tier1Harness.run(
      """
      package tier1.companions

      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.flowOf

      class Cat(val name: String) {
        private companion object {
          const val TAG: String = "Cat"
          val lives: Int = 9
          var naps: Int = 0
          val purrs: Flow<Int> = flowOf(1)
          fun adopt(name: String): Cat = Cat(name)
          suspend fun fetch(name: String): Cat = Cat(name)
        }

        val tag: String get() = TAG
      }

      class Dog(val name: String) {
        internal companion object {
          const val TAG: String = "Dog"
          fun adopt(name: String): Dog = Dog(name)
        }
      }

      sealed class Mood {
        class Calm(val since: Int) : Mood()

        private companion object {
          const val TAG: String = "Mood"
          fun calm(): Mood = Calm(1)
        }
      }

      class Yard {
        // Public in every part, so this one is folded.
        companion object {
          const val SIZE: Int = 3
          fun open(): Yard = Yard()
        }
      }
      """.trimIndent(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
  }

  @Test
  fun `a companion no other file can reach is not folded into its owner`() {
    assertTrue(result.kspErrors.isEmpty(), result.kspErrors.joinToString("\n"))
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val code: String = result.generatedCSharp.lines()
      .filterNot { line -> line.trimStart().startsWith("///") }
      .joinToString("\n")
    listOf("Tag", "Lives", "Naps", "Purrs", "Adopt", "FetchAsync", "Calm()").forEach { member ->
      assertFalse(Regex("public (static|const) .*\\b${Regex.escape(member)}").containsMatchIn(code), member)
    }
    assertTrue("public const int Size = 3;" in code, code)
    assertTrue("public static global::Interop.Yard Open()" in code, code)
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, "")
    assertTrue(build.succeeded, build.log)
  }

  @Test
  fun `nothing is reported for it`() {
    val named: List<String> = result.kspWarnings.filter { "Companion" in it || "Tag" in it }
    assertTrue(named.isEmpty(), named.joinToString("\n"))
  }
}
