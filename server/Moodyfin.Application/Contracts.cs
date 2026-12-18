using System.Collections.Immutable;

namespace Moodyfin.Application;

public sealed record Viewer(string ServerId, Guid Id, string PolicyRevision, bool IsAdministrator);
public sealed record LibraryEntry(Guid Id, string MediaType, string Title, int? Year, DateTime SortDate, long? ProgressMs);

// A request-scoped port. The subject must already have been authenticated by the host.
public interface IViewerLibrary
{
    Viewer? Resolve(Guid subject);
    IReadOnlyList<LibraryEntry> Read(Viewer viewer, string rowId, int candidateLimit, CancellationToken cancellation);
}

public sealed record RowValues(ImmutableArray<string> RowOrder);
public sealed record AdminSettings(string Revision, RowValues Values, ImmutableArray<string> LockedKeys);
public interface IHomeSettings
{
    AdminSettings Read();
    AdminSettings Change(Viewer viewer, Func<Viewer?> resolveCurrent, string ifMatch, string key, RowValues values);
}

public sealed record Preferences(string Revision, RowValues Values, string[] LockedKeys, string[] EditableKeys);
public sealed record Capability(string Id, string Status);
public sealed record RowDescriptor(string RowId, string Kind, string Title, string Source, int Order, int PageSize);
public sealed record Bootstrap(string ServerId, string ContractMin, string ContractMax, string PolicyRevision,
    Capability[] Capabilities, RowDescriptor[] Rows, Preferences Preferences, string[] Navigation);
public sealed record ItemRef(string Kind, string ItemKey, string MediaType, string Title, int? Year, string JellyfinId);
public sealed record Availability(string State);
public sealed record Card(ItemRef Ref, Availability Availability, string[] AllowedActions, long? ProgressMs);
public sealed record RowPage(string RowId, string Revision, Card[] Items, string? NextCursor, bool Partial, DateTimeOffset AsOf);
