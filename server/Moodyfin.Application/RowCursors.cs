using System.Buffers.Text;
using System.Security.Cryptography;
using System.Text.Json;

namespace Moodyfin.Application;

// No user, server or item IDs are carried in cleartext. A restart invalidates the short-lived signing key.
public sealed class RowCursors
{
    private readonly byte[] key = RandomNumberGenerator.GetBytes(32);
    internal sealed record Position(int Offset, long Expires, string Context, string Snapshot);

    internal string Write(Viewer viewer, string row, string revision, DateTimeOffset now, int offset, string snapshot)
    {
        var position = new Position(offset, now.AddMinutes(5).ToUnixTimeSeconds(), Context(viewer, revision), snapshot);
        var body = JsonSerializer.SerializeToUtf8Bytes(position);
        return Base64Url.EncodeToString(body) + "." + Base64Url.EncodeToString(Sign(viewer, row, body));
    }

    internal Position Read(string token, Viewer viewer, string row, string revision, DateTimeOffset now)
    {
        if (token.Length is 0 or > 512) throw HomeError.InvalidCursor();
        try
        {
            var parts = token.Split('.');
            if (parts.Length != 2) throw HomeError.InvalidCursor();
            var body = Decode(parts[0]);
            var signature = Decode(parts[1]);
            if (!CryptographicOperations.FixedTimeEquals(signature, Sign(viewer, row, body))) throw HomeError.InvalidCursor();
            var position = JsonSerializer.Deserialize<Position>(body) ?? throw HomeError.InvalidCursor();
            if (position.Expires <= now.ToUnixTimeSeconds() || position.Context != Context(viewer, revision))
                throw HomeError.Expired();
            return position;
        }
        catch (FormatException)
        {
            throw HomeError.InvalidCursor();
        }
    }

    private static byte[] Decode(string text)
    {
        var bytes = Base64Url.DecodeFromChars(text);
        if (Base64Url.EncodeToString(bytes) != text) throw HomeError.InvalidCursor();
        return bytes;
    }

    private byte[] Sign(Viewer viewer, string row, byte[] body) => HMACSHA256.HashData(key,
        JsonSerializer.SerializeToUtf8Bytes(new { viewer.ServerId, viewer.Id, row, body }));

    private string Context(Viewer viewer, string revision) => Convert.ToHexStringLower(HMACSHA256.HashData(key,
        JsonSerializer.SerializeToUtf8Bytes(new { viewer.PolicyRevision, revision })));
}
