package tv.adsnooze.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** A switch that reads from across the room. Display only: the surrounding row owns focus and clicks. */
final class ToggleView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int width, height;
    private ValueAnimator slide;
    private boolean on, rowFocused;
    private float knob;

    ToggleView(Context context, int width, int height) {
        super(context);
        this.width = width;
        this.height = height;
        setDuplicateParentStateEnabled(true);
    }

    void setOn(boolean next) {
        if (on == next) return;
        on = next;
        if (slide != null) slide.cancel();
        if (!isLaidOut()) {
            knob = on ? 1f : 0f;
            invalidate();
            return;
        }
        slide = ValueAnimator.ofFloat(knob, on ? 1f : 0f).setDuration(160);
        slide.addUpdateListener(a -> {
            knob = (Float) a.getAnimatedValue();
            invalidate();
        });
        slide.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (slide != null) slide.cancel();
        slide = null;
        knob = on ? 1f : 0f;
        super.onDetachedFromWindow();
    }

    @Override protected void drawableStateChanged() {
        super.drawableStateChanged();
        boolean focused = false;
        for (int state : getDrawableState()) focused |= state == android.R.attr.state_focused;
        if (focused != rowFocused) {
            rowFocused = focused;
            invalidate();
        }
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) { setMeasuredDimension(width, height); }

    @Override protected void onDraw(Canvas canvas) {
        float radius = height / 2f, inset = height * (3f / 32f);
        paint.setColor(on ? (rowFocused ? SetupViews.SET_FOCUS : SetupViews.SET) : SetupViews.RAIL);
        canvas.drawRoundRect(0, 0, width, height, radius, radius, paint);
        paint.setColor(SetupViews.TEXT);
        canvas.drawCircle(radius + knob * (width - height), radius, radius - inset, paint);
    }
}
