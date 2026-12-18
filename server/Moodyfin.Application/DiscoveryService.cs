namespace Moodyfin.Application;

public sealed class DiscoveryService(IViewerLibrary viewers, IDiscoveryCatalog catalog, DiscoveryRanking ranking)
{
    internal const int Window = 100;

    public static HomeError Invalid() => new(400, "invalid_discovery_query", "Check the discovery query and filters.");

    public async Task<DiscoveryResult> QueryAsync(Viewer admission, DiscoveryQuery input, CancellationToken cancellation)
    {
        var f = input.Filters ?? new DiscoveryFilters();
        if (input.Query.Length > 256 || input.Query.Any(char.IsControl) || input.ConversationId?.Length > 128
            || f.MediaType is not (null or "movie" or "episode") || f.Limit is < 1 or > 50
            || f.YearFrom is < 1 or > 9999 || f.YearTo is < 1 or > 9999 || f.YearFrom > f.YearTo
            || f.MaxRuntimeMinutes is < 1 or > 1440
            || f.Genre is { } genre && (genre.Length > 64 || string.IsNullOrWhiteSpace(genre) || genre.Any(char.IsControl)))
            throw Invalid();
        f = f with { Genre = f.Genre?.Trim() };
        var text = input.Query.Trim();
        var phrase = DiscoveryPhrase.Parse(text);
        // Push only compatible constraints into the native query. Keep the full structured
        // filter and the language rules separate so neither can weaken the other.
        var query = phrase is null ? new DiscoveryQuery(text, f) : new DiscoveryQuery("", f with
        {
            MediaType = f.MediaType ?? phrase.MediaType,
            UnwatchedOnly = f.UnwatchedOnly || phrase.Unwatched,
            FavoritesOnly = f.FavoritesOnly || phrase.Favorite
        });

        // Refresh after body parsing. Repeat the same scoped native query after ranking instead of
        // doing unscoped lookups by ID, which would lose Jellyfin's top-parent restrictions.
        Viewer Current() => viewers.Resolve(admission.Id) is { } now && now == admission ? now : throw HomeError.Forbidden();
        DiscoveryEntry[] Read()
        {
            cancellation.ThrowIfCancellationRequested();
            return catalog.Read(Current(), query, Window, cancellation).Take(Window)
                .Where(e => Matches(e, query.Query, f) && (phrase == null || phrase.Matches(e)))
                .DistinctBy(e => e.Item.Id).ToArray();
        }

        var entries = Read().OrderByDescending(e => e.Item.Title.Equals(query.Query, StringComparison.OrdinalIgnoreCase))
            .ThenByDescending(e => e.Item.Title.StartsWith(query.Query, StringComparison.OrdinalIgnoreCase))
            .ThenByDescending(e => e.Favorite).ThenByDescending(e => e.Item.ProgressMs > 0)
            .ThenBy(e => e.Played).ThenByDescending(e => e.Item.SortDate).ThenBy(e => e.Item.Id).ToArray();
        var (order, mode, fallback) = await ranking.OrderAsync(query.Query, entries, cancellation);
        var authorized = entries.Length == 0 ? [] : Read().ToDictionary(e => e.Item.Id);
        var cards = order.Select(i => entries[i].Item.Id).Where(authorized.ContainsKey).Take(f.Limit)
            .Select(id => Enrich(admission.ServerId, authorized[id], query.Query.Length > 0)).ToArray();
        Current();
        cancellation.ThrowIfCancellationRequested();
        var refinements = phrase?.Rules ?? [];
        if (cards.Length == 0) refinements.Add("Try a shorter title or fewer filters.");
        return new DiscoveryResult(cards, mode, fallback || entries.Length == Window, [.. refinements]);
    }

    private static bool Matches(DiscoveryEntry entry, string text, DiscoveryFilters filters)
    {
        var item = entry.Item;
        return item.Id != Guid.Empty && !string.IsNullOrWhiteSpace(item.Title)
            && item.Title.Contains(text, StringComparison.OrdinalIgnoreCase)
            && (filters.MediaType is null || item.MediaType == filters.MediaType)
            && (filters.Genre is null || entry.Genres.Contains(filters.Genre, StringComparer.OrdinalIgnoreCase))
            && (filters.YearFrom is null || item.Year >= filters.YearFrom)
            && (filters.YearTo is null || item.Year <= filters.YearTo)
            && (filters.MaxRuntimeMinutes is null || entry.RuntimeTicks is > 0 && entry.RuntimeTicks <= filters.MaxRuntimeMinutes * TimeSpan.TicksPerMinute)
            && (!filters.UnwatchedOnly || !entry.Played) && (!filters.FavoritesOnly || entry.Favorite);
    }

    // All-or-nothing grammar: an optional qualifier, a media noun or genre, then one
    // optional range. If any tokens are left over, keep the entire literal title search.
    private sealed record DiscoveryPhrase(string? MediaType, string? Genre, bool Unwatched, bool Favorite,
        int? UnderMinutes, int? From, int? To, List<string> Rules)
    {
        public static DiscoveryPhrase? Parse(string text)
        {
            var words = text.ToLowerInvariant().Split(' ', StringSplitOptions.RemoveEmptyEntries);
            if (words.Length < 2) return null;
            var rules = new List<string>();
            var unseen = words[0] == "unwatched";
            var favorite = words[0] is "favorite" or "favourite";
            if (unseen) rules.Add("Unwatched");
            if (favorite) rules.Add("Favorites");
            var i = unseen || favorite ? 1 : 0;
            var genre = words[i] switch
            {
                "sci-fi" or "scifi" => "Science Fiction",
                "comedy" or "comedies" => "Comedy",
                "drama" or "dramas" => "Drama",
                "action" => "Action",
                _ => null
            };
            if (genre != null)
            {
                i++;
                rules.Add(genre);
            }
            var media = words.ElementAtOrDefault(i) switch
            {
                "movies" or "movie" or "films" or "film" => "movie",
                "episodes" or "episode" => "episode",
                _ => null
            };
            if (media != null)
            {
                i++;
                rules.Add(media == "movie" ? "Movies" : "Episodes");
            }
            else if (genre == null) return null;

            int? under = null, from = null, to = null;
            switch (words[i..])
            {
                case []:
                    break;
                case ["under", var amount, var unit] when Number(amount, out var n):
                    under = unit switch
                    {
                        "hour" or "hours" when n <= 24 => n * 60,
                        "minute" or "minutes" when n <= 1440 => n,
                        _ => null
                    };
                    if (under == null) return null;
                    rules.Add($"Under {under} minutes");
                    break;
                case ["after", var year] when Year(year, out var y) && y < 9999:
                    from = y + 1;
                    rules.Add($"After {y}");
                    break;
                case ["from", var first, "to", var last] when Year(first, out var a) && Year(last, out var b) && a <= b:
                    from = a;
                    to = b;
                    rules.Add($"{a} to {b}");
                    break;
                default:
                    return null;
            }
            return new DiscoveryPhrase(media, genre, unseen, favorite, under, from, to, rules);
        }

        private static bool Number(string token, out int value) => int.TryParse(token, System.Globalization.NumberStyles.None,
            System.Globalization.CultureInfo.InvariantCulture, out value) && value > 0;
        private static bool Year(string token, out int value) => Number(token, out value) && token.Length == 4;

        public bool Matches(DiscoveryEntry entry) =>
            (MediaType == null || entry.Item.MediaType == MediaType)
            && (!Unwatched || !entry.Played) && (!Favorite || entry.Favorite)
            && (Genre == null || entry.Genres.Any(g => string.Equals(g, Genre, StringComparison.OrdinalIgnoreCase)
                || Genre == "Science Fiction" && string.Equals(g, "Sci-Fi", StringComparison.OrdinalIgnoreCase)))
            && (UnderMinutes == null || entry.RuntimeTicks is > 0 && entry.RuntimeTicks < UnderMinutes * TimeSpan.TicksPerMinute)
            && (From == null || entry.Item.Year >= From) && (To == null || entry.Item.Year <= To);
    }

    private static DiscoveryCard Enrich(string serverId, DiscoveryEntry entry, bool titleMatch)
    {
        var card = Home.ToCard(serverId, entry.Item);
        var badges = new List<string>();
        if (entry.Favorite) badges.Add("Favorite");
        if (entry.Item.ProgressMs > 0) badges.Add("In progress");
        else if (entry.Played) badges.Add("Watched");
        else badges.Add("Unwatched");
        var reason = entry.Favorite ? "One of your Jellyfin favorites."
            : entry.Item.ProgressMs > 0 ? "Continue where you left off."
            : titleMatch ? "Title matches your search."
            : entry.Played ? "Watch again from your library." : "Not yet watched in your library.";
        return new DiscoveryCard(card.Ref, card.Availability, card.AllowedActions, card.ProgressMs, [.. badges], reason);
    }
}
