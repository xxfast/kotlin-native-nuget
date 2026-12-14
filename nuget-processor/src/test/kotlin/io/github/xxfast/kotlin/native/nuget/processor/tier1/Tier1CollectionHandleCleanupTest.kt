package io.github.xxfast.kotlin.native.nuget.processor.tier1

import io.github.xxfast.kotlin.native.nuget.processor.nonNullStringOrThrow
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A `List` or `Set` of non-null strings as the generated C# hands it to its factory: each element
 * read through the null guard (`nonNullStringOrThrow`), reported against the collection [name].
 */
private fun guardedStrings(name: String): String =
  "global::System.Linq.Enumerable.Select($name, x => ${nonNullStringOrThrow("x", name)})"

/**
 * ROADMAP:130 / ROADMAP:340 — a temporary native collection handle is disposed on **every** exit
 * path, not just the one where the Kotlin side returned normally. The shipped shape built the
 * handle, called native, threw on the error slot, and only then disposed: a Kotlin throw leaked the
 * handle (a rooted `StableRef`) permanently. These cells pin the structure that fixes it: handles
 * pre-declared to `IntPtr.Zero`, creation and the call inside a `try`, one `finally` disposing each
 * handle behind a zero-guard, and the marshal helpers themselves catching a mid-enumeration throw
 * so a partially built collection is not stranded either.
 */
class Tier1CollectionHandleCleanupTest {

  @Test
  fun `two collection parameters dispose in a single finally`() {
    val result = Tier1Harness.run(
      """
      package tier1.collectioncleanupmethod

      class Auditor {
        fun crossCheck(entries: List<String>, labels: Set<String>): Int = entries.size + labels.size
      }
      """.trimIndent(),
    )

    assertTrue(
      result.compiledClean,
      "expected collection parameters to compile; got: ${result.compileErrors}",
    )

    val cs: String = result.generatedCSharp
    assertContains(
      cs,
      """
      |            IntPtr entriesHandle = IntPtr.Zero;
      |            IntPtr labelsHandle = IntPtr.Zero;
      |            try
      |            {
      |                entriesHandle = NugetMarshal.CreateList(${guardedStrings("entries")});
      |                labelsHandle = NugetMarshal.CreateSet(${guardedStrings("labels")});
      |                int nativeResult = Native_CrossCheck(_handle, entriesHandle, labelsHandle, out IntPtr error);
      |                if (error != IntPtr.Zero)
      |                {
      |                    throw NugetErrorNative.BuildException(error);
      |                }
      |                NugetErrorNative.ClearManagedFault();
      |                return nativeResult;
      |            }
      |            finally
      |            {
      |                if (entriesHandle != IntPtr.Zero) { NugetListNative.Dispose(entriesHandle); }
      |                if (labelsHandle != IntPtr.Zero) { NugetSetNative.Dispose(labelsHandle); }
      |            }
      """.trimMargin(),
    )
  }

  /** ADR-075 shape: the nullable source never builds a handle, so the guard in the `finally` is
   *  the same guard the nullable case already needed. */
  @Test
  fun `constructor with a nullable collection parameter disposes in a finally`() {
    val result = Tier1Harness.run(
      """
      package tier1.collectioncleanupctor

      class Ledger(val notes: List<String>?) {
        fun size(): Int = notes?.size ?: 0
      }
      """.trimIndent(),
    )

    assertTrue(
      result.compiledClean,
      "expected a nullable collection constructor parameter to compile; got: ${result.compileErrors}",
    )

    val cs: String = result.generatedCSharp
    val notes: String = guardedStrings("notes")
    assertContains(
      cs,
      """
      |            IntPtr notesHandle = IntPtr.Zero;
      |            try
      |            {
      |                notesHandle = notes != null ? NugetMarshal.CreateList($notes) : IntPtr.Zero;
      |                IntPtr handle = Native_Create(notesHandle, out IntPtr error);
      |                if (error != IntPtr.Zero)
      |                {
      |                    throw NugetErrorNative.BuildException(error);
      |                }
      |                NugetErrorNative.ClearManagedFault();
      |                _handle = new NugetKotlinHandle(handle);
      |            }
      |            finally
      |            {
      |                if (notesHandle != IntPtr.Zero) { NugetListNative.Dispose(notesHandle); }
      |            }
      """.trimMargin(),
    )
  }

  @Test
  fun `collection property setter disposes in a finally`() {
    val result = Tier1Harness.run(
      """
      package tier1.collectioncleanupsetter

      class Chart {
        var tags: List<String> = emptyList()
      }
      """.trimIndent(),
    )

    assertTrue(
      result.compiledClean,
      "expected a collection property to compile; got: ${result.compileErrors}",
    )

    val cs: String = result.generatedCSharp
    assertContains(
      cs,
      """
      |            set
      |            {
      |                if (_handle.IsInvalid) throw new ObjectDisposedException(nameof(Chart));
      |                IntPtr valueHandle = IntPtr.Zero;
      |                try
      |                {
      |                    valueHandle = NugetMarshal.CreateList(${guardedStrings("value")});
      |                    Native_Set_tags(_handle, valueHandle, out IntPtr error);
      |                    if (error != IntPtr.Zero)
      |                    {
      |                        throw NugetErrorNative.BuildException(error);
      |                    }
      |                    NugetErrorNative.ClearManagedFault();
      |                }
      |                finally
      |                {
      |                    if (valueHandle != IntPtr.Zero) { NugetListNative.Dispose(valueHandle); }
      |                }
      """.trimMargin(),
    )
  }

  /**
   * The helper owns the handle between `Create()` and the caller taking it, so its own guard is a
   * `catch` + rethrow rather than a `finally`: the happy path hands the handle out alive.
   */
  @Test
  fun `marshal collection factories dispose a partially built handle on throw`() {
    val result = Tier1Harness.run(
      """
      package tier1.collectioncleanuphelpers

      class Auditor {
        fun crossCheck(entries: List<String>, labels: Set<String>): Int = entries.size + labels.size

        fun ward(rooms: Map<String, String>): Int = rooms.size
      }
      """.trimIndent(),
    )

    val cs: String = result.generatedCSharp
    assertContains(
      cs,
      """
      |        public static IntPtr CreateList<T>(IEnumerable<T> values)
      |        {
      |            IntPtr listHandle = NugetListNative.Create();
      |            try
      |            {
      |                foreach (T value in values)
      |                {
      |                    IntPtr element = IntPtr.Zero;
      |                    bool owned = false;
      |                    try
      |                    {
      |                        element = Wrap(value, out owned);
      |                        NugetListNative.Add(listHandle, element);
      |                    }
      |                    finally { if (owned) NugetListNative.Dispose(element); else GC.KeepAlive(value); }
      |                }
      |            }
      |            catch
      |            {
      |                NugetListNative.Dispose(listHandle);
      |                throw;
      |            }
      |            return listHandle;
      |        }
      """.trimMargin(),
    )
    assertContains(
      cs,
      """
      |        public static IntPtr CreateMap<TKey, TValue>(IEnumerable<KeyValuePair<TKey, TValue>> values)
      |        {
      |            IntPtr mapHandle = NugetMapNative.Create();
      |            try
      |            {
      |                foreach (var pair in values)
      |                {
      |                    IntPtr key = IntPtr.Zero;
      |                    bool keyOwned = false;
      |                    IntPtr value = IntPtr.Zero;
      |                    bool valueOwned = false;
      |                    try
      |                    {
      |                        key = Wrap(pair.Key, out keyOwned);
      |                        value = Wrap(pair.Value, out valueOwned);
      |                        NugetMapNative.Put(mapHandle, key, value);
      |                    }
      |                    finally
      |                    {
      |                        if (keyOwned) NugetMapNative.Dispose(key);
      |                        else GC.KeepAlive(pair.Key);
      |                        if (valueOwned) NugetMapNative.Dispose(value);
      |                        else GC.KeepAlive(pair.Value);
      |                    }
      |                }
      |            }
      |            catch
      |            {
      |                NugetMapNative.Dispose(mapHandle);
      |                throw;
      |            }
      |            return mapHandle;
      |        }
      """.trimMargin(),
    )
  }

  /** Regression: nothing to dispose means nothing to scope. A body with no collection or
   *  interface handle keeps the flat shape it shipped with. */
  @Test
  fun `a body with no temporary handles keeps its flat shape`() {
    val result = Tier1Harness.run(
      """
      package tier1.collectioncleanupflat

      class Pet(val name: String)

      class Owner {
        fun adopt(pet: Pet): Int = pet.name.length
      }
      """.trimIndent(),
    )

    assertTrue(result.compiledClean, "expected the flat cell to compile; got: ${result.compileErrors}")

    val cs: String = result.generatedCSharp
    assertContains(
      cs,
      """
      |            int nativeResult = Native_Adopt(_handle, pet._handle, out IntPtr error);
      |            if (error != IntPtr.Zero)
      |            {
      |                throw NugetErrorNative.BuildException(error);
      |            }
      |            NugetErrorNative.ClearManagedFault();
      |            return nativeResult;
      """.trimMargin(),
    )
    // ADR-099: scoped to the wrapper method. `NugetMarshal`'s own factories now carry a per-element
    // `finally` (they dispose the box they minted), so a whole-file search no longer isolates the
    // call-site shape this cell is about.
    val adopt: String = cs.substringAfter("public int Adopt(").substringBefore("\n        }")
    assertFalse("finally" in adopt, "expected no try/finally scope without a temporary handle")
  }

  /**
   * ADR-245 slice 5: a library collection whose own `get`, `size` or iterator throws reaches C#
   * as an exception. Every runtime read and count takes the trailing error slot and throws the
   * built exception, so the marshal helpers' catch releases what was already read.
   */
  @Test
  fun `every collection read and count throws the Kotlin error`() {
    val result: Tier1Result = Tier1Harness.run(
      """
      package tier1.collectionreaderror

      class Pantry {
        fun bowls(): List<String> = emptyList()
        fun tags(): Set<String> = emptySet()
        fun labels(): Map<String, String> = emptyMap()
      }
      """.trimIndent(),
    )
    assertTrue(result.compiledClean, "expected the Kotlin to compile: ${result.compileErrors}")
    val cs: String = result.generatedCSharp
    mapOf(
      "nuget_list_count" to "int CountOrFail(IntPtr handle, out IntPtr error);",
      "nuget_list_get" to "IntPtr GetOrFail(IntPtr handle, int index, out IntPtr error);",
      "nuget_set_count" to "int CountOrFail(IntPtr handle, out IntPtr error);",
      "nuget_set_element_at" to
        "IntPtr ElementAtOrFail(IntPtr handle, int index, out IntPtr error);",
      "nuget_map_count" to "int CountOrFail(IntPtr handle, out IntPtr error);",
      "nuget_map_key_at" to "IntPtr KeyAtOrFail(IntPtr handle, int index, out IntPtr error);",
      "nuget_map_value_at" to "IntPtr ValueAtOrFail(IntPtr handle, int index, out IntPtr error);",
    ).forEach { (entry, extern) ->
      assertContains(cs, "EntryPoint = \"$entry\")]\n        private static extern $extern")
    }
    listOf("NugetListNative", "NugetSetNative", "NugetMapNative").forEach { native ->
      val helper: String = cs.substringAfter("internal static class $native")
        .substringBefore("\n    }\n")
      assertContains(
        helper,
        "if (error != IntPtr.Zero) throw NugetErrorNative.BuildException(error);",
      )
      // PR #631 review 8: the slot starts zeroed, so `[module: SkipLocalsInit]` cannot make a
      // good read look failed.
      val calls: Int = helper.split("OrFail(handle").size - 1
      val zeroed: Int = helper.split("IntPtr error = IntPtr.Zero;").size - 1
      assertTrue(
        calls > 0 && zeroed == calls,
        "expected every read to start its error slot zeroed:\n$helper",
      )
    }
    val build: Tier1CSharpBuild = Tier1CSharpCompile.compile(result, "")
    assertTrue(build.succeeded, "expected the C# to compile: ${build.log}")
  }
}
