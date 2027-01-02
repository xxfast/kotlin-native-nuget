package io.github.xxfast.kotlin.native.nuget.processor.cir

/** ADR-187: the C# type of a wrapper's owned handle, and of every DllImport slot that takes it. */
internal const val KOTLIN_HANDLE: String = "NugetKotlinHandle"

internal class CirRenderer {
  fun render(file: CirFile): String = renderMarked(file).withoutRegionMarkers()

  /** ADR-246: [render] with the `#region knnuget` markers a `kotlin-winrt` module ships. */
  fun renderMarked(file: CirFile): String =
    renderFile(file).withUtf8StringParameters().checkSpellableInCSharp()

  private fun renderFile(file: CirFile): String = buildString {
    appendLine("#nullable enable")
    appendLine()

    // ADR-246: every marked file carries at least this region, so a producer without markers is
    // told apart from one that marked nothing.
    region("", "helper:usings") {
      (file.usings + "Kotlin.Native.Interop")
        .distinct()
        .forEach { using -> region("", "helper:using.$using") { appendLine("using $using;") } }
    }

    appendLine()

    // CirTranslator may reuse a root namespace after another package's namespace.
    val root: Int = file.namespaces.indexOfFirst { it.name == file.rootNamespace }
    check(root >= 0 || file.namespaces.isEmpty()) {
      "CIR file has no publisher root namespace '${file.rootNamespace}'."
    }
    file.namespaces.forEachIndexed { index, namespace ->
      renderNamespace(namespace, index == root)
    }
  }

  private fun StringBuilder.renderHandleHelpers() {
    // ADR-178: one internal interface per publisher root, so only its own wrappers satisfy it.
    // Every class that declares `internal NugetKotlinHandle _handle` implements it explicitly,
    // which is how erased-generic code extracts a handle without `GetField("_handle")`.
    // ADR-187: the pointer stays `IntPtr`; whoever consumes it keeps the wrapper alive past the
    // native call (`GC.KeepAlive`), because a raw pointer read does not.
    appendLine("internal interface INugetHandle")
    appendLine("{")
    appendLine("    IntPtr Handle { get; }")
    appendLine("}")
    appendLine()
    // ADR-228: a generic value class struct mints its own Kotlin box through this, so
    // `NugetMarshal.Wrap<T>` needs no per-instantiation key.
    appendLine("internal interface INugetGenericValue")
    appendLine("{")
    appendLine("    IntPtr NugetBox();")
    appendLine("}")
    appendLine()
    renderKotlinHandle()
    // ROADMAP line 26: `Interop.cs` compiles into the consumer, so `internal` does not hide the
    // handle constructor from overload resolution. A trailing `out` parameter of this type is one
    // no ordinary call binds, so `new Tag('O')` and `new Circle(5)` always reach the public one.
    appendLine("/// <summary>")
    appendLine("/// Marks internal constructors that adopt an existing Kotlin handle, so no")
    appendLine("/// ordinary call binds one accidentally.")
    appendLine("/// </summary>")
    appendLine("internal readonly struct NugetHandleTag")
    appendLine("{")
    appendLine("}")
    appendLine()
  }

  /**
   * ADR-187: the one owned-handle type per publisher root. Every wrapper holds its Kotlin
   * `StableRef` in one of these, so a wrapper dropped without `Dispose()` is released when the GC
   * finalizes the handle, and every DllImport slot that takes a wrapper's handle is typed as it, so
   * the marshaller keeps it alive for the call. The release is `nuget_dispose` (every per-type
   * `_dispose` export is the same `NugetHandles.release`).
   *
   * [Null] is the zero handle: the argument for a null wrapper (a null `SafeHandle` argument is an
   * `ArgumentNullException` in the marshaller) and the value a disposed wrapper's field is swapped
   * to, so a disposed wrapper still reads as zero exactly as the raw field did. It is never closed,
   * because every release path swaps it in and returns early on an invalid handle.
   */
  private fun StringBuilder.renderKotlinHandle() {
    appendLine("/// <summary>")
    appendLine("/// The Kotlin handle a generated wrapper owns. Disposing the wrapper releases it promptly; a")
    appendLine("/// wrapper dropped without disposing is released when the GC finalizes this handle.")
    appendLine("/// </summary>")
    appendLine("internal class NugetKotlinHandle : SafeHandle")
    appendLine("{")
    appendLine("    /// <summary>The zero handle: a null argument, and a disposed wrapper's field. Never released.</summary>")
    appendLine("    internal static readonly NugetKotlinHandle Null = new NugetKotlinHandle(IntPtr.Zero);")
    appendLine()
    appendLine("    internal NugetKotlinHandle(IntPtr handle) : base(IntPtr.Zero, ownsHandle: true) => SetHandle(handle);")
    appendLine()
    // The `AddXxx` subscriptions still attached to this owner. A discarded subscription keeps
    // delivering while its owner lives (ADR-187 gate, 2026-10-02), so nothing frees its Kotlin
    // token earlier; but the token's unregister closure captures the Kotlin owner, so once the
    // owner goes, every subscription it still holds is unregistered through the same remove export
    // an explicit `Dispose()` calls. Typed `IDisposable` so this class, rendered for every package,
    // does not depend on `NugetSubscription`, which only a package with subscriptions renders. One
    // lock for the whole package: subscribe and unsubscribe are rare, and the set is touched from
    // the consumer's threads and the finalizer thread.
    appendLine("    private static readonly object AttachedLock = new object();")
    appendLine("    private System.Collections.Generic.HashSet<IDisposable>? _attached;")
    appendLine("    private bool _released;")
    appendLine()
    appendLine("    public override bool IsInvalid => handle == IntPtr.Zero;")
    appendLine()
    // A subscription that arrives after the release (a concurrent `Dispose()` of the owner won the
    // race with the subscribe call), or on the never-released `Null` handle, is unregistered on the
    // spot rather than kept by an owner that will never drain it.
    appendLine("    internal void Attach(IDisposable subscription)")
    appendLine("    {")
    appendLine("        if (!IsInvalid)")
    appendLine("        {")
    appendLine("            lock (AttachedLock)")
    appendLine("            {")
    appendLine("                if (!_released)")
    appendLine("                {")
    appendLine("                    (_attached ??= new System.Collections.Generic.HashSet<IDisposable>()).Add(subscription);")
    appendLine("                    return;")
    appendLine("                }")
    appendLine("            }")
    appendLine("        }")
    appendLine("        subscription.Dispose();")
    appendLine("    }")
    appendLine()
    appendLine("    internal void Detach(IDisposable subscription)")
    appendLine("    {")
    appendLine("        lock (AttachedLock) _attached?.Remove(subscription);")
    appendLine("    }")
    appendLine()
    // The snapshot is taken under the lock and disposed outside it, because each unregister calls
    // into Kotlin. A subscription its consumer disposes concurrently is safe either way: its own
    // `Interlocked.Exchange` lets exactly one of the two disposals run the unregister. The owner
    // is freed last, whatever an unregister does, so the remove calls run against a live owner.
    appendLine("    protected override bool ReleaseHandle()")
    appendLine("    {")
    appendLine("        IDisposable[]? attached = null;")
    appendLine("        lock (AttachedLock)")
    appendLine("        {")
    appendLine("            _released = true;")
    appendLine("            if (_attached != null)")
    appendLine("            {")
    appendLine("                attached = new IDisposable[_attached.Count];")
    appendLine("                _attached.CopyTo(attached);")
    appendLine("                _attached = null;")
    appendLine("            }")
    appendLine("        }")
    appendLine("        try")
    appendLine("        {")
    appendLine("            if (attached != null) foreach (IDisposable subscription in attached) subscription.Dispose();")
    appendLine("        }")
    appendLine("        finally")
    appendLine("        {")
    appendLine("            NugetMarshal.Dispose(handle);")
    appendLine("        }")
    appendLine("        return true;")
    appendLine("    }")
    appendLine("}")
    appendLine()
  }

  private fun StringBuilder.renderNamespace(namespace: CirNamespace, root: Boolean) {
    region("", "namespace:${namespace.name}") { renderNamespaceBlock(namespace, root) }
    appendLine()
  }

  private fun StringBuilder.renderNamespaceBlock(namespace: CirNamespace, root: Boolean) {
    appendLine("namespace ${namespace.name}")
    appendLine("{")

    if (root) renderHandleHelpers()

    // ADR-246: one region per declaration, keyed by its identity, so a declaration only one
    // producer emits can be gated as a whole.
    for (declaration in namespace.declarations) {
      val rendered: String = buildString {
        renderDeclaration(declaration, held = namespace.declarations.heldBacking(declaration))
      }
      val key: String = regionKey(namespace.name, declaration)
      region("    ", key, regionOwns(declaration)) { append(rendered.inside(key)) }
    }

    // ADR-133: an extension class cannot be nested (CS1109), so a NESTED enum's extensions are
    // hoisted here, named for the whole chain (`OwnerKindExtensions`), while the enum itself
    // renders inside its owner's block. A top-level enum still renders its own, in `renderEnum`.
    namespace.declarations.forEach { declaration ->
      nestedEnumsOf(declaration)
        .filter { it.extensionMembers.isNotEmpty() }
        .forEach { nestedEnum ->
          appendLine()
          region("    ", "decl:${namespace.name}.${nestedEnum.csName}.Extensions") {
            renderEnumExtensions(nestedEnum)
          }
        }
    }

    appendLine("}")
  }
}

/**
 * ADR-133/ADR-134: the declarations nested inside [declaration], whatever owner kind it is. A
 * missing arm here is SILENT: a nested enum under that owner keeps its declaration and loses the
 * namespace-level extension class its properties are read through (CS1109 forbids nesting one).
 */
private fun nestedDeclarationsOf(declaration: CirDeclaration): List<CirDeclaration> =
  when (declaration) {
    is CirClass -> declaration.nestedDeclarations
    is CirObject -> declaration.nestedDeclarations
    // ADR-134's new owner kinds. A sealed base owns both its own children and every arm's.
    is CirInterface -> declaration.nestedDeclarations
    is CirSealedClass ->
      declaration.nestedDeclarations + declaration.subclasses.flatMap { it.nestedDeclarations }
    else -> emptyList()
  }

/** ADR-133: every nested `CirEnum` under [declaration], at any depth. */
private fun nestedEnumsOf(declaration: CirDeclaration): List<CirEnum> =
  nestedDeclarationsOf(declaration).flatMap { nested ->
    listOfNotNull(nested as? CirEnum) + nestedEnumsOf(nested)
  }

/**
 * ADR-133: the one dispatch over [CirDeclaration], called at namespace level and recursively from
 * [renderClass] / [renderObject] for a nested declaration.
 *
 * [nested] reaches only the enum, whose extension class is hoisted to namespace level by
 * `renderNamespace` (CS1109); every other kind renders identically wherever it lives and is
 * re-indented by [renderNestedDeclarations].
 */
internal fun StringBuilder.renderDeclaration(
  declaration: CirDeclaration,
  nested: Boolean = false,
  held: CirBacking? = null,
  // ADR-116 amendment (2026-11-09): the enclosing classes' externs, for a nested subclass to hide.
  enclosing: List<CirEnclosingExterns> = emptyList(),
) {
  when (declaration) {
    is CirMarshalHelper -> renderMarshalHelper(declaration)
    is CirListHelper -> renderListHelper(declaration)
    is CirBytesHelper -> renderBytesHelper(declaration)
    is CirMapHelper -> renderMapHelper(declaration)
    is CirSetHelper -> renderSetHelper(declaration)
    is CirFuncNativeHelper -> renderFuncNativeHelper(declaration)
    is CirFuncHelper -> renderFuncHelper(declaration)
    is CirSuspendFuncNativeHelper -> renderSuspendFuncNativeHelper(declaration)
    is CirSuspendFuncHelper -> renderSuspendFuncHelper(declaration)
    is CirAsyncHelper -> renderAsyncHelper(declaration)
    is CirScopeHelper -> renderScopeHelper(declaration)
    is CirJobHelper -> renderJobHelper(declaration)
    is CirErrorHelper -> renderErrorHelper(declaration)
    is CirRuntimeHelper -> renderRuntimeHelper(declaration)
    is CirFlowHelper -> renderFlowHelper(declaration)
    is CirStateFlowHandleHelper -> renderStateFlowHandleHelper(declaration)
    is CirCallbackDelegateHelper -> renderCallbackDelegateHelper(declaration)
    is CirSubscriptionHelper -> renderSubscriptionHelper(declaration)
    is CirBridgeHelper -> renderBridgeHelper(declaration)
    is CirStaticClass -> renderStaticClass(declaration)
    is CirInterface -> renderInterface(declaration)
    is CirClass -> renderClass(declaration, enclosing)
    is CirEnum -> renderEnum(declaration, nested = nested)
    is CirSealedClass -> renderSealedClass(declaration)
    is CirObject -> renderObject(declaration, held)
    is CirValueClass -> renderValueClass(declaration)
  }
}

/**
 * ADR-133: renders each nested declaration one level in, through the same `indentNestedBody()`
 * re-indent ADR-009 uses for a sealed arm. Called from the owner's own block.
 */
internal fun StringBuilder.renderNestedDeclarations(
  declarations: List<CirDeclaration>,
  enclosing: List<CirEnclosingExterns> = emptyList(),
) {
  declarations.forEach { declaration ->
    appendLine()
    val held: CirBacking? = declarations.heldBacking(declaration)
    val key: String = regionKey(NESTED, declaration)
    val rendered: String =
      buildString { renderDeclaration(declaration, nested = true, held, enclosing) }
        .indentNestedBody()
    region("        ", key, regionOwns(declaration)) { append(rendered.inside(key)) }
  }
}

// Issue #223: `$` is legal in C# source only inside an interpolated string, so string literals are
// stripped before the scan. A `$` anywhere else is an identifier no C# compiler can read, whatever
// route emitted it.
private val CSHARP_STRING_LITERAL = Regex("[@\\$]?\"(?:[^\"\\\\]|\\\\.)*\"")

private val CSHARP_DOLLAR_IDENTIFIER = Regex("[\\w\\$]*\\$[\\w\\$]*")

/**
 * Issue #223: the single structural guard that no emitted identifier contains `$`.
 *
 * kotlinx.serialization's compiler plugin synthesizes a nested `$serializer` object on every
 * `@Serializable` declaration, and the ADR-134 nested-declaration walk used to declare it. The walk
 * refuses synthetic declarations now; this check is what makes any OTHER route reaching such a name
 * fail at generation time rather than in the consumer's `dotnet build`, where it reads as six parse
 * errors per site with nothing naming the Kotlin declaration behind them.
 */
private fun String.checkSpellableInCSharp(): String {
  val offending: String? = lineSequence()
    // ADR-150: a `///` doc comment carries the author's prose, where `$` is legal C# and common
    // (a KDoc that quotes a Kotlin template, `"${'$'}name"`, is prose, not an identifier).
    .filterNot { line -> line.trimStart().startsWith("//") }
    .map { line -> CSHARP_STRING_LITERAL.replace(line, "") }
    .firstNotNullOfOrNull { line -> CSHARP_DOLLAR_IDENTIFIER.find(line)?.value }

  check(offending == null) {
    "Generated C# declares the identifier `$offending`, which contains a '\$'. A name that " +
      "cannot be spelled in C# is a generator defect: the declaration behind it is " +
      "compiler-synthesized and must not be walked, and must not be renamed into something legal."
  }

  return this
}

/**
 * The backing wrapper an ADR-196 holder carries for the generic abstract class of its name, read
 * off the class beside it as it renders, so the wrapper overrides exactly what the class declares
 * after every post-pass. Null for anything else.
 */
private fun List<CirDeclaration>.heldBacking(declaration: CirDeclaration): CirBacking? {
  val holder: CirObject = declaration as? CirObject ?: return null
  if (!holder.isNestedTypeHolder) return null
  return filterIsInstance<CirClass>()
    .firstOrNull { cls -> cls.name == holder.name && cls.typeParameters.isNotEmpty() }
    ?.backing()
}
