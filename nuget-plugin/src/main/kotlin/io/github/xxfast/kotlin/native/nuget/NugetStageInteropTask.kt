package io.github.xxfast.kotlin.native.nuget

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File

internal const val STAGED_DIR: String = "nuget-staged"
internal const val GATE_BRANCHES_FILE: String = "gate-branches.txt"
internal const val GATE_FRAMEWORK_FILE: String = "gate-framework.txt"

/**
 * ADR-246 decision 7: validates every producer (ADR-189, gate-aware for a `kotlin-winrt` module)
 * and stages exactly the `.cs` files that ship, so `nugetCompileInterop` compiles what
 * `packNuget` packs. For a module without `kotlin-winrt` this is a validated copy of what
 * `packNuget` shipped before: `producers.take(1)`'s `Interop.cs`, byte for byte, beside the other
 * generated `.cs` files of the first producer.
 */
public abstract class NugetStageInteropTask : DefaultTask() {
  // RID to KSP resources dir for every enabled local producer. Read by `forwardPackageProducers`
  // as both maps: no link output is involved, so `check` never starts linking.
  @get:Input
  public abstract val localContractDirs: MapProperty<String, String>

  @get:InputFiles
  public abstract val contractFiles: ConfigurableFileCollection

  // The first producer's generated C# dir: every `.cs` file in it but `Interop.cs` ships as is.
  @get:InputFiles
  public abstract val generatedCsDirs: ConfigurableFileCollection

  // `InputFiles`, so a directory that isn't there is no input rather than a failure: `check` runs
  // this task on machines that never download the other host's tree. `packNuget` still requires it.
  @get:Optional
  @get:InputFiles
  public abstract val prebuiltRuntimesDir: DirectoryProperty

  // ADR-246 decision 1: the module's mingwX64 classpath resolves kotlin-winrt.
  @get:Input
  public abstract val winrtSuperset: Property<Boolean>

  // ADR-246 decision 4: `<B>` of the gate is this DSL value, else [projectionSdkBuild]; with
  // neither, the task fails once something is gated.
  @get:Optional
  @get:Input
  public abstract val minWindowsSdkBuild: Property<Int>

  // ADR-246 decision 4: `<B>` of the resolved Windows SDK projection's `10.0.<B>.0`.
  @get:Optional
  @get:Input
  public abstract val projectionSdkBuild: Property<Int>

  @get:Input
  public abstract val targetFramework: Property<String>

  @get:OutputDirectory
  public abstract val stagedDir: DirectoryProperty

  /** The extra compile branches, one framework per line; empty unless something is gated. */
  @get:Internal
  public val gateBranchesFile: Provider<RegularFile>
    get() = stagedDir.file(GATE_BRANCHES_FILE)

  /**
   * ADR-246 decision 6: the lowest consumer framework that compiles the gated members
   * ([winrtGateFramework]), where `packNuget` lists the projection packages; empty unless gated.
   */
  @get:Internal
  public val gateFrameworkFile: Provider<RegularFile>
    get() = stagedDir.file(GATE_FRAMEWORK_FILE)

  init {
    localContractDirs.convention(emptyMap())
    winrtSuperset.convention(false)
    targetFramework.convention(DEFAULT_TARGET_FRAMEWORK)
  }

  @TaskAction
  public fun stage() {
    val dir: File = stagedDir.get().asFile
    dir.deleteRecursively()
    dir.mkdirs()
    val locals: Map<String, String> = localContractDirs.get()
    val prebuilt: File? = prebuiltRuntimesDir.orNull?.asFile?.takeIf { dir -> dir.isDirectory }
    val producers: List<ForwardPackageProducer> = forwardPackageProducers(locals, locals, prebuilt)
    val generated: List<File> = generatedCsFiles(generatedCsDirs.files)
    val common: List<File> = generated.filter { producers.isEmpty() || it.name != INTEROP_FILE }
    common.forEach { file -> file.copyTo(File(dir, file.name), overwrite = true) }

    val branches = File(dir, GATE_BRANCHES_FILE)
    val gateFramework = File(dir, GATE_FRAMEWORK_FILE)
    if (producers.isEmpty()) {
      branches.writeText("")
      gateFramework.writeText("")
      return
    }
    val superset: Boolean = winrtSuperset.get()
    val gateBuild: Int? = if (superset) gateBuild() else null
    val staged: StagedInterop = stageForwardInterop(producers, superset, gateBuild)
    val target = File(dir, INTEROP_FILE)
    // Without kotlin-winrt the shipped file is the producer's bytes, never a decode and re-encode.
    if (superset) target.writeText(staged.text) else staged.source.copyTo(target, overwrite = true)
    val frameworks: List<String> =
      if (!staged.gated) emptyList()
      else winrtGateFrameworks(targetFramework.get(), checkNotNull(gateBuild))
    branches.writeText(frameworks.joinToString("") { "$it\n" })
    gateFramework.writeText(
      if (!staged.gated) "" else winrtGateFramework(targetFramework.get(), checkNotNull(gateBuild)),
    )
  }

  // Warned here, once per run, rather than wherever a provider happens to be read.
  private fun gateBuild(): Int? =
    resolveGateBuild(minWindowsSdkBuild.orNull, projectionSdkBuild.orNull) { logger.warn(it) }
}

/**
 * ADR-246 decision 4: the gate's `<B>`, the DSL's [configured] build over the resolved
 * [projection]'s, with a warning when the DSL promises less than the projection was built against.
 */
internal fun resolveGateBuild(configured: Int?, projection: Int?, warn: (String) -> Unit): Int? {
  if (configured != null && projection != null && configured < projection) {
    warn(
      "w: [nuget] nuget { winrt { minWindowsSdkBuild = $configured } } is lower than the " +
        "resolved Windows SDK projection 10.0.$projection.0: a consumer on Windows SDK build " +
        "$configured compiles members built against $projection.",
    )
  }
  return configured ?: projection
}

internal const val INTEROP_FILE: String = "Interop.cs"
