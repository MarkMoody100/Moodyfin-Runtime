package org.moodyfin.tv;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT;
import static android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM;

/** A single Home presentation. The hero follows focus; artwork never moves it. */
@androidx.media3.common.util.UnstableApi
final class HomeView {
    private static final int INK = 0xff09111d;
    private static final int PAPER = 0xfff4f8ff;
    private static final int MINT = 0xff73f5ca;
    private final MainActivity activity;
    private final Screens ui;
    private final Artwork artwork;
    private final FrameLayout root;
    private final List<Button> nav = new ArrayList<>();
    private final List<List<Button>> cards = new ArrayList<>();
    private final ImageView backdrop;
    private final TextView title;
    private final TextView context;
    private final TextView synopsis;
    private Button lastCard;
    private Runnable signOut;
    private boolean closed;

    HomeView(MainActivity activity, Transport transport, Viewer viewer) {
        this.activity = activity;
        ui = new Screens(activity);
        root = new FrameLayout(activity);
        artwork = new Artwork(transport, viewer, this::revoke);
        backdrop = image();
        title = ui.label("Your library", 35, PAPER);
        context = ui.label("", 15, MINT);
        synopsis = ui.label("", 16, 0xffd4e1f0);
    }

    void show(List<Library.Row> rows, Focus focus, Screens.Open open, Map<String, Runnable> actions) {
        signOut = actions.get("Sign out");
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.BL_TR,
                new int[]{INK, 0xff15304b, 0xff266d77}));
        root.addView(backdrop, MATCH_PARENT, MATCH_PARENT);
        shade(root, LEFT_RIGHT, 0xff09111d, 0xcc09111d, 0x1809111d);
        shade(root, TOP_BOTTOM, 0xbe09111d, 0x2709111d, 0xe809111d, INK);
        LinearLayout body = stack();
        body.setPadding(dp(40), dp(18), dp(36), dp(16));
        root.addView(body, MATCH_PARENT, MATCH_PARENT);
        navigation(body, actions);
        LinearLayout hero = stack();
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        context.setLetterSpacing(.06f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(-.025f);
        for (TextView text : new TextView[]{context, title, synopsis}) {
            text.setMaxLines(text == context ? 1 : 2);
            text.setEllipsize(TextUtils.TruncateAt.END);
            hero.addView(text);
        }
        int width = activity.getResources().getDisplayMetrics().widthPixels;
        body.addView(hero, new LinearLayout.LayoutParams(Math.round(width * .64f), 0, 4));
        ScrollView shelves = new ScrollView(activity);
        shelves.setFocusable(false);
        shelves.setVerticalScrollBarEnabled(false);
        LinearLayout list = stack();
        shelves.addView(list, MATCH_PARENT, WRAP_CONTENT);
        body.addView(shelves, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 6));
        for (int r = 0; r < rows.size(); r++) rail(list, rows.get(r), r, open);
        if (rows.isEmpty()) {
            list.addView(ui.label("No movies or episodes are available for this account.", 18, PAPER));
        } else {
            Focus selected = focus == null ? new Focus(0, 0) : focus;
            lastCard = cards.get(selected.row()).get(selected.column());
        }
        Button initial = lastCard != null ? lastCard : nav.isEmpty() ? null : nav.get(0);
        if (initial != null) {
            root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View view, int l, int t, int r, int b,
                                                     int oldL, int oldT, int oldR, int oldB) {
                    view.removeOnLayoutChangeListener(this);
                    if (!closed) initial.requestFocus();
                }
            });
        }
        activity.setContentView(root);
    }

    private void navigation(LinearLayout body, Map<String, Runnable> actions) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = ui.label("MOODYFIN", 16, MINT);
        brand.setLetterSpacing(.16f);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setPadding(0, 0, dp(26), 0);
        bar.addView(brand);
        LinearLayout line = horizontal(bar);
        for (Map.Entry<String, Runnable> entry : actions.entrySet()) {
            int index = nav.size();
            Button button = ui.button(entry.getKey(), () -> { if (!closed) entry.getValue().run(); });
            button.setTextSize(15);
            button.setSingleLine();
            button.setPadding(dp(13), dp(6), dp(13), dp(6));
            button.setOnKeyListener((v, code, event) -> {
                if (closed || event.getAction() != KeyEvent.ACTION_DOWN) return false;
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT -> nearest(nav, index - 1);
                    case KeyEvent.KEYCODE_DPAD_RIGHT -> nearest(nav, index + 1);
                    case KeyEvent.KEYCODE_DPAD_DOWN -> { if (lastCard != null) lastCard.requestFocus(); }
                    default -> { return false; }
                }
                return true;
            });
            nav.add(button);
            line.addView(button);
        }
        body.addView(bar, MATCH_PARENT, WRAP_CONTENT);
    }

    private void rail(LinearLayout list, Library.Row row, int r, Screens.Open open) {
        TextView heading = ui.label(row.name(), 20, PAPER);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        list.addView(heading);
        LinearLayout line = horizontal(list);
        List<Button> buttons = new ArrayList<>();
        cards.add(buttons);
        for (int i = 0; i < row.items().size(); i++) {
            int c = i;
            Library.Item item = row.items().get(c);
            FrameLayout cover = new FrameLayout(activity);
            GradientDrawable tile = new GradientDrawable(GradientDrawable.Orientation.TR_BL,
                    new int[]{0xff367780, 0xff223857, INK});
            tile.setCornerRadius(dp(10));
            cover.setBackground(tile);
            cover.setClipToOutline(true);
            ImageView poster = image();
            cover.addView(poster, MATCH_PARENT, MATCH_PARENT);
            shade(cover, TOP_BOTTOM, 0x0009111d, 0x0009111d, 0x4409111d, 0xed09111d, INK);
            String meta = item.positionMs() > 0 ? "Resume " + Screens.time(item.positionMs())
                    : item.year() > 0 ? String.valueOf(item.year()) : item.type();
            Button card = ui.button(item.title(), () -> { if (!closed) open.item(r, c); });
            SpannableString caption = new SpannableString(item.title() + "\n" + meta);
            caption.setSpan(new RelativeSizeSpan(.84f), item.title().length() + 1, caption.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            card.setText(caption);
            card.setTextSize(16);
            card.setTextColor(PAPER);
            card.setGravity(Gravity.START | Gravity.BOTTOM);
            card.setMaxLines(3);
            card.setEllipsize(TextUtils.TruncateAt.END);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            card.setBackground(frame(false));
            card.setContentDescription(row.name() + ", " + item.title() + ", " + meta + ", Details");
            card.setOnFocusChangeListener((v, focused) -> {
                card.setBackground(frame(focused));
                if (!focused || closed) return;
                lastCard = card;
                feature(item);
            });
            card.setOnKeyListener((v, code, event) -> !closed && event.getAction() == KeyEvent.ACTION_DOWN
                    && navigate(code, r, c));
            buttons.add(card);
            cover.addView(card, MATCH_PARENT, MATCH_PARENT);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(137), dp(193));
            size.setMargins(0, dp(4), dp(13), dp(12));
            line.addView(cover, size);
            artwork.bind(poster, item.id(), false);
        }
    }

    private void feature(Library.Item item) {
        String metadata = item.type() + (item.year() > 0 ? "   ·   " + item.year() : "")
                + (item.durationMs() > 0 ? "   ·   " + Screens.time(item.durationMs()) : "");
        if (item.positionMs() > 0) metadata += "   ·   Resume at " + Screens.time(item.positionMs());
        context.setText(metadata);
        title.setText(item.title());
        String description = item.overview().isEmpty() ? "Press Select for details" : item.overview();
        synopsis.setText(description);
        artwork.bind(backdrop, item.id(), true);
    }

    private boolean navigate(int code, int r, int c) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT -> nearest(cards.get(r), c - 1);
            case KeyEvent.KEYCODE_DPAD_RIGHT -> nearest(cards.get(r), c + 1);
            case KeyEvent.KEYCODE_DPAD_UP -> nearest(r == 0 ? nav : cards.get(r - 1), r == 0 ? 0 : c);
            case KeyEvent.KEYCODE_DPAD_DOWN -> { if (r + 1 < cards.size()) nearest(cards.get(r + 1), c); }
            default -> { return false; }
        }
        return true;
    }

    private static void nearest(List<Button> buttons, int index) {
        if (!buttons.isEmpty()) buttons.get(Math.max(0, Math.min(index, buttons.size() - 1))).requestFocus();
    }

    private GradientDrawable frame(boolean focused) {
        GradientDrawable outline = new GradientDrawable();
        outline.setCornerRadius(dp(10));
        outline.setColor(focused ? 0x00000000 : 0x2809111d);
        outline.setStroke(dp(focused ? 4 : 1), focused ? MINT : 0x405d7d96);
        return outline;
    }

    private LinearLayout horizontal(LinearLayout parent) {
        HorizontalScrollView rail = new HorizontalScrollView(activity);
        rail.setFocusable(false);
        rail.setHorizontalScrollBarEnabled(false);
        LinearLayout line = new LinearLayout(activity);
        rail.addView(line);
        parent.addView(rail, MATCH_PARENT, WRAP_CONTENT);
        return line;
    }

    private LinearLayout stack() {
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private ImageView image() {
        ImageView image = new ImageView(activity);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return image;
    }

    private void shade(FrameLayout parent, GradientDrawable.Orientation direction, int... colors) {
        View tint = new View(activity);
        tint.setBackground(new GradientDrawable(direction, colors));
        parent.addView(tint, MATCH_PARENT, MATCH_PARENT);
    }

    private int dp(int value) { return ui.dp(value); }

    private void revoke() {
        close();
        if (signOut != null) signOut.run(); else activity.finish();
    }

    void close() {
        if (closed) return;
        closed = true;
        artwork.close();
        root.removeAllViews();
        nav.clear();
        cards.clear();
        lastCard = null;
        title.setText(null);
        context.setText(null);
        synopsis.setText(null);
    }
}
