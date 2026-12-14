using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-246 rule (a) to a fixpoint (#630 review 5, 6): a declaration naming a generated type over a
/// WinRT type (<see cref="Reel"/>, then <see cref="OuterReel"/> over it) is a WinRT member on the
/// Windows producer and absent from the <c>net10.0</c> floor. Here, on Windows, every one of them
/// binds and crosses the same COM object; <c>verify-winrt.sh</c>'s single-producer row compiles
/// the same output for <c>net10.0</c>.
/// </summary>
public class ArchiveTests
{
    private sealed class Lens : IGenericProjector<string>
    {
        public string? Item { get; private set; }

        public MediaSource? Seen { get; private set; }

        public bool Project(string item, MediaSource source)
        {
            Item = item;
            Seen = source;
            return true;
        }

        public void Dispose() { }
    }

    [Fact]
    public void AnInterfaceSlotNamingAReel_CrossesTheSameSource()
    {
        MediaSource oreo = Sources.Oreo();
        using var album = new Album(oreo);
        IArchive archive = album;

        Assert.Same(oreo, archive.Current().Source);
        Assert.Equal(2, archive.Count());
        Assert.Equal(2, Vault.Open(album));
    }

    [Fact]
    public void AnAbstractMemberNamingAReel_CrossesTheSameSource()
    {
        MediaSource mylo = Sources.Mylo();
        using var shoebox = new Shoebox(mylo);
        ArchiveBase archive = shoebox;

        Assert.Same(mylo, archive.Current().Source);
        Assert.Equal(1, Vault.Base(shoebox));
    }

    // `Reel.title()`, a top-level extension over a value class, skips by name and leaves no
    // extension block on either branch; the nested struct binds.
    [Fact]
    public void ANestedValueClass_Binds_AndAReelReceiverSkips()
    {
        MediaSource oreo = Sources.Oreo();
        using var clip = new Clip(oreo);

        OuterReel outer = Shelf.Outer(clip);
        Assert.Same(oreo, outer.Inner.Source);
        Assert.DoesNotContain(
            typeof(Reel).Assembly.GetTypes().SelectMany(type => type.GetMethods()),
            method => method.Name == "Title" && method.GetParameters().FirstOrDefault()?.ParameterType == typeof(Reel));
    }

    [Fact]
    public void AGenericInterfaceWithARuntimeClassSlot_IsImplementableInCSharp()
    {
        MediaSource mylo = Sources.Mylo();
        using var stage = new Stage(mylo);
        var lens = new Lens();

        Assert.True(stage.Mount(lens));
        Assert.Equal("oreo", lens.Item);
        Assert.Same(mylo, lens.Seen);
    }
}
