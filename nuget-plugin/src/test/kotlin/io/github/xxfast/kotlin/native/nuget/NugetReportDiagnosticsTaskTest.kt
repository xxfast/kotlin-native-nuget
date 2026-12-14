package io.github.xxfast.kotlin.native.nuget

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * ADR-100: the reader half of the forward diagnostic channel. The load-bearing test for the feature
 * is `scripts/verify-forward-diagnostics.sh` (a real build, run twice); this one only pins the file
 * format against the processor's writer: ADR-182's `{ "schemaVersion": 1, "diagnostics": [...] }`
 * root, braces inside a rendered hint, and the escaped newline of the source location suffix.
 */
class NugetReportDiagnosticsTaskTest {
  private fun file(vararg entries: String): String =
    """{ "schemaVersion": 1, "diagnostics": [ ${entries.joinToString(",\n")} ] }"""

  // ADR-246: a WinRT module reads the first producer and its `win-` producers, and every shared
  // diagnostic is in each of them.
  @Test
  fun `a diagnostic repeated across producers is reported once`() {
    val shared = """{"severity":"WARNING","kind":"K","declaration":"d","message":"shared"}"""
    val windowsOnly = """{"severity":"WARNING","kind":"K","declaration":"w","message":"windows"}"""
    val linux: File = createTempDirectory("diag-linux").toFile()
    val windows: File = createTempDirectory("diag-windows").toFile()
    File(linux, "NugetDiagnostics.json").writeText(file(shared))
    File(windows, "NugetDiagnostics.json").writeText(file(shared, windowsOnly))
    val lines: List<String> = forwardDiagnosticLines(setOf(linux, windows))
    assertEquals(2, lines.size, lines.toString())
  }

  @Test
  fun `parses a rendered diagnostic verbatim`() {
    val entries: List<ForwardDiagnosticEntry> = parseForwardDiagnostics(
      file(
        """
        {
          "severity": "WARNING",
          "kind": "SKIPPED_INHERITED_MEMBER",
          "declaration": "com.example.Tag.length",
          "message": "[nuget:SKIPPED_INHERITED_MEMBER] Skipping com.example.Tag.length: reason. hint\n    at /src/Tag.kt:12"
        }
        """.trimIndent()
      )
    )

    assertEquals(1, entries.size)
    assertEquals("WARNING", entries[0].severity)
    assertEquals("SKIPPED_INHERITED_MEMBER", entries[0].kind)
    assertEquals("com.example.Tag.length", entries[0].declaration)
    assertEquals(
      "[nuget:SKIPPED_INHERITED_MEMBER] Skipping com.example.Tag.length: reason. hint\n    at /src/Tag.kt:12",
      entries[0].message,
    )
  }

  @Test
  fun `keeps braces and quotes inside a message`() {
    val entries: List<ForwardDiagnosticEntry> = parseForwardDiagnostics(
      file(
        """
        {
          "severity": "WARNING",
          "kind": "SKIPPED_UNEXPORTED_DEPENDENCY_TYPE",
          "declaration": "com.example.Api.use",
          "message": "add include(\"com.dep\") to nuget { publish { } }"
        }
        """.trimIndent(),
        """
        {
          "severity": "INFO",
          "kind": "INFO_DROPPED_VARIANCE",
          "declaration": "com.example.Box",
          "message": "Note com.example.Box: variance dropped"
        }
        """.trimIndent(),
      )
    )

    assertEquals(2, entries.size)
    assertEquals("""add include("com.dep") to nuget { publish { } }""", entries[0].message)
    assertEquals("INFO", entries[1].severity)
  }

  @Test
  fun `decodes every escape the writer can emit`() {
    val entries: List<ForwardDiagnosticEntry> = parseForwardDiagnostics(
      file("""{"severity":"WARNING","kind":"K","declaration":"d","message":"a\tb\r\nA\\\u0001"}""")
    )
    assertEquals("a\tb\r\nA\\\u0001", entries[0].message)
  }

  @Test
  fun `malformed JSON fails fast naming the file`() {
    val failure = assertFailsWith<IllegalArgumentException> {
      parseForwardDiagnostics(
        """{"schemaVersion": 1, "diagnostics": [{"severity": "WARNING""",
        "build/x/NugetDiagnostics.json",
      )
    }
    assertContains(failure.message!!, "build/x/NugetDiagnostics.json")
  }

  @Test
  fun `an empty diagnostics list reports nothing`() {
    assertTrue(parseForwardDiagnostics("""{ "schemaVersion": 1, "diagnostics": [] }""").isEmpty())
    assertTrue(parseForwardDiagnostics("").isEmpty())
  }

  /**
   * ADR-182: the pre-0.9.0 bare-array root. Only a stale file can reach this (the plugin pins the
   * processor to its own version), and it must say so rather than report nothing.
   */
  @Test
  fun `a NugetDiagnostics json without the current schemaVersion fails naming the file`() {
    val error = assertFailsWith<IllegalArgumentException> {
      parseForwardDiagnostics(
        """[ { "severity": "WARNING", "kind": "SKIPPED_X", "declaration": "a", """ +
          """"message": "m" } ]""",
        "build/x/NugetDiagnostics.json",
      )
    }
    assertContains(error.message!!, "build/x/NugetDiagnostics.json")
    assertContains(error.message!!, "schemaVersion")
  }

  @Test
  fun `an object root with no schemaVersion fails naming the field`() {
    val error = assertFailsWith<IllegalArgumentException> {
      parseForwardDiagnostics("""{ "diagnostics": [] }""", "NugetDiagnostics.json")
    }
    assertContains(error.message!!, "schemaVersion")
  }

  @Test
  fun `a newer schemaVersion fails with the version it found`() {
    val error = assertFailsWith<IllegalArgumentException> {
      parseForwardDiagnostics(
        """{ "schemaVersion": 2, "diagnostics": [] }""",
        "NugetDiagnostics.json",
      )
    }
    assertContains(error.message!!, "schemaVersion 2")
    assertContains(error.message!!, "NugetDiagnostics.json")
  }

  @Test
  fun `unknown additive fields are ignored`() {
    val entry: ForwardDiagnosticEntry = parseForwardDiagnostics(
      """
      { "schemaVersion": 1, "producer": "x", "diagnostics": [
        {"severity":"WARNING","kind":"K","declaration":"d","message":"m","column":"3"}
      ] }
      """.trimIndent()
    ).single()
    assertEquals("m", entry.message)
  }

  @Test
  fun `a missing field fails fast naming the file`() {
    val failure = assertFailsWith<IllegalArgumentException> {
      parseForwardDiagnostics(
        file("""{"severity": "WARNING", "kind": "SKIPPED_INHERITED_MEMBER"}"""),
        "build/x/NugetDiagnostics.json",
      )
    }
    assertContains(failure.message!!, "build/x/NugetDiagnostics.json")
    assertContains(failure.message!!, "declaration")
  }

  /**
   * ADR-162 (ROADMAP line 58): the re-emitted console line LEADS with `<path>:<line>: `, the
   * kotlinc/KSP shape a build window linkifies. Composed here and not inside the processor's
   * `ForwardDiagnostic.format()`: KSP's own Gradle logger already prefixes that location to the
   * `w: [ksp] ...` line, so a leading location in `format()` would print it twice there.
   */
  @Test
  fun `a located entry composes a leading path and line`() {
    val entry: ForwardDiagnosticEntry = parseForwardDiagnostics(
      file(
        """
        {
          "severity": "WARNING",
          "kind": "SKIPPED_INHERITED_MEMBER",
          "declaration": "com.example.Tag.length",
          "file": "C:/src/Tag.kt",
          "line": "12",
          "message": "[nuget:SKIPPED_INHERITED_MEMBER] Skipping com.example.Tag.length: reason. hint\n    at C:/src/Tag.kt:12"
        }
        """.trimIndent()
      )
    ).single()

    assertEquals("C:/src/Tag.kt", entry.file)
    assertEquals("12", entry.line)
    assertTrue(
      entry.consoleLine().startsWith("C:/src/Tag.kt:12: [nuget:SKIPPED_INHERITED_MEMBER]"),
      "consoleLine=${entry.consoleLine()}",
    )
    // The message body is still the processor's verbatim string: one renderer, no drift.
    assertTrue(entry.consoleLine().endsWith(entry.message))
  }

  /**
   * The two fields are additive, so a scope-level diagnostic (which has no declaration to point
   * at) must still parse and print.
   */
  @Test
  fun `an entry with no location prints the message alone`() {
    val entry: ForwardDiagnosticEntry = parseForwardDiagnostics(
      file(
        """
        {
          "severity": "WARNING",
          "kind": "SKIPPED_ALL_DECLARATIONS",
          "declaration": "com.example",
          "message": "[nuget:SKIPPED_ALL_DECLARATIONS] Skipping com.example: reason. hint"
        }
        """.trimIndent()
      )
    ).single()

    assertEquals(null, entry.file)
    assertEquals(null, entry.line)
    assertEquals(entry.message, entry.consoleLine())
  }
}
