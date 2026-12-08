package io.github.xxfast.kotlin.native.nuget

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File

internal const val STAGED_DIR: String = "nuget-staged"
internal const val GATE_BRANCHES_FILE: String = "gate-branches.txt"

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

  @get:Optional
  @get:InputDirectory
  public abstract val prebuiltRuntimesDir: DirectoryProperty

  // ADR-246 decision 1: the module's mingwX64 classpath resolves kotlin-winrt.
  @get:Input
  public abstract val winrtSuperset: Property<Boolean>

  // ADR-246 decision 4: `<B>` of the gate, absent when unknown (a configuration error under
  // [winrtSuperset]).
  @get:Optional
  @get:Input
  public abstract val gateBuild: Property<Int>

  @get:Input
  public abstract val targetFramework: Property<String>

  @get:OutputDirectory
  public abstract val stagedDir: DirectoryProperty

  /** The extra compile branches, one framework per line; empty unless something is gated. */
  @get:Internal
  public val gateBranchesFile: Provider<RegularFile>
    get() = stagedDir.file(GATE_BRANCHES_FILE)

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
    val producers: List<ForwardPackageProducer> =
      forwardPackageProducers(locals, locals, prebuiltRuntimesDir.orNull?.asFile)
    val generated: List<File> = generatedCsFiles(generatedCsDirs.files)
    val common: List<File> = generated.filter { producers.isEmpty() || it.name != INTEROP_FILE }
    common.forEach { file -> file.copyTo(File(dir, file.name), overwrite = true) }

    val branches = File(dir, GATE_BRANCHES_FILE)
    if (producers.isEmpty()) {
      branches.writeText("")
      return
    }
    val superset: Boolean = winrtSuperset.get()
    val staged: StagedInterop = stageForwardInterop(producers, superset, gateBuild.orNull)
    val target = File(dir, INTEROP_FILE)
    // Without kotlin-winrt the shipped file is the producer's bytes, never a decode and re-encode.
    if (superset) target.writeText(staged.text) else staged.source.copyTo(target, overwrite = true)
    val frameworks: List<String> =
      if (staged.gated) winrtGateFrameworks(targetFramework.get(), gateBuild.get()) else emptyList()
    branches.writeText(frameworks.joinToString("") { "$it\n" })
  }
}

internal const val INTEROP_FILE: String = "Interop.cs"
