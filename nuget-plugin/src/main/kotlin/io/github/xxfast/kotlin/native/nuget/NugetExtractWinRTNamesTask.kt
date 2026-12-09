package io.github.xxfast.kotlin.native.nuget

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.workers.WorkQueue
import org.gradle.workers.WorkerExecutor
import javax.inject.Inject

/**
 * ADR-245 decision 1: the `kotlin-winrt` name table. KSP cannot read a library declaration's
 * constant values, so this reads every `<Type>.Metadata.TYPE_NAME` from the klib metadata of each
 * `kotlin-winrt` klib on the `mingw` compile classpaths, and the processor gets the table's path as
 * the KSP option `nuget.winrtNames` ([WinRTNamesArgument]).
 *
 * Registered only for a module with a `mingw` target, and skipped (no table, no option) unless
 * [winrt]: the module's mingw graph resolves `kotlin-winrt` (ADR-246 decision 1, the predicate
 * that packs the superset and sets the option), so a module without `kotlin-winrt` generates
 * exactly what it did before and never resolves the reader. When it runs it always writes the
 * table, a header alone when no klib matched (an included build substituting the projection under
 * another name), so the option never names a missing file: those types skip as unnamed.
 *
 * The reader, `kotlinx-metadata-klib`, runs in an isolated worker classloader from
 * [readerClasspath]: its jar carries Kotlin compiler internals that must not meet the Kotlin Gradle
 * plugin's on the build classpath.
 */
@CacheableTask
public abstract class NugetExtractWinRTNamesTask : DefaultTask() {
  /**
   * Every `kotlin-winrt` klib (`io.github.compose-fluent`) the `mingw` compile classpaths
   * resolve.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  public abstract val klibs: ConfigurableFileCollection

  /** Whether the module's mingw graph resolves `kotlin-winrt`; the task is skipped when not. */
  @get:Input
  public abstract val winrt: Property<Boolean>

  init {
    onlyIf("the module's mingw classpath resolves kotlin-winrt") { winrt.get() }
  }

  /** `kotlinx-metadata-klib` and its runtime, resolved from the consumer's repositories. */
  @get:Classpath
  public abstract val readerClasspath: ConfigurableFileCollection

  /** `build/nuget-winrt/names.tsv`, in the format [WinRTNamesAction] writes. */
  @get:OutputFile
  public abstract val namesFile: RegularFileProperty

  @get:Inject
  public abstract val workers: WorkerExecutor

  @TaskAction
  public fun extract() {
    val queue: WorkQueue = workers.classLoaderIsolation { spec ->
      spec.classpath.from(readerClasspath)
    }
    queue.submit(WinRTNamesAction::class.java) { parameters ->
      parameters.klibs.from(klibs)
      parameters.namesFile.set(namesFile)
    }
  }
}

/**
 * The `nuget.winrtNames=<file URI>` KSP option, on each `mingw` KSP task only (a non-Windows
 * target's classpath has no `kotlin-winrt` type to name), and only when [winrt]: the module's
 * mingw graph resolves `kotlin-winrt` (ADR-246 decision 1, the predicate that packs the superset).
 * The table is an input, so a projection change re-runs KSP.
 *
 * Decided from the graph, never from whether the table exists yet: KSP turns its providers into
 * arguments at configuration time, before the extract task has run on a clean build, and a file
 * check there would also invalidate the configuration cache once the table appears.
 *
 * A `file:` URI, not a path: KSP2 reads a provider's arguments with `(\S+)=(\S+)` and refuses any
 * whitespace, which a project path may hold. The processor reads either.
 */
internal class WinRTNamesArgument(
  // The task's own output provider, so the KSP task depends on the extract task.
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  val table: Provider<RegularFile>,
  @get:Input
  val winrt: Provider<Boolean>,
) : CommandLineArgumentProvider {
  override fun asArguments(): Iterable<String> =
    if (!winrt.get()) emptyList() else listOf("$WINRT_NAMES_OPTION=${table.get().asFile.toURI()}")
}

/** The KSP option the processor reads the table from (`NugetProcessorProvider`). */
internal const val WINRT_NAMES_OPTION: String = "nuget.winrtNames"
