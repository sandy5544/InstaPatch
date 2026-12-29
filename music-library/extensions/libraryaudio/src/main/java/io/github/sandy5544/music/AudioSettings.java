package io.github.sandy5544.music;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

final class AudioSettings implements View.OnAttachStateChangeListener, Runnable {
    private final View bar;
    private final Rect bounds = new Rect();
    private final int[] origin = new int[2];
    private FrameLayout host;
    private TextView chip;

    private static int dp(Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("personal_library_audio", Context.MODE_PRIVATE);
    }

    static void load(Context context) {
        SharedPreferences saved = prefs(context);
        List<String> sources = new ArrayList<>();
        if (saved.getBoolean("enabled", false)) {
            for (int i = 0; i < SourcePolicy.MAX_SOURCES; i++) {
                String url = saved.getString("url" + i, "");
                if (!url.isEmpty() && saved.getBoolean("use" + i, false)) sources.add(url);
            }
        }
        ExternalAudio.configure(sources);
    }

    AudioSettings(View bar) {
        this.bar = bar;
        bar.addOnAttachStateChangeListener(this);
    }

    @Override public void onViewAttachedToWindow(View view) {
        View content = view.getRootView().findViewById(android.R.id.content);
        if (!(content instanceof FrameLayout)) return;
        host = (FrameLayout) content;
        Context context = view.getContext();
        chip = new TextView(context);
        chip.setTextColor(Color.WHITE);
        chip.setTextSize(12);
        chip.setSingleLine();
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setGravity(Gravity.CENTER);
        int pad = dp(context, 10);
        chip.setPadding(pad, pad / 2, pad, pad / 2);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xe6282828);
        background.setCornerRadius(dp(context, 16));
        chip.setBackground(background);
        chip.setOnClickListener(v -> show(context));
        chip.setVisibility(View.GONE);
        view.post(this);
    }

    @Override public void onViewDetachedFromWindow(View view) {
        bar.removeCallbacks(this);
        if (host != null && chip != null) host.removeView(chip);
        host = null;
        chip = null;
    }

    @Override public void run() {
        if (host == null || chip == null || !bar.isAttachedToWindow()) return;
        if (host.getWindowVisibility() == View.VISIBLE && bar.isShown()
                && bar.getGlobalVisibleRect(bounds) && bounds.width() > dp(bar.getContext(), 200)) {
            if (chip.getParent() == null) host.addView(chip, new FrameLayout.LayoutParams(-2, -2));
            String text = ExternalAudio.badge();
            if (!text.contentEquals(chip.getText())) {
                chip.setText(text);
                chip.setContentDescription("Audio sources. " + text);
            }
            host.getLocationInWindow(origin);
            chip.setMaxWidth(bounds.width() / 2);
            chip.setX(bounds.centerX() - origin[0] - chip.getMeasuredWidth() / 2f);
            chip.setY(bounds.bottom - origin[1]);
            chip.setVisibility(View.VISIBLE);
        } else {
            chip.setVisibility(View.GONE);
        }
        bar.postDelayed(this, 500);
    }

    private static void show(Context context) {
        SharedPreferences saved = prefs(context);
        ScrollView scroll = new ScrollView(context);
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(context, 20);
        panel.setPadding(pad, pad / 2, pad, 0);
        scroll.addView(panel);
        TextView status = new TextView(context);
        status.setText(ExternalAudio.status());
        panel.addView(status);
        CheckBox master = new CheckBox(context);
        master.setText("Use my authorised audio libraries");
        master.setChecked(saved.getBoolean("enabled", false));
        panel.addView(master);
        TextView explanation = new TextView(context);
        explanation.setText("Enabled servers receive the artist and song title. Put your preferred "
                + "library first. Lossless is tried before high quality. YouTube Music continues "
                + "streaming, so this uses extra data. Enter HTTPS base URLs without passwords.");
        panel.addView(explanation);
        EditText[] urls = new EditText[SourcePolicy.MAX_SOURCES];
        CheckBox[] use = new CheckBox[urls.length];
        for (int i = 0; i < urls.length; i++) {
            CheckBox toggle = use[i] = new CheckBox(context);
            toggle.setText("Library " + (i + 1));
            toggle.setChecked(saved.getBoolean("use" + i, false));
            panel.addView(toggle);
            EditText input = urls[i] = new EditText(context);
            input.setHint("HTTPS library URL");
            input.setSingleLine();
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            input.setText(saved.getString("url" + i, ""));
            panel.addView(input);
        }

        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle("External audio sources").setView(scroll)
                .setNegativeButton("Cancel", null).setPositiveButton("Save", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            SharedPreferences.Editor edit = saved.edit().putBoolean("enabled", master.isChecked());
            List<String> active = new ArrayList<>();
            for (int i = 0; i < urls.length; i++) {
                String url = urls[i].getText().toString().trim();
                try {
                    if (!url.isEmpty()) url = SourcePolicy.base(url);
                } catch (IllegalArgumentException invalid) {
                    urls[i].setError("Enter an HTTPS base URL without credentials or query parameters");
                    urls[i].requestFocus();
                    return;
                }
                boolean enabled = use[i].isChecked() && !url.isEmpty();
                if (enabled && active.contains(url)) {
                    urls[i].setError("This library is already enabled");
                    return;
                }
                if (enabled) active.add(url);
                edit.putBoolean("use" + i, enabled).putString("url" + i, url);
            }
            if (master.isChecked() && active.isEmpty()) {
                urls[0].setError("Enter and enable at least one library");
                return;
            }
            edit.apply();
            load(context);
            dialog.dismiss();
        });
    }
}
