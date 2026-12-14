import io.github.xxfast.kotlin.native.nuget.NugetCompileInteropTask
import io.github.xxfast.kotlin.native.nuget.PackNugetTask
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import java.time.Instant

// ADR-245 / ADR-246 fixture (issue #623): a multi-target library whose `mingwX64` code holds real
// `kotlin-winrt` objects, consumed by `WinRTIntegrationTests` and `WinRTLeakTests` through the
// packed `TestWinRTLibrary` package. `scripts/verify-winrt.sh` builds, packs and runs it, and
// `scripts/verify.sh` runs that script last on a Windows host.
//
// Its own fixture version and props file, never test-library's: rewriting
// `build/FixtureVersions.props` without repacking `TestLibrary` sends the main consumers to a
// version no feed has (the NU1202 row in AGENTS.md).

@DisableCachingByDefault(because = "every fixture build requires a new version")
abstract class WriteWinRTFixtureVersion : DefaultTask() {
  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  init {
    outputs.upToDateWhen { false }
  }

  @TaskAction
  fun write() {
    outputFile.get().asFile.writeText("1.0.0-fixture.${Instant.now().toEpochMilli()}\n")
  }
}

@DisableCachingByDefault(because = "the props file is generated for the current fixture version")
abstract class WriteWinRTFixtureVersions : DefaultTask() {
  @get:Input
  abstract val fixtureVersion: Property<String>

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  @TaskAction
  fun write() {
    val file = outputFile.get().asFile
    file.parentFile.mkdirs()
    file.writeText(
      """
      |<Project>
      |  <PropertyGroup>
      |    <TestWinRTLibraryVersion>${fixtureVersion.get()}</TestWinRTLibraryVersion>
      |  </PropertyGroup>
      |</Project>
      """.trimMargin() + "\n"
    )
  }
}

plugins {
  alias(libs.plugins.kotlinMultiplatform)
  id("io.github.xxfast.kotlin.native.nuget")
}

kotlin {
  // DEBUG only, on purpose: `packNuget` links the RELEASE binary when one exists, and a release
  // link of the whole Windows SDK projection takes about 9.5 minutes at a 20 GB heap (8 GB
  // thrashes); the debug link takes about 3 minutes at 8 GB (research memo, round 2).
  mingwX64 {
    binaries {
      sharedLib(listOf(NativeBuildType.DEBUG))
    }
  }

  // The non-Windows producer. It never sees `kotlin-winrt`, so its KSP run and link must not
  // error, and its `Interop.cs` is the common surface the Windows superset is checked against
  // (ADR-246 decision 2). Unconditional, unlike test-library's, because this fixture exists to
  // prove the two-producer pack. `-Pwinrt.singleProducer` drops it for verify-winrt.sh's
  // single-producer row (ADR-246 rule (a)): the Windows producer staged alone must still gate every
  // WinRT member, so a `net10.0` consumer compiles.
  if (!providers.gradleProperty("winrt.singleProducer").isPresent) {
    linuxX64 {
      binaries {
        sharedLib(listOf(NativeBuildType.DEBUG))
      }
    }
  }

  sourceSets {
    mingwX64Main.dependencies {
      // `kotlin-winrt` only from the Windows source set (ADR-246 decision 1 detects it here).
      // The projection brings `winrt-runtime-mingwx64:0.1.0` with it, the version the plugin's
      // guard reads against `kotlinWinRTFloor`/`kotlinWinRTTested` in the root gradle.properties.
      implementation("io.github.compose-fluent:winrt-projections-windows-sdk:10.0.19041.0")
    }
  }
}

// The repo directory, taken from this project's own location and not from `rootProject`
// (AGENTS.md: a second root over the same project directories must find the same files).
val repoDir: File = projectDir.parentFile

val fixtureVersionFile: Provider<RegularFile> = layout.buildDirectory.file("fixture-version.txt")
val fixturePackageVersion: Provider<String> = providers.fileContents(fixtureVersionFile)
  .asText
  .map { it.trim() }

val writeWinRTFixtureVersion by tasks.registering(WriteWinRTFixtureVersion::class) {
  group = "nuget"
  description = "Creates a unique version for the TestWinRTLibrary fixture package"
  outputFile.set(fixtureVersionFile)
}

val writeWinRTFixtureVersions by tasks.registering(WriteWinRTFixtureVersions::class) {
  group = "nuget"
  description = "Writes the TestWinRTLibrary version for WinRTIntegrationTests and WinRTLeakTests"
  fixtureVersion.set(fixturePackageVersion)
  outputFile.set(repoDir.resolve("build/WinRTFixtureVersions.props"))
  dependsOn(writeWinRTFixtureVersion)
}

// The contract package (`Xxfast.Kotlin.Native.Interop`) is packed into the root `build/nuget`
// by scripts/verify-winrt.sh before this pack, as scripts/verify.sh does for test-library.
tasks.withType<NugetCompileInteropTask>().configureEach {
  dependencySources.add(repoDir.resolve("build/nuget").absolutePath)
}

afterEvaluate {
  tasks.named("packNuget", PackNugetTask::class.java) {
    packageVersion.set(fixturePackageVersion)
    dependsOn(writeWinRTFixtureVersions)
  }
}

nuget {
  publish {
    packageId = "TestWinRTLibrary"
    version = "1.0.0"
    authors = "xxfast"
    description = "kotlin-winrt objects crossing to C# as their CsWinRT projected types (#623)"
    rootPackage = "io.github.xxfast.kotlin.native.nuget.winrt"
  }
}
