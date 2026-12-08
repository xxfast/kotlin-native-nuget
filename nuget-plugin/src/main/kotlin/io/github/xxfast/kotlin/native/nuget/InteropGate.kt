package io.github.xxfast.kotlin.native.nuget

import java.io.File

/**
 * ADR-246 decision 3: the processor's region marker, `#region knnuget [winrt] <key>...`, closed by
 * `#endregion knnuget`. Emitted by every producer of a `kotlin-winrt` module, never by any other.
 */
internal const val MARKER_OPEN: String = "#region knnuget"
internal const val MARKER_CLOSE: String = "#endregion knnuget"

private const val WINRT_TAG: String = "winrt"

// ADR-246 decision 7: the CsWinRT 3.0 branch, with the pins ADR-245 verified (NETSDK1229 and
// CS0246 without them).
internal const val CSWINRT3_FRAMEWORK_SUFFIX: String = "-windows10.0.26100.1"

/** ADR-246 decision 4: the symbol a `net10.0-windows10.0.<B>.0` consumer defines. */
internal fun winrtGateSymbol(build: Int): String = "WINDOWS10_0_${build}_0_OR_GREATER"

/** ADR-246 decision 7: the extra compile branches a gated `Interop.cs` needs, after the floor's. */
internal fun winrtGateFrameworks(floor: String, build: Int): List<String> {
  val major: String = Regex("net(\\d+)\\.0").matchEntire(floor)?.groupValues?.get(1)
    ?: throw IllegalArgumentException("[nuget] Invalid package target framework '$floor'.")
  return listOf("net$major.0-windows10.0.$build.0", "net$major.0$CSWINRT3_FRAMEWORK_SUFFIX")
}

/** A whole marker line: from its line start (indentation included) through its terminator. */
internal class MarkerLine(val start: Int, val end: Int, val indent: String, val terminator: String)

internal class InteropRegion(
  val keys: List<String>,
  val winrt: Boolean,
  val open: MarkerLine,
  val close: MarkerLine,
  val children: List<InteropRegion>,
) {
  val allKeys: List<String> get() = keys + children.flatMap { it.allKeys }
}

internal class InteropMarkers(val regions: List<InteropRegion>, val lines: List<MarkerLine>)

private class OpenRegion(val keys: List<String>?, val winrt: Boolean, val open: MarkerLine?) {
  val children: MutableList<InteropRegion> = mutableListOf()
}

/**
 * Reads the marker tree from the lexer's directive offsets, so a marker spelled inside a string,
 * an interpolation or a comment is never one. Plain `#region`/`#endregion` pairs share the stack.
 */
internal fun interopMarkers(source: String, context: String = "Interop.cs"): InteropMarkers {
  val lines = mutableListOf<MarkerLine>()
  val root = OpenRegion(null, false, null)
  val stack = ArrayDeque<OpenRegion>()
  stack.addLast(root)
  lexCsharp(source, context).directives.forEach { directive ->
    val text: String = source.substring(directive.start, directive.end).trim()
    val words: List<String> = text.split(Regex("\\s+"))
    if (words.first() == "#region") {
      if (words.getOrNull(1) != "knnuget") {
        stack.addLast(OpenRegion(null, false, null))
        return@forEach
      }
      val line: MarkerLine = markerLine(source, directive, context)
      lines += line
      val winrt: Boolean = words.getOrNull(2) == WINRT_TAG
      val keys: List<String> = words.drop(if (winrt) 3 else 2)
      require(keys.isNotEmpty()) {
        "[nuget] '$text' at offset ${directive.start} in $context has no key."
      }
      stack.addLast(OpenRegion(keys, winrt, line))
      return@forEach
    }
    if (words.first() != "#endregion") return@forEach
    val marker: Boolean = words.getOrNull(1) == "knnuget"
    val top: OpenRegion = stack.last()
    require(stack.size > 1 && (top.open != null) == marker) {
      "[nuget] '$text' at offset ${directive.start} in $context does not close the region " +
        "it follows. Every '$MARKER_OPEN' closes with exactly one '$MARKER_CLOSE'."
    }
    stack.removeLast()
    if (!marker) return@forEach
    val line: MarkerLine = markerLine(source, directive, context)
    lines += line
    stack.last().children += InteropRegion(
      requireNotNull(top.keys), top.winrt, requireNotNull(top.open), line, top.children.toList(),
    )
  }
  require(stack.size == 1) {
    "[nuget] Unclosed '$MARKER_OPEN' or '#region' in $context: rebuild the original producer."
  }
  return InteropMarkers(root.children.toList(), lines)
}

// The rewrite works on whole lines: back from the `#` to the line start (only indentation may sit
// there) and forward through the terminator the lexer left out, `\r` included.
private fun markerLine(source: String, directive: CsharpDirective, context: String): MarkerLine {
  val start: Int = source.lastIndexOf('\n', directive.start - 1) + 1
  val indent: String = source.substring(start, directive.start)
  require(indent.all { it == ' ' || it == '\t' }) {
    "[nuget] Marker at offset ${directive.start} in $context does not start its line."
  }
  val cr: Boolean = source.getOrNull(directive.end - 1) == '\r'
  val lf: Boolean = directive.end < source.length
  val terminator: String = (if (cr) "\r" else "") + (if (lf) "\n" else "")
  return MarkerLine(start, if (lf) directive.end + 1 else directive.end, indent, terminator)
}

/**
 * ADR-246 decision 2: the gated groups, each a run of adjacent sibling regions. A region is gated
 * when the processor tagged it `winrt`, or (only with at least one other producer, [elsewhere]
 * non-null) when none of its keys or its children's keys appear in any other producer. The walk
 * stops at a gated region, so the gate covers the maximal all-Windows-only region.
 */
internal fun gatedGroups(
  source: String,
  markers: InteropMarkers,
  elsewhere: Set<String>?,
): List<List<InteropRegion>> {
  fun gated(region: InteropRegion): Boolean =
    region.winrt || (elsewhere != null && region.allKeys.none { it in elsewhere })

  fun walk(siblings: List<InteropRegion>): List<List<InteropRegion>> {
    val groups = mutableListOf<MutableList<InteropRegion>>()
    var previous: InteropRegion? = null
    siblings.forEach { region ->
      if (!gated(region)) {
        groups += walk(region.children).map { it.toMutableList() }
        previous = null
        return@forEach
      }
      val last: InteropRegion? = previous
      val adjacent: Boolean =
        last != null && source.substring(last.close.end, region.open.start).isBlank()
      if (adjacent) groups.last() += region else groups += mutableListOf(region)
      previous = region
    }
    return groups
  }
  return walk(markers.regions)
}

/**
 * Replaces every marker line: a group's first open becomes `#if [gate]` and its last close
 * `#endif`, each with the indentation and terminator it replaced; every other marker line goes.
 * [gate] null removes each group's text too, the form the token comparison reads.
 */
internal fun rewriteMarkers(
  source: String,
  markers: InteropMarkers,
  groups: List<List<InteropRegion>>,
  gate: String?,
): String {
  val replacements: MutableMap<Int, Pair<Int, String>> = markers.lines
    .associate { it.start to (it.end to "") }
    .toMutableMap()
  groups.forEach { group ->
    val open: MarkerLine = group.first().open
    val close: MarkerLine = group.last().close
    if (gate == null) {
      replacements.keys.removeAll { it in open.start until close.end }
      replacements[open.start] = close.end to ""
      return@forEach
    }
    replacements[open.start] = open.end to "${open.indent}#if $gate${open.terminator}"
    replacements[close.start] = close.end to "${close.indent}#endif${close.terminator}"
  }
  val out = StringBuilder()
  var cursor = 0
  replacements.toSortedMap().forEach { (start, replacement) ->
    out.append(source, cursor, start).append(replacement.second)
    cursor = replacement.first
  }
  return out.append(source, cursor, source.length).toString()
}

/** A producer's `Interop.cs` with every marker line removed, the form other producers compare. */
internal fun withoutMarkers(source: String, context: String = "Interop.cs"): String =
  rewriteMarkers(source, interopMarkers(source, context), emptyList(), gate = null)

// ADR-246 decision 3: the ABI symbols a gated region owns are the entry points it imports.
private fun ownedSymbols(source: String, groups: List<List<InteropRegion>>): Set<String> =
  groups.flatMap { group ->
    val tokens: List<String> = csharpContractTokens(
      source.substring(group.first().open.start, group.last().close.end),
    )
    tokens.indices.filter { tokens[it] == "EntryPoint" && tokens.getOrNull(it + 1) == "=" }
      .mapNotNull { tokens.getOrNull(it + 2)?.removeSurrounding("\"") }
  }.toSet()

// ADR-043 lets a `<type>_dispose` export go unimported (a data class crossed as a value), so the
// region that imports the type's other entry points owns it too, unless another producer exports
// it as well. Any other unimported shape stays unowned and fails the ABI comparison loudly.
private fun owns(owned: Set<String>, shared: Set<String>, symbol: String): Boolean =
  symbol in owned ||
    symbol.endsWith("_dispose") && symbol !in shared &&
      owned.any { it.startsWith(symbol.removeSuffix("dispose")) }

/** What `nugetStageInterop` ships as `Interop.cs`, and whether any region of it is gated. */
internal class StagedInterop(val source: File, val text: String, val gated: Boolean)

/**
 * ADR-189 and ADR-246: validates the producers and picks the shipped `Interop.cs`. Without
 * [superset] this is today's check and `producers.take(1)`'s file, unchanged. With it, every
 * producer must carry markers, the Windows producer is compared with its gated regions and their
 * symbols removed, and the shipped file is the Windows one rewritten when anything is gated.
 */
internal fun stageForwardInterop(
  producers: List<ForwardPackageProducer>,
  superset: Boolean,
  gateBuild: Int?,
): StagedInterop {
  val contracts: List<ForwardProducerContract> = readForwardContracts(producers)
  require(contracts.isNotEmpty()) { "[nuget] No forward producer to stage Interop.cs from." }
  if (!superset) {
    compareForwardContracts(contracts.map { it to csharpContractTokens(it.source, it.context) })
    val first: ForwardProducerContract = contracts.first()
    return StagedInterop(File(first.producer.directory, "Interop.cs"), first.source, gated = false)
  }
  checkNotNull(gateBuild) {
    "[nuget] kotlin-winrt is on the mingwX64 classpath but no Windows SDK build is known for the " +
      "gate: add winrt-projections-windows-sdk or set nuget { winrt { minWindowsSdkBuild = ... } }."
  }
  val markers: Map<ForwardProducerContract, InteropMarkers> = contracts.associateWith { contract ->
    val parsed: InteropMarkers = interopMarkers(contract.source, contract.context)
    require(parsed.lines.isNotEmpty()) {
      "[nuget] RID '${contract.producer.rid}' has no '$MARKER_OPEN' markers in " +
        "${contract.context}, but this module resolves kotlin-winrt and every producer must carry them (ADR-246). " +
        "Rebuild the original producer with the updated plugin and transfer the complete " +
        "build/$RUNTIMES_OUTPUT_DIR tree written by the producing host's ${NugetTaskNames.PACK}."
    }
    parsed
  }
  val windows: ForwardProducerContract? =
    contracts.firstOrNull { it.producer.rid.startsWith("win-") }
  val others: List<ForwardProducerContract> = contracts.filter { it !== windows }
  val elsewhere: Set<String>? =
    if (others.isEmpty()) null
    else others.flatMap { markers.getValue(it).regions.flatMap { region -> region.allKeys } }.toSet()
  val groups: List<List<InteropRegion>> =
    if (windows == null) emptyList()
    else gatedGroups(windows.source, markers.getValue(windows), elsewhere)

  val compared: List<Pair<ForwardProducerContract, List<String>>> = others.map { contract ->
    val unmarked: String =
      rewriteMarkers(contract.source, markers.getValue(contract), emptyList(), null)
    contract to csharpContractTokens(unmarked, contract.context)
  } + listOfNotNull(windows).map { contract ->
    val owned: Set<String> = ownedSymbols(contract.source, groups)
    val shared: Set<String> = others
      .flatMap { other -> other.abi.map { it.substringBefore('(') } }
      .toSet()
    val stripped: String = rewriteMarkers(contract.source, markers.getValue(contract), groups, null)
    val remaining = ForwardProducerContract(
      contract.producer,
      contract.abi.filterNot { owns(owned, shared, it.substringBefore('(')) },
      contract.source,
    )
    remaining to csharpContractTokens(stripped, contract.context)
  }
  compareForwardContracts(compared)

  if (windows != null && groups.isNotEmpty()) {
    val gate: String? = winrtGateSymbol(gateBuild)
    val text: String = rewriteMarkers(windows.source, markers.getValue(windows), groups, gate)
    return StagedInterop(File(windows.producer.directory, "Interop.cs"), text, gated = true)
  }
  val first: ForwardProducerContract = contracts.first()
  val text: String = rewriteMarkers(first.source, markers.getValue(first), emptyList(), null)
  return StagedInterop(File(first.producer.directory, "Interop.cs"), text, gated = false)
}
