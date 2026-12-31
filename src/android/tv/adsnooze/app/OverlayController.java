package tv.adsnooze.app;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.TimeAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;
import java.util.Random;

/** Main looper only. Reversing a fade reuses the current window and alpha. */
final class OverlayController {
    static final float DEFAULT_DIM = 0.99f;
    private static final float BASE_LOGO_ALPHA = 0.34f;
    private static final float CORNER_ALPHA = 0.36f;
    private static final float WALL_HIT_ALPHA = 0.55f;
    private static final float CORNER_HIT_ALPHA = 0.80f;
    private static final int DRIFT_X = 18, DRIFT_Y = 10, TIMER_GAP = 12;
    private static final long WALL_GLEAM_MS = 500L;
    private static final long CORNER_GLEAM_MS = 900L;

    private final Context ctx;
    private final Handler main;
    private final WindowManager windows;
    private final Random rng = new Random();
    private SetupViews ui;
    private FrameLayout layer;
    private WindowManager.LayoutParams params;
    private ImageView bounceLogo;
    private LinearLayout cornerBadge;
    private TextView badge;
    private ValueAnimator fade;
    private TimeAnimator bounce;
    private long startMs;
    private boolean bouncePlaced;
    private float logoX, logoY, velX, velY;
    private float gleamPeakAlpha = BASE_LOGO_ALPHA;
    private long gleamStartMs, gleamDurationMs;
    private final Runnable tick = this::updateTimer;

    OverlayController(Context ctx, Handler main) {
        this.ctx = ctx;
        this.main = main;
        windows = ctx.getSystemService(WindowManager.class);
    }

    boolean show(long started) {
        startMs = started;
        if (Store.dimLevel(ctx, DEFAULT_DIM) <= 0f) {
            if (layer != null) hide();
            return true;
        }
        if (layer == null) {
            ui = new SetupViews(ctx);
            layer = new FrameLayout(ctx);
            layer.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            layer.setBackgroundColor(SetupViews.CURTAIN);

            int logoRes = ctx.getResources().getIdentifier("adsnooze_prism", "drawable", ctx.getPackageName());
            if (logoRes != 0) {
                bounceLogo = new ImageView(ctx);
                bounceLogo.setImageResource(logoRes);
                bounceLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
                bounceLogo.setAlpha(BASE_LOGO_ALPHA);
                bounceLogo.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                int side = ui.px(72);
                layer.addView(bounceLogo, new FrameLayout.LayoutParams(side, side, Gravity.TOP | Gravity.START));
            }

            cornerBadge = new LinearLayout(ctx);
            cornerBadge.setOrientation(LinearLayout.HORIZONTAL);
            cornerBadge.setGravity(Gravity.CENTER_VERTICAL);
            cornerBadge.setAlpha(CORNER_ALPHA);
            if (logoRes != 0) {
                ImageView mark = new ImageView(ctx);
                mark.setImageResource(logoRes);
                mark.setScaleType(ImageView.ScaleType.FIT_CENTER);
                int markSide = ui.px(16);
                LinearLayout.LayoutParams markLp = new LinearLayout.LayoutParams(markSide, markSide);
                markLp.setMarginEnd(ui.px(7));
                cornerBadge.addView(mark, markLp);
            }
            badge = ui.number("", 16, SetupViews.SUB, 400);
            badge.setLetterSpacing(0.03f);
            cornerBadge.addView(badge);
            FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.END);
            corner.setMarginEnd(ui.px(48));
            corner.bottomMargin = ui.px(27);
            layer.addView(cornerBadge, corner);

            params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            params.alpha = 0f;
            try {
                windows.addView(layer, params);
            } catch (RuntimeException e) {
                Store.log(ctx, "overlay failed: " + e);
                layer = null;
                bounceLogo = null;
                cornerBadge = null;
                badge = null;
                params = null;
                return false;
            }
            bouncePlaced = false;
            gleamDurationMs = 0L;
        }
        updateAlpha();
        return true;
    }

    void updateAlpha() {
        float dim = Store.dimLevel(ctx, DEFAULT_DIM);
        if (dim <= 0f) {
            if (layer != null) hide();
            return;
        }
        if (layer == null) {
            show(startMs > 0L ? startMs : SystemClock.elapsedRealtime());
            return;
        }
        boolean showBadge = Store.intValue(ctx, "dim_badge", 1) == 1;
        boolean showLogo = Store.dimLogo(ctx);
        cornerBadge.setVisibility(showBadge ? View.VISIBLE : View.GONE);
        if (bounceLogo != null) bounceLogo.setVisibility(showLogo ? View.VISIBLE : View.GONE);
        main.removeCallbacks(tick);
        if (showBadge) updateTimer();
        if (showLogo) startBounce();
        else stopBounce();
        animate(dim, false);
    }

    private void startBounce() {
        if (bounceLogo == null) return;
        if (bounce != null && bounce.isRunning()) return;
        stopBounce();
        float speedX = ui.px(84f);
        float speedY = ui.px(62f);
        velX = rng.nextBoolean() ? speedX : -speedX;
        velY = rng.nextBoolean() ? speedY : -speedY;
        bounce = new TimeAnimator();
        bounce.setTimeListener((animation, totalTime, deltaTime) -> stepBounce(deltaTime));
        bounce.start();
    }

    private void stepBounce(long deltaMs) {
        if (layer == null || bounceLogo == null) return;
        int w = layer.getWidth(), h = layer.getHeight();
        int lw = bounceLogo.getWidth(), lh = bounceLogo.getHeight();
        if (lw <= 0 || lh <= 0 || w <= lw || h <= lh) return;
        float inset = ui.px(4f);
        float minX = inset, maxX = w - lw - inset;
        float minY = inset, maxY = h - lh - inset;
        if (maxX <= minX || maxY <= minY) return;

        if (!bouncePlaced) {
            logoX = minX + (maxX - minX) * (0.20f + rng.nextFloat() * 0.60f);
            logoY = minY + (maxY - minY) * (0.20f + rng.nextFloat() * 0.60f);
            bouncePlaced = true;
            bounceLogo.setTranslationX(logoX);
            bounceLogo.setTranslationY(logoY);
            return;
        }

        float dt = Math.min(deltaMs, 50L) / 1000f;
        if (dt <= 0f) return;
        logoX += velX * dt;
        logoY += velY * dt;

        boolean hitX = false, hitY = false;
        if (logoX <= minX) {
            logoX = minX;
            velX = Math.abs(velX);
            hitX = true;
        } else if (logoX >= maxX) {
            logoX = maxX;
            velX = -Math.abs(velX);
            hitX = true;
        }
        if (logoY <= minY) {
            logoY = minY;
            velY = Math.abs(velY);
            hitY = true;
        } else if (logoY >= maxY) {
            logoY = maxY;
            velY = -Math.abs(velY);
            hitY = true;
        }

        // Reserve the timer's entire drift envelope, even when it is at the far corner.
        // Reflect at the nearer edge so the logo can still reach the rest of both walls.
        if (cornerBadge != null && cornerBadge.getVisibility() == View.VISIBLE && cornerBadge.getWidth() > 0) {
            float limitX = cornerBadge.getLeft() - ui.px(DRIFT_X + TIMER_GAP) - lw;
            float limitY = cornerBadge.getTop() - ui.px(DRIFT_Y + TIMER_GAP) - lh;
            if (logoX > limitX && logoY > limitY) {
                if (logoX - limitX < logoY - limitY) {
                    logoX = limitX;
                    velX = -Math.abs(velX);
                    hitX = true;
                } else {
                    logoY = limitY;
                    velY = -Math.abs(velY);
                    hitY = true;
                }
            }
        }

        long now = SystemClock.elapsedRealtime();
        if (hitX || hitY) {
            float cornerSlack = ui.px(20f);
            boolean nearX = (logoX - minX) <= cornerSlack || (maxX - logoX) <= cornerSlack;
            boolean nearY = (logoY - minY) <= cornerSlack || (maxY - logoY) <= cornerSlack;
            boolean cornerHit = (hitX && hitY) || (nearX && nearY);
            gleamStartMs = now;
            gleamDurationMs = cornerHit ? CORNER_GLEAM_MS : WALL_GLEAM_MS;
            gleamPeakAlpha = cornerHit ? CORNER_HIT_ALPHA : WALL_HIT_ALPHA;
        }

        float alpha = BASE_LOGO_ALPHA;
        if (gleamDurationMs > 0L) {
            long age = now - gleamStartMs;
            if (age >= 0L && age < gleamDurationMs) {
                float t = 1f - (age / (float) gleamDurationMs);
                float ease = t * t;
                alpha = BASE_LOGO_ALPHA + (gleamPeakAlpha - BASE_LOGO_ALPHA) * ease;
            } else {
                gleamDurationMs = 0L;
            }
        }

        bounceLogo.setTranslationX(logoX);
        bounceLogo.setTranslationY(logoY);
        bounceLogo.setAlpha(alpha);
    }

    private void stopBounce() {
        TimeAnimator b = bounce;
        bounce = null;
        if (b != null) b.cancel();
    }

    private void updateTimer() {
        long seconds = Math.max(0, (SystemClock.elapsedRealtime() - startMs) / 1000);
        // Move within an 18 × 10 patch once a minute to limit OLED wear.
        int corner = (int) ((seconds / 60) % 4);
        cornerBadge.setTranslationX(corner == 1 || corner == 2 ? -ui.px(DRIFT_X) : 0);
        cornerBadge.setTranslationY(corner >= 2 ? -ui.px(DRIFT_Y) : 0);
        badge.setText(String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60));
        main.postDelayed(tick, 1000);
    }

    void hide() {
        main.removeCallbacks(tick);
        stopBounce();
        if (layer != null) animate(0f, true);
    }

    private void animate(float target, boolean remove) {
        cancelFade();
        fade = ValueAnimator.ofFloat(params.alpha, target);
        fade.setDuration(600);
        fade.addUpdateListener(a -> {
            params.alpha = (Float) a.getAnimatedValue();
            try { windows.updateViewLayout(layer, params); } catch (RuntimeException ignored) { }
        });
        if (remove) {
            fade.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    if (animation == fade) {
                        fade = null;
                        destroy();
                    }
                }
            });
        }
        fade.start();
    }

    private void cancelFade() {
        ValueAnimator previous = fade;
        fade = null;
        if (previous != null) previous.cancel();
    }

    void destroy() {
        main.removeCallbacks(tick);
        stopBounce();
        cancelFade();
        if (layer == null) return;
        try { windows.removeView(layer); } catch (RuntimeException ignored) { }
        layer = null;
        bounceLogo = null;
        cornerBadge = null;
        badge = null;
        params = null;
        bouncePlaced = false;
    }
}
