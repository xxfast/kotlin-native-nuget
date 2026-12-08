package io.github.xxfast.kotlin.native.nuget.processor.cir

import io.github.xxfast.kotlin.native.nuget.processor.forward.BoundWire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-246: under `nuget.winrtSuperset` a bound box's externs are named for its exports, so a
 * Windows-only box rendered ahead of a shared one leaves the shared one's lines alone. Without the
 * superset they stay positional, as every module without `kotlin-winrt` has always rendered them.
 */
class CirStableBoundNamesTest {
  private val windowsOnly = CirBoundBox("IWinOnly", "kn_win_box", "kn_win_unbox", BoundWire.GcHandle)
  private val shared = CirBoundBox("IShared", "kn_shared_box", "kn_shared_unbox", BoundWire.GcHandle)

  private fun render(stable: Boolean, vararg boxes: CirBoundBox): String = buildString {
    renderMarshalHelper(
      CirMarshalHelper("kn_demo", boundBoxes = boxes.toList(), stableBoundNames = stable),
    )
  }

  private fun sharedLines(source: String): List<String> =
    source.lines().filter { line -> "kn_shared_" in line || "IShared" in line }

  @Test fun `a shared box reads the same whether a windows-only box precedes it`() {
    val windows: List<String> = sharedLines(render(stable = true, windowsOnly, shared))
    val elsewhere: List<String> = sharedLines(render(stable = true, shared))
    assertTrue(windows.any { "Native_kn_shared_box" in it }, windows.joinToString("\n"))
    assertEquals(elsewhere, windows)
  }

  @Test fun `without the superset a box keeps its positional names`() {
    val source: String = render(stable = false, windowsOnly, shared)
    assertTrue("Native_bound_box_1(" in source, source)
    assertTrue("Native_bound_unbox_1(" in source, source)
    assertTrue("Native_kn_shared_box" !in source, source)
    assertTrue("Native_kn_shared_unbox" !in source, source)
  }
}
