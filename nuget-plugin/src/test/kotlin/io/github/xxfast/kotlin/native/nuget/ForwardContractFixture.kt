package io.github.xxfast.kotlin.native.nuget

import java.io.File

internal fun writeProducerContract(dir: File, source: String = "public enum Mode { A = 0 }") {
  dir.mkdirs()
  File(dir, "ForwardAbi.json").writeText("""{"schemaVersion":1,"abi":[]}""")
  File(dir, "Interop.cs").writeText(source)
}

/**
 * ADR-246: the contract check and the Interop.cs choice moved from packNuget into
 * nugetStageInterop. Runs the stage over this pack task's producers, then the pack over its output,
 * as the plugin's task graph does.
 */
internal fun PackNugetTask.packStaged() {
  val stage: NugetStageInteropTask =
    project.tasks.findByName("stageForPack") as NugetStageInteropTask?
    ?: project.tasks.create("stageForPack", NugetStageInteropTask::class.java)
  stage.localContractDirs.set(localContractDirs)
  stage.prebuiltRuntimesDir.set(prebuiltRuntimesDir)
  stage.stagedDir.set(java.nio.file.Files.createTempDirectory("staged").toFile())
  stage.stage()
  generatedCsDirs.setFrom(stage.stagedDir)
  pack()
}
