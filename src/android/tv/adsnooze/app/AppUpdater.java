package tv.adsnooze.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;

/** Only an explicit Install action reaches this download and PackageInstaller path. */
final class AppUpdater {
    private static PackageInfo installed(Context ctx) throws PackageManager.NameNotFoundException {
        return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
    }

    private static byte[] certificate(PackageInfo pkg) throws GeneralSecurityException {
        if (pkg == null || pkg.signingInfo == null) throw new GeneralSecurityException("No signing info");
        Signature[] signers = pkg.signingInfo.getApkContentsSigners();
        // AdSnooze releases have one current signer. No partial matches or historical keys.
        if (signers == null || signers.length != 1 || signers[0] == null)
            throw new GeneralSecurityException("Expected a single signer");
        return signers[0].toByteArray();
    }

    static long installedVersion(Context ctx) throws PackageManager.NameNotFoundException {
        return installed(ctx).getLongVersionCode();
    }

    static PublicKey releaseKey(Context ctx) throws GeneralSecurityException, PackageManager.NameNotFoundException {
        return CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certificate(installed(ctx)))).getPublicKey();
    }

    private static boolean permitted(Context ctx) {
        try {
            if (ctx.getPackageManager().canRequestPackageInstalls()) return true;
        } catch (SecurityException restricted) {
            UpdateCoordinator.failed(ctx, "Android has blocked installs from AdSnooze");
            return false;
        }
        UpdateCoordinator.permissionNeeded(ctx);
        try {
            ctx.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException unavailable) {
            UpdateCoordinator.failed(ctx, "In Settings, allow AdSnooze to install unknown apps, then choose Install again");
        }
        return false;
    }

    static void install(Context ctx, UpdateManifest.Apk apk, UpdateIO io)
            throws IOException, GeneralSecurityException, PackageManager.NameNotFoundException {
        PackageManager pm = ctx.getPackageManager();
        if (!apk.available(installed(ctx).getLongVersionCode(), Build.VERSION.SDK_INT))
            throw new GeneralSecurityException("Ineligible version");
        if (!permitted(ctx)) return;
        File dir = new File(ctx.getCacheDir(), "updates");
        if (!dir.isDirectory() && !dir.mkdir()) throw new IOException("Cannot create updates cache");
        File[] stale = dir.listFiles();
        if (stale != null) for (File f : stale) if (f.getName().matches("adsnooze-[0-9]+\\.apk")) f.delete();
        File file = new File(dir, "adsnooze-" + apk.code + ".apk");
        try {
            io.download(apk, file, bytes -> UpdateCoordinator.progress = (int) (100L * bytes / apk.size));
            UpdateCoordinator.state = "verifying";
            io.check();
            PackageInfo archive = pm.getPackageArchiveInfo(file.getAbsolutePath(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
            PackageInfo current = installed(ctx);
            if (archive == null || !ctx.getPackageName().equals(archive.packageName)
                    || !apk.name.equals(archive.versionName) || apk.code != archive.getLongVersionCode()
                    || !apk.available(current.getLongVersionCode(), Build.VERSION.SDK_INT)
                    || archive.applicationInfo == null || archive.applicationInfo.minSdkVersion != apk.minSdk)
                throw new GeneralSecurityException("APK metadata mismatch");
            apk.verifySigner(certificate(current), certificate(archive));
            io.check();
            installSession(ctx, pm.getPackageInstaller(), file, apk, io);
        } finally {
            if (file.exists() && !file.delete()) Store.log(ctx, "Could not remove cached APK");
        }
    }

    private static void installSession(Context ctx, PackageInstaller installer, File file,
                                       UpdateManifest.Apk apk, UpdateIO io) throws IOException {
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        params.setSize(apk.size);
        if (Build.VERSION.SDK_INT >= 31)
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        int id = installer.createSession(params);
        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (FileInputStream in = new FileInputStream(file);
                 OutputStream out = session.openWrite("base.apk", 0, apk.size)) {
                io.copy(in, out, apk, null);
                session.fsync(out);
            }
            io.check();
            // PackageInstaller fills in status and may send both pending and terminal callbacks.
            Intent result = new Intent(ctx, UpdateInstallReceiver.class).setAction(UpdateInstallReceiver.action(id));
            int flags = PendingIntent.FLAG_CANCEL_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent callback = PendingIntent.getBroadcast(ctx, id, result, flags);
            io.check();
            if (!permitted(ctx)) return; // Trust may have been revoked during the download.
            UpdateCoordinator.awaitingConfirmation(ctx, id);
            session.commit(callback.getIntentSender());
            committed = true;
        } finally {
            if (!committed) {
                try { installer.abandonSession(id); } catch (RuntimeException alreadyClosed) { }
            }
        }
    }
}
