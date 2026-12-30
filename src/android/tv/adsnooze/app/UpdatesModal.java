package tv.adsnooze.app;

import android.app.Activity;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static android.view.ViewGroup.LayoutParams.*;
import static tv.adsnooze.app.SetupViews.*;

/** The same states and wording as Support on the phone remote. One action at a time, none while busy. */
final class UpdatesModal extends SetupModal {
    private final TextView headline, percent, note, notes, action, close;
    private final LinearLayout progress;
    private final View fill, rest;
    private boolean installs;
    private int shown = -1;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            refresh();
            panel.postDelayed(this, 500);
        }
    };

    @Override void resume() {
        panel.removeCallbacks(poll);
        poll.run();
    }

    @Override void pause() { panel.removeCallbacks(poll); }

    UpdatesModal(Activity activity) {
        super(activity, 640, WRAP, "Updates", "Android asks you to confirm every app install.");
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ui.surface(CARD, LINE, ROW_RADIUS));
        card.setPadding(px(18), 0, px(18), 0);
        card.addView(row("AdSnooze", "", DiagnosticsReporter.rawVersionName(activity)), MATCH_PARENT, px(56));
        View divider = new View(activity);
        divider.setBackgroundColor(LINE);
        card.addView(divider, MATCH_PARENT, px(1));
        card.addView(row("Detection model", "Updates by itself", Models.version(activity)), MATCH_PARENT, px(64));
        panel.addView(card, below(MATCH_PARENT, WRAP_CONTENT, 14));

        // Room for the longest everyday message, so the buttons hold still while the words change.
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setMinimumHeight(px(76));
        panel.addView(body, below(MATCH_PARENT, WRAP_CONTENT, 20));

        LinearLayout line = new LinearLayout(activity);
        line.setGravity(Gravity.CENTER_VERTICAL);
        headline = ui.text("", 18, TEXT, 500);
        line.addView(headline, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        percent = ui.number("", 18, TEXT, 500);
        percent.setPadding(px(16), 0, 0, 0);
        line.addView(percent);
        body.addView(line, MATCH_PARENT, WRAP_CONTENT);

        progress = new LinearLayout(activity);
        progress.setBackground(round(RAIL, px(3)));
        fill = new View(activity);
        fill.setBackground(round(ICE, px(3)));
        rest = new View(activity);
        progress.addView(fill, new LinearLayout.LayoutParams(0, MATCH_PARENT, 0f));
        progress.addView(rest, new LinearLayout.LayoutParams(0, MATCH_PARENT, 100f));
        body.addView(progress, below(MATCH_PARENT, px(6), 10));

        note = ui.text("", 15, SUB, 400);
        note.setLineSpacing(px(3), 1f);
        body.addView(note, below(MATCH_PARENT, WRAP_CONTENT, 6));
        notes = ui.text("", 14, SUB, 400);
        notes.setLineSpacing(px(3), 1f);
        notes.setMaxLines(5);
        notes.setEllipsize(TextUtils.TruncateAt.END);
        body.addView(notes, below(MATCH_PARENT, WRAP_CONTENT, 10));

        LinearLayout actions = actionBar();
        action = button(actions, "Check for updates", this::request);
        close = button(actions, "Close", this::dismiss);
        refresh();
        focusFirst(action.getVisibility() == View.VISIBLE ? action : close);
    }

    private LinearLayout row(String name, String detail, String value) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(activity);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(ui.text(name, 18, TEXT, 500));
        if (!detail.isEmpty()) {
            TextView sub = ui.text(detail, 15, SUB, 400);
            sub.setPadding(0, px(2), 0, 0);
            labels.addView(sub);
        }
        row.addView(labels, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        row.addView(ui.text(value, 16, TEXT, 500));
        return row;
    }

    private void request() {
        String reason = UpdateCoordinator.request(activity, installs);
        if (reason != null) Toast.makeText(activity, reason, Toast.LENGTH_SHORT).show();
        refresh();
    }

    void refresh() {
        Map<String, Object> now = new HashMap<>();
        UpdateCoordinator.fields(activity, now);
        String phase = String.valueOf(now.get("update_state")), tv = String.valueOf(now.get("update_status"));
        boolean offer = Boolean.TRUE.equals(now.get("update_available"));
        boolean downloading = "downloading".equals(phase);
        String title = tv, detail = "";
        // 0 hides the button, 1 checks, 2 installs.
        int act = offer ? 2 : 1;
        if ("Updates disabled".equals(tv)) {
            title = "Updates are off on this TV";
            act = 0;
        } else if ("checking".equals(phase)) {
            title = "Checking for updates…";
            act = 0;
        } else if (downloading) {
            title = "Downloading";
            detail = "Dimming stops the download.";
            act = 0;
        } else if ("verifying".equals(phase)) {
            title = "Verifying update…";
            act = 0;
        } else if ("ready_to_install".equals(phase)) {
            title = "Confirm on your TV";
            detail = "The request expires after 10 minutes.";
            act = 0;
        } else if ("error".equals(phase)) {
            String why = tv.toLowerCase(Locale.US);
            if (why.contains("verification") || why.contains("integrity")) {
                title = "That update couldn’t be verified";
                detail = "Nothing was installed. Try again later.";
            } else if (why.contains("install unknown apps") || why.contains("blocked installs")) {
                title = "Your TV needs permission";
                detail = tv;
            } else {
                title = "That update didn’t finish";
                if (why.contains("unknownhost") || why.contains("connect") || why.contains("socket")
                        || why.contains("noroutetohost") || why.contains("ssl") || why.contains("timeout")) {
                    detail = "Check your TV’s internet connection, then try again.";
                } else {
                    // UpdateCoordinator puts exception class names in parentheses.
                    int start = tv.indexOf('(');
                    detail = start >= 0 && tv.indexOf(')', start) > start ? "Try again later." : tv;
                }
            }
        } else if ("available".equals(phase) && offer) {
            // The TV's own sentence when Android still needs "Install unknown apps" allowed.
            if (!tv.startsWith("Allow")) title = "AdSnooze " + now.get("update_version") + " available";
            detail = "Install between games. Dimming stops the download.";
        } else if ("Check for updates".equals(tv)) {
            title = "No update check yet";
        }
        set(headline, title);
        set(note, detail);
        reveal(note, !detail.isEmpty());

        int value = downloading ? Math.max(0, Math.min(100, ((Number) now.get("update_progress")).intValue())) : -1;
        reveal(progress, downloading);
        set(percent, downloading ? value + "%" : "");
        if (downloading && value != shown) {
            ((LinearLayout.LayoutParams) fill.getLayoutParams()).weight = value;
            ((LinearLayout.LayoutParams) rest.getLayoutParams()).weight = 100 - value;
            progress.requestLayout();
        }
        shown = value;

        UpdateManifest.Apk apk = act == 2 ? UpdateCoordinator.available(activity) : null;
        String release = apk == null || apk.notes == null ? "" : apk.notes.trim();
        set(notes, release);
        reveal(notes, !release.isEmpty());

        installs = act == 2;
        if (act != 0) set(action, installs ? "Install" : "Check for updates");
        offer(action, act != 0, close);
        wireActions(null);
    }
}
