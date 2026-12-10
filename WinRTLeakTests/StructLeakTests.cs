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
            _ = new Point(1, 2).Horizontal;
            _ = ((Point?)new Point(1, 2)).HasLocation;
            _ = ((Point?)null).HasLocation;
            using var sighting = new Sighting(new Point(5, 6), "Mylo");
            _ = sighting.At;
            using var copied = sighting.Copy(at: new Point(7, 8));
            _ = perch.Place(new Point(1, 2));
            _ = perch.MaybePlace(new Point(1, 2));
            _ = perch.MaybePlace(null);
        }
        return Task.CompletedTask;
    }

    // A refused input: a map entry whose value fails its null guard (directly, or inside a nested
    // collection) after its struct key's bytes handle is minted, and a source that throws on its
    // second element, a list's or either side of a map's, after the first one crossed.
    [Fact]
    public Task RefusedInputs_ReturnLiveHandlesToBaseline() => AssertNoHandleLeakAsync(Refused);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static Task Refused()
    {
        using var perch = new Perch(new Point(1, 2));
        var size = new SizeInt32(640, 480);
        for (int i = 0; i < Crossings; i++)
        {
            Assert.Throws<ArgumentNullException>(
                () => perch.Lookup(new Dictionary<SizeInt32, string> { [size] = null! }));
            Assert.Throws<ArgumentNullException>(
                () => perch.FrameCount(new Dictionary<SizeInt32, IReadOnlyList<string>> { [size] = ["a", null!] }));
            Assert.Throws<InvalidOperationException>(
                () => perch.TotalArea(new ThrowsOnSecond<SizeInt32>(size)));
            Assert.Throws<InvalidOperationException>(
                () => perch.IndexArea(new ThrowingMap<string, SizeInt32>(new("a", size))));
            Assert.Throws<InvalidOperationException>(
                () => perch.Lookup(new ThrowingMap<SizeInt32, string>(new(size, "a"))));
        }
        return Task.CompletedTask;
    }

    /// <summary>A two-element source that yields its first element, then throws.</summary>
    private sealed class ThrowsOnSecond<T>(T first) : IReadOnlyList<T>
    {
        public int Count => 2;

        public T this[int index] => index == 0 ? first : throw new InvalidOperationException("second");

        public IEnumerator<T> GetEnumerator()
        {
            yield return first;
            throw new InvalidOperationException("second");
        }

        System.Collections.IEnumerator System.Collections.IEnumerable.GetEnumerator() => GetEnumerator();
    }

    /// <summary>A two-entry map that yields its first entry, then throws.</summary>
    private sealed class ThrowingMap<TKey, TValue>(KeyValuePair<TKey, TValue> first)
        : IReadOnlyDictionary<TKey, TValue>
    {
        public int Count => 2;

        public TValue this[TKey key] => throw new InvalidOperationException("second");

        public IEnumerable<TKey> Keys => throw new InvalidOperationException("second");

        public IEnumerable<TValue> Values => throw new InvalidOperationException("second");

        public bool ContainsKey(TKey key) => throw new InvalidOperationException("second");

        public bool TryGetValue(TKey key, out TValue value) => throw new InvalidOperationException("second");

        public IEnumerator<KeyValuePair<TKey, TValue>> GetEnumerator()
        {
            yield return first;
            throw new InvalidOperationException("second");
        }

        System.Collections.IEnumerator System.Collections.IEnumerable.GetEnumerator() => GetEnumerator();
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
