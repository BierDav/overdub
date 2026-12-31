using System.Diagnostics;
using System.Security.Cryptography;

namespace Overdub.Clr;

public sealed record Reply(int Status, byte[] Body, string? Tag);

public static class Services
{
    private static readonly HttpClient Downloads = Client(true);
    private static readonly HttpClient Reports = Client(false);

    private static HttpClient Client(bool redirect) => new(new HttpClientHandler
    {
        AllowAutoRedirect = redirect,
        UseCookies = false
    }) { Timeout = TimeSpan.FromSeconds(60), MaxResponseContentBufferSize = 64 * 1024 * 1024 };

    public static void InBackground(int delay, Action work) => Task.Run(async () =>
    {
        if (delay > 0) await Task.Delay(delay);
        work();
    });

    public static string Digest(byte[] bytes) => Convert.ToHexStringLower(SHA256.HashData(bytes));

    public static Reply? Ask(string url, byte[]? body, string? tag)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.Scheme is not ("http" or "https"))
            return null;
        try
        {
            using var request = new HttpRequestMessage(body is null ? HttpMethod.Get : HttpMethod.Post, uri);
            if (System.Net.Http.Headers.EntityTagHeaderValue.TryParse(tag, out var etag))
                request.Headers.IfNoneMatch.Add(etag);
            if (body != null)
            {
                request.Content = new ByteArrayContent(body);
                request.Content.Headers.ContentType = new("text/plain") { CharSet = "utf-8" };
            }
            using var response = (body is null ? Downloads : Reports).SendAsync(request).GetAwaiter().GetResult();
            return new((int)response.StatusCode, response.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult(),
                response.Headers.ETag?.ToString());
        }
        catch (Exception e) when (e is HttpRequestException or OperationCanceledException or IOException)
        {
            return null;
        }
    }

    public static bool Verify(byte[] number, byte[] payload, byte[] signature, byte[] point)
    {
        if (point.Length != 65 || point[0] != 4) return false;
        try
        {
            using var key = ECDsa.Create(new ECParameters
            {
                Curve = ECCurve.NamedCurves.nistP256,
                Q = new ECPoint { X = point[1..33], Y = point[33..] }
            });
            using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            hash.AppendData(number);
            hash.AppendData(payload);
            return key.VerifyHash(hash.GetHashAndReset(), signature, DSASignatureFormat.Rfc3279DerSequence);
        }
        catch (CryptographicException) { return false; }
    }

    // DotKt exposes Kotlin Throwable as a wider type than System.Exception.
    public static string[] Places(object throwable) => throwable is not Exception exception
        ? []
        : new StackTrace(exception, false).GetFrames()
        .Select(frame => frame.GetMethod()).OfType<System.Reflection.MethodBase>()
        .Select(method => $"{method.DeclaringType?.FullName}.{method.Name}").ToArray();

    public static void OnCrash(Action<Exception> note) => AppDomain.CurrentDomain.UnhandledException += (_, e) =>
    {
        if (e.IsTerminating && e.ExceptionObject is Exception error) note(error);
    };
}

public sealed class Storage(string directory)
{
    public string Place(string name) => Path.Combine(directory, name);

    public byte[]? Read(string name)
    {
        try { return File.ReadAllBytes(Place(name)); }
        catch (FileNotFoundException) { return null; }
        catch (DirectoryNotFoundException) { return null; }
    }

    public bool Write(string name, byte[] bytes)
    {
        var temporary = Place(Path.GetRandomFileName());
        try
        {
            Directory.CreateDirectory(directory);
            File.WriteAllBytes(temporary, bytes);
            File.Move(temporary, Place(name), true);
            return true;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { return false; }
        finally { TryDelete(temporary); }
    }

    private static void TryDelete(string path)
    {
        try { File.Delete(path); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
    }

    public void Delete(string name) => TryDelete(Place(name));

    public string[] Names()
    {
        try { return Directory.GetFiles(directory).Select(path => Path.GetFileName(path)).ToArray(); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { return []; }
    }
}
