package io.github.xxfast.kotlin.native.nuget

import com.google.devtools.ksp.gradle.KspExtension
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-246 decision 7: `nugetStageInterop` validates the producers and stages what ships, for every
 * publishing module; `nugetCompileInterop` and `packNuget` both read its output. Decisions 1 and 4:
 * `kotlin-winrt` on the mingwX64 classpath turns on the markers and the gate, whose `<B>` comes
 * from the DSL, else the resolved Windows SDK projection.
 */
class NugetStageInteropTaskTest {
  private fun project(vararg winrt: String): Project {
    val project: Project = ProjectBuilder.builder().build()
    project.plugins.apply("org.jetbrains.kotlin.multiplatform")
    project.plugins.apply("io.github.xxfast.kotlin.native.nuget")
    project.extensions.getByType(KotlinMultiplatformExtension::class.java)
      .mingwX64 { binaries { sharedLib { baseName = "test" } } }
    winrt.forEach { coordinate ->
      project.dependencies.add("mingwX64MainImplementation", coordinate)
    }
    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
    }
    (project as ProjectInternal).evaluate()
    return project
  }

  private val runtime = "io.github.compose-fluent:winrt-runtime-mingwx64:0.1.0"
  private val projection = "io.github.compose-fluent:winrt-projections-windows-sdk:10.0.22621.0"

  @Test fun `the staged dir feeds both the compile check and the pack`() {
    val project: Project = project()
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    val compile = project.tasks.getByName(NugetTaskNames.COMPILE_INTEROP) as NugetCompileInteropTask
    val pack = project.tasks.getByName(NugetTaskNames.PACK) as PackNugetTask
    val staged: File = stage.stagedDir.get().asFile
    assertEquals(setOf(staged), compile.generatedCsDirs.files)
    assertEquals(setOf(staged), pack.generatedCsDirs.files)
    val compileDeps: Set<Task> = compile.taskDependencies.getDependencies(compile)
    assertTrue(stage in compileDeps, compileDeps.toString())
    assertTrue(stage in pack.taskDependencies.getDependencies(pack))
    assertTrue(stage.taskDependencies.getDependencies(stage).none { it.name.startsWith("link") })
  }

  @Test fun `check reaches the stage task so a producer mismatch fails check`() {
    val project: Project = project()
    val check: Task = project.tasks.getByName("check")
    val compile: Task = project.tasks.getByName(NugetTaskNames.COMPILE_INTEROP)
    val stage: Task = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP)
    assertTrue(compile in check.taskDependencies.getDependencies(check))
    assertTrue(stage in compile.taskDependencies.getDependencies(compile))
  }

  @Test fun `a module without kotlin-winrt stages the first producer's bytes and no gate`() {
    val project: Project = project()
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertFalse(stage.winrtSuperset.get())
    assertNull(stage.projectionSdkBuild.orNull)
    assertNull(stage.minWindowsSdkBuild.orNull)
    val arguments: Map<String, String> = project.extensions.getByType(KspExtension::class.java).arguments
    assertEquals("false", arguments["nuget.winrtSuperset"])
    val root: File = Files.createTempDirectory("stage-plain").toFile()
    val bytes: ByteArray = "#nullable enable\r\nnamespace Demo { }\r\né".toByteArray()
    listOf("linux-x64", "win-x64").forEach { rid ->
      writeProducerContract(File(root, rid))
      File(root, "$rid/Interop.cs").writeBytes(bytes)
    }
    stage.localContractDirs.set(
      listOf("linux-x64", "win-x64").associateWith { File(root, it).path },
    )
    stage.stage()
    val staged: File = stage.stagedDir.get().asFile
    assertContentEquals(bytes, File(staged, "Interop.cs").readBytes())
    assertEquals("", File(staged, GATE_BRANCHES_FILE).readText())
  }

  @Test fun `kotlin-winrt on the mingwX64 classpath turns on the markers and the gate`() {
    val project: Project = project(runtime, projection)
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertTrue(stage.winrtSuperset.get())
    val arguments: Map<String, String> = project.extensions.getByType(KspExtension::class.java).arguments
    assertEquals("true", arguments["nuget.winrtSuperset"])
    assertEquals(22621, stage.projectionSdkBuild.get())
  }

  // A resolved graph, not only a declared coordinate: the projection arrives transitively through
  // an ordinary library, so only the walk over selected components can find it.
  @Test fun `a projection resolved transitively turns on the gate with its selected build`(
    @TempDir repo: File,
  ) {
    fun pom(group: String, name: String, version: String, dependency: String = "") {
      val dir = File(repo, "${group.replace('.', '/')}/$name/$version")
      dir.mkdirs()
      File(dir, "$name-$version.pom").writeText(
        """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <groupId>$group</groupId>
          <artifactId>$name</artifactId>
          <version>$version</version>
          <packaging>pom</packaging>
          $dependency
        </project>
        """.trimIndent(),
      )
    }
    pom("io.github.compose-fluent", "winrt-projections-windows-sdk-mingwx64", "10.0.26100.0")
    pom(
      "demo", "widgets", "1.0",
      "<dependencies><dependency><groupId>io.github.compose-fluent</groupId>" +
        "<artifactId>winrt-projections-windows-sdk-mingwx64</artifactId>" +
        "<version>10.0.26100.0</version></dependency></dependencies>",
    )
    val project: Project = ProjectBuilder.builder().build()
    project.repositories.maven { it.setUrl(repo.toURI()) }
    project.plugins.apply("org.jetbrains.kotlin.multiplatform")
    project.plugins.apply("io.github.xxfast.kotlin.native.nuget")
    project.extensions.getByType(KotlinMultiplatformExtension::class.java)
      .mingwX64 { binaries { sharedLib { baseName = "test" } } }
    project.dependencies.add("mingwX64MainImplementation", "demo:widgets:1.0")
    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
    }
    (project as ProjectInternal).evaluate()
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertTrue(stage.winrtSuperset.get())
    assertEquals(26100, stage.projectionSdkBuild.get())
  }

  // An included build's project standing in for the projection reports its own coordinates, so
  // the coordinate the build script asked for is what names it.
  @Test fun `a projection substituted by a project still turns on the gate`() {
    val root: Project = ProjectBuilder.builder().build()
    val sdk: Project = ProjectBuilder.builder().withParent(root).withName("windows-sdk").build()
    sdk.plugins.apply("org.jetbrains.kotlin.multiplatform")
    sdk.extensions.getByType(KotlinMultiplatformExtension::class.java).mingwX64()
    root.plugins.apply("org.jetbrains.kotlin.multiplatform")
    root.plugins.apply("io.github.xxfast.kotlin.native.nuget")
    root.extensions.getByType(KotlinMultiplatformExtension::class.java)
      .mingwX64 { binaries { sharedLib { baseName = "test" } } }
    root.configurations.all { configuration ->
      configuration.resolutionStrategy.dependencySubstitution { substitutions ->
        substitutions.substitute(substitutions.module(projection.substringBeforeLast(':')))
          .using(substitutions.project(":windows-sdk"))
      }
    }
    root.dependencies.add("mingwX64MainImplementation", projection)
    root.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
    }
    (sdk as ProjectInternal).evaluate()
    (root as ProjectInternal).evaluate()
    val stage = root.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertTrue(stage.winrtSuperset.get())
    assertEquals(22621, stage.projectionSdkBuild.get())
  }

  // The stage's inputs are every local producer's files, and the report reads every `win-`
  // producer beside the first producer by RID.
  @Test fun `the stage and the report read every windows producer`() {
    val project: Project = ProjectBuilder.builder().build()
    project.plugins.apply("org.jetbrains.kotlin.multiplatform")
    project.plugins.apply("io.github.xxfast.kotlin.native.nuget")
    project.extensions.getByType(KotlinMultiplatformExtension::class.java).apply {
      linuxX64 { binaries { sharedLib { baseName = "test" } } }
      mingwX64 { binaries { sharedLib { baseName = "test" } } }
    }
    project.dependencies.add("mingwX64MainImplementation", runtime)
    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
    }
    (project as ProjectInternal).evaluate()
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertEquals(setOf("linux-x64", "win-x64"), stage.localContractDirs.get().keys)
    val windows: File = File(stage.localContractDirs.get().getValue("win-x64"))
    windows.mkdirs()
    File(windows, "Interop.cs").writeText("namespace Demo { }")
    assertTrue(File(windows, "Interop.cs") in stage.contractFiles.files, "the stage misses win-x64")
    val report = project.tasks.getByName(NugetTaskNames.REPORT_DIAGNOSTICS)
      as NugetReportDiagnosticsTask
    assertTrue(windows in report.diagnosticsFiles.files, report.diagnosticsFiles.files.toString())
  }

  @Test fun `only the CsWinRT 3 branch skips a failed restore`() {
    val skipped: MutableList<String> = mutableListOf()
    gateBranchRestoreFailed("net10.0-windows10.0.26100.1", "offline", skipped::add)
    assertEquals(listOf("offline"), skipped)
    val error = assertFailsWith<GradleException> {
      gateBranchRestoreFailed("net10.0-windows10.0.19041.0", "offline", skipped::add)
    }
    assertContains(error.message.orEmpty(), "offline")
    assertEquals(1, skipped.size)
  }

  @OptIn(ExperimentalNugetWinRTApi::class)
  @Test fun `the DSL build wins over the resolved projection`() {
    val project: Project = ProjectBuilder.builder().build()
    project.plugins.apply("org.jetbrains.kotlin.multiplatform")
    project.plugins.apply("io.github.xxfast.kotlin.native.nuget")
    project.extensions.getByType(KotlinMultiplatformExtension::class.java)
      .mingwX64 { binaries { sharedLib { baseName = "test" } } }
    project.dependencies.add("mingwX64MainImplementation", runtime)
    project.dependencies.add("mingwX64MainImplementation", projection)
    val nuget: NugetExtension = project.extensions.getByType(NugetExtension::class.java)
    nuget.publish { it.packageId.set("TestLibrary") }
    nuget.winrt { it.minWindowsSdkBuild.set(19041) }
    (project as ProjectInternal).evaluate()
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertEquals(19041, stage.minWindowsSdkBuild.get())
    assertEquals(22621, stage.projectionSdkBuild.get())
    val root: File = Files.createTempDirectory("stage-dsl").toFile()
    writeProducerContract(
      File(root, "win-x64"),
      "#region knnuget winrt decl:Demo.W\npublic enum W { A = 0 }\n#endregion knnuget\n",
    )
    stage.localContractDirs.set(mapOf("win-x64" to File(root, "win-x64").path))
    stage.stage()
    val staged: String = File(stage.stagedDir.get().asFile, "Interop.cs").readText()
    assertContains(staged, "#if WINDOWS10_0_19041_0_OR_GREATER")
  }

  @Test fun `a DSL build below the projection wins and warns once`() {
    val warnings: MutableList<String> = mutableListOf()
    assertEquals(19041, resolveGateBuild(19041, 22621) { warnings += it })
    assertEquals(1, warnings.size)
    assertContains(warnings.single(), "lower than the resolved Windows SDK projection 10.0.22621.0")
    assertEquals(22621, resolveGateBuild(null, 22621) { warnings += it })
    assertEquals(26100, resolveGateBuild(26100, 22621) { warnings += it })
    assertNull(resolveGateBuild(null, null) { warnings += it })
    assertEquals(1, warnings.size)
  }

  @Test fun `kotlin-winrt without a known sdk build leaves the gate build absent`() {
    val stage: NugetStageInteropTask =
      project(runtime).tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertTrue(stage.winrtSuperset.get())
    assertNull(stage.projectionSdkBuild.orNull)
  }

  @Test fun `a gated superset stages the rewritten windows file and the gate branches`() {
    val project: Project = project(runtime, projection)
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    val root: File = Files.createTempDirectory("stage-gated").toFile()
    writeProducerContract(
      File(root, "win-x64"),
      "#region knnuget winrt decl:Demo.W\npublic enum W { A = 0 }\n#endregion knnuget\n",
    )
    stage.localContractDirs.set(mapOf("win-x64" to File(root, "win-x64").path))
    stage.stage()
    val staged: File = stage.stagedDir.get().asFile
    assertEquals(
      "#if WINDOWS10_0_22621_0_OR_GREATER\npublic enum W { A = 0 }\n#endif\n",
      File(staged, "Interop.cs").readText(),
    )
    assertEquals(
      listOf("net10.0-windows10.0.22621.0", "net10.0-windows10.0.26100.1"),
      File(staged, GATE_BRANCHES_FILE).readLines(),
    )
  }

  @Test fun `a gate branch csproj enables windows targeting and pins CsWinRT 3 only on dot one`() {
    val files: List<File> = listOf(File("Interop.cs"))
    val two: String =
      generateGateBranchCsproj(files, emptyMap(), emptyList(), "net10.0-windows10.0.19041.0")
    assertContains(two, "<TargetFrameworks>net10.0-windows10.0.19041.0</TargetFrameworks>")
    assertContains(two, "<EnableWindowsTargeting>true</EnableWindowsTargeting>")
    assertFalse(two.contains("CsWinRT"))
    val three: String =
      generateGateBranchCsproj(files, emptyMap(), emptyList(), "net10.0-windows10.0.26100.1")
    assertContains(three, "<WindowsSdkPackageVersion>10.0.26100.88-preview</WindowsSdkPackageVersion>")
    assertContains(three, """<PackageReference Include="Microsoft.Windows.CsWinRT" Version="3.0.0-preview.261104.1" />""")
    assertContains(three, "CS1591;NETSDK1229")
    val checkLines: Int = generateCheckCsproj(files, emptyMap(), emptyList()).lines().size
    assertEquals(checkLines + 2, two.lines().size)
  }

  /**
   * Review of #632: the 19041 branch compiles against the reference the WinRT name table's
   * `ABSENT` marks were read from, not whichever version the host's SDK bundles. Any other build
   * keeps the SDK's choice.
   */
  @Test fun `the 19041 gate branch pins the Windows SDK reference the marks were read from`() {
    val files: List<File> = listOf(File("Interop.cs"))
    val pinned: String =
      generateGateBranchCsproj(files, emptyMap(), emptyList(), "net10.0-windows10.0.19041.0")
    assertContains(pinned, "<WindowsSdkPackageVersion>10.0.19041.57</WindowsSdkPackageVersion>")
    val floating: String =
      generateGateBranchCsproj(files, emptyMap(), emptyList(), "net10.0-windows10.0.22621.0")
    assertFalse(floating.contains("WindowsSdkPackageVersion"))
  }

  @Test fun `the winrt block needs an opt-in from a kotlin build script`(@TempDir dir: File) {
    File(dir, "settings.gradle.kts").writeText("rootProject.name = \"winrt-opt-in-probe\"")
    val optInLine: String =
      "@file:OptIn(io.github.xxfast.kotlin.native.nuget.ExperimentalNugetWinRTApi::class)\n"
    fun script(optIn: Boolean): String = (if (optIn) optInLine else "") +
      """
      |plugins {
      |  id("org.jetbrains.kotlin.multiplatform")
      |  id("io.github.xxfast.kotlin.native.nuget")
      |}
      |nuget { winrt { minWindowsSdkBuild.set(19041) } }
      """.trimMargin()
    File(dir, "build.gradle.kts").writeText(script(optIn = false))
    val refused: String = GradleRunner.create().withProjectDir(dir).withPluginClasspath()
      .withArguments("help").buildAndFail().output
    assertContains(refused, "superset package (`nuget { winrt {} }`) is experimental")
    File(dir, "build.gradle.kts").writeText(script(optIn = true))
    GradleRunner.create().withProjectDir(dir).withPluginClasspath().withArguments("help").build()
  }

  // Finding 9 of the slice 3 review: the detection is one provider over each mingw configuration's
  // `rootComponent`, so it stores in the configuration cache and the second run reuses the entry.
  @Test fun `the kotlin-winrt detection stores in and reuses the configuration cache`(
    @TempDir dir: File,
  ) {
    File(dir, "settings.gradle").writeText("rootProject.name = 'winrt-cache-probe'")
    File(dir, "build.gradle").writeText(
      """
      plugins {
        id 'org.jetbrains.kotlin.multiplatform'
        id 'io.github.xxfast.kotlin.native.nuget'
      }
      kotlin { mingwX64 { binaries { sharedLib() } } }
      dependencies {
        mingwX64MainImplementation '$runtime'
        mingwX64MainImplementation '$projection'
      }
      nuget {
        publish {
          packageId.set('WinrtProbe')
          version.set('1.0.0')
          authors.set('Test')
          description.set('Test')
        }
      }
      def stage = tasks.named('nugetStageInterop').get()
      tasks.register('printWinrt') {
        inputs.property('superset', stage.winrtSuperset)
        inputs.property('projection', stage.projectionSdkBuild)
        doLast { current ->
          def found = current.inputs.properties
          println('WINRT=' + found.superset + ',' + found.projection)
        }
      }
      """.trimIndent(),
    )
    fun run(): String = GradleRunner.create().withProjectDir(dir).withPluginClasspath()
      .withArguments("printWinrt", "--configuration-cache", "--stacktrace").build().output
    val stored: String = run()
    assertContains(stored, "WINRT=true,22621")
    assertContains(stored, "Configuration cache entry stored")
    val reused: String = run()
    assertContains(reused, "WINRT=true,22621")
    assertContains(reused, "Configuration cache entry reused")
  }

  // `nugetStageInterop` itself under the configuration cache. The producer sits where KSP writes
  // it, and the KSP task is excluded so no processor runs (it would also pull in KGP's
  // `downloadKotlinNativeDistribution`, whose own state the cache cannot store in a TestKit home).
  // A DSL build below the resolved projection warns, a rerun is up to date, and a changed producer
  // stages again.
  @Test fun `the stage task caches, stays up to date and restages a changed producer`(
    @TempDir dir: File,
  ) {
    File(dir, "settings.gradle").writeText("rootProject.name = 'winrt-stage-probe'")
    File(dir, "build.gradle").writeText(
      """
      plugins {
        id 'org.jetbrains.kotlin.multiplatform'
        id 'io.github.xxfast.kotlin.native.nuget'
      }
      kotlin { mingwX64 { binaries { sharedLib() } } }
      dependencies {
        mingwX64MainImplementation '$runtime'
        mingwX64MainImplementation '$projection'
      }
      nuget {
        winrt { minWindowsSdkBuild.set(19041) }
        publish {
          packageId.set('WinrtStage')
          version.set('1.0.0')
          authors.set('Test')
          description.set('Test')
        }
      }
      """.trimIndent(),
    )
    val producer = File(dir, "build/generated/ksp/mingwX64/mingwX64Main/resources")
    producer.mkdirs()
    File(producer, "ForwardAbi.json").writeText("""{"schemaVersion":1,"abi":[]}""")
    fun write(name: String) = File(producer, "Interop.cs")
      .writeText("#region knnuget winrt decl:Demo.$name\nclass $name { }\n#endregion knnuget\n")
    val staged = File(dir, "build/$STAGED_DIR/$INTEROP_FILE")
    fun run(): BuildResult = GradleRunner.create().withProjectDir(dir).withPluginClasspath()
      .withArguments(
        NugetTaskNames.STAGE_INTEROP, "-x", "kspKotlinMingwX64", "--configuration-cache",
        "--stacktrace",
      )
      .build()
    val task = ":${NugetTaskNames.STAGE_INTEROP}"

    write("First")
    val stored: BuildResult = run()
    assertEquals(TaskOutcome.SUCCESS, stored.task(task)?.outcome)
    assertContains(stored.output, "Configuration cache entry stored")
    assertContains(stored.output, "minWindowsSdkBuild = 19041 } } is lower than the resolved")
    assertContains(staged.readText(), "#if WINDOWS10_0_19041_0_OR_GREATER\nclass First")

    val reused: BuildResult = run()
    assertEquals(TaskOutcome.UP_TO_DATE, reused.task(task)?.outcome)
    assertContains(reused.output, "Configuration cache entry reused")

    write("Second")
    val changed: BuildResult = run()
    assertEquals(TaskOutcome.SUCCESS, changed.task(task)?.outcome)
    assertContains(staged.readText(), "class Second")
  }

  // The documented `prebuiltRuntimes` snippet names a directory only the packing host downloads, so
  // `check` on any other machine runs without it. The tree is read as soon as it is there, a
  // configuration cache entry stored without it included.
  @Test fun `a prebuiltRuntimes directory that is not there yet stages the local producer`(
    @TempDir dir: File,
  ) {
    File(dir, "settings.gradle").writeText("rootProject.name = 'prebuilt-stage-probe'")
    File(dir, "build.gradle").writeText(
      """
      plugins {
        id 'org.jetbrains.kotlin.multiplatform'
        id 'io.github.xxfast.kotlin.native.nuget'
      }
      kotlin { linuxX64 { binaries { sharedLib() } } }
      nuget {
        publish {
          packageId.set('PrebuiltStage')
          version.set('1.0.0')
          authors.set('Test')
          description.set('Test')
          prebuiltRuntimes.set(file('build/prebuilt-runtimes'))
        }
      }
      """.trimIndent(),
    )
    fun write(producer: File, name: String) {
      producer.mkdirs()
      File(producer, "ForwardAbi.json").writeText("""{"schemaVersion":1,"abi":[]}""")
      File(producer, "Interop.cs").writeText("class $name { }\n")
    }
    write(File(dir, "build/generated/ksp/linuxX64/linuxX64Main/resources"), "Local")
    fun runner(): GradleRunner = GradleRunner.create().withProjectDir(dir).withPluginClasspath()
      .withArguments(
        NugetTaskNames.STAGE_INTEROP, "-x", "kspKotlinLinuxX64", "--configuration-cache",
      )

    val absent: BuildResult = runner().build()
    assertEquals(TaskOutcome.SUCCESS, absent.task(":${NugetTaskNames.STAGE_INTEROP}")?.outcome)
    assertEquals("class Local { }\n", File(dir, "build/$STAGED_DIR/$INTEROP_FILE").readText())

    write(File(dir, "build/prebuilt-runtimes/osx-arm64"), "Other")
    assertContains(runner().buildAndFail().output, "Forward package contract differs")
  }

  // ADR-246 decision 7's synthetic producer: a winrt-tagged region with a stub NugetWinRT, a
  // `#if CSWINRT3_0` block and an unsafe member, plus a Windows-only ByteArray helper, beside a
  // Linux producer without them. The staged file must compile on all three branches.
  private val syntheticWindows: String = """
    |#nullable enable
    |#region knnuget helper:usings
    |using System;
    |using System.Runtime.InteropServices;
    |#endregion knnuget
    |
    |#region knnuget namespace:Demo
    |namespace Demo
    |{
    |    #region knnuget decl:Demo.Common
    |    public static class Common
    |    {
    |        [DllImport("kn_demo", CallingConvention = CallingConvention.Cdecl, EntryPoint = "kn_demo_common")]
    |        private static extern int Native_common();
    |
    |        /// <summary>Common.</summary>
    |        public static int Value() => Native_common();
    |    }
    |    #endregion knnuget
    |
    |    #region knnuget winrt decl:Demo.NugetWinRT
    |    internal static class NugetWinRT
    |    {
    |#if CSWINRT3_0
    |        internal const int Version = 3;
    |#else
    |        internal const int Version = 2;
    |#endif
    |        internal static unsafe int Read(int* value) => *value;
    |
    |        internal static bool Open(global::Windows.Media.Core.MediaSource source) => source.IsOpen;
    |    }
    |    #endregion knnuget
    |
    |    #region knnuget helper:Demo.NugetBytesNative
    |    internal static class NugetBytesNative
    |    {
    |        [DllImport("kn_demo", CallingConvention = CallingConvention.Cdecl, EntryPoint = "kn_demo_bytes_count")]
    |        internal static extern int Count(IntPtr handle);
    |    }
    |    #endregion knnuget
    |}
    |#endregion knnuget
    |
  """.trimMargin()

  private val syntheticLinux: String = syntheticWindows
    .substringBefore("    #region knnuget winrt decl:Demo.NugetWinRT") + "}\n#endregion knnuget\n"

  private fun compileSynthetic(windows: String): NugetCompileInteropTask {
    val project: Project = ProjectBuilder.builder().build()
    val root: File = Files.createTempDirectory("synthetic-prebuilt").toFile()
    File(root, "linux-x64").mkdirs()
    File(root, "linux-x64/Interop.cs").writeText(syntheticLinux.replace("\n", "\r\n"))
    File(root, "linux-x64/ForwardAbi.json")
      .writeText("""{"schemaVersion":1,"abi":["kn_demo_common() -> int"]}""")
    File(root, "win-x64").mkdirs()
    File(root, "win-x64/Interop.cs").writeText(windows)
    File(root, "win-x64/ForwardAbi.json")
      .writeText(
        """{"schemaVersion":1,"abi":["kn_demo_bytes_count(in pointer) -> int","kn_demo_common() -> int"]}""",
      )
    val stage = project.tasks.create("stage", NugetStageInteropTask::class.java)
    stage.prebuiltRuntimesDir.set(root)
    stage.winrtSuperset.set(true)
    stage.minWindowsSdkBuild.set(19041)
    stage.stagedDir.set(Files.createTempDirectory("synthetic-staged").toFile())
    stage.stage()
    val staged: String = File(stage.stagedDir.get().asFile, "Interop.cs").readText()
    assertEquals(1, Regex("#if WINDOWS10_0_19041_0_OR_GREATER").findAll(staged).count(), staged)

    val compile = project.tasks.create("compile", NugetCompileInteropTask::class.java)
    compile.generatedCsDirs.from(stage.stagedDir)
    compile.gateBranchesFile.set(stage.gateBranchesFile)
    compile.projectDir.set(Files.createTempDirectory("synthetic-compile").toFile())
    compile.dependencyVersions.set(emptyMap())
    compile.dependencySources.set(emptyList())
    compile.strictCompileCheck.set(true)
    return compile
  }

  @Test fun `a synthetic superset compiles on the floor and both gate branches`() {
    dotnetForTest()
    val compile: NugetCompileInteropTask = compileSynthetic(syntheticWindows)
    compile.compile()
    val out: File = compile.projectDir.get().asFile
    assertTrue(File(out, "bin/Debug/net10.0/interop-check.dll").isFile)
    listOf("net10.0-windows10.0.19041.0", "net10.0-windows10.0.26100.1").forEach { framework ->
      assertTrue(File(out, "$framework/bin/Debug/$framework/interop-check.dll").isFile)
    }
  }

  @Test fun `a compile error only the gate branch sees fails the check`() {
    dotnetForTest()
    val broken: String = syntheticWindows.replace("source.IsOpen", "source.NoSuchMember")
    val error = assertFailsWith<GradleException> { compileSynthetic(broken).compile() }
    assertContains(error.message.orEmpty(), "net10.0-windows10.0.19041.0 gate branch")
  }
}
