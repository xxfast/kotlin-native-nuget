package io.github.xxfast.kotlin.native.nuget

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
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
 *   `build/nuget-winrt/names.tsv` and is an input of each `mingw` `kspKotlin<Target>` task.
 * - The KSP option `nuget.winrtNames` is that file's `file:` URI (KSP2 refuses whitespace in a
 *   per-task argument), set only on a `mingw` KSP task and only when the module's `mingwX64`
 *   compile classpath resolves `kotlin-winrt` (ADR-246 decision 1). The extension-wide option and
 *   every other target's task never carry it, so their output is byte-identical to before.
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
    // Without kotlin-winrt the reader must never be resolved: here it cannot be.
    val readerFilter: String = if (winrt) "" else
      "content { excludeModule('org.jetbrains.kotlinx', 'kotlinx-metadata-klib') }"
    File(dir, "build.gradle").writeText(
      """
      plugins {
        id 'org.jetbrains.kotlin.multiplatform'
        id 'io.github.xxfast.kotlin.native.nuget'
      }
      repositories {
        mavenCentral {
          $readerFilter
        }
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
        iosArm64()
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
        mustRunAfter tasks.matching { it.name == 'nugetExtractWinRTNames' }
        doLast {
          def ksp = project.extensions.getByName('ksp')
          println('SHARED_WINRT_NAMES=' + ksp.arguments['nuget.winrtNames'])
          ['MingwX64', 'LinuxX64', 'IosArm64'].each { target ->
            def task = tasks.findByName("kspKotlin" + target)
            def arguments = task == null ? [] :
              task.commandLineArgumentProviders.get().collectMany { it.asArguments().toList() }
            def value = arguments.find { it.startsWith('nuget.winrtNames=') }
              ?.substring('nuget.winrtNames='.length())
            def path = value == null ? 'null' : new File(new URI(value)).path
            println((target == 'MingwX64' ? 'WINRT_NAMES=' : 'WINRT_NAMES_' + target + '=') + path)
          }
        }
      }
      """.trimIndent(),
    )
  }

  private fun runner(dir: File, vararg tasks: String): GradleRunner = GradleRunner.create()
    .withProjectDir(dir)
    .withPluginClasspath()
    .withArguments(tasks.toList() + "--stacktrace")

  /** The option on [prefix]'s KSP task: `WINRT_NAMES` is `kspKotlinMingwX64`'s. */
  private fun option(result: BuildResult, prefix: String = "WINRT_NAMES"): String =
    requireNotNull(Regex("""(?m)^$prefix=(.*)""").find(result.output)) {
      "printWinRTNames printed nothing:\n${result.output}"
    }.groupValues[1].trim()

  /**
   * Only the mingw KSP task reads the table: the extension-wide option every target shares stays
   * unset, and the Linux and iOS tasks get none.
   */
  private fun assertNoOtherOption(result: BuildResult) {
    listOf("SHARED_WINRT_NAMES", "WINRT_NAMES_LinuxX64", "WINRT_NAMES_IosArm64").forEach { prefix ->
      assertEquals("null", option(result, prefix), "expected no nuget.winrtNames from $prefix")
    }
  }

  @Test
  fun `the table maps each kotlin-winrt type to its WinRT name and kind`(@TempDir dir: File) {
    fixture(dir, winrt = true)

    val result: BuildResult = runner(dir, "nugetExtractWinRTNames", "printWinRTNames").build()

    assertNoOtherOption(result)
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
    assertTrue(
      entries.all { it.size == 3 || (it.size == 4 && it[3] in setOf("ACTIVATION", "ABSENT")) },
      "expected three tab-separated fields per entry, and a hidden row's reason as a fourth",
    )
    assertEquals(entries.sortedBy { it[0] }, entries, "expected entries sorted by Kotlin FQN")

    val byName: Map<String, List<String>> = entries.associateBy { it[0] }
    listOf(
      listOf("windows.media.core.MediaSource", "RUNTIME_CLASS", "Windows.Media.Core.MediaSource"),
      // CsWinRT maps it to `System.Uri`, so no reference has it; the processor exempts it.
      listOf("windows.foundation.Uri", "RUNTIME_CLASS", "Windows.Foundation.Uri", "ABSENT"),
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
      // Review of #632: named by `AppInfo.StaticInterfaces` and by an `ActivationFactory`'s
      // `FACTORY_INTERFACE`; a composable class's default interface stays an ordinary one.
      listOf(
        "windows.applicationmodel.IAppInfoStatics",
        "INTERFACE",
        "Windows.ApplicationModel.IAppInfoStatics",
        "ACTIVATION",
      ),
      listOf(
        "windows.networking.vpn.IVpnRouteFactory",
        "INTERFACE",
        "Windows.Networking.Vpn.IVpnRouteFactory",
        "ACTIVATION",
      ),
      // Exclusive to its runtime classes, so CsWinRT keeps it internal.
      listOf(
        "windows.ui.composition.IVisual",
        "INTERFACE",
        "Windows.UI.Composition.IVisual",
        "ABSENT",
      ),
      // Absent from the 19041 reference, and from the 26100 CsWinRT 3 one.
      listOf(
        "windows.storage.provider.IStorageProviderUICommand",
        "INTERFACE",
        "Windows.Storage.Provider.IStorageProviderUICommand",
        "ABSENT",
      ),
      listOf(
        "windows.devices.alljoyn.AllJoynAuthenticationMechanism",
        "ENUM",
        "Windows.Devices.AllJoyn.AllJoynAuthenticationMechanism",
        "ABSENT",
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
      mapOf(
        "INTERFACE" to 5074,
        "RUNTIME_CLASS" to 2927,
        "ENUM" to 1278,
        "DELEGATE" to 57,
      ),
      kinds,
      "expected every annotated type with a TYPE_NAME, and only those",
    )
    // Review of #632: every interface a runtime class activates through is marked hidden from C#,
    // and every other Windows SDK type the pinned C# references do not both make public.
    assertEquals(
      mapOf("ACTIVATION" to 1201, "ABSENT" to 3643),
      entries.filter { it.size == 4 }.groupingBy { it[3] }.eachCount(),
      "expected the activation interfaces and the absent types marked, and nothing else",
    )
  }

  /**
   * ADR-246 decision 1 counts a projection an included build substitutes under another name, so its
   * types are named too. `:sdk` is one: a project of another group and name, carrying the published
   * klib. The table used to be a header alone here, and every type skipped as unnamed.
   */
  @Test
  fun `the table reads a projection substituted under another name`(@TempDir dir: File) {
    fixture(dir, winrt = true)
    File(dir, "settings.gradle").appendText("\ninclude ':sdk'\n")
    File(dir, "build.gradle").appendText(
      """

      configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
          substitute(module('io.github.compose-fluent:winrt-projections-windows-sdk'))
            .using(project(':sdk'))
        }
      }
      """.trimIndent(),
    )
    File(dir, "sdk").mkdirs()
    File(dir, "sdk/build.gradle").writeText(
      """
      import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
      import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

      group = 'fork'
      version = '1.0.0'
      repositories {
        mavenCentral()
      }
      configurations {
        published {
          canBeConsumed = false
          transitive = false
        }
        fork {
          canBeResolved = false
          attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage, 'kotlin-api'))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category, Category.LIBRARY))
            attribute(KotlinPlatformType.attribute, KotlinPlatformType.native)
            attribute(KotlinNativeTarget.konanTargetAttribute, 'mingw_x64')
          }
        }
        [published, fork].each {
          it.attributes.attribute(KotlinPlatformType.attribute, KotlinPlatformType.native)
        }
        published.attributes {
          attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage, 'kotlin-api'))
          attribute(KotlinNativeTarget.konanTargetAttribute, 'mingw_x64')
        }
      }
      dependencies {
        published 'io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0'
      }
      def klib = tasks.register('klib', Copy) {
        from(configurations.published)
        include('windows-sdk_winRTProjection.klib')
        rename { 'fork.klib' }
        into(layout.buildDirectory.dir('klib'))
      }
      artifacts {
        fork(layout.buildDirectory.file('klib/fork.klib')) {
          builtBy(klib)
        }
      }
      """.trimIndent(),
    )

    runner(dir, ":${NugetTaskNames.EXTRACT_WINRT_NAMES}").build()

    val rows: List<String> = File(dir, "build/nuget-winrt/names.tsv").readLines().drop(1)
    assertContains(
      rows,
      "windows.media.core.MediaSource\tRUNTIME_CLASS\tWindows.Media.Core.MediaSource",
      "the substituted projection's types are named; got ${rows.size} rows",
    )
  }

  /**
   * The table task under the configuration cache, as `nugetStageInterop`'s TestKit run: stored,
   * then reused with the task up to date. It resolves the klibs and the reader through dependency
   * resolution only, never KGP's `downloadKotlinNativeDistribution`, so no KSP task is needed.
   */
  @Test
  fun `the table task stores in and reuses the configuration cache`(@TempDir dir: File) {
    fixture(dir, winrt = true)
    fun run(): BuildResult =
      runner(dir, NugetTaskNames.EXTRACT_WINRT_NAMES, "--configuration-cache").build()
    val task = ":${NugetTaskNames.EXTRACT_WINRT_NAMES}"

    val stored: BuildResult = run()
    assertEquals(TaskOutcome.SUCCESS, stored.task(task)?.outcome)
    assertContains(stored.output, "Configuration cache entry stored")
    assertTrue(File(dir, "build/nuget-winrt/names.tsv").isFile, "expected the table written")

    val reused: BuildResult = run()
    assertEquals(TaskOutcome.UP_TO_DATE, reused.task(task)?.outcome)
    assertContains(reused.output, "Configuration cache entry reused")
  }

  /**
   * ADR-246 decision 1: a module whose `mingwX64` classpath does not resolve `kotlin-winrt` gets
   * no table, so its processor output cannot change, and the task is skipped without resolving the
   * reader (its repository here cannot serve it).
   */
  @Test
  fun `a module without kotlin-winrt gets no name table option`(@TempDir dir: File) {
    fixture(dir, winrt = false)

    val result: BuildResult = runner(dir, "nugetExtractWinRTNames", "printWinRTNames").build()
    val value: String = option(result)

    assertEquals(
      TaskOutcome.SKIPPED,
      result.task(":${NugetTaskNames.EXTRACT_WINRT_NAMES}")?.outcome,
    )
    assertTrue(value == "null" || value.isEmpty(), "expected no nuget.winrtNames, got `$value`")
    assertNoOtherOption(result)
    assertTrue(
      !File(dir, "build/nuget-winrt/names.tsv").exists(),
      "expected no table without kotlin-winrt",
    )
  }

  /**
   * Storing a cache entry resolves a task's file collections, `onlyIf` or not, and every
   * `mingwX64` KSP task depends on this one. The fixture's repository can't serve the reader.
   */
  @Test
  fun `a module without kotlin-winrt never resolves the reader under the configuration cache`(
    @TempDir dir: File,
  ) {
    fixture(dir, winrt = false)

    val result: BuildResult =
      runner(dir, NugetTaskNames.EXTRACT_WINRT_NAMES, "--configuration-cache").build()

    assertEquals(
      TaskOutcome.SKIPPED,
      result.task(":${NugetTaskNames.EXTRACT_WINRT_NAMES}")?.outcome,
    )
    assertContains(result.output, "Configuration cache entry stored")
  }
}
