using System.Security.Claims;
using System.Security.Cryptography;
using System.Text.Json;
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

public sealed class HostLibrary(string serverId, IUserManager users, ILibraryManager library, IUserDataManager userData) : IViewerLibrary
{
    // Jellyfin.Api.Constants.InternalClaimTypes is in the host, not the plugin SDK.
    public static Guid Subject(ClaimsPrincipal principal)
    {
        if (principal.Identity is not ClaimsIdentity { IsAuthenticated: true } identity
            || !bool.TryParse(identity.FindFirst("Jellyfin-IsApiKey")?.Value, out var service) || service
            || !Guid.TryParse(identity.FindFirst("Jellyfin-UserId")?.Value, out var id) || id == Guid.Empty)
            throw HomeError.Forbidden();
        return id;
    }

    public Viewer? Resolve(Guid subject)
    {
        var user = users.GetUserById(subject);
        if (user is null || user.HasPermission(PermissionKind.IsDisabled)) return null;
        var policy = users.GetUserDto(user).Policy;
        if (policy is null) return null;
        var revision = SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(new { serverId, subject, policy }));
        return new Viewer(serverId, subject, Convert.ToHexStringLower(revision), policy.IsAdministrator);
    }

    public IReadOnlyList<LibraryEntry> Read(Viewer viewer, string rowId, int candidateLimit, CancellationToken cancellation)
    {
        var user = users.GetUserById(viewer.Id);
        if (user is null || user.HasPermission(PermissionKind.IsDisabled)) throw HomeError.Forbidden();
        var resume = rowId == Home.Continue;
        // No item IDs or parent overrides: let Jellyfin constrain top parents to the user's libraries.
        var query = new InternalItemsQuery(user)
        {
            IncludeItemTypes = resume ? [BaseItemKind.Movie, BaseItemKind.Episode] : [BaseItemKind.Movie],
            Recursive = true,
            IsResumable = resume ? true : null,
            IsVirtualItem = false,
            Limit = candidateLimit,
            EnableTotalRecordCount = false,
            OrderBy = [(resume ? ItemSortBy.DatePlayed : ItemSortBy.DateCreated, SortOrder.Descending),
                (ItemSortBy.SortName, SortOrder.Ascending)]
        };
        var entries = new List<LibraryEntry>();
        foreach (var item in library.GetItemList(query, allowExternalContent: false))
        {
            cancellation.ThrowIfCancellationRequested();
            if (item is not (Movie or Episode) || !item.IsVisible(user) || item.GetPlayAccess(user) != PlayAccess.Full) continue;
            var data = resume ? userData.GetUserData(user, item) : null;
            if (resume && data is not { PlaybackPositionTicks: > 0 }) continue;
            entries.Add(new LibraryEntry(item.Id, item is Movie ? "movie" : "episode", item.Name, item.ProductionYear,
                data?.LastPlayedDate ?? item.DateCreated, data?.PlaybackPositionTicks / TimeSpan.TicksPerMillisecond));
        }
        return entries;
    }
}
