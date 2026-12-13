package il.phonescan.app;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import com.google.ar.core.Frame;
import com.google.ar.core.Session;
import il.phonescan.core.PhoneScanSession;
import il.phonescan.core.SpaceMap;
import il.spacescan.core.RecordingNotice;
import java.io.File;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One scan from the scan screen's point of view: recorder (pose, depth, video, audio, photos), notes, and at the
 * end the saved scan folder: model.ply + summary.json for the app, bundle.sscan + files/ for the cloud.
 */
public final class ScanSession {
    private final Context ctx;
    private final PhoneRecorder rec;
    private final String depthName;
    private RecordingNotice notice;
    private boolean intrinsicsSet;
    private int notes;
    private final long startedMs = System.currentTimeMillis();

    public ScanSession(Context ctx, String depthName) throws IOException {
        this.ctx = ctx;
        this.depthName = depthName;
        rec = new PhoneRecorder(ctx, depthName);
    }

    public void start(Session session, long noticeShownNs, boolean othersPresent) {
        rec.start(session);
        notice = new RecordingNotice((noticeShownNs - SystemClock.elapsedRealtimeNanos()) / 1e9, "he-phone-2",
                othersPresent, othersPresent);
    }

    /** GL thread, every frame. */
    public void onFrame(Frame frame) {
        if (!intrinsicsSet) { rec.setVideoIntrinsics(frame); intrinsicsSet = true; }
        rec.onFrame(frame);
    }

    public double seconds() { return rec.seconds(); }

    public int photos() { return rec.keyframes.count(); }

    /** A note pinned at an AR hit point (world, y up). */
    public void addNote(long frameNs, double x, double y, double z, String text) {
        rec.scan.addNote("n" + (++notes), frameNs, x, y, z, text, "note", null);
    }

    /** Off the UI thread. Returns the scan folder. */
    public File finish(Session session, SpaceMap map) throws IOException, JSONException {
        double secs = seconds();
        PhoneScanSession.Result res = rec.stop(session, notice, true, true);
        File dir = rec.workDir;
        int voxels = map.writePly(new File(dir, ScanStore.MODEL));
        float[] e = map.extent();
        JSONObject s = new JSONObject()
                .put("started_ms", startedMs)
                .put("duration_s", Math.round(secs))
                .put("model_points", voxels)
                .put("extent_m", new JSONArray().put(e[0]).put(e[2]).put(e[1])) // width, depth, height
                .put("footprint_m2", Math.round(map.footprintM2() * 10) / 10.0)
                .put("photos", photos())
                .put("sweeps", res.getSweeps())
                .put("depth_points", res.getPoints())
                .put("notes", notes)
                .put("depth_source", depthName)
                .put("device", Build.MANUFACTURER + " " + Build.MODEL)
                .put("pending_bytes", res.getPendingBytes());
        ScanStore.writeJson(new File(dir, ScanStore.SUMMARY), s);
        return dir;
    }
}
