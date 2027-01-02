using System.Reflection;
using TestWinRTLibrary;
using Windows.Media.Core;
using Windows.Storage.Streams;

namespace WinRTIntegrationTests;

/// <summary>
/// ADR-245 slice 4: a <c>kotlin-winrt</c> runtime class crosses as its CsWinRT projected type, the
/// same COM object, at constructor, property, parameter, return and receiver positions, nullable
/// included. Issue #623's target DX is <c>class Clip(val source: MediaSource)</c> with no
/// annotation, so C# reads <c>clip.Source</c> as a real <see cref="MediaSource"/>.
///
/// Oreo (black, white in the middle) gets the C#-built reels; Kotlin builds the premiere.
/// </summary>
public class ClipPositionTests
{
    private static readonly NullabilityInfoContext Nullability = new();

    [Fact]
    public void Positions_SpellTheProjectedTypes_NotAWrapperOrAPointer()
    {
        Assert.Equal(typeof(MediaSource), typeof(Clip).GetProperty(nameof(Clip.Source))!.PropertyType);
        Assert.Equal(typeof(InMemoryRandomAccessStream), typeof(Clip).GetProperty(nameof(Clip.Thumbnail))!.PropertyType);
        Assert.Equal(typeof(MediaSource), typeof(Clip).GetMethod(nameof(Clip.Trailer))!.ReturnType);
        Assert.Equal(typeof(MediaSource), typeof(Clip).GetMethod(nameof(Clip.Echo))!.GetParameters().Single().ParameterType);
        Assert.Equal(typeof(MediaSource), typeof(Clip).GetConstructors().Single().GetParameters().Single().ParameterType);

        PropertyInfo understudy = typeof(Clip).GetProperty(nameof(Clip.Understudy))!;
        Assert.Equal(NullabilityState.Nullable, Nullability.Create(understudy).ReadState);
        Assert.Equal(NullabilityState.Nullable, Nullability.Create(understudy).WriteState);
        PropertyInfo source = typeof(Clip).GetProperty(nameof(Clip.Source))!;
        Assert.Equal(NullabilityState.NotNull, Nullability.Create(source).ReadState);
        Assert.False(source.CanWrite);
        Assert.True(typeof(Clip).GetProperty(nameof(Clip.Thumbnail))!.CanWrite);
    }

    // C# object in, the same object out: the constructor, the property and a method that returns
    // its argument all hand back Oreo's very reel, not a fresh RCW over the same pointer.
    [Fact]
    public void CSharpBuiltSource_CrossesInAndComesBackAsTheSameObject()
    {
        MediaSource oreo = Sources.Oreo();
        using var clip = new Clip(oreo);

        Assert.Same(oreo, clip.Source);
        Assert.Same(oreo, clip.Echo(oreo));
        Assert.Equal(typeof(MediaSource), Sources.StaticType(clip.Source));
    }

    // Kotlin-built object out, back in, and Kotlin sees its own instance (ADR-245 decision 4,
    // host10: the typed wrap returns Kotlin's original object).
    [Fact]
    public void KotlinBuiltSource_GoesOutComesBackAndKotlinSeesItsOwn()
    {
        using Clip clip = Studio.Premiere("http://127.0.0.1:9/premiere.mp4");

        MediaSource premiere = clip.Source;
        Assert.IsType<MediaSource>(premiere);
        Assert.Same(premiere, clip.Source);
        Assert.True(clip.IsOwnSource(premiere));
        Assert.Same(premiere, clip.Echo(premiere));
        Assert.False(clip.IsOwnSource(Sources.Mylo()));
    }

    [Fact]
    public void RuntimeClassResult_IsTheProjectedType()
    {
        using var clip = new Clip(Sources.Oreo());

        MediaSource trailer = clip.Trailer();

        Assert.IsType<MediaSource>(trailer);
        Assert.NotSame(clip.Source, trailer);
    }

    [Fact]
    public void RuntimeClassParameter_IsUsableByKotlin()
    {
        MediaSource mylo = Sources.Mylo();
        using var clip = new Clip(Sources.Oreo());

        Assert.Equal("/mylo.mp4", clip.PathOf(mylo));
    }

    // A `var` runtime-class property: Kotlin built the first thumbnail, C# swaps in its own and
    // reads back the same stream. Kotlin reads the size C# set on it, so it holds C#'s stream.
    [Fact]
    public void VarProperty_ReadsKotlinsAndTakesCSharps()
    {
        using var clip = new Clip(Sources.Oreo());

        Assert.IsType<InMemoryRandomAccessStream>(clip.Thumbnail);
        Assert.Equal(0, clip.ThumbnailSize());
        var mylosThumbnail = new InMemoryRandomAccessStream { Size = 42 };
        clip.Thumbnail = mylosThumbnail;
        Assert.Same(mylosThumbnail, clip.Thumbnail);
        Assert.Equal(42, clip.ThumbnailSize());
        mylosThumbnail.Size = 7;
        Assert.Equal(7, clip.ThumbnailSize());
    }

    // Null both ways: a nullable property set to null reads back null on the property and on the
    // nullable method result; set to a source, both read back that same source.
    [Fact]
    public void NullablePositions_CarryNullAndAValueBothWays()
    {
        MediaSource mylo = Sources.Mylo();
        using var clip = new Clip(Sources.Oreo());

        Assert.Null(clip.Understudy);
        Assert.Null(clip.UnderstudyOrNull());

        clip.Understudy = mylo;
        Assert.Same(mylo, clip.Understudy);
        Assert.Same(mylo, clip.UnderstudyOrNull());

        clip.Understudy = null;
        Assert.Null(clip.Understudy);
        Assert.Null(clip.UnderstudyOrNull());
    }

    // `NugetWinRT.Give` throws before anything crosses (ADR-245 decision 4), so `null!` never
    // reaches a non-null Kotlin pointer parameter.
    [Fact]
    public void NullIntoANonNullPosition_ThrowsArgumentNullException()
    {
        using var clip = new Clip(Sources.Oreo());

        Assert.Throws<ArgumentNullException>(() => new Clip(null!));
        Assert.Throws<ArgumentNullException>(() => clip.PathOf(null!));
        Assert.Throws<ArgumentNullException>(() => clip.Echo(null!));
        Assert.Throws<ArgumentNullException>(() => clip.Thumbnail = null!);
        Assert.Throws<ArgumentNullException>(() => clip.Retitle(null!, "Oreo"));
        Assert.Throws<ArgumentNullException>(() => clip.HostOf(null!));
    }

    // The throwing sibling: `title` is refused after `candidate` was already given. The call
    // still throws ArgumentNullException (not a masking error from the cleanup), and the clip is
    // usable afterwards. WinRTLeakTests counts the reference.
    [Fact]
    public void ThrowingSiblingArgument_ThrowsCleanlyAfterTheRuntimeClassArgument()
    {
        MediaSource mylo = Sources.Mylo();
        using var clip = new Clip(Sources.Oreo());

        ArgumentNullException thrown = Assert.Throws<ArgumentNullException>(() => clip.Retitle(mylo, null!));
        Assert.Equal("title", thrown.ParamName);
        Assert.StartsWith("Mylo", clip.Retitle(mylo, "Mylo"));
    }

    [Fact]
    public void TwoRuntimeClassArguments_BothReachKotlin()
    {
        MediaSource oreo = Sources.Oreo();
        using var clip = new Clip(oreo);

        Assert.True(clip.IsSamePair(oreo, oreo));
        Assert.False(clip.IsSamePair(oreo, Sources.Mylo()));
    }

    // A runtime-class receiver: Kotlin's `fun MediaSource.describe()` is a C# extension method.
    [Fact]
    public void RuntimeClassReceiver_IsAnExtensionMethod()
    {
        MediaSource oreo = Sources.Oreo();

        Assert.Equal("reel at /oreo.mp4", oreo.Describe());
        MethodInfo describe =
            typeof(MediaSourceExtensions).GetMethod(nameof(MediaSourceExtensions.Describe))!;
        Assert.Equal(typeof(MediaSource), describe.GetParameters().Single().ParameterType);
    }

    // ADR-245 decision 14: each side owns its own reference. Disposing the Kotlin Clip releases
    // Kotlin's hold on the source; it never closes the shared object, so C# can still use it.
    [Fact]
    public void DisposingTheClip_NeverClosesTheSharedSource()
    {
        MediaSource oreo = Sources.Oreo();
        var clip = new Clip(oreo);
        MediaSource source = clip.Source;

        clip.Dispose();

        Assert.NotEqual(MediaSourceState.Closed, source.State);
        Assert.Same(oreo, source);
    }

    // A value class over a runtime class (ADR-235): a record struct over the projected type,
    // crossing as the source's own pointer as a result, an argument and a receiver.
    [Fact]
    public void ValueClassOverARuntimeClass_IsAStructOverTheSameObject()
    {
        MediaSource oreo = Sources.Oreo();
        using var clip = new Clip(oreo);

        Reel reel = clip.Reel();

        Assert.Equal(typeof(MediaSource), typeof(Reel).GetProperty(nameof(Reel.Source))!.PropertyType);
        Assert.Same(oreo, reel.Source);
        Assert.True(clip.IsOwnReel(reel));
        Assert.True(clip.IsOwnReel(new Reel(oreo)));
        Assert.Equal("/oreo.mp4", reel.Path());
        Reel recut = reel.Recut(Sources.Mylo());
        Assert.NotSame(oreo, recut.Source);
        Assert.Equal("/mylo.mp4", recut.Path());
        Assert.False(clip.IsOwnReel(recut));
        // A default struct has no source, and is refused before anything crosses.
        ArgumentException refused = Assert.Throws<ArgumentException>(() => clip.IsOwnReel(default));
        Assert.Contains("default(Reel) carries no Source", refused.Message);
    }

    // No WinRT type in its signature, so this member is on every producer and needs no gate.
    [Fact]
    public void PlainMember_StillBinds()
    {
        using var clip = new Clip(Sources.Oreo());

        Assert.Equal("Oreo and Mylo", clip.Title);
    }
}
