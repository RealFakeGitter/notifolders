package io.github.realfakegitter.notifolders;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Read-only view of the folder configuration for the SystemUI module. */
public class ConfigProvider extends ContentProvider {
    public static final String AUTHORITY = "io.github.realfakegitter.notifolders.config";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        MatrixCursor out = new MatrixCursor(new String[]{"json"});
        try {
            JSONObject root = new JSONObject();
            JSONArray arr = new JSONArray();
            JSONObject labels = new JSONObject();
            Set<String> seen = new HashSet<>();
            PackageManager pm = getContext().getPackageManager();
            List<FolderStore.Folder> folders = FolderStore.load(getContext());
            for (FolderStore.Folder f : folders) {
                JSONObject o = new JSONObject();
                o.put("id", f.id);
                o.put("name", f.name);
                o.put("silentOnly", f.silentOnly);
                o.put("transparency", Math.max(0, Math.min(100, f.transparency)));
                JSONArray p = new JSONArray();
                for (String pkg : f.pkgs) {
                    p.put(pkg);
                    if (seen.add(pkg)) {
                        try {
                            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                            CharSequence label = pm.getApplicationLabel(ai);
                            if (label != null && label.length() > 0) {
                                labels.put(pkg, label.toString());
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
                o.put("pkgs", p);
                arr.put(o);
            }
            root.put("folders", arr);
            root.put("labels", labels);
            out.addRow(new Object[]{root.toString()});
        } catch (Throwable t) {
            android.util.Log.e("Notifolders", "ConfigProvider query failed", t);
        }
        return out;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
