package io.github.realfakegitter.notifolders;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.res.ColorStateList;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * LSPosed module part. Runs inside com.android.systemui.
 *
 * Every folder has a real summary notification posted by the Notifolders app
 * (group "nf:<folderId>"). This module makes SystemUI treat every notification whose package
 * belongs to that folder as if it had the folder summary's group key. SystemUI then does all the
 * real work itself: grouping, collapsing, expanding, dismissing.
 */
public class ModuleMain extends XposedModule {
    private static final String TAG = "Notifolders";
    private static final String PKG = "io.github.realfakegitter.notifolders";
    private static final String EXTRA_PKGS = PKG + ".PKGS";
    private static final String EXTRA_FOLDER_NAME = PKG + ".FOLDER_NAME";
    private static final String EXTRA_FOLDER_ID = PKG + ".FOLDER_ID";
    private static final String EXTRA_SUMMARY = PKG + ".SUMMARY";
    private static final String EXTRA_DEMOTED = PKG + ".DEMOTED";
    private static final String EXTRA_ANCHOR = PKG + ".ANCHOR";
    private static final String CONFIG_URI = "content://io.github.realfakegitter.notifolders.config";
    private static final String ACTION_RESTART_SYSUI = "io.github.realfakegitter.notifolders.ACTION_RESTART_SYSUI";
    private static final String GROUP_PREFIX = "nf:";
    private static final String SYSTEMUI = "com.android.systemui";
    private static final String LABEL_TAG = "nf_app_label";
    // SystemUI caps an expanded group at 8 children. Folder groups may show more; 64 covers
    // large folders while keeping the number of inflated rows (and memory use) bounded.
    private static final int FOLDER_MAX_VISIBLE = 64;

    private static final class FolderInfo {
        final String groupName; // "nf:<id>"
        final String name;
        final Set<String> pkgs;
        final boolean silentOnly;
        final int transparency;

        FolderInfo(String groupName, String name, Set<String> pkgs, boolean silentOnly,
                int transparency) {
            this.groupName = groupName;
            this.name = name;
            this.pkgs = pkgs;
            this.silentOnly = silentOnly;
            this.transparency = clampTransparency(transparency);
        }
    }

    private static int clampTransparency(int v) {
        return v < 0 ? 0 : (v > 100 ? 100 : v);
    }

    private final Object configLock = new Object();
    // folder group ("nf:xxx") -> info, loaded from the app's config provider
    private final Map<String, FolderInfo> foldersByGroup = new ConcurrentHashMap<>();
    // folder group ("nf:xxx") -> 0-based position chosen by the user in Notifolders
    private volatile Map<String, Integer> folderOrder = Collections.emptyMap();
    private volatile Map<String, FolderInfo> pkgToFolder = Collections.emptyMap();
    private volatile Map<String, FolderInfo> pkgToSilentFolder = Collections.emptyMap();
    private volatile Map<String, String> labelToPkg = Collections.emptyMap();
    private volatile boolean configLoaded = false;
    private volatile int lastConfigHash = 0;
    private volatile Context sysContext;
    private volatile int idAppName = -1;
    private volatile int idColumn = -1;
    private volatile int idMainColumn = -1;
    private final Set<String> loggedMapped = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> loggedDecorate = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> loggedTransparency = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> loggedCapError = Collections.synchronizedSet(new HashSet<>());
    private final java.util.concurrent.atomic.AtomicBoolean loggedCutoffRaised =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean loggedCapExtended =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final ConcurrentHashMap<String, long[]> channelImportanceCache =
            new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicBoolean loggedChannelQueryError =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static volatile Object notificationService;
    private static volatile Method getNotificationChannelMethod;
    private final Map<String, java.lang.ref.WeakReference<View>> folderSummaryRows =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Method> reflectedMethods = new ConcurrentHashMap<>();

    private volatile boolean installed;
    private volatile boolean restartReceiverRegistered;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        log(Log.INFO, TAG, "module loaded in " + param.getProcessName()
                + " (api " + getApiVersion() + ", " + getFrameworkName() + " " + getFrameworkVersion() + ")");
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        try {
            if (!SYSTEMUI.equals(param.getPackageName())) return;
            synchronized (this) {
                if (installed) return;
                installed = true;
            }
            install(param.getClassLoader());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "onPackageReady failed", t);
        }
    }

    private void install(ClassLoader cl) {
        log(Log.INFO, TAG, "installing hooks in SystemUI");

        // 1. Watch notifications entering the shade. Reload folder config whenever one of our
        //    summaries is posted, and drop our hidden anchors / empty-folder markers.
        try {
            Class<?> nc = Class.forName("com.android.systemui.statusbar.notification.collection.NotifCollection", false, cl);
            Method post = null;
            int sbnIndex = -1;
            for (Method m : nc.getDeclaredMethods()) {
                if (!m.getName().equals("postNotification")) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length != 2) continue;
                if (p[0] == StatusBarNotification.class) {
                    post = m;
                    sbnIndex = 0;
                    break;
                } else if (p[1] == StatusBarNotification.class) {
                    post = m;
                    sbnIndex = 1;
                }
            }
            if (post == null) {
                log(Log.ERROR, TAG, "NotifCollection.postNotification not found");
            } else {
                final int idx = sbnIndex;
                hook(post).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    String postSummaryFid = null;
                    int postSummaryT = -1;
                    try {
                        StatusBarNotification sbn = (StatusBarNotification) chain.getArg(idx);
                        if (isSyntheticAggregateOfOurs(sbn)) {
                            // NotificationManagerService auto-creates an aggregate summary for our
                            // folder-summary notifications; it would show an extra Notifolders icon.
                            log(Log.INFO, TAG, "skip synthetic " + sbn.getKey());
                            return null;
                        }
                        if (sbn != null && PKG.equals(sbn.getPackageName())) {
                            Notification n = sbn.getNotification();
                            Bundle ex = n == null ? null : n.extras;
                            if (ex != null && ex.getBoolean(EXTRA_SUMMARY, false)) {
                                capture(sbn);
                                if (ex.getBoolean(Summaries.EXTRA_EMPTY, false)) {
                                    // Empty folder marker: config is loaded, nothing to display.
                                    return null;
                                }
                                postSummaryFid = ex.getString(EXTRA_FOLDER_ID);
                                postSummaryT = clampTransparency(
                                        ex.getInt(Summaries.EXTRA_TRANSPARENCY, 0));
                            }
                            if (ex != null && ex.getBoolean(EXTRA_ANCHOR, false)) {
                                // Anchors stay in NotificationManagerService so its GroupHelper
                                // never sparse-groups our folder summaries, but they must never
                                // enter SystemUI's collection: they would render as duplicate
                                // folder-name rows. Single-child folders are kept grouped by
                                // the ShadeListBuilder.pruneGroupEntry hook below instead.
                                return null;
                            }
                            log(Log.INFO, TAG, "pass own " + sbn.getKey() + " flags="
                                    + (n == null ? "null" : n.flags));
                        } else if (sbn != null) {
                            // Make sure mappings exist before SystemUI reads the group key.
                            if (!configLoaded) refreshConfig();
                            String mapped = mappedKey(sbn);
                            Notification n = sbn.getNotification();
                            if (mapped != null && n != null && (n.flags & 0x00000200) != 0) {
                                // Drop the app's own group summary: inside a folder it would
                                // either steal the folder header row or show as a duplicate summary.
                                log(Log.INFO, TAG, "drop app summary " + sbn.getKey());
                                return null;
                            }
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "capture failed", t);
                    }
                    Object res = chain.proceed();
                    if (postSummaryFid != null && !postSummaryFid.isEmpty()) {
                        final String fid = postSummaryFid;
                        final int t = postSummaryT;
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                            try {
                                reapplyStoredFolderRow(fid, t);
                            } catch (Throwable ignored) {
                            }
                        });
                    }
                    return res;
                });
                log(Log.INFO, TAG, "hooked NotifCollection." + post.getName() + post.getParameterTypes().length
                        + " (sbn arg " + idx + ")");
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "NotifCollection hook failed", t);
        }

        // 2. Make SystemUI see mapped notifications as members of the folder's group.
        try {
            Method getGroupKey = StatusBarNotification.class.getDeclaredMethod("getGroupKey");
            hook(getGroupKey).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    StatusBarNotification sbn = (StatusBarNotification) chain.getThisObject();
                    String mapped = mappedKey(sbn);
                    if (mapped != null) {
                        demoteAppSummary(sbn);
                        if (loggedMapped.add(sbn.getPackageName() + "->" + mapped)) {
                            log(Log.INFO, TAG, "mapping " + sbn.getPackageName() + " -> " + mapped);
                        }
                        return mapped;
                    }
                } catch (Throwable ignored) {
                }
                return res;
            });

            // Some SystemUI paths read Notification.getGroup() directly. For our folder summary
            // report its folder group.
            Method getGroup = Notification.class.getDeclaredMethod("getGroup");
            hook(getGroup).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                try {
                    Notification n = (Notification) chain.getThisObject();
                    String g = virtualFolderGroup(n);
                    if (g != null) return g;
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });

            Method isGroup = StatusBarNotification.class.getDeclaredMethod("isGroup");
            hook(isGroup).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object res = chain.proceed();
                if (Boolean.TRUE.equals(res)) return res;
                try {
                    StatusBarNotification sbn = (StatusBarNotification) chain.getThisObject();
                    if (mappedKey(sbn) != null) {
                        demoteAppSummary(sbn);
                        return Boolean.TRUE;
                    }
                } catch (Throwable ignored) {
                }
                return res;
            });
            log(Log.INFO, TAG, "hooked StatusBarNotification.getGroupKey/isGroup");

            // Android 17 asks Notification.isGroupSummary() when picking a group's header.
            Method isGroupSummary = Notification.class.getDeclaredMethod("isGroupSummary");
            hook(isGroupSummary).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                try {
                    Notification n = (Notification) chain.getThisObject();
                    Bundle ex = n == null ? null : n.extras;
                    if (ex != null) {
                        if (ex.getBoolean(EXTRA_SUMMARY, false)) {
                            n.flags |= 0x00000200; // FLAG_GROUP_SUMMARY
                            n.flags &= ~0x00000400; // not FLAG_AUTOGROUP_SUMMARY
                            return Boolean.TRUE;
                        }
                        if (ex.getBoolean(EXTRA_DEMOTED, false)) {
                            return Boolean.FALSE;
                        }
                    }
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "hooked Notification.isGroupSummary");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "StatusBarNotification hook failed", t);
        }

        // 3. Prevent SystemUI from promoting assigned notifications out of their folder into
        //    top-level standalone rows (conversations / People section, ongoing, unseen).
        //    HeadsUpCoordinator is deliberately left alone: letting it promote an alerting
        //    notification while it is heads-up is what shows popups (e.g. camera alerts) even
        //    when the app belongs to a folder; it returns to the folder after the popup ends.
        try {
            String[] promoters = {
                    "com.android.systemui.statusbar.notification.collection.coordinator.ConversationCoordinator$notificationPromoter$1",
                    "com.android.systemui.statusbar.notification.collection.coordinator.ColorizedFgsCoordinator$1",
                    "com.android.systemui.statusbar.notification.collection.coordinator.LockScreenMinimalismCoordinator$unseenNotifPromoter$1"
            };
            int hooked = 0;
            for (String name : promoters) {
                try {
                    Class<?> c = Class.forName(name, false, cl);
                    Method m = c.getDeclaredMethod("shouldPromoteToTopLevel",
                            Class.forName("com.android.systemui.statusbar.notification.collection.NotificationEntry", false, cl));
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        try {
                            if (shouldSuppressPromotion(chain.getArg(0))) return Boolean.FALSE;
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
                    hooked++;
                } catch (Throwable ignored) {
                }
            }
            log(Log.INFO, TAG, "hooked " + hooked + " NotifPromoter.shouldPromoteToTopLevel");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "NotifPromoter hook failed", t);
        }

        // 3b. Never hide our folder summaries on the lock screen: if a summary is filtered out,
        //     ShadeListBuilder prunes its group and promotes the app's notifications to the root.
        try {
            Class<?> vis = Class.forName(
                    "com.android.systemui.statusbar.notification.interruption.KeyguardNotificationVisibilityProviderImpl",
                    false, cl);
            Method shouldHide = vis.getDeclaredMethod("shouldHideNotification",
                    Class.forName("com.android.systemui.statusbar.notification.collection.NotificationEntry", false, cl));
            hook(shouldHide).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                try {
                    StatusBarNotification sbn = entrySbn(chain.getArg(0));
                    if (sbn != null && PKG.equals(sbn.getPackageName())) {
                        Notification n = sbn.getNotification();
                        Bundle ex = n == null ? null : n.extras;
                        if (ex != null && (ex.getBoolean(EXTRA_SUMMARY, false)
                                || ex.getBoolean(EXTRA_ANCHOR, false))) {
                            return Boolean.FALSE;
                        }
                    }
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "hooked KeyguardNotificationVisibilityProviderImpl.shouldHideNotification");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "keyguard visibility hook failed: " + t);
        }

        // 3c. Keep our folder groups intact even when they have only one app notification.
        //     ShadeListBuilder.pruneGroupEntry normally promotes children of a group with fewer
        //     than 2 children (MIN_CHILDREN_FOR_GROUP) to top-level rows. Our anchors never
        //     enter SystemUI's collection, so skip that pruning for our own folder groups.
        try {
            Class<?> slb = Class.forName(
                    "com.android.systemui.statusbar.notification.collection.ShadeListBuilder", false, cl);
            Method prune = null;
            for (Method m : slb.getDeclaredMethods()) {
                if (m.getName().equals("pruneGroupEntry") && m.getParameterTypes().length == 7) {
                    prune = m;
                    break;
                }
            }
            if (prune == null) throw new NoSuchMethodException("ShadeListBuilder.pruneGroupEntry");
            hook(prune).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                try {
                    Object group = chain.getArg(0);
                    Object summary = getField(group, "mSummary");
                    Object children = getField(group, "mChildren");
                    if (isFolderSummaryEntry(summary) && children instanceof List
                            && !((List<?>) children).isEmpty()) {
                        // Keep the summary + single real child grouped as a folder.
                        return null;
                    }
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "hooked ShadeListBuilder.pruneGroupEntry (keep single-child folders)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "group prune hook failed: " + t);
        }

        // 4. Inside a folder, show each child's app name above its title. Android 17's collapsed
        //    notification template omits the app name; folders mix apps, so the name matters.
        //    Expanded and heads-up children use different templates, so decorate all of them.
        try {
            Class<?> ncv = Class.forName(
                    "com.android.systemui.statusbar.notification.row.NotificationContentView", false, cl);
            int hooked = 0;
            for (String name : new String[]{"setContractedChild", "setExpandedChild", "setHeadsUpChild"}) {
                final int kind = name.equals("setContractedChild") ? 0
                        : (name.equals("setExpandedChild") ? 1 : 2);
                for (Method m : ncv.getDeclaredMethods()) {
                    if (!m.getName().equals(name) || m.getParameterTypes().length != 1
                            || m.getParameterTypes()[0] != View.class) continue;
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object res = chain.proceed();
                        try {
                            View child = (View) chain.getArg(0);
                            if (child != null) decorateChild(chain.getThisObject(), child, kind);
                        } catch (Throwable ignored) {
                        }
                        return res;
                    });
                    hooked++;
                    log(Log.INFO, TAG, "hooked NotificationContentView." + name);
                }
            }
            if (hooked == 0) log(Log.WARN, TAG, "no NotificationContentView child setter hooked");

        } catch (Throwable t) {
            log(Log.WARN, TAG, "child app name hook failed: " + t);
        }

        // 4b. Re-apply per-folder transparency whenever a notification row refreshes its
        //     background (SystemUI resets the background drawable on updates).
        try {
            Class<?> enr = Class.forName(
                    "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow", false, cl);
            int hooked = 0;
            for (Method m : enr.getDeclaredMethods()) {
                String n = m.getName();
                if ((n.equals("onNotificationUpdated") || n.equals("updateBackgroundColors")
                        || n.equals("updateBackgroundTint")
                        || n.equals("updateBackgroundForGroupState"))
                        && m.getParameterTypes().length == 0) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object res = chain.proceed();
                        try {
                            applyFolderTransparency(chain.getThisObject());
                        } catch (Throwable ignored) {
                        }
                        return res;
                    });
                    hooked++;
                    log(Log.INFO, TAG, "hooked ExpandableNotificationRow." + n + " (transparency)");
                }
            }
            if (hooked == 0) log(Log.WARN, TAG, "no row update method hooked (transparency)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "row transparency hook failed: " + t);
        }
        // Give contracted/expanded/heads-up views enough vertical room for the app-name
        // label we add above a folder child; otherwise SystemUI's fixed collapsed height
        // clips the second text line of some notifications. updateLimits() resets the
        // content view's height fields, so re-apply our extra after it runs.
        try {
            Class<?> enr = Class.forName(
                    "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow", false, cl);
            Method updateLimits = enr.getDeclaredMethod("updateLimits");
            hook(updateLimits).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    applyExtraHeightsToRow(chain.getThisObject());
                } catch (Throwable ignored) {
                }
                return res;
            });
            log(Log.INFO, TAG, "hooked ExpandableNotificationRow.updateLimits (label height)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "updateLimits height hook failed: " + t);
        }
        try {
            Class<?> nbv = Class.forName(
                    "com.android.systemui.statusbar.notification.row.NotificationBackgroundView", false, cl);
            int hooked = 0;
            for (Method m : nbv.getDeclaredMethods()) {
                if (m.getName().equals("setTint")
                        && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0] == int.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object res = chain.proceed();
                        try {
                            Object bg = chain.getThisObject();
                            if (bg instanceof View && ((View) bg).getParent() instanceof View) {
                                Object row = ((View) bg).getParent();
                                if (getField(row, "mBackgroundNormal") == bg) {
                                    applyFolderTransparency(row);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return res;
                    });
                    hooked++;
                    log(Log.INFO, TAG, "hooked NotificationBackgroundView.setTint (transparency)");
                }
            }
            if (hooked == 0) log(Log.WARN, TAG, "no NotificationBackgroundView.setTint hooked");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "background transparency hook failed: " + t);
        }

        // 4c. Keep folders in the user's chosen order. SystemUI sorts top-level entries by
        //     section and its own comparators (and may revert live reorders for visual
        //     stability). On Android 17's optimized SystemUI the comparator is a synthetic
        //     lambda and the sort helpers are inlined, so hooking Comparator.compare or
        //     sortListAndGroups cannot work. Instead reorder the finished shade list in place
        //     right after ShadeListBuilder.applyNewNotifList() (called after sorting and again
        //     after the finalize filters, immediately before the list goes to the renderer):
        //       - all folder summaries are placed in the standard Alerting section, so they
        //         can be ordered together even when SystemUI puts a folder summary in People
        //         (a conversation inside Messages otherwise pulls that summary into People),
        //       - folder summaries go at the start of Alerting's contiguous block in the
        //         configured order; non-folder entries keep SystemUI's order,
        //       - section blocks stay contiguous so NodeSpecBuilder never sees a section twice.
        try {
            Class<?> slb = Class.forName(
                    "com.android.systemui.statusbar.notification.collection.ShadeListBuilder", false, cl);
            Method sortMethod = null;
            for (String n : new String[]{"applyNewNotifList", "sortListAndGroups",
                    "sortWithSemiStableSort"}) {
                try {
                    Method m = slb.getDeclaredMethod(n);
                    if (m.getParameterTypes().length == 0) {
                        sortMethod = m;
                        break;
                    }
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (sortMethod == null) {
                StringBuilder names = new StringBuilder();
                for (Method m : slb.getDeclaredMethods()) {
                    names.append(m.getName()).append('/').append(m.getParameterTypes().length).append(' ');
                }
                throw new NoSuchMethodException("list update method missing; declared: " + names);
            }
            hook(sortMethod).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    applyFolderOrder(chain.getThisObject());
                } catch (Throwable t) {
                    if (loggedOrderError.add(String.valueOf(t))) {
                        log(Log.WARN, TAG, "applyFolderOrder failed", t);
                    }
                }
                return res;
            });
            log(Log.INFO, TAG, "hooked ShadeListBuilder." + sortMethod.getName()
                    + " (folder order live)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "folder order hook failed: " + t);
        }

        // 4d. SystemUI's ViewState.applyToView() overwrites the row's alpha/visibility during
        //     layout and animations. Re-apply the folder transparency afterwards so partial
        //     values (1-99) stay proportional instead of snapping back to solid.
        try {
            Class<?> vs = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.ViewState", false, cl);
            Method apply = vs.getDeclaredMethod("applyToView", View.class);
            hook(apply).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    reapplyTransparencyIfTracked(chain.getArg(0));
                } catch (Throwable ignored) {
                }
                return res;
            });
            log(Log.INFO, TAG, "hooked ViewState.applyToView (transparency)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "ViewState transparency hook failed: " + t);
        }

        // 4e. Let Notifolders folder groups show more than SystemUI's hard-coded 8-child cap.
        //     Everything stays stock for normal groups and while a folder is collapsed. Only an
        //     expanded folder group gets the higher limit; every hook is passive and falls back
        //     to stock behavior on any error.
        try {
            Class<?> ncc = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.NotificationChildrenContainer", false, cl);
            Method maxVisible = ncc.getDeclaredMethod("getMaxAllowedVisibleChildren", boolean.class);
            hook(maxVisible).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                try {
                    // Both boolean modes are handled: false is the normal child cap and true is
                    // SystemUI's overflow-indentation query in onMeasure. An expanded folder shows
                    // every child, so neither should report an overflow position.
                    if (isFolderExpandedContainer(chain.getThisObject())) {
                        return Integer.valueOf(FOLDER_MAX_VISIBLE);
                    }
                } catch (Throwable t) {
                    logCapError("folder cap max-visible failed", t);
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "hooked NotificationChildrenContainer.getMaxAllowedVisibleChildren (folder cap)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "folder cap max-visible hook failed: " + t);
        }
        try {
            Class<?> ncc = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.NotificationChildrenContainer", false, cl);
            Method onMeasure = ncc.getDeclaredMethod("onMeasure", int.class, int.class);
            hook(onMeasure).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (isFolderExpandedContainer(self)) {
                        extendFolderMeasure(self, (Integer) chain.getArg(0), (Integer) chain.getArg(1));
                    }
                } catch (Throwable t) {
                    logCapError("folder cap onMeasure failed", t);
                }
                return res;
            });
            log(Log.INFO, TAG, "hooked NotificationChildrenContainer.onMeasure (folder cap)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "folder cap onMeasure hook failed: " + t);
        }
        try {
            Class<?> ncc = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.NotificationChildrenContainer", false, cl);
            Method onLayout = ncc.getDeclaredMethod("onLayout",
                    boolean.class, int.class, int.class, int.class, int.class);
            hook(onLayout).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (isFolderExpandedContainer(self)) extendFolderLayout(self);
                } catch (Throwable t) {
                    logCapError("folder cap onLayout failed", t);
                }
                return res;
            });
            log(Log.INFO, TAG, "hooked NotificationChildrenContainer.onLayout (folder cap)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "folder cap onLayout hook failed: " + t);
        }
        try {
            Class<?> ncc = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.NotificationChildrenContainer", false, cl);
            Method maxContent = ncc.getDeclaredMethod("getMaxContentHeight");
            hook(maxContent).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (res instanceof Integer && isFolderExpandedContainer(self)) {
                        return Integer.valueOf(extendFolderMaxContent(self, (Integer) res));
                    }
                } catch (Throwable t) {
                    logCapError("folder cap getMaxContentHeight failed", t);
                }
                return res;
            });
            log(Log.INFO, TAG, "hooked NotificationChildrenContainer.getMaxContentHeight (folder cap)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "folder cap getMaxContentHeight hook failed: " + t);
        }

        // 4e-bind. SystemUI normally inflates only the first mChildBindCutoff children of a
        //         group (the rest get freeable/empty bind params) and its value is read directly
        //         from the field. Raise it only around folder-group preparation so children beyond
        //         8 have real content views when the folder is expanded. Other groups stay stock.
        try {
            Class<?> pc = Class.forName(
                    "com.android.systemui.statusbar.notification.collection.coordinator.PreparationCoordinator", false, cl);
            Method inflateGroup = null;
            for (Method m : pc.getDeclaredMethods()) {
                if (m.getName().equals("inflateRequiredGroupViews")
                        && m.getParameterTypes().length == 1) {
                    inflateGroup = m;
                    break;
                }
            }
            if (inflateGroup == null) throw new NoSuchMethodException("PreparationCoordinator.inflateRequiredGroupViews");
            hook(inflateGroup).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self == null) return chain.proceed();
                synchronized (self) {
                    int oldCutoff = 0;
                    boolean raised = false;
                    try {
                        if (isFolderGroupEntry(chain.getArg(0))) {
                            oldCutoff = intField(self, "mChildBindCutoff");
                            if (oldCutoff > 0 && oldCutoff < FOLDER_MAX_VISIBLE) {
                                if (setFinalIntField(self, "mChildBindCutoff", FOLDER_MAX_VISIBLE)) {
                                    raised = true;
                                    if (loggedCutoffRaised.compareAndSet(false, true)) {
                                        log(Log.INFO, TAG, "folder cap: raised child bind cutoff "
                                                + oldCutoff + " -> " + FOLDER_MAX_VISIBLE);
                                    }
                                } else if (loggedCapError.add("folder cap prepare cutoff write")) {
                                    log(Log.WARN, TAG, "folder cap: could not raise mChildBindCutoff");
                                }
                            }
                        }
                    } catch (Throwable t) {
                        logCapError("folder cap prepare setup failed", t);
                        raised = false;
                    }
                    try {
                        return chain.proceed();
                    } finally {
                        if (raised && !setFinalIntField(self, "mChildBindCutoff", oldCutoff)) {
                            logCapError("folder cap prepare restore failed", new IllegalStateException("mChildBindCutoff restore"));
                        }
                    }
                }
            });
            log(Log.INFO, TAG, "hooked PreparationCoordinator.inflateRequiredGroupViews (folder cap)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "folder cap prepare hook failed: " + t);
        }

        log(Log.INFO, TAG, "hook installation done");
    }

    // Registered once a SystemUI Context is available (see refreshConfig).
    private void ensureRestartReceiver(Context ctx) {
        if (ctx == null || restartReceiverRegistered) return;
        synchronized (this) {
            if (restartReceiverRegistered) return;
            try {
                BroadcastReceiver restart = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        log(Log.INFO, TAG, "restart SystemUI requested by app");
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                            try {
                                android.os.Process.killProcess(android.os.Process.myPid());
                            } catch (Throwable t) {
                                System.exit(0);
                            }
                        }, 150);
                    }
                };
                IntentFilter filter = new IntentFilter(ACTION_RESTART_SYSUI);
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    ctx.registerReceiver(restart, filter, Context.RECEIVER_EXPORTED);
                } else {
                    ctx.registerReceiver(restart, filter);
                }
                restartReceiverRegistered = true;
                log(Log.INFO, TAG, "registered SystemUI restart receiver");
            } catch (Throwable t) {
                log(Log.WARN, TAG, "SystemUI restart receiver failed", t);
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Folder configuration (authoritative copy from the Notifolders app's ConfigProvider)
    // ---------------------------------------------------------------------------------------

    private Context getSysContext() {
        Context ctx = sysContext;
        if (ctx != null) return ctx;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            try {
                Method m = at.getDeclaredMethod("currentApplication");
                m.setAccessible(true);
                Object app = m.invoke(null);
                if (app instanceof Context) {
                    sysContext = (Context) app;
                    return sysContext;
                }
            } catch (Throwable ignored) {
            }
            try {
                Method m = at.getDeclaredMethod("currentActivityThread");
                m.setAccessible(true);
                Object thread = m.invoke(null);
                if (thread != null) {
                    Field f = at.getDeclaredField("mInitialApplication");
                    f.setAccessible(true);
                    Object app = f.get(thread);
                    if (app instanceof Context) {
                        sysContext = (Context) app;
                        return sysContext;
                    }
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "no context: " + t);
        }
        return null;
    }

    private boolean refreshConfig() {
        synchronized (configLock) {
            Context ctx = getSysContext();
            if (ctx == null) return false;
            ensureRestartReceiver(ctx);
            Cursor c = null;
            try {
                c = ctx.getContentResolver().query(Uri.parse(CONFIG_URI), null, null, null, null);
                if (c == null || !c.moveToFirst()) return false;
                String json = c.getString(0);
                if (json == null || json.isEmpty()) return false;
                applyConfigJson(json);
                return true;
            } catch (Throwable t) {
                log(Log.WARN, TAG, "config query failed: " + t);
                return false;
            } finally {
                if (c != null) try { c.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void applyConfigJson(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        JSONArray fa = root.optJSONArray("folders");
        Map<String, FolderInfo> byGroup = new HashMap<>();
        Map<String, Integer> order = new HashMap<>();
        List<FolderInfo> infos = new ArrayList<>();
        StringBuilder orderNames = new StringBuilder();
        if (fa != null) {
            for (int i = 0; i < fa.length(); i++) {
                JSONObject o = fa.getJSONObject(i);
                String id = o.optString("id", "");
                if (id.isEmpty()) continue;
                String name = o.optString("name", "Folder");
                boolean silentOnly = o.optBoolean("silentOnly", false);
                int transparency = clampTransparency(o.optInt("transparency", 0));
                JSONArray pa = o.optJSONArray("pkgs");
                Set<String> pkgs = new HashSet<>();
                if (pa != null) {
                    for (int j = 0; j < pa.length(); j++) {
                        String p = pa.optString(j, "");
                        if (!p.isEmpty() && !PKG.equals(p) && !SYSTEMUI.equals(p)) pkgs.add(p);
                    }
                }
                FolderInfo fi = new FolderInfo(GROUP_PREFIX + id, name,
                        Collections.unmodifiableSet(pkgs), silentOnly, transparency);
                order.put(fi.groupName, infos.size());
                if (orderNames.length() > 0) orderNames.append(", ");
                orderNames.append(name);
                infos.add(fi);
                byGroup.put(fi.groupName, fi);
            }
        }
        Map<String, FolderInfo> normal = new HashMap<>();
        Map<String, FolderInfo> silent = new HashMap<>();
        FolderInfo firstSilent = null;
        for (FolderInfo fi : infos) {
            if (fi.silentOnly) {
                if (firstSilent == null) firstSilent = fi;
                for (String p : fi.pkgs) silent.put(p, fi);
            } else {
                for (String p : fi.pkgs) normal.put(p, fi);
            }
        }
        // A silent-only folder also holds keepalives from every app assigned to a normal folder.
        if (firstSilent != null) {
            for (String p : normal.keySet()) {
                if (!silent.containsKey(p)) silent.put(p, firstSilent);
            }
        }
        Map<String, String> labels = new HashMap<>();
        JSONObject lo = root.optJSONObject("labels");
        if (lo != null) {
            Iterator<String> it = lo.keys();
            while (it.hasNext()) {
                String pkg = it.next();
                String label = lo.optString(pkg, "");
                if (label != null && label.trim().length() > 0) {
                    labels.put(label.trim().toLowerCase(Locale.ROOT), pkg);
                }
            }
        }
        foldersByGroup.clear();
        foldersByGroup.putAll(byGroup);
        folderOrder = Collections.unmodifiableMap(order);
        pkgToFolder = Collections.unmodifiableMap(normal);
        pkgToSilentFolder = Collections.unmodifiableMap(silent);
        labelToPkg = Collections.unmodifiableMap(labels);
        configLoaded = true;
        int h = json.hashCode();
        if (h != lastConfigHash) {
            lastConfigHash = h;
            log(Log.INFO, TAG, "config loaded folders=" + infos.size() + " normalApps=" + normal.size()
                    + " silentApps=" + silent.size() + " labels=" + labels.size()
                    + " order=[" + orderNames + "]");
        }
    }

    private static StatusBarNotification entrySbn(Object entry) {
        if (entry == null) return null;
        try {
            try {
                Method getSbn = entry.getClass().getMethod("getSbn");
                Object sbn = getSbn.invoke(entry);
                if (sbn instanceof StatusBarNotification) return (StatusBarNotification) sbn;
            } catch (Throwable ignored) {
            }
            Class<?> c = entry.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField("mSbn");
                    f.setAccessible(true);
                    Object sbn = f.get(entry);
                    return sbn instanceof StatusBarNotification ? (StatusBarNotification) sbn : null;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private boolean shouldSuppressPromotion(Object entry) {
        StatusBarNotification sbn = entrySbn(entry);
        if (sbn == null) return false;
        return mappedKey(sbn) != null;
    }

    private static boolean isAnchorSbn(StatusBarNotification sbn) {
        if (sbn == null || !PKG.equals(sbn.getPackageName())) return false;
        String tag = sbn.getTag();
        if (tag != null && tag.startsWith(Summaries.ANCHOR_TAG_PREFIX)) return true;
        Notification n = sbn.getNotification();
        return n != null && n.extras != null && n.extras.getBoolean(EXTRA_ANCHOR, false);
    }

    private static boolean isAnchorEntry(Object entry) {
        return isAnchorSbn(entrySbn(entry));
    }

    private static boolean isFolderSummaryEntry(Object entry) {
        StatusBarNotification sbn = entrySbn(entry);
        if (sbn == null || !PKG.equals(sbn.getPackageName())) return false;
        return folderIdOf(sbn.getNotification()) != null;
    }

    private static boolean isSyntheticAggregateOfOurs(StatusBarNotification sbn) {
        if (sbn == null || !PKG.equals(sbn.getPackageName())) return false;
        String tag = sbn.getTag();
        // Anchors stay in the collection (as hidden group children) so single-child folders
        // aren't pruned by ShadeListBuilder. Only skip NMS-synthesized aggregates.
        if (sbn.getId() != 0) return false;
        return tag != null && tag.contains("g:Aggregate_");
    }

    private static String folderGroupKey(StatusBarNotification sbn, String group) {
        return sbn.getUserId() + "|" + PKG + "|g:" + group;
    }

    private static String folderIdOf(Notification n) {
        if (n == null || n.extras == null) return null;
        if (!n.extras.getBoolean(EXTRA_SUMMARY, false)) return null;
        String fid = n.extras.getString(EXTRA_FOLDER_ID);
        return (fid == null || fid.isEmpty()) ? null : fid;
    }

    private static String virtualFolderGroup(Notification n) {
        String fid = folderIdOf(n);
        return fid == null ? null : GROUP_PREFIX + fid;
    }

    /** Called for every folder summary entering the shade; reloads config from the app. */
    private void capture(StatusBarNotification sbn) {
        if (sbn == null || !PKG.equals(sbn.getPackageName())) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        Bundle ex = n.extras;
        // NotificationManagerService strips android.substName from app-posted notifications
        // (it needs a signature permission), so restore it in SystemUI's local copy. The folder
        // row header then shows the folder name instead of "Notifolders".
        if (ex != null && ex.getBoolean(EXTRA_SUMMARY, false)) {
            String fname = ex.getString(EXTRA_FOLDER_NAME);
            if (fname != null && !fname.isEmpty()) {
                ex.putString("android.substName", fname);
            }
        }
        // Make sure SystemUI sees our local copy as a real group summary.
        n.flags |= 0x00000200; // FLAG_GROUP_SUMMARY
        n.flags &= ~0x00000400; // not FLAG_AUTOGROUP_SUMMARY
        boolean ok = refreshConfig();
        if (!ok) captureFallback(sbn, ex);
    }

    /** Fallback if the config provider cannot be reached: use the summary's extras. */
    private void captureFallback(StatusBarNotification sbn, Bundle ex) {
        if (ex == null) return;
        String fid = ex.getString(EXTRA_FOLDER_ID);
        if (fid == null || fid.isEmpty()) return;
        String group = GROUP_PREFIX + fid;
        ArrayList<String> pkgs = ex.getStringArrayList(EXTRA_PKGS);
        HashSet<String> set = pkgs == null ? new HashSet<>() : new HashSet<>(pkgs);
        set.remove(PKG);
        set.remove(SYSTEMUI);
        String name = ex.getString(EXTRA_FOLDER_NAME);
        if ((name == null || name.isEmpty())) name = ex.getString("android.title");
        boolean silentOnly = ex.getBoolean(Summaries.EXTRA_SILENT_ONLY, false);
        int transparency = clampTransparency(ex.getInt(Summaries.EXTRA_TRANSPARENCY, 0));
        FolderInfo fi = new FolderInfo(group, name, Collections.unmodifiableSet(set), silentOnly,
                transparency);
        synchronized (configLock) {
            foldersByGroup.put(group, fi);
            Map<String, FolderInfo> normal = new HashMap<>();
            Map<String, FolderInfo> silent = new HashMap<>();
            FolderInfo firstSilent = null;
            for (FolderInfo f : foldersByGroup.values()) {
                if (f.silentOnly) {
                    if (firstSilent == null) firstSilent = f;
                    for (String p : f.pkgs) silent.put(p, f);
                } else {
                    for (String p : f.pkgs) normal.put(p, f);
                }
            }
            if (firstSilent != null) for (String p : normal.keySet()) {
                if (!silent.containsKey(p)) silent.put(p, firstSilent);
            }
            pkgToFolder = Collections.unmodifiableMap(normal);
            pkgToSilentFolder = Collections.unmodifiableMap(silent);
            configLoaded = true;
        }
        log(Log.INFO, TAG, "fallback config " + group + " name=" + name
                + " silentOnly=" + silentOnly + " apps=" + set);
    }

    /**
     * An app's own group summary must not win over the folder summary inside the folder group.
     * Mark it as an autogroup summary (0x400) in SystemUI's local notification copy; SystemUI
     * prefers our folder summary, which is a real group summary (0x200 without 0x400).
     */
    private static void demoteAppSummary(StatusBarNotification sbn) {
        if (sbn == null || PKG.equals(sbn.getPackageName())) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        if ((n.flags & 0x00000200) != 0) { // FLAG_GROUP_SUMMARY
            n.flags |= 0x00000400;
            if (n.extras != null) n.extras.putBoolean(EXTRA_DEMOTED, true);
        }
    }

    private static Object getNotificationService() throws Exception {
        Object svc = notificationService;
        if (svc != null) return svc;
        synchronized (ModuleMain.class) {
            svc = notificationService;
            if (svc == null) {
                Class<?> nm = Class.forName("android.app.NotificationManager");
                Method getService = nm.getDeclaredMethod("getService");
                getService.setAccessible(true);
                svc = getService.invoke(null);
                notificationService = svc;
            }
        }
        return svc;
    }

    private static Method getNotificationChannelMethod() throws Exception {
        Method m = getNotificationChannelMethod;
        if (m != null) return m;
        synchronized (ModuleMain.class) {
            m = getNotificationChannelMethod;
            if (m == null) {
                Class<?> inm = Class.forName("android.app.INotificationManager");
                m = inm.getMethod("getNotificationChannel", String.class, int.class,
                        String.class, String.class);
                getNotificationChannelMethod = m;
            }
        }
        return m;
    }

    /**
     * Effective importance of a notification's channel. NotificationManagerService allows
     * SystemUI to read any package's channel, but the public NotificationManager wrapper only
     * exposes the caller's own channels, so use the binder interface directly (cached briefly).
     */
    private int channelImportance(StatusBarNotification sbn, Notification n) {
        if (sbn == null || n == null) return NotificationManager.IMPORTANCE_UNSPECIFIED;
        String pkg = sbn.getPackageName();
        String channelId = n.getChannelId();
        if (pkg == null || channelId == null || channelId.isEmpty()) {
            return NotificationManager.IMPORTANCE_UNSPECIFIED;
        }
        int userId = sbn.getUserId();
        String key = userId + "|" + pkg + "|" + channelId;
        long now = android.os.SystemClock.elapsedRealtime();
        long[] cached = channelImportanceCache.get(key);
        if (cached != null && cached[0] > now) return (int) cached[1];
        int importance = NotificationManager.IMPORTANCE_UNSPECIFIED;
        try {
            Object svc = getNotificationService();
            if (svc != null) {
                Object ch = getNotificationChannelMethod().invoke(svc,
                        "com.android.systemui", userId, pkg, channelId);
                if (ch != null) {
                    Object v = ch.getClass().getMethod("getImportance").invoke(ch);
                    if (v instanceof Integer) importance = (Integer) v;
                }
            }
        } catch (Throwable t) {
            if (loggedChannelQueryError.compareAndSet(false, true)) {
                log(Log.WARN, TAG, "channel importance query failed: " + t);
            }
        }
        if (channelImportanceCache.size() > 256) channelImportanceCache.clear();
        channelImportanceCache.put(key, new long[]{now + 30_000L, importance});
        return importance;
    }

    private static String substName(Notification n) {
        if (n == null || n.extras == null) return null;
        String s = n.extras.getString("android.substName");
        return (s == null || s.trim().isEmpty()) ? null : s.trim();
    }

    private String mappedKey(StatusBarNotification sbn) {
        if (sbn == null) return null;
        String pkg = sbn.getPackageName();
        if (pkg == null) return null;
        if (PKG.equals(pkg)) {
            Notification n = sbn.getNotification();
            if (n != null && n.extras != null && n.extras.getBoolean(EXTRA_ANCHOR, false)) {
                String fid = n.extras.getString(EXTRA_FOLDER_ID);
                if (fid == null || fid.isEmpty()) return null;
                return folderGroupKey(sbn, GROUP_PREFIX + fid);
            }
            String g = virtualFolderGroup(n);
            if (g == null) return null;
            return folderGroupKey(sbn, g);
        }
        Notification n = sbn.getNotification();
        String resolved = pkg;
        // Some apps (e.g. Vector) post their notifications under the "android" package with a
        // substitute app name. Match that name against the labels of configured apps.
        if (!pkgToFolder.containsKey(resolved) && !pkgToSilentFolder.containsKey(resolved)) {
            String sub = substName(n);
            if (sub != null) {
                String cand = labelToPkg.get(sub.toLowerCase(Locale.ROOT));
                if (cand != null) resolved = cand;
            }
        }
        int importance = channelImportance(sbn, n);
        boolean silent = SilentRules.isSilent(n, importance);
        // Silent-only folder wins for silent / keep-running notifications of any assigned app,
        // while the app's alerting notifications still go to its regular folder.
        FolderInfo fi = silent ? pkgToSilentFolder.get(resolved) : null;
        if (fi == null) fi = pkgToFolder.get(resolved);
        if (fi == null) return null;
        if (fi.silentOnly && !silent) return null;
        if (n != null) demoteAppSummary(sbn);
        return folderGroupKey(sbn, fi.groupName);
    }

    // ---------------------------------------------------------------------------------------
    // Child app name decoration
    // ---------------------------------------------------------------------------------------

    private void ensureIds(Context ctx) {
        if (idColumn > 0 && idAppName > 0 && idMainColumn > 0) return;
        try {
            android.content.res.Resources r = ctx.getResources();
            if (idColumn <= 0) {
                idColumn = r.getIdentifier("notification_headerless_view_column", "id", "android");
            }
            if (idMainColumn <= 0) {
                idMainColumn = r.getIdentifier("notification_main_column", "id", "android");
            }
            if (idAppName <= 0) {
                idAppName = r.getIdentifier("app_name_text", "id", "android");
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object getField(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static boolean isEffectivelyVisible(View v, View root) {
        if (v == null || v.getVisibility() != View.VISIBLE) return false;
        android.view.ViewParent p = v.getParent();
        while (p instanceof View) {
            View pv = (View) p;
            if (pv.getVisibility() != View.VISIBLE) return false;
            if (pv == root) break;
            p = pv.getParent();
        }
        return true;
    }

    private static int marginStartOf(View v) {
        ViewGroup.LayoutParams lp = v == null ? null : v.getLayoutParams();
        if (!(lp instanceof ViewGroup.MarginLayoutParams)) return 0;
        ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
        int start = 0;
        try {
            start = mlp.getMarginStart();
        } catch (Throwable ignored) {
        }
        return Math.max(start, mlp.leftMargin);
    }

    /** Horizontal offset of target's start relative to container's content start. */
    private static int startOffsetIn(View target, View container) {
        int offset = 0;
        View v = target;
        while (v != null && v != container) {
            offset += marginStartOf(v);
            android.view.ViewParent p = v.getParent();
            if (!(p instanceof View)) break;
            View parent = (View) p;
            if (parent == container) break;
            offset += Math.max(parent.getPaddingLeft(), parent.getPaddingStart());
            v = parent;
        }
        return Math.max(0, offset);
    }

    private final Map<Object, int[]> labelExtraHeights =
            Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static final String[] EXTRA_HEIGHT_FIELDS = {
            "mSmallHeight", "mNotificationMaxHeight", "mHeadsUpHeight"
    };

    private static int intField(Object o, String name) {
        if (o == null) return 0;
        try {
            Field f = findField(o.getClass(), name);
            if (f == null) return 0;
            f.setAccessible(true);
            return f.getInt(o);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void addIntField(Object o, String name, int delta) {
        if (o == null || delta == 0) return;
        try {
            Field f = findField(o.getClass(), name);
            if (f == null) return;
            f.setAccessible(true);
            f.setInt(o, f.getInt(o) + delta);
        } catch (Throwable ignored) {
        }
    }

    private boolean isFolderChildSbn(StatusBarNotification sbn) {
        if (sbn == null || PKG.equals(sbn.getPackageName())) return false;
        if (!configLoaded) refreshConfig();
        return mappedKey(sbn) != null;
    }

    private void setLabelExtraHeight(Object ncv, int kind, int extra) {
        if (ncv == null || kind < 0 || kind >= EXTRA_HEIGHT_FIELDS.length) return;
        int[] extras = labelExtraHeights.get(ncv);
        if (extras == null) {
            if (extra <= 0) return;
            extras = new int[EXTRA_HEIGHT_FIELDS.length];
            labelExtraHeights.put(ncv, extras);
        }
        synchronized (extras) {
            int old = extras[kind];
            if (old == extra) return;
            extras[kind] = extra;
            addIntField(ncv, EXTRA_HEIGHT_FIELDS[kind], extra - old);
        }
    }

    private void applyExtraLabelHeights(Object ncv) {
        if (ncv == null) return;
        Object row = getField(ncv, "mContainingNotification");
        StatusBarNotification sbn = rowSbn(row);
        if (!isFolderChildSbn(sbn)) {
            // setHeights just reset the fields to SystemUI's base values, so only drop the
            // stored extras here without subtracting them again.
            labelExtraHeights.remove(ncv);
            return;
        }
        int[] extras = labelExtraHeights.get(ncv);
        if (extras == null) return;
        synchronized (extras) {
            for (int k = 0; k < extras.length; k++) {
                if (extras[k] > 0) addIntField(ncv, EXTRA_HEIGHT_FIELDS[k], extras[k]);
            }
        }
    }

    private void clearLabel(Object ncv, View child, int kind) {
        try {
            ViewGroup col = null;
            if (idColumn > 0) {
                View v = child.findViewById(idColumn);
                if (v instanceof ViewGroup) col = (ViewGroup) v;
            }
            if (col == null && idMainColumn > 0) {
                View v = child.findViewById(idMainColumn);
                if (v instanceof ViewGroup) col = (ViewGroup) v;
            }
            if (col != null) {
                for (int i = col.getChildCount() - 1; i >= 0; i--) {
                    if (LABEL_TAG.equals(col.getChildAt(i).getTag())) col.removeViewAt(i);
                }
            }
        } catch (Throwable ignored) {
        }
        setLabelExtraHeight(ncv, kind, 0);
    }

    private void applyExtraHeightsToRow(Object row) {
        if (row == null) return;
        Object layouts = getField(row, "mLayouts");
        if (layouts instanceof Object[]) {
            for (Object l : (Object[]) layouts) {
                if (l != null) applyExtraLabelHeights(l);
            }
            return;
        }
        Object layout = getField(row, "mPrivateLayout");
        if (layout != null) applyExtraLabelHeights(layout);
        layout = getField(row, "mPublicLayout");
        if (layout != null) applyExtraLabelHeights(layout);
    }

    private void decorateChild(Object ncv, View child, int kind) {
        Object row = getField(ncv, "mContainingNotification");
        if (row == null) return;
        // Android 17's ExpandableNotificationRow has no getEntry(); it exposes its entry
        // through the EntryAdapter in mEntryAdapter (which has getSbn()).
        Object adapter = getField(row, "mEntryAdapter");
        StatusBarNotification sbn = entrySbn(adapter);
        if (sbn == null) return;
        if (PKG.equals(sbn.getPackageName())) {
            if (folderIdOf(sbn.getNotification()) != null) applyTransparency(row, sbn);
            return;
        }
        if (!configLoaded) refreshConfig();
        if (mappedKey(sbn) == null) {
            clearLabel(ncv, child, kind);
            return;
        }

        Context ctx = child.getContext();
        ensureIds(ctx);
        if (idAppName <= 0) {
            if (loggedDecorate.add("ids:" + sbn.getPackageName())) {
                log(Log.WARN, TAG, "decorate missing ids col=" + idColumn
                        + " main=" + idMainColumn + " app=" + idAppName);
            }
            return;
        }

        // Collapsed conversation/messaging/base templates have the headerless column; expanded
        // layouts have no headerless column, so fall back to the main content column there.
        ViewGroup col = null;
        if (idColumn > 0) {
            View v = child.findViewById(idColumn);
            if (v instanceof ViewGroup) col = (ViewGroup) v;
        }
        if (col == null && idMainColumn > 0) {
            View v = child.findViewById(idMainColumn);
            if (v instanceof ViewGroup) col = (ViewGroup) v;
        }
        if (col == null) {
            // Android 17's compact heads-up template is a header view with no content column;
            // it already shows the app name, so nothing to do there.
            String cls = child.getClass().getSimpleName();
            if (!cls.contains("NotificationHeaderView")
                    && loggedDecorate.add("col:" + sbn.getPackageName() + ":" + cls)) {
                log(Log.WARN, TAG, "decorate no column for " + sbn.getPackageName()
                        + " child=" + cls);
            }
            return;
        }

        for (int i = col.getChildCount() - 1; i >= 0; i--) {
            if (LABEL_TAG.equals(col.getChildAt(i).getTag())) col.removeViewAt(i);
        }

        CharSequence appName = loadAppName(sbn.getNotification(), ctx);
        if (appName == null || appName.length() == 0) {
            setLabelExtraHeight(ncv, kind, 0);
            return;
        }

        TextView ref = idAppName > 0 ? child.findViewById(idAppName) : null;
        // Always use our own label for notifications inside folders: the native app-name view is
        // hidden by the collapsed templates and by conversation layouts when they refresh, which
        // made the name vanish when a notification was expanded. Hide the native copy so there is
        // never a duplicate.
        if (ref != null) {
            try {
                ref.setVisibility(View.GONE);
            } catch (Throwable ignored) {
            }
        }

        TextView title = child.findViewById(android.R.id.title);
        View offsetTarget = title;
        if (offsetTarget == null && col.getChildCount() > 0) offsetTarget = col.getChildAt(0);
        int offset = offsetTarget == null ? 0 : startOffsetIn(offsetTarget, col);

        TextView label = new TextView(ctx);
        try {
            if (ref != null) {
                label.setTextSize(TypedValue.COMPLEX_UNIT_PX, ref.getTextSize());
                Typeface tf = ref.getTypeface();
                if (tf != null) label.setTypeface(tf);
                ColorStateList colors = ref.getTextColors();
                if (colors != null) label.setTextColor(colors);
            } else if (title != null) {
                label.setTextSize(TypedValue.COMPLEX_UNIT_PX, title.getTextSize() * 0.86f);
                ColorStateList colors = title.getTextColors();
                if (colors != null) label.setTextColor(colors);
            }
        } catch (Throwable ignored) {
        }
        label.setText(appName);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setTag(LABEL_TAG);
        ViewGroup.LayoutParams lp;
        if (col instanceof LinearLayout) {
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llp.setMarginStart(offset);
            llp.bottomMargin = Math.max(1, (int) (1 * ctx.getResources().getDisplayMetrics().density));
            lp = llp;
        } else {
            ViewGroup.MarginLayoutParams mlp = new ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.setMarginStart(offset);
            mlp.bottomMargin = Math.max(1, (int) (1 * ctx.getResources().getDisplayMetrics().density));
            lp = mlp;
        }
        col.addView(label, 0, lp);
        try {
            int width = col.getWidth();
            if (width <= 0) width = ctx.getResources().getDisplayMetrics().widthPixels;
            int widthSpec = View.MeasureSpec.makeMeasureSpec(Math.max(1, width - offset),
                    View.MeasureSpec.AT_MOST);
            label.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int labelHeight = label.getMeasuredHeight();
            int bottomMargin = 0;
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                bottomMargin = ((ViewGroup.MarginLayoutParams) lp).bottomMargin;
            }
            int extra = labelHeight + bottomMargin;
            if (extra > 0) setLabelExtraHeight(ncv, kind, extra);
        } catch (Throwable ignored) {
        }
        if (loggedDecorate.add("ok:" + sbn.getPackageName() + ":" + child.getClass().getSimpleName()
                + ":" + col.getClass().getSimpleName() + ":" + appName)) {
            log(Log.INFO, TAG, "decorated child " + sbn.getPackageName() + " as '" + appName
                    + "' child=" + child.getClass().getSimpleName()
                    + " col=" + col.getClass().getSimpleName() + " offset=" + offset
                    + " colChildren=" + col.getChildCount());
        }
    }

    // ---------------------------------------------------------------------------------------
    // Per-folder transparency
    // ---------------------------------------------------------------------------------------

    private int transparencyForSbn(StatusBarNotification sbn) {
        if (sbn == null) return 0;
        Notification n = sbn.getNotification();
        String fid = folderIdOf(n);
        if (fid == null) return 0;
        FolderInfo fi = foldersByGroup.get(GROUP_PREFIX + fid);
        int t = fi == null ? 0 : fi.transparency;
        // The summary extras always carry the latest value from the app, even before the
        // refreshed config provider query finishes.
        try {
            if (n != null && n.extras != null && n.extras.containsKey(Summaries.EXTRA_TRANSPARENCY)) {
                t = n.extras.getInt(Summaries.EXTRA_TRANSPARENCY, t);
            }
        } catch (Throwable ignored) {
        }
        return clampTransparency(t);
    }

    private static StatusBarNotification rowSbn(Object row) {
        if (row == null) return null;
        try {
            Method m = row.getClass().getMethod("getEntry");
            StatusBarNotification sbn = entrySbn(m.invoke(row));
            if (sbn != null) return sbn;
        } catch (Throwable ignored) {
        }
        StatusBarNotification sbn = entrySbn(getField(row, "mEntry"));
        if (sbn != null) return sbn;
        return entrySbn(getField(row, "mEntryAdapter"));
    }

    private final java.util.WeakHashMap<Object, Boolean> transparencyAdjusted =
            new java.util.WeakHashMap<>();
    private final java.util.WeakHashMap<Object, Boolean> transparencyHidden =
            new java.util.WeakHashMap<>();
    private final java.util.WeakHashMap<Object, Integer> folderRowTarget =
            new java.util.WeakHashMap<>();

    private static String folderIdOfEntry(Object entry) {
        if (entry == null) return null;
        try {
            Object rep = entry;
            try {
                Method m = entry.getClass().getMethod("getRepresentativeEntry");
                Object r = m.invoke(entry);
                if (r != null) rep = r;
            } catch (Throwable ignored) {
            }
            StatusBarNotification sbn = entrySbn(rep);
            if (sbn == null || !PKG.equals(sbn.getPackageName())) return null;
            return folderIdOf(sbn.getNotification());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int entrySectionIndex(Object entry) {
        int idx = sectionIndex(entrySection(entry));
        if (idx >= 0) return idx;
        try {
            Method m = entry.getClass().getMethod("getSectionIndex");
            Object res = m.invoke(entry);
            return res instanceof Integer ? (Integer) res : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private Integer folderPositionOfEntry(Object entry) {
        String fid = folderIdOfEntry(entry);
        if (fid == null) return null;
        Integer pos = folderOrder.get(GROUP_PREFIX + fid);
        return pos == null ? Integer.MAX_VALUE : pos;
    }

    /**
     * Returns a comparison result for two folder summaries in the same section, or null when
     * the default SystemUI comparator should decide. Never reorders entries across sections:
     * SystemUI requires each section to remain contiguous (NodeSpecBuilder throws on a
     * duplicated section otherwise). Within a section, folder summaries come first in the
     * user's configured order, followed by other entries in SystemUI's own order.
     */
    private final Set<String> loggedCompare = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> loggedOrder = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> loggedOrderError = Collections.synchronizedSet(new HashSet<>());

    private static Object invokeNoArg(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m.invoke(o);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Object entryAttachState(Object entry) {
        if (entry == null) return null;
        // Android 17: PipelineEntry.attachState is a public final field (no getter).
        Object st = getField(entry, "attachState");
        if (st == null) st = getField(entry, "mAttachState");
        if (st == null) st = invokeNoArg(entry, "getAttachState");
        return st;
    }

    private static Object entrySection(Object entry) {
        Object st = entryAttachState(entry);
        if (st == null) return null;
        Object sec = getField(st, "section");
        if (sec == null) sec = invokeNoArg(st, "getSection");
        return sec;
    }

    private static int sectionIndex(Object section) {
        if (section == null) return -1;
        Object v = invokeNoArg(section, "getIndex");
        if (v instanceof Integer) return (Integer) v;
        v = getField(section, "index");
        if (v instanceof Integer) return (Integer) v;
        Object label = invokeNoArg(section, "getLabel");
        if (!(label instanceof CharSequence)) label = getField(section, "label");
        if (label != null) {
            String s = label.toString();
            int c = s.indexOf(':');
            if (c > 0) {
                try {
                    return Integer.parseInt(s.substring(0, c));
                } catch (Throwable ignored) {
                }
            }
        }
        return -1;
    }

    private static boolean setSectionOnAttachState(Object entry, Object section) {
        if (entry == null || section == null) return false;
        Object st = entryAttachState(entry);
        if (st == null) return false;
        // Android 17: ListAttachState.section is a public mutable field.
        Field f = findField(st.getClass(), "section");
        if (f != null) {
            try {
                f.setAccessible(true);
                f.set(st, section);
                return true;
            } catch (Throwable ignored) {
            }
        }
        Class<?> c = st.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod("setSection", section.getClass());
                m.setAccessible(true);
                m.invoke(st, section);
                return true;
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void forceEntrySection(Object entry, Object section) {
        setSectionOnAttachState(entry, section);
        Object rep = invokeNoArg(entry, "getRepresentativeEntry");
        if (rep != null) {
            setSectionOnAttachState(rep, section);
            Object bucketObj = invokeNoArg(section, "getBucket");
            if (!(bucketObj instanceof Integer)) bucketObj = getField(section, "bucket");
            if (bucketObj instanceof Integer) {
                try {
                    Field bf = findField(rep.getClass(), "bucket");
                    if (bf != null) {
                        bf.setAccessible(true);
                        bf.setInt(rep, (Integer) bucketObj);
                    } else {
                        Method m = rep.getClass().getMethod("setBucket", int.class);
                        m.invoke(rep, (Integer) bucketObj);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        Object children = invokeNoArg(entry, "getChildren");
        if (!(children instanceof List)) children = invokeNoArg(entry, "getRawChildren");
        if (!(children instanceof List)) children = getField(entry, "mChildren");
        if (children instanceof List) {
            for (Object ch : (List<?>) children) setSectionOnAttachState(ch, section);
        }
    }

    /**
     * Runs right after SystemUI has sorted the shade list. Moves every folder summary into the
     * standard Alerting section (in the user's order) while keeping every section's block
     * contiguous. Non-folder entries stay in SystemUI's order.
     */
    private void applyFolderOrder(Object slb) {
        Object listObj = getField(slb, "mNotifList");
        if (!(listObj instanceof List)) return;
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) listObj;
        if (list.size() < 2) return;

        List<Object> folders = new ArrayList<>();
        List<String> folderIds = new ArrayList<>();
        List<Object> rest = new ArrayList<>();
        for (Object e : list) {
            String fid = folderIdOfEntry(e);
            if (fid != null) {
                folders.add(e);
                folderIds.add(fid);
            } else {
                rest.add(e);
            }
        }
        if (folders.size() < 2) return;
        // Sections are only assigned in the sorting stage; skip the grouping-stage list swaps.
        if (entrySection(folders.get(0)) == null) return;

        // Find SystemUI's Alerting section. Fall back to the first folder's current section so a
        // renamed section never breaks ordering.
        Object targetSection = null;
        int targetIdx = Integer.MAX_VALUE;
        @SuppressWarnings("unchecked")
        List<Object> sections = (List<Object>) getField(slb, "mNotifSections");
        if (sections != null) {
            for (Object s : sections) {
                Object l = invokeNoArg(s, "getLabel");
                if (!(l instanceof CharSequence)) l = getField(s, "label");
                String label = l == null ? "" : l.toString();
                if (label.endsWith(":Alerting")) {
                    targetSection = s;
                    targetIdx = sectionIndex(s);
                    break;
                }
            }
        }
        if (targetSection == null) {
            targetSection = entrySection(folders.get(0));
            targetIdx = sectionIndex(targetSection);
            if (targetSection == null || targetIdx < 0) return;
        }

        // Stable insertion sort of folder entries by configured position (ties keep order).
        List<Integer> positions = new ArrayList<>();
        for (Object e : folders) {
            Integer p = folderPositionOfEntry(e);
            positions.add(p == null ? Integer.MAX_VALUE : p);
        }
        for (int i = 1; i < folders.size(); i++) {
            Object fe = folders.get(i);
            String fid = folderIds.get(i);
            int fp = positions.get(i);
            int j = i - 1;
            while (j >= 0 && positions.get(j) > fp) {
                folders.set(j + 1, folders.get(j));
                folderIds.set(j + 1, folderIds.get(j));
                positions.set(j + 1, positions.get(j));
                j--;
            }
            folders.set(j + 1, fe);
            folderIds.set(j + 1, fid);
            positions.set(j + 1, fp);
        }

        // Insert folders at the beginning of the Alerting block of the remaining entries.
        int insertAt = rest.size();
        for (int i = 0; i < rest.size(); i++) {
            int si = -1;
            try {
                si = entrySectionIndex(rest.get(i));
            } catch (Throwable ignored) {
            }
            if (si >= targetIdx) {
                insertAt = i;
                break;
            }
        }
        for (Object fe : folders) forceEntrySection(fe, targetSection);

        List<Object> merged = new ArrayList<>(list.size());
        for (int i = 0; i < insertAt; i++) merged.add(rest.get(i));
        merged.addAll(folders);
        for (int i = insertAt; i < rest.size(); i++) merged.add(rest.get(i));
        list.clear();
        list.addAll(merged);

        // Keep attach-state stable indexes consistent with the enforced order.
        try {
            Method assign = slb.getClass().getDeclaredMethod("assignIndexes", List.class);
            assign.setAccessible(true);
            assign.invoke(slb, list);
        } catch (Throwable ignored) {
        }

        String key = folderIds.toString();
        if (loggedOrder.add(key)) {
            StringBuilder actual = new StringBuilder();
            for (Object e : list) {
                String fid = folderIdOfEntry(e);
                if (fid != null) {
                    actual.append(fid).append('@').append(sectionIndex(entrySection(e))).append(' ');
                }
            }
            log(Log.INFO, TAG, "shade folder order -> " + actual);
        }
    }

    private Integer compareFolderOrder(Object a, Object b) {
        int sa;
        int sb;
        try {
            sa = entrySectionIndex(a);
            sb = entrySectionIndex(b);
        } catch (Throwable t) {
            return null;
        }
        if (sa != sb) return null;
        Integer pa = folderPositionOfEntry(a);
        Integer pb = folderPositionOfEntry(b);
        if (pa == null && pb == null) return null;
        Integer res;
        if (pa != null && pb != null) {
            int c = Integer.compare(pa, pb);
            res = c == 0 ? null : c;
        } else if (pa != null) {
            res = -1;
        } else {
            res = 1;
        }
        if (loggedCompare.add(sa + ":" + pa + ":" + pb + "->" + res)) {
            log(Log.INFO, TAG, "compare section=" + sa + " pos=" + pa + "/" + pb + " => " + res);
        }
        return res;
    }

    private void reapplyTransparencyIfTracked(Object o) {
        if (!(o instanceof View)) return;
        View rv = (View) o;
        Integer t = folderRowTarget.get(rv);
        if (t == null) return;
        applyRowTransparency(rv, t);
    }

    private static boolean callBoolean(Object o, String method) {
        if (o == null) return false;
        try {
            Method m = o.getClass().getMethod(method);
            Object res = m.invoke(o);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True while a folder summary row is expanded or animating its expansion/collapse. */
    private static boolean isFolderRowOpen(View rv) {
        return callBoolean(rv, "isGroupExpanded")
                || callBoolean(rv, "isGroupExpansionChanging")
                || callBoolean(rv, "isExpanded");
    }

    private void applyRowTransparency(View rv, int t) {
        folderRowTarget.put(rv, t);
        if (t >= 100) {
            // Fully transparent: hide the whole folder row (and everything grouped inside it,
            // which is part of this row) so it does not take up shade space.
            rv.setAlpha(0f);
            rv.setVisibility(View.GONE);
            transparencyAdjusted.put(rv, Boolean.TRUE);
            transparencyHidden.put(rv, Boolean.TRUE);
        } else if (t <= 0) {
            if (transparencyHidden.remove(rv) != null) rv.setVisibility(View.VISIBLE);
            if (transparencyAdjusted.remove(rv) != null) rv.setAlpha(1f);
        } else if (isFolderRowOpen(rv)) {
            // Opened folders go solid while expanded; collapsing restores the chosen fade.
            if (transparencyHidden.remove(rv) != null) rv.setVisibility(View.VISIBLE);
            rv.setAlpha(1f);
            transparencyAdjusted.put(rv, Boolean.TRUE);
        } else {
            if (transparencyHidden.remove(rv) != null) rv.setVisibility(View.VISIBLE);
            rv.setAlpha(1f - (t / 100f));
            transparencyAdjusted.put(rv, Boolean.TRUE);
        }
    }

    private void reapplyStoredFolderRow(String fid, int t) {
        java.lang.ref.WeakReference<View> ref = folderSummaryRows.get(fid);
        View rv = ref == null ? null : ref.get();
        if (rv == null) return;
        applyRowTransparency(rv, t);
        if (loggedTransparency.add("reapply:" + fid + "#" + t)) {
            log(Log.INFO, TAG, "reapplied folder transparency " + t + "% to folder " + fid
                    + " visible=" + (rv.getVisibility() == View.VISIBLE));
        }
    }

    private void applyTransparency(Object row, StatusBarNotification sbn) {
        if (!(row instanceof View) || sbn == null) return;
        View rv = (View) row;
        int t = transparencyForSbn(sbn);
        String key = sbn.getKey() + "#" + t;
        try {
            String fid = folderIdOf(sbn.getNotification());
            if (fid != null) folderSummaryRows.put(fid, new java.lang.ref.WeakReference<>(rv));
            applyRowTransparency(rv, t);
            if (loggedTransparency.add("ok:" + key)) {
                log(Log.INFO, TAG, "applied folder transparency " + t + "% to " + sbn.getKey());
            }
        } catch (Throwable th) {
            if (loggedTransparency.add("fail:" + key)) {
                log(Log.WARN, TAG, "transparency apply failed for " + sbn.getKey(), th);
            }
        }
    }

    private void applyFolderTransparency(Object row) {
        if (!(row instanceof View)) return;
        StatusBarNotification sbn = rowSbn(row);
        if (sbn == null || !PKG.equals(sbn.getPackageName())) return;
        if (folderIdOf(sbn.getNotification()) == null) return;
        applyTransparency(row, sbn);
    }

    // ---------------------------------------------------------------------------------------
    // Folder group child cap (expanded folders only)
    // ---------------------------------------------------------------------------------------

    private void logCapError(String where, Throwable t) {
        if (loggedCapError.add(where)) log(Log.WARN, TAG, where, t);
    }

    private static boolean isFolderSummarySbn(StatusBarNotification sbn) {
        return sbn != null && PKG.equals(sbn.getPackageName())
                && folderIdOf(sbn.getNotification()) != null;
    }

    private static boolean isFolderSummaryContainer(Object ncc) {
        if (ncc == null) return false;
        Object row = getField(ncc, "mContainingNotification");
        return row != null && isFolderSummarySbn(rowSbn(row));
    }

    private static boolean isFolderExpandedContainer(Object ncc) {
        if (!isFolderSummaryContainer(ncc)) return false;
        Object row = getField(ncc, "mContainingNotification");
        if (row == null) return false;
        // Mirror the stock non-bundle expansion gate. A minimized/low-priority summary is not
        // treated as expanded (so heads-up/minimized folders keep stock limits), and a folder
        // only receives the raised cap while its children are expanded or it is being swiped open.
        boolean minimized = Boolean.TRUE.equals(getField(ncc, "mIsMinimized"));
        if (minimized) {
            Object expanded = invokeCached(row, "isExpanded",
                    new Class<?>[]{boolean.class}, Boolean.FALSE);
            if (!Boolean.TRUE.equals(expanded)) return false;
        }
        boolean childrenExpanded = Boolean.TRUE.equals(getField(ncc, "mChildrenExpanded"))
                || Boolean.TRUE.equals(getField(row, "mChildrenExpanded"));
        boolean swiping = Boolean.TRUE.equals(getField(ncc, "mIsUserSwipingToExpandRow"))
                || Boolean.TRUE.equals(getField(row, "mIsUserSwipingToExpandRow"));
        return childrenExpanded || swiping || callBoolean(row, "isGroupExpanded");
    }

    private static boolean isFolderGroupEntry(Object group) {
        if (group == null) return false;
        Object summary = getField(group, "mSummary");
        if (summary == null) summary = invokeNoArg(group, "getRepresentativeEntry");
        if (summary == null) return false;
        return isFolderSummarySbn(entrySbn(summary));
    }

    private static Method findMethod(Class<?> c, String name, Class<?>... paramTypes) {
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Object invokeCached(Object o, String name, Class<?>[] paramTypes, Object... args) {
        if (o == null) return null;
        try {
            StringBuilder key = new StringBuilder(o.getClass().getName()).append('#').append(name);
            if (paramTypes != null) {
                for (Class<?> p : paramTypes) key.append('#').append(p.getName());
            }
            String k = key.toString();
            Method m = reflectedMethods.get(k);
            if (m == null) {
                m = findMethod(o.getClass(), name, paramTypes == null ? new Class<?>[0] : paramTypes);
                if (m == null) return null;
                reflectedMethods.put(k, m);
            }
            return m.invoke(o, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean setIntField(Object o, String name, int value) {
        if (o == null) return false;
        try {
            Field f = findField(o.getClass(), name);
            if (f == null) return false;
            f.setAccessible(true);
            f.setInt(o, value);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Set an int field, falling back to Unsafe for SystemUI's final mChildBindCutoff field. */
    private static boolean setFinalIntField(Object o, String name, int value) {
        if (o == null) return false;
        Field f = findField(o.getClass(), name);
        if (f == null) return false;
        try {
            f.setAccessible(true);
            f.setInt(o, value);
            return true;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> uc = Class.forName("sun.misc.Unsafe");
            Field uf = uc.getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            Object unsafe = uf.get(null);
            Method offsetM = uc.getMethod("objectFieldOffset", Field.class);
            Method putIntM = uc.getMethod("putInt", Object.class, long.class, int.class);
            long offset = ((Number) offsetM.invoke(unsafe, f)).longValue();
            putIntM.invoke(unsafe, o, offset, value);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int childHeightForMaxContent(Object child) {
        if (child == null) return 0;
        try {
            Object expanded = invokeCached(child, "isExpanded",
                    new Class<?>[]{boolean.class}, Boolean.TRUE);
            if (Boolean.TRUE.equals(expanded)) {
                Object h = invokeCached(child, "getMaxExpandHeight", new Class<?>[0]);
                if (h instanceof Number) return ((Number) h).intValue();
            }
            Object layout = invokeCached(child, "getShowingLayout", new Class<?>[0]);
            if (layout != null) {
                Object h = invokeCached(layout, "getMinHeight",
                        new Class<?>[]{boolean.class}, Boolean.TRUE);
                if (h instanceof Number) return ((Number) h).intValue();
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private void extendFolderMeasure(Object ncc, int widthMeasureSpec, int heightMeasureSpec) {
        Object listObj = getField(ncc, "mAttachedChildren");
        if (!(listObj instanceof List)) return;
        List<?> children = (List<?>) listObj;
        int count = Math.min(children.size(), FOLDER_MAX_VISIBLE);
        if (count <= 8) return;
        if (loggedCapExtended.compareAndSet(false, true)) {
            log(Log.INFO, TAG, "folder cap: extending measure to " + count + " children");
        }
        int height = intField(ncc, "mRealHeight");
        if (height <= 0) return;
        Object divObj = getField(ncc, "mDividers");
        List<?> dividers = divObj instanceof List ? (List<?>) divObj : null;
        int heightMode = View.MeasureSpec.getMode(heightMeasureSpec);
        int size = View.MeasureSpec.getSize(heightMeasureSpec);
        int newHeightSpec = heightMeasureSpec;
        if (heightMode == View.MeasureSpec.EXACTLY || heightMode == View.MeasureSpec.AT_MOST) {
            newHeightSpec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.AT_MOST);
        }
        int dividerHeight = intField(ncc, "mDividerHeight");
        int dividerSpec = View.MeasureSpec.makeMeasureSpec(dividerHeight, View.MeasureSpec.EXACTLY);
        for (int i = 8; i < count; i++) {
            Object childObj = children.get(i);
            if (!(childObj instanceof View)) continue;
            View child = (View) childObj;
            child.measure(widthMeasureSpec, newHeightSpec);
            if (dividers != null && i < dividers.size() && dividers.get(i) instanceof View) {
                ((View) dividers.get(i)).measure(widthMeasureSpec, dividerSpec);
            }
            if (child.getVisibility() != View.GONE) {
                height += child.getMeasuredHeight() + dividerHeight;
            }
        }
        setIntField(ncc, "mRealHeight", height);
        int measuredHeight = heightMode == View.MeasureSpec.UNSPECIFIED
                ? height : Math.min(height, size);
        int width = View.MeasureSpec.getSize(widthMeasureSpec);
        invokeCached(ncc, "setMeasuredDimension",
                new Class<?>[]{int.class, int.class}, width, measuredHeight);
    }

    private void extendFolderLayout(Object ncc) {
        Object listObj = getField(ncc, "mAttachedChildren");
        if (!(listObj instanceof List)) return;
        List<?> children = (List<?>) listObj;
        int count = Math.min(children.size(), FOLDER_MAX_VISIBLE);
        if (count <= 8) return;
        Object divObj = getField(ncc, "mDividers");
        List<?> dividers = divObj instanceof List ? (List<?>) divObj : null;
        View container = (View) ncc;
        int width = container.getWidth();
        int dividerHeight = intField(ncc, "mDividerHeight");
        for (int i = 8; i < count; i++) {
            Object childObj = children.get(i);
            if (childObj instanceof View) {
                View child = (View) childObj;
                child.layout(0, 0, child.getMeasuredWidth(), child.getMeasuredHeight());
            }
            if (dividers != null && i < dividers.size() && dividers.get(i) instanceof View) {
                ((View) dividers.get(i)).layout(0, 0, width, dividerHeight);
            }
        }
    }

    private int extendFolderMaxContent(Object ncc, int base) {
        Object listObj = getField(ncc, "mAttachedChildren");
        if (!(listObj instanceof List)) return base;
        List<?> children = (List<?>) listObj;
        int count = Math.min(children.size(), FOLDER_MAX_VISIBLE);
        if (count <= 8) return base;
        int dividerHeight = intField(ncc, "mDividerHeight");
        long total = base;
        for (int i = 8; i < count; i++) {
            total += childHeightForMaxContent(children.get(i)) + dividerHeight;
        }
        return total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total;
    }

    private static CharSequence loadAppName(Notification n, Context ctx) {
        if (n != null) {
            try {
                Method m = Notification.class.getDeclaredMethod("loadHeaderAppName", Context.class);
                m.setAccessible(true);
                Object res = m.invoke(n, ctx);
                if (res instanceof CharSequence && ((CharSequence) res).length() > 0) {
                    return (CharSequence) res;
                }
            } catch (Throwable ignored) {
            }
            if (n.extras != null) {
                String subst = n.extras.getString("android.substName");
                if (subst != null && !subst.trim().isEmpty()) return subst.trim();
            }
        }
        return null;
    }
}
