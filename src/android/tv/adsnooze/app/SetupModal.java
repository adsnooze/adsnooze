package tv.adsnooze.app;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import static android.view.ViewGroup.LayoutParams.*;
import static tv.adsnooze.app.SetupViews.*;

/** Activity-owned dialog. Android handles Back and returns focus to the control that opened it. */
abstract class SetupModal extends Dialog {
    /** Pass as the height for a dialog that is only as tall as its content. */
    static final int WRAP = 0;

    final Activity activity;
    final SetupViews ui;
    final LinearLayout panel;
    final TextView status;
    final TextView hint;
    private LinearLayout bar;

    SetupModal(Activity activity, int width, int height, String title, String subtitle) {
        super(activity, android.R.style.Theme_Material_Dialog_NoActionBar);
        this.activity = activity;
        ui = new SetupViews(activity);
        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(28), px(24), px(28), px(24));
        panel.setBackground(ui.surface(BG, RIM, CARD_RADIUS));
        setContentView(panel);
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        // Full-width panels hide Home completely, so its focus ring cannot show at the corners.
        window.setDimAmount(width >= 864 ? 1f : 0.8f);
        window.setLayout(px(width), height == WRAP ? WRAP_CONTENT : px(height));

        LinearLayout head = new LinearLayout(activity);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = ui.text(title, 26, TEXT, 600);
        heading.setMaxLines(1);
        head.addView(heading, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        status = ui.text("", 15, SUB, 500);
        status.setMaxLines(1);
        status.setPadding(px(16), 0, 0, 0);
        head.addView(status);
        panel.addView(head);
        hint = ui.text(subtitle, 15, SUB, 400);
        hint.setPadding(0, px(6), 0, 0);
        reveal(hint, !subtitle.isEmpty());
        panel.addView(hint);
    }

    final int px(int units) { return ui.px(units); }

    /** Plain words at the top right. Never a capsule. */
    final void status(CharSequence words, int color) {
        set(status, words);
        if (status.getCurrentTextColor() != color) status.setTextColor(color);
    }

    /** Space between the header, each block of content and the buttons. */
    final LinearLayout.LayoutParams below(int width, int height, int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, height);
        lp.topMargin = px(gap);
        return lp;
    }

    final LinearLayout actionBar() {
        bar = new LinearLayout(activity);
        bar.setGravity(Gravity.END);
        panel.addView(bar, below(MATCH_PARENT, WRAP_CONTENT, 16));
        return bar;
    }

    final TextView button(LinearLayout bar, String label, Runnable action) {
        TextView btn = ui.text(label, 16, TEXT, 500);
        btn.setGravity(Gravity.CENTER);
        btn.setMaxLines(1);
        btn.setPadding(px(22), 0, px(22), 0);
        ui.focusable(btn, CONTROL, ROW_RADIUS);
        btn.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, px(44));
        if (bar.getChildCount() > 0) lp.leftMargin = px(12);
        bar.addView(btn, lp);
        return btn;
    }

    /**
     * Left and Right walk the visible buttons and stop at both ends. Up goes to {@code above}, or stays put.
     * Call again whenever a button appears or disappears.
     */
    final void wireActions(View above) {
        View previous = null;
        for (int i = 0; i < bar.getChildCount(); i++) {
            View button = bar.getChildAt(i);
            if (button.getVisibility() != View.VISIBLE) continue;
            link(button, above, null, previous, null);
            if (previous != null) previous.setNextFocusRightId(button.getId());
            previous = button;
        }
    }

    /** Shows or removes a control. Focus moves to {@code fallback} first, so it is never left on a hidden view. */
    final void offer(View control, boolean visible, View fallback) {
        if ((control.getVisibility() == View.VISIBLE) == visible) return;
        if (!visible && control.hasFocus()) fallback.requestFocus();
        available(control, visible);
    }

    /** Fills the panel between header and buttons. */
    final ScrollView scroller(LinearLayout content) {
        ScrollView scroll = new ScrollView(activity);
        scroll.setFocusable(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(px(20));
        scroll.setOutlineProvider(ViewOutlineProvider.BOUNDS);
        scroll.setClipToOutline(true);
        content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(content, MATCH_PARENT, WRAP_CONTENT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f);
        lp.topMargin = px(14);
        panel.addView(scroll, lp);
        return scroll;
    }

    /** Selected as soon as the dialog opens, or on the first arrow press if a pointer was in use. */
    static void focusFirst(View view) {
        view.setFocusedByDefault(true);
        view.requestFocus();
    }

    /** Dialogs opened from a dialog join the activity's stack, so leaving the app pauses them too. */
    final void open(SetupModal next) {
        if (activity instanceof SetupActivity) ((SetupActivity) activity).show(next);
        else next.show();
    }

    void resume() {}
    void pause() {}

    @Override protected void onStart() {
        super.onStart();
        resume();
    }

    @Override protected void onStop() {
        pause();
        super.onStop();
    }
}
