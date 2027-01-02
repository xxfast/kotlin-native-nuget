using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTLeakTests;

/// <summary>
/// ADR-245 slice 5, counted: the async, collection, <c>Result</c> and <c>Any</c> positions hand
/// over one owned reference per element in each direction, and every failure path (a cancelled
/// call, a result after cancellation, a list that fails part-way, a null element, a flow cancelled
/// mid-emission) releases what it holds. A COM leak shows in the probe count on a rooted object; a
/// Kotlin handle leak shows in <c>NugetMarshal.LiveHandles</c> (ADR-120). Each row names the
/// release site it covers.
///
/// Every crossing happens in a <c>NoInlining</c> frame, so no stack slot in the asserting frame
/// keeps a wrapper alive.
/// </summary>
public class AsyncCollectionLeakTests
{
    private const int Crossings = 20;

    private const string Premiere = "http://127.0.0.1:9/premiere.mp4";

    private static MediaSource NewSource(string name) =>
        MediaSource.CreateFromUri(new Uri($"http://127.0.0.1:9/{name}.mp4"));

    private static async IAsyncEnumerable<T> Async<T>(params T[] values)
    {
        foreach (T value in values)
        {
            await Task.Yield();
            yield return value;
        }
    }

    private static async Task<int> Drain<T>(IAsyncEnumerable<T> flow, int limit = int.MaxValue)
    {
        int count = 0;
        await foreach (T _ in flow)
        {
            if (++count == limit) break;
        }
        return count;
    }

    /// <summary>
    /// Measures <paramref name="crossing"/> against a COM baseline on the rooted
    /// <paramref name="value"/>.
    /// </summary>
    private static async Task AssertBalancedAsync(object value, Func<Task> crossing)
    {
        IntPtr probe = Com.Probe(value);
        try
        {
            Com.Settle();
            int baseline = Com.Count(probe);

            await crossing();
            await Task.Delay(100);
            Com.Settle();

            Assert.Equal(baseline, Com.Count(probe));
        }
        finally
        {
            Marshal.Release(probe);
            GC.KeepAlive(value);
        }
    }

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

    /// <summary>
    /// Measures <paramref name="crossing"/> against the live Kotlin handle count, exactly.
    /// </summary>
    private static async Task AssertNoHandleLeakAsync(Func<Task> crossing)
    {
        await SettleHandlesAsync();
        long before = NugetMarshal.LiveHandles;

        await crossing();
        await SettleHandlesAsync();

        Assert.Equal(before, NugetMarshal.LiveHandles);
    }

    // Release site: C# `Give` per element, Kotlin's typed adopt per element (`List`, nullable
    // `List`, `Set`, `Map` value, `Map` key, nested `List`).
    [Fact]
    public async Task CollectionsIn_ReleaseEveryElement()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => CollectionsIn(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task CollectionsIn(MediaSource oreo)
    {
        using var playlist = new Playlist();
        for (int i = 0; i < Crossings; i++)
        {
            playlist.Enqueue([oreo, oreo]);
            playlist.EnqueueMaybe([oreo, null]);
            playlist.Shelve(new HashSet<MediaSource> { oreo }, oreo);
            playlist.Catalog(new Dictionary<string, MediaSource> { ["oreo"] = oreo });
            playlist.Lookup(new Dictionary<MediaSource, string> { [oreo] = "oreo" }, oreo);
            playlist.Stack([[oreo], [oreo, oreo]]);
            playlist.Clear();
        }
        return Task.CompletedTask;
    }

    // Release site: the gated `ComUnboxers` arm per element (unbox export, `Adopt`, Kotlin handle
    // disposed), at every erased result position.
    [Fact]
    public async Task CollectionsAndResultsOut_ReleaseEveryElement()
    {
        using var playlist = new Playlist();
        MediaSource premiere = playlist.Add(Premiere);
        await AssertBalancedAsync(premiere, () => CollectionsOut(playlist));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task CollectionsOut(Playlist playlist)
    {
        for (int i = 0; i < Crossings; i++)
        {
            _ = playlist.Sources();
            _ = playlist.SourcesOrNone();
            _ = playlist.Library();
            _ = playlist.Index();
            _ = playlist.Keyed();
            _ = playlist.Shelves();
            _ = playlist.Attempt(0);
            _ = playlist.AttemptMaybe(0);
            _ = playlist.AttemptAll();
            _ = playlist.Anything(0);
            playlist.InspectAll(_ => { });
        }
        return Task.CompletedTask;
    }

    // Release site: the `suspend` argument's hoisted `Give` and the result's lazy unbox.
    [Fact]
    public async Task SuspendArgumentsAndResults_ReleaseTheirReference()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => Suspend(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task Suspend(MediaSource oreo)
    {
        using var playlist = new Playlist();
        for (int i = 0; i < Crossings; i++)
        {
            await playlist.AdoptAsync(oreo);
            await playlist.AdoptMaybeAsync(oreo);
            _ = await playlist.EchoAsync(oreo);
            _ = await playlist.PlaylistLaterAsync();
            playlist.Clear();
        }
    }

    // Release site: a cancelled `suspend` call's argument, held by Kotlin until the cancellation
    // reaches it.
    [Fact]
    public async Task CancelledSuspendCall_ReleasesItsArgument()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => CancelHolds(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task CancelHolds(MediaSource oreo)
    {
        using var playlist = new Playlist();
        for (int i = 0; i < Crossings; i++)
        {
            using var cancellation = new CancellationTokenSource();
            Task<int> holding = playlist.HoldAsync(oreo, cancellation.Token);
            await Task.Yield();
            cancellation.Cancel();
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => holding);
        }
    }

    // Release site: a `suspend` call's hoisted `Give` freed in its `finally` when a later argument
    // throws (a null second source) before the call reaches Kotlin.
    [Fact]
    public async Task FailedSuspendCall_ReleasesTheArgumentAlreadyGiven()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => FailPairs(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task FailPairs(MediaSource oreo)
    {
        using var playlist = new Playlist();
        for (int i = 0; i < Crossings; i++)
        {
            await Assert.ThrowsAnyAsync<ArgumentNullException>(
                () => playlist.PairAsync(oreo, null!));
        }
        Assert.True(await playlist.PairAsync(oreo, oreo));
    }

    // Release site: a null element after a given one. `Give` already ran for Oreo; the list
    // builder's failure path must release it.
    [Fact]
    public async Task NullElementPartWay_ReleasesTheElementsAlreadyGiven()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => NullMidList(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task NullMidList(MediaSource oreo)
    {
        using var playlist = new Playlist();
        for (int i = 0; i < Crossings; i++)
        {
            Assert.Throws<ArgumentNullException>(() => playlist.Enqueue([oreo, null!]));
            Assert.Throws<ArgumentNullException>(() => playlist.Stack([[oreo, null!]]));
        }
        return Task.CompletedTask;
    }

    // Release site: each `Flow` element's lazy unbox, including a collector that stops with an
    // element in flight, and the `StateFlow` value.
    [Fact]
    public async Task FlowElementsOut_ReleaseTheirReference()
    {
        using var playlist = new Playlist();
        MediaSource premiere = playlist.Add(Premiere);
        playlist.Add(Premiere);
        await AssertBalancedAsync(premiere, () => FlowOut(playlist));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task FlowOut(Playlist playlist)
    {
        for (int i = 0; i < Crossings; i++)
        {
            await Drain(playlist.Stream());
            await Drain(playlist.StreamMaybe());
            await Drain(playlist.Stream(), limit: 1);
            _ = playlist.Current.Value;
        }
    }

    // Release site: each C# `IAsyncEnumerable` element's `Give` into a Kotlin `Flow` parameter,
    // and an enumeration the call's token cancels.
    [Fact]
    public async Task FlowSourceElements_ReleaseTheirReference()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => FlowIn(oreo));
    }

    private static async IAsyncEnumerable<MediaSource> OneThenStall(
        MediaSource first,
        [EnumeratorCancellation] CancellationToken cancellationToken = default)
    {
        yield return first;
        await Task.Delay(Timeout.Infinite, cancellationToken);
        yield return first;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task FlowIn(MediaSource oreo)
    {
        using var playlist = new Playlist();
        for (int i = 0; i < Crossings; i++)
        {
            await playlist.CountQueuedAsync(Async(oreo, oreo));
            await playlist.CountPresentAsync(Async<MediaSource?>(oreo, null));
            playlist.Feed(Async(oreo));
            await playlist.DrainAsync();
            playlist.Clear();
            using var cancellation = new CancellationTokenSource();
            Task<int> counting = playlist.CountQueuedAsync(OneThenStall(oreo), cancellation.Token);
            await Task.Delay(10);
            cancellation.Cancel();
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => counting);
        }
    }

    // Release site: the gated `WrapAnyReference` arm's `Give` and Kotlin's untyped adopt.
    [Fact]
    public async Task AnyIn_ReleasesTheGivenReference()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => AnyIn(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task AnyIn(MediaSource oreo)
    {
        using var playlist = new Playlist();
        for (int i = 0; i < Crossings; i++)
        {
            Assert.Equal("MediaSource", playlist.KindOf(oreo));
        }
        return Task.CompletedTask;
    }

    // Release site: a lambda's result (`suspend` and plain, single and list) and payload.
    [Fact]
    public async Task LambdaResultsAndPayloads_ReleaseTheirReference()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => Lambdas(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task Lambdas(MediaSource oreo)
    {
        using var playlist = new Playlist();
        playlist.Register((_, _) => Task.CompletedTask);
        for (int i = 0; i < Crossings; i++)
        {
            await playlist.AwaitAsync(_ => Task.FromResult(oreo));
            await playlist.AwaitMaybeAsync(_ => Task.FromResult<MediaSource?>(oreo));
            await playlist.AwaitAllAsync(_ => Task.FromResult<IReadOnlyList<MediaSource>>([oreo]));
            playlist.Gather(() => [oreo]);
            await playlist.AnnounceAsync();
            playlist.Clear();
        }
        playlist.UnregisterAll();
    }

    private sealed class Curator(MediaSource pick) : ICurator
    {
        public Task<MediaSource> PickAsync(CancellationToken cancellationToken = default) =>
            Task.FromResult(pick);

        public Task<MediaSource?> PickMaybeAsync(CancellationToken cancellationToken = default) =>
            Task.FromResult<MediaSource?>(pick);

        public IReadOnlyList<MediaSource> All() => [pick, pick];

        public KotlinFlow<MediaSource> Watch() => KotlinFlow<MediaSource>.From(Async(pick, pick));

        public void Dispose()
        {
        }

        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }

    // Release site: a C#-implemented interface slot's `suspend`, list and `Flow` results.
    [Fact]
    public async Task CSharpImplementedSlots_ReleaseTheirReference()
    {
        MediaSource oreo = NewSource("oreo");
        await AssertBalancedAsync(oreo, () => Slots(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task Slots(MediaSource oreo)
    {
        using var playlist = new Playlist();
        var curator = new Curator(oreo);
        for (int i = 0; i < Crossings; i++)
        {
            await Gallery.PickIntoAsync(curator, playlist);
            await Gallery.HasPickAsync(curator);
            Gallery.CountAll(curator);
            await Gallery.CountWatchedAsync(curator);
            playlist.Clear();
        }
    }

    // Kotlin handles: every erased result position returns the live count to baseline. Each
    // crossing owns its playlist, whose coroutine scope is a handle of its own until disposed.
    [Fact]
    public Task ErasedResults_ReturnLiveHandlesToBaseline() => AssertNoHandleLeakAsync(ErasedOut);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task ErasedOut()
    {
        using var playlist = new Playlist();
        playlist.Add(Premiere);
        await CollectionsOut(playlist);
        await FlowOut(playlist);
        for (int i = 0; i < Crossings; i++)
        {
            _ = await playlist.EchoAsync(playlist.Sources()[0]);
            _ = playlist.AnyLink("http://oreo.example/");
            // The WinRT probe misses, and C# owns the handle it was asked about.
            using (Assert.IsType<KotlinObject>(playlist.AnyToy())) { }
            _ = playlist.KindOf(playlist.Sources()[0]);
        }
    }

    // Kotlin handles: a result that arrives after C# cancelled is disposed, never stranded.
    [Fact]
    public Task ResultAfterCancellation_IsDisposed() => AssertNoHandleLeakAsync(LateResults);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task LateResults()
    {
        using var playlist = new Playlist();
        var late = new List<Task<MediaSource>>();
        for (int i = 0; i < 5; i++)
        {
            using var cancellation = new CancellationTokenSource();
            late.Add(playlist.LateAsync(Premiere, cancellation.Token));
            cancellation.Cancel();
        }
        foreach (Task<MediaSource> task in late)
        {
            await CompletedOrCancelled(task);
        }
        // `late` returns after 300 ms whatever C# did; give every result time to arrive.
        await Task.Delay(1000);
    }

    /// <summary>
    /// A body that ignores cancellation (`NonCancellable`) still hands its result back, which C#
    /// reads like any other; one that observes it cancels. Either way nothing may be stranded.
    /// </summary>
    private static async Task CompletedOrCancelled(Task task)
    {
        try
        {
            await task;
        }
        catch (OperationCanceledException)
        {
        }
    }

    // Kotlin handles: a flow cancelled mid-emission.
    [Fact]
    public Task CancelledFlow_ReturnsLiveHandlesToBaseline() =>
        AssertNoHandleLeakAsync(Interrupted);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task Interrupted()
    {
        using var playlist = new Playlist();
        playlist.Add(Premiere);
        for (int i = 0; i < Crossings; i++)
        {
            await Drain(playlist.Endless(Premiere), limit: 3);
        }
    }
}
