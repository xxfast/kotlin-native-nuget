using Test.Menagerie;
using TestLibrary;
using TestLibrary.Menagerie;

namespace IntegrationTests;

/// <summary>
/// ADR-245 slice 5 on the GCHandle wire: a bound C# interface (<c>Test.Menagerie.IFeedable</c>,
/// ADR-088) at the async, collection and <c>Result</c> positions, and at the interface members and
/// lambdas that carry it. A C# goat Kotlin housed is found again by name (<c>Granary.IsHoused</c>)
/// when the same object crosses a second time, as each crossing is a fresh Kotlin proxy, and comes
/// back out as that same C# object; Billy, the Kotlin-implemented goat, comes out as a minted
/// bridge.
/// </summary>
public class GranaryTests
{
    private sealed class BarnCat(string name) : IFeedable
    {
        public string Describe() => name;

        public int Legs => 4;

        public void Feed(string food) { }

        public string? Nickname { get; set; }
    }

    private static BarnCat Oreo() => new("Oreo");

    private static BarnCat Mylo() => new("Mylo");

    private static Type StaticType<T>(T _) => typeof(T);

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

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Positions_SpellTheBoundInterface()
    {
        using var granary = new Granary();

        Assert.Equal(
            typeof(IReadOnlyList<IFeedable>),
            StaticType(granary.Residents()));
        Assert.Equal(
            typeof(IReadOnlySet<IFeedable>),
            StaticType(granary.Flock()));
        Assert.Equal(
            typeof(IReadOnlyDictionary<IFeedable, string>),
            StaticType(granary.NameTags()));
        Assert.Equal(typeof(Task<IFeedable>), typeof(Granary).GetMethod("FetchAsync")!.ReturnType);
        Assert.Equal(
            typeof(KotlinFlow<IFeedable>),
            StaticType(granary.Parade()));
        Assert.Equal(
            typeof(KotlinStateFlow<IFeedable?>),
            StaticType(granary.Newest));
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public async Task Suspend_CarriesTheSameGoatBothWays()
    {
        using var granary = new Granary();
        BarnCat oreo = Oreo();

        Assert.Equal("Billy the barn goat", (await granary.FetchAsync()).Describe());
        Assert.Null(await granary.FetchMaybeAsync());
        Assert.Equal(1, await granary.AdmitAsync(oreo));

        Assert.True(granary.IsHoused(oreo));
        Assert.Same(oreo, await granary.FetchAsync());
        Assert.Same(oreo, await granary.FetchMaybeAsync());
        Assert.Same(oreo, await granary.EchoAsync(oreo));
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public async Task CancelledSuspendCall_ThrowsOperationCanceled()
    {
        using var granary = new Granary();
        using var cancellation = new CancellationTokenSource();

        Task<int> holding = granary.HoldAsync(Oreo(), cancellation.Token);
        cancellation.Cancel();

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => holding);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public async Task FlowElements_AreTheHousedGoats()
    {
        using var granary = new Granary();
        BarnCat oreo = Oreo();
        BarnCat mylo = Mylo();
        granary.House([oreo, mylo]);

        List<IFeedable> paraded = await Collect(granary.Parade());
        List<IFeedable?> maybe = await Collect(granary.ParadeOrNone());

        Assert.Same(oreo, paraded[0]);
        Assert.Same(mylo, paraded[1]);
        Assert.Null(maybe[0]);
        Assert.Same(mylo, granary.Newest.Value);
        Assert.Equal(3, (await Collect(granary.Endless(), limit: 3)).Count);
        BarnCat stray = new("Stray");
        Assert.Equal(1, await granary.CountHousedAsync(Async<IFeedable>(oreo, stray)));
    }

    /// <summary>
    /// Known limitation, pinned so a change is seen, not intended behaviour: a C# object crossed
    /// into Kotlin twice is two reverse proxies with no <c>equals</c> of their own, so
    /// <c>===</c>, <c>Set.contains</c> and <c>Map.get</c> all miss. The COM wire does not share
    /// it (<c>Playlist.Shelve</c> and <c>IsQueued</c> match a crossed source).
    /// </summary>
    [Trait("Direction", "Reverse")]
    [Fact]
    public void KnownLimitation_ACSharpObjectCrossedTwice_IsTwoUnequalKotlinProxies()
    {
        using var granary = new Granary();
        BarnCat oreo = Oreo();

        Assert.False(granary.SameKotlinObject(oreo, oreo));
        Assert.False(granary.FlockContains(new HashSet<IFeedable> { oreo }, oreo));
        Assert.Null(granary.TagLookup(new Dictionary<IFeedable, string> { [oreo] = "oreo" }, oreo));
        // The same C# object is behind both proxies all the same: found again by its name.
        granary.House([oreo]);
        Assert.True(granary.IsHoused(oreo));
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Collections_CrossBothWaysAsTheSameGoats()
    {
        using var granary = new Granary();
        BarnCat oreo = Oreo();
        BarnCat mylo = Mylo();

        Assert.Equal(2, granary.House([oreo, mylo]));

        IReadOnlyList<IFeedable> residents = granary.Residents();
        Assert.Same(oreo, residents[0]);
        Assert.Same(mylo, residents[1]);
        Assert.Null(granary.ResidentsOrNone()[2]);
        Assert.Equal(1, granary.HouseMaybe([oreo, null]));
        Assert.Contains(oreo, granary.Flock());
        Assert.True(granary.IsFlocked(new HashSet<IFeedable> { oreo }, oreo));
        Assert.False(granary.IsFlocked(new HashSet<IFeedable> { oreo }, mylo));
        Assert.Same(mylo, granary.Stalls()["1"]);
        Assert.Equal("0", granary.NameTags()[oreo]);
        Assert.Equal(
            "mylo",
            granary.TagOf(new Dictionary<IFeedable, string> { [mylo] = "mylo" }, mylo));
        Assert.Same(mylo, granary.Rows()[1][1]);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void NullIntoANonNullList_ThrowsArgumentNullException_AndNothingIsHoused()
    {
        using var granary = new Granary();

        Assert.Throws<ArgumentNullException>(() => granary.House([Oreo(), null!]));

        Assert.Equal(0, granary.Size());
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Result_ReturnsTheGoatOrThrows()
    {
        using var granary = new Granary();
        BarnCat oreo = Oreo();
        granary.House([oreo]);

        Assert.Same(oreo, granary.Attempt(0));
        Assert.ThrowsAny<Exception>(() => granary.Attempt(5));
        Assert.Null(granary.AttemptMaybe(9));
        Assert.Same(oreo, granary.AttemptAll()[0]);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public async Task Lambdas_CarryGoatsAndListsBothWays()
    {
        using var granary = new Granary();
        BarnCat oreo = Oreo();
        BarnCat mylo = Mylo();

        Assert.Equal(1, await granary.AwaitAsync(async _ =>
        {
            await Task.Yield();
            return oreo;
        }));
        Assert.Equal(
            2,
            await granary.AwaitAllAsync(_ => Task.FromResult<IReadOnlyList<IFeedable>>([mylo])));
        Assert.Equal(3, granary.Gather(() => [oreo]));
        IReadOnlyList<IFeedable>? seen = null;
        granary.InspectAll(goats => seen = goats);
        Assert.Same(mylo, seen![1]);
    }

    private sealed class CatCaretaker(IFeedable goat) : ICaretaker
    {
        public async Task<IFeedable> FetchAsync(CancellationToken cancellationToken = default)
        {
            await Task.Yield();
            return goat;
        }

        public IReadOnlyList<IFeedable> Herd() => [goat, goat];

        public KotlinFlow<IFeedable> Watch() => KotlinFlow<IFeedable>.From(Async(goat, goat));

        public void Dispose()
        {
        }

        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public async Task CSharpCaretaker_CrossesThroughEverySlot()
    {
        var caretaker = new CatCaretaker(Oreo());

        Assert.Equal("Oreo", await Shed.DescribeFetchedAsync(caretaker));
        Assert.Equal(2, Shed.HerdSize(caretaker));
        Assert.Equal(2, await Shed.CountWatchedAsync(caretaker));
    }
}
