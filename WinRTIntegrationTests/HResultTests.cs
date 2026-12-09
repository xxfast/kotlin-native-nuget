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
