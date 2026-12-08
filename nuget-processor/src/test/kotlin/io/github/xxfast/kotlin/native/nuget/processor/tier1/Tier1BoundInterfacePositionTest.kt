package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticKind
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-088's boundary, driven through the real processor, as ADR-245 slice 2 widens it: a bound C#
 * interface is marshalled at parameter and return positions, nullable ones included, and at
 * property positions. Each position still deferred gets its own named diagnostic
 * (`SKIPPED_BOUND_TYPE_POSITION`), never the generic `SKIPPED_UNSUPPORTED_TYPE`, and never a
 * partial emission.
 *
 * The fixtures stand in for the reverse pipeline: a public `interface IFeedable` in a package the
 * manifest names is exactly what `nugetGenerateBindings` emits. An admitted position emits Kotlin
 * that calls the reverse pipeline's own `nugetIFeedableValue`/`nugetIFeedableHandleOut`, which do
 * not exist in a Tier 1 fixture, so the admitted cells pin the exports and the C# signatures
 * without compiling, and the `Farm_*` and `Barn_*` integration tests run them end to end.
 */
class Tier1BoundInterfacePositionTest {

  private fun manifestOption(implementable: Boolean = true): Map<String, String> {
    val file: File = Files.createTempFile("nuget-bound-types-", ".json").toFile()
    file.deleteOnExit()
    file.writeText(
      """
      {
        "interfaces": [
          { "kotlinName": "bound.menagerie.IFeedable", "csharpName": "Test.Menagerie.IFeedable", "implementable": $implementable }
        ]
      }
      """.trimIndent()
    )
    return mapOf("nuget.boundTypesManifest" to file.absolutePath)
  }

  private val boundStub: String =
    """
    package bound.menagerie

    interface IFeedable {
      fun describe(): String
    }
    """.trimIndent()

  /**
   * ADR-238: a nullable bound interface parameter binds, the null riding the null pointer. Kotlin
   * reads a present one through `nugetIFeedableValue`, which a Tier 1 fixture does not have, so
   * the generated Kotlin is pinned here and the call is proven by the `BowlsOrNone` rows.
   */
  @Test
  fun `a nullable bound interface parameter binds on the null pointer`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundnullable

          import bound.menagerie.IFeedable

          class Farm {
            fun adopt(feedable: IFeedable?): Int = if (feedable == null) 0 else 1
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    assertTrue(
      result.kspWarnings.none { "adopt" in it },
      "expected `IFeedable?` to bind; kspWarnings=${result.kspWarnings}",
    )
    assertTrue(
      "feedable?.let { bound.menagerie.nugetIFeedableValue(it) }" in result.generated,
      "expected the null-pointer read; generated=${result.generated}",
    )
    assertTrue(
      "feedable != null ? GCHandle.ToIntPtr(GCHandle.Alloc(feedable)) : IntPtr.Zero" in
        result.generatedCSharp,
      "expected the transfer handle only for a present value; " +
        "generatedCSharp=${result.generatedCSharp}",
    )
  }

  /**
   * ADR-245 slice 2: a bound interface property binds on the GCHandle wire, as a `val` getter and
   * a `var` getter and setter, on a class, an object and at top level. The getter hands out
   * through `nugetIFeedableHandleOut` and the setter reads through `nugetIFeedableValue`, neither
   * of which a Tier 1 fixture has, so the generated Kotlin is not compiled here (the `Barn`,
   * `Henhouse` and `Pasture` integration rows run it). C# spells the original bound type, never a
   * wrapper or a re-projected `IIFeedable`.
   */
  @Test
  fun `a bound interface property binds as a val and a var on a class, an object and at top level`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundproperty

          import bound.menagerie.IFeedable

          class Barn {
            val greeter: IFeedable get() = error("no greeter")
            var tenant: IFeedable
              get() = error("no tenant")
              set(value) {}
          }

          object Henhouse {
            var lodger: IFeedable
              get() = error("no lodger")
              set(value) {}
          }

          var grazer: IFeedable
            get() = error("no grazer")
            set(value) {}
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    assertTrue(
      result.kspWarnings.none { warning ->
        ForwardDiagnosticKind.SKIPPED_BOUND_TYPE_POSITION.name in warning
      },
      "expected every bound-interface property to bind; kspWarnings=${result.kspWarnings}",
    )
    listOf(
      "barn_get_greeter",
      "barn_get_tenant",
      "barn_set_tenant",
      "henhouse_get_lodger",
      "henhouse_set_lodger",
      "_get_grazer",
      "_set_grazer",
      "nugetIFeedableHandleOut(",
      "nugetIFeedableValue(",
    ).forEach { expected ->
      assertTrue(expected in result.generated, "expected `$expected` in the Kotlin")
    }
    val cs: String = result.generatedCSharp
    listOf(
      "public global::Test.Menagerie.IFeedable Greeter",
      "public global::Test.Menagerie.IFeedable Tenant",
      "public static global::Test.Menagerie.IFeedable Lodger",
      "public static global::Test.Menagerie.IFeedable Grazer",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#") }
    assertTrue("IIFeedable" !in cs, "a duplicate IIFeedable was projected:\n$cs")
  }

  /**
   * ADR-245 slice 2: a nullable bound interface result binds, the null riding the null pointer
   * as the ADR-238 nullable parameter does: a method return, and a nullable `var` property whose
   * setter is the nullable parameter route at a property position.
   */
  @Test
  fun `a nullable bound interface result binds as a method return and a property`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundnullableresult

          import bound.menagerie.IFeedable

          class Barn {
            fun strayOrNone(): IFeedable? = null
            var stray: IFeedable?
              get() = null
              set(value) {}
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    assertTrue(
      result.kspWarnings.none { warning -> "Barn." in warning },
      "expected both nullable results to bind; kspWarnings=${result.kspWarnings}",
    )
    listOf("barn_strayOrNone", "barn_get_stray", "barn_set_stray").forEach { expected ->
      assertTrue(expected in result.generated, "expected `$expected` in the Kotlin")
    }
    val cs: String = result.generatedCSharp
    listOf(
      "public global::Test.Menagerie.IFeedable? StrayOrNone()",
      "public global::Test.Menagerie.IFeedable? Stray",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#") }
  }

  /**
   * ADR-245 decision 3, the boxer `owned` order: `NugetMarshal.Wrap<T>` reports `owned` through
   * an `out`, so the caller's `finally` (the `CreateList`/`CreateSet`/`CreateMap` element loops)
   * reads it even when the bound boxer throws. It must still read `false` while the boxer runs,
   * as the `Boxers` arm already does, or the loop disposes the `IntPtr.Zero` it never received
   * and the host aborts. On the GCHandle wire the boxer cannot throw today, and a bound
   * collection element is still a skip (slice 5), so no integration row can make it throw; this
   * pins the order on the generated text instead.
   */
  @Test
  fun `Wrap leaves owned false while the bound boxer runs`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundboxerorder

          import bound.menagerie.IFeedable

          class Pen {
            fun legCounter(): (IFeedable) -> Int = { 0 }
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val cs: String = result.generatedCSharp
    val start: Int = cs.indexOf("internal static IntPtr Wrap<T>(T value, out bool owned)")
    assertTrue(start >= 0, "expected NugetMarshal.Wrap<T> in the C#")
    val lookup: MatchResult = requireNotNull(
      Regex("""BoundBoxers\.TryGetValue\(typeof\(T\), out Func<object, IntPtr>\? (\w+)\)""")
        .find(cs, start)
    ) { "expected the bound boxer lookup in Wrap<T>" }
    val boxer: String = lookup.groupValues[1]
    val call: Int = cs.indexOf("$boxer(value", lookup.range.last)
    assertTrue(call >= 0, "expected `$boxer(value` after the bound boxer lookup")
    val lastWrite: String? = Regex("""owned = (true|false);""")
      .findAll(cs.substring(start, call))
      .lastOrNull()
      ?.value
    assertTrue(
      lastWrite == "owned = false;",
      "expected `owned` to read false while the bound boxer runs; the last write before " +
        "`$boxer(value` is `$lastWrite`:\n${cs.substring(start, call + 40)}",
    )
  }

  /**
   * ADR-245 slice 2, the same `owned` order on the arm that writes a nested collection: a writer
   * that throws (an element's own boxer) must leave the caller's `finally` reading `false`.
   */
  @Test
  fun `Wrap leaves owned false while a collection writer runs`() {
    val cs: String = wrapFixtureCSharp()
    val start: Int = cs.indexOf("internal static IntPtr Wrap<T>(T value, out bool owned)")
    val lookup: MatchResult = requireNotNull(
      Regex("""CollectionWriters\.TryGetValue\(typeof\(T\), out Func<object, IntPtr>\? (\w+)\)""")
        .find(cs, start)
    ) { "expected the collection writer lookup in Wrap<T>" }

    assertOwnedFalseBefore(cs, start, "${lookup.groupValues[1]}(value", lookup.range.last)
  }

  /** ADR-245 slice 2, and on the scalar `nuget_wrap_*` arms, each an export that can fail. */
  @Test
  fun `Wrap leaves owned false while a scalar wrap export runs`() {
    val cs: String = wrapFixtureCSharp()
    val start: Int = cs.indexOf("internal static IntPtr Wrap<T>(T value, out bool owned)")

    listOf("string", "int", "char").forEach { scalar ->
      val call = "nuget_wrap_$scalar(($scalar)(object)value!"
      assertOwnedFalseBefore(cs, start, call, start)
    }
  }

  /**
   * ADR-245 decision 4, the GCHandle twin: a bound argument's transfer handle is C#'s until the
   * native call returns, so it is hoisted, zeroed after the call and freed in a `finally` while
   * still non-zero, on the plan route and on the legacy `suspend` route. `name ?? throw` sits in
   * the call expression itself, which is why the hand-over is after the call, not before it.
   */
  @Test
  fun `a bound argument's GCHandle is freed when a later argument throws`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundsibling

          import bound.menagerie.IFeedable

          class Barn {
            fun lodge(feedable: IFeedable, name: String): String = name
            suspend fun lodgeLater(feedable: IFeedable, name: String): String = name
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val cs: String = result.generatedCSharp
    listOf("Lodge(", "LodgeLaterAsync(").forEach { method ->
      val start: Int = cs.indexOf("public ${if (method == "Lodge(") "string" else "Task<string>"} $method")
      assertTrue(start >= 0, "expected $method in the C#:\n$cs")
      val body: String = cs.substring(start, cs.indexOf("\n        }\n", start))
      val declared: Int = body.indexOf("IntPtr feedableHandle = IntPtr.Zero;")
      val given: Int = body.indexOf("feedableHandle = GCHandle.ToIntPtr(GCHandle.Alloc(feedable));")
      val guard: Int = body.indexOf("name ?? throw new ArgumentNullException(nameof(name))")
      val handedOver: Int = body.indexOf("feedableHandle = IntPtr.Zero;", guard)
      val freed: Int =
        body.indexOf("if (feedableHandle != IntPtr.Zero) GCHandle.FromIntPtr(feedableHandle).Free();")
      assertTrue(
        declared in 0 until given && given < guard && guard < handedOver && handedOver < freed &&
          body.lastIndexOf("finally", freed) > handedOver,
        "expected $method to hoist, give, guard, hand over, then free in a finally:\n$body",
      )
    }
  }

  private fun wrapFixtureCSharp(): String = Tier1Harness.run(
    sources = mapOf(
      "Bound.kt" to boundStub,
      "Fixture.kt" to """
        package tier1.wraporder

        import bound.menagerie.IFeedable

        class Pen {
          fun legCounter(): (IFeedable) -> Int = { 0 }
        }
      """.trimIndent(),
    ),
    processorOptions = manifestOption(),
  ).generatedCSharp

  private fun assertOwnedFalseBefore(cs: String, start: Int, marker: String, from: Int) {
    assertTrue(start >= 0, "expected NugetMarshal.Wrap<T> in the C#")
    val call: Int = cs.indexOf(marker, from)
    assertTrue(call >= 0, "expected `$marker` in Wrap<T>")
    val lastWrite: String? = Regex("""owned = (true|false);""")
      .findAll(cs.substring(start, call))
      .lastOrNull()
      ?.value
    assertTrue(
      lastWrite == "owned = false;",
      "expected `owned` to read false while `$marker` runs; the last write before it is " +
        "`$lastWrite`:\n${cs.substring(start, call + 40)}",
    )
  }

  /**
   * The manifest's `implementable = false` case (`ITagged` before ADR-086/089 gave it a mint): a
   * plain Kotlin implementation returned here has nothing to become on the C# side, so the RETURN
   * is skipped with its own kind. This is not `SKIPPED_BOUND_TYPE_POSITION`: the position is fine,
   * the interface is the problem.
   */
  @Test
  fun `a return of a non-implementable bound interface fires SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundunimplementable

          import bound.menagerie.IFeedable

          class Farm {
            fun resident(): IFeedable = error("no resident")
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(implementable = false),
    )

    assertTrue(
      result.compiledClean,
      "expected no broken source for resident(); got: ${result.compileErrors}",
    )
    assertTrue(
      "export_farm_resident" !in result.generated,
      "expected the return to be entirely absent; generated=${result.generated}",
    )
    assertTrue(
      result.kspWarnings.any {
        it.contains(ForwardDiagnosticKind.SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE.name)
      },
      "expected SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE; kspWarnings=${result.kspWarnings}",
    )
  }

  /**
   * ADR-245 slice 2: a property's getter is a return, so a non-implementable bound interface
   * property (nullable or not) keeps a skip, now the return's own kind rather than the position
   * one, and nothing of it (getter or setter) is emitted.
   */
  @Test
  fun `a non-implementable bound interface property fires SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundunimplementableproperty

          import bound.menagerie.IFeedable

          class Barn {
            var tenant: IFeedable
              get() = error("no tenant")
              set(value) {}
            val stray: IFeedable? get() = null
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(implementable = false),
    )

    assertTrue(result.compiledClean, "expected no broken source; got: ${result.compileErrors}")
    listOf("barn_get_tenant", "barn_set_tenant", "barn_get_stray").forEach { export ->
      assertTrue(export !in result.generated, "expected `$export` absent:\n${result.generated}")
    }
    listOf("tenant", "stray").forEach { property ->
      assertTrue(
        result.kspWarnings.any { warning ->
          ForwardDiagnosticKind.SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE.name in warning &&
            "Barn.$property:" in warning
        },
        "expected SKIPPED_UNIMPLEMENTABLE_BOUND_INTERFACE for $property; " +
          "kspWarnings=${result.kspWarnings}",
      )
    }
    assertTrue(
      result.kspWarnings.none { warning ->
        ForwardDiagnosticKind.SKIPPED_BOUND_TYPE_POSITION.name in warning
      },
      "kspWarnings=${result.kspWarnings}",
    )
  }

  /**
   * The guard against re-projection: with the stub public, the forward root buckets would
   * otherwise admit it and mint a duplicate `IIFeedable` + backing wrapper, which could never be
   * passed to the bound reverse API.
   */
  @Test
  fun `a manifest-listed interface is never re-projected as a duplicate I-prefixed type`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundnoduplicate

          class Farm {
            fun size(): Int = 1
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val interop: String = result.generatedFiles.entries
      .single { entry -> entry.key.endsWith("Interop.cs") }
      .value
    assertTrue("IIFeedable" !in interop, "a duplicate IIFeedable was projected:\n$interop")
  }
}
