package org.moodyfin.tv;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import androidx.media3.common.util.UnstableApi;
import java.util.ArrayList;
import java.util.List;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** Native title detail with persistent playback actions and a separately scrollable reading area. */
@UnstableApi
final class DetailsView {
    private static final int INK = 0xff09111d;
    private static final int MINT = 0xff73f5ca;
    private static final int PAPER = 0xfff4f8ff;
    private final MainActivity activity;
    private final Screens ui;
    private final FrameLayout root;
    private final Artwork art;
    private final ScrollView reading;
    private final List<Button> primary = new ArrayList<>();
    private final List<Button> secondary = new ArrayList<>();
    private Button anchor;
    private boolean closed;

    DetailsView(MainActivity activity, Transport transport, Viewer viewer, Runnable denied) {
        this.activity = activity;
        ui = new Screens(activity);
        root = new FrameLayout(activity);
        reading = new ScrollView(activity);
        art = new Artwork(transport, viewer, () -> {
            close();
            denied.run();
        });
    }

    void show(Library.Details details, Runnable play, Runnable restart, Runnable transcode,
              Runnable favorite, Runnable back) {
        Library.Item item = details.item();
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.BL_TR,
                new int[]{INK, 0xff163049, 0xff276875}));
        ImageView backdrop = image();
        root.addView(backdrop, MATCH_PARENT, MATCH_PARENT);
        shade(GradientDrawable.Orientation.LEFT_RIGHT, INK, 0xe609111d, 0x4609111d);
        shade(GradientDrawable.Orientation.TOP_BOTTOM, 0x2009111d, 0x7509111d, INK);
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(42), dp(24), dp(42), dp(24));
        root.addView(body, MATCH_PARENT, MATCH_PARENT);
        body.addView(ui.brand());
        LinearLayout content = new LinearLayout(activity);
        content.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(content, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        configureReading(details);
        LinearLayout.LayoutParams textSize = new LinearLayout.LayoutParams(0, MATCH_PARENT, 1);
        textSize.setMargins(0, dp(12), dp(36), dp(12));
        content.addView(reading, textSize);
        ImageView poster = image();
        poster.setAdjustViewBounds(true);
        poster.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int heightDp = activity.getResources().getConfiguration().screenHeightDp;
        int posterHeight = dp(Math.min(300, Math.max(120, heightDp / 2)));
        content.addView(poster, posterHeight * 2 / 3, posterHeight);

        boolean resume = item.positionMs() > 0;
        anchor = add(primary, resume ? "Resume at " + Screens.time(item.positionMs()) : "Play", play);
        if (resume) add(primary, "Start over", restart);
        add(secondary, "Start at 4 Mbps · no seeking", transcode);
        add(secondary, details.favorite() ? "Remove favorite" : "Add favorite", favorite);
        add(secondary, "Back", back);
        actionRow(body, primary);
        actionRow(body, secondary);
        activity.setContentView(root);
        anchor.requestFocus();
        art.bind(backdrop, item.id(), true);
        art.bind(poster, item.id(), false);
    }

    private void configureReading(Library.Details details) {
        Library.Item item = details.item();
        LinearLayout copy = new LinearLayout(activity);
        copy.setOrientation(LinearLayout.VERTICAL);
        copy.setPadding(dp(16), dp(12), dp(20), dp(12));
        TextView title = ui.label(item.title(), 34, PAPER);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(-.025f);
        copy.addView(title);
        String duration = item.durationMs() > 0 ? "  ·  " + Screens.time(item.durationMs()) : "";
        copy.addView(ui.label(details.metadata() + duration, 16, MINT));
        if (!item.overview().isEmpty()) {
            TextView synopsis = ui.label(item.overview(), 18, 0xffdce7f5);
            synopsis.setLineSpacing(dp(3), 1f);
            synopsis.setPadding(0, dp(12), 0, dp(4));
            copy.addView(synopsis);
        }
        reading.addView(copy, MATCH_PARENT, WRAP_CONTENT);
        reading.setFocusableInTouchMode(true);
        reading.setVerticalScrollBarEnabled(true);
        reading.setScrollbarFadingEnabled(false);
        reading.setBackground(readingPanel(false));
        reading.setOnFocusChangeListener((v, focused) -> v.setBackground(readingPanel(focused)));
        reading.setOnKeyListener((v, code, event) -> {
            if (closed || event.getAction() != KeyEvent.ACTION_DOWN) return false;
            int step = Math.max(dp(24), reading.getHeight() - dp(36));
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP -> reading.scrollBy(0, -step);
                case KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (reading.canScrollVertically(1)) reading.scrollBy(0, step);
                    else anchor.requestFocus();
                }
                case KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> anchor.requestFocus();
                default -> { return false; }
            }
            return true;
        });
    }

    private GradientDrawable readingPanel(boolean focused) {
        GradientDrawable panel = new GradientDrawable();
        panel.setCornerRadius(dp(12));
        panel.setColor(focused ? 0xeb0b1729 : 0x7009111d);
        if (focused) panel.setStroke(dp(3), MINT);
        return panel;
    }

    private Button add(List<Button> row, String label, Runnable action) {
        Button button = ui.button(label, () -> { if (!closed) action.run(); });
        int column = row.size();
        row.add(button);
        button.setSingleLine();
        if (row == primary) {
            button.setTextSize(19);
            button.setMinWidth(dp(160));
        }
        button.setOnKeyListener((v, code, event) -> {
            if (closed || event.getAction() != KeyEvent.ACTION_DOWN) return false;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT -> row.get(Math.max(0, column - 1)).requestFocus();
                case KeyEvent.KEYCODE_DPAD_RIGHT -> row.get(Math.min(row.size() - 1, column + 1)).requestFocus();
                case KeyEvent.KEYCODE_DPAD_UP -> {
                    if (row == secondary) anchor.requestFocus();
                    else {
                        anchor = button;
                        reading.requestFocus();
                    }
                }
                case KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (row == primary) {
                        anchor = button;
                        secondary.get(0).requestFocus();
                    }
                }
                default -> { return false; }
            }
            return true;
        });
        return button;
    }

    private void actionRow(LinearLayout body, List<Button> buttons) {
        HorizontalScrollView scroll = new HorizontalScrollView(activity);
        scroll.setFocusable(false);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout line = new LinearLayout(activity);
        for (Button button : buttons) line.addView(button);
        scroll.addView(line);
        body.addView(scroll, MATCH_PARENT, WRAP_CONTENT);
    }

    private int dp(int value) { return ui.dp(value); }

    private ImageView image() {
        ImageView result = new ImageView(activity);
        result.setScaleType(ImageView.ScaleType.CENTER_CROP);
        result.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return result;
    }

    private void shade(GradientDrawable.Orientation direction, int... colors) {
        View overlay = new View(activity);
        overlay.setBackground(new GradientDrawable(direction, colors));
        root.addView(overlay, MATCH_PARENT, MATCH_PARENT);
    }

    void close() {
        if (closed) return;
        closed = true;
        art.close();
        root.removeAllViews();
        reading.removeAllViews();
        primary.clear();
        secondary.clear();
        anchor = null;
    }
}
