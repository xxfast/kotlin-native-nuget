package io.github.xxfast.kotlin.native.nuget.processor.cir

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The WinRT post-pass reads each line with its literals blanked, so a literal spelling a WinRT
 * type never reads as a reference to it, while the code around and inside it still does.
 */
class CirCodeOnlyTest {
  private val size = "global::Windows.Graphics.SizeInt32"
  private val q = "\""

  private fun blank(count: Int): String = " ".repeat(count)

  @Test
  fun `a line with no literal is the line`() {
    val line = "    public $size Grow($size size)"
    assertEquals(line, line.codeOnly())
  }

  @Test
  fun `a regular literal is blanked past its escapes`() {
    val line = "string a = $q\\$q${size.drop(2)}$q + F($size);"
    assertEquals("string a = $q${blank(size.length)}$q + F($size);", line.codeOnly())
  }

  @Test
  fun `a verbatim literal ends at a single quote, not a doubled one`() {
    val line = "var a = @$q$q$q$size$q$q$q; F($size);"
    assertEquals("var a = @$q${blank(size.length + 4)}$q; F($size);", line.codeOnly())
  }

  @Test
  fun `an interpolated literal keeps its holes and blanks its escaped braces`() {
    val line = "var a = $$q" + "x {typeof($size)} {{}} $q;"
    assertEquals("var a = $$q${blank(2)}{typeof($size)}${blank(6)}$q;", line.codeOnly())
  }

  @Test
  fun `a char literal is blanked, quote included, and a comment is kept`() {
    val line = "char c = '$q'; // $q$size$q"
    assertEquals("char c = ' '; // $q$size$q", line.codeOnly())
  }
}
