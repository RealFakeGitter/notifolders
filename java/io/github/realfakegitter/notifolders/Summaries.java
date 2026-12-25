package io.github.realfakegitter.notifolders;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Posts one "folder" summary notification per folder that currently has at least one
 * notification from one of its apps. The summary is what the LSPosed module hooks into
 * (its group key becomes the group key of every notification in the folder).
 */
public final class Summaries {
    public static final String EXTRA_PKGS = "io.github.realfakegitter.notifolders.PKGS";
    public static final String EXTRA_FOLDER_NAME = "io.github.realfakegitter.notifolders.FOLDER_NAME";
    public static final String EXTRA_SILENT_ONLY = "io.github.realfakegitter.notifolders.SILENT_ONLY";
    public static final String EXTRA_TRANSPARENCY = "io.github.realfakegitter.notifolders.TRANSPARENCY";
    public static final String EXTRA_ANCHOR = "io.github.realfakegitter.notifolders.ANCHOR";
    public static final String EXTRA_FOLDER_ID = "io.github.realfakegitter.notifolders.FOLDER_ID";
    public static final String EXTRA_SUMMARY = "io.github.realfakegitter.notifolders.SUMMARY";
    public static final String EXTRA_EMPTY = "io.github.realfakegitter.notifolders.EMPTY";
    public static final String ANCHOR_TAG_PREFIX = "nf-anchor:";
    public static final int ANCHOR_COUNT = 3;
    public static final String CHANNEL_ID = "folders";
    public static final String GROUP_PREFIX = "nf:";

    // last posted signature per folder id, so unchanged state does not re-post
    private static final Map<String, String> LAST = new HashMap<>();
    private static final Set<String> CLEARED_LEGACY = new HashSet<>();
    private static final Set<String> ANCHORED = new HashSet<>();
    private static boolean cleanedAggregate = false;
    private static boolean channelReady = false;

    private Summaries() {}

    public static synchronized void refresh(Context ctx, Collection<String> normalPkgs, Collection<String> silentPkgs) {
        Context app = ctx.getApplicationContext();
        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        ensureChannel(app, nm);

        if (!cleanedAggregate) {
            cleanedAggregate = true;
            // Remove the orphaned aggregate that older builds triggered in NotificationManagerService.
            String pkg = app.getPackageName();
            nm.cancel("0|" + pkg + "|g:Aggregate_AlertingSection", 0);
            nm.cancel("0|" + pkg + "|g:Aggregate_SilentSection", 0);
        }
        List<FolderStore.Folder> folders = FolderStore.load(app);
        Set<String> normal = new HashSet<>(normalPkgs);
        Set<String> silent = new HashSet<>(silentPkgs);
        boolean hasSilentFolder = false;
        for (FolderStore.Folder f : folders) {
            if (f.silentOnly) { hasSilentFolder = true; break; }
        }

        Set<String> liveFolderIds = new HashSet<>();
        for (FolderStore.Folder f : folders) {
            liveFolderIds.add(f.id);
            // Apps this folder owns: its own list, plus (for a silent-only folder) every app
            // in a normal folder, because keepalives from those apps belong in the silent folder.
            List<String> assigned = new ArrayList<>(f.pkgs);
            if (f.silentOnly) {
                for (FolderStore.Folder other : folders) {
                    if (!other.silentOnly) for (String pkg : other.pkgs) {
                        if (!assigned.contains(pkg)) assigned.add(pkg);
                    }
                }
            }
            List<String> inFolder = new ArrayList<>();
            for (String pkg : assigned) {
                boolean has;
                if (f.silentOnly) {
                    has = silent.contains(pkg);
                } else {
                    // Keepalive notifications are moved to the silent folder by the module when
                    // one exists, so they must not keep a normal folder summary alive on their own.
                    has = normal.contains(pkg) || (!hasSilentFolder && silent.contains(pkg));
                }
                if (has) inFolder.add(pkg);
            }
            int count = inFolder.size();
            int nid = notificationId(f.id);
            // New tag keeps our summaries out of keys NMS already rewrote in older builds.
            String summaryTag = "nfsum:" + f.id;
            String legacyTag = "nf:" + f.id;
            if (CLEARED_LEGACY.add(f.id)) {
                // Old builds used raw groups (and hidden anchors), which NotificationManagerService
                // aggregated into g:Aggregate_AlertingSection. Remove those records for good.
                nm.cancel(legacyTag, nid);
                nm.cancel(ANCHOR_TAG_PREFIX + f.id, anchorNotificationId(f.id));
            }
            boolean empty = count == 0;
            // Signature covers the full assignment too, so editing folders (even empty ones)
            // always re-posts the summary and makes the SystemUI module reload the new config.
            String sig = "v11|" + folders.indexOf(f) + "|" + f.name + "|" + f.silentOnly + "|" + f.transparency + "|" + assigned + "|" + inFolder + "|" + empty;
            if (sig.equals(LAST.get(f.id))) continue;
            LAST.put(f.id, sig);
            if (empty && ANCHORED.remove(f.id)) {
                for (int i = 0; i < ANCHOR_COUNT; i++) {
                    nm.cancel(ANCHOR_TAG_PREFIX + f.id + ":" + i, anchorNotificationId(f.id, i));
                }
            }
            // Always post a summary, even for an empty folder. The module reads the empty
            // marker (updating its config) and hides it, so the folder only appears once it has
            // notifications, while new notifications are mapped correctly from the start.
            // Use a real app group nf:<id> with the summary plus 3 hidden placeholder children.
            // That keeps NotificationManagerService's GroupHelper from auto-grouping our own
            // notifications into Aggregate_*Section (which rewrote keys and crashed SystemUI),
            // while also keeping the group non-sparse (>=3 children). SystemUI hides the
            // placeholders and supplies the folder grouping for the apps' notifications.
            nm.notify(summaryTag, nid, build(app, f, inFolder, empty));
            if (empty) {
                // The module captures the updated config when the summary is posted, then
                // drops the empty marker. Cancel it right away so no stale summary lingers.
                nm.cancel(summaryTag, nid);
                if (ANCHORED.remove(f.id)) {
                    for (int i = 0; i < ANCHOR_COUNT; i++) {
                        nm.cancel(ANCHOR_TAG_PREFIX + f.id + ":" + i, anchorNotificationId(f.id, i));
                    }
                }
            } else if (ANCHORED.add(f.id)) {
                Notification anchor = buildAnchor(app, f);
                for (int i = 0; i < ANCHOR_COUNT; i++) {
                    nm.notify(ANCHOR_TAG_PREFIX + f.id + ":" + i,
                            anchorNotificationId(f.id, i), anchor);
                }
            }
            android.util.Log.i("Notifolders", "posted folder summary nf:" + f.id + " '" + f.name
                    + "' apps=" + inFolder + (empty ? " (empty)" : ""));
        }
        // folders that were deleted
        List<String> stale = new ArrayList<>();
        for (String id : LAST.keySet()) {
            if (!liveFolderIds.contains(id)) stale.add(id);
        }
        for (String id : stale) {
            LAST.remove(id);
            ANCHORED.remove(id);
            CLEARED_LEGACY.remove(id);
            nm.cancel("nf:" + id, notificationId(id));
            nm.cancel("nfsum:" + id, notificationId(id));
            nm.cancel(ANCHOR_TAG_PREFIX + id, anchorNotificationId(id));
            for (int i = 0; i < ANCHOR_COUNT; i++) {
                nm.cancel(ANCHOR_TAG_PREFIX + id + ":" + i, anchorNotificationId(id, i));
            }
        }
    }

    private static Notification build(Context app, FolderStore.Folder f, List<String> inFolder, boolean empty) {
        int count = inFolder.size();
        String text = empty ? "No notifications"
                : (count == 1 ? "1 notification" : count + " notifications")
                    + (f.silentOnly ? " (silent only)" : "");

        Intent open = new Intent(app, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(app, 1000 + (f.id.hashCode() & 0xffff),
                open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_folder)
                .setContentTitle(f.name)
                .setContentText(text)
                .setContentIntent(pi)
                .setGroup(GROUP_PREFIX + f.id)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(false)
                .setAutoCancel(false)
                .setLocalOnly(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE);
        Notification n = b.build();
        // GroupHelper needs to see this as the group's real summary (>=3 placeholder children
        // accompany it), so NotificationManagerService leaves the group and key untouched.
        n.flags |= 0x00000200; // FLAG_GROUP_SUMMARY
        n.flags &= ~0x00000400; // not FLAG_AUTOGROUP_SUMMARY
        n.extras.putString(EXTRA_FOLDER_ID, f.id);
        n.extras.putBoolean(EXTRA_SUMMARY, true);
        n.extras.putStringArrayList(EXTRA_PKGS, new ArrayList<>(inFolder));
        n.extras.putString(EXTRA_FOLDER_NAME, f.name);
        n.extras.putBoolean(EXTRA_SILENT_ONLY, f.silentOnly);
        n.extras.putInt(EXTRA_TRANSPARENCY, Math.max(0, Math.min(100, f.transparency)));
        if (empty) n.extras.putBoolean(EXTRA_EMPTY, true);
        // SystemUI labels a group row with the summary's app name; make that the folder name.
        n.extras.putString("android.substName", f.name);
        return n;
    }

    private static Notification buildAnchor(Context app, FolderStore.Folder f) {
        Intent open = new Intent(app, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(app, 2000 + (f.id.hashCode() & 0xffff),
                open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_folder)
                .setContentTitle(f.name)
                .setContentIntent(pi)
                .setGroup(GROUP_PREFIX + f.id)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(false)
                .setAutoCancel(false)
                .setLocalOnly(true)
                .setVisibility(Notification.VISIBILITY_SECRET);
        Notification n = b.build();
        n.flags |= 0x00000002; // FLAG_ONGOING_EVENT: survives lock-screen unseen filters
        n.extras.putString(EXTRA_FOLDER_ID, f.id);
        n.extras.putBoolean(EXTRA_ANCHOR, true);
        return n;
    }

    private static void ensureChannel(Context app, NotificationManager nm) {
        if (channelReady) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Notification folders",
                NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("Folder rows that hold notifications in the shade");
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.enableLights(false);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        channelReady = true;
    }

    public static int notificationId(String folderId) {
        return ("nf:" + folderId).hashCode() & 0x7fffffff;
    }

    public static int anchorNotificationId(String folderId) {
        return ("nf-anchor:" + folderId).hashCode() & 0x7fffffff;
    }

    public static int anchorNotificationId(String folderId, int index) {
        return ("nf-anchor:" + folderId + ":" + index).hashCode() & 0x7fffffff;
    }

    /** Forget that a folder summary is posted, so the next refresh posts it again. */
    public static synchronized void forget(String folderId) {
        LAST.remove(folderId);
        // A dismissed folder summary also dismisses its placeholder anchors; post them again.
        ANCHORED.remove(folderId);
    }

    public static synchronized void forgetAll() {
        LAST.clear();
    }
}
