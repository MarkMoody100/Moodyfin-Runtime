using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
using Moodyfin.Application;

namespace Moodyfin.Plugin;

// Separate, bounded files keep replay history, device overrides and user defaults in one transaction.
internal sealed class PreferenceFiles(string configurationDirectory) : IViewerPreferences
{
    private const int MaxDevices = 64;
    private const int History = 128;
    private readonly string directory = Path.Combine(configurationDirectory, "Moodyfin.preferences");
    private readonly Lock[] gates = Enumerable.Range(0, 32).Select(_ => new Lock()).ToArray();
    private static readonly JsonSerializerOptions Json = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        UnmappedMemberHandling = JsonUnmappedMemberHandling.Disallow,
        AllowDuplicateProperties = false,
        RespectRequiredConstructorParameters = true,
        RespectNullableAnnotations = true,
        MaxDepth = 10
    };

    private sealed record Overrides(string? HomeFirst, bool? ReduceMotion)
    {
        public static Overrides Empty { get; } = new(null, null);
        public Overrides Apply(PreferenceChange patch) => new(patch.HomeFirst switch
        {
            null => HomeFirst,
            "default" => null,
            _ => patch.HomeFirst
        }, patch.HasMotion ? patch.ReduceMotion : ReduceMotion);
    }

    private sealed record Receipt(string Key, string Fingerprint, string Revision, PreferenceValues Result);
    private sealed record State(int Schema, long Version, Overrides User, Dictionary<string, Overrides> Devices, List<Receipt> Receipts);

    private static string Digest(object value) => Convert.ToHexStringLower(SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(value)));
    private static string Account(PreferenceOwner owner) => Digest(new { owner.Server, owner.Subject });
    private static string? Device(PreferenceOwner owner) => owner.Device == null ? null : Digest(owner);
    private Lock Gate(string account) => gates[account[0] % gates.Length];

    public EffectivePreferences Read(PreferenceOwner owner)
    {
        var account = Account(owner);
        lock (Gate(account)) return Effective(Load(account), account, Device(owner));
    }

    public EffectivePreferences Change(PreferenceOwner owner, Func<PreferenceOwner> current, PreferenceChange patch,
        string ifMatch, string idempotencyKey)
    {
        if (patch.Scope == "device" && owner.Device == null)
            throw new HomeError(403, "device_scope_unavailable", "This session has no device scope.");
        if (ifMatch.Length is < 3 or > 96 || ifMatch[0] != '"' || ifMatch[^1] != '"' || ifMatch[1..^1].Contains('"'))
            throw new HomeError(400, "invalid_revision", "Send one quoted If-Match revision.");
        if (idempotencyKey.Length is 0 or > 128 || idempotencyKey.Any(c => c is < '!' or > '~' or ','))
            throw new HomeError(400, "invalid_key", "Send one Idempotency-Key.");

        var account = Account(owner);
        var device = Device(owner);
        var key = Digest(new { account, device, idempotencyKey });
        var fingerprint = Digest(new { patch, ifMatch });
        lock (Gate(account))
        {
            if (current() != owner) throw HomeError.Forbidden();
            var state = Load(account);
            var replay = state.Receipts.FirstOrDefault(r => r.Key == key);
            if (replay != null)
            {
                if (replay.Fingerprint != fingerprint)
                    throw new HomeError(409, "idempotency_conflict", "Use a new key for a different change.");
                return Response(replay.Revision, replay.Result, device);
            }
            if (ifMatch != $"\"{Effective(state, account, device).Revision}\"")
                throw new HomeError(412, "stale_revision", "Reload preferences before editing.");

            if (patch.Scope == "user") state = state with { User = state.User.Apply(patch) };
            else
            {
                var overrides = state.Devices.GetValueOrDefault(device!, Overrides.Empty).Apply(patch);
                if (overrides == Overrides.Empty) state.Devices.Remove(device!);
                else state.Devices[device!] = overrides;
                if (state.Devices.Count > MaxDevices)
                    throw new HomeError(409, "device_limit", "Clear unused device preferences before adding another.");
            }
            state = state with { Version = checked(state.Version + 1) };
            var result = Effective(state, account, device);
            state.Receipts.Add(new Receipt(key, fingerprint, result.Revision, result.Values));
            if (state.Receipts.Count > History) state.Receipts.RemoveAt(0);
            Save(account, state);
            return result;
        }
    }

    private static EffectivePreferences Effective(State state, string account, string? device)
    {
        var local = device == null ? Overrides.Empty : state.Devices.GetValueOrDefault(device, Overrides.Empty);
        var values = new PreferenceValues(local.HomeFirst ?? state.User.HomeFirst ?? "default",
            local.ReduceMotion ?? state.User.ReduceMotion ?? false);
        return Response(Digest(new { account, device, state.Version }), values, device);
    }

    private static EffectivePreferences Response(string revision, PreferenceValues values, string? device) =>
        new(revision, values, [], ["homeFirst", "reduceMotion"], device == null ? ["user"] : ["user", "device"]);

    private State Load(string account)
    {
        try
        {
            Directory.CreateDirectory(directory);
            using var file = File.OpenRead(Path.Combine(directory, account + ".json"));
            if (file.Length > 256 * 1024) throw new InvalidDataException();
            var state = JsonSerializer.Deserialize<State>(file, Json);
            if (state is not { Schema: 1, Version: > 0 } || state.Devices.Count > MaxDevices || state.Receipts.Count > History
                || state.Devices.Values.Append(state.User).Any(v => v is null || v.HomeFirst is not (null or Home.Latest or Home.Continue))
                || state.Receipts.Any(r => r is null || r.Result.HomeFirst is not ("default" or Home.Continue or Home.Latest)))
                throw new InvalidDataException();
            return state;
        }
        catch (FileNotFoundException)
        {
            return new State(1, 0, Overrides.Empty, [], []);
        }
    }

    private void Save(string account, State state)
    {
        var path = Path.Combine(directory, account + ".json");
        var temp = path + $".{Guid.NewGuid():N}.tmp";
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
}
