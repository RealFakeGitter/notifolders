package io.github.realfakegitter.notifolders;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Persistent list of folders. Each folder has a name and a set of package names. */
public final class FolderStore {
    public static class Folder {
        public String id;
        public String name;
        /** When true, only silent / ongoing / foreground-service notifications from these apps are grouped. */
        public boolean silentOnly;
        /** Folder row background transparency, 0 (solid) to 100 (fully transparent). */
        public int transparency;
        public final List<String> pkgs = new ArrayList<>();

        public boolean has(String pkg) {
            return pkgs.contains(pkg);
        }
    }

    private static final String PREFS = "folders";
    private static final String KEY = "folders_json";

    private FolderStore() {}

    public static synchronized List<Folder> load(Context c) {
        List<Folder> out = new ArrayList<>();
        SharedPreferences sp = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String s = sp.getString(KEY, null);
        if (s == null) return out;
        try {
            JSONArray arr = new JSONArray(s);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Folder f = new Folder();
                f.id = o.getString("id");
                f.name = o.optString("name", "Folder");
                f.silentOnly = o.optBoolean("silentOnly", false);
                f.transparency = Math.max(0, Math.min(100, o.optInt("transparency", 0)));
                JSONArray p = o.optJSONArray("pkgs");
                if (p != null) {
                    for (int j = 0; j < p.length(); j++) f.pkgs.add(p.getString(j));
                }
                out.add(f);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public static synchronized void save(Context c, List<Folder> folders) {
        JSONArray arr = new JSONArray();
        try {
            for (Folder f : folders) {
                JSONObject o = new JSONObject();
                o.put("id", f.id);
                o.put("name", f.name);
                o.put("silentOnly", f.silentOnly);
                o.put("transparency", Math.max(0, Math.min(100, f.transparency)));
                JSONArray p = new JSONArray();
                for (String pkg : f.pkgs) p.put(pkg);
                o.put("pkgs", p);
                arr.put(o);
            }
        } catch (Exception ignored) {
        }
        c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).commit();
    }

    public static Folder find(List<Folder> folders, String id) {
        if (id == null) return null;
        for (Folder f : folders) if (id.equals(f.id)) return f;
        return null;
    }

    public static String newId() {
        return Long.toHexString(System.currentTimeMillis() & 0xffffffL)
                + Integer.toHexString(new Random().nextInt(0x1000) + 0x1000);
    }

    /** Removes pkg from every folder and adds it to targetId (if not null). */
    public static synchronized void assign(Context c, String pkg, String targetId) {
        List<Folder> folders = load(c);
        for (Folder f : folders) {
            f.pkgs.remove(pkg);
            if (targetId != null && targetId.equals(f.id)) f.pkgs.add(pkg);
        }
        save(c, folders);
    }
}
