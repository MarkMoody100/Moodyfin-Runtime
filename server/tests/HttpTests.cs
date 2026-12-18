using System.Net;
using System.Text.Json;
using static Moodyfin.Tests.ApiFixture;

namespace Moodyfin.Tests;

[TestClass]
public sealed class HttpTests
{
    private static async Task<JsonElement> Body(HttpResponseMessage response, int status = 200)
    {
        Assert.AreEqual(status, (int)response.StatusCode);
        Assert.IsTrue(response.Headers.CacheControl?.Private);
        Assert.IsTrue(response.Headers.CacheControl?.NoStore);
        return JsonSerializer.Deserialize<JsonElement>(await response.Content.ReadAsStringAsync());
    }

    private static async Task Error(HttpResponseMessage response, int status, string code)
    {
        var error = await Body(response, status);
        Assert.AreEqual(code, error.GetProperty("code").GetString());
        Assert.IsFalse(string.IsNullOrWhiteSpace(error.GetProperty("message").GetString()));
        Assert.AreEqual(response.Headers.GetValues("X-Correlation-Id").Single(), error.GetProperty("correlationId").GetString());
        Assert.AreEqual(status == 503, error.GetProperty("retryable").GetBoolean());
    }

    [TestMethod]
    [DataRow("bootstrap", "anonymous", 401)]
    [DataRow("rows/jellyfin.latest", "anonymous", 401)]
    [DataRow("bootstrap", "unknown", 403)]
    [DataRow("bootstrap", "service", 403)]
    [DataRow(Settings, "service", 403)]
    [DataRow(Settings, "demoted", 403)]
    [DataRow(Settings, "viewer", 403)]
    public async Task OnlyCurrentAuthorizedHostUsersCanRead(string path, string actor, int expected)
    {
        using var api = new ApiFixture();
        Assert.AreEqual(expected, (int)(await api.Request(path, actor)).StatusCode);
    }

    [TestMethod]
    public async Task ViewersCannotMutateEvenWithAdminIdInQuery()
    {
        using var api = new ApiFixture();
        Assert.AreEqual(HttpStatusCode.Forbidden, (await api.Request($"{Settings}?userId={TestLibrary.Admin}", "viewer", Reverse)).StatusCode);
        Assert.AreEqual("r1", (await Body(await api.Request(Settings, "admin"))).GetProperty("revision").GetString());
    }

    [TestMethod]
    public async Task BootstrapUsesCurrentPolicyAndEffectiveLayoutWithoutQueryingTheCatalog()
    {
        using var api = new ApiFixture();
        var body = await Body(await api.Request("bootstrap"));
        Assert.AreEqual("test-server", body.GetProperty("serverId").GetString());
        Assert.AreEqual("policy1", body.GetProperty("policyRevision").GetString());
        Assert.AreEqual("1.0", body.GetProperty("contractMin").GetString());
        Assert.AreEqual("1.0", body.GetProperty("contractMax").GetString());
        var rows = body.GetProperty("rows");
        Assert.AreEqual(2, rows.GetArrayLength());
        Assert.AreEqual("continueWatching", rows[0].GetProperty("kind").GetString());
        Assert.AreEqual("horizontalCards", rows[1].GetProperty("kind").GetString());
        Assert.AreEqual("jellyfin.latest", rows[1].GetProperty("rowId").GetString());
        Assert.AreEqual(20, rows[1].GetProperty("pageSize").GetInt32());
        Assert.AreEqual(0, api.Catalog.Calls);
    }

    [TestMethod]
    public async Task PagesUseLiveScopeStableIdentityAndMilliseconds()
    {
        using var api = new ApiFixture();
        var body = await Body(await api.Request($"rows/jellyfin.continue?userId={TestLibrary.Admin}"));
        var cards = body.GetProperty("items");
        Assert.AreEqual(20, cards.GetArrayLength());
        var first = cards[0].GetProperty("ref");
        Assert.AreEqual("library", first.GetProperty("kind").GetString());
        Assert.AreEqual("Title 1", first.GetProperty("title").GetString());
        Assert.AreEqual("00000001000000000000000000000000", first.GetProperty("jellyfinId").GetString());
        Assert.AreEqual(95000, cards[0].GetProperty("progressMs").GetInt32());
        Assert.IsFalse(body.GetProperty("partial").GetBoolean());
        var cursor = body.GetProperty("nextCursor").GetString();
        var last = await Body(await api.Request("rows/jellyfin.continue?cursor=" + cursor));
        Assert.AreEqual("Title 21", last.GetProperty("items")[0].GetProperty("ref").GetProperty("title").GetString());
        Assert.IsFalse(last.TryGetProperty("nextCursor", out _));
        var latest = await Body(await api.Request("rows/jellyfin.latest?limit=1"));
        Assert.AreEqual(first.GetProperty("itemKey").GetString(), latest.GetProperty("items")[0].GetProperty("ref").GetProperty("itemKey").GetString());
        Assert.IsFalse(latest.GetProperty("items")[0].TryGetProperty("progressMs", out _));
        Assert.AreEqual(3, api.Catalog.Calls);
    }

    [TestMethod]
    [DataRow("rows/nope", 404, "not_found")]
    [DataRow("rows/jellyfin.latest?limit=0", 400, "invalid_limit")]
    [DataRow("rows/jellyfin.latest?limit=101", 400, "invalid_limit")]
    [DataRow("rows/jellyfin.latest?limit=a", 400, "invalid_limit")]
    [DataRow("rows/jellyfin.latest?cursor=", 400, "invalid_cursor")]
    [DataRow("rows/jellyfin.latest?cursor=not-valid", 400, "invalid_cursor")]
    public async Task InvalidRequestsNeverQueryTheCatalog(string path, int status, string code)
    {
        using var api = new ApiFixture();
        await Error(await api.Request(path), status, code);
        Assert.AreEqual(0, api.Catalog.Calls);
    }

    [TestMethod]
    [DataRow("user", 400, "invalid_cursor")]
    [DataRow("row", 400, "invalid_cursor")]
    [DataRow("changed", 400, "invalid_cursor")]
    [DataRow("time", 409, "cursor_expired")]
    [DataRow("policy", 409, "cursor_expired")]
    [DataRow("config", 409, "cursor_expired")]
    [DataRow("revoked", 409, "cursor_expired")]
    public async Task CursorsRejectMismatchedContexts(string change, int status, string code)
    {
        using var api = new ApiFixture();
        var page = await Body(await api.Request("rows/jellyfin.latest?limit=1"));
        var cursor = page.GetProperty("nextCursor").GetString()!;
        if (change == "policy") api.Catalog.Policy = "policy2";
        if (change == "time") api.Clock.Now = api.Clock.Now.AddMinutes(5);
        if (change == "changed") cursor = (cursor[0] == 'A' ? 'B' : 'A') + cursor[1..];
        if (change == "revoked") api.Catalog.Revoked = true;
        if (change == "config") await Body(await api.Request(Settings, "admin", Reverse));
        var row = change == "row" ? "continue" : "latest";
        await Error(await api.Request($"rows/jellyfin.{row}?cursor={cursor}", change == "user" ? "admin" : "viewer"), status, code);
    }

    [TestMethod]
    public async Task AtomicChangeAndReplaySurviveRestartAndLaterWrites()
    {
        using var api = new ApiFixture();
        var initial = await api.Request(Settings, "admin");
        Assert.AreEqual("\"r1\"", initial.Headers.ETag?.Tag);
        var response = await api.Request(Settings, "admin", Reverse);
        var changed = await Body(response);
        Assert.AreEqual("\"r2\"", response.Headers.ETag?.Tag);
        Assert.AreEqual("r2", changed.GetProperty("revision").GetString());
        Assert.AreEqual(0, changed.GetProperty("lockedKeys").GetArrayLength());
        api.Start();
        var home = await Body(await api.Request("bootstrap"));
        Assert.AreEqual("jellyfin.latest", home.GetProperty("rows")[0].GetProperty("rowId").GetString());
        Assert.AreEqual("r2", home.GetProperty("preferences").GetProperty("revision").GetString());
        await Error(await api.Request(Settings, "admin", Original), 409, "idempotency_conflict");
        await Error(await api.Request(Settings, "admin", Original, key: "second"), 412, "stale_revision");
        await Body(await api.Request(Settings, "admin", Original, "\"r2\"", "second"));
        var replay = await Body(await api.Request(Settings, "admin", Reverse));
        Assert.AreEqual(changed.GetRawText(), replay.GetRawText());
        Assert.AreEqual("\"r3\"", (await api.Request(Settings, "admin")).Headers.ETag?.Tag);
    }

    [TestMethod]
    [DataRow(false)]
    [DataRow(true)]
    public async Task DemotionAfterAdmissionDeniesBothNewWritesAndReceiptReplay(bool replay)
    {
        using var api = new ApiFixture();
        await Body(await api.Request(Settings, "admin", Reverse));
        var path = Path.Combine(api.Directory.FullName, "Moodyfin.json");
        var before = await File.ReadAllTextAsync(path);
        api.Catalog.DemoteAfterNextResolution = true;

        var response = replay
            ? await api.Request(Settings, "admin", Reverse)
            : await api.Request(Settings, "admin", Original, "\"r2\"", "second");

        await Error(response, 403, "forbidden");
        Assert.IsNull(response.Headers.ETag);
        Assert.AreEqual(before, await File.ReadAllTextAsync(path));
        var home = await Body(await api.Request("bootstrap"));
        Assert.AreEqual("r2", home.GetProperty("preferences").GetProperty("revision").GetString());
        Assert.AreEqual("jellyfin.latest", home.GetProperty("rows")[0].GetProperty("rowId").GetString());
    }

    [TestMethod]
    public async Task OnlyOneWriterWinsWithTheSameRevision()
    {
        using var api = new ApiFixture();
        var results = await Task.WhenAll(Enumerable.Range(0, 8).Select(i => api.Request(Settings, "admin", Reverse, key: $"writer{i}")));
        Assert.AreEqual(1, results.Count(r => r.StatusCode == HttpStatusCode.OK));
        Assert.AreEqual(7, results.Count(r => r.StatusCode == HttpStatusCode.PreconditionFailed));
    }

    [TestMethod]
    [DataRow(Reverse, null, "k")]
    [DataRow(Reverse, "r1", "k")]
    [DataRow(Reverse, "*", "k")]
    [DataRow(Reverse, "\"r1\"", null)]
    [DataRow("{", "\"r1\"", "k")]
    [DataRow("{}", "\"r1\"", "k")]
    [DataRow("""{"values":null}""", "\"r1\"", "k")]
    [DataRow("""{"values":{"rowOrder":["jellyfin.continue","jellyfin.continue"]}}""", "\"r1\"", "k")]
    [DataRow("""{"values":{"rowOrder":["jellyfin.continue","other"]}}""", "\"r1\"", "k")]
    [DataRow("""{"values":{"rowOrder":["jellyfin.continue","jellyfin.latest"],"other":true}}""", "\"r1\"", "k")]
    [DataRow("""{"revision":"r1","values":{"rowOrder":["jellyfin.continue","jellyfin.latest"]}}""", "\"r1\"", "k")]
    public async Task StrictPatchRejectsBadInputWithoutMutating(string json, string? tag, string? key)
    {
        using var api = new ApiFixture();
        Assert.AreEqual(HttpStatusCode.BadRequest, (await api.Request(Settings, "admin", json, tag, key)).StatusCode);
        Assert.AreEqual("\"r1\"", (await api.Request(Settings, "admin")).Headers.ETag?.Tag);
    }

    [TestMethod]
    public async Task UnknownSchemaFailsClosedWithoutOverwrite()
    {
        using var api = new ApiFixture();
        var path = Path.Combine(api.Directory.FullName, "Moodyfin.json");
        const string newer = """{"schema":2}""";
        await File.WriteAllTextAsync(path, newer);
        await Error(await api.Request(Settings, "admin", Reverse), 503, "settings_unavailable");
        Assert.AreEqual(newer, await File.ReadAllTextAsync(path));
    }
}
