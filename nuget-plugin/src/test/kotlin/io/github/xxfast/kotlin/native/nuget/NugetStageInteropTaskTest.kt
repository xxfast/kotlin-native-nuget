package io.github.xxfast.kotlin.native.nuget

import com.google.devtools.ksp.gradle.KspExtension
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.GradleRunner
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
    assertNull(stage.gateBuild.orNull)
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
    assertEquals(22621, stage.gateBuild.get())
  }

  @OptIn(ExperimentalNugetWinRTApi::class)
  @Test fun `the DSL build wins over the resolved projection`() {
    val project: Project = ProjectBuilder.builder().build()
    project.plugins.apply("org.jetbrains.kotlin.multiplatform")
    project.plugins.apply("io.github.xxfast.kotlin.native.nuget")
    project.extensions.getByType(KotlinMultiplatformExtension::class.java)
      .mingwX64 { binaries { sharedLib { baseName = "test" } } }
    project.dependencies.add("mingwX64MainImplementation", runtime)
    val nuget: NugetExtension = project.extensions.getByType(NugetExtension::class.java)
    nuget.publish { it.packageId.set("TestLibrary") }
    nuget.winrt { it.minWindowsSdkBuild.set(19041) }
    (project as ProjectInternal).evaluate()
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertEquals(19041, stage.gateBuild.get())
  }

  @Test fun `kotlin-winrt without a known sdk build leaves the gate build absent`() {
    val stage: NugetStageInteropTask =
      project(runtime).tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertTrue(stage.winrtSuperset.get())
    assertNull(stage.gateBuild.orNull)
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
    assertEquals(checkLines + 1, two.lines().size)
  }

  @Test fun `compileTargetFrameworks returns a windows package framework verbatim`() {
    assertEquals(
      listOf("net10.0-windows10.0.19041.0"),
      compileTargetFrameworks("net10.0-windows10.0.19041.0", "10.0.100"),
    )
    assertEquals(
      listOf("net10.0-windows10.0.26100.1"),
      compileTargetFrameworks("net10.0-windows10.0.26100.1", "11.0.100"),
    )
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
    stage.gateBuild.set(19041)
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
