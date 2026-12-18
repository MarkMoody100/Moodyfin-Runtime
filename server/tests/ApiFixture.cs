using System.Net.Http.Headers;
using System.Security.Claims;
using System.Text;
using System.Text.Encodings.Web;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.Extensions.Hosting;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using Moodyfin.Application;

namespace Moodyfin.Tests;

internal sealed class TestClock : TimeProvider
{
    public DateTimeOffset Now { get; set; } = DateTimeOffset.Parse("2026-12-01T12:00:00Z");
    public override DateTimeOffset GetUtcNow() => Now;
}

internal sealed class TestLibrary : IViewerLibrary
{
    public static readonly Guid Admin = Guid.NewGuid(), ViewerId = Guid.NewGuid();
    public string Policy { get; set; } = "policy1";
    public bool Revoked { get; set; }
    public int Calls { get; private set; }
    public bool DemoteAfterNextResolution { get; set; }
    private bool administrator = true;

    public Viewer? Resolve(Guid subject)
    {
        if (subject != Admin && subject != ViewerId) return null;
        var viewer = new Viewer("test-server", subject, Policy, subject == Admin && administrator);
        // Give this request an initially valid snapshot, then change the live permission.
        if (subject == Admin && DemoteAfterNextResolution)
        {
            administrator = false;
            DemoteAfterNextResolution = false;
        }
        return viewer;
    }

    public IReadOnlyList<LibraryEntry> Read(Viewer viewer, string rowId, int candidateLimit, CancellationToken cancellation)
    {
        Calls++;
        var entries = new List<LibraryEntry>();
        if (Revoked) return entries;
        if (viewer.IsAdministrator)
        {
            entries.Add(new LibraryEntry(Admin, "movie", "Restricted", null, DateTime.MaxValue, null));
        }
        foreach (var index in Enumerable.Range(1, 21).Reverse())
        {
            entries.Add(new LibraryEntry(new Guid(index, 0, 0, new byte[8]), "movie", $"Title {index}", 2001,
                DateTime.UnixEpoch, rowId == "jellyfin.continue" ? 95000 : null));
        }
        return entries;
    }
}

// Unlike production this test host has no token or network dependency.
internal sealed class TestAuthentication(IOptionsMonitor<AuthenticationSchemeOptions> options, ILoggerFactory logger, UrlEncoder encoder)
    : AuthenticationHandler<AuthenticationSchemeOptions>(options, logger, encoder)
{
    protected override Task<AuthenticateResult> HandleAuthenticateAsync()
    {
        var actor = Request.Headers["Test-Actor"].ToString();
        if (actor == "anonymous") return Task.FromResult(AuthenticateResult.NoResult());
        var subject = actor switch
        {
            "admin" => TestLibrary.Admin,
            "unknown" => Guid.NewGuid(),
            _ => TestLibrary.ViewerId
        };
        var identity = new ClaimsIdentity([
            new Claim("Jellyfin-UserId", subject.ToString("N")),
            new Claim("Jellyfin-IsApiKey", (actor == "service").ToString()),
            new Claim(ClaimTypes.Role, actor is "admin" or "service" or "demoted" ? "Administrator" : "User")
        ], Scheme.Name);
        var ticket = new AuthenticationTicket(new ClaimsPrincipal(identity), Scheme.Name);
        return Task.FromResult(AuthenticateResult.Success(ticket));
    }
}

internal sealed class ApiFixture : IDisposable
{
    public const string Settings = "admin/settings";
    public const string Reverse = """{"values":{"rowOrder":["jellyfin.latest","jellyfin.continue"]}}""";
    public const string Original = """{"values":{"rowOrder":["jellyfin.continue","jellyfin.latest"]}}""";
    public DirectoryInfo Directory { get; } = System.IO.Directory.CreateTempSubdirectory();
    public TestClock Clock { get; } = new();
    public TestLibrary Catalog { get; } = new();
    private IHost? server;
    public HttpClient Client { get; private set; } = null!;

    public ApiFixture() => Start();

    public void Start()
    {
        Client?.Dispose();
        server?.Dispose();
        server = new HostBuilder().ConfigureWebHost(web => web.UseTestServer().ConfigureServices(services =>
        {
            services.AddLogging();
            services.AddAuthentication("Test").AddScheme<AuthenticationSchemeOptions, TestAuthentication>("Test", _ => { });
            services.AddAuthorization(o => o.AddPolicy("RequiresElevation", b => b.RequireRole("Administrator")));
            services.AddControllers().AddApplicationPart(typeof(Plugin.Plugin).Assembly);
            services.AddSingleton<IViewerLibrary>(Catalog);
            Plugin.Services.AddHome(services, Directory.FullName, Clock);
        }).Configure(app =>
        {
            app.UseRouting();
            app.UseAuthentication();
            app.UseAuthorization();
            app.UseEndpoints(endpoints => endpoints.MapControllers());
        })).Start();
        Client = server.GetTestClient();
        Client.BaseAddress = new Uri("http://localhost/Moodyfin/v1/");
    }

    public Task<HttpResponseMessage> Request(string route, string actor = "viewer", string? json = null,
        string? tag = "\"r1\"", string? key = "first")
    {
        var request = new HttpRequestMessage(json == null ? HttpMethod.Get : HttpMethod.Patch, route);
        request.Headers.Add("Test-Actor", actor);
        if (json != null)
        {
            request.Content = new StringContent(json, Encoding.UTF8, new MediaTypeHeaderValue("application/json"));
            if (tag != null) request.Headers.TryAddWithoutValidation("If-Match", tag);
            if (key != null) request.Headers.Add("Idempotency-Key", key);
        }
        return Client.SendAsync(request);
    }

    public void Dispose()
    {
        Client.Dispose();
        server?.Dispose();
        Directory.Delete(recursive: true);
    }
}
