@file:OptIn(NativeRuntimeApi::class, NugetRuntimeApi::class, ObsoleteWorkersApi::class)

package io.github.xxfast.kotlin.native.nuget.runtime

import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** ADR-245 decision 8: the proxy table behind a `kotlin-winrt` interface position. */
class NugetProxiesTest {
  private interface Dish
  private class Bowl(val name: String, var open: Boolean = true) : Dish
  private class Plate(val name: String) : Dish

  private fun bowl(identity: Long, name: String): Bowl =
    NugetProxies.resolve(identity, Bowl::class, { it.open }) { Bowl(name) }

  @Test
  fun `one object is one proxy while Kotlin holds it`() {
    val oreo: Bowl = bowl(0x100, "Oreo's")

    assertSame(oreo, bowl(0x100, "Oreo's again"))
    assertNotSame(oreo, bowl(0x108, "Mylo's"))
  }

  @Test
  fun `the held proxy is answered before anything is made`() {
    val oreo: Bowl = bowl(0x110, "Oreo's")

    val found: Bowl =
      NugetProxies.resolve(0x110, Bowl::class, { it.open }) { error("made a second proxy") }

    assertSame(oreo, found)
  }

  @Test
  fun `each interface of an object has its own proxy`() {
    val oreo: Bowl = bowl(0x120, "Oreo's")
    val plate: Plate = NugetProxies.resolve(0x120, Plate::class, { true }) { Plate("Oreo's") }

    assertSame(oreo, bowl(0x120, "again"))
    assertSame(plate, NugetProxies.resolve(0x120, Plate::class, { true }) { Plate("again") })
  }

  @Test
  fun `a closed proxy is replaced`() {
    val oreo: Bowl = bowl(0x200, "Oreo's")
    oreo.open = false

    val fresh: Bowl = bowl(0x200, "new")
    assertEquals("new", fresh.name)
    assertSame(fresh, bowl(0x200, "again"))
  }

  /** Nothing pins such an object's pointer, so the next object at the address is another one. */
  @Test
  fun `a value that holds no reference is answered and not kept`() {
    val own = Bowl("Kotlin's own", open = false)

    assertSame(own, NugetProxies.resolve(0x210, Bowl::class, { it.open }) { own })
    assertEquals("new", bowl(0x210, "new").name)
  }

  private fun resolveAndDrop(count: Int) {
    repeat(count) { index -> bowl(0x1000L + index, "dropped") }
  }

  @Test
  fun `the table keeps no proxy alive`() {
    resolveAndDrop(200)
    GC.collect()

    repeat(200) { index -> assertEquals("new", bowl(0x1000L + index, "new").name) }
  }

  @Test
  fun `threads racing for one object agree on its proxy`() {
    val workers: List<Worker> = List(4) { Worker.start() }
    val seen: List<List<Bowl>> = workers
      .map { worker ->
        worker.execute(TransferMode.SAFE, {}) {
          List(500) { index ->
            NugetProxies.resolve(0x9000L + index, Bowl::class, { it.open }) { Bowl("$index") }
          }
        }
      }
      .map { future -> future.result }
    workers.forEach { worker -> worker.requestTermination().result }

    seen.drop(1).forEach { bowls ->
      bowls.forEachIndexed { index, bowl -> assertSame(seen.first()[index], bowl) }
    }
  }
}
