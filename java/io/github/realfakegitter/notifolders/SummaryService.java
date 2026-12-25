package io.github.realfakegitter.notifolders;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Watches all notifications and keeps the folder summaries in sync. */
public class SummaryService extends NotificationListenerService {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Set<String> lastActiveNormal = Collections.emptySet();
    private static volatile boolean connected = false;
    private static volatile SummaryService instance = null;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            recompute();
        }
    };

    @Override
    public void onListenerConnected() {
        instance = this;
        connected = true;
        // Repost summaries so SystemUI module captures them and rebuilds groups.
        Summaries.forgetAll();
        recompute();
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) instance = null;
        connected = false;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn != null && getPackageName().equals(sbn.getPackageName())) return;
        // Keep this tiny: the sooner the folder summary reflects a new notification, the sooner
        // SystemUI can group it under the folder.
        MAIN.removeCallbacks(refresh);
        MAIN.postDelayed(refresh, 10);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null && getPackageName().equals(sbn.getPackageName())) {
            String tag = sbn.getTag();
            // Hidden placeholder anchors are housekeeping; their removal must not trigger a
            // refresh, otherwise cancelling them can loop forever.
            if (tag != null && tag.startsWith(Summaries.ANCHOR_TAG_PREFIX)) return;
            // Our folder summary was removed (e.g. swiped away): remember to post it again.
            try {
                android.app.Notification n = sbn.getNotification();
                String fid = n == null || n.extras == null ? null
                        : n.extras.getString(Summaries.EXTRA_FOLDER_ID);
                if (fid == null && n != null && n.getGroup() != null
                        && n.getGroup().startsWith(Summaries.GROUP_PREFIX)) {
                    fid = n.getGroup().substring(Summaries.GROUP_PREFIX.length());
                }
                // The empty-folder probe is canceled on purpose right after posting; do not
                // treat its removal as a user swipe and never re-post it in a loop.
                if (n != null && n.extras != null
                        && n.extras.getBoolean(Summaries.EXTRA_EMPTY, false)) {
                    return;
                }
                if (fid != null) Summaries.forget(fid);
            } catch (Throwable ignored) {
            }
            MAIN.removeCallbacks(refresh);
            MAIN.postDelayed(refresh, 150);
            return;
        }
        // Debounce removals a bit: during "clear all" many removals arrive together, and we do
        // not want to re-post a folder summary in the middle of that.
        MAIN.removeCallbacks(refresh);
        MAIN.postDelayed(refresh, 450);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn,
            RankingMap rankingMap, int reason) {
        onNotificationRemoved(sbn);
    }

    private void recompute() {
        ActiveState st = activeState();
        Summaries.refresh(this, st.normal, st.silent);
    }

    /** Called by the UI after folder definitions changed. */
    public static void refreshFromUi(Context ctx) {
        SummaryService s = instance;
        if (s != null) {
            // Ask the live listener directly, so a fresh app process (empty lastActive) still
            // posts folder summaries right away.
            ActiveState st = s.activeState();
            Summaries.refresh(ctx, st.normal, st.silent);
        } else {
            Summaries.refresh(ctx, lastActiveNormal, lastActiveSilent);
        }
    }

    private static final class ActiveState {
        final Set<String> normal;
        final Set<String> silent;
        ActiveState(Set<String> normal, Set<String> silent) { this.normal = normal; this.silent = silent; }
    }

    private static volatile Set<String> lastActiveSilent = Collections.emptySet();

    private final java.util.List<String> assignedCache = new java.util.ArrayList<>();
    private final java.util.Map<String, String> labelCache = new java.util.HashMap<>();
    private long cacheTime = 0;

    private void loadPkgLabels() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - cacheTime < 1500 && !assignedCache.isEmpty()) return;
        cacheTime = now;
        assignedCache.clear();
        labelCache.clear();
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            for (FolderStore.Folder f : FolderStore.load(this)) {
                for (String pkg : f.pkgs) {
                    if (assignedCache.contains(pkg)) continue;
                    assignedCache.add(pkg);
                    try {
                        CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
                        if (label != null && label.toString().trim().length() > 0) {
                            labelCache.put(label.toString().trim().toLowerCase(java.util.Locale.ROOT), pkg);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Resolve a notification's owning configured app. Some apps (e.g. Vector) post their
     * notifications under the "android" package with an "android.substName" label; map that
     * label back to the app assigned to a folder.
     */
    private String resolvePkg(StatusBarNotification s) {
        String pkg = s.getPackageName();
        if (assignedCache.contains(pkg)) return pkg;
        try {
            android.app.Notification n = s.getNotification();
            if (n != null && n.extras != null) {
                String subst = n.extras.getString("android.substName");
                if (subst != null && subst.trim().length() > 0) {
                    String cand = labelCache.get(subst.trim().toLowerCase(java.util.Locale.ROOT));
                    if (cand != null) return cand;
                }
            }
        } catch (Throwable ignored) {
        }
        return pkg;
    }

    private ActiveState activeState() {
        loadPkgLabels();
        Set<String> normal = new HashSet<>();
        Set<String> silent = new HashSet<>();
        try {
            StatusBarNotification[] act = getActiveNotifications();
            if (act != null) {
                for (StatusBarNotification s : act) {
                    if (s == null || s.getPackageName() == null) continue;
                    if (getPackageName().equals(s.getPackageName())) continue;
                    // App-posted / system aggregate group summaries are dropped by the module
                    // and never appear inside a folder, so they must not keep an empty folder
                    // on screen.
                    android.app.Notification an = s.getNotification();
                    if (an != null && (an.flags & android.app.Notification.FLAG_GROUP_SUMMARY) != 0) {
                        continue;
                    }
                    String resolved = resolvePkg(s);
                    if (isSilentKeepalive(s)) silent.add(resolved);
                    else normal.add(resolved);
                }
            }
        } catch (Throwable ignored) {
        }
        lastActiveNormal = normal;
        lastActiveSilent = silent;
        return new ActiveState(normal, silent);
    }

    static boolean isSilentKeepalive(StatusBarNotification s) {
        try {
            android.app.Notification n = s.getNotification();
            if (n == null) return false;
            int f = n.flags;
            boolean service = (f & android.app.Notification.FLAG_FOREGROUND_SERVICE) != 0;
            boolean ongoing = (f & android.app.Notification.FLAG_ONGOING_EVENT) != 0;
            if (!service && !ongoing) return false;
            // Alert-like ongoing notifications (phone ring/alarm with a stop action) are not
            // background keepalives and belong outside the Silent folder.
            if (n.fullScreenIntent != null) return false;
            String c = n.category;
            if (android.app.Notification.CATEGORY_ALARM.equals(c)
                    || android.app.Notification.CATEGORY_CALL.equals(c)
                    || android.app.Notification.CATEGORY_MISSED_CALL.equals(c)
                    || android.app.Notification.CATEGORY_REMINDER.equals(c)
                    || android.app.Notification.CATEGORY_EVENT.equals(c)) return false;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isConnected() {
        return connected;
    }
}
