using System.Numerics;
using System.Reflection;
using TestWinRTLibrary;

namespace WinRTFloorTests;

/// <summary>
/// What a consumer below the WinRT gate has: the members every producer exports, working over the
/// Windows library, and nothing that needs the Windows Runtime (ADR-246 decision 4).
/// </summary>
public class FloorSurfaceTests
{
    private const BindingFlags Declared =
        BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.Static |
        BindingFlags.DeclaredOnly;

    /// <summary>Every type the generated bindings declare here, internal helpers included.</summary>
    private static readonly Type[] Generated = typeof(Playbill).Assembly.GetTypes()
        .Where(type => type.Namespace?.Split('.')[0] == nameof(TestWinRTLibrary))
        .ToArray();

    [Fact]
    public void Playbill_CommonMembers_Work()
    {
        using var playbill = new Playbill("Oreo and Mylo");

        Assert.Equal("Oreo and Mylo", playbill.Title);
        Assert.Equal("Now showing: Oreo and Mylo", playbill.Headline());
    }

    /// <summary>`Playbill.Poster` is only on Windows. Its P/Invoke is gone with it.</summary>
    [Fact]
    public void Playbill_HasNoWindowsMember()
    {
        string[] members = typeof(Playbill).GetMembers(Declared).Select(member => member.Name).ToArray();

        Assert.Contains("Headline", members);
        Assert.Contains("Native_Headline", members);
        Assert.DoesNotContain(members, name => name.Contains("poster", StringComparison.OrdinalIgnoreCase));
    }

    /// <summary>A class only Windows declares (`Clip`, `Studio`) is absent, not an empty shell.</summary>
    [Fact]
    public void PublicTypes_AreTheOnesEveryProducerExports()
    {
        Assert.Equal(
            [
                "Cattery", "Holiday", "INugetBridgeable`1", "ISitter", "Kitten", "KotlinObject", "Playbill",
                "Sitter",
            ],
            Generated.Where(type => type.IsPublic).Select(type => type.Name).Order());
    }

    /// <summary>
    /// `System.Uri` and `System.Numerics` compile on net10.0 and stand for WinRT types in this
    /// fixture, so the build alone would not catch a member that kept one.
    /// </summary>
    [Fact]
    public void NoMember_NamesAWindowsRuntimeType()
    {
        string[] found = Generated
            .SelectMany(type => type.GetMembers(Declared).Append(type))
            .Where(member => NeedsWinRT(member.Name) || Signature(member).Any(IsWinRT))
            .Select(member => $"{member.DeclaringType?.Name}.{member.Name}")
            .ToArray();

        Assert.Empty(found);
    }

    // The library's own name says WinRT: it is in an explicit interface member's and a P/Invoke's.
    private static bool NeedsWinRT(string name) =>
        name.Replace(nameof(TestWinRTLibrary), "", StringComparison.OrdinalIgnoreCase)
            .Contains("WinRT", StringComparison.OrdinalIgnoreCase);

    private static bool IsWinRT(Type type) =>
        type == typeof(Uri) ||
        type.Namespace == typeof(Vector3).Namespace ||
        type.Namespace?.Split('.')[0] is "Windows" or "WinRT";

    private static IEnumerable<Type> Signature(MemberInfo member) => member switch
    {
        MethodInfo method => method.GetParameters().Select(Of).Append(method.ReturnType).SelectMany(Unwrap),
        ConstructorInfo constructor => constructor.GetParameters().Select(Of).SelectMany(Unwrap),
        PropertyInfo property => Unwrap(property.PropertyType),
        FieldInfo field => Unwrap(field.FieldType),
        EventInfo happening => Unwrap(happening.EventHandlerType!),
        Type type => type.GetInterfaces().Append(type.BaseType ?? typeof(object)).SelectMany(Unwrap),
        _ => [],
    };

    private static Type Of(ParameterInfo parameter) => parameter.ParameterType;

    /// <summary>A type with its element type and generic arguments, all the way down.</summary>
    private static IEnumerable<Type> Unwrap(Type type)
    {
        IEnumerable<Type> inner = type.HasElementType ? [type.GetElementType()!] : type.GetGenericArguments();
        return inner.Where(argument => !argument.IsGenericParameter).SelectMany(Unwrap).Append(type);
    }
}
