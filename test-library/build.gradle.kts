import io.github.xxfast.kotlin.native.nuget.NugetCompileInteropTask
import io.github.xxfast.kotlin.native.nuget.NugetExtension
import io.github.xxfast.kotlin.native.nuget.NugetGenerateRestoreProjectTask
import io.github.xxfast.kotlin.native.nuget.PackNugetTask
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.time.Instant
import javax.inject.Inject

@DisableCachingByDefault(because = "local feed directories must exist before every restore")
abstract class PrepareFixtureFeeds : DefaultTask() {
  @get:Internal
  abstract val directories: ConfigurableFileCollection

  @TaskAction
  fun prepare() {
    for (directory in directories.files) {
      check(directory.isDirectory || directory.mkdirs()) {
        "Cannot create local fixture NuGet feed: $directory"
      }
    }
  }
}

@DisableCachingByDefault(because = "every fixture build requires a new version")
abstract class WriteFixtureVersion : DefaultTask() {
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
abstract class WriteFixtureVersions : DefaultTask() {
  @get:Input
  abstract val fixtureVersion: Property<String>

  // ADR-129: the `nuget-runtime` version this fixture was built against, so IntegrationTests
  // can assert `NugetRuntime.Version` against what was actually packed rather than a literal.
  // Sourced from the root `gradle.properties`, the same value ADR-127 names for the runtime
  // coordinate; NOT the `nuget { publish { version } }` DSL field, which is the fixture
  // package's own churning version.
  @get:Input
  abstract val runtimeVersion: Property<String>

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
      |    <TestLibraryVersion>${fixtureVersion.get()}</TestLibraryVersion>
      |    <TestCompanionVersion>${fixtureVersion.get()}</TestCompanionVersion>
      |    <NugetRuntimeVersion>${runtimeVersion.get()}</NugetRuntimeVersion>
      |  </PropertyGroup>
      |</Project>
      """.trimMargin() + "\n"
    )
  }
}

@DisableCachingByDefault(because = "the fixture package is consumed from the local NuGet feed")
abstract class PackTestDependency @Inject constructor(
  private val execOperations: ExecOperations,
) : DefaultTask() {
  @get:InputFile
  abstract val csprojFile: RegularFileProperty

  @get:Input
  abstract val fixtureVersion: Property<String>

  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  @TaskAction
  fun pack() {
    val outDir = outputDir.get().asFile
    outDir.mkdirs()
    execOperations.exec {
      commandLine(
        "dotnet", "pack",
        csprojFile.get().asFile.absolutePath,
        "-c", "Release",
        "-o", outDir.absolutePath,
        "-p:PackageVersion=${fixtureVersion.get()}",
      )
    }
  }
}

plugins {
  alias(libs.plugins.kotlinMultiplatform)
  id("io.github.xxfast.kotlin.native.nuget")
}

kotlin {
  // ADR-181: this fixture calls `bind {}`-generated bindings, which are experimental.
  compilerOptions {
    optIn.add("io.github.xxfast.kotlin.native.nuget.annotations.ExperimentalNugetBindingApi")
  }
  mingwX64 {
    binaries {
      sharedLib()
    }
  }

  macosArm64 {
    binaries {
      sharedLib()
    }
  }

  // Linux hosts only: cross-linking the `.so` costs every macOS and Windows pack a few minutes,
  // and only the ubuntu CI leg runs it.
  if (org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux) {
    linuxX64 {
      binaries {
        sharedLib()
      }
    }
  }

  sourceSets {
    nativeMain.dependencies {
      // ADR-156: coroutines is NOT declared here on purpose. The plugin puts
      // kotlinx-coroutines-core on `nativeMain` itself, because a generated `Flow<T>` signature
      // lives there. Declaring it again here would hide a broken plugin from the one fixture in
      // the repo that can catch it (ADR-156 finding 6).
      // ADR-066: a real second Gradle module, one klib boundary away. Consumed here so the
      // forward export reachability closure has a genuine cross-module type graph to walk.
      implementation(project(":test-models"))
      // ADR-177: kotlinx-io on the classpath is what switches on the optional
      // `kotlinx.io.IOException -> KotlinIOException` row (`cat/LitterBoxErrors.kt`).
      implementation(libs.kotlinx.io.core)
      // ADR-154: two real Maven-published klibs, the shapes `admit(...)` was designed around
      // (`realklib/Postbox.kt`). Not sibling modules: these prove admission against a klib this
      // repo never built.
      implementation(libs.ktor.http)
      implementation(libs.kermit)
    }
    nativeTest.dependencies {
      implementation(libs.kotlin.test)
    }
  }
}

// The repo directory, taken from this project's own location and not from `rootProject`: these
// scripts are built from the repo root and from `fixture-consumer/`, a second root over the same
// project directories, and the files below live in the repo either way.
val repoDir: File = projectDir.parentFile

val fixtureVersionFile: Provider<RegularFile> = layout.buildDirectory.file("fixture-version.txt")
val fixturePackageVersion: Provider<String> = providers.fileContents(fixtureVersionFile)
  .asText
  .map { it.trim() }
val fixtureVersionsFile = repoDir.resolve("build/FixtureVersions.props")

val prepareFixtureFeeds by tasks.registering(PrepareFixtureFeeds::class) {
  group = "nuget"
  description = "Creates all configured fixture feeds before either publisher restores"
  mustRunAfter(":test-library:clean", ":test-companion:clean")
  directories.from(
    layout.buildDirectory.dir("nuget"),
    project(":test-companion").layout.buildDirectory.dir("nuget"),
  )
}

tasks.withType<NugetCompileInteropTask>().configureEach {
  dependencySources.add(repoDir.resolve("build/nuget").absolutePath)
}

val writeFixtureVersion by tasks.registering(WriteFixtureVersion::class) {
  group = "nuget"
  description = "Creates a unique version shared by the local NuGet fixtures"
  outputFile.set(fixtureVersionFile)
}

val writeFixtureVersions by tasks.registering(WriteFixtureVersions::class) {
  group = "nuget"
  description = "Writes the current fixture package version for the fixture consumers"
  fixtureVersion.set(fixturePackageVersion)
  runtimeVersion.set(rootProject.version.toString())
  outputFile.set(fixtureVersionsFile)
  dependsOn(writeFixtureVersion)
}

// Pack the local TestDependency fixture into build/nuget before dotnet restore runs.
// This ensures the .nupkg is present in the local NuGet feed (declared in nuget.config) even
// after :clean wipes build/. The task is declared before afterEvaluate so the task provider is
// available when nugetRestore is wired up below.
val packTestDependency by tasks.registering(PackTestDependency::class) {
  group = "nuget"
  description = "Packs TestDependency.nupkg into build/nuget so dotnet restore can find it"
  csprojFile.set(repoDir.resolve("TestDependency/TestDependency.csproj"))
  fixtureVersion.set(fixturePackageVersion)
  outputDir.set(layout.buildDirectory.dir("nuget"))
  dependsOn(writeFixtureVersion)
  dependsOn(prepareFixtureFeeds)
}

// Wire packTestDependency before nugetRestore so the local feed is populated first.
// nugetRestore is registered in afterEvaluate by the nuget plugin, so the wiring must also be
// in afterEvaluate (registered second, runs after the plugin's afterEvaluate).
afterEvaluate {
  // ADR-109: registered after the plugin callback, before companion configures publish.
  // Check ordering without forcing resolution of nuget.publishedScopes ourselves.
  val companion = project(":test-companion").extensions.findByType(NugetExtension::class.java)
  // ADR-180: `publish` is never null now; an unset packageId is what "not configured yet" means.
  check(companion?.publish?.packageId?.isPresent != true) {
    "ADR-109 fixture requires companion publish to be configured after reader evaluation"
  }
  logger.lifecycle("ADR-109: reader evaluated before companion publish configuration")

  tasks.matching { it.name == "nugetRestore" }.configureEach { dependsOn(packTestDependency) }

  val nugetGenerateRestoreProject =
    tasks.named("nugetGenerateRestoreProject", NugetGenerateRestoreProjectTask::class.java).get()
  nugetGenerateRestoreProject.dependsOn(writeFixtureVersion)
  nugetGenerateRestoreProject.dependencyVersions.set(
    fixturePackageVersion.map { version ->
      mapOf(
        "MimeMapping" to "4.0.0",
        "TestDependency" to version,
      )
    }
  )

  val packNuget = tasks.named("packNuget", PackNugetTask::class.java).get()
  packNuget.packageVersion.set(fixturePackageVersion)
  packNuget.dependsOn(writeFixtureVersions)
}

nuget {
  publish {
    packageId = "TestLibrary"
    version = "1.0.0"
    authors = "xxfast"
    description = "A sample Kotlin/Native library packaged as NuGet"
    rootPackage = "io.github.xxfast.kotlin.native.nuget.test"
    // ADR-066 §5 amendment: admit ONE out-of-root package so the rule
    // `<packageId>.<full Kotlin package, PascalCased>` is rendered end to end
    // (`dev.other.admitted.Billboard` → `TestLibrary.Dev.Other.Admitted.Billboard`). An explicit
    // include *replaces* the `rootPackage` default (ADR-063 / issue #55), so the own package has
    // to be listed here too. `dev.other.core` stays OUT on purpose: it is the load-bearing
    // negative case for `Newsroom.sponsor`/`airwave`, `CatCam.onSponsor`, `Issue42Api` and
    // `Issue42Derived`, and the two packages now differ by exactly one segment.
    include("io.github.xxfast.kotlin.native.nuget.test", "dev.other.admitted")
    // ADR-154: `admit(...)` is ADDITIVE and dependency-only — it never picks roots and never
    // replaces anything, so `include(...)` above is deliberately untouched. Entries take the same
    // matcher `exclude` uses: a qualified type name, or a package prefix.
    //
    // By NAME: `dev.other.bytype` is in no include list. Admitting `Waterbowl` admits that one
    // declaration; its sibling `Rimguard` and the top-level value class `Eartag` stay refused, so
    // the members mentioning them skip named (with a `add admit("...")` hint) and the class is
    // kept. That is the whole per-type unit, in one package.
    admit(
      "dev.other.bytype.Bedding",
      "dev.other.bytype.PurrLevel",
      "dev.other.bytype.Waterbowl",
    )
    // By PACKAGE PREFIX: the other arm of the same matcher, naming no type at all. Never
    // `admit("dev.other")` — that would also admit `dev.other.core`, the load-bearing negative
    // fixture for ADR-066.
    admit("dev.other.bykind")
    // ROADMAP Phase 4 line 23: a dependency package reached ONLY through `suspend` members
    // (`errand/Errands.kt`, `errand/ErrandRunner.kt`). In scope on purpose, so the fixture is about
    // the closure reaching the types, not about the scope admitting them.
    admit("dev.other.bysuspend")
    // Issue #637: receiver and state types of the dependency extensions in `dev.other.bycallable`.
    admit("dev.other.bycallable")
    // ADR-247: the extensions themselves, named because KSP cannot enumerate a klib package.
    admitCallable("dev.other.bycallable.state", "dev.other.bycallable.stateCount")
    // The same by-name arm against real published klibs: ktor's `Url` (a class with an internal
    // constructor, kept whole minus the members typed by un-admitted ktor types) and kermit's
    // `Severity` (a plain enum). Asserted by `IntegrationTests/RealKlibAdmissionTests.cs`.
    admit("io.ktor.http.Url", "co.touchlab.kermit.Severity")
    // ADR-115 amendment: one waived marker, so this build shows both halves of the feature. Every
    // other `@RequiresOptIn` marker in `issue113/` stays unlisted and keeps being dropped.
    exportMarkers("io.github.xxfast.kotlin.native.nuget.test.issue113.ExperimentalDiet")
  }

  dependencies {
    dependency("MimeMapping", version = "4.0.0") {
      bind {
        packageName = "mimemapping"
        includeNamespaces("MimeMapping")
      }
    }
    dependency("TestDependency", version = "1.0.0") {
      bind {
        includeNamespaces("Test.Text")
        alias("Test.Text", "test.text")
        includeNamespaces("Test.Enums")
        alias("Test.Enums", "test.enums")
        includeNamespaces("Test.Nullability")
        alias("Test.Nullability", "test.nullability")
        includeNamespaces("Test.Household")
        alias("Test.Household", "test.household")
        includeNamespaces("Test.Overloads")
        alias("Test.Overloads", "test.overloads")
        includeNamespaces("Test.Structs")
        alias("Test.Structs", "test.structs")
        includeNamespaces("Test.Nested")
        alias("Test.Nested", "test.nested")
        includeNamespaces("Test.Menagerie")
        alias("Test.Menagerie", "test.menagerie")
        includeNamespaces("Test.Wellness")
        alias("Test.Wellness", "test.wellness")
        includeNamespaces("Test.Boxes")
        alias("Test.Boxes", "test.boxes")
        includeNamespaces("Test.Infirmary")
        alias("Test.Infirmary", "test.infirmary")
        includeNamespaces("Test.Kennel")
        alias("Test.Kennel", "test.kennel")
        includeNamespaces("Test.Roster")
        alias("Test.Roster", "test.roster")
        includeNamespaces("Test.Workshop")
        alias("Test.Workshop", "test.workshop")
      }
    }
  }
}

/**
 * One Kotlin/Native link of this fixture at a time. A release link needs most of the daemon's
 * 3 GiB heap, and a Linux or macOS host links two targets, which ran side by side and ran out of
 * heap on CI once the fixture grew (`OutOfMemoryError` in `linkReleaseShared*`).
 */
abstract class TestLibraryLinkLock : BuildService<BuildServiceParameters.None>

val testLibraryLinkLock: Provider<TestLibraryLinkLock> =
  gradle.sharedServices.registerIfAbsent("testLibraryLinkLock", TestLibraryLinkLock::class) {
    maxParallelUsages = 1
  }

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink>().configureEach {
  usesService(testLibraryLinkLock)
}
