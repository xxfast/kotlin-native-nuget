# ADR-247: Dependency callable admission: an additive `admitCallable(...)` verb names a top-level extension in a dependency module, which then takes the module-local extension route

## Status

Accepted (2026-12-19)

## Context

Issue #637: `:lib` declares `abstract class Gadget`, `sealed class GadgetState` and
`fun Gadget.state(): Flow<GadgetState>`; `:bindings` applies the plugin, depends on `:lib`, and
mentions `Gadget` and `GadgetState` in its own signatures. Both types are admitted and declared in
C# (ADR-066 closure), but the extension is silently absent, with no diagnostic. The consumer had to
wrap it in a class in `:bindings`.

Why it is absent, **verified by reading**: the forward roots are `resolver.getAllFiles()`
(`NugetProcessor.kt:1835`), module-local files only; `allDeclarations` (`:1855`) is filtered from
those. The ADR-066 closure walks *types* reached from roots (returns, parameters, properties, type
arguments, sealed subclasses, constructor parameters); a dependency *callable* is never a candidate.
`getDeclarationsFromPackage(dep)` returns `[]` for a klib (ADR-066, re-confirmed by this ADR's
spike), so enumerating a dependency package's extensions is not possible under KSP.

The load-bearing question was whether KSP can see a klib top-level function by **any** route.
**Verified by spike** (full output in
`docs/research/roadmap/dependency-extension-admission.md`, Finding 1; probe reverted):

```
w: [ksp] PROBE637| byName(dev.other.bysuspend.state) includeTopLevel=true hits=1
w: [ksp] PROBE637| byName(dev.other.bysuspend.state) qn=dev.other.bysuspend.state origin=KOTLIN_LIB isExpect=false mods=[PUBLIC, FINAL] file=null parent=null recv=dev.other.bysuspend.Gadget recvOrigin=KOTLIN_LIB recvMods=[ABSTRACT, PUBLIC] ret=kotlinx.coroutines.flow.Flow retArgs=[dev.other.bysuspend.GadgetState] retArgMods=[[SEALED, PUBLIC]] retArgSealed=[[Active, Idle]] pkg=dev.other.bysuspend simple=state params=0 vis=PUBLIC loc=NonExistLocation
w: [ksp] PROBE637| byName(dev.other.bysuspend.state) includeTopLevel=false hits=0
w: [ksp] PROBE637| byName(dev.other.bysuspend.stateCount) includeTopLevel=true hits=2
w: [ksp] PROBE637| byName(dev.other.bysuspend.Gadget.state) includeTopLevel=true hits=0
w: [ksp] PROBE637| getDeclarationsFromPackage(dev.other.bysuspend)=[]
w: [ksp] PROBE637| Gadget=dev.other.bysuspend.Gadget origin=KOTLIN_LIB ... fns=[equals, hashCode, toString, <init>] decls=[label, <init>]
```

So: `Resolver.getFunctionDeclarationsByName(KSName("pkg.name"), includeTopLevel = true)` resolves
a klib top-level extension, returns every overload, and its receiver, return type, type arguments
and sealed subclasses resolve. The declaration has the ADR-066 klib shape: `Origin.KOTLIN_LIB`,
`containingFile == null`, `NonExistLocation`. The name must be `package.simpleName`; a
receiver-qualified spelling resolves to nothing. Discovery by enumeration stays impossible, so the
author has to name the callable. That makes this the mirror of ADR-154's decision for types.

Constraints:

- ADR-154 split "picks roots" (`include`) from "admits a reached declaration" (`admit`) by verb.
  A dependency callable is a **root**: it is where walking starts, not something the walk reaches.
- ADR-163 qualifies every `@CName` by library and declaring package; the klib declaration reports
  its `packageName` (verified above), so the symbol scheme needs no change.
- The module-local extension route (`NugetProcessor.kt:1996-2001`, ADR-062 plan, ADR-238 receiver
  rules, ADR-230/ADR-156 Flow returns) never consults `containingFile` for an extension
  (`forwardFileClassOwner()` is taken only when `extensionReceiver == null`, `:1912`, `:3424`,
  **verified by reading**). A plain top-level dependency function would need a file-class owner it
  cannot name.

Lineage: ADR-066 admitted dependency *types* reachable from the module's own signatures (NYTimes
BUG-004); ADR-154 widened that admission with `admit(...)` by qualified type name or package
prefix (#247). Neither mentions dependency *callables*: ADR-066's edge table lists callables only as
sources of edges, never as things to admit, and neither ADR defers or declines them. #637 is the
third leg of that story, the first time a dependency callable itself is the thing to export.

## Alternatives Considered

### 1. A sibling additive verb `admitCallable(vararg names: String)` (chosen)

Each entry is the qualified name `package.simpleName` of a public top-level extension function in a
dependency module. The processor resolves it by name, appends every overload to the candidate pool
and to the closure roots, and the declaration then takes the same route as a module-local extension.
Unresolvable names are an error. Pros: the only route KSP offers; one line in the consumer's build
script; no new generator dialect; a typo cannot be silent. Cons: a third scoping verb; extensions
only in v1.

### 2. Overload `admit(...)` to resolve callables too

One verb, resolution fallback when `getClassDeclarationByName` is null. Rejected: an entry that
resolves to neither a class nor a function is indistinguishable from a package prefix that happens to
admit nothing, so the unresolved-name diagnostic #637 asks for cannot exist; and it fuses roots and
admission again, which ADR-154 undid on purpose.

### 3. Documentation only ("wrap it in your module")

Rejected: the issue excludes it, and the spike shows export is feasible.

### 4. Read klib metadata directly to enumerate dependency callables

The reverse pipeline's shape (a metadata reader beside the compiler). Would give package-wide
discovery and a per-declaration diagnostic without an opt-in. Rejected for now: a second declaration
model next to KSP, a klib manifest and metadata-protobuf reader, and a merge step in the closure;
10+ files for what one DSL line solves. Reopen if a consumer needs whole-package callable export.

## Decision

### Gradle DSL

```kotlin
nuget {
  publish {
    include("com.example.bindings")
    admit("com.example.lib")                    // ADR-154: the receiver and state types
    admitCallable("com.example.lib.state")      // this ADR: the extension, by package.simpleName
  }
}
```

`admitCallable` is additive, dependency-only, and never replaces `include`/`rootPackage`. Plumbing
mirrors `admit` byte for byte (**verified by reading**: `NugetPublishConfig.kt:96-98`,
`NugetPlugin.kt:703` `arg("nuget.admit", ...)`, `NugetProcessorProvider.kt:53`): a `ListProperty`
joined by comma into the `nuget.admitCallable` KSP option.

### Resulting C#

Identical to the module-local declaration `fun Gadget.state(): Flow<GadgetState>` in `:bindings`:

```csharp
namespace Bindings.Com.Example.Lib;
public static class GadgetExtensions   // the owner the module-local extension route already uses (ADR-238)
{
    public static KotlinFlow<GadgetState> State(this Gadget receiver);
}
```

The static-class name and namespace are whatever ADR-238 emits for a module-local extension on the
same receiver; this ADR adds no naming rule. **Inferred:** the C# namespace follows the extension's
declaring package (`Com.Example.Lib`), as for any ADR-163-qualified declaration.

### Processing

1. For every `nuget.admitCallable` entry, `resolver.getFunctionDeclarationsByName(getKSNameFromString(entry), includeTopLevel = true)`
   (**verified by spike**). Every hit that is `PUBLIC`, `parentDeclaration == null`,
   `extensionReceiver != null` and not `isExpect` is appended to `candidateDeclarations` before the
   `allDeclarations` filter (`NugetProcessor.kt:1855`) and handed to the ADR-066 closure as a root,
   so its receiver, parameters and return type are walked exactly like a module-local root's.
2. Admission predicate unchanged: `List<String>.matchesDeclaration` (`ForwardPublishedScope.kt:26-33`,
   **verified by reading**) already matches a declaration whose `qualifiedName` equals the entry,
   so `isExportedAndUnmarked` passes it when the `admitCallable` list is consulted alongside `admit`.
3. The declaration then takes the existing partition at `NugetProcessor.kt:1996-2001`
   (`extensionFunctions`) and from there the existing routes. No new route, no new CIR shape.
4. `@CName` symbol: ADR-163's `<library>_<package>_...` with `packageName.asString()`
   (**verified** to be the declaring package). Generated `CNameExports.kt` imports it through the existing extension-function
   path as an aliased import (`import dev.other.bycallable.state as
   nuget_ext_dev__other__bycallable__state`), not the plain `addImport(package, simpleName)` spelling
   `ExtensionPropertyExports.kt:23` uses; no change was needed. **Verified** (`scripts/verify.sh`,
   2026-12-19): the import resolves because the klib is on the compile classpath of the module that
   compiles `CNameExports.kt`.
5. Diagnostic sites that attach a symbol use `takeIf { containingFile != null }` as the klib-class
   sites do (`NugetProcessor.kt:2214`, `:2317`, **verified by reading**); a klib function has none.

### Diagnostics (`ForwardDiagnostic.kt`)

- `ERROR_UNRESOLVED_ADMITTED_CALLABLE` (ERROR, always): the entry resolved to no public top-level
  function. Message: `admitCallable("com.example.lib.stat") matched no public top-level function on
  the compile classpath.` Hint: `Spell it as package + "." + simple name, without the receiver
  ("com.example.lib.state", not "com.example.lib.Gadget.state"), and check the declaring module is a
  dependency of this one.` Always an error because the author typed the name and nothing else can
  satisfy it, which is the exact silence #637 reports.
- `SKIPPED_ADMITTED_CALLABLE_UNSUPPORTED` (WARNING): the entry resolved only to a non-extension
  top-level function, a member, or a property. Message names the declaration and the owning package;
  hint: `v1 admits top-level extension functions only; declare a module-local wrapper for this
  callable, or move it to an extension.`
- A refused receiver, parameter or return type keeps the existing `SKIPPED_UNEXPORTED_DEPENDENCY_TYPE`
  with its `add admit("...")` hint (`ForwardDiagnostic.kt:223`), and `ERROR_UNEXPORTED_DEPENDENCY_TYPE`
  under `strictDependencyTypes`, exactly as for a module-local extension on a dependency receiver.

### Requirement (2) of #637, honestly

With no `admitCallable` entry the processor cannot know the declaration exists (**verified by
spike**: no enumeration route), so no diagnostic can name it. The remedy lives in documentation:
`docs/topics/nuget-dsl.md` (verb row and a "dependency callables" paragraph under the cross-module
closure section) and the extension-functions topic page state that a dependency module's top-level
callables are not exported unless named by `admitCallable`.

## Consequences

- New: `admitCallable` DSL verb, `nuget.admitCallable` option, two diagnostic kinds, fixture
  `test-models/.../dev/other/bycallable/` (abstract `Gadget`, sealed `GadgetState`,
  `fun Gadget.state(): Flow<GadgetState>`, `fun Gadget.stateCount(): Int`), `test-library`
  `admitCallable(...)`, `IntegrationTests/DependencyCallableTests.cs`, a Tier 1 cell over a
  dependency jar (`Tier1DependencyCallableAdmissionTest`; **verified:** KSP2's JVM session resolves a
  jar top-level function by name like the native session resolved the klib one), docs pages, supported-features row.
- Unchanged: `include`/`admit` semantics, the closure's type walk, ADR-163 symbols, every existing
  route.
- Deferred: plain top-level dependency functions (file-class owner unavailable; named skip in v1);
  dependency extension properties (`getPropertyDeclarationByName`, not spiked); package-wide callable
  discovery (Alternative 4).
- Declined: a diagnostic for an unnamed dependency callable (impossible); overloading `admit`.
