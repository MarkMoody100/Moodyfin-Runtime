using MediaBrowser.Common.Plugins;
using MediaBrowser.Model.Plugins;

namespace Moodyfin.Plugin;

public sealed class Plugin : BasePlugin, IHasWebPages
{
    public Plugin()
    {
        // Unlike BasePlugin<TConfig>, the non-XML base does not initialize this metadata.
        // Jellyfin reads Version immediately upon returning from the constructor.
        var assembly = typeof(Plugin).Assembly;
        SetAttributes(assembly.Location, Path.GetDirectoryName(assembly.Location)!, assembly.GetName().Version!);
    }

    public override string Name => "Moodyfin";
    public override string Description => "User-scoped home rows for Moodyfin clients.";
    public override Guid Id => new("5a56e5a2-1262-4007-95c7-2ca9cb95c097");

    public IEnumerable<PluginPageInfo> GetPages() =>
    [
        new PluginPageInfo
        {
            Name = Name,
            EmbeddedResourcePath = "Moodyfin.Plugin.Dashboard.Home.html"
        }
    ];
}
