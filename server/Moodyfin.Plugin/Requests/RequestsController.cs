using System.Collections.Immutable;
using System.Globalization;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Moodyfin.Application;
using Moodyfin.Application.Requests;
using Moodyfin.JellyfinCompat;

namespace Moodyfin.Plugin.Requests;

[ApiController]
[Authorize]
[Route("Moodyfin/v1")]
public sealed class RequestsController(IViewerLibrary library, RequestWorkflow workflow) : ControllerBase
{
    private sealed record Command(string Type, string TargetKey, JsonElement Parameters);
    private sealed record Selection(ImmutableArray<int> Seasons = default);
    private sealed record Confirmation(string ProposalId, bool Confirmed);
    private static readonly JsonSerializerOptions Wire = new(JsonSerializerOptions.Strict)
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        MaxDepth = 8
    };

    [HttpPost("actions")]
    [RequestSizeLimit(4096)]
    public Task<JsonResult> PostAction() => Respond(async (viewer, correlationId, token) =>
    {
        if (!Request.HasJsonContentType() || Request.ContentLength > 4096) throw Malformed();
        var key = Request.Headers["Idempotency-Key"].ToString();
        Command command;
        try
        {
            command = await JsonSerializer.DeserializeAsync<Command>(Request.Body, Wire, token) ?? throw Malformed();
            if (command.Parameters.ValueKind != JsonValueKind.Object) throw Malformed();
            switch (command.Type)
            {
                case "request.propose":
                    var selection = command.Parameters.Deserialize<Selection>(Wire) ?? throw Malformed();
                    var seasons = selection.Seasons.IsDefault ? ImmutableArray<int>.Empty : selection.Seasons;
                    var proposal = await workflow.ProposeAsync(viewer, key, command.TargetKey, seasons, token);
                    return new
                    {
                        outcome = "proposed", correlationId, proposal.ProposalId, proposal.ExpiresAt,
                        item = Item(proposal.Target), proposal.Seasons, proposal.ApprovalRequired
                    };
                case "request.submit":
                    var confirmation = command.Parameters.Deserialize<Confirmation>(Wire) ?? throw Malformed();
                    var result = await workflow.SubmitAsync(viewer, key, command.TargetKey, confirmation.ProposalId, confirmation.Confirmed, token);
                    return new { result.Outcome, result.RequestId, correlationId };
                default:
                    throw RequestError.Invalid();
            }
        }
        catch (JsonException)
        {
            throw Malformed();
        }
    });

    [HttpGet("requests")]
    public Task<JsonResult> History() => Respond(async (viewer, _, token) =>
    {
        var limit = 20;
        if (Request.Query.TryGetValue("limit", out var value) && !int.TryParse(value.ToString(), NumberStyles.None, CultureInfo.InvariantCulture, out limit))
            throw new RequestError(400, "invalid_limit", "Expected an integer limit.");
        var cursor = Request.Query.TryGetValue("cursor", out var position) ? position.ToString() : null;
        var page = await workflow.HistoryAsync(viewer, limit, cursor, token);
        return new { items = page.Items.Select(Record).ToArray(), page.NextCursor };
    });

    [HttpGet("requests/{requestId}")]
    public Task<JsonResult> Status([FromRoute] string requestId) => Respond(async (viewer, _, token) =>
        Record(await workflow.StatusAsync(viewer, requestId, token)));

    private static object Item(RequestTarget target) => new
    {
        kind = "external", target.ItemKey, target.Title,
        mediaType = target.Identity.Media == RequestMedia.Movie ? "movie" : "series",
        externalNamespace = "tmdb", externalId = target.Identity.TmdbId.ToString(CultureInfo.InvariantCulture)
    };

    private static object Record(RequestRecord record) => new
    {
        record.RequestId, item = Item(record.Target), record.Seasons, record.UpdatedAt,
        state = JsonNamingPolicy.CamelCase.ConvertName(record.State.ToString()), allowedActions = Array.Empty<string>()
    };

    private async Task<JsonResult> Respond(Func<Viewer, string, CancellationToken, Task<object>> action)
    {
        var correlationId = Guid.NewGuid().ToString("N");
        Response.Headers["X-Correlation-Id"] = correlationId;
        Response.Headers.CacheControl = "private, no-store";
        try
        {
            var subject = HostLibrary.Subject(User);
            var viewer = library.Resolve(subject);
            if (viewer == null || viewer.Id != subject) throw RequestError.Forbidden();
            workflow.EnsureEnabled();
            return new JsonResult(await action(viewer, correlationId, HttpContext.RequestAborted), Wire);
        }
        catch (RequestError error)
        {
            return Failure(error.Status, error.Code, error.Message, error.Retryable);
        }
        catch (HomeError error)
        {
            return Failure(error.Status, error.Code, error.Message, false);
        }
        catch (Exception) when (!HttpContext.RequestAborted.IsCancellationRequested)
        {
            return Failure(500, "internal_error", "Could not complete the request.", false);
        }

        JsonResult Failure(int status, string code, string message, bool retryable) =>
            new(new { code, message, correlationId, retryable }, Wire) { StatusCode = status };
    }

    private static RequestError Malformed() => new(400, "invalid_action", "Send a typed request action and parameters.");
}
