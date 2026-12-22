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
 * Skips, saying why, when `dotnet` cannot run or the references cannot be restored (offline). On
 * CI that is a failure: a skip there would leave the resource unchecked on every PR.
 */
class NugetWinRTPublicTypesTest {

  @Test
  fun `the shipped public type set is what the pinned references make public`(
    @TempDir dir: File,
  ) {
    val dotnet: String = "dotnet"
    assumeOffCi(run(listOf(dotnet, "--version"), dir).first == 0) {
      "dotnet cannot run here, so the pinned references cannot be read"
    }
    // A cache of its own beside the build, so a second run reads it offline.
    val packages = File("build/winrt-reference-packages").absoluteFile
    File(dir, "global.json").writeText(HERMETIC_GLOBAL_JSON)
    val config = File(dir, "NuGet.config").apply { writeText(hermeticNugetConfig()) }
    // One item per package, every pinned version in it: a second item with the same id replaces
    // the first.
    val downloads: String = WINRT_REFERENCE_PACKAGES.groupBy({ it.first }, { it.second })
      .entries.joinToString("\n") { (id, versions) ->
        val pinned: String = versions.joinToString(";") { version -> "[$version]" }
        """    <PackageDownload Include="$id" Version="$pinned" />"""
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
    assumeOffCi(restored.first == 0) {
      "the pinned Windows SDK references could not be restored (offline?):\n${restored.second}"
    }

    val reader = File(dir, "reader")
    unpackMetadataReader(reader, javaClass.classLoader)
    val sets: List<String> = winrtReferenceSets(packages).flatMap { set ->
      listOf("--set") + set.map { it.absolutePath }
    }
    val read: Pair<Int, String> = run(
      listOf(dotnet, "run", "--project", reader.absolutePath, "-v", "q", "--", "--type-names") +
        sets,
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
      // A Windows checkout with core.autocrlf rewrites the resource to CRLF; the loader reads
      // lines.
      resource.takeIf { it.isFile }?.readText().orEmpty().replace("\r\n", "\n"),
      "expected $resource to be what the pinned references make public; regenerate it with " +
        "NUGET_REGENERATE_WINRT_PUBLIC_TYPES=1",
    )
  }

  private fun assumeOffCi(met: Boolean, reason: () -> String) {
    if (System.getenv("CI") == "true") check(met, reason) else assumeTrue(met, reason)
  }

  // stdout alone is the reader's output; a failure also carries stderr.
  private fun run(command: List<String>, dir: File): Pair<Int, String> {
    val errors: File = File.createTempFile("nuget-run-", ".err", dir)
    val process: Process = ProcessBuilder(command).directory(dir)
      .redirectError(errors)
      .start()
    val output: String = process.inputStream.bufferedReader().readText()
    process.waitFor(10, TimeUnit.MINUTES)
    val exit: Int = process.exitValue()
    return exit to if (exit == 0) output else output + errors.readText()
  }
}
