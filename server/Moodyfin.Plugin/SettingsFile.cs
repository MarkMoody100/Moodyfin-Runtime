using System.Collections.Immutable;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using Moodyfin.Application;

namespace Moodyfin.Plugin;

// One singleton per Jellyfin process. The state and replay receipts are one atomic unit.
internal sealed class SettingsFile(string directory) : IHomeSettings
{
    private const int History = 256;
    private readonly Lock gate = new();
    private readonly string path = Path.Combine(directory, "Moodyfin.json");
    private State? current;
    private static readonly JsonSerializerOptions Json = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        UnmappedMemberHandling = JsonUnmappedMemberHandling.Disallow,
        AllowDuplicateProperties = false,
        RespectNullableAnnotations = true,
        RespectRequiredConstructorParameters = true
    };

    private sealed record Receipt(string KeyHash, string IfMatch, AdminSettings Result);
    private sealed record State(int Schema, AdminSettings Settings, ImmutableArray<Receipt> Receipts);

    public AdminSettings Read()
    {
        lock (gate) return Load().Settings;
    }

    public AdminSettings Change(Viewer viewer, Func<Viewer?> resolveCurrent, string ifMatch, string key, RowValues values)
    {
        if (!viewer.IsAdministrator) throw HomeError.Forbidden();
        if (ifMatch.Length is < 3 or > 80 || ifMatch[0] != '"' || ifMatch[^1] != '"' || ifMatch[1..^1].Contains('"'))
            throw new HomeError(400, "invalid_revision", "Send one quoted If-Match revision.");
        if (key.Length is 0 or > 128 || key.Any(c => c is < '!' or > '~' or ','))
            throw new HomeError(400, "invalid_key", "Send one Idempotency-Key.");
        if (!Home.ValidOrder(values)) throw new HomeError(400, "invalid_settings", "Order both home rows exactly once.");

        var keyHash = Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes($"{viewer.ServerId}:{viewer.Id:N}:{key}")));
        lock (gate)
        {
            // Permissions may change while receiving the PATCH body or waiting for this lock.
            // Reauthorize the same host user before disclosing a receipt or committing a change.
            var actor = resolveCurrent();
            if (actor is not { IsAdministrator: true } || actor.Id != viewer.Id || actor.ServerId != viewer.ServerId)
                throw HomeError.Forbidden();

            var state = Load();
            var receipt = state.Receipts.FirstOrDefault(r => r.KeyHash == keyHash);
            if (receipt != null)
            {
                if (receipt.IfMatch != ifMatch || !receipt.Result.Values.RowOrder.SequenceEqual(values.RowOrder))
                    throw new HomeError(409, "idempotency_conflict", "Use a new key for a different change.");
                return receipt.Result;
            }
            if (ifMatch != $"\"{state.Settings.Revision}\"")
                throw new HomeError(412, "stale_revision", "Reload settings before editing.");

            var nextRevision = checked(long.Parse(state.Settings.Revision.AsSpan(1), System.Globalization.CultureInfo.InvariantCulture) + 1);
            var result = new AdminSettings(FormattableString.Invariant($"r{nextRevision}"), values, []);
            var receipts = state.Receipts.Add(new Receipt(keyHash, ifMatch, result));
            var next = new State(1, result, receipts.Length > History ? receipts.RemoveAt(0) : receipts);
            Store(next);
            current = next;
            return result;
        }
    }

    private State Load()
    {
        if (current != null) return current;
        try
        {
            Directory.CreateDirectory(directory);
            using var file = File.OpenRead(path);
            if (file.Length > 512 * 1024) throw Unavailable();
            var state = JsonSerializer.Deserialize<State>(file, Json);
            if (state is not { Schema: 1 } || !Valid(state.Settings) || state.Receipts.IsDefault || state.Receipts.Length > History
                || state.Receipts.Any(r => r is null || r.KeyHash.Length != 64 || !Valid(r.Result))) throw Unavailable();
            return current = state;
        }
        catch (FileNotFoundException)
        {
            return current = new State(1, new AdminSettings("r1", new RowValues([Home.Continue, Home.Latest]), []), []);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException)
        {
            throw Unavailable();
        }
    }

    private static bool Valid(AdminSettings settings) => settings.LockedKeys.IsEmpty && Home.ValidOrder(settings.Values)
        && settings.Revision.StartsWith('r') && long.TryParse(settings.Revision.AsSpan(1), System.Globalization.NumberStyles.None,
            System.Globalization.CultureInfo.InvariantCulture, out var number) && number is > 0 and < long.MaxValue;

    private void Store(State state)
    {
        var temp = path + $".{Guid.NewGuid():N}.tmp";
        try
        {
            var options = new FileStreamOptions { Mode = FileMode.CreateNew, Access = FileAccess.Write, Share = FileShare.None };
            if (!OperatingSystem.IsWindows()) options.UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite;
            try
            {
                using (var file = new FileStream(temp, options))
                {
                    JsonSerializer.Serialize(file, state, Json);
                    file.Flush(flushToDisk: true);
                }
                File.Move(temp, path, overwrite: true);
            }
            finally
            {
                File.Delete(temp);
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException)
        {
            throw Unavailable();
        }
    }

    private static HomeError Unavailable() => new(503, "settings_unavailable", "Home settings are unavailable.");
}
