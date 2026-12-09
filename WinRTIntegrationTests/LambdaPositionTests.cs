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
    public void PairPayload_AdoptsBothInOrder()
    {
        MediaSource oreo = Sources.Oreo();
        using var clip = new Clip(oreo);
        MediaSource? first = null;
        MediaSource? second = null;

        clip.InspectPair((a, b) => (first, second) = (a, b));

        Assert.Same(oreo, first);
        Assert.Same(oreo, second);
    }

    // C#'s read of the first payload (a ticket the closed box office refuses) throws before the
    // runtime class is read and before the lambda runs; the throw crosses back through the error
    // slot. WinRTLeakTests counts the reference that was never read.
    [Fact]
    public void ThrowingPayloadRead_ThrowsWithoutRunningTheLambda()
    {
        using var clip = new Clip(Sources.Oreo());
        bool ran = false;

        Exception thrown = Assert.ThrowsAny<Exception>(
            () => clip.InspectWithClosedTicket((_, _, _) => ran = true));

        Assert.False(ran);
        Assert.Contains("the box office is closed", thrown.Message);
    }

    // Kotlin keeps a per-call lambda and invokes it after the call returned: the thunk's key
    // lookup misses and drops the call (ADR-161 part C), freeing the payload by its own wire.
    [Fact]
    public void KeptLambda_InvokedAfterItsCall_IsDropped()
    {
        using var clip = new Clip(Sources.Oreo());
        bool ran = false;

        clip.Keep(_ => ran = true);
        clip.LookAgain();

        Assert.False(ran);
    }

    // A delegate that throws instead of returning a runtime class: nothing was given, and the
    // throw reaches C# from the Kotlin call that invoked it.
    [Fact]
    public void ThrowingResult_ReachesCSharp()
    {
        using var clip = new Clip(Sources.Oreo());

        Exception thrown = Assert.ThrowsAny<Exception>(
            () => clip.Fetch(() => throw new InvalidOperationException("no reel for Mylo")));

        Assert.Contains("no reel for Mylo", thrown.Message);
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
