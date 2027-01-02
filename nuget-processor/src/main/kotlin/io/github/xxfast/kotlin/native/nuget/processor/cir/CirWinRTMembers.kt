package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.forward.KotlinWinRTContract
import io.github.xxfast.kotlin.native.nuget.processor.forward.csharpWinRTHelper

/**
 * ADR-245 decisions 4 and 12, ADR-246 rule (a): the WinRT half of a marked `Interop.cs`, as one
 * post-pass over the rendered text. Every generated member that names a WinRT type in its
 * signature, or a generated type over one, carries `[Experimental("KNNUGETWINRT001")]`; every
 * member that names one anywhere, or calls one that does, and every `[DllImport]` only such
 * members call, sits in its own `#region knnuget winrt` region, so a consumer without the
 * Windows projection compiles none of it (the single-producer case, where rule (b) has no other
 * producer to compare against). The file disables the diagnostic for itself, and the root
 * namespace gains the `NugetWinRT` helper once anything calls it.
 *
 * A post-pass rather than one more parameter on every member renderer: a member is a run of lines
 * at its type body's indentation, closed by a `}` or `;` at that indentation, which the renderers
 * share by construction. With no [spellings] mentioned the text is returned unchanged, so a module
 * without `kotlin-winrt` (or whose WinRT members all skipped) renders exactly as before.
 *
 * @param spellings the C# spelling of every WinRT type the classifier put on the COM wire.
 */
internal fun String.withWinRTMembers(spellings: Set<String>, rootNamespace: String): String {
  val lines: List<String> = split('\n')
  val mentioned: Boolean = lines.any { line -> spellings.any { spelling -> spelling.mentionedIn(line) } }
  // The `Any` arms call `NugetWinRT` for every type the classifier reached, which a member that
  // then skipped may be the only one to name: the helper comes with them all the same.
  if (!mentioned && lines.none { line -> "NugetWinRT." in line.codeOnly() }) return this
  // A generated type gated for naming a WinRT type (`Reel` over `MediaSource`, then `OuterReel`
  // over `Reel`) is one itself to every declaration that names it: gathered again with its
  // spelling, to a fixpoint, before anything is wrapped.
  var known: Set<String> = spellings
  while (true) {
    val pass = WinRTMemberPass(lines, known, rootNamespace)
    pass.gather()
    val gatedTypes: Set<String> = pass.gatedTypeSpellings() - known
    if (gatedTypes.isEmpty()) return pass.render()
    known = known + gatedTypes
  }
}

/**
 * ADR-245 decisions 7 and 9: each of [values]' erased rows (its `helper:winrtValue.*` regions)
 * only when a member this file renders names the enum or struct. The classifier records a value
 * as it classifies it, so a member skipped for another of its types records one too, wherever the
 * value sits in it; its rows would name a type the consumer's projection may lack, for a member
 * the consumer never got. So `Any` carries an enum or struct only where a bound member names it.
 * A skip remark names the skipped member's types by their Kotlin names, never this `global::`
 * spelling, so it never counts.
 */
internal fun String.withoutUnboundWinRTValues(values: List<CirWinRTValue>): String {
  if (values.isEmpty()) return this
  val keys: Set<String> = values.map { value -> value.regionKey }.toSet()
  val lines: List<String> = split('\n')
  // The value region each line sits in, or null outside every one. They hold no nested region.
  var inside: String? = null
  val owners: List<String?> = lines.map { line ->
    val text: String = line.trim()
    val opened: String? = text.takeIf { inside == null && it.startsWith("$REGION_OPEN ") }
      ?.substringAfterLast(' ')
      ?.takeIf { key -> key in keys }
    if (opened != null) inside = opened
    val owner: String? = inside
    if (opened == null && text == REGION_CLOSE) inside = null
    owner
  }
  val named: List<String> = lines.filterIndexed { index, _ -> owners[index] == null }
  val bound: Set<String> = values
    .filter { value -> named.any { line -> value.csharpType.mentionedIn(line) } }
    .map { value -> value.regionKey }
    .toSet()
  if (bound == keys) return this
  val kept: List<String> =
    lines.filterIndexed { index, _ -> owners[index].let { it == null || it in bound } }
  // ADR-245 decision 9: a struct's rows are why the bytes machinery is there at all. With no
  // struct bound and nothing else reading bytes, it goes with them: the module renders as it
  // would without the struct, on every platform.
  val structBound: Boolean = values.any { value -> value.struct && value.regionKey in bound }
  val unusedBytes: Boolean = values.any { value -> value.struct } && !structBound
  return (if (unusedBytes) kept.withoutUnusedBytes() else kept).joinToString("\n")
}

/**
 * These lines without their bytes regions ([isBytesKey]), unless a line outside every shared
 * helper's region uses the bytes machinery ([BYTES_USE]): those helpers carry their own `byte[]`
 * buffers, and each one that reads bytes for a declaration's sake is there because the
 * declaration names them.
 */
private fun List<String>.withoutUnusedBytes(): List<String> {
  val open: ArrayDeque<String> = ArrayDeque()
  // The keys of the regions around each line, its own markers included.
  val around: List<List<String>> = map { line ->
    val text: String = line.trim()
    when {
      text.startsWith("$REGION_OPEN ") -> {
        val words: List<String> = text.removePrefix(REGION_OPEN).trim().split(Regex("\\s+"))
        val name: String = words
          .firstOrNull { word -> word != REGION_WINRT_TAG && !word.startsWith("abi:") }
          .orEmpty()
        open.addLast(name)
        open.toList()
      }

      text == REGION_ELSE -> open.also { it.addLast("else") }.toList()
      text == REGION_CLOSE -> open.toList().also { open.removeLastOrNull() }
      else -> open.toList()
    }
  }
  val used: Boolean = indices.any { index ->
    around[index].none { key -> key.startsWith(HELPER_KEY) } &&
      !this[index].trimStart().startsWith("///") &&
      BYTES_USE.containsMatchIn(this[index].codeOnly())
  }
  if (used) return this
  return filterIndexed { index, _ -> around[index].none { key -> key.isBytesKey() } }
}

private fun String.pattern(): Regex = Regex(Regex.escape(this) + "(?!\\w)")

private fun String.mentionedIn(line: String): Boolean = pattern().containsMatchIn(line.codeOnly())

/**
 * This line with every string and char literal's contents blanked, so a literal that spells a
 * WinRT type (`const string Example = "global::Windows.Graphics.SizeInt32"`) never reads as naming
 * it. An interpolated string's holes stay: they are code. The scan stops at a `//` comment, kept
 * as it stands. A generated literal never spans lines (`KotlinConstValue` escapes every new-line),
 * so one line is the whole scan.
 */
internal fun String.codeOnly(): String =
  if ('"' !in this && '\'' !in this) this else CodeOnlyScan(this).run()

private class CodeOnlyScan(private val text: String) {
  private val out = StringBuilder(text.length)
  private var at = 0

  fun run(): String {
    code(inHole = false)
    return out.toString()
  }

  /** Code to the end, or to the `}` closing an interpolation hole when [inHole]. */
  private fun code(inHole: Boolean) {
    var depth = 0
    while (at < text.length) {
      val char: Char = text[at]
      val prefix: Int = stringPrefix()
      when {
        char == '/' && text.startsWith("//", at) -> {
          out.append(text, at, text.length)
          at = text.length
        }

        char == '\'' || char == '"' ->
          literal(char, verbatim = false, interpolated = false, prefix = 0)
        prefix > 0 -> {
          val marks: String = text.substring(at, at + prefix)
          literal('"', verbatim = '@' in marks, interpolated = '$' in marks, prefix = prefix)
        }

        char == '}' && inHole && depth == 0 -> return
        else -> {
          if (char == '{') depth++
          if (char == '}') depth--
          out.append(char)
          at++
        }
      }
    }
  }

  /** The length of a `$`/`@` run that opens a string here (`$"`, `@"`, `$@"`), else 0. */
  private fun stringPrefix(): Int {
    var end: Int = at
    while (end < text.length && (text[end] == '$' || text[end] == '@')) end++
    return if (end > at && end < text.length && text[end] == '"') end - at else 0
  }

  private fun literal(quote: Char, verbatim: Boolean, interpolated: Boolean, prefix: Int) {
    out.append(text, at, at + prefix + 1)
    at += prefix + 1
    while (at < text.length) {
      val char: Char = text[at]
      val next: Char? = text.getOrNull(at + 1)
      when {
        !verbatim && char == '\\' -> blank(2)
        verbatim && char == quote && next == quote -> blank(2)
        char == quote -> {
          out.append(char)
          at++
          return
        }

        interpolated && (char == '{' || char == '}') && next == char -> blank(2)
        interpolated && char == '{' -> {
          out.append(char)
          at++
          code(inHole = true)
          if (at < text.length) {
            out.append(text[at])
            at++
          }
        }

        else -> blank(1)
      }
    }
  }

  private fun blank(count: Int) {
    val end: Int = minOf(at + count, text.length)
    repeat(end - at) { out.append(' ') }
    at = end
  }
}

private const val INDENT_STEP: Int = 4

/** The region holding the file's `#pragma warning disable` for the experimental id. */
private const val PRAGMA_KEY: String = "helper:pragma.${KotlinWinRTContract.EXPERIMENTAL_ID}"

/** C#: the warnings a use of an `[Obsolete]` type raises, with a message and without one. */
private const val OBSOLETE_WARNINGS: String = "CS0618, CS0612"

/** An interface bridge's own regions (`helper:bridge.<interface>`). */
private const val BRIDGE_KEY: String = "helper:bridge."

/** The region holding the machinery every interface bridge shares. */
private const val BRIDGE_HELPER_KEY: String = "CirBridgeHelper"

/** Whether this region key holds an interface bridge or the machinery around them. */
private fun String.isBridgeKey(): Boolean = startsWith(BRIDGE_KEY) || endsWith(BRIDGE_HELPER_KEY)

/** A statement-level arm that reaches the bridge machinery, with an `else` arm beside it. */
private const val BRIDGE_ARM_SUFFIX: String = ".bridge"

/** Every shared helper's region (`helper:NugetMarshal.ReadBytes`, `helper:usings`, ...). */
private const val HELPER_KEY: String = "helper:"

/** A statement-level arm that reads or writes a `byte[]` (`helper:NugetMarshal.Wrap.bytes`). */
private const val BYTES_ARM_SUFFIX: String = ".bytes"

/** The region holding `NugetBytesNative`, the bytes handle's own imports. */
private const val BYTES_HELPER_KEY: String = ".CirBytesHelper"

/** The region holding `NugetMarshal.ReadBytes` and `CreateBytes`. */
private const val READ_BYTES_KEY: String = "helper:NugetMarshal.ReadBytes"

/** Whether this region key holds part of the bytes machinery. */
private fun String.isBytesKey(): Boolean =
  endsWith(BYTES_ARM_SUFFIX) || endsWith(BYTES_HELPER_KEY) || this == READ_BYTES_KEY

/**
 * Whether this region key holds part of the plain lambda machinery a `kotlin-winrt` delegate rides:
 * a `KotlinFunc`/`KotlinAction` wrapper, a managed lambda adapter, or their imports.
 */
private fun String.isLambdaKey(): Boolean =
  LAMBDA_KEY_PREFIXES.any { prefix -> startsWith(prefix) } ||
    LAMBDA_KEY_SUFFIXES.any { suffix -> endsWith(suffix) }

private val LAMBDA_KEY_PREFIXES: List<String> =
  listOf("helper:KotlinFunc.", "helper:NugetFuncNative.", "helper:NugetManagedFunc.")

private val LAMBDA_KEY_SUFFIXES: List<String> = listOf(".CirFuncHelper", ".CirFuncNativeHelper")

/** A use of the plain lambda machinery: a wrapper, an adapter or the invoke imports, by name. */
private val LAMBDA_USE: Regex =
  Regex("""\bKotlin(?:Func|Action)\b|\bNugetManaged(?:Lambda|Func|Action)\b|\bNugetFuncNative\b""")

/** A use of the bytes machinery: a mint, a read, a bytes import, or a `byte[]` at all. */
private val BYTES_USE: Regex = Regex("""\b(?:CreateBytes|ReadBytes)\(|\bNugetBytesNative\.|\bbyte\[]""")

/** The `Create` a consumer mints a mutable hot flow with, over the bridge machinery. */
private val HOT_FLOW_CREATE_KEYS: List<String> =
  listOf("helper:KotlinMutableStateFlow.Create", "helper:KotlinMutableSharedFlow.Create")

/** ADR-159's lazy scope, and what a member that needs it calls. */
private const val SCOPE_FACTORY: String = "GetOrCreateScope"
private val SCOPE_CALL: Regex = Regex("""\b$SCOPE_FACTORY\(""")

/** Everything a type declares only because it owns a scope. */
private val SCOPE_MEMBERS: Set<String> =
  setOf("_scopeHandle", SCOPE_FACTORY, "DisposeAsync", "DrainAndDisposeAsync")

/** The line of every `Dispose()` over a scope that cancels it. */
private const val SCOPE_RELEASE: String = "Interlocked.Exchange(ref _scopeHandle, null)?.Dispose();"

/** An interface member that runs on a scope: `Task` or one of the Kotlin flow types. */
private val ASYNC_MEMBER: Regex = Regex("""^\s*(?:new )?(?:Task\b|Kotlin(?:Mutable)?(?:State|Shared)?Flow<)""")

private val RUNTIME_INTERFACES: Set<String> =
  setOf("IDisposable", "IAsyncDisposable", "INugetBridgeable")

private val BRIDGEABLE_BASE: Regex = Regex(""",\s*INugetBridgeable<.*?>(?=\s+where\b|\s*$)""")
private val ASYNC_DISPOSABLE_BASE: Regex = Regex(""",\s*IAsyncDisposable(?!\w)""")

/** C#: no name after one of these words is a member's. */
private const val NOT_AFTER_TYPE_WORD: String =
  """(?<!\bcatch \()(?<!\btypeof\()(?<!\bnew )(?<!\bis )(?<!\bas )"""

/** C#: a name before a type argument list, a declared name, `[]` or a closing `>` is a type's. */
private const val NOT_A_TYPE: String =
  """(?!<[^()]*>(?!\())(?!\??(?:\[]|>))(?!\??\s+@?[A-Za-z_]\w*\s*(?:[,;)]|=[^=]))"""

/** The type arguments (or parameters) [spelled] ends with: `Crate<int, T>` gives both. */
private fun typeArguments(spelled: String): List<String> {
  if ('<' !in spelled) return emptyList()
  return spelled.substringAfter('<').substringBeforeLast('>').splitTopLevel()
}

/** This list split at its own commas, none inside a type argument list, a tuple or an array. */
private fun String.splitTopLevel(): List<String> {
  val parts: MutableList<StringBuilder> = mutableListOf(StringBuilder())
  var depth = 0
  forEach { char ->
    if (char in "<([") depth++
    if (char in ">)]") depth--
    if (char == ',' && depth == 0) parts += StringBuilder() else parts.last().append(char)
  }
  return parts.map { part -> part.toString().trim() }.filter { it.isNotEmpty() }
}

private val TYPE_KEYWORDS: Regex = Regex("""\b(class|struct|interface|enum|record)\b""")

private val IDENTIFIER: Regex = Regex("""@?[A-Za-z_]\w*""")

private class WinRTMemberPass(
  private val lines: List<String>,
  private val spellings: Set<String>,
  private val rootNamespace: String,
) {
  private val patterns: List<Regex> = spellings.map { spelling -> spelling.pattern() }

  /** Each line with its literals blanked ([codeOnly]): what every reference test reads. */
  private val code: List<String> = lines.map { line -> line.codeOnly() }

  /** Lines already inside a `winrt` region (`ComUnboxers`, a COM box): never wrapped again. */
  private val covered: BooleanArray = coveredLines()

  /** Lines to insert before a line index, in order. */
  private val before: MutableMap<Int, MutableList<String>> = sortedMapOf()

  /** Lines to insert after a line index, in order. */
  private val after: MutableMap<Int, MutableList<String>> = sortedMapOf()

  /** Lines whose text is replaced (a keyed region's open line gaining the `winrt` tag). */
  private val replaced: MutableMap<Int, String> = mutableMapOf()

  /** Every member body, with its type body's indent and owner, gathered before any is wrapped. */
  private val bodies: MutableList<Body> = mutableListOf()

  /** Every keyed region of the input, `else` arms left out. */
  private val regions: List<KeyedRegion> = keyedRegions()

  /** Decides which members gate, wrapping nothing yet. */
  fun gather() {
    namespaceBodies().forEach { (namespace, range) ->
      body(range.first, range.second, INDENT_STEP, owner = null, namespace = namespace)
    }
    gateAcrossTypes()
    gateScopes()
    gateCarriers()
  }

  /**
   * The `global::` spelling of every generated type [gather] gated whole: a declaration naming
   * one cannot compile without it either.
   */
  fun gatedTypeSpellings(): Set<String> = bodies.flatMap { body ->
    body.members
      .filter { chunk -> chunk.gated && isTypeHead(lines[chunk.head]) && !isExtern(chunk) }
      .filterNot { chunk -> isExtensionHead(lines[chunk.head]) }
      .map { chunk ->
        val type: String = typeName(lines[chunk.head])
        "global::" + listOfNotNull(body.namespace, body.owner, type).joinToString(".")
      }
  }.toSet()

  /** Wraps what [gather] gated and renders the file. */
  fun render(): String {
    bodies.forEach { body ->
      body.members.filter { it.gated }.forEach { chunk -> wrap(chunk, body) }
      floorHead(body)
      if (body in windowsScopes) wrapScopeRelease(body)
    }
    tagDependentRegions()
    pragma()
    demoteGatedCrefs()
    val text: String = text()
    return (if ("NugetWinRT." in text) text.withHelper() else text).withObsoleteScoped()
  }

  /**
   * A doc comment outside every `winrt` region compiles on the `net10.0` floor too, where a
   * `<see cref>` to a gated type is CS1574 (fatal with warnings as errors, ADR-150): there it
   * renders as `<c>`, as any link that does not resolve does.
   */
  private fun demoteGatedCrefs() {
    val gated = BooleanArray(lines.size) { index -> covered[index] }
    bodies.flatMap { body -> body.members }.filter { chunk -> chunk.gated }
      .forEach { chunk -> (chunk.start until chunk.end).forEach { index -> gated[index] = true } }
    val crefs: List<Regex> = spellings.map { spelling ->
      val target: String = Regex.escape(spelling) + """(?:\.[\w.]+)?"""
      Regex("""<see cref="($target)"\s*/>|<see cref="$target">(.*?)</see>""")
    }
    lines.indices.filter { index -> !gated[index] && isDoc(lines[index]) }.forEach { index ->
      val demoted: String = crefs.fold(lines[index]) { line, cref ->
        cref.replace(line) { match ->
          val label: String = match.groupValues[2].ifEmpty { match.groupValues[1].substringAfterLast('.') }
          "<c>$label</c>"
        }
      }
      if (demoted != lines[index]) replaced[index] = demoted
    }
  }

  /**
   * A type head lists each interface that only some consumers have in a region of its own, with the
   * head without it as the `else` arm:
   * - `IAsyncDisposable` where the scope is Windows-only ([gateScopes]), so the `net10.0` type
   *   implements everything it declares (CS0535);
   * - `INugetBridgeable<I>`, and the `MintBridge` behind it, under the key of the bridge it mints: a
   *   producer whose signatures never take the interface renders neither. Not where the whole bridge
   *   is Windows-only: the arm of a bridge no other producer has is dropped, and every producer that
   *   has the interface renders this one.
   */
  private fun floorHead(body: Body) {
    val head: Int = body.head ?: return
    val pad: String = " ".repeat(indentOf(lines[head]))
    var floor: String = lines[head]
    // Each region goes around the ones before it, so the arm of the outermost drops all of them.
    fun drop(base: Regex, key: String, winrt: Boolean) {
      floor = floor.replace(base, "")
      before.getOrPut(head) { mutableListOf() }.add(0, regionOpen(pad, key, winrt = winrt))
      after.getOrPut(head) { mutableListOf() } +=
        listOf("$pad$REGION_CLOSE", "$pad$REGION_ELSE", floor, "$pad$REGION_CLOSE")
    }
    if (body in windowsScopes && ASYNC_DISPOSABLE_BASE.containsMatchIn(floor)) {
      drop(ASYNC_DISPOSABLE_BASE, "member:${body.owner}.IAsyncDisposable", winrt = true)
    }
    val mint: Chunk =
      body.members.firstOrNull { chunk -> ".MintBridge() =>" in lines[chunk.head] } ?: return
    if (mint.gated) {
      drop(BRIDGEABLE_BASE, "member:${body.owner}.INugetBridgeable", winrt = true)
      return
    }
    val bridge: String = bridgeKey("${body.namespace}.${body.owner}", body.parameters.size)
    drop(BRIDGEABLE_BASE, bridge, winrt = false)
    before.getOrPut(mint.start) { mutableListOf() } += regionOpen("$pad    ", bridge)
    after.getOrPut(mint.end - 1) { mutableListOf() } += "$pad    $REGION_CLOSE"
  }

  /** The types whose coroutine scope, or `IAsyncDisposable`, only their gated members need. */
  private val windowsScopes: MutableSet<Body> = mutableSetOf()

  /**
   * ADR-159's scope (`_scopeHandle`, `GetOrCreateScope`, `DisposeAsync` and `IAsyncDisposable`)
   * exists because a member collects or awaits on it. When every such member in the owner's
   * hierarchy is gated, a producer without them renders no scope at all, so it is gated too, for
   * the owner and every type below it. The other way around (a base whose async members are all
   * Windows-only, over a subclass with one of its own on every platform) keeps the base's scope on
   * every branch: a second producer would own it one level down, which no gate can express.
   */
  private fun gateScopes() {
    val owners: Map<Body, Body> = types.values.mapNotNull { body ->
      val owner: Body = chain(body).firstOrNull { base -> base.declares(SCOPE_FACTORY) }
        ?: return@mapNotNull null
      body to owner
    }.toMap()
    val onTheFloor: Set<Body> = owners.filterKeys { body ->
      body.members.any { chunk -> !chunk.gated && references(chunk, SCOPE_CALL) }
    }.values.toSet()
    owners.filterValues { owner -> owner !in onTheFloor }.keys.forEach { body ->
      body.members.filter { chunk -> chunk.name in SCOPE_MEMBERS }
        .forEach { chunk -> chunk.gated = true }
      windowsScopes += body
    }
    windowsScopes += types.values.filter { body -> body.isInterface && !asyncOnTheFloor(body) }
  }

  /** Whether an interface declares or inherits an async member that is not gated. */
  private fun asyncOnTheFloor(body: Body): Boolean {
    val declares: Boolean = body.members
      .any { chunk -> !chunk.gated && ASYNC_MEMBER.containsMatchIn(lines[chunk.head]) }
    if (declares) return true
    return body.bases.filterNot { base -> base.substringBefore('<') in RUNTIME_INTERFACES }
      // An interface of another package is not in this file to ask, so its answer is yes.
      .any { base -> resolve(body, base)?.let(::asyncOnTheFloor) ?: true }
  }

  /** `Dispose()` stays on every branch without the line that releases a Windows-only scope. */
  private fun wrapScopeRelease(body: Body) {
    body.members.filterNot { chunk -> chunk.gated }
      .flatMap { chunk -> chunk.start until chunk.end }
      .filter { index -> SCOPE_RELEASE in code[index] }
      .forEach { index ->
        val pad: String = " ".repeat(indentOf(lines[index]))
        before.getOrPut(index) { mutableListOf() } +=
          regionOpen(pad, "member:${body.owner}.Dispose.scope", winrt = true)
        after.getOrPut(index) { mutableListOf() } += "$pad$REGION_CLOSE"
      }
  }

  /** Every type body [gather] read, by its C# name and generic arity. */
  private val types: Map<String, Body> by lazy {
    bodies.filter { body -> body.head != null && !isExtensionHead(lines[body.head]) }
      .associateBy { body -> "${body.namespace}.${body.owner}`${body.parameters.size}" }
  }

  /** [body] and the bases above it that this file declares, nearest first. */
  private fun chain(body: Body): Sequence<Body> =
    generateSequence(body) { type -> type.bases.firstOrNull()?.let { base -> resolve(type, base) } }

  /** The type [spelled] names in [body]'s base list, looked up as C# does: innermost scope first. */
  private fun resolve(body: Body, spelled: String): Body? {
    val name: String = spelled.substringBefore('<').trim()
    val arity: Int = typeArguments(spelled).size
    if (name.startsWith("global::")) return types["${name.removePrefix("global::")}`$arity"]
    val enclosing: String = "${body.namespace}.${body.owner}".substringBeforeLast('.')
    return generateSequence(enclosing) { scope ->
      scope.substringBeforeLast('.', "").ifEmpty { null }
    }.firstNotNullOfOrNull { scope -> types["$scope.$name`$arity"] }
  }

  /**
   * The `else` arm of a gated `override`: the abstract member it implements is on every branch, so
   * a concrete type without it is CS0534 there. The arm restates the base's own signature and
   * throws; null where no ungated abstract member is left unimplemented.
   */
  private fun floorOverride(chunk: Chunk, body: Body): String? {
    if (" override " !in lines[chunk.head] || isExtern(chunk)) return null
    val overridden: List<String> = parameterTypes(chunk)
    var derived: Body = body
    var arguments: Map<String, String> = emptyMap()
    while (true) {
      val spelled: String = derived.bases.firstOrNull() ?: return null
      val base: Body = resolve(derived, spelled) ?: return null
      arguments = base.parameters
        .zip(typeArguments(spelled).map { argument -> argument.substituted(arguments) }).toMap()
      val declared: Chunk? = base.members.firstOrNull { member ->
        !member.gated && member.name == chunk.name && !isExtern(member) &&
          parameterTypes(member).map { type -> type.substituted(arguments) } == overridden
      }
      if (declared != null) return throwingOverride(declared, arguments)
      derived = base
    }
  }

  private fun throwingOverride(declared: Chunk, arguments: Map<String, String>): String? {
    val head: String = lines[declared.head]
    if (" abstract " !in head) return null
    val throws = "=> throw new global::System.PlatformNotSupportedException(" +
      "\"${declared.name} crosses a Windows Runtime type: call it from a project that targets " +
      "Windows.\");"
    val signature: String = head.trimEnd().removeSuffix(";").substringBefore(" where ")
      .replace(" override ", " ").replace(" abstract ", " override ").substituted(arguments)
    if ('(' in signature) return "$signature $throws"
    return signature.replace("get;", "get $throws").replace("set;", "set $throws")
  }

  /** The C# types of a member's parameters, their names and default values left out. */
  private fun parameterTypes(chunk: Chunk): List<String> {
    val head: String = code[chunk.head].substringBefore(" where ").substringAfter(chunk.name, "")
    if ('(' !in head) return emptyList()
    return head.substringAfter('(').substringBeforeLast(')').splitTopLevel()
      .map { parameter -> parameter.substringBefore(" = ").trim().substringBeforeLast(' ') }
  }

  private fun String.substituted(arguments: Map<String, String>): String =
    arguments.entries.fold(this) { text, (parameter, argument) ->
      text.replace(Regex("(?<![\\w.])${Regex.escape(parameter)}(?!\\w)"), Regex.escapeReplacement(argument))
    }

  private class Chunk(val start: Int, val end: Int, val head: Int, val name: String) {
    var gated: Boolean = false
  }

  private class Body(
    val members: List<Chunk>,
    val indent: Int,
    val owner: String?,
    val namespace: String,
    /** The line declaring the owning type, null at namespace level. */
    val head: Int?,
    declaration: String?,
  ) {
    val type: String? = owner?.substringAfterLast('.')

    private val signature: String = declaration.orEmpty().substringBefore(" where ")

    val isInterface: Boolean = " interface " in signature

    /** The owning type's own type parameters. */
    val parameters: List<String> = typeArguments(signature.substringBefore(" : "))

    /** The owning type's base list: its base class first, when it has one. */
    val bases: List<String> = signature.substringAfter(" : ", "").splitTopLevel()

    fun declares(name: String): Boolean = members.any { chunk -> chunk.name == name }
  }

  /**
   * The gated members a call by name reaches. A gated overload beside an ungated one of the same
   * name (`Open(MediaSource)` beside `Open(string)`) is left out: a call by name alone cannot say
   * which it reaches, and a call that does reach the gated one passes a WinRT value, which gates
   * the caller on its own.
   */
  private fun List<Chunk>.reachable(): List<Chunk> = filter { chunk ->
    chunk.gated && none { other -> !other.gated && other.name == chunk.name }
  }

  /**
   * A member of one type calling a gated member of another (`Owner.Member(`) cannot compile
   * without it either: gates those too, then each type's own dependents again, to a fixpoint.
   */
  private fun gateAcrossTypes() {
    var changed = true
    while (changed) {
      changed = false
      val gated: List<Regex> = gatedReferences()
      bodies.forEach { body ->
        body.members.filterNot { it.gated }.forEach { chunk ->
          if (gated.any { pattern -> references(chunk, pattern) }) {
            chunk.gated = true
            changed = true
          }
        }
        if (changed) gateDependents(body.members, body.type)
      }
    }
  }

  /**
   * No `[DllImport]` may sit in a generic type (CS7042), so a generic class's, and an interface
   * wrapper's, sit on an `XNative` carrier beside it and the type forwards to each. The import
   * gates with its last ungated caller, as one beside its callers does ([gateDependents]).
   */
  private fun gateCarriers() {
    val windowsOnly = BooleanArray(lines.size) { index -> covered[index] }
    bodies.flatMap { body -> body.members }.filter { chunk -> chunk.gated }
      .forEach { chunk -> windowsOnly.fill(true, chunk.start, chunk.end) }
    bodies.forEach { body ->
      val type: String = body.type ?: return@forEach
      body.members.filter { chunk -> isExtern(chunk) && !chunk.gated }.forEach { chunk ->
        val call = Regex("(?<!\\w)${Regex.escape(type)}\\.${Regex.escape(chunk.name)}\\(")
        val calls: List<Int> = code.indices.filter { index -> call.containsMatchIn(code[index]) }
        chunk.gated = calls.isNotEmpty() && calls.all { index -> windowsOnly[index] }
      }
    }
  }

  /** `Owner.Member` for every gated member, as a reference pattern. */
  private fun gatedReferences(): List<Regex> = bodies.flatMap { body ->
    val type: String = body.type ?: return@flatMap emptyList()
    body.members.reachable().filter { it.name != type && !it.name.startsWith("extension(") }
      // A generic owner is called with its type arguments (`BridgeState<T>.Create(`).
      .map { chunk ->
        val owner: String = Regex.escape(type) + "(?:<[^()]*?>)?\\."
        Regex("(?<!\\w)" + owner + Regex.escape(chunk.name) + "(?!\\w)")
      }
  }

  /**
   * ADR-246 rule (a) beyond members: a keyed region (a statement-level helper entry such as an
   * interface's `NugetBridge.HandleFor` arm) that calls a gated member gains the `winrt` tag, and
   * so does every other region under the same key, which names the same generated thing. When
   * that leaves no interface bridge ungated, the bridge machinery they all share (the
   * `helper:...CirBridgeHelper` region and the `.bridge` arms whose `else` arms take over) is
   * tagged too, as a second producer without any bridge would gate it under rule (b).
   */
  private fun tagDependentRegions() {
    val qualified: List<Regex> = gatedReferences()
    // Each call from inside an ungated member's statement-level region tags that region.
    val keys: MutableSet<String> = bodies.flatMap { body ->
      val siblings: List<Regex> = body.members
        .reachable().filter { it.name != body.type }
        .map { chunk -> siblingReference(chunk.name) }
      body.members.filterNot { it.gated }.flatMap { chunk ->
        (chunk.start until chunk.end).mapNotNull { index ->
          val region: KeyedRegion = statementRegion(chunk, index) ?: return@mapNotNull null
          val line: String = lines[index]
          val calls: Boolean = (qualified + siblings).any { it.containsMatchIn(code[index]) }
          region.key.takeIf { calls && !covered[index] && !isDoc(line) }
        }
      }
    }.toMutableSet()
    // A statement-level region that names a WinRT type itself.
    keys += bodies.flatMap { body ->
      body.members.filterNot { it.gated }.flatMap { chunk ->
        (chunk.start until chunk.end).mapNotNull { index ->
          statementRegion(chunk, index)?.key?.takeIf { mentions(index, index + 1) }
        }
      }
    }
    val bridges: List<KeyedRegion> = regions.filter { it.key.startsWith(BRIDGE_KEY) }
    // A bridge no `HandleFor` arm calls (a generic interface's, reached through `HandleOf<T>`) is
    // gated once every member it declares is; its `[DllImport]` is called from another type.
    val members: List<Chunk> = bodies.flatMap { body -> body.members }
    bridges.filter { region ->
      val inside: List<Chunk> = members
        .filter { chunk -> chunk.start > region.open && chunk.end <= region.close }
        .filterNot { chunk -> isExtern(chunk) }
      inside.isNotEmpty() && inside.all { chunk -> chunk.gated }
    }.forEach { region -> keys += region.key }
    // A `winrt` bridge with an `else` arm is a bridge on the floor too, over the shared members.
    if (bridges.isNotEmpty() && bridges.all { (it.key in keys || it.winrt) && !it.fallback }) {
      keys += regions.map { it.key }
        .filter { key -> key.endsWith(BRIDGE_HELPER_KEY) || key.endsWith(BRIDGE_ARM_SUFFIX) }
      // `NugetHotFlowNative` sits in the bridge machinery, and a consumer's `Create` mints there.
      keys += HOT_FLOW_CREATE_KEYS
    }
    // ADR-245 decision 9: a struct mints and reads its bytes through the bytes machinery. When
    // nothing outside a `winrt` region uses it, it is Windows-only too, so the floor of a module
    // whose only bytes are a struct's is the floor of the same module without the struct.
    val bytes: Set<String> = regions.map { it.key }.filter { key -> key.isBytesKey() }.toSet()
    if (bytes.isNotEmpty() && !usesOnTheFloor(keys + bytes, BYTES_USE)) keys += bytes
    // ADR-245 decision 10 (#635 review 6): a delegate rides the lambda wrappers and the managed
    // lambda adapters. When nothing outside a `winrt` region uses them, they are Windows-only
    // too, by the same rule.
    val lambdas: Set<String> = regions.map { it.key }.filter { key -> key.isLambdaKey() }.toSet()
    if (lambdas.isNotEmpty() && !usesOnTheFloor(keys + lambdas, LAMBDA_USE)) keys += lambdas
    regions.filter { region -> !region.winrt && region.key in keys }.forEach { region ->
      replaced[region.open] = lines[region.open].replaceFirst(
        "$REGION_OPEN ",
        "$REGION_OPEN $REGION_WINRT_TAG ",
      )
    }
  }

  /**
   * Whether a generated declaration the floor compiles uses what [use] finds: outside every
   * gated member, every `winrt` region, and every region under [windowsOnly]. The shared helpers
   * are not asked: they carry their own `byte[]` buffers (`KotlinTypeName`), and each one that
   * reads bytes for a declaration's sake is there because that declaration names them. The lambda
   * machinery is asked the same way: its helpers name each other. The interface bridges are asked:
   * only a slot of theirs names the wrapper of a lambda that slot takes.
   */
  private fun usesOnTheFloor(windowsOnly: Set<String>, use: Regex): Boolean {
    val gated = BooleanArray(lines.size) { index -> covered[index] }
    fun gate(from: Int, until: Int) = (from until until).forEach { index -> gated[index] = true }
    bodies.flatMap { body -> body.members }.filter { it.gated }.forEach { gate(it.start, it.end) }
    fun helper(key: String): Boolean = key.startsWith(HELPER_KEY) && !key.isBridgeKey()
    regions.filter { it.winrt || it.key in windowsOnly || helper(it.key) }
      .forEach { gate(it.open, it.close + 1) }
    return lines.indices.any { index ->
      val line: String = lines[index]
      !gated[index] && !isDoc(line) && !isMarker(line) && use.containsMatchIn(code[index])
    }
  }

  private class KeyedRegion(
    val open: Int,
    val close: Int,
    val key: String,
    val winrt: Boolean,
    /** An `else` arm follows: what the floor compiles in this region's place. */
    val fallback: Boolean,
  )

  /** Every `#region knnuget [winrt] <key>` with its close, `else` arms left out. */
  private fun keyedRegions(): List<KeyedRegion> {
    val result = mutableListOf<KeyedRegion>()
    val stack = ArrayDeque<Pair<Int, List<String>>>()
    lines.forEachIndexed { index, line ->
      val text: String = line.trim()
      when {
        text.startsWith("$REGION_OPEN ") || text == REGION_ELSE ->
          stack.addLast(index to text.removePrefix(REGION_OPEN).trim().split(Regex("\\s+")))

        text == REGION_CLOSE -> {
          val (open: Int, words: List<String>) = stack.removeLastOrNull() ?: return@forEachIndexed
          val winrt: Boolean = words.firstOrNull() == REGION_WINRT_TAG
          val key: String? = words.drop(if (winrt) 1 else 0).firstOrNull { !it.startsWith("abi:") }
          val fallback: Boolean = lines.getOrNull(index + 1)?.trim() == REGION_ELSE
          if (key != null && key != "else") {
            result += KeyedRegion(open, index, key, winrt, fallback)
          }
        }
      }
    }
    return result
  }

  private fun body(
    start: Int,
    end: Int,
    indent: Int,
    owner: String?,
    namespace: String,
    typeHead: Int? = null,
  ) {
    // A chunk already inside a `winrt` region is gated as it stands.
    val chunks: List<Chunk> = chunks(start, end, indent).filterNot { chunk -> covered[chunk.head] }
    val members: List<Chunk> = chunks.filter { chunk ->
      val open: Int? = (chunk.head until chunk.end)
        .firstOrNull { index -> indentOf(lines[index]) == indent && lines[index].trim() == "{" }
      // An extension block over a non-WinRT receiver is a body of its own: its members gate one
      // by one. Over a WinRT receiver it gates whole (see [wrap]).
      val head: String = lines[chunk.head]
      val declaresBody: Boolean = isTypeHead(head) || isExtensionHead(head)
      val type: Boolean = declaresBody && open != null && !mentions(chunk.head, chunk.head + 1)
      if (type) {
        val name: String = if (isExtensionHead(head)) chunk.name else typeName(head)
        val nested: String = owner?.let { "$it.$name" } ?: name
        val first: Int = requireNotNull(open) + 1
        // A carrier's hoisted imports sit one level further in than a member does.
        val inner: Int = (first until chunk.end - 1)
          .firstOrNull { index -> lines[index].isNotBlank() }
          ?.let { index -> indentOf(lines[index]) } ?: 0
        val level: Int = maxOf(indent + INDENT_STEP, inner)
        body(first, chunk.end - 1, level, nested, namespace, chunk.head)
      }
      !type
    }
    // A line inside a statement-level keyed region (a `CollectionReaders` row over a WinRT element)
    // tags that region ([tagDependentRegions]), not the member: the floor keeps the helper.
    members.forEach { chunk ->
      chunk.gated = (chunk.start until chunk.end).any { index ->
        statementRegion(chunk, index) == null && mentions(index, index + 1)
      }
    }
    gateDependents(members, owner?.substringAfterLast('.'))
    bodies += Body(members, indent, owner, namespace, typeHead, typeHead?.let { code[it] })
  }

  /**
   * Gates, to a fixpoint, every sibling that calls a gated member (it would not compile without
   * it) and every `[DllImport]` that only gated members call (it is Windows-only ABI). A
   * constructor's name is its type's, which every `nameof(Type)` names, so it never propagates.
   */
  private fun gateDependents(members: List<Chunk>, type: String?) {
    var changed = true
    while (changed) {
      changed = false
      members.filterNot { it.gated }.forEach { chunk ->
        val calls: Boolean = members.reachable().any { other ->
          other !== chunk && other.name != type && references(chunk, other.name)
        }
        val callers: List<Chunk> =
          members.filter { other -> other !== chunk && references(other, chunk.name) }
        val onlyGatedCall: Boolean = callers.isNotEmpty() && callers.all { it.gated }
        val externOnlyForGated: Boolean = (isExtern(chunk) || isForward(chunk)) && onlyGatedCall
        if (calls || externOnlyForGated) {
          chunk.gated = true
          changed = true
        }
      }
    }
  }

  private fun references(chunk: Chunk, name: String): Boolean =
    name.isNotEmpty() && references(chunk, siblingReference(name))

  /**
   * [name] read as a member of the type it sits in. A generated body names BCL types unqualified,
   * and a member may be called the same (`fun exception(): MediaSource` beside every
   * `catch (Exception)`, `val action` beside an `Action<int>` parameter), so a name in a type
   * position is no reference.
   */
  private fun siblingReference(name: String): Regex =
    Regex("(?<![\\w.<])$NOT_AFTER_TYPE_WORD" + Regex.escape(name) + "(?!\\w)$NOT_A_TYPE")

  /**
   * Whether [chunk] calls [pattern] outside its statement-level regions. A call inside one (an
   * interface's `HandleFor` arm) gates that region, not the member ([tagDependentRegions]).
   */
  private fun references(chunk: Chunk, pattern: Regex): Boolean =
    (chunk.start until chunk.end).any { index ->
      val line: String = code[index]
      // The head declares the chunk's own name; only what follows it (parameters) can call.
      val read: String = if (index == chunk.head) line.substringAfter(chunk.name, "") else line
      val inCode: Boolean = !covered[index] && !isDoc(line)
      inCode && statementRegion(chunk, index) == null && pattern.containsMatchIn(read)
    }

  /** The innermost keyed region inside [chunk] that holds line [index], if any. */
  private fun statementRegion(chunk: Chunk, index: Int): KeyedRegion? = containing[index]
    .firstOrNull { region -> region.open > chunk.start && region.close < chunk.end }

  /** For each line, the keyed regions strictly around it, innermost first. */
  private val containing: Array<List<KeyedRegion>> by lazy {
    val result: Array<MutableList<KeyedRegion>> = Array(lines.size) { mutableListOf() }
    regions.forEach { region ->
      (region.open + 1 until region.close).forEach { index -> result[index] += region }
    }
    Array(lines.size) { index -> result[index].sortedBy { region -> region.close - region.open } }
  }

  private fun wrap(chunk: Chunk, body: Body) {
    val indent: Int = body.indent
    val pad: String = " ".repeat(indent)
    val key = "member:${body.owner ?: rootNamespace}.${chunk.name}"
    before.getOrPut(chunk.start) { mutableListOf() }.add(0, regionOpen(pad, key, winrt = true))
    val head: String = lines[chunk.head]
    // An `extension(...)` block takes no attribute (CS7014): each member inside it does.
    val experimental: List<Pair<Int, Int>> = when {
      isExtern(chunk) || patterns.none { it.containsMatchIn(code[chunk.head]) } ->
        emptyList()
      !isExtensionHead(head) -> listOf(chunk.head to indent)
      else -> {
        val open: Int = (chunk.head until chunk.end)
          .first { index -> indentOf(lines[index]) == indent && lines[index].trim() == "{" }
        chunks(open + 1, chunk.end - 1, indent + INDENT_STEP)
          .filterNot { inner -> isExtern(inner) }
          .map { inner -> inner.head to indent + INDENT_STEP }
      }
    }
    experimental.forEach { (line, at) ->
      before.getOrPut(line) { mutableListOf() } +=
        "${" ".repeat(at)}${KotlinWinRTContract.EXPERIMENTAL_ATTRIBUTE}"
    }
    val closing: MutableList<String> = after.getOrPut(chunk.end - 1) { mutableListOf() }
    closing += "$pad$REGION_CLOSE"
    val arm: String = floorOverride(chunk, body) ?: return
    closing += listOf("$pad$REGION_ELSE", arm, "$pad$REGION_CLOSE")
  }

  private fun isExtensionHead(line: String): Boolean = line.trimStart().startsWith("extension(")

  /**
   * The members of a type body at [indent]: each a run of lines starting at that indentation,
   * ending after a `}` that closes a `{` it opened at that indentation, after a `;` (or a one-line
   * `{ get; }` body) at that indentation, or before a blank line or a marker line at or outside it.
   */
  private fun chunks(start: Int, end: Int, indent: Int): List<Chunk> {
    val chunks = mutableListOf<Chunk>()
    var index: Int = start
    while (index < end) {
      val line: String = lines[index]
      if (line.isBlank() || isMarker(line) || indentOf(line) != indent) {
        index++
        continue
      }
      val first: Int = index
      var open = false
      while (index < end) {
        val text: String = lines[index].trim()
        val level: Boolean = indentOf(lines[index]) == indent
        val outsideMarker: Boolean = isMarker(lines[index]) && indentOf(lines[index]) <= indent
        val separator: Boolean = text.isEmpty() || outsideMarker
        if (!open && index > first && separator) break
        val attribute: Boolean = text.startsWith("[") || text.startsWith("///")
        val endsMember: Boolean = text.endsWith(";") || oneLineBody(text)
        index++
        if (level && text == "{") open = true
        else if (level && open && text.startsWith("}")) break
        else if (level && !open && !attribute && endsMember) break
      }
      val head: Int = (first until index).firstOrNull { line ->
        val text: String = lines[line].trim()
        !text.startsWith("[") && !text.startsWith("///")
      } ?: first
      chunks += Chunk(first, index, head, memberName(lines[head]))
    }
    return chunks
  }

  private fun oneLineBody(text: String): Boolean = text.endsWith("}") && "{" in text

  private fun isExtern(chunk: Chunk): Boolean = " extern " in lines[chunk.head]

  /** A one-line forward to the import of the same name on a carrier ([gateCarriers]). */
  private fun isForward(chunk: Chunk): Boolean =
    Regex("""=> \w+\.${Regex.escape(chunk.name)}\(""").containsMatchIn(code[chunk.head])

  // A marker line is no code: a keyed region's key may spell a WinRT type
  // (`helper:collection.<T>`).
  private fun mentions(start: Int, end: Int): Boolean = (start until end).any { index ->
    val line: String = lines[index]
    val inCode: Boolean = !covered[index] && !isDoc(line) && !isMarker(line)
    val read: String = code[index]
    val namesWinRT: Boolean = "NugetWinRT." in read || patterns.any { it.containsMatchIn(read) }
    inCode && namesWinRT
  }

  private fun isDoc(line: String): Boolean = line.trimStart().startsWith("///")

  private fun isMarker(line: String): Boolean {
    val text: String = line.trim()
    return text.startsWith("$REGION_OPEN ") || text == REGION_ELSE || text == REGION_CLOSE
  }

  private fun isTypeHead(line: String): Boolean =
    TYPE_KEYWORDS.containsMatchIn(line.substringBefore('(').substringBefore(" where "))

  private fun typeName(line: String): String {
    val declared: String = line.substringBefore('(').substringBefore(':').trim()
    return declared.substringAfter(TYPE_KEYWORDS.findAll(declared).last().value).trim()
      .substringBefore('<').trim()
  }

  /** The identifier a member declares: before its parameter list, else its last word. */
  private fun memberName(line: String): String {
    // A type's last word is its last base or constraint (`class Bowl<T> : ... where T : IBuffer`).
    if (isTypeHead(line)) return typeName(line)
    // `extension(global::A.B receiver)` is named for its receiver type, one block per receiver.
    if (isExtensionHead(line)) {
      val receiver: String = line.substringAfter("extension(").substringBeforeLast(')')
        .trim().substringBeforeLast(' ').removePrefix("global::").replace(" ", "")
      return "extension($receiver)"
    }
    val signature: String = line.substringBefore('(').substringBefore("=>")
      .substringBefore(" = ").substringBefore('{').substringBefore(';').trim()
    val withoutGenerics: String = signature.replace(Regex("<[^<>]*(<[^<>]*>[^<>]*)*>"), "")
    return IDENTIFIER.findAll(withoutGenerics).lastOrNull()?.value?.removePrefix("@").orEmpty()
  }

  private fun indentOf(line: String): Int = line.length - line.trimStart(' ').length

  private fun coveredLines(): BooleanArray {
    val result = BooleanArray(lines.size)
    val stack = ArrayDeque<Boolean>()
    lines.forEachIndexed { index, line ->
      val text: String = line.trim()
      when {
        text.startsWith("$REGION_OPEN ") || text == REGION_ELSE -> {
          val winrt: Boolean = text.removePrefix(REGION_OPEN).trim()
            .split(Regex("\\s+")).firstOrNull() == REGION_WINRT_TAG
          stack.addLast(winrt || stack.lastOrNull() == true)
          result[index] = stack.last()
        }

        text == REGION_CLOSE -> {
          result[index] = stack.lastOrNull() == true
          stack.removeLastOrNull()
        }

        else -> result[index] = stack.lastOrNull() == true
      }
    }
    return result
  }

  /** Each `namespace X` block's name and body, the body as a half-open line range. */
  private fun namespaceBodies(): List<Pair<String, Pair<Int, Int>>> =
    lines.indices.filter { index -> lines[index].startsWith("namespace ") }.mapNotNull { index ->
      val open: Int = index + 1
      if (lines.getOrNull(open) != "{") return@mapNotNull null
      val close: Int = namespaceClose(lines, open) ?: return@mapNotNull null
      lines[index].removePrefix("namespace ").trim() to (open + 1 to close)
    }

  /** `#pragma warning disable` for the file, in a `winrt` region right after the usings. */
  private fun pragma() {
    val usings: Int = lines.indexOfFirst { it.trim() == "$REGION_OPEN helper:usings" }
    if (usings < 0) return
    var depth = 0
    val close: Int = (usings until lines.size).first { index ->
      val text: String = lines[index].trim()
      if (text.startsWith("$REGION_OPEN ")) depth++
      if (text == REGION_CLOSE) depth--
      depth == 0
    }
    after.getOrPut(close) { mutableListOf() } += listOf(
      "",
      regionOpen("", PRAGMA_KEY, winrt = true),
      "#pragma warning disable ${KotlinWinRTContract.EXPERIMENTAL_ID}",
      REGION_CLOSE,
    )
  }

  private fun text(): String = buildList {
    lines.forEachIndexed { index, line ->
      before[index]?.let(::addAll)
      add(replaced[index] ?: line)
      after[index]?.let(::addAll)
    }
  }.joinToString("\n")

  /**
   * The obsolete warnings off inside every outermost `winrt` region and back on at its close.
   * CsWinRT marks a deprecated SDK type `[Obsolete]`, and a member of any kind may name one:
   * that is the author's choice, made in Kotlin, and the consumer's own use still warns in their
   * code. Every WinRT spelling sits in a `winrt` region, so nothing outside one loses a warning
   * (#635 review 7): an ordinary member over an obsolete managed type keeps its own.
   */
  private fun String.withObsoleteScoped(): String = buildList {
    val open: ArrayDeque<Boolean> = ArrayDeque()
    this@withObsoleteScoped.split('\n').forEach { line ->
      val text: String = line.trim()
      val indent: String = line.takeWhile { it == ' ' }
      val outermost: Boolean = open.none { it }
      when {
        text.startsWith("$REGION_OPEN ") || text == REGION_ELSE -> {
          val winrt: Boolean = text.startsWith("$REGION_OPEN $REGION_WINRT_TAG ") &&
            !text.endsWith(" $PRAGMA_KEY")
          open.addLast(winrt)
          add(line)
          if (winrt && outermost) add("$indent#pragma warning disable $OBSOLETE_WARNINGS")
        }

        text == REGION_CLOSE -> {
          val winrt: Boolean = open.removeLastOrNull() == true
          if (winrt && open.none { it }) add("$indent#pragma warning restore $OBSOLETE_WARNINGS")
          add(line)
        }

        else -> add(line)
      }
    }
  }.joinToString("\n")

  /** The `NugetWinRT` helper, in a `winrt` region at the end of the root namespace. */
  private fun String.withHelper(): String {
    val rendered: List<String> = split('\n')
    val namespace: Int = rendered.indexOf("namespace $rootNamespace")
    if (namespace < 0) return this
    val close: Int = namespaceClose(rendered, namespace + 1) ?: return this
    val helper: List<String> = listOf(
      "",
      regionOpen("    ", "helper:NugetWinRT", winrt = true),
    ) + csharpWinRTHelper() + "    $REGION_CLOSE"
    return (rendered.subList(0, close) + helper + rendered.subList(close, rendered.size))
      .joinToString("\n")
  }
}

/**
 * The `}` that closes the namespace opened at [open]: the one right before its `namespace:`
 * region's close. The root namespace's handle helpers render at column 0, so the first bare `}`
 * is not it.
 */
private fun namespaceClose(lines: List<String>, open: Int): Int? =
  (open + 1 until lines.size - 1).firstOrNull { index ->
    lines[index] == "}" && lines[index + 1] == REGION_CLOSE
  }
