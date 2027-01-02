using TestWinRTLibrary;
using Windows.Graphics;
using Windows.Storage.Streams;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 amendment 2026-12-23: an <c>add</c>/<c>remove</c> pair over a WinRT type. A lambda pair
/// is one listener member; a pair over a WinRT interface or delegate is two ordinary members.
/// </summary>
public class ListenerPairTests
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
}
