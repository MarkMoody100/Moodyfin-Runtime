using System.Globalization;
using System.Text.Json;
using System.Text.Json.Serialization;
using MediaBrowser.Common.Api;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Moodyfin.Application;
using Moodyfin.JellyfinCompat;

namespace Moodyfin.Plugin;

[ApiController]
[Authorize]
[Route("Moodyfin/v1")]
public sealed class HomeController(IViewerLibrary library, Home home, IHomeSettings settings) : ControllerBase
{
    private sealed record Patch(RowValues Values);
    private static readonly JsonSerializerOptions Wire = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        UnmappedMemberHandling = JsonUnmappedMemberHandling.Disallow,
        AllowDuplicateProperties = false,
        RespectNullableAnnotations = true,
        RespectRequiredConstructorParameters = true,
        MaxDepth = 8
    };

    [HttpGet("bootstrap")]
    public Task<JsonResult> Bootstrap() => Respond(viewer => Task.FromResult<object>(home.Bootstrap(viewer)));

    [HttpGet("rows/{rowId}")]
    public Task<JsonResult> Row([FromRoute] string rowId) => Respond(viewer =>
    {
        var limit = Home.PageSize;
        if (Request.Query.TryGetValue("limit", out var size) && !int.TryParse(size.ToString(), NumberStyles.None, CultureInfo.InvariantCulture, out limit))
            throw new HomeError(400, "invalid_limit", "Expected an integer limit.");
        var cursor = Request.Query.TryGetValue("cursor", out var value) ? value.ToString() : null;
        return Task.FromResult<object>(home.Page(viewer, rowId, limit, cursor, HttpContext.RequestAborted));
    });

    [HttpGet("admin/settings")]
    [Authorize(Policy = Policies.RequiresElevation)]
    public Task<JsonResult> Settings() => Respond(_ => Task.FromResult<object>(settings.Read()), admin: true);

    [HttpPatch("admin/settings")]
    [Authorize(Policy = Policies.RequiresElevation)]
    [RequestSizeLimit(4096)]
    public Task<JsonResult> Change() => Respond(async viewer =>
    {
        if (!Request.HasJsonContentType()) throw InvalidSettings();
        Patch? patch;
        try
        {
            patch = await JsonSerializer.DeserializeAsync<Patch>(Request.Body, Wire, HttpContext.RequestAborted);
        }
        catch (JsonException)
        {
            throw InvalidSettings();
        }
        if (patch is null) throw InvalidSettings();
        return settings.Change(viewer, ResolveCurrent, Request.Headers.IfMatch.ToString(),
            Request.Headers["Idempotency-Key"].ToString(), patch.Values);
    }, admin: true);

    private Viewer? ResolveCurrent() => library.Resolve(HostLibrary.Subject(User));

    private async Task<JsonResult> Respond(Func<Viewer, Task<object>> action, bool admin = false)
    {
        var correlationId = Guid.NewGuid().ToString("N");
        Response.Headers["X-Correlation-Id"] = correlationId;
        Response.Headers.CacheControl = "private, no-store";
        try
        {
            var viewer = ResolveCurrent() ?? throw HomeError.Forbidden();
            if (admin && !viewer.IsAdministrator) throw HomeError.Forbidden();
            var result = await action(viewer);
            if (result is AdminSettings state) Response.Headers.ETag = $"\"{state.Revision}\"";
            return new JsonResult(result, Wire);
        }
        catch (HomeError error)
        {
            return new JsonResult(new { error.Code, error.Message, correlationId, retryable = error.Status == 503 }, Wire)
                { StatusCode = error.Status };
        }
        catch (Exception) when (!HttpContext.RequestAborted.IsCancellationRequested)
        {
            return new JsonResult(new { code = "internal_error", message = "Could not complete the request.", correlationId, retryable = false }, Wire)
                { StatusCode = 500 };
        }
    }

    private static HomeError InvalidSettings() => new(400, "invalid_settings", "Send only values.rowOrder.");
}
