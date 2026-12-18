package org.moodyfin.tv;

import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static org.moodyfin.tv.Catalog.Kind;
import static org.moodyfin.tv.Catalog.Query;

/** Navigation retains query and focus keys only. Every re-entry gets a fresh authorized page. */
final class CatalogBrowser {
    interface Host {
        void home();
        void back(Runnable action);
        void read(Callable<Catalog.Page> query, Consumer<Catalog.Page> display, Runnable retry, Runnable leave);
        void open(String id, Runnable returnHere);
        void tune(String channelId, Runnable returnHere);
    }
    enum Start { BROWSE, SEARCH, NEXT, DISCOVER }
    private final Screens ui;
    private final Catalog catalog;
    private final Host host;
    private final boolean discoveryEnabled;
    private final boolean channelsEnabled;

    CatalogBrowser(Screens ui, Library library, Host host) {
        this.ui = ui;
        this.catalog = new Catalog(library.viewer);
        this.discoveryEnabled = library.layout().discovery;
        this.channelsEnabled = library.channels();
        this.host = host;
    }

    void start(Start section) {
        switch (section) {
            case SEARCH -> search("", false);
            case NEXT -> show(Query.root(Kind.NEXT), host::home, "");
            case DISCOVER, BROWSE -> menu(section, null);
        }
    }

    private LinearLayout page(String title, Runnable back) {
        host.back(back);
        LinearLayout body = ui.page();
        body.setGravity(Gravity.TOP);
        LinearLayout header = new LinearLayout(body.getContext());
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView text = ui.label(title, 26, 0xfff4f8ff);
        text.setSingleLine();
        text.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(text, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        header.addView(ui.button("Back", back));
        body.addView(header, MATCH_PARENT, WRAP_CONTENT);
        return body;
    }

    private void menu(Start section, Kind restore) {
        boolean discovery = section == Start.DISCOVER;
        LinearLayout body = page(discovery ? "Discover" : "Browse your library", host::home);
        Kind[] kinds;
        if (discovery) {
            kinds = discoveryEnabled ? new Kind[]{Kind.PICKS, Kind.SHORT, Kind.UNWATCHED, Kind.RECENT}
                    : new Kind[]{Kind.UNWATCHED, Kind.RECENT};
        } else {
            kinds = channelsEnabled ? new Kind[]{Kind.MOVIES, Kind.SERIES, Kind.FAVORITES, Kind.COLLECTIONS, Kind.PLAYLISTS, Kind.CHANNELS}
                    : new Kind[]{Kind.MOVIES, Kind.SERIES, Kind.FAVORITES, Kind.COLLECTIONS, Kind.PLAYLISTS};
        }
        body.addView(ui.label(discovery ? "Find something to watch from your library."
                : "Choose a section. Only titles available to your account appear here.", 16, 0xffbdd1e4));
        LinearLayout line = null;
        for (int i = 0; i < kinds.length; i++) {
            Kind kind = kinds[i];
            if (i % 2 == 0) line = line(body);
            Button tile = ui.button(kind.label, () -> show(Query.root(kind), () -> menu(section, kind), ""));
            tile.setMinHeight(ui.dp(76));
            line.addView(tile, cell());
            if (kind == (restore == null ? kinds[0] : restore)) focus(tile);
        }
        if (discovery && discoveryEnabled) body.addView(ui.button("Find by description", () -> search("", true)));
    }

    private void search(String text, boolean phrase) {
        LinearLayout body = page(phrase ? "Find by description" : "Search your library",
                phrase ? () -> menu(Start.DISCOVER, null) : host::home);
        if (phrase) body.addView(ui.label("Try “unwatched movies under 2 hours” or “episodes after 2020”.", 16, 0xffbdd1e4));
        EditText input = new EditText(body.getContext());
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint(phrase ? "Describe a movie or episode" : "Movie, series or episode title");
        input.setHintTextColor(0xffbdd1e4);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        ui.interactive(input, true);
        input.setText(text);
        input.setSelection(text.length());
        body.addView(input, MATCH_PARENT, WRAP_CONTENT);
        Runnable submit = () -> {
            String term = input.getText().toString().trim();
            if (term.isEmpty()) { input.setError("Enter a title"); input.requestFocus(); return; }
            InputMethodManager ime = input.getContext().getSystemService(InputMethodManager.class);
            if (ime != null) ime.hideSoftInputFromWindow(input.getWindowToken(), 0);
            Query query = phrase ? new Query(Kind.PICKS, "", "", term, 0) : Query.search(term);
            show(query, () -> search(term, phrase), "");
        };
        input.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            submit.run();
            return true;
        });
        body.addView(ui.button("Search", submit));
        focus(input);
    }

    private void show(Query query, Runnable back, String restoreId) {
        host.read(() -> catalog.read(query), results -> render(query, results, back, restoreId),
                () -> show(query, back, restoreId), back);
    }

    private void render(Query query, Catalog.Page page, Runnable back, String restoreId) {
        LinearLayout body = page(query.label(), back);
        if (!page.summary().isEmpty()) body.addView(ui.label(page.summary(), 16, 0xffbdd1e4));
        LinearLayout controls = line(body);
        controls.addView(ui.label("Page " + (query.page() + 1), 16, 0xff73f5ca), cell());
        if (query.kind() == Kind.GUIDE && !page.entries().isEmpty()) {
            controls.addView(ui.button("Watch live", () -> host.tune(query.parent(), () -> show(query, back, restoreId))));
        }
        if (query.page() > 0) controls.addView(ui.button("Previous", () -> show(query.move(-1), back, "")));
        if (page.more()) controls.addView(ui.button("Next page", () -> show(query.move(1), back, "")));
        if (page.entries().isEmpty()) {
            String message = switch (query.kind()) {
                case CHANNELS, GUIDE -> "No authorized channels or schedule available.";
                case SEARCH -> "No matching titles. Go back to change your search.";
                default -> "No titles available here.";
            };
            body.addView(ui.label(message, 18, 0xffbdd1e4));
            Button leave = ui.button("Return", back);
            body.addView(leave);
            focus(leave);
            return;
        }
        Button target = null;
        LinearLayout line = null;
        int i = 0;
        for (Catalog.Entry entry : page.entries()) {
            if (i++ % 2 == 0) line = line(body);
            Runnable returnHere = () -> show(query, back, entry.id());
            Button card = ui.button(entry.title() + "\n" + entry.note(), () -> {
                if (entry.playable()) host.open(entry.id(), returnHere);
                else if (entry.type().equals("Program")) {
                    host.back(returnHere);
                    ui.notice(entry.title() + "\n" + entry.note(), null, returnHere);
                }
                else {
                    try { show(query.child(entry), returnHere, ""); }
                    catch (Transport.Status invalid) { back.run(); }
                }
            });
            card.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            card.setMinHeight(ui.dp(79));
            card.setMaxLines(3);
            card.setEllipsize(TextUtils.TruncateAt.END);
            card.setContentDescription(entry.title() + ", " + entry.note());
            line.addView(card, cell());
            if (target == null || entry.id().equals(restoreId)) target = card;
        }
        if (i % 2 == 1) line.addView(new View(body.getContext()), cell());
        focus(target);
    }

    private static LinearLayout line(LinearLayout parent) {
        LinearLayout line = new LinearLayout(parent.getContext());
        line.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(line, MATCH_PARENT, WRAP_CONTENT);
        return line;
    }

    private LinearLayout.LayoutParams cell() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1);
        params.setMargins(0, ui.dp(5), ui.dp(12), ui.dp(5));
        return params;
    }

    private static void focus(View view) {
        view.post(() -> { if (view.isAttachedToWindow()) view.requestFocus(); });
    }
}
