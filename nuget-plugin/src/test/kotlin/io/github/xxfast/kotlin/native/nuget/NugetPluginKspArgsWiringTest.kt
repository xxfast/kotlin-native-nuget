package io.github.xxfast.kotlin.native.nuget

import com.google.devtools.ksp.gradle.KspExtension
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-063: `publish { include(...); exclude(...) }` must be wired through to the KSP processor as
 * `nuget.includePackages` / `nuget.excludePackages` args (comma-joined), alongside the existing
 * `nuget.rootPackage` arg (`NugetPlugin.kt:245-248`).
 *
 * Mirrors the `buildProjectWithSharedLib` helper from [NugetPluginComposabilityTest]: the KMP
 * plugin must be applied with a `binaries { sharedLib {} }` target configured to reach the
 * `publish {}`/KSP-arg-wiring `afterEvaluate` block.
 */
class NugetPluginKspArgsWiringTest {
  private fun buildProjectWithSharedLib(): Project {
    val project: Project = ProjectBuilder.builder().build()
    project.plugins.apply("org.jetbrains.kotlin.multiplatform")
    project.plugins.apply("io.github.xxfast.kotlin.native.nuget")

    val kotlin: KotlinMultiplatformExtension =
      project.extensions.getByType(KotlinMultiplatformExtension::class.java)
    kotlin.mingwX64 {
      binaries {
        sharedLib {
          baseName = "test"
        }
      }
    }

    return project
  }

  private fun Project.evaluate() {
    (this as ProjectInternal).evaluate()
  }

  @Test
  fun `publish include and exclude are wired as comma-joined KSP args`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
      it.rootPackage.set("com.contoso.api")
      it.include("com.contoso.api")
      it.include("com.contoso.extra")
      it.exclude("com.contoso.api.internal")
    }

    project.evaluate()

    val ksp: KspExtension = project.extensions.getByType(KspExtension::class.java)
    val args: Map<String, String> = ksp.arguments

    assertEquals("com.contoso.api", args["nuget.rootPackage"])
    assertEquals("com.contoso.api,com.contoso.extra", args["nuget.includePackages"])
    assertEquals("com.contoso.api.internal", args["nuget.excludePackages"])
  }

  @Test
  fun `publish without include or exclude wires empty KSP args`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
    }

    project.evaluate()

    val ksp: KspExtension = project.extensions.getByType(KspExtension::class.java)
    val args: Map<String, String> = ksp.arguments

    assertEquals("", args["nuget.includePackages"])
    assertEquals("", args["nuget.excludePackages"])
    assertEquals("", args["nuget.exportMarkers"])
    // ADR-154: both new options are present and inert. A missing option would read as "absent"
    // in the processor too, but an explicitly empty one is what proves the plugin lowered them.
    assertEquals("", args["nuget.admit"])
    assertEquals("", args["nuget.admitCallable"])
    assertEquals("false", args["nuget.strictDependencyTypes"])
  }

  /**
   * ADR-154: `publish { admit(...) }` is ADDITIVE and dependency-only, so it rides the same
   * comma-joined channel `include`/`exclude` do and — unlike `include` — leaves `nuget.rootPackage`
   * and `nuget.includePackages` byte-identical to what they would have been without it. Both arms
   * of the one matcher are exercised: a qualified type name and a package prefix.
   */
  @Test
  fun `publish admit is wired as a comma-joined KSP arg without touching include`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
      it.rootPackage.set("com.contoso.api")
      it.admit("io.ktor.http.Url")
      it.admit("co.touchlab.kermit.Severity", "io.ktor.client.plugins.logging")
    }

    project.evaluate()

    val args: Map<String, String> = project.extensions
      .getByType(KspExtension::class.java).arguments

    assertEquals(
      "io.ktor.http.Url,co.touchlab.kermit.Severity,io.ktor.client.plugins.logging",
      args["nuget.admit"],
    )
    assertEquals("com.contoso.api", args["nuget.rootPackage"])
    assertEquals("", args["nuget.includePackages"])
  }

  /**
   * ADR-247: `publish { admitCallable(...) }` names dependency callables by `package.simpleName`,
   * on its own comma-joined channel, and leaves `nuget.admit` and the include set untouched.
   */
  @Test
  fun `publish admitCallable is wired as a comma-joined KSP arg without touching admit`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
      it.rootPackage.set("com.contoso.api")
      it.admit("com.example.lib")
      it.admitCallable("com.example.lib.state")
      it.admitCallable("com.example.lib.stateCount")
    }

    project.evaluate()

    val args: Map<String, String> = project.extensions
      .getByType(KspExtension::class.java).arguments

    assertEquals("com.example.lib.state,com.example.lib.stateCount", args["nuget.admitCallable"])
    assertEquals("com.example.lib", args["nuget.admit"])
    assertEquals("", args["nuget.includePackages"])
  }

  /** ADR-154 §6: the opt-in strictness flag, lowered as a plain boolean string. */
  @Test
  fun `publish strictDependencyTypes is wired as a boolean KSP arg`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
      it.strictDependencyTypes.set(true)
    }

    project.evaluate()

    assertEquals(
      "true",
      project.extensions.getByType(KspExtension::class.java)
        .arguments["nuget.strictDependencyTypes"],
    )
  }

  /**
   * ADR-154 meets ADR-109: a by-name `admit` entry used to be invisible to the cross-publisher
   * duplicate-type warning, because the scopes were lowered by package alone. The admissions now
   * ride an optional fourth field, `<id>:<include>:<exclude>:<admit>`, so another publisher can
   * match a type this one admits by name.
   */
  @Test
  fun `admit entries reach the ADR-109 published scopes as a fourth field`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
      it.rootPackage.set("com.contoso.api")
      it.admit("io.ktor.http.Url")
    }

    project.evaluate()

    val scopes: String = project.extensions.getByType(KspExtension::class.java)
      .arguments.getValue("nuget.publishedScopes")

    assertEquals("TestLibrary:com.contoso.api::io.ktor.http.Url", scopes)
  }

  /**
   * ADR-115 amendment: `publish { exportMarkers(...) }` waives a named `@RequiresOptIn` marker, so
   * the FQNs ride the same comma-joined channel `include`/`exclude` do. Empty when unset, which is
   * the shipped default (every marked declaration keeps skipping).
   */
  @Test
  fun `publish exportMarkers are wired as a comma-joined KSP arg`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
      it.exportMarkers("com.contoso.api.ExperimentalFooApi")
      it.exportMarkers("com.contoso.api.ExperimentalBarApi")
    }

    project.evaluate()

    val ksp: KspExtension = project.extensions.getByType(KspExtension::class.java)

    assertEquals(
      "com.contoso.api.ExperimentalFooApi,com.contoso.api.ExperimentalBarApi",
      ksp.arguments["nuget.exportMarkers"],
    )
  }

  /**
   * ADR-063 "Reverse-bound packages are always in scope": `nuget.boundPackages` is the superset
   * of packages a bound dependency's reverse-generated stubs can land in: the namespace aliases,
   * the `packageName` override, and the sanitised `packageId` fallback, deduped.
   */
  @Test
  fun `bound dependency packages are wired as a deduped comma-joined KSP arg`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
    }

    project.extensions.getByType(NugetExtension::class.java).dependencies {
      it.dependency("Acme") {
        it.version.set("1.0.0")
        it.bind {
          it.packageName.set("acme")
          it.alias("Acme.Core", kotlinPackage = "acme.core")
        }
      }
    }

    project.evaluate()

    val ksp: KspExtension = project.extensions.getByType(KspExtension::class.java)
    val args: Map<String, String> = ksp.arguments
    val boundPackages: Set<String> = args.getValue("nuget.boundPackages").split(",").toSet()

    assertEquals(setOf("acme.core", "acme"), boundPackages)
  }

  /**
   * ADR-088: the manifest path rides the same channel as `nuget.boundPackages`. Absolute, because
   * KSP resolves nothing relative to the project dir, and pointed at `nugetGenerateBindings`'
   * own output file.
   */
  @Test
  fun `the bound-types manifest path is wired as a KSP arg when a dependency is bound`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
    }

    project.extensions.getByType(NugetExtension::class.java).dependencies {
      it.dependency("Acme") {
        it.version.set("1.0.0")
        it.bind { bind -> bind.packageName.set("acme") }
      }
    }

    project.evaluate()

    val ksp: KspExtension = project.extensions.getByType(KspExtension::class.java)
    val manifest: String = ksp.arguments.getValue("nuget.boundTypesManifest")

    val normalized: String = manifest.replace(File.separatorChar, '/')
    assertTrue(normalized.endsWith("build/nuget-interop/bound-types.json"), manifest)
    assertTrue(File(manifest).isAbsolute, manifest)
  }

  /** No `bind {}` means no manifest task ran, so the option must stay empty rather than promise a
   *  file that will never exist. */
  @Test
  fun `the bound-types manifest arg is empty with no bound dependency`() {
    val project: Project = buildProjectWithSharedLib()

    project.extensions.getByType(NugetExtension::class.java).publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
      it.authors.set("Test Author")
      it.description.set("Test description")
    }

    project.evaluate()

    val ksp: KspExtension = project.extensions.getByType(KspExtension::class.java)
    assertEquals("", ksp.arguments["nuget.boundTypesManifest"])
  }

  /**
   * A `publish {}` without a usable `packageId` (null or blank) wires the processor's `Interop`
   * default to KSP and to the reverse shims' ADR-087 error namespace through one shared rule, so
   * the two halves can never disagree. Passing `""` used to render `namespace ` and `global::.X`.
   */
  @Test
  fun `publish without a usable packageId wires the Interop namespace to KSP and the shims`() {
    listOf(null, "", "  ").forEach { packageId ->
      val project: Project = buildProjectWithSharedLib()
      val extension: NugetExtension = project.extensions.getByType(NugetExtension::class.java)
      extension.publish {
        it.packageId.set(packageId)
        it.version.set("1.0.0")
      }
      extension.dependencies {
        it.dependency("Acme") {
          it.version.set("1.0.0")
          it.bind { bind -> bind.packageName.set("acme") }
        }
      }

      project.evaluate()

      val args: Map<String, String> =
        project.extensions.getByType(KspExtension::class.java).arguments
      assertEquals("Interop", args["nuget.namespace"], "packageId '$packageId'")
      assertEquals("LibraryNative", args["nuget.className"], "packageId '$packageId'")

      val shims = project.tasks.getByName("nugetGenerateShims") as NugetGenerateShimsTask
      assertEquals("Interop", shims.forwardNamespace.get(), "packageId '$packageId'")
    }
  }

  /** Control: a real `packageId` still flows through verbatim to both halves. */
  @Test
  fun `publish with a packageId wires it as the namespace to KSP and the shims`() {
    val project: Project = buildProjectWithSharedLib()
    val extension: NugetExtension = project.extensions.getByType(NugetExtension::class.java)
    extension.publish {
      it.packageId.set("TestLibrary")
      it.version.set("1.0.0")
    }
    extension.dependencies {
      it.dependency("Acme") {
        it.version.set("1.0.0")
        it.bind { bind -> bind.packageName.set("acme") }
      }
    }

    project.evaluate()

    val args: Map<String, String> = project.extensions.getByType(KspExtension::class.java).arguments
    assertEquals("TestLibrary", args["nuget.namespace"])
    assertEquals("TestLibraryNative", args["nuget.className"])
    val shims = project.tasks.getByName("nugetGenerateShims") as NugetGenerateShimsTask
    assertEquals("TestLibrary", shims.forwardNamespace.get())
  }
}
