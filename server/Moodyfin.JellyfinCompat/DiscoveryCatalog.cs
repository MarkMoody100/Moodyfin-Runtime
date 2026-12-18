using Jellyfin.Data;
using Jellyfin.Data.Enums;
using Jellyfin.Database.Implementations.Enums;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Library;
using MediaBrowser.Model.Library;
using Moodyfin.Application;

namespace Moodyfin.JellyfinCompat;

public sealed class DiscoveryCatalog(IUserManager users, ILibraryManager library, IUserDataManager userData) : IDiscoveryCatalog
{
    public IReadOnlyList<DiscoveryEntry> Read(Viewer viewer, DiscoveryQuery query, int limit, CancellationToken cancellation)
    {
        var user = users.GetUserById(viewer.Id);
        if (user is null || user.HasPermission(PermissionKind.IsDisabled)) throw HomeError.Forbidden();
        var filters = query.Filters ?? new DiscoveryFilters();
        var search = new InternalItemsQuery(user)
        {
            Recursive = true,
            IsVirtualItem = false,
            IsPlaceHolder = false,
            EnableTotalRecordCount = false,
            IncludeItemTypes = filters.MediaType switch
            {
                "movie" => [BaseItemKind.Movie],
                "episode" => [BaseItemKind.Episode],
                _ => [BaseItemKind.Movie, BaseItemKind.Episode]
            },
            SearchTerm = query.Query.Length == 0 ? null : query.Query,
            IsPlayed = filters.UnwatchedOnly ? false : null,
            IsFavorite = filters.FavoritesOnly ? true : null,
            Genres = filters.Genre is null ? [] : [filters.Genre],
            Limit = limit,
            OrderBy = [(ItemSortBy.DateCreated, SortOrder.Descending), (ItemSortBy.SortName, SortOrder.Ascending)]
        };
        cancellation.ThrowIfCancellationRequested();
        var entries = new List<DiscoveryEntry>();
        foreach (var item in library.GetItemList(search, allowExternalContent: false))
        {
            cancellation.ThrowIfCancellationRequested();
            if (item is not (Movie or Episode) || !item.IsVisible(user) || item.GetPlayAccess(user) != PlayAccess.Full) continue;
            var state = userData.GetUserData(user, item);
            long? progress = state is { PlaybackPositionTicks: > 0 } ? state.PlaybackPositionTicks / TimeSpan.TicksPerMillisecond : null;
            var entry = new LibraryEntry(item.Id, item is Movie ? "movie" : "episode", item.Name, item.ProductionYear, item.DateCreated, progress);
            entries.Add(new DiscoveryEntry(entry, [.. item.Genres], item.RunTimeTicks, state?.IsFavorite == true, state?.Played == true));
        }
        return entries;
    }
}
