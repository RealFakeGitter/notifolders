package io.github.realfakegitter.notifolders;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public class FolderActivity extends Activity {
    public static final String EXTRA_FOLDER_ID = "folder_id";
    private String folderId;
    private TextView titleView;
    private LinearLayout appsBox;
    private android.widget.CheckBox silentOnlyBox;
    private SeekBar transparencyBar;
    private TextView transparencyLabel;
    private boolean renderingTransparency;
    private final Handler transparencyHandler = new Handler(Looper.getMainLooper());
    private final Runnable transparencyRefresh = () -> SummaryService.refreshFromUi(this);

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        folderId = getIntent().getStringExtra(EXTRA_FOLDER_ID);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Edge.apply(root, 16, 16, 16, 24);
        scroll.addView(root);

        titleView = new TextView(this);
        titleView.setTextSize(24);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setOnClickListener(v -> showRenameDialog());
        root.addView(titleView);

        TextView hint = new TextView(this);
        hint.setText("Tap the name to rename. Tap an app to remove it from this folder.");
        hint.setTextSize(13);
        hint.setPadding(0, dp(4), 0, dp(10));
        root.addView(hint);

        final android.widget.CheckBox silentOnly = new android.widget.CheckBox(this);
        silentOnly.setText("Only silent / keep-running notifications");
        silentOnly.setTextSize(14);
        silentOnly.setOnCheckedChangeListener((b, checked) -> {
            List<FolderStore.Folder> folders = FolderStore.load(this);
            FolderStore.Folder t = FolderStore.find(folders, folderId);
            if (t != null && t.silentOnly != checked) {
                t.silentOnly = checked;
                FolderStore.save(this, folders);
                SummaryService.refreshFromUi(this);
            }
        });
        root.addView(silentOnly);
        this.silentOnlyBox = silentOnly;

        LinearLayout transparencyBox = new LinearLayout(this);
        transparencyBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(12);
        root.addView(transparencyBox, tlp);

        transparencyLabel = new TextView(this);
        transparencyLabel.setTextSize(14);
        transparencyLabel.setText("Folder transparency: 0% (solid)");
        transparencyBox.addView(transparencyLabel);

        transparencyBar = new SeekBar(this);
        transparencyBar.setMax(100);
        transparencyBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (transparencyLabel != null) {
                    transparencyLabel.setText("Folder transparency: " + progress + "%"
                            + (progress == 0 ? " (solid)" : progress == 100 ? " (invisible)" : ""));
                }
                if (fromUser && !renderingTransparency) saveTransparency(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                saveTransparency(seekBar.getProgress());
            }
        });
        transparencyBox.addView(transparencyBar);

        Button add = new Button(this);
        add.setText("+ Add apps");
        add.setOnClickListener(v -> {
            Intent i = new Intent(this, AppPickerActivity.class);
            i.putExtra(EXTRA_FOLDER_ID, folderId);
            startActivity(i);
        });
        root.addView(add);

        appsBox = new LinearLayout(this);
        appsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(appsBox);

        Button delete = new Button(this);
        delete.setText("Delete folder");
        delete.setOnClickListener(v -> confirmDelete());
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(24);
        root.addView(delete, dlp);

        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }

    private FolderStore.Folder current() {
        return FolderStore.find(FolderStore.load(this), folderId);
    }

    private void render() {
        FolderStore.Folder f = current();
        if (f == null) {
            finish();
            return;
        }
        titleView.setText(f.name);
        if (transparencyBar != null) {
            renderingTransparency = true;
            int t = Math.max(0, Math.min(100, f.transparency));
            transparencyBar.setProgress(t);
            transparencyLabel.setText("Folder transparency: " + t + "%"
                    + (t == 0 ? " (solid)" : t == 100 ? " (invisible)" : ""));
            renderingTransparency = false;
        }
        if (silentOnlyBox != null) {
            silentOnlyBox.setOnCheckedChangeListener(null);
            silentOnlyBox.setChecked(f.silentOnly);
            silentOnlyBox.setOnCheckedChangeListener((b, checked) -> {
                List<FolderStore.Folder> folders = FolderStore.load(this);
                FolderStore.Folder t = FolderStore.find(folders, folderId);
                if (t != null && t.silentOnly != checked) {
                    t.silentOnly = checked;
                    FolderStore.save(this, folders);
                    SummaryService.refreshFromUi(this);
                }
            });
        }
        appsBox.removeAllViews();
        if (f.pkgs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No apps in this folder yet. Tap \"+ Add apps\".");
            empty.setTextSize(14);
            empty.setPadding(0, dp(16), 0, 0);
            appsBox.addView(empty);
            return;
        }
        PackageManager pm = getPackageManager();
        for (final String pkg : f.pkgs) {
            appsBox.addView(buildAppRow(pm, pkg));
        }
    }

    private View buildAppRow(PackageManager pm, final String pkg) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(10));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x22888888);
        bg.setCornerRadius(dp(14));
        row.setBackground(bg);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(8);
        row.setLayoutParams(rlp);

        String lbl = pkg;
        Drawable icon = null;
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            lbl = String.valueOf(ai.loadLabel(pm));
            icon = ai.loadIcon(pm);
        } catch (Throwable ignored) {
        }
        final String label = lbl;

        ImageView iv = new ImageView(this);
        if (icon != null) iv.setImageDrawable(icon);
        int sz = dp(36);
        row.addView(iv, new LinearLayout.LayoutParams(sz, sz));

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(16);
        tv.setPadding(dp(12), 0, dp(8), 0);
        row.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView remove = new TextView(this);
        remove.setText("Remove");
        remove.setTextSize(14);
        remove.setPadding(dp(8), dp(6), dp(8), dp(6));
        row.addView(remove);

        row.setOnClickListener(v -> {
            FolderStore.assign(this, pkg, null);
            SummaryService.refreshFromUi(this);
            Toast.makeText(this, label + " removed", Toast.LENGTH_SHORT).show();
            render();
        });
        return row;
    }

    private void saveTransparency(int progress) {
        int t = Math.max(0, Math.min(100, progress));
        List<FolderStore.Folder> folders = FolderStore.load(this);
        FolderStore.Folder f = FolderStore.find(folders, folderId);
        if (f != null && f.transparency != t) {
            f.transparency = t;
            FolderStore.save(this, folders);
        }
        transparencyHandler.removeCallbacks(transparencyRefresh);
        transparencyHandler.postDelayed(transparencyRefresh, 220);
    }

    @Override
    protected void onDestroy() {
        transparencyHandler.removeCallbacks(transparencyRefresh);
        super.onDestroy();
    }

    private void showRenameDialog() {
        FolderStore.Folder f = current();
        if (f == null) return;
        final EditText input = new EditText(this);
        input.setText(f.name);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        int pad = dp(20);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(input);

        new AlertDialog.Builder(this)
                .setTitle("Rename folder")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) return;
                    List<FolderStore.Folder> folders = FolderStore.load(this);
                    FolderStore.Folder t = FolderStore.find(folders, folderId);
                    if (t != null) {
                        t.name = name;
                        FolderStore.save(this, folders);
                        SummaryService.refreshFromUi(this);
                        render();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDelete() {
        FolderStore.Folder f = current();
        if (f == null) return;
        new AlertDialog.Builder(this)
                .setTitle("Delete \"" + f.name + "\"?")
                .setMessage("Its apps go back to normal notifications. Nothing else is removed.")
                .setPositiveButton("Delete", (d, w) -> {
                    List<FolderStore.Folder> folders = FolderStore.load(this);
                    FolderStore.Folder t = FolderStore.find(folders, folderId);
                    if (t != null) folders.remove(t);
                    FolderStore.save(this, folders);
                    SummaryService.refreshFromUi(this);
                    finish();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
