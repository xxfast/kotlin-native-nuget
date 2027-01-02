using System.Runtime.InteropServices;
using TestWinRTLibrary;
using Windows.Storage.Streams;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 7: a WinRT failure inside Kotlin reaches C# as the exception CsWinRT gives a C#
/// caller of the same API, with the same <c>HResult</c>, never as a generic
/// <see cref="KotlinException"/>.
/// </summary>
public class HResultTests
{
    private const int RoEClosed = unchecked((int)0x80000013);
    private const int EBounds = unchecked((int)0x8000000B);
    private const int ErrorInvalidState = unchecked((int)0x8007139F);

    [Fact]
    public void AStreamCSharpClosed_ReadInKotlin_ThrowsObjectDisposedException()
    {
        var stream = new InMemoryRandomAccessStream();
        stream.Dispose();

        var thrown = Assert.Throws<ObjectDisposedException>(() => Faults.SizeOf(stream));

        Assert.Equal(RoEClosed, thrown.HResult);
    }

    [Fact]
    public void AStreamKotlinClosed_ThrowsObjectDisposedException()
    {
        var thrown = Assert.Throws<ObjectDisposedException>(() => Faults.ClosedSize());

        Assert.Equal(RoEClosed, thrown.HResult);
    }

    [Fact]
    public void AWinRTCause_MapsByItsHResultUnderTheKotlinRow()
    {
        var thrown = Assert.ThrowsAny<InvalidOperationException>(() => Faults.WrappedSize());

        var cause = Assert.IsType<ObjectDisposedException>(thrown.InnerException);
        Assert.Equal(RoEClosed, cause.HResult);
    }

    [Fact]
    public void AReferenceKotlinReleased_ThrowsObjectDisposedException()
    {
        Assert.Throws<ObjectDisposedException>(() => Faults.ReleasedSize());
    }

    /// <summary>
    /// A value class over a plain type: its members had no error slot, so the throw from taking the
    /// pointer ended the process.
    /// </summary>
    [Fact]
    public void AValueClassMemberHandingOutAReleasedReference_ThrowsObjectDisposedException()
    {
        var shard = new Shard("mug");

        Assert.Equal(RoEClosed, Assert.Throws<ObjectDisposedException>(() => shard.Stream()).HResult);
        Assert.Equal(RoEClosed, Assert.Throws<ObjectDisposedException>(() => shard.Spare).HResult);
    }

    [Fact]
    public void EBounds_MapsAsCsWinRTMapsIt()
    {
        var thrown = Assert.Throws<ArgumentOutOfRangeException>(() => Faults.OutOfBounds());

        Assert.Equal(EBounds, thrown.HResult);
    }

    [Fact]
    public void AnUnmappedHResult_KeepsItsCodeOnTheException()
    {
        var thrown = Assert.Throws<COMException>(() => Faults.InvalidState());

        Assert.Equal(ErrorInvalidState, thrown.HResult);
    }

    [Fact]
    public void TheKotlinTypeAndTrace_TravelInData()
    {
        var thrown = Assert.Throws<ObjectDisposedException>(() => Faults.ClosedSize());

        Assert.Equal(
            "io.github.composefluent.winrt.runtime.WinRTObjectDisposedException",
            thrown.Data["KotlinType"]);
        Assert.Contains("closedSize", (string)thrown.Data["KotlinStackTrace"]!);
    }

    [Fact]
    public async Task AStreamCSharpClosed_ReadInASuspendFunction_ThrowsObjectDisposedException()
    {
        var stream = new InMemoryRandomAccessStream();
        stream.Dispose();

        var thrown = await Assert.ThrowsAsync<ObjectDisposedException>(() => Faults.SizeLaterAsync(stream));

        Assert.Equal(RoEClosed, thrown.HResult);
    }

    private const string Spilled = "Oreo tipped the water bowl";

    /// <summary>
    /// Every code CsWinRT special-cases maps to its exception, and any other to a
    /// <see cref="COMException"/>, carrying Kotlin's message and the code. The XAML codes and the
    /// window-handle code stay <see cref="COMException"/>: their CsWinRT arms are UI specific.
    /// </summary>
    [Theory]
    [InlineData(0x80000013u, typeof(ObjectDisposedException))]
    [InlineData(0x8000000Bu, typeof(ArgumentOutOfRangeException))]
    [InlineData(0x8000000Cu, typeof(InvalidOperationException))]
    [InlineData(0x8000000Du, typeof(InvalidOperationException))]
    [InlineData(0x8000000Eu, typeof(InvalidOperationException))]
    [InlineData(0x80000018u, typeof(InvalidOperationException))]
    [InlineData(0x80073D54u, typeof(InvalidOperationException))]
    [InlineData(0x80131509u, typeof(InvalidOperationException))]
    [InlineData(0x80004003u, typeof(NullReferenceException))]
    [InlineData(0x80004001u, typeof(NotImplementedException))]
    [InlineData(0x80070005u, typeof(UnauthorizedAccessException))]
    [InlineData(0x80070057u, typeof(ArgumentException))]
    [InlineData(0x80004002u, typeof(InvalidCastException))]
    [InlineData(0x8007000Eu, typeof(OutOfMemoryException))]
    [InlineData(0x80070032u, typeof(NotSupportedException))]
    [InlineData(0x80070216u, typeof(ArithmeticException))]
    [InlineData(0x800700CEu, typeof(PathTooLongException))]
    [InlineData(0x80070002u, typeof(FileNotFoundException))]
    [InlineData(0x80070026u, typeof(EndOfStreamException))]
    [InlineData(0x80070003u, typeof(DirectoryNotFoundException))]
    [InlineData(0x800703E9u, typeof(StackOverflowException))]
    [InlineData(0x8007000Bu, typeof(BadImageFormatException))]
    [InlineData(0x800704C7u, typeof(OperationCanceledException))]
    [InlineData(0x800705B4u, typeof(TimeoutException))]
    [InlineData(0x8007139Fu, typeof(COMException))]
    [InlineData(0x80070578u, typeof(COMException))]
    [InlineData(0x802B000Au, typeof(COMException))]
    public void EachCode_MapsAsCsWinRTMapsIt_WithKotlinsMessage(uint code, Type expected)
    {
        int hr = unchecked((int)code);

        Exception thrown = Assert.ThrowsAny<Exception>(() => Faults.Fail(hr, Spilled));

        Assert.IsType(expected, thrown);
        Assert.Equal(Spilled, thrown.Message);
        Assert.Equal(hr, thrown.HResult);
        Assert.Equal("io.github.composefluent.winrt.runtime.WinRTRuntimeException", thrown.Data["KotlinType"]);
    }

    // CsWinRT 2.x only (WinRTIntegrationTests3 defines CSWINRT3): the seed is 2.x's
    // `WinRT.ExceptionHelpers`, which 3.0 does not have.
#if !CSWINRT3
    /// <summary>
    /// The thread's restricted error info is ambient: a stale one with the same code must not
    /// stand in for the failure Kotlin reported. Seeded on its own thread, so it leaks into no
    /// other row.
    /// </summary>
    [Fact]
    public void AStaleErrorInfo_NeverStandsInForTheFailure()
    {
        var unrelated = new COMException("unrelated", EBounds);
        Exception? thrown = null;
        var thread = new Thread(() =>
        {
            global::WinRT.ExceptionHelpers.SetErrorInfo(unrelated);
            thrown = Record.Exception(() => Faults.Fail(EBounds, Spilled));
        });

        thread.Start();
        thread.Join();

        Assert.NotSame(unrelated, thrown);
        Assert.IsType<ArgumentOutOfRangeException>(thrown);
        Assert.Equal(Spilled, thrown!.Message);
        Assert.Equal(EBounds, thrown.HResult);
        Assert.False(unrelated.Data.Contains("KotlinType"));
    }
#endif

    /// <summary>A success code is no WinRT failure: the generic Kotlin exception, message kept.</summary>
    [Theory]
    [InlineData(0)]
    [InlineData(1)]
    public void ASuccessCode_StaysAKotlinException(int code)
    {
        var thrown = Assert.Throws<KotlinException>(() => Faults.Fail(code, Spilled));

        Assert.Equal(Spilled, thrown.Message);
    }

    [Fact]
    public void AWinRTFailure_KeepsItsKotlinCause()
    {
        var thrown = Assert.Throws<ArgumentOutOfRangeException>(() => Faults.FailWithCause(EBounds));

        Assert.Equal(Spilled, thrown.Message);
        var cause = Assert.IsType<KotlinArgumentException>(thrown.InnerException);
        Assert.Equal("the bowl was full", cause.Message);
    }

    [Fact]
    public void AWrappedWinRTFailure_KeepsTheChainBelowIt()
    {
        var thrown = Assert.ThrowsAny<InvalidOperationException>(() => Faults.WrappedWithCause(EBounds));

        var winrt = Assert.IsType<ArgumentOutOfRangeException>(thrown.InnerException);
        Assert.Equal(Spilled, winrt.Message);
        var root = Assert.IsType<KotlinArgumentException>(winrt.InnerException);
        Assert.Equal("the bowl was full", root.Message);
    }

    [Fact]
    public async Task AStreamCSharpClosed_ReadInAFlow_ThrowsObjectDisposedException()
    {
        var stream = new InMemoryRandomAccessStream();
        stream.Dispose();

        var thrown = await Assert.ThrowsAsync<ObjectDisposedException>(async () =>
        {
            await foreach (long _ in Faults.Sizes(stream)) { }
        });

        Assert.Equal(RoEClosed, thrown.HResult);
    }
}
