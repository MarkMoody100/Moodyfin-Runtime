namespace Moodyfin.Application;

public sealed record DiscoveryQuery(string Query, DiscoveryFilters? Filters = null, string? ConversationId = null);

/// <summary>
/// Optional filters on POST /Moodyfin/v1/discovery/query. Example:
/// {"query":"","filters":{"mediaType":"movie","genre":"Drama","yearFrom":1990,"yearTo":2026,
/// "maxRuntimeMinutes":120,"unwatchedOnly":true,"favoritesOnly":false,"limit":12}}.
/// An empty query requests personalized home picks. A nonempty query matches title text.
/// Years are inclusive (1-9999), runtime is 1-1440 minutes, mediaType is movie or episode,
/// genre is an exact case-insensitive name of at most 64 characters and limit is 1-50.
/// </summary>
public sealed record DiscoveryFilters(string? MediaType = null, string? Genre = null, int? YearFrom = null,
    int? YearTo = null, int? MaxRuntimeMinutes = null, bool UnwatchedOnly = false, bool FavoritesOnly = false, int Limit = 20);

public sealed record DiscoveryEntry(LibraryEntry Item, string[] Genres, long? RuntimeTicks, bool Favorite, bool Played);

public interface IDiscoveryCatalog
{
    // Always scope the native query to the current host user, also on the final verification pass.
    IReadOnlyList<DiscoveryEntry> Read(Viewer viewer, DiscoveryQuery query, int limit, CancellationToken cancellation);
}

public sealed record DiscoveryCard(ItemRef Ref, Availability Availability, string[] AllowedActions,
    long? ProgressMs, string[] Badges, string Reason);
public sealed record DiscoveryResult(DiscoveryCard[] Results, string Mode, bool Partial, string[] Refinements);

// Optional in-process reranking only. Receives scoped titles, never an identity, host handle or action.
public interface ILocalDiscoveryRanker
{
    Task<int[]> RankAsync(string query, IReadOnlyList<string> titles, CancellationToken cancellation);
}
