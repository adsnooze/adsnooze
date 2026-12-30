package tv.adsnooze.app;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import tv.adsnooze.app.CompatChecker.State;

import java.util.Date;

import static android.view.ViewGroup.LayoutParams.*;
import static tv.adsnooze.app.SetupViews.*;

/** Four cards, all visible at once. Every problem names its fix, and the one we can fix has a button. */
final class CompatModal extends SetupModal {
    private static final int CHECKS = CompatChecker.TITLES.length;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CompatChecker checker;
    private final TextView capture, close;
    private boolean standby, opened;
    private final State[] states = new State[CHECKS];
    private final TextView[] marks = new TextView[CHECKS], details = new TextView[CHECKS], fixes = new TextView[CHECKS];

    CompatModal(Activity activity) {
        super(activity, 864, 486, "Compatibility", "This takes a few seconds.");
        checker = new CompatChecker(activity, this::result);

        LinearLayout row = null;
        for (int i = 0; i < CHECKS; i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(activity);
                row.setBaselineAligned(false);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f);
                lp.topMargin = px(i == 0 ? 14 : 12);
                panel.addView(row, lp);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, MATCH_PARENT, 1f);
            if (i % 2 == 1) lp.leftMargin = px(12);
            row.addView(card(i), lp);
        }

        LinearLayout actions = actionBar();
        // CompatChecker's own guidance names these two labels. Keep them word for word.
        capture = button(actions, "Start Listening", () -> {
            boolean wasRunning = CaptureService.running;
            if (!SnoozeService.enableDetectionFromUi("compatibility check")) {
                Toast.makeText(activity, "AdSnooze service isn’t running yet", Toast.LENGTH_LONG).show();
            } else if (wasRunning) {
                resume();
            }
        });
        button(actions, "Run Again", this::resume);
        close = button(actions, "Close", this::dismiss);
        wireActions(null);
        focusFirst(close);
    }

    @Override void pause() {
        main.removeCallbacksAndMessages(null);
    }

    @Override void resume() {
        pause();
        for (int i = 0; i < CHECKS; i++) result(i, State.RUN, "Checking…", null);
        boolean allowed = activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean offer = SnoozeService.isConnected() && (!CaptureService.running || !SnoozeService.detectionOn(activity));
        if (offer) set(capture, allowed ? "Start Listening" : "Allow Audio Capture");
        offer(capture, offer, close);
        wireActions(null);
        // Off is not a fault. The live check simply has nothing to measure yet.
        standby = offer;
        if (offer && !opened) capture.requestFocus();
        opened = true;
        // A short beat makes a re-run visible even when every answer is the same.
        main.postDelayed(() -> {
            checker.start();
            poll();
        }, 450);
    }

    private void poll() {
        if (states[CompatChecker.LIVE] != State.RUN) return;
        main.postDelayed(() -> {
            checker.poll();
            poll();
        }, 400);
    }

    private boolean untested(int i) {
        return standby && i == CompatChecker.LIVE && states[i] == State.WARN;
    }

    private boolean running() {
        for (State state : states) if (state == State.RUN) return true;
        return false;
    }

    private View card(int i) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ui.surface(CARD, LINE, ROW_RADIUS));
        card.setPadding(px(18), px(14), px(18), px(14));
        LinearLayout top = new LinearLayout(activity);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = ui.text(CompatChecker.TITLES[i], 18, TEXT, 500);
        title.setMaxLines(1);
        top.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        marks[i] = ui.text("", 15, SUB, 500);
        marks[i].setPadding(px(12), 0, 0, 0);
        top.addView(marks[i]);
        card.addView(top);
        details[i] = ui.text("", 15, SUB, 400);
        details[i].setPadding(0, px(8), 0, 0);
        details[i].setLineSpacing(px(3), 1f);
        card.addView(details[i]);
        fixes[i] = ui.text("", 15, TEXT, 400);
        fixes[i].setPadding(0, px(6), 0, 0);
        fixes[i].setLineSpacing(px(3), 1f);
        card.addView(fixes[i]);
        return card;
    }

    private void result(int i, State state, String detail, String fix) {
        states[i] = state;
        boolean untested = untested(i);
        set(marks[i], untested ? "Not tested" : state == State.PASS ? "Good" : state == State.WARN ? "Check"
                : state == State.FAIL ? "Fix" : "Checking…");
        int tone = !untested && (state == State.WARN || state == State.FAIL) ? WARN : SUB;
        if (marks[i].getCurrentTextColor() != tone) marks[i].setTextColor(tone);
        set(details[i], detail);
        reveal(fixes[i], fix != null);
        if (fix != null) set(fixes[i], fix);
        if (running()) {
            status("Checking…", SUB);
            set(hint, "This takes a few seconds.");
            return;
        }
        State worst = CompatChecker.worst(states);
        boolean calm = worst == State.WARN;
        for (int n = 0; calm && n < CHECKS; n++) calm = states[n] == State.PASS || untested(n);
        if (calm) status("Live audio not tested yet", SUB);
        else status(worst == State.PASS ? "Everything looks good" : worst == State.WARN ? "Works, with notes" : "Needs a fix",
                worst == State.PASS ? TEXT : WARN);
        set(hint, "Checked at " + DateFormat.getTimeFormat(activity).format(new Date()));
    }
}
