package tv.adsnooze.app;

import android.app.Activity;
import android.view.KeyEvent;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static android.view.ViewGroup.LayoutParams.*;
import static tv.adsnooze.app.SetupViews.*;

final class AppPickerModal extends SetupModal {
    /** Rows built per frame. A full screen appears at once and long lists never stall the remote. */
    private static final int BATCH = 9;

    private final LinearLayout list;
    private final ScrollView scroll;
    private final Map<String, SetupRow> rows = new HashMap<>();
    private final List<SetupRow> order = new ArrayList<>();
    private final SetupRow master;
    private final TextView close;

    AppPickerModal(Activity activity) {
        super(activity, 640, 486, "Auto-Start Apps", "Turns on with a chosen app, and off a minute after you leave.");
        master = new SetupRow(activity, ui, 18, "Auto-Start", "Choose apps below",
                () -> save(Store.autoArmApps(activity), !Store.autoArmEnabled(activity))).withToggle();
        panel.addView(master, below(MATCH_PARENT, px(68), 14));
        order.add(master);
        list = new LinearLayout(activity);
        list.setPadding(0, 0, 0, px(8));
        scroll = scroller(list);
        close = button(actionBar(), "Close", this::dismiss);
        status("Loading…", SUB);
        refresh();
        relink();
        focusFirst(master);
        new Thread(() -> {
            List<AppCatalog.AppEntry> entries = AppCatalog.load(activity);
            activity.runOnUiThread(() -> {
                if (isShowing()) populate(entries);
            });
        }, "app-catalog").start();
    }

    private void populate(List<AppCatalog.AppEntry> apps) {
        if (apps.isEmpty()) heading("No apps found on this TV", true);
        addApps(apps, 0);
    }

    private void addApps(List<AppCatalog.AppEntry> apps, int from) {
        int to = Math.min(apps.size(), from + BATCH);
        for (int i = from; i < to; i++) {
            AppCatalog.AppEntry app = apps.get(i);
            boolean section = i == 0 || app.streaming != apps.get(i - 1).streaming;
            if (section) heading(app.streaming ? "Sports & streaming" : "Other apps", i == 0);
            SetupRow row = new SetupRow(activity, ui, 18, app.label, "", () -> {
                Set<String> selected = Store.autoArmApps(activity);
                if (!selected.add(app.pkg)) selected.remove(app.pkg);
                save(selected, null);
            }).withToggle().singleLine();
            if (i == 0) firstApp(row);
            list.addView(row, below(MATCH_PARENT, px(56), section ? 0 : 8));
            rows.put(app.pkg, row);
            order.add(row);
        }
        refresh();
        relink();
        if (to < apps.size()) list.postOnAnimation(() -> {
            if (isShowing()) addApps(apps, to);
        });
    }

    /**
     * A ScrollView spends an Up press on its last few hidden pixels before it lets focus leave.
     * The first app brings the section heading back itself and hands Up straight to the master switch.
     */
    private void firstApp(SetupRow row) {
        row.setOnFocusChangeListener((view, focused) -> {
            if (focused) scroll.post(() -> scroll.smoothScrollTo(0, 0));
        });
        row.setOnKeyListener((view, key, event) -> {
            if (key != KeyEvent.KEYCODE_DPAD_UP) return false;
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                scroll.smoothScrollTo(0, 0);
                master.requestFocus();
            }
            return true;
        });
    }

    /** Up and Down run master, every app, then Close. Nothing wraps and nothing is skipped. */
    private void relink() {
        int last = order.size() - 1;
        for (int i = 0; i <= last; i++) {
            link(order.get(i), i == 0 ? null : order.get(i - 1), i == last ? close : order.get(i + 1), null, null);
        }
        link(close, order.get(last), null, null, null);
    }

    private void heading(String text, boolean first) {
        TextView view = ui.text(text, 14, SUB, 500);
        view.setPadding(0, px(first ? 2 : 18), 0, px(8));
        list.addView(view);
    }

    private void save(Set<String> selected, Boolean enabled) {
        if (Store.saveAutoArmApps(activity, selected, enabled)) SnoozeService.onAutoArmConfigChanged();
        else Toast.makeText(activity, "Couldn’t save that change", Toast.LENGTH_SHORT).show();
        refresh();
    }

    @Override void resume() { refresh(); }

    private void refresh() {
        Set<String> selected = Store.autoArmApps(activity);
        boolean enabled = Store.autoArmEnabled(activity);
        if (!rows.isEmpty() || !selected.isEmpty()) {
            status((enabled || selected.isEmpty() ? "" : "Paused · ")
                    + (selected.isEmpty() ? "None selected" : selected.size() + " selected"), SUB);
        }
        master.setOn(enabled);
        set(master.sub, selected.isEmpty() ? "Choose apps below" : enabled ? "Turn off to pause without losing your list"
                : "Paused. Your list is saved.");
        for (Map.Entry<String, SetupRow> row : rows.entrySet()) row.getValue().setOn(selected.contains(row.getKey()));
    }
}
