package io.github.xxfast.kotlin.native.nuget

import kotlin.metadata.KmAnnotationArgument
import kotlin.metadata.KmClass
import kotlinx.metadata.klib.KlibModuleMetadata
import kotlinx.metadata.klib.annotations
import kotlinx.metadata.klib.compileTimeValue
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import java.io.File
import java.util.zip.ZipFile

/**
 * Writes the `nuget.winrtNames` table (ADR-245 decision 1) from the klib metadata of each
 * `kotlin-winrt` klib. Runs only in [NugetExtractWinRTNamesTask]'s isolated worker classloader,
 * the one place `kotlinx-metadata-klib` is on the classpath.
 *
 * The format, which the processor's `parseWinRTNames` reads (`KotlinWinRTContract`):
 *
 * - UTF-8, LF. Line 1 is [WINRT_NAMES_HEADER].
 * - Then one `<Kotlin FQN>\t<KIND>\t<WinRT name>` per line, sorted by Kotlin FQN, for each class
 *   carrying both `@WindowsRuntimeType` and a companion `TYPE_NAME` constant.
 * - `KIND` is the `guidSignature` prefix: `rc(` `RUNTIME_CLASS`, `enum(` `ENUM`, `struct(`
 *   `STRUCT`, `delegate(` `DELEGATE`, `{` `INTERFACE`. A signature of any other shape is left out.
 * - A row the consumer's C# projection cannot name carries a fourth field, the reason token
 *   (review of #632), whatever its kind. `ACTIVATION`: an interface a runtime class names as its
 *   statics or factory interface, which CsWinRT may make internal (`IAppInfoStatics` on 26100).
 *   `ABSENT`: a `Windows.*` type not public in both pinned C# references
 *   ([WINRT_PUBLIC_TYPES_RESOURCE]). A row with both reasons is `ACTIVATION`.
 */
public abstract class WinRTNamesAction : WorkAction<WinRTNamesAction.Parameters> {
  public interface Parameters : WorkParameters {
    public val klibs: ConfigurableFileCollection
    public val namesFile: RegularFileProperty
  }

  override fun execute() {
    val read: MutableList<Pair<File, WinRTNameRow>> = mutableListOf()
    val activation: MutableSet<String> = mutableSetOf()
    // By whole path, so two klibs sharing a file name still read in one order on every machine.
    parameters.klibs.files.sortedBy { it.invariantSeparatorsPath }.forEach { klib ->
      val classes: List<KmClass> = classesOf(klib)
      rowsOf(classes).forEach { row -> read += klib to row }
      activation += activationInterfacesOf(classes)
    }
    val output: File = parameters.namesFile.get().asFile
    output.parentFile.mkdirs()
    output.writeText(
      winrtNameTable(
        read,
        hidden = winrtHiddenReasons(
          names = read.map { (_, row) -> row.second.second },
          activation = activation,
          publicTypes = winrtPublicTypes(),
        ),
      ),
      Charsets.UTF_8,
    )
  }

  /**
   * The WinRT names a runtime class activates through: every String constant of its nested
   * `StaticInterfaces` object, and its `ActivationFactory`'s `FACTORY_INTERFACE`. kotlin-winrt
   * names no other activation interface by name (a composable factory only by IID).
   */
  private fun activationInterfacesOf(classes: List<KmClass>): Set<String> =
    classes.flatMap { holder ->
      val constants: List<String> = when (holder.name.substringAfterLast('.')) {
        STATIC_INTERFACES -> holder.properties.map { it.name }
        ACTIVATION_FACTORY -> listOf(FACTORY_INTERFACE)
        else -> return@flatMap emptyList()
      }
      holder.properties.filter { it.name in constants }.mapNotNull { property ->
        (property.compileTimeValue as? KmAnnotationArgument.StringValue)?.value
      }
    }.toSet()

  private fun classesOf(klib: File): List<KmClass> =
    try {
      read(klib)
    } catch (failure: Exception) {
      throw GradleException(
        "[nuget] ${NugetTaskNames.EXTRACT_WINRT_NAMES} could not read the klib metadata of " +
          "'${klib.name}' with kotlinx-metadata-klib " +
          "$WINRT_NAMES_READER_VERSION (ADR-245 decision " +
          "1). A kotlin-winrt projection built by a newer Kotlin may need a newer reader: " +
          "${failure.message}",
        failure,
      )
    }

  private fun rowsOf(classes: List<KmClass>): List<WinRTNameRow> {
    val byName: Map<String, KmClass> = classes.associateBy { it.name }
    return classes.mapNotNull { type ->
      val signature: String = type.annotations
        .firstOrNull { it.className == WINDOWS_RUNTIME_TYPE }
        ?.arguments?.get("guidSignature")
        ?.let { it as? KmAnnotationArgument.StringValue }?.value
        ?: return@mapNotNull null
      val kind: String = kindOf(signature) ?: return@mapNotNull null
      val companion: KmClass = type.companionObject?.let { byName["${type.name}.$it"] }
        ?: return@mapNotNull null
      val name: String = companion.properties.firstOrNull { it.name == TYPE_NAME }
        ?.compileTimeValue
        ?.let { it as? KmAnnotationArgument.StringValue }?.value
        ?: return@mapNotNull null
      type.name.replace('/', '.') to (kind to name)
    }
  }

  private fun kindOf(signature: String): String? = when {
    signature.startsWith("rc(") -> "RUNTIME_CLASS"
    signature.startsWith("enum(") -> "ENUM"
    signature.startsWith("struct(") -> "STRUCT"
    signature.startsWith("delegate(") -> "DELEGATE"
    signature.startsWith("{") -> "INTERFACE"
    else -> null
  }

  /** Every class in a packed (`.klib`) or unpacked klib. */
  private fun read(klib: File): List<KmClass> {
    val provider: KlibModuleMetadata.MetadataLibraryProvider =
      if (klib.isDirectory) DirectoryProvider(klib) else ZipProvider(klib)
    return try {
      KlibModuleMetadata.read(provider).fragments.flatMap { it.classes }
    } finally {
      (provider as? AutoCloseable)?.close()
    }
  }

  private class DirectoryProvider(klib: File) : KlibModuleMetadata.MetadataLibraryProvider {
    private val root: File = klibModuleRoot(klib)

    override val moduleHeaderData: ByteArray get() = File(root, "module").readBytes()

    override fun packageMetadataParts(fqName: String): Set<String> =
      File(root, "package_$fqName").listFiles()?.map { it.name.removeSuffix(".knm") }?.toSet()
        ?: emptySet()

    override fun packageMetadata(fqName: String, partName: String): ByteArray =
      File(root, "package_$fqName/$partName.knm").readBytes()
  }

  private class ZipProvider(klib: File) :
    KlibModuleMetadata.MetadataLibraryProvider,
    AutoCloseable {
    private val zip = ZipFile(klib)

    private val root: String = zip.entries().asSequence().map { it.name }
      .firstOrNull { it.endsWith(KLIB_MODULE) }?.removeSuffix("module")
      ?: throw GradleException("[nuget] '${klib.name}' has no linkdata/module entry")

    override val moduleHeaderData: ByteArray get() = bytes("${root}module")

    /** `package_<fqName>/<part>.knm`, grouped by package once. */
    private val parts: Map<String, Set<String>> = zip.entries().asSequence().map { it.name }
      .filter { it.startsWith("${root}package_") && it.endsWith(".knm") }
      .map { it.removePrefix("${root}package_").removeSuffix(".knm") }
      .groupBy({ it.substringBefore('/') }, { it.substringAfter('/') })
      .mapValues { (_, names) -> names.toSet() }

    override fun packageMetadataParts(fqName: String): Set<String> = parts[fqName].orEmpty()

    override fun packageMetadata(fqName: String, partName: String): ByteArray =
      bytes("${root}package_$fqName/$partName.knm")

    private fun bytes(entry: String): ByteArray =
      zip.getInputStream(zip.getEntry(entry)).use { it.readBytes() }

    override fun close() = zip.close()
  }

  private companion object {
    const val TYPE_NAME: String = "TYPE_NAME"
    const val STATIC_INTERFACES: String = "StaticInterfaces"
    const val ACTIVATION_FACTORY: String = "ActivationFactory"
    const val FACTORY_INTERFACE: String = "FACTORY_INTERFACE"
    const val WINDOWS_RUNTIME_TYPE: String =
      "io/github/composefluent/winrt/runtime/WindowsRuntimeType"
  }
}

/** Schema 1 of the table; the processor rejects any other header. */
internal const val WINRT_NAMES_HEADER: String = "# knnuget-winrt-names 1"

/** The last published `kotlinx-metadata-klib` (ADR-245 decision 1 names the risk). */
internal const val WINRT_NAMES_READER_VERSION: String = "0.0.6"

/** Where a klib's module header sits, `/`-separated as a zip entry names it. */
private const val KLIB_MODULE: String = "linkdata/module"

/**
 * The reason token of an interface a runtime class activates through, which a consumer's C# may
 * not make public. The processor's `KotlinWinRTContract.HIDDEN_REASONS` lists every token.
 */
private const val ACTIVATION_REASON: String = "ACTIVATION"

/**
 * The reason token of a Windows SDK type not public in both C# references the generated C#
 * compiles against ([WINRT_REFERENCE_PACKAGES]): `IStorageProviderUICommand` is not in the 19041
 * one, the AllJoyn enums are not in the CsWinRT 3 one.
 */
private const val ABSENT_REASON: String = "ABSENT"

/** The only names the C# references are read for: the Windows SDK projection's. */
private const val WINDOWS_PREFIX: String = "Windows."

/**
 * Review of #632: the plugin resource, beside this class, holding every `Windows.*` type name
 * (generic arity dropped) public in both pinned C# references, one per line, sorted, LF.
 * Generated by `NugetMetadataReader --type-names` (`NugetWinRTPublicTypesTest`), never edited.
 */
internal const val WINRT_PUBLIC_TYPES_RESOURCE: String = "winrt-public-types.txt"

/** Review of #632: the packages holding the two pinned C# references, restored to regenerate. */
internal val WINRT_REFERENCE_PACKAGES: List<Pair<String, String>> = listOf(
  "Microsoft.Windows.SDK.NET.Ref" to WINRT_19041_SDK_PACKAGE_VERSION,
  "Microsoft.Windows.SDK.NET.Ref" to CSWINRT3_SDK_PACKAGE_VERSION,
  "Microsoft.Windows.CsWinRT" to CSWINRT3_PACKAGE_VERSION,
)

/**
 * Review of #632: each gate branch's C# references under a restored [packages] folder, as its
 * compile sees them: the 19041 targeting pack's assemblies, then CsWinRT 3's `ref` profile of the
 * 26100 pack with the CsWinRT 3 runtime reference (`IBuffer` and the other mapped interfaces).
 */
internal fun winrtReferenceSets(packages: File): List<List<File>> {
  val sdk: File = File(packages, "microsoft.windows.sdk.net.ref")
  return listOf(
    listOf(File(sdk, "$WINRT_19041_SDK_PACKAGE_VERSION/lib/net8.0")),
    listOf(
      File(sdk, "$CSWINRT3_SDK_PACKAGE_VERSION/ref/cswinrt3"),
      File(packages, "microsoft.windows.cswinrt/$CSWINRT3_PACKAGE_VERSION/ref/net10.0"),
    ),
  )
}

/** The [WINRT_PUBLIC_TYPES_RESOURCE] text for the type names the reader printed. */
internal fun winrtPublicTypesResource(names: List<String>): String = names
  .map(String::trim)
  .filter { name -> name.startsWith(WINDOWS_PREFIX) }
  .distinct()
  .sorted()
  .joinToString("") { name -> "$name\n" }

/** The shipped [WINRT_PUBLIC_TYPES_RESOURCE], the same on every host. */
internal fun winrtPublicTypes(): Set<String> =
  WinRTNamesAction::class.java.getResourceAsStream(WINRT_PUBLIC_TYPES_RESOURCE)
    ?.bufferedReader(Charsets.UTF_8)
    ?.use { reader -> reader.readLines().filter(String::isNotBlank).toSet() }
    ?: throw GradleException(
      "[nuget] missing bundled resource: $WINRT_PUBLIC_TYPES_RESOURCE (plugin JAR may be corrupt)",
    )

/**
 * Review of #632: the reason token of every WinRT name among [names] the consumer's C# cannot
 * name. A `Windows.*` name not in [publicTypes] (arity dropped) is `ABSENT`, so a name the set
 * never saw is hidden too; a name in [activation] is `ACTIVATION`, which wins. A declared
 * projection's type (outside `Windows.*`) is never marked.
 */
internal fun winrtHiddenReasons(
  names: Collection<String>,
  activation: Set<String>,
  publicTypes: Set<String>,
): Map<String, String> {
  val absent: List<String> = names.filter { name ->
    name.startsWith(WINDOWS_PREFIX) && name.substringBefore('`') !in publicTypes
  }
  return absent.associateWith { ABSENT_REASON } +
    names.filter { name -> name in activation }.associateWith { ACTIVATION_REASON }
}

/** One table row: a Kotlin FQN to its `KIND` and WinRT name. */
internal typealias WinRTNameRow = Pair<String, Pair<String, String>>

/**
 * The directory holding an unpacked klib's `module` header. Matched on the invariant path:
 * `File.path` separates with `\` on Windows, so a `/` suffix never matched there.
 */
internal fun klibModuleRoot(klib: File): File = klib.walkTopDown()
  .firstOrNull { file -> file.isFile && file.invariantSeparatorsPath.endsWith(KLIB_MODULE) }
  ?.parentFile
  ?: throw GradleException("[nuget] '${klib.name}' has no linkdata/module entry")

/**
 * The table text from every klib's rows, in read order. One Kotlin FQN defined the same way twice
 * (one klib on two paths) is one row; defined two ways, the build fails naming both, since the
 * table cannot say which the generated C# should spell. A row whose WinRT name is in [hidden] gains
 * that reason token as a fourth field (review of #632), whatever its kind.
 */
internal fun winrtNameTable(
  read: List<Pair<File, WinRTNameRow>>,
  hidden: Map<String, String> = emptyMap(),
): String {
  read.groupBy { (_, row) -> row.first }.forEach { (kotlin, definitions) ->
    val distinct: Map<Pair<String, String>, List<File>> =
      definitions.groupBy({ (_, row) -> row.second }, { (klib, _) -> klib })
    if (distinct.size > 1) {
      val listed: String = distinct.entries.joinToString("; ") { (row, klibs) ->
        "${row.first} ${row.second} in ${klibs.joinToString { it.name }}"
      }
      throw GradleException(
        "[nuget] ${NugetTaskNames.EXTRACT_WINRT_NAMES} found `$kotlin` defined differently by " +
          "two kotlin-winrt klibs ($listed). Depend on one kotlin-winrt projection version.",
      )
    }
  }
  val rows: Map<String, Pair<String, String>> = read.associate { (_, row) -> row }
  return buildString {
    append(WINRT_NAMES_HEADER).append('\n')
    rows.toSortedMap().forEach { (kotlin, row) ->
      val (kind: String, name: String) = row
      append(kotlin).append('\t').append(kind).append('\t').append(name)
      hidden[name]?.let { reason -> append('\t').append(reason) }
      append('\n')
    }
  }
}
