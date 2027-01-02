package io.github.xxfast.kotlin.native.nuget.processor

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val runtimeSources: File = File(
  "../nuget-runtime/src/nativeMain/kotlin/io/github/xxfast/kotlin/native/nuget/runtime",
)

// A comment inside a parameter list may hold brackets and commas.
private val comment = Regex("""//.*""")

private val cname = Regex(
  """@CName\("(nuget_\w+)"\)\s+(?:@\S+\s+)*public fun \w+\(([^)]*)\)(?:\s*:\s*([\w.]+\??))?""",
)

/**
 * ADR-127's skew guard only works if somebody renames the anchor when a `nuget_*` signature moves.
 * #631 added a trailing `errorOut` to seven exports and kept `NugetRuntimeAbi1`, so an Interop.cs
 * from 0.10.0 would have called them one argument short. This pins every signature to the anchor.
 */
class RuntimeAbiSignatureTest {
  private val signatures: List<String> = requireNotNull(runtimeSources.listFiles())
    .sortedBy { file -> file.name }
    .flatMap { file -> cname.findAll(file.readText().replace(comment, "")) }
    .map { match -> match.signature() }
    .sorted()

  private val anchor: String = assertNotNull(
    Regex("""public object (NugetRuntimeAbi\d+)""")
      .find(File(runtimeSources, "NugetRuntimeApi.kt").readText()),
  ).groupValues[1]

  @Test
  fun `every fixed export is read`() {
    val names: Set<String> = signatures.map { line -> line.substringBefore('(') }.toSet()
    assertEquals(NUGET_RUNTIME_EXPORTS, names)
  }

  @Test
  fun `the runtime signatures are the ones pinned for this anchor`() {
    val pin = File("src/test/resources/runtime-abi/$anchor.txt")
    assertTrue(pin.exists(), "no pinned signatures for $anchor; expected ${pin.path}")

    val pinned: List<String> = pin.readLines().filter { line -> line.isNotBlank() }
    val added: List<String> = signatures - pinned.toSet()
    val gone: List<String> = pinned - signatures.toSet()
    assertEquals(
      pinned, signatures,
      "a fixed export changed. A new export keeps $anchor: add its line. A changed or removed one " +
          "is an ABI break: rename the anchor (unless $anchor is still unreleased) and pin it " +
          "again.\nnew: $added\ngone: $gone",
    )
  }
}

/**
 * `nuget_list_get(COpaquePointer, Int, COpaquePointer): COpaquePointer`. No parameter names and no
 * nullability: neither is part of the C ABI.
 */
private fun MatchResult.signature(): String {
  val (name: String, parameters: String, result: String) = destructured
  val types: String = parameters.split(',')
    .map { parameter -> parameter.substringAfter(':', "").trim().removeSuffix("?") }
    .filter { type -> type.isNotEmpty() }
    .joinToString(", ")
  return "$name($types): ${result.removeSuffix("?").ifEmpty { "Unit" }}"
}
