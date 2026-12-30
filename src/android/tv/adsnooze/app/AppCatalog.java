package tv.adsnooze.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class AppCatalog {
    private AppCatalog() {}

    static final String GOOGLE_CAST_PKG = "com.google.android.apps.mediashell";

    private static final String[] STREAMING_PRIORITY = {
            "com.google.android.youtube.tvunplugged",      // YouTube TV (TV)
            "com.google.android.apps.youtube.unplugged",   // YouTube TV (mobile)
            GOOGLE_CAST_PKG,                               // Google Cast / Casting (YouTube TV Cast, etc.)
            "com.espn.score_center",                       // ESPN
            "com.espn.gtv",                                // ESPN (Google TV)
            "com.fox.foxone",                              // FOX One
            "com.foxsports.android",                       // Fox Sports
            "com.foxsports.android.foxsportsgo",           // Fox Sports Go
            "com.fox.now",                                 // FOX Now
            "com.peacocktv.peacockandroid",                // Peacock
            "com.peacock.peacockfiretv",                   // Peacock TV
            "com.cbs.ott",                                 // Paramount+ (TV)
            "com.cbs.app",                                 // Paramount+
            "com.amazon.amazonvideo.livingroom",           // Prime Video (TV)
            "com.amazon.avod.thirdpartyclient",            // Prime Video
            "com.hulu.livingroomplus",                     // Hulu (TV)
            "com.hulu.plus",                               // Hulu
            "com.sling",                                   // Sling TV
            "tv.fubo.mobile",                              // Fubo
            "com.fubo.firetv.screen",                      // Fubo TV
            "com.att.tv",                                  // DirecTV Stream
            "com.directv.dvrscheduler",                    // DirecTV
            "com.wbd.stream",                              // Max
            "com.hbo.hbonow",                              // HBO / Max legacy
            "com.apple.atve.androidtv.appletv",            // Apple TV
            "com.apple.atve.sony.appletv",                 // Apple TV (Sony)
            "com.gotv.nflgamecenter.us.lite",              // NFL
            "com.nfl.android.tv",                          // NFL TV
            "com.nbaimd.gametime.nba2011",                 // NBA
            "com.mlb.android",                             // MLB
            "com.nhl.gc1112.free",                         // NHL
            "com.plexapp.android",                         // Plex
            "org.xbmc.kodi",                               // Kodi
            "com.google.android.youtube.tv",               // YouTube (TV)
            "com.google.android.youtube",                  // YouTube
            "com.handmark.sportcaster",                    // CBS Sports
            "com.nbcsports.liveextra",                     // NBC Sports
            "com.turner.tnt.android.networkapp",           // TNT / Sports
            "com.dazn",                                    // DAZN
            "com.tubitv",                                  // Tubi
            "tv.pluto.android",                            // Pluto TV
            "ar.tvplayer.tv",                              // TiviMate
            "com.getchannels.dvr.app",                     // Channels DVR
            "com.silicondust.view"                         // HDHomeRun
    };
    private static final Map<String, Integer> PRIORITY_INDEX = new HashMap<>();
    static {
        for (int i = 0; i < STREAMING_PRIORITY.length; i++) PRIORITY_INDEX.put(STREAMING_PRIORITY[i], i);
    }

    static final class AppEntry {
        final String pkg;
        final String label;
        final boolean streaming;
        AppEntry(String pkg, String label, boolean streaming) {
            this.pkg = pkg;
            this.label = label;
            this.streaming = streaming;
        }
    }

    static Set<String> launchers(PackageManager pm) {
        Set<String> launchers = new HashSet<>();
        try {
            List<ResolveInfo> homes = pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
            if (homes != null) {
                for (ResolveInfo ri : homes) {
                    if (ri.activityInfo != null && ri.activityInfo.packageName != null) {
                        launchers.add(ri.activityInfo.packageName);
                    }
                }
            }
        } catch (RuntimeException ignored) { }

        return launchers;
    }

    static boolean isLauncher(Set<String> launchers, String pkg) {
        if (launchers.contains(pkg)) return true;
        String low = pkg.toLowerCase(Locale.US);
        return low.contains("tvlauncher") || low.contains("launcherx") || low.contains("leanbacklauncher")
                || "com.android.launcher3".equals(low);
    }

    /** The name a viewer would recognize, or the last part of the package when the app isn't visible to us. */
    static String label(PackageManager pm, String pkg) {
        if (GOOGLE_CAST_PKG.equals(pkg)) return "Google Cast";
        try {
            CharSequence name = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            if (name != null && name.toString().trim().length() > 0) return name.toString().trim();
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
        return pkg.substring(pkg.lastIndexOf('.') + 1);
    }

    static List<AppEntry> load(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Set<String> launchers = launchers(pm);
        Map<String, AppEntry> byPkg = new HashMap<>();
        String self = ctx.getPackageName();
        Intent[] queries = {
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        };
        for (Intent q : queries) {
            try {
                List<ResolveInfo> list = pm.queryIntentActivities(q, 0);
                if (list == null) continue;
                for (ResolveInfo ri : list) {
                    if (ri.activityInfo == null || ri.activityInfo.packageName == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    if (pkg.equals(self) || isLauncher(launchers, pkg) || byPkg.containsKey(pkg)) continue;
                    CharSequence cs = ri.loadLabel(pm);
                    String label = cs != null && cs.length() > 0 ? cs.toString().trim() : pkg;
                    byPkg.put(pkg, new AppEntry(pkg, label, PRIORITY_INDEX.containsKey(pkg)));
                }
            } catch (RuntimeException ignored) { }
        }

        // Include Google Cast receiver when present on the TV (it has no launcher icon).
        if (!byPkg.containsKey(GOOGLE_CAST_PKG)) {
            try {
                pm.getApplicationInfo(GOOGLE_CAST_PKG, 0);
                byPkg.put(GOOGLE_CAST_PKG, new AppEntry(GOOGLE_CAST_PKG, "Google Cast / Casting", true));
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
        }

        // Also include any previously saved packages even if temporarily not returned by queryIntentActivities
        Set<String> saved = Store.autoArmApps(ctx);
        for (String pkg : saved) {
            if (!byPkg.containsKey(pkg) && !pkg.equals(self) && !isLauncher(launchers, pkg)) {
                byPkg.put(pkg, new AppEntry(pkg, label(pm, pkg), PRIORITY_INDEX.containsKey(pkg)));
            }
        }

        List<AppEntry> result = new ArrayList<>(byPkg.values());
        Collections.sort(result, (a, b) -> {
            Integer pa = PRIORITY_INDEX.get(a.pkg);
            Integer pb = PRIORITY_INDEX.get(b.pkg);
            if (pa != null && pb != null) return Integer.compare(pa, pb);
            if (pa != null) return -1;
            if (pb != null) return 1;
            boolean sa = saved.contains(a.pkg), sb = saved.contains(b.pkg);
            if (sa != sb) return sa ? -1 : 1;
            int order = a.label.compareToIgnoreCase(b.label);
            return order != 0 ? order : a.pkg.compareTo(b.pkg);
        });
        return result;
    }
}
