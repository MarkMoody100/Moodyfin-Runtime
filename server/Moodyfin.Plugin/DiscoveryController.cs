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
[Route("Moodyfin/v1/discovery")]
public sealed class DiscoveryController(IViewerLibrary viewers, DiscoveryService discovery) : ControllerBase
{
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

    [HttpPost("query")]
    [RequestSizeLimit(4096)]
    public async Task<JsonResult> Query()
    {
        var correlationId = Guid.NewGuid().ToString("N");
        Response.Headers["X-Correlation-Id"] = correlationId;
        Response.Headers.CacheControl = "private, no-store";
        var cancellation = HttpContext.RequestAborted;
        try
        {
            var viewer = viewers.Resolve(HostLibrary.Subject(User)) ?? throw HomeError.Forbidden();
            if (!Request.HasJsonContentType() || Request.ContentLength > 4096) throw DiscoveryService.Invalid();
            DiscoveryQuery query;
            try
            {
                query = await JsonSerializer.DeserializeAsync<DiscoveryQuery>(Request.Body, Wire, cancellation)
                    ?? throw DiscoveryService.Invalid();
            }
            catch (JsonException)
            {
                throw DiscoveryService.Invalid();
            }
            var result = await discovery.QueryAsync(viewer, query, cancellation);
            return new JsonResult(result, Wire);
        }
        catch (HomeError error)
        {
            return Error(error);
        }
        catch (Exception) when (!cancellation.IsCancellationRequested)
        {
            return Error(new HomeError(503, "discovery_unavailable", "Library discovery is temporarily unavailable."));
        }

        JsonResult Error(HomeError error) => new(new { error.Code, error.Message, correlationId, retryable = error.Status == 503 }, Wire)
            { StatusCode = error.Status };
    }
}
