package dev.pocket.agent;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.BooleanSupplier;

/** Keep typed names, speech results and drafts outside the chat WebView and saved instance state. */
final class QuickScreen {
    private final Activity activity;
    private final BooleanSupplier interactive;
    private final LinearLayout column;
    private final ScrollView scroll;
    private int generation;

    QuickScreen(Activity activity, BooleanSupplier interactive) {
        this.activity = activity;
        this.interactive = interactive;
        column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        scroll = new ScrollView(activity);
        scroll.addView(column);
        scroll.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        scroll.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            column.setPadding(bars.left + dp(16), bars.top + dp(16), bars.right + dp(16), bars.bottom + dp(24));
            return insets;
        });
        activity.setContentView(scroll);
    }

    void clear() {
        generation++;
        if (scroll.getWindowInsetsController() != null)
            scroll.getWindowInsetsController().hide(WindowInsets.Type.ime());
        column.removeAllViews();
        scroll.scrollTo(0, 0);
    }

    void title(String value) {
        clear();
        TextView label = text("POCKET AGENT    /    ON DEVICE", 12, R.color.pocket_accent);
        label.setLetterSpacing(.06f);
        TextView heading = text(value, 23, R.color.pocket_ink);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setAccessibilityHeading(true);
    }

    TextView note(String value) { return text(value, 14, R.color.pocket_muted); }
    TextView detail(String value) { return text(value, 17, R.color.pocket_ink); }

    private TextView text(String value, int size, int color) {
        TextView t = new TextView(activity);
        t.setText(value);
        t.setTextColor(activity.getColor(color));
        t.setTextSize(size);
        t.setLineSpacing(dp(2), 1f);
        t.setPadding(0, dp(3), 0, dp(5));
        column.addView(t);
        return t;
    }

    EditText field(String hint, String initial, boolean multiline) {
        EditText input = new EditText(activity);
        input.setHint(hint);
        input.setText(initial);
        input.setSaveEnabled(false);
        input.setTextSize(16);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            | (multiline ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0));
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setMinLines(multiline ? 2 : 1);
        input.setMaxLines(multiline ? 5 : 1);
        input.setBackground(background(R.color.pocket_surface, true));
        add(input);
        return input;
    }

    void button(String label, boolean primary, Runnable action) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTextColor(activity.getColor(primary ? R.color.pocket_on_accent : R.color.pocket_ink));
        button.setBackground(background(primary ? R.color.pocket_accent : R.color.pocket_raised, false));
        button.setGravity(Gravity.CENTER);
        button.setFilterTouchesWhenObscured(true);
        int screen = generation;
        button.setOnClickListener(v -> {
            if (generation == screen && interactive.getAsBoolean()) action.run();
        });
        add(button);
    }

    private GradientDrawable background(int color, boolean stroke) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(activity.getColor(color));
        if (stroke) bg.setStroke(dp(1), activity.getColor(R.color.pocket_line));
        return bg;
    }

    private void add(TextView v) {
        v.setMinHeight(dp(48));
        v.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(4), 0, dp(6));
        column.addView(v, params);
    }

    private int dp(int n) { return Math.round(n * activity.getResources().getDisplayMetrics().density); }
}
