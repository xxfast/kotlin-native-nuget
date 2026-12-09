using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTLeakTests;

/// <summary>
/// ADR-245 decision 4, counted: every crossing transfers exactly one owned reference and the
/// receiver releases it, so after a crossing and both collectors the COM count is back where it
/// started. Each row roots its object in C# for the whole measurement (the rooted RCW baseline,
/// leak row 4), so CsWinRT's own references stay constant and any difference is the bridge's.
///
/// Every crossing happens in a <c>NoInlining</c> frame: a live stack slot in the asserting frame
/// would keep a wrapper alive and read as a leak. Oreo and Mylo cross a lot here.
/// </summary>
public class ComReferenceTests
{
    private const int Crossings = 50;

    private static MediaSource NewSource(string name) =>
        MediaSource.CreateFromUri(new Uri($"http://127.0.0.1:9/{name}.mp4"));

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

    // Leak row 2: C# to Kotlin. `Give` hands over one owned reference and Kotlin's `wrap` takes
    // its own before `releaseRaw` drops the transferred one; when Kotlin lets go, nothing is left.
    [Fact]
    public void CSharpToKotlin_EveryParameterPosition_ReturnsToBaseline()
    {
        MediaSource oreo = NewSource("oreo");
        AssertBalanced(oreo, () => CrossIn(oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void CrossIn(MediaSource oreo)
    {
        for (int i = 0; i < Crossings; i++)
        {
            using var clip = new Clip(oreo);
            clip.PathOf(oreo);
            clip.Echo(oreo);
            clip.IsSamePair(oreo, oreo);
            clip.Understudy = oreo;
            clip.Understudy = null;
            oreo.Describe();
        }
    }

    // While Kotlin holds the object it adds its reference; releasing returns to the baseline, and
    // Kotlin could use the object in between.
    [Fact]
    public void KotlinHold_AddsAReferenceAndReleaseReturnsIt()
    {
        MediaSource mylo = NewSource("mylo");
        IntPtr probe = Com.Probe(mylo);
        try
        {
            Com.Settle();
            int baseline = Com.Count(probe);

            Hold(mylo);
            Com.Settle();
            Assert.True(Com.Count(probe) > baseline, "Kotlin should hold a reference of its own");
            Assert.Equal("/mylo.mp4", Vet.HeldPath());

            Vet.Release();
            Com.Settle();
            Assert.Equal(baseline, Com.Count(probe));
        }
        finally
        {
            Vet.Forget();
            Marshal.Release(probe);
            GC.KeepAlive(mylo);
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void Hold(MediaSource mylo) => Vet.Hold(mylo);

    // Leak row 1: Kotlin to C#. Kotlin's `getRefPointer()` is owned and `NugetWinRT.Adopt`
    // releases it after converting, so N reads of a Kotlin-held object leave its count unchanged.
    [Fact]
    public void KotlinToCSharp_EveryResultPosition_ReturnsToBaseline()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/premiere.mp4");
        MediaSource premiere = clip.Source;
        // The first `uri` read caches the interface it lives on, on Kotlin's own long-lived
        // wrapper: one reference of Kotlin's for the clip's life, not a crossing's. Take it first.
        WarmUp(clip);
        AssertBalanced(premiere, () => CrossOut(clip));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void WarmUp(Clip clip) => clip.Reel().Path();

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void CrossOut(Clip clip)
    {
        Func<MediaSource> supplier = clip.SourceSupplier();
        Func<MediaSource, bool> isOwn = clip.OwnSourceCheck();
        for (int i = 0; i < Crossings; i++)
        {
            _ = clip.Source;
            _ = supplier();
            _ = isOwn(clip.Source);
            clip.Inspect(_ => { });
            clip.InspectPair((_, _) => { });
            clip.Fetch(() => clip.Source);
            _ = clip.Reel().Source;
            _ = clip.Reel().Path();
            _ = clip.IsOwnReel(clip.Reel());
        }
    }

    // Leak row 7: a callback payload's throw path. C#'s read of the first payload (a ticket the
    // closed box office refuses) throws; the delegate's `finally` releases the reference Kotlin
    // handed over for the runtime class, which no read reached. Without it every call strands one
    // on the premiere's source. A delegate that throws instead of returning one gives nothing.
    // So does a ctx miss: its thunk releases the COM pointer instead of disposing it as a box.
    [Fact]
    public void ThrowingCallbackPayload_ReleasesTheUnreadReference()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/ticket.mp4");
        MediaSource premiere = clip.Source;
        AssertBalanced(premiere, () => ThrowInCallbacks(clip));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ThrowInCallbacks(Clip clip)
    {
        for (int i = 0; i < Crossings; i++)
        {
            Assert.ThrowsAny<Exception>(() => clip.InspectWithClosedTicket((_, _, _) => { }));
            // A kept lambda invoked after its call: the ctx miss releases the handed-over pointer.
            clip.Keep(_ => { });
            clip.LookAgain();
            Assert.ThrowsAny<Exception>(() => clip.Fetch(() => throw new InvalidOperationException("no reel")));
        }
    }

    // A multi-payload callback's throw path on the Kotlin side (#630 review 2): the second
    // source's reference is closed, so taking its pointer throws after the clip's own was taken.
    // The lowering releases the taken one and rethrows; without it every call strands one
    // reference on the premiere's source.
    [Fact]
    public void ThrowingSecondPayload_ReleasesTheTakenPointer()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/beside.mp4");
        MediaSource premiere = clip.Source;
        AssertBalanced(premiere, () => ThrowBesideClosed(clip));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ThrowBesideClosed(Clip clip)
    {
        for (int i = 0; i < Crossings; i++)
        {
            bool called = false;
            Assert.ThrowsAny<Exception>(() => clip.InspectBesideClosed((_, _) => called = true));
            Assert.False(called);
        }
    }

    // Leak row 3: the throwing sibling. `next` is given (one owned reference), then `title`
    // throws before the P/Invoke. The hoisted local is released in the `finally`; without it every
    // call strands one reference on Oreo's reel.
    [Fact]
    public void ThrowingSiblingArgument_ReleasesTheGivenReference()
    {
        MediaSource oreo = NewSource("oreo-sibling");
        using var clip = new Clip(NewSource("mylo-sibling"));
        AssertBalanced(oreo, () => ThrowAfterGiving(clip, oreo));
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ThrowAfterGiving(Clip clip, MediaSource oreo)
    {
        for (int i = 0; i < Crossings; i++)
        {
            Assert.Throws<ArgumentNullException>(() => clip.Retitle(oreo, null!));
        }
    }

    // Leak row 6: a Kotlin-built object created on this (MTA) thread, read on an STA thread. The
    // pointer Kotlin hands out is for the reading thread's context; the count still balances.
    [Fact]
    public void ReadOnAnStaThread_ReturnsToBaseline()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/sta.mp4");
        MediaSource premiere = clip.Source;
        AssertBalanced(premiere, () =>
        {
            Exception? failure = null;
            MediaSource? read = null;
            var sta = new Thread(() =>
            {
                try
                {
                    for (int i = 0; i < Crossings; i++) read = clip.Source;
                }
                catch (Exception exception)
                {
                    failure = exception;
                }
            });
            sta.SetApartmentState(ApartmentState.STA);
            sta.Start();
            sta.Join();
            Assert.Null(failure);
            Assert.Same(premiere, read);
        });
    }
}
