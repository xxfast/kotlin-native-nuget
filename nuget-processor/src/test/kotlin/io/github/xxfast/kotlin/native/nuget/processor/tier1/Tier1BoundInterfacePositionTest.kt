package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardDiagnosticKind
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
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
   * [boundStub] with the reverse pipeline's two funnel functions, at the signatures
   * `nugetGenerateBindings` emits, so the generated Kotlin can be compiled. `internal`, so the
   * processor does not export them.
   */
  private val boundStubWithFunnel: String =
    """
    package bound.menagerie

    import kotlinx.cinterop.COpaquePointer

    interface IFeedable {
      fun describe(): String
    }

    internal fun nugetIFeedableValue(handle: COpaquePointer): IFeedable = TODO()
    internal fun nugetIFeedableHandleOut(value: IFeedable): COpaquePointer = TODO()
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
    assertOwnedFalseBefore(cs, start, "${lookup.groupValues[1]}(value", lookup.range.last)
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
      val returnType: String = if (method == "Lodge(") "string" else "Task<string>"
      val start: Int = cs.indexOf("public $returnType $method")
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

  /** The consumer half of a C# compile: the bound interface the manifest names. */
  private val consumerFeedable: String =
    "namespace Test.Menagerie { public interface IFeedable { string Describe(); } }"

  private fun assertCompiles(result: Tier1Result) {
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, consumerFeedable)
    assertTrue(build.exitCode == 0, "expected the generated C# to compile:\n${build.log}")
  }

  /**
   * Backlog `gchandle-lambda-payload-late-invocation-disposes-a-gchandle`: a lambda payload on the
   * GCHandle wire is a fresh GCHandle, not a `StableRef`, so it has its own delegate segment
   * (`Bound`) and thunk, whose ctx miss frees the handle, never `NugetMarshal.Dispose`. Its
   * delegate claims the slot before its read, as a COM payload's does. A suspend lambda's Begin
   * thunk frees it the same way.
   */
  @Test
  fun `a GCHandle lambda payload has its own thunk that frees it on a ctx miss`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStubWithFunnel,
        "Fixture.kt" to """
          package tier1.boundlate

          import bound.menagerie.IFeedable

          class Pen {
            fun inspect(look: (IFeedable) -> Int): Int = 0
            suspend fun inspectLater(look: suspend (IFeedable) -> Int): Int = 0
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
    val cs: String = result.generatedCSharp
    val free = "if (a0 != IntPtr.Zero) GCHandle.FromIntPtr(a0).Free();"
    listOf(
      "internal static int NugetBoundIntCallbackThunk(",
      "internal static IntPtr NugetAsyncBoundBeginThunk(",
    ).forEach { head ->
      val miss: String = member(cs, head).substringAfter("if (target is null)")
        .substringBefore("}")
      assertTrue(free in miss, "expected the GCHandle freed on a miss:\n$miss")
      assertFalse("NugetMarshal.Dispose(a0)" in miss, "expected no StableRef dispose:\n$miss")
    }
    assertTrue(
      "nugetClaimed = a0; a0 = IntPtr.Zero; " +
        "var nugetPayload0 = NugetMarshal.TakeGcHandle<global::Test.Menagerie.IFeedable>" +
        "(nugetClaimed);" in cs,
      "expected the GCHandle slot claimed before its read:\n$cs",
    )
    assertTrue(result.compileErrors.isEmpty(), "got: ${result.compileErrors}")
    assertCompiles(result)
  }

  /**
   * A legacy `suspend` or Flow prelude takes a bound argument ahead of every other lowering but a
   * suspend lambda's: a throw from an earlier lowering would strand the reference C# gave (the
   * guarded prelude reports the throw and never reaches a later take).
   */
  @Test
  fun `a legacy prelude takes a bound argument before the other lowerings`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStubWithFunnel,
        "Fixture.kt" to """
          package tier1.boundorder

          import bound.menagerie.IFeedable
          import kotlinx.coroutines.flow.Flow
          import kotlinx.coroutines.flow.flowOf

          class Pen {
            suspend fun mix(names: List<String>, feedable: IFeedable): Int = names.size
            fun parade(names: List<String>, feedable: IFeedable): Flow<String> = flowOf()
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )
    listOf("_pen_mix_async\")", "_pen_parade_collect\")").forEach { export ->
      val start: Int = result.generated.indexOf(export)
      assertTrue(start >= 0, "expected `$export`:\n${result.generated}")
      val body: String = result.generated.substring(start).substringBefore("@CName(")
      val bound: Int = body.indexOf("val feedableArg = ")
      val names: Int = body.indexOf("val namesArg = ")
      assertTrue(bound in 0 until names, "expected the bound take first:\n$body")
    }
    assertTrue(result.compileErrors.isEmpty(), "got: ${result.compileErrors}")
  }

  /** The text of the C# member that starts at [head], up to its closing brace at member depth. */
  private fun member(cs: String, head: String): String {
    val start: Int = cs.indexOf(head)
    assertTrue(start >= 0, "expected `$head` in the C#:\n$cs")
    return cs.substring(start, cs.indexOf("\n        }\n", start))
  }

  /**
   * A value class's members: a bound result and a bound argument both ride the ordinary route, not
   * the shipped value-class one. The result needs its error slot (handing one out can throw), the
   * argument its hoisted prelude: the shipped route spells arguments inline and named a
   * `feedableHandle` it never declared.
   */
  @Test
  fun `a value class member binds a bound interface result and argument`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundvalueclass

          import bound.menagerie.IFeedable

          value class Paddock(val name: String) {
            val goat: IFeedable? get() = null
            val keeperOrNull: IFeedable get() = error("none")
            fun keeper(): IFeedable = error("none")
            fun stray(): IFeedable? = null
            fun lodge(feedable: IFeedable): String = name
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(
      result.kspWarnings.none { "Paddock" in it },
      "expected every Paddock member to bind; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = result.generatedCSharp
    val take = "NugetMarshal.TakeGcHandle<global::Test.Menagerie.IFeedable>"
    listOf("Keeper()", "KeeperOrNull", "Goat", "Stray()").forEach { name ->
      val head: String = Regex("""public global::Test\.Menagerie\.IFeedable\?? """ + Regex.escape(name))
        .find(cs)?.value ?: error("expected `$name` in the C#:\n$cs")
      val text: String = member(cs, head)
      assertTrue("throw NugetErrorNative.BuildException(error);" in text, "expected a slot:\n$text")
    }
    listOf("Keeper()", "KeeperOrNull").forEach { name ->
      val text: String = member(cs, "public global::Test.Menagerie.IFeedable $name")
      assertTrue("resultGcHandle.Free();" in text, "expected the non-null result's take:\n$text")
    }
    val goat: String = member(cs, "public global::Test.Menagerie.IFeedable? Goat")
    assertTrue(
      "return nativeResult == IntPtr.Zero ? null : $take(nativeResult);" in goat,
      "expected the nullable getter's null-pointer take:\n$goat",
    )
    val stray: String = member(cs, "public global::Test.Menagerie.IFeedable? Stray()")
    assertTrue(
      "return nativeResult == IntPtr.Zero ? null : $take(nativeResult);" in stray,
      "expected the nullable method result's null-pointer take:\n$stray",
    )
    val lodge: String = member(cs, "public string Lodge(")
    assertTrue(
      "IntPtr feedableHandle = IntPtr.Zero;" in lodge &&
        "if (feedableHandle != IntPtr.Zero) GCHandle.FromIntPtr(feedableHandle).Free();" in lodge,
      "expected the bound argument on the ordinary route's hoisted prelude:\n$lodge",
    )
    // Kotlin owns the handle once `Native_Lodge` returns: without the hand-over the `finally`
    // frees a handle Kotlin already took.
    val call: Int = lodge.indexOf("Native_Lodge(")
    assertTrue(
      call >= 0 && lodge.substring(call).lines()[1].trim() == "feedableHandle = IntPtr.Zero;",
      "expected `feedableHandle = IntPtr.Zero;` as the statement after `Native_Lodge(`:\n$lodge",
    )
    assertTrue(
      "bound.menagerie.nugetIFeedableHandleOut(" in result.generated.orEmpty(),
      "expected the Kotlin result to cross through the funnel; generated=${result.generated}",
    )
    assertCompiles(result)
  }

  /**
   * ADR-245 decision 4 on the property route: a bound extension receiver's GCHandle is hoisted,
   * zeroed after each call that consumes it and freed in the `finally` while still non-zero, so a
   * setter value refused after it (`value ?? throw`, a null list element) cannot leak it. The
   * ADR-079 two-call getter mints a fresh one for its `_value` call: the presence call's was
   * Kotlin's from the moment it returned.
   */
  @Test
  fun `a bound extension receiver is handed over per call and freed when the setter value throws`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundreceiver

          import bound.menagerie.IFeedable

          var IFeedable.nick: String get() = "" set(value) {}
          var IFeedable.pals: List<String> get() = emptyList() set(value) {}
          var IFeedable.weight: Int? get() = null set(value) {}
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val cs: String = result.generatedCSharp
    val give = "receiverHandle = GCHandle.ToIntPtr(GCHandle.Alloc(receiver));"
    val handOver = "receiverHandle = IntPtr.Zero;"
    val free = "if (receiverHandle != IntPtr.Zero) GCHandle.FromIntPtr(receiverHandle).Free();"
    val nick: String = member(cs, "public string Nick")
    val setter: String = nick.substring(nick.indexOf("set\n"))
    val declared: Int = setter.indexOf("IntPtr receiverHandle = IntPtr.Zero;")
    val given: Int = setter.indexOf(give)
    val guard: Int = setter.indexOf("value ?? throw new ArgumentNullException(nameof(value))")
    val handedOver: Int = setter.indexOf(handOver, guard)
    val freed: Int = setter.indexOf(free)
    assertTrue(
      declared in 0 until given && given < guard && guard < handedOver && handedOver < freed &&
        setter.lastIndexOf("finally", freed) > handedOver,
      "expected the Nick setter to hoist, give, guard, hand over, then free in a finally:\n$setter",
    )
    val pals: String = member(cs, "public IReadOnlyList<string> Pals")
    val palsSetter: String = pals.substring(pals.indexOf("set\n"))
    assertTrue(
      palsSetter.indexOf(give) < palsSetter.indexOf("valueHandle = NugetMarshal.CreateList(") &&
        free in palsSetter,
      "expected the receiver given before the list is built, " +
        "and freed in the finally:\n$palsSetter",
    )
    val weight: String = member(cs, "public int? Weight")
    val presence: Int =
      weight.indexOf("Native_IfeedableGetWeight(receiverHandle, out IntPtr error);")
    val regiven: Int = weight.indexOf(give, presence)
    val value: Int =
      weight.indexOf("Native_IfeedableGetWeightValue(receiverHandle, out IntPtr error2);")
    assertTrue(
      presence >= 0 && weight.indexOf(handOver, presence) < regiven && regiven < value &&
        weight.indexOf(handOver, value) > value,
      "expected the two-call getter to hand over, mint afresh, and hand over again:\n$weight",
    )
    // The has-value setter's two branches each call once, so each hands over after its own call:
    // a branch without it would leave the `finally` freeing a handle Kotlin already took.
    val dispatch: String = weight.substring(weight.indexOf("set\n"))
    listOf(
      "Native_IfeedableSetWeight(receiverHandle, value.Value, out IntPtr error);",
      "Native_IfeedableSetWeightNull(receiverHandle, out IntPtr error);",
    ).forEach { call ->
      val at: Int = dispatch.indexOf(call)
      assertTrue(
        at >= 0 && dispatch.substring(at).lines()[1].trim() == handOver,
        "expected `$handOver` as the statement after `$call`:\n$dispatch",
      )
    }
    assertCompiles(result)
  }

  /**
   * ADR-245 decision 4 on the legacy `Flow`, `StateFlow` and `SharedFlow` parameter routes: every
   * call site (the collect delegate, the re-invoked mint, the `.Value` read, the held acquire, the
   * nullable probe) declares the bound argument's handle, gives it inside the `try`, hands it over
   * after the call and frees it in the `finally`. None mints it inline in the call any more.
   */
  @Test
  fun `a bound argument on the Flow routes is hoisted and freed when a later argument throws`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundflow

          import bound.menagerie.IFeedable
          import kotlinx.coroutines.flow.*

          class Herd {
            fun watch(f: IFeedable, name: String): Flow<Int> = emptyFlow()
            fun watchMaybe(f: IFeedable, name: String): Flow<Int>? = null
            fun state(f: IFeedable, name: String): StateFlow<Int> = MutableStateFlow(0)
            fun held(f: IFeedable, name: String): MutableStateFlow<Int> = MutableStateFlow(0)
            fun shared(f: IFeedable, name: String): SharedFlow<Int> = MutableSharedFlow()
          }

          fun IFeedable.watchFrom(name: String): Flow<Int> = emptyFlow()
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )

    assertTrue(
      result.kspWarnings.none { "Herd" in it || "watchFrom" in it },
      "expected every Flow member to bind; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = result.generatedCSharp
    val gives: List<String> =
      Regex("""[^\n]*GCHandle\.ToIntPtr\(GCHandle\.Alloc\((f|receiver)\)\)[^\n]*""")
        .findAll(cs).map { it.value.trim() }.toList()
    assertTrue(gives.size >= 10, "expected a give per Flow call site:\n${gives.joinToString("\n")}")
    assertTrue(
      gives.all { line -> Regex("""^(f|receiver)Handle = GCHandle""").containsMatchIn(line) },
      "expected every give to be a hoisted statement, never inline in a call:\n" +
        gives.joinToString("\n"),
    )
    val frees: Int = Regex(
      """if \((f|receiver)Handle != IntPtr\.Zero\) """ +
        """GCHandle\.FromIntPtr\((f|receiver)Handle\)\.Free\(\);""",
    )
      .findAll(cs).count()
    assertTrue(
      frees == gives.size,
      "expected a finally free per give: ${gives.size} gives, $frees frees",
    )
    // Kotlin owns the handle once the call returns, so each give is handed over after its call;
    // a free without the hand-over would release a handle Kotlin already took (a double free).
    val handOvers: Int = Regex("""(?m)^\s*(f|receiver)Handle = IntPtr\.Zero;""").findAll(cs).count()
    assertTrue(
      handOvers == gives.size,
      "expected a hand-over per give: ${gives.size} gives, $handOvers hand-overs",
    )
    assertCompiles(result)
  }

  /**
   * ADR-245 decision 4, Kotlin's half: C# stops owning a transfer GCHandle once the call returns,
   * so Kotlin reads every bound argument before any lowering that can throw (an enum ordinal out
   * of range, a value class's `init`). Otherwise the handle reaches neither side's release.
   */
  @Test
  fun `Kotlin reads a bound argument before any other lowering`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStub,
        "Fixture.kt" to """
          package tier1.boundfirst

          import bound.menagerie.IFeedable

          enum class Mood { CALM }

          value class Gate(val n: Int) { init { require(n > 0) } }

          class Herd {
            fun pick(mood: Mood, gate: Gate, f: IFeedable): Int = 0
          }

          var Gate.keeper: IFeedable
            get() = error("none")
            set(value) {}
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val kotlin: String = result.generated.orEmpty()
    val pick: String = kotlin.substring(kotlin.indexOf("herd_pick\")"))
    val read: Int = pick.indexOf("(bound.menagerie.nugetIFeedableValue(f)).let { nugetBound0 ->")
    assertTrue(
      read >= 0 && read < pick.indexOf("Mood.entries[mood]") && read < pick.indexOf("Gate(gate)"),
      "expected the bound read ahead of the enum and value class lowerings:\n${pick.take(600)}",
    )
    // A setter: the value's read comes before the value-class receiver is rebuilt.
    val keeper: String = kotlin.substring(kotlin.indexOf("gate_set_keeper\")"))
    val value: Int = keeper.indexOf("(bound.menagerie.nugetIFeedableValue(value)).let {")
    assertTrue(
      value >= 0 && value < keeper.indexOf("Gate(receiver)"),
      "expected the setter's bound value read ahead of the receiver's lowering:\n" +
        keeper.take(600),
    )
  }

  /**
   * The shipped value-class route spells its arguments inline, with no prelude, so a member taking
   * an argument built into a call-scoped handle named a local it never declared (CS0103). Such a
   * member now rides the ordinary route, as a bound argument does, with its prelude and `finally`.
   */
  @Test
  fun `a value class member taking a handle-built argument rides the ordinary route`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.valueclassprelude

          interface Pet { fun name(): String }

          data class Point(val x: Int, val y: Int)

          @JvmInline value class Names(val items: List<String>)

          @JvmInline value class Spot(val point: Point)

          @JvmInline value class Box<T>(val item: T)

          @JvmInline
          value class Tag(val name: String) {
            fun tags(names: List<String>): Int = names.size
            fun bytes(data: ByteArray): Int = data.size
            fun pet(pet: Pet): String = pet.name()
            fun at(point: Point?): Int = point?.x ?: 0
            fun plain(count: Int): Int = count
            // A value class crosses as its underlying, so it needs the prelude its underlying does.
            fun grouped(names: Names): Int = 0
            fun spotted(spot: Spot): Int = 0
            fun boxed(box: Box<*>): Int = 0
          }
        """.trimIndent(),
      ),
    )

    assertTrue(
      result.kspWarnings.none { "Tag" in it },
      "expected every Tag member to bind; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = result.generatedCSharp
    listOf("Tags", "Bytes", "Pet", "At", "Grouped", "Spotted", "Boxed").forEach { method ->
      assertTrue(
        Regex("""private static extern \w+ Native_$method\([^\n]*out IntPtr error\);""")
          .containsMatchIn(cs),
        "expected `$method` on the ordinary route's error-slot extern:\n$cs",
      )
    }
    assertTrue(
      Regex("""private static extern int Native_Plain\([^\n]*int count\);""").containsMatchIn(cs),
      "expected an inline argument to keep the shipped value-class route:\n$cs",
    )
    assertTrue(result.compiledClean, "expected the module to compile; got: ${result.compileErrors}")
    assertTrue(
      Tier1CSharpCompile.compile(result, "").exitCode == 0,
      "expected the generated C# to compile",
    )
  }

  /**
   * A legacy route's wire containers are declared zero before the `try` and built inside it, so a
   * second build that throws (a null element) still reaches the `finally` that disposes the first.
   */
  @Test
  fun `a legacy route builds every wire container inside its try`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.legacycontainers

          class Shelf {
            suspend fun both(a: List<String>, b: List<String>): Int = 0
          }
        """.trimIndent(),
      ),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )

    val both: String = member(result.generatedCSharp, "public Task<int> BothAsync(")
    val tryAt: Int = both.indexOf("try", both.indexOf("IntPtr bHandle = IntPtr.Zero;"))
    listOf("a", "b").forEach { name ->
      val declared: Int = both.indexOf("IntPtr ${name}Handle = IntPtr.Zero;")
      val built: Int = both.indexOf("${name}Handle = NugetMarshal.CreateList(")
      assertTrue(
        declared in 0 until tryAt && built > tryAt,
        "expected `$name`'s container declared before the try and built inside it:\n$both",
      )
    }
    assertTrue(
      Tier1CSharpCompile.compile(result, "").exitCode == 0,
      "expected the generated C# to compile",
    )
  }

  /**
   * ADR-245 decision 4 for a bound extension RECEIVER: C# hands its GCHandle over once the call
   * returns, so Kotlin reads it before a defaulted parameter's lowering (here a value class's
   * `init`) can throw. It used to be read inside the call, after the default locals.
   */
  @Test
  fun `Kotlin reads a bound extension receiver before a defaulted parameter's lowering`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStubWithFunnel,
        "Fixture.kt" to """
          package tier1.boundreceiverfirst

          import bound.menagerie.IFeedable

          @JvmInline value class Gate(val n: Int) { init { require(n > 0) } }

          fun IFeedable.greet(gate: Gate = Gate(1)): String = ""
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val kotlin: String = result.generated.orEmpty()
    val greet: String = kotlin.substring(kotlin.indexOf("ifeedable_greet\")"))
    val read: Int =
      greet.indexOf("(bound.menagerie.nugetIFeedableValue(receiver)).let { nugetBound0 ->")
    assertTrue(
      read >= 0 && read < greet.indexOf("val default_gate = "),
      "expected the receiver read ahead of the default's lowering:\n${greet.take(700)}",
    )
    assertTrue(
      "nugetBound0.nuget_ext_" in greet,
      "expected the call made on the hoisted receiver:\n${greet.take(700)}",
    )
    assertTrue(result.compiledClean, "expected the module to compile; got: ${result.compileErrors}")
  }

  /**
   * The read-first locals are minted off the names the export body reads, so a user parameter
   * spelled `nugetBound0` or a top-level property spelled `nugetBoundValue` keeps its own value
   * instead of being shadowed by the generator's local.
   */
  @Test
  fun `a bound read-first local never shadows a user name`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStubWithFunnel,
        "Fixture.kt" to """
          package tier1.boundshadow

          import bound.menagerie.IFeedable

          class Barn {
            fun lodge(a: IFeedable, nugetBound0: String): String = nugetBound0
            fun pair(a: IFeedable, nugetBound0: IFeedable): Int = 0
          }
        """.trimIndent(),
        "Default.kt" to """
          import bound.menagerie.IFeedable

          var nugetBoundValue: IFeedable
            get() = error("none")
            set(value) {}
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val kotlin: String = result.generated.orEmpty()
    assertTrue(
      ".lodge(nugetBound0_, nugetBound0)" in kotlin,
      "expected the user's `nugetBound0` passed through untouched:\n$kotlin",
    )
    assertTrue(
      "nugetBoundValue = nugetBoundValue_" in kotlin,
      "expected the setter to assign the property, not the local to itself:\n$kotlin",
    )
    assertTrue(result.compiledClean, "expected the module to compile; got: ${result.compileErrors}")
  }

  /**
   * A value class's secondary constructor names a call-scoped handle (a bound transfer GCHandle,
   * a collection) in its `CreateChecked` call, so it declares it before the `try`, builds it
   * inside, hands a GCHandle over after the call and releases what is left in the `finally`. It
   * named the local without declaring it (CS0103), and an `IReadOnlyList<>` parameter had no
   * `using` (CS0246).
   */
  @Test
  fun `a value class secondary constructor declares and releases its call-scoped handles`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStubWithFunnel,
        "Fixture.kt" to """
          package tier1.boundvalueconstructor

          import bound.menagerie.IFeedable

          @JvmInline value class Paddock(val name: String) {
            constructor(feedable: IFeedable) : this(feedable.describe())
            constructor(names: List<String>, sep: Char) : this(names.joinToString(sep.toString()))
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val cs: String = result.generatedCSharp
    val bound: String = member(cs, "private static IntPtr CreateChecked_2(")
    val declared: Int = bound.indexOf("IntPtr feedableHandle = IntPtr.Zero;")
    val given: Int = bound.indexOf("feedableHandle = GCHandle.ToIntPtr(GCHandle.Alloc(feedable));")
    val call: Int = bound.indexOf("Native_Create_2(feedableHandle, out IntPtr error);")
    val free = "if (feedableHandle != IntPtr.Zero) GCHandle.FromIntPtr(feedableHandle).Free();"
    val freed: Int = bound.indexOf(free)
    assertTrue(
      declared in 0 until given && given < call && call < freed &&
        bound.substring(call).lines()[1].trim() == "feedableHandle = IntPtr.Zero;" &&
        bound.lastIndexOf("finally", freed) > call,
      "expected the constructor to hoist, give, hand over, then free in a finally:\n$bound",
    )
    val list: String = member(cs, "private static IntPtr CreateChecked_3(")
    assertTrue(
      "IntPtr namesHandle = IntPtr.Zero;" in list &&
        "if (namesHandle != IntPtr.Zero) { NugetListNative.Dispose(namesHandle); }" in list,
      "expected the list constructor to declare and dispose its handle:\n$list",
    )
    assertTrue(result.compiledClean, "expected the module to compile; got: ${result.compileErrors}")
    assertCompiles(result)
  }

  /**
   * ADR-235 on the GCHandle wire: a value class over a bound interface is a view of its
   * underlying, so its record struct crosses as the interface's own GCHandle at every position
   * (receiver, argument, result, nullable, property) and Kotlin re-wraps it. The receiver is read
   * once: a second read of a transferred GCHandle would free it twice.
   */
  @Test
  fun `a value class over a bound interface binds at every position`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStubWithFunnel,
        "Fixture.kt" to """
          package tier1.boundpen

          import bound.menagerie.IFeedable

          @JvmInline value class Pen(val feedable: IFeedable) {
            fun label(): String = feedable.describe()
            fun with(other: IFeedable): Pen = Pen(other)
          }

          class Yard {
            fun hold(pen: Pen): Int = 1
            fun pick(): Pen = error("none")
            fun maybe(pen: Pen?): Pen? = pen
            var slot: Pen? = null
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(
      result.kspWarnings.none { "Pen" in it || "Yard" in it },
      "expected every Pen position to bind; kspWarnings=${result.kspWarnings}",
    )
    val cs: String = result.generatedCSharp
    val feedable = "global::Test.Menagerie.IFeedable"
    listOf(
      "public readonly record struct Pen($feedable Feedable)",
      "public string Label()",
      "public global::Interop.Pen With($feedable other)",
      "public int Hold(global::Interop.Pen pen)",
      "public global::Interop.Pen Pick()",
      "public global::Interop.Pen? Maybe(global::Interop.Pen? pen)",
      "public global::Interop.Pen? Slot",
    ).forEach { head -> assertTrue(head in cs, "expected `$head` in the C#:\n$cs") }
    // A `default(Pen)` has no interface to hand over: refused before `GCHandle.Alloc(null)`.
    val hold: String = member(cs, "public int Hold(global::Interop.Pen pen)")
    val refusal: Int = hold.indexOf("default(Pen) carries no Feedable")
    assertTrue(
      refusal >= 0 && refusal < hold.indexOf("GCHandle.Alloc("),
      "expected the default struct refused before its interface is given:\n$hold",
    )
    val kotlin: String = result.generated.orEmpty()
    listOf("pen_label", "pen_with").forEach { name ->
      val start: Int = kotlin.indexOf("@CName(\"library_tier1_boundpen__$name\")")
      assertTrue(start >= 0, "expected the `$name` export:\n$kotlin")
      val end: Int = kotlin.indexOf("@CName(", start + 1).let { if (it < 0) kotlin.length else it }
      val body: String = kotlin.substring(start, end)
      assertTrue(
        body.split("nugetIFeedableValue(value").size - 1 == 1,
        "expected the receiver read once:\n$body",
      )
    }
    assertTrue(result.compiledClean, "expected the module to compile; got: ${result.compileErrors}")
    assertCompiles(result)
  }

  /**
   * An interface-bridge slot boxes a bound interface through `NugetMarshal.Wrap<T>` (a C# getter's
   * result) and `FromHandle<T>` (a setter's argument), which find it in `BoundBoxers` /
   * `BoundUnboxers`. Those were filled only from lambda types, so in a module with no lambda over
   * `IFeedable` a C#-implemented `IKeeper.Tenant` threw `NotSupportedException` on first use.
   */
  @Test
  fun `a bound interface on an interface-bridge slot registers its box and unbox`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStubWithFunnel,
        "Fixture.kt" to """
          package tier1.boundslot

          import bound.menagerie.IFeedable

          interface Keeper {
            var tenant: IFeedable
          }

          class Kennel {
            fun inspect(keeper: Keeper): IFeedable = keeper.tenant
            fun install(keeper: Keeper, feedable: IFeedable) { keeper.tenant = feedable }
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
    )

    val cs: String = result.generatedCSharp
    listOf("BoundBoxers", "BoundUnboxers").forEach { table ->
      val start: Int = cs.indexOf("$table =")
      val body: String = cs.substring(start, cs.indexOf("};", start))
      assertTrue(
        "[typeof(global::Test.Menagerie.IFeedable)] =" in body,
        "expected `$table` to carry IFeedable:\n$body",
      )
    }
    assertTrue(
      "_IFeedable_box\")" in result.generated.orEmpty() &&
        "_IFeedable_unbox\")" in result.generated.orEmpty(),
      "expected the Kotlin box and unbox exports:\n${result.generated}",
    )
    assertTrue(result.compiledClean, "expected the module to compile; got: ${result.compileErrors}")
    assertCompiles(result)
  }

  /**
   * ADR-245 slice 5: a bound interface binds as a `suspend` result and a `Flow` element, nullable
   * or not, at a method, a property, top level, a value class and an interface member, and a C#
   * class implementing that interface crosses. Each used to skip with
   * `SKIPPED_BOUND_TYPE_POSITION`; before that they spelled `Task<IFeedable>` (CS0246) and
   * `KotlinFlow<global::Interop.IFeedable>` (CS0234).
   */
  @Test
  fun `a bound interface binds as a suspend result and a Flow element`() {
    val result = Tier1Harness.run(
      sources = mapOf(
        "Bound.kt" to boundStubWithFunnel,
        "Fixture.kt" to """
          package tier1.boundasync

          import bound.menagerie.IFeedable
          import kotlinx.coroutines.flow.*

          class Later {
            suspend fun later(): IFeedable? = null
            suspend fun now(): IFeedable = error("none")
            fun flowMaybe(): Flow<IFeedable?> = emptyFlow()
            fun flow(): Flow<IFeedable> = emptyFlow()
            val stream: Flow<IFeedable> get() = emptyFlow()
            fun state(): StateFlow<IFeedable?> = MutableStateFlow(null)
          }

          suspend fun adopted(): IFeedable = error("none")

          interface Waiter {
            suspend fun serve(): IFeedable?
            fun watch(): Flow<IFeedable>
            val queue: Flow<IFeedable?>
            fun name(): String
          }

          class Diner {
            fun seat(waiter: Waiter): String = waiter.name()
          }

          @JvmInline value class Trough(val name: String) {
            suspend fun fill(): IFeedable = error("none")
            fun stream(): Flow<IFeedable> = emptyFlow()
          }
        """.trimIndent(),
      ),
      processorOptions = manifestOption(),
      libraries = listOf(Tier1Classpath.kotlinxCoroutinesCore),
    )

    val skipped: List<String> =
      result.kspWarnings.filter { warning -> "[nuget:SKIPPED_" in warning }
    assertTrue(skipped.isEmpty(), "expected every member to bind; skipped=$skipped")
    val cs: String = result.generatedCSharp
    val feedable = "global::Test.Menagerie.IFeedable"
    listOf(
      "public Task<$feedable?> LaterAsync(",
      "public Task<$feedable> NowAsync(",
      "public KotlinFlow<$feedable?> FlowMaybe()",
      "public KotlinFlow<$feedable> Flow()",
      "public KotlinFlow<$feedable> Stream",
      "public KotlinStateFlow<$feedable?> State()",
      "public static Task<$feedable> AdoptedAsync(",
      "Task<$feedable?> ServeAsync(",
      "KotlinFlow<$feedable> Watch()",
      "KotlinFlow<$feedable?> Queue",
      "public Task<$feedable> FillAsync(",
    ).forEach { head -> assertTrue(head in cs, "expected `$head` in the C#:\n$cs") }
    // The erased reads go through the GCHandle wire's own boxer and unboxer entries.
    listOf("NugetMarshal.FromHandle<$feedable>(", "[typeof($feedable)] = ").forEach { expected ->
      assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs")
    }
    assertTrue(result.compiledClean, "expected the module to compile; got: ${result.compileErrors}")
    assertCompiles(result)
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

  /**
   * `owned` reads false while [marker] runs, and turns true only through `Owning(...)` once it
   * has returned: a call reported without `Owning` leaves the minted box undisposed.
   */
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
    val line: String = cs.substring(cs.lastIndexOf('\n', call) + 1, cs.indexOf('\n', call))
    assertTrue(
      "return Owning($marker" in line && line.trimEnd().endsWith(", out owned);"),
      "expected `$marker` reported through `Owning(..., out owned)`:\n$line",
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
