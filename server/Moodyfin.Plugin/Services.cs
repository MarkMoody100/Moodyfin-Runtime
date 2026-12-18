using MediaBrowser.Common.Configuration;
using MediaBrowser.Controller;
using MediaBrowser.Controller.Library;
using MediaBrowser.Controller.Plugins;
using Microsoft.Extensions.DependencyInjection;
using Moodyfin.Application;
using Moodyfin.JellyfinCompat;

namespace Moodyfin.Plugin;

public sealed class Services : IPluginServiceRegistrator
{
    public void RegisterServices(IServiceCollection serviceCollection, IServerApplicationHost applicationHost)
    {
        serviceCollection.AddScoped<IViewerLibrary>(sp => new HostLibrary(applicationHost.SystemId,
            sp.GetRequiredService<IUserManager>(), sp.GetRequiredService<ILibraryManager>(), sp.GetRequiredService<IUserDataManager>()));
        RegisterHome(serviceCollection, sp => sp.GetRequiredService<IApplicationPaths>().PluginConfigurationsPath, TimeProvider.System);
    }

    public static void AddHome(IServiceCollection services, string configurationDirectory, TimeProvider clock) =>
        RegisterHome(services, _ => configurationDirectory, clock);

    private static void RegisterHome(IServiceCollection services, Func<IServiceProvider, string> directory, TimeProvider clock)
    {
        services.AddSingleton<IHomeSettings>(sp => new SettingsFile(directory(sp)));
        services.AddSingleton<IViewerPreferences>(sp => new PreferenceFiles(directory(sp)));
        services.AddSingleton<RowCursors>();
        services.AddScoped<IDiscoveryCatalog, DiscoveryCatalog>();
        services.AddSingleton<DiscoveryRanking>();
        services.AddScoped<DiscoveryService>();
        Requests.RequestsRegistration.AddRequests(services);
        services.AddScoped(sp => new Home(sp.GetRequiredService<IViewerLibrary>(), sp.GetRequiredService<IHomeSettings>(),
            sp.GetRequiredService<RowCursors>(), clock));
    }
}
