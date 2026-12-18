using System.Text;
using Moodyfin.Application;
using Moodyfin.Application.Requests;
using Moodyfin.Plugin.Requests;

namespace Moodyfin.Tests.Requests;

[TestClass]
public sealed class SeerrHistoryTests
{
    private static readonly RequestActor Actor = new(new Viewer("test", Guid.NewGuid(), "v1", false), 41, "cfg1", true);

    [TestMethod]
    public async Task ScopedReadUsesOnlyMappedActorAndMapsUnfamiliarStateToUnknown()
    {
        var transport = new FixtureGet("""
            {"results":[
              {"id":101,"requestedBy":{"id":41},"status":3,"type":"movie","media":{"tmdbId":77,"mediaType":"movie"},"updatedAt":"2026-01-01T00:00:00Z"},
              {"id":102,"requestedBy":{"id":41},"status":98,"type":"tv","seasons":[{"seasonNumber":2}],"media":{"tmdbId":11,"mediaType":"tv","status":5},"updatedAt":"2026-01-01T00:00:00Z"}
            ]}
            """);
        var rows = await new SeerrHistory(transport).HistoryAsync(Actor, CancellationToken.None);
        Assert.AreEqual(Actor, transport.Actor);
        Assert.AreEqual("api/v1/request?requestedBy=41&take=200&skip=0", transport.Path);
        Assert.AreEqual(2, rows.Count);
        Assert.AreEqual(RequestState.Declined, rows[0].State);
        Assert.AreEqual(RequestState.Unknown, rows[1].State);
        Assert.AreEqual(new RequestIdentity(RequestMedia.Series, 11), rows[1].Scope.Identity);
        Assert.AreEqual(2, rows[1].Scope.Seasons.Single());
    }

    [TestMethod]
    [DataRow("{\"results\":null}")]
    [DataRow("{\"results\":[{\"id\":1}]}")]
    [DataRow("{\"results\":[{\"id\":1,\"requestedBy\":{\"id\":99},\"status\":1,\"type\":\"movie\",\"media\":{\"tmdbId\":77,\"mediaType\":\"movie\"},\"updatedAt\":\"2026-01-01T00:00:00Z\"}]}")]
    public async Task IncompleteOrForeignPageFailsClosed(string body)
    {
        var reader = new SeerrHistory(new FixtureGet(body));
        await Assert.ThrowsAsync<InvalidDataException>(() => reader.HistoryAsync(Actor, CancellationToken.None));
    }

    private sealed class FixtureGet(string json) : ISeerrScopedGet
    {
        public RequestActor? Actor { get; private set; }
        public string? Path { get; private set; }
        public Task<ReadOnlyMemory<byte>> GetAsync(RequestActor actor, string relativePath, CancellationToken token)
        {
            Actor = actor;
            Path = relativePath;
            return Task.FromResult<ReadOnlyMemory<byte>>(Encoding.UTF8.GetBytes(json));
        }
    }
}
