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

    private sealed class Neighbour : ISitter
    {
        public List<string> Fed { get; } = [];

        public int Feed(string cat)
        {
            Fed.Add(cat);
            return 40;
        }

        public void Dispose() { }
    }

    /// <summary>
    /// The bridge a C# implementation crosses through sits beside the Windows-only ones
    /// (`IProjector`), which are gated around it.
    /// </summary>
    [Fact]
    public void CommonInterface_ImplementedInCSharp_IsCalledFromKotlin()
    {
        using var holiday = new Holiday(3);
        var neighbour = new Neighbour();

        Assert.Equal(120, holiday.Leave("Oreo", neighbour));
        Assert.Equal(["Oreo", "Oreo", "Oreo"], neighbour.Fed);
    }
}
