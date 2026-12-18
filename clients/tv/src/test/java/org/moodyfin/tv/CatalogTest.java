package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.LibraryTest.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class CatalogTest {
    final List<String> paths = new ArrayList<>();
    String policy = ME;
    String data = "{\"Items\":[" + ITEM + "],\"TotalRecordCount\":50}";
    private Catalog service() throws Exception {
        return new Catalog(Viewer.login((path,token,body) -> {
            paths.add(path);
            if (path.startsWith("Users/Authenticate")) return new Server().login;
            if (path.equals("Users/Me")) return policy;
            assertEquals("synthetic-token",token);
            return data;
        },"viewer","example"));
    }

    @Test public void searchNeverChangesAuthorityOrQueryParameters() throws Exception {
        Catalog catalog = service();
        Catalog.Page page = catalog.read(Catalog.Query.search("A & B/日本?userId=1"));
        assertEquals(MOVIE,page.entries().get(0).id());
        String url = new Transport("https://example.test/jf").url(paths.get(2));
        assertTrue(url.startsWith("https://example.test/jf/Items?"));
        assertTrue(url.contains("%26") && url.contains("%2F") && !url.contains("userId="));
        assertThrows(IllegalArgumentException.class, () -> new Transport("https://example.test").url("Items/%2e%2e/Users"));
        assertThrows(IllegalArgumentException.class, () -> Catalog.Query.search("  "));
        assertTrue(page.more());
    }

    @Test public void drillDownUsesValidatedParentsAndCannotPlayFolders() throws Exception {
        Catalog catalog = service();
        data = "{\"Items\":[{\"Type\":\"Series\",\"Name\":\"Title\",\"Id\":\""+MOVIE+"\"}]}";
        Catalog.Query series = Catalog.Query.root(Catalog.Kind.SERIES);
        Catalog.Entry folder = catalog.read(series).entries().get(0);
        assertFalse(folder.playable());
        Catalog.Query seasons = series.child(folder);
        catalog.read(seasons);
        assertTrue(paths.get(4).startsWith("Shows/"+MOVIE+"/Seasons?"));
        data = "{\"Items\":[{\"Type\":\"Season\",\"Name\":\"One\",\"Id\":\""+OTHER+"\"}]}";
        Catalog.Query episodes = seasons.child(catalog.read(seasons).entries().get(0));
        catalog.read(episodes);
        assertTrue(paths.get(8).startsWith("Shows/"+MOVIE+"/Episodes?seasonId="+OTHER));
    }

    @Test public void nextUpAndPagesRecheckPolicyAndDropUnauthorizedItems() throws Exception {
        Catalog catalog = service();
        data = data.replace("Full", "None");
        Catalog.Query next = Catalog.Query.root(Catalog.Kind.NEXT);
        assertTrue(catalog.read(next).entries().isEmpty());
        assertTrue(paths.get(2).startsWith("Shows/NextUp?"));
        catalog.read(next.move(1));
        assertTrue(paths.get(4).contains("startIndex=20"));
        policy = ME.replace("true", "false");
        assertThrows(Transport.Status.class, () -> catalog.read(next));
        assertEquals("Users/Me",paths.get(5));
        assertEquals(6,paths.size());
    }

    @Test public void guideRequiresPositivePermissionAndExposesNoStream() throws Exception {
        Catalog catalog = service();
        Catalog.Query channels = Catalog.Query.root(Catalog.Kind.CHANNELS);
        assertTrue(catalog.read(channels).entries().isEmpty());
        assertEquals(2,paths.size());
        policy = ME.replace("\"IsDisabled\"", "\"EnableLiveTvAccess\":true,\"IsDisabled\"");
        data = "{\"Items\":[{\"Type\":\"TvChannel\",\"Id\":\""+OTHER+"\",\"Name\":\"Channel\",\"CurrentProgram\":{\"Name\":\"News\"}}]}";
        Catalog.Entry channel = catalog.read(channels).entries().get(0);
        assertFalse(channel.playable());
        assertTrue(channel.note().contains("News"));
        assertTrue(paths.get(3).startsWith("LiveTv/Channels?"));
    }

    @Test public void phrasesArePostedOnlyToAuthorizedDiscovery() throws Exception {
        Server server = new Server();
        String text = "unwatched movies under 2 hours";
        Viewer viewer = Viewer.login((path,token,body) -> {
            if (path.equals("Moodyfin/v1/discovery/query")) {
                assertEquals(text, body.optString("query"));
                assertEquals(8, body.optJSONObject("filters").optInt("limit"));
                assertFalse(body.optJSONObject("filters").has("mediaType"));
                return "{\"results\":[],\"partial\":false,\"mode\":\"deterministic\"}";
            }
            return server.send(path,token,body);
        },"viewer","example");
        Catalog.Query phrase = new Catalog.Query(Catalog.Kind.PICKS,"","",text,0);
        assertTrue(new Catalog(viewer).read(phrase).entries().isEmpty());
        assertEquals("Users/Me", server.paths.get(1));
    }

    @Test public void discoveryMustResolveCurrentNativeTitle() throws Exception {
        AtomicBoolean checked = new AtomicBoolean();
        Viewer viewer = Viewer.login((path,token,body) -> {
            if (path.startsWith("Users/Authenticate")) return new Server().login;
            if (path.equals("Users/Me")) return ME;
            if (path.equals("Items/"+MOVIE)) { checked.set(true); return ITEM; }
            assertEquals("Moodyfin/v1/discovery/query",path);
            assertEquals(120,body.optJSONObject("filters").optInt("maxRuntimeMinutes"));
            return "{\"mode\":\"deterministic\",\"partial\":false,\"results\":[{\"ref\":{\"kind\":\"external\",\"jellyfinId\":\""+OTHER+"\"}},{\"ref\":{\"kind\":\"library\",\"jellyfinId\":\""+MOVIE+"\",\"title\":\"Wrong\"},\"availability\":{\"state\":\"playable\"}}]}";
        },"viewer","example");
        Catalog.Page page = new Catalog(viewer).read(Catalog.Query.root(Catalog.Kind.SHORT));
        assertTrue(checked.get());
        assertEquals(1,page.entries().size());
        assertEquals("A film",page.entries().get(0).title());
    }
}
