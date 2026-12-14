package io.github.xxfast.kotlin.native.nuget

import org.gradle.api.GradleException
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
   * A row the consumer's C# cannot name keeps its kind and gains a fourth field, the reason token
   * (review of #632): an activation interface (`IAppInfoStatics` is internal on 26100) is
   * `ACTIVATION`. A WinRT name no row carries marks nothing.
   */
  @Test
  fun `a row hidden from C# keeps its kind and carries its reason`(@TempDir dir: File) {
    val klib = File(dir, "winrt.klib")
    val statics: WinRTNameRow = "windows.applicationmodel.IAppInfoStatics" to
      ("INTERFACE" to "Windows.ApplicationModel.IAppInfoStatics")
    val buffer: WinRTNameRow =
      "windows.storage.streams.IBuffer" to ("INTERFACE" to "Windows.Storage.Streams.IBuffer")
    val info: WinRTNameRow =
      "windows.applicationmodel.AppInfo" to ("RUNTIME_CLASS" to "Windows.ApplicationModel.AppInfo")

    val table: String = winrtNameTable(
      read = listOf(klib to statics, klib to buffer, klib to info),
      hidden = mapOf(
        "Windows.ApplicationModel.IAppInfoStatics" to "ACTIVATION",
        "Windows.ApplicationModel.INoSuchStatics" to "ACTIVATION",
      ),
    )

    assertEquals(
      "$WINRT_NAMES_HEADER\n" +
        "windows.applicationmodel.AppInfo\tRUNTIME_CLASS\tWindows.ApplicationModel.AppInfo\n" +
        "windows.applicationmodel.IAppInfoStatics\tINTERFACE\t" +
        "Windows.ApplicationModel.IAppInfoStatics\tACTIVATION\n" +
        "windows.storage.streams.IBuffer\tINTERFACE\tWindows.Storage.Streams.IBuffer\n",
      table,
    )
  }

  /**
   * Review of #632: a Windows SDK type not public in both pinned C# references is `ABSENT`, read as
   * "not in the set", so a name the set has never seen is hidden too. A generic name matches
   * without its arity, an activation interface keeps `ACTIVATION`, and a type outside `Windows.*`
   * (a declared projection's) is never marked.
   */
  @Test
  fun `a Windows type no pinned reference makes public is absent`() {
    val reasons: Map<String, String> = winrtHiddenReasons(
      names = listOf(
        "Windows.Storage.Streams.IBuffer",
        "Windows.Foundation.Collections.IObservableVector`1",
        "Windows.Storage.Provider.IStorageProviderUICommand",
        "Windows.Devices.AllJoyn.AllJoynAuthenticationMechanism",
        "Windows.ApplicationModel.IAppInfoStatics",
        "Microsoft.UI.Xaml.Controls.Button",
      ),
      activation = setOf("Windows.ApplicationModel.IAppInfoStatics"),
      publicTypes = setOf(
        "Windows.Storage.Streams.IBuffer",
        "Windows.Foundation.Collections.IObservableVector",
      ),
    )

    assertEquals(
      mapOf(
        "Windows.Storage.Provider.IStorageProviderUICommand" to "ABSENT",
        "Windows.Devices.AllJoyn.AllJoynAuthenticationMechanism" to "ABSENT",
        "Windows.ApplicationModel.IAppInfoStatics" to "ACTIVATION",
      ),
      reasons,
    )
  }

  /**
   * ADR-246 decision 6: a declared projection is never marked `ABSENT`, against the shipped set,
   * which lists no type outside `Windows.*`; a `Windows.*` name it lacks still is.
   */
  @Test
  fun `the shipped set never hides a declared projection's type`() {
    val reasons: Map<String, String> = winrtHiddenReasons(
      names = listOf(
        "Microsoft.UI.Dispatching.DispatcherQueue",
        "Microsoft.UI.Xaml.Controls.Button",
        "Windows.Storage.Streams.IBuffer",
        "Windows.Storage.Provider.IStorageProviderUICommand",
      ),
      activation = emptySet(),
      publicTypes = winrtPublicTypes(),
    )

    assertEquals(
      mapOf("Windows.Storage.Provider.IStorageProviderUICommand" to "ABSENT"),
      reasons,
    )
  }

  /** The shipped set is the one the pinned references were read into: sorted, LF, `Windows.*`. */
  @Test
  fun `the shipped public type set loads`() {
    val types: Set<String> = winrtPublicTypes()
    assertTrue("Windows.Storage.Streams.IBuffer" in types, "expected IBuffer public in both")
    assertTrue("Windows.Storage.Provider.IStorageProviderUICommand" !in types)
    assertTrue("Windows.Devices.AllJoyn.AllJoynAuthenticationMechanism" !in types)
    assertTrue(types.all { it.startsWith("Windows.") && '`' !in it })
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
