package io.github.xxfast.kotlin.native.nuget.processor.cir

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * ADR-246: a helper's region key comes from its model kind, never from its rendered text, so the
 * key is the same on every producer whatever the helper's content and rendering never throws on a
 * module that does not use `kotlin-winrt`. A declaration's key carries its generic arity, a key is
 * one marker word, and a region names the `_dispose` exports it owns without importing them.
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

  @Test fun `a generic declaration keys with its arity so its holder never shares the key`() {
    val generic = CirInterface(
      "IFoo",
      typeParameters = listOf(CirTypeParameter("T"), CirTypeParameter("U")),
      properties = emptyList(),
      methods = emptyList(),
    )
    assertEquals("decl:Demo.IFoo`2", regionKey("Demo", generic))
    assertEquals("decl:Demo.IFoo", regionKey("Demo", generic.copy(typeParameters = emptyList())))
  }

  @Test fun `a declaration region names its dispose export and a key is one marker word`() {
    val mood = CirEnum("Mood", "kn_demo", "kn_demo_mood", entries = emptyList())
    assertEquals(listOf("kn_demo_mood_dispose"), regionOwns(mood))
    val marked: String = buildString {
      region("    ", "decl:Demo.Pair2<Demo.WinOnly, int>", regionOwns(mood)) { appendLine("    x") }
    }
    assertEquals(
      "    #region knnuget abi:kn_demo_mood_dispose decl:Demo.Pair2<Demo.WinOnly,int>\n    x\n" +
        "    #endregion knnuget\n",
      marked,
    )
  }

  // A backticked `win thing` behind `@CSharpName` exports `kn_demo_win_thing_dispose` (ADR-117's
  // `asCSymbol`); the tag must name that export, not the prefix with its space squeezed out.
  @Test fun `a dispose tag is spelled as the export's C symbol`() {
    val spaced = CirEnum("WinThing", "kn_demo", "kn_demo_win thing", entries = emptyList())
    assertEquals(listOf("kn_demo_win_thing_dispose"), regionOwns(spaced))
    val marked: String = buildString {
      region("", "decl:Demo.WinThing", regionOwns(spaced)) { appendLine("x") }
    }
    assertEquals(
      "#region knnuget abi:kn_demo_win_thing_dispose decl:Demo.WinThing\nx\n#endregion knnuget\n",
      marked,
    )
  }

  @Test fun `stripping drops a fallback arm and keeps the primary`() {
    fun render(condition: Boolean): String = buildString {
      regionOrElse(
        "",
        "helper:Demo.bridge",
        condition,
        primary = { appendLine("bridge") },
        fallback = { appendLine("fallback") },
      )
    }
    assertEquals(
      "#region knnuget helper:Demo.bridge\nbridge\n#endregion knnuget\n" +
        "#region knnuget else\nfallback\n#endregion knnuget\n",
      render(true),
    )
    assertEquals("bridge\n", render(true).withoutRegionMarkers())
    assertEquals("fallback\n", render(false))
  }
}
