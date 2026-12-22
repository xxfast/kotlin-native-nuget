using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTLeakTests;

/// <summary>
/// #631 review 1, 3 and 9, counted. A throw while a pointer is taken releases what was already
/// handed over: the <c>Any</c> box C# was reading (review 1), and a <c>suspend</c> lambda's earlier
/// payload, a COM reference or a Kotlin handle (review 3). A disposed flow drops the element it
/// queued but never handed out (review 9). COM counts are read from the C# side, through a probe.
/// </summary>
public class SpoilerLeakTests
{
    private const int Crossings = 20;

    private const string Premiere = "http://127.0.0.1:9/premiere.mp4";

    private static MediaSource NewSource(string name) =>
        MediaSource.CreateFromUri(new Uri($"http://127.0.0.1:9/{name}.mp4"));

    private static async Task SettleHandlesAsync()
    {
        long previous = long.MinValue;
        int stable = 0;
        for (int round = 0; round < 60; round++)
        {
            GC.Collect();
            GC.WaitForPendingFinalizers();
            NugetMarshal.GcCollect();
            await Task.Delay(50);
            long current = NugetMarshal.LiveHandles;
            if (current == previous)
            {
                if (++stable >= 6) return;
            }
            else
            {
                stable = 1;
                previous = current;
            }
        }
    }

    // Review 1: `ReadAny` releases the box when the WinRT unbox throws. Counted before any GC, so a
    // finalizer cannot hide a box the throw path stranded.
    [Fact]
    public void SpoiledAny_ReleasesTheBox()
    {
        using var spoiler = new Spoiler();
        long before = NugetMarshal.LiveHandles;

        for (int i = 0; i < Crossings; i++)
        {
            Assert.ThrowsAny<Exception>(() => spoiler.Anything());
        }

        Assert.Equal(before, NugetMarshal.LiveHandles);
    }

    // Review 3: Kotlin takes the live source's pointer, then the spoiled one's throws. The first
    // must be released, as C#'s Begin never ran to claim it.
    [Fact]
    public async Task SpoiledSecondPayload_ReleasesTheFirstReference()
    {
        MediaSource oreo = NewSource("oreo-beside-spoiled");
        IntPtr probe = Com.Probe(oreo);
        try
        {
            Com.Settle();
            int baseline = Com.Count(probe);

            await BesideSpoiled(oreo);
            await Task.Delay(100);
            Com.Settle();

            Assert.Equal(baseline, Com.Count(probe));
        }
        finally
        {
            Marshal.Release(probe);
            GC.KeepAlive(oreo);
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task BesideSpoiled(MediaSource oreo)
    {
        using var spoiler = new Spoiler();
        for (int i = 0; i < Crossings; i++)
        {
            bool called = false;
            await Assert.ThrowsAnyAsync<Exception>(() => spoiler.BesideSpoiledAsync(
                oreo,
                (_, _, _) =>
                {
                    called = true;
                    return Task.CompletedTask;
                }));
            Assert.False(called);
        }
    }

    // Review 3: a Kotlin handle minted for the first payload is not stranded either.
    [Fact]
    public async Task SpoiledSecondPayload_ReleasesTheFirstHandle()
    {
        using var spoiler = new Spoiler();
        using var clip = new Clip(NewSource("mylo-beside-spoiled"));
        // The first call mints the spoiler's coroutine scope handle, which it keeps.
        await ClipBesideSpoiled(spoiler, clip, crossings: 1);
        await SettleHandlesAsync();
        long before = NugetMarshal.LiveHandles;

        await ClipBesideSpoiled(spoiler, clip, Crossings);
        await SettleHandlesAsync();

        Assert.Equal(before, NugetMarshal.LiveHandles);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task ClipBesideSpoiled(Spoiler spoiler, Clip clip, int crossings)
    {
        for (int i = 0; i < crossings; i++)
        {
            bool called = false;
            await Assert.ThrowsAnyAsync<Exception>(() => spoiler.ClipBesideSpoiledAsync(
                clip,
                (_, _, _) =>
                {
                    called = true;
                    return Task.CompletedTask;
                }));
            Assert.False(called);
        }
    }

    // Review 9: the first emission reached C# and was queued; the enumerator is disposed before
    // reading it and kept reachable. The queued source must not stay rooted by it.
    [Fact]
    public async Task DisposedFlow_DropsItsUnreadElement()
    {
        using var playlist = new Playlist();
        IntPtr probe = Added(playlist);
        try
        {
            Com.Settle();
            int baseline = Com.Count(probe);

            IAsyncEnumerator<MediaSource> enumerator =
                await QueuedThenDisposed(playlist, probe, baseline);
            Com.Settle();

            Assert.Equal(baseline, Com.Count(probe));
            GC.KeepAlive(enumerator);
        }
        finally
        {
            Marshal.Release(probe);
        }
    }

    /// <summary>A probe on a Kotlin-built source, with no C# object left holding it.</summary>
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static IntPtr Added(Playlist playlist) => Com.Probe(playlist.Add(Premiere));

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task<IAsyncEnumerator<MediaSource>> QueuedThenDisposed(
        Playlist playlist, IntPtr probe, int baseline)
    {
        IAsyncEnumerator<MediaSource> enumerator = playlist.Stream().GetAsyncEnumerator();
        // The first emission lands in the channel, unread, and holds a reference there.
        DateTime deadline = DateTime.UtcNow + TimeSpan.FromSeconds(10);
        while (Com.Count(probe) <= baseline && DateTime.UtcNow < deadline) await Task.Delay(25);
        Assert.True(Com.Count(probe) > baseline, "no emission was queued");
        await enumerator.DisposeAsync();
        return enumerator;
    }
}
