package io.github.xxfast.kotlin.native.nuget.winrt

/** No WinRT on Linux: only the common members. */
actual class Playbill actual constructor(actual val title: String) {
  actual fun headline(): String = "Now showing: $title"
}
