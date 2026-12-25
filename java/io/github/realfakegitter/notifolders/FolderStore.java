package io.github.realfakegitter.notifolders;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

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
    private static final int BACKUP_FORMAT = 1;

    private FolderStore() {}

    public static synchronized List<Folder> load(Context c) {
        List<Folder> out = new ArrayList<>();
        SharedPreferences sp = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String s = sp.getString(KEY, null);
        if (s == null) return out;
        try {
            return parseFolders(new JSONArray(s));
        } catch (Exception ignored) {
        }
        return out;
    }

    public static synchronized void save(Context c, List<Folder> folders) {
        JSONArray arr = new JSONArray();
        try {
            for (Folder f : folders) {
                arr.put(toJson(f));
            }
        } catch (Exception ignored) {
        }
        c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).commit();
    }

    private static JSONObject toJson(Folder f) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", f.id);
        o.put("name", f.name);
        o.put("silentOnly", f.silentOnly);
        o.put("transparency", Math.max(0, Math.min(100, f.transparency)));
        JSONArray p = new JSONArray();
        for (String pkg : f.pkgs) p.put(pkg);
        o.put("pkgs", p);
        return o;
    }

    private static List<Folder> parseFolders(JSONArray arr) throws Exception {
        List<Folder> out = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            Folder f = new Folder();
            String id = o.optString("id", "").trim();
            if (id.isEmpty() || seenIds.contains(id)) id = newId();
            seenIds.add(id);
            f.id = id;
            f.name = o.optString("name", "Folder").trim();
            if (f.name.isEmpty()) f.name = "Folder";
            f.silentOnly = o.optBoolean("silentOnly", false);
            f.transparency = Math.max(0, Math.min(100, o.optInt("transparency", 0)));
            JSONArray p = o.optJSONArray("pkgs");
            if (p != null) {
                for (int j = 0; j < p.length(); j++) {
                    String pkg = p.optString(j, "").trim();
                    if (!pkg.isEmpty() && !f.pkgs.contains(pkg)) f.pkgs.add(pkg);
                }
            }
            out.add(f);
        }
        return out;
    }

    /** Serialize this app's folders (order, app lists, silent flag, transparency) for a backup file. */
    public static synchronized String backupJson(Context c) {
        JSONObject root = new JSONObject();
        try {
            root.put("app", "Notifolders");
            root.put("format", BACKUP_FORMAT);
            root.put("exportedAt", System.currentTimeMillis());
            JSONArray arr = new JSONArray();
            for (Folder f : load(c)) arr.put(toJson(f));
            root.put("folders", arr);
        } catch (Exception ignored) {
        }
        return root.toString();
    }

    /**
     * Parse a backup produced by backupJson (or a legacy raw folder array).
     * Throws if the file is not a Notifolders backup.
     */
    public static List<Folder> parseBackup(String text) throws Exception {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty()) throw new Exception("Empty backup file");
        JSONArray arr;
        if (s.startsWith("[")) {
            arr = new JSONArray(s);
        } else {
            JSONObject root = new JSONObject(s);
            if (!root.has("folders")) throw new Exception("Missing folders in backup");
            arr = root.getJSONArray("folders");
        }
        return parseFolders(arr);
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
