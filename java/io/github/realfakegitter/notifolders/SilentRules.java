package io.github.realfakegitter.notifolders;

import android.app.Notification;
import android.app.NotificationManager;

/**
 * Shared rules deciding which app notifications belong in the Silent / keep-running folder.
 * Runs in both the app process (SummaryService) and the SystemUI module process.
 */
final class SilentRules {
    // Notification.FLAG_SILENT (Android 16+), not in the compile SDK yet.
    private static final int FLAG_SILENT = 1 << 17;

    private SilentRules() {}

    static boolean isAlertLike(Notification n) {
        if (n == null) return false;
        if (n.fullScreenIntent != null) return true;
        String c = n.category;
        return Notification.CATEGORY_ALARM.equals(c)
                || Notification.CATEGORY_CALL.equals(c)
                || Notification.CATEGORY_MISSED_CALL.equals(c)
                || Notification.CATEGORY_REMINDER.equals(c)
                || Notification.CATEGORY_EVENT.equals(c);
    }

    /**
     * @param channelImportance effective importance of the notification's channel, or
     *        {@link NotificationManager#IMPORTANCE_UNSPECIFIED} when it cannot be determined.
     */
    static boolean isSilent(Notification n, int channelImportance) {
        if (n == null) return false;
        // Phone rings, alarms and other alert-like notifications (e.g. Majic Tile's
        // "Your phone is ringing" with a stop action) must stay visible outside a Silent folder.
        if (isAlertLike(n)) return false;
        int f = n.flags;
        if ((f & Notification.FLAG_FOREGROUND_SERVICE) != 0
                || (f & Notification.FLAG_ONGOING_EVENT) != 0
                || (f & FLAG_SILENT) != 0) {
            return true;
        }
        // Low/min importance channels are silent (no sound or heads-up), even when the app
        // does not mark its notification ongoing (e.g. TeraBox backup progress/completion).
        return channelImportance >= NotificationManager.IMPORTANCE_MIN
                && channelImportance < NotificationManager.IMPORTANCE_DEFAULT;
    }
}
