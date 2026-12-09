using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 5: a runtime class (<c>MediaSource</c>) and a mapped class (<c>System.Uri</c>) at
/// the async, collection, <c>Result</c> and <c>Any</c> positions, and at the interface members and
/// lambdas that carry them. Identity holds both ways: a C# source Kotlin queued is found again by
/// <c>Playlist.IsQueued</c> when the same object crosses a second time, and a Kotlin-built source
/// read twice is the same C# object. Oreo's and Mylo's reels never play; they only cross.
/// </summary>
public class PlaylistTests
{
    private const string Premiere = "http://127.0.0.1:9/premiere.mp4";

    private static async IAsyncEnumerable<T> Async<T>(params T[] values)
    {
        foreach (T value in values)
        {
            await Task.Yield();
            yield return value;
        }
    }

    private static async Task<List<T>> Collect<T>(
        IAsyncEnumerable<T> flow, int limit = int.MaxValue)
    {
        var items = new List<T>();
        await foreach (T item in flow)
        {
            items.Add(item);
            if (items.Count == limit) break;
        }
        return items;
    }

    [Fact]
    public void Positions_SpellTheProjectedTypes()
    {
        using var playlist = new Playlist();

        Assert.Equal(
            typeof(IReadOnlyList<MediaSource>),
            Sources.StaticType(playlist.Sources()));
        Assert.Equal(
            typeof(IReadOnlySet<MediaSource>),
            Sources.StaticType(playlist.Library()));
        Assert.Equal(
            typeof(IReadOnlyDictionary<string, MediaSource>),
            Sources.StaticType(playlist.Index()));
        Assert.Equal(
            typeof(IReadOnlyDictionary<MediaSource, string>),
            Sources.StaticType(playlist.Keyed()));
        Assert.Equal(
            typeof(IReadOnlyList<Uri>),
            Sources.StaticType(playlist.Links(["http://oreo.example/"])));
        Assert.Equal(
            typeof(Task<MediaSource>),
            typeof(Playlist).GetMethod("FetchAsync")!.ReturnType);
        Assert.Equal(
            typeof(KotlinFlow<MediaSource>),
            Sources.StaticType(playlist.Stream()));
        Assert.Equal(
            typeof(KotlinStateFlow<MediaSource?>),
            Sources.StaticType(playlist.Current));
        Assert.Equal(
            typeof(object),
            Sources.StaticType(playlist.AnyLink("http://oreo.example/")));
    }

    // `suspend` result: the Kotlin-built source comes back as the projected type, and reads of it
    // through other positions are the same C# object.
    [Fact]
    public async Task SuspendResult_IsKotlinsSource()
    {
        using var playlist = new Playlist();

        MediaSource premiere = await playlist.FetchAsync(Premiere);

        Assert.True(playlist.IsQueued(premiere));
        Assert.Same(premiere, playlist.Sources()[0]);
        Assert.Same(premiere, await playlist.EchoAsync(premiere));
        Assert.Same(premiere, (await playlist.PlaylistLaterAsync())[0]);
    }

    [Fact]
    public async Task SuspendArgument_IsTheSameCSharpObject()
    {
        using var playlist = new Playlist();
        MediaSource oreo = Sources.Oreo();

        Assert.True(await playlist.AdoptAsync(oreo));

        Assert.True(playlist.IsQueued(oreo));
        Assert.Same(oreo, await playlist.EchoAsync(oreo));
    }

    [Fact]
    public async Task SuspendNullablePositions_CarryNullAndAValueBothWays()
    {
        using var playlist = new Playlist();

        Assert.Null(await playlist.FetchMaybeAsync(null));
        Assert.NotNull(await playlist.FetchMaybeAsync(Premiere));
        Assert.False(await playlist.AdoptMaybeAsync(null));
        Assert.True(await playlist.AdoptMaybeAsync(Sources.Mylo()));
    }

    [Fact]
    public async Task CancelledSuspendCall_ThrowsOperationCanceled()
    {
        using var playlist = new Playlist();
        using var cancellation = new CancellationTokenSource();

        Task<int> holding = playlist.HoldAsync(Sources.Oreo(), cancellation.Token);
        cancellation.Cancel();

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => holding);
    }

    [Fact]
    public async Task NullIntoANonNullSuspendArgument_ThrowsArgumentNullException()
    {
        using var playlist = new Playlist();

        await Assert.ThrowsAsync<ArgumentNullException>(() => playlist.AdoptAsync(null!));
    }

    // `Flow`: elements, a nullable element, a `StateFlow`, and a collector that stops early.
    [Fact]
    public async Task FlowElements_AreKotlinsSources()
    {
        using var playlist = new Playlist();
        MediaSource premiere = playlist.Add(Premiere);
        MediaSource oreo = Sources.Oreo();
        playlist.Enqueue([oreo]);

        List<MediaSource> streamed = await Collect(playlist.Stream());
        List<MediaSource?> maybe = await Collect(playlist.StreamMaybe());

        Assert.Equal([premiere, oreo], streamed);
        Assert.Same(oreo, streamed[1]);
        Assert.Null(maybe[0]);
        Assert.Same(premiere, maybe[1]);
        Assert.Same(premiere, playlist.Current.Value);
        Assert.Equal(3, (await Collect(playlist.Endless(Premiere), limit: 3)).Count);
    }

    // A C# `IAsyncEnumerable<MediaSource>` is a Kotlin `Flow` parameter: each element crosses in as
    // the same object, at a `suspend` member and at a plain method that keeps the flow.
    [Fact]
    public async Task FlowSource_CarriesCSharpSourcesIn()
    {
        using var playlist = new Playlist();
        MediaSource oreo = Sources.Oreo();
        MediaSource mylo = Sources.Mylo();
        playlist.Enqueue([oreo]);

        Assert.Equal(1, await playlist.CountQueuedAsync(Async(oreo, mylo)));
        Assert.Equal(1, await playlist.CountPresentAsync(Async<MediaSource?>(null, mylo)));

        playlist.Feed(Async(mylo));
        Assert.Equal(1, await playlist.DrainAsync());
        Assert.True(playlist.IsQueued(mylo));
    }

    [Fact]
    public void ListElements_CrossBothWaysAsTheSameObjects()
    {
        using var playlist = new Playlist();
        MediaSource oreo = Sources.Oreo();
        MediaSource mylo = Sources.Mylo();

        Assert.Equal(2, playlist.Enqueue([oreo, mylo]));

        Assert.True(playlist.IsQueued(oreo));
        Assert.True(playlist.IsQueued(mylo));
        IReadOnlyList<MediaSource> sources = playlist.Sources();
        Assert.Same(oreo, sources[0]);
        Assert.Same(mylo, sources[1]);
        Assert.Null(playlist.SourcesOrNone()[2]);
        Assert.Null(playlist.SourcesOrNull(present: false));
        Assert.Same(mylo, playlist.SourcesOrNull(present: true)![1]);
        Assert.Equal(1, playlist.EnqueueMaybe([oreo, null]));
        IReadOnlyList<IReadOnlyList<MediaSource>> shelves = playlist.Shelves();
        Assert.Same(mylo, shelves[1][1]);
        Assert.Equal(4, playlist.Stack(shelves));
    }

    // `Set` elements and `Map` keys rely on equality after a second crossing: Kotlin's projected
    // class compares by COM identity, and C# gets the same RCW back.
    [Fact]
    public void SetElementsAndMapKeys_MatchAfterASecondCrossing()
    {
        using var playlist = new Playlist();
        MediaSource oreo = Sources.Oreo();
        MediaSource mylo = Sources.Mylo();
        playlist.Enqueue([oreo, mylo]);

        Assert.Contains(oreo, playlist.Library());
        Assert.True(playlist.Shelve(new HashSet<MediaSource> { oreo }, oreo));
        Assert.False(playlist.Shelve(new HashSet<MediaSource> { oreo }, mylo));
        Assert.Same(mylo, playlist.Index()["1"]);
        Assert.Equal(
            2,
            playlist.Catalog(new Dictionary<string, MediaSource> { ["a"] = oreo, ["b"] = mylo }));
        Assert.Equal("0", playlist.Keyed()[oreo]);
        Assert.Equal(
            "mylo",
            playlist.Lookup(new Dictionary<MediaSource, string> { [mylo] = "mylo" }, mylo));
        Assert.Null(playlist.Lookup(new Dictionary<MediaSource, string> { [mylo] = "mylo" }, oreo));
    }

    [Fact]
    public void MappedClassElements_AreSystemUri()
    {
        using var playlist = new Playlist();

        IReadOnlyList<Uri> links =
            playlist.Links(["http://oreo.example/a", "http://mylo.example/b"]);

        Assert.Equal("mylo.example", links[1].Host);
        Assert.Equal(["oreo.example"], playlist.Hosts([new Uri("http://oreo.example/c")]));
    }

    [Fact]
    public void NullIntoANonNullList_ThrowsArgumentNullException_AndNothingIsQueued()
    {
        using var playlist = new Playlist();

        Assert.Throws<ArgumentNullException>(() => playlist.Enqueue([Sources.Oreo(), null!]));

        Assert.Equal(0, playlist.Size());
    }

    // The list's Kotlin `get` throws at index 1. `nuget_list_get` has no error slot, so the throw
    // aborts the test host instead of reaching C# (ADR-245 slice 5 report).
    [Fact(Skip = "nuget_list_get has no error slot: a throwing Kotlin List.get aborts the process")]
    public void ListThatFailsPartWay_SurfacesKotlinsException()
    {
        using var playlist = new Playlist();
        playlist.Add(Premiere);

        Exception thrown = Assert.ThrowsAny<Exception>(() => playlist.BrokenSources());

        Assert.Contains("Oreo knocked the second reel off the shelf", thrown.Message);
    }

    [Fact]
    public void Result_ReturnsTheSourceOrThrows()
    {
        using var playlist = new Playlist();
        MediaSource oreo = Sources.Oreo();
        playlist.Enqueue([oreo]);

        Assert.Same(oreo, playlist.Attempt(0));
        Assert.ThrowsAny<Exception>(() => playlist.Attempt(5));
        Assert.True(playlist.TryAttempt(0, out MediaSource? value, out _));
        Assert.Same(oreo, value);
        Assert.False(playlist.TryAttempt(5, out _, out Exception? failure));
        Assert.NotNull(failure);
        Assert.Null(playlist.AttemptMaybe(9));
        Assert.Same(oreo, playlist.AttemptAll()[0]);
    }

    // `Any` out reaches C# as the projected class (the probe export), a mapped class as
    // `System.Uri`; `Any` in reaches Kotlin as the `kotlin-winrt` object, not a managed box.
    [Fact]
    public void Any_CarriesTheProjectedClassBothWays()
    {
        using var playlist = new Playlist();
        MediaSource oreo = Sources.Oreo();
        playlist.Enqueue([oreo]);

        Assert.Same(oreo, playlist.Anything(0));
        Assert.Null(playlist.AnythingMaybe(9));
        Assert.Equal(
            "oreo.example",
            Assert.IsType<Uri>(playlist.AnyLink("http://oreo.example/")).Host);
        Assert.Equal("queued MediaSource", playlist.KindOf(oreo));
        Assert.Equal("MediaSource", playlist.KindOf(Sources.Mylo()));
        Assert.Equal("Uri mylo.example", playlist.KindOf(new Uri("http://mylo.example/")));
        Assert.Equal("null", playlist.KindOf(null));
        Assert.Equal("String", playlist.KindOf("Oreo"));
    }

    [Fact]
    public async Task Lambdas_CarrySourcesAndListsBothWays()
    {
        using var playlist = new Playlist();
        MediaSource oreo = Sources.Oreo();
        MediaSource mylo = Sources.Mylo();

        Assert.True(await playlist.AwaitAsync(async _ =>
        {
            await Task.Yield();
            return oreo;
        }));
        Assert.True(playlist.IsQueued(oreo));
        Assert.False(await playlist.AwaitMaybeAsync(_ => Task.FromResult<MediaSource?>(null)));
        Assert.Equal(
            1,
            await playlist.AwaitAllAsync(_ => Task.FromResult<IReadOnlyList<MediaSource>>([mylo])));
        Assert.True(playlist.IsQueued(mylo));
        Assert.Equal(1, playlist.Gather(() => [oreo]));

        IReadOnlyList<MediaSource>? seen = null;
        playlist.InspectAll(sources => seen = sources);
        Assert.Same(mylo, seen![1]);

        var announced = new List<MediaSource>();
        playlist.Register((source, _) =>
        {
            announced.Add(source);
            return Task.CompletedTask;
        });
        Assert.Equal(3, await playlist.AnnounceAsync());
        Assert.Same(oreo, announced[0]);
        playlist.UnregisterAll();
    }

    private sealed class Curator(MediaSource pick, MediaSource other) : ICurator
    {
        public async Task<MediaSource> PickAsync(CancellationToken cancellationToken = default)
        {
            await Task.Yield();
            return pick;
        }

        public Task<MediaSource?> PickMaybeAsync(CancellationToken cancellationToken = default) =>
            Task.FromResult<MediaSource?>(null);

        public IReadOnlyList<MediaSource> All() => [pick, other];

        public KotlinFlow<MediaSource> Watch() => KotlinFlow<MediaSource>.From(Async(pick, other));

        public void Dispose()
        {
        }

        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }

    // A C# class implementing a Kotlin interface whose members await, list and emit sources.
    [Fact]
    public async Task CSharpCurator_CrossesThroughEverySlot()
    {
        using var playlist = new Playlist();
        MediaSource oreo = Sources.Oreo();
        var curator = new Curator(oreo, Sources.Mylo());

        Assert.True(await Gallery.PickIntoAsync(curator, playlist));
        Assert.True(playlist.IsQueued(oreo));
        Assert.False(await Gallery.HasPickAsync(curator));
        Assert.Equal(2, Gallery.CountAll(curator));
        Assert.Equal(2, await Gallery.CountWatchedAsync(curator));
    }
}
