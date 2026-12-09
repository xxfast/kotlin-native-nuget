package io.github.xxfast.kotlin.native.nuget

import org.gradle.api.GradleException
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * ADR-245 decision 1, the name table's reader pieces that need no klib metadata: finding an
 * unpacked klib's module header on any host, and merging the rows of several klibs.
 */
class WinRTNamesActionTest {

  /** On Windows `File.path` separates with `\`, so a `/`-suffix match on it never found one. */
  @Test
  fun `an unpacked klib's module header is found on every host`(@TempDir dir: File) {
    val linkdata = File(dir, "winrt/default/linkdata").apply { mkdirs() }
    File(linkdata, "module").writeText("header")

    assertEquals(linkdata.canonicalFile, klibModuleRoot(File(dir, "winrt")).canonicalFile)
  }

  @Test
  fun `an unpacked klib with no module header fails by name`(@TempDir dir: File) {
    val klib = File(dir, "empty").apply { mkdirs() }

    val failure: GradleException = assertFailsWith { klibModuleRoot(klib) }

    assertContains(failure.message.orEmpty(), "'empty' has no linkdata/module entry")
  }

  @Test
  fun `one FQN defined the same way twice is one row, sorted`(@TempDir dir: File) {
    val first = File(dir, "a/winrt.klib")
    val second = File(dir, "b/winrt.klib")
    val source: WinRTNameRow =
      "windows.media.core.MediaSource" to ("RUNTIME_CLASS" to "Windows.Media.Core.MediaSource")
    val uri: WinRTNameRow = "windows.foundation.Uri" to ("RUNTIME_CLASS" to "Windows.Foundation.Uri")

    val table: String = winrtNameTable(listOf(first to source, second to source, second to uri))

    assertEquals(
      "$WINRT_NAMES_HEADER\n" +
        "windows.foundation.Uri\tRUNTIME_CLASS\tWindows.Foundation.Uri\n" +
        "windows.media.core.MediaSource\tRUNTIME_CLASS\tWindows.Media.Core.MediaSource\n",
      table,
    )
  }

  /**
   * An interface a runtime class's `StaticInterfaces` or `ActivationFactory` names is an activation
   * interface, which a consumer's C# projection may not make public (`IAppInfoStatics` on 26100).
   */
  @Test
  fun `an interface named as a class's activation interface is its own kind`(@TempDir dir: File) {
    val klib = File(dir, "winrt.klib")
    val statics: WinRTNameRow = "windows.applicationmodel.IAppInfoStatics" to
      ("INTERFACE" to "Windows.ApplicationModel.IAppInfoStatics")
    val buffer: WinRTNameRow =
      "windows.storage.streams.IBuffer" to ("INTERFACE" to "Windows.Storage.Streams.IBuffer")
    val info: WinRTNameRow =
      "windows.applicationmodel.AppInfo" to ("RUNTIME_CLASS" to "Windows.ApplicationModel.AppInfo")

    val table: String = winrtNameTable(
      read = listOf(klib to statics, klib to buffer, klib to info),
      activation = setOf(
        "Windows.ApplicationModel.IAppInfoStatics",
        // A name that is also a runtime class's stays that class's kind.
        "Windows.ApplicationModel.AppInfo",
      ),
    )

    assertEquals(
      "$WINRT_NAMES_HEADER\n" +
        "windows.applicationmodel.AppInfo\tRUNTIME_CLASS\tWindows.ApplicationModel.AppInfo\n" +
        "windows.applicationmodel.IAppInfoStatics\tACTIVATION_INTERFACE\t" +
        "Windows.ApplicationModel.IAppInfoStatics\n" +
        "windows.storage.streams.IBuffer\tINTERFACE\tWindows.Storage.Streams.IBuffer\n",
      table,
    )
  }

  @Test
  fun `one FQN defined two ways fails naming both klibs`(@TempDir dir: File) {
    val older = File(dir, "older.klib")
    val newer = File(dir, "newer.klib")
    val name = "windows.media.core.MediaSource"

    val failure: GradleException = assertFailsWith {
      winrtNameTable(
        listOf(
          older to (name to ("RUNTIME_CLASS" to "Windows.Media.Core.MediaSource")),
          newer to (name to ("RUNTIME_CLASS" to "Windows.Media.Core.MediaSource2")),
        ),
      )
    }

    val message: String = failure.message.orEmpty()
    listOf("`$name` defined differently", "older.klib", "newer.klib").forEach { expected ->
      assertContains(message, expected)
    }
  }
}
