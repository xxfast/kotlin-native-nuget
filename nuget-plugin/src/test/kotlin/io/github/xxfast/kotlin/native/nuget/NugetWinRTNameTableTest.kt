package io.github.xxfast.kotlin.native.nuget

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-245 decision 1, the `kotlin-winrt` name table, over the real published projection klib
 * (`io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0`, whose `mingwX64`
 * variant is `windows-sdk_winRTProjection.klib`, about 27 MB) resolved by a real TestKit build.
 * KSP cannot read a library declaration's constant values, so the plugin reads every
 * `<Type>.Metadata.TYPE_NAME` from the klib metadata (`kotlinx-metadata-klib`) and hands the
 * processor the table's path as the KSP option `nuget.winrtNames`.
 *
 * The contract this test pins, mirrored in the processor's `Tier1WinRTRuntimeClassTest` KDoc:
 *
 * - Task `nugetExtractWinRTNames` (the `nuget<Verb><Noun>` shape of `nugetExtractApi`, its reverse
 *   twin, which extracts names from .NET metadata) writes the table to
 *   `build/nuget-winrt/names.tsv` and is an input of every `kspKotlin<Target>` task.
 * - The KSP option `nuget.winrtNames` is that file's absolute path, set only when the module's
 *   `mingwX64` compile classpath resolves `kotlin-winrt` (ADR-246 decision 1). Otherwise it is
 *   absent or empty, and the processor's output is byte-identical to before.
 * - Format: UTF-8, LF. Line 1 is `# knnuget-winrt-names 1`. Then one
 *   `<Kotlin FQN>\t<KIND>\t<WinRT name>` per line, sorted by Kotlin FQN, one per class carrying
 *   both `@WindowsRuntimeType` and a `Metadata.TYPE_NAME`. `KIND` is the `guidSignature` prefix:
 *   `rc(` `RUNTIME_CLASS`, `enum(` `ENUM`, `struct(` `STRUCT`, `delegate(` `DELEGATE`, `{`
 *   `INTERFACE`.
 *
 * The counts below were read from the same klib with `kotlinx-metadata-klib` 0.0.6 in a scratch
 * reader (verified 2026-12-09): 9,457 annotated classes, of which the 121 structs have no
 * `TYPE_NAME` (their companion is a `NativeStructAdapter` with only `layout`).
 */
class NugetWinRTNameTableTest {

  private fun fixture(dir: File, winrt: Boolean) {
    File(dir, "settings.gradle").writeText("rootProject.name = 'winrt-names-probe'")
    File(dir, "gradle.properties").writeText("kotlin.native.ignoreDisabledTargets=true\n")
    val dependency: String = if (!winrt) "" else
      """
      sourceSets {
        mingwX64Main {
          dependencies {
            implementation 'io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0'
          }
        }
      }
      """.trimIndent()
    File(dir, "build.gradle").writeText(
      """
      plugins {
        id 'org.jetbrains.kotlin.multiplatform'
        id 'io.github.xxfast.kotlin.native.nuget'
      }
      repositories {
        mavenCentral()
      }
      kotlin {
        mingwX64 {
          binaries {
            sharedLib()
          }
        }
        linuxX64 {
          binaries {
            sharedLib()
          }
        }
        $dependency
      }
      nuget {
        publish {
          packageId.set('WinRTNamesProbe')
          version.set('1.0.0')
          authors.set('Oreo')
          description.set('The kotlin-winrt name table')
          rootPackage.set('probe')
        }
      }
      tasks.register('printWinRTNames') {
        doLast {
          def ksp = project.extensions.getByName('ksp')
          println('WINRT_NAMES=' + ksp.arguments['nuget.winrtNames'])
        }
      }
      """.trimIndent(),
    )
  }

  private fun runner(dir: File, vararg tasks: String): GradleRunner = GradleRunner.create()
    .withProjectDir(dir)
    .withPluginClasspath()
    .withArguments(tasks.toList() + "--stacktrace")

  private fun option(result: BuildResult): String =
    requireNotNull(Regex("""WINRT_NAMES=(.*)""").find(result.output)) {
      "printWinRTNames printed nothing:\n${result.output}"
    }.groupValues[1].trim()

  @Test
  fun `the table maps each kotlin-winrt type to its WinRT name and kind`(@TempDir dir: File) {
    fixture(dir, winrt = true)

    val result: BuildResult = runner(dir, "nugetExtractWinRTNames", "printWinRTNames").build()

    val path: String = option(result)
    val table = File(path)
    assertTrue(table.isFile, "expected nuget.winrtNames to name the written table, got `$path`")
    assertEquals(
      File(dir, "build/nuget-winrt/names.tsv").canonicalFile,
      table.canonicalFile,
      "expected the table under build/nuget-winrt",
    )
    val text: String = table.readText()
    assertTrue('\r' !in text, "expected LF line ends")
    val lines: List<String> = text.lines()
    assertEquals("# knnuget-winrt-names 1", lines.first())
    val entries: List<List<String>> = lines.drop(1)
      .filter { line -> line.isNotBlank() && !line.startsWith("#") }
      .map { line -> line.split('\t') }
    assertTrue(entries.all { it.size == 3 }, "expected three tab-separated fields per entry")
    assertEquals(entries.sortedBy { it[0] }, entries, "expected entries sorted by Kotlin FQN")

    val byName: Map<String, List<String>> = entries.associateBy { it[0] }
    listOf(
      listOf("windows.media.core.MediaSource", "RUNTIME_CLASS", "Windows.Media.Core.MediaSource"),
      listOf("windows.foundation.Uri", "RUNTIME_CLASS", "Windows.Foundation.Uri"),
      listOf("windows.web.http.HttpClient", "RUNTIME_CLASS", "Windows.Web.Http.HttpClient"),
      listOf(
        "windows.storage.streams.InMemoryRandomAccessStream",
        "RUNTIME_CLASS",
        "Windows.Storage.Streams.InMemoryRandomAccessStream",
      ),
      listOf("windows.storage.streams.IBuffer", "INTERFACE", "Windows.Storage.Streams.IBuffer"),
      listOf(
        "windows.media.playback.IMediaPlaybackSource",
        "INTERFACE",
        "Windows.Media.Playback.IMediaPlaybackSource",
      ),
      listOf(
        "windows.foundation.collections.IObservableVector",
        "INTERFACE",
        "Windows.Foundation.Collections.IObservableVector",
      ),
      listOf(
        "windows.system.threading.TimerElapsedHandler",
        "DELEGATE",
        "Windows.System.Threading.TimerElapsedHandler",
      ),
      listOf(
        "windows.security.cryptography.certificates.ChainValidationResult",
        "ENUM",
        "Windows.Security.Cryptography.Certificates.ChainValidationResult",
      ),
    ).forEach { expected ->
      assertEquals(expected, byName[expected[0]], "expected the row for ${expected[0]}")
    }

    val kinds: Map<String, Int> = entries.groupingBy { it[1] }.eachCount()
    assertEquals(
      mapOf("INTERFACE" to 5074, "RUNTIME_CLASS" to 2927, "ENUM" to 1278, "DELEGATE" to 57),
      kinds,
      "expected every annotated type with a TYPE_NAME, and only those",
    )
  }

  /**
   * ADR-246 decision 1: a module whose `mingwX64` classpath does not resolve `kotlin-winrt` gets
   * no table, so its processor output cannot change.
   */
  @Test
  fun `a module without kotlin-winrt gets no name table option`(@TempDir dir: File) {
    fixture(dir, winrt = false)

    val value: String = option(runner(dir, "printWinRTNames").build())

    assertTrue(value == "null" || value.isEmpty(), "expected no nuget.winrtNames, got `$value`")
  }
}
