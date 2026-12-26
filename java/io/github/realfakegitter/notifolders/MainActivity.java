package io.github.realfakegitter.notifolders;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_BACKUP_SAVE = 301;
    private static final int REQ_BACKUP_RESTORE = 302;
    private static final int MAX_BACKUP_BYTES = 1024 * 1024;

    private LinearLayout content;
    private LinearLayout folderBox;
    private TextView accessNote;
    private Button accessButton;
    private Button permButton;

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        try {
            startService(new Intent(this, SummaryService.class));
        } catch (Throwable ignored) {
        }

        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        Edge.apply(content, 16, 20, 16, 24);
        scroll.addView(content);

        TextView title = new TextView(this);
        title.setText("Notifolders");
        title.setTextSize(26);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        content.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Group notifications from any app into folders in the notification shade.");
        sub.setTextSize(14);
        sub.setPadding(0, dp(4), 0, dp(12));
        content.addView(sub);

        // Notification access status
        accessNote = new TextView(this);
        accessNote.setTextSize(14);
        accessNote.setPadding(0, 0, 0, dp(6));
        content.addView(accessNote);

        accessButton = new Button(this);
        accessButton.setText("Grant notification access");
        accessButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } catch (Throwable t) {
                Toast.makeText(this, "Could not open settings: " + t, Toast.LENGTH_LONG).show();
            }
        });
        content.addView(accessButton);

        permButton = new Button(this);
        permButton.setText("Allow notifications");
        permButton.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        });
        content.addView(permButton);

        Button newFolder = new Button(this);
        newFolder.setText("+ New folder");
        newFolder.setOnClickListener(v -> showNewFolderDialog());
        LinearLayout.LayoutParams nflp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nflp.topMargin = dp(12);
        content.addView(newFolder, nflp);

        LinearLayout backupRow = new LinearLayout(this);
        backupRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        brlp.topMargin = dp(2);
        Button backupButton = new Button(this);
        backupButton.setText("Back up");
        backupButton.setContentDescription("Create backup file");
        backupButton.setOnClickListener(v -> startBackupSave());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        blp.rightMargin = dp(4);
        backupRow.addView(backupButton, blp);
        Button restoreButton = new Button(this);
        restoreButton.setText("Restore backup");
        restoreButton.setContentDescription("Restore folders from backup file");
        restoreButton.setOnClickListener(v -> startBackupRestore());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        rlp.leftMargin = dp(4);
        backupRow.addView(restoreButton, rlp);
        content.addView(backupRow, brlp);

        Button restartButton = new Button(this);
        restartButton.setText("Restart System UI");
        restartButton.setContentDescription("Restart System UI");
        restartButton.setOnClickListener(v -> confirmRestartSystemUi());
        LinearLayout.LayoutParams syslp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        syslp.topMargin = dp(4);
        content.addView(restartButton, syslp);

        folderBox = new LinearLayout(this);
        folderBox.setOrientation(LinearLayout.VERTICAL);
        content.addView(folderBox);

        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshUi();
        SummaryService.refreshFromUi(this);
    }

    private boolean hasListenerAccess() {
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                NotificationManager nm = getSystemService(NotificationManager.class);
                return nm.isNotificationListenerAccessGranted(
                        new ComponentName(this, SummaryService.class));
            }
            String flat = Settings.Secure.getString(getContentResolver(),
                    "enabled_notification_listeners");
            return flat != null && flat.contains(getPackageName() + "/" + SummaryService.class.getName());
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean hasPostPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void refreshUi() {
        boolean access = hasListenerAccess();
        boolean post = hasPostPermission();
        accessNote.setText(access
                ? "Notification access: granted"
                : "Notification access: not granted yet. Notifolders needs it to see when apps in a folder have notifications.");
        accessButton.setVisibility(access ? View.GONE : View.VISIBLE);
        permButton.setVisibility(post ? View.GONE : View.VISIBLE);

        folderBox.removeAllViews();
        List<FolderStore.Folder> folders = FolderStore.load(this);
        if (folders.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No folders yet. Tap \"+ New folder\" to make one, for example \"Messages\", then add apps to it.");
            empty.setTextSize(14);
            empty.setPadding(0, dp(16), 0, 0);
            folderBox.addView(empty);
            return;
        }
        for (FolderStore.Folder f : folders) {
            folderBox.addView(buildRow(f));
        }
    }

    private View buildRow(final FolderStore.Folder f) {
        List<FolderStore.Folder> all = FolderStore.load(this);
        final int index = all.indexOf(FolderStore.find(all, f.id));
        final int total = all.size();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(8), dp(12));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x22888888);
        bg.setCornerRadius(dp(16));
        row.setBackground(bg);

        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        row.setLayoutParams(rlp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        name.setText(f.name);
        name.setTextSize(18);
        name.setTypeface(null, android.graphics.Typeface.BOLD);
        texts.addView(name);

        TextView info = new TextView(this);
        int n = f.pkgs.size();
        String it = n == 0 ? "No apps yet" : (n == 1 ? "1 app" : n + " apps");
        if (f.silentOnly) it += " · silent/keep-running only";
        info.setText(it);
        info.setTextSize(13);
        texts.addView(info);

        LinearLayout arrows = new LinearLayout(this);
        arrows.setOrientation(LinearLayout.VERTICAL);
        arrows.setGravity(Gravity.CENTER);
        TextView up = new TextView(this);
        up.setText("▲");
        up.setTextSize(18);
        up.setPadding(dp(10), dp(2), dp(10), dp(2));
        up.setContentDescription("Move up");
        up.setAlpha(index > 0 ? 1f : 0.25f);
        if (index > 0) up.setOnClickListener(v -> moveFolder(f.id, -1));
        arrows.addView(up);
        TextView down = new TextView(this);
        down.setText("▼");
        down.setTextSize(18);
        down.setPadding(dp(10), dp(2), dp(10), dp(2));
        down.setContentDescription("Move down");
        down.setAlpha(index < total - 1 ? 1f : 0.25f);
        if (index < total - 1) down.setOnClickListener(v -> moveFolder(f.id, 1));
        arrows.addView(down);
        row.addView(arrows);

        Button del = new Button(this);
        del.setText("Delete");
        del.setOnClickListener(v -> confirmDelete(f));
        row.addView(del);

        row.setOnClickListener(v -> {
            Intent i = new Intent(this, FolderActivity.class);
            i.putExtra(FolderActivity.EXTRA_FOLDER_ID, f.id);
            startActivity(i);
        });
        return row;
    }

    private void moveFolder(String id, int delta) {
        List<FolderStore.Folder> folders = FolderStore.load(this);
        FolderStore.Folder f = FolderStore.find(folders, id);
        if (f == null) return;
        int from = folders.indexOf(f);
        int to = from + delta;
        if (from < 0 || to < 0 || to >= folders.size()) return;
        folders.remove(from);
        folders.add(to, f);
        FolderStore.save(this, folders);
        SummaryService.refreshFromUi(this);
        refreshUi();
    }

    private void showNewFolderDialog() {
        final EditText input = new EditText(this);
        input.setHint("Folder name (e.g. Messages)");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        int pad = dp(20);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(input);

        new AlertDialog.Builder(this)
                .setTitle("New folder")
                .setView(box)
                .setPositiveButton("Create", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) name = "Folder";
                    List<FolderStore.Folder> folders = FolderStore.load(this);
                    FolderStore.Folder f = new FolderStore.Folder();
                    f.id = FolderStore.newId();
                    f.name = name;
                    folders.add(f);
                    FolderStore.save(this, folders);
                    SummaryService.refreshFromUi(this);
                    refreshUi();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDelete(final FolderStore.Folder f) {
        new AlertDialog.Builder(this)
                .setTitle("Delete \"" + f.name + "\"?")
                .setMessage("Its apps go back to normal notifications. Nothing else is removed.")
                .setPositiveButton("Delete", (d, w) -> {
                    List<FolderStore.Folder> folders = FolderStore.load(this);
                    FolderStore.Folder target = FolderStore.find(folders, f.id);
                    if (target != null) folders.remove(target);
                    FolderStore.save(this, folders);
                    SummaryService.refreshFromUi(this);
                    refreshUi();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmRestartSystemUi() {
        new AlertDialog.Builder(this)
                .setTitle("Restart System UI?")
                .setMessage("The notification shade will disappear briefly and come back. Your notifications stay.")
                .setPositiveButton("Restart", (d, w) -> restartSystemUi())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void restartSystemUi() {
        Toast.makeText(this, "Restarting System UI…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean rootOk = false;
            try {
                Process p = Runtime.getRuntime().exec(
                        new String[]{"su", "-c", "killall com.android.systemui"});
                rootOk = p.waitFor() == 0;
            } catch (Throwable ignored) {
            }
            if (!rootOk) {
                try {
                    Intent i = new Intent("io.github.realfakegitter.notifolders.ACTION_RESTART_SYSUI");
                    i.setPackage("com.android.systemui");
                    sendBroadcast(i);
                } catch (Throwable ignored) {
                }
            }
            final boolean success = rootOk;
            runOnUiThread(() -> Toast.makeText(this,
                    success ? "System UI restarted"
                            : "Asked System UI to restart (root request failed)",
                    Toast.LENGTH_SHORT).show());
        }, "notifolders-restart-sysui").start();
    }

    private void startBackupSave() {
        try {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/json");
            i.putExtra(Intent.EXTRA_TITLE, "notifolders-backup.json");
            startActivityForResult(i, REQ_BACKUP_SAVE);
        } catch (Throwable t) {
            Toast.makeText(this, "Could not open file picker: " + t, Toast.LENGTH_LONG).show();
        }
    }

    private void startBackupRestore() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES,
                    new String[]{"application/json", "text/plain", "application/octet-stream"});
            startActivityForResult(i, REQ_BACKUP_RESTORE);
        } catch (Throwable t) {
            Toast.makeText(this, "Could not open file picker: " + t, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_BACKUP_SAVE) {
            saveBackup(uri);
        } else if (requestCode == REQ_BACKUP_RESTORE) {
            loadBackup(uri);
        }
    }

    private void saveBackup(Uri uri) {
        OutputStream out = null;
        try {
            out = getContentResolver().openOutputStream(uri, "w");
            if (out == null) throw new Exception("Could not open the chosen file");
            out.write(FolderStore.backupJson(this).getBytes(StandardCharsets.UTF_8));
            out.flush();
            Toast.makeText(this, "Backup saved", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "Backup failed: " + t, Toast.LENGTH_LONG).show();
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private void loadBackup(Uri uri) {
        String text;
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) throw new Exception("Could not open the chosen file");
            try {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (buf.size() + n > MAX_BACKUP_BYTES) throw new Exception("Backup file is too large");
                    buf.write(chunk, 0, n);
                }
                text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Could not read backup: " + t.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }

        final List<FolderStore.Folder> restored;
        try {
            restored = FolderStore.parseBackup(text);
        } catch (Throwable t) {
            Toast.makeText(this, "Not a valid Notifolders backup file", Toast.LENGTH_LONG).show();
            return;
        }
        int current = FolderStore.load(this).size();
        new AlertDialog.Builder(this)
                .setTitle("Restore backup?")
                .setMessage("Replace your " + current + " current folder(s) with "
                        + restored.size() + " folder(s) from the backup?")
                .setPositiveButton("Restore", (d, w) -> {
                    FolderStore.save(this, restored);
                    SummaryService.refreshFromUi(this);
                    refreshUi();
                    Toast.makeText(this, "Folders restored", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
