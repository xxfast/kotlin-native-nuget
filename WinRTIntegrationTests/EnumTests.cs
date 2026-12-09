using TestWinRTLibrary;
using Windows.Media.Streaming.Adaptive;
using Windows.Security.Cryptography.Certificates;
using Windows.Storage.Streams;
using StorageFileAttributes = Windows.Storage.FileAttributes;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 7: a <c>kotlin-winrt</c> enum crosses as the CsWinRT enum at every position, a
/// cast of its raw value both ways. C# gets a real <see cref="ChainValidationResult"/> it can
/// switch on, never a wrapper.
/// </summary>
public class EnumTests
{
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
    public void Positions_SpellTheCsWinRTEnums()
    {
        Assert.Equal(typeof(ChainValidationResult), typeof(Checkup).GetProperty("Verdict")!.PropertyType);
        Assert.Equal(typeof(ChainValidationResult?), typeof(Checkup).GetProperty("Previous")!.PropertyType);
        Assert.Equal(typeof(StorageFileAttributes), typeof(Checkup).GetProperty("Attributes")!.PropertyType);
        Assert.Equal(typeof(ByteOrder), typeof(Checkup).GetMethod("ByteOrder")!.ReturnType);
    }

    [Fact]
    public void ANonDefaultValue_CrossesBothWays()
    {
        using var checkup = new Checkup(ChainValidationResult.Untrusted);

        Assert.Equal(ChainValidationResult.Untrusted, checkup.Verdict);
        Assert.Equal(ChainValidationResult.Revoked, checkup.Revoked());
        Assert.Equal((int)ChainValidationResult.Expired, checkup.RawOf(ChainValidationResult.Expired));

        checkup.Verdict = ChainValidationResult.Revoked;

        Assert.Equal(ChainValidationResult.Revoked, checkup.Verdict);
    }

    [Fact]
    public void AnotherNamespace_CrossesToo()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal(AdaptiveMediaSourceCreationStatus.ManifestParseFailure, checkup.Status(2));
    }

    [Fact]
    public void ARealWinRTRead_ReachesCSharp()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal(ByteOrder.BigEndian, checkup.ByteOrder(true));
        Assert.Equal(ByteOrder.LittleEndian, checkup.ByteOrder(false));
    }

    [Fact]
    public void Flags_KeepCombinedBits()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);
        StorageFileAttributes both = StorageFileAttributes.ReadOnly | StorageFileAttributes.Archive;

        Assert.Equal(both, checkup.Combine(StorageFileAttributes.ReadOnly, StorageFileAttributes.Archive));
        Assert.Equal(33L, checkup.BitsOf(both));

        checkup.Attributes = both | StorageFileAttributes.Temporary;

        Assert.Equal(both | StorageFileAttributes.Temporary, checkup.Attributes);
        Assert.Equal(both, checkup.Masks()[0]);
    }

    [Fact]
    public void AnUnknownRawValue_SurvivesBothWays()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal((ChainValidationResult)99, checkup.FromRaw(99));
        Assert.Equal(77, checkup.RawOf((ChainValidationResult)77));
        Assert.Equal(unchecked((long)0x80000000u), checkup.BitsOf((StorageFileAttributes)0x80000000u));
    }

    private const StorageFileAttributes High = (StorageFileAttributes)0x80000001u;

    [Fact]
    public void Flags_KeepBit31_ThroughAny()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal(High, Assert.IsType<StorageFileAttributes>(checkup.HighBoxed()));
        Assert.Equal(0x80000001L, checkup.BitsOfBoxed(High));
    }

    [Fact]
    public void Flags_KeepBit31_ThroughAList()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal([High], checkup.HighMasks());
        Assert.Equal(0x80000001L, checkup.BitsOfAll([High]));
    }

    [Fact]
    public async Task Flags_KeepBit31_ThroughAFlow()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal([High], await Collect(checkup.HighStream()));
        Assert.Equal(0x80000001L, await checkup.BitsOfStreamAsync(Async(High)));
    }

    [Fact]
    public void Nullable_CarriesNullAndAValue()
    {
        using var checkup = new Checkup(ChainValidationResult.Revoked);

        Assert.Null(checkup.Previous);
        checkup.Previous = ChainValidationResult.Untrusted;
        Assert.Equal(ChainValidationResult.Untrusted, checkup.Previous);
        checkup.Previous = null;
        Assert.Null(checkup.Previous);

        Assert.Equal(ChainValidationResult.Revoked, checkup.Maybe(true));
        Assert.Null(checkup.Maybe(false));
        Assert.True(checkup.IsPresent(ChainValidationResult.Success));
        Assert.False(checkup.IsPresent(null));
    }

    [Fact]
    public void Collections_CarryTheEnum()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal(
            [ChainValidationResult.Success, ChainValidationResult.Revoked, (ChainValidationResult)99],
            checkup.History());
        Assert.Equal(2, checkup.Count([ChainValidationResult.Revoked, ChainValidationResult.Untrusted, ChainValidationResult.Revoked]));
        Assert.Equal([ChainValidationResult.Untrusted, null], checkup.Maybes());
        Assert.Equal(1, checkup.CountPresent([ChainValidationResult.Revoked, null]));
        Assert.Contains(ChainValidationResult.Untrusted, checkup.Distinct());
        Assert.True(checkup.Contains(new HashSet<ChainValidationResult> { ChainValidationResult.Revoked }));
        Assert.Equal(ChainValidationResult.Revoked, checkup.ByName()["oreo"]);
        Assert.Equal(2, checkup.Tally()[ChainValidationResult.Untrusted]);
        Assert.Equal(
            "mylo",
            checkup.Lookup(new Dictionary<ChainValidationResult, string> { [ChainValidationResult.Revoked] = "mylo" }));
    }

    [Fact]
    public async Task Suspend_CarriesTheEnumBothWays()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal(ChainValidationResult.Revoked, await checkup.LaterAsync());
        Assert.Equal((int)ChainValidationResult.Expired, await checkup.JudgeAsync(ChainValidationResult.Expired));
    }

    [Fact]
    public async Task Flow_CarriesTheEnumBothWays()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal(
            [ChainValidationResult.Untrusted, ChainValidationResult.Revoked],
            await Collect(checkup.Stream()));
        Assert.Equal(
            2,
            await checkup.CountRevokedAsync(Async(ChainValidationResult.Revoked, ChainValidationResult.Success, ChainValidationResult.Revoked)));
    }

    [Fact]
    public void Result_CarriesTheEnum()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal(ChainValidationResult.Revoked, checkup.Attempt(true));
        Assert.True(checkup.TryAttempt(true, out ChainValidationResult value, out _));
        Assert.Equal(ChainValidationResult.Revoked, value);
        Assert.False(checkup.TryAttempt(false, out _, out Exception? failure));
        Assert.NotNull(failure);
    }

    [Fact]
    public void Any_CarriesTheEnumBothWays()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        object boxed = checkup.Boxed();

        Assert.Equal(ChainValidationResult.Revoked, Assert.IsType<ChainValidationResult>(boxed));
        Assert.Equal((int)ChainValidationResult.Expired, checkup.RawOfBoxed(ChainValidationResult.Expired));
    }

    [Fact]
    public void StateFlow_CarriesTheEnumBothWays()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);

        Assert.Equal(ChainValidationResult.Untrusted, checkup.State.Value);

        checkup.Held.Value = ChainValidationResult.Revoked;

        Assert.Equal(ChainValidationResult.Revoked, checkup.Held.Value);
        Assert.Equal(ChainValidationResult.Revoked, checkup.State.Value);
    }

    [Fact]
    public void AStoredListener_ReceivesTheEnum()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);
        ChainValidationResult? heard = null;
        checkup.Listener = value => heard = value;
        checkup.Held.Value = ChainValidationResult.Expired;

        checkup.Announce();

        Assert.Equal(ChainValidationResult.Expired, heard);
    }

    [Fact]
    public void Lambdas_CarryTheEnumBothWays()
    {
        using var checkup = new Checkup(ChainValidationResult.Success);
        ChainValidationResult? seen = null;

        checkup.Inspect(value => seen = value);

        Assert.Equal(ChainValidationResult.Revoked, seen);
        Assert.Equal((int)ChainValidationResult.Expired, checkup.Decide(() => ChainValidationResult.Expired));
        Assert.Equal((int)ChainValidationResult.Revoked, checkup.JudgeLater()(ChainValidationResult.Revoked));
    }
}
