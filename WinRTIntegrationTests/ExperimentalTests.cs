using System.Diagnostics.CodeAnalysis;
using System.Reflection;
using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 decision 12: every generated member whose signature names a WinRT type is
/// <c>[Experimental("KNNUGETWINRT001")]</c>; a WinRT parameter marks its method or constructor,
/// because the attribute cannot target a parameter. This project opts in with
/// <c>NoWarn</c>; without it every row here would be a compile error, which is the point.
/// </summary>
public class ExperimentalTests
{
    private const string Id = "KNNUGETWINRT001";

    private static string? DiagnosticId(MemberInfo member) =>
        member.GetCustomAttribute<ExperimentalAttribute>()?.DiagnosticId;

    [Fact]
    public void WinRTMembers_AreExperimental()
    {
        Type clip = typeof(Clip);

        Assert.Equal(Id, DiagnosticId(clip.GetConstructor([typeof(MediaSource)])!));
        Assert.Equal(Id, DiagnosticId(clip.GetProperty(nameof(Clip.Source))!));
        Assert.Equal(Id, DiagnosticId(clip.GetProperty(nameof(Clip.Poster))!));
        Assert.Equal(Id, DiagnosticId(clip.GetMethod(nameof(Clip.Echo))!));
        Assert.Equal(Id, DiagnosticId(clip.GetMethod(nameof(Clip.HostOf))!));
        Assert.Equal(Id, DiagnosticId(clip.GetMethod(nameof(Clip.Inspect))!));
        Assert.Equal(Id, DiagnosticId(clip.GetMethod(nameof(Clip.SourceSupplier))!));
        Assert.Equal(Id, DiagnosticId(typeof(MediaSourceExtensions).GetMethod(nameof(MediaSourceExtensions.Describe))!));
        Assert.Equal(Id, DiagnosticId(typeof(Studio).GetMethod(nameof(Studio.SessionClient))!));
        Assert.Equal(Id, DiagnosticId(typeof(Playbill).GetProperty(nameof(Playbill.Poster))!));
    }

    // A generated type over a WinRT type is itself experimental, and so is every member naming it
    // (ADR-246 rule (a), to a fixpoint), interface slots and a Kotlin object's methods included.
    [Fact]
    public void MembersNamingAGeneratedWinRTType_AreExperimental()
    {
        Assert.Equal(Id, DiagnosticId(typeof(Reel)));
        Assert.Equal(Id, DiagnosticId(typeof(OuterReel)));
        Assert.Equal(Id, DiagnosticId(typeof(Clip).GetMethod(nameof(Clip.Reel))!));
        Assert.Equal(Id, DiagnosticId(typeof(Clip).GetMethod(nameof(Clip.IsOwnReel))!));
        Assert.Equal(Id, DiagnosticId(typeof(IProjector).GetMethod(nameof(IProjector.Project))!));
        Assert.Equal(Id, DiagnosticId(typeof(IProjector).GetMethod(nameof(IProjector.Spare))!));
        Assert.Equal(Id, DiagnosticId(typeof(Projection).GetMethod(nameof(Projection.Screen))!));
        Assert.Equal(Id, DiagnosticId(typeof(IArchive).GetMethod(nameof(IArchive.Current))!));
        Assert.Equal(Id, DiagnosticId(typeof(ArchiveBase).GetMethod(nameof(ArchiveBase.Current))!));
        Assert.Equal(Id, DiagnosticId(typeof(Shelf).GetMethod(nameof(Shelf.Outer))!));
        Assert.Equal(Id, DiagnosticId(typeof(IGenericProjector<string>).GetMethod(nameof(IGenericProjector<string>.Project))!));
        Assert.Null(DiagnosticId(typeof(IArchive).GetMethod(nameof(IArchive.Count))!));
        Assert.Null(DiagnosticId(typeof(Vault).GetMethod(nameof(Vault.Open))!));
    }

    [Fact]
    public void PlainMembers_AreNotExperimental()
    {
        Assert.Null(DiagnosticId(typeof(Clip).GetProperty(nameof(Clip.Title))!));
        Assert.Null(DiagnosticId(typeof(Playbill).GetMethod(nameof(Playbill.Headline))!));
        Assert.Null(DiagnosticId(typeof(Kitten)));
        Assert.Null(DiagnosticId(typeof(Cattery).GetMethod(nameof(Cattery.Purr))!));
    }

    [Fact]
    public void ExperimentalAttribute_PointsAtTheWinRTPage()
    {
        ExperimentalAttribute attribute =
            typeof(Clip).GetProperty(nameof(Clip.Source))!.GetCustomAttribute<ExperimentalAttribute>()!;

        Assert.Equal("https://xxfast.github.io/kotlin-native-nuget/winrt.html", attribute.UrlFormat);
    }
}
