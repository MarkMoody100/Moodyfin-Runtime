namespace Moodyfin.Application;

public sealed record PreferenceOwner(string Server, Guid Subject, string? Device);
public sealed record PreferenceValues(string HomeFirst, bool ReduceMotion);
public sealed record EffectivePreferences(string Revision, PreferenceValues Values, string[] LockedKeys,
    string[] EditableKeys, string[] Scopes);

// Omitted fields keep their previous value. Device "default" and explicit null motion inherit user values.
public sealed record PreferenceChange(string Scope, string? HomeFirst, bool HasMotion, bool? ReduceMotion)
{
    public static HomeError Invalid() => new(400, "invalid_preferences", "Send only supported preferences and scope.");
}

public interface IViewerPreferences
{
    EffectivePreferences Read(PreferenceOwner owner);
    EffectivePreferences Change(PreferenceOwner owner, Func<PreferenceOwner> current, PreferenceChange patch,
        string ifMatch, string idempotencyKey);
}
