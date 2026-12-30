package tv.adsnooze.app;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.Toast;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Asks for audio/screen capture (auto-granted once the PROJECT_MEDIA appop is allowed), then starts CaptureService.
 *
 * One consent flow at a time, process-wide: launch() is the only entry point (SnoozeService and SetupActivity), and a
 * second request while one is pending (or capture already runs) is a no-op. Each flow has a request id; only the
 * flow that still owns the pending slot may report a failure, so a stale or duplicate activity can't turn detection
 * off under a newer, successful one. The stage survives recreation, so a recreated activity waits for the Android
 * callback already in flight instead of asking again.
 */
public class CaptureActivity extends Activity {
    static final String EXTRA_REQUEST_ID = "requestId";
    private static final String STATE_STAGE = "stage", STATE_REQUEST_ID = "requestId", STATE_FINISHED = "finished";
    private static final int STAGE_INIT = 0, STAGE_PERM = 1, STAGE_CONSENT = 2;
    private static final int REQ_CAPTURE = 1, REQ_PERM = 2;

    private static final AtomicLong nextId = new AtomicLong(1);
    private static volatile long pendingId = 0L;
    private static volatile long pendingSinceMs = 0L;
    private static final long PENDING_TTL_MS = 60_000L;

    private int stage = STAGE_INIT;
    private long requestId;
    private boolean finished;

    /** A consent flow was started less than PENDING_TTL_MS ago and hasn't finished. */
    static boolean isConsentPending() {
        return pendingId != 0L && (SystemClock.elapsedRealtime() - pendingSinceMs) < PENDING_TTL_MS;
    }

    /**
     * Opens the consent flow unless capture already runs or a flow is pending. True when capture runs, a flow is
     * pending, or the activity started; false when it couldn't be started (the caller reports the failure).
     */
    static boolean launch(Context context) {
        if (CaptureService.running || isConsentPending()) return true;
        long id = register();
        Intent i = new Intent(context, CaptureActivity.class).putExtra(EXTRA_REQUEST_ID, id);
        if (!(context instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(i);
            return true;
        } catch (RuntimeException e) {
            clearPending(id);
            Store.log(context, "couldn't open capture consent: " + e);
            return false;
        }
    }

    private static synchronized long register() {
        long id = nextId.getAndIncrement();
        pendingSinceMs = SystemClock.elapsedRealtime();
        pendingId = id;
        return id;
    }

    /** Releases the pending slot if id still owns it; true if it did. */
    private static synchronized boolean clearPending(long id) {
        if (id == 0L || pendingId != id) return false;
        pendingId = 0L;
        pendingSinceMs = 0L;
        return true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            stage = savedInstanceState.getInt(STATE_STAGE, STAGE_INIT);
            requestId = savedInstanceState.getLong(STATE_REQUEST_ID, 0L);
            finished = savedInstanceState.getBoolean(STATE_FINISHED, false);
        } else {
            requestId = getIntent() != null ? getIntent().getLongExtra(EXTRA_REQUEST_ID, 0L) : 0L;
        }
        if (finished) {
            finish();
            return;
        }
        if (requestId == 0L) {
            // Launched directly (not through launch()): join the single flight like any other request.
            if (CaptureService.running || isConsentPending()) {
                finished = true;
                finish();
                return;
            }
            requestId = register();
        }
        // Recreated mid-flow: the permission or consent callback is already on its way to this activity.
        if (stage != STAGE_INIT) return;
        // hearing the TV needs the microphone permission (AudioPlaybackCapture): ask once, on screen
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stage = STAGE_PERM;
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_PERM);
            return;
        }
        startCapture();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_STAGE, stage);
        outState.putLong(STATE_REQUEST_ID, requestId);
        outState.putBoolean(STATE_FINISHED, finished);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode != REQ_PERM || finished || stage != STAGE_PERM) return;
        if (results == null || results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED) {
            fail("audio permission denied", "Ad detection needs the audio permission to hear the TV",
                    "audio permission refused: ad detection can't hear the TV");
            return;
        }
        stage = STAGE_INIT;
        startCapture();
    }

    private void startCapture() {
        stage = STAGE_CONSENT;
        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            Intent consent = Build.VERSION.SDK_INT >= 34
                    // Android 14+: capture the whole display, skipping the single-app picker.
                    ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : mpm.createScreenCaptureIntent();
            startActivityForResult(consent, REQ_CAPTURE);
        } catch (RuntimeException e) {
            fail("screen capture unavailable", "Screen capture consent is unavailable on this TV",
                    "screen capture consent unavailable: " + e);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_CAPTURE || finished) return;
        if (resultCode != RESULT_OK || data == null) {
            Store.log(this, "capture not granted: ad detection can't hear the TV");
            finishFlow("capture consent cancelled");
            return;
        }
        ComponentName cn;
        try {
            cn = startForegroundService(new Intent(this, CaptureService.class)
                    .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(CaptureService.EXTRA_DATA, data));
        } catch (RuntimeException e) {
            fail("capture start blocked", "Could not start audio capture service", "capture service start failed: " + e);
            return;
        }
        if (cn == null) {
            fail("capture start blocked", "Could not start audio capture service", "capture service not found");
            return;
        }
        // CaptureService now owns the outcome (it reports its own failures).
        finished = true;
        clearPending(requestId);
        finish();
    }

    /** Logs, tells the user, turns detection back off (if this flow still owns it), and closes. */
    private void fail(String why, String toast, String logLine) {
        if (finished) return;
        Store.log(this, logLine);
        Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
        finishFlow(why);
    }

    private void finishFlow(String why) {
        finished = true;
        // Only the current flow may report, and never over a capture that is running (e.g. a newer grant).
        if (clearPending(requestId) && !CaptureService.running) SnoozeService.captureFailed(this, why);
        finish();
    }

    /** singleTask: a relaunch while this flow is still open lands here; the flow in flight answers for it. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        long id = intent != null ? intent.getLongExtra(EXTRA_REQUEST_ID, 0L) : 0L;
        if (id == 0L || id == requestId) return;
        if (finished) {
            clearPending(id);
            return;
        }
        requestId = id;   // launch() registered id as the pending flow; this activity now answers for it
    }

    @Override
    protected void onDestroy() {
        if (isFinishing() && clearPending(requestId) && !finished && !CaptureService.running) {
            // Closed before any answer (e.g. Back over the permission prompt): allow a retry.
            finished = true;
            SnoozeService.captureFailed(this, "capture consent closed");
        }
        super.onDestroy();
    }
}
