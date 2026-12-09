package io.github.xxfast.kotlin.native.nuget

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Review of #632: the shipped `winrt-public-types.txt` is generated, never hand-edited. This test
 * restores the pinned C# Windows SDK references ([WINRT_REFERENCE_PACKAGES]), reads them with the
 * bundled `NugetMetadataReader --type-names`, and diffs the result against the resource. Set
 * `NUGET_REGENERATE_WINRT_PUBLIC_TYPES=1` to write the resource instead, after a pin changes.
 * Skips, saying why, when `dotnet` cannot run or the references cannot be restored (offline).
 */
class NugetWinRTPublicTypesTest {

  @Test
  fun `the shipped public type set is what the pinned references make public`(
    @TempDir dir: File,
  ) {
    val dotnet: String = "dotnet"
    assumeTrue(run(listOf(dotnet, "--version"), dir).first == 0) {
      "dotnet cannot run here, so the pinned references cannot be read"
    }
    // A cache of its own beside the build, so a second run reads it offline.
    val packages = File("build/winrt-reference-packages").absoluteFile
    File(dir, "global.json").writeText(HERMETIC_GLOBAL_JSON)
    val config = File(dir, "NuGet.config").apply { writeText(hermeticNugetConfig()) }
    val downloads: String = WINRT_REFERENCE_PACKAGES.joinToString("\n") { (id, version) ->
      """    <PackageDownload Include="$id" Version="[$version]" />"""
    }
    val restore = File(dir, "references.csproj")
    restore.writeText(
      """
      |<Project Sdk="Microsoft.NET.Sdk">
      |  <PropertyGroup>
      |    <TargetFramework>net10.0</TargetFramework>
      |  </PropertyGroup>
      |  <ItemGroup>
      |$downloads
      |  </ItemGroup>
      |</Project>
      """.trimMargin(),
    )
    val restored: Pair<Int, String> = run(
      listOf(
        dotnet, "restore", restore.absolutePath, "--configfile", config.absolutePath,
        "-p:RestorePackagesPath=${packages.absolutePath}",
      ),
      dir,
    )
    assumeTrue(restored.first == 0) {
      "the pinned Windows SDK references could not be restored (offline?):\n${restored.second}"
    }

    val reader = File(dir, "reader")
    unpackMetadataReader(reader, javaClass.classLoader)
    val sets: List<String> = winrtReferenceSets(packages).flatMap { set ->
      listOf("--set") + set.map { it.absolutePath }
    }
    val read: Pair<Int, String> = run(
      listOf(dotnet, "run", "--project", reader.absolutePath, "-v", "q", "--", "--type-names") + sets,
      dir,
    )
    assertEquals(0, read.first, "expected the reader to read the references:\n${read.second}")
    val generated: String = winrtPublicTypesResource(read.second.lines())

    val resource = File(
      "src/main/resources/io/github/xxfast/kotlin/native/nuget/$WINRT_PUBLIC_TYPES_RESOURCE",
    )
    if (System.getenv("NUGET_REGENERATE_WINRT_PUBLIC_TYPES") == "1") {
      resource.parentFile.mkdirs()
      resource.writeText(generated)
    }
    assertEquals(
      generated,
      resource.takeIf { it.isFile }?.readText().orEmpty(),
      "expected $resource to be what the pinned references make public; regenerate it with " +
        "NUGET_REGENERATE_WINRT_PUBLIC_TYPES=1",
    )
  }

  // stdout alone is the reader's output.
  private fun run(command: List<String>, dir: File): Pair<Int, String> {
    val process: Process = ProcessBuilder(command).directory(dir)
      .redirectError(ProcessBuilder.Redirect.DISCARD)
      .start()
    val output: String = process.inputStream.bufferedReader().readText()
    process.waitFor(10, TimeUnit.MINUTES)
    return process.exitValue() to output
  }
}
