using System.Runtime.CompilerServices;
using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTLeakTests;

/// <summary>
/// Leak row 5: <c>NugetMarshal.LiveHandles</c> (ADR-120) after the WinRT crossings that mint
/// Kotlin handles: the erased positions (a returned lambda's result through <c>ComUnboxers</c>, its
/// argument through the COM <c>BoundBoxers</c> entry) and the callback payload. The count must
/// return exactly to where it was; no tolerance band, because a band hides a per-call leak.
/// </summary>
public class LiveHandleTests
{
    private const int Crossings = 50;

    private static void Settle()
    {
        long previous = long.MinValue;
        int stable = 0;
        for (int round = 0; round < 60; round++)
        {
            GC.Collect();
            GC.WaitForPendingFinalizers();
            NugetMarshal.GcCollect();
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

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void Cross(Clip clip, MediaSource mylo)
    {
        Func<MediaSource> supplier = clip.SourceSupplier();
        Func<MediaSource, bool> isOwn = clip.OwnSourceCheck();
        for (int i = 0; i < Crossings; i++)
        {
            _ = supplier();
            _ = isOwn(mylo);
            clip.Inspect(_ => { });
            clip.Fetch(() => mylo);
            // A throw from the first payload's read: the title's box, unread, is freed too.
            Assert.ThrowsAny<Exception>(() => clip.InspectWithClosedTicket((_, _, _) => { }));
        }
    }

    [Fact]
    public void WinRTCrossings_ReturnLiveHandlesToBaseline()
    {
        MediaSource mylo = MediaSource.CreateFromUri(new Uri("http://127.0.0.1:9/mylo.mp4"));
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/premiere.mp4");
        Settle();
        long before = NugetMarshal.LiveHandles;

        Cross(clip, mylo);
        Settle();

        Assert.Equal(before, NugetMarshal.LiveHandles);
    }
}
