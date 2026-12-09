using System.Reflection;
using TestWinRTLibrary;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 decision 6: <c>Windows.Foundation.Uri</c> is CsWinRT-mapped, so C# sees
/// <see cref="System.Uri"/> in and out. A mapped class has no identity across the boundary (a
/// <see cref="Uri"/> given twice arrives as two WinRT objects), so these rows compare by value and
/// never with <c>Assert.Same</c>.
/// </summary>
public class MappedUriTests
{
    private static readonly NullabilityInfoContext Nullability = new();

    [Fact]
    public void UriPositions_AreSystemUri()
    {
        Assert.Equal(typeof(Uri), typeof(Clip).GetProperty(nameof(Clip.Origin))!.PropertyType);
        Assert.Equal(typeof(Uri), typeof(Clip).GetProperty(nameof(Clip.Poster))!.PropertyType);
        Assert.Equal(typeof(Uri), typeof(Clip).GetMethod(nameof(Clip.PosterFor))!.ReturnType);
        Assert.Equal(typeof(Uri), typeof(Clip).GetMethod(nameof(Clip.HostOf))!.GetParameters().Single().ParameterType);
        Assert.Equal(
            NullabilityState.Nullable,
            Nullability.Create(typeof(Clip).GetProperty(nameof(Clip.Poster))!).ReadState);
    }

    [Fact]
    public void UriOut_ReadsKotlinsValue()
    {
        using var clip = new Clip(Sources.Oreo());

        Assert.Equal(new Uri("https://cattery.example/clips/oreo-and-mylo"), clip.Origin);
        Assert.Equal(new Uri("https://cattery.example/posters/mylo.png"), clip.PosterFor("mylo"));
    }

    [Fact]
    public void UriIn_IsReadByKotlin()
    {
        using var clip = new Clip(Sources.Oreo());

        Assert.Equal("mylo.example", clip.HostOf(new Uri("https://mylo.example/naps/sunny-spot")));
    }

    [Fact]
    public void NullableUri_CarriesNullAndAValueBothWays()
    {
        using var clip = new Clip(Sources.Oreo());

        Assert.Null(clip.Poster);
        clip.Poster = new Uri("https://cattery.example/posters/oreo.png");
        Assert.Equal(new Uri("https://cattery.example/posters/oreo.png"), clip.Poster);
        clip.Poster = null;
        Assert.Null(clip.Poster);
    }

    // ADR-246 decision 2: a Windows-only member on an `expect`/`actual` class is gated into the
    // Windows superset; the common members bind on every producer.
    [Fact]
    public void ExpectActualClass_CarriesItsWindowsOnlyUri()
    {
        using var playbill = new Playbill("Oreo");

        Assert.Equal("Now showing: Oreo", playbill.Headline());
        Assert.Equal(new Uri("https://cattery.example/posters/oreo.png"), playbill.Poster);
        Assert.Equal(typeof(Uri), typeof(Playbill).GetProperty(nameof(Playbill.Poster))!.PropertyType);
    }
}
