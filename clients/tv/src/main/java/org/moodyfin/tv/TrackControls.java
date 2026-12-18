package org.moodyfin.tv;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.app.Activity;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Fixed remote targets. A refresh changes labels, never the focused view's identity. */
final class TrackControls {
    private final PlayerPort player;
    private final Playback.Selection selection;
    private final View toggle;
    private final Button audio;
    private final Button captions;
    private final Button skip;
    private Segment offered;

    TrackControls(FrameLayout frame, LinearLayout panel, View toggle, PlayerPort player, Playback.Selection selection) {
        this.toggle = toggle;
        this.player = player;
        this.selection = selection;
        Screens screens = new Screens((Activity) frame.getContext());
        LinearLayout row = new LinearLayout(frame.getContext());
        row.setGravity(Gravity.CENTER);
        panel.addView(row, MATCH_PARENT, WRAP_CONTENT);
        audio = add(row, screens, () -> cycle(PlayerPort.Track.AUDIO));
        captions = add(row, screens, () -> cycle(PlayerPort.Track.CAPTIONS));
        skip = add(row, screens, this::skip);

        // Independent from the auto-hiding transport panel. Keep captions above the controls when shown.
        TextView text = screens.label("", 22, 0xffffffff);
        text.setSaveEnabled(false);
        text.setBackgroundColor(0xcc000000);
        text.setGravity(Gravity.CENTER);
        text.setMaxLines(4);
        text.setPadding(screens.dp(10), screens.dp(4), screens.dp(10), screens.dp(4));
        text.setVisibility(View.GONE);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        params.setMargins(screens.dp(44), 0, screens.dp(44), screens.dp(24));
        frame.addView(text, params);
        frame.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                text.setTranslationY(panel.getVisibility() == View.VISIBLE ? -panel.getHeight() : 0));
        player.captions(value -> {
            text.setText(value);
            text.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
        });
    }

    private static Button add(LinearLayout row, Screens screens, Runnable click) {
        Button button = screens.button("", click);
        button.setSingleLine();
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setVisibility(View.GONE);
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) button.getLayoutParams();
        params.width = 0;
        params.weight = 1;
        row.addView(button);
        return button;
    }

    private void cycle(PlayerPort.Track track) {
        player.cycle(track);
        update();
    }

    private Segment current() {
        return player.seekable() ? selection.segmentAt(player.position(), player.duration()) : null;
    }

    private void skip() {
        Segment active = current();
        if (active != null && active.equals(offered)) player.seekTo(active.endMs());
        update();
    }

    void update() {
        bind(audio, player.trackLabel(PlayerPort.Track.AUDIO));
        bind(captions, player.trackLabel(PlayerPort.Track.CAPTIONS));
        offered = current();
        bind(skip, offered == null ? null : offered.label());
    }

    private void bind(Button button, String label) {
        if (label == null) {
            if (button.hasFocus()) toggle.requestFocus();
            button.setVisibility(View.GONE);
        } else {
            if (!label.contentEquals(button.getText())) button.setText(label);
            button.setVisibility(View.VISIBLE);
        }
    }
}
