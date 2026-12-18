using System.Collections.Immutable;
using System.Text.Json;
using Moodyfin.Application.Requests;

namespace Moodyfin.Plugin.Requests;

// Only a test transport is supplied. A future host must bind the verified upstream
// identity and enforce approved origin, no redirects, byte limit and deadline itself.
public interface ISeerrScopedGet
{
    Task<ReadOnlyMemory<byte>> GetAsync(RequestActor actor, string relativePath, CancellationToken token);
}

// Unregistered read-only adapter for Seerr GET /api/v1/request. Never retry with an
// admin identity. The requestedBy query is a filter, not proof of ownership.
public sealed class SeerrHistory(ISeerrScopedGet transport) : IRequestHistory
{
    private sealed record Page(Row[] Results);
    private sealed record User(int Id);
    private sealed record Media(int TmdbId, string MediaType, int? Status = null);
    private sealed record Season(int SeasonNumber);
    private sealed record Row(int Id, User RequestedBy, int Status, string Type, Media Media, DateTimeOffset UpdatedAt,
        Season[]? Seasons = null, bool Is4k = false);
    private static readonly JsonSerializerOptions Wire = new()
    {
        AllowDuplicateProperties = false,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        RespectNullableAnnotations = true,
        RespectRequiredConstructorParameters = true,
        MaxDepth = 24
    };

    public async Task<IReadOnlyList<ProviderRequest>> HistoryAsync(RequestActor actor, CancellationToken token)
    {
        if (actor.UserId <= 0 || actor.Viewer.Id == Guid.Empty || string.IsNullOrWhiteSpace(actor.Viewer.ServerId)
            || string.IsNullOrWhiteSpace(actor.Viewer.PolicyRevision) || string.IsNullOrWhiteSpace(actor.ConfigurationRevision))
            throw new InvalidDataException();
        var path = FormattableString.Invariant($"api/v1/request?requestedBy={actor.UserId}&take={IRequestHistory.Window}&skip=0");
        var payload = await transport.GetAsync(actor, path, token);
        token.ThrowIfCancellationRequested();
        if (payload.Length is 0 or > 1048576) throw new InvalidDataException();
        try
        {
            var rows = JsonSerializer.Deserialize<Page>(payload.Span, Wire)?.Results;
            if (rows == null || rows.Length > IRequestHistory.Window) throw new InvalidDataException();
            var result = new List<ProviderRequest>();
            foreach (var row in rows)
            {
                if (row == null || row.Id <= 0 || row.RequestedBy.Id != actor.UserId || row.Type != row.Media.MediaType
                    || row.UpdatedAt == default || row.Seasons?.Any(s => s == null) == true) throw new InvalidDataException();
                if (row.Is4k) continue; // No qualified separate edition identity yet.
                var media = row.Type switch { "movie" => RequestMedia.Movie, "tv" => RequestMedia.Series, _ => RequestMedia.Unknown };
                var seasons = row.Seasons?.Select(s => s.SeasonNumber).Order().ToImmutableArray() ?? [];
                var scope = new RequestScope(new(media, row.Media.TmdbId), seasons);
                if (!scope.IsValid) throw new InvalidDataException();
                var state = row.Status switch
                {
                    1 => RequestState.PendingApproval,
                    2 when row.Media.Status == 3 => RequestState.Processing,
                    2 when row.Media.Status == 4 => RequestState.PartiallyAvailable,
                    2 => RequestState.Approved,
                    3 => RequestState.Declined,
                    4 => RequestState.Failed,
                    5 => RequestState.Available, // Workflow additionally requires an authorized library match.
                    _ => RequestState.Unknown
                };
                result.Add(new(row.Id, actor.UserId, scope, state, row.UpdatedAt.ToUniversalTime()));
            }
            return result;
        }
        catch (JsonException)
        {
            throw new InvalidDataException();
        }
    }
}
