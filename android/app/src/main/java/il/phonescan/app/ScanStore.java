package il.phonescan.app;

import android.content.Context;
import android.content.SharedPreferences;
import il.spacescan.core.RelayUploader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The scans kept on the phone: one folder per scan under files/scans/ holding
 * model.ply (the 3D model, kept for the viewer), summary.json (what the home screen shows),
 * bundle.sscan + files/ (raw data, deleted once the cloud has verified every file).
 * A server is optional: without one, scans just stay on the phone and can be shared as a file.
 */
final class ScanStore {
    static final String MODEL = "model.ply";
    static final String SUMMARY = "summary.json";

    static File root(Context c) { return new File(c.getFilesDir(), "scans"); }

    static final class Item {
        final File dir;
        final JSONObject summary;
        Item(File dir, JSONObject summary) { this.dir = dir; this.summary = summary; }
        long started() { return summary.optLong("started_ms", dir.lastModified()); }
        boolean uploaded() { return new File(dir, "uploaded").exists(); }
        boolean waiting() { return new File(dir, "bundle.sscan").exists(); }
    }

    /** Finished scans, newest first. */
    static List<Item> list(Context c) {
        List<Item> out = new ArrayList<>();
        File[] dirs = root(c).listFiles(File::isDirectory);
        if (dirs == null) return out;
        for (File d : dirs) {
            File s = new File(d, SUMMARY);
            if (!s.exists()) continue; // still recording, or broken
            try { out.add(new Item(d, readJson(s))); } catch (IOException | JSONException ignored) { }
        }
        out.sort((a, b) -> Long.compare(b.started(), a.started()));
        return out;
    }

    static JSONObject readJson(File f) throws IOException, JSONException {
        return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
    }

    static void writeJson(File f, JSONObject o) throws IOException {
        Files.write(f.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
    }

    // ---- optional server (hidden in settings; the app never asks for it) ----

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("cloud", Context.MODE_PRIVATE); }

    static boolean hasServer(Context c) {
        SharedPreferences p = prefs(c);
        return p.getString("url", null) != null && p.getString("token", null) != null;
    }

    /**
     * Uploads every scan still waiting. A scan's raw data is removed only when the cloud has the bundle and has
     * verified each heavy file; the model and summary stay for the home screen. Off the UI thread. Returns the
     * number of scans still waiting.
     */
    static synchronized int uploadPending(Context c) {
        if (!hasServer(c)) return -1;
        SharedPreferences p = prefs(c);
        CloudClient cloud = new CloudClient(p.getString("url", ""), p.getString("token", ""));
        int waiting = 0;
        for (Item it : list(c)) {
            if (!it.waiting()) continue;
            File d = it.dir, bundle = new File(d, "bundle.sscan"), idFile = new File(d, "cloud_id");
            try {
                String id;
                if (idFile.exists()) id = new String(Files.readAllBytes(idFile.toPath()), StandardCharsets.UTF_8).trim();
                else { id = cloud.postBundle(bundle); Files.write(idFile.toPath(), id.getBytes(StandardCharsets.UTF_8)); }
                RelayUploader.Result u = cloud.uploadFiles(id, new File(d, "files"));
                if (u.getRemaining().isEmpty()) {
                    deleteTree(new File(d, "files"));
                    bundle.delete();
                    new File(d, "uploaded").createNewFile();
                } else waiting++;
            } catch (Exception e) {
                waiting++;
            }
        }
        return waiting;
    }

    static void deleteTree(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File x : k) deleteTree(x);
        f.delete();
    }

    static long sizeOf(File f) {
        if (f.isFile()) return f.length();
        File[] k = f.listFiles();
        return k == null ? 0 : Arrays.stream(k).mapToLong(ScanStore::sizeOf).sum();
    }
}
