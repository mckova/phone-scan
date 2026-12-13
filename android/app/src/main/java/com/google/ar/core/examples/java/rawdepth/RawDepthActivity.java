/*
 * Copyright 2021 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Modified for phone-scan (2026): the sample's 60-frame point display is replaced by a persistent coloured
 * model of the whole space (il.phonescan.core.SpaceMap) over the camera image, with coverage, guidance and
 * finish-anytime. Session setup and the Raw Depth API use are the sample's.
 */

package com.google.ar.core.examples.java.rawdepth;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.Image;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import com.google.ar.core.ArCoreApk;
import com.google.ar.core.Camera;
import com.google.ar.core.CameraConfig;
import com.google.ar.core.CameraConfigFilter;
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Config;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import com.google.ar.core.HitResult;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingFailureReason;
import com.google.ar.core.TrackingState;
import com.google.ar.core.examples.java.common.helpers.DisplayRotationHelper;
import com.google.ar.core.examples.java.common.helpers.FullScreenHelper;
import com.google.ar.core.examples.java.common.helpers.TrackingStateHelper;
import com.google.ar.core.examples.java.common.rendering.BackgroundRenderer;
import com.google.ar.core.exceptions.CameraNotAvailableException;
import com.google.ar.core.exceptions.NotYetAvailableException;
import com.google.ar.core.exceptions.UnavailableApkTooOldException;
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException;
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException;
import com.google.ar.core.exceptions.UnavailableSdkTooOldException;
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException;
import il.phonescan.app.HudView;
import il.phonescan.app.ScanSession;
import il.phonescan.core.SpaceMap;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** The scan screen: one continuous scan of any space, indoors or outdoors. */
public class RawDepthActivity extends AppCompatActivity implements GLSurfaceView.Renderer {
  private static final String TAG = RawDepthActivity.class.getSimpleName();
  private static final float VOXEL = 0.02f;

  private GLSurfaceView surfaceView;
  private HudView hud;
  private TextView coverageText, hintText, statsText;
  private Button finishButton, noteButton, viewButton;

  private boolean installRequested;
  private Session session;
  private boolean usesDepthSensor;
  private DisplayRotationHelper displayRotationHelper;
  private final TrackingStateHelper trackingStateHelper = new TrackingStateHelper(this);
  private final Object frameInUseLock = new Object();

  private final BackgroundRenderer background = new BackgroundRenderer();
  private final il.phonescan.app.MapRenderer mapRenderer = new il.phonescan.app.MapRenderer();
  private volatile boolean surfaceFresh;
  private int viewportW = 1, viewportH = 1;

  // the model of the space; all map work runs on one worker so the camera view stays smooth
  private final SpaceMap map = new SpaceMap(VOXEL, 8f, 3_000_000);
  private final ExecutorService mapWorker = Executors.newSingleThreadExecutor(r -> new Thread(r, "space-map"));
  private final AtomicInteger mapBacklog = new AtomicInteger();
  private long mapDepthTs = -1;
  private volatile boolean anyDepth;

  private volatile ScanSession scan; // recorder + notes; null until the notice was accepted, and after finish
  private volatile boolean modelOnly;
  private volatile String pendingNote;
  private boolean noticeShown;

  // motion, for "slow down"
  private float[] lastT;
  private long lastNs;
  private float[] lastQ;
  private float speed, turn;
  private long lastHudMs, stationChangedMs;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    setContentView(R.layout.activity_main);
    surfaceView = findViewById(R.id.surfaceview);
    hud = findViewById(R.id.hud);
    coverageText = findViewById(R.id.coverage);
    hintText = findViewById(R.id.hint);
    statsText = findViewById(R.id.stats);
    finishButton = findViewById(R.id.finish_button);
    noteButton = findViewById(R.id.note_button);
    viewButton = findViewById(R.id.view_button);
    displayRotationHelper = new DisplayRotationHelper(this);

    surfaceView.setPreserveEGLContextOnPause(true);
    surfaceView.setEGLContextClientVersion(2);
    surfaceView.setEGLConfigChooser(8, 8, 8, 0, 16, 0);
    surfaceView.setRenderer(this);
    surfaceView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
    surfaceView.setWillNotDraw(false);

    finishButton.setOnClickListener(v -> finishScan());
    noteButton.setOnClickListener(v -> askNote());
    viewButton.setOnClickListener(v -> {
      modelOnly = !modelOnly;
      viewButton.setText(modelOnly ? R.string.view_camera : R.string.view_model);
    });
    finishButton.setEnabled(false);
    noteButton.setEnabled(false);

    ActivityCompat.requestPermissions(
        this, new String[] {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 7);
  }

  @Override
  protected void onDestroy() {
    mapWorker.shutdownNow();
    if (session != null) {
      session.close();
      session = null;
    }
    super.onDestroy();
  }

  private boolean has(String perm) {
    return ActivityCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED;
  }

  @Override
  protected void onResume() {
    super.onResume();
    if (!has(Manifest.permission.CAMERA) || !has(Manifest.permission.RECORD_AUDIO)) return; // asked in onCreate

    if (session == null) {
      String message = null;
      try {
        switch (ArCoreApk.getInstance().requestInstall(this, !installRequested)) {
          case INSTALL_REQUESTED:
            installRequested = true;
            return;
          case INSTALLED:
            break;
        }
        session = new Session(this);
        if (!session.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)) {
          message = "הטלפון הזה לא נותן עומק (Raw Depth). אי אפשר לבנות בו מודל תלת-ממד.";
          session.close();
          session = null;
        } else {
          chooseCamera(session);
        }
      } catch (UnavailableArcoreNotInstalledException | UnavailableUserDeclinedInstallationException e) {
        message = "צריך להתקין את Google Play Services for AR";
      } catch (UnavailableApkTooOldException e) {
        message = "צריך לעדכן את Google Play Services for AR";
      } catch (UnavailableSdkTooOldException e) {
        message = "צריך לעדכן את האפליקציה";
      } catch (UnavailableDeviceNotCompatibleException e) {
        message = "הטלפון הזה לא תומך במציאות רבודה (ARCore)";
      } catch (RuntimeException e) {
        message = "לא הצלחתי לפתוח את המצלמה: " + e.getMessage();
      }
      if (message != null) {
        fatal(message);
        return;
      }
    }

    try {
      synchronized (frameInUseLock) {
        Config config = session.getConfig();
        config.setDepthMode(Config.DepthMode.RAW_DEPTH_ONLY);
        config.setFocusMode(Config.FocusMode.AUTO);
        session.configure(config);
        session.resume();
      }
    } catch (CameraNotAvailableException e) {
      fatal("המצלמה תפוסה. סגרו אפליקציות אחרות ונסו שוב.");
      session = null;
      return;
    }
    surfaceView.onResume();
    displayRotationHelper.onResume();
    if (!noticeShown) {
      noticeShown = true;
      showNotice();
    }
  }

  /** Prefers a real depth sensor (ToF) when the phone has one, then the sharpest CPU image up to 1920 px. */
  private void chooseCamera(Session s) {
    CameraConfigFilter f = new CameraConfigFilter(s);
    f.setFacingDirection(CameraConfig.FacingDirection.BACK);
    List<CameraConfig> all = s.getSupportedCameraConfigs(f);
    CameraConfig best = null;
    long bestScore = -1;
    for (CameraConfig c : all) {
      int w = c.getImageSize().getWidth();
      if (w > 1920) continue;
      long score = (c.getDepthSensorUsage() == CameraConfig.DepthSensorUsage.REQUIRE_AND_USE ? 1L << 40 : 0)
          + (long) w * c.getImageSize().getHeight();
      if (score > bestScore) { bestScore = score; best = c; }
    }
    if (best != null) {
      s.setCameraConfig(best);
      usesDepthSensor = best.getDepthSensorUsage() == CameraConfig.DepthSensorUsage.REQUIRE_AND_USE;
    }
  }

  private void fatal(String message) {
    new AlertDialog.Builder(this).setMessage(message).setCancelable(false)
        .setPositiveButton("חזרה", (d, w) -> finish()).show();
  }

  /** CADABRA v6: people present must know the scan records. One short question, then the scan starts. */
  private void showNotice() {
    long shownAt = SystemClock.elapsedRealtimeNanos();
    new AlertDialog.Builder(this)
        .setTitle("הסריקה מקליטה וידאו וקול")
        .setMessage("יש עוד אנשים במקום?")
        .setCancelable(false)
        .setPositiveButton("רק אני", (d, w) -> startScan(shownAt, false))
        .setNeutralButton("יש, והם יודעים", (d, w) -> startScan(shownAt, true))
        .setNegativeButton("ביטול", (d, w) -> finish())
        .show();
  }

  private void startScan(long shownAtNs, boolean othersPresent) {
    if (session == null) return;
    try {
      ScanSession s = new ScanSession(this, usesDepthSensor ? "ARCore raw depth (ToF sensor)" : "ARCore raw depth (motion)");
      s.start(session, shownAtNs, othersPresent);
      scan = s;
      finishButton.setEnabled(true);
      noteButton.setEnabled(true);
    } catch (Exception e) {
      fatal("לא הצלחתי להתחיל: " + e.getMessage());
    }
  }

  @Override
  public void onPause() {
    super.onPause();
    if (session != null) {
      displayRotationHelper.onPause();
      surfaceView.onPause();
      session.pause();
    }
  }

  @Override
  public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(requestCode, permissions, results);
    if (!has(Manifest.permission.CAMERA) || !has(Manifest.permission.RECORD_AUDIO)) {
      fatal("כדי לסרוק צריך הרשאה למצלמה ולמיקרופון.");
    }
  }

  @Override
  public void onWindowFocusChanged(boolean hasFocus) {
    super.onWindowFocusChanged(hasFocus);
    FullScreenHelper.setFullScreenOnWindowFocusChanged(this, hasFocus);
  }

  @Override
  public void onSurfaceCreated(GL10 gl, EGLConfig config) {
    GLES20.glClearColor(0.07f, 0.08f, 0.1f, 1.0f);
    try {
      background.createOnGlThread(this);
    } catch (IOException e) {
      Log.e(TAG, "Failed to read an asset file", e);
    }
    mapRenderer.create();
    surfaceFresh = true;
  }

  @Override
  public void onSurfaceChanged(GL10 gl, int width, int height) {
    displayRotationHelper.onSurfaceChanged(width, height);
    GLES20.glViewport(0, 0, width, height);
    viewportW = width;
    viewportH = height;
  }

  @Override
  public void onDrawFrame(GL10 gl) {
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
    if (session == null) return;
    synchronized (frameInUseLock) {
      displayRotationHelper.updateSessionIfNeeded(session);
      try {
        session.setCameraTextureName(background.getTextureId());
        Frame frame = session.update();
        Camera camera = frame.getCamera();
        trackingStateHelper.updateKeepScreenOnFlag(camera.getTrackingState());

        if (surfaceFresh) { // new GL context: re-upload the whole model
          surfaceFresh = false;
          map.drainNew();
          mapRenderer.append(map.all());
        }
        mapRenderer.append(map.drainNew());

        if (!modelOnly) background.draw(frame);

        boolean tracking = camera.getTrackingState() == TrackingState.TRACKING;
        ScanSession s = scan;
        if (s != null) s.onFrame(frame);
        if (tracking) {
          Pose pose = camera.getPose();
          trackMotion(pose, frame.getTimestamp());
          if (s != null) feedMap(frame, camera, pose);
          if (s != null) pinPendingNote(frame, s);
        }

        float[] proj = new float[16], view = new float[16], mvp = new float[16];
        if (modelOnly && tracking) {
          Pose p = camera.getPose();
          float[] z = p.getZAxis();
          float fx = -z[0], fz = -z[2], fl = (float) Math.hypot(fx, fz);
          if (fl < 1e-3f) { fx = 1; fz = 0; fl = 1; }
          fx /= fl; fz /= fl;
          Matrix.setLookAtM(view, 0, p.tx() - 3f * fx, p.ty() + 2.5f, p.tz() - 3f * fz,
              p.tx() + fx, p.ty() - 0.5f, p.tz() + fz, 0, 1, 0);
          Matrix.perspectiveM(proj, 0, 60f, (float) viewportW / viewportH, 0.1f, 200f);
        } else {
          camera.getProjectionMatrix(proj, 0, 0.05f, 200f);
          camera.getViewMatrix(view, 0);
        }
        Matrix.multiplyMM(mvp, 0, proj, 0, view, 0);
        float sizePx = VOXEL * 1.4f * proj[5] * viewportH / 2f;
        mapRenderer.draw(mvp, sizePx, modelOnly ? 0f : 0.35f);

        updateHud(camera, tracking);
      } catch (Throwable t) {
        Log.e(TAG, "Exception on the OpenGL thread", t);
      }
    }
  }

  private void trackMotion(Pose p, long ns) {
    float[] t = p.getTranslation(), q = p.getRotationQuaternion();
    if (lastT != null && ns > lastNs) {
      float dt = (ns - lastNs) / 1e9f;
      float dx = t[0] - lastT[0], dy = t[1] - lastT[1], dz = t[2] - lastT[2];
      float v = (float) Math.sqrt(dx * dx + dy * dy + dz * dz) / dt;
      float d = Math.abs(q[0] * lastQ[0] + q[1] * lastQ[1] + q[2] * lastQ[2] + q[3] * lastQ[3]);
      float w = (float) Math.toDegrees(2 * Math.acos(Math.min(1f, d))) / dt;
      speed = 0.9f * speed + 0.1f * v;
      turn = 0.9f * turn + 0.1f * w;
    }
    lastT = t; lastQ = q; lastNs = ns;
    float x = t[0], y = t[1], z = t[2];
    mapWorker.execute(() -> { if (map.setPhone(x, y, z)) stationChangedMs = SystemClock.uptimeMillis(); });
  }

  /** Every new raw depth frame -> coloured world points -> the model (on the worker). */
  private void feedMap(Frame frame, Camera cam, Pose pose) {
    if (mapBacklog.get() > 2) return; // the worker is behind; the next frame covers the same view
    try (Image depth = frame.acquireRawDepthImage16Bits()) {
      if (depth.getTimestamp() == mapDepthTs) return; // the sample compared these the wrong way round
      mapDepthTs = depth.getTimestamp();
      try (Image conf = frame.acquireRawDepthConfidenceImage(); Image color = frame.acquireCameraImage()) {
        float[] pts = depthToWorld(frame, cam, pose, depth, conf, color);
        if (pts.length == 0) return;
        anyDepth = true;
        mapBacklog.incrementAndGet();
        mapWorker.execute(() -> {
          try { map.addBatch(pts, pts.length / 6); } finally { mapBacklog.decrementAndGet(); }
        });
      }
    } catch (NotYetAvailableException e) {
      // depth starts after the phone has moved a little
    }
  }

  private static float[] depthToWorld(Frame frame, Camera cam, Pose pose, Image depth, Image conf, Image color) {
    int dw = depth.getWidth(), dh = depth.getHeight();
    CameraIntrinsics ci = cam.getTextureIntrinsics();
    int[] dim = ci.getImageDimensions();
    float fx = ci.getFocalLength()[0] * dw / dim[0], fy = ci.getFocalLength()[1] * dh / dim[1];
    float cx = ci.getPrincipalPoint()[0] * dw / dim[0], cy = ci.getPrincipalPoint()[1] * dh / dim[1];
    Image.Plane dp = depth.getPlanes()[0], cp = conf.getPlanes()[0];
    ShortBuffer db = dp.getBuffer().order(ByteOrder.nativeOrder()).asShortBuffer();
    int dRow = dp.getRowStride() / 2;
    ByteBuffer cb = cp.getBuffer();

    // the CPU colour image region that matches the depth image (same as the sample)
    FloatBuffer tex = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    tex.put(new float[] {0f, 0f, 0f, 1f, 1f, 0f, 1f, 1f}).position(0);
    FloatBuffer img = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, tex, Coordinates2d.IMAGE_PIXELS, img);
    int colorMinY = Math.round(img.get(1)), colorMaxY = Math.round(img.get(3));
    int cw = color.getWidth(), chh = colorMaxY - colorMinY;
    Image.Plane py = color.getPlanes()[0], pu = color.getPlanes()[1], pv = color.getPlanes()[2];
    ByteBuffer by = py.getBuffer(), bu = pu.getBuffer(), bv = pv.getBuffer();
    int ys = py.getRowStride(), ypx = py.getPixelStride(), us = pu.getRowStride(), upx = pu.getPixelStride();
    int vs = pv.getRowStride(), vpx = pv.getPixelStride();

    float[] m = new float[16];
    pose.toMatrix(m, 0);
    int step = Math.max(1, (int) Math.ceil(Math.sqrt(dw * dh / 40000.0)));
    float[] out = new float[(dw / step + 1) * (dh / step + 1) * 6];
    int n = 0;
    for (int y = 0; y < dh; y += step) {
      for (int x = 0; x < dw; x += step) {
        int mm = db.get(y * dRow + x) & 0xffff;
        if (mm < 200 || mm > 6000) continue; // 0 = no estimate; keep 0.2-6 m
        int c = cb.get(y * cp.getRowStride() + x * cp.getPixelStride()) & 0xff;
        if (c < 100) continue; // low confidence = noise that would blur the model
        float d = mm / 1000f;
        float px = d * (x - cx) / fx, pyy = d * (cy - y) / fy, pz = -d;
        int colX = Math.min(cw - 1, x * cw / dw), colY = Math.min(color.getHeight() - 1, colorMinY + y * chh / dh);
        int Y = by.get(colY * ys + colX * ypx) & 0xff;
        int U = bu.get((colY / 2) * us + (colX / 2) * upx) & 0xff;
        int V = bv.get((colY / 2) * vs + (colX / 2) * vpx) & 0xff;
        float yf = Y / 255f, uf = U * 0.872f / 255f - 0.436f, vf = V * 1.230f / 255f - 0.615f;
        out[n++] = m[0] * px + m[4] * pyy + m[8] * pz + m[12];
        out[n++] = m[1] * px + m[5] * pyy + m[9] * pz + m[13];
        out[n++] = m[2] * px + m[6] * pyy + m[10] * pz + m[14];
        out[n++] = clamp(yf + 1.13983f * vf);
        out[n++] = clamp(yf - 0.39465f * uf - 0.58060f * vf);
        out[n++] = clamp(yf + 2.03211f * uf);
      }
    }
    return java.util.Arrays.copyOf(out, n);
  }

  private static float clamp(float v) { return Math.max(0f, Math.min(1f, v)); }

  private void updateHud(Camera cam, boolean tracking) {
    long now = SystemClock.uptimeMillis();
    if (now - lastHudMs < 250) return;
    lastHudMs = now;
    ScanSession s = scan;
    final String hint;
    if (!tracking) {
      hint = trackingHint(cam.getTrackingFailureReason());
      runOnUiThread(() -> hintText.setText(hint));
      return;
    }
    Pose p = cam.getPose();
    float[] z = p.getZAxis();
    float yaw = (float) Math.atan2(-z[2], -z[0]);
    float px = p.tx(), pz = p.tz();
    float spd = speed, trn = turn;
    double secs = s == null ? 0 : s.seconds();
    int photos = s == null ? 0 : s.photos();
    mapWorker.execute(() -> {
      int cov = map.coveragePct();
      Double gap = map.gapBearing();
      float arrow = Float.NaN;
      if (gap != null) {
        double d = Math.toDegrees(gap - yaw);
        while (d > 180) d -= 360;
        while (d < -180) d += 360;
        arrow = (float) d;
      }
      String h;
      if (s == null) h = getString(R.string.hint_start);
      else if (secs < 10) h = String.format(Locale.ROOT, "רגע של שקט: מודדים רעש רקע עוד %d שניות. אפשר כבר לסובב את הטלפון לאט.", (int) Math.ceil(10 - secs));
      else if (spd > 0.7f || trn > 70f) h = "לאט יותר, כדי שהמודל והתמונות יהיו חדים";
      else if (!anyDepth) h = "זזים מעט הצידה עם הטלפון, כדי שהעומק יתחיל";
      else if (map.getFull()) h = "המודל מלא. כדאי לסיים כאן ולהתחיל סריקה חדשה לחלק הבא";
      else if (SystemClock.uptimeMillis() - stationChangedMs < 2500 && stationChangedMs > 0) h = "מקום חדש: מסובבים את הטלפון סביב";
      else if (cov >= 90) h = "סביב המקום הזה הכול נסרק. ממשיכים ללכת לחלק הבא, או לוחצים סיום";
      else if (gap != null && Math.abs(arrow) > 25) h = "מסובבים לכיוון החץ: שם עוד לא נסרק";
      else h = "ממשיכים לאט. מכוונים גם לרצפה ולמה שרחוק";
      int pts = map.getSize();
      float[] ext = map.extent();
      String stats = String.format(Locale.ROOT, "%s נקודות · %.1f × %.1f × %.1f מ׳ · %d תמונות · %d:%02d%s",
          pts >= 1_000_000 ? String.format(Locale.ROOT, "%.1fM", pts / 1e6) : String.format(Locale.ROOT, "%dK", pts / 1000),
          ext[0], ext[2], ext[1], photos, (int) secs / 60, (int) secs % 60, usesDepthSensor ? " · חיישן עומק" : "");
      hud.update(map.cellCentres(), map.levelBins(), px, pz, yaw, (s == null || cov >= 90) ? Float.NaN : arrow);
      runOnUiThread(() -> {
        coverageText.setText(cov + "% סביבך");
        hintText.setText(h);
        statsText.setText(stats);
      });
    });
  }

  private static String trackingHint(TrackingFailureReason r) {
    switch (r) {
      case INSUFFICIENT_LIGHT: return "חשוך מדי. מדליקים אור או יוצאים לאזור מואר";
      case EXCESSIVE_MOTION: return "לאט יותר";
      case INSUFFICIENT_FEATURES: return "מכוונים למקום עם יותר פרטים (לא לקיר חלק)";
      case CAMERA_UNAVAILABLE: return "המצלמה לא זמינה";
      default: return "מזיזים את הטלפון לאט כדי שיתמצא במרחב";
    }
  }

  private void askNote() {
    EditText t = new EditText(this);
    t.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
    t.setHint("מה רואים כאן? (ליקוי, חומר, הערה)");
    new AlertDialog.Builder(this).setTitle("הערה במקום שבמרכז המסך").setView(t)
        .setPositiveButton("שמירה", (d, w) -> pendingNote = t.getText().toString())
        .setNegativeButton("ביטול", null).show();
  }

  private void pinPendingNote(Frame frame, ScanSession s) {
    String text = pendingNote;
    if (text == null) return;
    pendingNote = null;
    List<HitResult> hits = frame.hitTest(viewportW / 2f, viewportH / 2f);
    if (!hits.isEmpty()) {
      Pose p = hits.get(0).getHitPose();
      s.addNote(frame.getTimestamp(), p.tx(), p.ty(), p.tz(), text);
      runOnUiThread(() -> Toast.makeText(this, "ההערה נשמרה במקום", Toast.LENGTH_SHORT).show());
    } else {
      runOnUiThread(() -> Toast.makeText(this, "לא נמצא משטח במרכז המסך. מכוונים למשטח ומנסים שוב", Toast.LENGTH_LONG).show());
    }
  }

  private void finishScan() {
    ScanSession s = scan;
    if (s == null) return;
    scan = null;
    finishButton.setEnabled(false);
    noteButton.setEnabled(false);
    AlertDialog wait = new AlertDialog.Builder(this).setMessage("שומרת את הסריקה ואת המודל…").setCancelable(false).show();
    Session sess = session;
    new Thread(() -> {
      String err = null;
      java.io.File dir = null;
      try {
        // let the worker add the last depth frames first
        mapWorker.submit(() -> { }).get();
        dir = s.finish(sess, map);
      } catch (Exception e) {
        err = e.getMessage();
      }
      java.io.File d = dir;
      String e = err;
      runOnUiThread(() -> {
        wait.dismiss();
        if (d != null) {
          startActivity(new Intent(this, il.phonescan.app.SummaryActivity.class).putExtra("dir", d.getAbsolutePath()));
          finish();
        } else {
          fatal("השמירה נכשלה: " + e);
        }
      });
    }, "scan-finish").start();
  }
}
