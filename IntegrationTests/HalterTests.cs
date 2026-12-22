using Test.Menagerie;
using TestLibrary.Menagerie;

namespace IntegrationTests;

/// <summary>
/// ADR-245 on the GCHandle wire: a Kotlin value class over a bound C# interface is a record struct
/// over the C# interface, and the object inside it is the same one on the way back.
/// </summary>
public class HalterTests
{
    private sealed class BarnCat(string name) : IFeedable
    {
        public string Describe() => name;

        public int Legs => 4;

        public void Feed(string food) { }

        public string? Nickname { get; set; }
    }

    [Trait("Direction", "Both")]
    [Fact]
    public void AParameterAndAReturn_CarryTheSameObject()
    {
        using var room = new TackRoom();
        var oreo = new BarnCat("Oreo");

        Assert.Equal("Oreo", room.Read(new Halter(oreo)));
        Assert.Same(oreo, room.Echo(new Halter(oreo)).Animal);
    }

    [Trait("Direction", "Both")]
    [Fact]
    public void AProperty_StartsKotlinMade_ThenKeepsWhatCSharpHung()
    {
        using var room = new TackRoom();
        var mylo = new BarnCat("Mylo");

        Assert.Equal("Billy the barn goat", room.Hung.Animal.Describe());
        room.Hung = new Halter(mylo);
        Assert.Same(mylo, room.Hung.Animal);
    }
}
