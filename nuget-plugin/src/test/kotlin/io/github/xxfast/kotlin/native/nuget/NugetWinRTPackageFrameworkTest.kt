package io.github.xxfast.kotlin.native.nuget

import com.google.devtools.ksp.gradle.KspExtension
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-246 decision 6 (slice 10): a Windows-only package target framework as an opt-in, the
 * `projection(...)` DSL for a WinRT namespace outside the Windows SDK projection, the nuspec
 * dependency group per framework, `EnableWindowsTargeting` wherever a Windows framework is
 * restored or built, and the `kotlin-winrt` version guard (ADR-245).
 */
@OptIn(ExperimentalNugetWinRTApi::class)
class NugetWinRTPackageFrameworkTest {
  private val runtime = "io.github.compose-fluent:winrt-runtime-mingwx64:0.1.0"
  private val sdk = "io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0"
  private val appSdk = "Microsoft.WindowsAppSDK"
  private val files: List<File> = listOf(File("Interop.cs"))

  private fun project(
    vararg winrt: String,
    targets: KotlinMultiplatformExtension.() -> Unit = {
      mingwX64 { binaries { sharedLib { baseName = "test" } } }
    },
    configure: (NugetExtension) -> Unit = {},
  ): Project {
    val project: Project = ProjectBuilder.builder().build()
    project.plugins.apply("org.jetbrains.kotlin.multiplatform")
    project.plugins.apply("io.github.xxfast.kotlin.native.nuget")
    project.extensions.getByType(KotlinMultiplatformExtension::class.java).targets()
    winrt.forEach { coordinate ->
      project.dependencies.add("mingwX64MainImplementation", coordinate)
    }
    val nuget: NugetExtension = project.extensions.getByType(NugetExtension::class.java)
    nuget.publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
    }
    configure(nuget)
    (project as ProjectInternal).evaluate()
    return project
  }

  private fun messages(error: Throwable): String =
    generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString("\n")

  // --- The package target framework ---------------------------------------------------------

  @Test fun `a four-part windows package target framework is accepted`() {
    listOf(
      "net10.0-windows10.0.19041.0",
      "net11.0-windows10.0.22621.0",
      "net10.0-windows10.0.26100.1",
    ).forEach { framework -> assertEquals(framework, validateTargetFramework(framework)) }
  }

  @Test fun `any other windows spelling fails naming the four-part form`() {
    listOf(
      "net10.0-windows",
      "net10.0-windows7.0",
      "net10.0-windows10.0.19041",
      "net10.0-windows10.0.19041.2",
      "net10.0-windows10.0.19041.0.0",
      "net10.0-Windows10.0.19041.0",
      // A padded build is another folder and assets key than the one NuGet normalises to.
      "net10.0-windows10.0.019041.0",
      "net010.0-windows10.0.19041.0",
    ).forEach { framework ->
      val error = assertFailsWith<GradleException>(framework) { validateTargetFramework(framework) }
      assertContains(error.message.orEmpty(), "'$framework'")
      assertContains(error.message.orEmpty(), "netX.0-windows10.0.<B>.0")
    }
  }

  @Test fun `a windows framework below net10 or below the first Windows 10 build fails`() {
    val net9: GradleException = assertFailsWith<GradleException> {
      validateTargetFramework("net9.0-windows10.0.19041.0")
    }
    assertContains(net9.message.orEmpty(), "ADR-188")
    val old: GradleException = assertFailsWith<GradleException> {
      validateTargetFramework("net10.0-windows10.0.9600.0")
    }
    assertContains(old.message.orEmpty(), "10240")
  }

  // The plugin pins the CsWinRT 3.0 preview for one Windows SDK build, so only that `.1` compiles.
  @Test fun `a dot one framework is accepted only for the build CsWinRT 3 is pinned for`() {
    val error = assertFailsWith<GradleException> {
      validateTargetFramework("net10.0-windows10.0.22621.1")
    }
    assertContains(error.message.orEmpty(), "net10.0-windows10.0.26100.1")
    assertContains(error.message.orEmpty(), "CsWinRT 3")
  }

  @Test fun `a windows package target framework flows to every task that names one`() {
    val framework = "net10.0-windows10.0.19041.0"
    val project: Project = project { nuget ->
      nuget.targetFramework.set(framework)
      nuget.dependencies { deps -> deps.dependency("Serilog", version = "3.1.1") { it.bind { } } }
    }
    assertEquals(
      List(6) { framework },
      listOf(
        (project.tasks.getByName("nugetGenerateRestoreProject") as NugetGenerateRestoreProjectTask)
          .targetFramework.get(),
        (project.tasks.getByName("nugetRestore") as NugetRestoreTask).targetFramework.get(),
        (project.tasks.getByName("nugetExtractApi") as NugetExtractApiTask).targetFramework.get(),
        (project.tasks.getByName("nugetStageInterop") as NugetStageInteropTask)
          .targetFramework.get(),
        (project.tasks.getByName("nugetCompileInterop") as NugetCompileInteropTask)
          .targetFramework.get(),
        (project.tasks.getByName("packNuget") as PackNugetTask).targetFramework.get(),
      ),
    )
  }

  // --- The compile check under a Windows floor ----------------------------------------------

  @Test fun `the framework sweep keeps the windows platform on every major`() {
    assertEquals(
      listOf("net10.0-windows10.0.19041.0", "net11.0-windows10.0.19041.0"),
      compileTargetFrameworks("net10.0-windows10.0.19041.0", "11.0.100"),
    )
    assertEquals(
      listOf("net10.0-windows10.0.26100.1"),
      compileTargetFrameworks("net10.0-windows10.0.26100.1", "10.0.301"),
    )
  }

  @Test fun `a windows floor csproj enables windows targeting and the default floor does not`() {
    val floor: String = generateCheckCsproj(files, emptyMap(), emptyList())
    assertFalse(floor.contains("EnableWindowsTargeting"), floor)
    val windows: String = generateCheckCsproj(
      files, emptyMap(), emptyList(), targetFramework = "net10.0-windows10.0.19041.0",
    )
    assertContains(windows, "<EnableWindowsTargeting>true</EnableWindowsTargeting>")
    assertFalse(windows.contains("CsWinRT"), windows)
    val three: String = generateCheckCsproj(
      files, emptyMap(), emptyList(), targetFramework = "net10.0-windows10.0.26100.1",
    )
    assertContains(three, "<EnableWindowsTargeting>true</EnableWindowsTargeting>")
    assertContains(
      three,
      "<WindowsSdkPackageVersion>10.0.26100.88-preview</WindowsSdkPackageVersion>",
    )
    assertContains(
      three,
      """<PackageReference Include="Microsoft.Windows.CsWinRT" Version="3.0.0-preview.261104.1" />""",
    )
    assertContains(three, "CS1591;NETSDK1229")
  }

  @Test fun `the gate branches are the windows consumers the floor does not already compile`() {
    val three = "net10.0-windows10.0.26100.1"
    assertEquals(
      listOf("net10.0-windows10.0.19041.0", three),
      winrtGateFrameworks("net10.0", 19041),
    )
    // The floor is the 2.x branch already.
    assertEquals(listOf(three), winrtGateFrameworks("net10.0-windows10.0.19041.0", 19041))
    assertEquals(listOf(three), winrtGateFrameworks("net10.0-windows10.0.22621.0", 19041))
    // A floor below the gate: its consumers at the gate build compile the gated members.
    assertEquals(
      listOf("net10.0-windows10.0.19041.0", three),
      winrtGateFrameworks("net10.0-windows10.0.17763.0", 19041),
    )
    // No `.0` consumer restores a `.1` package, and the floor is the 3.0 branch.
    assertEquals(emptyList(), winrtGateFrameworks(three, 19041))
    // A 26100.1 consumer cannot restore a package above 26100.
    assertEquals(emptyList(), winrtGateFrameworks("net10.0-windows10.0.27000.0", 19041))
    assertEquals(
      listOf("net11.0-windows10.0.19041.0", "net11.0-windows10.0.26100.1"),
      winrtGateFrameworks("net11.0", 19041),
    )
  }

  @Test fun `the gate framework is the lowest one that compiles the gated members`() {
    assertEquals("net10.0-windows10.0.19041.0", winrtGateFramework("net10.0", 19041))
    assertEquals(
      "net10.0-windows10.0.19041.0",
      winrtGateFramework("net10.0-windows10.0.17763.0", 19041),
    )
    assertEquals(
      "net10.0-windows10.0.22621.0",
      winrtGateFramework("net10.0-windows10.0.22621.0", 19041),
    )
    assertEquals(
      "net10.0-windows10.0.26100.1",
      winrtGateFramework("net10.0-windows10.0.26100.1", 19041),
    )
  }

  @Test fun `a gated superset stages the gate framework beside the gate branches`() {
    val project: Project = project(runtime, sdk) { nuget ->
      nuget.targetFramework.set("net10.0-windows10.0.22621.0")
    }
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    val root: File = Files.createTempDirectory("stage-windows").toFile()
    writeProducerContract(
      File(root, "win-x64"),
      "#region knnuget winrt decl:Demo.W\npublic enum W { A = 0 }\n#endregion knnuget\n",
    )
    stage.localContractDirs.set(mapOf("win-x64" to File(root, "win-x64").path))
    stage.stage()
    val staged: File = stage.stagedDir.get().asFile
    assertContains(File(staged, "Interop.cs").readText(), "#if WINDOWS10_0_19041_0_OR_GREATER")
    assertEquals(
      listOf("net10.0-windows10.0.26100.1"),
      File(staged, GATE_BRANCHES_FILE).readLines(),
    )
    assertEquals("net10.0-windows10.0.22621.0", stage.gateFrameworkFile.get().asFile.readText())
  }

  @Test fun `an ungated module stages an empty gate framework`() {
    val project: Project = project()
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    val root: File = Files.createTempDirectory("stage-plain").toFile()
    writeProducerContract(File(root, "win-x64"))
    stage.localContractDirs.set(mapOf("win-x64" to File(root, "win-x64").path))
    stage.stage()
    assertEquals("", stage.gateFrameworkFile.get().asFile.readText())
  }

  // --- The reverse restore project ----------------------------------------------------------

  @Test fun `the restore project enables windows targeting only under a windows framework`() {
    fun csproj(framework: String): String = generateCsproj(
      ids = listOf("Serilog"),
      versions = mapOf("Serilog" to "3.1.1"),
      sources = emptyMap(),
      targetFramework = framework,
      rids = listOf("win-x64", "linux-x64"),
    )
    assertFalse(csproj("net10.0").contains("EnableWindowsTargeting"))
    listOf("net10.0-windows10.0.19041.0", "net10.0-windows10.0.26100.1").forEach { framework ->
      val text: String = csproj(framework)
      assertContains(text, "<TargetFramework>$framework</TargetFramework>")
      assertContains(text, "<EnableWindowsTargeting>true</EnableWindowsTargeting>")
    }
  }

  // --- projection(...) ----------------------------------------------------------------------

  private fun NugetExtension.windowsAppSdk() {
    winrt {
      it.projection(namespace = "Microsoft.UI", packageId = appSdk, version = "1.6.250205002")
    }
  }

  @Test fun `a declared projection reaches the processor, the compile check and the pack`() {
    val project: Project = project(runtime, sdk) { nuget ->
      nuget.windowsAppSdk()
      nuget.winrt {
        it.projection(
          namespace = "Microsoft.Windows",
          packageId = appSdk,
          version = "1.6.250205002",
        )
      }
    }
    val arguments: Map<String, String> =
      project.extensions.getByType(KspExtension::class.java).arguments
    assertEquals("Microsoft.UI,Microsoft.Windows", arguments["nuget.winrtProjections"])
    val expected: Map<String, String> = mapOf(appSdk to "1.6.250205002")
    val compile = project.tasks.getByName(NugetTaskNames.COMPILE_INTEROP) as NugetCompileInteropTask
    assertEquals(expected, compile.winrtProjections.get())
    val pack = project.tasks.getByName(NugetTaskNames.PACK) as PackNugetTask
    assertEquals(expected, pack.winrtProjections.get())
    val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
    assertEquals(stage.gateFrameworkFile.get().asFile, pack.gateFrameworkFile.get().asFile)
  }

  @Test fun `no projection leaves the option empty and the tasks without one`() {
    val project: Project = project()
    val arguments: Map<String, String> =
      project.extensions.getByType(KspExtension::class.java).arguments
    assertEquals("", arguments["nuget.winrtProjections"])
    val compile = project.tasks.getByName(NugetTaskNames.COMPILE_INTEROP) as NugetCompileInteropTask
    assertEquals(emptyMap(), compile.winrtProjections.get())
  }

  @Test fun `a projection is validated when a task reads it, never when it is declared`() {
    val cases: List<Pair<(NugetWinRTConfig) -> Unit, String>> = listOf(
      { config: NugetWinRTConfig ->
        config.projection(namespace = "Windows.UI.Xaml", packageId = "Some.Uwp", version = "1.0.0")
      } to "Windows SDK projection",
      { config: NugetWinRTConfig ->
        config.projection(namespace = "Windows", packageId = "Some.Sdk", version = "1.0.0")
      } to "Windows SDK projection",
      { config: NugetWinRTConfig ->
        config.projection(namespace = "", packageId = appSdk, version = "1.0.0")
      } to "namespace",
      { config: NugetWinRTConfig ->
        config.projection(namespace = "Microsoft.UI.", packageId = appSdk, version = "1.0.0")
      } to "namespace",
      { config: NugetWinRTConfig ->
        config.projection(namespace = "Microsoft.UI", packageId = "", version = "1.0.0")
      } to "packageId",
      { config: NugetWinRTConfig ->
        config.projection(namespace = "Microsoft.UI", packageId = appSdk, version = " ")
      } to "version",
      { config: NugetWinRTConfig ->
        config.projection(namespace = "Microsoft.UI", packageId = appSdk, version = "1.6.0")
        config.projection(namespace = "Microsoft.Windows", packageId = appSdk, version = "1.7.0")
      } to "two versions",
      { config: NugetWinRTConfig ->
        config.projection(namespace = "Microsoft.UI", packageId = appSdk, version = "1.6.0")
        config.projection(
          namespace = "Microsoft.UI",
          packageId = "Other.Package",
          version = "1.6.0",
        )
      } to "declared twice",
    )
    cases.forEach { (declare, expected) ->
      // Declaring never throws: `gradlew help` on any host still configures.
      val project: Project = project(runtime, sdk) { nuget -> nuget.winrt { declare(it) } }
      val pack = project.tasks.getByName(NugetTaskNames.PACK) as PackNugetTask
      val error = assertFailsWith<Throwable>(expected) { pack.winrtProjections.get() }
      val text: String = messages(error)
      assertContains(text, "[nuget]")
      assertContains(text, expected)
      assertContains(text, "projection(")
    }
  }

  @Test fun `declaring one projection twice the same way is one projection`() {
    val project: Project = project(runtime, sdk) { nuget ->
      nuget.windowsAppSdk()
      nuget.windowsAppSdk()
    }
    val pack = project.tasks.getByName(NugetTaskNames.PACK) as PackNugetTask
    assertEquals(mapOf(appSdk to "1.6.250205002"), pack.winrtProjections.get())
    val arguments: Map<String, String> =
      project.extensions.getByType(KspExtension::class.java).arguments
    assertEquals("Microsoft.UI", arguments["nuget.winrtProjections"])
  }

  @Test fun `a projection package is referenced compile-only on windows frameworks alone`() {
    val projections: Map<String, String> = mapOf(appSdk to "1.6.250205002")
    val reference =
      """<PackageReference Include="$appSdk" Version="1.6.250205002" IncludeAssets="compile" />"""
    val floor: String =
      generateCheckCsproj(files, emptyMap(), emptyList(), projections = projections)
    assertFalse(floor.contains(appSdk), floor)
    listOf("net10.0-windows10.0.19041.0", "net10.0-windows10.0.26100.1").forEach { framework ->
      val branch: String = generateGateBranchCsproj(
        files, emptyMap(), emptyList(), framework, projections = projections,
      )
      assertContains(branch, reference)
      val windowsFloor: String = generateCheckCsproj(
        files, emptyMap(), emptyList(), targetFramework = framework, projections = projections,
      )
      assertContains(windowsFloor, reference)
    }
  }

  // --- The nuspec dependency groups ---------------------------------------------------------

  private val ranges: Map<String, String> = mapOf("Serilog" to "[3.1.1]")
  private val projections: Map<String, String> = mapOf(appSdk to "1.6.250205002")

  @Test fun `the default package gains a windows group holding the projection packages`() {
    assertEquals(
      mapOf(
        "net10.0" to ranges,
        "net10.0-windows10.0.19041.0" to ranges + projections,
      ),
      nuspecDependencyGroups("net10.0", "net10.0-windows10.0.19041.0", ranges, projections),
    )
  }

  @Test fun `without a projection or a gate there is the one group as before`() {
    val one: Map<String, Map<String, String>> = mapOf("net10.0" to ranges)
    assertEquals(
      one,
      nuspecDependencyGroups("net10.0", "net10.0-windows10.0.19041.0", ranges, emptyMap()),
    )
    assertEquals(one, nuspecDependencyGroups("net10.0", null, ranges, projections))
    assertEquals(one, nuspecDependencyGroups("net10.0", null, ranges, emptyMap()))
  }

  @Test fun `a windows package holds the projection packages in its own group when it gates there`() {
    val floor = "net10.0-windows10.0.22621.0"
    assertEquals(
      mapOf(floor to ranges + projections),
      nuspecDependencyGroups(floor, floor, ranges, projections),
    )
    val low = "net10.0-windows10.0.17763.0"
    assertEquals(
      mapOf(low to ranges, "net10.0-windows10.0.19041.0" to ranges + projections),
      nuspecDependencyGroups(low, "net10.0-windows10.0.19041.0", ranges, projections),
    )
  }

  private fun pack(configure: (PackNugetTask, File) -> Unit): String {
    val project: Project = ProjectBuilder.builder().build()
    val task: PackNugetTask = project.tasks.create("packNuget", PackNugetTask::class.java)
    val csDir: File = Files.createTempDirectory("ksp-cs").toFile()
    File(csDir, "Interop.cs").writeText("// forward bindings\n")
    val outputDir: File = Files.createTempDirectory("pack-out").toFile()
    task.packageId.set("TestLibrary")
    task.packageVersion.set("1.0.0")
    task.authors.set("Test Author")
    task.packageDescription.set("Test description")
    task.nativeLibDirs.set(emptyMap())
    task.outputDir.set(outputDir)
    task.runtimesOutputDir.set(Files.createTempDirectory("runtimes-out").toFile())
    task.generatedCsDirs.from(csDir)
    task.dependencyVersions.set(mapOf("MimeMapping" to "4.0.0"))
    configure(task, csDir)
    task.pack()
    return File(outputDir, "TestLibrary.1.0.0/TestLibrary.nuspec").readText()
  }

  @Test fun `pack writes the windows dependency group after the floor's`() {
    val nuspec: String = pack { task, dir ->
      val gate = File(dir, GATE_FRAMEWORK_FILE)
      gate.writeText("net10.0-windows10.0.19041.0")
      task.gateFrameworkFile.set(gate)
      task.winrtProjections.set(projections)
    }
    val groups: List<String> = Regex("""<group targetFramework="([^"]+)">""")
      .findAll(nuspec).map { it.groupValues[1] }.toList()
    assertEquals(listOf("net10.0", "net10.0-windows10.0.19041.0"), groups)
    val windows: String = nuspec
      .substringAfter("""<group targetFramework="net10.0-windows10.0.19041.0">""")
      .substringBefore("</group>")
    assertContains(windows, """<dependency id="MimeMapping" version="[4.0.0]" />""")
    assertContains(
      windows,
      """<dependency id="$INTEROP_CONTRACT_ID" version="$INTEROP_CONTRACT_RANGE" />""",
    )
    assertContains(windows, """<dependency id="$appSdk" version="1.6.250205002" />""")
    val floor: String = nuspec.substringAfter("""<group targetFramework="net10.0">""")
      .substringBefore("</group>")
    assertFalse(floor.contains(appSdk), floor)
    // The content still ships once, under the package's own framework.
    assertContains(nuspec, """<files include="cs/net10.0/**/*.cs" buildAction="Compile" />""")
  }

  @Test fun `pack without a projection writes the nuspec it wrote before`() {
    val before: String = pack { _, _ -> }
    val ungated: String = pack { task, dir ->
      val gate = File(dir, GATE_FRAMEWORK_FILE)
      gate.writeText("")
      task.gateFrameworkFile.set(gate)
      task.winrtProjections.set(projections)
    }
    assertEquals(before, ungated)
    assertEquals(1, Regex("<group ").findAll(before).count())
  }

  @Test fun `pack lays a windows package out under its own framework`() {
    val framework = "net10.0-windows10.0.19041.0"
    val nuspec: String = pack { task, _ -> task.targetFramework.set(framework) }
    assertContains(nuspec, """<group targetFramework="$framework">""")
    assertContains(nuspec, """<files include="cs/$framework/**/*.cs" buildAction="Compile" />""")
    assertContains(nuspec, """<file src="lib/$framework/_._" target="lib/$framework/_._" />""")
  }

  // --- Warnings that speak on every pack ----------------------------------------------------

  @Test fun `a dot one package warns that dot zero consumers cannot restore it`() {
    assertEquals(emptyList(), packageWarnings("net10.0", null))
    assertEquals(emptyList(), packageWarnings("net10.0-windows10.0.19041.0", "0.1.0"))
    val warning: String = packageWarnings("net10.0-windows10.0.26100.1", null).single()
    assertContains(warning, "w: [nuget]")
    assertContains(warning, "NU1202")
    assertContains(warning, "CsWinRT 3")
  }

  @Test fun `the kotlin-winrt guard warns outside the range the plugin was built against`() {
    assertNull(kotlinWinRTWarning("0.1.0", floor = "0.1.0", tested = "0.1.0"))
    assertNull(kotlinWinRTWarning("0.1.5", floor = "0.1.0", tested = "0.2.0"))
    assertNull(kotlinWinRTWarning("0.1.0-SNAPSHOT", floor = "0.1.0", tested = "0.1.0"))
    // Compared as numbers, never as text.
    assertNull(kotlinWinRTWarning("0.10.0", floor = "0.9.0", tested = "0.10.2"))
    assertContains(
      assertNotNullText(kotlinWinRTWarning("0.9.0", floor = "0.10.0", tested = "0.10.0")), "older",
    )
    assertContains(
      assertNotNullText(kotlinWinRTWarning("0.10.0", floor = "0.1.0", tested = "0.9.0")), "newer",
    )
    assertContains(
      assertNotNullText(kotlinWinRTWarning("0.1", floor = "0.1.0", tested = "0.1.0")), "'0.1'",
    )
    val below: String =
      assertNotNullText(kotlinWinRTWarning("0.0.9", floor = "0.1.0", tested = "0.1.0"))
    assertContains(below, "kotlin-winrt 0.0.9")
    assertContains(below, "older")
    assertContains(below, "0.1.0")
    val above: String =
      assertNotNullText(kotlinWinRTWarning("0.2.0", floor = "0.1.0", tested = "0.1.0"))
    assertContains(above, "kotlin-winrt 0.2.0")
    assertContains(above, "newer")
    val unread: String =
      assertNotNullText(kotlinWinRTWarning("latest", floor = "0.1.0", tested = "0.1.0"))
    assertContains(unread, "'latest'")
    listOf(below, above, unread).forEach { text -> assertContains(text, "w: [nuget]") }
  }

  private fun assertNotNullText(text: String?): String {
    assertTrue(text != null, "expected a warning")
    return text
  }

  @Test fun `the report task carries the framework and the resolved kotlin-winrt runtime`() {
    val project: Project = project(runtime, sdk) { nuget ->
      nuget.targetFramework.set("net10.0-windows10.0.26100.1")
    }
    val report: NugetReportDiagnosticsTask = project.tasks
      .getByName(NugetTaskNames.REPORT_DIAGNOSTICS) as NugetReportDiagnosticsTask
    assertEquals("net10.0-windows10.0.26100.1", report.targetFramework.get())
    assertEquals("0.1.0", report.winrtRuntimeVersion.get())
    assertNull(
      (project().tasks.getByName(NugetTaskNames.REPORT_DIAGNOSTICS) as NugetReportDiagnosticsTask)
        .winrtRuntimeVersion.orNull,
    )
  }

  @Test fun `the report task says the package warnings on every run`() {
    val project: Project = ProjectBuilder.builder().build()
    val report: NugetReportDiagnosticsTask =
      project.tasks.create("report", NugetReportDiagnosticsTask::class.java)
    assertEquals(emptyList(), report.reportLines())
    report.targetFramework.set("net10.0-windows10.0.26100.1")
    report.winrtRuntimeVersion.set("0.0.9")
    val lines: List<String> = report.reportLines()
    assertEquals(2, lines.size, lines.toString())
    assertContains(lines[0], "NU1202")
    assertContains(lines[1], "kotlin-winrt 0.0.9")
    // Never up to date: a warning that speaks once is the failure ADR-100 fixed.
    assertFalse(report.outputs.upToDateSpec.isSatisfiedBy(report))
  }

  // --- Hosts and targets without Windows ----------------------------------------------------

  @Test fun `a module with no windows target ignores every winrt setting`() {
    listOf("net10.0", "net10.0-windows10.0.19041.0").forEach { framework ->
      val project: Project = project(
        targets = {
          linuxX64 { binaries { sharedLib { baseName = "test" } } }
          macosArm64 { binaries { sharedLib { baseName = "test" } } }
          iosArm64()
          androidNativeArm64()
        },
      ) { nuget ->
        nuget.targetFramework.set(framework)
        nuget.windowsAppSdk()
        nuget.winrt { it.minWindowsSdkBuild.set(19041) }
      }
      val stage = project.tasks.getByName(NugetTaskNames.STAGE_INTEROP) as NugetStageInteropTask
      assertFalse(stage.winrtSuperset.get())
      // Which producers are local depends on the host; none of them is a Windows one.
      assertTrue(stage.localContractDirs.get().keys.none { it.startsWith("win-") })
      val root: File = Files.createTempDirectory("stage-unix").toFile()
      val bytes: ByteArray = "#nullable enable\nnamespace Demo { }\n".toByteArray()
      listOf("linux-x64", "osx-arm64").forEach { rid ->
        writeProducerContract(File(root, rid))
        File(root, "$rid/Interop.cs").writeBytes(bytes)
      }
      stage.localContractDirs.set(
        listOf("linux-x64", "osx-arm64").associateWith { File(root, it).path },
      )
      stage.stage()
      val staged: File = stage.stagedDir.get().asFile
      assertTrue(bytes.contentEquals(File(staged, "Interop.cs").readBytes()))
      assertEquals("", File(staged, GATE_BRANCHES_FILE).readText())
      assertEquals("", stage.gateFrameworkFile.get().asFile.readText())
      val report: NugetReportDiagnosticsTask = project.tasks
        .getByName(NugetTaskNames.REPORT_DIAGNOSTICS) as NugetReportDiagnosticsTask
      assertNull(report.winrtRuntimeVersion.orNull)
      val pack = project.tasks.getByName(NugetTaskNames.PACK) as PackNugetTask
      assertEquals(framework, pack.targetFramework.get())
      assertEquals(mapOf(appSdk to "1.6.250205002"), pack.winrtProjections.get())
    }
  }
}
