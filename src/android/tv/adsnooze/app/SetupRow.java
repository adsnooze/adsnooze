package tv.adsnooze.app;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.TextView;

import static android.view.ViewGroup.LayoutParams.*;
import static tv.adsnooze.app.SetupViews.*;

/** A single D-pad stop, including when the row represents a switch. */
final class SetupRow extends LinearLayout {
    private final SetupViews ui;
    final TextView title, sub, value;
    private ToggleView toggle;
    private View dot;
    private boolean checked;

    SetupRow(Context context, SetupViews ui, float titleSize, String name, String detail, Runnable action) {
        super(context);
        this.ui = ui;
        setGravity(Gravity.CENTER_VERTICAL);
        setBaselineAligned(false);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        ui.focusable(this, CARD, ROW_RADIUS);
        setPadding(ui.px(18), 0, ui.px(18), 0);
        setOnClickListener(v -> action.run());

        LinearLayout labels = new LinearLayout(context);
        labels.setOrientation(VERTICAL);
        title = ui.text(name, titleSize, TEXT, titleSize >= 22 ? 600 : 500);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(title, MATCH_PARENT, WRAP_CONTENT);
        sub = ui.text(detail, 15, SUB, 400);
        sub.setPadding(0, ui.px(3), 0, 0);
        sub.setMaxLines(1);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(sub, MATCH_PARENT, WRAP_CONTENT);
        addView(labels, new LayoutParams(0, WRAP_CONTENT, 1f));

        value = ui.number("", 15, SUB, 500);
        value.setMaxLines(1);
        value.setPadding(ui.px(14), 0, 0, 0);
        value.setVisibility(GONE);
        addView(value);
    }

    SetupRow singleLine() {
        sub.setVisibility(GONE);
        return this;
    }

    SetupRow tile() {
        setPadding(ui.px(10), 0, ui.px(10), 0);
        title.setGravity(Gravity.CENTER);
        ui.fitLine(title, 14);
        return singleLine();
    }

    SetupRow withToggle() {
        toggle = new ToggleView(getContext(), ui.px(56), ui.px(32));
        LayoutParams lp = new LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        lp.leftMargin = ui.px(14);
        addView(toggle, lp);
        return this;
    }

    void setOn(boolean on) {
        checked = on;
        toggle.setOn(on);
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        if (toggle != null) {
            info.setClassName("android.widget.Switch");
            info.setCheckable(true);
            info.setChecked(checked);
        }
    }

    void setValue(String text, int color) {
        if (toggle != null) return;
        reveal(value, !text.isEmpty());
        set(value, text);
        if (value.getCurrentTextColor() != color) value.setTextColor(color);
    }

    void setUpdateAvailable(boolean available) {
        if (dot == null) {
            if (!available) return;
            dot = new View(getContext());
            dot.setBackground(round(ICE, ui.px(4)));
            dot.setContentDescription("Update available");
            LayoutParams lp = new LayoutParams(ui.px(8), ui.px(8));
            lp.leftMargin = ui.px(8);
            addView(dot, lp);
        }
        reveal(dot, available);
        // Hug the label while the dot shows, so the pair stays centered with the dot 8 units after it.
        View labels = getChildAt(0);
        LayoutParams lp = (LayoutParams) labels.getLayoutParams();
        if (lp.weight == (available ? 0f : 1f)) return;
        lp.width = available ? WRAP_CONTENT : 0;
        lp.weight = available ? 0f : 1f;
        labels.setLayoutParams(lp);
        setGravity(available ? Gravity.CENTER : Gravity.CENTER_VERTICAL);
    }
}
