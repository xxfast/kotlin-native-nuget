using TestWinRTLibrary;
using Windows.Foundation;

namespace WinRTIntegrationTests;

/// <summary>
/// #635 review 12: a delegate binds wherever a plain lambda does: on an enum's members, as a value
/// class member's result, as an input of a <c>suspend</c> or <c>Flow</c> member, and at every slot
/// of a Kotlin interface C# implements. Mylo keeps each handler he is handed and rings it after
/// the call that handed it over has returned, which only a handle Kotlin owns survives.
/// </summary>
public class DelegatePositionTests
{
    private static void DropTemporaries()
    {
        GC.Collect();
        GC.WaitForPendingFinalizers();
        GC.Collect();
    }

    [Fact]
    public void AnEnumMember_KeepsTheHandlerPastTheCall()
    {
        Rounds.Clear();
        int rings = 0;

        Shift.Night.Keep(() => rings++);
        DropTemporaries();

        Assert.True(Rounds.Fire());
        Assert.True(Rounds.Fire());
        Assert.Equal(2, rings);
        Rounds.Clear();
    }

    [Fact]
    public void AnEnumMemberAndAValueClassMember_HandOutKotlinHandlers()
    {
        Rounds.Clear();

        DeferralCompletedHandler night = Shift.Night.Made();
        DeferralCompletedHandler stride = new Stride(5).Made();
        night();
        stride();

        Assert.Equal(7, Rounds.Rung);
        Rounds.Clear();
    }

    [Fact]
    public async Task ASuspendMember_KeepsTheHandlerAfterItsTaskCompleted()
    {
        Rounds.Clear();
        int rings = 0;

        Assert.Equal(1, await Rounds.KeepLaterAsync(() => rings++));
        DropTemporaries();

        Assert.True(Rounds.Fire());
        Assert.Equal(1, rings);
        Rounds.Clear();
    }

    [Fact]
    public async Task AFlowMember_KeepsTheHandlerAfterTheCollectionEnded()
    {
        Rounds.Clear();
        int rings = 0;
        var seen = new List<int>();

        await foreach (int value in Rounds.Watch(() => rings++)) seen.Add(value);
        DropTemporaries();

        Assert.Equal(new[] { 1 }, seen);
        Assert.True(Rounds.Fire());
        Assert.Equal(1, rings);
        Rounds.Clear();
    }

    private sealed class Yard : IKennel
    {
        public DeferralCompletedHandler? Kept;
        public int Makes;

        public DeferralCompletedHandler? OnFed { get; set; }

        public void Ring(DeferralCompletedHandler handler)
        {
            Kept = handler;
            handler();
        }

        public DeferralCompletedHandler Made() => () => Makes++;

        public void Dispose()
        {
        }
    }

    [Fact]
    public void ACSharpKennel_CrossesAHandlerAtEverySlot()
    {
        Rounds.Clear();
        var yard = new Yard();

        Assert.True(Rounds.Walk(yard));

        Assert.Equal(1, yard.Makes);
        Assert.Equal(110, Rounds.Rung);
        Assert.Null(yard.OnFed);

        // The Kotlin handler C# kept still rings after the walk returned.
        DropTemporaries();
        yard.Kept!();
        Assert.Equal(210, Rounds.Rung);
        Rounds.Clear();
    }
}
