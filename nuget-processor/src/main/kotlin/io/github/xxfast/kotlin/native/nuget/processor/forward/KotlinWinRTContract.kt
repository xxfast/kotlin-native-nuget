package io.github.xxfast.kotlin.native.nuget.processor.forward

/**
 * ADR-245 decision 1: every name the forward pipeline reads from, or spells into, a
 * `compose-fluent/kotlin-winrt` projection. One place, so an upstream rename is one edit and the
 * version guard (slice 10) has one object to stand behind.
 */
internal object KotlinWinRTContract {
  /** The annotation every projected declaration carries; its prefix picks the kind. */
  const val ANNOTATION: String = "io.github.composefluent.winrt.runtime.WindowsRuntimeType"

  /** [ANNOTATION]'s one argument, `rc(Windows.Media.Core.MediaSource;{...})` for a class. */
  const val SIGNATURE_ARGUMENT: String = "guidSignature"

  /** The runtime's own package: nothing in it is ever a forward declaration. */
  const val RUNTIME_PACKAGE: String = "io.github.composefluent.winrt.runtime"

  /** The interface every projected object implements, `nativeObject` its COM reference. */
  const val WINRT_OBJECT: String = "$RUNTIME_PACKAGE.IWinRTObject"

  /** Kotlin: a borrowed `IInspectable` read over a raw address; `wrap` takes its own reference. */
  const val ACQUIRE_BORROWED: String = "$RUNTIME_PACKAGE.acquireBorrowedInspectableReference"

  const val RAW_ADDRESS: String = "$RUNTIME_PACKAGE.RawAddress"

  /** Kotlin: drops one reference on a raw address, the transferred one a receiver owns. */
  const val RELEASE_RAW: String = "$RUNTIME_PACKAGE.WinRTPlatformApi.releaseRaw"

  /** Kotlin: an owned (`AddRef`'d) pointer for the current context, as a `Long`. */
  const val OWNED_POINTER: String = "nativeObject.getRefPointer().value"

  /** The `guidSignature` prefix of a runtime class, the one kind slice 4 crosses. */
  const val RUNTIME_CLASS_PREFIX: String = "rc("

  /** The prefix every Windows SDK name carries; any other namespace needs a declared projection. */
  const val WINDOWS_NAMESPACE: String = "Windows."

  /**
   * The Windows SDK namespaces a `net10.0-windows10.0.<B>.0` consumer does not get from the
   * Windows SDK projection: UWP XAML ships apart (`UseUwp`), so its types need a declared
   * projection exactly as a non-`Windows.` one does.
   */
  val UNPROJECTED_NAMESPACES: List<String> = listOf("Windows.UI.Xaml.")

  /**
   * ADR-245 decision 6: the WinRT runtime classes CsWinRT maps to a .NET class, by WinRT name, to
   * the .NET spelling. From CsWinRT's mapping table ("net mappings of WinRT types"): every other
   * mapped type there is a struct, an interface or a delegate, which this route does not carry,
   * or a XAML event-argument class (`PropertyChangedEventArgs`,
   * `NotifyCollectionChangedEventArgs`),
   * which CsWinRT maps from `Microsoft.UI.Xaml` by default and from `Windows.UI.Xaml` only in a
   * UWP projection. Neither XAML namespace reaches a Windows SDK consumer, so both skip as
   * [UNPROJECTED_NAMESPACES] before this table is read.
   */
  val MAPPED_CLASSES: Map<String, String> = mapOf("Windows.Foundation.Uri" to "System.Uri")

  /** Kotlin: adopts an owned COM pointer untyped, as the projected class once it is registered. */
  const val ADOPT_UNTYPED: String =
    "$RUNTIME_PACKAGE.ComWrappersSupport.createRcwForOwnedComObject"

  /** A projected class's companion member whose first read registers the projection. */
  const val TYPE_HANDLE: String = "TYPE_HANDLE"

  /** The C# `Experimental` attribute every member naming a WinRT type carries (decision 12). */
  const val EXPERIMENTAL_ID: String = "KNNUGETWINRT001"

  const val EXPERIMENTAL_ATTRIBUTE: String =
    "[global::System.Diagnostics.CodeAnalysis.Experimental(\"$EXPERIMENTAL_ID\", " +
      "UrlFormat = \"https://xxfast.github.io/kotlin-native-nuget/winrt.html\")]"

  /** The schema line `nugetExtractWinRTNames` writes first (`NugetWinRTNameTableTest` pins it). */
  const val NAME_TABLE_HEADER: String = "# knnuget-winrt-names 1"
}

/** ADR-245 decision 1: one row of the plugin's name table. */
internal data class WinRTName(val kind: String, val name: String)

/**
 * Reads the `nuget.winrtNames` table: the header line, then `<Kotlin FQN>\t<KIND>\t<WinRT name>`
 * per line. A malformed row fails the build naming the line: a silently short table would turn
 * every missing type into `WINRT_UNNAMED_TYPE`.
 */
internal fun parseWinRTNames(text: String): Map<String, WinRTName> {
  val lines: List<String> = text.lines()
  require(lines.firstOrNull()?.trim() == KotlinWinRTContract.NAME_TABLE_HEADER) {
    "[nuget] The kotlin-winrt name table does not start with " +
      "`${KotlinWinRTContract.NAME_TABLE_HEADER}`: rebuild it with the plugin that runs this " +
      "processor."
  }
  return lines.drop(1)
    .filter { line -> line.isNotBlank() && !line.startsWith("#") }
    .associate { line ->
      val fields: List<String> = line.split('\t')
      // Each field one name: blank, or carrying a space, it would spell nothing C# declares.
      val wellFormed: Boolean = fields.size == 3 &&
        fields.none { field -> field.isBlank() || field.any(Char::isWhitespace) }
      require(wellFormed) { "[nuget] Malformed kotlin-winrt name table row: `$line`" }
      fields[0] to WinRTName(kind = fields[1], name = fields[2])
    }
}
