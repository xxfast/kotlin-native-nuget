using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 4 through a Kotlin interface C# implements: Kotlin passes its runtime class to
/// C#'s implementation and takes C#'s back, the same COM objects both ways. The bridge arms this
/// crosses through are the ones the plugin's gate drops from the <c>net10.0</c> floor.
///
/// Oreo's reel is on the clip; Mylo's is the spare.
/// </summary>
public class ProjectorTests
{
    private sealed class Lamp(MediaSource spare) : IProjector
    {
        public MediaSource? Seen { get; private set; }

        public bool Project(MediaSource source)
        {
            Seen = source;
            return true;
        }

        public MediaSource Spare() => spare;

        public void Dispose() { }
    }

    [Fact]
    public void ACSharpProjector_SeesKotlinsSource_AndHandsBackItsOwn()
    {
        MediaSource oreo = Sources.Oreo();
        MediaSource mylo = Sources.Mylo();
        var lamp = new Lamp(mylo);

        Assert.Same(mylo, Projection.Screen(new Clip(oreo), lamp));
        Assert.Same(oreo, lamp.Seen);
    }
}
