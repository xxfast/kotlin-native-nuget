using TestWinRTLibrary;
using Windows.Graphics;
using Windows.Storage.Streams;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 amendment 2026-12-23: an <c>add</c>/<c>remove</c> pair over a WinRT type. A lambda pair
/// is one listener member; a pair over a WinRT interface or delegate is two ordinary members.
/// </summary>
public partial class ListenerPairTests
{
    [Fact]
    public void AStructListener_ReceivesEverySize_UntilItIsDisposed()
    {
        using var doorbell = new Doorbell();
        var seen = new List<SizeInt32>();

        IDisposable subscription = doorbell.AddSizeListener(seen.Add);
        doorbell.Resize(640, 480);
        subscription.Dispose();
        doorbell.Resize(800, 600);

        Assert.Equal([new SizeInt32(640, 480)], seen);
    }

    [Fact]
    public void ADelegatePair_BindsOnTheClassAndItsInterface()
    {
        using var doorbell = new Doorbell();
        IRinging ringing = doorbell;
        int rings = 0;

        ringing.AddRing(() => rings++);
        doorbell.Ring();

        Assert.Equal(1, rings);
    }

    /// <summary>A delegate has no identity across the bridge, so a remove finds nothing.</summary>
    [Fact]
    public void RemovingTheSameDelegate_FindsNothing()
    {
        using var doorbell = new Doorbell();
        int rings = 0;
        void Ring() => rings++;

        doorbell.AddRing(Ring);
        doorbell.RemoveRing(Ring);
        doorbell.Ring();

        Assert.Equal(1, rings);
    }

    /// <summary>A Kotlin object keeps its own through C#, so a pair over an interface finds it.</summary>
    [Fact]
    public void AnInterfacePair_FindsTheObjectItStored()
    {
        using var doorbell = new Doorbell();
        using var pantry = new Pantry(8);
        IBuffer bowl = pantry.Bowl();

        doorbell.AddBowl(bowl);
        doorbell.AddBowl(new Windows.Storage.Streams.Buffer(8));
        Assert.Equal(2, doorbell.BowlCount);

        doorbell.RemoveBowl(bowl);
        Assert.Equal(1, doorbell.BowlCount);
    }

    /// <summary>A Windows object keeps its own in Kotlin, for as long as Kotlin holds it.</summary>
    [Fact]
    public void AnInterfacePair_FindsAWindowsObject()
    {
        using var doorbell = new Doorbell();
        IBuffer bowl = new Windows.Storage.Streams.Buffer(8);

        doorbell.AddBowl(bowl);
        doorbell.AddBowl(new Windows.Storage.Streams.Buffer(8));
        doorbell.RemoveBowl(bowl);

        Assert.Equal(1, doorbell.BowlCount);
    }

    private sealed partial class Tray(uint capacity) : IBuffer
    {
        public uint Capacity => capacity;
        public uint Length { get; set; }
    }

    /// <summary>So does an object of C#'s own.</summary>
    [Fact]
    public void AnInterfacePair_FindsACSharpObject()
    {
        using var doorbell = new Doorbell();
        var tray = new Tray(8);

        doorbell.AddBowl(tray);
        doorbell.AddBowl(new Tray(8));
        doorbell.RemoveBowl(tray);

        Assert.Equal(1, doorbell.BowlCount);
    }

    /// <summary>
    /// The same object at <c>object</c> is its class in Kotlin, not the interface Kotlin holds it
    /// as, and the pair still finds it afterwards.
    /// </summary>
    [Fact]
    public void AnInterfacePair_FindsAnObjectThatCrossedAsItsClassMeanwhile()
    {
        using var doorbell = new Doorbell();
        using var playlist = new Playlist();
        var bowl = new Windows.Storage.Streams.Buffer(8);

        doorbell.AddBowl(bowl);
        Assert.Equal("Buffer", playlist.KindOf(bowl));
        doorbell.RemoveBowl(bowl);

        Assert.Equal(0, doorbell.BowlCount);
    }

    private sealed class Beagle(IBuffer? favourite) : ISniffer
    {
        public List<object> Heard { get; } = [];
        public IBuffer? Favourite => favourite;
        public void Called(string name) => Heard.Add(name);
        public void Sniffed(IBuffer bowl) => Heard.Add(bowl);
        public void Measured(SizeInt32 size) => Heard.Add(size);
        public void Dispose() { }
    }

    /// <summary>A listener interface C# implements hears WinRT values, and answers with one.</summary>
    [Fact]
    public void AListenerInterface_HearsWinRTValues_UntilItIsDisposed()
    {
        using var porch = new Porch();
        using var pantry = new Pantry(8);
        IBuffer bowl = pantry.Bowl();
        var beagle = new Beagle(bowl);
        var picky = new Beagle(null);

        IDisposable subscription = porch.AddSniffer(beagle);
        using IDisposable other = porch.AddSniffer(picky);
        Assert.Equal(1, porch.Serve(bowl));
        subscription.Dispose();
        Assert.Equal(0, porch.Serve(bowl));

        Assert.Equal(3, beagle.Heard.Count);
        Assert.Equal("Mylo", beagle.Heard[0]);
        Assert.Equal(new SizeInt32(8, 1), beagle.Heard[1]);
        Assert.Same(bowl, beagle.Heard[2]);
        Assert.Equal(6, picky.Heard.Count);
    }
}
