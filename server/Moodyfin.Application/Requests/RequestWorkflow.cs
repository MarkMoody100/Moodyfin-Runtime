using System.Collections.Immutable;
using System.Security.Cryptography;
using System.Text.Json;

namespace Moodyfin.Application.Requests;

public sealed class RequestWorkflow(IViewerLibrary library, RequestConfiguration configuration, RequestJournal journal, TimeProvider clock)
{
    private IRequestAccess Access => configuration.Access ?? throw UnsafeProvider();
    private IRequestProvider Provider => configuration.Provider ?? throw UnsafeProvider();

    public void EnsureEnabled()
    {
        if (!configuration.Enabled) throw new RequestError(503, "requests_disabled", "Requests are disabled.");
        if (configuration.Access == null || !journal.Permits(Provider.Mode)) throw UnsafeProvider();
    }

    public Task<Proposal> ProposeAsync(Viewer viewer, string key, string itemKey, ImmutableArray<int> seasons, CancellationToken token) =>
        journal.RunAsync(viewer, key, clock, token, async session =>
        {
            var actor = Current(viewer, writing: true);
            var target = Resolve(actor, itemKey);
            var scope = new RequestScope(target.Identity, seasons);
            if (!scope.IsValid) throw RequestError.Invalid();
            scope = scope with { Seasons = seasons.Order().ToImmutableArray() };
            if (session.Replay is { } replay)
            {
                if (!session.IsProposalKey(replay) || replay.Proposal.Target != target || !replay.Scope.Matches(scope))
                    throw RequestError.Conflict();
                if (replay.Actor != actor) throw RequestError.Forbidden();
                if (clock.GetUtcNow() >= replay.Proposal.ExpiresAt) throw RequestError.Expired();
                return replay.Proposal;
            }
            var approval = await CheckAsync(actor, target, scope, token);
            var proposal = new Proposal(Guid.NewGuid().ToString("N"), clock.GetUtcNow().AddMinutes(5), target, scope.Seasons, approval);
            session.Add(actor, proposal);
            return proposal;
        });

    public Task<Submission> SubmitAsync(Viewer viewer, string key, string itemKey, string proposalId, bool confirmed, CancellationToken token) =>
        journal.RunAsync(viewer, key, clock, token, async session =>
        {
            var actor = Current(viewer, writing: true);
            if (!confirmed || string.IsNullOrWhiteSpace(proposalId) || proposalId.Length > 256) throw RequestError.Invalid();
            var replay = session.Replay;
            if (replay != null && (session.IsProposalKey(replay) || replay.Proposal.ProposalId != proposalId))
                throw RequestError.Conflict();
            var entry = replay ?? session.Find(proposalId);
            if (entry.Actor != actor) throw RequestError.Forbidden();
            if (itemKey != entry.Proposal.Target.ItemKey || Resolve(actor, itemKey) != entry.Proposal.Target)
                throw RequestError.Conflict();

            if (replay != null)
            {
                // Replaying an already reserved write never consumes quota or submits again.
                // Its receipt outlives the proposal so a late acknowledgement can be recovered.
                if (entry.Result != null) return entry.Result;
                return await DispatchAsync(session, entry, entry.Attempt!, reconcile: true, token);
            }
            if (entry.Attempt != null) throw RequestError.Conflict();
            if (clock.GetUtcNow() >= entry.Proposal.ExpiresAt) throw RequestError.Expired();
            var approval = await CheckAsync(actor, entry.Proposal.Target, entry.Scope, token);
            var now = clock.GetUtcNow();
            if (now >= entry.Proposal.ExpiresAt || approval != entry.Proposal.ApprovalRequired) throw RequestError.Expired();
            var attempt = session.Reserve(entry, now);
            return await DispatchAsync(session, entry, attempt, reconcile: false, token);
        });

    private async Task<bool> CheckAsync(RequestActor actor, RequestTarget target, RequestScope scope, CancellationToken token)
    {
        if (Access.LibraryContains(actor, scope)) throw AlreadyPresent();
        var eligibility = await ReadAsync(ct => Provider.EligibilityAsync(actor, scope, ct), token);
        var approval = eligibility.Decision switch
        {
            RequestDecision.ApprovalRequired => true,
            RequestDecision.Allowed => false,
            RequestDecision.Duplicate => throw AlreadyPresent(),
            RequestDecision.Denied => throw RequestError.Forbidden(),
            _ => throw RequestError.Unavailable()
        };
        if (eligibility.Remaining < Math.Max(1, scope.Seasons.Length))
            throw new RequestError(429, "quota_exceeded", "Insufficient request quota.");
        token.ThrowIfCancellationRequested();
        if (Current(actor.Viewer, writing: true) != actor || Resolve(actor, target.ItemKey) != target) throw RequestError.Forbidden();
        if (Access.LibraryContains(actor, scope)) throw AlreadyPresent();
        return approval;
    }

    private async Task<Submission> DispatchAsync(RequestJournal.RequestJournalSession session, RequestJournal.Entry entry,
        RequestAttempt attempt, bool reconcile, CancellationToken token)
    {
        ProviderRequest? result;
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(TimeSpan.FromSeconds(5));
        try
        {
            result = reconcile ? await Provider.ReconcileAsync(attempt, timeout.Token) : await Provider.SubmitAsync(attempt, timeout.Token);
        }
        catch (Exception) when (!token.IsCancellationRequested)
        {
            // Lost acknowledgement: retain the reservation, never assume a failed write.
            result = null;
        }
        token.ThrowIfCancellationRequested();
        var actor = attempt.Actor;
        if (Current(actor.Viewer, writing: true) != actor || Resolve(actor, entry.Proposal.Target.ItemKey) != entry.Proposal.Target)
            throw RequestError.Forbidden();
        if (result is not { Id: > 0 } || result.UserId != actor.UserId || !attempt.Scope.Matches(result.Scope)
            || result.State == RequestState.Unknown || !Enum.IsDefined(result.State)) return new Submission("unknown", null);
        return session.Complete(entry, new Submission("accepted", RequestJournal.OpaqueId(actor, result.Id)), clock.GetUtcNow());
    }

    public async Task<RequestPage> HistoryAsync(Viewer viewer, int limit, string? cursor, CancellationToken token)
    {
        var actor = Current(viewer);
        if (limit is < 1 or > 100) throw new RequestError(400, "invalid_limit", "Expected a limit between 1 and 100.");
        var revision = FormattableString.Invariant($"{actor.UserId}:{actor.ConfigurationRevision}");
        var now = clock.GetUtcNow();
        var position = cursor == null ? null : journal.Cursors.Read(cursor, viewer, "requests", revision, now);
        var visible = await VisibleAsync(actor, token);
        var snapshot = Convert.ToHexStringLower(SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(visible.Select(r => r.RequestId))));
        if (position != null && position.Snapshot != snapshot) throw HomeError.Expired();
        var offset = position?.Offset ?? 0;
        var items = visible.Skip(offset).Take(limit).ToArray();
        var next = offset + items.Length;
        return new RequestPage(items, next < visible.Length ? journal.Cursors.Write(viewer, "requests", revision, now, next, snapshot) : null);
    }

    public async Task<RequestRecord> StatusAsync(Viewer viewer, string id, CancellationToken token)
    {
        var actor = Current(viewer);
        if (id.Length != 64 || !id.All(char.IsAsciiHexDigitLower)) throw RequestError.Missing();
        return (await VisibleAsync(actor, token)).FirstOrDefault(r => r.RequestId == id) ?? throw RequestError.Missing();
    }

    private async Task<RequestRecord[]> VisibleAsync(RequestActor actor, CancellationToken token)
    {
        var rows = await ReadAsync(ct => Provider.HistoryAsync(actor, ct), token);
        if (rows.Count > IRequestHistory.Window) throw RequestError.Unavailable();
        if (Current(actor.Viewer) != actor) throw RequestError.Forbidden();
        var records = new List<RequestRecord>();
        var ids = new HashSet<int>();
        foreach (var row in rows)
        {
            token.ThrowIfCancellationRequested();
            if (row.UserId != actor.UserId || row.Id <= 0 || !row.Scope.IsValid || row.UpdatedAt == default) continue;
            var target = Access.Resolve(actor, row.Scope.Identity);
            if (target == null || target.Identity != row.Scope.Identity || Resolve(actor, target.ItemKey) != target) continue;
            if (!ids.Add(row.Id)) throw RequestError.Unavailable();
            var state = Enum.IsDefined(row.State) ? row.State : RequestState.Unknown;
            if (state == RequestState.Available && !Access.LibraryContains(actor, row.Scope)) state = RequestState.Unknown;
            records.Add(new(RequestJournal.OpaqueId(actor, row.Id), target, row.Scope.Seasons, state, row.UpdatedAt.ToUniversalTime()));
        }
        return records.OrderByDescending(r => r.UpdatedAt).ThenBy(r => r.RequestId, StringComparer.Ordinal).ToArray();
    }

    private RequestActor Current(Viewer viewer, bool writing = false)
    {
        EnsureEnabled();
        if (viewer.Id == Guid.Empty || string.IsNullOrWhiteSpace(viewer.ServerId) || string.IsNullOrWhiteSpace(viewer.PolicyRevision)
            || library.Resolve(viewer.Id) != viewer) throw RequestError.Forbidden();
        var actor = Access.Map(viewer);
        if (actor == null || actor.UserId <= 0 || actor.Viewer != viewer || string.IsNullOrWhiteSpace(actor.ConfigurationRevision)
            || (writing && !actor.CanRequest)) throw RequestError.Forbidden();
        return actor;
    }

    private RequestTarget Resolve(RequestActor actor, string key)
    {
        if (string.IsNullOrWhiteSpace(key) || key.Length > 256) throw RequestError.Invalid();
        var target = Access.Resolve(actor, key);
        if (target == null || target.ItemKey != key || string.IsNullOrWhiteSpace(target.Title)) throw RequestError.Missing();
        return target;
    }

    private static async Task<T> ReadAsync<T>(Func<CancellationToken, Task<T>> read, CancellationToken token) where T : class
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(TimeSpan.FromSeconds(5));
        try
        {
            return await read(timeout.Token) ?? throw RequestError.Unavailable();
        }
        catch (Exception) when (!token.IsCancellationRequested)
        {
            throw RequestError.Unavailable();
        }
    }

    private static RequestError UnsafeProvider() => new(503, "requests_not_ready", "Requests are not configured safely.");
    private static RequestError AlreadyPresent() => new(409, "already_present", "Already available or requested.");
}
