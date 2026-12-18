package org.moodyfin.tv;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import java.util.Locale;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** Native, remote-first layouts; row content and screen instances live only for this activity. */
final class Screens {
    interface Credentials { void submit(String server, String name, String password); }
    interface Open { void item(int row, int column); }
    private static final int INK = 0xff0b1220;
    private static final int PANEL = 0xff202f46;
    private static final int ACCENT = 0xff73f5ca;
    private static final int TEXT = 0xfff1f5fb;
    private static final int SECONDARY = 0xffbdd1e4;
    private static final int ALERT = 0xffffbea3;
    private static final int[] FOCUSED = {android.R.attr.state_focused};
    private static final int[] DEFAULT = {};
    private final Activity activity;

    Screens(Activity activity) { this.activity = activity; }

    int dp(int size) { return Math.round(size * activity.getResources().getDisplayMetrics().density); }

    private GradientDrawable rounded(int color, int border, int width) {
        GradientDrawable result = new GradientDrawable();
        result.setCornerRadius(dp(10));
        result.setColor(color);
        result.setStroke(dp(width), border);
        return result;
    }

    void interactive(TextView view, boolean field) {
        StateListDrawable state = new StateListDrawable();
        state.addState(FOCUSED, rounded(field ? INK : ACCENT, field ? ACCENT : TEXT, 3));
        state.addState(DEFAULT, rounded(PANEL, 0xff41526b, 1));
        view.setBackground(state);
        view.setPadding(dp(16), dp(10), dp(16), dp(10));
        view.setTextColor(new ColorStateList(new int[][]{FOCUSED, DEFAULT}, new int[]{field ? TEXT : INK, TEXT}));
        view.setTextSize(17);
        view.setMinHeight(dp(48));
        view.setFocusable(true);
        // The TV IME can leave the window in touch mode. Restore the target before the first key.
        view.setFocusableInTouchMode(true);
        view.setSaveEnabled(false);
        view.setStateListAnimator(null);
    }

    TextView label(String value, int size, int color) {
        TextView text = new TextView(activity);
        text.setText(value);
        text.setTextColor(color);
        text.setTextSize(size);
        text.setPadding(0, dp(4), 0, dp(4));
        return text;
    }

    Button button(String name, Runnable click) {
        Button button = new Button(activity);
        interactive(button, false);
        button.setAllCaps(false);
        button.setText(name);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setOnClickListener(v -> click.run());
        button.setLayoutParams(spaced(WRAP_CONTENT));
        return button;
    }

    private LinearLayout.LayoutParams spaced(int width) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, WRAP_CONTENT);
        params.setMargins(0, dp(5), dp(12), dp(5));
        return params;
    }

    private LinearLayout stack() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout page() {
        ScrollView scroll = new ScrollView(activity);
        scroll.setFocusable(false);
        scroll.setFillViewport(true);
        scroll.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        scroll.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xff12283a, INK, INK}));
        LinearLayout body = stack();
        body.setGravity(Gravity.CENTER_VERTICAL);
        body.setPadding(dp(44), dp(24), dp(44), dp(24));
        scroll.addView(body, MATCH_PARENT, WRAP_CONTENT);
        activity.setContentView(scroll);
        return body;
    }

    TextView brand() {
        TextView title = label("MOODYFIN", 16, ACCENT);
        title.setLetterSpacing(.16f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        return title;
    }

    private EditText input(LinearLayout parent, int id, int next, String title, int variation) {
        TextView name = label(title, 15, SECONDARY);
        name.setLabelFor(id);
        parent.addView(name);
        EditText field = new EditText(activity);
        field.setId(id);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | variation);
        field.setSingleLine();
        field.setNextFocusDownId(next);
        field.setNextFocusForwardId(next);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | (id == R.id.password ? EditorInfo.IME_ACTION_DONE : EditorInfo.IME_ACTION_NEXT));
        field.setHintTextColor(SECONDARY);
        interactive(field, true);
        parent.addView(field, MATCH_PARENT, WRAP_CONTENT);
        return field;
    }

    void login(String base, String message, Credentials onSubmit, java.util.function.Consumer<String> quick) {
        LinearLayout body = page();
        LinearLayout split = new LinearLayout(activity);
        split.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(split, MATCH_PARENT, WRAP_CONTENT);
        LinearLayout intro = stack();
        intro.setPadding(0, 0, dp(34), 0);
        intro.addView(brand());
        intro.addView(label("Sign in to Jellyfin", 32, TEXT));
        intro.addView(label("Use your trusted HTTPS address, including any server path.\n\nLeaving the app signs you out.", 17, SECONDARY));
        split.addView(intro, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 4));
        LinearLayout form = stack();
        split.addView(form, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 5));
        EditText server = input(form, R.id.server, R.id.username, "Server address", InputType.TYPE_TEXT_VARIATION_URI);
        server.setHint("https://example.org/jf");
        server.setText(base);
        server.setSelection(base.length());
        EditText name = input(form, R.id.username, R.id.password, "Username", InputType.TYPE_TEXT_VARIATION_NORMAL);
        EditText password = input(form, R.id.password, R.id.submit, "Password", InputType.TYPE_TEXT_VARIATION_PASSWORD);
        name.setNextFocusUpId(R.id.server);
        password.setNextFocusUpId(R.id.username);
        Button submit = button("Sign in", () -> {
            String secret = password.getText().toString();
            password.getText().clear();
            InputMethodManager keyboard = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            keyboard.hideSoftInputFromWindow(form.getWindowToken(), 0);
            onSubmit.submit(server.getText().toString().trim(), name.getText().toString().trim(), secret);
        });
        submit.setId(R.id.submit);
        submit.setNextFocusUpId(R.id.password);
        password.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            submit.requestFocus();
            return true;
        });
        LinearLayout choices = new LinearLayout(activity);
        choices.addView(submit);
        choices.addView(button("Quick Connect", () -> {
            password.getText().clear();
            quick.accept(server.getText().toString().trim());
        }));
        form.addView(choices);
        if (!message.isEmpty()) {
            TextView error = label(message, 16, ALERT);
            error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            form.addView(error);
        }
        (base.isEmpty() ? server : name).requestFocus();
    }

    void homeSettings(String first, java.util.function.Consumer<String> save, Runnable back) {
        LinearLayout body = page();
        body.addView(brand());
        body.addView(label("First row on Home", 28, TEXT));
        body.addView(label("Choose your account default. A device override takes priority on that TV.", 16, SECONDARY));
        String[] ids = {"default", Companion.CONTINUE, Companion.LATEST};
        String[] names = {"Use server order", "Continue Watching", "Latest Movies"};
        for (int i = 0; i < ids.length; ++i) {
            String id = ids[i];
            Button choice = button(names[i] + (id.equals(first) ? "  ·  Current" : ""), () -> save.accept(id));
            body.addView(choice);
            if (id.equals(first)) choice.requestFocus();
        }
        body.addView(button("Back", back));
    }

    void notice(String message, Runnable retry, Runnable back) {
        LinearLayout body = page();
        body.addView(brand());
        TextView description = label(message, 24, TEXT);
        description.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(description);
        Button leave = button("Back", back);
        if (retry != null) {
            Button again = button("Try again", retry);
            body.addView(again);
            again.requestFocus();
        }
        body.addView(leave);
        if (retry == null) leave.requestFocus();
    }

    static String time(long ms) {
        long seconds = ms / 1000;
        return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    final class Controls {
        final FrameLayout frame = new FrameLayout(activity);
        private final LinearLayout panel = stack();
        private final TextView position = label("Preparing direct play…", 16, TEXT);
        private final Button toggle;
        private final Button rewind;
        private final Button forward;
        private TrackControls tracks;

        void bind(PlayerPort player, Playback.Selection selection) {
            tracks = new TrackControls(frame, panel, toggle, player, selection);
        }

        Controls(Runnable pause, Runnable previous, Runnable next, Runnable stop) {
            frame.setBackgroundColor(0xff000000);
            panel.setBackgroundColor(0xed0b1220);
            panel.setGravity(Gravity.CENTER);
            panel.setPadding(dp(28), dp(12), dp(28), dp(24));
            panel.addView(position);
            LinearLayout buttons = new LinearLayout(activity);
            rewind = button("-10 s", previous);
            toggle = button("Pause", pause);
            forward = button("+10 s", next);
            buttons.addView(rewind);
            buttons.addView(toggle);
            buttons.addView(forward);
            buttons.addView(button("Stop", stop));
            panel.addView(buttons);
            frame.addView(panel, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));
            activity.setContentView(frame);
            toggle.requestFocus();
        }

        void update(PlayerPort player) {
            position.setText(activity.getString(player.seekable() ? R.string.timeline : R.string.fixed_timeline,
                    time(player.position()), time(player.duration())));
            toggle.setText(player.paused() ? R.string.play : R.string.pause);
            rewind.setEnabled(player.seekable());
            forward.setEnabled(player.seekable());
            if (tracks != null) tracks.update();
        }

        boolean visible() { return panel.getVisibility() == View.VISIBLE; }
        void hide() { panel.setVisibility(View.GONE); }
        void show() {
            if (visible()) return;
            panel.setVisibility(View.VISIBLE);
            toggle.requestFocus();
        }
    }
}
