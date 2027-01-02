using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using TestWinRTLibrary;
using Windows.Storage.Streams;

namespace WinRTLeakTests;

/// <summary>
/// ADR-245 slice 6, counted: a WinRT interface crosses with one owned reference per crossing in
/// each direction, as a runtime class does. A Kotlin implementation goes out through the CCW
/// <c>kotlin-winrt</c> makes for it, and comes back to Kotlin as its own object; a C#
/// implementation goes in through CsWinRT's CCW. Rows assert the probe count against a baseline
/// and weak-reference collection, never an absolute count: a Kotlin CCW carries a standing
/// reference of <c>kotlin-winrt</c>'s own (research memo, round 6), which does not root it.
///
/// Every crossing happens in a <c>NoInlining</c> frame, so no stack slot in the asserting frame
/// keeps a wrapper alive. Oreo's bowl and Mylo's tray cross a lot here.
/// </summary>
public class InterfaceLeakTests
{
    private const int Crossings = 50;

    /// <summary>A C# implementation of the projected interface.</summary>
    private sealed partial class Tray(uint capacity) : IBuffer
    {
        public uint Capacity => capacity;

        public uint Length { get; set; }
    }

    /// <summary>Measures <paramref name="crossing"/> against a baseline on the rooted <paramref name="value"/>.</summary>
    private static void AssertBalanced(object value, Action crossing)
    {
        IntPtr probe = Com.Probe(value);
        try
        {
            Com.Settle();
            int baseline = Com.Count(probe);

            crossing();
            Com.Settle();

            Assert.Equal(baseline, Com.Count(probe));
        }
        finally
        {
            Marshal.Release(probe);
            GC.KeepAlive(value);
        }
    }

    private static bool CollectedWithin(Func<bool> alive, TimeSpan budget)
    {
        DateTime deadline = DateTime.UtcNow + budget;
        while (DateTime.UtcNow < deadline)
        {
            GC.Collect();
            GC.WaitForPendingFinalizers();
            NugetMarshal.GcCollect();
            Larder.Collect();
            if (!alive()) return true;
            Thread.Sleep(25);
        }
        return false;
    }

    // Leak row 7, the count half: Kotlin's own bowl handed out N times at every out position
    // (a CCW pointer, owned, that `AdoptObject` releases) and N times back in (`findObject`
    // finds Kotlin's object, and Kotlin releases the transferred pointer).
    [Fact]
    public void KotlinImplementation_EveryPosition_ReturnsToBaseline()
    {
        using var pantry = new Pantry(32);
        IBuffer bowl = pantry.Bowl();
        AssertBalanced(bowl, () => CrossKotlinBowl(pantry, bowl));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void CrossKotlinBowl(Pantry pantry, IBuffer bowl)
    {
        for (int i = 0; i < Crossings; i++)
        {
            _ = pantry.Bowl();
            _ = pantry.IsOwnBowl(bowl);
            _ = pantry.Echo(bowl);
            _ = pantry.LengthOf(bowl);
            _ = pantry.Bowls();
            _ = pantry.BowlLaterAsync().GetAwaiter().GetResult();
            pantry.Inspect(_ => { });
            _ = pantry.CapacityFrom(() => bowl);
            _ = bowl.Portion();
        }
    }

    // Leak row 7, promptness: the CCW reference Kotlin makes to hand a bowl out is closed in the
    // export (`use`), not left for Kotlin's collector. Only C#'s collector runs before the count.
    [Fact]
    public void KotlinImplementation_HandedOut_ReleasesItsTemporaryWithoutAKotlinCollection()
    {
        using var pantry = new Pantry(32);
        IBuffer bowl = pantry.Bowl();
        IntPtr probe = Com.Probe(bowl);
        try
        {
            Com.Settle();
            int baseline = Com.Count(probe);

            HandOutKotlinBowl(pantry);
            GC.Collect();
            GC.WaitForPendingFinalizers();

            Assert.Equal(baseline, Com.Count(probe));
        }
        finally
        {
            Marshal.Release(probe);
            GC.KeepAlive(bowl);
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void HandOutKotlinBowl(Pantry pantry)
    {
        for (int i = 0; i < Crossings; i++) _ = pantry.Bowl();
    }

    // Leak row 7, the collection half: a Kotlin implementation C# adopted is collected once C#
    // drops it and Kotlin keeps nothing; the CCW does not root it.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void CreateAndDrop()
    {
        IBuffer created = Larder.Create(24);
        Assert.Equal(24u, created.Capacity);
        // The control: Kotlin keeps nothing, so what the watch sees is C#'s own hold.
        Com.Settle();
        Assert.True(Larder.IsAlive(), "Kotlin's bowl was collected while C# held it");
        GC.KeepAlive(created);
    }

    [Fact]
    public void KotlinImplementation_ReleasedInCSharp_IsCollected()
    {
        try
        {
            CreateAndDrop();
            Assert.True(
                CollectedWithin(Larder.IsAlive, TimeSpan.FromSeconds(5)),
                "Kotlin's bowl stayed reachable after C# dropped it");
        }
        finally
        {
            Larder.Forget();
        }
    }

    // C# to Kotlin: `Give` hands over one owned reference on the C# object's CCW, and Kotlin's
    // `wrap` takes its own before `releaseRaw` drops the transferred one.
    [Fact]
    public void CSharpImplementation_EveryPosition_ReturnsToBaseline()
    {
        using var pantry = new Pantry(32);
        var tray = new Tray(40);
        AssertBalanced(tray, () => CrossCSharpTray(pantry, tray));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void CrossCSharpTray(Pantry pantry, Tray tray)
    {
        for (int i = 0; i < Crossings; i++)
        {
            _ = pantry.CapacityOf(tray);
            pantry.Fill(tray, i);
            _ = pantry.Echo(tray);
            pantry.Stored = tray;
            pantry.Stored = null;
            _ = pantry.TotalCapacity([tray, tray]);
            _ = pantry.CapacityFrom(() => tray);
            _ = tray.Portion();
        }
    }

    // C# to Kotlin, counted before Kotlin's collector runs: every crossing finds the one wrapper
    // Kotlin already has (`NugetProxies`), so they leave the single reference it owns (Kotlin may
    // keep the value, so only its collector can drop it), and nothing more; one Kotlin collection
    // returns the count to the baseline.
    [Fact]
    public void CSharpImplementation_CrossingIn_HoldsOnlyTheWrapperReferenceUntilKotlinCollects()
    {
        using var pantry = new Pantry(32);
        var tray = new Tray(40);
        IntPtr probe = Com.Probe(tray);
        try
        {
            Com.Settle();
            int baseline = Com.Count(probe);

            ReadCSharpTray(pantry, tray);
            GC.Collect();
            GC.WaitForPendingFinalizers();
            int held = Com.Count(probe) - baseline;

            Com.Settle();
            Assert.Equal(baseline, Com.Count(probe));
            Assert.Equal(1, held);
        }
        finally
        {
            Marshal.Release(probe);
            GC.KeepAlive(tray);
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ReadCSharpTray(Pantry pantry, Tray tray)
    {
        for (int i = 0; i < Crossings; i++) Assert.Equal(40, pantry.CapacityOf(tray));
    }

    /// <summary>A C# implementation CsWinRT exposes without <c>IBuffer</c> on its vtable.</summary>
    [WinRT.WinRTExposedType]
    private sealed class Pretender : IBuffer
    {
        public uint Capacity => 9;

        public uint Length { get; set; }
    }

    // Review of #632: a failed interface query releases the reference C# handed over, at a direct
    // argument and through the bound boxer a Kotlin lambda's argument and a list element go through.
    [Fact]
    public void FailedInterfaceQuery_EveryWayIn_ReturnsToBaseline()
    {
        using var pantry = new Pantry(32);
        var pretender = new Pretender();
        AssertBalanced(pretender, () => FailPretender(pantry, pretender));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void FailPretender(Pantry pantry, Pretender pretender)
    {
        Func<IBuffer, bool> check = pantry.Checker();
        for (int i = 0; i < Crossings; i++)
        {
            Assert.Throws<InvalidCastException>(() => pantry.CapacityOf(pretender));
            Assert.Throws<InvalidCastException>(() => check(pretender));
            Assert.Throws<InvalidCastException>(() => pantry.TotalCapacity([pretender]));
        }
    }

    // Review of #632, B: the legacy suspend route reads its owned arguments one after another. A
    // failed query on the first must still release the second argument's reference.
    [Fact]
    public void FailedInterfaceQuery_FirstOfTwoSuspendArguments_ReleasesTheSecond()
    {
        using var pantry = new Pantry(32);
        var pretender = new Pretender();
        var tray = new Tray(40);
        AssertBalanced(tray, () => FailFirstOfTwo(pantry, pretender, tray));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void FailFirstOfTwo(Pantry pantry, Pretender pretender, Tray tray)
    {
        for (int i = 0; i < Crossings; i++)
        {
            Assert.Throws<InvalidCastException>(
                () => pantry.CapacityOfBothAsync(pretender, tray).GetAwaiter().GetResult());
        }
    }

    // The receiver is read ahead of the arguments, so a failed query on it releases them too.
    [Fact]
    public void FailedInterfaceQuery_OnASuspendReceiver_ReleasesTheArgument()
    {
        var pretender = new Pretender();
        var tray = new Tray(40);
        AssertBalanced(tray, () => FailReceiver(pretender, tray));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void FailReceiver(Pretender pretender, Tray tray)
    {
        for (int i = 0; i < Crossings; i++)
        {
            Assert.Throws<InvalidCastException>(
                () => pretender.CapacityWithAsync(tray).GetAwaiter().GetResult());
        }
    }

    // While Kotlin holds a C# implementation it adds its reference; releasing returns to the
    // baseline, and the C# object is collected once Kotlin let go and C# keeps nothing.
    [Fact]
    public void KotlinHold_OfACSharpImplementation_ReleasesAndLetsItBeCollected()
    {
        var tray = new Tray(40);
        IntPtr probe = Com.Probe(tray);
        try
        {
            Com.Settle();
            int baseline = Com.Count(probe);

            Hold(tray);
            Com.Settle();
            Assert.True(Com.Count(probe) > baseline, "Kotlin should hold a reference of its own");
            Assert.Equal(40, Larder.HeldCapacity());

            Larder.Release();
            Com.Settle();
            Assert.Equal(baseline, Com.Count(probe));
        }
        finally
        {
            Larder.Forget();
            Marshal.Release(probe);
            GC.KeepAlive(tray);
        }

        WeakReference held = HoldOnlyInKotlin();
        try
        {
            Com.Settle();
            Assert.True(held.IsAlive, "Kotlin's reference should keep the C# tray alive");
            Assert.Equal(16, Larder.HeldCapacity());
            Larder.Release();
            Assert.True(
                CollectedWithin(() => held.IsAlive, TimeSpan.FromSeconds(5)),
                "Mylo's tray stayed reachable after Kotlin released it");
        }
        finally
        {
            Larder.Forget();
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void Hold(Tray tray) => Larder.Hold(tray);

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static WeakReference HoldOnlyInKotlin()
    {
        var tray = new Tray(16);
        Larder.Hold(tray);
        return new WeakReference(tray);
    }

    // The throwing sibling: `candidate` is given (one owned reference), then `label` throws before
    // the P/Invoke. The hoisted local is released in the `finally`; without it every call strands
    // one reference on Mylo's tray.
    [Fact]
    public void ThrowingSiblingArgument_ReleasesTheGivenReference()
    {
        using var pantry = new Pantry(32);
        var tray = new Tray(40);
        AssertBalanced(tray, () => ThrowAfterGiving(pantry, tray));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ThrowAfterGiving(Pantry pantry, Tray tray)
    {
        for (int i = 0; i < Crossings; i++)
        {
            Assert.Throws<ArgumentNullException>(() => pantry.Relabel(tray, null!));
        }
    }

    // A projected object at an interface position, both ways, from C#: the system `Buffer`.
    [Fact]
    public void ProjectedObject_AtAnInterfacePosition_ReturnsToBaseline()
    {
        using var pantry = new Pantry(32);
        var mylo = new Windows.Storage.Streams.Buffer(16);
        AssertBalanced(mylo, () => CrossSystem(pantry, mylo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void CrossSystem(Pantry pantry, Windows.Storage.Streams.Buffer mylo)
    {
        for (int i = 0; i < Crossings; i++)
        {
            _ = pantry.Echo(mylo);
            _ = pantry.LengthOf(mylo);
            _ = pantry.TotalCapacity([mylo]);
        }
    }
}
