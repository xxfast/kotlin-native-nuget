package io.github.xxfast.kotlin.native.nuget

import java.io.File

/**
 * ADR-246 decision 3: the processor's region marker, `#region knnuget [winrt] [abi:<symbol>]...
 * <key>...`, closed by `#endregion knnuget`. A `#region knnuget else` region right after one is its
 * fallback arm: what the other producers render where the Windows producer rendered the region.
 * Emitted by every producer of a `kotlin-winrt` module, never by any other.
 */
internal const val MARKER_OPEN: String = "#region knnuget"
internal const val MARKER_CLOSE: String = "#endregion knnuget"

private const val WINRT_TAG: String = "winrt"
private const val ELSE_TAG: String = "else"
private const val ABI_TAG: String = "abi:"

/** The key of an interface bridge, which every producer that has the interface marks alike. */
private const val BRIDGE_KEY: String = "helper:bridge."

// The first Windows 10 build: every `WINDOWS10_0_<B>_0_OR_GREATER` gate names one at or after it.
internal const val MIN_WINDOWS_SDK_BUILD: Int = 10240

// ADR-246 decision 7: the CsWinRT 3.0 branch, with the pins ADR-245 verified (NETSDK1229 and
// CS0246 without them).
internal const val CSWINRT3_FRAMEWORK_SUFFIX: String = "-windows10.0.26100.1"

/** The Windows SDK build of [CSWINRT3_FRAMEWORK_SUFFIX], the one the CsWinRT 3.0 pins are for. */
internal const val CSWINRT3_WINDOWS_BUILD: Int = 26100

private val TARGET_FRAMEWORK_FORM = Regex("""net(\d+)\.0(?:-windows10\.0\.(\d+)\.([01]))?""")

/**
 * A package target framework: `netX.0`, or the Windows-only opt-in of ADR-246 decision 6,
 * `netX.0-windows10.0.<B>.0`, whose `.1` revision is the CsWinRT 3.0 projection.
 */
internal class PackageFramework(val major: Int, val windowsBuild: Int?, val cswinrt3: Boolean) {
  /** This framework's platform on another .NET [major]. */
  fun at(major: Int): String {
    val build: Int = windowsBuild ?: return "net$major.0"
    return "net$major.0-windows10.0.$build.${if (cswinrt3) 1 else 0}"
  }
}

/** [value] read as a [PackageFramework], or null for any other spelling. Checks no range. */
internal fun packageFramework(value: String): PackageFramework? {
  // Only the spelling NuGet itself writes: a zero-padded number names another folder and key.
  return parsePackageFramework(value)
    ?.takeIf { framework -> framework.at(framework.major) == value }
}

private fun parsePackageFramework(value: String): PackageFramework? {
  val parts: List<String> = TARGET_FRAMEWORK_FORM.matchEntire(value)?.groupValues ?: return null
  val major: Int = parts[1].toIntOrNull() ?: return null
  if (parts[2].isEmpty()) return PackageFramework(major, windowsBuild = null, cswinrt3 = false)
  val build: Int = parts[2].toIntOrNull() ?: return null
  return PackageFramework(major, build, cswinrt3 = parts[3] == "1")
}

/** ADR-246 decision 4: the symbol a `net10.0-windows10.0.<B>.0` consumer defines. */
internal fun winrtGateSymbol(build: Int): String = "WINDOWS10_0_${build}_0_OR_GREATER"

private fun gateFloor(floor: String): PackageFramework = packageFramework(floor)
  ?: throw IllegalArgumentException("[nuget] Invalid package target framework '$floor'.")

/**
 * ADR-246 decision 6: the lowest consumer framework that compiles the members gated at [build],
 * which is where the nuspec lists the projection packages they need. A `netX.0` package gates at
 * `netX.0-windows10.0.<build>.0`; a Windows-only package at its own framework, or at [build] when
 * its floor is lower.
 */
internal fun winrtGateFramework(floor: String, build: Int): String {
  val framework: PackageFramework = gateFloor(floor)
  if (framework.cswinrt3) return floor
  val gate: Int = maxOf(build, framework.windowsBuild ?: build)
  return "net${framework.major}.0-windows10.0.$gate.0"
}

/**
 * ADR-246 decision 7: the extra compile branches a gated `Interop.cs` needs, after the floor's:
 * [winrtGateFramework] (CsWinRT 2.x) and the CsWinRT 3.0 framework. A Windows-only floor drops the
 * branch it already is, and the 3.0 branch when no such consumer can restore the package: a `.1`
 * package takes `.1` consumers only, and one above the pinned 3.0 build takes none of them.
 */
internal fun winrtGateFrameworks(floor: String, build: Int): List<String> {
  val framework: PackageFramework = gateFloor(floor)
  if (framework.cswinrt3) return emptyList()
  val gate: String = winrtGateFramework(floor, build)
  val floorBuild: Int? = framework.windowsBuild
  return listOfNotNull(
    gate.takeIf { it != floor },
    "net${framework.major}.0$CSWINRT3_FRAMEWORK_SUFFIX"
      .takeIf { floorBuild == null || floorBuild <= CSWINRT3_WINDOWS_BUILD },
  )
}

/** A whole marker line: from its line start (indentation included) through its terminator. */
internal class MarkerLine(val start: Int, val end: Int, val indent: String, val terminator: String)

internal data class InteropRegion(
  val keys: List<String>,
  val winrt: Boolean,
  val owns: List<String>,
  val open: MarkerLine,
  val close: MarkerLine,
  val children: List<InteropRegion>,
  val fallback: InteropRegion? = null,
) {
  val allKeys: List<String> get() = keys + children.flatMap { it.allKeys }
  val allOwns: List<String> get() = owns + children.flatMap { it.allOwns }
}

internal class InteropMarkers(val regions: List<InteropRegion>, val lines: List<MarkerLine>)

private class OpenRegion(
  val keys: List<String>?,
  val winrt: Boolean,
  val fallback: Boolean,
  val owns: List<String>,
  val open: MarkerLine?,
) {
  val children: MutableList<InteropRegion> = mutableListOf()
  var conditionals: Int = 0
}

/**
 * Reads the marker tree from the lexer's directive offsets, so a marker spelled inside a string,
 * an interpolation or a comment is never one. Plain `#region`/`#endregion` pairs share the stack,
 * and a marker inside one belongs to the plain region's parent. A `#if` group may not cross a
 * region boundary, or the rewrite could bind its `#else` to the gate.
 */
internal fun interopMarkers(source: String, context: String = "Interop.cs"): InteropMarkers {
  val lines = mutableListOf<MarkerLine>()
  val root = OpenRegion(null, winrt = false, fallback = false, owns = emptyList(), open = null)
  val stack = ArrayDeque<OpenRegion>()
  stack.addLast(root)
  lexCsharp(source, context).directives.forEach { directive ->
    val text: String = source.substring(directive.start, directive.end).trim()
    val words: List<String> = text.split(Regex("\\s+"))
    val top: OpenRegion = stack.last()
    val name: String = words.first()
    if (name == "#if") top.conditionals++
    if (name == "#elif" || name == "#else" || name == "#endif") {
      val inside: Boolean = top.conditionals > 0
      val atRoot: Boolean = top === root
      require(inside || atRoot) {
        "[nuget] '$text' at offset ${directive.start} in $context belongs to an '#if' " +
          "outside the region it sits in. A conditional may not cross a '$MARKER_OPEN' boundary."
      }
      if (name == "#endif" && top.conditionals > 0) top.conditionals--
    }
    if (name == "#region") {
      if (words.getOrNull(1) != "knnuget") {
        val plain: OpenRegion =
          OpenRegion(null, winrt = false, fallback = false, owns = emptyList(), open = null)
        stack.addLast(plain)
        return@forEach
      }
      val line: MarkerLine = markerLine(source, directive, context)
      lines += line
      val tags: List<String> = words.drop(2)
      if (tags.firstOrNull() == ELSE_TAG) {
        require(tags.size == 1) {
          "[nuget] '$text' at offset ${directive.start} in $context: an else arm takes no key."
        }
        val arm: OpenRegion =
          OpenRegion(emptyList(), winrt = false, fallback = true, owns = emptyList(), open = line)
        stack.addLast(arm)
        return@forEach
      }
      val winrt: Boolean = tags.firstOrNull() == WINRT_TAG
      val rest: List<String> = tags.drop(if (winrt) 1 else 0)
      val owns: List<String> =
        rest.filter { it.startsWith(ABI_TAG) }.map { it.removePrefix(ABI_TAG) }
      val keys: List<String> = rest.filterNot { it.startsWith(ABI_TAG) }
      require(keys.isNotEmpty()) {
        "[nuget] '$text' at offset ${directive.start} in $context has no key."
      }
      require(owns.none { it.isEmpty() }) {
        "[nuget] '$text' at offset ${directive.start} in $context has an '$ABI_TAG' tag with no " +
          "symbol."
      }
      // `winrt` and `else` are tags only in first position; anywhere else they would read as keys.
      val misplaced: String? = keys.firstOrNull { it == WINRT_TAG || it == ELSE_TAG }
      require(misplaced == null) {
        "[nuget] '$text' at offset ${directive.start} in $context has the '$misplaced' tag " +
          "after another word; it must directly follow '$MARKER_OPEN'."
      }
      stack.addLast(OpenRegion(keys, winrt, fallback = false, owns = owns, open = line))
      return@forEach
    }
    if (name != "#endregion") return@forEach
    val marker: Boolean = words.getOrNull(1) == "knnuget"
    require(stack.size > 1 && (top.open != null) == marker) {
      "[nuget] '$text' at offset ${directive.start} in $context does not close the region " +
        "it follows. Every '$MARKER_OPEN' closes with exactly one '$MARKER_CLOSE'."
    }
    require(top.conditionals == 0) {
      "[nuget] '$text' at offset ${directive.start} in $context closes a region with an '#if' " +
        "still open inside it. A conditional may not cross a '$MARKER_OPEN' boundary."
    }
    stack.removeLast()
    val parent: OpenRegion = stack.last()
    if (!marker) {
      parent.children += top.children
      return@forEach
    }
    val line: MarkerLine = markerLine(source, directive, context)
    lines += line
    val region = InteropRegion(
      keys = requireNotNull(top.keys),
      winrt = top.winrt,
      owns = top.owns,
      open = requireNotNull(top.open),
      close = line,
      children = top.children.toList(),
    )
    if (!top.fallback) {
      parent.children += region
      return@forEach
    }
    // Measured from the primary's own close, so a second arm (the first arm's text between them)
    // never follows: one arm per region needs no check of its own.
    val primary: InteropRegion? = parent.children.lastOrNull()
    val follows: Boolean =
      primary != null && source.substring(primary.close.end, region.open.start).isBlank()
    val leaf: Boolean = region.children.isEmpty()
    require(follows && leaf) {
      "[nuget] '$MARKER_OPEN $ELSE_TAG' at offset ${region.open.start} in $context does not " +
        "directly follow a marked region, or holds markers of its own."
    }
    parent.children[parent.children.lastIndex] = requireNotNull(primary).copy(fallback = region)
  }
  require(stack.size == 1) {
    "[nuget] Unclosed region opened at offset ${stack.last().open?.start ?: "?"} in $context " +
      "(a '$MARKER_OPEN' or '#region'): rebuild the original producer."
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
 * stops at a gated region, so the gate covers the maximal all-Windows-only region. A region with a
 * fallback arm is a group of its own, since its gate carries an `#else`; a bridge no other producer
 * has comes back without its arm.
 */
internal fun gatedGroups(
  source: String,
  markers: InteropMarkers,
  elsewhere: Set<String>?,
): List<List<InteropRegion>> {
  fun absent(region: InteropRegion): Boolean =
    elsewhere != null && region.allKeys.none { it in elsewhere }

  fun gated(region: InteropRegion): Boolean = region.winrt || absent(region)

  // An arm is what the other producers render. Nobody renders the arm of a bridge none of them has:
  // it goes, and its imports are the region's own. Only a bridge's key can tell, because the other
  // producers mark that one and leave the text of every other arm unmarked.
  fun withoutLoneArm(region: InteropRegion): InteropRegion {
    val arm: InteropRegion = region.fallback ?: return region
    val bridge: Boolean = region.winrt && region.keys.any { it.startsWith(BRIDGE_KEY) }
    if (!bridge || !absent(region)) return region
    val text: String = source.substring(arm.open.start, arm.close.end)
    val imports: List<String> = dllImportEntryPoints(csharpContractTokens(text))
    return region.copy(owns = region.owns + imports, fallback = null)
  }

  fun walk(siblings: List<InteropRegion>): List<List<InteropRegion>> {
    val groups = mutableListOf<MutableList<InteropRegion>>()
    var previous: InteropRegion? = null
    siblings.map(::withoutLoneArm).forEach { region ->
      if (!gated(region)) {
        groups += walk(region.children).map { it.toMutableList() }
        previous = null
        return@forEach
      }
      val last: InteropRegion? = previous
      val single: Boolean = last?.fallback == null && region.fallback == null
      val touching: Boolean =
        last != null && source.substring(last.close.end, region.open.start).isBlank()
      val adjacent: Boolean = single && touching
      if (adjacent) groups.last() += region else groups += mutableListOf(region)
      previous = region
    }
    return groups
  }
  return walk(markers.regions)
}

/**
 * Replaces every marker line: a group's first open becomes `#if [gate]` and its last close
 * `#endif` (or `#else`, then its fallback's close `#endif`), each with the indentation and
 * terminator it replaced; every other marker line goes, and so does every fallback arm no group
 * kept. [gate] null removes each group's text too and keeps its fallback arm, the form the token
 * comparison reads.
 */
internal fun rewriteMarkers(
  source: String,
  markers: InteropMarkers,
  groups: List<List<InteropRegion>>,
  gate: String?,
): String {
  val edits: MutableMap<Int, Pair<Int, String>> = markers.lines
    .associate { it.start to (it.end to "") }
    .toMutableMap()
  fun remove(start: Int, end: Int) {
    edits.keys.removeAll { it in start until end }
    edits[start] = end to ""
  }
  val members: Set<InteropRegion> = groups.flatten().toSet()
  fun dropFallbacks(regions: List<InteropRegion>): Unit = regions.forEach { region ->
    val fallback: InteropRegion? = region.fallback
    if (fallback != null && region !in members) remove(fallback.open.start, fallback.close.end)
    dropFallbacks(region.children)
  }
  dropFallbacks(markers.regions)
  groups.forEach { group ->
    val open: MarkerLine = group.first().open
    val close: MarkerLine = group.last().close
    if (gate == null) {
      remove(open.start, close.end)
      return@forEach
    }
    edits[open.start] = open.end to "${open.indent}#if $gate${open.terminator}"
    val fallback: InteropRegion? = group.last().fallback
    if (fallback == null) {
      edits[close.start] = close.end to "${close.indent}#endif${close.terminator}"
      return@forEach
    }
    edits[close.start] = close.end to "${close.indent}#else${close.terminator}"
    val end: MarkerLine = fallback.close
    edits[end.start] = end.end to "${end.indent}#endif${end.terminator}"
  }
  val out = StringBuilder()
  var cursor = 0
  edits.toSortedMap().forEach { (start, replacement) ->
    out.append(source, cursor, start).append(replacement.second)
    cursor = replacement.first
  }
  return out.append(source, cursor, source.length).toString()
}

/** A producer's `Interop.cs` with every marker line removed, the form other producers compare. */
internal fun withoutMarkers(source: String, context: String = "Interop.cs"): String =
  rewriteMarkers(source, interopMarkers(source, context), emptyList(), gate = null)

// ADR-246 decision 3: the ABI symbols a gated region owns, the entry points its `[DllImport]`s
// import plus the exports its markers name with `abi:` (a `_dispose` the C# never imports,
// ADR-043). A symbol another producer exports too is shared, never owned.
private fun ownedSymbols(
  source: String,
  groups: List<List<InteropRegion>>,
  shared: Set<String>,
): Set<String> = groups.flatMap { group ->
  val text: String = source.substring(group.first().open.start, group.last().close.end)
  dllImportEntryPoints(csharpContractTokens(text)) + group.flatMap { it.allOwns }
}.filterNot { it in shared }.toSet()

// `EntryPoint = "..."` inside a `DllImport(...)` attribute's argument list, nowhere else.
private fun dllImportEntryPoints(tokens: List<String>): List<String> = buildList {
  var index = 0
  while (index < tokens.size) {
    if (tokens[index] != "DllImport" || tokens.getOrNull(index + 1) != "(") {
      index++
      continue
    }
    var depth = 0
    var cursor: Int = index + 1
    while (cursor < tokens.size) {
      if (tokens[cursor] == "(") depth++
      if (tokens[cursor] == ")") depth--
      if (depth == 0) break
      val argument: Boolean = depth == 1 && tokens[cursor] == "EntryPoint"
      val assigned: Boolean = tokens.getOrNull(cursor + 1) == "="
      val entry: Boolean = argument && assigned
      if (entry) tokens.getOrNull(cursor + 2)?.let { add(it.removeSurrounding("\"")) }
      cursor++
    }
    index = cursor + 1
  }
}

/** What `nugetStageInterop` ships as `Interop.cs`, and whether any region of it is gated. */
internal class StagedInterop(val source: File, val text: String, val gated: Boolean)

private const val DECLARE_MINGW: String =
  "Markers come from a mingwX64 classpath with kotlin-winrt on it. Declare mingwX64 on every host " +
    "that builds this package, and disable its link task where the binary arrives prebuilt."

// A leg that declares no mingwX64 generates no markers and never compares as a superset, so its
// build would report the first marker of another leg's file as a C# difference.
private fun requireNoMarkers(contracts: List<ForwardProducerContract>) {
  val marked: ForwardProducerContract = contracts
    .firstOrNull { interopMarkers(it.source, it.context).lines.isNotEmpty() } ?: return
  throw IllegalArgumentException(
    "[nuget] RID '${marked.producer.rid}' was generated with kotlin-winrt markers in " +
      "${marked.context}, but this build resolves no kotlin-winrt (ADR-246). $DECLARE_MINGW",
  )
}

/**
 * ADR-189 and ADR-246: validates the producers and picks the shipped `Interop.cs`. Without
 * [superset] this is today's check and `producers.take(1)`'s file, unchanged. With it, every
 * producer must carry markers, the Windows producers must agree with each other in full, the
 * first of them is compared with its gated regions and their symbols removed against every other
 * producer, and the shipped file is that Windows one rewritten when anything is gated.
 */
internal fun stageForwardInterop(
  producers: List<ForwardPackageProducer>,
  superset: Boolean,
  gateBuild: Int?,
): StagedInterop {
  val contracts: List<ForwardProducerContract> = readForwardContracts(producers)
  require(contracts.isNotEmpty()) { "[nuget] No forward producer to stage Interop.cs from." }
  if (!superset) {
    requireNoMarkers(contracts)
    compareForwardContracts(contracts.map { it to csharpContractTokens(it.source, it.context) })
    val first: ForwardProducerContract = contracts.first()
    return StagedInterop(File(first.producer.directory, "Interop.cs"), first.source, gated = false)
  }
  require(gateBuild == null || gateBuild >= MIN_WINDOWS_SDK_BUILD) {
    "[nuget] Windows SDK build $gateBuild is not a Windows 10 build; " +
      "nuget { winrt { minWindowsSdkBuild } } takes one at or after $MIN_WINDOWS_SDK_BUILD."
  }
  val markers: Map<ForwardProducerContract, InteropMarkers> = contracts.associateWith { contract ->
    val parsed: InteropMarkers = interopMarkers(contract.source, contract.context)
    require(parsed.lines.isNotEmpty()) {
      "[nuget] RID '${contract.producer.rid}' has no '$MARKER_OPEN' markers in " +
        "${contract.context}, but this module resolves kotlin-winrt and every producer must " +
        "carry them (ADR-246). Rebuild the original producer with the updated plugin and " +
        "transfer the complete build/$RUNTIMES_OUTPUT_DIR tree written by the producing host's " +
        "${NugetTaskNames.PACK}. $DECLARE_MINGW"
    }
    parsed
  }
  fun unmarked(contract: ForwardProducerContract): String =
    rewriteMarkers(contract.source, markers.getValue(contract), emptyList(), null)

  val (windowsRids: List<ForwardProducerContract>, others: List<ForwardProducerContract>) =
    contracts.partition { it.producer.rid.startsWith("win-") }
  if (windowsRids.size > 1) {
    val windowsTokens: List<Pair<ForwardProducerContract, List<String>>> =
      windowsRids.map { it to csharpContractTokens(unmarked(it), it.context) }
    compareForwardContracts(windowsTokens)
  }
  val windows: ForwardProducerContract? = windowsRids.firstOrNull()
  val elsewhere: Set<String>? = others
    .takeIf { it.isNotEmpty() }
    ?.flatMap { markers.getValue(it).regions.flatMap { region -> region.allKeys } }
    ?.toSet()
  val groups: List<List<InteropRegion>> =
    if (windows == null) emptyList()
    else gatedGroups(windows.source, markers.getValue(windows), elsewhere)

  val compared: List<Pair<ForwardProducerContract, List<String>>> = others.map { contract ->
    contract to csharpContractTokens(unmarked(contract), contract.context)
  } + listOfNotNull(windows).map { contract ->
    val shared: Set<String> = others
      .flatMap { other -> other.abi.map { it.substringBefore('(') } }
      .toSet()
    val owned: Set<String> = ownedSymbols(contract.source, groups, shared)
    val stripped: String = rewriteMarkers(contract.source, markers.getValue(contract), groups, null)
    val remaining = ForwardProducerContract(
      contract.producer,
      contract.abi.filterNot { it.substringBefore('(') in owned },
      contract.source,
    )
    remaining to csharpContractTokens(stripped, contract.context)
  }
  compareForwardContracts(compared)

  if (windows != null && groups.isNotEmpty()) {
    checkNotNull(gateBuild) {
      "[nuget] A public member names a kotlin-winrt type but no Windows SDK build is known for the " +
        "gate: add winrt-projections-windows-sdk or set " +
        "nuget { winrt { minWindowsSdkBuild = ... } }."
    }
    val gate: String = winrtGateSymbol(gateBuild)
    val text: String = rewriteMarkers(windows.source, markers.getValue(windows), groups, gate)
    return StagedInterop(File(windows.producer.directory, "Interop.cs"), text, gated = true)
  }
  val first: ForwardProducerContract = windows ?: contracts.first()
  return StagedInterop(File(first.producer.directory, "Interop.cs"), unmarked(first), gated = false)
}
