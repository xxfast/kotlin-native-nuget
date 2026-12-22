using System.Runtime.CompilerServices;
using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTLeakTests;

/// <summary>
/// The ADR-121 shape for WinRT objects: Kotlin's <see cref="Vet"/> watches its wrapper through a
/// weak reference, and once C# releases the projection (and Kotlin its own reference), Kotlin's
/// GC must collect it. A bridge that kept a Kotlin handle (the erased <c>ComUnboxers</c> path
/// skipping its dispose, a retained payload) keeps the wrapper reachable and fails here.
///
/// Mylo checks in to the vet; the point is that Mylo goes home.
/// </summary>
public class CollectabilityTests
{
    private static bool CollectedWithin(TimeSpan budget)
    {
        DateTime deadline = DateTime.UtcNow + budget;
        while (DateTime.UtcNow < deadline)
        {
            GC.Collect();
            GC.WaitForPendingFinalizers();
            NugetMarshal.GcCollect();
            Vet.Collect();
            if (!Vet.IsAlive()) return true;
            Thread.Sleep(25);
        }
        return false;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void TakeAndDrop()
    {
        MediaSource created = Vet.Create();
        // The control: a watch that never saw the source would pass. Read before any collection: C#
        // holds the Windows object and not Kotlin's wrapper, which may go while `created` lives.
        Assert.True(Vet.IsAlive(), "Vet never watched its source");
        Assert.IsType<MediaSource>(created);
    }

    [Fact]
    public void KotlinBuiltSource_ReleasedInCSharp_IsCollected()
    {
        try
        {
            TakeAndDrop();
            Assert.True(CollectedWithin(TimeSpan.FromSeconds(5)), "Vet's source stayed reachable");
        }
        finally
        {
            Vet.Forget();
        }
    }

    // The erased position: the returned lambda is the only strong reference; once C# drops the
    // delegate, nothing may keep the lambda or the source alive.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void SupplyAndDrop()
    {
        Func<MediaSource> supplier = Vet.Supplier();
        Assert.IsType<MediaSource>(supplier());
        Assert.IsType<MediaSource>(supplier());
        // The control: the delegate holds Kotlin's lambda, and the lambda holds the wrapper.
        Com.Settle();
        Assert.True(Vet.IsAlive(), "the supplied source was collected while C# held its supplier");
        GC.KeepAlive(supplier);
    }

    [Fact]
    public void ErasedPosition_AfterTheDelegateIsDropped_IsCollected()
    {
        try
        {
            SupplyAndDrop();
            Assert.True(CollectedWithin(TimeSpan.FromSeconds(5)), "the supplied source stayed reachable");
        }
        finally
        {
            Vet.Forget();
        }
    }

    // C# to Kotlin: the Kotlin wrapper of a C#-built source goes once Kotlin releases it.
    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void HoldMylo()
    {
        Vet.Hold(MediaSource.CreateFromUri(new Uri("http://127.0.0.1:9/mylo.mp4")));
    }

    [Fact]
    public void CSharpBuiltSource_ReleasedByKotlin_IsCollected()
    {
        try
        {
            HoldMylo();
            Com.Settle();
            Assert.True(Vet.IsAlive(), "Kotlin's wrapper was collected while Kotlin held it");
            Vet.Release();
            Assert.True(CollectedWithin(TimeSpan.FromSeconds(5)), "Kotlin's wrapper of Mylo's source stayed reachable");
        }
        finally
        {
            Vet.Forget();
        }
    }
}
