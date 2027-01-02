package io.github.xxfast.kotlin.native.nuget.processor.tier1

/**
 * ADR-127 Tier 1's runtime stub, the sibling of [Tier1CinteropStub] and equally load-bearing.
 *
 * The generated `CNameExports.kt` no longer declares `NugetHandles`, `NugetError`, `buildError`,
 * the .NET ticks conversions or `NugetCSharpBridge`: they come from the `nuget-runtime` klib,
 * which is a Kotlin/Native artifact and cannot be on a JVM compile classpath. This is the same
 * fidelity bargain the cinterop stub makes: a stub that drifts from the real runtime turns a real
 * defect green, and the `clinic` corpus compiled against real Kotlin/Native is the backstop.
 *
 * Only the surface the generated file calls is reproduced, with the same signatures the runtime
 * publishes. Bodies are stubs: Tier 1 compiles generated code, it never runs it.
 */
internal object Tier1RuntimeStub {

  private val runtimeApiStub: String = """
    package io.github.xxfast.kotlin.native.nuget.runtime

    @RequiresOptIn(level = RequiresOptIn.Level.ERROR)
    @Retention(AnnotationRetention.BINARY)
    annotation class NugetRuntimeApi

    @NugetRuntimeApi
    object NugetRuntimeAbi2
  """.trimIndent()

  private val runtimeSurfaceStub: String = """
    @file:OptIn(ExperimentalForeignApi::class, NugetRuntimeApi::class)

    package io.github.xxfast.kotlin.native.nuget.runtime

    import kotlin.concurrent.AtomicLong
    import kotlin.time.Duration
    import kotlin.time.Instant
    import kotlinx.cinterop.COpaquePointer
    import kotlinx.cinterop.ExperimentalForeignApi

    @NugetRuntimeApi
    object NugetHandles {
      val live: AtomicLong = AtomicLong(0L)
      fun retain(value: Any): COpaquePointer = TODO()
      fun release(handle: COpaquePointer) {}
    }

    @NugetRuntimeApi
    object NugetProxies {
      fun <T : Any> resolve(
        identity: Long,
        type: kotlin.reflect.KClass<T>,
        ownsReference: (T) -> Boolean,
        make: () -> T,
      ): T = make()
    }

    @NugetRuntimeApi
    data class NugetError(
      val type: String,
      val mappedType: String?,
      val message: String,
      val stackTrace: String,
      val cause: NugetError? = null,
    )

    @NugetRuntimeApi
    fun buildError(e: Throwable, mappedType: (Throwable) -> String?): NugetError = TODO()

    // ADR-177: the stdlib rows every generated `nugetMappedType` falls back to.
    @NugetRuntimeApi
    fun nugetStdlibMappedType(t: Throwable): String? = TODO()

    // ADR-202: the install the generated file initializer calls.
    @NugetRuntimeApi
    fun nugetInstallMappedType(classifier: (Throwable) -> String?) {}

    // ADR-161: the forward callback error channel. Generated code names both of these, so a
    // signature drift here would compile a generated call that the real runtime rejects.
    class NugetManagedException(
      val managedType: String,
      val managedMessage: String,
    ) : RuntimeException("${'$'}managedType: ${'$'}managedMessage")

    @NugetRuntimeApi
    fun <R> nugetCallbackCall(block: (COpaquePointer) -> R): R = TODO()

    // ADR-236: a lambda property setter's read of the erased lambda handle.
    @NugetRuntimeApi
    fun <T> nugetUncheckedCast(value: Any?): T = TODO()

    // ADR-152's await seam, which ADR-210's generated `suspend` lambda composes. A `suspend`
    // modifier needs no kotlinx.coroutines, so it sits with the coroutine-free surface.
    @NugetRuntimeApi
    suspend fun awaitForKotlin(
      release: (task: COpaquePointer) -> Unit,
      cancel: (source: COpaquePointer, cancelled: Boolean) -> Unit,
      begin: (callback: COpaquePointer, ctx: COpaquePointer) -> COpaquePointer?,
    ): COpaquePointer = TODO()

    @NugetRuntimeApi
    interface NugetCSharpBridge {
      val nugetToken: COpaquePointer
    }

    @NugetRuntimeApi
    fun Instant.toDotNetTicks(): Long = TODO()

    @NugetRuntimeApi
    fun instantFromDotNetTicks(ticks: Long): Instant = TODO()

    @NugetRuntimeApi
    fun Duration.toDotNetTicks(): Long = TODO()

    @NugetRuntimeApi
    fun durationFromDotNetTicks(ticks: Long): Duration = TODO()
  """.trimIndent()

  /**
   * ADR-128's `launchForCSharp` / `collectForCSharp`, in a **third** file because they name
   * `CoroutineScope`: `Tier1CoroutineFreeModuleTest` compiles with
   * `coroutinesOnCompileClasspath = false`, so putting these in [runtimeSurfaceStub] would make
   * that test fail on an unresolved `kotlinx.coroutines` rather than on the thing it asserts.
   */
  private val runtimeLaunchStub: String = """
    @file:OptIn(ExperimentalForeignApi::class, NugetRuntimeApi::class)

    package io.github.xxfast.kotlin.native.nuget.runtime

    import kotlinx.cinterop.COpaquePointer
    import kotlinx.cinterop.ExperimentalForeignApi
    import kotlinx.coroutines.CoroutineScope

    @NugetRuntimeApi
    fun launchForCSharp(
      scope: CoroutineScope,
      callbackPtr: COpaquePointer,
      userData: COpaquePointer,
      mappedType: (Throwable) -> String?,
      body: suspend () -> COpaquePointer?,
    ): COpaquePointer = TODO()

    @NugetRuntimeApi
    fun collectForCSharp(
      scope: CoroutineScope,
      onNextPtr: COpaquePointer,
      onCompletePtr: COpaquePointer,
      onErrorPtr: COpaquePointer,
      userData: COpaquePointer,
      mappedType: (Throwable) -> String?,
      body: suspend (emit: suspend (COpaquePointer?) -> Unit) -> Unit,
    ): COpaquePointer = TODO()

    // ADR-156's pull seam, which ADR-210's `Flow<T>` parameter composes. It names `Flow`, so it
    // sits with the coroutine-dependent stubs.
    @NugetRuntimeApi
    fun <T> flowForKotlin(
      release: (task: COpaquePointer) -> Unit,
      enumerate: () -> COpaquePointer,
      moveNextBegin:
        (enumeration: COpaquePointer, callback: COpaquePointer, ctx: COpaquePointer) -> Unit,
      moveNextEnd: (task: COpaquePointer) -> Boolean,
      current: (enumeration: COpaquePointer) -> T,
      dispose: (enumeration: COpaquePointer, cancelled: Boolean) -> Unit,
    ): kotlinx.coroutines.flow.Flow<T> = TODO()
  """.trimIndent()

  /** relative file name -> file content, ready for [Tier1Harness] to write to disk and compile. */
  val files: List<Pair<String, String>> = listOf(
    "Tier1Stub_NugetRuntimeApi.kt" to runtimeApiStub,
    "Tier1Stub_NugetRuntime.kt" to runtimeSurfaceStub,
  )

  /** Appended by [Tier1Harness] only when coroutines are on the compile classpath. */
  val coroutineFiles: List<Pair<String, String>> = listOf(
    "Tier1Stub_NugetLaunch.kt" to runtimeLaunchStub,
  )
}
