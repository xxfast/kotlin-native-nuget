package io.github.xxfast.kotlin.native.nuget

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.process.ExecResult
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

internal const val NUGET_ORG_FEED = "https://api.nuget.org/v3/index.json"

/**
 * ADR-138 amendment: an empty `global.json` beside the check's csproj. MSBuild takes the nearest
 * `global.json` and does not merge it with the ones above, and an empty one selects the latest
 * installed SDK, so a consumer pinning an SDK for their own app cannot decide which SDK compiles
 * the generated bindings.
 */
internal const val HERMETIC_GLOBAL_JSON = "{}"

/** The package floor through the framework ceiling of the selected SDK, never future SDKs. */
internal fun compileTargetFrameworks(floor: String, sdk: String): List<String> {
  val floorMajor: Int = Regex("net(\\d+)\\.0").matchEntire(floor)
    ?.groupValues?.get(1)?.toIntOrNull()
    ?: throw GradleException("[nuget] Invalid compile-check target framework '$floor'.")
  val sdkMajor: Int = Regex("(\\d+)\\.\\d+\\.\\d+(?:-[A-Za-z0-9.-]+)?")
    .matchEntire(sdk.trim())?.groupValues?.get(1)?.toIntOrNull()
    ?: throw GradleException("[nuget] Cannot determine compile-check frameworks from SDK '$sdk'.")
  // An older SDK still attempts the floor, preserving its visible unsupported-framework error.
  return (floorMajor..maxOf(floorMajor, sdkMajor)).map { major -> "net$major.0" }
}

/**
 * ADR-138 amendment: the `NuGet.config` the check restores with, passed as `RestoreConfigFile` so a
 * consumer's own config (extra feeds, package source mapping) is never consulted. `RestoreSources`
 * in the csproj replaces this source list outright when a dependency declares a feed; this config
 * is what a forward-only project restores the configured targeting pack from (ADR-184).
 */
internal fun hermeticNugetConfig(): String = """
  |<configuration>
  |  <packageSources>
  |    <clear />
  |    <add key="nuget.org" value="$NUGET_ORG_FEED" />
  |  </packageSources>
  |</configuration>
""".trimMargin().trim()

/**
 * ADR-138: the throwaway csproj `nugetCompileInterop` builds. Its property set is
 * `GeneratedBindingsCheck/GeneratedBindingsCheck.csproj`'s, verbatim, plus `AllowUnsafeBlocks`
 * (which a real consumer gets from the package's own `build/<tfm>/<id>.targets`, and this
 * project has no
 * package to import it from). If that csproj changes, this function changes with it;
 * `NugetCompileInteropTaskTest` pins every property so the drift is loud.
 */
internal fun generateCheckCsproj(
  csFiles: List<File>,
  dependencyVersions: Map<String, String>,
  dependencySources: List<String>,
  targetFramework: String = DEFAULT_TARGET_FRAMEWORK,
  packagesPath: String? = null,
  targetFrameworks: List<String> = listOf(targetFramework),
): String {
  val restoreSourcesLine: String = restoreLines(dependencySources, packagesPath)
  return checkCsproj(
    csFiles,
    dependencyVersions,
    restoreSourcesLine,
    targetFrameworks,
    windows = null,
  )
}

/**
 * ADR-246 decision 7: a gate branch whose restore failed. The CsWinRT 3.0 `.1` branch pins preview
 * packages a host may not reach, so it skips (or fails under `strictCompileCheck`) through
 * [skipOrFail]; the plain Windows branch restores only the SDK's own packs, so it always fails.
 */
internal fun gateBranchRestoreFailed(
  framework: String,
  reason: String,
  skipOrFail: (String) -> Unit,
) {
  if (!framework.endsWith(CSWINRT3_FRAMEWORK_SUFFIX)) throw GradleException("[nuget] $reason")
  skipOrFail(reason)
}

// ADR-245 decision 13 / ADR-246 decision 7: the CsWinRT 3.0 pins, verified in the superset spike
// (without them NETSDK1229 and CS0246).
internal const val CSWINRT3_SDK_PACKAGE_VERSION: String = "10.0.26100.88-preview"
internal const val CSWINRT3_PACKAGE_VERSION: String = "3.0.0-preview.261104.1"

/**
 * Review of #632: the 19041 gate branch's Windows SDK reference, pinned like the CsWinRT 3 one,
 * because the WinRT name table's `ABSENT` marks were read from it. Any other gate build keeps the
 * version its .NET SDK bundles.
 */
internal const val WINRT_19041_SDK_PACKAGE_VERSION: String = "10.0.19041.57"

/** The gate branch framework suffix [WINRT_19041_SDK_PACKAGE_VERSION] pins. */
private const val WINRT_19041_FRAMEWORK_SUFFIX: String = "-windows10.0.19041.0"

/**
 * ADR-246 decision 7: one gate branch's csproj, the floor's property set plus
 * `EnableWindowsTargeting` and, for a `.1` framework, the CsWinRT 3.0 pins.
 */
internal fun generateGateBranchCsproj(
  csFiles: List<File>,
  dependencyVersions: Map<String, String>,
  dependencySources: List<String>,
  framework: String,
  packagesPath: String? = null,
): String = checkCsproj(
  csFiles, dependencyVersions, restoreLines(dependencySources, packagesPath), listOf(framework),
  windows = framework.endsWith(".1"),
)

private fun checkCsproj(
  csFiles: List<File>,
  dependencyVersions: Map<String, String>,
  restoreSourcesLine: String,
  targetFrameworks: List<String>,
  // Null for the floor; whether the branch is CsWinRT 3.0 for a gate branch.
  windows: Boolean?,
): String {
  val noWarn: String = if (windows == true) "CS1591;NETSDK1229" else "CS1591"
  // Only the gate branches carry one framework: the floor's list is never asked.
  val sdk19041Line: String =
    if (windows == false && targetFrameworks.single().endsWith(WINRT_19041_FRAMEWORK_SUFFIX)) {
      "\n    <WindowsSdkPackageVersion>" +
        "$WINRT_19041_SDK_PACKAGE_VERSION</WindowsSdkPackageVersion>"
    } else {
      ""
    }
  val windowsLines: String = when (windows) {
    null -> ""
    false -> "\n    <EnableWindowsTargeting>true</EnableWindowsTargeting>" + sdk19041Line
    true -> "\n    <EnableWindowsTargeting>true</EnableWindowsTargeting>" +
      "\n    <WindowsSdkPackageVersion>$CSWINRT3_SDK_PACKAGE_VERSION</WindowsSdkPackageVersion>"
  }
  val pins: Map<String, String> =
    if (windows == true) mapOf("Microsoft.Windows.CsWinRT" to CSWINRT3_PACKAGE_VERSION)
    else emptyMap()

  val compileItems: String = csFiles.joinToString("\n") { file ->
    """    <Compile Include="${file.absolutePath}" />"""
  }

  // Exact-version pins, the same [v] strings the .nuspec <dependencies> block uses, so the check
  // compiles against the versions the package declares rather than whatever restore floats to.
  val packageReferences: String = (dependencyRanges(dependencyVersions) + pins).entries
    .sortedBy { it.key }
    .joinToString("\n") { (id, version) ->
      """    <PackageReference Include="$id" Version="$version" />"""
    }

  val referenceGroup: String = if (packageReferences.isEmpty()) {
    ""
  } else {
    "\n  <ItemGroup>\n$packageReferences\n  </ItemGroup>"
  }

  return """
    |<Project Sdk="Microsoft.NET.Sdk">
    |  <PropertyGroup>
    |    <TargetFrameworks>${targetFrameworks.joinToString(";")}</TargetFrameworks>
    |    <LangVersion>14.0</LangVersion>
    |    <Nullable>enable</Nullable>
    |    <TreatWarningsAsErrors>true</TreatWarningsAsErrors>
    |    <EnableDefaultCompileItems>false</EnableDefaultCompileItems>
    |    <AllowUnsafeBlocks>true</AllowUnsafeBlocks>
    |    <GenerateDocumentationFile>true</GenerateDocumentationFile>
    |    <NoWarn>${'$'}(NoWarn);$noWarn</NoWarn>$windowsLines$restoreSourcesLine
    |  </PropertyGroup>
    |  <ItemGroup>
    |$compileItems
    |  </ItemGroup>$referenceGroup
    |</Project>
  """.trimMargin().trim()
}

/**
 * ADR-138: compiles the generated C# bindings with `dotnet build` before `packNuget` stages them,
 * so a binding that does not compile fails the author's pack instead of every consumer's build.
 * Skips with a warning when `dotnet` is absent, or when the SDK on PATH cannot run, because
 * publishing is documented as needing no .NET SDK. The check owns its own SDK and feed selection
 * (an empty `global.json`, a cleared `NuGet.config`, and the three `ImportDirectory*` switches), so
 * nothing a consumer keeps above `build/nuget-compile/` changes its verdict.
 */
@DisableCachingByDefault(
  because = "dotnet build manages its own obj/ and bin/ state and resolves packages through the " +
    "global NuGet cache, which is outside project scope and not tracked by Gradle's build cache"
)
public abstract class NugetCompileInteropTask : DefaultTask() {
  // The same producers packNuget stages: the KSP resources dir, plus nugetGenerateShims's
  // csharpOutputDir when the project also binds a package.
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val generatedCsDirs: ConfigurableFileCollection

  // The exact resolved version per bound package, the same map packNuget writes into the .nuspec
  // <dependencies> block. Empty for a forward-only project.
  @get:Input
  public abstract val dependencyVersions: MapProperty<String, String>

  // The extra feeds declared with dependency(id, source = ...), so a package that only exists on a
  // private feed restores here too.
  @get:Input
  public abstract val dependencySources: ListProperty<String>

  // ADR-184: the plugin wires the package's floor TFM from `nuget { targetFramework }`; the check
  // also compiles higher selected-SDK frameworks. The convention serves a task built by hand.
  @get:Input
  public abstract val targetFramework: Property<String>

  // ADR-190: nugetRestore's project-local packages folder, set by the plugin only when a dependency
  // declares a local source, so the check restores the same extracted copy. Never derived from
  // [dependencySources]: the repo fixtures add an absolute directory there and stay global.
  @get:Internal
  public abstract val packagesDir: DirectoryProperty

  // `publish { strictCompileCheck }`: an absent or unusable SDK fails instead of skipping.
  @get:Input
  public abstract val strictCompileCheck: Property<Boolean>

  // ADR-246 decision 7: the gate branches nugetStageInterop wrote, one framework per line, each
  // compiled on its own (`net10.0-windows10.0.<B>.0`, then `net10.0-windows10.0.26100.1`). Read
  // when the task runs, after the stage task wrote it; absent or empty unless gated.
  @get:Optional
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  public abstract val gateBranchesFile: RegularFileProperty

  init {
    targetFramework.convention(DEFAULT_TARGET_FRAMEWORK)
    strictCompileCheck.convention(false)
    // SDK installation and selection are external state. Always probe so adding an SDK expands
    // the matrix even when the generated sources are unchanged; MSBuild remains incremental.
    outputs.upToDateWhen { false }
  }

  // Where interop-check.csproj and its obj/ and bin/ land: build/nuget-compile/.
  @get:OutputDirectory
  public abstract val projectDir: DirectoryProperty

  // Overridable so a test can point it at an empty directory and exercise the skip.
  @get:Internal
  public abstract val dotnetSearchPath: Property<String>

  @get:Input @get:Optional public abstract val dotnet: Property<String>
  @get:Internal public abstract val dotnetSource: Property<String>

  @get:Inject
  public abstract val execOps: ExecOperations

  @TaskAction
  public fun compile() {
    val csFiles: List<File> = generatedCsFiles(generatedCsDirs.files)
    if (csFiles.isEmpty()) {
      logger.info("[nuget] No generated C# to compile; nothing to check before packing.")
      return
    }

    val dotnet: String? = resolveDotnet(
      configured = this.dotnet.orNull,
      source = dotnetSource.orNull,
      searchPath = dotnetSearchPath.orNull ?: System.getenv("PATH"),
    )
    if (dotnet == null) {
      skipOrFail(
        "dotnet is not on PATH, so the generated C# bindings were not compiled " +
          "before packing. A binding that does not compile will only surface in a consumer's " +
          "build. Install the .NET SDK 10.0 or later from https://dot.net/download " +
          "to check at pack, or set $DOTNET_KEY in local.properties to the dotnet executable's " +
          "absolute path."
      )
      return
    }

    val dir: File = projectDir.get().asFile
    dir.mkdirs()

    // The scratch dir sits inside the consumer's tree, so the check writes its own SDK and feed
    // selection next to the csproj rather than inheriting whatever is above it.
    File(dir, "global.json").writeText(HERMETIC_GLOBAL_JSON)
    val nugetConfig = File(dir, "NuGet.config")
    nugetConfig.writeText(hermeticNugetConfig())

    // Runs from the scratch dir so it resolves the SDK exactly as the build below will. A non-zero
    // exit means the toolchain cannot run at all, which is an environment problem and not a verdict
    // on the generated C#.
    val probeOut = ByteArrayOutputStream()
    val probeErr = ByteArrayOutputStream()
    val probe: ExecResult = execOps.exec { spec ->
      spec.commandLine(dotnet, "--version")
      spec.workingDir = dir
      spec.standardOutput = probeOut
      spec.errorOutput = probeErr
      spec.isIgnoreExitValue = true
    }

    if (probe.exitValue != 0) {
      val probeOutput: String =
        (probeOut.toString().trimEnd() + "\n" + probeErr.toString().trimEnd()).trim()
      skipOrFail(
        "The .NET SDK on PATH could not be used (dotnet --version exit code " +
          "${probe.exitValue}), so the generated C# bindings were not compiled before packing. " +
          "A binding that does not compile will only surface in a consumer's build. Install the " +
          ".NET SDK 10.0 or later from https://dot.net/download to check at pack. dotnet said:\n" +
          probeOutput
      )
      return
    }

    val sdk: String = probeOut.toString().trim()
    val frameworks: List<String> = compileTargetFrameworks(targetFramework.get(), sdk)
    logger.lifecycle(
      "[nuget] Compiling generated C# for ${frameworks.joinToString(", ")} (SDK $sdk)",
    )
    val csproj = File(dir, "interop-check.csproj")
    csproj.writeText(
      generateCheckCsproj(
        csFiles, dependencyVersions.get(), dependencySources.get(), targetFramework.get(),
        packagesDir.orNull?.asFile?.absolutePath, frameworks,
      ),
    )

    // Both streams are captured: the C# compiler writes `error CS....` and `Build FAILED.` to
    // stdout, not stderr, so a stderr-only capture (NugetRestoreTask's) would report a failure
    // with no errors in it.
    val stdout = ByteArrayOutputStream()
    val stderr = ByteArrayOutputStream()
    val result: ExecResult = execOps.exec { spec ->
      spec.commandLine(
        dotnet,
        "build",
        csproj.absolutePath,
        "--nologo",
        "-v",
        "quiet",
        "-p:RestoreConfigFile=${nugetConfig.absolutePath}",
        // A consumer's Directory.Build.props / .targets / Directory.Packages.props above the
        // scratch dir must not be able to change what the check accepts or rejects.
        "-p:ImportDirectoryBuildProps=false",
        "-p:ImportDirectoryBuildTargets=false",
        "-p:ImportDirectoryPackagesProps=false",
      )
      spec.workingDir = dir
      spec.standardOutput = stdout
      spec.errorOutput = stderr
      spec.isIgnoreExitValue = true
    }

    val exitCode: Int = result.exitValue
    if (exitCode != 0) {
      throw GradleException(
        "[nuget] The generated C# compile check failed for ${frameworks.joinToString(", ")} " +
          "(dotnet build exit code $exitCode). Restore or compiler output:\n" +
          (stdout.toString().trimEnd() + "\n" + stderr.toString().trimEnd()).trim()
      )
    }

    val branches: List<String> = gateBranchesFile.orNull
      ?.asFile
      ?.readLines()
      ?.filter(String::isNotBlank)
      .orEmpty()
    branches.forEach { framework -> compileGateBranch(dotnet, csFiles, framework) }
  }

  // ADR-246 decision 7: one directory per branch, so no two csprojs share obj/project.assets.json,
  // and restore apart from build, so a CsWinRT preview that cannot be restored (offline) reads as
  // a restore failure: a warning unless strict. A compile error is always an error.
  private fun compileGateBranch(dotnet: String, csFiles: List<File>, framework: String) {
    val dir = File(projectDir.get().asFile, framework)
    dir.mkdirs()
    File(dir, "global.json").writeText(HERMETIC_GLOBAL_JSON)
    val nugetConfig = File(dir, "NuGet.config")
    nugetConfig.writeText(hermeticNugetConfig())
    val csproj = File(dir, "interop-check.csproj")
    csproj.writeText(
      generateGateBranchCsproj(
        csFiles, dependencyVersions.get(), dependencySources.get(), framework,
        packagesDir.orNull?.asFile?.absolutePath,
      ),
    )
    logger.lifecycle("[nuget] Compiling generated C# for the $framework gate branch")
    val isolation: List<String> = listOf(
      "-p:RestoreConfigFile=${nugetConfig.absolutePath}",
      "-p:ImportDirectoryBuildProps=false",
      "-p:ImportDirectoryBuildTargets=false",
      "-p:ImportDirectoryPackagesProps=false",
    )
    val restore: Pair<Int, String> =
      run(dotnet, dir, listOf("restore", csproj.absolutePath) + isolation)
    if (restore.first != 0) {
      val reason = "The $framework gate branch could not restore its packages " +
        "(dotnet restore exit code ${restore.first}), so the gated C# was not compiled for it. " +
        "Output:\n${restore.second}"
      gateBranchRestoreFailed(framework, reason, ::skipOrFail)
      return
    }
    val build: Pair<Int, String> =
      run(
        dotnet,
        dir,
        listOf("build", csproj.absolutePath, "--no-restore", "--nologo", "-v", "quiet") + isolation,
      )
    if (build.first != 0) {
      throw GradleException(
        "[nuget] The generated C# compile check failed for the $framework gate branch " +
          "(dotnet build exit code ${build.first}). Compiler output:\n${build.second}"
      )
    }
  }

  private fun run(dotnet: String, dir: File, arguments: List<String>): Pair<Int, String> {
    val stdout = ByteArrayOutputStream()
    val stderr = ByteArrayOutputStream()
    val result: ExecResult = execOps.exec { spec ->
      spec.commandLine(listOf(dotnet) + arguments)
      spec.workingDir = dir
      spec.standardOutput = stdout
      spec.errorOutput = stderr
      spec.isIgnoreExitValue = true
    }
    val output: String = (stdout.toString().trimEnd() + "\n" + stderr.toString().trimEnd()).trim()
    return result.exitValue to output
  }

  // Off: today's warning, byte for byte. On: the same reason, fatal.
  private fun skipOrFail(reason: String) {
    if (!strictCompileCheck.get()) {
      logger.warn("w: [nuget] $reason")
      return
    }

    throw GradleException(
      "[nuget] $reason\nThis fails the build because strictCompileCheck is on. Set " +
        "nuget { publish { strictCompileCheck = false } }, or unset the " +
        "nuget.strictCompileCheck Gradle property when the DSL does not set it, to skip " +
        "the check with a warning instead."
    )
  }
}
