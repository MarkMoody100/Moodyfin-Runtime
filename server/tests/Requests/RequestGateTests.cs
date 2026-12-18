using System.Net;
using System.Text;
using System.Text.Json;

namespace Moodyfin.Tests.Requests;

[TestClass]
public sealed class RequestGateTests
{
    [TestMethod]
    [DataRow("requests")]
    [DataRow("requests/opaque")]
    [DataRow("actions")]
    public async Task HostAuthenticatesBeforeRejectingDisabledIntegration(string route)
    {
        using var api = new ApiFixture();
        foreach (var actor in new[] { "anonymous", "service", "unknown", "viewer", "admin" })
        {
            using var request = new HttpRequestMessage(route == "actions" ? HttpMethod.Post : HttpMethod.Get, route);
            request.Headers.Add("Test-Actor", actor);
            if (route == "actions")
            {
                request.Headers.Add("Idempotency-Key", "propose");
                request.Content = new StringContent("""{"type":"request.propose","targetKey":"opaque","parameters":{}}""", Encoding.UTF8, "application/json");
            }
            using var response = await api.Client.SendAsync(request);
            var expected = actor switch
            {
                "anonymous" => HttpStatusCode.Unauthorized,
                "service" or "unknown" => HttpStatusCode.Forbidden,
                _ => HttpStatusCode.ServiceUnavailable
            };
            Assert.AreEqual(expected, response.StatusCode);
            if (expected != HttpStatusCode.ServiceUnavailable) continue;
            Assert.IsTrue(response.Headers.CacheControl?.NoStore);
            Assert.IsTrue(response.Headers.CacheControl?.Private);
            var body = JsonSerializer.Deserialize<JsonElement>(await response.Content.ReadAsStringAsync());
            Assert.AreEqual("requests_disabled", body.GetProperty("code").GetString());
            Assert.IsFalse(body.GetProperty("retryable").GetBoolean());
            Assert.AreEqual(response.Headers.GetValues("X-Correlation-Id").Single(), body.GetProperty("correlationId").GetString());
        }
        Assert.AreEqual(0, api.Catalog.Calls);
    }
}
