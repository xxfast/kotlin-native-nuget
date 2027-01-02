@file:OptIn(
  ExperimentalForeignApi::class,
  ExperimentalNativeApi::class,
  NativeRuntimeApi::class,
  NugetRuntimeApi::class,
)

package io.github.xxfast.kotlin.native.nuget.runtime

import kotlin.concurrent.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.staticCFunction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

private val keptTaskCallback =
  staticCFunction<
      COpaquePointer?, COpaquePointer?, Byte, COpaquePointer?, Unit,
      > { _, _, _, userData ->
    userData!!.asStableRef<LaunchResultHolder>().get().calls++
  }

private val keptItemCallback =
  staticCFunction<COpaquePointer?, Byte, COpaquePointer?, Unit> { _, _, userData ->
    userData!!.asStableRef<LaunchResultHolder>().get().calls++
  }

private val keptCompleteCallback = staticCFunction<COpaquePointer?, Unit> { _ -> }

private val keptErrorCallback = staticCFunction<COpaquePointer?, COpaquePointer?, Unit> { _, _ -> }

/**
 * Runs on `Dispatchers.Default` and keeps every task it was handed. A `Dispatchers.Default` worker
 * on Linux and Windows keeps one: the task its reusable task-queue continuation was last resumed
 * with, until that worker next waits on the queue. Which worker and which task is a race there;
 * here it is every task, so the test is exact.
 */
private class KeepingDispatcher : CoroutineDispatcher() {
  private val tasks: AtomicReference<List<Runnable>> = AtomicReference(emptyList())

  val kept: List<Runnable> get() = tasks.value

  override fun dispatch(context: CoroutineContext, block: Runnable) {
    while (true) {
      val before: List<Runnable> = tasks.value
      if (tasks.compareAndSet(before, before + block)) break
    }

    Dispatchers.Default.dispatch(context, block)
  }
}

/**
 * A finished C# call must not stay reachable from a task its dispatcher still holds: a task
 * reaches the coroutine's continuations, and through them whatever the export's body captured,
 * which for a generated export is every argument of the call (a C# object's `GCHandle` proxy
 * among them). No GC round frees an argument held that way.
 */
class LaunchKeptTaskTest {

  // The captured argument lives in this frame only, so nothing on the test's stack holds it.
  private fun launchAndFinish(
    dispatcher: CoroutineDispatcher,
    cancelled: Boolean,
  ): WeakReference<Any> {
    val argument = Any()
    val holder = LaunchResultHolder()
    val holderRef: StableRef<LaunchResultHolder> = StableRef.create(holder)

    val jobHandle: COpaquePointer = launchForCSharp(
      scope = CoroutineScope(dispatcher),
      callbackPtr = keptTaskCallback,
      userData = holderRef.asCPointer(),
      mappedType = ::nugetStdlibMappedType,
    ) {
      yield()
      check(argument.hashCode() == argument.hashCode())
      if (cancelled) awaitCancellation()
      null
    }

    val job: Job = jobHandle.asStableRef<Job>().get()
    runBlocking {
      if (cancelled) job.cancel()
      job.join()
    }

    assertEquals(1, holder.calls)
    NugetHandles.release(jobHandle)
    holderRef.dispose()
    return WeakReference(argument)
  }

  @Test
  fun `a task the dispatcher keeps does not keep a completed call's argument`() {
    val dispatcher = KeepingDispatcher()

    val argument: WeakReference<Any> = launchAndFinish(dispatcher, cancelled = false)
    GC.collect()

    assertTrue(dispatcher.kept.isNotEmpty(), "the dispatcher kept no task: the test proves nothing")
    assertNull(argument.get(), "a kept task still reaches the completed call's argument")
  }

  @Test
  fun `a task the dispatcher keeps does not keep a cancelled call's argument`() {
    val dispatcher = KeepingDispatcher()

    val argument: WeakReference<Any> = launchAndFinish(dispatcher, cancelled = true)
    GC.collect()

    assertTrue(dispatcher.kept.isNotEmpty(), "the dispatcher kept no task: the test proves nothing")
    assertNull(argument.get(), "a kept task still reaches the cancelled call's argument")
  }

  // The same guard for a collection, whose flow reads the argument between two suspensions.
  private fun collectAndFinish(dispatcher: CoroutineDispatcher): WeakReference<Any> {
    val argument = Any()
    val holder = LaunchResultHolder()
    val holderRef: StableRef<LaunchResultHolder> = StableRef.create(holder)

    val jobHandle: COpaquePointer = collectForCSharp(
      scope = CoroutineScope(dispatcher),
      onNextPtr = keptItemCallback,
      onCompletePtr = keptCompleteCallback,
      onErrorPtr = keptErrorCallback,
      userData = holderRef.asCPointer(),
      mappedType = ::nugetStdlibMappedType,
    ) { emit ->
      yield()
      check(argument.hashCode() == argument.hashCode())
      emit(null)
      yield()
    }

    runBlocking { jobHandle.asStableRef<Job>().get().join() }
    assertEquals(1, holder.calls)
    NugetHandles.release(jobHandle)
    holderRef.dispose()
    return WeakReference(argument)
  }

  @Test
  fun `a task the dispatcher keeps does not keep a finished collection's argument`() {
    val dispatcher = KeepingDispatcher()

    val argument: WeakReference<Any> = collectAndFinish(dispatcher)
    GC.collect()

    assertTrue(dispatcher.kept.isNotEmpty(), "the dispatcher kept no task: the test proves nothing")
    assertNull(argument.get(), "a kept task still reaches the finished collection's argument")
  }
}
