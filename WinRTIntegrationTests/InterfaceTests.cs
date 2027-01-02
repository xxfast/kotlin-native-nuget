using System.Reflection;
using TestWinRTLibrary;
using Windows.Media.Core;
using Windows.Media.Playback;
using Windows.Storage.Streams;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 6: a <c>kotlin-winrt</c> interface crosses as its CsWinRT projected interface,
/// the same COM object both ways: a Kotlin implementation handed to C#, a C# implementation
/// handed to Kotlin, and a projected runtime class at an interface position. Every row reads a
/// value that is not a default through the interface, on the other side.
///
/// Oreo's food bowl is Kotlin's; Mylo's tray is C#'s.
/// </summary>
public partial class InterfaceTests
{
    /// <summary>
    /// A C# implementation of the projected interface. CsWinRT wants it partial, and the class around
    /// it too: NativeAOT has no reflection to build the COM vtable from instead.
    /// </summary>
    private sealed partial class Tray(uint capacity) : IBuffer
    {
        public uint Capacity => capacity;

        public uint Length { get; set; }
    }

    [Fact]
    public void Positions_SpellTheProjectedInterface()
    {
        Assert.Equal(typeof(IBuffer), typeof(Pantry).GetMethod(nameof(Pantry.Bowl))!.ReturnType);
        Assert.Equal(typeof(IBuffer), typeof(Pantry).GetMethod(nameof(Pantry.Echo))!.GetParameters().Single().ParameterType);
        Assert.Equal(typeof(IBuffer), typeof(Pantry).GetProperty(nameof(Pantry.Stored))!.PropertyType);
        Assert.Equal(typeof(IMediaPlaybackSource), typeof(Pantry).GetMethod(nameof(Pantry.Playable))!.ReturnType);
        PropertyInfo stored = typeof(Pantry).GetProperty(nameof(Pantry.Stored))!;
        Assert.Equal(NullabilityState.Nullable, new NullabilityInfoContext().Create(stored).ReadState);
    }

    // A Kotlin implementation out (a CCW): C# reads Kotlin's capacity through the interface, its
    // write reaches Kotlin's object, the same object comes back on every call, and handed back in,
    // Kotlin sees its own instance. Its runtime class is no projected type in this consumer, so
    // this is also ADR-245 decision 8's "unresolvable runtime class name" row: the value is
    // usable as the interface all the same.
    [Fact]
    public void KotlinImplementation_CrossesOutAndBackAsTheSameObject()
    {
        using var pantry = new Pantry(32);

        IBuffer bowl = pantry.Bowl();
        Assert.Equal(32u, bowl.Capacity);
        Assert.Same(bowl, pantry.Bowl());
        Assert.IsNotType<Windows.Storage.Streams.Buffer>(bowl);

        bowl.Length = 7;
        Assert.Equal(7, pantry.LengthOf(bowl));
        Assert.True(pantry.IsOwnBowl(bowl));
        Assert.Same(bowl, pantry.Echo(bowl));
        Assert.False(pantry.IsOwnBowl(pantry.Fresh(32)));
        Assert.Equal(12u, pantry.Fresh(12).Capacity);
    }

    // A C# implementation in: Kotlin reads Mylo's capacity, writes a length C# sees on its own
    // object, and hands back the very object C# made.
    [Fact]
    public void CSharpImplementation_CrossesInAndComesBackAsTheSameObject()
    {
        using var pantry = new Pantry(32);
        var tray = new Tray(40);

        Assert.Equal(40, pantry.CapacityOf(tray));
        pantry.Fill(tray, 21);
        Assert.Equal(21u, tray.Length);
        Assert.Same(tray, pantry.Echo(tray));
        Assert.Equal("a bowl for 40", tray.Portion());

        pantry.Stored = tray;
        Assert.Same(tray, pantry.Stored);
        pantry.Stored = null;
        Assert.Null(pantry.Stored);
    }

    // A projected runtime class at an interface position, both ways: C# gets the real `Buffer`,
    // and a C#-built one comes back as itself.
    [Fact]
    public void ProjectedObject_AtAnInterfacePosition_IsTheProjectedClass()
    {
        using var pantry = new Pantry(32);

        IBuffer system = pantry.System(64);
        Assert.IsType<Windows.Storage.Streams.Buffer>(system);
        Assert.Equal(64u, system.Capacity);

        var mylo = new Windows.Storage.Streams.Buffer(16) { Length = 3 };
        Assert.Same(mylo, pantry.Echo(mylo));
        Assert.Equal(3, pantry.LengthOf(mylo));
    }

    // A runtime class handed out as one of its interfaces is the same C# object, and read back at
    // the interface position Kotlin sees its own source (`findObject`, not a proxy).
    [Fact]
    public void RuntimeClass_AtItsInterface_IsTheSameObjectBothWays()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/pantry.mp4");
        using var pantry = new Pantry(32);
        MediaSource premiere = clip.Source;

        IMediaPlaybackSource playable = pantry.Playable(premiere);
        Assert.Same(premiere, playable);
        Assert.True(pantry.IsClipSource(clip, playable));
        Assert.False(pantry.IsClipSource(clip, Sources.Mylo()));
    }

    [Fact]
    public async Task ErasedPositions_CarryTheSameObjects()
    {
        using var pantry = new Pantry(32);
        IBuffer bowl = pantry.Bowl();

        IReadOnlyList<IBuffer> bowls = pantry.Bowls();
        Assert.Same(bowl, bowls[0]);
        Assert.Equal([32u, 8u, 16u], bowls.Select(b => b.Capacity));
        Assert.Equal(40 + 32, pantry.TotalCapacity([new Tray(40), bowl]));
        Assert.Same(bowl, await pantry.BowlLaterAsync());

        IBuffer? seen = null;
        pantry.Inspect(b => seen = b);
        Assert.Same(bowl, seen);
        Assert.Equal(40, pantry.CapacityFrom(() => new Tray(40)));
    }

    // ADR-245 decision 5: `Any` probes for a WinRT object only, so a Kotlin implementation at
    // `Any` is a Kotlin object in C#, while a projected one is its projected class.
    [Fact]
    public void Any_CarriesAKotlinImplementationAsAKotlinObject()
    {
        using var pantry = new Pantry(32);

        object any = pantry.AsAny();
        Assert.IsNotAssignableFrom<IBuffer>(any);
        Assert.IsType<KotlinObject>(any);
        Assert.True(pantry.IsOwnBowlAny(any));
        Assert.IsType<Windows.Storage.Streams.Buffer>(pantry.SystemAsAny(24));
        Assert.Equal(24u, ((IBuffer)pantry.SystemAsAny(24)).Capacity);
    }

    // CsWinRT 2.x only (WinRTIntegrationTests3 defines CSWINRT3): 3.0 has no `WinRTExposedType`,
    // and its generated vtables give every C# implementation its interfaces, so there is no
    // pretender to build there.
#if !CSWINRT3
    /// <summary>
    /// A C# implementation CsWinRT exposes as <c>IInspectable</c> only: <c>WinRTExposedType</c>
    /// with no details leaves <c>IBuffer</c> off its COM vtable, so Kotlin's query fails.
    /// </summary>
    [WinRT.WinRTExposedType]
    private sealed class Pretender : IBuffer
    {
        public uint Capacity => 9;

        public uint Length { get; set; }
    }

    // Review of #632: a failed interface query is a C# exception at every way in, the bound boxer
    // a Kotlin lambda's argument goes through included, never a host abort. Slice 7 maps its
    // E_NOINTERFACE as CsWinRT does a failed cast: an InvalidCastException.
    [Fact]
    public void AnObjectWithoutTheInterface_FailsItsQueryAsAnException()
    {
        using var pantry = new Pantry(32);
        var pretender = new Pretender();

        AssertNoInterface(Assert.Throws<InvalidCastException>(() => pantry.CapacityOf(pretender)));
        Func<IBuffer, bool> check = pantry.Checker();
        AssertNoInterface(Assert.Throws<InvalidCastException>(() => check(pretender)));
        AssertNoInterface(
            Assert.Throws<InvalidCastException>(() => pantry.TotalCapacity([pretender])));

        Assert.True(check(new Tray(40)));
        Assert.Equal(40, pantry.CapacityOf(new Tray(40)));
    }

    // Review of #632, B: the legacy suspend route reads its owned arguments one after another, so a
    // failed query on the first still has to reach C# as an exception.
    [Fact]
    public async Task AnObjectWithoutTheInterface_FirstOfTwoSuspendArguments_FailsAsAnException()
    {
        using var pantry = new Pantry(32);

        AssertNoInterface(await Assert.ThrowsAsync<InvalidCastException>(
            async () => await pantry.CapacityOfBothAsync(new Pretender(), new Tray(40))));
        Assert.Equal(80, await pantry.CapacityOfBothAsync(new Tray(40), new Tray(40)));
    }

    // The same with the interface as the receiver, which is read ahead of the arguments.
    [Fact]
    public async Task AnObjectWithoutTheInterface_AsASuspendReceiver_FailsAsAnException()
    {
        AssertNoInterface(await Assert.ThrowsAsync<InvalidCastException>(
            async () => await new Pretender().CapacityWithAsync(new Tray(40))));
        Assert.Equal(80, await new Tray(40).CapacityWithAsync(new Tray(40)));
    }

    // E_NOINTERFACE, with the Kotlin side named, so the row cannot pass on a C#-side cast failure.
    private static void AssertNoInterface(InvalidCastException exception)
    {
        Assert.Equal(unchecked((int)0x80004002), exception.HResult);
        Assert.True(exception.Data.Contains("KotlinType"));
    }
#endif

    [Fact]
    public void ANullInterfaceArgument_IsRefusedBeforeItCrosses()
    {
        using var pantry = new Pantry(32);

        Assert.Throws<ArgumentNullException>(() => pantry.Echo(null!));
        Assert.Throws<ArgumentNullException>(() => pantry.Relabel(new Tray(4), null!));
    }
}
