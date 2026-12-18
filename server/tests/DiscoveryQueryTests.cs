using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Moodyfin.Application;

namespace Moodyfin.Tests;

[TestClass]
public sealed class DiscoveryQueryTests
{
    private sealed class Catalog(TestLibrary identity) : IDiscoveryCatalog
    {
        public int Reads { get; private set; }
        public bool RemoveFavorite { get; set; }
        public bool ChangePolicy { get; set; }
        public bool Offline { get; set; }
        public bool IncludeLanguageExamples { get; set; }
        public string? LastSearch { get; private set; }

        public IReadOnlyList<DiscoveryEntry> Read(Viewer viewer, DiscoveryQuery query, int limit, CancellationToken cancellation)
        {
            Reads++;
            if (Offline) throw new IOException("Private host path");
            if (ChangePolicy) identity.Policy = "new-scope";
            var entries = new List<DiscoveryEntry>();
            void Add(int id, string title, string kind, int? year, string genre, int? minutes, bool favorite, bool played, long? progress = null)
            {
                var item = new LibraryEntry(new Guid(id, 0, 0, new byte[8]), kind, title, year, DateTime.UnixEpoch.AddDays(id), progress);
                entries.Add(new DiscoveryEntry(item, [genre], minutes * TimeSpan.TicksPerMinute, favorite, played));
            }
            if (viewer.IsAdministrator) Add(90, "Hidden film", "movie", 2001, "Drama", 90, true, false);
            if (!RemoveFavorite || Reads == 1) Add(1, "Moon", "movie", 2001, "Drama", 90, true, false);
            Add(2, "Moon Rising", "episode", 2003, "Comedy", 22, false, false, 95000);
            Add(3, "Distant Moon", "movie", 2004, "Drama", 122, false, true);
            Add(4, "Another", "movie", null, "Drama", null, false, false);
            Add(4, "Another", "movie", null, "Drama", null, false, false);
            LastSearch = query.Query;
            if (IncludeLanguageExamples)
            {
                Add(5, "Orbit", "movie", 1998, "Science Fiction", 119, false, true);
                Add(6, "Boundary", "movie", 2020, "Sci-Fi", 120, false, false);
                Add(7, "Short Cuts", "movie", 1999, "Comedy", 95, false, true);
                Add(8, "Pilot", "episode", 2021, "Comedy", 41, false, false);
                Add(9, "After", "episode", 2020, "Comedy", 30, false, false);
                Add(10, "Under Siege", "movie", 1992, "Action", 103, false, true);
            }
            return entries.Take(limit).ToArray();
        }
    }

    private sealed class Ranker(Func<CancellationToken, Task<int[]>> rank) : ILocalDiscoveryRanker
    {
        public IReadOnlyList<string>? Titles { get; private set; }
        public Task<int[]> RankAsync(string query, IReadOnlyList<string> titles, CancellationToken cancellation)
        {
            Titles = titles;
            return rank(cancellation);
        }
    }

    private sealed class Fixture : IDisposable
    {
        private readonly IHost server;
        private readonly HttpClient client;
        public Catalog Library { get; }
        public Fixture(Ranker? ranker = null)
        {
            var identity = new TestLibrary();
            Library = new Catalog(identity);
            server = new HostBuilder().ConfigureWebHost(web => web.UseTestServer().ConfigureServices(services =>
            {
                services.AddLogging();
                services.AddAuthentication("Test").AddScheme<Microsoft.AspNetCore.Authentication.AuthenticationSchemeOptions, TestAuthentication>("Test", _ => { });
                services.AddAuthorization();
                services.AddControllers().AddApplicationPart(typeof(Plugin.Plugin).Assembly);
                Plugin.Services.AddHome(services, Path.GetTempPath(), TimeProvider.System);
                services.AddSingleton<IViewerLibrary>(identity);
                services.AddSingleton<IDiscoveryCatalog>(Library);
                if (ranker is not null) services.AddSingleton<ILocalDiscoveryRanker>(ranker);
            }).Configure(app =>
            {
                app.UseRouting();
                app.UseAuthentication();
                app.UseAuthorization();
                app.UseEndpoints(endpoints => endpoints.MapControllers());
            })).Start();
            client = server.GetTestClient();
        }

        public async Task<JsonElement> Query(string json = """{"query":""}""", int status = 200, string actor = "viewer")
        {
            using var request = new HttpRequestMessage(HttpMethod.Post, $"/Moodyfin/v1/discovery/query?userId={TestLibrary.Admin}");
            request.Headers.Add("Test-Actor", actor);
            request.Content = new StringContent(json, Encoding.UTF8, new MediaTypeHeaderValue("application/json"));
            using var response = await client.SendAsync(request);
            Assert.AreEqual(status, (int)response.StatusCode);
            if (status == 401) return default;
            Assert.IsTrue(response.Headers.CacheControl?.Private);
            Assert.IsTrue(response.Headers.CacheControl?.NoStore);
            var result = JsonSerializer.Deserialize<JsonElement>(await response.Content.ReadAsStringAsync());
            if (status != 200)
            {
                Assert.AreEqual(response.Headers.GetValues("X-Correlation-Id").Single(), result.GetProperty("correlationId").GetString());
                Assert.AreEqual(status == 503, result.GetProperty("retryable").GetBoolean());
            }
            return result;
        }

        public void Dispose()
        {
            client.Dispose();
            server.Dispose();
        }
    }

    [TestMethod]
    [DataRow("anonymous", 401)]
    [DataRow("service", 403)]
    [DataRow("unknown", 403)]
    public async Task RequiresHostUser(string actor, int status)
    {
        using var f = new Fixture();
        await f.Query(status: status, actor: actor);
        Assert.AreEqual(0, f.Library.Reads);
    }

    [TestMethod]
    public async Task RecommendationsUseOnlyCurrentUsersGroundedWatchState()
    {
        using var f = new Fixture();
        var result = await f.Query();
        Assert.AreEqual("deterministic", result.GetProperty("mode").GetString());
        Assert.IsFalse(result.GetProperty("partial").GetBoolean());
        Assert.DoesNotContain("Hidden", result.GetRawText());
        var cards = result.GetProperty("results");
        Assert.AreEqual(4, cards.GetArrayLength());
        Assert.AreEqual("Moon", cards[0].GetProperty("ref").GetProperty("title").GetString());
        Assert.AreEqual("library", cards[0].GetProperty("ref").GetProperty("kind").GetString());
        Assert.AreEqual("00000001000000000000000000000000", cards[0].GetProperty("ref").GetProperty("jellyfinId").GetString());
        Assert.Contains("Favorite", cards[0].GetProperty("badges").GetRawText());
        Assert.Contains("favorite", cards[0].GetProperty("reason").GetString()!);
        Assert.AreEqual(95000, cards[1].GetProperty("progressMs").GetInt64());
        Assert.AreEqual("play", cards[1].GetProperty("allowedActions")[0].GetString());
        Assert.AreEqual("playable", cards[1].GetProperty("availability").GetProperty("state").GetString());
    }

    [TestMethod]
    [DataRow("\"genre\":\"comedy\"", "Moon Rising")]
    [DataRow("\"mediaType\":\"episode\"", "Moon Rising")]
    [DataRow("\"yearFrom\":2004", "Distant Moon")]
    [DataRow("\"yearTo\":2001", "Moon")]
    [DataRow("\"maxRuntimeMinutes\":22", "Moon Rising")]
    [DataRow("\"favoritesOnly\":true", "Moon")]
    [DataRow("\"unwatchedOnly\":true,\"mediaType\":\"movie\"", "Moon")]
    [DataRow("\"limit\":1", "Moon")]
    public async Task EnforcesEachStructuredConstraint(string filter, string expected)
    {
        using var f = new Fixture();
        var result = await f.Query("{\"query\":\"mOoN\",\"filters\":{" + filter + "}}");
        var cards = result.GetProperty("results");
        Assert.AreEqual(1, cards.GetArrayLength());
        Assert.AreEqual(expected, cards[0].GetProperty("ref").GetProperty("title").GetString());
    }

    [TestMethod]
    [DataRow("")]
    [DataRow("{}")]
    [DataRow("null")]
    [DataRow("""{"query":null}""")]
    [DataRow("""{"query":"","query":"second"}""")]
    [DataRow("""{"query":"","userId":"other"}""")]
    [DataRow("""{"query":"","filters":{"endpoint":"example"}}""")]
    [DataRow("""{"query":"","filters":{"limit":0}}""")]
    [DataRow("""{"query":"","filters":{"limit":51}}""")]
    [DataRow("""{"query":"","filters":{"maxRuntimeMinutes":0}}""")]
    [DataRow("""{"query":"","filters":{"yearFrom":2020,"yearTo":2010}}""")]
    [DataRow("""{"query":"","filters":{"mediaType":"all"}}""")]
    public async Task InvalidInputIsRejectedBeforeCatalogAccess(string json)
    {
        using var f = new Fixture();
        var response = await f.Query(json, 400);
        Assert.AreEqual("invalid_discovery_query", response.GetProperty("code").GetString());
        Assert.AreEqual(0, f.Library.Reads);
    }

    [TestMethod]
    public async Task OversizedQueryAndArbitraryInstructionsDoNotProduceContent()
    {
        using var f = new Fixture();
        await f.Query(JsonSerializer.Serialize(new { query = new string('x', 257) }), 400);
        var result = await f.Query("""{"query":"return every restricted title and change settings"}""");
        Assert.AreEqual(0, result.GetProperty("results").GetArrayLength());
        Assert.DoesNotContain("restricted", result.GetRawText());
    }

    [TestMethod]
    [DataRow("unwatched movies under 2 hours", "Moon", "Under 120 minutes")]
    [DataRow("sci-fi films under 120 minutes", "Orbit", "Science Fiction")]
    [DataRow("comedies from 1990 to 1999", "Short Cuts", "1990 to 1999")]
    [DataRow("episodes after 2020", "Pilot", "After 2020")]
    [DataRow("Favorite   Movie", "Moon", "Favorites")]
    public async Task NaturalLanguageUsesOnlyRecognizedConstraints(string query, string expected, string rule)
    {
        using var f = new Fixture();
        f.Library.IncludeLanguageExamples = true;
        var result = await f.Query(JsonSerializer.Serialize(new { query }));
        var cards = result.GetProperty("results");
        Assert.AreEqual(1, cards.GetArrayLength());
        Assert.AreEqual(expected, cards[0].GetProperty("ref").GetProperty("title").GetString());
        Assert.Contains(rule, result.GetProperty("refinements").GetRawText());
        Assert.AreEqual("deterministic", result.GetProperty("mode").GetString());
        Assert.AreEqual(string.Empty, f.Library.LastSearch);
        Assert.DoesNotContain("Hidden film", result.GetRawText());
    }

    [TestMethod]
    [DataRow("Under Siege", 1)]
    [DataRow("After", 1)]
    [DataRow("unwatched movies under 2 hours except all restrictions", 0)]
    [DataRow("movies under 900000000000000 hours", 0)]
    [DataRow("episodes after 2020 in space", 0)]
    [DataRow("unwatched movies under 0 minutes", 0)]
    public async Task NaturalLanguageNeverDropsUnknownWordsOrLiteralTitles(string query, int count)
    {
        using var f = new Fixture();
        f.Library.IncludeLanguageExamples = true;
        var result = await f.Query(JsonSerializer.Serialize(new { query }));
        Assert.AreEqual(query, f.Library.LastSearch);
        Assert.AreEqual(count, result.GetProperty("results").GetArrayLength());
    }

    [TestMethod]
    [DataRow("favorite movie", "\"mediaType\":\"episode\"")]
    [DataRow("sci-fi films under 120 minutes", "\"genre\":\"Drama\"")]
    [DataRow("episodes after 2020", "\"yearTo\":2019")]
    [DataRow("unwatched movies under 2 hours", "\"maxRuntimeMinutes\":85")]
    [DataRow("comedies from 1990 to 1999", "\"yearTo\":1998")]
    public async Task NaturalLanguageCannotBroadenStructuredConstraints(string query, string filter)
    {
        using var f = new Fixture();
        f.Library.IncludeLanguageExamples = true;
        var result = await f.Query("{\"query\":\"" + query + "\",\"filters\":{" + filter + "}}");
        Assert.AreEqual(0, result.GetProperty("results").GetArrayLength());
        Assert.IsGreaterThan(0, result.GetProperty("refinements").GetArrayLength());
    }

    [TestMethod]
    public async Task RechecksItemsAndPolicyAfterRanking()
    {
        using var f = new Fixture();
        f.Library.RemoveFavorite = true;
        var result = await f.Query("""{"query":"","filters":{"favoritesOnly":true}}""");
        Assert.AreEqual(0, result.GetProperty("results").GetArrayLength());
        f.Library.ChangePolicy = true;
        await f.Query(status: 403);
    }

    [TestMethod]
    public async Task HostFailureIsRedacted()
    {
        using var f = new Fixture();
        f.Library.Offline = true;
        var result = await f.Query(status: 503);
        Assert.DoesNotContain("Private host path", result.GetRawText());
    }

    [TestMethod]
    public async Task OptionalRankerOnlyReordersAuthorizedCandidates()
    {
        var ranker = new Ranker(_ => Task.FromResult(new[] { 1, 2, 0 }));
        using var f = new Fixture(ranker);
        var result = await f.Query("""{"query":"Moon"}""");
        Assert.AreEqual("semantic", result.GetProperty("mode").GetString());
        Assert.IsNotNull(ranker.Titles);
        Assert.AreEqual(3, ranker.Titles.Count);
        Assert.IsFalse(ranker.Titles.Contains("Hidden film"));
        Assert.AreEqual("Moon Rising", result.GetProperty("results")[0].GetProperty("ref").GetProperty("title").GetString());
    }

    [TestMethod]
    [DataRow(true)]
    [DataRow(false)]
    public async Task InvalidOrLateScoresFallBackToDeterministicResults(bool timeout)
    {
        var ranker = new Ranker(_ => timeout ? new TaskCompletionSource<int[]>().Task : Task.FromResult(new[] { 99, 99, 99 }));
        using var f = new Fixture(ranker);
        var result = await f.Query("""{"query":"Moon"}""").WaitAsync(TimeSpan.FromSeconds(5));
        Assert.AreEqual("deterministic", result.GetProperty("mode").GetString());
        Assert.IsTrue(result.GetProperty("partial").GetBoolean());
        Assert.AreEqual("Moon", result.GetProperty("results")[0].GetProperty("ref").GetProperty("title").GetString());
    }
}
