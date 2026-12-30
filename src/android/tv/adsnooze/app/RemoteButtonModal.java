package tv.adsnooze.app;

import android.app.Activity;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import static android.view.ViewGroup.LayoutParams.*;
import static tv.adsnooze.app.SetupViews.*;

final class RemoteButtonModal extends SetupModal {
    private final SetupRow toggleRow, assignRow;
    private boolean learning;

    RemoteButtonModal(Activity activity) {
        super(activity, 640, WRAP, "Remote Button",
                "Press once to dim or restore. Hold to open AdSnooze.");
        toggleRow = new SetupRow(activity, ui, 18, "Enable Remote Button", "", this::toggleEnabled).withToggle();
        panel.addView(toggleRow, below(MATCH_PARENT, px(68), 14));
        assignRow = new SetupRow(activity, ui, 18, "Assign Button", "", this::toggleLearn);
        panel.addView(assignRow, below(MATCH_PARENT, px(68), 8));

        LinearLayout actions = actionBar();
        TextView reset = button(actions, "Reset to Default", () -> {
            stopLearn();
            RemoteButtonController.resetDefaultKey(activity);
            Toast.makeText(activity, "Back to the Netflix or app button", Toast.LENGTH_SHORT).show();
            refresh();
        });
        TextView close = button(actions, "Close", this::dismiss);
        wireActions(assignRow);
        link(toggleRow, null, assignRow, null, null);
        link(assignRow, toggleRow, close, null, null);
        // Down from Assign lands on Close, the safe choice. Reset is one press to the left.
        reset.setNextFocusUpId(assignRow.getId());
        focusFirst(toggleRow);
        refresh();
    }

    /** Runs on Back, Close, leaving the app and opening another dialog, because all of them stop the dialog. */
    @Override void pause() {
        if (!learning) return;
        stopLearn();
        refresh();
    }

    @Override void resume() { refresh(); }

    /** While listening for a button, Back only cancels that. A second Back closes the dialog. */
    @Override public void onBackPressed() {
        if (!learning) {
            super.onBackPressed();
            return;
        }
        stopLearn();
        refresh();
    }

    private void toggleEnabled() {
        stopLearn();
        boolean next = !RemoteButtonController.isEnabled(activity);
        if (!RemoteButtonController.setEnabled(activity, next)) {
            Toast.makeText(activity, "Couldn’t save that change", Toast.LENGTH_SHORT).show();
            return;
        }
        Store.log(activity, "remote button " + (next ? "enabled (" + RemoteButtonController.keyLabel(activity) + ")" : "disabled"));
        refresh();
    }

    private void toggleLearn() {
        if (learning) {
            stopLearn();
            refresh();
            return;
        }
        if (!SnoozeService.isConnected()) {
            Toast.makeText(activity, "Turn on the AdSnooze service first", Toast.LENGTH_SHORT).show();
            return;
        }
        learning = true;
        refresh();
        SnoozeService.startKeyLearn((keyCode, tapOnly) -> {
            learning = false;
            if (!isShowing()) return;
            Toast.makeText(activity, "Now using " + RemoteButtonController.friendlyKeyName(keyCode),
                    Toast.LENGTH_SHORT).show();
            refresh();
        });
    }

    private void stopLearn() {
        if (!learning) return;
        learning = false;
        SnoozeService.cancelKeyLearn();
    }

    private void refresh() {
        boolean on = RemoteButtonController.isEnabled(activity);
        String label = RemoteButtonController.keyLabel(activity);
        toggleRow.setOn(on);
        set(toggleRow.sub, on ? "On. Using " + label : "Off. Your remote works as usual.");
        set(assignRow.title, learning ? "Press a button on your remote" : "Assign Button");
        set(assignRow.sub, learning ? "Press Back to cancel" : "Current: " + label);
    }
}
