using System.Collections.Immutable;

namespace Moodyfin.Application.Requests;

public enum RequestMedia { Unknown, Movie, Series }
public enum RequestDecision { Unknown, Denied, Duplicate, Allowed, ApprovalRequired }
public enum RequestProviderMode { Unqualified, Synthetic, Production }
public enum RequestState { Unknown, PendingApproval, Approved, Processing, PartiallyAvailable, Available, Declined, Cancelled, Failed }

// A mapping is specific to one server, effective policy, upstream account and configuration revision.
public sealed record RequestActor(Viewer Viewer, int UserId, string ConfigurationRevision, bool CanRequest);
public sealed record RequestIdentity(RequestMedia Media, int TmdbId);
public sealed record RequestTarget(RequestIdentity Identity, string ItemKey, string Title);
public sealed record RequestEligibility(RequestDecision Decision, int Remaining);
public sealed record RequestScope(RequestIdentity Identity, ImmutableArray<int> Seasons)
{
    public bool IsValid => Identity.TmdbId > 0 && !Seasons.IsDefault && Identity.Media switch
    {
        RequestMedia.Movie => Seasons.IsEmpty,
        RequestMedia.Series => Seasons.Length is > 0 and <= 100 && Seasons.All(n => n >= 0)
            && Seasons.Distinct().Count() == Seasons.Length,
        _ => false
    };

    internal bool Matches(RequestScope other) => Identity == other.Identity && other.IsValid && Seasons.SequenceEqual(other.Seasons.Order());
    internal bool Overlaps(RequestScope other) => Identity == other.Identity && (Seasons.IsEmpty || Seasons.Intersect(other.Seasons).Any());
}

// No free-form provider, account, URL, title or media ID comes from the action payload.
public interface IRequestAccess
{
    RequestActor? Map(Viewer viewer);
    RequestTarget? Resolve(RequestActor actor, string itemKey);
    RequestTarget? Resolve(RequestActor actor, RequestIdentity identity);
    bool LibraryContains(RequestActor actor, RequestScope scope);
}

public sealed record ProviderRequest(int Id, int UserId, RequestScope Scope, RequestState State, DateTimeOffset UpdatedAt);
public sealed record RequestAttempt(Guid AttemptId, RequestActor Actor, RequestScope Scope, DateTimeOffset StartedAt);

public interface IRequestHistory
{
    const int Window = 200;
    Task<IReadOnlyList<ProviderRequest>> HistoryAsync(RequestActor actor, CancellationToken token);
}

public interface IRequestProvider : IRequestHistory
{
    RequestProviderMode Mode { get; }
    Task<RequestEligibility> EligibilityAsync(RequestActor actor, RequestScope scope, CancellationToken token);
    Task<ProviderRequest?> SubmitAsync(RequestAttempt attempt, CancellationToken token);
    // Read-only. Return null unless the original submission is positively identified.
    Task<ProviderRequest?> ReconcileAsync(RequestAttempt attempt, CancellationToken token);
}

public sealed record RequestConfiguration(bool Enabled = false, IRequestAccess? Access = null, IRequestProvider? Provider = null);
public sealed record Proposal(string ProposalId, DateTimeOffset ExpiresAt, RequestTarget Target, ImmutableArray<int> Seasons, bool ApprovalRequired);
public sealed record Submission(string Outcome, string? RequestId);
public sealed record RequestRecord(string RequestId, RequestTarget Target, ImmutableArray<int> Seasons, RequestState State, DateTimeOffset UpdatedAt);
public sealed record RequestPage(RequestRecord[] Items, string? NextCursor);

public sealed class RequestError(int status, string code, string message, bool retryable = false) : Exception(message)
{
    public int Status { get; } = status;
    public string Code { get; } = code;
    public bool Retryable { get; } = retryable;
    public static RequestError Invalid() => new(422, "invalid_action", "Invalid request action or scope.");
    public static RequestError Forbidden() => new(403, "forbidden", "A current, authorized user is required.");
    public static RequestError Missing() => new(404, "not_found", "Request or item not found.");
    internal static RequestError Unavailable() => new(503, "provider_unavailable", "Requests temporarily unavailable.", true);
    internal static RequestError Conflict() => new(409, "idempotency_conflict", "Use the original action and key.");
    internal static RequestError Expired() => new(409, "proposal_expired", "Review a new proposal.");
}
