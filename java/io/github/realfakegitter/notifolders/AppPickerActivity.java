package io.github.realfakegitter.notifolders;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Pick apps to put in a folder. Tapping an app toggles its membership immediately. */
public class AppPickerActivity extends Activity {
    private static class AppItem {
        String pkg;
        String label;
        Drawable icon;
        boolean assigned;
    }

    private String folderId;
    private final List<AppItem> all = new ArrayList<>();
    private final List<AppItem> shown = new ArrayList<>();
    private AppAdapter adapter;
    private ListView list;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        folderId = getIntent().getStringExtra(FolderActivity.EXTRA_FOLDER_ID);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Edge.apply(root, 16, 12, 16, 0);

        EditText search = new EditText(this);
        search.setHint("Search apps");
        search.setSingleLine(true);
        root.addView(search);

        list = new ListView(this);
        adapter = new AppAdapter();
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                filter(s.toString());
            }
        });

        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= shown.size()) return;
            AppItem it = shown.get(position);
            FolderStore.assign(this, it.pkg, it.assigned ? null : folderId);
            it.assigned = !it.assigned;
            adapter.notifyDataSetChanged();
            SummaryService.refreshFromUi(this);
        });

        setContentView(root);
        loadApps();
    }

    private void loadApps() {
        final PackageManager pm = getPackageManager();
        final String self = getPackageName();
        new Thread(() -> {
            final List<AppItem> items = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            try {
                Intent main = new Intent(Intent.ACTION_MAIN);
                main.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
                for (ResolveInfo ri : ris) {
                    if (ri == null || ri.activityInfo == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    if (pkg == null || pkg.equals(self) || !seen.add(pkg)) continue;
                    AppItem it = new AppItem();
                    it.pkg = pkg;
                    try {
                        it.label = String.valueOf(ri.activityInfo.applicationInfo.loadLabel(pm));
                        it.icon = ri.activityInfo.applicationInfo.loadIcon(pm);
                    } catch (Throwable t) {
                        it.label = pkg;
                    }
                    items.add(it);
                }
            } catch (Throwable ignored) {
            }
            final Collator coll = Collator.getInstance();
            Collections.sort(items, new Comparator<AppItem>() {
                @Override public int compare(AppItem a, AppItem b) {
                    return coll.compare(a.label, b.label);
                }
            });
            runOnUiThread(() -> {
                all.clear();
                all.addAll(items);
                applyAssignments();
                filter("");
            });
        }).start();
    }

    private void applyAssignments() {
        FolderStore.Folder f = FolderStore.find(FolderStore.load(this), folderId);
        Set<String> in = new HashSet<>();
        if (f != null) in.addAll(f.pkgs);
        for (AppItem it : all) it.assigned = in.contains(it.pkg);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!all.isEmpty()) {
            applyAssignments();
            adapter.notifyDataSetChanged();
        }
    }

    private void filter(String q) {
        String needle = q == null ? "" : q.trim().toLowerCase();
        shown.clear();
        for (AppItem it : all) {
            if (needle.isEmpty() || it.label.toLowerCase().contains(needle)
                    || it.pkg.toLowerCase().contains(needle)) {
                shown.add(it);
            }
        }
        adapter.notifyDataSetChanged();
    }

    private class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                row = (LinearLayout) convertView;
            } else {
                row = new LinearLayout(AppPickerActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                int pad = (int) (12 * getResources().getDisplayMetrics().density);
                row.setPadding(pad, pad, pad, pad);

                ImageView iv = new ImageView(AppPickerActivity.this);
                int sz = (int) (40 * getResources().getDisplayMetrics().density);
                row.addView(iv, new LinearLayout.LayoutParams(sz, sz));

                TextView label = new TextView(AppPickerActivity.this);
                label.setTextSize(16);
                label.setPadding(pad, 0, pad, 0);
                row.addView(label, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                TextView check = new TextView(AppPickerActivity.this);
                check.setTextSize(20);
                check.setPadding(pad, 0, 0, 0);
                row.addView(check);

                row.setTag(new View[]{iv, label, check});
            }
            View[] views = (View[]) row.getTag();
            AppItem it = shown.get(position);
            ((ImageView) views[0]).setImageDrawable(it.icon);
            ((TextView) views[1]).setText(it.label);
            ((TextView) views[2]).setText(it.assigned ? "✓" : "");
            return row;
        }
    }
}
