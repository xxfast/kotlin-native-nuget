using System.Numerics;
using TestWinRTLibrary;
using Windows.Devices.Gpio;
using Windows.Foundation;
using Windows.Graphics;
using Windows.Graphics.DirectX;
using Windows.Graphics.DirectX.Direct3D11;
using Windows.Media;
using Windows.Media.Core;
using Windows.Media.Import;
using Windows.Networking.Sockets;
using Windows.UI.Input.Preview.Injection;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 8: a blittable <c>kotlin-winrt</c> struct crosses as the CsWinRT struct, its ABI
/// bytes both ways. Every value either side makes has no field at its default, so each field read
/// on the other side is that field, not a zero.
/// </summary>
public class StructTests
{
    private static readonly Point Spot = new(1.5f, 2.5f);

    private static async IAsyncEnumerable<T> Async<T>(params T[] values)
    {
        foreach (T value in values)
        {
            await Task.Yield();
            yield return value;
        }
    }

    private static async Task<List<T>> Collect<T>(IAsyncEnumerable<T> flow)
    {
        var items = new List<T>();
        await foreach (T item in flow) items.Add(item);
        return items;
    }

    [Fact]
    public void Positions_SpellTheCsWinRTStructs()
    {
        Assert.Equal(typeof(Point), typeof(Perch).GetProperty("Spot")!.PropertyType);
        Assert.Equal(typeof(SizeInt32), typeof(Perch).GetProperty("Window")!.PropertyType);
        Assert.Equal(typeof(MediaTimeRange?), typeof(Perch).GetProperty("LastNap")!.PropertyType);
        Assert.Equal(typeof(Vector3), typeof(Perch).GetMethod("Heading")!.ReturnType);
        Assert.Equal(typeof(Matrix4x4), typeof(Perch).GetMethod("Transform")!.ReturnType);
        Assert.Equal(typeof(Point), typeof(Sighting).GetProperty("At")!.PropertyType);
    }

    /// <summary>A struct with an <c>HSTRING</c>, a <c>DateTime</c> or an <c>IReference</c> field skips.</summary>
    [Fact]
    public void NonBlittableStructs_AreSkipped()
    {
        Assert.Null(typeof(Perch).GetMethod("SortBy"));
        Assert.Null(typeof(Perch).GetMethod("Usage"));
        Assert.Null(typeof(Perch).GetMethod("Progress"));
    }

    [Fact]
    public void AProperty_CarriesEveryFieldBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(Spot, perch.Spot);
        Assert.Equal(new SizeInt32(640, 480), perch.Window);

        perch.Spot = new Point(3.25f, -4.5f);
        perch.Window = new SizeInt32(800, 600);

        Assert.Equal(new Point(3.25f, -4.5f), perch.Spot);
        Assert.Equal("3.25,-4.5", perch.Describe(perch.Spot));
        Assert.Equal(new SizeInt32(800, 600), perch.Window);
    }

    [Fact]
    public void AParameterAndAReturn_CarryEveryField()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(307200, perch.Area(new SizeInt32(640, 480)));
        Assert.Equal(new SizeInt32(20, 21), perch.Grow(new SizeInt32(10, 20)));
        Assert.Equal(new Rect(1, 2, 3, 4), perch.Bounds());
        Assert.Equal(14f, perch.Perimeter(new Rect(1, 2, 3, 4)));
    }

    /// <summary>A Kotlin <c>Duration</c> is a WinRT <c>TimeSpan</c> is a C# <see cref="TimeSpan"/>.</summary>
    [Fact]
    public void TimeSpanFields_CrossBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(
            new MediaTimeRange(TimeSpan.FromMilliseconds(1500), TimeSpan.FromMilliseconds(2750)),
            perch.Nap());
        Assert.Equal(
            1750L,
            perch.NapLength(new MediaTimeRange(TimeSpan.FromMilliseconds(250), TimeSpan.FromSeconds(2))));
        Assert.Equal(
            new GpioChangeRecord(TimeSpan.FromMilliseconds(1234), GpioPinEdge.RisingEdge),
            perch.Edge());
    }

    [Fact]
    public void EnumFields_CrossBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(new TimedTextPoint(10.5, 20.25, TimedTextUnit.Percentage), perch.Caption());
        Assert.Equal("1.25/2.5/1", perch.CaptionText(new TimedTextPoint(1.25, 2.5, TimedTextUnit.Percentage)));
    }

    /// <summary>A flags enum, a nested struct and an 8-byte field after padding.</summary>
    [Fact]
    public void NestedStructsAndPadding_CrossBothWays()
    {
        using var perch = new Perch(Spot);
        var touch = new InjectedInputPointerInfo(
            7, (InjectedInputPointerOptions)0x11, new InjectedInputPoint(3, -4), 250, 9_000_000_000UL);
        var surface = new Direct3DSurfaceDescription(
            1920, 1080, (DirectXPixelFormat)87, new Direct3DMultisampleDescription(4, 2));

        Assert.Equal(touch, perch.Touch());
        Assert.Equal(
            "8/18/-5,6/251/9000000001",
            perch.TouchText(new InjectedInputPointerInfo(
                8, (InjectedInputPointerOptions)0x12, new InjectedInputPoint(-5, 6), 251, 9_000_000_001UL)));
        Assert.Equal(surface, perch.Surface());
        Assert.Equal(
            "1280x720/28/8:1",
            perch.SurfaceText(new Direct3DSurfaceDescription(
                1280, 720, (DirectXPixelFormat)28, new Direct3DMultisampleDescription(8, 1))));
    }

    /// <summary><c>b1</c> fields are one byte on both sides.</summary>
    [Fact]
    public void BooleanFields_CrossBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(new BandwidthStatistics(1, 2, 3, 4, true, false), perch.Bandwidth());
        Assert.Equal(
            "5/6/7/8/false/true",
            perch.BandwidthText(new BandwidthStatistics(5, 6, 7, 8, false, true)));
    }

    /// <summary>CsWinRT spells the <c>Windows.Foundation.Numerics</c> structs as <c>System.Numerics</c>.</summary>
    [Fact]
    public void MappedNumerics_CrossBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(new Vector3(1, 2, 3), perch.Heading());
        Assert.Equal("4.0,5.0,6.0", perch.HeadingText(new Vector3(4, 5, 6)));
        Assert.Equal(new Matrix4x4(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16), perch.Transform());
        // Kotlin reads each field by name, so a transposed matrix (`M12` for `M21`) shows.
        Assert.Equal(
            "1.0,2.0,3.0,4.0,5.0,6.0,7.0,8.0,9.0,10.0,11.0,12.0,13.0,14.0,15.0,16.0",
            perch.MatrixText(new Matrix4x4(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)));
    }

    /// <summary>
    /// The other mapped numerics, every field distinct: Kotlin builds each from literals and C#
    /// compares by field, and C# sends each and Kotlin reads its fields back by name.
    /// </summary>
    [Fact]
    public void MappedNumerics_EveryFieldByName()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(new Matrix3x2(1, 2, 3, 4, 5, 6), perch.Skew());
        Assert.Equal("7.0,8.0,9.0,10.0,11.0,12.0", perch.SkewText(new Matrix3x2(7, 8, 9, 10, 11, 12)));
        Assert.Equal(new Plane(new Vector3(1, 2, 3), 4), perch.Ground());
        Assert.Equal("5.0,6.0,7.0,8.0", perch.GroundText(new Plane(5, 6, 7, 8)));
        Assert.Equal(new Quaternion(1, 2, 3, 4), perch.Turn());
        Assert.Equal("5.0,6.0,7.0,8.0", perch.TurnText(new Quaternion(5, 6, 7, 8)));
        Assert.Equal(new Vector2(1, 2), perch.Flat());
        Assert.Equal("3.0,4.0", perch.FlatText(new Vector2(3, 4)));
        Assert.Equal(new Vector4(1, 2, 3, 4), perch.Wide());
        Assert.Equal("5.0,6.0,7.0,8.0", perch.WideText(new Vector4(5, 6, 7, 8)));
    }

    /// <summary>Kotlin spells <c>windows.media.`import`</c> with a keyword segment.</summary>
    [Fact]
    public void AStructInAKeywordPackage_CrossesBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(new PhotoImportProgress(3, 9, 4096, 8192, 0.5), perch.ImportProgress());
        Assert.Equal("1/2/3/4/0.25", perch.ImportText(new PhotoImportProgress(1, 2, 3, 4, 0.25)));
    }

    [Fact]
    public void Nullable_CarriesNullAndAValue()
    {
        using var perch = new Perch(Spot);
        var nap = new MediaTimeRange(TimeSpan.FromMilliseconds(10), TimeSpan.FromMilliseconds(20));

        Assert.Null(perch.LastNap);
        perch.LastNap = nap;
        Assert.Equal(nap, perch.LastNap);
        perch.LastNap = null;
        Assert.Null(perch.LastNap);

        Assert.Equal(Spot, perch.MaybeSpot(true));
        Assert.Null(perch.MaybeSpot(false));
        Assert.True(perch.IsPresent(new Point(1, 1)));
        Assert.False(perch.IsPresent(null));
    }

    [Fact]
    public void Collections_CarryTheStruct()
    {
        using var perch = new Perch(Spot);

        Assert.Equal([new SizeInt32(1, 2), new SizeInt32(3, 4)], perch.Sizes());
        Assert.Equal(14, perch.TotalArea([new SizeInt32(1, 2), new SizeInt32(3, 4)]));
        Assert.Equal([new SizeInt32(7, 8), null], perch.Maybes());
        Assert.Equal(1, perch.CountPresent([new SizeInt32(1, 1), null]));
        Assert.Equal(new SizeInt32(11, 12), perch.Named()["oreo"]);
        Assert.Equal(
            "mylo",
            perch.Lookup(new Dictionary<SizeInt32, string> { [new SizeInt32(640, 480)] = "mylo" }));
    }

    /// <summary>Equal structs are one set element on both sides: both compare by value.</summary>
    [Fact]
    public void ASet_DeduplicatesOnBothSides()
    {
        using var perch = new Perch(Spot);

        IReadOnlySet<SizeInt32> distinct = perch.DistinctSizes();

        Assert.Equal(2, distinct.Count);
        Assert.Contains(new SizeInt32(1, 2), distinct);
        Assert.Contains(new SizeInt32(5, 6), distinct);
        Assert.Equal(2, perch.CountDistinct(new HashSet<SizeInt32> { new(1, 2), new(1, 2), new(3, 3) }));
        Assert.True(perch.ContainsWindow(new HashSet<SizeInt32> { new(640, 480) }));
    }

    [Fact]
    public async Task Suspend_CarriesTheStructBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(new SizeInt32(13, 14), await perch.LaterAsync());
        Assert.Equal(12, await perch.AreaLaterAsync(new SizeInt32(3, 4)));
    }

    [Fact]
    public async Task Flow_CarriesTheStructBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal([new SizeInt32(15, 16), new SizeInt32(17, 18)], await Collect(perch.Stream()));
        Assert.Equal(14, await perch.TotalOfAsync(Async(new SizeInt32(1, 2), new SizeInt32(3, 4))));
    }

    [Fact]
    public void Result_CarriesTheStruct()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(new SizeInt32(19, 20), perch.Attempt(true));
        Assert.True(perch.TryAttempt(true, out SizeInt32 value, out _));
        Assert.Equal(new SizeInt32(19, 20), value);
        Assert.False(perch.TryAttempt(false, out _, out Exception? failure));
        Assert.NotNull(failure);
    }

    [Fact]
    public void Any_CarriesTheStructBothWays()
    {
        using var perch = new Perch(Spot);

        object boxed = perch.Boxed();

        Assert.Equal(new SizeInt32(21, 22), Assert.IsType<SizeInt32>(boxed));
        Assert.Equal(30, perch.AreaOfBoxed(new SizeInt32(5, 6)));
    }

    [Fact]
    public void Lambdas_CarryTheStructBothWays()
    {
        using var perch = new Perch(Spot);
        SizeInt32? seen = null;

        perch.Inspect(value => seen = value);

        Assert.Equal(new SizeInt32(23, 24), seen);
        Assert.Equal(6, perch.Measure(() => new SizeInt32(2, 3)));
        Assert.Equal(20, perch.Measurer()(new SizeInt32(4, 5)));
    }

    [Fact]
    public void StateFlow_CarriesTheStructBothWays()
    {
        using var perch = new Perch(Spot);

        Assert.Equal(new SizeInt32(25, 26), perch.State.Value);

        perch.Held.Value = new SizeInt32(27, 28);

        Assert.Equal(new SizeInt32(27, 28), perch.Held.Value);
        Assert.Equal(new SizeInt32(27, 28), perch.State.Value);
    }

    [Fact]
    public void AStoredListener_ReceivesTheStruct()
    {
        using var perch = new Perch(Spot);
        SizeInt32? heard = null;
        perch.Listener = value => heard = value;
        perch.Held.Value = new SizeInt32(29, 30);

        perch.Announce();

        Assert.Equal(new SizeInt32(29, 30), heard);
    }

    [Fact]
    public void AnExtensionReceiver_CarriesTheStructBothWays()
    {
        // 0.25 keeps the sum exact at the receiver's precision, so a change to its low byte shows.
        Assert.Equal(new Point(1.75f, -2.25f), new Point(1.5f, -2.25f).Offset(0.25f));
    }

    [Fact]
    public void AnExtensionPropertyReceiver_CarriesTheStruct()
    {
        Assert.Equal(1.5f, new Point(1.5f, -2.25f).Horizontal);
        Assert.True(((Point?)new Point(1.5f, -2.25f)).HasLocation);
        Assert.False(((Point?)null).HasLocation);
    }

    [Fact]
    public void ADataClassComponent_CarriesTheStruct()
    {
        using var sighting = new Sighting(new Point(5.5f, 6.5f), "Mylo");

        Assert.Equal(new Point(5.5f, 6.5f), sighting.At);
        Assert.Equal("Mylo", sighting.Name);
    }

    /// <summary>
    /// <c>Copy</c> keeps its struct parameter: omitted it keeps the component, given it replaces it.
    /// </summary>
    [Fact]
    public void ADataClassCopy_TakesOrKeepsTheStruct()
    {
        using var sighting = new Sighting(new Point(5.5f, 6.5f), "Mylo");
        using var kept = sighting.Copy(name: "Oreo");
        using var moved = sighting.Copy(at: new Point(7.5f, 8.5f));

        Assert.Equal(new Point(5.5f, 6.5f), kept.At);
        Assert.Equal("Oreo", kept.Name);
        Assert.Equal(new Point(7.5f, 8.5f), moved.At);
        Assert.Equal("Mylo", moved.Name);
    }

    /// <summary>A defaulted struct parameter: omitted it is Kotlin's default, given it crosses.</summary>
    [Fact]
    public void ADefaultedStruct_IsOmittedOrGiven()
    {
        using var perch = new Perch(Spot);

        Assert.Equal("here@1.0,2.0", perch.Place());
        Assert.Equal("there@5.5,6.5", perch.Place(new Point(5.5f, 6.5f), "there"));
        Assert.Equal("3.0,4.0", perch.MaybePlace());
        Assert.Equal("5.5,6.5", perch.MaybePlace(new Point(5.5f, 6.5f)));
        Assert.Equal("none", perch.MaybePlace(null));
    }
}
