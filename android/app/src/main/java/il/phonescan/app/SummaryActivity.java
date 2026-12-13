package il.phonescan.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import il.phonescan.core.SpaceMap;
import java.io.File;
import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * After a scan (or when a scan is opened from the home screen): the coloured 3D model, rotate with one finger,
 * zoom with two, plus the numbers. The model file can be sent to a computer (PLY opens in MeshLab, Blender,
 * CloudCompare). Uploads to the cloud run in the background only when a server is set in settings.
 */
public final class SummaryActivity extends AppCompatActivity {
    private File dir;
    private GLSurfaceView gl;
    private final Viewer viewer = new Viewer();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dir = new File(getIntent().getStringExtra("dir"));
        float dp = getResources().getDisplayMetrics().density;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundColor(Color.rgb(18, 20, 24));

        TextView title = new TextView(this);
        title.setText("המודל התלת-ממדי");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        title.setPadding((int) (18 * dp), (int) (30 * dp), (int) (18 * dp), (int) (4 * dp));
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("אצבע אחת מסובבת, שתי אצבעות מגדילות");
        hint.setTextColor(Color.argb(170, 255, 255, 255));
        hint.setPadding((int) (18 * dp), 0, (int) (18 * dp), (int) (6 * dp));
        root.addView(hint);

        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setEGLConfigChooser(8, 8, 8, 0, 16, 0);
        gl.setRenderer(viewer);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        ScaleGestureDetector pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) { viewer.zoom(d.getScaleFactor()); return true; }
        });
        float[] last = new float[2];
        gl.setOnTouchListener((v, e) -> {
            pinch.onTouchEvent(e);
            if (e.getPointerCount() == 1) {
                if (e.getActionMasked() == MotionEvent.ACTION_MOVE) viewer.rotate(e.getX() - last[0], e.getY() - last[1]);
                last[0] = e.getX(); last[1] = e.getY();
            } else { last[0] = e.getX(); last[1] = e.getY(); }
            return true;
        });
        root.addView(gl, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView stats = new TextView(this);
        stats.setTextColor(Color.WHITE);
        stats.setTextSize(15);
        stats.setPadding((int) (18 * dp), (int) (10 * dp), (int) (18 * dp), (int) (6 * dp));
        stats.setText(statsText());
        root.addView(stats);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        buttons.setPadding((int) (12 * dp), (int) (6 * dp), (int) (12 * dp), (int) (22 * dp));
        Button share = new Button(this);
        share.setText("שליחת קובץ המודל");
        share.setOnClickListener(v -> shareModel());
        Button home = new Button(this);
        home.setText("למסך הבית");
        home.setOnClickListener(v -> goHome());
        buttons.addView(share, new LinearLayout.LayoutParams(0, (int) (56 * dp), 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, (int) (56 * dp), 1f);
        lp.setMarginStart((int) (10 * dp));
        buttons.addView(home, lp);
        root.addView(buttons);
        setContentView(root);

        File ply = new File(dir, ScanStore.MODEL);
        new Thread(() -> {
            try { viewer.setPoints(SpaceMap.Companion.readPly(ply)); }
            catch (Exception e) { runOnUiThread(() -> Toast.makeText(this, "לא הצלחתי לפתוח את המודל", Toast.LENGTH_LONG).show()); }
        }, "load-model").start();
        if (ScanStore.hasServer(this)) new Thread(() -> ScanStore.uploadPending(getApplicationContext()), "upload").start();
    }

    private String statsText() {
        try {
            JSONObject s = ScanStore.readJson(new File(dir, ScanStore.SUMMARY));
            JSONArray e = s.getJSONArray("extent_m");
            long secs = s.optLong("duration_s");
            String when = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(s.optLong("started_ms")));
            String state = new File(dir, "uploaded").exists() ? "הועלתה לענן"
                    : ScanStore.hasServer(this) ? "מעלה ברקע כשיש אינטרנט" : "שמורה בטלפון";
            return String.format(Locale.ROOT,
                    "%s · %d:%02d דקות\nגודל: %.1f × %.1f מ׳, גובה %.1f מ׳ · שטח מכוסה %.1f מ״ר\n%,d נקודות במודל · %d תמונות חדות · %d מדידות קול\n%s · %s",
                    when, secs / 60, secs % 60, e.getDouble(0), e.getDouble(1), e.getDouble(2), s.optDouble("footprint_m2"),
                    s.optInt("model_points"), s.optInt("photos"), s.optInt("sweeps"), s.optString("depth_source"), state);
        } catch (Exception e) {
            return "";
        }
    }

    private void shareModel() {
        File ply = new File(dir, ScanStore.MODEL);
        Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", ply);
        Intent send = new Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, "מודל תלת-ממד (PLY)")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, "שליחת המודל"));
    }

    private void goHome() {
        startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }

    @Override public void onBackPressed() { goHome(); }
    @Override protected void onResume() { super.onResume(); gl.onResume(); }
    @Override protected void onPause() { super.onPause(); gl.onPause(); }

    /** Orbit viewer around the model's centre (model is z up, as in the PLY). */
    static final class Viewer implements GLSurfaceView.Renderer {
        private final MapRenderer r = new MapRenderer();
        private volatile float[] pending;
        private float[] centre = {0, 0, 0};
        private float radius = 5f;
        private volatile float az = -60f, el = 35f, dist = 1f;
        private int w = 1, h = 1;

        void setPoints(float[] p) {
            int n = p.length / 6;
            if (n == 0) return;
            float[] lo = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE}, hi = {-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
            for (int i = 0; i < n; i++) for (int k = 0; k < 3; k++) {
                float v = p[i * 6 + k];
                if (v < lo[k]) lo[k] = v;
                if (v > hi[k]) hi[k] = v;
            }
            centre = new float[] {(lo[0] + hi[0]) / 2, (lo[1] + hi[1]) / 2, (lo[2] + hi[2]) / 2};
            radius = Math.max(1f, (float) Math.sqrt(sq(hi[0] - lo[0]) + sq(hi[1] - lo[1]) + sq(hi[2] - lo[2])) * 0.75f);
            pending = p;
        }

        private static float sq(float v) { return v * v; }

        void rotate(float dx, float dy) {
            az -= dx * 0.3f;
            el = Math.max(-10f, Math.min(89f, el + dy * 0.3f));
        }

        void zoom(float f) { dist = Math.max(0.08f, Math.min(4f, dist / f)); }

        @Override public void onSurfaceCreated(GL10 g, EGLConfig c) {
            GLES20.glClearColor(0.07f, 0.08f, 0.1f, 1f);
            r.create();
            if (pending == null && lastPoints != null) pending = lastPoints;
        }

        private float[] lastPoints;

        @Override public void onSurfaceChanged(GL10 g, int width, int height) {
            w = width; h = height;
            GLES20.glViewport(0, 0, w, h);
        }

        @Override public void onDrawFrame(GL10 g) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] p = pending;
            if (p != null) { pending = null; lastPoints = p; r.append(p); }
            double a = Math.toRadians(az), e = Math.toRadians(el);
            float d = radius * 1.6f * dist;
            float ex = centre[0] + (float) (d * Math.cos(e) * Math.cos(a));
            float ey = centre[1] + (float) (d * Math.cos(e) * Math.sin(a));
            float ez = centre[2] + (float) (d * Math.sin(e));
            float[] view = new float[16], proj = new float[16], mvp = new float[16];
            Matrix.setLookAtM(view, 0, ex, ey, ez, centre[0], centre[1], centre[2], 0, 0, 1);
            Matrix.perspectiveM(proj, 0, 55f, (float) w / h, 0.05f, 500f);
            Matrix.multiplyMM(mvp, 0, proj, 0, view, 0);
            r.draw(mvp, 0.02f * 1.5f * proj[5] * h / 2f, 0f);
        }
    }
}
