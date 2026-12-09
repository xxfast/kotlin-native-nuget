using System.Runtime.CompilerServices;
using TestWinRTLibrary;
using Windows.Foundation;
using Windows.Graphics;
using Windows.Media;

namespace WinRTLeakTests;

/// <summary>
/// ADR-245 decision 9: a WinRT struct owns nothing COM, but every crossing mints a Kotlin bytes
/// handle (<c>nuget_bytes_create</c> one way, a returned <c>ByteArray</c> the other), and an erased
/// position boxes the struct behind a Kotlin handle too. After every position the struct reaches,
/// <c>NugetMarshal.LiveHandles</c> must be back where it was, with no tolerance band.
///
/// Every crossing happens in a <c>NoInlining</c> frame, so no stack slot in the asserting frame
/// keeps a wrapper alive.
/// </summary>
public class StructLeakTests
{
    private const int Crossings = 50;

    private static async IAsyncEnumerable<T> Async<T>(params T[] values)
    {
        foreach (T value in values)
        {
            await Task.Yield();
            yield return value;
        }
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

    private static async Task AssertNoHandleLeakAsync(Func<Task> crossing)
    {
        await SettleAsync();
        long before = NugetMarshal.LiveHandles;

        await crossing();
        await SettleAsync();

        Assert.Equal(before, NugetMarshal.LiveHandles);
    }

    // Release sites: the C# bytes prelude's dispose per argument, `ReadBytes` per result, the
    // nullable and per-element arms, the receiver's bytes, and a data class component.
    [Fact]
    public Task DirectPositions_ReturnLiveHandlesToBaseline() => AssertNoHandleLeakAsync(Direct);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task Direct()
    {
        using var perch = new Perch(new Point(1, 2));
        for (int i = 0; i < Crossings; i++)
        {
            perch.Spot = new Point(1, 2);
            _ = perch.Spot;
            perch.LastNap = new MediaTimeRange(TimeSpan.FromSeconds(1), TimeSpan.FromSeconds(2));
            _ = perch.LastNap;
            perch.LastNap = null;
            _ = perch.Grow(new SizeInt32(3, 4));
            _ = perch.MaybeSpot(true);
            _ = perch.IsPresent(new Point(1, 1));
            _ = perch.IsPresent(null);
            _ = perch.TotalArea(perch.Sizes());
            _ = perch.CountDistinct(perch.DistinctSizes());
            _ = perch.Named();
            _ = perch.Lookup(new Dictionary<SizeInt32, string> { [new SizeInt32(640, 480)] = "mylo" });
            _ = perch.CountPresent(perch.Maybes());
            _ = new Point(1, 2).Offset(3);
            using var sighting = new Sighting(new Point(5, 6), "Mylo");
            _ = sighting.At;
        }
        return Task.CompletedTask;
    }

    // Release sites: the gated `Factories`, `Boxers` and `KotlinTypes` rows (box and unbox
    // exports, the bytes handle disposed in the `Boxers` `finally`), the `Result` payload, the
    // state flow's write box and read, and a stored listener's payload.
    [Fact]
    public Task ErasedPositions_ReturnLiveHandlesToBaseline() => AssertNoHandleLeakAsync(Erased);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task Erased()
    {
        using var perch = new Perch(new Point(1, 2));
        Func<SizeInt32, int> measurer = perch.Measurer();
        perch.Listener = _ => { };
        for (int i = 0; i < Crossings; i++)
        {
            _ = perch.AreaOfBoxed(perch.Boxed());
            perch.Inspect(_ => { });
            _ = perch.Measure(() => new SizeInt32(5, 6));
            _ = measurer(new SizeInt32(7, 8));
            _ = perch.Attempt(true);
            Assert.ThrowsAny<Exception>(() => perch.Attempt(false));
            perch.Held.Value = new SizeInt32(i, i + 1);
            _ = perch.Held.Value;
            _ = perch.State.Value;
            perch.Announce();
        }
        perch.Listener = null;
        return Task.CompletedTask;
    }

    // Release sites: the suspend result and argument, and a `Flow` element each way.
    [Fact]
    public Task AsyncPositions_ReturnLiveHandlesToBaseline() => AssertNoHandleLeakAsync(AsyncCrossings);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static async Task AsyncCrossings()
    {
        using var perch = new Perch(new Point(1, 2));
        for (int i = 0; i < Crossings; i++)
        {
            _ = await perch.LaterAsync();
            _ = await perch.AreaLaterAsync(new SizeInt32(3, 4));
            await foreach (SizeInt32 _ in perch.Stream()) { }
            _ = await perch.TotalOfAsync(Async(new SizeInt32(1, 2), new SizeInt32(3, 4)));
        }
    }
}
