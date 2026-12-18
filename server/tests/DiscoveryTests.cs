using System.Reflection;
using MediaBrowser.Common.Plugins;
using MediaBrowser.Controller.Plugins;
using MediaBrowser.Model.Plugins;

[assembly: Parallelize(Scope = ExecutionScope.MethodLevel)]

namespace Moodyfin.Tests;

[TestClass]
public sealed class DiscoveryTests
{
    [TestMethod]
    public void HostCanDiscoverOnePluginAndServiceRegistrar()
    {
        var types = Assembly.Load("Moodyfin.Plugin").GetExportedTypes();
        var pluginType = types.SingleOrDefault(typeof(IPlugin).IsAssignableFrom);
        Assert.IsNotNull(pluginType);
        var plugin = (IPlugin)Activator.CreateInstance(pluginType)!;
        Assert.AreEqual("Moodyfin", plugin.Name);
        Assert.AreEqual(new Guid("5a56e5a2-1262-4007-95c7-2ca9cb95c097"), plugin.Id);
        Assert.IsNotNull(types.SingleOrDefault(typeof(IPluginServiceRegistrator).IsAssignableFrom));
    }

    [TestMethod]
    public void PluginManagerCanReadAssemblyMetadataImmediatelyAfterConstruction()
    {
        var plugin = new Plugin.Plugin();
        var assembly = plugin.GetType().Assembly;
        Assert.AreEqual(assembly.GetName().Version, plugin.Version);
        Assert.AreEqual(assembly.Location, plugin.AssemblyFilePath);
        Assert.AreEqual("0.1.0.0", plugin.Version.ToString());
        Assert.IsFalse(string.IsNullOrWhiteSpace(plugin.DataFolderPath));
    }

    [TestMethod]
    public void EmbeddedDashboardFormIsLabelledAndAnnouncesSaveResults()
    {
        var assembly = Assembly.Load("Moodyfin.Plugin");
        var type = assembly.GetExportedTypes().SingleOrDefault(typeof(IHasWebPages).IsAssignableFrom);
        Assert.IsNotNull(type);
        var plugin = (IHasWebPages)Activator.CreateInstance(type)!;
        var page = plugin.GetPages().Single(p => p.Name == "Moodyfin");
        using var stream = assembly.GetManifestResourceStream(page.EmbeddedResourcePath);
        Assert.IsNotNull(stream);
        using var reader = new StreamReader(stream);
        var html = reader.ReadToEnd();
        Assert.Contains("for=\"moodyfinOrder\"", html);
        Assert.Contains("id=\"moodyfinOrder\"", html);
        Assert.Contains("role=\"status\"", html);
        Assert.Contains("Idempotency-Key", html);
        Assert.Contains("If-Match", html);
    }
}
