package io.github.xxfast.kotlin.native.nuget.winrt

/** Whether a [Ticket] may be issued. Kotlin closes it around a callback to make C#'s read throw. */
internal object BoxOffice {
  var open: Boolean = true
}

/**
 * A value class with a check: C# re-runs `init` whenever it reads one, so a ticket Kotlin issued
 * while the box office was open fails C#'s read once it has closed. The one non-WinRT payload
 * read a fixture can make throw.
 */
value class Ticket(val code: String) {
  init {
    require(BoxOffice.open) { "the box office is closed" }
  }
}
