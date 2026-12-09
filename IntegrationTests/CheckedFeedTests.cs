using Test.Menagerie;
using TestLibrary.Menagerie;

namespace IntegrationTests;

/// <summary>
/// ADR-245 slice 4 review: a value class over a bound C# interface (<c>CheckedFeed</c> over
/// <c>Test.Menagerie.IFeedable</c>), the ADR-235 WIRE view on the GCHandle wire. C# holds a
/// <c>readonly record struct</c>; Kotlin re-wraps it on every crossing, so its <c>init</c> runs
/// there. Oreo (black, white in the middle) and Mylo (brown and creamy) are the residents.
/// </summary>
public class CheckedFeedTests
{
    private sealed class Resident(string name, int legs) : IFeedable
    {
        public string Describe() => name;
        public int Legs => legs;
        public void Feed(string food) { }
        public string? Nickname { get; set; }
    }

    [Fact]
    public void Echo_HandsBackTheSameResident()
    {
        using var trough = new Trough();
        var oreo = new Resident("Oreo", 4);

        CheckedFeed echoed = trough.Echo(new CheckedFeed(oreo));

        Assert.Same(oreo, echoed.Feed);
    }

    [Fact]
    public void Pair_TakesTheValueClassBesideABoundArgument()
    {
        using var trough = new Trough();

        Assert.Equal(7, trough.Pair(new CheckedFeed(new Resident("Oreo", 4)), new Resident("Mylo", 3)));
    }

    [Fact]
    public void Check_ReturnsTheResidentWrapped()
    {
        using var trough = new Trough();
        var mylo = new Resident("Mylo", 4);

        CheckedFeed checkedFeed = trough.Check(mylo);

        Assert.Same(mylo, checkedFeed.Feed);
    }

    [Fact]
    public void Combine_ReadsTheReceiverAndTheArgument()
    {
        var oreo = new CheckedFeed(new Resident("Oreo", 4));

        Assert.Equal(6, oreo.Combine(new Resident("Mylo", 2)));
    }

    [Fact]
    public void Init_RunsOnEveryCrossing()
    {
        using var trough = new Trough();
        var legless = new CheckedFeed(new Resident("Nibbles", 0));

        Exception thrown = Assert.ThrowsAny<Exception>(() => trough.Echo(legless));

        Assert.Contains("Nibbles has no legs to stand on", thrown.Message);
    }

    [Fact]
    public void Default_IsRefusedBeforeItCrosses()
    {
        using var trough = new Trough();

        ArgumentException thrown =
            Assert.Throws<ArgumentException>(() => trough.Echo(default(CheckedFeed)));

        Assert.Contains("default(CheckedFeed) carries no Feed", thrown.Message);
    }
}
