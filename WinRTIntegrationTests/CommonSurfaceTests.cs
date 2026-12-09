using TestWinRTLibrary;

namespace WinRTIntegrationTests;

/// <summary>
/// The common, WinRT-free surface (`commonMain`): it binds on every producer and is never gated,
/// so a Windows consumer of the superset package sees it exactly as a Linux one does.
/// </summary>
public class CommonSurfaceTests
{
    [Fact]
    public void CommonClass_Binds()
    {
        using var mylo = new Kitten("Mylo", "brown and creamy");

        Assert.Equal("Mylo, brown and creamy, says hello", mylo.Greet());
    }

    [Fact]
    public void CommonTopLevelFunction_Binds()
    {
        Assert.Equal("Oreo purrs", Cattery.Purr("Oreo"));
    }
}
