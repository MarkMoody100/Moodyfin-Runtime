using System.Security.Claims;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;

namespace Moodyfin.Tests;

[TestClass]
public sealed class PreferenceTests
{
    private const string UserPatch = """{"scope":"user","values":{"homeFirst":"jellyfin.latest","reduceMotion":true}}""";
    private const string DevicePatch = """{"scope":"device","values":{"homeFirst":"jellyfin.continue","reduceMotion":false}}""";
    private const string Clear = """{"scope":"device","values":{"homeFirst":"default","reduceMotion":null}}""";

    private sealed record Response(string? Tag, JsonElement Body)
    {
        public string? First => Body.GetProperty("values").GetProperty("homeFirst").GetString();
        public bool Reduced => Body.GetProperty("values").GetProperty("reduceMotion").GetBoolean();
        public string? Code => Body.GetProperty("code").GetString();
    }

    private sealed class Fixture : IDisposable
    {
        public DirectoryInfo Directory { get; } = System.IO.Directory.CreateTempSubdirectory();
        private IHost? host;
        private HttpClient client = null!;
        public Fixture() => Start();

        public void Start()
        {
            client?.Dispose();
            host?.Dispose();
            host = new HostBuilder().ConfigureWebHost(web => web.UseTestServer().ConfigureServices(services =>
            {
                services.AddLogging();
                services.AddAuthentication("Test").AddScheme<AuthenticationSchemeOptions, TestAuthentication>("Test", _ => { });
                services.AddAuthorization();
                services.AddControllers().AddApplicationPart(typeof(Plugin.Plugin).Assembly);
                services.AddSingleton<Application.IViewerLibrary>(new TestLibrary());
                Plugin.Services.AddHome(services, Directory.FullName, TimeProvider.System);
            }).Configure(app =>
            {
                app.UseRouting();
                app.UseAuthentication();
                app.Use(async (context, next) =>
                {
                    if (context.User.Identity is ClaimsIdentity identity)
                    {
                        foreach (var device in context.Request.Headers["Test-Device"])
                            identity.AddClaim(new Claim("Jellyfin-DeviceId", device!));
                    }
                    await next();
                });
                app.UseAuthorization();
                app.UseEndpoints(endpoints => endpoints.MapControllers());
            })).Start();
            client = host.GetTestClient();
        }

        public async Task<Response> Send(string? patch = null, string? tag = null, string? key = "one", int status = 200,
            string? device = "lounge-tv", string actor = "viewer")
        {
            using var request = new HttpRequestMessage(patch == null ? HttpMethod.Get : HttpMethod.Patch,
                $"/Moodyfin/v1/preferences?userId={TestLibrary.Admin}&deviceId=spoofed");
            request.Headers.Add("Test-Actor", actor);
            if (device is not null) request.Headers.Add("Test-Device", device);
            if (patch is not null)
            {
                request.Content = new StringContent(patch, Encoding.UTF8, "application/json");
                if (tag != null) request.Headers.TryAddWithoutValidation("If-Match", tag);
                if (key != null) request.Headers.Add("Idempotency-Key", key);
            }
            using var response = await client.SendAsync(request);
            Assert.AreEqual(status, (int)response.StatusCode);
            if (status == 401) return new(null, default);
            Assert.IsTrue(response.Headers.CacheControl?.Private);
            Assert.IsTrue(response.Headers.CacheControl?.NoStore);
            var text = await response.Content.ReadAsStringAsync();
            Assert.DoesNotContain("lounge-tv", text);
            var body = JsonSerializer.Deserialize<JsonElement>(text);
            if (status == 200)
                Assert.AreEqual($"\"{body.GetProperty("revision").GetString()}\"", response.Headers.ETag?.Tag);
            else
                Assert.AreEqual(response.Headers.GetValues("X-Correlation-Id").Single(), body.GetProperty("correlationId").GetString());
            return new(response.Headers.ETag?.Tag, body);
        }

        public void Dispose()
        {
            client.Dispose();
            host?.Dispose();
            Directory.Delete(true);
        }
    }

    [TestMethod]
    public async Task OnlyHostUsersHavePrivatePreferences()
    {
        using var f = new Fixture();
        await f.Send(actor: "anonymous", status: 401);
        await f.Send(actor: "service", status: 403);
        await f.Send(actor: "unknown", status: 403);
        var initial = await f.Send();
        Assert.AreEqual("default", initial.First);
        Assert.IsFalse(initial.Reduced);
        Assert.AreEqual(0, initial.Body.GetProperty("lockedKeys").GetArrayLength());
        Assert.AreEqual(2, initial.Body.GetProperty("editableKeys").GetArrayLength());
        Assert.AreEqual(2, initial.Body.GetProperty("scopes").GetArrayLength());
    }

    [TestMethod]
    public async Task UserSyncAndDeviceOverridesPersistAndResetIndependently()
    {
        using var f = new Fixture();
        var initial = await f.Send();
        var user = await f.Send(UserPatch, initial.Tag);
        Assert.AreNotEqual(initial.Tag, user.Tag);
        var local = await f.Send(DevicePatch, user.Tag, "two");
        Assert.AreEqual("jellyfin.continue", local.First);
        Assert.IsFalse(local.Reduced);
        f.Start();
        Assert.AreEqual(local.Tag, (await f.Send()).Tag);
        var other = await f.Send(device: "second");
        Assert.AreEqual("jellyfin.latest", other.First);
        Assert.IsTrue(other.Reduced);
        Assert.AreEqual("default", (await f.Send(actor: "admin")).First);
        var cleared = await f.Send(Clear, local.Tag, "three");
        Assert.AreEqual("jellyfin.latest", cleared.First);
        Assert.IsTrue(cleared.Reduced);
        var reset = await f.Send("""{"scope":"user","values":{"homeFirst":"default"}}""", cleared.Tag, "four");
        Assert.AreEqual("default", reset.First);
        Assert.IsTrue(reset.Reduced);
        f.Start();
        Assert.AreEqual(reset.Tag, (await f.Send()).Tag);
        foreach (var file in f.Directory.GetFiles("*", SearchOption.AllDirectories))
            Assert.DoesNotContain("lounge-tv", await File.ReadAllTextAsync(file.FullName));
    }

    [TestMethod]
    public async Task MissingDeviceAllowsUserOnlyRegardlessOfQueryParameters()
    {
        using var f = new Fixture();
        var initial = await f.Send(device: null);
        Assert.AreEqual(1, initial.Body.GetProperty("scopes").GetArrayLength());
        Assert.AreEqual("device_scope_unavailable", (await f.Send(DevicePatch, initial.Tag, status: 403, device: null)).Code);
        var saved = await f.Send(UserPatch, initial.Tag, device: null);
        Assert.AreEqual(saved.First, (await f.Send()).First);
    }

    [TestMethod]
    public async Task ReplayIsDurableAndStaleCrossDeviceWritesAreRejected()
    {
        using var f = new Fixture();
        var initial = await f.Send();
        var remote = await f.Send(device: "second");
        var saved = await f.Send(UserPatch, initial.Tag);
        f.Start();
        Assert.AreEqual(saved.Body.GetRawText(), (await f.Send(UserPatch, initial.Tag)).Body.GetRawText());
        Assert.AreEqual("idempotency_conflict", (await f.Send(DevicePatch, initial.Tag, status: 409)).Code);
        Assert.AreEqual("stale_revision", (await f.Send(DevicePatch, remote.Tag, "new", 412, "second")).Code);
        Assert.AreEqual("stale_revision", (await f.Send(UserPatch, saved.Tag, "new", 412, actor: "admin")).Code);
        Assert.AreEqual(saved.Tag, (await f.Send()).Tag);
    }

    [TestMethod]
    [DataRow("{}")]
    [DataRow("""{"scope":"admin","values":{"homeFirst":"default"}}""")]
    [DataRow("""{"scope":"user","userId":"other","values":{"reduceMotion":true}}""")]
    [DataRow("""{"scope":"device","deviceId":"other","values":{"reduceMotion":true}}""")]
    [DataRow("""{"scope":"user","values":{}}""")]
    [DataRow("""{"scope":"user","values":{"reduceMotion":1}}""")]
    [DataRow("""{"scope":"user","values":{"reduceMotion":true,"reduceMotion":false}}""")]
    [DataRow("""{"scope":"user","values":{"role":"administrator"}}""")]
    [DataRow("""{"scope":"device","values":{"homeFirst":"other"}}""")]
    public async Task OnlyTypedScopedChangesAreAccepted(string json)
    {
        using var f = new Fixture();
        var original = await f.Send();
        Assert.AreEqual("invalid_preferences", (await f.Send(json, original.Tag, status: 400)).Code);
        Assert.AreEqual(original.Tag, (await f.Send()).Tag);
    }

    [TestMethod]
    public async Task RequiresStrongPreconditionAndRequestKey()
    {
        using var f = new Fixture();
        var original = await f.Send();
        await f.Send(UserPatch, null, status: 400);
        await f.Send(UserPatch, "*", status: 400);
        await f.Send(UserPatch, original.Tag, null, 400);
        Assert.AreEqual(original.Tag, (await f.Send()).Tag);
    }

    [TestMethod]
    public async Task CorruptStateIsNeverOverwritten()
    {
        using var f = new Fixture();
        var saved = await f.Send(UserPatch, (await f.Send()).Tag);
        var file = f.Directory.GetFiles("*.json", SearchOption.AllDirectories).Single();
        await File.WriteAllTextAsync(file.FullName, "{\"schema\":99}");
        f.Start();
        await f.Send(DevicePatch, saved.Tag, "new", 503);
        Assert.AreEqual("{\"schema\":99}", await File.ReadAllTextAsync(file.FullName));
    }
}
