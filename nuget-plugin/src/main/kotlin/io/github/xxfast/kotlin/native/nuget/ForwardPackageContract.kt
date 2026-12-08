package io.github.xxfast.kotlin.native.nuget

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File

// #618: the directory (a sibling of outputDir, build/nuget-runtimes) where packNuget writes every
// producer of the pack in the layout prebuiltRuntimes reads (<rid>/native/<lib>,
// <rid>/ForwardAbi.json, <rid>/Interop.cs). It is what one host uploads for the next; the
// package itself carries only <rid>/native/.
internal const val RUNTIMES_OUTPUT_DIR: String = "nuget-runtimes"

internal data class ForwardPackageProducer(val rid: String, val directory: File)

internal fun forwardPackageProducers(
  locals: Map<String, String>, contracts: Map<String, String>, prebuilt: File?,
): List<ForwardPackageProducer> {
  val producers = locals.keys.sorted().map { rid ->
    val path = contracts[rid]
    require(path != null) {
      "[nuget] RID '$rid' has no producer contract directory. " +
        "Rebuild with the updated plugin to produce ForwardAbi.json and Interop.cs."
    }
    ForwardPackageProducer(rid, File(path))
  }
  if (prebuilt == null) return producers
  val dirs = prebuilt.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
  require(dirs.isNotEmpty()) {
    "prebuiltRuntimes directory $prebuilt has no RID subdirectory. " +
      "Expected <rid>/native/<lib>, <rid>/ForwardAbi.json and <rid>/Interop.cs, as written to " +
      "build/$RUNTIMES_OUTPUT_DIR by another host's ${NugetTaskNames.PACK}."
  }
  dirs.forEach { dir ->
    require(dir.name !in locals) {
      "RID '${dir.name}' is both linked locally (from ${locals[dir.name]}) and supplied as a " +
        "prebuilt runtime (from $dir). Pick one producer per RID."
    }
  }
  return producers + dirs.map { ForwardPackageProducer(it.name, it) }
}

/** One producer's validated `ForwardAbi.json` list beside its raw `Interop.cs` text. */
internal class ForwardProducerContract(
  val producer: ForwardPackageProducer,
  val abi: List<String>,
  val source: String,
) {
  val context: String get() = "RID '${producer.rid}' ${File(producer.directory, "Interop.cs")}"
}

internal fun readForwardContracts(
  producers: List<ForwardPackageProducer>,
): List<ForwardProducerContract> =
  producers.map { producer ->
    val manifest = File(producer.directory, "ForwardAbi.json")
    val source = File(producer.directory, "Interop.cs")
    listOf(manifest, source).forEach { file ->
      require(file.isFile) {
        "[nuget] RID '${producer.rid}' is missing producer contract ${file.absolutePath}. " +
          "Rebuild the original producer with the updated plugin and transfer the complete " +
          "build/$RUNTIMES_OUTPUT_DIR tree written by the producing host's " +
          "${NugetTaskNames.PACK}, with ForwardAbi.json and Interop.cs beside each native/. " +
          "The staged package's runtimes/ folder no longer carries them."
      }
    }
    val json = try { Json.parseToJsonElement(manifest.readText()) } catch (error: SerializationException) {
      throw IllegalArgumentException("[nuget] RID '${producer.rid}' has malformed manifest $manifest: ${error.message}", error)
    }
    require(json is JsonObject && (json["schemaVersion"] as? JsonPrimitive)?.intOrNull == 1 && (json["schemaVersion"] as JsonPrimitive).isString.not()) {
      "[nuget] RID '${producer.rid}' has unsupported or malformed ForwardAbi.json schema at $manifest; expected schemaVersion 1. Rebuild its original producer."
    }
    val values = json["abi"]
    require(values is JsonArray) { "[nuget] RID '${producer.rid}' has malformed ABI array at $manifest" }
    val abi = values.map { value ->
      require(value is JsonPrimitive && value.isString && ABI_SIGNATURE.matches(value.content)) {
        "[nuget] RID '${producer.rid}' has malformed ABI signature $value at $manifest"
      }
      value.content
    }
    require(abi == abi.sorted() && abi.map { it.substringBefore('(') }.distinct().size == abi.size) {
      "[nuget] RID '${producer.rid}' has unsorted or duplicate ABI symbols at $manifest"
    }
    ForwardProducerContract(producer, abi, source.readText())
  }

/**
 * ADR-189: every producer's ABI list and managed tokens equal the first's. ADR-246 passes the
 * Windows producer's list and tokens with its gated regions already removed.
 */
internal fun compareForwardContracts(contracts: List<Pair<ForwardProducerContract, List<String>>>) {
  val baseline = contracts.firstOrNull() ?: return
  contracts.drop(1).forEach { other ->
    val context =
      "[nuget] Forward package contract differs between RID '${baseline.first.producer.rid}' " +
        "(${baseline.first.producer.directory}) and RID '${other.first.producer.rid}' " +
        "(${other.first.producer.directory}). " +
        "Align exported declarations or package incompatible targets separately."
    require(baseline.first.abi == other.first.abi) {
      val expected = baseline.first.abi.associateBy { it.substringBefore('(') }
      val actual = other.first.abi.associateBy { it.substringBefore('(') }
      context + "\nABI differences:\n" + (expected.keys + actual.keys).sorted().filter { expected[it] != actual[it] }
        .joinToString("\n") { "  $it: expected ${expected[it] ?: "<missing>"}; actual ${actual[it] ?: "<missing>"}" }
    }
    if (baseline.second != other.second) {
      val index = (0 until maxOf(baseline.second.size, other.second.size)).first {
        baseline.second.getOrNull(it) != other.second.getOrNull(it)
      }
      fun region(tokens: List<String>): String =
        tokens.subList(maxOf(0, index - 12), minOf(tokens.size, index + 12)).joinToString(" ")
      throw IllegalArgumentException(
        context + "\nManaged Interop.cs tokens differ at token $index:\n" +
          "  expected: ${region(baseline.second)}\n  actual: ${region(other.second)}"
      )
    }
  }
}

private val ABI_SIGNATURE = Regex("[^\\s()]+\\((?:(?:in|out) (?:bool|byte|short|int|long|float|double|pointer|string)(?:, (?:in|out) (?:bool|byte|short|int|long|float|double|pointer|string))*)?\\) -> (?:void|bool|byte|short|int|long|float|double|pointer|string)")

/**
 * ADR-246: one preprocessor directive, from its `#` (after any indentation the whitespace skip
 * consumed) to just before the next `\n`, so a CRLF line's `\r` is inside [end].
 */
internal data class CsharpDirective(val start: Int, val end: Int)

internal class CsharpLexed(val tokens: List<String>, val directives: List<CsharpDirective>)

/** Conservative generated-source lexer: literals are opaque tokens, never trivia-stripped. */
internal fun csharpContractTokens(source: String, context: String = "Interop.cs"): List<String> =
  lexCsharp(source, context).tokens

internal fun lexCsharp(source: String, context: String = "Interop.cs"): CsharpLexed {
  val tokens = mutableListOf<String>()
  val directives = mutableListOf<CsharpDirective>()
  var index = 0
  fun fail(): Nothing = throw IllegalArgumentException(
    "[nuget] Unsupported or unterminated C# syntax at offset $index in $context"
  )
  fun quoted(start: Int, quote: Char, verbatim: Boolean, interpolated: Boolean): Int {
    var cursor = start + 1
    var braces = 0
    while (cursor < source.length) {
      val char = source[cursor]
      if (!verbatim && char == '\\') {
        cursor += 2
        continue
      }
      if (interpolated && char == '{') {
        if (braces == 0 && source.getOrNull(cursor + 1) == '{') {
          cursor += 2
          continue
        }
        braces++
        cursor++
        continue
      }
      if (interpolated && char == '}' && braces > 0) {
        braces--
        cursor++
        continue
      }
      if (braces > 0 && (source.startsWith("//", cursor) || source.startsWith("/*", cursor))) fail()
      if (braces > 0 && (char == '"' || char == '\'')) {
        val startsNestedInterpolation: Boolean =
          source.getOrNull(cursor - 1) == '$' ||
            (source.getOrNull(cursor - 1) == '@' && source.getOrNull(cursor - 2) == '$')
        if (startsNestedInterpolation || source.startsWith("\"\"\"", cursor)) fail()
        cursor = quoted(cursor, char, source.getOrNull(cursor - 1) == '@', false)
        continue
      }
      if (char == quote && braces == 0) {
        if (verbatim && source.getOrNull(cursor + 1) == quote) {
          cursor += 2
          continue
        }
        return cursor + 1
      }
      if (!verbatim && braces == 0 && (char == '\n' || char == '\r')) fail()
      cursor++
    }
    fail()
  }
  val operators: List<String> = listOf(
    ">>>=", "<<=", ">>=", "??=", "=>", "==", "!=", "<=", ">=", "++", "--", "&&", "||",
    "??", "?.", "::", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<", ">>", "..",
  )
  while (index < source.length) {
    val start = index
    val char = source[index]
    if (char.isWhitespace()) {
      index++
      continue
    }
    if (source.startsWith("//", index)) {
      index = source.indexOf('\n', index).let { if (it < 0) source.length else it }
      continue
    }
    if (source.startsWith("/*", index)) {
      val end = source.indexOf("*/", index + 2)
      if (end < 0) fail()
      index = end + 2
      continue
    }
    if (char == '#') {
      index = source.indexOf('\n', index).let { if (it < 0) source.length else it }
      tokens.add("DIRECTIVE:" + source.substring(start, index).trim())
      directives.add(CsharpDirective(start, index))
      continue
    }
    var quote = index
    while (source.getOrNull(quote) == '$') quote++
    if (source.getOrNull(quote) == '@') quote++
    if (char == '@' && source.getOrNull(index + 1) == '$') quote = index + 2
    if (source.getOrNull(quote) == '"' || (quote == index && char == '\'')) {
      var count = 0
      while (source.getOrNull(quote + count) == '"') count++
      // `@""""` is a verbatim string holding one quote, never a raw string's delimiter.
      val verbatim: Boolean = source.substring(start, quote).contains('@')
      if (count >= 3 && !verbatim) {
        require(!source.substring(start, quote).contains('$')) {
          "[nuget] Unsupported raw interpolated C# literal at offset $index in $context; use the producer's supported generated source syntax."
        }
        val delimiter = "\"".repeat(count)
        val end = source.indexOf(delimiter, quote + count)
        if (end < 0) fail()
        index = end + count
      } else {
        index = quoted(
          quote,
          source[quote],
          verbatim,
          source.substring(start, quote).contains('$'),
        )
      }
      tokens.add(source.substring(start, index))
      continue
    }
    if (char.isDigit()) {
      index++
      while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_' ||
        (source[index] == '.' && source.getOrNull(index + 1)?.isDigit() == true) ||
        (source[index] in "+-" && source.getOrNull(index - 1) in listOf('e', 'E')))) index++
    } else if (char.isLetter() || char == '_' || char == '@') {
      index++
      while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_')) index++
    } else {
      val operator = operators.firstOrNull { source.startsWith(it, index) }
      index += operator?.length ?: 1
      require(char in "{}[]();,.?:~!%^&*+-=/<>|" || operator != null) { "[nuget] Unsupported C# token '$char' at $index in $context" }
    }
    tokens.add(source.substring(start, index))
  }
  return CsharpLexed(tokens, directives)
}
