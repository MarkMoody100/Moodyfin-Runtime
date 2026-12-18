using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Moodyfin.Application;
using Moodyfin.Application.Requests;
using Moodyfin.Plugin.Requests;

namespace Moodyfin.Tests.Requests;

[TestClass]
public sealed class RequestWorkflowTests
{
    [TestMethod]
    public async Task MovieProposalRequiresConfirmationAndExactlyOneWriteAcrossParallelScopes()
    {
        using var api = new RequestsHost();
        var proposal = await api.Propose();
        Assert.AreEqual("proposed", proposal.GetProperty("outcome").GetString());
        Assert.IsTrue(proposal.GetProperty("approvalRequired").GetBoolean());
        var id = ProposalId(proposal);
        Assert.AreEqual(id, ProposalId(await api.Propose()));
        Assert.AreEqual(0, api.Writes.Count);
        await api.Submit(id, confirmed: false, status: 422);
        Assert.AreEqual(0, api.Writes.Count);
        var results = await Task.WhenAll(Enumerable.Range(0, 8).Select(_ => api.Submit(id)));
        var requestId = results[0].GetProperty("requestId").GetString();
        Assert.IsTrue(results.All(r => r.GetProperty("requestId").GetString() == requestId));
        Assert.AreEqual(1, api.Writes.Count);
        Assert.AreEqual(41, api.Writes.Single().Actor.UserId);
        Assert.IsTrue(api.Writes.Single().Scope.Seasons.IsEmpty);
        api.Remaining = 0;
        Assert.AreEqual(requestId, (await api.Submit(id)).GetProperty("requestId").GetString());
        Assert.AreEqual("pendingApproval", (await api.Get($"requests/{requestId}")).GetProperty("state").GetString());
        await api.Submit(id, key: "second", status: 409);
        await api.Submit(id, key: "proposal", status: 409);
        Assert.AreEqual(1, api.Writes.Count);
    }

    [TestMethod]
    public async Task SeasonsAreImmutableCanonicalAndScopedToTheProposal()
    {
        using var api = new RequestsHost();
        var proposal = await api.Propose("series", """{"seasons":[2,0]}""");
        var id = ProposalId(proposal);
        Assert.AreEqual(id, ProposalId(await api.Propose("series", """{"seasons":[0,2]}""")));
        await api.Propose("series", """{"seasons":[3]}""", status: 409);
        await api.Submit(id, target: "movie", status: 409);
        await api.Submit(id, actor: "admin", target: "series", status: 404);
        Assert.AreEqual(0, api.Writes.Count);
        await api.Submit(id, target: "series");
        Assert.IsTrue(api.Writes.Single().Scope.Seasons.SequenceEqual([0, 2]));
        var history = (await api.Get("requests")).GetProperty("items")[0];
        Assert.AreEqual("[0,2]", history.GetProperty("seasons").GetRawText());
        var item = history.GetProperty("item");
        Assert.AreEqual("external", item.GetProperty("kind").GetString());
        Assert.AreEqual("series", item.GetProperty("mediaType").GetString());
        Assert.IsFalse(item.TryGetProperty("jellyfinId", out _));
        Assert.AreEqual(0, history.GetProperty("allowedActions").GetArrayLength());
    }

    [TestMethod]
    [DataRow("movie", "{\"seasons\":[1]}")]
    [DataRow("series", "{}")]
    [DataRow("series", "{\"seasons\":[]}")]
    [DataRow("series", "{\"seasons\":[1,1]}")]
    [DataRow("series", "{\"seasons\":[-1]}")]
    public async Task InvalidScopeNeverChecksQuotaOrSubmits(string target, string parameters)
    {
        using var api = new RequestsHost();
        await api.Propose(target, parameters, status: 422);
        Assert.AreEqual(0, api.Checks);
        Assert.AreEqual(0, api.Writes.Count);
    }

    [TestMethod]
    [DataRow("{\"type\":\"request.approve\",\"targetKey\":\"movie\",\"parameters\":{}}", 422)]
    [DataRow("{\"type\":\"request.propose\",\"targetKey\":\"movie\",\"parameters\":{\"userId\":42}}", 400)]
    [DataRow("{\"type\":\"request.submit\",\"targetKey\":\"series\",\"parameters\":{\"proposalId\":\"old\",\"confirmed\":true,\"seasons\":[2]}}", 400)]
    [DataRow("{\"type\":\"request.submit\",\"targetKey\":\"movie\",\"parameters\":{\"proposalId\":\"old\",\"confirmed\":false,\"confirmed\":true}}", 400)]
    [DataRow("{\"type\":\"request.submit\",\"targetKey\":\"movie\",\"parameters\":{\"proposalId\":\"old\"}}", 400)]
    public async Task RejectsUnapprovedActionAndParameters(string body, int status)
    {
        using var api = new RequestsHost();
        await api.Send("actions", "admin", body, "key", status);
        Assert.AreEqual(0, api.Checks);
        Assert.AreEqual(0, api.Writes.Count);
    }

    [TestMethod]
    public async Task RequiresAKeyAndAuthoritativeVisibleTarget()
    {
        using var api = new RequestsHost();
        await api.Propose(key: null, status: 400);
        await api.Propose(key: "a,b", status: 400);
        await api.Propose("https://invalid.example/item", status: 404);
        api.Mapped = false;
        await api.Propose(status: 403);
        Assert.AreEqual(0, api.Checks);
    }

    [TestMethod]
    [DataRow("policy", 403)]
    [DataRow("actor", 403)]
    [DataRow("permission", 403)]
    [DataRow("hidden", 404)]
    [DataRow("expired", 409)]
    [DataRow("quota", 429)]
    [DataRow("duplicate", 409)]
    [DataRow("available", 409)]
    [DataRow("mid-check", 403)]
    [DataRow("missing-eligibility", 503)]
    public async Task SubmitChecksCurrentAuthorityEvenDuringEligibilityLookup(string change, int status)
    {
        using var api = new RequestsHost();
        var id = ProposalId(await api.Propose("series", """{"seasons":[1,2]}"""));
        switch (change)
        {
            case "policy": api.Library.Policy = "revoked"; break;
            case "actor": api.UserId++; break;
            case "permission": api.CanRequest = false; break;
            case "hidden": api.Hidden = true; break;
            case "expired": api.Clock.Now = api.Clock.Now.AddMinutes(5); break;
            case "quota": api.Remaining = 1; break;
            case "duplicate": api.Decision = RequestDecision.Duplicate; break;
            case "available": api.InLibrary = true; break;
            case "mid-check": api.RevokeOnCheck = true; break;
            case "missing-eligibility": api.Decision = RequestDecision.Unknown; break;
        }
        await api.Submit(id, target: "series", status: status);
        Assert.AreEqual(0, api.Writes.Count);
    }

    [TestMethod]
    public async Task LostAcknowledgementReconcilesOnlyOriginalAttemptAndCannotBeRetriedBlindly()
    {
        using var api = new RequestsHost { LoseAcknowledgement = true };
        var id = ProposalId(await api.Propose());
        var lost = await api.Submit(id);
        Assert.AreEqual("unknown", lost.GetProperty("outcome").GetString());
        Assert.IsFalse(lost.TryGetProperty("requestId", out _));
        await api.Submit(id, key: "another", status: 409);
        var other = ProposalId(await api.Propose(key: "other"));
        await api.Submit(other, key: "next", status: 409);
        await api.Submit(other, status: 409);
        api.Clock.Now = api.Clock.Now.AddHours(1);
        Assert.AreEqual("unknown", (await api.Submit(id)).GetProperty("outcome").GetString());
        api.Reconciled = true;
        var result = await api.Submit(id);
        Assert.AreEqual("accepted", result.GetProperty("outcome").GetString());
        Assert.AreEqual(1, api.Writes.Count);
        Assert.AreEqual(2, api.Reconciliations.Count);
        Assert.IsTrue(api.Reconciliations.All(attempt => attempt.AttemptId == api.Writes.Single().AttemptId
            && attempt.Actor == api.Writes.Single().Actor && attempt.Scope.Identity == api.Writes.Single().Scope.Identity
            && attempt.Scope.Seasons.SequenceEqual(api.Writes.Single().Scope.Seasons)));
        api.CanRequest = false;
        await api.Submit(id, status: 403);
    }

    [TestMethod]
    public async Task HistoryAndStatusFilterByActorAndLiveVisibilityAndExpireCursors()
    {
        using var api = new RequestsHost();
        api.History.Add(new(1, 41, new(RequestsHost.Movie.Identity, []), RequestState.Available, api.Clock.Now));
        api.History.Add(new(2, 41, new(RequestsHost.Series.Identity, [2]), RequestState.PartiallyAvailable, api.Clock.Now.AddDays(-1)));
        api.History.Add(new(3, 42, new(RequestsHost.Movie.Identity, []), RequestState.Failed, api.Clock.Now.AddDays(1)));
        var page = await api.Get("requests?limit=1&userId=42");
        var first = page.GetProperty("items")[0];
        Assert.AreEqual("unknown", first.GetProperty("state").GetString());
        var requestId = first.GetProperty("requestId").GetString();
        Assert.AreNotEqual("1", requestId);
        await api.Get($"requests/{requestId}", "admin", 404);
        var cursor = page.GetProperty("nextCursor").GetString();
        var next = await api.Get("requests?cursor=" + cursor);
        Assert.AreEqual(1, next.GetProperty("items").GetArrayLength());
        Assert.AreEqual("partiallyAvailable", next.GetProperty("items")[0].GetProperty("state").GetString());
        await api.Get("requests?cursor=" + cursor, "admin", 400);
        await api.Get("requests?limit=101", status: 400);
        api.InLibrary = true;
        Assert.AreEqual("available", (await api.Get($"requests/{requestId}")).GetProperty("state").GetString());
        api.Library.Policy = "different";
        await api.Get("requests?cursor=" + cursor, status: 409);
        api.Hidden = true;
        await api.Get($"requests/{requestId}", status: 404);
        Assert.AreEqual(0, (await api.Get("requests")).GetProperty("items").GetArrayLength());
    }

    [TestMethod]
    [DataRow(RequestProviderMode.Unqualified)]
    [DataRow(RequestProviderMode.Production)]
    public async Task DurableReceiptsAloneNeverQualifyProductionOrUnqualifiedProviders(RequestProviderMode mode)
    {
        using var api = new RequestsHost { Mode = mode };
        await api.Propose(status: 503);
        await api.Get("requests", status: 503);
        Assert.AreEqual(0, api.Checks);
        Assert.AreEqual(0, api.Reads);
    }

    [TestMethod]
    public async Task ProposalAndCompletedReceiptSurviveRestartsWithoutCrossUserAccess()
    {
        using var api = new RequestsHost();
        var id = ProposalId(await api.Propose());
        api.Restart();
        Assert.AreEqual(id, ProposalId(await api.Propose()));
        await api.Submit(id, actor: "admin", status: 404);
        var request = (await api.Submit(id)).GetProperty("requestId").GetString();
        api.Restart();
        api.Remaining = 0;
        Assert.AreEqual(request, (await api.Submit(id)).GetProperty("requestId").GetString());
        await api.Get($"requests/{request}");
        await api.Get($"requests/{request}", "admin", 404);
        await api.Submit(id, key: "changed", status: 409);
        Assert.AreEqual(1, api.Writes.Count);
    }

    [TestMethod]
    public async Task UnresolvedReservationOutlivesRetentionAndOnlyReconcilesAcrossRestart()
    {
        using var api = new RequestsHost { LoseAcknowledgement = true };
        var id = ProposalId(await api.Propose());
        Assert.AreEqual("unknown", (await api.Submit(id)).GetProperty("outcome").GetString());
        api.Clock.Now = api.Clock.Now.AddDays(3);
        api.Restart();
        var other = ProposalId(await api.Propose(key: "next"));
        await api.Submit(other, key: "fresh", status: 409);
        Assert.AreEqual("unknown", (await api.Submit(id)).GetProperty("outcome").GetString());
        api.Restart();
        api.Reconciled = true;
        Assert.AreEqual("accepted", (await api.Submit(id)).GetProperty("outcome").GetString());
        Assert.AreEqual(1, api.Writes.Count);
        Assert.AreEqual(2, api.Reconciliations.Count);
        Assert.IsTrue(api.Reconciliations.All(attempt => attempt.AttemptId == api.Writes.Single().AttemptId));
    }

    [TestMethod]
    [DataRow("truncated")]
    [DataRow("missing")]
    [DataRow("corrupted")]
    public async Task DamagedStoreNeverResetsOrAdmitsAnotherWrite(string damage)
    {
        using var api = new RequestsHost();
        var id = ProposalId(await api.Propose());
        var path = api.JournalPath;
        var bytes = File.ReadAllBytes(path);
        bytes[^1] ^= 1;
        if (damage == "truncated") File.WriteAllText(path, "{");
        if (damage == "missing") File.Delete(path);
        if (damage == "corrupted") File.WriteAllBytes(path, bytes);
        api.Restart();
        var response = await api.Submit(id, status: 503);
        Assert.AreEqual("request_journal_unavailable", response.GetProperty("code").GetString());
        await api.Propose(key: "fresh", status: 503);
        Assert.AreEqual(0, api.Writes.Count);
        if (damage == "missing") Assert.IsFalse(File.Exists(path));
    }

    [TestMethod]
    public async Task ExpiredUnsubmittedProposalIsPrunedOnNextAdmission()
    {
        using var api = new RequestsHost();
        var id = ProposalId(await api.Propose());
        api.Clock.Now = api.Clock.Now.AddDays(3);
        api.Restart();
        Assert.AreNotEqual(id, ProposalId(await api.Propose()));
        api.Restart();
        await api.Submit(id, status: 404);
        Assert.AreEqual(0, api.Writes.Count);
    }

    private static string ProposalId(JsonElement proposal) => proposal.GetProperty("proposalId").GetString()!;
}

// The only write provider is in the test assembly. No external sockets or credentials.
internal sealed class RequestsHost : IDisposable, IRequestAccess, IRequestProvider
{
    public static readonly RequestTarget Movie = new(new(RequestMedia.Movie, 7), "movie", "Sample film");
    public static readonly RequestTarget Series = new(new(RequestMedia.Series, 7), "series", "Sample series");
    public TestLibrary Library { get; } = new();
    public TestClock Clock { get; } = new();
    public int UserId { get; set; } = 41;
    public bool Mapped { get; set; } = true;
    public bool CanRequest { get; set; } = true;
    public bool Hidden { get; set; }
    public bool InLibrary { get; set; }
    public bool RevokeOnCheck { get; set; }
    public bool LoseAcknowledgement { get; set; }
    public bool Reconciled { get; set; }
    public int Remaining { get; set; } = 10;
    public int Checks { get; private set; }
    public int Reads { get; private set; }
    public RequestDecision Decision { get; set; } = RequestDecision.ApprovalRequired;
    public RequestProviderMode Mode { get; set; } = RequestProviderMode.Synthetic;
    public List<RequestAttempt> Writes { get; } = [];
    public List<RequestAttempt> Reconciliations { get; } = [];
    public List<ProviderRequest> History { get; } = [];
    private readonly DirectoryInfo storage = Directory.CreateTempSubdirectory();
    private IHost host = null!;
    private HttpClient client = null!;
    public string JournalPath => Path.Combine(storage.FullName, "receipts.bin");

    public RequestsHost()
    {
        RequestJournal.CreateNew(JournalPath);
        Restart();
    }

    public void Restart()
    {
        client?.Dispose();
        host?.Dispose();
        host = new HostBuilder().ConfigureWebHost(web => web.UseTestServer().ConfigureServices(services =>
        {
            services.AddLogging();
            services.AddAuthentication("Test").AddScheme<AuthenticationSchemeOptions, TestAuthentication>("Test", _ => { });
            services.AddAuthorization();
            services.AddControllers().AddApplicationPart(typeof(Plugin.Plugin).Assembly);
            services.AddSingleton<IViewerLibrary>(Library);
            RequestsRegistration.AddRequests(services);
            services.AddSingleton(new RequestJournal(JournalPath));
            services.AddSingleton(new RequestConfiguration(true, this, this));
            services.AddSingleton<TimeProvider>(Clock);
        }).Configure(app =>
        {
            app.UseRouting();
            app.UseAuthentication();
            app.UseAuthorization();
            app.UseEndpoints(endpoints => endpoints.MapControllers());
        })).Start();
        client = host.GetTestClient();
        client.BaseAddress = new Uri("http://localhost/Moodyfin/v1/");
    }

    public RequestActor? Map(Viewer viewer) => Mapped ? new(viewer, viewer.Id == TestLibrary.Admin ? 42 : UserId, "cfg1", CanRequest) : null;
    public RequestTarget? Resolve(RequestActor actor, string key) => Hidden ? null : key switch { "movie" => Movie, "series" => Series, _ => null };
    public RequestTarget? Resolve(RequestActor actor, RequestIdentity identity) => Hidden ? null :
        identity == Movie.Identity ? Movie : identity == Series.Identity ? Series : null;
    public bool LibraryContains(RequestActor actor, RequestScope scope) => InLibrary;

    public Task<RequestEligibility> EligibilityAsync(RequestActor actor, RequestScope scope, CancellationToken token)
    {
        Checks++;
        if (RevokeOnCheck) Library.Policy = "revoked";
        return Task.FromResult(new RequestEligibility(Decision, Remaining));
    }

    public async Task<ProviderRequest?> SubmitAsync(RequestAttempt attempt, CancellationToken token)
    {
        Writes.Add(attempt);
        await Task.Yield();
        var result = new ProviderRequest(91, attempt.Actor.UserId, attempt.Scope, RequestState.PendingApproval, Clock.Now);
        History.Add(result);
        if (LoseAcknowledgement) throw new TimeoutException("private provider info");
        return result;
    }

    public Task<ProviderRequest?> ReconcileAsync(RequestAttempt attempt, CancellationToken token)
    {
        Reconciliations.Add(attempt);
        return Task.FromResult(Reconciled ? History.Single() : null);
    }

    public Task<IReadOnlyList<ProviderRequest>> HistoryAsync(RequestActor actor, CancellationToken token)
    {
        Reads++;
        return Task.FromResult<IReadOnlyList<ProviderRequest>>(History);
    }

    public Task<JsonElement> Propose(string target = "movie", string parameters = "{}", string? key = "proposal", int status = 200) =>
        Send("actions", "viewer", $$"""{"type":"request.propose","targetKey":"{{target}}","parameters":{{parameters}}}""", key, status);

    public Task<JsonElement> Submit(string id, string target = "movie", bool confirmed = true, string actor = "viewer", string key = "submit", int status = 200) =>
        Send("actions", actor, JsonSerializer.Serialize(new { type = "request.submit", targetKey = target, parameters = new { proposalId = id, confirmed } }), key, status);

    public Task<JsonElement> Get(string route, string actor = "viewer", int status = 200) => Send(route, actor, null, null, status);

    public async Task<JsonElement> Send(string route, string actor, string? json, string? key, int status)
    {
        using var request = new HttpRequestMessage(json == null ? HttpMethod.Get : HttpMethod.Post, route);
        request.Headers.Add("Test-Actor", actor);
        if (json != null) request.Content = new StringContent(json, Encoding.UTF8, "application/json");
        if (key != null) request.Headers.Add("Idempotency-Key", key);
        using var response = await client.SendAsync(request);
        var text = await response.Content.ReadAsStringAsync();
        Assert.AreEqual(status, (int)response.StatusCode, text);
        Assert.IsTrue(response.Headers.CacheControl?.NoStore);
        var result = JsonSerializer.Deserialize<JsonElement>(text);
        if (status >= 400 || json != null)
            Assert.AreEqual(response.Headers.GetValues("X-Correlation-Id").Single(), result.GetProperty("correlationId").GetString());
        return result;
    }

    public void Dispose()
    {
        client.Dispose();
        host.Dispose();
        storage.Delete(recursive: true);
    }
}
