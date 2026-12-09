package io.github.xxfast.kotlin.native.nuget.winrt

import windows.foundation.Uri

/** The common members, plus one Windows-only member typed by a mapped runtime class. */
actual class Playbill actual constructor(actual val title: String) {
  actual fun headline(): String = "Now showing: $title"

  /** `System.Uri` in C#, present only in the Windows superset. */
  val poster: Uri get() = Uri("https://cattery.example/posters/${title.lowercase()}.png")
}
