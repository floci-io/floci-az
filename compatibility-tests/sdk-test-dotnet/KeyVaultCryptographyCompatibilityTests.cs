using System.Collections.Concurrent;
using System.Net;
using System.Text;
using Azure.Core;
using Azure.Core.Pipeline;
using Azure.Security.KeyVault.Keys;
using Azure.Security.KeyVault.Keys.Cryptography;

namespace FlociAz.Compatibility;

public sealed class KeyVaultCryptographyCompatibilityTests
{
    private static readonly Uri EmulatorEndpoint = new(
        Environment.GetEnvironmentVariable("FLOCI_AZ_ENDPOINT") ?? "http://localhost:4577");

    // The .NET SDK posts keys/{name}/{version}/wrapKey and .../unwrapKey in camelCase, where the
    // REST spec spells the segments in lowercase. Azure matches them in any case.
    [Test]
    [Timeout(60_000)]
    public async Task RemoteWrapAndUnwrapRoundTripWithRsaOaep256(CancellationToken cancellationToken)
    {
        var handler = new EmulatorHandler();
        using var httpClient = new HttpClient(handler);
        var client = CreateClient(httpClient);

        KeyVaultKey key = await client.CreateRsaKeyAsync(new CreateRsaKeyOptions("wrap-test"), cancellationToken);
        try
        {
            // The SDK wraps locally when it can read the public key. Refusing that GET with 403 makes
            // it fall back to the service, so the wrap request itself reaches the emulator.
            handler.ForbidKeyReads = true;
            CryptographyClient crypto = client.GetCryptographyClient(key.Name, key.Properties.Version);
            byte[] contentKey = Encoding.UTF8.GetBytes("0123456789abcdef0123456789abcdef");

            WrapResult wrapped = await crypto.WrapKeyAsync(KeyWrapAlgorithm.RsaOaep256, contentKey, cancellationToken);
            UnwrapResult unwrapped = await crypto.UnwrapKeyAsync(
                KeyWrapAlgorithm.RsaOaep256, wrapped.EncryptedKey, cancellationToken);

            await Assert.That(unwrapped.Key).IsEquivalentTo(contentKey);
            await Assert.That(wrapped.KeyId).IsEqualTo(key.Id.ToString());
            await Assert.That(unwrapped.KeyId).IsEqualTo(key.Id.ToString());
            await Assert.That(handler.Paths.Any(path => path.EndsWith("/wrapKey", StringComparison.Ordinal)))
                .IsTrue();
            await Assert.That(handler.Paths.Any(path => path.EndsWith("/unwrapKey", StringComparison.Ordinal)))
                .IsTrue();
        }
        finally
        {
            handler.ForbidKeyReads = false;
            await client.StartDeleteKeyAsync("wrap-test", cancellationToken);
            await client.PurgeDeletedKeyAsync("wrap-test", cancellationToken);
        }
    }

    private static KeyClient CreateClient(HttpClient httpClient)
    {
        // Host-style vault: GetCryptographyClient rebuilds the key URI from the vault's authority
        // alone, so a path-style vault (/{account}-keyvault) would lose its account segment.
        var vaultUri = new Uri($"https://kv{Guid.NewGuid():N}.vault.azure.net/");
        return new KeyClient(vaultUri, new FakeCredential(), new KeyClientOptions
        {
            DisableChallengeResourceVerification = true,
            Transport = new HttpClientTransport(httpClient)
        });
    }

    private sealed class FakeCredential : TokenCredential
    {
        public override AccessToken GetToken(
            TokenRequestContext requestContext, CancellationToken cancellationToken) =>
            new("fake-token-for-local-emulator", DateTimeOffset.UtcNow.AddHours(1));

        public override ValueTask<AccessToken> GetTokenAsync(
            TokenRequestContext requestContext, CancellationToken cancellationToken) =>
            ValueTask.FromResult(GetToken(requestContext, cancellationToken));
    }

    // Keeps HTTPS in the SDK pipeline for challenge authentication and switches to the emulator
    // scheme only at the transport. Also records every request path, and while ForbidKeyReads is
    // set answers GET keys/{name}/{version} with 403 to stop the SDK caching the key for local use.
    private sealed class EmulatorHandler() : DelegatingHandler(new HttpClientHandler())
    {
        public volatile bool ForbidKeyReads;

        public ConcurrentQueue<string> Paths { get; } = new();

        protected override HttpResponseMessage Send(
            HttpRequestMessage request, CancellationToken cancellationToken)
        {
            RewriteUri(request);
            Paths.Enqueue(request.RequestUri!.AbsolutePath);
            if (IsForbiddenKeyRead(request))
            {
                return Forbidden(request);
            }
            return base.Send(request, cancellationToken);
        }

        protected override Task<HttpResponseMessage> SendAsync(
            HttpRequestMessage request, CancellationToken cancellationToken)
        {
            RewriteUri(request);
            Paths.Enqueue(request.RequestUri!.AbsolutePath);
            if (IsForbiddenKeyRead(request))
            {
                return Task.FromResult(Forbidden(request));
            }
            return base.SendAsync(request, cancellationToken);
        }

        private bool IsForbiddenKeyRead(HttpRequestMessage request)
        {
            if (!ForbidKeyReads)
            {
                return false;
            }
            if (request.Method != HttpMethod.Get)
            {
                return false;
            }
            // keys/{name}/{version}
            string[] segments = request.RequestUri!.AbsolutePath.Trim('/').Split('/');
            return segments.Length == 3 && segments[0] == "keys";
        }

        private static HttpResponseMessage Forbidden(HttpRequestMessage request) =>
            new(HttpStatusCode.Forbidden)
            {
                RequestMessage = request,
                Content = new StringContent(
                    "{\"error\":{\"code\":\"Forbidden\",\"message\":\"Caller lacks keys/get.\"}}",
                    Encoding.UTF8, "application/json")
            };

        // Sends the request to the emulator but keeps {account}.vault.azure.net as the Host header,
        // which is how floci-az routes a host-style vault.
        private static void RewriteUri(HttpRequestMessage request)
        {
            request.Headers.Host = request.RequestUri!.Host;
            request.RequestUri = new UriBuilder(request.RequestUri!)
            {
                Scheme = EmulatorEndpoint.Scheme,
                Host = EmulatorEndpoint.Host,
                Port = EmulatorEndpoint.Port
            }.Uri;
        }
    }
}
