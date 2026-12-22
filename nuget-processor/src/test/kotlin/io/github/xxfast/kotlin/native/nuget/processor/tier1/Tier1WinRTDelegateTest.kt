package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.CSWINRT_STUBS
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.RUNTIME
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.TABLE
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.nameTable
import io.github.xxfast.kotlin.native.nuget.processor.tier1.Tier1WinRTRuntimeClassTest.Companion.projections
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ADR-245 slice 9 (decision 10): a `kotlin-winrt` delegate (`fun interface TimerElapsedHandler :
 * WinRTProjectedDelegate`, signature `delegate({iid})`, named by the table's `DELEGATE` row)
 * crosses as the CsWinRT delegate at a parameter, a return and a property of a synchronous member.
 * It rides the returned-lambda handle (ADR-236): C# mints a Kotlin function over the delegate
 * (`nuget_func_from_managed`) and Kotlin wraps it in the SAM constructor; Kotlin hands out
 * `sam::invoke` and C# builds the delegate over its `KotlinAction`/`KotlinFunc`. Arguments and the
 * result cross erased, so a runtime class, interface, enum, struct, primitive or string each works.
 *
 * Every other position, an arity above 3, a generic delegate and a parameter or result with no
 * erased crossing skip as `WINRT_UNSUPPORTED_SHAPE`, naming the delegate.
 */
class Tier1WinRTDelegateTest {

  @Test
  fun `a delegate binds at every position with no processor error and both halves compile`() {
    assertTrue(matrix.kspErrors.isEmpty(), "expected no error; kspErrors=${matrix.kspErrors}")
    assertTrue(matrix.compiledClean, "expected the Kotlin to compile: ${matrix.compileErrors}")
    val skipped: List<String> = matrix.kspWarnings.filter { warning ->
      "[nuget:SKIPPED_" in warning && "tier1.winrtdelegate." in warning
    }
    assertTrue(skipped.isEmpty(), "expected every member to bind: $skipped")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(matrix, STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  @Test
  fun `C# spells the CsWinRT delegate at every position`() {
    val cs: String = code(matrix.generatedCSharp)
    listOf(
      "public Feeder($FED? onServed)",
      "public $SOURCE? OnElapsed",
      "public $FED OnRefill",
      "public $ASK Asker",
      "public void Schedule($SOURCE handler, int delayMillis)",
      "public bool IsPresent($FED? handler)",
      "public $SOURCE Counter()",
      "public $FED? MaybeBowl(bool present)",
      "public void Signal($BUFFER handler)",
      "public void Judge($VERDICT handler)",
      "public $VERDICT Judging()",
      "public bool Ask($ASK handler)",
      "public $NAME Namer()",
      "public $PICK Picker()",
      "public void Flag($FLAGS handler)",
      "public void Offer($MAYBE handler)",
      "public void Refill(global::Kotlin.Native.Interop.KotlinOptional<$FED?> handler = default)",
      "public $FED Attempt()",
      "public static $FED? OnDinner",
      "public static $FED Bell()",
      "public static void DinnerBell($FED handler, int times)",
      "public static $FED TopBowl()",
      "public static void ServeWith(this global::Interop.Feeder receiver, $FED handler)",
      "public static void Adopt($SOURCE handler)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
  }

  /**
   * Decision 10, C# to Kotlin: C# mints a Kotlin function over the delegate through the wrapper's
   * conversion (`NugetManagedLambda.Mint`, so Kotlin's cleaner owns the C# key), never the
   * per-call callback pair, and Kotlin wraps the function in the delegate's SAM constructor.
   */
  @Test
  fun `a delegate parameter mints a Kotlin function and Kotlin wraps it in the SAM constructor`() {
    val cs: String = code(matrix.generatedCSharp)
    val schedule: String = member(cs, "Schedule(")
    listOf(
      "(KotlinAction<$MEDIA>)new Action<$MEDIA>(",
      "handler ?? throw new ArgumentNullException(nameof(handler))",
      ".Invoke!))._handle",
    ).forEach { expected ->
      assertTrue(expected in schedule, "expected `$expected` in Schedule:\n$schedule")
    }
    listOf("GCHandle", "UserData").forEach { absent ->
      assertTrue(absent !in schedule, "expected no per-call `$absent` in Schedule:\n$schedule")
    }
    val present: String = member(cs, "IsPresent(")
    assertTrue(
      "handler is null ? NugetKotlinHandle.Null : " in present,
      "expected a null delegate as the null handle in IsPresent:\n$present",
    )
    val ask: String = member(cs, "Ask(")
    assertTrue(
      "(KotlinFunc<$MEDIA, bool>)new Func<$MEDIA, bool>(" in ask,
      "expected the Func wrapper in Ask:\n$ask",
    )

    val kotlin: String = matrix.generated
    val export: String = export(kotlin, "__feeder_schedule")
    assertTrue(
      "windows.pets.SourceHandler(nugetUncheckedCast(" in export,
      "expected the SAM constructor in schedule:\n$export",
    )
    val nullable: String = export(kotlin, "__feeder_isPresent")
    assertTrue(
      "?.let" in nullable && "windows.pets.FedHandler(nugetUncheckedCast(" in nullable,
      "expected a null-propagating SAM constructor in isPresent:\n$nullable",
    )
  }

  /**
   * Decision 10, Kotlin to C#: Kotlin hands out `sam::invoke` on the returned-lambda route and C#
   * builds the CsWinRT delegate over the wrapper that owns the handle.
   */
  @Test
  fun `a delegate return hands out the SAM's invoke and C# builds the delegate over it`() {
    val cs: String = code(matrix.generatedCSharp)
    val counter: String = member(cs, "Counter(")
    assertTrue(
      "new $SOURCE(new KotlinAction<$MEDIA>(" in counter && ").Invoke!)" in counter,
      "expected the delegate over the wrapper in Counter:\n$counter",
    )
    val maybe: String = member(cs, "MaybeBowl(")
    assertTrue(
      "== IntPtr.Zero ? null : new $FED(new KotlinAction(" in maybe,
      "expected the null pointer as a null delegate in MaybeBowl:\n$maybe",
    )
    val picker: String = member(cs, "Picker(")
    assertTrue(
      "new $PICK(new KotlinFunc<int, $RESULT>(" in picker,
      "expected the Func wrapper in Picker:\n$picker",
    )

    val kotlin: String = matrix.generated
    assertTrue("::invoke" in export(kotlin, "__feeder_counter"), "expected `::invoke` in counter")
    val maybeExport: String = export(kotlin, "__feeder_maybeBowl")
    assertTrue(
      "?.let" in maybeExport && "::invoke" in maybeExport,
      "expected a null-propagating `::invoke` in maybeBowl:\n$maybeExport",
    )
    val attempt: String = export(kotlin, "__feeder_attempt")
    assertTrue(
      ".getOrThrow())::invoke" in attempt,
      "expected the `Result` unwrapped before `::invoke` in attempt:\n$attempt",
    )
  }

  /** A property is the return case on its getter and the parameter case on its setter. */
  @Test
  fun `a delegate property reads as a return and writes as a parameter`() {
    val cs: String = code(matrix.generatedCSharp)
    val elapsed: String = member(cs, "OnElapsed")
    listOf(
      "new $SOURCE(new KotlinAction<$MEDIA>(",
      "value is null ? NugetKotlinHandle.Null : ",
      "new Action<$MEDIA>(value.Invoke!)",
    ).forEach { expected ->
      assertTrue(expected in elapsed, "expected `$expected` in OnElapsed:\n$elapsed")
    }
    val refill: String = member(cs, "OnRefill")
    assertTrue(
      "value ?? throw new ArgumentNullException(nameof(value))" in refill,
      "expected the null guard in OnRefill's setter:\n$refill",
    )
    val kotlin: String = matrix.generated
    assertTrue(
      "windows.pets.SourceHandler(nugetUncheckedCast(" in kotlin.substringAfter("onElapsed_set"),
      "expected the SAM constructor in the onElapsed setter",
    )
  }

  /** ADR-245 decision 12: a member whose only WinRT type is a delegate is experimental too. */
  @Test
  fun `a member naming only a delegate is experimental`() {
    val cs: String = matrix.generatedCSharp
    listOf(
      "public bool IsPresent(",
      "public $FED OnRefill",
      "public static $FED TopBowl()",
      "public Feeder(",
    ).forEach { head -> assertTrue(experimental(cs, head), "expected `$head` experimental") }
    assertTrue(!experimental(cs, "public string Title()"), "expected `Title` not experimental")
  }

  /**
   * ADR-246 rule (a): the floor names no delegate and compiles with no projection, the lambda
   * wrappers and the managed-lambda adapter included (the matrix has no plain lambda member, so
   * every wrapper arity is one only a delegate asked for).
   */
  @Test
  fun `the marked matrix compiles on every gate branch and the floor drops every delegate`() {
    val floor: String = floorText(marked.generatedCSharp)
    assertTrue("Windows.Pets" !in code(floor), "expected no delegate on the floor:\n$floor")
    assertTrue("public string Title()" in floor, "expected the plain member to stay:\n$floor")
    gatedBranchBuilds(marked, STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * The arguments cross erased, so an enum only a delegate names (`FileAttributes`, through
   * `FlagsHandler`) still gets its gated erased rows: the member binds and names it.
   */
  @Test
  fun `an enum only a delegate names keeps its gated erased rows`() {
    val cs: String = marked.generatedCSharp
    val row = "[typeof(global::Windows.Storage.FileAttributes)] = static handle =>"
    val at: Int = cs.indexOf(row)
    assertTrue(at >= 0, "expected `$row` in the C#:\n$cs")
    val open: Int = cs.lastIndexOf("#region knnuget", at)
    assertTrue(
      cs.substring(open, cs.indexOf('\n', open)).startsWith("#region knnuget winrt"),
      "expected `$row` inside a winrt region:\n${cs.substring(open, at + row.length)}",
    )
  }

  /**
   * Every position a delegate does not cross at is a named skip, never a generator failure: a
   * collection, a `Flow`, a `suspend` member's result, a lambda payload or result, a receiver
   * and a value class.
   */
  @Test
  fun `every other position skips with WINRT_UNSUPPORTED_SHAPE and the rest binds`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegateposition

          import kotlinx.coroutines.flow.Flow
          import kotlinx.coroutines.flow.emptyFlow
          import windows.pets.FedHandler

          class Bowl {
            fun title(): String = "Mylo"
            fun queue(handlers: List<FedHandler>): Int = handlers.size
            fun queued(): List<FedHandler> = emptyList()
            fun named(): Map<String, FedHandler> = emptyMap()
            fun stream(): Flow<FedHandler> = emptyFlow()
            suspend fun made(): FedHandler = FedHandler { }
            fun through(pass: (FedHandler) -> Unit) { pass(FedHandler { }) }
            fun maker(): () -> FedHandler = { FedHandler { } }
            fun boxedIn(wrapped: Wrapped): Int = 0
          }

          @JvmInline
          value class Wrapped(val handler: FedHandler)

          fun FedHandler.poke() { this() }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(ROWS)),
      libraries = listOf(stubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    assertTrue(
      result.kspWarnings.none { "ERROR_INTERNAL_GENERATOR_FAILURE" in it },
      "expected no generator failure; kspWarnings=${result.kspWarnings}",
    )
    listOf(
      "Bowl.queue", "Bowl.queued", "Bowl.named", "Bowl.stream", "Bowl.made",
      "Bowl.through", "Bowl.maker", "poke",
    ).forEach { member ->
      assertTrue(
        result.kspWarnings.any { warning ->
          "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE]" in warning && member in warning
        },
        "expected $member skipped as WINRT_UNSUPPORTED_SHAPE; kspWarnings=${result.kspWarnings}",
      )
    }
    val cs: String = code(result.generatedCSharp)
    assertTrue("Windows.Pets" !in cs, "expected no member naming the delegate:\n$cs")
    assertTrue("public string Title()" in cs, "expected the rest of Bowl to bind:\n$cs")
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * Every owner a delegate member can sit on: an interface (C# implements it too), an abstract
   * class and its override, a sealed arm, a constructor `val` and a data class component.
   */
  @Test
  fun `a delegate member binds or skips by name on every owner`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegateowner

          import windows.pets.FedHandler

          interface Dish {
            var onFed: FedHandler?
            fun ring(handler: FedHandler)
            fun made(): FedHandler
          }

          abstract class Tray {
            abstract val kept: FedHandler
            abstract fun ring(handler: FedHandler)
            open fun made(): FedHandler = FedHandler { }
          }

          class Steel : Tray() {
            override val kept: FedHandler = FedHandler { }
            override fun ring(handler: FedHandler) { handler() }
            override fun made(): FedHandler = kept
          }

          sealed class Meal {
            abstract fun ring(handler: FedHandler)
            class Wet : Meal() {
              override fun ring(handler: FedHandler) { handler() }
              fun own(): FedHandler = FedHandler { }
            }
          }

          class Plate(val onFed: FedHandler, var onEmpty: FedHandler?)

          data class Order(val onFed: FedHandler, val count: Int)

          fun serve(dish: Dish): Dish = dish
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(ROWS)),
      libraries = listOf(stubs),
    )
    val cs: String = code(result.generatedCSharp)
    listOf(
      "$FED? OnFed { get; set; }",
      "void Ring($FED handler);",
      "$FED Made();",
      "public abstract $FED Kept { get; }",
      "public abstract void Ring($FED handler);",
      "public virtual $FED Made()",
      "public override $FED Kept",
      "public override void Ring($FED handler)",
      "public override $FED Made()",
      "public virtual void Ring($FED handler)",
      "public $FED Own()",
      "public Plate($FED onFed, $FED? onEmpty)",
      "public $FED? OnEmpty",
      "public Order($FED onFed, int count)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    // #635 review 12: a C# class implements the interface too, the edges reversed.
    assertTrue(
      result.kspWarnings.none { warning -> "[nuget:SKIPPED_UNIMPLEMENTABLE_INTERFACE]" in warning },
      "expected a C# implementation of Dish to bind; kspWarnings=${result.kspWarnings}",
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    assertTrue(
      result.kspWarnings.none { "ERROR_INTERNAL_GENERATOR_FAILURE" in it },
      "expected no generator failure; kspWarnings=${result.kspWarnings}",
    )
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, STUBS, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * #635 review 12: a delegate binds wherever a plain lambda does. An enum's member takes and
   * returns one and a value class's member returns one, as the minted function handle (never the
   * per-call callback pair, which Kotlin could not keep). A value class member taking one stays
   * refused, as it is for a plain lambda, with the delegate named.
   */
  @Test
  fun `a delegate binds on an enum's members and returns from a value class's`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegateenum

          import windows.pets.FedHandler

          enum class Mood {
            Calm;

            fun ring(handler: FedHandler) { handler() }
            fun made(): FedHandler = FedHandler { }
          }

          @JvmInline
          value class Tag(val raw: Int) {
            fun made(): FedHandler = FedHandler { }
            fun ring(handler: FedHandler) { handler() }
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(ROWS),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(stubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    val kotlin: String = result.generated
    val ring: String = export(kotlin, "__mood_ring")
    assertTrue(
      "windows.pets.FedHandler(nugetUncheckedCast(" in ring && "handlerPtr" !in ring,
      "expected the SAM constructor over a function handle in ring:\n$ring",
    )
    listOf("__mood_made", "__tag_made").forEach { suffix ->
      val made: String = export(kotlin, suffix)
      assertTrue("::invoke" in made, "expected the SAM's invoke handed out in $suffix:\n$made")
    }
    val cs: String = code(result.generatedCSharp)
    listOf(
      "public static void Ring(this global::Interop.Mood mood, $FED handler)",
      "public static $FED Made(this global::Interop.Mood mood)",
      "public $FED Made()",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    val refused: String? = result.kspWarnings.firstOrNull { warning ->
      "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE]" in warning && "Tag.ring" in warning
    }
    assertTrue(
      refused != null && "windows.pets.FedHandler" in refused,
      "expected Tag.ring refused naming the delegate; kspWarnings=${result.kspWarnings}",
    )
    val floor: String = floorText(result.generatedCSharp)
    assertTrue("Windows.Pets" !in code(floor), "expected no delegate on the floor:\n$floor")
    gatedBranchBuilds(result, STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * #635 review 12: a C# class implementing an ordinary Kotlin interface crosses a delegate at its
   * properties, inputs and results, as it does a plain lambda, with the edges reversed: Kotlin
   * hands C# the SAM's `invoke` and wraps what C# returns in the SAM constructor, and C# builds
   * the CsWinRT delegate over the wrapper and mints a function over the one it returns.
   */
  @Test
  fun `a C# implementation of a Kotlin interface crosses a delegate at every slot`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegatebridge

          import windows.pets.AskHandler
          import windows.pets.FedHandler

          interface Dish {
            var onFed: FedHandler?
            fun ring(handler: FedHandler)
            fun made(): FedHandler
            fun asker(): AskHandler
          }

          fun title(): String = "Mylo"
          fun serve(dish: Dish): Dish = dish
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(ROWS),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(stubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    assertTrue(
      result.kspWarnings.none { "[nuget:SKIPPED_" in it || "ERROR_INTERNAL" in it },
      "expected every member and the bridge to bind; kspWarnings=${result.kspWarnings}",
    )
    val bridge: String = export(result.generated, "__dish_bridge_create_winrt")
    listOf(
      "value?.let { NugetHandles.retain((it)::invoke as Any) }" to "the setter's write",
      "windows.pets.FedHandler(nugetUncheckedCast(ref.asStableRef<Any>().get()))" to "a result",
      "NugetHandles.retain((handler)::invoke as Any)" to "an input",
      "windows.pets.AskHandler(nugetUncheckedCast(" to "a result with a payload",
    ).forEach { (expected, what) ->
      assertTrue(expected in bridge, "expected `$expected` for $what in the bridge:\n$bridge")
    }
    val cs: String = code(result.generatedCSharp)
    listOf(
      "new $FED(new KotlinAction(arg0).Invoke!)",
      "NugetManagedLambda.Result((KotlinAction)new Action(result.Invoke!))",
      "(KotlinFunc<$MEDIA, bool>)new Func<$MEDIA, bool>(result.Invoke!)",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    val floor: String = floorText(result.generatedCSharp)
    assertTrue("Windows.Pets" !in code(floor), "expected no delegate on the floor:\n$floor")
    assertTrue(
      "public static string Title()" in floor,
      "expected the plain member to stay:\n$floor",
    )
    gatedBranchBuilds(result, STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * #635 review 12: a `suspend` member and a `Flow`-returning member take a delegate, as they take
   * a plain lambda. It crosses as the minted function handle on the route's own wire slot, and
   * Kotlin reads it into the SAM constructor before the coroutine launches, so the C# wrapper may
   * go the moment the extern returns. A delegate returned from a `suspend` member stays refused.
   */
  @Test
  fun `a suspend member and a Flow member take a delegate, read before the launch`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegateasync

          import kotlinx.coroutines.flow.Flow
          import kotlinx.coroutines.flow.emptyFlow
          import windows.pets.AskHandler
          import windows.pets.FedHandler

          class Bowl {
            fun title(): String = "Mylo"
            suspend fun later(handler: FedHandler) { handler() }
            suspend fun maybe(handler: AskHandler?, count: Int): Boolean = handler != null
            fun stream(handler: FedHandler): Flow<Int> = emptyFlow()
            suspend fun made(): FedHandler = FedHandler { }
          }

          suspend fun soon(handler: FedHandler) { handler() }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(ROWS),
        "nuget.winrtSuperset" to "true",
      ),
      libraries = listOf(stubs, Tier1Classpath.kotlinxCoroutinesCore),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    val skipped: List<String> = result.kspWarnings
      .filter { warning -> "[nuget:SKIPPED_" in warning }
    assertTrue(
      skipped.size == 1 && "SKIPPED_WINRT_UNSUPPORTED_SHAPE" in skipped.single() &&
        "Bowl.made" in skipped.single(),
      "expected only Bowl.made skipped, naming the delegate; skipped=$skipped",
    )
    val kotlin: String = result.generated
    mapOf(
      "__bowl_later_async" to "windows.pets.FedHandler(nugetUncheckedCast(",
      "__bowl_maybe_async" to "windows.pets.AskHandler(nugetUncheckedCast(",
      "__bowl_stream_collect" to "windows.pets.FedHandler(nugetUncheckedCast(",
      "__soon_async" to "windows.pets.FedHandler(nugetUncheckedCast(",
    ).forEach { (suffix, read) ->
      val export: String = export(kotlin, suffix)
      val at: Int = export.indexOf(read)
      val launch: Int = export.indexOf("ForCSharp(")
      assertTrue(
        at in 0 until launch && "handlerPtr" !in export,
        "expected `$read` before the launch in $suffix, and no per-call pair:\n$export",
      )
    }
    val cs: String = code(result.generatedCSharp)
    listOf(
      "LaterAsync($FED handler",
      "MaybeAsync($ASK? handler, int count",
      "Stream($FED handler",
      "SoonAsync($FED handler",
    ).forEach { expected -> assertTrue(expected in cs, "expected `$expected` in the C#:\n$cs") }
    val floor: String = floorText(result.generatedCSharp)
    assertTrue("Windows.Pets" !in code(floor), "expected no delegate on the floor:\n$floor")
    assertTrue("public string Title()" in floor, "expected the plain member to stay:\n$floor")
    gatedBranchBuilds(result, STUBS).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * CsWinRT marks a deprecated SDK type `[Obsolete]`, with a message (CS0618) or without one
   * (CS0612). A member over one of any kind (a delegate, a runtime class, an interface, an enum, a
   * struct) still binds, and the generated file compiles with warnings as errors.
   */
  @Test
  fun `members over deprecated SDK types compile on every gate branch`() {
    val kinds = Regex("""public (delegate|sealed class|enum|struct|interface) """)
    val deprecated: String = "#pragma warning disable CS0618, CS0612\n" +
      STUBS.replace(kinds) { match ->
        val message: String = if (match.groupValues[1] == "delegate") "" else "(\"deprecated\")"
        "[global::System.Obsolete$message] ${match.value}"
      }
    assertTrue(
      "[global::System.Obsolete] public delegate void FedHandler" in deprecated &&
        Regex("""Obsolete\("deprecated"\)\] public sealed class MediaSource\b""")
          .containsMatchIn(deprecated),
      "expected the stubs marked obsolete:\n$deprecated",
    )
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(matrix, deprecated, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
    gatedBranchBuilds(marked, deprecated).forEach { (branch, build) ->
      assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
    }
  }

  /**
   * #635 review 2: a returned delegate's target is the `KotlinAction` or `KotlinFunc` wrapper, so
   * C# can dispose it and still hold the delegate. Every synchronous `Invoke` refuses a disposed
   * wrapper by name before a zero handle reaches Kotlin.
   */
  @Test
  fun `a disposed lambda wrapper refuses to invoke`() {
    val cs: String = code(matrix.generatedCSharp)
    val invokes: List<String> = Regex("""public (?:void|TResult) Invoke\(""").findAll(cs)
      .map { match -> cs.substring(match.range.first).substringBefore("\n        }") }.toList()
    assertTrue(invokes.size >= 4, "expected the wrappers' Invoke methods:\n$cs")
    invokes.forEach { invoke ->
      assertTrue(
        "ObjectDisposedException.ThrowIf(_handle.IsInvalid, this);" in invoke,
        "expected a disposal guard in:\n$invoke",
      )
    }
  }

  /**
   * #635 review 3: Kotlin retains every argument before it calls a C# delegate. With two or more,
   * a first read that throws (a closed runtime class) would strand the rest, so each is claimed
   * before its read and the adapter releases the ones no read reached.
   */
  @Test
  fun `a managed lambda of two or more arguments releases the ones no read reached`() {
    val cs: String = code(matrix.generatedCSharp)
    val action: String = cs.substringAfter("class NugetManagedAction<T1, T2> ")
      .substringBefore("\n    }")
    assertTrue(
      "Claim<T1>(args, 0)" in action && "Claim<T2>(args, 1)" in action &&
        "ReleaseUnread(args, 2);" in action,
      "expected claimed reads and a release in the arity 2 action:\n$action",
    )
    val func: String = cs.substringAfter("class NugetManagedFunc<T1, T2, T3, TResult> ")
      .substringBefore("\n    }")
    assertTrue(
      "Claim<T3>(args, 2)" in func && "ReleaseUnread(args, 3);" in func,
      "expected claimed reads and a release in the arity 3 func:\n$func",
    )
    val single: String = cs.substringAfter("class NugetManagedAction<T1> ")
      .substringBefore("\n    }")
    assertTrue("Claim<" !in single, "expected the arity 1 action to keep its text:\n$single")
  }

  /**
   * #635 review 7: the obsolete warnings are off inside the `winrt` regions only. An ordinary
   * member later in the same file, over an obsolete managed type, still warns.
   */
  @Test
  fun `an ordinary member over an obsolete type still warns in the generated file`() {
    val interop: String = matrix.generatedFiles.keys.single { it.endsWith("Interop.cs") }
    val probe: String = """

      namespace Probe
      {
          [global::System.Obsolete("retired")] public class Retired { }
          public class Shelf { public Retired? Kept; }
      }
    """.trimIndent()
    val probed: Tier1Result = matrix.copy(
      generatedFiles = matrix.generatedFiles + (interop to matrix.generatedCSharp + "\n" + probe),
    )
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(probed, STUBS, defines)
      assertTrue(
        !build.succeeded && "CS0618" in build.log && "'Retired'" in build.log,
        "expected CS0618 on the ordinary member with `$defines`: ${build.log}",
      )
    }
    val cs: String = matrix.generatedCSharp
    val disables: Int = Regex("""#pragma warning disable CS0618, CS0612""").findAll(cs).count()
    val restores: Int = Regex("""#pragma warning restore CS0618, CS0612""").findAll(cs).count()
    assertTrue(disables > 0 && disables == restores, "expected $disables restores, was $restores")
  }

  /** #635 review 9: a delegate whose signature names itself, or one that names it back. */
  @Test
  fun `a self-referential delegate skips with WINRT_UNSUPPORTED_SHAPE naming it`() {
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "loop",
      "fun loop(handler: windows.pets.RecursiveHandler): Int = 0",
      naming = listOf("windows.pets.RecursiveHandler", "its own signature"),
    )
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "ping",
      "fun ping(handler: windows.pets.PingHandler): Int = 0",
      naming = listOf("windows.pets.PingHandler"),
    )
  }

  /**
   * #635 review 6, ADR-246 rule (a): the lambda machinery a delegate alone needs (`KotlinAction`,
   * `KotlinFunc`, the managed lambda adapters and their imports) is Windows-only, so the floor of
   * a module whose only lambda is a delegate is the floor of the same module without it. An
   * ordinary lambda member keeps the machinery on the floor.
   */
  @Test
  fun `the lambda machinery a delegate alone needs stays off the floor`() {
    fun floorOf(vararg members: String): String {
      val result: Tier1Result = Tier1Harness.run(
        sources = mapOf(
          "Fixture.kt" to """
            package tier1.winrtdelegatefloor

            import windows.pets.AskHandler
            import windows.pets.FedHandler

            class Desk {
              fun title(): String = "Mylo"
              ${members.joinToString("\n              ")}
            }
          """.trimIndent(),
        ),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(ROWS),
          "nuget.winrtSuperset" to "true",
        ),
        libraries = listOf(stubs),
      )
      assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
      gatedBranchBuilds(result, STUBS).forEach { (branch, build) ->
        assertTrue(build.succeeded, "expected the `$branch` branch to compile: ${build.log}")
      }
      return floorText(result.generatedCSharp)
    }
    val machinery: List<String> = listOf(
      "KotlinAction", "KotlinFunc", "NugetManagedLambda", "NugetManagedAction", "NugetManagedFunc",
      "NugetFuncNative",
    )
    val ring = "fun ring(handler: FedHandler) { handler() }"
    val asker = "fun asker(): AskHandler = AskHandler { true }"
    // Classified, then skipped for its other type: no bound member names the delegate.
    val unbound = "fun first(handler: FedHandler, state: windows.media.core.MediaSourceState) {}"
    val delegateOnly: String = floorOf(ring, asker)
    val skipped: String = floorOf(unbound)
    machinery.forEach { token ->
      assertTrue(token !in delegateOnly, "expected no `$token` on the floor:\n$delegateOnly")
      assertTrue(token !in skipped, "expected no `$token` on the unbound floor:\n$skipped")
    }
    // Blank lines aside: a gated member leaves the blank line that separated it.
    fun String.text(): String = lines().filter { line -> line.isNotBlank() }.joinToString("\n")
    assertTrue(
      floorOf().text() == delegateOnly.text(),
      "expected the floor of the module without the delegates:\n$delegateOnly",
    )
    val plain = "fun plain(): () -> Unit = { }"
    val ordinary: String = floorOf(ring, plain)
    assertTrue(
      "KotlinAction" in ordinary && "NugetFuncNative" in ordinary,
      "expected an ordinary lambda to keep the machinery on the floor:\n$ordinary",
    )
  }

  /**
   * #635 review 8: a position that refuses a delegate names the delegate and why, whatever shape
   * holds it: an extension property's receiver, a lambda property returning one, a `Result` of a
   * delegate with a refusal of its own, and a refused or generic delegate inside a lambda.
   */
  @Test
  fun `every refused shape names the delegate and its reason`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegatenamed

          import windows.pets.ChangedHandler
          import windows.pets.FedHandler
          import windows.pets.WideHandler

          class Bowl {
            fun title(): String = "Mylo"
            val maker: () -> FedHandler = { FedHandler { } }
            fun attempt(): Result<WideHandler> = error("none")
            fun through(pass: (WideHandler) -> Unit) {}
            fun changed(pass: (ChangedHandler<String>) -> Unit) {}
          }

          val FedHandler.label: Int get() = 0
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to nameTable(ROWS)),
      libraries = listOf(stubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    val crossesOnly = "crosses only as a parameter, a return or a property"
    mapOf(
      "label" to listOf("windows.pets.FedHandler", crossesOnly),
      "Bowl.maker" to listOf("windows.pets.FedHandler", crossesOnly),
      "Bowl.attempt" to listOf("windows.pets.WideHandler", "at most 3"),
      "Bowl.through" to listOf("windows.pets.WideHandler", "at most 3"),
      "Bowl.changed" to listOf("windows.pets.ChangedHandler", "non-generic"),
    ).forEach { (member, naming) ->
      val warning: String? = result.kspWarnings.firstOrNull { warning ->
        "[nuget:SKIPPED_WINRT_UNSUPPORTED_SHAPE]" in warning && member in warning
      }
      assertTrue(
        warning != null && naming.all { name -> name in warning },
        "expected $member skipped naming $naming; kspWarnings=${result.kspWarnings}",
      )
    }
    val cs: String = code(result.generatedCSharp)
    assertTrue("Windows.Pets" !in cs, "expected no member naming a delegate:\n$cs")
    assertTrue("public string Title()" in cs, "expected the rest of Bowl to bind:\n$cs")
  }

  /** `nuget_func_from_managed` carries arity 0 to 3: a fourth parameter skips, named. */
  @Test
  fun `a delegate of arity four skips with WINRT_UNSUPPORTED_SHAPE naming it`() {
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "wide",
      "fun wide(handler: windows.pets.WideHandler): Int = 0",
      naming = listOf("windows.pets.WideHandler", "3"),
    )
  }

  /** A parameter with no erased crossing (an array) skips, naming the delegate and parameter. */
  @Test
  fun `a delegate with an unbridgeable parameter skips naming the delegate and the parameter`() {
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "samples",
      "fun samples(handler: windows.pets.ArrayHandler): Int = 0",
      naming = listOf("windows.pets.ArrayHandler", "`values`"),
    )
  }

  /** A WinRT parameter that is itself refused (an enum the table does not list) refuses it too. */
  @Test
  fun `a delegate over an unnamed WinRT enum skips naming the delegate and the parameter`() {
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "states",
      "fun states(): windows.pets.StateHandler = error(\"none\")",
      naming = listOf("windows.pets.StateHandler", "`state`"),
    )
  }

  @Test
  fun `a delegate with an unbridgeable result skips naming the delegate`() {
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "lister",
      "fun lister(handler: windows.pets.ListHandler): Int = 0",
      naming = listOf("windows.pets.ListHandler", "result"),
    )
  }

  /** A type-parameterised delegate of the SDK projection carries a `pinterface` signature. */
  @Test
  fun `a generic delegate skips with WINRT_UNSUPPORTED_SHAPE`() {
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "changed",
      "fun changed(handler: windows.pets.ChangedHandler<String>): Int = 0",
    )
  }

  /**
   * `EventHandler<T>` and `TypedEventHandler<S, R>` live in the runtime jar with no
   * `@WindowsRuntimeType` and no table row, and only the `kotlin-winrt` compiler plugin can lower
   * a lambda into one: refused as a WinRT shape, never as an out-of-scope Kotlin interface.
   */
  @Test
  fun `a runtime generic delegate skips with WINRT_UNSUPPORTED_SHAPE`() {
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "typed",
      "fun typed(handler: windows.foundation.TypedEventHandler<Any?, Any?>): Int = 0",
    )
  }

  @Test
  fun `a delegate the name table does not list skips with WINRT_UNNAMED_TYPE`() {
    assertSkipped(
      "SKIPPED_WINRT_UNNAMED_TYPE",
      "unlisted",
      "fun unlisted(handler: windows.pets.UnlistedHandler): Int = 0",
    )
  }

  @Test
  fun `a delegate outside the Windows SDK skips with WINRT_UNDECLARED_PROJECTION`() {
    assertSkipped(
      "SKIPPED_WINRT_UNDECLARED_PROJECTION",
      "routed",
      "fun routed(handler: microsoft.ui.xaml.RoutedHandler): Int = 0",
    )
  }

  /** ADR-246 decision 6: declared, the same delegate crosses as the projection's C# delegate. */
  @Test
  fun `a delegate from a declared projection crosses as its C# delegate`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegatedeclared

          class Booth {
            fun routed(handler: microsoft.ui.xaml.RoutedHandler): Int = 0
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(ROWS),
        "nuget.winrtProjections" to "Microsoft.UI",
      ),
      libraries = listOf(stubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    val cs: String = code(result.generatedCSharp)
    val routed = "public int Routed(global::Microsoft.UI.Xaml.RoutedHandler handler)"
    assertTrue(routed in cs, "expected `$routed` in the C#:\n$cs")
    val delegates: String = STUBS + "\n" +
      "namespace Microsoft.UI.Xaml { public delegate void RoutedHandler(object? sender); }"
    listOf("", "CSWINRT3_0").forEach { defines ->
      val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, delegates, defines)
      assertTrue(build.succeeded, "expected the C# to compile with `$defines`: ${build.log}")
    }
  }

  /**
   * Review of #632: the one hidden-from-C# gate refuses a delegate row like any other kind.
   * `ACTIVATION` refuses where it always did, ahead of the delegate's own refusals (arity four).
   */
  @Test
  fun `a delegate the name table marks hidden skips with WINRT_HIDDEN_FROM_CSHARP`() {
    assertSkipped(
      "SKIPPED_WINRT_HIDDEN_FROM_CSHARP",
      "bowl",
      "fun bowl(): windows.pets.FedHandler = windows.pets.FedHandler { }",
      table = nameTable(ROWS, hidden = mapOf("windows.pets.FedHandler" to "ACTIVATION")),
    )
    assertSkipped(
      "SKIPPED_WINRT_HIDDEN_FROM_CSHARP",
      "wide",
      "fun wide(handler: windows.pets.WideHandler): Int = 0",
      table = nameTable(ROWS, hidden = mapOf("windows.pets.WideHandler" to "ACTIVATION")),
    )
  }

  /**
   * Review of #632: a delegate absent from the pinned C# references is hidden too, and `ABSENT`
   * comes last, so a delegate with a refusal of its own (arity four) keeps that code.
   */
  @Test
  fun `a delegate absent from the C# references skips as hidden, after its own refusals`() {
    assertSkipped(
      "SKIPPED_WINRT_HIDDEN_FROM_CSHARP",
      "bowl",
      "fun bowl(): windows.pets.FedHandler = windows.pets.FedHandler { }",
      table = nameTable(ROWS, hidden = mapOf("windows.pets.FedHandler" to "ABSENT")),
      naming = listOf("Windows.Pets.FedHandler"),
    )
    assertSkipped(
      "SKIPPED_WINRT_UNSUPPORTED_SHAPE",
      "wide",
      "fun wide(handler: windows.pets.WideHandler): Int = 0",
      table = nameTable(ROWS, hidden = mapOf("windows.pets.WideHandler" to "ABSENT")),
      naming = listOf("windows.pets.WideHandler", "3"),
    )
  }

  /**
   * ADR-245 decision 1: `include(...)` and `admit(...)` never wrap a `kotlin-winrt` delegate, the
   * runtime jar's generic ones included, which carry no `@WindowsRuntimeType`.
   */
  @Test
  fun `include and admit decline a runtime generic delegate by name`() {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegateadmit

          import windows.foundation.TypedEventHandler

          class Clipper {
            fun title(): String = "Mylo"
            fun typed(handler: TypedEventHandler<Any?, Any?>): Int = 0
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf(
        "nuget.winrtNames" to nameTable(ROWS),
        "nuget.includePackages" to "tier1.winrtdelegateadmit,windows",
        "nuget.admit" to "windows.foundation.TypedEventHandler",
      ),
      libraries = listOf(stubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val cs: String = code(result.generatedCSharp)
    assertTrue("TypedEventHandler" !in cs, "expected no wrapper for the delegate:\n$cs")
    assertTrue("public string Title()" in cs, "expected the rest of Clipper to bind:\n$cs")
  }

  private fun assertSkipped(
    code: String,
    member: String,
    declaration: String,
    table: String = nameTable(ROWS),
    naming: List<String> = emptyList(),
  ) {
    val result: Tier1Result = Tier1Harness.run(
      sources = mapOf(
        "Fixture.kt" to """
          package tier1.winrtdelegateskip

          class Booth {
            fun title(): String = "Mylo"
            $declaration
          }
        """.trimIndent(),
      ),
      processorOptions = mapOf("nuget.winrtNames" to table),
      libraries = listOf(stubs),
    )
    assertTrue(result.kspErrors.isEmpty(), "expected no error; kspErrors=${result.kspErrors}")
    assertTrue(result.compiledClean, "expected the module to compile: ${result.compileErrors}")
    val warning: String? = result.kspWarnings
      .firstOrNull { warning -> "[nuget:$code]" in warning && "Booth.$member" in warning }
    assertTrue(
      warning != null,
      "expected $code naming Booth.$member; kspWarnings=${result.kspWarnings}",
    )
    naming.forEach { name ->
      assertTrue(name in requireNotNull(warning), "expected `$name` in the skip: $warning")
    }
    val cs: String = code(result.generatedCSharp)
    val pascal: String = member.replaceFirstChar { it.uppercase() }
    assertTrue(" $pascal(" !in cs, "expected `$pascal` absent:\n$cs")
    assertTrue("public string Title()" in cs, "expected the rest of Booth to bind:\n$cs")
  }

  /** The C# with every `///` line dropped: generated doc remarks name skipped types. */
  private fun code(cs: String): String =
    cs.lineSequence().filterNot { it.trimStart().startsWith("///") }.joinToString("\n")

  /** The text of the C# member that starts at [head], up to its closing brace at member depth. */
  private fun member(cs: String, head: String): String {
    val start: Int = Regex("""public [^\n(]*\b${Regex.escape(head)}""").find(cs)?.range?.first
      ?: -1
    assertTrue(start >= 0, "expected a public member `$head` in the C#:\n$cs")
    val end: Int = cs.indexOf("\n        }\n", start)
    return cs.substring(start, if (end > 0) end else cs.length)
  }

  /** The generated Kotlin export whose `@CName` ends in [suffix], up to the next export. */
  private fun export(kotlin: String, suffix: String): String {
    val start: Int = kotlin.indexOf("$suffix\"")
    assertTrue(start >= 0, "expected an export ending in `$suffix`:\n$kotlin")
    val end: Int = kotlin.indexOf("@CName(", start + 1)
    return kotlin.substring(start, if (end > 0) end else kotlin.length)
  }

  /** Whether the attribute block directly above the member at [head] marks it experimental. */
  private fun experimental(cs: String, head: String): Boolean {
    val start: Int = cs.indexOf(head)
    assertTrue(start >= 0, "expected `$head` in the C#:\n$cs")
    val above: List<String> = cs.substring(0, start).lines().dropLast(1).reversed()
      .takeWhile { line -> line.trimStart().startsWith("[") }
    return above.any { line ->
      "[global::System.Diagnostics.CodeAnalysis.Experimental(\"KNNUGETWINRT001\"" in line
    }
  }

  internal companion object {
    const val MEDIA = "global::Windows.Media.Core.MediaSource"
    const val RESULT = "global::Windows.Security.Cryptography.Certificates.ChainValidationResult"
    const val FED = "global::Windows.Pets.FedHandler"
    const val SOURCE = "global::Windows.Pets.SourceHandler"
    const val BUFFER = "global::Windows.Pets.BufferHandler"
    const val VERDICT = "global::Windows.Pets.VerdictHandler"
    const val ASK = "global::Windows.Pets.AskHandler"
    const val NAME = "global::Windows.Pets.NameHandler"
    const val PICK = "global::Windows.Pets.PickHandler"
    const val FLAGS = "global::Windows.Pets.FlagsHandler"
    const val MAYBE = "global::Windows.Pets.MaybeHandler"

    /** The `kotlin-winrt` runtime's delegate half, beside the shared stubs' `Runtime.kt`. */
    const val DELEGATE_RUNTIME: String =
      """
      package io.github.composefluent.winrt.runtime

      class WinRTDelegateHandle

      interface WinRTProjectedDelegate {
        fun createWinRTDelegateHandle(): WinRTDelegateHandle
      }
      """

    /**
     * A delegate as `kotlin-winrt` 0.1.0 projects `TimerElapsedHandler`: a `fun interface` over
     * `WinRTProjectedDelegate` whose signature is its IID alone, with a `TYPE_NAME`.
     */
    fun delegate(
      name: String,
      invoke: String,
      pkg: String = "windows.pets",
      winrt: String = "Windows.Pets.$name",
      typeParameters: String = "",
      signature: String = "delegate({2a1e8c3b-5d47-4f60-9b1e-7c3a0d9e6f21})",
    ): Pair<String, String> = "$name.kt" to """
      package $pkg

      import io.github.composefluent.winrt.runtime.WinRTDelegateHandle
      import io.github.composefluent.winrt.runtime.WinRTProjectedDelegate
      import io.github.composefluent.winrt.runtime.WindowsRuntimeType

      @WindowsRuntimeType(guidSignature = "$signature")
      fun interface $name$typeParameters : WinRTProjectedDelegate {
        override fun createWinRTDelegateHandle(): WinRTDelegateHandle = WinRTDelegateHandle()

        operator fun invoke$invoke

        companion object Metadata {
          const val TYPE_NAME: String = "$winrt"
        }
      }
    """.trimIndent()

    private const val CHAIN = "windows.security.cryptography.certificates.ChainValidationResult"

    val delegates: Map<String, String> = mapOf(
      delegate("FedHandler", "()"),
      delegate("SourceHandler", "(source: windows.media.core.MediaSource)"),
      // Arity 2: an interface and a primitive, as `SignalHandler(SignalNotifier, Boolean)`.
      delegate("BufferHandler", "(sender: windows.storage.streams.IBuffer, timedOut: Boolean)"),
      // Arity 3: an enum, a struct and a string.
      delegate(
        "VerdictHandler",
        "(verdict: $CHAIN, size: windows.graphics.SizeInt32, name: String)",
      ),
      // A result, as `PerceptionStartFaceAuthenticationHandler(...): Boolean`.
      delegate("AskHandler", "(source: windows.media.core.MediaSource): Boolean"),
      delegate("NameHandler", "(): String"),
      delegate("PickHandler", "(raw: Int): $CHAIN"),
      // The only member naming `FileAttributes`.
      delegate("FlagsHandler", "(mask: windows.storage.FileAttributes)"),
      delegate("MaybeHandler", "(source: windows.media.core.MediaSource?)"),
      // Refused shapes.
      delegate("WideHandler", "(a: Int, b: Int, c: Int, d: Int)"),
      delegate("ArrayHandler", "(values: IntArray)"),
      delegate("StateHandler", "(state: windows.media.core.MediaSourceState)"),
      delegate("ListHandler", "(): IntArray"),
      delegate(
        "ChangedHandler", "(sender: T0)", typeParameters = "<T0>",
        signature = "pinterface({0c051752-9fbf-4c70-aa0c-0e4c82d9a761};T0)",
      ),
      // Self-referential, and a pair that name each other.
      delegate("RecursiveHandler", "(other: RecursiveHandler)"),
      delegate("PingHandler", "(other: PongHandler)"),
      delegate("PongHandler", "(other: PingHandler)"),
      // Annotated and missing from [ROWS] on purpose.
      delegate("UnlistedHandler", "()"),
      // Outside the Windows SDK projection, as `Button` is.
      delegate(
        "RoutedHandler", "(sender: Any?)", pkg = "microsoft.ui.xaml",
        winrt = "Microsoft.UI.Xaml.RoutedHandler",
      ),
      // As the runtime jar declares it: no `@WindowsRuntimeType`, no `TYPE_NAME`, and a
      // `createWinRTDelegateHandle` only the kotlin-winrt compiler plugin replaces.
      "TypedEventHandler.kt" to """
        package windows.foundation

        import io.github.composefluent.winrt.runtime.WinRTDelegateHandle
        import io.github.composefluent.winrt.runtime.WinRTProjectedDelegate

        fun interface TypedEventHandler<TSender, TResult> : WinRTProjectedDelegate {
          override fun createWinRTDelegateHandle(): WinRTDelegateHandle =
            error("TypedEventHandler lambda must be lowered by the WinRT compiler plugin.")

          operator fun invoke(sender: TSender, args: TResult)
        }
      """.trimIndent(),
    )

    /** The shared table plus a `DELEGATE` row per listed delegate, as the plugin writes them. */
    val ROWS: List<Triple<String, String, String>> = TABLE + listOf(
      "FedHandler", "SourceHandler", "BufferHandler", "VerdictHandler", "AskHandler",
      "NameHandler", "PickHandler", "FlagsHandler", "MaybeHandler", "WideHandler", "ArrayHandler",
      "StateHandler", "ListHandler", "ChangedHandler", "RecursiveHandler", "PingHandler",
      "PongHandler",
    ).map { name -> Triple("windows.pets.$name", "DELEGATE", "Windows.Pets.$name") } + Triple(
      "microsoft.ui.xaml.RoutedHandler", "DELEGATE", "Microsoft.UI.Xaml.RoutedHandler",
    )

    /** The shared C# stubs plus the CsWinRT delegates, each a .NET delegate of the same shape. */
    val STUBS: String = CSWINRT_STUBS + "\n" +
      """
      namespace Windows.Pets
      {
          public delegate void FedHandler();
          public delegate void SourceHandler(global::Windows.Media.Core.MediaSource source);
          public delegate void BufferHandler(
              global::Windows.Storage.Streams.IBuffer sender, bool timedOut);
          public delegate void VerdictHandler(
              global::Windows.Security.Cryptography.Certificates.ChainValidationResult verdict,
              global::Windows.Graphics.SizeInt32 size, string name);
          public delegate bool AskHandler(global::Windows.Media.Core.MediaSource source);
          public delegate string NameHandler();
          public delegate global::Windows.Security.Cryptography.Certificates.ChainValidationResult
              PickHandler(int raw);
          public delegate void FlagsHandler(global::Windows.Storage.FileAttributes mask);
          public delegate void MaybeHandler(global::Windows.Media.Core.MediaSource source);
      }
      """.trimIndent()

    val stubs: File by lazy {
      Tier1DependencyLibrary.compile(
        mapOf("Runtime.kt" to RUNTIME, "DelegateRuntime.kt" to DELEGATE_RUNTIME) +
          projections(annotated = true) + delegates,
      )
    }

    /** Every position a delegate reaches, over each payload and result kind. */
    val source: String =
      """
      package tier1.winrtdelegate

      import windows.pets.AskHandler
      import windows.pets.BufferHandler
      import windows.pets.FedHandler
      import windows.pets.FlagsHandler
      import windows.pets.MaybeHandler
      import windows.pets.NameHandler
      import windows.pets.PickHandler
      import windows.pets.SourceHandler
      import windows.pets.VerdictHandler

      class Feeder(private val onServed: FedHandler?) {
        var onElapsed: SourceHandler? = null
        var onRefill: FedHandler = FedHandler { }
        val asker: AskHandler = AskHandler { true }
        fun title(): String = "Oreo"
        fun schedule(handler: SourceHandler, delayMillis: Int) {}
        fun isPresent(handler: FedHandler?): Boolean = handler != null
        fun counter(): SourceHandler = SourceHandler { }
        fun maybeBowl(present: Boolean): FedHandler? = null
        fun signal(handler: BufferHandler) {}
        fun judge(handler: VerdictHandler) {}
        fun judging(): VerdictHandler = VerdictHandler { _, _, _ -> }
        fun ask(handler: AskHandler): Boolean = true
        fun namer(): NameHandler = NameHandler { "Oreo" }
        fun picker(): PickHandler = error("none")
        fun flag(handler: FlagsHandler) {}
        fun offer(handler: MaybeHandler) {}
        fun refill(handler: FedHandler? = null) {}
        fun attempt(): Result<FedHandler> = Result.success(FedHandler { })

        companion object {
          fun adopt(handler: SourceHandler) {}
        }
      }

      object Kitchen {
        var onDinner: FedHandler? = null
        fun bell(): FedHandler = FedHandler { }
      }

      fun dinnerBell(handler: FedHandler, times: Int) {}

      fun topBowl(): FedHandler = FedHandler { }

      fun Feeder.serveWith(handler: FedHandler) {}
      """.trimIndent()

    val matrix: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Fixture.kt" to source),
        processorOptions = mapOf("nuget.winrtNames" to nameTable(ROWS)),
        libraries = listOf(stubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }

    /** The same matrix as the Windows producer of a superset module renders it, markers kept. */
    val marked: Tier1Result by lazy {
      Tier1Harness.run(
        sources = mapOf("Fixture.kt" to source),
        processorOptions = mapOf(
          "nuget.winrtNames" to nameTable(ROWS),
          "nuget.winrtSuperset" to "true",
        ),
        libraries = listOf(stubs, Tier1Classpath.kotlinxCoroutinesCore),
      )
    }
  }
}
