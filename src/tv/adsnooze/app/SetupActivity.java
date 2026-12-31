package tv.adsnooze.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Layout;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.Set;

import static tv.adsnooze.app.SetupViews.*;

/** Fixed 960 × 540 TV dashboard with a 5% safe area on each edge. */
public class SetupActivity extends Activity {
    private enum Stage { SERVICE, CAPTURE, READY }
    private static final int QR_SIZE = 216, POLL_MS = 500;
    private static final String RETRY_CAPTURE = "retryCapture";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<SetupModal> dialogs = new ArrayDeque<>();
    private SetupViews ui;
    private Stage stage;
    private boolean retryCapture, resumed;
    private TextView headline, message, note, caption, address, phoneStatus;
    private final TextView[] letters = new TextView[4];
    private FrameLayout phone, code, serviceGuide, captureGuide;
    private Wave wave;
    private SetupRow stepService, restricted, stopCapture, stepCapture, detection, autoArm, test, compat, updates, diagnostics;
    private ImageView qrTile;
    private String shownQrUrl, failedQrUrl, armKey, armNames;
    private RelayRemoteClient.Pairing displayedPairing;

    private final Runnable poller = new Runnable() {
        @Override public void run() {
            refresh();
            main.postDelayed(this, POLL_MS);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Store.installCrashHandler(this);
        retryCapture = state != null && state.getBoolean(RETRY_CAPTURE);
        ui = new SetupViews(this);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(BG);
        FrameLayout canvas = new FrameLayout(this);
        canvas.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        frame.addView(canvas, new FrameLayout.LayoutParams(ui.px(960), ui.px(540), Gravity.CENTER));
        buildHome(canvas);
        buildGuides(canvas);
        buildPhone(canvas);
        setContentView(frame);
        refresh();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean(RETRY_CAPTURE, retryCapture);
        super.onSaveInstanceState(out);
    }

    /** Place by edges so adjacent cells share the same rounded pixel at 720p. */
    private <T extends View> T place(FrameLayout parent, T view, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ui.px(x + w) - ui.px(x), ui.px(y + h) - ui.px(y), Gravity.LEFT | Gravity.TOP);
        lp.leftMargin = ui.px(x);
        lp.topMargin = ui.px(y);
        parent.addView(view, lp);
        return view;
    }

    private TextView label(String s, int size, int color, int weight) {
        TextView t = ui.text(s, size, color, weight);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setMaxLines(1);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private void buildHome(FrameLayout canvas) {
        ImageView mark = place(canvas, new ImageView(this), 48, 27, 32, 32);
        mark.setImageResource(getResources().getIdentifier("adsnooze_mark", "drawable", getPackageName()));
        place(canvas, label("AdSnooze", 20, TEXT, 600), 90, 27, 300, 32);
        // Center the type in its 40/22-unit line boxes, allowing the font's extra ascender space.
        headline = place(canvas, label("", 34, TEXT, 600), 48, 75, 536, 48);
        message = place(canvas, label("", 16, SUB, 400), 48, 122, 536, 24);
        wave = place(canvas, new Wave(this), 48, 159, 536, 28);

        stepService = place(canvas, new SetupRow(this, ui, 22,
                hasDirectAccessibilitySettings() ? "Open Accessibility Settings" : "Open TV Settings", "",
                this::openServiceSettings).singleLine(), 48, 177, 536, 84);
        restricted = place(canvas, new SetupRow(this, ui, 18, "Is the switch grayed out?",
                "Try it once, then open App Info and choose Allow restricted settings.",
                this::openAppInfo), 48, 271, 536, 72);
        ui.fitLine(restricted.sub, 14);
        stopCapture = place(canvas, new SetupRow(this, ui, 18, "Stop Listening",
                "Turn off background audio capture right now",
                () -> {
                    SnoozeService.forceStopCapture(this);
                    toast("Stopped listening");
                    refresh();
                }), 48, 355, 536, 72);
        stepCapture = place(canvas, new SetupRow(this, ui, 22, "Allow Audio Capture", "",
                this::requestCapture).singleLine(), 48, 177, 536, 84);
        note = place(canvas, ui.text("Android’s warning sounds broad. AdSnooze only listens for commercials, "
                + "on this TV. It never records video or listens to your room.", 16, SUB, 400), 48, 285, 536, 120);
        note.setLineSpacing(ui.px(4), 1f);

        detection = place(canvas, new SetupRow(this, ui, 22, "Enable AdSnooze", "",
                this::toggleDetection).withToggle(), 48, 205, 536, 84);
        autoArm = place(canvas, new SetupRow(this, ui, 18, "Auto-Start Apps", "",
                () -> show(new AppPickerModal(this))), 48, 299, 536, 64);
        test = place(canvas, new SetupRow(this, ui, 18, "Test 5-Second Dim",
                "Shows what a break looks and sounds like", this::testDim), 48, 373, 536, 64);
        compat = place(canvas, new SetupRow(this, ui, 16, "Compatibility", "",
                () -> show(new CompatModal(this))).tile(), 48, 461, 152, 52);
        updates = place(canvas, new SetupRow(this, ui, 16, "Updates", "",
                () -> show(new UpdatesModal(this))).tile(), 210, 461, 132, 52);
        diagnostics = place(canvas, new SetupRow(this, ui, 16, "Diagnostics & Support", "",
                () -> show(new DiagnosticsModal(this))).tile(), 352, 461, 232, 52);
    }

    private FrameLayout card(FrameLayout canvas) {
        FrameLayout card = place(canvas, new FrameLayout(this), 616, 27, 296, 486);
        card.setBackground(ui.surface(CARD, RIM, CARD_RADIUS));
        card.setPadding(0, 0, 0, 0);
        return card;
    }

    private void buildGuides(FrameLayout canvas) {
        if (hasDirectAccessibilitySettings()) {
            serviceGuide = guide(canvas, "In TV settings", 40,
                    "Choose AdSnooze", "Turn it on", "Press Back to return");
        } else {
            serviceGuide = guide(canvas, "In TV settings", 50,
                    "Open Device Preferences", "Open Accessibility",
                    "Turn on AdSnooze", "Press Back to return");
        }
        // Android 10 offers a plain Allow. Later versions name the choice below.
        captureGuide = guide(canvas, "When Android asks", 56,
                "Audio: choose " + (Build.VERSION.SDK_INT >= 30 ? "While using the app" : "Allow"),
                "Screen: choose Start now");
    }

    /** A short numbered list, level with the row it explains. */
    private FrameLayout guide(FrameLayout canvas, String title, int pitch, String... steps) {
        FrameLayout guide = place(canvas, new FrameLayout(this), 616, 177, 296, 78 + steps.length * pitch);
        guide.setBackground(ui.surface(CARD, RIM, CARD_RADIUS));
        place(guide, label(title, 22, TEXT, 600), 28, 20, 240, 34);
        for (int i = 0; i < steps.length; i++) {
            int y = 68 + i * pitch;
            place(guide, ui.text(String.valueOf(i + 1), 18, SUB, 500), 28, y, 20, pitch);
            TextView text = place(guide, ui.text(steps[i], 18, TEXT, 500), 52, y, 216, pitch);
            text.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED);
            text.setLineSpacing(ui.px(2), 1f);
        }
        return guide;
    }

    private void buildPhone(FrameLayout canvas) {
        phone = card(canvas);
        place(phone, label("Phone remote", 22, TEXT, 600), 40, 30, QR_SIZE, 32);
        phoneStatus = place(phone, label("", 16, SUB, 400), 40, 64, QR_SIZE, 24);

        View well = place(phone, new View(this), 40, 104, QR_SIZE, QR_SIZE);
        well.setBackground(round(WELL, ui.px(INNER_RADIUS)));
        qrTile = place(phone, new ImageView(this), 40, 104, QR_SIZE, QR_SIZE);
        qrTile.setScaleType(ImageView.ScaleType.CENTER);
        qrTile.setBackground(round(TEXT, ui.px(INNER_RADIUS)));
        qrTile.setClipToOutline(true);
        qrTile.setContentDescription("QR code that opens the phone remote");

        code = place(phone, new FrameLayout(this), 40, 331, QR_SIZE, 72);
        for (int i = 0; i < letters.length; i++) {
            TextView cell = place(code, ui.text("", 48, TEXT, 500), i * 54, 0, 54, 72);
            // The code is data, not reading text, so it ignores the system font size.
            cell.setTextSize(TypedValue.COMPLEX_UNIT_PX, ui.px(48));
            cell.setGravity(Gravity.CENTER);
            cell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            ui.fitLine(cell, 40);
            letters[i] = cell;
        }
        caption = place(phone, label("", 15, SUB, 400), 40, 408, QR_SIZE, 24);
        address = place(phone, label("", 16, TEXT, 500), 40, 433, QR_SIZE, 25);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        main.removeCallbacks(poller);
        poller.run();
        if (!dialogs.isEmpty()) dialogs.peek().resume();
    }

    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(poller);
        if (!dialogs.isEmpty()) dialogs.peek().pause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        while (!dialogs.isEmpty()) dialogs.pop().dismiss();
        super.onDestroy();
    }

    /** Home and nested dialogs share one lifecycle. SetupModal.onStart/onStop handle show/dismiss. */
    void show(SetupModal dialog) {
        if (isFinishing() || isDestroyed()) return;
        if (!dialogs.isEmpty()) dialogs.peek().pause();
        dialogs.push(dialog);
        dialog.setOnDismissListener(d -> {
            boolean top = dialogs.peek() == dialog;
            if (!dialogs.remove(dialog) || !top || !resumed) return;
            if (dialogs.isEmpty()) refresh();
            else dialogs.peek().resume();
        });
        dialog.show();
    }

    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }

    /** Some Android TV builds (e.g. Shield Android 11) route ACCESSIBILITY_SETTINGS to a stub toast. */
    private boolean hasDirectAccessibilitySettings() {
        ResolveInfo info = getPackageManager().resolveActivity(
                new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), PackageManager.MATCH_DEFAULT_ONLY);
        if (info == null || info.activityInfo == null) return false;
        String pkg = info.activityInfo.packageName;
        String cls = info.activityInfo.name;
        return pkg != null && !pkg.contains("frameworkpackagestubs")
                && (cls == null || !cls.contains("Stub"));
    }

    private void openServiceSettings() {
        if (hasDirectAccessibilitySettings()) {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                return;
            } catch (RuntimeException ignored) { }
        }
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
            toast("Open Device Preferences → Accessibility → AdSnooze");
        } catch (RuntimeException e) {
            toast("Open TV Settings → Device Preferences → Accessibility → AdSnooze");
        }
    }

    private void openAppInfo() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            toast("Open TV Settings → Apps → AdSnooze → Allow restricted settings");
        }
    }

    private void requestCapture() {
        // Granting RECORD_AUDIO alone doesn't mean the following projection prompt was accepted.
        retryCapture = true;
        if (!CaptureActivity.launch(this)) toast("This TV couldn’t open the permission screen");
    }

    private void toggleDetection() {
        SnoozeService.toggleDetectionFromUi();
        refresh();
    }

    private void testDim() {
        if (!SnoozeService.runTestDim()) toast("The screen is already dimmed");
    }

    private void refresh() {
        DiagnosticsReporter.Health now = new DiagnosticsReporter.Health(this);
        if (now.capture) retryCapture = false;
        boolean audioAllowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        Stage next = !now.connected ? Stage.SERVICE
                : !now.capture && (!audioAllowed || retryCapture) ? Stage.CAPTURE : Stage.READY;
        if (stage != next) enter(next);
        if (stage == Stage.SERVICE) {
            boolean showStop = now.capture || now.detection;
            if ((stopCapture.getVisibility() == View.VISIBLE) != showStop) {
                available(stopCapture, showStop);
                boolean helper = Build.VERSION.SDK_INT >= 33;
                SetupRow above = helper ? restricted : stepService;
                if (showStop) {
                    link(above, helper ? stepService : null, stopCapture, null, null);
                    link(stopCapture, above, diagnostics, null, null);
                    link(diagnostics, stopCapture, null, null, null);
                } else {
                    link(above, helper ? stepService : null, diagnostics, null, null);
                    link(diagnostics, above, null, null, null);
                }
            }
            return;
        }
        if (stage != Stage.READY) return;

        Set<String> armed = Store.autoArmApps(this);
        boolean arming = Store.autoArmEnabled(this) && !armed.isEmpty();
        boolean hearing = now.fresh && now.rmsDb > -90f && !now.blocked;
        wave.hearing(hearing);
        if (now.blocked) {
            status("Can’t hear this app", "Set TV sound to Stereo or PCM. Some apps block listening.", true);
        } else if (!now.detection) {
            status("Ready when you are", arming ? "Starts by itself in " + names(armed) + "."
                    : "Turn on AdSnooze, then start your game.", false);
        } else if (!now.capture) {
            status("Almost on", "Choose Start now when Android asks.", false);
        } else if (hearing) {
            status("Listening for commercials", "Start your game. AdSnooze handles the breaks.", false);
        } else {
            status("Waiting for sound", "Start a game or show.", false);
        }

        detection.setOn(now.detection);
        set(detection.sub, !now.detection ? "Press OK to turn on" : now.blocked ? "On, but can’t hear this app"
                : !now.capture ? "Waiting for Android’s permission" : "Dims commercials automatically");
        int count = armed.size();
        set(autoArm.sub, count == 0 ? "Choose apps that turn AdSnooze on for you"
                : (arming ? "" : "Paused · ") + names(armed));
        autoArm.setValue(count == 0 ? "None" : count + (count == 1 ? " app" : " apps"), arming ? ICE : SUB);
        updates.setUpdateAvailable(UpdateCoordinator.available(this) != null);
        paintPhone();
    }

    private void status(String title, String detail, boolean warning) {
        set(headline, title);
        set(message, detail);
        // The headline stays white. Only the sentence under it turns amber.
        int color = warning ? WARN : SUB;
        if (message.getCurrentTextColor() != color) message.setTextColor(color);
    }

    private void enter(Stage next) {
        stage = next;
        boolean ready = next == Stage.READY, service = next == Stage.SERVICE;
        boolean helper = service && Build.VERSION.SDK_INT >= 33;
        SetupRow first = service ? stepService : ready ? detection : stepCapture;
        // Diagnostics is the only action shared across stages. Keep it focused if already selected.
        available(first, true);
        for (SetupRow row : new SetupRow[]{stepService, stepCapture, detection}) row.setFocusedByDefault(row == first);
        if (!diagnostics.hasFocus()) first.requestFocus();

        available(stepService, service);
        available(restricted, helper);
        available(stopCapture, false);
        available(stepCapture, next == Stage.CAPTURE);
        available(detection, ready);
        available(autoArm, ready);
        available(test, ready);
        available(compat, ready);
        available(updates, ready);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) diagnostics.getLayoutParams();
        lp.leftMargin = ui.px(ready ? 352 : 48);
        diagnostics.setLayoutParams(lp);
        reveal(note, next == Stage.CAPTURE);
        reveal(wave, ready);
        reveal(phone, ready);
        reveal(serviceGuide, service);
        reveal(captureGuide, next == Stage.CAPTURE);

        if (ready) {
            link(detection, null, autoArm, null, null);
            link(autoArm, detection, test, null, null);
            link(test, autoArm, compat, null, null);
            link(compat, test, null, null, updates);
            link(updates, test, null, compat, diagnostics);
            link(diagnostics, test, null, updates, null);
        } else {
            link(first, null, helper ? restricted : diagnostics, null, null);
            if (helper) link(restricted, first, diagnostics, null, null);
            link(diagnostics, helper ? restricted : first, null, null, null);
            if (service) status("Turn on the AdSnooze service", "Step 1 of 2. This lets it dim the screen.", false);
            else status("Let AdSnooze hear your TV", "Step 2 of 2. Android asks again after a restart.", false);
        }
    }

    /** "FOX One, ESPN + 2 more". Labels are looked up only when the selection changes. */
    private String names(Set<String> packages) {
        String key = packages.toString();
        if (key.equals(armKey)) return armNames;
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (String pkg : packages) {
            if (shown == 2) break;
            out.append(shown++ == 0 ? "" : ", ").append(AppCatalog.label(getPackageManager(), pkg));
        }
        if (packages.size() > shown) out.append(" + ").append(packages.size() - shown).append(" more");
        armKey = key;
        armNames = out.toString();
        return armNames;
    }

    private void paintPhone() {
        boolean enabled = Store.lanRemoteEnabled(this);
        RelayRemoteClient.Pairing pairing = enabled ? SnoozeService.phonePairing() : null;
        boolean cloud = pairing != null;
        if (enabled && (!cloud || pairing.needsRefresh(System.currentTimeMillis()))) SnoozeService.requestPairCode();
        String url = cloud ? pairing.pairUrl : enabled ? SnoozeService.lanRemoteUrl() : null;
        boolean scannable = url != null && drawQr(url);
        set(phoneStatus, !enabled ? "Phone remote is off" : cloud ? "Ready to pair"
                : scannable ? "Scan on the same Wi-Fi" : "Connecting…");
        reveal(qrTile, scannable);
        reveal(code, cloud);
        reveal(caption, cloud);
        reveal(address, cloud);
        if (cloud && pairing != displayedPairing) {
            code.setContentDescription(pairing.pairCode);
            for (int i = 0; i < letters.length; i++) set(letters[i], pairing.pairCode.substring(i, i + 1));
            set(caption, scannable ? "Scan, or enter the code at" : "Enter the code at");
            set(address, Uri.parse(url).getAuthority());
        }
        displayedPairing = pairing;
    }

    /** Whole pixels per module and the full four-module quiet zone, so any camera locks on from the couch. */
    private boolean drawQr(String url) {
        if (url.equals(shownQrUrl)) return true;
        if (url.equals(failedQrUrl)) return false;
        try {
            QrCode qr = QrCode.encode(url);
            int modules = qr.size + 8, scale = Math.max(1, ui.px(QR_SIZE) / modules), side = modules * scale;
            Bitmap image = Bitmap.createBitmap(qr.renderArgb(scale, 4, INK, TEXT), side, side,
                    Bitmap.Config.ARGB_8888);
            image.setDensity(Bitmap.DENSITY_NONE);
            qrTile.setImageBitmap(image);
            shownQrUrl = url;
            return true;
        } catch (RuntimeException e) {
            failedQrUrl = url;
            return false;
        }
    }
}
