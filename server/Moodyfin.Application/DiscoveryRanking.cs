namespace Moodyfin.Application;

// No ranker is registered in production. One shared slot also bounds an uncooperative local
// implementation: after timeout, further requests fall back until the original task has exited.
public sealed class DiscoveryRanking(ILocalDiscoveryRanker? ranker = null)
{
    private int busy;
    private static readonly TimeSpan Budget = TimeSpan.FromMilliseconds(250);

    internal async Task<(int[] Order, string Mode, bool Fallback)> OrderAsync(
        string query, DiscoveryEntry[] entries, CancellationToken cancellation)
    {
        var natural = Enumerable.Range(0, entries.Length).ToArray();
        if (ranker is null || query.Length == 0 || natural.Length < 2) return (natural, "deterministic", false);
        if (Interlocked.CompareExchange(ref busy, 1, 0) != 0) return (natural, "deterministic", true);

        var deadline = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
        deadline.CancelAfter(Budget);
        var titles = entries.Select(e => e.Item.Title.Length > 256 ? e.Item.Title[..256] : e.Item.Title).ToArray();
        var pending = Task.Run(async () =>
        {
            try
            {
                deadline.Token.ThrowIfCancellationRequested();
                return await ranker.RankAsync(query, titles, deadline.Token);
            }
            catch (Exception)
            {
                return Array.Empty<int>();
            }
            finally
            {
                deadline.Dispose();
                Interlocked.Exchange(ref busy, 0);
            }
        });
        try
        {
            var proposed = await pending.WaitAsync(Budget, cancellation);
            cancellation.ThrowIfCancellationRequested();
            if (proposed?.Length == natural.Length)
            {
                var order = proposed.ToArray();
                if (order.Order().SequenceEqual(natural)) return (order, "semantic", false);
            }
        }
        catch (TimeoutException)
        {
            // The linked token expires independently; never queue behind a busy provider.
        }
        return (natural, "deterministic", true);
    }
}
