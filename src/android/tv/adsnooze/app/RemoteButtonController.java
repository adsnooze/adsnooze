package tv.adsnooze.app;

import android.content.Context;
import android.os.Handler;
import android.view.KeyEvent;

/**
 * Opt-in remote button shortcut (off by default). When enabled, a short press toggles manual dim/restore
 * and a long press (or double-tap on tap-only keys) opens SetupActivity.
 */
final class RemoteButtonController {
    static final String ENABLED_KEY = "remote_button_enabled";
    static final String DIM_KEY = "dim_key";
    static final String TAP_ONLY_KEY = "dim_key_tap";

    private static final int SHIELD_NETFLIX = KeyEvent.KEYCODE_BUTTON_12;
    private static final int GOOGLE_TV_NETFLIX = KeyEvent.KEYCODE_BUTTON_4;
    private static final long LONG_PRESS_MS = 750L;
    private static final long DOUBLE_TAP_MS = 400L;

    interface LearnListener {
        void onLearned(int keyCode, boolean tapOnly);
    }

    private final Context ctx;
    private final Handler main;
    private final Runnable onDim;
    private final Runnable onOpenApp;
    private final Runnable longPress;
    private final Runnable singleTap;
    private volatile LearnListener learner;
    private boolean longPressFired;

    RemoteButtonController(Context ctx, Handler main, Runnable onDim, Runnable onOpenApp) {
        this.ctx = ctx;
        this.main = main;
        this.onDim = onDim;
        this.onOpenApp = onOpenApp;
        this.longPress = () -> {
            longPressFired = true;
            this.onOpenApp.run();
        };
        this.singleTap = this.onDim::run;
    }

    static boolean isEnabled(Context ctx) {
        return Store.intValue(ctx, ENABLED_KEY, 0) == 1;
    }

    static boolean setEnabled(Context ctx, boolean enabled) {
        return Store.set(ctx, ENABLED_KEY, enabled ? "1" : "0");
    }

    static void resetDefaultKey(Context ctx) {
        Store.remove(ctx, DIM_KEY);
        Store.remove(ctx, TAP_ONLY_KEY);
    }

    static String keyLabel(Context ctx) {
        int custom = Store.intValue(ctx, DIM_KEY, -1);
        return custom < 0 ? "Netflix / App Button (default)" : friendlyKeyName(custom);
    }

    static String friendlyKeyName(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_BUTTON_12: return "Netflix (Button 12)";
            case KeyEvent.KEYCODE_BUTTON_4: return "App Button (Button 4)";
            case KeyEvent.KEYCODE_BUTTON_3: return "YouTube (Button 3)";
            case KeyEvent.KEYCODE_VOLUME_MUTE: return "Mute";
            case KeyEvent.KEYCODE_MENU: return "Menu";
            case KeyEvent.KEYCODE_INFO: return "Info";
            case KeyEvent.KEYCODE_GUIDE: return "Guide";
            case KeyEvent.KEYCODE_BOOKMARK: return "Bookmark";
            case KeyEvent.KEYCODE_CAPTIONS: return "Captions";
            case KeyEvent.KEYCODE_PROG_RED: return "Red Button";
            case KeyEvent.KEYCODE_PROG_GREEN: return "Green Button";
            case KeyEvent.KEYCODE_PROG_YELLOW: return "Yellow Button";
            case KeyEvent.KEYCODE_PROG_BLUE: return "Blue Button";
            case KeyEvent.KEYCODE_CHANNEL_UP: return "Channel Up";
            case KeyEvent.KEYCODE_CHANNEL_DOWN: return "Channel Down";
            case KeyEvent.KEYCODE_TV_INPUT: return "Input";
            case KeyEvent.KEYCODE_SEARCH: return "Search / Mic";
            case KeyEvent.KEYCODE_ASSIST: return "Assistant";
            default:
                String raw = KeyEvent.keyCodeToString(code);
                if (raw.startsWith("KEYCODE_")) raw = raw.substring(8);
                return raw.replace('_', ' ');
        }
    }

    static boolean isReservedKey(int code) {
        return code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_HOME
                || code == KeyEvent.KEYCODE_POWER || code == KeyEvent.KEYCODE_SLEEP
                || code == KeyEvent.KEYCODE_WAKEUP
                || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                || code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
    }

    void startLearn(LearnListener listener) {
        learner = listener;
    }

    void cancelLearn() {
        learner = null;
    }

    void reset() {
        learner = null;
        longPressFired = false;
        main.removeCallbacks(longPress);
        main.removeCallbacks(singleTap);
    }

    boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        LearnListener activeLearner = learner;
        if (activeLearner != null) {
            if (isReservedKey(code)) return false;
            if (event.getAction() == KeyEvent.ACTION_UP) {
                learner = null;
                boolean tapOnly = (event.getEventTime() - event.getDownTime()) < 12;
                Store.set(ctx, DIM_KEY, String.valueOf(code));
                Store.set(ctx, TAP_ONLY_KEY, tapOnly ? "1" : "0");
                Store.set(ctx, ENABLED_KEY, "1");
                Store.log(ctx, "remote button bound to key " + code + " (" + friendlyKeyName(code)
                        + ", tapOnly=" + tapOnly + ")");
                main.post(() -> activeLearner.onLearned(code, tapOnly));
            }
            return true;
        }
        if (!isEnabled(ctx) || !matchesDimKey(code)) return false;

        int custom = Store.intValue(ctx, DIM_KEY, -1);
        if (custom >= 0 && code == custom && Store.intValue(ctx, TAP_ONLY_KEY, 0) == 1) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                if (main.hasCallbacks(singleTap)) {
                    main.removeCallbacks(singleTap);
                    main.post(onOpenApp);
                } else {
                    main.postDelayed(singleTap, DOUBLE_TAP_MS);
                }
            }
            return true;
        }

        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            longPressFired = false;
            main.postDelayed(longPress, LONG_PRESS_MS);
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            main.removeCallbacks(longPress);
            if (!longPressFired) {
                if (event.getEventTime() - event.getDownTime() >= LONG_PRESS_MS) {
                    main.post(onOpenApp);
                } else {
                    onDim.run();
                }
            }
        }
        return true;
    }

    private boolean matchesDimKey(int code) {
        int custom = Store.intValue(ctx, DIM_KEY, -1);
        if (custom >= 0) return code == custom;
        return code == SHIELD_NETFLIX || code == GOOGLE_TV_NETFLIX;
    }
}
