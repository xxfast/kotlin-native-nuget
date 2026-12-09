using System.Runtime.CompilerServices;
using TestWinRTLibrary;
using Windows.Foundation;
using Windows.Graphics;

namespace WinRTLeakTests;

/// <summary>
/// ADR-245 decision 9: a WinRT struct owns nothing COM, but every crossing mints a Kotlin bytes
/// handle (<c>nuget_bytes_create</c> one way, a returned <c>ByteArray</c> the other), and an erased
/// position boxes the struct behind a Kotlin handle too. After every position the struct reaches,
/// <c>NugetMarshal.LiveHandles</c> must be back where it was, with no tolerance band.
/// </summary>
public class StructLeakTests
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
    private static void Cross(Perch perch)
    {
        Func<SizeInt32, int> measurer = perch.Measurer();
        for (int i = 0; i < Crossings; i++)
        {
            perch.Spot = new Point(1, 2);
            _ = perch.Spot;
            _ = perch.Grow(new SizeInt32(3, 4));
            _ = perch.MaybeSpot(true);
            _ = perch.IsPresent(null);
            _ = perch.TotalArea(perch.Sizes());
            _ = perch.CountDistinct(perch.DistinctSizes());
            _ = perch.Lookup(new Dictionary<SizeInt32, string> { [new SizeInt32(640, 480)] = "mylo" });
            _ = perch.CountPresent(perch.Maybes());
            _ = perch.AreaOfBoxed(perch.Boxed());
            perch.Inspect(_ => { });
            _ = perch.Measure(() => new SizeInt32(5, 6));
            _ = measurer(new SizeInt32(7, 8));
            _ = perch.Attempt(true);
            Assert.ThrowsAny<Exception>(() => perch.Attempt(false));
        }
    }

    [Fact]
    public void StructCrossings_ReturnLiveHandlesToBaseline()
    {
        using Perch perch = new Perch(new Point(1, 2));
        Settle();
        long before = NugetMarshal.LiveHandles;

        Cross(perch);
        Settle();

        Assert.Equal(before, NugetMarshal.LiveHandles);
    }
}
