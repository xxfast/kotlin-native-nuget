using TestWinRTLibrary;
using Windows.Devices.Perception.Provider;
using Windows.Foundation;
using Windows.Graphics.Display;
using Windows.System.Threading;
using Windows.System.Threading.Core;
using Windows.UI.Popups;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 9: a <c>kotlin-winrt</c> delegate crosses as the CsWinRT delegate at a parameter,
/// a return and a property. C# hands Oreo's feeder the handler WinRT rings, and gets back the
/// handlers Kotlin made, each a real <see cref="TimerElapsedHandler"/> or
/// <see cref="DeferralCompletedHandler"/>, never a wrapper.
/// </summary>
public class DelegateTests
{
    private static readonly TimeSpan Budget = TimeSpan.FromSeconds(10);

    private static bool Within(TimeSpan budget, Func<bool> reached)
    {
        DateTime deadline = DateTime.UtcNow + budget;
        while (DateTime.UtcNow < deadline)
        {
            if (reached()) return true;
            Thread.Sleep(10);
        }
        return reached();
    }

    [Fact]
    public void Positions_SpellTheCsWinRTDelegates()
    {
        Type feeder = typeof(Feeder);

        Assert.Equal(typeof(DeferralCompletedHandler), feeder.GetConstructors().Single().GetParameters().Single().ParameterType);
        Assert.Equal(typeof(TimerElapsedHandler), feeder.GetProperty(nameof(Feeder.OnElapsed))!.PropertyType);
        Assert.Equal(typeof(DeferralCompletedHandler), feeder.GetProperty(nameof(Feeder.OnRefill))!.PropertyType);
        Assert.Equal(typeof(TimerElapsedHandler), feeder.GetMethod(nameof(Feeder.Schedule))!.GetParameters()[0].ParameterType);
        Assert.Equal(typeof(TimerElapsedHandler), feeder.GetMethod(nameof(Feeder.Counter))!.ReturnType);
        Assert.Equal(typeof(DeferralCompletedHandler), feeder.GetMethod(nameof(Feeder.Bowl))!.ReturnType);
        Assert.Equal(typeof(DeferralCompletedHandler), typeof(Kitchen).GetProperty(nameof(Kitchen.OnDinner))!.PropertyType);
        Assert.Equal(typeof(DeferralCompletedHandler), typeof(Bells).GetMethod(nameof(Bells.LunchBell))!.ReturnType);
    }

    /// <summary>The headline row: WinRT keeps the C# handler after the call and rings it.</summary>
    [Fact]
    public void AHandlerGivenToThreadPoolTimer_FiresOnce()
    {
        using var feeder = new Feeder(null);
        int rings = 0;
        ThreadPoolTimer? seen = null;

        feeder.Schedule(timer =>
        {
            seen = timer;
            Interlocked.Increment(ref rings);
        }, 20);

        Assert.True(Within(Budget, () => Volatile.Read(ref rings) == 1), "the timer never fired");
        Thread.Sleep(100);
        Assert.Equal(1, Volatile.Read(ref rings));
        Assert.IsType<ThreadPoolTimer>(seen);
    }

    [Fact]
    public void APeriodicHandler_FiresUntilStopped()
    {
        using var feeder = new Feeder(null);
        int rings = 0;

        feeder.Repeat(_ => Interlocked.Increment(ref rings), 10);

        Assert.True(Within(Budget, () => Volatile.Read(ref rings) >= 3), "the periodic timer stalled");
        feeder.Stop();
        Thread.Sleep(100);
        int stopped = Volatile.Read(ref rings);
        Thread.Sleep(150);
        Assert.Equal(stopped, Volatile.Read(ref rings));
    }

    /// <summary>A delegate property Kotlin keeps: set, read back, then given to WinRT later.</summary>
    [Fact]
    public void AKeptPropertyHandler_FiresAfterTheSetterReturned()
    {
        using var feeder = new Feeder(null);
        int rings = 0;

        Assert.Null(feeder.OnElapsed);
        Assert.False(feeder.ScheduleKept(10));

        feeder.OnElapsed = _ => Interlocked.Increment(ref rings);
        GC.Collect();
        GC.WaitForPendingFinalizers();

        Assert.NotNull(feeder.OnElapsed);
        Assert.True(feeder.ScheduleKept(10));
        Assert.True(Within(Budget, () => Volatile.Read(ref rings) == 1), "the kept handler never fired");

        feeder.OnElapsed = null;
        Assert.Null(feeder.OnElapsed);
        Assert.False(feeder.ScheduleKept(10));
    }

    /// <summary>A constructor parameter is kept as long as the object is.</summary>
    [Fact]
    public void AConstructorHandler_IsInvokedLater()
    {
        int served = 0;
        using var feeder = new Feeder(() => served++);
        GC.Collect();
        GC.WaitForPendingFinalizers();

        Assert.True(feeder.Serve());
        Assert.True(feeder.Serve());
        Assert.Equal(2, served);

        using var empty = new Feeder(null);
        Assert.False(empty.Serve());
    }

    /// <summary>A non-null property: Kotlin's own handler until C# replaces it, then C#'s.</summary>
    [Fact]
    public void ANonNullProperty_RoundTripsBothMakers()
    {
        using var feeder = new Feeder(null);

        feeder.Refill();
        Assert.Equal(1, feeder.Refills);

        // The Kotlin-made handler, read out and invoked from C#.
        DeferralCompletedHandler kotlin = feeder.OnRefill;
        kotlin();
        Assert.Equal(2, feeder.Refills);

        int refilled = 0;
        feeder.OnRefill = () => refilled++;
        feeder.Refill();
        Assert.Equal(1, refilled);
        Assert.Equal(2, feeder.Refills);

        // Read back, it is a new delegate over the same C# one: identity is not preserved.
        feeder.OnRefill();
        Assert.Equal(2, refilled);
        Assert.Throws<ArgumentNullException>(() => feeder.OnRefill = null!);
    }

    /// <summary>A Kotlin-made handler C# invokes itself, arity 0.</summary>
    [Fact]
    public void AKotlinHandler_IsInvokedFromCSharp()
    {
        using var feeder = new Feeder(null);

        DeferralCompletedHandler bowl = feeder.Bowl();
        bowl();
        bowl.Invoke();

        Assert.Equal(2, feeder.Refills);
        Assert.Null(feeder.MaybeBowl(false));
        feeder.MaybeBowl(true)!();
        Assert.Equal(3, feeder.Refills);
    }

    /// <summary>A Kotlin-made handler given to a real WinRT API from C#, which keeps and rings it.</summary>
    [Fact]
    public void AKotlinHandler_GivenToCSharpThreadPoolTimer_Fires()
    {
        using var feeder = new Feeder(null);

        ThreadPoolTimer timer = ThreadPoolTimer.CreateTimer(feeder.Counter(), TimeSpan.FromMilliseconds(20));
        GC.Collect();
        GC.WaitForPendingFinalizers();

        Assert.True(Within(Budget, () => feeder.Ticks == 1), "the Kotlin handler never fired");
        GC.KeepAlive(timer);
    }

    /// <summary>A WinRT object built in Kotlin over the C# handler; C# completes it.</summary>
    [Fact]
    public void ADeferralOverACSharpHandler_CompletesIntoIt()
    {
        using var feeder = new Feeder(null);
        int completed = 0;

        Deferral deferral = feeder.Deferral(() => completed++);
        GC.Collect();
        GC.WaitForPendingFinalizers();
        Assert.Equal(0, completed);

        deferral.Complete();
        Assert.Equal(1, completed);
    }

    [Fact]
    public void ANullableParameter_CarriesNull()
    {
        using var feeder = new Feeder(null);

        Assert.False(feeder.IsPresent(null));
        Assert.True(feeder.IsPresent(() => { }));
        Assert.Throws<ArgumentNullException>(() => feeder.Schedule(null!, 10));
    }

    /// <summary>Arity 2, a runtime class and a bool: WinRT rings it when the event is set.</summary>
    [Fact]
    public void ASignalHandler_GetsTheNotifierAndTheFlag()
    {
        using var feeder = new Feeder(null);
        string name = "KnNugetOreo" + Guid.NewGuid().ToString("N");
        using var signal = new EventWaitHandle(false, EventResetMode.ManualReset, name);
        int rings = 0;
        SignalNotifier? seen = null;
        bool? timedOut = null;

        SignalNotifier notifier = feeder.Attach(name, (sender, late) =>
        {
            seen = sender;
            timedOut = late;
            Interlocked.Increment(ref rings);
        }, 10_000);
        signal.Set();

        Assert.True(Within(Budget, () => Volatile.Read(ref rings) == 1), "the signal never rang");
        Assert.IsType<SignalNotifier>(seen);
        Assert.False(timedOut);
        notifier.Terminate();
    }

    // The Perception provider types are deprecated in the SDK, so CsWinRT marks them obsolete:
    // the generated members over them still compile, and only this test's own use warns.
#pragma warning disable CS0618
    /// <summary>A delegate with a result, C# made: Kotlin invokes it and returns its answer.</summary>
    [Fact]
    public void ACSharpHandlerWithAResult_AnswersKotlin()
    {
        using var feeder = new Feeder(null);
        PerceptionFaceAuthenticationGroup? seen = null;

        Assert.True(feeder.Authenticate(group => { seen = group; return true; }, _ => { }));
        Assert.IsType<PerceptionFaceAuthenticationGroup>(seen);
        Assert.False(feeder.Authenticate(_ => false, _ => { }));
    }

    /// <summary>A delegate with a result, Kotlin made: C# invokes it over a real group.</summary>
    [Fact]
    public void AKotlinHandlerWithAResult_AnswersCSharp()
    {
        using var feeder = new Feeder(null);
        PerceptionStartFaceAuthenticationHandler open = feeder.Gate(true);
        PerceptionStartFaceAuthenticationHandler shut = feeder.Gate(false);
        // Not a collection expression: the compiler's own list type gets no COM vtable from CsWinRT,
        // which NativeAOT cannot make up for.
        var group = new PerceptionFaceAuthenticationGroup(new List<string> { "oreo" }, open, _ => { });

        Assert.True(open(group));
        Assert.False(shut(group));
    }

    /// <summary>It answers after its feeder is disposed too: the handler owns its own handle.</summary>
    [Fact]
    public void AKotlinHandlerWithAResult_AnswersAfterItsFeederIsDisposed()
    {
        var feeder = new Feeder(null);
        PerceptionStartFaceAuthenticationHandler open = feeder.Gate(true);
        var group = new PerceptionFaceAuthenticationGroup(new List<string> { "oreo" }, open, _ => { });

        feeder.Dispose();

        Assert.True(open(group));
    }
#pragma warning restore CS0618

    /// <summary>
    /// A defaulted nullable delegate may be left out, passed null, or passed. The Kotlin default
    /// is a handler of its own, so leaving it out is not passing null.
    /// </summary>
    [Fact]
    public void ADefaultedNullableParameter_MayBeLeftOut()
    {
        using var drills = new Drills();
        int rings = 0;

        Assert.True(drills.RingOr());
        Assert.Equal(1, drills.Defaults);
        Assert.False(drills.RingOr(null));
        Assert.Equal(1, drills.Defaults);
        DeferralCompletedHandler handler = () => rings++;
        Assert.True(drills.RingOr(handler));
        Assert.Equal(1, rings);
        Assert.Equal(1, drills.Defaults);
    }

    /// <summary>A <c>Result</c> of a delegate is the delegate, or its failure thrown or handed out.</summary>
    [Fact]
    public void AResultOfAHandler_IsTheHandlerOrItsFailure()
    {
        using var feeder = new Feeder(null);

        DeferralCompletedHandler bowl = feeder.TryBowl(true);
        bowl();
        Assert.Equal(1, feeder.Refills);
        var thrown = Assert.Throws<KotlinInvalidOperationException>(() => feeder.TryBowl(false));
        Assert.Contains("no bowl", thrown.Message);

        Assert.True(feeder.TryTryBowl(true, out DeferralCompletedHandler? made, out Exception? none));
        Assert.Null(none);
        made!();
        Assert.Equal(2, feeder.Refills);
        Assert.False(feeder.TryTryBowl(false, out DeferralCompletedHandler? missing, out Exception? failure));
        Assert.Null(missing);
        Assert.IsType<KotlinInvalidOperationException>(failure);
        Assert.Contains("no bowl", failure!.Message);
    }

    /// <summary>#635 review 2: the returned delegate's target is disposable; a disposed one refuses.</summary>
    [Fact]
    public void ADisposedTarget_RefusesToInvoke()
    {
        using var feeder = new Feeder(null);
        DeferralCompletedHandler bowl = feeder.Bowl();
        bowl();

        ((IDisposable)bowl.Target!).Dispose();

        Assert.Throws<ObjectDisposedException>(() => bowl());
        Assert.Equal(1, feeder.Refills);
    }

    /// <summary>
    /// #635 review 1: a Kotlin-made handler that throws surfaces where C# invoked it.
    /// </summary>
    [Fact]
    public void AThrowingKotlinHandler_SurfacesInCSharp()
    {
        using var drills = new Drills();
        DeferralCompletedHandler broken = drills.Broken();

        Exception thrown = Assert.ThrowsAny<Exception>(() => broken());
        Assert.Contains("Oreo broke the bowl", thrown.ToString());
    }

    /// <summary>A returned handler has its own handle: it outlives the feeder that made it.</summary>
    [Fact]
    public void AKotlinHandler_OutlivesItsDisposedFeeder()
    {
        var feeder = new Feeder(null);
        DeferralCompletedHandler bowl = feeder.Bowl();
        TimerElapsedHandler counter = feeder.Counter();
        int rings = 0;
        feeder.Schedule(_ => Interlocked.Increment(ref rings), 50);

        feeder.Dispose();

        bowl();
        ThreadPoolTimer.CreateTimer(counter, TimeSpan.FromMilliseconds(10));
        Assert.True(Within(Budget, () => Volatile.Read(ref rings) == 1), "the timer never fired after its feeder was disposed");
    }

    /// <summary>An interface payload, Kotlin to C#: the handler gets the command Kotlin made.</summary>
    [Fact]
    public void AnInterfacePayload_ReachesACSharpHandler()
    {
        using var drills = new Drills();
        var seen = new List<string>();

        IUICommand made = drills.Command("treats", command => seen.Add(command.Label));

        Assert.Equal(["treats"], seen);
        Assert.Equal("treats", made.Label);
        made.Invoked(made);
        Assert.Equal(["treats", "treats"], seen);
    }

    /// <summary>An interface payload, C# to Kotlin: Kotlin's handler reads the command C# made.</summary>
    [Fact]
    public void AnInterfacePayload_ReachesAKotlinHandler()
    {
        using var drills = new Drills();
        UICommandInvokedHandler labeller = drills.Labeller();

        labeller(new UICommand("naps"));
        var command = new UICommand("zoomies", labeller);
        command.Invoked(command);

        Assert.Equal("napszoomies", drills.Labels);
    }

#pragma warning disable CS0618
    /// <summary>A nullable payload both ways: null arrives as null, a value as a value.</summary>
    [Fact]
    public void ANullablePayload_CarriesNullBothWays()
    {
        using var drills = new Drills();
        var seen = new List<bool>();

        drills.Status(sender => seen.Add(sender is not null), present: true);
        drills.Status(sender => seen.Add(sender is not null), present: false);
        Assert.Equal([true, false], seen);

        DisplayPropertiesEventHandler display = drills.Display();
        display(null!);
        display(new object());
        Assert.Equal("nonesome", drills.Labels);
    }
#pragma warning restore CS0618

    /// <summary>A data class component: the getter, and <c>Copy</c> keeps the handler.</summary>
    [Fact]
    public void ADataClassComponent_ReadsAndCopies()
    {
        using var drills = new Drills();
        using Order order = drills.Order(3);
        using Order copy = order.Copy(count: 5);
        int rings = 0;
        using var made = new Order(() => rings++, 1);

        order.OnFed();
        copy.OnFed();
        made.OnFed();

        Assert.Equal(6, drills.Defaults);
        Assert.Equal(5, copy.Count);
        Assert.Equal(1, rings);
        Assert.Null(typeof(Order).GetMethod("Deconstruct"));
    }

    [Fact]
    public void ObjectTopLevelAndExtensionOwners_Bind()
    {
        int dinners = 0;
        Assert.False(Kitchen.Ring());
        Kitchen.OnDinner = () => dinners++;
        try
        {
            Assert.True(Kitchen.Ring());
            Assert.NotNull(Kitchen.OnDinner);
        }
        finally
        {
            Kitchen.OnDinner = null;
        }
        Assert.Equal(1, dinners);

        int bells = 0;
        Bells.DinnerBell(() => bells++, 3);
        Assert.Equal(3, bells);

        int before = Pager.Pages;
        Bells.LunchBell()();
        Assert.Equal(before + 1, Pager.Pages);

        using var feeder = new Feeder(null);
        int served = 0;
        feeder.ServeWith(() => served++);
        Assert.Equal(1, served);
    }

    /// <summary>A throw from the C# handler, invoked synchronously by Kotlin, reaches the caller.</summary>
    [Fact]
    public void AThrowingHandler_InvokedByKotlin_Surfaces()
    {
        Exception thrown = Assert.ThrowsAny<Exception>(
            () => Bells.DinnerBell(() => throw new InvalidOperationException("Oreo knocked the bowl over"), 1));
        Assert.Contains("Oreo knocked the bowl over", thrown.ToString());
    }

    /// <summary>
    /// A delegate with a parameter that has no crossing, a collection of delegates and a
    /// <c>suspend</c> member each skip as <c>WINRT_UNSUPPORTED_SHAPE</c>.
    /// </summary>
    [Fact]
    public void UnsupportedShapes_AreSkipped()
    {
        Assert.Null(typeof(Feeder).GetMethod("Work"));
        Assert.Null(typeof(Feeder).GetMethod("Queue"));
        // #635 review 12: a `suspend` member takes a delegate, as it takes a plain lambda.
        Assert.NotNull(typeof(Feeder).GetMethod("ServeLaterAsync"));
        Assert.NotNull(typeof(Feeder).GetMethod("Schedule"));
    }
}
