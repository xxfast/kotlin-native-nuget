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

  /** Review of #632: a fourth field marks the row hidden from C#, by a reason this reader knows. */
  @Test
  fun `a hidden row reads its reason, and an unknown reason fails naming the row`() {
    val statics = "windows.applicationmodel.IAppInfoStatics\tINTERFACE\t" +
      "Windows.ApplicationModel.IAppInfoStatics"
    val names: Map<String, WinRTName> = parseWinRTNames("$header\n$statics\tACTIVATION\n")
    val row: WinRTName = names.getValue("windows.applicationmodel.IAppInfoStatics")
    assertEquals(WinRTName("INTERFACE", "Windows.ApplicationModel.IAppInfoStatics", "ACTIVATION"), row)
    assertContains(row.hiddenFromCSharp().orEmpty(), "`Windows.ApplicationModel.IAppInfoStatics` is")

    // Review of #632: a type the pinned C# references lack, unless CsWinRT maps it to a .NET type.
    val absent: Map<String, WinRTName> = parseWinRTNames(
      "$header\nwindows.storage.provider.IStorageProviderUICommand\tINTERFACE\t" +
        "Windows.Storage.Provider.IStorageProviderUICommand\tABSENT\n" +
        "windows.foundation.Uri\tRUNTIME_CLASS\tWindows.Foundation.Uri\tABSENT\n",
    )
    assertContains(
      absent.getValue("windows.storage.provider.IStorageProviderUICommand").hiddenFromCSharp()
        .orEmpty(),
      "not public in the pinned C# Windows SDK references",
    )
    assertEquals(null, absent.getValue("windows.foundation.Uri").hiddenFromCSharp())

    listOf("$statics\tRETIRED", "$statics\tACTIVATION\tACTIVATION").forEach { line ->
      val failure: IllegalArgumentException =
        assertFailsWith { parseWinRTNames("$header\n$line\n") }
      assertContains(failure.message.orEmpty(), "Malformed kotlin-winrt name table row")
    }
  }
}
