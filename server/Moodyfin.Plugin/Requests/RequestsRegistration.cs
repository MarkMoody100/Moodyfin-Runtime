using Microsoft.Extensions.DependencyInjection;
using Moodyfin.Application;
using Moodyfin.Application.Requests;

namespace Moodyfin.Plugin.Requests;

public static class RequestsRegistration
{
    public static void AddRequests(IServiceCollection services)
    {
        // No upstream transport, credentials or provider is installed by the plugin.
        services.AddSingleton(new RequestConfiguration());
        services.AddSingleton<RequestJournal>();
        services.AddScoped(sp => new RequestWorkflow(sp.GetRequiredService<IViewerLibrary>(),
            sp.GetRequiredService<RequestConfiguration>(), sp.GetRequiredService<RequestJournal>(),
            sp.GetService<TimeProvider>() ?? TimeProvider.System));
    }
}
