using System.Collections.Immutable;
using System.Reflection.Metadata;
using System.Reflection.Metadata.Ecma335;
using System.Reflection.PortableExecutable;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace NugetMetadataReader;

// ---------------------------------------------------------------------------
// CLI entry point
// ---------------------------------------------------------------------------

internal static class Program
{
    private static int Main(string[] args)
    {
        if (args.Length > 0 && args[0] == TypeNames.Flag) return TypeNames.Print(args[1..]);
        var parsed = CliArgs.Parse(args);
        if (parsed is null)
        {
            Console.Error.WriteLine(
                "Usage: NugetMetadataReader --package <id> <dllPath> [--package ...] " +
                "[--include <ns>...] [--exclude <ns>...]");
            return 1;
        }

        var assemblies = new List<RirAssembly>();

        foreach (var pkg in parsed.Packages)
        {
            if (!File.Exists(pkg.DllPath))
            {
                Console.Error.WriteLine($"error: DLL not found: {pkg.DllPath}");
                return 1;
            }

            try
            {
                var assembly = AssemblyExtractor.Extract(
                    pkg.PackageId, pkg.DllPath, pkg.Includes, pkg.Excludes);
                assemblies.Add(assembly);
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine($"error: failed to read '{pkg.DllPath}': {ex.Message}");
                return 1;
            }
        }

        var file = new RirFile(assemblies);
        var json = JsonSerializer.Serialize(file, RirJsonContext.Default.RirFile);
        Console.WriteLine(json);
        return 0;
    }
}

// ---------------------------------------------------------------------------
// Type-names mode (ADR-245, review of #632)
// ---------------------------------------------------------------------------

/// <summary>
/// <c>--type-names --set &lt;dir&gt;... [--set &lt;dir&gt;...]</c>: prints, one per line in ordinal
/// order, every top-level type name (<c>Namespace.Name</c>, generic arity dropped) public in every
/// set given. A set is one C# compile's references: every <c>*.dll</c> in its directories, unioned,
/// a public type forwarder counting when its target assembly is outside the set (inside it, the
/// definition decides). The forward generator's WinRT name table marks a Windows SDK type that a
/// pinned reference does not make public.
/// </summary>
internal static class TypeNames
{
    public const string Flag = "--type-names";

    public static int Print(string[] args)
    {
        var sets = new List<List<string>>();
        var stray = false;
        foreach (var arg in args)
        {
            if (arg == "--set") sets.Add(new List<string>());
            else if (sets.Count > 0) sets[^1].Add(arg);
            else stray = true;
        }
        if (stray || sets.Count == 0 || sets.Any(set => set.Count == 0))
        {
            Console.Error.WriteLine($"Usage: NugetMetadataReader {Flag} --set <dir>... [--set <dir>...]");
            return 1;
        }
        HashSet<string>? common = null;
        foreach (var set in sets)
        {
            var missing = set.FirstOrDefault(directory => !Directory.Exists(directory));
            if (missing is not null)
            {
                Console.Error.WriteLine($"error: directory not found: {missing}");
                return 1;
            }
            var names = PublicNames(set);
            if (common is null) common = names;
            else common.IntersectWith(names);
        }
        // LF on every host, so the generated resource is byte-identical wherever it is regenerated.
        foreach (var name in common!.OrderBy(name => name, StringComparer.Ordinal))
            Console.Out.Write(name + "\n");
        return 0;
    }

    private static HashSet<string> PublicNames(List<string> directories)
    {
        var dlls = directories
            .SelectMany(directory => Directory.GetFiles(directory, "*.dll"))
            .OrderBy(path => path, StringComparer.Ordinal)
            .ToList();
        var local = new HashSet<string>(
            dlls.Select(Path.GetFileNameWithoutExtension).OfType<string>(),
            StringComparer.OrdinalIgnoreCase);
        var names = new HashSet<string>(StringComparer.Ordinal);
        foreach (var dll in dlls)
        {
            using var stream = File.OpenRead(dll);
            using var pe = new PEReader(stream);
            if (!pe.HasMetadata) continue;
            var md = pe.GetMetadataReader();
            foreach (var handle in md.TypeDefinitions)
            {
                var type = md.GetTypeDefinition(handle);
                if (!type.GetDeclaringType().IsNil) continue;
                var visibility = type.Attributes & System.Reflection.TypeAttributes.VisibilityMask;
                if (visibility != System.Reflection.TypeAttributes.Public) continue;
                Add(names, md.GetString(type.Namespace), md.GetString(type.Name));
            }
            foreach (var handle in md.ExportedTypes)
            {
                var exported = md.GetExportedType(handle);
                if (!exported.IsForwarder) continue;
                if (exported.Implementation.Kind != HandleKind.AssemblyReference) continue;
                var target = md.GetAssemblyReference((AssemblyReferenceHandle)exported.Implementation);
                if (local.Contains(md.GetString(target.Name))) continue;
                Add(names, md.GetString(exported.Namespace), md.GetString(exported.Name));
            }
        }
        return names;
    }

    private static void Add(HashSet<string> names, string ns, string name)
    {
        if (ns.Length == 0) return;
        var tick = name.IndexOf('`');
        names.Add($"{ns}.{(tick >= 0 ? name[..tick] : name)}");
    }
}

// ---------------------------------------------------------------------------
// CLI argument parsing
// ---------------------------------------------------------------------------

internal sealed class PackageSpec
{
    public string PackageId { get; }
    public string DllPath { get; }
    public List<string> Includes { get; } = new();
    public List<string> Excludes { get; } = new();

    public PackageSpec(string packageId, string dllPath)
    {
        PackageId = packageId;
        DllPath = dllPath;
    }
}

internal sealed class CliArgs
{
    public List<PackageSpec> Packages { get; } = new();

    public static CliArgs? Parse(string[] args)
    {
        var result = new CliArgs();
        PackageSpec? current = null;
        int i = 0;

        while (i < args.Length)
        {
            switch (args[i])
            {
                case "--package":
                    if (i + 2 >= args.Length) return null;
                    if (current is not null) result.Packages.Add(current);
                    current = new PackageSpec(args[i + 1], args[i + 2]);
                    i += 3;
                    break;

                case "--include":
                    i++;
                    while (i < args.Length && !args[i].StartsWith("--"))
                        current!.Includes.Add(args[i++]);
                    break;

                case "--exclude":
                    i++;
                    while (i < args.Length && !args[i].StartsWith("--"))
                        current!.Excludes.Add(args[i++]);
                    break;

                default:
                    Console.Error.WriteLine($"error: unknown argument: {args[i]}");
                    return null;
            }
        }

        if (current is not null) result.Packages.Add(current);
        if (result.Packages.Count == 0) return null;
        return result;
    }
}

// ---------------------------------------------------------------------------
// Core extractor
// ---------------------------------------------------------------------------

internal static class AssemblyExtractor
{
    private static readonly string[] AsyncTypeNames =
    [
        "System.Threading.Tasks.Task",
        "System.Threading.Tasks.Task`1",
        "System.Threading.Tasks.ValueTask",
        "System.Threading.Tasks.ValueTask`1",
        "System.Collections.Generic.IAsyncEnumerable`1",
    ];

    public static RirAssembly Extract(
        string packageId,
        string dllPath,
        IReadOnlyList<string> includes,
        IReadOnlyList<string> excludes)
    {
        using var stream = File.OpenRead(dllPath);
        using var peReader = new PEReader(stream);

        var mr = peReader.GetMetadataReader();
        var assemblyName = GetAssemblyName(mr);

        // ADR-053: computed once, globally, before any per-type processing. This is the signal
        // for "whole assembly is nullable-oblivious" vs. "an oblivious island inside an otherwise
        // annotated assembly" — see the post-processing step below.
        var assemblyHasAnyNullableAnnotation = NullabilityHelpers.AssemblyHasAnyNullableAnnotation(mr);

        // Group type definitions by namespace, applying include/exclude filters.
        var namespaceMap = new Dictionary<string, List<TypeDefinitionHandle>>(StringComparer.Ordinal);
        var diagnostics = new List<RirDiagnostic>();

        foreach (var handle in mr.TypeDefinitions)
        {
            var typeDef = mr.GetTypeDefinition(handle);

            // v1 scope: top-level public types only. A publicly reachable nested type (same rule
            // as the census's nestedTypes) is dropped with a named SKIPPED_NESTED_TYPE.
            var visibility = typeDef.Attributes & System.Reflection.TypeAttributes.VisibilityMask;
            if (visibility == System.Reflection.TypeAttributes.NestedPublic)
            {
                var nested = DescribeNestedType(mr, typeDef, includes, excludes);
                if (nested != null) diagnostics.Add(nested);
                continue;
            }

            if (visibility != System.Reflection.TypeAttributes.Public)
                continue;

            // Skip the synthetic <Module> type.
            var typeName = mr.GetString(typeDef.Name);
            if (typeName == "<Module>") continue;

            var ns = mr.GetString(typeDef.Namespace);
            if (!IsNamespaceIncluded(ns, includes, excludes)) continue;

            if (!namespaceMap.TryGetValue(ns, out var list))
            {
                list = new List<TypeDefinitionHandle>();
                namespaceMap[ns] = list;
            }

            list.Add(handle);
        }

        // Build the set of bound handle type full names before processing methods, so the
        // SignatureDecoder can emit RirObjectHandleType for parameters and returns that
        // reference them (ADR-051).
        var boundHandleTypeNames = CollectBoundHandleTypeNames(mr, namespaceMap);
        var enumTypes = CollectEnumTypes(mr, namespaceMap);
        // ADR-056: value types that are not enums are struct candidates. This must be collected
        // BEFORE ProcessType runs so ProcessType can redirect every non-enum value type away from
        // the class fall-through (Constraint 3's bug: today every struct is emitted as a class).
        var structTypes = CollectStructTypes(
            mr, namespaceMap, boundHandleTypeNames, enumTypes);
        // ADR-070: admissible, bound interfaces (Decision 6) — collected BEFORE ProcessType runs
        // so a member elsewhere in this assembly that references one resolves to
        // RirInterfaceType, mirroring boundHandleTypeNames/enumTypes/structTypes above.
        var (boundInterfaceTypeNames, interfaceDiagnostics) = CollectBoundInterfaceTypeNames(
            mr, namespaceMap, boundHandleTypeNames, enumTypes, structTypes);
        diagnostics.AddRange(interfaceDiagnostics);

        // ADR-072 Decision 8: every bound, non-interface, non-value-type class with a non-zero
        // generic arity is a generic definition this ADR can bind: GenericParam.Name, verbatim, in
        // declared order. Collected BEFORE the instantiation-enumeration pass below, which needs to
        // know (a) which fully-qualified names are generic definitions at all, to correctly
        // configure each SignatureDecoder's declaringTypeParameters (Decision 3), and (b) their
        // arity, to substitute Phase B shapes positionally.
        var genericClassTypeParameters = CollectGenericClassTypeParameters(mr, namespaceMap, boundHandleTypeNames);

        // ADR-072 Decision 2: the reader's own fixed-point pass over every public member SIGNATURE
        // (as opposed to CollectStructTypes' fixed point over TYPES). Phase A discovers every
        // concrete, bound generic instantiation reachable from any member anywhere in the bound
        // surface; Phase B substitutes those into the definitions' own self-referencing shapes
        // (`Box<T>.Rewrap(): Box<T>`) until no more are discovered. Must run BEFORE ProcessType so
        // each generic RirClass can carry its completed instantiations list.
        var instantiationsByDefinition = CollectGenericInstantiations(
            mr, namespaceMap, boundHandleTypeNames, enumTypes, structTypes, boundInterfaceTypeNames,
            genericClassTypeParameters);

        var rirNamespaces = new List<RirNamespace>();

        foreach (var (ns, typeHandles) in namespaceMap.OrderBy(kv => kv.Key))
        {
            var rirTypes = new List<RirType>();

            foreach (var typeHandle in typeHandles)
            {
                var typeDef = mr.GetTypeDefinition(typeHandle);
                var (rirType, typeDiagnostics) = ProcessType(
                    mr, typeHandle, typeDef, boundHandleTypeNames, enumTypes, structTypes,
                    boundInterfaceTypeNames, genericClassTypeParameters, instantiationsByDefinition);
                if (rirType is not null) rirTypes.Add(rirType);
                diagnostics.AddRange(typeDiagnostics);
            }

            if (rirTypes.Count > 0)
                rirNamespaces.Add(new RirNamespace(ns, rirTypes));
        }

        // ADR-053: collapse per-member oblivious diagnostics into a single assembly-level one when
        // the WHOLE assembly is oblivious — a per-member warning for every single bound member of a
        // legacy package would print hundreds of lines and train users to ignore the log. An
        // oblivious *island* inside an otherwise-annotated assembly keeps its per-member diagnostics
        // as collected above (they are rare, precise, and actionable).
        if (!assemblyHasAnyNullableAnnotation)
        {
            diagnostics.RemoveAll(d => d.Kind == "INFO_OBLIVIOUS_NULLABILITY");
            diagnostics.Add(new RirDiagnostic(
                kind: "INFO_OBLIVIOUS_NULLABILITY",
                typeName: "",
                memberName: "",
                memberSignature: assemblyName,
                reason: $"assembly `{assemblyName}` carries no NullableAttribute/NullableContextAttribute " +
                    "anywhere — this is a legacy (pre-nullable-reference-types) package. Every reference " +
                    "type binds non-null.",
                hint: "A null arriving from this package where the binding assumes non-null throws " +
                    "IllegalStateException at the bridge, naming the member."));
        }

        return new RirAssembly(
            packageId, assemblyName, rirNamespaces, diagnostics, CountPublicSurface(mr));
    }

    /// <summary>
    /// Counts the whole public surface of the assembly, independent of every filter above: nested
    /// public types are counted (the loop that builds <c>namespaceMap</c> drops them), so are the
    /// members of value types that never reach the RIR. Accessors and <c>op_*</c> methods are
    /// excluded from <c>methods</c>; operators get their own count. This is a DENOMINATOR, not a
    /// binding decision, so it deliberately ignores includes/excludes: the census divides by the
    /// package's real surface.
    /// </summary>
    private static RirPublicSurface CountPublicSurface(MetadataReader mr)
    {
        var types = 0;
        var nestedTypes = 0;
        var structs = 0;
        var methods = 0;
        var constructors = 0;
        var properties = 0;
        var operators = 0;
        var events = 0;
        var genericMethods = 0;

        foreach (var handle in mr.TypeDefinitions)
        {
            var typeDef = mr.GetTypeDefinition(handle);
            var visibility = typeDef.Attributes & System.Reflection.TypeAttributes.VisibilityMask;
            var isNested = visibility == System.Reflection.TypeAttributes.NestedPublic;
            var isTopLevel = visibility == System.Reflection.TypeAttributes.Public;
            if (!isNested && !isTopLevel) continue;
            if (mr.GetString(typeDef.Name) == "<Module>") continue;

            // A nested public type is only reachable if every enclosing type is public too.
            if (isNested && !IsPubliclyReachable(mr, typeDef)) continue;

            types++;
            if (isNested) nestedTypes++;
            if (MetadataHelpers.IsValueType(mr, typeDef) && !MetadataHelpers.IsEnum(mr, typeDef))
                structs++;

            foreach (var methodHandle in typeDef.GetMethods())
            {
                var method = mr.GetMethodDefinition(methodHandle);
                if ((method.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                    != System.Reflection.MethodAttributes.Public)
                    continue;

                var name = mr.GetString(method.Name);
                if (name == ".ctor")
                {
                    constructors++;
                    continue;
                }

                if (name == ".cctor") continue;
                if (name.StartsWith("get_", StringComparison.Ordinal) ||
                    name.StartsWith("set_", StringComparison.Ordinal) ||
                    name.StartsWith("add_", StringComparison.Ordinal) ||
                    name.StartsWith("remove_", StringComparison.Ordinal) ||
                    name.StartsWith("raise_", StringComparison.Ordinal))
                    continue;

                if (name.StartsWith("op_", StringComparison.Ordinal))
                {
                    operators++;
                    continue;
                }

                methods++;
                if (method.GetGenericParameters().Count > 0) genericMethods++;
            }

            foreach (var propertyHandle in typeDef.GetProperties())
            {
                var property = mr.GetPropertyDefinition(propertyHandle);
                var accessors = property.GetAccessors();
                if (IsPublicAccessor(mr, accessors.Getter) || IsPublicAccessor(mr, accessors.Setter))
                    properties++;
            }

            foreach (var eventHandle in typeDef.GetEvents())
            {
                var evt = mr.GetEventDefinition(eventHandle);
                var accessors = evt.GetAccessors();
                if (IsPublicAccessor(mr, accessors.Adder) || IsPublicAccessor(mr, accessors.Remover))
                    events++;
            }
        }

        return new RirPublicSurface(
            types, nestedTypes, structs, methods, constructors, properties, operators, events,
            genericMethods);
    }

    private static bool IsPublicAccessor(MetadataReader mr, MethodDefinitionHandle handle)
    {
        if (handle.IsNil) return false;
        var method = mr.GetMethodDefinition(handle);
        return (method.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
            == System.Reflection.MethodAttributes.Public;
    }

    /// <summary>
    /// The SKIPPED_NESTED_TYPE diagnostic for a nested public type, or null when it is not public
    /// surface (an enclosing type is not public) or its namespace is filtered out. A nested type's
    /// own metadata Namespace is empty, so the namespace comes from the outermost declaring type.
    /// </summary>
    private static RirDiagnostic? DescribeNestedType(
        MetadataReader mr,
        TypeDefinition typeDef,
        IReadOnlyList<string> includes,
        IReadOnlyList<string> excludes)
    {
        if (!IsPubliclyReachable(mr, typeDef)) return null;

        var chain = new List<string> { mr.GetString(typeDef.Name) };
        var outermost = typeDef;
        while (!outermost.GetDeclaringType().IsNil)
        {
            outermost = mr.GetTypeDefinition(outermost.GetDeclaringType());
            chain.Insert(0, mr.GetString(outermost.Name));
        }

        var ns = mr.GetString(outermost.Namespace);
        if (!IsNamespaceIncluded(ns, includes, excludes)) return null;

        var typeName = string.Join(".", chain);
        var declaringName = string.Join(".", chain.Take(chain.Count - 1));
        var fullName = string.IsNullOrEmpty(ns) ? typeName : $"{ns}.{typeName}";
        return new RirDiagnostic(
            kind: "SKIPPED_NESTED_TYPE",
            typeName: typeName,
            memberName: "",
            memberSignature: fullName,
            reason: $"nested public type `{fullName}` (declared in `{declaringName}`) is outside " +
                "the top-level-only v1 scope",
            hint: "Nested types are not bound yet; expose it as a top-level public type.");
    }

    private static bool IsPubliclyReachable(MetadataReader mr, TypeDefinition typeDef)
    {
        var current = typeDef;
        while (true)
        {
            var declaring = current.GetDeclaringType();
            if (declaring.IsNil) return true;
            var parent = mr.GetTypeDefinition(declaring);
            var visibility = parent.Attributes & System.Reflection.TypeAttributes.VisibilityMask;
            if (visibility != System.Reflection.TypeAttributes.Public &&
                visibility != System.Reflection.TypeAttributes.NestedPublic)
                return false;
            current = parent;
        }
    }

    /// <summary>
    /// Collects the fully-qualified names of all bound, wrapper-eligible types: public,
    /// non-interface, non-static (not abstract+sealed), non-ref-struct, non-value-type classes
    /// whose namespace is already in the bound set. These are the types that may cross the bridge
    /// as opaque GCHandle pointers (ADR-051 <c>RirObjectHandleType</c>).
    /// </summary>
    private static HashSet<string> CollectBoundHandleTypeNames(
        MetadataReader mr,
        Dictionary<string, List<TypeDefinitionHandle>> namespaceMap)
    {
        var names = new HashSet<string>(StringComparer.Ordinal);

        foreach (var (ns, typeHandles) in namespaceMap)
        {
            foreach (var typeHandle in typeHandles)
            {
                var typeDef = mr.GetTypeDefinition(typeHandle);
                bool isInterface = (typeDef.Attributes & System.Reflection.TypeAttributes.ClassSemanticsMask)
                                   == System.Reflection.TypeAttributes.Interface;
                // A C# static class is `abstract sealed` in ECMA-335 metadata (ADR-051).
                bool isStaticClass =
                    (typeDef.Attributes & System.Reflection.TypeAttributes.Abstract) != 0 &&
                    (typeDef.Attributes & System.Reflection.TypeAttributes.Sealed) != 0;

                if (isInterface || isStaticClass) continue;
                if (MetadataHelpers.IsValueType(mr, typeDef)) continue;
                if (MetadataHelpers.IsRefStructType(mr, typeDef)) continue;
                // ADR-158: a package-declared `delegate` is a sealed class in metadata, but it is
                // not a handle type: its only constructor is `(object, IntPtr)`, which no Kotlin
                // caller can supply. Excluded here so no member ever resolves a delegate parameter
                // to RirObjectHandleType, and so the generic-definition collector below never sees
                // a generic delegate as a bindable generic class.
                if (MetadataHelpers.IsDelegate(mr, typeDef)) continue;

                var typeName = mr.GetString(typeDef.Name);
                var fullName = string.IsNullOrEmpty(ns) ? typeName : $"{ns}.{typeName}";
                names.Add(fullName);
            }
        }

        return names;
    }

    /// <summary>
    /// ADR-070 Decision 6: the fully-qualified names of every admissible, bound C# interface —
    /// public (already guaranteed by <c>namespaceMap</c>'s own inclusion filter), top-level,
    /// non-generic, with at least one admissible member. Mirrors
    /// <see cref="CollectBoundHandleTypeNames"/>'s role for handle-eligible classes; also returns
    /// the interface-level diagnostics (generic interface, empty interface) this pass discovers.
    /// </summary>
    /// <remarks>
    /// Single-pass, unlike <c>CollectStructTypes</c>'s fixed point: an interface member whose OWN
    /// type is ANOTHER interface is treated as inadmissible for the purpose of THIS admissibility
    /// check (the admissibility set being computed is not yet known to itself). This can only ever
    /// make an interface member LOOK less admissible than it truly is — never falsely admissible —
    /// so the worst case is an interface with an interface-typed member and no other admissible
    /// member is (incorrectly) reported as <c>SKIPPED_EMPTY_INTERFACE</c>. Not hit by the shipped
    /// fixture (no interface declares an interface-typed member); fixing it is a straightforward
    /// fixed-point extension if a future fixture needs it.
    /// </remarks>
    private static (HashSet<string> Names, List<RirDiagnostic> Diagnostics) CollectBoundInterfaceTypeNames(
        MetadataReader mr,
        Dictionary<string, List<TypeDefinitionHandle>> namespaceMap,
        HashSet<string> boundHandleTypeNames,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes,
        IReadOnlyDictionary<string, StructExtraction> structTypes)
    {
        var names = new HashSet<string>(StringComparer.Ordinal);
        var diagnostics = new List<RirDiagnostic>();
        var emptyInterfaceNames = new HashSet<string>(StringComparer.Ordinal);

        foreach (var (ns, typeHandles) in namespaceMap)
        {
            foreach (var typeHandle in typeHandles)
            {
                var typeDef = mr.GetTypeDefinition(typeHandle);
                bool isInterface = (typeDef.Attributes & System.Reflection.TypeAttributes.ClassSemanticsMask)
                    == System.Reflection.TypeAttributes.Interface;
                if (!isInterface) continue;

                var typeName = mr.GetString(typeDef.Name);
                var fullName = string.IsNullOrEmpty(ns) ? typeName : $"{ns}.{typeName}";

                // ADR-070 Decision 6: the arity-mangled CLR name (IFoo`1) is not valid Kotlin.
                if (typeName.Contains('`'))
                {
                    diagnostics.Add(new RirDiagnostic(
                        kind: "SKIPPED_GENERIC_INTERFACE",
                        typeName: typeName,
                        memberName: "",
                        memberSignature: fullName,
                        reason: $"open generic interface `{fullName}` — the arity-mangled CLR name " +
                            "is not valid Kotlin",
                        hint: "Generic interfaces are out of scope (ADR-070 v1); expose a closed, " +
                            "non-generic adapter interface."));
                    continue;
                }

                // No diagnostic here for the empty case (unlike the generic-interface branch
                // above): ProcessType's REAL member processing (per-member diagnostics: static,
                // DIM, indexer, ...) runs regardless of this admissibility pre-check, and adds its
                // own SKIPPED_EMPTY_INTERFACE only after seeing the true (post-diagnostic) empty
                // result — adding one here too would duplicate it.
                if (!HasAtLeastOneAdmissibleInterfaceMember(
                    mr, typeDef, boundHandleTypeNames, enumTypes, structTypes, emptyInterfaceNames))
                {
                    continue;
                }

                names.Add(fullName);
            }
        }

        return (names, diagnostics);
    }

    /// <summary>
    /// ADR-070 Decision 6: does this interface have at least one instance method or instance
    /// property whose declared signature is fully in the v1 vocabulary, is not a default
    /// interface method, and (for a property) is not an indexer? No diagnostics here — the real
    /// per-member diagnostics (SKIPPED_DEFAULT_INTERFACE_METHOD, SKIPPED_INTERFACE_STATIC_MEMBER,
    /// SKIPPED_INDEXER, ...) are emitted once, by the real extraction pass in <c>ProcessType</c>/
    /// <c>TryMapMethod</c>/<c>TryDecodePropertyType</c>, not duplicated here.
    /// </summary>
    private static bool HasAtLeastOneAdmissibleInterfaceMember(
        MetadataReader mr,
        TypeDefinition typeDef,
        HashSet<string> boundHandleTypeNames,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes,
        IReadOnlyDictionary<string, StructExtraction> structTypes,
        HashSet<string> boundInterfaceTypeNames)
    {
        var decoder = new SignatureDecoder(
            mr, boundHandleTypeNames, enumTypes, structTypes, boundInterfaceTypeNames);

        foreach (var handle in typeDef.GetMethods())
        {
            var method = mr.GetMethodDefinition(handle);
            if ((method.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                != System.Reflection.MethodAttributes.Public) continue;
            // Property accessors (get_X/set_X) and .cctor carry SpecialName — accessors are
            // evaluated via the property loop below, not here.
            if ((method.Attributes & System.Reflection.MethodAttributes.SpecialName) != 0) continue;
            // ADR-070 Decision 6: no static interface member is admissible.
            if ((method.Attributes & System.Reflection.MethodAttributes.Static) != 0) continue;
            // Default interface method (non-abstract, has an IL body).
            if ((method.Attributes & System.Reflection.MethodAttributes.Abstract) == 0
                && method.RelativeVirtualAddress != 0) continue;

            MethodSignature<TypeRefOrDiag> sig;
            try
            {
                sig = method.DecodeSignature(decoder, genericContext: null);
            }
            catch (BadImageFormatException)
            {
                continue;
            }

            if (sig.ReturnType.TypeRef is null) continue;
            if (sig.ParameterTypes.Any(p => p.TypeRef is null)) continue;
            return true;
        }

        foreach (var handle in typeDef.GetProperties())
        {
            var propDef = mr.GetPropertyDefinition(handle);
            var accessors = propDef.GetAccessors();
            if (accessors.Getter.IsNil) continue;

            var getterDef = mr.GetMethodDefinition(accessors.Getter);
            if ((getterDef.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                != System.Reflection.MethodAttributes.Public) continue;
            if ((getterDef.Attributes & System.Reflection.MethodAttributes.Static) != 0) continue;
            // ADR-070 Decision 6: an indexer's getter takes the index as a real parameter — an
            // ordinary property's getter takes none.
            if (getterDef.GetParameters().Count > 0) continue;

            MethodSignature<TypeRefOrDiag> sig;
            try
            {
                sig = propDef.DecodeSignature(decoder, genericContext: null);
            }
            catch (BadImageFormatException)
            {
                continue;
            }

            if (sig.ReturnType.TypeRef is null) continue;
            return true;
        }

        return false;
    }

    /// <summary>
    /// ADR-072 Decision 8: <c>GenericParam.Name</c>, verbatim, in declared order, for every bound,
    /// wrapper-eligible class (mirrors <see cref="CollectBoundHandleTypeNames"/>'s own eligibility:
    /// non-interface, non-static, non-value-type, non-ref-struct) with a non-zero generic arity.
    /// A generic STRUCT is deliberately excluded here: <c>CollectStructTypes</c> already marks it
    /// Unsupported ("generic struct ... not bridgeable in v1"), and generic structs stay deferred
    /// (ADR-072 Scope).
    /// </summary>
    private static Dictionary<string, IReadOnlyList<string>> CollectGenericClassTypeParameters(
        MetadataReader mr,
        Dictionary<string, List<TypeDefinitionHandle>> namespaceMap,
        HashSet<string> boundHandleTypeNames)
    {
        var result = new Dictionary<string, IReadOnlyList<string>>(StringComparer.Ordinal);

        foreach (var (ns, typeHandles) in namespaceMap)
        {
            foreach (var typeHandle in typeHandles)
            {
                var typeDef = mr.GetTypeDefinition(typeHandle);
                var typeName = mr.GetString(typeDef.Name);
                var fullName = string.IsNullOrEmpty(ns) ? typeName : $"{ns}.{typeName}";
                if (!boundHandleTypeNames.Contains(fullName)) continue;

                var genericParams = typeDef.GetGenericParameters();
                if (genericParams.Count == 0) continue;

                var names = new List<string>(genericParams.Count);
                foreach (var gpHandle in genericParams)
                {
                    var gp = mr.GetGenericParameter(gpHandle);
                    names.Add(mr.GetString(gp.Name));
                }

                result[fullName] = names;
            }
        }

        return result;
    }

    /// <summary>
    /// ADR-072 Decision 2: the reader's own instantiation-enumeration pass, over member SIGNATURES
    /// (not types, that's <see cref="CollectStructTypes"/>'s fixed point). Two phases, to avoid a
    /// circular dependency between "is this member bridgeable" and "is this instantiation bound":
    /// <list type="bullet">
    /// <item>Phase A (discovery): decode every public member signature of every included type,
    /// regardless of whether that member will separately survive the ordinary bridgeability filter
    /// (Phase A deliberately over-collects: an unused slot table is the cheap direction of the
    /// error). Any top-level return/parameter/property type that resolves to a
    /// <see cref="RirGenericInstanceType"/> is a shape: concrete (no <see cref="RirTypeParameterType"/>
    /// anywhere in its type arguments) becomes a Phase A candidate directly; one that still carries a
    /// placeholder for the ENCLOSING generic type's own parameter (only possible while decoding that
    /// type's own members, e.g. <c>Box&lt;T&gt;.Rewrap(): Box&lt;T&gt;</c>) is recorded as a "self
    /// shape" owned by that definition, awaiting Phase B.</item>
    /// <item>Phase B (closure): for every concrete candidate of definition D, substitute its type
    /// arguments into every self shape owned by D, producing new candidates; iterate to a fixed
    /// point. Termination is structural (Decision 6 forbids a nested generic instantiation as a type
    /// argument, so the vocabulary is finite and each round only adds), but a hard 8-round cap is
    /// enforced and a failure to converge throws rather than loops, per the repo's fail-fast
    /// convention.</item>
    /// </list>
    /// Inferred (not verified by an actual multi-round run): that an instantiation reached only via
    /// Phase B substitution is discoverable before the ordinary bridgeability filter runs. This
    /// pass runs entirely independently of, and before, that filter, which is what makes it true by
    /// construction here.
    /// </summary>
    private static Dictionary<string, List<RirInstantiation>> CollectGenericInstantiations(
        MetadataReader mr,
        Dictionary<string, List<TypeDefinitionHandle>> namespaceMap,
        HashSet<string> boundHandleTypeNames,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes,
        IReadOnlyDictionary<string, StructExtraction> structTypes,
        HashSet<string> boundInterfaceTypeNames,
        IReadOnlyDictionary<string, IReadOnlyList<string>> genericClassTypeParameters)
    {
        var candidates = new List<RirGenericInstanceType>();
        var selfShapesByOwner = new Dictionary<string, List<RirGenericInstanceType>>(StringComparer.Ordinal);

        void Record(string ownerFullName, RirGenericInstanceType shape)
        {
            if (NullabilityHelpers.ContainsTypeParameter(shape))
            {
                if (!selfShapesByOwner.TryGetValue(ownerFullName, out var shapes))
                {
                    shapes = new List<RirGenericInstanceType>();
                    selfShapesByOwner[ownerFullName] = shapes;
                }

                if (!shapes.Any(s => GenericInstanceEquals(s, shape))) shapes.Add(shape);
            }
            else if (!candidates.Any(c => GenericInstanceEquals(c, shape)))
            {
                candidates.Add(shape);
            }
        }

        void HarvestFromType(RirTypeRef? type, EntityHandle memberHandle, EntityHandle methodHandle,
            EntityHandle typeHandle, string ownerFullName)
        {
            if (type is null) return;
            var resolution = NullabilityHelpers.ResolveTree(mr, type, memberHandle, methodHandle, typeHandle);
            if (resolution.Type is RirGenericInstanceType shape) Record(ownerFullName, shape);
        }

        foreach (var (ns, typeHandles) in namespaceMap)
        {
            foreach (var typeHandle in typeHandles)
            {
                var typeDef = mr.GetTypeDefinition(typeHandle);
                var typeName = mr.GetString(typeDef.Name);
                var fullName = string.IsNullOrEmpty(ns) ? typeName : $"{ns}.{typeName}";
                genericClassTypeParameters.TryGetValue(fullName, out var declaringParams);

                foreach (var methodHandle in typeDef.GetMethods())
                {
                    var method = mr.GetMethodDefinition(methodHandle);
                    if ((method.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                        != System.Reflection.MethodAttributes.Public) continue;

                    var methodName = mr.GetString(method.Name);
                    bool isCtor = methodName == ".ctor";
                    bool isSpecialName = (method.Attributes & System.Reflection.MethodAttributes.SpecialName) != 0;
                    // Property accessors (get_X/set_X) are harvested via the property loop below,
                    // to decode each property's type exactly once.
                    if (isSpecialName && !isCtor) continue;

                    var decoder = new SignatureDecoder(
                        mr, boundHandleTypeNames, enumTypes, structTypes, boundInterfaceTypeNames, declaringParams);
                    MethodSignature<TypeRefOrDiag> sig;
                    try
                    {
                        sig = method.DecodeSignature(decoder, genericContext: null);
                    }
                    catch (BadImageFormatException)
                    {
                        continue;
                    }

                    var paramHandlesBySeq = MapParameterHandlesBySequenceNumber(mr, method);
                    for (int i = 0; i < sig.ParameterTypes.Length; i++)
                    {
                        int seq = i + 1;
                        var paramHandle = paramHandlesBySeq.TryGetValue(seq, out var ph) ? ph : default;
                        HarvestFromType(sig.ParameterTypes[i].TypeRef, paramHandle, methodHandle, typeHandle, fullName);
                    }

                    if (!isCtor)
                    {
                        var returnParamHandle = paramHandlesBySeq.TryGetValue(0, out var rph) ? rph : default;
                        HarvestFromType(sig.ReturnType.TypeRef, returnParamHandle, methodHandle, typeHandle, fullName);
                    }
                }

                foreach (var propHandle in typeDef.GetProperties())
                {
                    var propDef = mr.GetPropertyDefinition(propHandle);
                    var accessors = propDef.GetAccessors();
                    if (accessors.Getter.IsNil) continue;

                    var getterDef = mr.GetMethodDefinition(accessors.Getter);
                    if ((getterDef.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                        != System.Reflection.MethodAttributes.Public) continue;
                    if (getterDef.GetParameters().Count > 0) continue; // indexer

                    var decoder = new SignatureDecoder(
                        mr, boundHandleTypeNames, enumTypes, structTypes, boundInterfaceTypeNames, declaringParams);
                    MethodSignature<TypeRefOrDiag> sig;
                    try
                    {
                        sig = propDef.DecodeSignature(decoder, genericContext: null);
                    }
                    catch (BadImageFormatException)
                    {
                        continue;
                    }

                    HarvestFromType(sig.ReturnType.TypeRef, propHandle, methodHandle: default, typeHandle, fullName);
                }
            }
        }

        // Phase B: fixed point over the (small) set of concrete candidates and self shapes found
        // above. Structurally bounded (Decision 6), but fail loudly rather than loop if it isn't.
        int iteration = 0;
        bool grew = true;
        while (grew)
        {
            iteration++;
            if (iteration > 8)
            {
                throw new InvalidDataException(
                    "ADR-072 Decision 2: generic instantiation closure did not converge within 8 " +
                    "rounds. This should be structurally impossible (Decision 6 forbids a nested " +
                    "generic instantiation as a type argument, which is what bounds the candidate " +
                    "set), so this indicates a reader bug rather than a legitimately cyclic input.");
            }

            grew = false;
            foreach (var candidate in candidates.ToList())
            {
                var ownerFullName = string.IsNullOrEmpty(candidate.Namespace)
                    ? candidate.Name
                    : $"{candidate.Namespace}.{candidate.Name}";
                if (!selfShapesByOwner.TryGetValue(ownerFullName, out var shapes)) continue;

                foreach (var shape in shapes)
                {
                    var substitutedArgs = shape.TypeArguments
                        .Select(a => a is RirTypeParameterType tp ? candidate.TypeArguments[tp.Index] : a)
                        .ToList();
                    var substituted = new RirGenericInstanceType(
                        shape.Namespace, shape.Name, substitutedArgs, shape.Nullable);

                    if (NullabilityHelpers.ContainsTypeParameter(substituted))
                    {
                        // Defensive: every placeholder should have been resolved by the
                        // substitution above. Do not add a still-open shape as a candidate.
                        continue;
                    }

                    if (!candidates.Any(c => GenericInstanceEquals(c, substituted)))
                    {
                        candidates.Add(substituted);
                        grew = true;
                    }
                }
            }
        }

        var result = new Dictionary<string, List<RirInstantiation>>(StringComparer.Ordinal);
        foreach (var candidate in candidates)
        {
            var defFullName = string.IsNullOrEmpty(candidate.Namespace)
                ? candidate.Name
                : $"{candidate.Namespace}.{candidate.Name}";
            if (!result.TryGetValue(defFullName, out var list))
            {
                list = new List<RirInstantiation>();
                result[defFullName] = list;
            }

            list.Add(new RirInstantiation(candidate.TypeArguments));
        }

        return result;
    }

    /// <summary>Structural equality for two <see cref="RirGenericInstanceType"/> shapes, used to
    /// dedupe Phase A/B candidates and self shapes by value, since the RIR model classes are plain
    /// classes (not records) with no built-in value equality.</summary>
    private static bool GenericInstanceEquals(RirGenericInstanceType a, RirGenericInstanceType b)
    {
        if (a.Namespace != b.Namespace || a.Name != b.Name || a.Nullable != b.Nullable) return false;
        if (a.TypeArguments.Count != b.TypeArguments.Count) return false;
        for (int i = 0; i < a.TypeArguments.Count; i++)
        {
            if (!TypeRefEquals(a.TypeArguments[i], b.TypeArguments[i])) return false;
        }

        return true;
    }

    private static bool TypeRefEquals(RirTypeRef a, RirTypeRef b)
    {
        if (ReferenceEquals(a, b)) return true;
        return (a, b) switch
        {
            (RirVoidType, RirVoidType) => true,
            (RirStringType x, RirStringType y) => x.Nullable == y.Nullable,
            (RirPrimitiveType x, RirPrimitiveType y) => x.Name == y.Name,
            (RirObjectHandleType x, RirObjectHandleType y) =>
                x.Namespace == y.Namespace && x.Name == y.Name && x.Nullable == y.Nullable,
            (RirEnumType x, RirEnumType y) => x.Namespace == y.Namespace && x.Name == y.Name,
            (RirStructType x, RirStructType y) => x.Namespace == y.Namespace && x.Name == y.Name,
            (RirInterfaceType x, RirInterfaceType y) =>
                x.Namespace == y.Namespace && x.Name == y.Name && x.Nullable == y.Nullable,
            (RirTypeParameterType x, RirTypeParameterType y) => x.Index == y.Index && x.Name == y.Name,
            (RirGenericInstanceType x, RirGenericInstanceType y) => GenericInstanceEquals(x, y),
            _ => false,
        };
    }

    // Reverse enum v1 is intentionally narrow: only public, top-level default-int enums with
    // unique contiguous values 0..N-1. Everything else remains outside the bridgeable subset and
    // is reported as an ADR-043-style diagnostic rather than being silently treated as a class.
    private static Dictionary<string, EnumExtraction> CollectEnumTypes(
        MetadataReader mr,
        Dictionary<string, List<TypeDefinitionHandle>> namespaceMap)
    {
        var result = new Dictionary<string, EnumExtraction>(StringComparer.Ordinal);

        foreach (var (ns, typeHandles) in namespaceMap)
        {
            foreach (var typeHandle in typeHandles)
            {
                var typeDef = mr.GetTypeDefinition(typeHandle);
                if (!MetadataHelpers.IsEnum(mr, typeDef)) continue;

                var name = mr.GetString(typeDef.Name);
                var fullName = string.IsNullOrEmpty(ns) ? name : $"{ns}.{name}";
                result[fullName] = ExtractEnum(mr, typeDef, name);
            }
        }

        return result;
    }

    private static EnumExtraction ExtractEnum(MetadataReader mr, TypeDefinition typeDef, string name)
    {
        bool isFlags = typeDef.GetCustomAttributes().Any(handle =>
            MetadataHelpers.GetCustomAttributeTypeName(mr, mr.GetCustomAttribute(handle))
                == "System.FlagsAttribute");
        if (isFlags)
            return EnumExtraction.Unsupported("[Flags] enums are not supported by the ordinal enum bridge");

        FieldDefinition? underlyingField = null;
        var entries = new List<RirEnumEntry>();

        foreach (var handle in typeDef.GetFields())
        {
            var field = mr.GetFieldDefinition(handle);
            var fieldName = mr.GetString(field.Name);
            if (fieldName == "value__")
            {
                underlyingField = field;
                continue;
            }

            if ((field.Attributes & System.Reflection.FieldAttributes.Literal) == 0)
                return EnumExtraction.Unsupported($"enum member `{fieldName}` is not a literal");
            if (field.GetDefaultValue().IsNil)
                return EnumExtraction.Unsupported($"enum member `{fieldName}` has no constant value");

            var constant = mr.GetConstant(field.GetDefaultValue());
            if (constant.TypeCode != ConstantTypeCode.Int32)
                return EnumExtraction.Unsupported("enum underlying type must be the default `int`");

            var ordinal = mr.GetBlobReader(constant.Value).ReadInt32();
            entries.Add(new RirEnumEntry(fieldName, ordinal));
        }

        if (underlyingField is null)
            return EnumExtraction.Unsupported("enum has no underlying value__ field");

        try
        {
            var underlying = underlyingField.Value.DecodeSignature(new SignatureDecoder(mr), genericContext: null);
            if (underlying.TypeRef is not RirPrimitiveType { Name: "int" })
                return EnumExtraction.Unsupported("enum underlying type must be the default `int`");
        }
        catch (BadImageFormatException)
        {
            return EnumExtraction.Unsupported("enum underlying type could not be decoded");
        }

        // Validate the SET of values, not their positions: metadata yields fields in declaration
        // order, so `enum Priority { High = 2, Low = 0, Medium = 1 }` is a perfectly supported
        // enum whose fields simply arrive out of order. N distinct values, each within [0, N-1],
        // is exactly "unique and contiguous from 0 through N-1"; negatives, gaps and duplicates
        // all still fail this test.
        var ordinals = new HashSet<int>();
        foreach (var entry in entries)
        {
            var isInRange = entry.Ordinal >= 0 && entry.Ordinal < entries.Count;
            if (!isInRange || !ordinals.Add(entry.Ordinal))
            {
                return EnumExtraction.Unsupported(
                    "enum values must be unique and contiguous from 0 through N-1");
            }
        }

        // The Kotlin generator emits entries in list order and marshals by Kotlin `.ordinal`, so
        // the list must be in ordinal order or the two sides of the ABI address different entries.
        entries.Sort((left, right) => left.Ordinal.CompareTo(right.Ordinal));

        return EnumExtraction.Supported(new RirEnum(name, entries));
    }

    // ADR-056 Decision 3a: every public, top-level, non-enum value type is a struct candidate.
    // This collects ALL of them — including the ones that fail the bridgeable-shape rules — so
    // ProcessType can redirect every one of them away from the class fall-through (the verified
    // Constraint 3 bug: today every struct shape is emitted as `RirClass`). Ref structs and
    // generic structs are collected here too (and marked Unsupported) for the same reason, even
    // though a *reference* to one from another member's signature is separately diagnosed earlier
    // by SignatureDecoder (`SKIPPED_REF_STRUCT`, `SKIPPED_OPEN_GENERIC`).
    private static Dictionary<string, StructExtraction> CollectStructTypes(
        MetadataReader mr,
        Dictionary<string, List<TypeDefinitionHandle>> namespaceMap,
        HashSet<string> boundHandleTypeNames,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes)
    {
        var candidates = new List<(string FullName, TypeDefinitionHandle Handle, TypeDefinition TypeDef, string Name)>();
        foreach (var (ns, typeHandles) in namespaceMap)
        {
            foreach (var typeHandle in typeHandles)
            {
                var typeDef = mr.GetTypeDefinition(typeHandle);
                if (!MetadataHelpers.IsValueType(mr, typeDef)) continue;
                if (MetadataHelpers.IsEnum(mr, typeDef)) continue;

                var name = mr.GetString(typeDef.Name);
                var fullName = string.IsNullOrEmpty(ns) ? name : $"{ns}.{name}";
                candidates.Add((fullName, typeHandle, typeDef, name));
            }
        }

        // ADR-059 Decision 6a: a struct's bridgeability can depend on a component that is itself a
        // struct, so classification is a mutual, not a one-shot, computation. The reader never loads
        // a type (it reads ECMA-335 metadata directly), so it does NOT inherit C#'s CS0523 cycle
        // protection the way `csc` does — a recursive "resolve this struct, which resolves its
        // component, which resolves..." classifier could loop or stack-overflow on a hostile,
        // non-Roslyn-produced input. Iterate to a FIXED POINT instead (rejected: 6b, memoized
        // recursion with an in-progress set — more code, and its failure mode is a stack overflow
        // instead of a wrong answer).
        //
        // Every candidate starts as an Unsupported placeholder so `SignatureDecoder` always finds a
        // `_structTypes` entry for a struct-typed component reference, even before that candidate has
        // been classified — the fallback taken when no entry exists at all is "not a bridgeable bound
        // class", which is the exact misleading message this feature fixes (Constraint 1). Each pass
        // re-attempts EVERY candidate against the previous pass's map. Termination is keyed ONLY on
        // whether the SUPPORTED count grew, not on whether an unsupported candidate's reason text
        // changed: a genuinely cyclic input (which real C# cannot produce, but which this reader must
        // not crash or loop forever on) would otherwise have its wrapped reason string grow one nested
        // "is not bridgeable: ..." layer deeper every pass, forever. Keying on supported-count growth
        // instead means such a candidate simply never joins the supported set, and the loop still
        // terminates in at most `candidates.Count + 1` passes — bounded by construction, not by
        // trusting the input to be acyclic (Constraint 2's fourth point).
        var current = new Dictionary<string, StructExtraction>(StringComparer.Ordinal);
        foreach (var candidate in candidates)
            current[candidate.FullName] = StructExtraction.Unsupported(
                "struct classification has not run yet");

        int previousSupportedCount = -1;
        while (true)
        {
            var next = new Dictionary<string, StructExtraction>(StringComparer.Ordinal);
            foreach (var (fullName, handle, typeDef, name) in candidates)
                next[fullName] = ExtractStruct(mr, handle, typeDef, name, enumTypes, current);

            int supportedCount = next.Count(kv => kv.Value.Struct is not null);
            current = next;
            if (supportedCount == previousSupportedCount) break;
            previousSupportedCount = supportedCount;
        }

        var result = current;

        // Alternate constructors can reference another supported struct, so map them only after
        // the first pass has established every struct's component model.
        foreach (var (fullName, extraction) in result.ToList())
        {
            if (extraction.Struct is null) continue;

            var typeDef = mr.GetTypeDefinition(extraction.TypeHandle);
            var name = mr.GetString(typeDef.Name);
            var constructors = new List<RirConstructor>();
            var diagnostics = new List<RirDiagnostic>();

            if (extraction.Struct.Shape == RirStructShape.Initializer)
            {
                // ADR-058 Decision 4a: a Shape B struct has no state constructor by definition, so
                // EVERY public constructor candidate would otherwise become an ADR-057 "alternate"
                // constructor whose Kotlin signature can collide with the generated data class's
                // own primary constructor. Bind none; diagnose each instead.
                foreach (var handle in extraction.ConstructorHandles)
                {
                    diagnostics.Add(new RirDiagnostic(
                        kind: "SKIPPED_UNSUPPORTED_STRUCT",
                        typeName: name,
                        memberName: ".ctor",
                        memberSignature: BuildSignatureString(mr, mr.GetMethodDefinition(handle), ".ctor"),
                        reason: "constructor on a struct with no state constructor; alternate " +
                            "constructors on Shape B structs are deferred",
                        hint: "Shape B structs are reconstructed with an object initializer; expose " +
                            "validation or derivation logic as a separate static factory method " +
                            "instead."));
                }
            }
            else
            {
                foreach (var handle in extraction.ConstructorHandles)
                {
                    var (ctor, diagnostic, obliviousDiagnostic) = TryMapConstructor(
                        mr, extraction.TypeHandle, handle, name, boundHandleTypeNames, enumTypes,
                        result, isState: handle == extraction.StateConstructor);
                    if (ctor is not null)
                    {
                        constructors.Add(ctor);
                        if (obliviousDiagnostic is not null) diagnostics.Add(obliviousDiagnostic);
                    }
                    else if (diagnostic is not null)
                        diagnostics.Add(diagnostic);
                }
            }

            // ADR-056 deferred: methods + computed properties on the struct itself.
            var methods = new List<RirMethod>();
            var methodGroups = new Dictionary<string, List<MethodDefinitionHandle>>(StringComparer.Ordinal);
            foreach (var handle in typeDef.GetMethods())
            {
                var method = mr.GetMethodDefinition(handle);
                if ((method.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                    != System.Reflection.MethodAttributes.Public) continue;
                // SpecialName: .ctor/.cctor, get_/set_ accessors, op_* operators — all skipped.
                if ((method.Attributes & System.Reflection.MethodAttributes.SpecialName) != 0) continue;

                var methodName = mr.GetString(method.Name);
                // Object / record boilerplate never crosses for a value type.
                if (methodName is "Equals" or "GetHashCode" or "ToString" or "Deconstruct") continue;

                if (!methodGroups.TryGetValue(methodName, out var group))
                {
                    group = new List<MethodDefinitionHandle>();
                    methodGroups[methodName] = group;
                }
                group.Add(handle);
            }

            foreach (var group in methodGroups.Values)
            {
                foreach (var methodHandle in group)
                {
                    var methodDef = mr.GetMethodDefinition(methodHandle);
                    var (rirMethod, methodDiagnostic, obliviousDiagnostic) = TryMapMethod(
                        mr, extraction.TypeHandle, methodHandle, methodDef, name, isInterface: false,
                        boundHandleTypeNames, enumTypes, result);
                    if (rirMethod is not null)
                    {
                        // Void-returning instance methods are out of reconstruct-on-call scope.
                        bool isVoidInstance = !rirMethod.IsStatic
                            && rirMethod.ReturnType is RirVoidType;
                        if (!isVoidInstance)
                        {
                            methods.Add(rirMethod);
                            if (obliviousDiagnostic is not null) diagnostics.Add(obliviousDiagnostic);
                        }
                    }
                    else if (methodDiagnostic is not null)
                        diagnostics.Add(methodDiagnostic);
                }
            }

            var componentReadNames = new HashSet<string>(
                extraction.Struct.Components.Select(c => c.ReadName),
                StringComparer.OrdinalIgnoreCase);
            var properties = new List<RirProperty>();
            foreach (var handle in typeDef.GetProperties())
            {
                var propDef = mr.GetPropertyDefinition(handle);
                var propName = mr.GetString(propDef.Name);
                // Component auto-properties are already primary-ctor vals on the Kotlin data class.
                if (componentReadNames.Contains(propName)) continue;

                var accessors = propDef.GetAccessors();
                if (accessors.Getter.IsNil) continue;

                var getterDef = mr.GetMethodDefinition(accessors.Getter);
                if ((getterDef.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                    != System.Reflection.MethodAttributes.Public) continue;

                // Setters are out of scope for struct computed properties.
                bool isReadOnly = accessors.Setter.IsNil
                    || (mr.GetMethodDefinition(accessors.Setter).Attributes
                        & System.Reflection.MethodAttributes.MemberAccessMask)
                        != System.Reflection.MethodAttributes.Public;
                if (!isReadOnly) continue;

                bool propIsStatic =
                    (getterDef.Attributes & System.Reflection.MethodAttributes.Static) != 0;
                // Static computed properties on structs are not in the current fixture/bind set.
                if (propIsStatic) continue;

                var (propTypeRef, propDiagnostic) = TryDecodePropertyType(
                    mr, propDef, propName, name, boundHandleTypeNames, enumTypes, result);
                if (propTypeRef is not null)
                {
                    var resolution = NullabilityHelpers.ResolveTree(
                        mr, propTypeRef, handle, methodHandle: default, extraction.TypeHandle);
                    if (resolution.Diagnostic is not null)
                    {
                        diagnostics.Add(new RirDiagnostic(
                            kind: resolution.Diagnostic.Kind,
                            typeName: name,
                            memberName: propName,
                            memberSignature: propName,
                            reason: resolution.Diagnostic.Reason,
                            hint: resolution.Diagnostic.Hint));
                    }
                    else
                    {
                        var finalPropTypeRef = resolution.Type!;
                        if (resolution.Oblivious)
                        {
                            diagnostics.Add(new RirDiagnostic(
                                kind: "INFO_OBLIVIOUS_NULLABILITY",
                                typeName: name,
                                memberName: propName,
                                memberSignature: propName,
                                reason: "no NullableAttribute/NullableContextAttribute resolves this " +
                                    "property's nullability anywhere in the member -> type fallback chain " +
                                    "— the binding assumes non-null.",
                                hint: "Compile the declaring type inside a `#nullable enable` region to " +
                                    "make its null-safety explicit."));
                        }
                        properties.Add(new RirProperty(propName, finalPropTypeRef, isReadOnly: true, propIsStatic));
                    }
                }
                else if (propDiagnostic is not null)
                    diagnostics.Add(propDiagnostic);
            }

            ValidateManagedSignatures(
                name,
                methods.Select(m => m.ManagedSignature)
                    .Concat(constructors.Select(c => c.ManagedSignature)));
            result[fullName] = extraction with
            {
                Struct = new RirStruct(
                    name, extraction.Struct.Components, extraction.Struct.Shape, constructors, methods, properties),
                Diagnostics = diagnostics,
            };
        }

        return result;
    }

    /// <summary>
    /// Applies ADR-057's amended Shape A rules: exactly one public instance constructor must cover
    /// stored state under ADR-056's component matching rules. Every other independently bridgeable
    /// constructor is retained as an alternate constructor.
    /// </summary>
    private static StructExtraction ExtractStruct(
        MetadataReader mr,
        TypeDefinitionHandle typeHandle,
        TypeDefinition typeDef,
        string name,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes,
        IReadOnlyDictionary<string, StructExtraction> structTypesSoFar)
    {
        if (typeDef.GetGenericParameters().Count > 0)
            return StructExtraction.Unsupported(
                "generic struct: open/closed generic structs are not bridgeable in v1");

        if (MetadataHelpers.IsRefStructType(mr, typeDef))
            return StructExtraction.Unsupported(
                "ref struct: stack-only (IsByRefLike) and cannot cross the C ABI (ADR-043)");

        var ctorCandidates = new List<MethodDefinitionHandle>();
        foreach (var handle in typeDef.GetMethods())
        {
            var method = mr.GetMethodDefinition(handle);
            if ((method.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                != System.Reflection.MethodAttributes.Public) continue;
            if ((method.Attributes & System.Reflection.MethodAttributes.Static) != 0) continue;
            if (mr.GetString(method.Name) != ".ctor") continue;
            ctorCandidates.Add(handle);
        }

        // ADR-059 Decision 6c: if Shape A is attempted and fails, and Shape B (below) ALSO fails,
        // the final reason must carry BOTH attempts — discarding the Shape A reason is what made
        // `Card`'s regression (Constraint 1) report a misleading Shape B rule for a Shape A failure.
        string? shapeAReason = null;

        // ---- Shape A: try first (ADR-056 Decision 3a, amended by ADR-058 Decision 1a to also
        // match a public instance FIELD, not just a property). ----
        if (ctorCandidates.Count > 0)
        {
            var candidates = ctorCandidates.Select(handle =>
            {
                var (components, reason) = TryExtractStructComponents(
                    mr, typeDef, handle, enumTypes, structTypesSoFar);
                return (Handle: handle, Components: components, Reason: reason);
            }).ToList();
            var stateCandidates = candidates.Where(candidate => candidate.Components is not null).ToList();

            if (stateCandidates.Count == 1)
            {
                var state = stateCandidates[0];
                return StructExtraction.Supported(
                    new RirStruct(name, state.Components!, RirStructShape.Constructor),
                    typeHandle, state.Handle, ctorCandidates);
            }

            if (stateCandidates.Count > 1)
            {
                // Ambiguous: MORE than one ctor covers state. ADR-058 rule 2 ("no ctor satisfies
                // the Shape A rules") does not hold here — some ctor DOES satisfy them, just not
                // uniquely — so this does not fall through to Shape B.
                return StructExtraction.Unsupported(
                    $"{stateCandidates.Count} public constructors cover all stored state, so the state " +
                    "constructor is ambiguous");
            }

            // stateCandidates.Count == 0: no constructor covers state. Falls through to Shape B,
            // but keep a representative Shape A reason in case Shape B fails too.
            shapeAReason = candidates.Count == 1
                ? candidates[0].Reason
                : string.Join(" / ", candidates.Select((c, i) => $"constructor {i + 1}: {c.Reason}"));
        }

        // ---- Shape B (ADR-058): no public instance constructor satisfies Shape A. ----
        var (shapeBComponents, shapeBReason) = TryExtractShapeBComponents(
            mr, typeDef, enumTypes, structTypesSoFar);
        if (shapeBComponents is not null)
        {
            return StructExtraction.Supported(
                new RirStruct(name, shapeBComponents, RirStructShape.Initializer),
                typeHandle, stateConstructor: default, ctorCandidates);
        }

        // ---- Neither shape applies. ----
        var reason = shapeAReason is null
            ? shapeBReason!
            : $"Shape A: {shapeAReason}; Shape B: {shapeBReason}";
        return StructExtraction.Unsupported(reason);
    }

    /// <summary>
    /// ADR-058 Decision 2a/3a: a struct with no state constructor is Shape B iff every non-static
    /// field is COVERED — either a settable public field, or a <c>[CompilerGenerated]</c>
    /// <c>&lt;X&gt;k__BackingField</c> whose property <c>X</c> is public, non-static, and has a
    /// public getter AND a public setter (<c>set</c> OR <c>init</c> — both are simply "settable"
    /// here, because reconstruction is an object initializer, which is exactly the context an
    /// <c>init</c> accessor is callable in, including across assembly boundaries — Constraint 2).
    /// Structural, not count-based (Decision 2a rejects "N components == N fields": it is right by
    /// coincidence and is fooled by a manual property whose setter silently discards the value).
    /// Component order is <c>GetFields()</c> order — verified to equal C# declaration order and to
    /// interleave real fields with backing fields correctly (Constraint 1.2) — so a public field's
    /// own row and an auto-property's backing-field row are visited in exactly the order this loop
    /// needs, with no separate ordering step.
    /// </summary>
    private static (IReadOnlyList<RirStructComponent>? Components, string? Reason)
        TryExtractShapeBComponents(
            MetadataReader mr,
            TypeDefinition typeDef,
            IReadOnlyDictionary<string, EnumExtraction> enumTypes,
            IReadOnlyDictionary<string, StructExtraction> structTypesSoFar)
    {
        // Same component-type decoder Shape A uses: empty bound-handle set (a class-typed component
        // is never in the v1 vocabulary — ADR-056 Scope, unchanged), but WITH the struct map so far
        // (ADR-059 Decision 6a/4a): a struct-typed field/property component resolves to
        // `RirStructType` once the struct it references has itself been classified as supported by
        // the fixed point in `CollectStructTypes`.
        var componentDecoder = new SignatureDecoder(mr, boundHandleTypeNames: null, enumTypes, structTypesSoFar);

        // Pass 1: which property names are backed by a REAL auto-property backing field (used only
        // to phrase a better diagnostic below — never to decide pass/fail, per Constraint 1.6:
        // metadata cannot prove that a hand-written private field is what a manual property's
        // setter writes).
        var autoBackedProperties = new HashSet<string>(StringComparer.Ordinal);
        foreach (var fieldHandle in typeDef.GetFields())
        {
            var field = mr.GetFieldDefinition(fieldHandle);
            if ((field.Attributes & System.Reflection.FieldAttributes.Static) != 0) continue;

            var fieldName = mr.GetString(field.Name);
            if (MetadataHelpers.IsCompilerGenerated(mr, field)
                && TryGetBackingFieldPropertyName(fieldName, out var backedName))
                autoBackedProperties.Add(backedName);
        }

        // Pass 2: every public, non-static, readable property, with whether it has a public setter
        // too, and its decoded type — used to resolve a backing field to its property (rule 3's
        // second bullet) and to tell "auto-property with no public setter" apart from "manual
        // settable property" for diagnostics.
        var settableProperties = new Dictionary<string, (bool PublicSetter, TypeRefOrDiag Type)>(
            StringComparer.Ordinal);
        foreach (var propHandle in typeDef.GetProperties())
        {
            var propDef = mr.GetPropertyDefinition(propHandle);
            var accessors = propDef.GetAccessors();
            if (accessors.Getter.IsNil) continue;

            var getterDef = mr.GetMethodDefinition(accessors.Getter);
            if ((getterDef.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                != System.Reflection.MethodAttributes.Public) continue;
            if ((getterDef.Attributes & System.Reflection.MethodAttributes.Static) != 0) continue;

            bool publicSetter = !accessors.Setter.IsNil
                && (mr.GetMethodDefinition(accessors.Setter).Attributes
                    & System.Reflection.MethodAttributes.MemberAccessMask)
                    == System.Reflection.MethodAttributes.Public;

            TypeRefOrDiag propType;
            try
            {
                propType = propDef.DecodeSignature(componentDecoder, genericContext: null).ReturnType;
            }
            catch (BadImageFormatException)
            {
                continue;
            }

            settableProperties[mr.GetString(propDef.Name)] = (publicSetter, propType);
        }

        // A settable property with NO auto-property backing field anywhere in the type is a manual
        // (hand-written) property — this is what makes `Manual` (settable, but a real field the
        // reader cannot attribute to it) unbindable, and is the negative a count-based coverage
        // check gets wrong.
        var manualSettableProperties = settableProperties
            .Where(kv => kv.Value.PublicSetter && !autoBackedProperties.Contains(kv.Key))
            .Select(kv => kv.Key)
            .ToList();

        // Pass 3: the real coverage check, one component per covered field, in FieldDef order.
        var components = new List<RirStructComponent>();

        foreach (var fieldHandle in typeDef.GetFields())
        {
            var field = mr.GetFieldDefinition(fieldHandle);
            if ((field.Attributes & System.Reflection.FieldAttributes.Static) != 0)
                continue; // excludes both `const` and `static readonly` (Constraint 1.3).

            var fieldName = mr.GetString(field.Name);
            bool isPublic = (field.Attributes & System.Reflection.FieldAttributes.FieldAccessMask)
                == System.Reflection.FieldAttributes.Public;
            bool isInitOnly = (field.Attributes & System.Reflection.FieldAttributes.InitOnly) != 0;

            if (isPublic && !isInitOnly)
            {
                TypeRefOrDiag fieldType;
                try
                {
                    fieldType = field.DecodeSignature(componentDecoder, genericContext: null);
                }
                catch (BadImageFormatException)
                {
                    return (null, $"public field `{fieldName}`'s type could not be decoded");
                }

                if (fieldType.TypeRef is null)
                {
                    // ADR-059 Decision 6c: name the component PATH (`field \`Collar\`: ...`), not
                    // just the leaf reason — the verified `Nest` regression (Constraint 1) is a
                    // struct-typed field reported as "not a bridgeable bound class" with no mention
                    // of which field, which nobody can act on.
                    var reason = fieldType.Diagnostic?.Reason
                        ?? $"component type `{fieldType.RawTypeName}` is not bridgeable";
                    return (null, $"field `{fieldName}`: {reason}");
                }

                components.Add(new RirStructComponent(ToLowerCamel(fieldName), fieldName, fieldType.TypeRef));
                continue;
            }

            if (isPublic) // isInitOnly: a public `readonly` field.
                return (null,
                    $"public field `{fieldName}` is readonly and cannot be set by an object initializer");

            // A private field. Covered only if it is a [CompilerGenerated] <X>k__BackingField whose
            // property X is public, non-static, and settable (`set` or `init`).
            if (MetadataHelpers.IsCompilerGenerated(mr, field)
                && TryGetBackingFieldPropertyName(fieldName, out var propName)
                && settableProperties.TryGetValue(propName, out var prop))
            {
                if (!prop.PublicSetter)
                    return (null,
                        $"auto-property `{propName}` has no public setter and there is no constructor " +
                        "to set it");

                if (prop.Type.TypeRef is null)
                {
                    // ADR-059 Decision 6c: name the component PATH, same as the field branch above.
                    var reason = prop.Type.Diagnostic?.Reason
                        ?? $"component type `{prop.Type.RawTypeName}` is not bridgeable";
                    return (null, $"property `{propName}`: {reason}");
                }

                components.Add(new RirStructComponent(ToLowerCamel(propName), propName, prop.Type.TypeRef));
                continue;
            }

            // Uncovered stored state. Prefer naming a manual settable property when the struct has
            // one in scope — almost certainly what a reader hit — over the generic field-centric
            // message (Constraint 1.6: metadata cannot prove the field IS that property's store, so
            // this is a diagnostic-quality choice only; the struct is skipped either way).
            if (manualSettableProperties.Count > 0)
            {
                return (null,
                    $"property `{manualSettableProperties[0]}` is settable but is not an auto-property " +
                    "(no compiler-generated backing field), so the struct's stored state cannot be " +
                    "proven covered");
            }

            return (null,
                $"field `{fieldName}` is private and no public component covers it: state would be " +
                "silently dropped");
        }

        if (components.Count == 0)
            return (null, "struct has no settable public state: zero components");

        return (components, null);
    }

    /// <summary>
    /// Roslyn's long-standing (but ECMA-335-unguaranteed — ADR-058 "Inferred") backing-field naming
    /// convention: an auto-property named <c>X</c> gets a private field named
    /// <c>&lt;X&gt;k__BackingField</c>. Combined with <see cref="MetadataHelpers.IsCompilerGenerated"/>,
    /// this is how a field is attributed to the property it backs. If this convention ever changes,
    /// the design fails CLOSED: an unattributable private field is uncovered stored state, so the
    /// struct is skipped with a diagnostic rather than silently bound with a dropped component.
    /// </summary>
    private static bool TryGetBackingFieldPropertyName(string fieldName, out string propertyName)
    {
        if (fieldName.Length > 1
            && fieldName[0] == '<'
            && fieldName.EndsWith("k__BackingField", StringComparison.Ordinal))
        {
            int close = fieldName.IndexOf('>');
            if (close > 1)
            {
                propertyName = fieldName.Substring(1, close - 1);
                return true;
            }
        }

        propertyName = "";
        return false;
    }

    /// <summary>
    /// ADR-058: <c>RirStructComponent.Name</c> is the lower-camel form of the C# member used to
    /// read it back (<c>Girth</c> -&gt; <c>girth</c>, <c>IsLoud</c> -&gt; <c>isLoud</c>) — the
    /// READER does this so the two generator sites that render <c>c.name</c> (one already
    /// camel-cases it, one does not) agree, rather than each generator having to know this rule.
    /// </summary>
    private static string ToLowerCamel(string name) =>
        name.Length == 0 ? name : char.ToLowerInvariant(name[0]) + name.Substring(1);

    private static (IReadOnlyList<RirStructComponent>? Components, string? Reason)
        TryExtractStructComponents(
            MetadataReader mr,
            TypeDefinition typeDef,
            MethodDefinitionHandle ctorHandle,
            IReadOnlyDictionary<string, EnumExtraction> enumTypes,
            IReadOnlyDictionary<string, StructExtraction> structTypesSoFar)
    {
        var ctorDef = mr.GetMethodDefinition(ctorHandle);

        // Component-type decoding deliberately passes an EMPTY bound-handle set: a class-typed
        // component is never in the v1 vocabulary (ADR-056 Scope, still deferred — a handle
        // component would be a leaf on the wire, but its close()/Cleaner semantics are still wrong
        // for a value type; unchanged by ADR-059). A struct-typed component, however, now resolves
        // via `structTypesSoFar`: ADR-059 Decision 4a/6a — the fixed point in `CollectStructTypes`
        // grows this map pass by pass, so a struct-typed constructor parameter or property resolves
        // to `RirStructType` once the struct it references has itself been classified as supported,
        // and reports a path-naming diagnostic (Decision 6c) otherwise.
        var componentDecoder = new SignatureDecoder(mr, boundHandleTypeNames: null, enumTypes, structTypesSoFar);

        MethodSignature<TypeRefOrDiag> ctorSig;
        try
        {
            ctorSig = ctorDef.DecodeSignature(componentDecoder, genericContext: null);
        }
        catch (BadImageFormatException)
        {
            return (null, "constructor signature could not be decoded");
        }

        if (ctorSig.ParameterTypes.Length == 0)
            return (null, "public constructor has no parameters: zero components");

        int instanceFieldCount = typeDef.GetFields().Count(fieldHandle =>
            (mr.GetFieldDefinition(fieldHandle).Attributes & System.Reflection.FieldAttributes.Static) == 0);

        if (instanceFieldCount != ctorSig.ParameterTypes.Length)
            return (null,
                $"struct has {instanceFieldCount} stored instance field(s) but its constructor " +
                $"takes {ctorSig.ParameterTypes.Length} parameter(s), so state would be silently dropped");

        // Public, readable, non-static instance properties OR public instance fields, keyed
        // case-insensitively (Constraint 4: ctor parameter `x` vs. property `X`; ADR-058 Decision
        // 1a widens rule 3 to also match a public instance FIELD, so an ordinary
        // `struct S { public int A; public S(int a) { A = a; } }` binds as Shape A instead of
        // falling through to Shape B and colliding with the generated primary constructor as an
        // ADR-057 alternate).
        var candidatesByName = new Dictionary<string, (TypeRefOrDiag Decoded, string ReadName)>(
            StringComparer.OrdinalIgnoreCase);

        foreach (var propHandle in typeDef.GetProperties())
        {
            var propDef = mr.GetPropertyDefinition(propHandle);
            var accessors = propDef.GetAccessors();
            if (accessors.Getter.IsNil) continue;

            var getterDef = mr.GetMethodDefinition(accessors.Getter);
            if ((getterDef.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                != System.Reflection.MethodAttributes.Public) continue;
            if ((getterDef.Attributes & System.Reflection.MethodAttributes.Static) != 0) continue;

            TypeRefOrDiag propType;
            try
            {
                propType = propDef.DecodeSignature(componentDecoder, genericContext: null).ReturnType;
            }
            catch (BadImageFormatException)
            {
                continue;
            }

            var propName = mr.GetString(propDef.Name);
            candidatesByName[propName] = (propType, propName);
        }

        foreach (var fieldHandle in typeDef.GetFields())
        {
            var field = mr.GetFieldDefinition(fieldHandle);
            if ((field.Attributes & System.Reflection.FieldAttributes.Static) != 0) continue;
            if ((field.Attributes & System.Reflection.FieldAttributes.FieldAccessMask)
                != System.Reflection.FieldAttributes.Public) continue;

            TypeRefOrDiag fieldType;
            try
            {
                fieldType = field.DecodeSignature(componentDecoder, genericContext: null);
            }
            catch (BadImageFormatException)
            {
                continue;
            }

            var fieldName = mr.GetString(field.Name);
            // A property with the same name (case-insensitive) wins if both exist; C# never
            // actually allows a field and a property with identical names in the same type anyway.
            if (!candidatesByName.ContainsKey(fieldName))
                candidatesByName[fieldName] = (fieldType, fieldName);
        }

        var paramHandlesBySeq = MapParameterHandlesBySequenceNumber(mr, ctorDef);
        var components = new List<RirStructComponent>();

        for (int i = 0; i < ctorSig.ParameterTypes.Length; i++)
        {
            int seq = i + 1;
            string paramName = "arg" + i;
            if (paramHandlesBySeq.TryGetValue(seq, out var ph))
            {
                var pn = mr.GetString(mr.GetParameter(ph).Name);
                if (!string.IsNullOrEmpty(pn)) paramName = pn;
            }

            if (!candidatesByName.TryGetValue(paramName, out var match))
                return (null,
                    $"constructor parameter `{paramName}` has no matching public readable property " +
                    "or public instance field");

            var (propDecoded, readName) = match;
            if (propDecoded.TypeRef is null)
            {
                var reason = propDecoded.Diagnostic?.Reason
                    ?? $"component type `{propDecoded.RawTypeName}` is not bridgeable";
                return (null, $"property `{readName}`: {reason}");
            }

            var ctorParamDecoded = ctorSig.ParameterTypes[i];
            if (ctorParamDecoded.TypeRef is null)
            {
                var reason = ctorParamDecoded.Diagnostic?.Reason
                    ?? $"component type `{ctorParamDecoded.RawTypeName}` is not bridgeable";
                return (null, $"constructor parameter `{paramName}`: {reason}");
            }

            if (!TypeRefsStructurallyEqual(ctorParamDecoded.TypeRef, propDecoded.TypeRef))
                return (null,
                    $"constructor parameter `{paramName}` and property `{readName}` have different types");

            components.Add(new RirStructComponent(paramName, readName, ctorParamDecoded.TypeRef));
        }

        return (components, null);
    }

    private static bool TypeRefsStructurallyEqual(RirTypeRef a, RirTypeRef b) => (a, b) switch
    {
        (RirPrimitiveType pa, RirPrimitiveType pb) => pa.Name == pb.Name,
        (RirStringType, RirStringType) => true,
        (RirEnumType ea, RirEnumType eb) => ea.Namespace == eb.Namespace && ea.Name == eb.Name,
        // ADR-059: a struct-typed constructor parameter/property pair (e.g. Litter's `mother`
        // parameter vs. its `Mother` property, both `Test.Structs.Profile`) must match here too,
        // or every nesting struct's Shape A ctor-vs-property check fails closed before nesting is
        // even attempted — a pre-existing gap this feature's fixture is the first to reach, since no
        // struct-typed component existed before ADR-059.
        (RirStructType sa, RirStructType sb) => sa.Namespace == sb.Namespace && sa.Name == sb.Name,
        _ => false,
    };

    private static (RirType? Type, IEnumerable<RirDiagnostic> Diagnostics) ProcessType(
        MetadataReader mr,
        TypeDefinitionHandle typeHandle,
        TypeDefinition typeDef,
        HashSet<string> boundHandleTypeNames,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes,
        IReadOnlyDictionary<string, StructExtraction> structTypes,
        HashSet<string>? boundInterfaceTypeNames = null,
        IReadOnlyDictionary<string, IReadOnlyList<string>>? genericClassTypeParameters = null,
        IReadOnlyDictionary<string, List<RirInstantiation>>? instantiationsByDefinition = null)
    {
        boundInterfaceTypeNames ??= new HashSet<string>(StringComparer.Ordinal);
        genericClassTypeParameters ??= new Dictionary<string, IReadOnlyList<string>>(StringComparer.Ordinal);
        instantiationsByDefinition ??= new Dictionary<string, List<RirInstantiation>>(StringComparer.Ordinal);
        var typeName = mr.GetString(typeDef.Name);
        var ns = mr.GetString(typeDef.Namespace);
        var fullName = string.IsNullOrEmpty(ns) ? typeName : $"{ns}.{typeName}";

        // ADR-158: a package-declared `delegate` never enters member extraction. Extracting it as
        // a class produced an `Invoke` method, an empty constructor list and two noise diagnostics
        // (`BeginInvoke`/`EndInvoke` reference `System.AsyncCallback`/`System.IAsyncResult`).
        // Silent at TYPE level on purpose: the delegate itself is not a skipped member, and every
        // member that mentions it carries the named `SKIPPED_DELEGATE_SIGNATURE` diagnostic.
        if (MetadataHelpers.IsDelegate(mr, typeDef)) return (null, Array.Empty<RirDiagnostic>());

        if (enumTypes.TryGetValue(fullName, out var enumType))
        {
            if (enumType.Enum is not null) return (enumType.Enum, Array.Empty<RirDiagnostic>());

            return (null, new[] { new RirDiagnostic(
                kind: "SKIPPED_UNSUPPORTED_ENUM",
                typeName: typeName,
                memberName: typeName,
                memberSignature: fullName,
                reason: enumType.Reason!,
                hint: "Use a non-[Flags] default-int enum with unique contiguous values from 0 through N-1.") });
        }

        // ADR-056: a value type that is not an enum is a struct candidate and must not fall
        // through to class processing below (Constraint 3's verified bug). The RirStruct already
        // carries components, constructors, and (ADR-056 deferred) methods/properties from the
        // struct post-process pass. An unsupported one (a failed shape rule, a ref or generic
        // struct) gets one type-level diagnostic here: this runs after CollectStructTypes' fixed
        // point has settled, once per filtered-in top-level struct.
        if (structTypes.TryGetValue(fullName, out var structType))
        {
            if (structType.Struct is not null) return (structType.Struct, structType.Diagnostics);

            return (null, new[] { new RirDiagnostic(
                kind: "SKIPPED_UNSUPPORTED_STRUCT_TYPE",
                typeName: typeName,
                memberName: "",
                memberSignature: fullName,
                reason: structType.Reason!,
                hint: $"Members that mention `{typeName}` are skipped as SKIPPED_UNSUPPORTED_STRUCT. " +
                    "See ADR-056/ADR-058 for the constructor (Shape A) and object-initializer " +
                    "(Shape B) rules a bridgeable struct must meet.") });
        }

        // ADR-072 Decision 10: a package-declared generic class definition. Two possible outcomes:
        // zero discovered instantiations emits NOTHING at all (this closes the latent `Box`1` leak,
        // Context item 2: a generic class definition used to reach the RIR under its arity-mangled
        // CLR name with no guard whatsoever), or the completed instantiations list from the reader's
        // own Phase A/B enumeration (CollectGenericInstantiations) attaches to the RirClass below.
        IReadOnlyList<string>? declaringTypeParameters = null;
        List<RirInstantiation>? discoveredInstantiations = null;
        if (genericClassTypeParameters.TryGetValue(fullName, out var typeParams))
        {
            declaringTypeParameters = typeParams;
            if (!instantiationsByDefinition.TryGetValue(fullName, out discoveredInstantiations)
                || discoveredInstantiations.Count == 0)
            {
                return (null, new[] { new RirDiagnostic(
                    kind: "INFO_UNINSTANTIATED_GENERIC_TYPE",
                    typeName: typeName,
                    memberName: "",
                    memberSignature: fullName,
                    reason: $"generic definition `{fullName}` has no discovered closed instantiation " +
                        "anywhere in the bound API surface (ADR-072 Decision 10)",
                    hint: "Nothing to generate. Bind at least one member that returns, takes, or " +
                        "otherwise instantiates this type with concrete type arguments.") });
            }
        }

        var isInterface = (typeDef.Attributes & System.Reflection.TypeAttributes.ClassSemanticsMask)
                          == System.Reflection.TypeAttributes.Interface;
        var isAbstract = (typeDef.Attributes & System.Reflection.TypeAttributes.Abstract) != 0;
        // A C# static class is `abstract sealed` in ECMA-335 metadata (ADR-051).
        var isSealed = (typeDef.Attributes & System.Reflection.TypeAttributes.Sealed) != 0;
        var isStatic = isAbstract && isSealed;

        // ADR-070 Decision 6: a generic interface's mangled name (IFoo`1) is not valid Kotlin —
        // CollectBoundInterfaceTypeNames already added the SKIPPED_GENERIC_INTERFACE diagnostic;
        // skip silently here (member processing would be pointless and the arity-mangled name
        // must never reach a RirInterface).
        if (isInterface && typeName.Contains('`'))
            return (null, Array.Empty<RirDiagnostic>());

        var methods = new List<RirMethod>();
        var diagnostics = new List<RirDiagnostic>();

        // --- Methods ---
        // Retain groups only to keep the public managed declaration order. Every member is mapped
        // independently: an unsupported sibling must not poison the supported overloads.
        var methodGroups = new Dictionary<string, List<MethodDefinitionHandle>>(StringComparer.Ordinal);
        // ADR-052: public instance `.ctor` candidates, collected separately from methodGroups —
        // a constructor has no return type and maps to a distinct RirConstructor node, not RirMethod.
        var ctorCandidates = new List<MethodDefinitionHandle>();

        foreach (var handle in typeDef.GetMethods())
        {
            var method = mr.GetMethodDefinition(handle);
            // MethodAttributes.Public (0x6) lives inside the 3-bit MemberAccessMask (0x7); testing
            // `& Public` for non-zero also matches Assembly (0x3, internal) and Family (0x4,
            // protected), since both AND to a non-zero value against 0x6. Must mask first, then
            // compare equality against Public — otherwise internal/protected methods leak through
            // as if they were public. This check must run BEFORE the narrowed `.ctor` admission
            // below so non-public constructors stay excluded (ADR-052).
            if ((method.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                != System.Reflection.MethodAttributes.Public) continue;

            if ((method.Attributes & System.Reflection.MethodAttributes.SpecialName) != 0)
            {
                // ADR-052: narrow the SpecialName skip to admit public instance constructors as
                // candidates. Everything else SpecialName (.cctor, get_X/set_X accessors) stays
                // skipped, matching the ADR-051 scope this replaces.
                var specialName = mr.GetString(method.Name);
                bool isPublicInstanceCtor = specialName == ".ctor"
                    && (method.Attributes & System.Reflection.MethodAttributes.Static) == 0;
                if (isPublicInstanceCtor) ctorCandidates.Add(handle);
                continue;
            }

            var name = mr.GetString(method.Name);
            if (!methodGroups.TryGetValue(name, out var group))
            {
                group = new List<MethodDefinitionHandle>();
                methodGroups[name] = group;
            }

            group.Add(handle);
        }

        foreach (var group in methodGroups.Values)
        {
            foreach (var methodHandle in group)
            {
                var methodDef = mr.GetMethodDefinition(methodHandle);
                var (rirMethod, methodDiagnostic, obliviousDiagnostic) = TryMapMethod(
                    mr, typeHandle, methodHandle, methodDef, typeName, isInterface,
                    boundHandleTypeNames, enumTypes, structTypes, boundInterfaceTypeNames,
                    declaringTypeParameters);
                if (rirMethod is not null)
                {
                    methods.Add(rirMethod);
                    if (obliviousDiagnostic is not null) diagnostics.Add(obliviousDiagnostic);
                }
                else if (methodDiagnostic is not null)
                    diagnostics.Add(methodDiagnostic);
            }
        }

        // ADR-153: `FooAsync()` beside `FooAsync(CancellationToken)`, the pair every .NET library
        // ships. With the token elided both project to the same Kotlin `suspend fun`, which does
        // not compile in the consumer (Kotlin has no overload on `suspend` and the reverse
        // pipeline has no collision detector). The token overload is kept, because it is the one
        // the bridge can actually cancel.
        //
        // This is a POST-PASS over the mapped list rather than a rule inside TryMapMethod: the
        // decision needs both siblings, and TryMapMethod sees one member at a time. It sits after
        // every member has mapped independently, so no admissibility rule moves.
        FoldCancellationOverloads(methods, diagnostics, typeName);

        // --- Constructors (ADR-052) ---
        var constructors = new List<RirConstructor>();

        // Only a non-static, non-abstract class can carry an emittable RirConstructor: a static
        // class has no instance `.ctor`; an abstract class's `.ctor` is `protected`, which is
        // already excluded by the Public check above — this guard is belt-and-braces for that
        // invariant. Interfaces have no constructors at all.
        bool canHaveConstructor = !isInterface && !isStatic && !isAbstract;

        if (canHaveConstructor)
        {
            foreach (var ctorHandle in ctorCandidates)
            {
                var (rirCtor, ctorDiagnostic, ctorObliviousDiagnostic) = TryMapConstructor(
                    mr, typeHandle, ctorHandle, typeName, boundHandleTypeNames, enumTypes,
                    structTypes, isState: false, boundInterfaceTypeNames, declaringTypeParameters);
                if (rirCtor is not null)
                {
                    constructors.Add(rirCtor);
                    if (ctorObliviousDiagnostic is not null)
                        diagnostics.Add(ctorObliviousDiagnostic);
                }
                else if (ctorDiagnostic is not null)
                    diagnostics.Add(ctorDiagnostic);
            }
        }

        ValidateManagedSignatures(typeName, methods.Select(m => m.ManagedSignature)
            .Concat(constructors.Select(c => c.ManagedSignature)));

        // --- Events (ADR-070 Decision 6: currently dropped with no diagnostic at all — a
        // pre-existing gap this ADR makes routine, for classes as well as interfaces) ---
        foreach (var eventHandle in typeDef.GetEvents())
        {
            var eventDef = mr.GetEventDefinition(eventHandle);
            var accessors = eventDef.GetAccessors();
            bool isPublic = !accessors.Adder.IsNil
                && (mr.GetMethodDefinition(accessors.Adder).Attributes
                    & System.Reflection.MethodAttributes.MemberAccessMask)
                    == System.Reflection.MethodAttributes.Public;
            if (!isPublic) continue;

            var eventName = mr.GetString(eventDef.Name);
            diagnostics.Add(new RirDiagnostic(
                kind: "SKIPPED_EVENT",
                typeName: typeName,
                memberName: eventName,
                memberSignature: eventName,
                reason: "C# events are not part of the v1 vocabulary — add_/remove_ are SpecialName " +
                    "methods with no single concrete export site",
                hint: "Expose an equivalent method pair (e.g. Subscribe/Unsubscribe with a callback " +
                    "parameter) in a C# adapter, once callback parameters are supported."));
        }

        // --- Properties ---
        var properties = new List<RirProperty>();

        foreach (var handle in typeDef.GetProperties())
        {
            var propDef = mr.GetPropertyDefinition(handle);
            var propName = mr.GetString(propDef.Name);

            var accessors = propDef.GetAccessors();
            // Require at least a public getter.
            if (accessors.Getter.IsNil) continue;

            var getterDef = mr.GetMethodDefinition(accessors.Getter);
            // See the matching mask fix above (methods loop) — Public must be tested as the
            // exact masked value, not as a non-zero AND, or internal/protected getters leak in.
            if ((getterDef.Attributes & System.Reflection.MethodAttributes.MemberAccessMask)
                != System.Reflection.MethodAttributes.Public) continue;

            bool propIsStatic = (getterDef.Attributes & System.Reflection.MethodAttributes.Static) != 0;

            // ADR-070 Decision 6: no static interface property is admissible.
            if (isInterface && propIsStatic)
            {
                diagnostics.Add(new RirDiagnostic(
                    kind: "SKIPPED_INTERFACE_STATIC_MEMBER",
                    typeName: typeName,
                    memberName: propName,
                    memberSignature: propName,
                    reason: "static interface property — a static virtual/abstract interface member " +
                        "is CS8926 when called through the interface itself",
                    hint: "Expose an equivalent static member on a concrete adapter class."));
                continue;
            }

            // ADR-070 Decision 6: an indexer reaches metadata as a property literally named "Item"
            // whose getter takes the index as a real parameter — emitting it as a parameterless
            // property would render an uncompilable `receiver.Item`. Pre-existing gap for classes
            // too (this ADR makes it routine there as well).
            if (getterDef.GetParameters().Count > 0)
            {
                diagnostics.Add(new RirDiagnostic(
                    kind: "SKIPPED_INDEXER",
                    typeName: typeName,
                    memberName: propName,
                    memberSignature: propName,
                    reason: "indexer — reaches metadata as a parameterless-looking property whose " +
                        "getter actually takes the index as a parameter; a generated `receiver.Item` " +
                        "would not compile",
                    hint: "Expose an equivalent named method (e.g. GetAt(int)) in a C# adapter."));
                continue;
            }

            var (propTypeRef, propDiagnostic) = TryDecodePropertyType(
                mr, propDef, propName, typeName, boundHandleTypeNames, enumTypes, structTypes,
                boundInterfaceTypeNames, declaringTypeParameters);
            if (propTypeRef is not null)
            {
                // Same masked-equality fix as the getter check above: a non-zero AND against
                // Public (0x6) also matches Assembly/Family accessors, which would otherwise be
                // (incorrectly) treated as a public setter.
                bool isReadOnly = accessors.Setter.IsNil
                    || (mr.GetMethodDefinition(accessors.Setter).Attributes
                        & System.Reflection.MethodAttributes.MemberAccessMask)
                        != System.Reflection.MethodAttributes.Public;

                // An `init` accessor reaches metadata as an ORDINARY public setter whose return
                // type carries `modreq(System.Runtime.CompilerServices.IsExternalInit)`. Nothing
                // above looks at the setter's signature, so `{ get; init; }` read back as writable
                // and the generated C# thunk assigned it (`receiver.Motto = ...`), which is CS8852:
                // an init-only property is assignable only in an object initializer. Treat it as
                // read-only (the faithful Kotlin surface is a `val`) and record that a setter did
                // exist, which the ADR-085 interface bridge needs.
                //
                // The modifier sits on the SETTER METHOD's return type, not on the property
                // signature TryDecodePropertyType decodes, and the TYPED decoder throws modifiers
                // away (GetModifiedType returns unmodifiedType) — so this uses the string decoder,
                // which renders `modreq(<full name>)<type>`. Spiked on both a net8.0 assembly (the
                // modifier is a BCL TypeRef) and a netstandard2.0 assembly polyfilling
                // IsExternalInit itself (an in-assembly TypeDef): the spelling is identical, so the
                // prefix match is correct for both and no handle kind is inspected.
                bool isInitOnly = false;
                if (!isReadOnly)
                {
                    var setterReturn = mr.GetMethodDefinition(accessors.Setter)
                        .DecodeSignature(new CanonicalSignatureDecoder(), genericContext: null)
                        .ReturnType;
                    isInitOnly = setterReturn.StartsWith(
                        "modreq(System.Runtime.CompilerServices.IsExternalInit)",
                        StringComparison.Ordinal);
                    if (isInitOnly) isReadOnly = true;
                }

                // ADR-053: a property carries exactly one NullableAttribute (on the Property row
                // itself), falling back to its declaring TypeDef's NullableContextAttribute — "a
                // Property cannot carry a context" (no method tier), hence `methodHandle: default`.
                var resolution = NullabilityHelpers.ResolveTree(
                    mr, propTypeRef, handle, methodHandle: default, typeHandle);
                if (resolution.Diagnostic is not null)
                {
                    diagnostics.Add(new RirDiagnostic(
                        kind: resolution.Diagnostic.Kind,
                        typeName: typeName,
                        memberName: propName,
                        memberSignature: propName,
                        reason: resolution.Diagnostic.Reason,
                        hint: resolution.Diagnostic.Hint));
                }
                else
                {
                    var finalPropTypeRef = resolution.Type!;
                    if (resolution.Oblivious)
                    {
                        diagnostics.Add(new RirDiagnostic(
                            kind: "INFO_OBLIVIOUS_NULLABILITY",
                            typeName: typeName,
                            memberName: propName,
                            memberSignature: propName,
                            reason: "no NullableAttribute/NullableContextAttribute resolves this " +
                                "property's nullability anywhere in the member -> type fallback chain " +
                                "— the binding assumes non-null.",
                            hint: "Compile the declaring type inside a `#nullable enable` region to " +
                                "make its null-safety explicit."));
                    }

                    properties.Add(new RirProperty(
                        propName, finalPropTypeRef, isReadOnly, propIsStatic, isInitOnly));
                }
            }
            else if (propDiagnostic is not null)
            {
                diagnostics.Add(propDiagnostic);
            }
        }

        // ADR-070 Decision 6: an interface that ends up with zero admissible members (every
        // method/property was individually skipped above — static, DIM, indexer, or an
        // inadmissible type — or it declared none) emits NO RirType at all, on top of whatever
        // per-member diagnostics already fired. This runs AFTER real member processing (not a
        // separate silent pre-check) specifically so a lone-member interface like
        // `IWithDim { string Greeting() => ...; }` still gets its real
        // SKIPPED_DEFAULT_INTERFACE_METHOD diagnostic, not just the coarser empty-interface one.
        if (isInterface && methods.Count == 0 && properties.Count == 0)
        {
            diagnostics.Add(new RirDiagnostic(
                kind: "SKIPPED_EMPTY_INTERFACE",
                typeName: typeName,
                memberName: "",
                memberSignature: fullName,
                reason: $"interface `{fullName}` has zero admissible members (ADR-070 Decision 6)",
                hint: "Nothing to generate — every member is either unsupported (static, " +
                    "default-implemented, an indexer, an event, or an inadmissible type) or the " +
                    "interface declares none."));
            return (null, diagnostics);
        }

        // ADR-070 Decision 5: GetInterfaceImplementations() (verified: the FULL TRANSITIVE closure
        // for a class, DIRECT bases only for an interface), resolved to "{Namespace}.{Name}".
        // Unfiltered — admissibility/boundness filtering is a Kotlin-side (Gradle plugin) concern.
        var implementedInterfaces = ResolveInterfaceImplementations(mr, typeDef);

        RirType rirType = isInterface
            ? new RirInterface(typeName, methods, properties, implementedInterfaces)
            : new RirClass(
                typeName, isAbstract && !isInterface, isStatic, methods, properties, constructors,
                implementedInterfaces, declaringTypeParameters, discoveredInstantiations);

        return (rirType, diagnostics);
    }

    /// <summary>
    /// ADR-070 Decision 5: resolves every entry in [typeDef]'s own InterfaceImpl table to
    /// "{Namespace}.{Name}", skipping any interface reference this reader cannot resolve to a
    /// name (e.g. a TypeSpec — a generic interface instantiation — which has no simple namespace/
    /// name pair; the Kotlin-side admissibility filter would reject it anyway per Decision 6).
    /// </summary>
    private static List<string> ResolveInterfaceImplementations(MetadataReader mr, TypeDefinition typeDef)
    {
        var result = new List<string>();
        foreach (var implHandle in typeDef.GetInterfaceImplementations())
        {
            var impl = mr.GetInterfaceImplementation(implHandle);
            var ifaceHandle = impl.Interface;
            string? ns = null;
            string? name = null;
            switch (ifaceHandle.Kind)
            {
                case HandleKind.TypeReference:
                    var typeRef = mr.GetTypeReference((TypeReferenceHandle)ifaceHandle);
                    ns = mr.GetString(typeRef.Namespace);
                    name = mr.GetString(typeRef.Name);
                    break;
                case HandleKind.TypeDefinition:
                    var referencedDef = mr.GetTypeDefinition((TypeDefinitionHandle)ifaceHandle);
                    ns = mr.GetString(referencedDef.Namespace);
                    name = mr.GetString(referencedDef.Name);
                    break;
                // TypeSpecification (a generic interface instantiation) has no simple name — skip.
            }

            if (name is null) continue;
            result.Add(string.IsNullOrEmpty(ns) ? name : $"{ns}.{name}");
        }

        return result;
    }

    /// <summary>
    /// Builds a <c>SequenceNumber</c> -&gt; <see cref="ParameterHandle"/> map for a method's
    /// <c>Param</c> rows (ADR-053 prerequisite fix). <see cref="MethodDefinition.GetParameters"/>
    /// returns *all* <c>Param</c> rows, including the return-value pseudo-parameter
    /// (<c>SequenceNumber == 0</c>) whenever the return carries any metadata (e.g. a
    /// <c>[return: Nullable(2)]</c>) — positional indexing into that list silently shifts every
    /// real parameter by one the moment such a row exists. Keying on <c>SequenceNumber</c>
    /// (1-based for real parameters, 0 for the return) is immune to that row's presence.
    /// </summary>
    private static Dictionary<int, ParameterHandle> MapParameterHandlesBySequenceNumber(
        MetadataReader mr, MethodDefinition methodDef)
    {
        var bySeq = new Dictionary<int, ParameterHandle>();
        foreach (var ph in methodDef.GetParameters())
            bySeq[mr.GetParameter(ph).SequenceNumber] = ph;
        return bySeq;
    }

    /// <summary>
    /// Maps a public instance <c>.ctor</c> candidate to a <see cref="RirConstructor"/> (ADR-052).
    /// Only parameters are decoded — a constructor's return is implicit (the enclosing type) and
    /// carries no diagnosable return-type shape, nor any nullability of its own (ADR-053). A
    /// non-bridgeable parameter yields the same per-parameter diagnostic already used for
    /// methods; the constructor is not partially bound.
    /// </summary>
    private static (RirConstructor? Ctor, RirDiagnostic? Diagnostic, RirDiagnostic? ObliviousDiagnostic) TryMapConstructor(
        MetadataReader mr,
        TypeDefinitionHandle typeHandle,
        MethodDefinitionHandle methodHandle,
        string typeName,
        HashSet<string> boundHandleTypeNames,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes,
        IReadOnlyDictionary<string, StructExtraction> structTypes,
        bool isState,
        HashSet<string>? boundInterfaceTypeNames = null,
        IReadOnlyList<string>? declaringTypeParameters = null)
    {
        var methodDef = mr.GetMethodDefinition(methodHandle);
        var decoder = new SignatureDecoder(
            mr, boundHandleTypeNames, enumTypes, structTypes, boundInterfaceTypeNames,
            declaringTypeParameters);
        MethodSignature<TypeRefOrDiag> sig;

        try
        {
            sig = methodDef.DecodeSignature(decoder, genericContext: null);
        }
        catch (BadImageFormatException)
        {
            return (null, null, null);
        }

        foreach (var t in sig.ParameterTypes)
        {
            if (t.Diagnostic is not null)
            {
                var fullSig = BuildSignatureString(mr, methodDef, ".ctor");
                return (null, new RirDiagnostic(
                    kind: t.Diagnostic.Kind,
                    typeName: typeName,
                    memberName: ".ctor",
                    memberSignature: fullSig,
                    reason: t.Diagnostic.Reason,
                    hint: t.Diagnostic.Hint), null);
            }
        }

        var parameters = new List<RirParameter>();
        var paramHandlesBySeq = MapParameterHandlesBySequenceNumber(mr, methodDef);
        bool anyOblivious = false;

        for (int i = 0; i < sig.ParameterTypes.Length; i++)
        {
            var paramTypeRef = sig.ParameterTypes[i].TypeRef;
            if (paramTypeRef is null) return (null, null, null); // unknown, non-diagnostic type — skip silently

            // ADR-152: an async type at a CONSTRUCTOR parameter position keeps a named skip.
            if (paramTypeRef is RirAsyncType)
            {
                return (null, new RirDiagnostic(
                    kind: "INFO_ASYNC_NOT_YET_MAPPED",
                    typeName: typeName,
                    memberName: ".ctor",
                    memberSignature: BuildSignatureString(mr, methodDef, ".ctor"),
                    reason: "an async type is mapped at the method return position only " +
                        "(ADR-152); here it is a constructor parameter",
                    hint: "Take the awaited value as the constructor parameter instead."), null);
            }

            // ADR-153: a token on a CONSTRUCTOR outlives the call, so there is no coroutine whose
            // cancellation the bridge could drive it from. Named skip, like the sync case.
            if (paramTypeRef is RirCancellationTokenType)
            {
                return (null, new RirDiagnostic(
                    kind: CancellationTokenDiagnostics.Kind,
                    typeName: typeName,
                    memberName: ".ctor",
                    memberSignature: BuildSignatureString(mr, methodDef, ".ctor"),
                    reason: "a CancellationToken on a constructor is not mapped in v1 (ADR-153): " +
                        "the token outlives the call, so no awaiting coroutine owns it",
                    hint: CancellationTokenDiagnostics.Hint), null);
            }

            int seq = i + 1;
            string paramName = "arg" + i;
            ParameterHandle paramHandle = default;
            if (paramHandlesBySeq.TryGetValue(seq, out var ph))
            {
                paramHandle = ph;
                var pn = mr.GetString(mr.GetParameter(ph).Name);
                if (!string.IsNullOrEmpty(pn)) paramName = pn;
            }

            var resolution = NullabilityHelpers.ResolveTree(mr, paramTypeRef, paramHandle, methodHandle, typeHandle);
            if (resolution.Diagnostic is not null)
            {
                var fullSig = BuildSignatureString(mr, methodDef, ".ctor");
                return (null, new RirDiagnostic(
                    kind: resolution.Diagnostic.Kind,
                    typeName: typeName,
                    memberName: ".ctor",
                    memberSignature: fullSig,
                    reason: resolution.Diagnostic.Reason,
                    hint: resolution.Diagnostic.Hint), null);
            }

            paramTypeRef = resolution.Type!;
            anyOblivious |= resolution.Oblivious;

            parameters.Add(new RirParameter(paramName, paramTypeRef));
        }

        RirDiagnostic? obliviousDiagnostic = anyOblivious
            ? new RirDiagnostic(
                kind: "INFO_OBLIVIOUS_NULLABILITY",
                typeName: typeName,
                memberName: ".ctor",
                memberSignature: BuildSignatureString(mr, methodDef, ".ctor"),
                reason: "no NullableAttribute/NullableContextAttribute resolves one or more of this " +
                    "constructor's reference-typed parameters anywhere in the member -> type fallback " +
                    "chain — the binding assumes non-null.",
                hint: "Compile the declaring type inside a `#nullable enable` region to make its " +
                    "null-safety explicit.")
            : null;

        var managedSignature = BuildManagedSignature(mr, typeHandle, methodHandle);
        return (new RirConstructor(managedSignature, parameters, isState), null, obliviousDiagnostic);
    }

    private static (RirMethod? Method, RirDiagnostic? Diagnostic, RirDiagnostic? ObliviousDiagnostic) TryMapMethod(
        MetadataReader mr,
        TypeDefinitionHandle typeHandle,
        MethodDefinitionHandle methodHandle,
        MethodDefinition methodDef,
        string typeName,
        bool isInterface,
        HashSet<string> boundHandleTypeNames,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes,
        IReadOnlyDictionary<string, StructExtraction> structTypes,
        HashSet<string>? boundInterfaceTypeNames = null,
        IReadOnlyList<string>? declaringTypeParameters = null)
    {
        var methodName = mr.GetString(methodDef.Name);
        bool isStatic = (methodDef.Attributes & System.Reflection.MethodAttributes.Static) != 0;

        // Check: default interface method (non-abstract, non-static, has IL body on interface).
        if (isInterface
            && !isStatic
            && (methodDef.Attributes & System.Reflection.MethodAttributes.Abstract) == 0
            && methodDef.RelativeVirtualAddress != 0)
        {
            return (null, new RirDiagnostic(
                kind: "SKIPPED_DEFAULT_INTERFACE_METHOD",
                typeName: typeName,
                memberName: methodName,
                memberSignature: methodName,
                reason: "default interface method — DIMs have no single concrete export site",
                hint: "Override this method in a concrete adapter class."), null);
        }

        // ADR-070 Decision 6: no static interface member is admissible — a static
        // abstract/virtual interface member is CS8926 when called through the interface itself.
        if (isInterface && isStatic)
        {
            return (null, new RirDiagnostic(
                kind: "SKIPPED_INTERFACE_STATIC_MEMBER",
                typeName: typeName,
                memberName: methodName,
                memberSignature: methodName,
                reason: "static interface method — a static virtual/abstract interface member is " +
                    "CS8926 when called through the interface itself",
                hint: "Expose an equivalent static member on a concrete adapter class."), null);
        }

        // ADR-043 / ADR-072: a generic METHOD never binds, whether or not its type parameter
        // appears in its signature. Checked here, before decoding, because a phantom type
        // parameter (`UnregisterClassMap<TMap>()`, `ForContext<TSource>()`) never reaches the
        // decoder's `!!n` guard: it would decode as an ordinary method and either collide with a
        // non-generic sibling's canonical managed signature (failing the whole reader run in
        // ValidateManagedSignatures) or bind as a CS0411 call.
        if (methodDef.GetGenericParameters().Count > 0)
        {
            return (null, new RirDiagnostic(
                kind: "SKIPPED_OPEN_GENERIC",
                typeName: typeName,
                memberName: methodName,
                memberSignature: BuildSignatureString(mr, methodDef, methodName),
                reason: "generic method: its type parameter has no concrete type at code-generation time",
                hint: "Expose a concrete overload in a C# adapter shim."), null);
        }

        var decoder = new SignatureDecoder(
            mr, boundHandleTypeNames, enumTypes, structTypes, boundInterfaceTypeNames,
            declaringTypeParameters);
        MethodSignature<TypeRefOrDiag> sig;

        try
        {
            sig = methodDef.DecodeSignature(decoder, genericContext: null);
        }
        catch (BadImageFormatException)
        {
            return (null, null, null);
        }

        // Check parameters and return type for exclusion rules.
        var allTypes = sig.ParameterTypes.Append(sig.ReturnType).ToList();

        foreach (var t in allTypes)
        {
            if (t.Diagnostic is not null)
            {
                var fullSig = BuildSignatureString(mr, methodDef, methodName);
                return (null, new RirDiagnostic(
                    kind: t.Diagnostic.Kind,
                    typeName: typeName,
                    memberName: methodName,
                    memberSignature: fullSig,
                    reason: t.Diagnostic.Reason,
                    hint: t.Diagnostic.Hint), null);
            }
        }

        // Check async shapes — informational only, not a skip.
        // The return type RirTypeRef would be null/unknown for Task<T> etc.
        // We check the raw type name if decoding produced Unknown.
        var returnTypeRef = sig.ReturnType.TypeRef;
        if (returnTypeRef is null)
        {
            // Unknown type — check for async shapes for info diagnostic.
            var rawReturnName = sig.ReturnType.RawTypeName;
            if (IsAsyncType(rawReturnName))
            {
                var fullSig = BuildSignatureString(mr, methodDef, methodName);
                // Emit info diagnostic but still skip for now (unmapped).
                return (null, new RirDiagnostic(
                    kind: "INFO_ASYNC_NOT_YET_MAPPED",
                    typeName: typeName,
                    memberName: methodName,
                    memberSignature: fullSig,
                    reason: $"async return type `{rawReturnName}` is not yet mapped in v1",
                    hint: "This type will be mapped in a future reverse ADR."), null);
            }

            // Unknown non-async type — skip silently (out of v1 scope, no diagnostic defined).
            return (null, null, null);
        }

        var paramHandlesBySeq = MapParameterHandlesBySequenceNumber(mr, methodDef);
        bool anyOblivious = false;

        // ADR-053: the return's nullability lands on the Sequence == 0 Param row (the "return
        // pseudo-parameter"), which only exists when the return's byte differs from whatever its
        // MethodDef/TypeDef NullableContext would otherwise supply. Absent that row, `default`
        // (nil) correctly falls through to the method/type context tiers.
        {
            ParameterHandle returnParamHandle = paramHandlesBySeq.TryGetValue(0, out var rph) ? rph : default;
            var returnResolution = NullabilityHelpers.ResolveTree(
                mr, returnTypeRef, returnParamHandle, methodHandle, typeHandle);
            if (returnResolution.Diagnostic is not null)
            {
                var fullSig = BuildSignatureString(mr, methodDef, methodName);
                return (null, new RirDiagnostic(
                    kind: returnResolution.Diagnostic.Kind,
                    typeName: typeName,
                    memberName: methodName,
                    memberSignature: fullSig,
                    reason: returnResolution.Diagnostic.Reason,
                    hint: returnResolution.Diagnostic.Hint), null);
            }

            returnTypeRef = returnResolution.Type!;
            anyOblivious |= returnResolution.Oblivious;
        }

        // ADR-152: unwrap the async shape AFTER nullability resolved the whole tree. A `Task<T>?`
        // return (outer byte 2) is out of v1 scope: "the task itself may be null" has no Kotlin
        // `suspend` shape, and silently binding it as `T?` would be a different contract.
        string? asyncKind = null;
        if (returnTypeRef is RirAsyncType asyncReturn)
        {
            if (asyncReturn.Nullable)
            {
                var fullSig = BuildSignatureString(mr, methodDef, methodName);
                return (null, new RirDiagnostic(
                    kind: "INFO_ASYNC_NOT_YET_MAPPED",
                    typeName: typeName,
                    memberName: methodName,
                    memberSignature: fullSig,
                    reason: "a nullable `Task<T>?` return is not mapped in v1 (ADR-152): a null " +
                        "task has no `suspend fun` shape",
                    hint: "Return a non-nullable `Task<T>` (a completed task carrying null, if " +
                        "that is the intent)."), null);
            }

            // ADR-152 v1 admits the async shape on a bound CLASS only. An interface member would
            // need the inverse slot for a Kotlin implementor (Phase 13), and a generic class's
            // members bind through the witness-thunk route, neither of which grows a Begin/End
            // pair in this revision.
            bool genericOwner = declaringTypeParameters is { Count: > 0 };
            if (isInterface || genericOwner)
            {
                var fullSig = BuildSignatureString(mr, methodDef, methodName);
                return (null, new RirDiagnostic(
                    kind: "INFO_ASYNC_NOT_YET_MAPPED",
                    typeName: typeName,
                    memberName: methodName,
                    memberSignature: fullSig,
                    reason: isInterface
                        ? "an async member of a bound INTERFACE is not mapped in v1 (ADR-152): a " +
                          "Kotlin implementor would need the inverse slot"
                        : "an async member of a GENERIC class is not mapped in v1 (ADR-152): its " +
                          "members bind through the witness-thunk route",
                    hint: "Expose this async member on a non-generic bound class."), null);
            }

            asyncKind = asyncReturn.Kind;
            returnTypeRef = asyncReturn.Awaited;
        }

        // ADR-153: exactly one plain CancellationToken, on an async method, at any position, is
        // elided and supplied by the bridge. Everything else is a named skip: a SYNC method has
        // no cancellable Kotlin wait to hang the source off, and with two tokens picking one
        // would be a guess. The index recorded is the C# one, which is where the shim puts
        // `cts.Token` back.
        var tokenIndices = new List<int>();
        for (int i = 0; i < sig.ParameterTypes.Length; i++)
        {
            if (sig.ParameterTypes[i].TypeRef is RirCancellationTokenType) tokenIndices.Add(i);
        }

        int? cancellationToken = null;
        if (tokenIndices.Count > 0)
        {
            if (tokenIndices.Count > 1 || asyncKind is null)
            {
                var fullSig = BuildSignatureString(mr, methodDef, methodName);
                return (null, new RirDiagnostic(
                    kind: CancellationTokenDiagnostics.Kind,
                    typeName: typeName,
                    memberName: methodName,
                    memberSignature: fullSig,
                    reason: tokenIndices.Count > 1
                        ? $"takes {tokenIndices.Count} CancellationTokens; the bridge owns exactly " +
                          "one source per call, so which one it would cancel is a guess (ADR-153)"
                        : "a SYNCHRONOUS method taking a CancellationToken is not mapped in v1 " +
                          "(ADR-153): there is no cancellable Kotlin wait to drive the token from",
                    hint: CancellationTokenDiagnostics.Hint), null);
            }

            cancellationToken = tokenIndices[0];
        }

        // Map parameters.
        var parameters = new List<RirParameter>();

        for (int i = 0; i < sig.ParameterTypes.Length; i++)
        {
            var paramTypeRef = sig.ParameterTypes[i].TypeRef;
            if (paramTypeRef is null) return (null, null, null); // should have been caught above

            // The elided token: absent from the Kotlin surface entirely, so it contributes no
            // parameter, no nullability resolution and no name.
            if (paramTypeRef is RirCancellationTokenType) continue;

            // ADR-152: the async shape is admitted at the method RETURN position only. A
            // `Task`-typed parameter has no `suspend fun` meaning on the Kotlin side.
            if (paramTypeRef is RirAsyncType)
            {
                var fullSig = BuildSignatureString(mr, methodDef, methodName);
                return (null, new RirDiagnostic(
                    kind: "INFO_ASYNC_NOT_YET_MAPPED",
                    typeName: typeName,
                    memberName: methodName,
                    memberSignature: fullSig,
                    reason: "an async type is mapped at the method return position only " +
                        "(ADR-152); here it is a parameter",
                    hint: "Take the awaited value as the parameter instead."), null);
            }

            int seq = i + 1;
            string paramName = "arg" + i;
            ParameterHandle paramHandle = default;
            if (paramHandlesBySeq.TryGetValue(seq, out var ph))
            {
                paramHandle = ph;
                var pn = mr.GetString(mr.GetParameter(ph).Name);
                if (!string.IsNullOrEmpty(pn)) paramName = pn;
            }

            var paramResolution = NullabilityHelpers.ResolveTree(mr, paramTypeRef, paramHandle, methodHandle, typeHandle);
            if (paramResolution.Diagnostic is not null)
            {
                var fullSig = BuildSignatureString(mr, methodDef, methodName);
                return (null, new RirDiagnostic(
                    kind: paramResolution.Diagnostic.Kind,
                    typeName: typeName,
                    memberName: methodName,
                    memberSignature: fullSig,
                    reason: paramResolution.Diagnostic.Reason,
                    hint: paramResolution.Diagnostic.Hint), null);
            }

            paramTypeRef = paramResolution.Type!;
            anyOblivious |= paramResolution.Oblivious;

            parameters.Add(new RirParameter(paramName, paramTypeRef));
        }

        RirDiagnostic? obliviousDiagnostic = anyOblivious
            ? new RirDiagnostic(
                kind: "INFO_OBLIVIOUS_NULLABILITY",
                typeName: typeName,
                memberName: methodName,
                memberSignature: BuildSignatureString(mr, methodDef, methodName),
                reason: "no NullableAttribute/NullableContextAttribute resolves this member's return " +
                    "and/or one or more of its reference-typed parameters anywhere in the member -> " +
                    "method -> type fallback chain — the binding assumes non-null.",
                hint: "Compile the declaring type inside a `#nullable enable` region to make its " +
                    "null-safety explicit.")
            : null;

        var managedSignature = BuildManagedSignature(mr, typeHandle, methodHandle);
        return (new RirMethod(methodName, returnTypeRef, parameters, isStatic, managedSignature,
                asyncKind, cancellationToken),
            null, obliviousDiagnostic);
    }

    private static (RirTypeRef? TypeRef, RirDiagnostic? Diagnostic) TryDecodePropertyType(
        MetadataReader mr,
        PropertyDefinition propDef,
        string propName,
        string typeName,
        HashSet<string> boundHandleTypeNames,
        IReadOnlyDictionary<string, EnumExtraction> enumTypes,
        IReadOnlyDictionary<string, StructExtraction> structTypes,
        HashSet<string>? boundInterfaceTypeNames = null,
        IReadOnlyList<string>? declaringTypeParameters = null)
    {
        var decoder = new SignatureDecoder(
            mr, boundHandleTypeNames, enumTypes, structTypes, boundInterfaceTypeNames,
            declaringTypeParameters);
        MethodSignature<TypeRefOrDiag> sig;

        try
        {
            // Properties are encoded as method signatures in ECMA-335; ReturnType is the property type.
            sig = propDef.DecodeSignature(decoder, genericContext: null);
        }
        catch (BadImageFormatException)
        {
            return (null, null);
        }

        var t = sig.ReturnType;
        if (t.Diagnostic is not null)
        {
            return (null, new RirDiagnostic(
                kind: t.Diagnostic.Kind,
                typeName: typeName,
                memberName: propName,
                memberSignature: propName,
                reason: t.Diagnostic.Reason,
                hint: t.Diagnostic.Hint));
        }

        // ADR-152: an async-typed PROPERTY keeps a named skip. `suspend` is a function shape in
        // Kotlin; there is no suspending property.
        if (t.TypeRef is RirAsyncType)
        {
            return (null, new RirDiagnostic(
                kind: "INFO_ASYNC_NOT_YET_MAPPED",
                typeName: typeName,
                memberName: propName,
                memberSignature: propName,
                reason: "an async type is mapped at the method return position only (ADR-152); " +
                    "here it is a property type",
                hint: "Expose a `Task`-returning method instead of a `Task`-typed property."));
        }

        // ADR-153: same for a `CancellationToken`-typed property. It is a token the caller would
        // have to own, which is the deferred "caller-supplied cancellation handle" item.
        if (t.TypeRef is RirCancellationTokenType)
        {
            return (null, new RirDiagnostic(
                kind: CancellationTokenDiagnostics.Kind,
                typeName: typeName,
                memberName: propName,
                memberSignature: propName,
                reason: "a CancellationToken-typed property is not mapped in v1 (ADR-153): the " +
                    "bridge owns a token per async call, not per object",
                hint: CancellationTokenDiagnostics.Hint));
        }

        return (t.TypeRef, null);
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    private static string GetAssemblyName(MetadataReader mr)
    {
        if (mr.IsAssembly)
        {
            var assemblyDef = mr.GetAssemblyDefinition();
            return mr.GetString(assemblyDef.Name);
        }

        return string.Empty;
    }

    private static bool IsNamespaceIncluded(
        string ns,
        IReadOnlyList<string> includes,
        IReadOnlyList<string> excludes)
    {
        if (excludes.Count > 0 && excludes.Any(e => ns == e || ns.StartsWith(e + ".", StringComparison.Ordinal)))
            return false;

        if (includes.Count == 0) return true;
        return includes.Any(inc => ns == inc || ns.StartsWith(inc + ".", StringComparison.Ordinal));
    }

    private static string DescribeFirstParams(MetadataReader mr, MethodDefinition method)
    {
        try
        {
            // No bound-handle types needed here — purely for human-readable diagnostic strings.
            var decoder = new SignatureDecoder(mr);
            var sig = method.DecodeSignature(decoder, genericContext: null);
            return string.Join(", ", sig.ParameterTypes.Select(p => p.RawTypeName ?? "?"));
        }
        catch
        {
            return "?";
        }
    }

    private static string BuildSignatureString(MetadataReader mr, MethodDefinition method, string name)
    {
        try
        {
            // No bound-handle types needed here — purely for human-readable diagnostic strings.
            var decoder = new SignatureDecoder(mr);
            var sig = method.DecodeSignature(decoder, genericContext: null);
            var paramStr = string.Join(", ", sig.ParameterTypes.Select(p => p.RawTypeName ?? "?"));
            return $"{name}({paramStr})";
        }
        catch
        {
            return name;
        }
    }

    private static string BuildManagedSignature(
        MetadataReader mr,
        TypeDefinitionHandle typeHandle,
        MethodDefinitionHandle methodHandle)
    {
        var typeDef = mr.GetTypeDefinition(typeHandle);
        var methodDef = mr.GetMethodDefinition(methodHandle);
        var decoder = new CanonicalSignatureDecoder();
        var signature = methodDef.DecodeSignature(decoder, genericContext: null);
        var typeNamespace = mr.GetString(typeDef.Namespace);
        var typeName = mr.GetString(typeDef.Name);
        var declaringType = string.IsNullOrEmpty(typeNamespace)
            ? typeName
            : $"{typeNamespace}.{typeName}";
        var methodName = mr.GetString(methodDef.Name);
        var isConstructor = methodName == ".ctor";
        var receiver = (methodDef.Attributes & System.Reflection.MethodAttributes.Static) != 0
            ? "static"
            : "instance";
        var kind = isConstructor ? "ctor" : "method";
        var parameterTypes = string.Join(",", signature.ParameterTypes);
        var returnType = isConstructor ? "System.Void" : signature.ReturnType;
        return $"{kind}|{receiver}|{declaringType}|{methodName}|({parameterTypes})|{returnType}";
    }

    /// <summary>
    /// ADR-153: drops a token-less sibling of a token-taking async overload, in place, and records
    /// one info diagnostic per drop. Identity is the CLR one (receiver, declaring type, name,
    /// parameter types, return type) with every <c>CancellationToken</c> parameter removed, so a
    /// pair matches exactly when it would collide in Kotlin after elision.
    /// </summary>
    private static void FoldCancellationOverloads(
        List<RirMethod> methods, List<RirDiagnostic> diagnostics, string typeName)
    {
        var tokenKeys = new HashSet<string>(
            methods.Where(m => m.CancellationToken is not null)
                .Select(m => FoldKey(m.ManagedSignature)),
            StringComparer.Ordinal);

        if (tokenKeys.Count == 0) return;

        var dropped = methods
            .Where(m => m.CancellationToken is null && tokenKeys.Contains(FoldKey(m.ManagedSignature)))
            .ToList();

        foreach (var method in dropped)
        {
            diagnostics.Add(new RirDiagnostic(
                kind: "INFO_CANCELLATION_OVERLOAD_FOLDED",
                typeName: typeName,
                memberName: method.Name,
                memberSignature: method.ManagedSignature,
                reason: "this overload and its `CancellationToken`-taking sibling both project to " +
                    "the same Kotlin `suspend fun` once the token is elided (ADR-153); the token " +
                    "overload is kept, because it is the one the bridge can cancel",
                hint: "Nothing to do: the surviving binding calls the token overload with a " +
                    "bridge-owned token."));
            methods.Remove(method);
        }
    }

    private static string FoldKey(string managedSignature)
    {
        var fields = managedSignature.Split('|');
        if (fields.Length < 5) return managedSignature;
        var parameters = fields[4].Trim('(', ')');
        var remaining = parameters.Length == 0
            ? Array.Empty<string>()
            : parameters.Split(',')
                .Where(p => p != "System.Threading.CancellationToken")
                .ToArray();
        fields[4] = "(" + string.Join(",", remaining) + ")";
        return string.Join("|", fields);
    }

    private static void ValidateManagedSignatures(string typeName, IEnumerable<string> signatures)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var signature in signatures)
        {
            if (!seen.Add(signature))
                throw new InvalidDataException(
                    $"type `{typeName}` contains duplicate canonical managed signature " +
                    $"`{signature}`");
        }
    }

    private static bool IsAsyncType(string? typeName)
    {
        if (typeName is null) return false;
        return AsyncTypeNames.Any(a => typeName == a || typeName.StartsWith(a, StringComparison.Ordinal));
    }
}

// ---------------------------------------------------------------------------
// Shared metadata helpers
// ---------------------------------------------------------------------------

internal static class MetadataHelpers
{
    internal static bool IsEnum(MetadataReader mr, TypeDefinition typeDef)
    {
        if (typeDef.BaseType.Kind != HandleKind.TypeReference) return false;

        var baseRef = mr.GetTypeReference((TypeReferenceHandle)typeDef.BaseType);
        return mr.GetString(baseRef.Namespace) == "System" && mr.GetString(baseRef.Name) == "Enum";
    }

    /// <summary>
    /// ADR-158: true iff <paramref name="typeDef"/> is a delegate declaration. A C#
    /// <c>public delegate int Transform(int x);</c> compiles to a sealed class whose base type is
    /// <c>System.MulticastDelegate</c> (ECMA-335 II.14.6), so without this test the TypeDef lands
    /// in the bound-handle name collector and is extracted as an ordinary class with an
    /// <c>Invoke</c> method and no usable constructor (verified by spike, 2026-09-21).
    /// <c>System.Delegate</c> is accepted as a base too, for a delegate emitted by a compiler that
    /// does not go through <c>MulticastDelegate</c>.
    /// </summary>
    internal static bool IsDelegate(MetadataReader mr, TypeDefinition typeDef)
    {
        if (typeDef.BaseType.Kind != HandleKind.TypeReference) return false;

        var baseRef = mr.GetTypeReference((TypeReferenceHandle)typeDef.BaseType);
        return mr.GetString(baseRef.Namespace) == "System"
            && mr.GetString(baseRef.Name) is "MulticastDelegate" or "Delegate";
    }

    /// <summary>
    /// Returns true if <paramref name="typeDef"/> carries <c>IsByRefLikeAttribute</c>,
    /// which marks it as a <c>ref struct</c> that cannot cross the C ABI.
    /// </summary>
    internal static bool IsRefStructType(MetadataReader mr, TypeDefinition typeDef)
    {
        foreach (var handle in typeDef.GetCustomAttributes())
        {
            var attr = mr.GetCustomAttribute(handle);
            var attrTypeName = GetCustomAttributeTypeName(mr, attr);
            if (attrTypeName == "System.Runtime.CompilerServices.IsByRefLikeAttribute")
                return true;
        }

        return false;
    }

    /// <summary>
    /// Returns true if <paramref name="typeDef"/> is a value type (struct or enum): its base type
    /// is <c>System.ValueType</c> or <c>System.Enum</c>. Value types cannot be bound as opaque
    /// GCHandle types (ADR-051).
    /// </summary>
    internal static bool IsValueType(MetadataReader mr, TypeDefinition typeDef)
    {
        if (typeDef.BaseType.IsNil) return false;

        if (typeDef.BaseType.Kind == HandleKind.TypeReference)
        {
            var baseRef = mr.GetTypeReference((TypeReferenceHandle)typeDef.BaseType);
            var ns = mr.GetString(baseRef.Namespace);
            var name = mr.GetString(baseRef.Name);
            return ns == "System" && (name == "ValueType" || name == "Enum");
        }

        return false;
    }

    /// <summary>
    /// ADR-058 Constraint 1: true iff <paramref name="field"/> carries
    /// <c>[System.Runtime.CompilerServices.CompilerGenerated]</c> — the marker Roslyn puts on an
    /// auto-property's backing field (and nothing else a v1 reader ever sees on a field). Combined
    /// with the <c>&lt;X&gt;k__BackingField</c> name pattern, this is how a Shape B struct
    /// attributes a private field to the public auto-property it backs.
    /// </summary>
    internal static bool IsCompilerGenerated(MetadataReader mr, FieldDefinition field)
    {
        foreach (var handle in field.GetCustomAttributes())
        {
            var attr = mr.GetCustomAttribute(handle);
            if (GetCustomAttributeTypeName(mr, attr) == "System.Runtime.CompilerServices.CompilerGeneratedAttribute")
                return true;
        }

        return false;
    }

    internal static string? GetCustomAttributeTypeName(MetadataReader mr, CustomAttribute attr)
    {
        if (attr.Constructor.Kind == HandleKind.MemberReference)
        {
            var ctor = mr.GetMemberReference((MemberReferenceHandle)attr.Constructor);
            if (ctor.Parent.Kind == HandleKind.TypeReference)
            {
                var typeRef = mr.GetTypeReference((TypeReferenceHandle)ctor.Parent);
                var ns = mr.GetString(typeRef.Namespace);
                var name = mr.GetString(typeRef.Name);
                return string.IsNullOrEmpty(ns) ? name : $"{ns}.{name}";
            }
        }
        else if (attr.Constructor.Kind == HandleKind.MethodDefinition)
        {
            var ctor = mr.GetMethodDefinition((MethodDefinitionHandle)attr.Constructor);
            var typeDef = mr.GetTypeDefinition(ctor.GetDeclaringType());
            var ns = mr.GetString(typeDef.Namespace);
            var name = mr.GetString(typeDef.Name);
            return string.IsNullOrEmpty(ns) ? name : $"{ns}.{name}";
        }

        return null;
    }
}

// ---------------------------------------------------------------------------
// ADR-053: NullableAttribute / NullableContextAttribute decoding
// ---------------------------------------------------------------------------

/// <summary>
/// Decodes <c>System.Runtime.CompilerServices.NullableAttribute</c> and
/// <c>NullableContextAttribute</c> (ADR-053) and resolves the member -> method -> type -> oblivious
/// fallback chain the ADR specifies. The ADR's premise that both attributes are always
/// compiler-synthesized *into the assembly being compiled* (constructor = <see cref="MethodDefinitionHandle"/>)
/// only holds for target frameworks that don't already ship the types in the BCL (pre-.NET 5-ish,
/// or netstandard2.0). On a modern TFM (this fixture targets net8.0) the BCL already defines both
/// attributes, so Roslyn instead emits a <see cref="MemberReferenceHandle"/> to the existing type —
/// confirmed empirically against the <c>TestDependency</c> fixture DLL. Both shapes are handled:
/// <see cref="MetadataHelpers.GetCustomAttributeTypeName"/> already resolves the type name for
/// either kind, and the ctor-signature decode below (<see cref="CustomAttributeCtorTakesByteArray"/>)
/// branches on <see cref="EntityHandle.Kind"/> to decode either shape's constructor signature.
/// </summary>
internal static class NullabilityHelpers
{
    private const string NullableAttributeFullName = "System.Runtime.CompilerServices.NullableAttribute";
    private const string NullableContextAttributeFullName = "System.Runtime.CompilerServices.NullableContextAttribute";

    /// <summary>
    /// True if <paramref name="mr"/> carries a <c>NullableAttribute</c> or
    /// <c>NullableContextAttribute</c> anywhere at all (any table, any row) — the signal for
    /// "whole assembly is nullable-oblivious" (a legacy, pre-C#-8, or
    /// <c>&lt;Nullable&gt;disable&lt;/Nullable&gt;</c> assembly). A single oblivious *island*
    /// inside an otherwise-annotated assembly (e.g. a `#nullable disable` region) does not trip
    /// this: that island's own `TypeDef`/`MethodDef` rows carry no nullable attributes, but
    /// plenty of other rows in the same module do.
    /// </summary>
    public static bool AssemblyHasAnyNullableAnnotation(MetadataReader mr)
    {
        foreach (var handle in mr.CustomAttributes)
        {
            var attr = mr.GetCustomAttribute(handle);
            var name = MetadataHelpers.GetCustomAttributeTypeName(mr, attr);
            if (name == NullableAttributeFullName || name == NullableContextAttributeFullName)
                return true;
        }

        return false;
    }

    /// <summary>
    /// ADR-072 Decision 7: the outcome of resolving nullability across a WHOLE type tree, not a
    /// single slot. <see cref="Type"/> is the input type with every annotatable node's
    /// <c>nullable</c> flag applied (null if <see cref="Diagnostic"/> is set, meaning the whole
    /// member must be skipped). <see cref="Oblivious"/> mirrors the old single-slot semantics: true
    /// when the WHOLE tree fell back to the byte-0 default with no NullableAttribute/
    /// NullableContextAttribute resolving it anywhere in the chain.
    /// </summary>
    public readonly record struct TreeResolution(RirTypeRef? Type, bool Oblivious, PendingDiagnostic? Diagnostic);

    /// <summary>
    /// True for every <see cref="RirTypeRef"/> shape a <c>NullableAttribute</c> byte can land on
    /// (an "annotatable node" per the Roslyn nullable-metadata spec: a reference type or a type
    /// parameter; a value type contributes no byte). Pre-ADR-072 this was "does the WHOLE type
    /// carry a single nullable flag"; ADR-072 generalises it to "does the type TREE contain at
    /// least one such node", because <see cref="RirGenericInstanceType"/> can itself be nullable
    /// AND recursively contain nullable-capable type arguments (<c>Box&lt;string?&gt;?</c>).
    /// </summary>
    private static bool IsAnnotatable(RirTypeRef type) =>
        type is RirStringType or RirObjectHandleType or RirInterfaceType or RirTypeParameterType
            or RirGenericInstanceType or RirAsyncType or RirCollectionType or RirDelegateType;

    /// <summary>
    /// ADR-072 Decision 7: the number of annotatable nodes in <paramref name="type"/>'s pre-order
    /// flattening: one byte in a <c>NullableAttribute</c> byte[] per node. A primitive/enum/struct/
    /// void node contributes zero; a string/handle/interface/type-parameter node contributes
    /// exactly one; a generic instance contributes one for itself plus its own type arguments'
    /// counts (recursively, though Decision 6 forbids a further-nested generic instantiation as an
    /// argument, so this never recurses more than one extra level in practice).
    /// </summary>
    internal static int CountAnnotatableNodes(RirTypeRef type) => type switch
    {
        RirStringType or RirObjectHandleType or RirInterfaceType or RirTypeParameterType => 1,
        RirGenericInstanceType g => 1 + g.TypeArguments.Sum(CountAnnotatableNodes),
        // ADR-152: the `Task` node itself is annotatable and comes FIRST in the pre-order, so
        // `Task<string?>` is [1, 2] and `Task<string>?` is [2, 1]. Counting it is what makes the
        // difference between those two readable at all.
        RirAsyncType a => 1 + CountAnnotatableNodes(a.Awaited),
        // ADR-155: the COLLECTION node itself is annotatable and comes first in the pre-order, so
        // `IReadOnlyList<string?>` is [1, 2] and `IReadOnlyList<string>?` is [2, 1]. A value-type
        // argument still contributes none, which is why `IDictionary<string, int>` counts two
        // nodes, not three.
        RirCollectionType c => 1 + c.TypeArguments.Sum(CountAnnotatableNodes),
        // ADR-158: the DELEGATE node comes first in the pre-order, then its type arguments, exactly
        // as a collection's do (`Action<string?>` is [1, 2], `Func<string?,string>?` is [2, 2, 1],
        // `Func<int,string?>` is [1, 2] because the int argument consumes no byte: all three
        // verified by spike, 2026-09-21). Counted over typeArguments and NEVER over the derived
        // Parameters/ReturnType, which would double-count `Comparison<T>` (one argument, two
        // parameters) and miss `Predicate<T>`'s synthetic bool return.
        RirDelegateType d => 1 + d.TypeArguments.Sum(CountAnnotatableNodes),
        _ => 0,
    };

    /// <summary>
    /// ADR-072 Decision 7: resolves nullability across <paramref name="type"/>'s WHOLE tree (not
    /// just its top node), replacing the old single-slot <c>Resolve</c>/<c>IsNullableCapable</c>/
    /// <c>ApplyNullable</c> triple. For a depth-1 type (the overwhelming majority: a bare string,
    /// handle, or interface reference) this behaves byte-for-byte identically to the old code; the
    /// generalisation only has an observable effect once <see cref="CountAnnotatableNodes"/> is
    /// greater than one, i.e. a <see cref="RirGenericInstanceType"/> with an annotatable type
    /// argument (<c>Box&lt;string?&gt;</c>).
    /// </summary>
    public static TreeResolution ResolveTree(
        MetadataReader mr,
        RirTypeRef type,
        EntityHandle memberHandle,
        EntityHandle methodHandle,
        EntityHandle typeHandle)
    {
        int nodeCount = CountAnnotatableNodes(type);
        if (nodeCount == 0) return new TreeResolution(type, false, null);

        var bytes = ResolveByteArray(mr, memberHandle, methodHandle, typeHandle, nodeCount,
            out bool oblivious, out bool mismatch);
        if (mismatch || bytes is null)
        {
            // ADR-072 Decision 7: fail fast rather than guess when the decoded byte count does not
            // match the computed annotatable-node count. The shape is outside what this reader's
            // v1 vocabulary (and Decision 6) can produce, so silently reusing byte 0 (or any other
            // byte) here would be exactly the ADR-053 failure class this project has already paid
            // for twice.
            return new TreeResolution(null, false, new PendingDiagnostic(
                "SKIPPED_GENERIC_TYPE_ARGUMENT",
                $"NullableAttribute byte count did not resolve to the {nodeCount} annotatable " +
                    "node(s) computed for this member's type (ADR-072 Decision 7); refusing to guess",
                "Simplify this member's nullable annotations, or expose an equivalent C# adapter " +
                    "with a simpler shape."));
        }

        int cursor = 0;
        bool hitNullableTypeParameter = false;
        var applied = ApplyPreOrder(type, bytes, ref cursor, ref hitNullableTypeParameter);
        if (hitNullableTypeParameter)
        {
            return new TreeResolution(null, false, new PendingDiagnostic(
                "SKIPPED_NULLABLE_TYPE_PARAMETER",
                "a bare type-parameter-typed member is annotated nullable (`T?`), not " +
                    "representable per instantiation (ADR-072 Decision 7)",
                "Expose a non-nullable overload, or wrap the nullable case in a dedicated C# " +
                    "adapter type."));
        }

        return new TreeResolution(applied, oblivious, null);
    }

    /// <summary>
    /// Consumes one byte per annotatable node from <paramref name="bytes"/> in pre-order, applying
    /// each to its node. A bare <see cref="RirTypeParameterType"/> carries no <c>nullable</c> field
    /// of its own (ADR-072 Decision 3): if its byte says nullable, that is reported back via
    /// <paramref name="hitNullableTypeParameter"/> rather than applied, since <c>T?</c> at a bare
    /// type-parameter position is not representable per instantiation (Decision 7).
    /// </summary>
    private static RirTypeRef ApplyPreOrder(
        RirTypeRef type, byte[] bytes, ref int cursor, ref bool hitNullableTypeParameter)
    {
        switch (type)
        {
            case RirStringType:
                return new RirStringType(bytes[cursor++] == 2);
            case RirObjectHandleType h:
                return new RirObjectHandleType(h.Namespace, h.Name, bytes[cursor++] == 2);
            case RirInterfaceType i:
                return new RirInterfaceType(i.Namespace, i.Name, bytes[cursor++] == 2);
            case RirTypeParameterType tp:
                if (bytes[cursor++] == 2) hitNullableTypeParameter = true;
                return tp;
            case RirGenericInstanceType g:
            {
                bool outerNullable = bytes[cursor++] == 2;
                var newArgs = new List<RirTypeRef>(g.TypeArguments.Count);
                foreach (var arg in g.TypeArguments)
                {
                    newArgs.Add(CountAnnotatableNodes(arg) == 0
                        ? arg
                        : ApplyPreOrder(arg, bytes, ref cursor, ref hitNullableTypeParameter));
                }

                return new RirGenericInstanceType(g.Namespace, g.Name, newArgs, outerNullable);
            }

            case RirCollectionType c:
            {
                bool outerNullable = bytes[cursor++] == 2;
                var newArgs = new List<RirTypeRef>(c.TypeArguments.Count);
                foreach (var arg in c.TypeArguments)
                {
                    newArgs.Add(CountAnnotatableNodes(arg) == 0
                        ? arg
                        : ApplyPreOrder(arg, bytes, ref cursor, ref hitNullableTypeParameter));
                }

                return new RirCollectionType(c.Collection, c.Definition, newArgs, outerNullable);
            }

            // ADR-158, finding 7a trap 2: the bytes land on the type ARGUMENTS (that is what Roslyn
            // annotates), and the Invoke shape is REBUILT from the annotated arguments here. Carrying
            // the pre-walk Parameters/ReturnType over would leave `typeArguments` saying `string?`
            // while `parameters` still said `string`, and the generators read `parameters`: every
            // `Action<string?>` would bind as `(String) -> Unit`, silently.
            case RirDelegateType d:
            {
                bool outerNullable = bytes[cursor++] == 2;
                var newArgs = new List<RirTypeRef>(d.TypeArguments.Count);
                foreach (var arg in d.TypeArguments)
                {
                    newArgs.Add(CountAnnotatableNodes(arg) == 0
                        ? arg
                        : ApplyPreOrder(arg, bytes, ref cursor, ref hitNullableTypeParameter));
                }

                // The shape was already derivable when the node was built, so a false here would be
                // a contradiction; fall back to the pre-walk shape rather than throwing inside the
                // nullability pass.
                if (!SignatureDecoder.TryDelegateShape(
                    d.Definition, newArgs, out var parameters, out var returnType))
                {
                    parameters = d.Parameters;
                    returnType = d.ReturnType;
                }

                return new RirDelegateType(
                    d.Definition, newArgs, parameters, returnType, outerNullable);
            }

            case RirAsyncType a:
            {
                bool outerNullable = bytes[cursor++] == 2;
                var awaited = CountAnnotatableNodes(a.Awaited) == 0
                    ? a.Awaited
                    : ApplyPreOrder(a.Awaited, bytes, ref cursor, ref hitNullableTypeParameter);
                return new RirAsyncType(awaited, a.Kind, outerNullable);
            }
            default:
                return type;
        }
    }

    /// <summary>
    /// ADR-072 Decision 7 fallback chain, generalised from a single byte to a
    /// <paramref name="nodeCount"/>-length array: <paramref name="memberHandle"/>'s own
    /// <c>NullableAttribute</c> (exact bytes, no broadcasting) -&gt; <paramref name="methodHandle"/>'s
    /// <c>NullableContextAttribute</c> -&gt; <paramref name="typeHandle"/>'s
    /// <c>NullableContextAttribute</c> -&gt; oblivious (byte 0). The context tiers are always a
    /// SINGLE byte per the Roslyn spec (a context is an ambient default, never per-node), so that
    /// byte broadcasts uniformly across every node, which is exactly what the pre-ADR-072 code
    /// already did for the (then-only) single-node case.
    /// </summary>
    private static byte[]? ResolveByteArray(
        MetadataReader mr,
        EntityHandle memberHandle,
        EntityHandle methodHandle,
        EntityHandle typeHandle,
        int nodeCount,
        out bool oblivious,
        out bool mismatch)
    {
        var memberBytes = memberHandle.IsNil ? null : GetNullableAttributeBytes(mr, memberHandle);
        if (memberBytes is not null)
        {
            oblivious = false;

            // Roslyn writes the SINGLE-byte `NullableAttribute(byte)` form whenever every node of
            // the tree carries the same value, and the byte[] form otherwise. ADR-072 Decision 7's
            // description says that single byte expands to the node count; it did not: the
            // length-1 array fell straight into the count check below and any multi-node member
            // whose nodes all agreed (e.g. `Task<string>` or `Box<string>` under a method
            // `NullableContext(2)`) was skipped as `SKIPPED_GENERIC_TYPE_ARGUMENT` instead of
            // binding. Broadcast it, exactly as the context tiers below already do.
            if (memberBytes.Length == 1 && nodeCount > 1)
            {
                mismatch = false;
                return Enumerable.Repeat(memberBytes[0], nodeCount).ToArray();
            }

            mismatch = memberBytes.Length != nodeCount;
            return mismatch ? null : memberBytes;
        }

        byte? contextByte = methodHandle.IsNil ? null : GetNullableContextByte(mr, methodHandle);
        contextByte ??= GetNullableContextByte(mr, typeHandle);

        byte b = contextByte ?? 0;
        oblivious = b == 0;
        mismatch = false;
        return Enumerable.Repeat(b, nodeCount).ToArray();
    }

    private static byte[]? GetNullableAttributeBytes(MetadataReader mr, EntityHandle handle)
    {
        var attr = FindCustomAttribute(mr, handle, NullableAttributeFullName);
        return attr is CustomAttribute found ? DecodeNullableAttributeBytes(mr, found) : null;
    }

    private static byte? GetNullableContextByte(MetadataReader mr, EntityHandle handle)
    {
        var attr = FindCustomAttribute(mr, handle, NullableContextAttributeFullName);
        if (attr is not CustomAttribute found) return null;

        // NullableContextAttribute always takes a single `byte` (never the byte[] form).
        var reader = mr.GetBlobReader(found.Value);
        if (reader.ReadUInt16() != 1) return null; // malformed prolog — be defensive, not crashy
        return reader.ReadByte();
    }

    private static CustomAttribute? FindCustomAttribute(MetadataReader mr, EntityHandle handle, string fullName)
    {
        foreach (var caHandle in mr.GetCustomAttributes(handle))
        {
            var attr = mr.GetCustomAttribute(caHandle);
            if (MetadataHelpers.GetCustomAttributeTypeName(mr, attr) == fullName)
                return attr;
        }

        return null;
    }

    /// <summary>
    /// Decodes a <c>NullableAttribute</c>'s payload IN FULL: either a single <c>byte</c> (wrapped in
    /// a one-element array) or the complete <c>byte[]</c> payload, pre-order, one element per
    /// annotatable node (ADR-072 Decision 7; this replaces the old index-0-only decode, which
    /// silently lost every node past the first: verified real blobs, `Box&lt;string?&gt;` is
    /// `[1,2]`, `Pairing&lt;string,string?&gt;` is `[1,1,2]`).
    /// </summary>
    private static byte[]? DecodeNullableAttributeBytes(MetadataReader mr, CustomAttribute attr)
    {
        var isByteArray = CustomAttributeCtorTakesByteArray(mr, attr.Constructor);
        var reader = mr.GetBlobReader(attr.Value);
        if (reader.ReadUInt16() != 1) return null; // malformed prolog

        if (!isByteArray) return new[] { reader.ReadByte() };

        // SZArray fixed-arg encoding: a 4-byte element count (0xFFFFFFFF for a null array),
        // then that many elements, pre-order.
        int count = reader.ReadInt32();
        if (count < 0) return null; // null array, carries no usable value

        var result = new byte[count];
        for (int i = 0; i < count; i++) result[i] = reader.ReadByte();
        return result;
    }

    /// <summary>
    /// Decodes the constructor's own signature to tell the single-<c>byte</c> overload apart from
    /// the <c>byte[]</c> overload. The constructor handle is a <see cref="MethodDefinitionHandle"/>
    /// when the attribute type is compiler-synthesized into the compiled assembly (legacy TFMs),
    /// or a <see cref="MemberReferenceHandle"/> when it resolves to the BCL-provided type (modern
    /// TFMs, e.g. net8.0) — both are decoded via <see cref="SignatureDecoder"/>, which already maps
    /// <c>byte</c> to <c>RirPrimitiveType("byte")</c> and an SZArray of it to raw name "byte[]".
    /// </summary>
    private static bool CustomAttributeCtorTakesByteArray(MetadataReader mr, EntityHandle ctorHandle)
    {
        try
        {
            var decoder = new SignatureDecoder(mr);
            ImmutableArray<TypeRefOrDiag> parameterTypes = ctorHandle.Kind switch
            {
                HandleKind.MethodDefinition => mr.GetMethodDefinition((MethodDefinitionHandle)ctorHandle)
                    .DecodeSignature(decoder, genericContext: null).ParameterTypes,
                HandleKind.MemberReference => mr.GetMemberReference((MemberReferenceHandle)ctorHandle)
                    .DecodeMethodSignature(decoder, genericContext: null).ParameterTypes,
                _ => ImmutableArray<TypeRefOrDiag>.Empty,
            };

            return parameterTypes.Length == 1 && parameterTypes[0].RawTypeName == "byte[]";
        }
        catch (BadImageFormatException)
        {
            return false;
        }
    }

    /// <summary>
    /// ADR-072: whether <paramref name="type"/>'s tree contains a <see cref="RirTypeParameterType"/>
    /// anywhere: the discriminator between a Phase A concrete instantiation candidate and a Phase B
    /// "self shape" still awaiting substitution (Decision 2). Never recurses past one extra level in
    /// practice (Decision 6 forbids a nested generic instantiation as a type argument).
    /// </summary>
    internal static bool ContainsTypeParameter(RirTypeRef type) => type switch
    {
        RirTypeParameterType => true,
        RirGenericInstanceType g => g.TypeArguments.Any(ContainsTypeParameter),
        RirCollectionType c => c.TypeArguments.Any(ContainsTypeParameter),
        _ => false,
    };
}

// ---------------------------------------------------------------------------
// Signature decoder
// ---------------------------------------------------------------------------

/// <summary>
/// Either a successfully mapped RirTypeRef, a diagnostic describing why the type cannot cross the
/// bridge, or (for unknown non-async types) null TypeRef with null Diagnostic (silently skipped).
/// </summary>
internal sealed record TypeRefOrDiag(
    RirTypeRef? TypeRef,
    PendingDiagnostic? Diagnostic,
    string? RawTypeName);

internal sealed record PendingDiagnostic(string Kind, string Reason, string Hint);

internal sealed record EnumExtraction(RirEnum? Enum, string? Reason)
{
    internal static EnumExtraction Supported(RirEnum value) => new(value, null);
    internal static EnumExtraction Unsupported(string reason) => new(null, reason);
}

/// <summary>ADR-056: the outcome of applying the Decision 3a "Shape A" rules to one value type
/// (struct) candidate. Mirrors <see cref="EnumExtraction"/>.</summary>
internal sealed record StructExtraction(
    RirStruct? Struct,
    string? Reason,
    TypeDefinitionHandle TypeHandle,
    MethodDefinitionHandle StateConstructor,
    IReadOnlyList<MethodDefinitionHandle> ConstructorHandles,
    IReadOnlyList<RirDiagnostic> Diagnostics)
{
    internal static StructExtraction Supported(
        RirStruct value,
        TypeDefinitionHandle typeHandle,
        MethodDefinitionHandle stateConstructor,
        IReadOnlyList<MethodDefinitionHandle> constructorHandles) =>
        new(value, null, typeHandle, stateConstructor, constructorHandles,
            Array.Empty<RirDiagnostic>());

    internal static StructExtraction Unsupported(string reason) =>
        new(null, reason, default, default, Array.Empty<MethodDefinitionHandle>(),
            Array.Empty<RirDiagnostic>());
}

/// <summary>
/// Decodes an ECMA-335 signature into invariant, fully-qualified managed type identities for
/// ADR-057. Unlike <see cref="SignatureDecoder"/>, this provider performs no bridge mapping:
/// nullability and parameter names are intentionally absent from CLR overload identity.
/// </summary>
internal sealed class CanonicalSignatureDecoder : ISignatureTypeProvider<string, object?>
{
    public string GetPrimitiveType(PrimitiveTypeCode typeCode) => typeCode switch
    {
        PrimitiveTypeCode.Void => "System.Void",
        PrimitiveTypeCode.Boolean => "System.Boolean",
        PrimitiveTypeCode.Char => "System.Char",
        PrimitiveTypeCode.SByte => "System.SByte",
        PrimitiveTypeCode.Byte => "System.Byte",
        PrimitiveTypeCode.Int16 => "System.Int16",
        PrimitiveTypeCode.UInt16 => "System.UInt16",
        PrimitiveTypeCode.Int32 => "System.Int32",
        PrimitiveTypeCode.UInt32 => "System.UInt32",
        PrimitiveTypeCode.Int64 => "System.Int64",
        PrimitiveTypeCode.UInt64 => "System.UInt64",
        PrimitiveTypeCode.Single => "System.Single",
        PrimitiveTypeCode.Double => "System.Double",
        PrimitiveTypeCode.String => "System.String",
        PrimitiveTypeCode.IntPtr => "System.IntPtr",
        PrimitiveTypeCode.UIntPtr => "System.UIntPtr",
        PrimitiveTypeCode.Object => "System.Object",
        PrimitiveTypeCode.TypedReference => "System.TypedReference",
        _ => typeCode.ToString(),
    };

    public string GetTypeFromDefinition(
        MetadataReader reader, TypeDefinitionHandle handle, byte rawTypeKind)
    {
        var type = reader.GetTypeDefinition(handle);
        return FullName(reader.GetString(type.Namespace), reader.GetString(type.Name));
    }

    public string GetTypeFromReference(
        MetadataReader reader, TypeReferenceHandle handle, byte rawTypeKind)
    {
        var type = reader.GetTypeReference(handle);
        var name = reader.GetString(type.Name);
        if (type.ResolutionScope.Kind == HandleKind.TypeReference)
            return $"{GetTypeFromReference(reader, (TypeReferenceHandle)type.ResolutionScope, rawTypeKind)}+{name}";

        return FullName(reader.GetString(type.Namespace), name);
    }

    public string GetTypeFromSpecification(
        MetadataReader reader,
        object? genericContext,
        TypeSpecificationHandle handle,
        byte rawTypeKind) =>
        reader.GetTypeSpecification(handle).DecodeSignature(this, genericContext);

    public string GetGenericInstantiation(string genericType, ImmutableArray<string> typeArguments) =>
        $"{genericType}<{string.Join(",", typeArguments)}>";

    public string GetGenericTypeParameter(object? genericContext, int index) => $"!{index}";

    public string GetGenericMethodParameter(object? genericContext, int index) => $"!!{index}";

    public string GetModifiedType(string modifier, string unmodifiedType, bool isRequired) =>
        $"{(isRequired ? "modreq" : "modopt")}({modifier}){unmodifiedType}";

    public string GetPointerType(string elementType) => $"{elementType}*";

    public string GetByReferenceType(string elementType) => $"{elementType}&";

    public string GetArrayType(string elementType, ArrayShape shape) =>
        shape.Rank == 1
            ? $"{elementType}[*]"
            : $"{elementType}[{new string(',', shape.Rank - 1)}]";

    public string GetSZArrayType(string elementType) => $"{elementType}[]";

    public string GetFunctionPointerType(MethodSignature<string> signature) =>
        $"methodptr|({string.Join(",", signature.ParameterTypes)})|{signature.ReturnType}";

    public string GetPinnedType(string elementType) => elementType;

    private static string FullName(string typeNamespace, string name) =>
        string.IsNullOrEmpty(typeNamespace) ? name : $"{typeNamespace}.{name}";
}

/// <summary>
/// Implements <see cref="ISignatureTypeProvider{TType,TGenericContext}"/> using
/// <see cref="System.Reflection.Metadata"/> primitives. Maps the v1 type vocabulary to
/// <see cref="TypeRefOrDiag"/>; everything else carries a <see cref="PendingDiagnostic"/>.
/// </summary>
internal sealed class SignatureDecoder : ISignatureTypeProvider<TypeRefOrDiag, object?>
{
    private const string DynamicAttributeFullName = "System.Runtime.CompilerServices.DynamicAttribute";

    private readonly MetadataReader _mr;

    /// <summary>
    /// The set of fully-qualified type names eligible to cross the bridge as opaque GCHandle
    /// pointers (ADR-051). Built by <c>AssemblyExtractor.CollectBoundHandleTypeNames</c>.
    /// Pass null (or omit) for display-only decoders that only produce raw type name strings.
    /// </summary>
    private readonly HashSet<string> _boundHandleTypeNames;
    private readonly IReadOnlyDictionary<string, EnumExtraction> _enumTypes;
    /// <summary>
    /// ADR-056/059: struct candidates by fully-qualified name. When decoding struct COMPONENT types
    /// themselves (<c>ExtractStruct</c>/<c>TryExtractStructComponents</c>/
    /// <c>TryExtractShapeBComponents</c>), this is the fixed point's currently-known map (Decision
    /// 6a) — grown pass by pass by <c>CollectStructTypes</c> — so a struct-typed component resolves
    /// to <see cref="RirStructType"/> once the struct it references has itself been classified as
    /// supported, and reports a path-naming <c>SKIPPED_UNSUPPORTED_STRUCT</c> diagnostic otherwise
    /// (Decision 6c). It is never null here: every struct candidate has a placeholder entry from the
    /// first pass onward, which is what stops an unresolved reference from ever falling through to
    /// the unrelated "not a bridgeable bound class" message.
    /// </summary>
    private readonly IReadOnlyDictionary<string, StructExtraction> _structTypes;

    /// <summary>
    /// ADR-070: the set of fully-qualified names of admissible, bound interfaces (Decision 6).
    /// Built by <c>AssemblyExtractor.CollectBoundInterfaceTypeNames</c>, mirrors
    /// <see cref="_boundHandleTypeNames"/>.
    /// </summary>
    private readonly HashSet<string> _boundInterfaceTypeNames;

    /// <summary>
    /// ADR-072 Decision 2/3: the generic parameter names of the type whose OWN member is currently
    /// being decoded (index-aligned, e.g. <c>["T"]</c> for <c>Box\`1</c>, <c>["TKey","TValue"]</c>
    /// for <c>Pairing\`2</c>), or null when decoding a member of a non-generic type (the
    /// overwhelming majority). A bare <c>!0</c> reference in the signature resolves against this
    /// list to <see cref="RirTypeParameterType"/> when non-null and in range; otherwise it is an
    /// unresolvable open generic type parameter (<c>SKIPPED_OPEN_GENERIC</c>, ADR-043's surviving
    /// half, unchanged by this ADR).
    /// </summary>
    private readonly IReadOnlyList<string>? _declaringTypeParameters;

    public SignatureDecoder(
        MetadataReader mr,
        HashSet<string>? boundHandleTypeNames = null,
        IReadOnlyDictionary<string, EnumExtraction>? enumTypes = null,
        IReadOnlyDictionary<string, StructExtraction>? structTypes = null,
        HashSet<string>? boundInterfaceTypeNames = null,
        IReadOnlyList<string>? declaringTypeParameters = null)
    {
        _mr = mr;
        _boundHandleTypeNames = boundHandleTypeNames
            ?? new HashSet<string>(StringComparer.Ordinal);
        _enumTypes = enumTypes ?? new Dictionary<string, EnumExtraction>(StringComparer.Ordinal);
        _structTypes = structTypes ?? new Dictionary<string, StructExtraction>(StringComparer.Ordinal);
        _boundInterfaceTypeNames = boundInterfaceTypeNames
            ?? new HashSet<string>(StringComparer.Ordinal);
        _declaringTypeParameters = declaringTypeParameters;
    }

    // Primitives
    public TypeRefOrDiag GetPrimitiveType(PrimitiveTypeCode typeCode)
    {
        var (typeRef, name) = typeCode switch
        {
            PrimitiveTypeCode.Void    => ((RirTypeRef)RirVoidType.Instance, "void"),
            PrimitiveTypeCode.Boolean => (new RirPrimitiveType("bool"), "bool"),
            PrimitiveTypeCode.Byte    => (new RirPrimitiveType("byte"), "byte"),
            PrimitiveTypeCode.Int16   => (new RirPrimitiveType("short"), "short"),
            PrimitiveTypeCode.Int32   => (new RirPrimitiveType("int"), "int"),
            PrimitiveTypeCode.Int64   => (new RirPrimitiveType("long"), "long"),
            PrimitiveTypeCode.Single  => (new RirPrimitiveType("float"), "float"),
            PrimitiveTypeCode.Double  => (new RirPrimitiveType("double"), "double"),
            PrimitiveTypeCode.Char    => (new RirPrimitiveType("char"), "char"),
            PrimitiveTypeCode.String  => (new RirStringType(), "string"),
            PrimitiveTypeCode.Object  => (null!, "object"),
            _                         => (null!, typeCode.ToString()),
        };

        if (typeRef is null)
        {
            // object / unrecognised primitive — not in v1 vocabulary, not a structural skip either.
            return new TypeRefOrDiag(null, null, name);
        }

        return new TypeRefOrDiag(typeRef, null, name);
    }

    // TypeDef — type defined in the same assembly.
    public TypeRefOrDiag GetTypeFromDefinition(MetadataReader mr, TypeDefinitionHandle handle, byte rawTypeKind)
    {
        var typeDef = mr.GetTypeDefinition(handle);
        var name = mr.GetString(typeDef.Name);
        var ns = mr.GetString(typeDef.Namespace);
        var fullName = string.IsNullOrEmpty(ns) ? name : $"{ns}.{name}";

        // ref structs cannot cross the C ABI — diagnose before the handle check (ADR-043).
        if (MetadataHelpers.IsRefStructType(mr, typeDef))
        {
            return new TypeRefOrDiag(null,
                new PendingDiagnostic(
                    "SKIPPED_REF_STRUCT",
                    $"ref struct parameter — `{fullName}` is stack-only (IsByRefLike) and cannot cross the C ABI",
                    "Expose this method in a C# adapter shim with a different parameter type."),
                fullName);
        }

        // ADR-158: a package-declared delegate is not a bound handle type (it is excluded from the
        // collector), so without this branch a member taking one would be reported as
        // `SKIPPED_UNBOUND_TYPE_REFERENCE` telling the user to bind a namespace that is already
        // bound. Its shape comes from its own `Invoke` MethodDef rather than from type arguments,
        // and a shape this reader declines keeps the named delegate skip.
        if (MetadataHelpers.IsDelegate(mr, typeDef))
            return CustomDelegateType(mr, handle, typeDef, fullName);

        if (_enumTypes.TryGetValue(fullName, out var enumType))
        {
            if (enumType.Enum is not null)
                return new TypeRefOrDiag(new RirEnumType(ns, name), null, fullName);

            return new TypeRefOrDiag(null,
                new PendingDiagnostic(
                    "SKIPPED_UNSUPPORTED_ENUM",
                    $"enum `{fullName}` is not bridgeable: {enumType.Reason}",
                    "Use a non-[Flags] default-int enum with unique contiguous values from 0 through N-1."),
                fullName);
        }

        if (MetadataHelpers.IsEnum(mr, typeDef))
        {
            return new TypeRefOrDiag(null,
                new PendingDiagnostic(
                    "SKIPPED_UNSUPPORTED_ENUM",
                    $"enum `{fullName}` is not part of the bound extraction set",
                    "Bind the enum namespace and use a supported ordinal enum shape."),
                fullName);
        }

        // ADR-056: a struct candidate crosses the bridge as a decomposed RirStructType (never an
        // opaque handle — checked before _boundHandleTypeNames below), or is diagnosed as
        // unsupported, mirroring exactly what the enum branch above already does.
        if (_structTypes.TryGetValue(fullName, out var structType))
        {
            if (structType.Struct is not null)
                return new TypeRefOrDiag(new RirStructType(ns, name), null, fullName);

            return new TypeRefOrDiag(null,
                new PendingDiagnostic(
                    "SKIPPED_UNSUPPORTED_STRUCT",
                    $"struct `{fullName}` is not bridgeable: {structType.Reason}",
                    "See ADR-056 Decision 3a for the bridgeable struct shape."),
                fullName);
        }

        // If the type is a bound, wrapper-eligible class in this extraction run, it crosses the
        // bridge as an opaque GCHandle pointer (ADR-051 RirObjectHandleType).
        if (_boundHandleTypeNames.Contains(fullName))
            return new TypeRefOrDiag(new RirObjectHandleType(ns, name), null, fullName);

        // ADR-070 Decision 1: an admissible, bound interface crosses the bridge exactly like a
        // handle (checked after enum/struct/class-handle, before the final unbound fallback —
        // order is about keeping the existing branches untouched, not correctness: an interface is
        // never an enum or a struct).
        if (_boundInterfaceTypeNames.Contains(fullName))
            return new TypeRefOrDiag(new RirInterfaceType(ns, name), null, fullName);

        // Type is in the same assembly but is NOT a bound handle type or a bound interface
        // (excluded namespace, inadmissible interface, static class, value type, or ref struct
        // already handled above). Members that reference it are skipped with a diagnostic (ADR-051;
        // ADR-043 fail-fast contract).
        // ADR-070: an interface that IS bound but not itself admissible (Decision 6) gets an
        // interface-specific reason — "bind this type's namespace" is actively wrong there, the
        // namespace is already bound.
        bool isInadmissibleInterface = (typeDef.Attributes & System.Reflection.TypeAttributes.ClassSemanticsMask)
            == System.Reflection.TypeAttributes.Interface;
        return new TypeRefOrDiag(null,
            new PendingDiagnostic(
                "SKIPPED_UNBOUND_TYPE_REFERENCE",
                isInadmissibleInterface
                    ? $"type `{fullName}` is an interface, but is not admissible (ADR-070 Decision 6 " +
                      "— generic, empty, or every member is skipped) in this extraction run"
                    : $"type `{fullName}` is not a bridgeable bound class in this extraction run",
                isInadmissibleInterface
                    ? "Remove the disqualifying shape (generic parameter, zero admissible members) " +
                      "from this interface, or expose an equivalent static API."
                    : "Bind this type's namespace to make it a handle type, or expose an equivalent static API."),
            fullName);
    }

    // TypeRef — type defined in another assembly.
    public TypeRefOrDiag GetTypeFromReference(MetadataReader mr, TypeReferenceHandle handle, byte rawTypeKind)
    {
        var typeRef = mr.GetTypeReference(handle);
        var name = mr.GetString(typeRef.Name);
        var ns = mr.GetString(typeRef.Namespace);
        var fullName = string.IsNullOrEmpty(ns) ? name : $"{ns}.{name}";

        // System.String is the only external reference type in the v1 vocabulary.
        if (fullName == "System.String")
            return new TypeRefOrDiag(new RirStringType(), null, "string");

        // ADR-152: non-generic `Task` is an async shape, not an unbound handle. It never reached
        // `IsAsyncType` before (that check only runs for a null TypeRef with a raw name, which the
        // GENERIC instantiation path produces), so it was reported as
        // `SKIPPED_UNBOUND_TYPE_REFERENCE`, a diagnostic that told the user to bind
        // System.Private.CoreLib. Non-generic `ValueTask` is still out of v1 scope, but it is out
        // of scope as an ASYNC shape, so it moves onto the async info diagnostic too.
        if (fullName == "System.Threading.Tasks.Task")
            return new TypeRefOrDiag(new RirAsyncType(RirVoidType.Instance), null, fullName);

        // ADR-158: a non-generic BCL delegate (`System.Action`, `System.EventHandler`, a thread or
        // timer callback) is a TypeReference, not a TypeSpec, so it never reaches the generic arm.
        // Same misfiling `Task` had before ADR-152, and the same fix.
        if (IsDelegateDefinitionName(fullName))
            return DelegateFromDefinition(fullName, ImmutableArray<TypeRefOrDiag>.Empty);

        // ADR-153: a CancellationToken is not an unbound handle either. Admissibility is a
        // property of the whole member (exactly one, on an async method), not of the type, so the
        // decoder hands back a marker and TryMapMethod decides.
        if (fullName == "System.Threading.CancellationToken")
            return new TypeRefOrDiag(RirCancellationTokenType.Instance, null, fullName);

        if (fullName == "System.Threading.Tasks.ValueTask")
            return new TypeRefOrDiag(null,
                new PendingDiagnostic(
                    "INFO_ASYNC_NOT_YET_MAPPED",
                    $"async return type `{fullName}` is not yet mapped in v1 (ADR-152 maps `Task` " +
                        "and `Task<T>` only)",
                    "Expose a `Task`-returning member instead; `ValueTask` is one more " +
                        "`RirAsyncKind` value in a later revision."),
                fullName);

        // All other external type references are outside the bound set and cannot be opaque
        // handles. Emit a diagnostic so the member skip is visible (ADR-051; replaces the
        // previous silent null,null for direct non-generic external type refs).
        // Note: for generic instantiations (Task<T>, List<T>, etc.) GetTypeFromReference is
        // called on the open generic base type, but GetGenericInstantiation deliberately drops
        // the diagnostic and returns null,null — those methods are still silently skipped, which
        // is the correct v1 behaviour for complex types.
        return new TypeRefOrDiag(null,
            new PendingDiagnostic(
                "SKIPPED_UNBOUND_TYPE_REFERENCE",
                $"type `{fullName}` is defined outside the bound assemblies and cannot be an opaque handle in this extraction run",
                "Include this type's assembly in the extraction run to bind it, or expose an equivalent static API."),
            fullName);
    }

    /// <summary>
    /// ADR-158: the delegate-shaped skip. One kind, one hint, from all three decoding routes (a
    /// package-declared delegate TypeDef, a non-generic BCL delegate TypeReference, and a generic
    /// BCL delegate TypeSpec), because the user-visible fact is the same in all three: this member
    /// takes or returns a delegate and no delegate shape is bound in this build. Replaces the two
    /// misleading diagnostics the shipped reader gave (`SKIPPED_UNBOUND_TYPE_REFERENCE`, which says
    /// to include System.Private.CoreLib, and `SKIPPED_UNBOUND_GENERIC_INSTANTIATION`, which says
    /// to expose a BCL collection).
    /// </summary>
    internal const string DelegateSkipKind = "SKIPPED_DELEGATE_SIGNATURE";

    private static PendingDiagnostic DelegatePending(string fullName) =>
        new(DelegateSkipKind,
            $"delegate type `{fullName}` is not a delegate shape this build binds: its `Invoke` " +
                "shape is not one this reader derives, or one of its positions is outside the v1 " +
                "delegate vocabulary (ADR-158)",
            "Expose an equivalent member that takes the values themselves, or a bound interface " +
                "whose Kotlin implementation plays the callback's part (ADR-085).");

    /// <summary>
    /// ADR-158: the BCL delegate definitions, by CLR full name. Keyed on the full name ONLY, never
    /// on the resolution scope, for the reason ADR-155 verified for collections: `Func`/`Action`
    /// resolve through the `System.Runtime` facade in some assemblies and `System.Private.CoreLib`
    /// in others, so an assembly-qualified match would silently miss half the table. Generic and
    /// non-generic names live in one set because the two decoding routes ask the same question.
    /// </summary>
    private static readonly HashSet<string> DelegateDefinitions = BuildDelegateDefinitions();

    private static HashSet<string> BuildDelegateDefinitions()
    {
        var names = new HashSet<string>(StringComparer.Ordinal)
        {
            "System.Action",
            "System.Delegate",
            "System.MulticastDelegate",
            "System.EventHandler",
            "System.AsyncCallback",
            "System.Threading.TimerCallback",
            "System.Threading.WaitCallback",
            "System.Threading.ThreadStart",
            "System.Threading.ParameterizedThreadStart",
            "System.Comparison`1",
            "System.Predicate`1",
            "System.Converter`2",
            "System.EventHandler`1",
        };

        // `Action`1..16` and `Func`1..17`, the arities the BCL actually declares.
        for (int arity = 1; arity <= 16; arity++) names.Add($"System.Action`{arity}");
        for (int arity = 1; arity <= 17; arity++) names.Add($"System.Func`{arity}");
        return names;
    }

    internal static bool IsDelegateDefinitionName(string? fullName) =>
        fullName is not null && DelegateDefinitions.Contains(fullName);

    /// <summary>
    /// ADR-158 Decision 8: the Invoke arity ceiling for a delegate slot. The mechanism is
    /// arity-generic (a six-parameter `staticCFunction`, ctx + 4 + errOut, was verified by spike on
    /// Kotlin 2.4.10 mingwX64) and the hard ABI limit is 22 (ADR-059), so this is policy: it keeps
    /// the generated surface to the shapes real APIs use. Deliberately separate from the interface
    /// bridge's own ceiling of 2, which this does not move.
    /// </summary>
    internal const int DelegateMaxArity = 4;

    /// <summary>
    /// ADR-158: the <c>Invoke</c> shape of a BCL delegate, derived POSITIONALLY from the closed type
    /// arguments, per definition. Returns false for a name whose shape this reader does not derive
    /// (<c>EventHandler</c>, the thread/timer callbacks, bare <c>Delegate</c>), which keeps the
    /// named skip. Called twice per delegate: once when the type ref is built, and once more after
    /// the ADR-053 nullability walk has replaced the type arguments, because the parameters and
    /// return are DERIVED and must be rebuilt from the annotated arguments rather than carried over.
    /// </summary>
    internal static bool TryDelegateShape(
        string definition,
        IReadOnlyList<RirTypeRef> typeArguments,
        out IReadOnlyList<RirTypeRef> parameters,
        out RirTypeRef returnType)
    {
        parameters = Array.Empty<RirTypeRef>();
        returnType = RirVoidType.Instance;

        if (definition == "System.Action") return true;

        if (definition.StartsWith("System.Action`", StringComparison.Ordinal))
        {
            parameters = typeArguments;
            return true;
        }

        if (definition.StartsWith("System.Func`", StringComparison.Ordinal))
        {
            if (typeArguments.Count == 0) return false;
            parameters = typeArguments.Take(typeArguments.Count - 1).ToList();
            returnType = typeArguments[^1];
            return true;
        }

        if (definition == "System.Predicate`1" && typeArguments.Count == 1)
        {
            parameters = typeArguments;
            returnType = new RirPrimitiveType("bool");
            return true;
        }

        if (definition == "System.Comparison`1" && typeArguments.Count == 1)
        {
            parameters = new[] { typeArguments[0], typeArguments[0] };
            returnType = new RirPrimitiveType("int");
            return true;
        }

        if (definition == "System.Converter`2" && typeArguments.Count == 2)
        {
            parameters = new[] { typeArguments[0] };
            returnType = typeArguments[1];
            return true;
        }

        return false;
    }

    /// <summary>
    /// ADR-158: the delegate type ref for a BCL definition, or the named skip. Every argument must
    /// already have resolved to a v1 type ref: an async argument (<c>Func&lt;Task&lt;int&gt;&gt;</c>)
    /// or anything else outside the generic-argument vocabulary keeps the skip, so an async delegate
    /// never half-binds. The arity ceiling is checked here so the reason names it.
    /// </summary>
    private TypeRefOrDiag DelegateFromDefinition(
        string definition, ImmutableArray<TypeRefOrDiag> typeArguments)
    {
        var args = new List<RirTypeRef>(typeArguments.Length);
        foreach (var arg in typeArguments)
        {
            if (arg.TypeRef is null || !IsV1GenericTypeArgument(arg.TypeRef))
                return new TypeRefOrDiag(null, DelegatePending(definition), definition);

            args.Add(arg.TypeRef);
        }

        if (!TryDelegateShape(definition, args, out var parameters, out var returnType))
            return new TypeRefOrDiag(null, DelegatePending(definition), definition);

        if (parameters.Count > DelegateMaxArity)
            return new TypeRefOrDiag(null,
                new PendingDiagnostic(
                    DelegateSkipKind,
                    $"delegate `{definition}` takes {parameters.Count} arguments, above the v1 " +
                        $"delegate ceiling of {DelegateMaxArity} (ADR-158 Decision 8)",
                    $"Expose a delegate with at most {DelegateMaxArity} parameters, or pass the " +
                        "values through a bound class."),
                definition);

        return new TypeRefOrDiag(
            new RirDelegateType(definition, args, parameters, returnType), null, definition);
    }

    /// <summary>
    /// ADR-158: guards the recursion in <see cref="CustomDelegateType"/>. A package-declared
    /// delegate whose own <c>Invoke</c> mentions a delegate (`delegate int Rec(Rec r)`, or merely
    /// `delegate void Outer(Transform t)`) would otherwise re-enter this decoder for a delegate
    /// TypeDef while the outer decode is still in flight, and a self-referential one would not
    /// terminate at all. A nested delegate is out of v1 scope anyway (a slot cannot mint a bridge
    /// from inside a bridge), so re-entry takes the named skip immediately.
    /// </summary>
    private bool _decodingDelegateInvoke;

    /// <summary>
    /// ADR-158: the delegate type ref for a PACKAGE-DECLARED delegate, decoded from its own
    /// <c>Invoke</c> MethodDef rather than from type arguments (it has none: `delegate int
    /// Transform(int value)` is not generic). Everything this reader declines keeps the named
    /// delegate skip with a reason that says which rule refused it, because the alternative is a
    /// member vanishing from the bound surface with nothing said.
    ///
    /// Nullability is resolved per Invoke position through the ADR-053 chain with the Invoke
    /// MethodDef as the method tier and the delegate TypeDef as the type tier, which is where a
    /// custom delegate's own annotations live (the USING parameter's bytes annotate the delegate
    /// REFERENCE, one node, and are applied later by the ADR-072 pre-order walk). Omitting this
    /// would be silent: every `string?` Invoke parameter would bind non-null.
    /// </summary>
    private TypeRefOrDiag CustomDelegateType(
        MetadataReader mr, TypeDefinitionHandle handle, TypeDefinition typeDef, string fullName)
    {
        TypeRefOrDiag Skip(string reason) =>
            new(null,
                new PendingDiagnostic(
                    DelegateSkipKind,
                    $"delegate `{fullName}` {reason}",
                    "Expose an equivalent member whose delegate is one of the bound shapes, or a " +
                        "bound interface whose Kotlin implementation plays the callback's part " +
                        "(ADR-085)."),
                fullName);

        if (_decodingDelegateInvoke)
            return Skip("appears inside another delegate's `Invoke` signature, which is outside v1 " +
                "scope (a delegate slot cannot itself mint a delegate)");

        if (typeDef.GetGenericParameters().Count > 0)
            return Skip("is generic, which is outside v1 scope: its Invoke shape would differ per " +
                "instantiation");

        if (!typeDef.GetDeclaringType().IsNil)
            return Skip("is a nested type, which is outside v1 scope: it has no namespace of its " +
                "own to carry the generated Kotlin typealias");

        MethodDefinition? invoke = null;
        MethodDefinitionHandle invokeHandle = default;
        foreach (var methodHandle in typeDef.GetMethods())
        {
            var method = mr.GetMethodDefinition(methodHandle);
            if (mr.GetString(method.Name) != "Invoke") continue;
            invoke = method;
            invokeHandle = methodHandle;
            break;
        }

        if (invoke is null)
            return Skip("declares no `Invoke` method, so its signature cannot be read");

        MethodSignature<TypeRefOrDiag> signature;
        _decodingDelegateInvoke = true;
        try
        {
            signature = invoke.Value.DecodeSignature(this, genericContext: null);
        }
        finally
        {
            _decodingDelegateInvoke = false;
        }

        if (signature.GenericParameterCount > 0)
            return Skip("has a generic `Invoke`, which is outside v1 scope");

        if (signature.ParameterTypes.Length > DelegateMaxArity)
            return Skip($"takes {signature.ParameterTypes.Length} arguments, above the v1 delegate " +
                $"ceiling of {DelegateMaxArity} (ADR-158 Decision 8)");

        // Parameter rows carry the per-position NullableAttribute; sequence number 0 is the return.
        // A position with no row at all is normal (the common case for the return), and the method
        // and type context tiers still apply to it.
        var rows = new Dictionary<int, ParameterHandle>();
        foreach (var paramHandle in invoke.Value.GetParameters())
            rows[mr.GetParameter(paramHandle).SequenceNumber] = paramHandle;

        TypeRefOrDiag? Resolve(TypeRefOrDiag decoded, int sequenceNumber, out RirTypeRef? resolved)
        {
            resolved = null;
            if (decoded.TypeRef is null)
                return Skip($"has an `Invoke` position of type `{decoded.RawTypeName ?? "?"}`, " +
                    "outside the v1 delegate vocabulary (a `ref`/`out`/`in` parameter, an array, a " +
                    "pointer, `object`, a struct, a collection or another delegate)");

            EntityHandle memberHandle = rows.TryGetValue(sequenceNumber, out var row)
                ? row
                : default;
            var resolution = NullabilityHelpers.ResolveTree(
                mr, decoded.TypeRef, memberHandle, invokeHandle, handle);
            if (resolution.Type is null)
                return Skip("has an `Invoke` position whose nullable annotations this reader " +
                    "refuses to guess at (ADR-072 Decision 7)");

            resolved = resolution.Type;
            return null;
        }

        var parameters = new List<RirTypeRef>(signature.ParameterTypes.Length);
        for (int i = 0; i < signature.ParameterTypes.Length; i++)
        {
            var skipped = Resolve(signature.ParameterTypes[i], i + 1, out var resolvedParam);
            if (skipped is not null) return skipped;
            if (!IsV1GenericTypeArgument(resolvedParam!))
                return Skip("has an `Invoke` parameter outside the v1 delegate vocabulary: only a " +
                    "primitive, string, bound enum, bound class handle or bound interface crosses a " +
                    "delegate slot");

            parameters.Add(resolvedParam!);
        }

        RirTypeRef returnType;
        if (signature.ReturnType.TypeRef is RirVoidType)
        {
            returnType = RirVoidType.Instance;
        }
        else
        {
            var skipped = Resolve(signature.ReturnType, 0, out var resolvedReturn);
            if (skipped is not null) return skipped;
            if (!IsV1GenericTypeArgument(resolvedReturn!))
                return Skip("has an `Invoke` return outside the v1 delegate vocabulary: only " +
                    "`void`, a primitive, string, bound enum, bound class handle or bound interface " +
                    "crosses a delegate slot");

            returnType = resolvedReturn!;
        }

        return new TypeRefOrDiag(
            new RirDelegateType(fullName, Array.Empty<RirTypeRef>(), parameters, returnType),
            null,
            fullName);
    }

    private static PendingDiagnostic CancellationTokenPending(string reason) =>
        new(CancellationTokenDiagnostics.Kind, reason, CancellationTokenDiagnostics.Hint);

    // TypeSpec — instantiated or modified types (generic instantiations, arrays, etc.).
    public TypeRefOrDiag GetTypeFromSpecification(
        MetadataReader mr, object? genericContext, TypeSpecificationHandle handle, byte rawTypeKind)
    {
        // TypeSpec covers generic instantiations like Task<T>, List<string>, etc.
        // We let the decoder recurse — the result comes back via GetGenericInstantiation.
        var spec = mr.GetTypeSpecification(handle);
        return spec.DecodeSignature(this, genericContext);
    }

    // Generic instantiation e.g. Task<int>, IEnumerable<string>, Box<int>, List<int>.
    public TypeRefOrDiag GetGenericInstantiation(TypeRefOrDiag genericType, ImmutableArray<TypeRefOrDiag> typeArguments)
    {
        var rawName = genericType.RawTypeName;

        // ADR-158: a generic delegate instantiation. Two sources, one outcome: a BCL name from the
        // table (`Func`2`, `Action`1`, `Predicate`1`), or a package-declared generic delegate,
        // whose own definition already came back from GetTypeFromDefinition carrying the delegate
        // diagnostic. Placed FIRST, before the ADR-072 bound-definition branch and the ADR-155
        // collection branch, so a closed generic custom delegate can never be mistaken for a
        // generic class with a witness bridge.
        if (IsDelegateDefinitionName(rawName))
            return DelegateFromDefinition(rawName!, typeArguments);

        if (genericType.Diagnostic is { Kind: DelegateSkipKind })
            return new TypeRefOrDiag(null, genericType.Diagnostic, rawName);

        // ADR-153: `CancellationToken?` is `Nullable<CancellationToken>`, a GENERICINST that never
        // reaches the plain TypeReference branch (spike-verified). It is out of scope, but it is
        // out of scope AS A TOKEN, so it gets the token diagnostic rather than the generic one,
        // which would otherwise blame the BCL for not being a bound assembly.
        if (typeArguments.Any(a => a.TypeRef is RirCancellationTokenType))
            return new TypeRefOrDiag(null, CancellationTokenPending(
                $"`{rawName}` wraps a CancellationToken; only a plain, non-nullable token is " +
                    "mapped in v1 (ADR-153)"), rawName);

        // ADR-152: `Task<T>` with one admissible argument becomes the reader-internal async
        // wrapper, which `TryMapMethod` unwraps after nullability resolution. Every other async
        // shape (`ValueTask`, `ValueTask<T>`, `IAsyncEnumerable<T>`, and a `Task<T>` whose
        // argument is outside the v1 return vocabulary) keeps the informational skip.
        if (rawName == "System.Threading.Tasks.Task`1" && typeArguments.Length == 1)
        {
            var awaited = typeArguments[0];
            if (awaited.Diagnostic is not null) return new TypeRefOrDiag(null, awaited.Diagnostic, rawName);
            // ADR-155: `Task<IReadOnlyList<T>>` is OUT of v1. Falling through to the async-shape
            // branch below keeps the existing `INFO_ASYNC_NOT_YET_MAPPED` rather than inventing a
            // second name for it, and the nullable bytes ([1, 1, 2]: Task, collection, element)
            // compose without change for whoever lifts the deferral.
            if (awaited.TypeRef is not null and not RirAsyncType and not RirCollectionType)
                return new TypeRefOrDiag(new RirAsyncType(awaited.TypeRef), null, rawName);
        }

        // ADR-156: `IAsyncEnumerable<T>` with one admissible element becomes the SAME reader
        // wrapper with a different kind, so it counts as one annotatable node exactly as
        // `Task<T>` does and `TryMapMethod` unwraps it through the same path. The
        // `not RirAsyncType` guard is load-bearing and is why this is not a one-line addition to
        // the branch above: without it `IAsyncEnumerable<Task<T>>` would bind with `Task<T>` as
        // its ELEMENT type, silently, instead of staying skipped.
        if (rawName == "System.Collections.Generic.IAsyncEnumerable`1" && typeArguments.Length == 1)
        {
            var element = typeArguments[0];
            if (element.Diagnostic is not null) return new TypeRefOrDiag(null, element.Diagnostic, rawName);
            if (element.TypeRef is not null and not RirAsyncType)
                return new TypeRefOrDiag(
                    new RirAsyncType(element.TypeRef, "async_enumerable"), null, rawName);
        }

        // Async shapes — informational (not a structural skip).
        if (IsAsyncTypeName(rawName))
            return new TypeRefOrDiag(null, null, rawName);

        // ADR-072 Decision 2/9: the verified discriminator. A generic definition BOUND in this
        // extraction run resolves GetTypeFromDefinition to a non-null RirObjectHandleType (the open
        // definition IS a class in _boundHandleTypeNames, arity-mangled name and all); a BCL/
        // external definition (List<T>, Dictionary<K,V>, ...) arrives with a null TypeRef instead.
        if (genericType.TypeRef is RirObjectHandleType handleRef)
        {
            // Decision 6: validate every type argument against the v1 vocabulary before building
            // the instance. A single disqualifying argument (a nested generic instantiation, a
            // struct, an array, a ref struct, an unresolved type parameter, or an unbound external
            // type) disqualifies the WHOLE instantiation. The caller (TryMapMethod/
            // TryMapConstructor/TryDecodePropertyType) already treats a non-null Diagnostic as
            // "skip this member entirely", which is exactly the ADR's rule.
            var mappedArgs = new List<RirTypeRef>(typeArguments.Length);
            foreach (var arg in typeArguments)
            {
                if (arg.TypeRef is null || !IsV1GenericTypeArgument(arg.TypeRef))
                {
                    return new TypeRefOrDiag(null,
                        new PendingDiagnostic(
                            "SKIPPED_GENERIC_TYPE_ARGUMENT",
                            $"type argument `{arg.RawTypeName ?? "?"}` of `{rawName}` is outside the " +
                                "v1 generic type-argument vocabulary (ADR-072 Decision 6): only a " +
                                "primitive, string, bound enum, bound class handle, bound interface, " +
                                "or (inside the definition's own members) the definition's own type " +
                                "parameter is admissible.",
                            "Replace this type argument with one from the v1 vocabulary, or expose " +
                                "an equivalent C# adapter."),
                        rawName);
                }

                mappedArgs.Add(arg.TypeRef);
            }

            return new TypeRefOrDiag(
                new RirGenericInstanceType(handleRef.Namespace, handleRef.Name, mappedArgs),
                null,
                rawName);
        }

        // ADR-155: a MAPPED BCL collection definition. Matched on namespace + name only, never on
        // the resolution scope: `IReadOnlyList`1` resolves to System.Runtime while `List`1`,
        // `Dictionary`2` and `HashSet`1` resolve to System.Collections, so an assembly-qualified
        // match would silently miss half the table. This branch sits between the ADR-072 bound-
        // definition branch above and Decision 9's diagnostic below, which is the only place the
        // instantiation is known to be external AND known by name.
        if (rawName is not null && CollectionDefinitions.TryGetValue(rawName, out var collection)
            && typeArguments.Length == collection.Arity)
        {
            var elements = new List<RirTypeRef>(typeArguments.Length);
            foreach (var arg in typeArguments)
            {
                // Refused BY NAME here rather than by propagating the argument's own diagnostic:
                // `List<int?>` is `List<Nullable<int>>`, whose inner instantiation would otherwise
                // blame the BCL (ADR-072 Decision 9) for what is really an element this bridge
                // cannot carry.
                if (arg.TypeRef is null || !IsV1CollectionElement(arg.TypeRef))
                {
                    return new TypeRefOrDiag(null,
                        new PendingDiagnostic(
                            "SKIPPED_COLLECTION_ELEMENT",
                            $"element `{arg.RawTypeName ?? "?"}` of `{rawName}` is outside the v1 " +
                                "collection-element vocabulary (ADR-155): only a primitive, " +
                                "string, bound enum, bound class handle or bound interface is " +
                                "admissible. Struct elements, nested collections, `Nullable<T>` " +
                                "elements, bound generic instances, type parameters and `object` " +
                                "are deferred.",
                            "Expose a collection of a primitive, string, bound enum, bound class " +
                                "or bound interface, or an equivalent C# adapter."),
                        rawName);
                }

                elements.Add(arg.TypeRef);
            }

            return new TypeRefOrDiag(
                new RirCollectionType(collection.Kind, rawName, elements), null, rawName);
        }

        // ADR-072 Decision 9: the definition lives outside the bound assemblies (Queue<int>,
        // ImmutableArray<string>, ...). No members are ever extracted for such a definition, so
        // binding it as a handle would produce a value with nothing on it. Diagnosed rather than
        // silently dropped (this used to be a deliberate, undiagnosed drop).
        return new TypeRefOrDiag(null,
            new PendingDiagnostic(
                "SKIPPED_UNBOUND_GENERIC_INSTANTIATION",
                $"instantiation of `{rawName}`: its generic definition lives outside the bound " +
                    "assemblies, so it has no extracted members and cannot be bound as a handle " +
                    "(ADR-072 Decision 9)",
                "Expose one of the mapped BCL collection types (IEnumerable<T>, " +
                    "IReadOnlyCollection<T>, IReadOnlyList<T>, ICollection<T>, IList<T>, List<T>, " +
                    "IReadOnlySet<T>, ISet<T>, HashSet<T>, IReadOnlyDictionary<K,V>, " +
                    "IDictionary<K,V>, Dictionary<K,V>) (ADR-155), or an equivalent adapter with a " +
                    "concrete element type."),
            rawName ?? "?");
    }

    /// <summary>
    /// ADR-155: the BCL collection definitions that cross as a Kotlin collection, by CLR name and
    /// the Kotlin container each maps to. Deliberately keyed on the full name only; see the branch
    /// in <see cref="GetGenericInstantiation"/> for why the resolution scope is not part of the key.
    /// </summary>
    private static readonly Dictionary<string, (string Kind, int Arity)> CollectionDefinitions =
        new(StringComparer.Ordinal)
        {
            ["System.Collections.Generic.IEnumerable`1"] = ("list", 1),
            ["System.Collections.Generic.IReadOnlyCollection`1"] = ("list", 1),
            ["System.Collections.Generic.IReadOnlyList`1"] = ("list", 1),
            ["System.Collections.Generic.ICollection`1"] = ("list", 1),
            ["System.Collections.Generic.IList`1"] = ("list", 1),
            ["System.Collections.Generic.List`1"] = ("list", 1),
            ["System.Collections.Generic.IReadOnlySet`1"] = ("set", 1),
            ["System.Collections.Generic.ISet`1"] = ("set", 1),
            ["System.Collections.Generic.HashSet`1"] = ("set", 1),
            ["System.Collections.Generic.IReadOnlyDictionary`2"] = ("map", 2),
            ["System.Collections.Generic.IDictionary`2"] = ("map", 2),
            ["System.Collections.Generic.Dictionary`2"] = ("map", 2),
        };

    /// <summary>
    /// ADR-155's v1 element vocabulary: ADR-072 Decision 6's type-argument vocabulary MINUS the
    /// type parameter (a type-parameter element inside a generic class is deferred, since it has
    /// no slot encoding until the class is instantiated).
    /// </summary>
    private static bool IsV1CollectionElement(RirTypeRef type) => type switch
    {
        RirPrimitiveType or RirStringType or RirEnumType or RirObjectHandleType
            or RirInterfaceType => true,
        _ => false,
    };

    /// <summary>ADR-072 Decision 6: the v1 vocabulary for a generic type argument. A primitive,
    /// string, bound enum, bound class handle, bound interface, or (only meaningful while decoding
    /// the generic definition's own members) that definition's own type parameter. Explicitly
    /// EXCLUDED, each disqualifying the whole instantiation: a nested generic instantiation
    /// (<see cref="RirGenericInstanceType"/>, load-bearing for Decision 2's termination argument), a
    /// struct (<see cref="RirStructType"/>), and <see cref="RirVoidType"/>.</summary>
    private static bool IsV1GenericTypeArgument(RirTypeRef type) => type switch
    {
        RirPrimitiveType or RirStringType or RirEnumType or RirObjectHandleType or RirInterfaceType
            or RirTypeParameterType => true,
        _ => false,
    };

    // Open generic type parameter (T, TKey, TValue, etc.) at the TYPE level (`!0`).
    public TypeRefOrDiag GetGenericTypeParameter(object? genericContext, int index)
    {
        // ADR-072 Decision 3: while decoding a generic type's OWN member signatures, `!index`
        // resolves to that type's own declared parameter: a real, representable Kotlin type
        // parameter, not an unresolvable open reference.
        if (_declaringTypeParameters is not null && index >= 0 && index < _declaringTypeParameters.Count)
        {
            var name = _declaringTypeParameters[index];
            return new TypeRefOrDiag(new RirTypeParameterType(index, name), null, name);
        }

        return new TypeRefOrDiag(null,
            new PendingDiagnostic(
                "SKIPPED_OPEN_GENERIC",
                "open generic type parameter in signature — no concrete type at code-generation time",
                "Expose a concrete overload in a C# adapter shim."),
            $"T{index}");
    }

    public TypeRefOrDiag GetGenericMethodParameter(object? genericContext, int index)
    {
        return new TypeRefOrDiag(null,
            new PendingDiagnostic(
                "SKIPPED_OPEN_GENERIC",
                "open generic method parameter in signature — no concrete type at code-generation time",
                "Expose a concrete overload in a C# adapter shim."),
            $"M{index}");
    }

    // Modified types (e.g. volatile, required/optional modifiers).
    public TypeRefOrDiag GetModifiedType(TypeRefOrDiag modifier, TypeRefOrDiag unmodifiedType, bool isRequired)
    {
        // DynamicAttribute manifests as a required/optional modifier in some scenarios,
        // but more commonly it appears as a custom attribute. Check modifier name.
        if (modifier.RawTypeName == DynamicAttributeFullName)
        {
            return new TypeRefOrDiag(null,
                new PendingDiagnostic(
                    "SKIPPED_DYNAMIC",
                    "dynamic type — DLR late-binding cannot be represented in a static C ABI signature",
                    "Replace the dynamic parameter with a concrete type in a C# adapter shim."),
                "dynamic");
        }

        return unmodifiedType;
    }

    // Pointer types — not in v1 vocabulary.
    public TypeRefOrDiag GetPointerType(TypeRefOrDiag elementType) =>
        new TypeRefOrDiag(null, null, elementType.RawTypeName + "*");

    // ByReference types (ref T) — not in v1 vocabulary.
    public TypeRefOrDiag GetByReferenceType(TypeRefOrDiag elementType) =>
        new TypeRefOrDiag(null, null, "ref " + elementType.RawTypeName);

    // Arrays, not in v1 vocabulary. ADR-155: deferred WITH A NAME. An array used to reach the
    // caller as (null, null, raw), which is a silent drop: the member vanished from the bound
    // surface with no diagnostic at all. `byte[]` wants the ADR-151 blit rather than the slot
    // buffer, so the whole family stays deferred, but it is now reported.
    public TypeRefOrDiag GetArrayType(TypeRefOrDiag elementType, ArrayShape shape) =>
        ArrayPending(elementType.RawTypeName + "[]");

    public TypeRefOrDiag GetSZArrayType(TypeRefOrDiag elementType) =>
        ArrayPending(elementType.RawTypeName + "[]");

    private static TypeRefOrDiag ArrayPending(string rawName) =>
        new(null,
            new PendingDiagnostic(
                "SKIPPED_ARRAY",
                $"`{rawName}`: arrays are deferred (ADR-155). The Kotlin type for an array is its " +
                    "own decision, and `byte[]` wants the ADR-151 blit rather than a slot buffer.",
                "Expose IReadOnlyList<T> (or another mapped BCL collection) instead of an array."),
            rawName);

    // FunctionPointer — not in v1 vocabulary.
    public TypeRefOrDiag GetFunctionPointerType(MethodSignature<TypeRefOrDiag> signature) =>
        new TypeRefOrDiag(null, null, "delegate*");

    // Pinned — pass through.
    public TypeRefOrDiag GetPinnedType(TypeRefOrDiag elementType) => elementType;

    // ---------------------------------------------------------------------------
    // Private helpers
    // ---------------------------------------------------------------------------

    private static bool IsAsyncTypeName(string? name)
    {
        if (name is null) return false;
        return name is "System.Threading.Tasks.Task"
            or "System.Threading.Tasks.Task`1"
            or "System.Threading.Tasks.ValueTask"
            or "System.Threading.Tasks.ValueTask`1"
            or "System.Collections.Generic.IAsyncEnumerable`1";
    }
}

// ---------------------------------------------------------------------------
// RIR model (mirrors RirModel.kt exactly — field names and "kind" values)
// ---------------------------------------------------------------------------

[JsonPolymorphic(TypeDiscriminatorPropertyName = "kind")]
[JsonDerivedType(typeof(RirClass), "class")]
[JsonDerivedType(typeof(RirInterface), "interface")]
[JsonDerivedType(typeof(RirEnum), "enum")]
[JsonDerivedType(typeof(RirStruct), "struct")]
internal abstract class RirType
{
    public abstract string Name { get; }
}

internal sealed class RirClass : RirType
{
    public RirClass(
        string name,
        bool isAbstract,
        bool isStatic,
        IReadOnlyList<RirMethod> methods,
        IReadOnlyList<RirProperty> properties,
        IReadOnlyList<RirConstructor>? constructors = null,
        IReadOnlyList<string>? interfaces = null,
        IReadOnlyList<string>? typeParameters = null,
        IReadOnlyList<RirInstantiation>? instantiations = null)
    {
        Name = name;
        IsAbstract = isAbstract;
        IsStatic = isStatic;
        Methods = methods;
        Properties = properties;
        Constructors = constructors ?? Array.Empty<RirConstructor>();
        Interfaces = interfaces ?? Array.Empty<string>();
        TypeParameters = typeParameters ?? Array.Empty<string>();
        Instantiations = instantiations ?? Array.Empty<RirInstantiation>();
    }

    public override string Name { get; }
    public bool IsAbstract { get; }
    /// <summary>True when the C# class is <c>abstract sealed</c> (static) in ECMA-335 (ADR-051).</summary>
    public bool IsStatic { get; }
    public IReadOnlyList<RirMethod> Methods { get; }
    public IReadOnlyList<RirProperty> Properties { get; }
    /// <summary>
    /// Every independently bridgeable public instance <c>.ctor</c> (ADR-057). Empty for static
    /// classes, interfaces, abstract classes, and classes with no public instance constructor.
    /// </summary>
    public IReadOnlyList<RirConstructor> Constructors { get; }
    /// <summary>
    /// ADR-070 Decision 5: every interface this class implements, from
    /// <c>TypeDefinition.GetInterfaceImplementations()</c> (verified to be the FULL TRANSITIVE
    /// closure for a class), each "{Namespace}.{Name}". Unfiltered — whether a given entry is
    /// itself admissible and bound is a Kotlin-side (Gradle plugin) concern.
    /// </summary>
    public IReadOnlyList<string> Interfaces { get; }
    /// <summary>
    /// ADR-072 Decision 3/8: generic parameter names, verbatim from <c>GenericParam.Name</c>, in
    /// declared order (<c>["T"]</c>, or <c>["TKey","TValue"]</c> for arity 2). Empty for a
    /// non-generic class (the overwhelming majority).
    /// </summary>
    public IReadOnlyList<string> TypeParameters { get; }
    /// <summary>
    /// ADR-072 Decision 2: the closed instantiations of this generic definition discovered by the
    /// reader's Phase A/B fixed-point enumeration. Empty for a non-generic class, and ALSO empty for
    /// a generic definition with zero discovered instantiations. Decision 10: such a definition
    /// emits NOTHING at all (see the <c>INFO_UNINSTANTIATED_GENERIC_TYPE</c> guard in
    /// <c>ProcessType</c>), so this field is never observed empty for a type that reached the RIR
    /// with a non-empty <see cref="TypeParameters"/>.
    /// </summary>
    public IReadOnlyList<RirInstantiation> Instantiations { get; }
}

/// <summary>
/// ADR-072 Decision 3: one closed instantiation of a generic <see cref="RirClass"/>, positionally
/// matching that class's own <see cref="RirClass.TypeParameters"/> (same arity, same order).
/// </summary>
internal sealed class RirInstantiation
{
    public RirInstantiation(IReadOnlyList<RirTypeRef> typeArguments) => TypeArguments = typeArguments;
    public IReadOnlyList<RirTypeRef> TypeArguments { get; }
}

internal sealed class RirInterface : RirType
{
    public RirInterface(
        string name,
        IReadOnlyList<RirMethod> methods,
        IReadOnlyList<RirProperty> properties,
        IReadOnlyList<string>? interfaces = null)
    {
        Name = name;
        Methods = methods;
        Properties = properties;
        Interfaces = interfaces ?? Array.Empty<string>();
    }

    public override string Name { get; }
    public IReadOnlyList<RirMethod> Methods { get; }
    public IReadOnlyList<RirProperty> Properties { get; }
    /// <summary>
    /// ADR-070 Decision 5: base interfaces this interface directly extends (verified: unlike a
    /// class, an interface's own InterfaceImpl table lists only its DIRECT bases), each
    /// "{Namespace}.{Name}". Unfiltered, same as <see cref="RirClass.Interfaces"/>.
    /// </summary>
    public IReadOnlyList<string> Interfaces { get; }
}

internal sealed class RirEnum : RirType
{
    public RirEnum(string name, IReadOnlyList<RirEnumEntry> entries)
    {
        Name = name;
        Entries = entries;
    }

    public override string Name { get; }
    public IReadOnlyList<RirEnumEntry> Entries { get; }
}

internal sealed class RirEnumEntry
{
    public RirEnumEntry(string name, int ordinal)
    {
        Name = name;
        Ordinal = ordinal;
    }

    public string Name { get; }
    public int Ordinal { get; }
}

/// <summary>
/// ADR-058: how a Shape B struct's Kotlin surface is reconstructed from wire components on the C#
/// side. Mirrors <c>RirStructShape</c> in <c>RirModel.kt</c> exactly, including its two
/// <c>"kind"</c>-style JSON string values (<see cref="RirStructShapeJsonConverter"/>). Defaults to
/// <see cref="Constructor"/> on both sides so old <c>reverse-ir.json</c> without a <c>shape</c>
/// field still parses as a Shape A struct.
/// </summary>
[JsonConverter(typeof(RirStructShapeJsonConverter))]
internal enum RirStructShape
{
    /// <summary>Components are the state constructor's parameters; C# reconstructs with <c>new T(a, b)</c>.</summary>
    Constructor,
    /// <summary>Components are the settable public state; C# reconstructs with <c>new T { A = a, B = b }</c>.</summary>
    Initializer,
}

/// <summary>
/// Hand-written rather than <c>JsonStringEnumConverter</c>: the ADR-058 JSON contract (mirroring
/// <c>RirModel.kt</c>'s <c>@SerialName</c>) is the exact lower-case strings <c>"constructor"</c> /
/// <c>"initializer"</c>, and this is compatible with the source-generated
/// <see cref="RirJsonContext"/> without needing a naming-policy-aware generic converter.
/// </summary>
internal sealed class RirStructShapeJsonConverter : JsonConverter<RirStructShape>
{
    public override RirStructShape Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
    {
        var value = reader.GetString();
        return value switch
        {
            "constructor" => RirStructShape.Constructor,
            "initializer" => RirStructShape.Initializer,
            _ => throw new JsonException($"unknown RirStructShape '{value}'"),
        };
    }

    public override void Write(Utf8JsonWriter writer, RirStructShape value, JsonSerializerOptions options)
    {
        writer.WriteStringValue(value switch
        {
            RirStructShape.Constructor => "constructor",
            RirStructShape.Initializer => "initializer",
            _ => throw new ArgumentOutOfRangeException(nameof(value), value, "unknown RirStructShape"),
        });
    }
}

/// <summary>
/// ADR-056/058: a C# struct that is bridgeable, either because it satisfies the Decision 3a
/// "Shape A" rules (a state constructor) or the ADR-058 "Shape B" rules (settable public fields /
/// auto-properties, no state constructor). Mirrors <c>RirStruct</c> in <c>RirModel.kt</c>
/// field-for-field. <see cref="Components"/> is the wire contract for value decomposition — from
/// the state constructor's parameters (<see cref="RirStructShape.Constructor"/>) or from the
/// struct's settable state in FieldDef order (<see cref="RirStructShape.Initializer"/>).
/// <see cref="Constructors"/> is always empty for <see cref="RirStructShape.Initializer"/> (ADR-058
/// Decision 4a — a Shape B struct has no state constructor by definition, so every public
/// constructor candidate is diagnosed, not bridged). <see cref="Methods"/> / <see cref="Properties"/>
/// carry the ADR-056 struct-members follow-up (ADR-014 reconstruct-on-call), which composes
/// identically for both shapes.
/// </summary>
internal sealed class RirStruct : RirType
{
    public RirStruct(
        string name,
        IReadOnlyList<RirStructComponent> components,
        RirStructShape shape = RirStructShape.Constructor,
        IReadOnlyList<RirConstructor>? constructors = null,
        IReadOnlyList<RirMethod>? methods = null,
        IReadOnlyList<RirProperty>? properties = null)
    {
        Name = name;
        Components = components;
        Shape = shape;
        Constructors = constructors ?? Array.Empty<RirConstructor>();
        Methods = methods ?? Array.Empty<RirMethod>();
        Properties = properties ?? Array.Empty<RirProperty>();
    }

    public override string Name { get; }
    public IReadOnlyList<RirStructComponent> Components { get; }
    public RirStructShape Shape { get; }
    public IReadOnlyList<RirConstructor> Constructors { get; }
    public IReadOnlyList<RirMethod> Methods { get; }
    public IReadOnlyList<RirProperty> Properties { get; }
}

/// <summary>
/// One component of a bridgeable struct (ADR-056). <see cref="Name"/> is the constructor
/// parameter name (drives the Kotlin property name); <see cref="ReadName"/> is the public
/// property used to read the value back, which may differ in case from <see cref="Name"/>
/// (verified: ctor `x` vs. property `X`). Mirrors <c>RirStructComponent</c> in
/// <c>RirModel.kt</c> field-for-field.
/// </summary>
internal sealed class RirStructComponent
{
    public RirStructComponent(string name, string readName, RirTypeRef type)
    {
        Name = name;
        ReadName = readName;
        Type = type;
    }

    public string Name { get; }
    public string ReadName { get; }
    public RirTypeRef Type { get; }
}

internal sealed class RirMethod
{
    public RirMethod(
        string name,
        RirTypeRef returnType,
        IReadOnlyList<RirParameter> parameters,
        bool isStatic,
        string managedSignature,
        string? asyncKind = null,
        int? cancellationToken = null)
    {
        Name = name;
        ReturnType = returnType;
        Parameters = parameters;
        IsStatic = isStatic;
        ManagedSignature = managedSignature;
        AsyncKind = asyncKind;
        CancellationToken = cancellationToken;
    }

    public string Name { get; }
    public RirTypeRef ReturnType { get; }
    public IReadOnlyList<RirParameter> Parameters { get; }
    public bool IsStatic { get; }
    public string ManagedSignature { get; }

    /// <summary>
    /// ADR-152: <c>"task"</c> when this method returns <c>Task</c> or <c>Task&lt;T&gt;</c> and
    /// binds as a Kotlin <c>suspend fun</c>; null for an ordinary synchronous method. When it is
    /// set, <see cref="ReturnType"/> is the AWAITED type (<c>void</c> for non-generic
    /// <c>Task</c>), not the task itself. An open enum (a string in the JSON contract, an enum in
    /// <c>RirModel.kt</c>) so <c>ValueTask</c> lands later as one more value, not a contract change.
    /// </summary>
    public string? AsyncKind { get; }

    /// <summary>
    /// ADR-153: the index in the C# parameter list where a single elided
    /// <c>CancellationToken</c> sat, or null when the method takes none. The token is absent from
    /// <see cref="Parameters"/>: the bridge owns it, the Kotlin caller never supplies one, and the
    /// generated C# shim inserts <c>cts.Token</c> back at exactly this index.
    /// </summary>
    public int? CancellationToken { get; }
}

internal sealed class RirProperty
{
    public RirProperty(
        string name, RirTypeRef type, bool isReadOnly, bool isStatic, bool isInitOnly = false)
    {
        Name = name;
        Type = type;
        IsReadOnly = isReadOnly;
        IsStatic = isStatic;
        IsInitOnly = isInitOnly;
    }

    public string Name { get; }
    public RirTypeRef Type { get; }
    public bool IsReadOnly { get; }
    public bool IsStatic { get; }

    /// <summary>
    /// The setter exists but is <c>init</c>-only (its return type carries
    /// <c>modreq(System.Runtime.CompilerServices.IsExternalInit)</c>), so the property is read-only
    /// after construction: <see cref="IsReadOnly"/> is also true. The flag is what lets the shim
    /// generator tell "init" apart from "no setter at all", which the ADR-085 Kotlin-implementable
    /// bridge needs: a bridge property with <c>set</c> is CS8854 and a get-only one is CS0535, so
    /// only an <c>init</c> accessor compiles.
    /// </summary>
    public bool IsInitOnly { get; }
}

internal sealed class RirParameter
{
    public RirParameter(string name, RirTypeRef type)
    {
        Name = name;
        Type = type;
    }

    public string Name { get; }
    public RirTypeRef Type { get; }
}

/// <summary>
/// A C# public instance constructor (ADR-052). Return is implicit — the enclosing
/// <see cref="RirClass"/>'s own <c>RirObjectHandleType</c> — so this is a distinct node rather
/// than reusing <see cref="RirMethod"/>, whose <c>ReturnType</c> is mandatory. Mirrors
/// <c>RirConstructor(parameters)</c> in <c>RirModel.kt</c> field-for-field.
/// </summary>
internal sealed class RirConstructor
{
    public RirConstructor(
        string managedSignature,
        IReadOnlyList<RirParameter> parameters,
        bool isState)
    {
        ManagedSignature = managedSignature;
        Parameters = parameters;
        IsState = isState;
    }

    public string ManagedSignature { get; }
    public IReadOnlyList<RirParameter> Parameters { get; }
    public bool IsState { get; }
}

[JsonPolymorphic(TypeDiscriminatorPropertyName = "kind")]
[JsonDerivedType(typeof(RirVoidType), "void")]
[JsonDerivedType(typeof(RirStringType), "string")]
[JsonDerivedType(typeof(RirPrimitiveType), "primitive")]
[JsonDerivedType(typeof(RirObjectHandleType), "handle")]
[JsonDerivedType(typeof(RirEnumType), "enum")]
[JsonDerivedType(typeof(RirStructType), "struct")]
[JsonDerivedType(typeof(RirInterfaceType), "interface")]
[JsonDerivedType(typeof(RirTypeParameterType), "typeparam")]
[JsonDerivedType(typeof(RirGenericInstanceType), "generic")]
[JsonDerivedType(typeof(RirCollectionType), "collection")]
[JsonDerivedType(typeof(RirDelegateType), "delegate")]
internal abstract class RirTypeRef { }

internal sealed class RirVoidType : RirTypeRef
{
    public static readonly RirVoidType Instance = new();
    private RirVoidType() { }
}

/// <summary>
/// ADR-153: a reader-internal marker for <c>System.Threading.CancellationToken</c>. It never
/// reaches <c>reverse-ir.json</c>: an admissible one is elided from the parameter list and
/// recorded as <c>RirMethod.CancellationToken</c> (the C# index the shim puts <c>cts.Token</c>
/// back at), and every other position is a named skip. A marker rather than a real
/// <c>RirTypeRef</c> subtype, so no exhaustive <c>when</c> over the Kotlin model moves.
/// </summary>
internal sealed class RirCancellationTokenType : RirTypeRef
{
    public static readonly RirCancellationTokenType Instance = new();
    private RirCancellationTokenType() { }
}

/// <summary>
/// ADR-153: the one named diagnostic every out-of-scope token position shares. Named, because the
/// diagnostic these used to get (<c>SKIPPED_UNBOUND_TYPE_REFERENCE</c>) tells the reader's user to
/// bind System.Private.CoreLib, which never makes a token bind.
/// </summary>
internal static class CancellationTokenDiagnostics
{
    internal const string Kind = "INFO_CANCELLATION_TOKEN_NOT_YET_MAPPED";

    internal const string Hint =
        "Expose an async (`Task`/`Task<T>`-returning) overload taking exactly one plain " +
        "`CancellationToken`; the bridge owns the token and supplies it.";
}

/// <summary>
/// Mirrors <c>RirStringType</c> in <c>RirModel.kt</c> field-for-field (ADR-053): <c>nullable</c>
/// reflects the C# <c>NullableAttribute</c>/<c>NullableContextAttribute</c> fallback chain
/// resolved for the specific slot (parameter, return, or property) this instance was built for.
/// The no-longer-a-singleton shape is deliberate: two <c>string</c> slots in the same signature
/// can have different nullability (e.g. <c>string Greet(string? name)</c>).
/// </summary>
internal sealed class RirStringType : RirTypeRef
{
    public RirStringType(bool nullable = false) => Nullable = nullable;
    public bool Nullable { get; }
}

internal sealed class RirPrimitiveType : RirTypeRef
{
    public RirPrimitiveType(string name) => Name = name;
    public string Name { get; }
}

/// <summary>
/// A reference to a bound C# class that crosses the bridge as an opaque
/// <see cref="System.Runtime.InteropServices.GCHandle"/> pointer (ADR-051).
/// Mirrors <c>RirObjectHandleType</c> in <c>RirModel.kt</c> field-for-field:
/// <c>namespace</c> and <c>name</c> (camelCase via the shared JSON context policy).
/// </summary>
internal sealed class RirObjectHandleType : RirTypeRef
{
    public RirObjectHandleType(string @namespace, string name, bool nullable = false)
    {
        Namespace = @namespace;
        Name = name;
        Nullable = nullable;
    }

    /// <summary>The C# namespace of the referenced type, e.g. <c>"Test.Text"</c>.</summary>
    public string Namespace { get; }

    /// <summary>The simple type name, e.g. <c>"Template"</c>.</summary>
    public string Name { get; }

    /// <summary>ADR-053: resolved from the member's own <c>NullableAttribute</c>, falling back to
    /// the enclosing method's/type's <c>NullableContextAttribute</c>, defaulting to <c>false</c>
    /// (non-null) when neither is present anywhere in the chain (oblivious).</summary>
    public bool Nullable { get; }
}

internal sealed class RirEnumType : RirTypeRef
{
    public RirEnumType(string @namespace, string name)
    {
        Namespace = @namespace;
        Name = name;
    }

    public string Namespace { get; }
    public string Name { get; }
}

/// <summary>
/// A reference to a bridgeable struct (ADR-056). Unlike <see cref="RirObjectHandleType"/>, this
/// never crosses the bridge as a pointer — the two generators expand it into its
/// <see cref="RirStruct.Components"/> at the ABI level (arguments in, out-pointers out). Carries
/// no <c>nullable</c> flag by design (ADR-056): a nullable value type is
/// <c>System.Nullable&lt;T&gt;</c>, a distinct closed generic struct, not an annotation on this
/// type ref. Mirrors <c>RirStructType</c> in <c>RirModel.kt</c> field-for-field.
/// </summary>
internal sealed class RirStructType : RirTypeRef
{
    public RirStructType(string @namespace, string name)
    {
        Namespace = @namespace;
        Name = name;
    }

    public string Namespace { get; }
    public string Name { get; }
}

/// <summary>
/// ADR-070 Decision 1: a reference to a bound, admissible C# interface. Wire-identical to
/// <see cref="RirObjectHandleType"/> (IntPtr from GCHandle.ToIntPtr(GCHandle.Alloc(obj)),
/// IntPtr.Zero for null) — the difference is entirely Kotlin-side: a value arriving at an
/// interface-typed position always wraps as the interface's own {Name}Handle implementation.
/// Mirrors <c>RirInterfaceType</c> in <c>RirModel.kt</c> field-for-field.
/// </summary>
internal sealed class RirInterfaceType : RirTypeRef
{
    public RirInterfaceType(string @namespace, string name, bool nullable = false)
    {
        Namespace = @namespace;
        Name = name;
        Nullable = nullable;
    }

    public string Namespace { get; }
    public string Name { get; }
    public bool Nullable { get; }
}

/// <summary>
/// ADR-072 Decision 3: a member type that IS a type parameter of its declaring generic type
/// (<see cref="Index"/> into that type's own <see cref="RirClass.TypeParameters"/>, <see cref="Name"/>
/// verbatim, e.g. "T"/"TKey"). Never nullable on its own: a type-parameter reference's
/// nullability, if any, comes from the substituted type argument at each instantiation (Decision 7),
/// not from this node. Mirrors <c>RirTypeParameterType</c> in <c>RirModel.kt</c> field-for-field.
/// </summary>
internal sealed class RirTypeParameterType : RirTypeRef
{
    public RirTypeParameterType(int index, string name)
    {
        Index = index;
        Name = name;
    }

    public int Index { get; }
    public string Name { get; }
}

/// <summary>
/// ADR-072 Decision 3: a member type that is a closed instantiation of a bound generic definition
/// (<see cref="Namespace"/>/<see cref="Name"/> identify the OPEN definition by its CLR name, e.g.
/// "Box`1"; Decision 10 strips the arity suffix at emission time, never here).
/// <see cref="Nullable"/> reflects this REFERENCE's own <c>NullableAttribute</c> payload
/// (<c>Box&lt;int&gt;?</c> vs <c>Box&lt;int&gt;</c>), independent of any of
/// <see cref="TypeArguments"/>' own nullability (<c>Box&lt;string?&gt;</c>). Mirrors
/// <c>RirGenericInstanceType</c> in <c>RirModel.kt</c> field-for-field.
/// </summary>
internal sealed class RirGenericInstanceType : RirTypeRef
{
    public RirGenericInstanceType(
        string @namespace, string name, IReadOnlyList<RirTypeRef> typeArguments, bool nullable = false)
    {
        Namespace = @namespace;
        Name = name;
        TypeArguments = typeArguments;
        Nullable = nullable;
    }

    public string Namespace { get; }
    public string Name { get; }
    public IReadOnlyList<RirTypeRef> TypeArguments { get; }
    public bool Nullable { get; }
}

/// <summary>
/// ADR-155: a mapped BCL collection in a C# signature, crossing as ONE pointer to a flat
/// <c>[count][8-byte slots]</c> buffer (a map interleaves key and value; <c>IntPtr.Zero</c> is a
/// null collection; a <c>0</c> slot is a null reference element). <see cref="Definition"/> is the
/// CLR name of the DECLARED definition, which the shim casts the container it built to, so C#
/// overload resolution picks the overload the thunk was made for. <see cref="Nullable"/> is this
/// REFERENCE's own annotation (<c>IReadOnlyList&lt;string&gt;?</c>), independent of the elements'
/// own (<c>IReadOnlyList&lt;string?&gt;</c>). Mirrors <c>RirCollectionType</c> in
/// <c>RirModel.kt</c> field-for-field.
/// </summary>
internal sealed class RirCollectionType : RirTypeRef
{
    public RirCollectionType(
        string collection, string definition, IReadOnlyList<RirTypeRef> typeArguments,
        bool nullable = false)
    {
        Collection = collection;
        Definition = definition;
        TypeArguments = typeArguments;
        Nullable = nullable;
    }

    /// <summary>The <c>RirCollectionKind</c> value: <c>"list"</c>, <c>"set"</c> or <c>"map"</c>.</summary>
    public string Collection { get; }

    public string Definition { get; }
    public IReadOnlyList<RirTypeRef> TypeArguments { get; }
    public bool Nullable { get; }
}

/// <summary>
/// ADR-158: a C# delegate in a signature, crossing as ONE transfer <c>GCHandle</c> over a
/// Kotlin-minted one-slot bridge. <see cref="Definition"/> is the CLR full name of the DECLARED
/// delegate (<c>System.Func`2</c>), which the C# holder factory constructs;
/// <see cref="TypeArguments"/> spells the closed type and is empty for a non-generic delegate;
/// <see cref="Parameters"/>/<see cref="ReturnType"/> are the <c>Invoke</c> shape AFTER substitution
/// AND after nullability was applied to the arguments (a generator reads these, never the
/// arguments). Mirrors <c>RirDelegateType</c> in <c>RirModel.kt</c> field-for-field.
/// </summary>
internal sealed class RirDelegateType : RirTypeRef
{
    public RirDelegateType(
        string definition,
        IReadOnlyList<RirTypeRef> typeArguments,
        IReadOnlyList<RirTypeRef> parameters,
        RirTypeRef returnType,
        bool nullable = false)
    {
        Definition = definition;
        TypeArguments = typeArguments;
        Parameters = parameters;
        ReturnType = returnType;
        Nullable = nullable;
    }

    public string Definition { get; }
    public IReadOnlyList<RirTypeRef> TypeArguments { get; }
    public IReadOnlyList<RirTypeRef> Parameters { get; }
    public RirTypeRef ReturnType { get; }
    public bool Nullable { get; }
}

/// <summary>
/// ADR-152, READER-INTERNAL: a <c>Task</c> / <c>Task&lt;T&gt;</c> node. It is never serialized;
/// <c>TryMapMethod</c> unwraps it to <see cref="Awaited"/> and records
/// <see cref="RirMethod.AsyncKind"/> instead, AFTER nullability has been resolved over the whole
/// tree. It exists precisely so that resolution sees the same node count the C# compiler counted
/// when it wrote the <c>NullableAttribute</c> bytes: those bytes are pre-order over the WHOLE
/// tree, the <c>Task</c> node included (<c>Task&lt;string?&gt;</c> is <c>[1, 2]</c>), so unwrapping
/// first would hand a 2-byte array to a 1-node tree.
/// </summary>
internal sealed class RirAsyncType : RirTypeRef
{
    public RirAsyncType(RirTypeRef awaited, string kind = "task", bool nullable = false)
    {
        Awaited = awaited;
        Kind = kind;
        Nullable = nullable;
    }

    public RirTypeRef Awaited { get; }

    /// <summary>The <c>RirAsyncKind</c> value this maps to: <c>"task"</c> in v1.</summary>
    public string Kind { get; }

    /// <summary>A <c>Task&lt;T&gt;?</c> return (outer byte 2), which v1 skips.</summary>
    public bool Nullable { get; }
}

internal sealed class RirNamespace
{
    public RirNamespace(string name, IReadOnlyList<RirType> types)
    {
        Name = name;
        Types = types;
    }

    public string Name { get; }
    public IReadOnlyList<RirType> Types { get; }
}

internal sealed class RirAssembly
{
    public RirAssembly(
        string packageId,
        string assemblyName,
        IReadOnlyList<RirNamespace> namespaces,
        IReadOnlyList<RirDiagnostic> diagnostics,
        RirPublicSurface? publicSurface = null)
    {
        PackageId = packageId;
        AssemblyName = assemblyName;
        Namespaces = namespaces;
        Diagnostics = diagnostics;
        PublicSurface = publicSurface;
    }

    public string PackageId { get; }
    public string AssemblyName { get; }
    public IReadOnlyList<RirNamespace> Namespaces { get; }
    public IReadOnlyList<RirDiagnostic> Diagnostics { get; }
    public RirPublicSurface? PublicSurface { get; }
}

/// <summary>
/// The independent denominator for the reverse census: what the assembly's public surface
/// actually contains, counted straight off the metadata BEFORE the top-level-only type filter and
/// before any bridgeability decision. Nothing downstream reads it; it exists so a bound/total
/// ratio cannot silently shrink its own denominator when a whole family of members (nested public
/// types, the members of a struct that fails ADR-056) is dropped with no diagnostic at all.
/// </summary>
internal sealed class RirPublicSurface
{
    public RirPublicSurface(
        int types,
        int nestedTypes,
        int structs,
        int methods,
        int constructors,
        int properties,
        int operators,
        int events,
        int genericMethods)
    {
        Types = types;
        NestedTypes = nestedTypes;
        Structs = structs;
        Methods = methods;
        Constructors = constructors;
        Properties = properties;
        Operators = operators;
        Events = events;
        GenericMethods = genericMethods;
    }

    public int Types { get; }
    public int NestedTypes { get; }
    public int Structs { get; }
    public int Methods { get; }
    public int Constructors { get; }
    public int Properties { get; }
    public int Operators { get; }
    public int Events { get; }
    public int GenericMethods { get; }
}

internal sealed class RirFile
{
    // ADR-182: bumped only on a change a reader that ignores unknown keys would misread (a field
    // removed, renamed or retyped, a diagnostic code renamed). Additive fields never bump it. The
    // plugin's nugetGenerateBindings/nugetGenerateShims refuse any other value.
    public const int CurrentSchemaVersion = 1;

    public RirFile(IReadOnlyList<RirAssembly> assemblies) => Assemblies = assemblies;

    // Declared first so it serializes first: the version is the one field a reader checks before
    // trusting the rest.
    public int SchemaVersion => CurrentSchemaVersion;

    public IReadOnlyList<RirAssembly> Assemblies { get; }
}

internal sealed class RirDiagnostic
{
    public RirDiagnostic(
        string kind,
        string typeName,
        string memberName,
        string memberSignature,
        string reason,
        string hint)
    {
        Kind = kind;
        TypeName = typeName;
        MemberName = memberName;
        MemberSignature = memberSignature;
        Reason = reason;
        Hint = hint;
    }

    public string Kind { get; }
    public string TypeName { get; }
    public string MemberName { get; }
    public string MemberSignature { get; }
    public string Reason { get; }
    public string Hint { get; }
}

// ---------------------------------------------------------------------------
// System.Text.Json source-generation context
// ---------------------------------------------------------------------------

[JsonSerializable(typeof(RirFile))]
[JsonSerializable(typeof(RirAssembly))]
[JsonSerializable(typeof(RirPublicSurface))]
[JsonSerializable(typeof(RirNamespace))]
[JsonSerializable(typeof(RirType))]
[JsonSerializable(typeof(RirClass))]
[JsonSerializable(typeof(RirInterface))]
[JsonSerializable(typeof(RirEnum))]
[JsonSerializable(typeof(RirEnumEntry))]
[JsonSerializable(typeof(RirStruct))]
[JsonSerializable(typeof(RirStructShape))]
[JsonSerializable(typeof(RirStructComponent))]
[JsonSerializable(typeof(RirMethod))]
[JsonSerializable(typeof(RirProperty))]
[JsonSerializable(typeof(RirParameter))]
[JsonSerializable(typeof(RirConstructor))]
[JsonSerializable(typeof(RirTypeRef))]
[JsonSerializable(typeof(RirVoidType))]
[JsonSerializable(typeof(RirStringType))]
[JsonSerializable(typeof(RirPrimitiveType))]
[JsonSerializable(typeof(RirObjectHandleType))]
[JsonSerializable(typeof(RirEnumType))]
[JsonSerializable(typeof(RirStructType))]
[JsonSerializable(typeof(RirInterfaceType))]
[JsonSerializable(typeof(RirInstantiation))]
[JsonSerializable(typeof(RirTypeParameterType))]
[JsonSerializable(typeof(RirGenericInstanceType))]
[JsonSerializable(typeof(RirCollectionType))]
[JsonSerializable(typeof(RirDiagnostic))]
[JsonSourceGenerationOptions(
    WriteIndented = true,
    PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase,
    DefaultIgnoreCondition = JsonIgnoreCondition.Never)]
internal sealed partial class RirJsonContext : JsonSerializerContext { }
