using System.Security.Claims;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Moodyfin.Application;
using Moodyfin.JellyfinCompat;

namespace Moodyfin.Plugin;

[ApiController]
[Authorize]
[Route("Moodyfin/v1/preferences")]
public sealed class PreferencesController(IViewerLibrary viewers, IViewerPreferences preferences) : ControllerBase
{
    private static readonly JsonSerializerOptions Wire = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        UnmappedMemberHandling = JsonUnmappedMemberHandling.Disallow,
        AllowDuplicateProperties = false,
        RespectNullableAnnotations = true,
        RespectRequiredConstructorParameters = true,
        MaxDepth = 6
    };
    private sealed record Payload(string Scope, Fields Values);
    private sealed record Fields(JsonElement HomeFirst = default, JsonElement ReduceMotion = default);

    [HttpGet]
    public Task<JsonResult> GetPreferences() => Respond(false);

    [HttpPatch]
    [RequestSizeLimit(4096)]
    public Task<JsonResult> ChangePreferences() => Respond(true);

    private PreferenceOwner Resolve()
    {
        var viewer = viewers.Resolve(HostLibrary.Subject(User)) ?? throw HomeError.Forbidden();
        var identity = (ClaimsIdentity)User.Identity!;
        var ids = identity.FindAll("Jellyfin-DeviceId").Select(c => c.Value).Take(2).ToArray();
        var device = ids is [var id] && !string.IsNullOrWhiteSpace(id) && id.Length <= 512 && !id.Any(char.IsControl)
            ? id : null;
        return new PreferenceOwner(viewer.ServerId, viewer.Id, device);
    }

    private async Task<JsonResult> Respond(bool patch)
    {
        var correlationId = Guid.NewGuid().ToString("N");
        Response.Headers["X-Correlation-Id"] = correlationId;
        Response.Headers.CacheControl = "private, no-store";
        try
        {
            var owner = Resolve();
            var result = patch
                ? preferences.Change(owner, Resolve, await ParseAsync(), Request.Headers.IfMatch.ToString(),
                    Request.Headers["Idempotency-Key"].ToString())
                : preferences.Read(owner);
            Response.Headers.ETag = $"\"{result.Revision}\"";
            return new JsonResult(result, Wire);
        }
        catch (HomeError error)
        {
            return new JsonResult(new { error.Code, error.Message, correlationId, retryable = error.Status == 503 }, Wire)
                { StatusCode = error.Status };
        }
        catch (Exception) when (!HttpContext.RequestAborted.IsCancellationRequested)
        {
            return new JsonResult(new { code = "preferences_unavailable", message = "Preferences are temporarily unavailable.",
                correlationId, retryable = true }, Wire) { StatusCode = 503 };
        }
    }

    private async Task<PreferenceChange> ParseAsync()
    {
        if (!Request.HasJsonContentType() || Request.ContentLength > 4096) throw PreferenceChange.Invalid();
        Payload patch;
        try
        {
            patch = await JsonSerializer.DeserializeAsync<Payload>(Request.Body, Wire, HttpContext.RequestAborted)
                ?? throw PreferenceChange.Invalid();
        }
        catch (JsonException)
        {
            throw PreferenceChange.Invalid();
        }
        var first = patch.Values.HomeFirst;
        var motion = patch.Values.ReduceMotion;
        if (patch.Scope is not ("user" or "device") || first.ValueKind is not (JsonValueKind.String or JsonValueKind.Undefined)
            || (first.ValueKind == JsonValueKind.Undefined && motion.ValueKind == JsonValueKind.Undefined))
            throw PreferenceChange.Invalid();
        var order = first.ValueKind == JsonValueKind.String ? first.GetString() : null;
        if (order is not (null or "default" or Home.Continue or Home.Latest)) throw PreferenceChange.Invalid();
        bool? reduced = motion.ValueKind switch
        {
            JsonValueKind.True => true,
            JsonValueKind.False => false,
            JsonValueKind.Undefined => null,
            JsonValueKind.Null when patch.Scope == "device" => null,
            _ => throw PreferenceChange.Invalid()
        };
        return new PreferenceChange(patch.Scope, order, motion.ValueKind != JsonValueKind.Undefined, reduced);
    }
}
