package io.github.xxfast.kotlin.native.nuget

import org.gradle.api.GradleException
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

/**
 * Marks the `nuget { winrt {} }` DSL (ADR-246), the `kotlin-winrt` superset package. Opt in per
 * build script with
 * `@file:OptIn(io.github.xxfast.kotlin.native.nuget.ExperimentalNugetWinRTApi::class)`.
 */
@RequiresOptIn(
  level = RequiresOptIn.Level.ERROR,
  message = "The kotlin-winrt superset package (`nuget { winrt {} }`) is experimental and may " +
    "change in any 1.x release.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
@MustBeDocumented
public annotation class ExperimentalNugetWinRTApi

/** ADR-246 decisions 4 and 6: the Windows SDK build the gate names, and the C# projections. */
@NugetDsl
@ExperimentalNugetWinRTApi
public abstract class NugetWinRTConfig @Inject constructor(objects: ObjectFactory) {
  /**
   * `<B>` of `WINDOWS10_0_<B>_0_OR_GREATER`. When unset, the version `10.0.<B>.0` of the
   * resolved `winrt-projections-windows-sdk` projection is used.
   */
  public abstract val minWindowsSdkBuild: Property<Int>

  // Declaration order. Validated when a task reads them ([validateWinRTProjections]).
  internal val projections: ListProperty<WinRTProjection> =
    objects.listProperty(WinRTProjection::class.java)

  /**
   * ADR-246 decision 6: declares the NuGet package that projects the WinRT [namespace] (and every
   * namespace under it) into C#, for a `kotlin-winrt` type outside the Windows SDK projection:
   * `projection(namespace = "Microsoft.UI", packageId = "Microsoft.WindowsAppSDK", version =
   * "1.6.250205002")`. Its types then cross as their projected C# types, and the package becomes a
   * dependency of the NuGet package for Windows consumers, at [version] or later. Several
   * namespaces may name one package.
   */
  public fun projection(namespace: String, packageId: String, version: String) {
    projections.add(WinRTProjection(namespace, packageId, version))
  }
}

/** One `projection(...)` call, as declared. */
internal data class WinRTProjection(
  val namespace: String,
  val packageId: String,
  val version: String,
) : java.io.Serializable

private val WINRT_NAMESPACE: Regex = Regex("""[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*""")

/**
 * ADR-246 decision 6: [declared] with repeats dropped, or a `[nuget]` error naming the call. A
 * `Windows` namespace is refused: the Windows SDK projection covers it, and UWP XAML
 * (`Windows.UI.Xaml`) comes from no package a dependency group could name.
 */
internal fun validateWinRTProjections(declared: List<WinRTProjection>): List<WinRTProjection> {
  fun refuse(projection: WinRTProjection, why: String): Nothing = throw GradleException(
    "[nuget] nuget { winrt { projection(namespace = \"${projection.namespace}\", packageId = " +
      "\"${projection.packageId}\", version = \"${projection.version}\") } } $why",
  )

  val projections: List<WinRTProjection> = declared.distinct()
  projections.forEach { projection ->
    if (!WINRT_NAMESPACE.matches(projection.namespace)) {
      refuse(projection, "needs a WinRT namespace such as Microsoft.UI.")
    }
    if (projection.namespace == "Windows" || projection.namespace.startsWith("Windows.")) {
      refuse(
        projection,
        "names a namespace of the Windows SDK projection, which every Windows consumer already " +
          "has; UWP XAML (Windows.UI.Xaml) has no projection package to declare.",
      )
    }
    if (projection.packageId.isBlank()) refuse(projection, "needs a packageId.")
    if (projection.version.isBlank()) refuse(projection, "needs a version.")
  }
  projections.groupBy { it.namespace }.values.firstOrNull { it.size > 1 }?.let { repeats ->
    refuse(
      repeats.last(),
      "is declared twice: the namespace ${repeats.first().namespace} already names " +
        "${repeats.first().packageId} ${repeats.first().version}.",
    )
  }
  projections.groupBy { it.packageId.lowercase() }.values
    .firstOrNull { sameId -> sameId.map { it.version }.distinct().size > 1 }
    ?.let { versions ->
      refuse(
        versions.last(),
        "names two versions of ${versions.first().packageId} " +
          "(${versions.map { it.version }.distinct().joinToString(" and ")}); a package has one.",
      )
    }
  return projections
}

/** The projection packages of [projections], id to version, for a csproj or a nuspec. */
internal fun winrtProjectionPackages(projections: List<WinRTProjection>): Map<String, String> =
  projections.associate { it.packageId to it.version }
