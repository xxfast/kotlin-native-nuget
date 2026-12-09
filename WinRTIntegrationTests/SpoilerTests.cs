using TestWinRTLibrary;
using Windows.Media.Core;

namespace WinRTIntegrationTests;

/// <summary>
/// #631 review 1: a source whose native reference Kotlin already closed fails as its pointer is
/// taken. At every position that takes it, C# gets an exception; the host never aborts. The typed
/// positions take it inside the export's own <c>try</c>; the erased ones (<c>suspend</c>,
/// <c>Flow</c>, a collection element, <c>Any</c>) take it later, through the unbox exports.
/// </summary>
public class SpoilerTests
{
    [Fact]
    public void TypedReturn_Throws()
    {
        using var spoiler = new Spoiler();
        Assert.ThrowsAny<Exception>(() => spoiler.Now());
    }

    [Fact]
    public void Result_Throws()
    {
        using var spoiler = new Spoiler();
        Assert.ThrowsAny<Exception>(() => spoiler.Attempt());
    }

    [Fact]
    public async Task SuspendResult_FaultsTheTask()
    {
        using var spoiler = new Spoiler();
        await Assert.ThrowsAnyAsync<Exception>(() => spoiler.LaterAsync());
    }

    [Fact]
    public async Task FlowElement_FaultsTheEnumeration()
    {
        using var spoiler = new Spoiler();
        await Assert.ThrowsAnyAsync<Exception>(async () =>
        {
            await foreach (MediaSource _ in spoiler.Stream())
            {
            }
        });
    }

    [Fact]
    public void CollectionElement_Throws()
    {
        using var spoiler = new Spoiler();
        Assert.ThrowsAny<Exception>(() => spoiler.Shelf());
    }

    [Fact]
    public void Any_Throws()
    {
        using var spoiler = new Spoiler();
        Assert.ThrowsAny<Exception>(() => spoiler.Anything());
    }
}
