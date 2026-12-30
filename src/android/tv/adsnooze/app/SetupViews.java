package tv.adsnooze.app;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;

/** Shared TV canvas. All dimensions except round()'s radius are in 960 × 540 units. */
final class SetupViews {
    static final int BG = 0xFF0E1215, CARD = 0xFF161B1F, WELL = 0xFF0A0D10, CONTROL = 0xFF252D34,
            PRESS = 0xFF2F3941, LIFTED = 0xFF1E2730, GLASS = 0xFF18222B, LINE = 0xFF272C2F,
            RIM = 0xFF2C343B, RAIL = 0xFF333E48, TEXT = 0xFFE2E9EE, SUB = 0xFF9BA3A8,
            ICE = 0xFF84B7F9, SET = 0xFF3F6DA6, SET_FOCUS = 0xFF4A7CBA, INK = 0xFF0B1117,
            WARN = 0xFFF08C45, CURTAIN = 0xFF050607;
    static final int INNER_RADIUS = 10, ROW_RADIUS = 14, CARD_RADIUS = 20;

    private final Context context;
    private final float unit, textUnit;
    private final Typeface onest;

    SetupViews(Context context) {
        this.context = context;
        Resources res = context.getResources();
        DisplayMetrics screen = res.getDisplayMetrics();
        unit = Math.min(screen.widthPixels / 960f, screen.heightPixels / 540f);
        textUnit = unit * Math.max(1f, Math.min(1.1f, res.getConfiguration().fontScale));
        Typeface face = null;
        int id = res.getIdentifier("onest", "font", context.getPackageName());
        if (id != 0) {
            try { face = res.getFont(id); }
            catch (RuntimeException ignored) { /* Fall back on TVs with limited font support. */ }
        }
        onest = face;
    }

    int px(float units) { return Math.round(units * unit); }

    TextView text(String s, float size, int color, int weight) {
        TextView t = new TextView(context);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * textUnit);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setFocusable(false);
        applyFont(t, weight);
        if (size >= 26 && weight == 600) t.setLetterSpacing(-0.02f);
        t.getPaint().setWordSpacing(t.getTextSize() * 0.02f);
        t.setText(s);
        return t;
    }

    private void applyFont(TextView t, int weight) {
        if (onest != null) {
            t.setTypeface(onest);
            try {
                if (weight == 400 || t.setFontVariationSettings("'wght' " + weight)) return;
            } catch (IllegalArgumentException ignored) { /* Unsupported variation on this TV. */ }
        }
        t.setTypeface(Typeface.create(weight >= 500 ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
    }

    TextView number(String s, float size, int color, int weight) {
        TextView t = text(s, size, color, weight);
        t.setFontFeatureSettings("'tnum' 1");
        return t;
    }

    /** Use the requested size whenever it fits, including at the maximum TV font scale. */
    void fitLine(TextView t, int minimum) {
        t.setMaxLines(1);
        int min = px(minimum), max = Math.round(t.getTextSize());
        if (min < max) t.setAutoSizeTextTypeUniformWithConfiguration(min, max, 1, TypedValue.COMPLEX_UNIT_PX);
    }

    static GradientDrawable round(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    GradientDrawable surface(int fill, int border, float radius) {
        GradientDrawable d = round(fill, px(radius));
        d.setStroke(px(1), border);
        return d;
    }

    /** The stroke lives inside the view. Neither its bounds nor its text change on focus. */
    void focusable(View v, int idleColor, float radius) {
        int left = v.getPaddingLeft(), top = v.getPaddingTop();
        int right = v.getPaddingRight(), bottom = v.getPaddingBottom();
        StateListDrawable states = new StateListDrawable();
        boolean button = idleColor == CONTROL;
        GradientDrawable pressed = round(button ? CONTROL : PRESS, px(radius));
        GradientDrawable focused = round(button ? PRESS : LIFTED, px(radius));
        pressed.setStroke(px(3), ICE);
        focused.setStroke(px(3), ICE);
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{}, button ? round(idleColor, px(radius)) : surface(idleColor, LINE, radius));
        v.setDefaultFocusHighlightEnabled(false);
        v.setBackground(states);
        v.setPadding(left, top, right, bottom);
        v.setFocusable(true);
        if (v.getId() == View.NO_ID) v.setId(View.generateViewId());
    }

    /** Null edges stay on this control instead of falling through to geometric focus search. */
    static void link(View v, View up, View down, View left, View right) {
        v.setNextFocusUpId((up == null ? v : up).getId());
        v.setNextFocusDownId((down == null ? v : down).getId());
        v.setNextFocusLeftId((left == null ? v : left).getId());
        v.setNextFocusRightId((right == null ? v : right).getId());
    }

    static void available(View view, boolean active) {
        if (active) reveal(view, true);
        view.setEnabled(active);
        view.setClickable(active);
        view.setFocusable(active);
        if (!active) reveal(view, false);
    }

    /** The phone remote's still 360 × 40 ribbon. Each digit is a half-height. */
    static final class Wave extends View {
        private static final String HEIGHTS =
                "23587423548642acfeda7434543269742357be9532458764223469ac975325789ec95325346584323687543212";
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Wave(Context context) {
            super(context);
            paint.setColor(RAIL);
            paint.setStrokeWidth(2f);
        }

        void hearing(boolean live) {
            int color = live ? ICE : RAIL;
            if (paint.getColor() == color) return;
            paint.setColor(color);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.save();
            canvas.scale(getWidth() / 360f, getHeight() / 40f);
            for (int i = 0; i < HEIGHTS.length(); i++) {
                int h = Character.digit(HEIGHTS.charAt(i), 16), x = 4 * i + 2;
                canvas.drawLine(x, 20 - h, x, 20 + h, paint);
            }
            canvas.restore();
        }
    }

    static void set(TextView view, CharSequence value) {
        if (!value.toString().contentEquals(view.getText())) view.setText(value);
    }

    static void reveal(View view, boolean visible) {
        int next = visible ? View.VISIBLE : View.GONE;
        if (view.getVisibility() != next) view.setVisibility(next);
    }
}
