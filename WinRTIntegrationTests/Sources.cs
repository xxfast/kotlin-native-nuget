using Windows.Media.Core;

namespace WinRTIntegrationTests;

/// <summary>
/// C#-built WinRT objects for the rows. <c>MediaSource.CreateFromUri</c> needs no network and no
/// window: it only records the URI, so a source pointing at a closed port is a fine headless
/// object (the research memo's host9 created one the same way). Oreo's and Mylo's reels never
/// play; they only cross.
/// </summary>
internal static class Sources
{
    public static MediaSource Oreo() => MediaSource.CreateFromUri(new Uri("http://127.0.0.1:9/oreo.mp4"));

    public static MediaSource Mylo() => MediaSource.CreateFromUri(new Uri("http://127.0.0.1:9/mylo.mp4"));

    /// <summary>The compile-time type of an expression: a wrapper deriving from T would still compile.</summary>
    public static Type StaticType<T>(T _) => typeof(T);
}
