package io.github.xxfast.kotlin.native.nuget.winrt

/**
 * Common code with no WinRT anywhere: it binds on every producer, so the Windows `Interop.cs` is a
 * superset of the Linux one and these members are never gated (ADR-246 decision 2).
 */
class Kitten(val name: String, val coat: String) {
  fun greet(): String = "$name, $coat, says hello"
}

fun purr(name: String): String = "$name purrs"

/**
 * An `expect` class whose Windows `actual` adds a WinRT member (ADR-245 decision 15). The common
 * members bind on both producers; only the Windows-only member is gated.
 */
expect class Playbill(title: String) {
  val title: String

  fun headline(): String
}
