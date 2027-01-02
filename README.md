# Notifolders

Notifolders groups notifications from chosen apps into collapsible folders in the Android notification shade. It is an LSPosed module plus companion app for Android (built and tested against Android 17 / SystemUI, libxposed API 102).

- Package: `io.github.realfakegitter.notifolders`
- Source: https://github.com/RealFakeGitter/notifolders

## Features

- **Folder rows in the shade** — assigned app notifications appear inside their folder, including folders that currently contain only one notification.
- **Mixed-app folders with app labels** — each child notification shows its app name above the title.
- **Large folders** — expanded folders show all their notifications (up to 64) instead of stopping at SystemUI's 8-row limit.
- **Per-folder transparency** — 0–100% transparency per folder; expanding a partly transparent folder makes it solid while open and restores the fade on collapse.
- **Silent / keep-running folder** — optional folder that holds silent (low/min importance or flagged silent) and background keepalive notifications from assigned apps, leaving alert-like notifications (calls, alarms, reminders, phone-ring alerts) outside it.
- **Custom folder order** — reorder folders with ▲/▼ in Notifolders; the shade follows the configured order immediately.
- **Empty folders stay out of the shade** — folders with no visible notifications do not occupy space.
- **Backup and restore** — save all folders, app assignments, transparency, Silent-folder and ordering settings to a JSON file and restore them later via the system file picker.

## Requirements

- Rooted Android device with LSPosed (API 102) and the **com.android.systemui** scope enabled for Notifolders.
- Notification access granted to Notifolders.
- Notification permission for Notifolders so folder rows and anchors can be posted.

## Build

The project is plain Java (no Gradle). Requirements: Android SDK build-tools (`aapt2`, `d8`, `apksigner`), JDK 17 (`javac --release 8`), and the Android 36 `android.jar`.

```bash
./build.sh
```

The signed APK is written to `build/app.apk`.

## Install

1. Install the APK and open **Notifolders**.
2. Grant notification access and allow notifications.
3. Enable the module in LSPosed/Vector, scope it to **System UI** (`com.android.systemui`), and restart System UI.
4. Create folders, add apps, and optionally set transparency or a silent/keep-running folder.

## Project layout

- `java/io/github/realfakegitter/notifolders/ModuleMain.java` — SystemUI hooking: folder grouping, app-label decoration, transparency, and folder ordering.
- `SummaryService.java`, `Summaries.java` — maintains folder summary notifications from active notifications.
- `FolderStore.java`, `ConfigProvider.java` — ordered folder configuration persistence and read-only provider for the SystemUI module.
- `MainActivity.java`, `FolderActivity.java`, `AppPickerActivity.java` — companion app UI.
- `apk-extra/META-INF/xposed/` — LSPosed module metadata (`minApiVersion=101`, `targetApiVersion=102`, scope `com.android.systemui`).

## Changelog

### 1.55 (versionCode 56)

- Silent folder now also catches low/min importance (soundless) notifications from assigned apps, even when the app does not mark them ongoing (for example TeraBox backup progress and completion). Alert-like notifications (calls, alarms, reminders, events, full-screen alerts) still stay outside the Silent folder.

### 1.54 (versionCode 55)

- Fixed folder rows disappearing and their notifications spilling outside the folder (for example Entertainment and Silent). Folder placeholder anchors are now posted before the summary so Android's NotificationManagerService never treats a folder group as a sparse group, and summaries/anchors use fresh tags and IDs to recover folders whose summary was previously cached as canceled by NMS.

### 1.53 (versionCode 54)

- Expanded folders can now show more than SystemUI's 8-child limit (up to 64 notifications) and scroll through them all. Normal notification groups and collapsed folders keep stock behavior, and any hook error falls back to stock.

### 1.52 (versionCode 53)

- **Restart System UI** now requests root (`su`) first and falls back to the module broadcast.
- Folder notifications can now show heads-up popups (for example camera alerts); the heads-up notification returns to its folder after the popup.

### 1.51 (versionCode 52)

- Re-applied the folder label height after SystemUI's `updateLimits()` so expanded folder children no longer clip long text.

### 1.50 (versionCode 51)

- Fixed clipped second text lines in folder notifications: rows now reserve extra height for the app-name label.

### 1.49 (versionCode 50)

- Fixed the **Restart System UI** button by registering the module's restart receiver once System UI's context is ready.

### 1.48 (versionCode 49)

- **Restart System UI** now asks the Xposed module inside System UI to restart itself (no root prompt needed).

### 1.47 (versionCode 48)

- Added a **Restart System UI** button in Notifolders (with confirmation) to reload the module and folder rows quickly.

### 1.46 (versionCode 47)

- Added **Back up** and **Restore backup** buttons in Notifolders (JSON backup file via Android's file picker; restore replaces current folders after confirmation).

### 1.45 (versionCode 46)

- Renamed application ID to `io.github.realfakegitter.notifolders` for the Xposed Modules Repo.
- Folder summaries no longer stay visible when the only notification from an assigned app is a background keepalive routed to the Silent folder.

### 1.44 (versionCode 45)

- Initial public release: folder grouping, app labels, per-folder transparency, silent/keep-running folder, custom folder order, and live folder sorting in SystemUI.

## Notes

The module does not clear or remove user notifications; folder grouping is implemented in SystemUI by mapping assigned apps' notifications into folder summary groups.
