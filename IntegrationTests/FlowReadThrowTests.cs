using TestLibrary;
using TestLibrary.Mishaps;

namespace IntegrationTests;

/// <summary>
/// ADR-030 on the flow routes. A flow member that throws before it has a flow to answer used to
/// take the process down, because its export had no error slot. Each row jams the flap, sees the
/// Kotlin exception, and then reads the same member with the flap free again.
/// <para>
/// Mylo sits at the jammed flap and files a complaint.
/// </para>
/// </summary>
public class FlowReadThrowTests
{
    private static async IAsyncEnumerable<int> Each(params int[] items)
    {
        foreach (int item in items)
        {
            await Task.Yield();
            yield return item;
        }
    }

    private static void AssertJammed(Func<object?> read)
    {
        Exception ex = Assert.ThrowsAny<Exception>(read);
        Assert.Equal("kotlin.IllegalStateException", ((IKotlinException)ex).KotlinType);
        Assert.Equal("the flap is jammed", ex.Message);
    }

    [Fact]
    public void Properties_ThrowFromTheReadThatRanTheGetter()
    {
        using var flap = new CatFlap();
        KotlinStateFlow<bool> open = flap.Open;
        KotlinMutableStateFlow<int> passes = flap.Passes;
        KotlinSharedFlow<int> bell = flap.Bell;

        flap.Jammed = true;
        AssertJammed(() => open.Value);
        AssertJammed(() => passes.Value);
        AssertJammed(() => bell.ReplayCache);
        AssertJammed(() => flap.Visits);

        flap.Jammed = false;
        Assert.True(open.Value);
        Assert.Equal(3, passes.Value);
        Assert.Equal([7], bell.ReplayCache);
        Assert.NotNull(flap.Visits);
    }

    [Fact]
    public async Task Collect_ReportsTheGettersThrowToTheEnumerator()
    {
        using var flap = new CatFlap();
        KotlinStateFlow<bool> open = flap.Open;

        flap.Jammed = true;
        Exception ex = await Assert.ThrowsAnyAsync<Exception>(async () =>
        {
            await foreach (bool _ in open) { }
        });
        Assert.Equal("kotlin.IllegalStateException", ((IKotlinException)ex).KotlinType);
    }

    [Fact]
    public async Task Setter_ThrowsForEveryKindOfFlowAndKeepsTheOldOne()
    {
        using var flap = new CatFlap();
        using var other = new CatFlap();
        using KotlinMutableStateFlow<int> kotlinMade = KotlinMutableStateFlow<int>.Create(9);
        KotlinFlow<int> visits = Assert.IsType<KotlinFlow<int>>(other.Visits);

        flap.Jammed = true;
        AssertJammed(() => { flap.Visits = kotlinMade; return null; });
        AssertJammed(() => { flap.Visits = visits; return null; });
        AssertJammed(() => { flap.Visits = KotlinFlow<int>.From(Each(4)); return null; });
        AssertJammed(() => { flap.Visits = null; return null; });
        Assert.Equal(1, await flap.FirstVisitAsync());

        flap.Jammed = false;
        flap.Visits = kotlinMade;
        Assert.Equal(9, await flap.FirstVisitAsync());
        flap.Visits = KotlinFlow<int>.From(Each(4));
        Assert.Equal(4, await flap.FirstVisitAsync());
        flap.Visits = null;
        Assert.Null(await flap.FirstVisitAsync());
    }

    [Fact]
    public async Task Setter_ThrowsWhatTheOtherOwnersGetterThrew()
    {
        using var flap = new CatFlap();
        using var other = new CatFlap();
        KotlinFlow<int>? visits = other.Visits;

        other.Jammed = true;
        AssertJammed(() => { flap.Visits = visits; return null; });
        Assert.Equal(1, await flap.FirstVisitAsync());
    }

    [Fact]
    public void ReinvokedReturns_ThrowFromTheProbeAndFromEveryRead()
    {
        using var flap = new CatFlap();
        List<string> cats = ["Mylo", "Oreo"];
        KotlinStateFlow<int> count = flap.Count(2);
        KotlinStateFlow<string> lastSeen = Assert.IsType<KotlinStateFlow<string>>(flap.LastSeen(cats));

        flap.Jammed = true;
        AssertJammed(() => count.Value);
        AssertJammed(() => lastSeen.Value);
        AssertJammed(() => flap.LastSeen(cats));

        flap.Jammed = false;
        Assert.Equal(2, count.Value);
        Assert.Equal("Oreo", lastSeen.Value);
        Assert.Null(flap.LastSeen([]));
    }

    [Fact]
    public void HeldReturns_ThrowFromTheCallItself()
    {
        using var flap = new CatFlap();
        List<string> cats = ["Mylo", "Oreo"];

        flap.Jammed = true;
        AssertJammed(() => flap.Tally(cats));
        AssertJammed(() => flap.Knocks(1));

        flap.Jammed = false;
        using KotlinMutableStateFlow<int> tally = flap.Tally(cats);
        using KotlinMutableSharedFlow<int> knocks = flap.Knocks(1);
        Assert.Equal(2, tally.Value);
        Assert.Equal([1], knocks.ReplayCache);
    }

    [Fact]
    public void StaticFlow_ThrowsFromTheRead()
    {
        KotlinStateFlow<int> entries = FlapLog.Entries;
        Exception ex = Assert.ThrowsAny<Exception>(() => entries.Value);
        Assert.Equal("the log is behind the flap", ex.Message);
    }
}
