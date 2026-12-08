package io.github.xxfast.kotlin.native.nuget.processor.cir

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * ADR-246: a helper's region key comes from its model kind, never from its rendered text, so the
 * key is the same on every producer whatever the helper's content and rendering never throws on a
 * module that does not use `kotlin-winrt`.
 */
class CirRegionKeyTest {
  @Test fun `an error helper keys the same with and without exported exceptions`() {
    val plain: String = regionKey("Kotlin.Native.Interop", CirErrorHelper("kn_demo"))
    val exported: String = regionKey(
      "Kotlin.Native.Interop",
      CirErrorHelper("kn_demo", envelopeEntry = "kn_demo_envelope"),
    )
    assertEquals("helper:Kotlin.Native.Interop.CirErrorHelper", plain)
    assertEquals(plain, exported)
  }

  @Test fun `a bytes helper keys by its model kind under the namespace`() {
    assertEquals("helper:Demo.CirBytesHelper", regionKey("Demo", CirBytesHelper("kn_demo")))
  }
}
