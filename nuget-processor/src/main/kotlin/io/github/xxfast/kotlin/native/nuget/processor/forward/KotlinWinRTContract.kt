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

  /**
   * Kotlin: an owned (`AddRef`'d) pointer to a runtime class object, as a [RAW_ADDRESS]. For a
   * projected object it is `nativeObject.getRefPointer()`, the current context's pointer, which
   * throws once Kotlin closed the object. For a Kotlin subclass of a composable class (`class
   * Fancy : Button()`) `nativeObject` is the inner object, whose identity is not the object's own,
   * so the pointer is the outer object's.
   */
  const val DETACH: String = "$RUNTIME_PACKAGE.ComWrappersSupport.detachCCWForObject"

  /** The `guidSignature` prefix of a runtime class, the one kind slice 4 crosses. */
  const val RUNTIME_CLASS_PREFIX: String = "rc("

  /** The `guidSignature` prefix of an interface (its IID alone, no name; slice 6). */
  const val INTERFACE_PREFIX: String = "{"

  /** The `guidSignature` prefix of an enum, `enum(<WinRT name>;i4)` or `;u4` (slice 7). */
  const val ENUM_PREFIX: String = "enum("

  /** The `guidSignature` prefix of a struct, `struct(<WinRT name>;<field>;...)` (slice 8). */
  const val STRUCT_PREFIX: String = "struct("

  /** The `guidSignature` prefix of a delegate, `delegate({<IID>})`: no name (slice 9). */
  const val DELEGATE_PREFIX: String = "delegate("

  /**
   * The interface every projected delegate, a `fun interface`, extends. The runtime jar's generic
   * `EventHandler<T>` and `TypedEventHandler<S, R>` extend it with no annotation at all.
   */
  const val PROJECTED_DELEGATE: String = "$RUNTIME_PACKAGE.WinRTProjectedDelegate"

  /**
   * The interface a struct's `Metadata` companion implements: `layout.sizeBytes`, `read` and
   * `write` over a [RAW_ADDRESS]. An API contract marker (`struct(...Contract;)`) has none.
   */
  const val STRUCT_ADAPTER: String = "$RUNTIME_PACKAGE.NativeStructAdapter"

  /**
   * ADR-245 decision 9: the struct field codes whose bytes are a CsWinRT struct field's own, each
   * spiked on both CsWinRT generations. `b1` is one byte on both sides (`BandwidthStatistics`,
   * `CorePhysicalKeyStatus`). `c2` (kotlin-winrt aligns it to 1, C# to 2) and `g16` were never
   * spiked and no Windows SDK struct has one, so they stay out.
   */
  val BLITTABLE_FIELDS: Set<String> =
    setOf("i1", "u1", "i2", "u2", "i4", "u4", "i8", "u8", "f4", "f8", "b1")

  /**
   * The nested structs whose C# spelling has other bytes, refused by name before their fields:
   * CsWinRT widens `DateTime` to a 16-byte `DateTimeOffset` (`ProfileUsage` measured 16 in Kotlin,
   * 24 in C#), maps `HResult` to an `Exception`, and `EventRegistrationToken` was never spiked.
   * `TimeSpan` is a `long` of 100 ns ticks on all three sides and crosses (`MediaTimeRange`).
   */
  val NON_BLITTABLE_STRUCTS: Set<String> = setOf(
    "Windows.Foundation.DateTime",
    "Windows.Foundation.HResult",
    "Windows.Foundation.EventRegistrationToken",
  )

  /**
   * ADR-245 decision 6 for structs: the WinRT structs CsWinRT spells as a .NET struct of the same
   * layout, by WinRT name. Found by compiling `Unsafe.SizeOf<global::<WinRT name>>()` for all 91
   * value structs of the 10.0.19041.0 projection on CsWinRT 2.x and 3.0: these seven were `CS0234`,
   * and their `System.Numerics` twins measured the same size. `Point`, `Size` and `Rect` keep
   * their `Windows.Foundation` names in both generations.
   */
  val MAPPED_STRUCTS: Map<String, String> = listOf(
    "Matrix3x2", "Matrix4x4", "Plane", "Quaternion", "Vector2", "Vector3", "Vector4",
  ).associate { name -> "Windows.Foundation.Numerics.$name" to "System.Numerics.$name" }

  /** The interfaces every `kotlin-winrt` enum implements: `i4` enums, and `u4` flags enums. */
  val ENUM_VALUES: Set<String> =
    setOf("$RUNTIME_PACKAGE.WinRTInt32EnumValue", "$RUNTIME_PACKAGE.WinRTUInt32EnumValue")

  /**
   * The base of every exception `kotlin-winrt` throws for a failed WinRT call; its `hResult`
   * (an `HResult?`, `.value` the `Int`) is the `HRESULT` the call returned (decision 7).
   */
  const val RUNTIME_EXCEPTION: String = "$RUNTIME_PACKAGE.WinRTRuntimeException"

  /**
   * The exception `kotlin-winrt` throws for `RO_E_CLOSED`, and with no `HRESULT` at all when its
   * own reference was released before the call; both reach C# as `RO_E_CLOSED`.
   */
  const val OBJECT_DISPOSED_EXCEPTION: String = "$RUNTIME_PACKAGE.WinRTObjectDisposedException"

  /** `RO_E_CLOSED`, 0x80000013: the object has been closed. */
  const val RO_E_CLOSED: Int = 0x80000013.toInt()

  /**
   * The prefix of the mapped-type key (ADR-177) a WinRT exception crosses under, the `HRESULT`'s
   * decimal value after it. Never a Kotlin FQN, so no row or exported class can share it.
   */
  const val HRESULT_KEY: String = "winrt:hresult:"

  /** An interface companion's IID, the interface a CCW answers `QueryInterface` for. */
  const val IID: String = "IID"

  /**
   * Kotlin: an owned pointer for [IID] of any value of an interface type, from a CCW for a Kotlin
   * implementation or the object's own reference for a projected one (it unwraps those first);
   * `close()` on the temporary releases only its own reference (ADR-245 decision 8, spiked).
   */
  const val CREATE_CCW: String = "$RUNTIME_PACKAGE.ComWrappersSupport.createCCWForObject"

  /**
   * Kotlin: Kotlin's own object behind a borrowed pointer, a CCW's original or a cached wrapper,
   * or `null`. A typed `wrap` alone always answers a new proxy (spiked in slice 6). The
   * projection's `MarshalInterface.of(...).fromAbi` does the same lookup, but its fallback also
   * iterates the type registry, one more reader of maps kotlin-winrt 0.1.0 writes without a lock.
   */
  const val FIND_OBJECT: String = "$RUNTIME_PACKAGE.ComWrappersSupport.findObject"

  /**
   * Kotlin: the interface proxy the module already holds for a COM identity, else the one it makes
   * (`nuget-runtime`). A typed `wrap` never finds its own earlier proxy.
   */
  const val RESOLVE_PROXY: String =
    "io.github.xxfast.kotlin.native.nuget.runtime.NugetProxies.resolve"

  /** Kotlin: the IID of `IUnknown`, the one pointer COM keeps the same for an object's life. */
  const val IID_UNKNOWN: String = "$RUNTIME_PACKAGE.IID.IUnknown"

  /**
   * Kotlin: an owned reference for an interface IID, queried off a borrowed [UNKNOWN_REFERENCE].
   */
  const val ACQUIRE_INTERFACE: String = "$RUNTIME_PACKAGE.acquireInterfaceReference"

  /**
   * Kotlin: borrowed (`preventReleaseOnDispose = true`) over a received pointer, it takes no
   * reference of its own. [ACQUIRE_BORROWED] queries an owned `IInspectable` that nothing closes
   * (closing it would close the interface reference queried off it), so it held one more reference
   * per crossing until Kotlin's collector ran (counted in slice 6: 100 for 50 crossings, now 50).
   */
  const val UNKNOWN_REFERENCE: String = "$RUNTIME_PACKAGE.IUnknownReference"

  /** Kotlin: a received pointer as the `RawComPtr` [UNKNOWN_REFERENCE] takes. */
  const val TO_COM_PTR: String = "$RUNTIME_PACKAGE.PlatformAbi.toRawComPtr"

  /** The companion members an interface needs to cross; `IClosable` has neither. */
  val INTERFACE_MEMBERS: List<String> = listOf("TYPE_HANDLE", "IID", "wrap")

  /** The prefix every Windows SDK name carries; any other namespace needs a declared projection. */
  const val WINDOWS_NAMESPACE: String = "Windows."

  /**
   * The Windows SDK namespaces a `net10.0-windows10.0.<B>.0` consumer does not get from the
   * Windows SDK projection: UWP XAML ships apart (`UseUwp`), so its types need a declared
   * projection exactly as a non-`Windows.` one does.
   */
  val UNPROJECTED_NAMESPACES: List<String> = listOf("Windows.UI.Xaml.")

  /**
   * ADR-246 decision 6: whether a consumer's C# can spell the WinRT type [name] as `global::` plus
   * that name: a Windows SDK type outside [UNPROJECTED_NAMESPACES], or one in a [declared]
   * projection namespace (`nuget { winrt { projection(...) } }`, the KSP option
   * `nuget.winrtProjections`). A declared namespace covers itself and everything under it, matched
   * on a segment boundary, so `Microsoft.U` never admits `Microsoft.UI`.
   */
  fun isProjected(name: String, declared: Set<String>): Boolean {
    val sdk: Boolean = name.startsWith(WINDOWS_NAMESPACE) &&
      UNPROJECTED_NAMESPACES.none { prefix -> name.startsWith(prefix) }
    return sdk || declared.any { namespace -> name.startsWith("$namespace.") }
  }

  /**
   * ADR-246 decision 6: the `Microsoft.UI.Xaml` names C# does not have, from CsWinRT's mapping
   * table (`mapped_types` in `src/cswinrt/helpers.h`): CsWinRT maps each to a .NET type of another
   * name (`PropertyChangedEventArgs` is `System.ComponentModel.PropertyChangedEventArgs`) or
   * leaves it out of the projection (the `*Helper` classes and their interfaces). The Windows SDK
   * rows of that table are [MAPPED_CLASSES], `IClosable` and the generic interfaces; these are
   * reachable only through a declared projection, and none is carried.
   */
  val UNNAMEABLE_TYPES: Set<String> = mapOf(
    "Microsoft.UI.Xaml" to listOf(
      "CornerRadiusHelper", "DurationHelper", "GridLengthHelper", "ThicknessHelper",
      "ICornerRadiusHelper", "ICornerRadiusHelperStatics", "IDurationHelper",
      "IDurationHelperStatics", "IGridLengthHelper", "IGridLengthHelperStatics",
      "IThicknessHelper", "IThicknessHelperStatics", "IXamlServiceProvider",
    ),
    "Microsoft.UI.Xaml.Controls.Primitives" to listOf(
      "GeneratorPositionHelper", "IGeneratorPositionHelper", "IGeneratorPositionHelperStatics",
    ),
    "Microsoft.UI.Xaml.Data" to listOf(
      "DataErrorsChangedEventArgs", "INotifyDataErrorInfo", "INotifyPropertyChanged",
      "PropertyChangedEventArgs", "PropertyChangedEventHandler",
    ),
    "Microsoft.UI.Xaml.Input" to listOf("ICommand"),
    "Microsoft.UI.Xaml.Interop" to listOf(
      "IBindableIterable", "IBindableVector", "INotifyCollectionChanged",
      "NotifyCollectionChangedAction", "NotifyCollectionChangedEventArgs",
      "NotifyCollectionChangedEventHandler",
    ),
    "Microsoft.UI.Xaml.Media" to listOf("IMatrixHelper", "IMatrixHelperStatics", "MatrixHelper"),
    "Microsoft.UI.Xaml.Media.Animation" to listOf(
      "IKeyTimeHelper", "IKeyTimeHelperStatics", "IRepeatBehaviorHelper",
      "IRepeatBehaviorHelperStatics", "KeyTimeHelper", "RepeatBehaviorHelper",
    ),
    "Microsoft.UI.Xaml.Media.Media3D" to listOf(
      "IMatrix3DHelper", "IMatrix3DHelperStatics", "Matrix3DHelper",
    ),
  ).flatMap { (namespace, names) -> names.map { name -> "$namespace.$name" } }.toSet()

  /**
   * ADR-245 decision 6: the WinRT runtime classes CsWinRT maps to a .NET class, by WinRT name, to
   * the .NET spelling. From CsWinRT's mapping table ("net mappings of WinRT types"): every other
   * mapped type there is a struct, an interface or a delegate, which this route does not carry,
   * or a XAML event-argument class (`PropertyChangedEventArgs`,
   * `NotifyCollectionChangedEventArgs`),
   * which CsWinRT maps from `Microsoft.UI.Xaml` by default and from `Windows.UI.Xaml` only in a
   * UWP projection. Neither XAML namespace reaches a Windows SDK consumer, so both skip as
   * [UNPROJECTED_NAMESPACES] before this table is read; under a declared `Microsoft.UI`
   * projection they skip as [UNNAMEABLE_TYPES].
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

  /** The reason token for a type the pinned C# references do not make public. */
  const val ABSENT_REASON: String = "ABSENT"

  /**
   * Review of #632: every reason token a name table row's fourth field may carry, each marking a
   * type the consumer's C# projection cannot name, whatever its kind, to what it means. Add a
   * token here and teach the plugin's `WinRTNamesAction` its source; the classifier's one gate
   * ([WinRTName.hiddenFromCSharp]) refuses every marked row with `WINRT_HIDDEN_FROM_CSHARP`.
   */
  val HIDDEN_REASONS: Map<String, String> = mapOf(
    "ACTIVATION" to "a runtime class's statics or factory interface, which CsWinRT may make " +
      "internal (`IAppInfoStatics` for 26100 and in CsWinRT 3)",
    ABSENT_REASON to "not public in the pinned C# Windows SDK references the package compiles " +
      "against (10.0.19041, and CsWinRT 3 for 10.0.26100)",
  )
}

/**
 * ADR-245 decision 9: whether every field of the struct [signature] (`struct(<name>;<field>;...)`)
 * is one of [KotlinWinRTContract.BLITTABLE_FIELDS], an `enum(...)`, or a nested struct that passes
 * the same test and is not one of [KotlinWinRTContract.NON_BLITTABLE_STRUCTS]. A nested struct is
 * judged by name first, so `DateTime`'s one `i8` never admits it. Anything else (`string`, a
 * `pinterface(...)`, an IID, an empty contract marker or malformed text) is not blittable.
 */
internal fun isBlittableWinRTStruct(signature: String): Boolean {
  var at = 0

  // Past a group's `(`: to just after its matching `)`.
  fun skipGroup() {
    var depth = 1
    while (at < signature.length && depth > 0) {
      if (signature[at] == '(') depth++
      if (signature[at] == ')') depth--
      at++
    }
  }

  fun struct(): Boolean {
    at += KotlinWinRTContract.STRUCT_PREFIX.length
    val nameEnd: Int = signature.indexOfAny(charArrayOf(';', ')'), at)
    if (nameEnd < 0) return false
    var blittable: Boolean =
      signature.substring(at, nameEnd) !in KotlinWinRTContract.NON_BLITTABLE_STRUCTS
    at = nameEnd
    var fields = 0
    while (at < signature.length && signature[at] == ';') {
      at++
      fields++
      val field: Boolean = when {
        signature.startsWith(KotlinWinRTContract.STRUCT_PREFIX, at) -> struct()
        signature.startsWith(KotlinWinRTContract.ENUM_PREFIX, at) -> {
          at += KotlinWinRTContract.ENUM_PREFIX.length
          skipGroup()
          true
        }
        else -> {
          val end: Int = signature.indexOfAny(charArrayOf(';', ')', '('), at)
            .let { found -> if (found < 0) signature.length else found }
          val code: String = signature.substring(at, end)
          at = end
          if (at < signature.length && signature[at] == '(') {
            at++
            skipGroup()
            false
          } else {
            code in KotlinWinRTContract.BLITTABLE_FIELDS
          }
        }
      }
      if (!field) blittable = false
    }
    if (at >= signature.length || signature[at] != ')') return false
    at++
    return blittable && fields > 0
  }

  return signature.startsWith(KotlinWinRTContract.STRUCT_PREFIX) && struct() &&
    at == signature.length
}

/**
 * ADR-245 decision 1: one row of the plugin's name table. [hidden] is the row's reason token
 * (review of #632), a key of [KotlinWinRTContract.HIDDEN_REASONS], or null for a type the
 * consumer's C# can name.
 */
internal data class WinRTName(val kind: String, val name: String, val hidden: String? = null)

/**
 * Review of #632: why the consumer's C# projection cannot name this row's type, or null when it
 * can. The one check for every kind: a runtime class, interface, enum, struct or delegate row.
 */
internal fun WinRTName.hiddenFromCSharp(): String? = hidden
  // CsWinRT maps `Uri` to `System.Uri`, and the seven numerics structs to `System.Numerics`:
  // absent from the references by their WinRT names, they still cross (ADR-245).
  ?.takeUnless { token ->
    token == KotlinWinRTContract.ABSENT_REASON &&
      (name in KotlinWinRTContract.MAPPED_CLASSES || name in KotlinWinRTContract.MAPPED_STRUCTS)
  }
  ?.let { token -> "`$name` is ${KotlinWinRTContract.HIDDEN_REASONS.getValue(token)}" }

/**
 * Reads the `nuget.winrtNames` table: the header line, then `<Kotlin FQN>\t<KIND>\t<WinRT name>`
 * per line, and a fourth `\t<reason>` on a row hidden from C# (review of #632). A malformed row
 * fails the build naming the line: a silently short table would turn every missing type into
 * `WINRT_UNNAMED_TYPE`.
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
      // A fourth field is a reason token this processor knows: an unknown one would cross a type
      // the consumer's C# may not name.
      val wellFormed: Boolean = (fields.size == 3 ||
        (fields.size == 4 && fields[3] in KotlinWinRTContract.HIDDEN_REASONS)) &&
        fields.none { field -> field.isBlank() || field.any(Char::isWhitespace) }
      require(wellFormed) { "[nuget] Malformed kotlin-winrt name table row: `$line`" }
      fields[0] to WinRTName(kind = fields[1], name = fields[2], hidden = fields.getOrNull(3))
    }
}
