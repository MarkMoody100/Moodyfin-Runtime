using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Moodyfin.Application;

public sealed class HomeError(int status, string code, string message) : Exception(message)
{
    public int Status { get; } = status;
    public string Code { get; } = code;
    public static HomeError Forbidden() => new(403, "forbidden", "A current, authorized user is required.");
    public static HomeError Expired() => new(409, "cursor_expired", "Refresh this row.");
    public static HomeError InvalidCursor() => new(400, "invalid_cursor", "Invalid row cursor.");
}

public sealed class Home(IViewerLibrary library, IHomeSettings settings, RowCursors cursors, TimeProvider clock)
{
    public const string Continue = "jellyfin.continue";
    public const string Latest = "jellyfin.latest";
    public const int PageSize = 20;
    public const int CandidateLimit = 200;

    public static bool ValidOrder(RowValues values) => values.RowOrder is [Continue, Latest] or [Latest, Continue];

    public Bootstrap Bootstrap(Viewer viewer)
    {
        var state = settings.Read();
        var rows = state.Values.RowOrder.Select((id, index) => id switch
        {
            Continue => new RowDescriptor(id, "continueWatching", "Continue Watching", "jellyfin", index, PageSize),
            Latest => new RowDescriptor(id, "horizontalCards", "Latest Movies", "jellyfin", index, PageSize),
            _ => throw new InvalidDataException()
        }).ToArray();
        return new Bootstrap(viewer.ServerId, "1.0", "1.0", viewer.PolicyRevision,
            [new Capability("jellyfin.rows", "ready"), new Capability("jellyfin.discovery", "ready"),
             new Capability("viewer.preferences", "ready"), new Capability("seerr.requests", "disabled")], rows,
            new Preferences(state.Revision, state.Values, [], []), ["home", "library", "search", "discovery"]);
    }

    public RowPage Page(Viewer viewer, string rowId, int limit, string? cursor, CancellationToken cancellation)
    {
        if (rowId is not (Continue or Latest)) throw new HomeError(404, "not_found", "Row not found.");
        if (limit is < 1 or > 100) throw new HomeError(400, "invalid_limit", "Expected a limit between 1 and 100.");
        var revision = settings.Read().Revision;
        var now = clock.GetUtcNow();
        var previous = cursor is null ? null : cursors.Read(cursor, viewer, rowId, revision, now);
        cancellation.ThrowIfCancellationRequested();
        var entries = library.Read(viewer, rowId, CandidateLimit, cancellation)
            .OrderByDescending(entry => entry.SortDate)
            .ThenBy(entry => entry.Id)
            .DistinctBy(entry => entry.Id)
            .Take(CandidateLimit)
            .ToArray();
        var snapshot = Convert.ToHexStringLower(SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(entries.Select(e => e.Id))));
        if (previous is not null && snapshot != previous.Snapshot) throw HomeError.Expired();

        int offset = previous?.Offset ?? 0;
        var items = entries.Skip(offset).Take(limit).Select(e => ToCard(viewer.ServerId, e)).ToArray();
        var end = offset + items.Length;
        var next = end < entries.Length ? cursors.Write(viewer, rowId, revision, now, end, snapshot) : null;
        return new RowPage(rowId, revision, items, next, false, now);
    }

    public static Card ToCard(string serverId, LibraryEntry entry)
    {
        var id = entry.Id.ToString("N");
        var key = Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes($"library:{serverId}:{id}")));
        var reference = new ItemRef("library", key, entry.MediaType, entry.Title, entry.Year, id);
        return new Card(reference, new Availability("playable"), ["play"], entry.ProgressMs);
    }
}
