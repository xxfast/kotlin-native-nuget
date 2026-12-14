using System.Runtime.CompilerServices;
using TestLibrary;
using TestLibrary.Menagerie;

namespace LeakTests;

/// <summary>
/// ADR-245 slice 5 on the GCHandle wire, counted. A C# goat handed to Kotlin is held by a
/// GCHandle, which <c>NugetMarshal.LiveHandles</c> cannot see (ADR-120 counts StableRefs), so
/// the proof for the C#-to-Kotlin direction is the goat itself: once Kotlin drops it and both
/// collectors run, it must be gone. The Kotlin-to-C# direction mints StableRefs (Billy's bridges,
/// the erased boxes), so those rows assert the live count, exactly. Each row names the release
/// site.
/// </summary>
public class GranaryLeakTests
{
    private sealed class MarkedGoat : Test.Menagerie.IFeedable
    {
        public string Describe() => "a marked goat";

        public int Legs => 4;

        public void Feed(string food) { }

        public string? Nickname { get; set; }
    }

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

    // Both collectors every round, Kotlin first: its cleaners free the GCHandles, then .NET can
    // collect the goat.
    private static async Task<bool> CollectedWithin(WeakReference goat, TimeSpan budget)
    {
        DateTime deadline = DateTime.UtcNow + budget;
        while (DateTime.UtcNow < deadline)
        {
            NugetMarshal.GcCollect();
            GC.Collect();
            GC.WaitForPendingFinalizers();
            GC.Collect();
            if (!goat.IsAlive) return true;
            await Task.Delay(25);
        }
        return false;
    }

    private static async Task AssertCollected(Func<Task<WeakReference>> crossing, string site)
    {
        WeakReference goat = await crossing();

        Assert.True(
            await CollectedWithin(goat, TimeSpan.FromSeconds(5)),
            $"the C# goat stayed reachable after Kotlin dropped it: {site}");
    }

    private static async Task SettleAsync()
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

    private static async Task AssertNoHandleLeak(Func<Task> crossing)
    {
        await SettleAsync();
        long before = NugetMarshal.LiveHandles;

        await crossing();
        await SettleAsync();

        Assert.Equal(before, NugetMarshal.LiveHandles);
    }

    // Release site: a list, set and map element's GCHandle, given per element and freed once
    // Kotlin drops the goat.
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task CollectionsIn_FreeEveryElement() =>
        AssertCollected(CollectionsIn, "a list, set or map element's GCHandle was never freed");

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task<WeakReference> CollectionsIn()
    {
        var goat = new MarkedGoat();
        using var granary = new Granary();
        granary.House([goat, goat]);
        granary.HouseMaybe([goat, null]);
        granary.IsFlocked(new HashSet<Test.Menagerie.IFeedable> { goat }, goat);
        granary.TagOf(new Dictionary<Test.Menagerie.IFeedable, string> { [goat] = "goat" }, goat);
        _ = granary.Residents();
        _ = granary.Flock();
        _ = granary.NameTags();
        _ = granary.Rows();
        granary.Clear();
        return Task.FromResult(new WeakReference(goat));
    }

    // Release site: a null element after a given one; the list builder's failure path frees it.
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task NullElementPartWay_FreesTheElementsAlreadyGiven() =>
        AssertCollected(NullMidList, "a null element's failure path left a given GCHandle");

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task<WeakReference> NullMidList()
    {
        var goat = new MarkedGoat();
        using var granary = new Granary();
        Assert.Throws<ArgumentNullException>(() => granary.House([goat, null!]));
        return Task.FromResult(new WeakReference(goat));
    }

    // Release site: a `suspend` argument and result, and a cancelled call's argument.
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task SuspendAndCancelled_FreeTheArgument() =>
        AssertCollected(Suspend, "a suspend argument's GCHandle was never freed");

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task<WeakReference> Suspend()
    {
        var goat = new MarkedGoat();
        using (var granary = new Granary())
        {
            await granary.AdmitAsync(goat);
            _ = await granary.FetchAsync();
            _ = await granary.EchoAsync(goat);
            granary.Clear();
            using var cancellation = new CancellationTokenSource();
            Task<int> holding = granary.HoldAsync(goat, cancellation.Token);
            await Task.Yield();
            cancellation.Cancel();
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => holding);
        }
        return new WeakReference(goat);
    }

    // Release site: none of the bridge's own, which is the point. A `Dispatchers.Default` worker
    // keeps the last task it took while parked on its queue, until it parks there again, and a
    // task reaches its call's captured arguments. An idle worker so pinned a finished call's goat
    // (one call per worker at most) until unrelated work reached that worker: no GC round frees
    // it, which is how the row above failed on CI. Which worker keeps which task is a race, so
    // this storm is wider than the pool, to make workers park on the queue. Every goat must go.
    [Trait("Direction", "Reverse")]
    [Fact]
    public void SuspendStorm_LeavesNoArgumentWithAnIdleWorker()
    {
        WeakReference[] goats = Storm();

        int alive = goats.Length;
        DateTime deadline = DateTime.UtcNow + TimeSpan.FromSeconds(5);
        while (DateTime.UtcNow < deadline)
        {
            NugetMarshal.GcCollect();
            GC.Collect();
            GC.WaitForPendingFinalizers();
            GC.Collect();
            alive = goats.Count(goat => goat.IsAlive);
            if (alive == 0) return;
            Thread.Sleep(25);
        }

        Assert.Fail(
            $"{alive} of {goats.Length} C# goats stayed reachable after their suspend calls " +
            "finished: an idle dispatcher worker still holds a finished call's arguments");
    }

    // No async frame: every await is a blocking wait, and the herd and the calls are cleared
    // before returning, so nothing C# keeps can reach a goat.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference[] Storm()
    {
        const int Rounds = 10;
        const int Width = 64;
        var goats = new List<WeakReference>();
        for (int round = 0; round < Rounds; round++)
        {
            var herd = new MarkedGoat[Width];
            for (int i = 0; i < Width; i++)
            {
                herd[i] = new MarkedGoat();
                goats.Add(new WeakReference(herd[i]));
            }

            var calls = new Task[Width];
            using (var granary = new Granary())
            using (var cancellation = new CancellationTokenSource())
            {
                // Even rounds complete, odd rounds are cancelled while parked.
                bool cancelled = round % 2 == 1;
                Parallel.For(0, Width, i => calls[i] = cancelled
                    ? granary.HoldAsync(herd[i], cancellation.Token)
                    : granary.EchoAsync(herd[i]));
                if (cancelled)
                {
                    Thread.Sleep(20);
                    cancellation.Cancel();
                }
                try
                {
                    Task.WaitAll(calls);
                }
                catch (AggregateException) when (cancelled)
                {
                }
                Assert.All(calls, call => Assert.Equal(cancelled, call.IsCanceled));
            }
            Array.Clear(calls);
            Array.Clear(herd);
        }
        return goats.ToArray();
    }

    // Release site: a `Flow` element out, a C# `IAsyncEnumerable` element in, and a C#-implemented
    // interface slot's results.
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task FlowsAndSlots_FreeEveryElement() =>
        AssertCollected(
            FlowsAndSlots, "a Flow element's or a slot result's GCHandle was never freed");

    private sealed class Caretaker(Test.Menagerie.IFeedable goat) : ICaretaker
    {
        public Task<Test.Menagerie.IFeedable> FetchAsync(
            CancellationToken cancellationToken = default) =>
            Task.FromResult(goat);

        public IReadOnlyList<Test.Menagerie.IFeedable> Herd() => [goat];

        public KotlinFlow<Test.Menagerie.IFeedable> Watch() =>
            KotlinFlow<Test.Menagerie.IFeedable>.From(Async(goat));

        public void Dispose()
        {
        }

        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task<WeakReference> FlowsAndSlots()
    {
        var goat = new MarkedGoat();
        using (var granary = new Granary())
        {
            granary.House([goat, goat]);
            await Drain(granary.Parade());
            await Drain(granary.Parade(), limit: 1);
            _ = granary.Newest.Value;
            await granary.CountHousedAsync(Async<Test.Menagerie.IFeedable>(goat, goat));
            await granary.AwaitAsync(_ => Task.FromResult<Test.Menagerie.IFeedable>(goat));
            await granary.AwaitAllAsync(
                _ => Task.FromResult<IReadOnlyList<Test.Menagerie.IFeedable>>([goat]));
            granary.Gather(() => [goat]);
            granary.Clear();
            var caretaker = new Caretaker(goat);
            await Shed.DescribeFetchedAsync(caretaker);
            Shed.HerdSize(caretaker);
            await Shed.CountWatchedAsync(caretaker);
        }
        return new WeakReference(goat);
    }

    // Release site: the `Bound` thunk's ctx miss, which frees the GCHandle payload of a lambda
    // Kotlin kept past its call and invoked late (backlog
    // `gchandle-lambda-payload-late-invocation-disposes-a-gchandle`).
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task LateLambdaPayload_FreesItsGCHandle() =>
        AssertCollected(LateLambda, "a late-invoked lambda's GCHandle payload was never freed");

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task<WeakReference> LateLambda()
    {
        var goat = new MarkedGoat();
        using (var pen = new Pen())
        {
            pen.Adopt(goat);
            pen.Keep(_ => 1);
            for (int i = 0; i < 10; i++)
            {
                Assert.Equal("missed", pen.InspectKept());
            }
        }
        return Task.FromResult(new WeakReference(goat));
    }

    // The same ctx miss, counted: the payload is a GCHandle, so freeing it must leave the Kotlin
    // live count alone. The pre-fix spelling handed it to `NugetMarshal.Dispose`, which ran
    // `NugetHandles.release` on it and dropped the count once per late call (and disposed a .NET
    // handle-table slot as a `StableRef`, which happens to free the goat: the row above cannot
    // tell that spelling from the fix, this one can).
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task LateLambdaPayload_LeavesTheKotlinLiveCountAlone() =>
        AssertNoHandleLeak(LateInvocations);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task LateInvocations()
    {
        using var pen = new Pen();
        pen.Adopt(new MarkedGoat());
        pen.Keep(_ => 1);
        for (int i = 0; i < 10; i++)
        {
            Assert.Equal("missed", pen.InspectKept());
        }
        return Task.CompletedTask;
    }

    // Release site: a list whose second read throws. The error reaches C# through the read's error
    // slot (it used to abort the host), the error envelope is released, and so is the `Stable`
    // the first read already wrapped. The count inside the crossing runs before any GC: a dropped
    // wrapper's finalizer would release it during the settle and hide a read that never did.
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task ListThatFailsPartWay_ReleasesWhatItRead() =>
        AssertNoHandleLeak(() => FailPartWay(granary => granary.BrokenStables()));

    // Release site: the same through `ReadList`, `ReadSet` and `ReadMap` (a property read), which
    // release what they read in their own catch, apart from `ReadOwnedList`'s.
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task ListPropertyThatFailsPartWay_ReleasesWhatItRead() =>
        AssertNoHandleLeak(() => FailPartWay(granary => granary.BrokenStableRow));

    [Trait("Direction", "Reverse")]
    [Fact]
    public Task SetThatFailsPartWay_ReleasesWhatItRead() =>
        AssertNoHandleLeak(() => FailPartWay(granary => granary.BrokenStableSet));

    [Trait("Direction", "Reverse")]
    [Fact]
    public Task MapThatFailsPartWay_ReleasesWhatItRead() =>
        AssertNoHandleLeak(() => FailPartWay(granary => granary.BrokenStableMap));

    // PR #631 review 7: the value read throws after its key was wrapped, before the key is in the
    // dictionary, so the catch must release that key itself.
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task MapValueThatFails_ReleasesItsKey() =>
        AssertNoHandleLeak(() => FailPartWay(granary => granary.BrokenStableKeys));

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task FailPartWay(Func<Granary, object> read)
    {
        using var granary = new Granary();
        long before = NugetMarshal.LiveHandles;
        for (int i = 0; i < 10; i++)
        {
            Exception thrown = Assert.ThrowsAny<Exception>(() => read(granary));
            Assert.Contains("Billy kicked the second stall down", thrown.Message);
        }
        Assert.Equal(before, NugetMarshal.LiveHandles);
        return Task.CompletedTask;
    }

    // Release site: Billy's minted bridges at every erased result, a result after cancellation,
    // and a flow cancelled mid-emission.
    [Trait("Direction", "Reverse")]
    [Fact]
    public Task KotlinGoatsOut_ReturnLiveHandlesToBaseline() => AssertNoHandleLeak(KotlinGoatsOut);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task KotlinGoatsOut()
    {
        using var granary = new Granary();
        for (int i = 0; i < 10; i++)
        {
            _ = await granary.FetchAsync();
            await Drain(granary.Endless(), limit: 3);
            using var cancellation = new CancellationTokenSource();
            Task<Test.Menagerie.IFeedable> late = granary.LateAsync(cancellation.Token);
            cancellation.Cancel();
            // Billy ignores the cancellation (`NonCancellable`), so the result may still arrive.
            try
            {
                _ = await late;
            }
            catch (OperationCanceledException)
            {
            }
        }
        // `late` returns after 300 ms whatever C# did; give every result time to arrive.
        await Task.Delay(1000);
    }
}
