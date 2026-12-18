using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Moodyfin.Application.Requests;

// Single-host synthetic workflows only. Durable reservations are necessary but not
// sufficient to qualify a production provider. The default registration has no path.
public sealed class RequestJournal
{
    private const int MaxEntries = 1024;
    private const int MaxBytes = 4 * 1024 * 1024;
    private readonly string? path;
    private readonly SemaphoreSlim gate = new(1, 1);
    internal RowCursors Cursors { get; } = new();

    public RequestJournal() { }
    public RequestJournal(string path) => this.path = Path.GetFullPath(path);

    // Provision once in a new, private synthetic fixture directory. Opening a missing
    // or damaged journal must never implicitly replace a potentially lost reservation.
    public static void CreateNew(string path) => Store(Path.GetFullPath(path), [], replace: false);
    internal bool Permits(RequestProviderMode mode) => mode == RequestProviderMode.Synthetic && path != null;

    // Opaque identifiers are not access tokens. The caller must still pass current
    // subject, account mapping and target visibility checks on every read and replay.
    internal static string OpaqueId(RequestActor actor, int upstreamId) => Digest(new
        { actor.Viewer.ServerId, actor.Viewer.Id, actor.UserId, actor.ConfigurationRevision, upstreamId });
    private static string Digest<T>(T value) => Convert.ToHexStringLower(SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(value)));

    private sealed record State(int Schema, List<Entry> Entries);
    internal sealed record Entry(RequestActor Actor, Proposal Proposal, string ProposalKey)
    {
        [JsonIgnore] public RequestScope Scope => new(Proposal.Target.Identity, Proposal.Seasons);
        public string? SubmitKey { get; set; }
        public RequestAttempt? Attempt { get; set; }
        public Submission? Result { get; set; }
        public DateTimeOffset? CompletedAt { get; set; }
    }

    // Hold the sidecar lease across the synthetic operation, not the replaced file.
    // Each call reloads the committed state, so a failed commit cannot leak into a replay.
    internal async Task<T> RunAsync<T>(Viewer viewer, string key, TimeProvider clock, CancellationToken token,
        Func<RequestJournalSession, Task<T>> action)
    {
        if (path == null) throw Unavailable();
        if (key.Length is 0 or > 128 || key.Any(c => c is < '!' or > '~' or ','))
            throw new RequestError(400, "invalid_key", "Send one Idempotency-Key.");
        var hash = Digest(new { viewer.ServerId, viewer.Id, key });
        await gate.WaitAsync(token);
        try
        {
            using var lease = new FileStream(path + ".lock", Options(FileMode.OpenOrCreate));
            var entries = Load(path);
            var cutoff = clock.GetUtcNow().AddDays(-1);
            // Never age out an unresolved attempt. The fixed capacity fails closed
            // instead of evicting the only proof that dispatch may have happened.
            entries.RemoveAll(e => e.Attempt == null ? e.Proposal.ExpiresAt <= cutoff : e.CompletedAt <= cutoff);
            return await action(new RequestJournalSession(entries, viewer, hash, () => Store(path, entries, replace: true)));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException or InvalidDataException)
        {
            throw Unavailable();
        }
        finally
        {
            gate.Release();
        }
    }

    internal sealed class RequestJournalSession(List<Entry> entries, Viewer viewer, string key, Action commit)
    {
        private IEnumerable<Entry> Owned => entries.Where(e => e.Actor.Viewer.ServerId == viewer.ServerId && e.Actor.Viewer.Id == viewer.Id);
        internal Entry? Replay => Owned.FirstOrDefault(e => e.ProposalKey == key || e.SubmitKey == key);
        internal bool IsProposalKey(Entry entry) => entry.ProposalKey == key;
        internal Entry Find(string id) => Owned.FirstOrDefault(e => e.Proposal.ProposalId == id) ?? throw RequestError.Missing();

        internal void Add(RequestActor actor, Proposal proposal)
        {
            if (entries.Count >= MaxEntries || Owned.Count() >= 256)
                throw new RequestError(429, "request_limit", "Too many request attempts.");
            entries.Add(new Entry(actor, proposal, key));
            commit();
        }

        internal RequestAttempt Reserve(Entry entry, DateTimeOffset now)
        {
            if (entry.SubmitKey != null || Owned.Any(e => e.Attempt != null && e.Scope.Overlaps(entry.Scope)))
                throw RequestError.Conflict();
            entry.SubmitKey = key;
            entry.Attempt = new RequestAttempt(Guid.NewGuid(), entry.Actor, entry.Scope, now);
            commit(); // Must complete before any dispatch, including across process restarts.
            return entry.Attempt;
        }

        internal Submission Complete(Entry entry, Submission result, DateTimeOffset now)
        {
            entry.Result = result;
            entry.CompletedAt = now;
            commit();
            return result;
        }
    }

    private static List<Entry> Load(string file)
    {
        using var stream = File.OpenRead(file);
        if (stream.Length is <= 32 or > MaxBytes) throw Unavailable();
        var bytes = new byte[stream.Length];
        stream.ReadExactly(bytes);
        // Detect accidental corruption, not hostile replacement of a trusted local file.
        var payload = bytes.AsSpan(32);
        if (!bytes.AsSpan(0, 32).SequenceEqual(SHA256.HashData(payload))) throw Unavailable();
        var state = JsonSerializer.Deserialize<State>(payload, JsonSerializerOptions.Strict);
        if (state is not { Schema: 1, Entries.Count: <= MaxEntries }) throw Unavailable();
        var keys = new HashSet<string>();
        var proposals = new HashSet<string>();
        foreach (var entry in state.Entries)
        {
            if (entry == null || !entry.Scope.IsValid || !proposals.Add(entry.Proposal.ProposalId)
                || entry.ProposalKey.Length != 64 || !keys.Add(entry.ProposalKey)
                || (entry.SubmitKey == null) != (entry.Attempt == null)
                || (entry.SubmitKey != null && (entry.SubmitKey.Length != 64 || !keys.Add(entry.SubmitKey)))
                || (entry.Attempt is { } attempt && (attempt.Actor != entry.Actor || !entry.Scope.Matches(attempt.Scope)
                    || attempt.AttemptId == Guid.Empty || attempt.StartedAt >= entry.Proposal.ExpiresAt))
                || (entry.CompletedAt == null) != (entry.Result == null)
                || (entry.Result != null && (entry.Attempt == null || entry.Result is not { Outcome: "accepted", RequestId.Length: 64 })))
                throw Unavailable();
        }
        return state.Entries;
    }

    private static void Store(string file, List<Entry> entries, bool replace)
    {
        var bytes = JsonSerializer.SerializeToUtf8Bytes(new State(1, entries));
        if (bytes.Length > MaxBytes - 32) throw Unavailable();
        var temp = $"{file}.{Guid.NewGuid():N}.tmp";
        try
        {
            using (var stream = new FileStream(temp, Options(FileMode.CreateNew)))
            {
                stream.Write(SHA256.HashData(bytes));
                stream.Write(bytes);
                stream.Flush(flushToDisk: true);
            }
            File.Move(temp, file, overwrite: replace);
        }
        finally
        {
            File.Delete(temp);
        }
    }

    private static FileStreamOptions Options(FileMode mode)
    {
        var options = new FileStreamOptions { Mode = mode, Access = FileAccess.Write, Share = FileShare.None };
        if (!OperatingSystem.IsWindows()) options.UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite;
        return options;
    }

    private static RequestError Unavailable() => new(503, "request_journal_unavailable", "Request receipts are unavailable.");
}
