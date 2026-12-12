package il.phonescan.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;
import androidx.core.app.ActivityCompat;
import com.google.ar.core.Frame;
import com.google.ar.core.HitResult;
import com.google.ar.core.Session;
import com.google.ar.core.examples.java.rawdepth.R;
import il.phonescan.core.PhoneScanSession;
import il.spacescan.core.RecordingNotice;
import il.spacescan.core.RelayUploader;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.function.Supplier;

/**
 * The scan screen's controls: recording notice -> start, pin a note where the phone points, stop -> bundle ->
 * upload. Kept apart from the ARCore sample activity so the sample stays close to upstream.
 */
public final class ScanUi {
    private final Activity act;
    private final Button record;
    private final Button note;
    private final Supplier<Session> session;
    private volatile PhoneRecorder recorder;
    private volatile boolean starting;
    private volatile String pendingNote; // set on the UI thread, pinned on the GL thread
    private boolean intrinsicsSet;
    private int noteCount;
    private RecordingNotice notice;

    public ScanUi(Activity act, Button record, Button note, Supplier<Session> session) {
        this.act = act; this.record = record; this.note = note; this.session = session;
        record.setOnClickListener(v -> { if (recorder == null) askNoticeThenStart(); else stop(); });
        note.setOnClickListener(v -> askNote());
    }

    /** GL thread, every frame. */
    public void onFrame(Frame frame) {
        PhoneRecorder r = recorder;
        if (r == null) return;
        if (!intrinsicsSet) { r.setVideoIntrinsics(frame); intrinsicsSet = true; }
        r.onFrame(frame);
        String text = pendingNote;
        if (text != null) {
            pendingNote = null;
            List<HitResult> hits = frame.hitTest(act.getWindow().getDecorView().getWidth() / 2f,
                    act.getWindow().getDecorView().getHeight() / 2f);
            if (!hits.isEmpty()) {
                com.google.ar.core.Pose p = hits.get(0).getHitPose();
                r.scan.addNote("n" + (++noteCount), frame.getTimestamp(), p.tx(), p.ty(), p.tz(), text, "note", null);
                act.runOnUiThread(() -> Toast.makeText(act, "ההערה נשמרה במקום שהטלפון מכוון אליו", Toast.LENGTH_SHORT).show());
            } else {
                act.runOnUiThread(() -> Toast.makeText(act, "לא נמצא משטח במרכז המסך. כוונו לקיר ונסו שוב", Toast.LENGTH_LONG).show());
            }
        }
    }

    private void askNoticeThenStart() {
        if (ActivityCompat.checkSelfPermission(act, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(act, new String[] {Manifest.permission.RECORD_AUDIO}, 7);
            return;
        }
        long shownAt = SystemClock.elapsedRealtimeNanos();
        new AlertDialog.Builder(act)
                .setTitle("הסריקה מקליטה")
                .setMessage("הטלפון יקליט וידאו וקול, וישמיע צפצופים קצרים כל 2 שניות. יש במקום אנשים נוספים?")
                .setPositiveButton("אין אחרים", (d, w) -> start(shownAt, false))
                .setNeutralButton("יש, והם יודעים", (d, w) -> start(shownAt, true))
                .setNegativeButton("ביטול", null)
                .show();
    }

    private void start(long shownAtNs, boolean othersPresent) {
        Session s = session.get();
        if (s == null || starting) return;
        starting = true;
        try {
            PhoneRecorder r = new PhoneRecorder(act);
            r.start(s);
            notice = new RecordingNotice((shownAtNs - SystemClock.elapsedRealtimeNanos()) / 1e9, "he-phone-1", othersPresent, othersPresent);
            recorder = r;
            record.setText(R.string.stop_scan);
            note.setEnabled(true);
            Toast.makeText(act, "10 שניות ראשונות: לעמוד בשקט (רעש רקע). אחר כך ללכת לאט בכל החדרים", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(act, "לא הצלחתי להתחיל: " + e.getMessage(), Toast.LENGTH_LONG).show();
        } finally {
            starting = false;
        }
    }

    private void askNote() {
        EditText t = new EditText(act);
        t.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        t.setHint("מה רואים כאן? (ליקוי, חומר, הערה)");
        new AlertDialog.Builder(act).setTitle("הערה במקום שהטלפון מכוון אליו").setView(t)
                .setPositiveButton("שמירה", (d, w) -> pendingNote = t.getText().toString())
                .setNegativeButton("ביטול", null).show();
    }

    private void stop() {
        PhoneRecorder r = recorder;
        recorder = null;
        record.setEnabled(false);
        note.setEnabled(false);
        Session s = session.get();
        new Thread(() -> {
            String msg;
            try {
                PhoneScanSession.Result res = r.stop(s, notice, true, true);
                msg = upload(res, r);
            } catch (Exception e) {
                msg = "הסריקה נשמרה בטלפון, ההעלאה נכשלה: " + e.getMessage();
            }
            String m = msg;
            act.runOnUiThread(() -> {
                record.setEnabled(true);
                record.setText(R.string.start_scan);
                new AlertDialog.Builder(act).setTitle("סיום סריקה").setMessage(m).setPositiveButton("אישור", null).show();
            });
        }, "scan-finish").start();
    }

    private String upload(PhoneScanSession.Result res, PhoneRecorder r) throws Exception {
        SharedPreferences p = act.getSharedPreferences("cloud", Activity.MODE_PRIVATE);
        String url = p.getString("url", null), token = p.getString("token", null);
        String head = res.getSweeps() + " סוויפים, " + res.getPoints() + " נקודות עומק.\n";
        if (url == null || token == null) {
            act.runOnUiThread(this::askServer);
            return head + "הסריקה נשמרה בטלפון ותעלה בסיום הסריקה הבאה, אחרי שמגדירים שרת.";
        }
        return head + uploadAll(new CloudClient(url, token), r.workDir.getParentFile());
    }

    /** Every scan still on the phone (this one and any earlier one that did not finish uploading). A scan folder is
     *  removed only when the cloud has the bundle and has verified every heavy file. */
    private static String uploadAll(CloudClient c, File scansDir) {
        int done = 0, waiting = 0;
        File[] dirs = scansDir.listFiles(File::isDirectory);
        for (File d : dirs == null ? new File[0] : dirs) {
            File bundle = new File(d, "bundle.sscan"), idFile = new File(d, "cloud_id");
            if (!bundle.exists()) continue; // still recording, or broken
            try {
                String id;
                if (idFile.exists()) id = new String(Files.readAllBytes(idFile.toPath()), StandardCharsets.UTF_8).trim();
                else { id = c.postBundle(bundle); Files.write(idFile.toPath(), id.getBytes(StandardCharsets.UTF_8)); }
                RelayUploader.Result u = c.uploadFiles(id, new File(d, "files"));
                if (u.getRemaining().isEmpty()) { deleteTree(d); done++; } else waiting++;
            } catch (Exception e) {
                waiting++;
            }
        }
        return "הועלו במלואן: " + done + (waiting > 0 ? ". ממתינות בטלפון: " + waiting + " (ינסו שוב בסיום הסריקה הבאה)" : "");
    }

    private static void deleteTree(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File x : k) deleteTree(x);
        f.delete();
    }

    private void askServer() {
        LinearLayout l = new LinearLayout(act);
        l.setOrientation(LinearLayout.VERTICAL);
        EditText url = new EditText(act); url.setHint("https://... כתובת השרת");
        EditText tok = new EditText(act); tok.setHint("טוקן"); tok.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        l.addView(url); l.addView(tok);
        new AlertDialog.Builder(act).setTitle("חיבור לשרת").setView(l)
                .setPositiveButton("שמירה", (d, w) -> act.getSharedPreferences("cloud", Activity.MODE_PRIVATE).edit()
                        .putString("url", url.getText().toString().trim()).putString("token", tok.getText().toString().trim()).apply())
                .setNegativeButton("אחר כך", null).show();
    }
}
