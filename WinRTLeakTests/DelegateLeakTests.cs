using System.Runtime.CompilerServices;
using TestWinRTLibrary;
using Windows.Foundation;
using Windows.System.Threading;

namespace WinRTLeakTests;

/// <summary>
/// ADR-245 decision 10, leak row 8: who frees a WinRT delegate. A C# delegate Kotlin (or WinRT,
/// through Kotlin's adapter) keeps stays alive exactly until that side drops it: the Kotlin
/// function minted over it owns the C# key, and its cleaner frees the key. A Kotlin delegate C#
/// keeps stays alive until C# collects its delegate, whose wrapper owns the Kotlin handle. Nothing
/// is disposed by hand, so every row polls both collectors.
///
/// Every delegate is made in a <c>NoInlining</c> frame over a captured local (a lambda capturing
/// nothing is a cached static the runtime never collects), and watched through a
/// <see cref="WeakReference"/>.
/// </summary>
public class DelegateLeakTests
{
    private const int Crossings = 50;
    private static readonly TimeSpan Budget = TimeSpan.FromSeconds(10);

    private static void Collect()
    {
        GC.Collect();
        GC.WaitForPendingFinalizers();
        NugetMarshal.GcCollect();
        Vet.Collect();
    }

    private static bool Within(TimeSpan budget, Func<bool> reached)
    {
        DateTime deadline = DateTime.UtcNow + budget;
        while (DateTime.UtcNow < deadline)
        {
            Collect();
            if (reached()) return true;
            Thread.Sleep(25);
        }
        return reached();
    }

    private static bool Collected(WeakReference watched) => Within(Budget, () => !watched.IsAlive);

    /// <summary>Several rounds of both collectors: whatever could be collected now has been.</summary>
    private static bool StaysAlive(WeakReference watched)
    {
        for (int round = 0; round < 8; round++)
        {
            Collect();
            Thread.Sleep(25);
        }
        return watched.IsAlive;
    }

    private static void Settle()
    {
        long previous = long.MinValue;
        int stable = 0;
        for (int round = 0; round < 80; round++)
        {
            Collect();
            Thread.Sleep(50);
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

    private sealed class Tally
    {
        public int Rings;
    }

    // WinRT keeps the handler until the one-shot timer fired, then drops it; Kotlin keeps nothing.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference ScheduleOnce(Feeder feeder, Tally tally)
    {
        TimerElapsedHandler handler = _ => Interlocked.Increment(ref tally.Rings);
        feeder.Schedule(handler, 300);
        return new WeakReference(handler);
    }

    [Fact]
    public void OneShotHandler_LivesUntilItFired_ThenIsCollected()
    {
        using var feeder = new Feeder(null);
        var tally = new Tally();

        WeakReference handler = ScheduleOnce(feeder, tally);
        Collect();
        Collect();
        // Not fired yet (300 ms): only WinRT's reference on Kotlin's adapter holds the C# delegate.
        if (Volatile.Read(ref tally.Rings) == 0)
        {
            Assert.True(handler.IsAlive, "the handler was collected before the timer fired");
        }

        Assert.True(Within(Budget, () => Volatile.Read(ref tally.Rings) == 1), "the timer never fired");
        Assert.True(Collected(handler), "the fired handler stayed reachable");
        Assert.Equal(1, Volatile.Read(ref tally.Rings));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference RepeatEvery(Feeder feeder, Tally tally)
    {
        TimerElapsedHandler handler = _ => Interlocked.Increment(ref tally.Rings);
        feeder.Repeat(handler, 10);
        return new WeakReference(handler);
    }

    [Fact]
    public void PeriodicHandler_LivesWhileTheTimerRuns_AndIsCollectedAfterCancel()
    {
        using var feeder = new Feeder(null);
        var tally = new Tally();

        WeakReference handler = RepeatEvery(feeder, tally);
        Assert.True(StaysAlive(handler), "the handler was collected while the timer ran");
        int seen = Volatile.Read(ref tally.Rings);
        Assert.True(Within(Budget, () => Volatile.Read(ref tally.Rings) > seen), "the timer stopped ringing");

        feeder.Stop();
        Assert.True(Collected(handler), "the cancelled timer's handler stayed reachable");
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference Keep(Feeder feeder, Tally tally)
    {
        TimerElapsedHandler handler = _ => Interlocked.Increment(ref tally.Rings);
        feeder.OnElapsed = handler;
        return new WeakReference(handler);
    }

    [Fact]
    public void KeptPropertyHandler_LivesUntilKotlinDropsIt()
    {
        using var feeder = new Feeder(null);
        var tally = new Tally();

        WeakReference handler = Keep(feeder, tally);
        Assert.True(StaysAlive(handler), "the handler Kotlin keeps was collected");

        feeder.OnElapsed = null;
        Assert.True(Collected(handler), "the dropped handler stayed reachable");
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static (Feeder, WeakReference) Construct(Tally tally)
    {
        DeferralCompletedHandler handler = () => tally.Rings++;
        return (new Feeder(handler), new WeakReference(handler));
    }

    [Fact]
    public void ConstructorHandler_LivesAsLongAsTheObject()
    {
        var tally = new Tally();
        (Feeder feeder, WeakReference handler) = Construct(tally);

        Assert.True(StaysAlive(handler), "the constructor's handler was collected");
        Assert.True(feeder.Serve());
        Assert.Equal(1, tally.Rings);

        feeder.Dispose();
        Assert.True(Collected(handler), "the disposed feeder's handler stayed reachable");
    }

    // A WinRT object built in Kotlin over the handler: it lives as long as C# holds the object.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static (Deferral, WeakReference) Defer(Feeder feeder, Tally tally)
    {
        DeferralCompletedHandler handler = () => tally.Rings++;
        return (feeder.Deferral(handler), new WeakReference(handler));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference DeferAndComplete(Feeder feeder, Tally tally)
    {
        (Deferral deferral, WeakReference handler) = Defer(feeder, tally);
        Assert.True(StaysAlive(handler), "the deferral's handler was collected");
        deferral.Complete();
        return handler;
    }

    [Fact]
    public void DeferralHandler_LivesWithTheDeferral_ThenIsCollected()
    {
        using var feeder = new Feeder(null);
        var tally = new Tally();

        WeakReference handler = DeferAndComplete(feeder, tally);

        Assert.Equal(1, tally.Rings);
        Assert.True(Collected(handler), "the completed deferral's handler stayed reachable");
    }

    // Throw paths. Each takes the handler first, then fails: nothing keeps it afterwards.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference ThrowOnNullSibling(Feeder feeder, Tally tally)
    {
        TimerElapsedHandler handler = _ => Interlocked.Increment(ref tally.Rings);
        Assert.Throws<ArgumentNullException>(() => feeder.ScheduleNamed(handler, null!));
        return new WeakReference(handler);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference ThrowOnKotlinSibling(Feeder feeder, Tally tally)
    {
        TimerElapsedHandler handler = _ => Interlocked.Increment(ref tally.Rings);
        Assert.ThrowsAny<Exception>(() => feeder.ScheduleFor(handler, (Portion)99));
        return new WeakReference(handler);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference ThrowInTheMember(Feeder feeder, Tally tally)
    {
        DeferralCompletedHandler handler = () => tally.Rings++;
        Assert.ThrowsAny<Exception>(() => feeder.Jam(handler));
        return new WeakReference(handler);
    }

    [Fact]
    public void ThrowingSiblingInCSharp_LeavesTheHandlerCollectable()
    {
        using var feeder = new Feeder(null);
        var tally = new Tally();

        Assert.True(Collected(ThrowOnNullSibling(feeder, tally)), "the handler stayed reachable");
        Assert.Equal(0, tally.Rings);
    }

    [Fact]
    public void ThrowingSiblingInKotlin_LeavesTheHandlerCollectable()
    {
        using var feeder = new Feeder(null);
        var tally = new Tally();

        Assert.True(Collected(ThrowOnKotlinSibling(feeder, tally)), "the handler stayed reachable");
        Assert.Equal(0, Volatile.Read(ref tally.Rings));
    }

    [Fact]
    public void ThrowingMember_LeavesTheHandlerCollectable()
    {
        using var feeder = new Feeder(null);
        var tally = new Tally();

        Assert.True(Collected(ThrowInTheMember(feeder, tally)), "the handler stayed reachable");
    }

    // Kotlin to C#: the C# delegate's wrapper owns the Kotlin handle, so Kotlin's handler lives
    // until C# collects the delegate.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static DeferralCompletedHandler Make()
    {
        DeferralCompletedHandler made = Pager.Make(1);
        made();
        return made;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void HoldThenDrop()
    {
        int before = Pager.Pages;
        DeferralCompletedHandler made = Make();
        for (int round = 0; round < 8; round++)
        {
            Collect();
            Thread.Sleep(25);
        }
        Assert.True(Pager.IsAlive(), "Kotlin's handler was collected while C# held its delegate");
        made();
        Assert.Equal(before + 2, Pager.Pages);
        GC.KeepAlive(made);
    }

    [Fact]
    public void KotlinHandler_LivesWhileCSharpHoldsTheDelegate_ThenIsCollected()
    {
        try
        {
            HoldThenDrop();
            Assert.True(Within(Budget, () => !Pager.IsAlive()), "Kotlin's handler stayed reachable");
        }
        finally
        {
            Pager.Forget();
        }
    }

    // The handle count: every crossing mints a Kotlin function handle one way or the other, and a
    // throw path must not strand one. Exact, with no tolerance band.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void Cross(Feeder feeder, Tally tally)
    {
        for (int i = 0; i < Crossings; i++)
        {
            Assert.True(feeder.IsPresent(() => tally.Rings++));
            Assert.False(feeder.IsPresent(null));
            feeder.Bowl()();
            _ = feeder.MaybeBowl(false);
            feeder.OnRefill = () => tally.Rings++;
            feeder.OnRefill();
            feeder.OnElapsed = _ => tally.Rings++;
            _ = feeder.OnElapsed;
            feeder.OnElapsed = null;
            feeder.Deferral(() => tally.Rings++).Complete();
            Bells.DinnerBell(() => tally.Rings++, 2);
            Bells.LunchBell()();
            feeder.ServeWith(() => tally.Rings++);
            using (var other = new Feeder(() => tally.Rings++)) Assert.True(other.Serve());
            Assert.Throws<ArgumentNullException>(() => feeder.ScheduleNamed(_ => tally.Rings++, null!));
            Assert.ThrowsAny<Exception>(() => feeder.ScheduleFor(_ => tally.Rings++, (Portion)99));
            Assert.ThrowsAny<Exception>(() => feeder.Jam(() => tally.Rings++));
        }
    }

    [Fact]
    public void DelegateCrossings_ReturnLiveHandlesToBaseline()
    {
        var tally = new Tally();
        var feeder = new Feeder(null);
        try
        {
            // One warm-up pass, so first-use registrations are not counted as a leak.
            Cross(feeder, tally);
            Settle();
            long before = NugetMarshal.LiveHandles;

            Cross(feeder, tally);
            Settle();

            Assert.Equal(before, NugetMarshal.LiveHandles);
        }
        finally
        {
            feeder.Dispose();
        }
    }
}
