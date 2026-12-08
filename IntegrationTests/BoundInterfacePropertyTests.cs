using System.Reflection;
using Test.Menagerie;
using TestLibrary.Menagerie;

namespace IntegrationTests;

/// <summary>
/// ADR-245 slice 2: a bound C# interface (<c>Test.Menagerie.IFeedable</c>, ADR-088) at a
/// property position (a <c>val</c> getter, a <c>var</c> getter and setter, on a class, an object
/// and at top level) and at a nullable result (a method return and a property), on the GCHandle
/// wire. <c>Farm</c> (<see cref="BidirectionalTests"/>) keeps the parameter and non-null return.
///
/// Oreo (black, white in the middle) and Mylo (brown and creamy) are the C#-implemented
/// residents; Billy the barn goat is the Kotlin-implemented one, and comes out as a minted bridge.
///
/// <see cref="Henhouse"/> and <see cref="Pasture"/> are process-global Kotlin state, so every read
/// and write of them lives in this class (xunit runs one class's tests serially) and each test
/// puts back what it found.
/// </summary>
public class BoundInterfacePropertyTests
{
    private sealed class BarnCat(string name, string coat) : IFeedable
    {
        public int MealsFed { get; private set; }
        public string Describe() => $"{name}, {coat}";
        public int Legs => 4;
        public void Feed(string food) => MealsFed++;
        public string? Nickname { get; set; }
    }

    private static BarnCat Oreo() => new("Oreo", "black with a white middle");

    private static BarnCat Mylo() => new("Mylo", "brown and creamy");

    // The compile-time type of an expression. `IFeedable x = barn.Tenant` would also compile for
    // a wrapper that implements IFeedable, so this is what proves C# sees the original type.
    private static Type StaticType<T>(T _) => typeof(T);

    private static readonly NullabilityInfoContext Nullability = new();

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Properties_AreTheOriginalBoundInterfaceType_NotAWrapper()
    {
        using var barn = new Barn();

        Assert.Equal(typeof(IFeedable), StaticType(barn.Greeter));
        Assert.Equal(typeof(IFeedable), StaticType(barn.Tenant));
        Assert.Equal(typeof(IFeedable), StaticType(barn.Stray));
        Assert.Equal(typeof(IFeedable), StaticType(barn.StrayOrNone()));
        Assert.Equal(typeof(IFeedable), StaticType(Henhouse.Keeper));
        Assert.Equal(typeof(IFeedable), StaticType(Henhouse.Lodger));
        Assert.Equal(typeof(IFeedable), StaticType(Pasture.Grazer));

        // `val` is get-only; `var` is get and set.
        PropertyInfo greeter = typeof(Barn).GetProperty(nameof(Barn.Greeter))!;
        Assert.True(greeter.CanRead);
        Assert.False(greeter.CanWrite);
        PropertyInfo tenant = typeof(Barn).GetProperty(nameof(Barn.Tenant))!;
        Assert.True(tenant.CanWrite);
        Assert.Equal(NullabilityState.NotNull, Nullability.Create(tenant).ReadState);
        Assert.Equal(NullabilityState.NotNull, Nullability.Create(tenant).WriteState);
        PropertyInfo grazer = typeof(Pasture).GetProperty(nameof(Pasture.Grazer))!;
        Assert.True(grazer.CanWrite);
        Assert.Equal(NullabilityState.NotNull, Nullability.Create(grazer).ReadState);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void NullablePositions_AreAnnotatedNullable()
    {
        PropertyInfo stray = typeof(Barn).GetProperty(nameof(Barn.Stray))!;
        Assert.Equal(NullabilityState.Nullable, Nullability.Create(stray).ReadState);
        Assert.Equal(NullabilityState.Nullable, Nullability.Create(stray).WriteState);

        ParameterInfo strayOrNone = typeof(Barn).GetMethod(nameof(Barn.StrayOrNone))!.ReturnParameter;
        Assert.Equal(typeof(IFeedable), strayOrNone.ParameterType);
        Assert.Equal(NullabilityState.Nullable, Nullability.Create(strayOrNone).ReadState);

        PropertyInfo lodger = typeof(Henhouse).GetProperty(nameof(Henhouse.Lodger))!;
        Assert.Equal(NullabilityState.Nullable, Nullability.Create(lodger).ReadState);
        Assert.Equal(NullabilityState.Nullable, Nullability.Create(lodger).WriteState);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_Tenant_SetThenGet_IsTheSameCSharpCat()
    {
        using var barn = new Barn();
        BarnCat oreo = Oreo();

        barn.Tenant = oreo;

        Assert.Same(oreo, barn.Tenant);
        // Kotlin dispatched into Oreo himself, so the setter did not store a copy.
        Assert.Equal("Oreo, black with a white middle", barn.TenantDescription());
        Assert.False(barn.TenantIsGreeter());
        barn.Tenant.Feed("tuna");
        Assert.Equal(1, oreo.MealsFed);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_Tenant_SetTwice_ReturnsTheLatestCat()
    {
        using var barn = new Barn();
        BarnCat oreo = Oreo();
        BarnCat mylo = Mylo();

        barn.Tenant = oreo;
        barn.Tenant = mylo;

        Assert.Same(mylo, barn.Tenant);
        Assert.Equal("Mylo, brown and creamy", barn.TenantDescription());
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_Greeter_KotlinImplemented_DispatchesIntoKotlin()
    {
        using var barn = new Barn();

        IFeedable billy = barn.Greeter;

        Assert.IsNotType<BarnCat>(billy);
        Assert.Equal("Billy the barn goat", billy.Describe());
        Assert.Equal(4, billy.Legs);
        // ADR-089: while C# holds the first bridge, a second read resolves to it.
        Assert.Same(billy, barn.Greeter);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_Tenant_StartsAsTheKotlinGreeter()
    {
        using var barn = new Barn();

        IFeedable billy = barn.Greeter;

        Assert.True(barn.TenantIsGreeter());
        Assert.Same(billy, barn.Tenant);
        Assert.Equal("Billy the barn goat", barn.TenantDescription());
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_Tenant_SetToTheKotlinGreeter_ArrivesAsTheKotlinObjectItself()
    {
        using var barn = new Barn();
        IFeedable billy = barn.Greeter;
        barn.Tenant = Oreo();
        Assert.False(barn.TenantIsGreeter());

        // A Kotlin-origin value through the setter: the bridge C# holds must resolve back to the
        // Kotlin goat (ADR-085's token probe), not to a handle wrapper around the bridge.
        barn.Tenant = billy;

        Assert.True(barn.TenantIsGreeter());
        Assert.Same(billy, barn.Tenant);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_Stray_NullThenCSharpCatThenNull_RoundTrips()
    {
        using var barn = new Barn();
        BarnCat mylo = Mylo();

        Assert.Null(barn.Stray);
        Assert.Null(barn.StrayOrNone());

        barn.Stray = mylo;
        Assert.Same(mylo, barn.Stray);
        Assert.Same(mylo, barn.StrayOrNone());

        barn.Stray = null;
        Assert.Null(barn.Stray);
        Assert.Null(barn.StrayOrNone());
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_StrayOrNone_KotlinImplemented_IsTheGreetersBridge()
    {
        using var barn = new Barn();
        IFeedable billy = barn.Greeter;

        barn.Stray = billy;

        Assert.Same(billy, barn.StrayOrNone());
        Assert.Same(billy, barn.Stray);
        Assert.Equal("Billy the barn goat", barn.StrayOrNone()!.Describe());
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_Lodge_BoundArgumentThenString_Binds()
    {
        using var barn = new Barn();

        Assert.Equal("Oreo lodges with Mylo, brown and creamy", barn.Lodge(Mylo(), "Oreo"));
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_Lodge_NullName_ThrowsTheNullGuardsException()
    {
        using var barn = new Barn();

        ArgumentNullException refused =
            Assert.Throws<ArgumentNullException>(() => barn.Lodge(Mylo(), null!));

        Assert.Equal("name", refused.ParamName);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public async Task Barn_LodgeLater_BoundArgumentThenString_Binds()
    {
        using var barn = new Barn();

        Assert.Equal("Mylo lodges with Oreo, black with a white middle", await barn.LodgeLaterAsync(Oreo(), "Mylo"));
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Barn_LodgeLater_NullName_ThrowsTheNullGuardsException()
    {
        using var barn = new Barn();

        ArgumentNullException refused =
            Assert.Throws<ArgumentNullException>(() => { _ = barn.LodgeLaterAsync(Oreo(), null!); });

        Assert.Equal("name", refused.ParamName);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public async Task Barn_LodgeWatch_BoundArgumentThenString_Collects()
    {
        using var barn = new Barn();

        var lines = new List<string>();
        await foreach (string line in barn.LodgeWatch(Mylo(), "Oreo")) lines.Add(line);

        Assert.Equal(new[] { "Oreo lodges with Mylo, brown and creamy" }, lines);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public async Task Barn_LodgeWatch_NullName_ThrowsTheNullGuardsException()
    {
        using var barn = new Barn();

        ArgumentNullException refused = await Assert.ThrowsAsync<ArgumentNullException>(async () =>
        {
            await foreach (string _ in barn.LodgeWatch(Oreo(), null!)) { }
        });

        Assert.Equal("name", refused.ParamName);
    }

    // A value class's members: the getter and Keeper ride the shipped no-error-slot value-class
    // route, Lodge and Echo the ordinary route (a bound argument needs its prelude).
    [Trait("Direction", "Reverse")]
    [Fact]
    public void Paddock_Goat_NullableValueClassGetter()
    {
        Assert.Equal(typeof(IFeedable), StaticType(new Paddock("north").Goat));
        Assert.Null(new Paddock("").Goat);

        IFeedable? billy = new Paddock("north").Goat;

        Assert.NotNull(billy);
        Assert.IsNotType<BarnCat>(billy);
        Assert.Equal("Billy the barn goat", billy!.Describe());
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Paddock_Keeper_ValueClassMethodResult()
    {
        Assert.Equal(typeof(IFeedable), StaticType(new Paddock("north").Keeper()));

        IFeedable billy = new Paddock("north").Keeper();

        Assert.Equal("Billy the barn goat", billy.Describe());
        Assert.Equal(4, billy.Legs);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Paddock_Stray_NullableValueClassMethodResult()
    {
        Assert.Equal(typeof(IFeedable), StaticType(new Paddock("north").Stray()));
        Assert.Null(new Paddock("").Stray());

        IFeedable? billy = new Paddock("north").Stray();

        Assert.NotNull(billy);
        Assert.IsNotType<BarnCat>(billy);
        Assert.Equal("Billy the barn goat", billy!.Describe());
    }

    // A value-class secondary constructor over a bound argument, C#- and Kotlin-implemented.
    [Trait("Direction", "Reverse")]
    [Fact]
    public void Paddock_BoundConstructor_IsNamedAfterTheArgument()
    {
        using var barn = new Barn();

        Assert.Equal("Oreo, black with a white middle", new Paddock(Oreo()).Name);
        Assert.Equal("Billy the barn goat", new Paddock(barn.Greeter).Name);
    }

    // A value-class secondary constructor over a list: `IReadOnlyList<string>` needs its using.
    [Trait("Direction", "Reverse")]
    [Fact]
    public void Tag_ListConstructor_JoinsTheNames()
    {
        Assert.Equal("Oreo-Mylo", new Tag(new[] { "Oreo", "Mylo" }, '-').Name);
    }

    private sealed class CatHerdsman(IFeedable tenant) : IHerdsman
    {
        public IFeedable Tenant { get; set; } = tenant;
        public void Dispose() { }
    }

    // A C#-implemented Kotlin interface whose property is the bound interface: Kotlin reads it
    // through `Wrap<IFeedable>` and writes it through `FromHandle<IFeedable>`. `Pen`'s lambdas over
    // IFeedable already register its boxer in this package, so this row shows the slot works; the
    // Tier 1 cell is what shows it no longer depends on a lambda being there.
    [Trait("Direction", "Reverse")]
    [Fact]
    public void Stable_CSharpHerdsman_TenantCrossesBothWays()
    {
        using var stable = new Stable();
        BarnCat oreo = Oreo();
        BarnCat mylo = Mylo();
        var herdsman = new CatHerdsman(oreo);

        Assert.Same(oreo, stable.Inspect(herdsman));
        stable.Install(herdsman, mylo);

        Assert.Same(mylo, herdsman.Tenant);
        Assert.Same(mylo, stable.Inspect(herdsman));
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Paddock_LodgeAndEcho_BoundArgumentOnAValueClassMember()
    {
        var paddock = new Paddock("north");
        BarnCat mylo = Mylo();

        Assert.Equal("Oreo, black with a white middle lodges in north", paddock.Lodge(Oreo()));
        Assert.Same(mylo, paddock.Echo(mylo));
    }

    // ADR-245 decision 4 on the property route: the receiver's GCHandle and the value's guard.
    [Trait("Direction", "Reverse")]
    [Fact]
    public void BarnName_BoundExtensionReceiver_GetsAndSets()
    {
        BarnCat oreo = Oreo();

        Assert.Equal("Oreo, black with a white middle", oreo.BarnName);
        oreo.BarnName = "Cookie";

        Assert.Equal("Cookie", oreo.Nickname);
        Assert.Equal("Cookie", oreo.BarnName);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void BarnName_NullValue_ThrowsTheNullGuardsException()
    {
        BarnCat oreo = Oreo();

        ArgumentNullException refused = Assert.Throws<ArgumentNullException>(() => oreo.BarnName = null!);

        Assert.Equal("value", refused.ParamName);
        Assert.Null(oreo.Nickname);
    }

    // The two-call getter: the presence call and the value call each take their own GCHandle.
    [Trait("Direction", "Reverse")]
    [Fact]
    public void LegsOrNone_TwoCallGetter_OverABoundReceiver_ReadsTwice()
    {
        BarnCat mylo = Mylo();

        Assert.Equal(4, mylo.LegsOrNone);
        Assert.Equal(4, mylo.LegsOrNone);
    }

    // The same getter over Billy's bridge: the token probe resolves it to the Kotlin goat and frees
    // the presence call's GCHandle there and then, so a value call reusing it reads a freed handle.
    [Trait("Direction", "Reverse")]
    [Fact]
    public void LegsOrNone_TwoCallGetter_OverAKotlinGoat_ReadsTwice()
    {
        using var barn = new Barn();
        IFeedable billy = barn.Greeter;

        Assert.Equal(4, billy.LegsOrNone);
        Assert.Equal(4, billy.LegsOrNone);
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Henhouse_KeeperAndLodger_ObjectOwner()
    {
        IFeedable? before = Henhouse.Lodger;
        try
        {
            IFeedable keeper = Henhouse.Keeper;
            Assert.Equal("Billy the barn goat", keeper.Describe());
            Assert.Same(keeper, Henhouse.Keeper);

            Henhouse.Lodger = null;
            Assert.Null(Henhouse.Lodger);

            BarnCat oreo = Oreo();
            Henhouse.Lodger = oreo;
            Assert.Same(oreo, Henhouse.Lodger);

            Henhouse.Lodger = keeper;
            Assert.Same(keeper, Henhouse.Lodger);
        }
        finally
        {
            Henhouse.Lodger = before;
        }
    }

    [Trait("Direction", "Reverse")]
    [Fact]
    public void Pasture_Grazer_TopLevelOwner()
    {
        IFeedable billy = Pasture.Grazer;
        try
        {
            Assert.Equal("Billy the barn goat", billy.Describe());

            BarnCat mylo = Mylo();
            Pasture.Grazer = mylo;
            Assert.Same(mylo, Pasture.Grazer);
        }
        finally
        {
            Pasture.Grazer = billy;
        }

        // Billy went out as a bridge and came back in as the Kotlin goat, so reading him again
        // resolves to the bridge C# still holds.
        Assert.Same(billy, Pasture.Grazer);
    }
}
