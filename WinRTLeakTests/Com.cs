using System.Runtime.InteropServices;
using TestWinRTLibrary;

namespace WinRTLeakTests;

/// <summary>
/// COM reference counting for the leak rows, the research memo's probe technique: an owned
/// <c>IInspectable</c> pointer from CsWinRT's own marshaller, read with an <c>AddRef</c> and
/// <c>Release</c> pair. Rows assert a count against a baseline taken with the same probe and the
/// same rooted C# object, never an absolute value: CsWinRT and <c>kotlin-winrt</c> each keep
/// references of their own whose number is not the bridge's business.
/// </summary>
internal static class Com
{
    /// <summary>An owned probe reference on <paramref name="value"/>; release it with <see cref="Marshal.Release"/>.</summary>
    public static IntPtr Probe(object value) => WinRT.MarshalInspectable<object>.FromManaged(value);

    public static int Count(IntPtr probe)
    {
        int count = Marshal.AddRef(probe);
        Marshal.Release(probe);
        return count - 1;
    }

    /// <summary>Both runtimes' collectors and finalizers, several rounds, so every owed release lands.</summary>
    public static void Settle()
    {
        for (int round = 0; round < 3; round++)
        {
            GC.Collect();
            GC.WaitForPendingFinalizers();
            Vet.Collect();
            NugetMarshal.GcCollect();
            Thread.Sleep(25);
        }
    }
}
