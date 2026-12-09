using TestWinRTLibrary;
using Windows.Media.Core;
using Windows.Media.Playback;

namespace WinRTIntegrationTests;

/// <summary>
/// Issue #623 end to end, over plain HTTP against a loopback server this class starts. Kotlin
/// builds <c>HttpBaseProtocolFilter</c> and <c>HttpClient</c> with a default <c>X-Session</c>
/// header (the credential stays in Kotlin), and C# gets the WinRT objects back as their projected
/// types. The server log is the proof that the header went out on Kotlin's client.
///
/// Oreo's session token is <c>oreo-secret</c>, Mylo's is <c>mylo-secret</c>.
/// </summary>
public class StudioHttpTests
{
    private static readonly TimeSpan Budget = TimeSpan.FromSeconds(8);

    // The sync half: Kotlin returns its configured client (a runtime-class return), C# sends
    // through it, and the server sees the header C# never set.
    [Fact]
    public async Task SessionClient_SendsKotlinsHeader()
    {
        using LoopbackServer server = LoopbackServer.Http();
        string url = server.ManifestUrl("oreo");

        using Windows.Web.Http.HttpClient client = Studio.SessionClient("X-Session", "oreo-secret");
        string manifest = await client.GetStringAsync(new Uri(url));

        Assert.StartsWith("#EXTM3U", manifest);
        Assert.NotNull(await server.WaitForAsync(Budget, "live.m3u8", "X-Session: oreo-secret"));
    }

    // The #623 headline: `using Clip clip = await Library.OpenAsync(url, "X-Session", token);
    // mediaPlayer.Source = clip.Source;`. The async route returns a Kotlin Clip (shipped); the
    // WinRT crossing is Clip.Source, a slice 4 property.
    [Fact]
    public async Task Open_ReturnsAClipWhoseSourceIsTheAdaptiveMediaSource()
    {
        using LoopbackServer server = LoopbackServer.Http();
        string url = server.ManifestUrl("mylo");

        using Clip clip = await Studio.OpenAsync(url, "X-Session", "mylo-secret");

        Assert.IsType<MediaSource>(clip.Source);
        Assert.Same(clip.Source, clip.Source);
        Assert.True(clip.IsOwnSource(clip.Source));
        Assert.NotNull(await server.WaitForAsync(Budget, "live.m3u8", "X-Session: mylo-secret"));
    }

    // Round 2b: once a MediaPlayer plays the source, the segment request also carries the
    // header, because it goes out on the same Kotlin-built client.
    [Fact]
    public async Task PlayingTheSource_FetchesTheSegmentWithKotlinsHeader()
    {
        using LoopbackServer server = LoopbackServer.Http();
        string url = server.ManifestUrl("mylo-segment");
        using Clip clip = await Studio.OpenAsync(url, "X-Session", "mylo-secret");

        using var player = new MediaPlayer { Source = clip.Source };
        string? segment = await server.WaitForAsync(Budget, "seg0.ts", "X-Session: mylo-secret");
        player.Source = null;

        Assert.True(
            segment is not null,
            "no seg0.ts request with the header; server saw:\n" + string.Join("\n", server.Requests));
    }

    // ADR-245 decision 14: disposing the Kotlin Clip never closes the source a player holds.
    [Fact]
    public async Task DisposingTheClip_LeavesThePlayersSourceUsable()
    {
        using LoopbackServer server = LoopbackServer.Http();
        Clip clip = await Studio.OpenAsync(server.ManifestUrl("oreo-dispose"), "X-Session", "oreo-secret");
        using var player = new MediaPlayer { Source = clip.Source };
        var source = (MediaSource)player.Source;

        clip.Dispose();

        Assert.Null(Record.Exception(() => source.State));
        player.Source = null;
    }

    [Fact(Skip =
        "compose-fluent/kotlin-winrt#31: HttpBaseProtocolFilter.ignorableServerCertificateErrors.add " +
        "fails with E_INVALIDARG in kotlin-winrt 0.1.0, so Kotlin cannot trust a self-signed " +
        "certificate. The crossing is not the blocker; issue #623 stays open until this row runs.")]
    public async Task OpenSelfSigned_SendsKotlinsHeaderOverHttps()
    {
        using LoopbackServer server = LoopbackServer.SelfSignedHttps();
        string url = server.ManifestUrl("oreo-https");

        using Clip clip = await Studio.OpenSelfSignedAsync(url, "X-Session", "oreo-secret");

        Assert.IsType<MediaSource>(clip.Source);
        Assert.NotNull(await server.WaitForAsync(Budget, "live.m3u8", "X-Session: oreo-secret"));
    }

    // Issue #623 itself (ADR-245 slice 5): Kotlin awaits `AdaptiveMediaSource.createFromUriAsync`
    // on its own `HttpClient` and the `MediaSource` comes back through `Task<MediaSource>` as the
    // projected type, with Kotlin's header on the wire.
    [Fact]
    public async Task OpenSource_AwaitsTheAdaptiveSourceOverKotlinsClient()
    {
        using LoopbackServer server = LoopbackServer.Http();
        string url = server.ManifestUrl("oreo-source");

        MediaSource source = await Studio.OpenSourceAsync(url, "X-Session", "oreo-secret");

        Assert.Equal(
            typeof(Task<MediaSource>),
            typeof(Studio).GetMethod("OpenSourceAsync")!.ReturnType);
        Assert.IsType<MediaSource>(source);
        Assert.Null(Record.Exception(() => source.State));
        Assert.NotNull(await server.WaitForAsync(Budget, "live.m3u8", "X-Session: oreo-secret"));
    }

    // Cancelling the C# token cancels the coroutine, which cancels the WinRT operation it awaits:
    // the server, which never answers a stalled manifest, sees the connection closed.
    [Fact]
    public async Task OpenSource_Cancelled_CancelsTheWinRTOperation()
    {
        using LoopbackServer server = LoopbackServer.Http();
        string url = server.StallUrl("mylo-cancel");
        using var cancellation = new CancellationTokenSource();

        Task<MediaSource> opening =
            Studio.OpenSourceAsync(url, "X-Session", "mylo-secret", cancellation.Token);
        Assert.NotNull(
            await server.WaitForAsync(Budget, "GET /stall-mylo-cancel", "X-Session: mylo-secret"));
        cancellation.Cancel();

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => opening);
        Assert.True(
            await server.WaitForAsync(Budget, "closed GET /stall-mylo-cancel") is not null,
            "the WinRT request stayed open after the C# token was cancelled; server saw:\n" +
            string.Join("\n", server.Requests));
    }
}
