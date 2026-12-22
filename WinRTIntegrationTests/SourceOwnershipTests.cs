using System.Runtime.InteropServices;
using TestWinRTLibrary;
using Windows.Media.Core;
using Windows.Media.Playback;

namespace WinRTIntegrationTests;

/// <summary>
/// Who owns the <c>MediaSource</c> once C# has it (issue #623, ADR-245 decision 14). Kotlin and C#
/// hold the same COM object with a reference each: letting go of one side's reference leaves the
/// other's alone, but C#'s <c>Dispose()</c> is <c>IClosable.Close</c> on the shared object, so it
/// closes the source for Kotlin too. A closed <c>MediaSource</c> does not throw on every read, so
/// these rows read its state and call <c>Reset</c>, which a closed one refuses.
///
/// Oreo keeps the reel; Mylo is the one who closes it.
/// </summary>
public class SourceOwnershipTests
{
    private const int MediaFoundationShutdown = unchecked((int)0xC00D3E85); // MF_E_SHUTDOWN

    private static readonly TimeSpan Budget = TimeSpan.FromSeconds(8);

    [Fact]
    public void DisposingTheSource_ClosesItForKotlinToo()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/premiere.mp4");
        MediaSource source = clip.Source;
        Assert.Equal(MediaSourceState.Initial, clip.SourceState());
        clip.Rewind();

        source.Dispose();

        Assert.Equal(MediaSourceState.Closed, clip.SourceState());
        COMException refused = Assert.Throws<COMException>(() => clip.Rewind());
        Assert.Equal(MediaFoundationShutdown, refused.HResult);
        // Closed, not gone: Kotlin still reads its URI, and it still crosses as the same object.
        Assert.Equal("/premiere.mp4", clip.PathOf(source));
        Assert.Same(source, clip.Source);
    }

    // The clip is disposed and Kotlin's wrapper of the source is collected before C# plays it, and
    // Kotlin's client still answers for it: the key and the segment go out with Kotlin's header.
    [Fact]
    public async Task DisposingTheClip_LeavesTheSourcePlayable_AfterBothCollectorsRan()
    {
        using LoopbackServer server = LoopbackServer.SelfSignedHttps();
        try
        {
            MediaSource source = await OpenAndDisposeTheClip(server.ManifestUrl("oreo-kept", "master.m3u8"));
            await Task.Yield();
            Assert.True(await CollectedWithin(Budget), "Kotlin's wrapper of the source stayed reachable");

            Assert.NotEqual(MediaSourceState.Closed, source.State);
            source.Reset();
            using var player = new MediaPlayer { Source = source };
            string? key = await server.WaitForAsync(Budget, "/session.key ", "X-Session: oreo-secret");
            string? segment = await server.WaitForAsync(Budget, "/sealed0.ts ", "X-Session: oreo-secret");
            player.Source = null;

            Assert.True(
                key is not null && segment is not null,
                "the source did not play; server saw:\n" + string.Join("\n", server.Requests));
        }
        finally
        {
            Vet.Forget();
        }
    }

    /// <summary>Kotlin's <c>Vet</c> watches the clip's own source weakly, and keeps nothing.</summary>
    private static async Task<MediaSource> OpenAndDisposeTheClip(string url)
    {
        using Clip clip = await Studio.OpenSelfSignedAsync(url, "X-Session", "oreo-secret");
        MediaSource source = clip.Source;
        Assert.True(clip.IsOwnSource(source));
        Vet.Hold(source);
        Vet.Release();
        Assert.True(Vet.IsAlive());
        return source;
    }

    /// <summary>Runs both collectors until Kotlin's wrapper of the watched source is gone.</summary>
    private static async Task<bool> CollectedWithin(TimeSpan budget)
    {
        DateTime deadline = DateTime.UtcNow + budget;
        while (DateTime.UtcNow < deadline)
        {
            GC.Collect();
            GC.WaitForPendingFinalizers();
            Vet.Collect();
            if (!Vet.IsAlive()) return true;
            await Task.Delay(50);
        }
        return false;
    }
}
