package io.github.xxfast.kotlin.native.nuget.processor.forward

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** ADR-245 decision 1: the `nuget.winrtNames` table reader refuses a row that names nothing. */
class KotlinWinRTNameTableParseTest {

  private val header: String = KotlinWinRTContract.NAME_TABLE_HEADER

  @Test
  fun `a well-formed row reads as its kind and WinRT name`() {
    val names: Map<String, WinRTName> = parseWinRTNames(
      "$header\nwindows.media.core.MediaSource\tRUNTIME_CLASS\tWindows.Media.Core.MediaSource\n",
    )

    assertEquals(
      mapOf(
        "windows.media.core.MediaSource" to
          WinRTName("RUNTIME_CLASS", "Windows.Media.Core.MediaSource"),
      ),
      names,
    )
  }

  @Test
  fun `a blank or space-carrying field fails naming the row`() {
    listOf(
      "windows.media.core.MediaSource\t\tWindows.Media.Core.MediaSource",
      "windows.media.core.MediaSource\tRUNTIME_CLASS\t ",
      "windows.media.core.MediaSource\tRUNTIME_CLASS\tWindows.Media.Core.Media Source",
      " windows.media.core.MediaSource\tRUNTIME_CLASS\tWindows.Media.Core.MediaSource",
    ).forEach { row ->
      val failure: IllegalArgumentException =
        assertFailsWith { parseWinRTNames("$header\n$row\n") }
      assertContains(failure.message.orEmpty(), "Malformed kotlin-winrt name table row")
    }
  }
}
