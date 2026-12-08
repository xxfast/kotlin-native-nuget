package io.github.xxfast.kotlin.native.nuget

import org.gradle.api.provider.Property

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

/** ADR-246 decision 4: the Windows SDK build the gate names. */
@NugetDsl
@ExperimentalNugetWinRTApi
public abstract class NugetWinRTConfig {
  /**
   * `<B>` of `WINDOWS10_0_<B>_0_OR_GREATER`. When unset, the version `10.0.<B>.0` of the
   * resolved `winrt-projections-windows-sdk` projection is used.
   */
  public abstract val minWindowsSdkBuild: Property<Int>
}
