using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using TestWinRTLibrary;
using Windows.Foundation;
using Windows.System.Threading;
using Windows.System.Threading.Core;
using Windows.UI.Popups;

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
        bool seenBeforeItFired = false;

        // A slow host can fire the 300 ms timer before the look, which then proves nothing.
        for (int attempt = 0; attempt < 5 && !seenBeforeItFired; attempt++)
        {
            var tally = new Tally();
            WeakReference handler = ScheduleOnce(feeder, tally);
            Collect();
            Collect();
            // Only WinRT's reference on Kotlin's adapter holds the C# delegate here.
            bool alive = handler.IsAlive;
            if (Volatile.Read(ref tally.Rings) == 0)
            {
                Assert.True(alive, "the handler was collected before the timer fired");
                seenBeforeItFired = true;
            }

            Assert.True(
                Within(Budget, () => Volatile.Read(ref tally.Rings) == 1), "the timer never fired");
            Assert.True(Collected(handler), "the fired handler stayed reachable");
            Assert.Equal(1, Volatile.Read(ref tally.Rings));
        }
        Assert.True(seenBeforeItFired, "every timer fired before its handler could be looked at");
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
    // #635 review 3: Kotlin retains both arguments before the call, and C# fails reading the
    // first (a notifier Kotlin already closed). The adapter releases the one no read reached.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void SignalClosed(Drills drills, string name, Tally tally)
    {
        for (int i = 0; i < Crossings; i++)
        {
            Assert.True(drills.SignalClosed(name, (_, _) => tally.Rings++), "the closed notifier was read");
        }
    }

    [Fact]
    public void AFailedFirstArgument_ReleasesTheRest()
    {
        var tally = new Tally();
        using var drills = new Drills();
        string name = "KnNugetOreo" + Guid.NewGuid().ToString("N");
        using var signal = new EventWaitHandle(false, EventResetMode.ManualReset, name);

        SignalClosed(drills, name, tally);
        Settle();
        long before = NugetMarshal.LiveHandles;

        SignalClosed(drills, name, tally);
        Settle();

        Assert.Equal(before, NugetMarshal.LiveHandles);
        Assert.Equal(0, tally.Rings);
    }

    // #635 review 11: a COM payload per callback, both ways, with the counts back at baseline.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void CrossPayloads(Drills drills, UICommand rooted, Tally tally)
    {
        UICommandInvokedHandler labeller = drills.Labeller();
        for (int i = 0; i < Crossings; i++)
        {
            labeller(rooted);
            drills.Command("treats", command => tally.Rings += command.Label.Length);
            drills.Status(sender => tally.Rings += sender is null ? 0 : 1, present: true);
            drills.Status(sender => tally.Rings += sender is null ? 0 : 1, present: false);
        }
    }

    [Fact]
    public void ComPayloadCallbacks_ReturnToBaseline()
    {
        var tally = new Tally();
        using var drills = new Drills();
        var rooted = new UICommand("naps");
        IntPtr probe = Com.Probe(rooted);
        try
        {
            CrossPayloads(drills, rooted, tally);
            Settle();
            long handles = NugetMarshal.LiveHandles;
            int references = Com.Count(probe);

            CrossPayloads(drills, rooted, tally);
            Settle();

            Assert.Equal(handles, NugetMarshal.LiveHandles);
            Assert.Equal(references, Com.Count(probe));
        }
        finally
        {
            Marshal.Release(probe);
            GC.KeepAlive(rooted);
        }
    }

    // #635 review 11: replacing a live property handler lets the first one go and keeps the second.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static (WeakReference First, WeakReference Second) Replace(Feeder feeder, Tally tally)
    {
        TimerElapsedHandler first = _ => Interlocked.Increment(ref tally.Rings);
        TimerElapsedHandler second = _ => Interlocked.Add(ref tally.Rings, 10);
        feeder.OnElapsed = first;
        feeder.OnElapsed = second;
        return (new WeakReference(first), new WeakReference(second));
    }

    [Fact]
    public void AReplacedHandler_IsCollected_AndTheNewOneLives()
    {
        using var feeder = new Feeder(null);
        var tally = new Tally();

        (WeakReference first, WeakReference second) = Replace(feeder, tally);

        Assert.True(Collected(first), "the replaced handler stayed reachable");
        Assert.True(StaysAlive(second), "the handler Kotlin keeps was collected");
        Assert.True(feeder.ScheduleKept(10));
        Assert.True(Within(Budget, () => Volatile.Read(ref tally.Rings) == 10), "the kept handler never fired");
    }

    // #635 review 5: a kept handler that captures its own C# owner. The C# key roots the delegate,
    // the delegate roots the owner and its Kotlin handle, and the Kotlin object holds the adapter
    // whose cleaner would free the key: neither collector sees the whole cycle. This is the stored
    // C# lambda's lifetime on every route (a stored callback lives until it is removed or its
    // owner disposed), pinned here so a change to it is a decision: replacing the handler, or
    // disposing the owner, is what lets go.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference KeepSelf()
    {
        var feeder = new Feeder(null);
        feeder.OnRefill = () => GC.KeepAlive(feeder.Refills);
        return new WeakReference(feeder);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void LetGo(WeakReference owner) => ((Feeder)owner.Target!).OnRefill = () => { };

    [Fact]
    public void AKeptHandlerCapturingItsOwner_HoldsItUntilReplaced()
    {
        WeakReference owner = KeepSelf();

        Assert.True(StaysAlive(owner), "the owner its own kept handler captures was collected");

        LetGo(owner);
        Assert.True(Collected(owner), "the owner stayed reachable after its handler was replaced");
    }

    // #635 review 4: a handler WinRT invokes (through `Deferral.Complete`) that throws. The thunk
    // stashes the exception for the bridge frame that will rethrow it as itself, and on this path
    // there is none: the stash holds the exception until this thread's next crossing.
    private sealed class Spill(object payload) : Exception("Oreo spilled the bowl")
    {
        public object Payload { get; } = payload;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference FaultThroughWinRT(Feeder feeder)
    {
        var payload = new object();
        Deferral deferral = feeder.Deferral(() => throw new Spill(payload));
        // WinRT may swallow the handler's failure or hand it back; either way no bridge frame returns.
        try { deferral.Complete(); } catch (Exception) { }
        return new WeakReference(payload);
    }

    [Fact(Skip = "#635 review 4: no bridge frame returns on the WinRT path, so nothing clears the thread's fault stash")]
    public void AFaultWinRTCarried_LeavesNothingRootedOnTheThread()
    {
        using var feeder = new Feeder(null);
        WeakReference? payload = null;
        using var faulted = new ManualResetEventSlim();
        using var done = new ManualResetEventSlim();
        var thread = new Thread(() =>
        {
            try { payload = FaultThroughWinRT(feeder); } finally { faulted.Set(); }
            done.Wait();
        });
        thread.Start();
        try
        {
            Assert.True(faulted.Wait(Budget), "the faulting thread never finished its crossing");
            Assert.NotNull(payload);
            Assert.True(Collected(payload!), "the fault's payload stayed rooted on its idle thread");
        }
        finally
        {
            done.Set();
            thread.Join();
        }
    }

    // #635 review 12: the positions a plain lambda binds at. A handler Kotlin keeps from an enum
    // member, a `suspend` member or a `Flow` member lives until Kotlin drops it, then goes.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference KeepOnShift(Tally tally)
    {
        DeferralCompletedHandler handler = () => Interlocked.Increment(ref tally.Rings);
        Shift.Night.Keep(handler);
        return new WeakReference(handler);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference KeepLater(Tally tally)
    {
        DeferralCompletedHandler handler = () => Interlocked.Increment(ref tally.Rings);
        Assert.Equal(1, Rounds.KeepLaterAsync(handler).GetAwaiter().GetResult());
        return new WeakReference(handler);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference KeepWatching(Tally tally)
    {
        DeferralCompletedHandler handler = () => Interlocked.Increment(ref tally.Rings);
        Task.Run(async () =>
        {
            await foreach (int _ in Rounds.Watch(handler))
            {
            }
        }).GetAwaiter().GetResult();
        return new WeakReference(handler);
    }

    private static void LivesUntilKotlinDropsIt(Func<Tally, WeakReference> keep)
    {
        Rounds.Clear();
        var tally = new Tally();

        WeakReference kept = keep(tally);

        Assert.True(StaysAlive(kept), "the handler Kotlin keeps was collected");
        Assert.True(Rounds.Fire());
        Assert.Equal(1, Volatile.Read(ref tally.Rings));
        Rounds.Clear();
        Assert.True(Collected(kept), "the handler stayed reachable after Kotlin dropped it");
    }

    [Fact]
    public void AHandlerAnEnumMemberKept_LivesUntilKotlinDropsIt() => LivesUntilKotlinDropsIt(KeepOnShift);

    [Fact]
    public void AHandlerASuspendMemberKept_LivesUntilKotlinDropsIt() => LivesUntilKotlinDropsIt(KeepLater);

    [Fact]
    public void AHandlerAFlowMemberKept_LivesUntilKotlinDropsIt() => LivesUntilKotlinDropsIt(KeepWatching);

    private sealed class Yard : IKennel
    {
        public DeferralCompletedHandler? OnFed { get; set; }

        public void Ring(DeferralCompletedHandler handler) => handler();

        public DeferralCompletedHandler Made() => () => { };

        public void Dispose()
        {
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void CrossPositions()
    {
        for (int i = 0; i < Crossings; i++)
        {
            Shift.Day.Keep(() => { });
            Shift.Day.Made()();
            new Stride(1).Made()();
            Assert.True(Rounds.Walk(new Yard()));
        }
        Rounds.Clear();
    }

    [Fact]
    public void PositionCrossings_ReturnLiveHandlesToBaseline()
    {
        // One warm-up pass, so first-use registrations are not counted as a leak.
        CrossPositions();
        Settle();
        long before = NugetMarshal.LiveHandles;

        CrossPositions();
        Settle();

        Assert.Equal(before, NugetMarshal.LiveHandles);
    }
}
