package io.github.xxfast.kotlin.native.nuget.runtime

import kotlin.concurrent.AtomicInt
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.reflect.KClass
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.sched_yield

/**
 * One Kotlin proxy per COM object and interface, for as long as Kotlin holds it (ADR-245 decision
 * 8). A `kotlin-winrt` interface's `wrap` answers a new proxy on every crossing, and the proxy has
 * no `equals`, so an object C# passes twice would be two unequal values in Kotlin.
 *
 * The table is the module's own. `kotlin-winrt`'s wrapper cache also answers `Any` positions, which
 * must keep seeing the projected class behind an object that once crossed as an interface.
 */
@OptIn(ExperimentalNativeApi::class)
@NugetRuntimeApi
public object NugetProxies {
  private data class Key(val identity: Long, val type: KClass<*>)

  private const val SWEEP_FLOOR: Int = 64

  // Held for a table operation only, never across a call into COM or C#.
  private val lock: AtomicInt = AtomicInt(0)
  private val live: HashMap<Key, WeakReference<Any>> = HashMap()
  private var sweepAt: Int = SWEEP_FLOOR

  /**
   * The [type] proxy Kotlin still holds for the COM object [identity] names, else [make]'s. It asks
   * the table first, so an object that has since crossed as its class is still found as the proxy a
   * collection holds.
   *
   * [ownsReference] is whether a value holds an open reference on its COM object. Only such a value
   * is kept: it pins the object, so [identity], the object's `IUnknown`, cannot be reused by
   * another one while it lives. A Kotlin object behind its own COM wrapper holds none.
   */
  public fun <T : Any> resolve(
    identity: Long,
    type: KClass<T>,
    ownsReference: (T) -> Boolean,
    make: () -> T,
  ): T {
    val key = Key(identity, type)
    locked { find<T>(key) }?.takeIf(ownsReference)?.let { known -> return known }

    val made: T = make()
    if (!ownsReference(made)) return made
    return locked {
      // Another thread may have made one meanwhile; the first stays, and this one is collected.
      find<T>(key)?.takeIf(ownsReference) ?: made.also { keep(key, made) }
    }
  }

  @Suppress("UNCHECKED_CAST") // `resolve` is the only writer, and it keeps a `T` under its own class.
  private fun <T : Any> find(key: Key): T? = live[key]?.get() as T?

  private fun keep(key: Key, proxy: Any) {
    if (live.size >= sweepAt) {
      live.values.removeAll { held -> held.get() == null }
      sweepAt = maxOf(SWEEP_FLOOR, live.size * 2)
    }
    live[key] = WeakReference(proxy)
  }

  @OptIn(ExperimentalForeignApi::class)
  private inline fun <R> locked(block: () -> R): R {
    while (!lock.compareAndSet(0, 1)) sched_yield()
    try {
      return block()
    } finally {
      lock.value = 0
    }
  }
}
