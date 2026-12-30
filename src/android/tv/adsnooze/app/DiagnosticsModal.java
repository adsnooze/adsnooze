package tv.adsnooze.app;

import android.app.Activity;
import android.graphics.Typeface;
import android.view.KeyEvent;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import static android.view.ViewGroup.LayoutParams.*;
import static tv.adsnooze.app.SetupViews.*;

final class DiagnosticsModal extends SetupModal {
    private static final String UNPAIR = "Unpair Phones", CONFIRM = "Confirm unpair";
    private final TextView code, summary, logs, unpair;
    private boolean loading, armed;

    DiagnosticsModal(Activity activity) {
        super(activity, 864, 486, "Diagnostics & Support",
                "To send this, open Support on your phone and choose Copy Support Report.");
        status("AdSnooze " + DiagnosticsReporter.rawVersionName(activity) + " · Model " + Models.version(activity), SUB);

        LinearLayout body = new LinearLayout(activity);
        body.setPadding(0, 0, px(10), px(8));
        ScrollView scroll = scroller(body);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setScrollbarFadingEnabled(false);
        scroll.setVerticalScrollbarThumbDrawable(round(RAIL, px(2)));

        LinearLayout support = new LinearLayout(activity);
        support.setOrientation(LinearLayout.VERTICAL);
        support.setBackground(round(WELL, px(ROW_RADIUS)));
        support.setPadding(px(18), px(14), px(18), px(14));
        support.addView(ui.text("Support code", 14, SUB, 500));
        code = ui.text("Loading…", 18, TEXT, 500);
        code.setPadding(0, px(4), 0, 0);
        support.addView(code);
        body.addView(support, MATCH_PARENT, WRAP_CONTENT);

        body.addView(heading("TV details"));
        summary = ui.text("", 14, SUB, 400);
        summary.setLineSpacing(px(5), 1f);
        summary.setBackground(ui.surface(CARD, LINE, ROW_RADIUS));
        summary.setPadding(px(18), px(14), px(18), px(14));
        body.addView(summary, MATCH_PARENT, WRAP_CONTENT);

        body.addView(heading("Recent activity"));
        logs = ui.text("", 14, SUB, 400);
        logs.setTypeface(Typeface.MONOSPACE);
        logs.setLineSpacing(px(5), 1f);
        logs.setBackground(round(WELL, px(ROW_RADIUS)));
        logs.setPadding(px(18), px(14), px(18), px(14));
        body.addView(logs, MATCH_PARENT, WRAP_CONTENT);

        LinearLayout actions = actionBar();
        button(actions, "Remote Button", () -> open(new RemoteButtonModal(activity)));
        unpair = button(actions, UNPAIR, this::unpair);
        // Wide enough for the confirmation, so the row never shifts under the pointer.
        unpair.setMinWidth(px(176));
        unpair.setOnFocusChangeListener((view, focused) -> {
            if (!focused) disarm();
        });
        button(actions, "Refresh", this::refresh);
        TextView close = button(actions, "Close", this::dismiss);
        wireActions(null);
        focusFirst(close);
        // Up and Down read the report. Left and Right choose a button, so focus can never get lost in the text.
        setOnKeyListener((dialog, key, event) -> {
            if (key != KeyEvent.KEYCODE_DPAD_UP && key != KeyEvent.KEYCODE_DPAD_DOWN) return false;
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                scroll.smoothScrollBy(0, key == KeyEvent.KEYCODE_DPAD_UP ? -px(120) : px(120));
            }
            return true;
        });
    }

    private TextView heading(String words) {
        TextView view = ui.text(words, 14, SUB, 500);
        view.setPadding(0, px(18), 0, px(8));
        return view;
    }

    /** Unpairing disconnects every phone, so one stray press must not do it. */
    private void unpair() {
        if (!armed) {
            armed = true;
            set(unpair, CONFIRM);
            unpair.setTextColor(WARN);
            return;
        }
        disarm();
        SnoozeService.resetPhonePairing(activity);
        Toast.makeText(activity, "Scan the new QR code to pair again", Toast.LENGTH_SHORT).show();
    }

    private void disarm() {
        if (!armed) return;
        armed = false;
        set(unpair, UNPAIR);
        unpair.setTextColor(TEXT);
    }

    @Override void resume() { refresh(); }

    @Override void pause() { disarm(); }

    private void refresh() {
        if (loading) return;
        loading = true;
        new Thread(() -> {
            DiagnosticsReporter report = new DiagnosticsReporter(activity, 25);
            activity.runOnUiThread(() -> {
                loading = false;
                if (!isShowing()) return;
                set(code, report.supportCode);
                set(summary, report.summary);
                set(logs, report.logText);
            });
        }, "diagnostics").start();
    }
}
