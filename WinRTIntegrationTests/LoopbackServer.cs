using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;

namespace WinRTIntegrationTests;

/// <summary>
/// A loopback HTTP (or self-signed HTTPS) server for the issue #623 rows. Every request is
/// logged as <c>GET /path | X-Session: value</c> (or <c>| (no X-Session)</c>), so a row can assert
/// the header Kotlin's <c>HttpClient</c> sent without C# ever seeing it.
///
/// Every response carries <c>Cache-Control: no-store</c>, and every row uses its own path: the
/// WinRT HTTP cache otherwise answers a repeated open itself and the server never sees the
/// request (research memo, round 2b).
/// </summary>
internal sealed class LoopbackServer : IDisposable
{
    private const string Manifest =
        "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:0\n" +
        "#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n";

    private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
    private readonly X509Certificate2? _certificate;
    private readonly CancellationTokenSource _stop = new();
    private readonly List<string> _log = new();

    private static readonly TimeSpan StallBudget = TimeSpan.FromSeconds(20);

    private LoopbackServer(X509Certificate2? certificate)
    {
        _certificate = certificate;
        _listener.Start();
        _ = ServeAsync();
    }

    public static LoopbackServer Http() => new(null);

    public static LoopbackServer SelfSignedHttps() => new(SelfSigned());

    private string Scheme => _certificate is null ? "http" : "https";

    private int Port => ((IPEndPoint)_listener.LocalEndpoint).Port;

    /// <summary>A manifest URL under a fresh path, so no cache can answer it.</summary>
    public string ManifestUrl(string name) =>
        $"{Scheme}://127.0.0.1:{Port}/{name}-{Guid.NewGuid():N}/live.m3u8";

    /// <summary>
    /// A manifest URL the server never answers: it logs the request, then waits for the client to
    /// close the connection and logs <c>closed GET /stall-...</c>. A cancelled WinRT open shows up
    /// there.
    /// </summary>
    public string StallUrl(string name) =>
        $"{Scheme}://127.0.0.1:{Port}/stall-{name}-{Guid.NewGuid():N}/live.m3u8";

    public IReadOnlyList<string> Requests
    {
        get
        {
            lock (_log) return _log.ToList();
        }
    }

    /// <summary>Polls the log for a request whose line contains every one of <paramref name="parts"/>.</summary>
    public async Task<string?> WaitForAsync(TimeSpan budget, params string[] parts)
    {
        DateTime deadline = DateTime.UtcNow + budget;
        while (DateTime.UtcNow < deadline)
        {
            string? hit = Requests.FirstOrDefault(line => parts.All(line.Contains));
            if (hit is not null) return hit;
            await Task.Delay(50);
        }
        return null;
    }

    private async Task ServeAsync()
    {
        while (!_stop.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener.AcceptTcpClientAsync(_stop.Token);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (ObjectDisposedException)
            {
                return;
            }
            _ = Task.Run(() => AnswerAsync(client));
        }
    }

    private async Task AnswerAsync(TcpClient client)
    {
        using (client)
        {
            try
            {
                Stream stream = client.GetStream();
                if (_certificate is not null)
                {
                    var tls = new SslStream(stream);
                    await tls.AuthenticateAsServerAsync(_certificate);
                    stream = tls;
                }
                var buffer = new byte[16384];
                int read = await stream.ReadAsync(buffer);
                string[] lines = Encoding.ASCII.GetString(buffer, 0, read).Split("\r\n");
                string session = lines.FirstOrDefault(line =>
                    line.StartsWith("X-Session:", StringComparison.OrdinalIgnoreCase)) ?? "(no X-Session)";
                lock (_log) _log.Add($"{lines[0]} 
                if (lines[0].Contains("/stall-", StringComparison.Ordinal))
                {
                    await AwaitCloseAsync(stream, buffer, lines[0]);
                    return;
                }
| {session}");

                bool manifest = lines[0].Contains(".m3u8", StringComparison.Ordinal);
                byte[] body = manifest ? Encoding.ASCII.GetBytes(Manifest) : new byte[188 * 4];
                string type = manifest ? "application/vnd.apple.mpegurl" : "video/mp2t";
                string head =
                    $"HTTP/1.1 200 OK\r\nContent-Type: {type}\r\nContent-Length: {body.Length}\r\n" +
                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
                await stream.WriteAsync(Encoding.ASCII.GetBytes(head));
                await stream.WriteAsync(body);
                await stream.FlushAsync();
            }
            catch (IOException exception)
            {
                lock (_log) _log.Add($"server: {exception.GetType().Name} {exception.Message}");
            }
        }
    }

    /// <summary>Holds a stalled request open until the client closes it, then logs that.</summary>
    private async Task AwaitCloseAsync(Stream stream, byte[] buffer, string request)
    {
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(_stop.Token);
        budget.CancelAfter(StallBudget);
        try
        {
            while (await stream.ReadAsync(buffer, budget.Token) > 0)
            {
            }
            lock (_log) _log.Add($"closed {request}");
        }
        catch (IOException)
        {
            lock (_log) _log.Add($"closed {request}");
        }
        catch (OperationCanceledException)
        {
            lock (_log) _log.Add($"still open {request}");
        }
    }

    private static X509Certificate2 SelfSigned()
    {
        using RSA rsa = RSA.Create(2048);
        var request = new CertificateRequest(
            "CN=127.0.0.1", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        var names = new SubjectAlternativeNameBuilder();
        names.AddIpAddress(IPAddress.Loopback);
        request.CertificateExtensions.Add(names.Build());
        using X509Certificate2 created =
            request.CreateSelfSigned(DateTimeOffset.Now.AddDays(-1), DateTimeOffset.Now.AddDays(1));
        return X509CertificateLoader.LoadPkcs12(created.Export(X509ContentType.Pfx), null);
    }

    public void Dispose()
    {
        _stop.Cancel();
        _listener.Stop();
        _certificate?.Dispose();
        _stop.Dispose();
    }
}
