using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 4 at lambda positions: a runtime class as a callback payload (Kotlin to C#), as a
/// callback result (C# to Kotlin), and at the erased positions a returned lambda reads and writes
/// through <c>NugetMarshal.FromHandle&lt;T&gt;</c> and <c>Wrap&lt;T&gt;</c> (the gated
/// <c>ComUnboxers</c> table and the COM <c>BoundBoxers</c> entry).
///
/// Mylo (brown and creamy) supervises; the premiere clip is Kotlin-built so Kotlin can tell its
/// own source apart from Mylo's.
/// </summary>
public class LambdaPositionTests
{
    [Fact]
    public void Payload_IsTheSameObjectTheClipHolds()
    {
        MediaSource oreo = Sources.Oreo();
        using var clip = new Clip(oreo);
        MediaSource? seen = null;

        clip.Inspect(source => seen = source);

        Assert.Same(oreo, seen);
    }

    [Fact]
    public void Result_ReachesKotlinAsItsOwnObject()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/premiere.mp4");
        MediaSource own = clip.Source;

        Assert.True(clip.Fetch(() => own));
        Assert.False(clip.Fetch(() => Sources.Mylo()));
    }

    [Fact]
    public void ReturnedSupplier_ReadsTheSameObjectThroughTheErasedPosition()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/premiere.mp4");

        Func<MediaSource> supplier = clip.SourceSupplier();

        Assert.Same(clip.Source, supplier());
        Assert.Same(supplier(), supplier());
    }

    [Fact]
    public void ReturnedCheck_WritesTheArgumentThroughTheErasedPosition()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/premiere.mp4");

        Func<MediaSource, bool> isOwn = clip.OwnSourceCheck();

        Assert.True(isOwn(clip.Source));
        Assert.False(isOwn(Sources.Mylo()));
    }
}
