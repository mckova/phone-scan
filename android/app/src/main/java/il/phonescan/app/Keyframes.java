package il.phonescan.app;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import com.google.ar.core.Camera;
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Frame;
import com.google.ar.core.Pose;
import com.google.ar.core.TrackingState;
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

/**
 * Sharp still photos with their exact camera pose, intrinsics and the raw depth of the same moment: the input
 * for a photo-real 1:1 model in the cloud (textured mesh / splats). One is taken whenever the phone has moved
 * 15 cm or turned 12 degrees since the last one (and at most every 0.4 s), and only while it moves slowly
 * (no motion blur). Written to media/keyframes/: kf_NNNNN.jpg, kf_NNNNN_depth.u16 (+ _conf.u8), keyframes.jsonl.
 */
final class Keyframes {
    static final String DIR = "media/keyframes";
    private final File dir;
    private final LongFunction<Double> scanTime;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "keyframes"));
    private final Writer index;
    private float[] lastT;
    private float[] lastQ;
    private long lastNs;
    private float[] prevT;
    private long prevNs;
    private volatile int count;
    private final java.util.concurrent.atomic.AtomicInteger busy = new java.util.concurrent.atomic.AtomicInteger();

    Keyframes(File filesRoot, LongFunction<Double> scanTime) throws IOException {
        dir = new File(filesRoot, DIR);
        dir.mkdirs();
        this.scanTime = scanTime;
        index = new OutputStreamWriter(new FileOutputStream(new File(dir, "keyframes.jsonl")), StandardCharsets.UTF_8);
    }

    int count() { return count; }

    /** GL thread, every frame while scanning. */
    void onFrame(Frame frame) {
        Camera cam = frame.getCamera();
        if (cam.getTrackingState() != TrackingState.TRACKING) return;
        Pose p = cam.getPose();
        long ns = frame.getTimestamp();
        float[] t = p.getTranslation(), q = p.getRotationQuaternion();
        float speed = 0;
        if (prevT != null && ns > prevNs) speed = dist(t, prevT) / ((ns - prevNs) / 1e9f);
        prevT = t; prevNs = ns;
        if (lastT != null) {
            if (ns - lastNs < 400_000_000L) return;
            boolean moved = dist(t, lastT) > 0.15f || angleDeg(q, lastQ) > 12f;
            if (!moved) return;
        }
        if (speed > 0.6f || busy.get() > 2) return; // blurry, or the writer is behind
        try (Image img = frame.acquireCameraImage()) {
            int w = img.getWidth(), h = img.getHeight();
            byte[] nv21 = toNv21(img);
            CameraIntrinsics ci = cam.getImageIntrinsics();
            float[] f = ci.getFocalLength(), c = ci.getPrincipalPoint();
            byte[] depth = null, conf = null;
            int dw = 0, dh = 0;
            try (Image d = frame.acquireRawDepthImage16Bits(); Image cf = frame.acquireRawDepthConfidenceImage()) {
                dw = d.getWidth(); dh = d.getHeight();
                depth = copyPlane(d.getPlanes()[0], dw * 2, dh);
                conf = copyPlane(cf.getPlanes()[0], dw, dh);
            } catch (NotYetAvailableException ignored) {
                // photo without depth is still useful for texture
            }
            int n = ++count;
            lastT = t; lastQ = q; lastNs = ns;
            final byte[] fd = depth, fc = conf;
            final int fdw = dw, fdh = dh;
            final double ts = scanTime.apply(ns);
            busy.incrementAndGet();
            io.execute(() -> {
                try {
                    String base = String.format(Locale.ROOT, "kf_%05d", n);
                    try (OutputStream os = new FileOutputStream(new File(dir, base + ".jpg"))) {
                        new YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), 92, os);
                    }
                    if (fd != null) {
                        try (OutputStream os = new FileOutputStream(new File(dir, base + "_depth.u16"))) { os.write(fd); }
                        try (OutputStream os = new FileOutputStream(new File(dir, base + "_conf.u8"))) { os.write(fc); }
                    }
                    // pose = ARCore camera pose (world, y up; camera looks along its -z, x right, y up), metres
                    index.write(String.format(Locale.ROOT,
                            "{\"t\":%.6f,\"image\":\"%s.jpg\",\"width\":%d,\"height\":%d,\"fx\":%.3f,\"fy\":%.3f,\"cx\":%.3f,\"cy\":%.3f,"
                                    + "\"pose\":[%.6f,%.6f,%.6f,%.7f,%.7f,%.7f,%.7f],\"depth\":%s,\"depth_width\":%d,\"depth_height\":%d,"
                                    + "\"depth_units\":\"mm\",\"pose_frame\":\"arcore_world_y_up\"}\n",
                            ts, base, w, h, f[0], f[1], c[0], c[1], t[0], t[1], t[2], q[0], q[1], q[2], q[3],
                            fd == null ? "null" : "\"" + base + "_depth.u16\"", fdw, fdh));
                    index.flush();
                } catch (IOException ignored) {
                    // a lost photo does not stop the scan
                } finally {
                    busy.decrementAndGet();
                }
            });
        } catch (NotYetAvailableException ignored) {
            // camera image not ready this frame
        }
    }

    /** Waits for the last photos to be written. */
    void close() {
        io.shutdown();
        try { io.awaitTermination(20, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        try { index.close(); } catch (IOException ignored) { }
    }

    private static byte[] copyPlane(Image.Plane pl, int rowBytes, int rows) {
        ByteBuffer b = pl.getBuffer().order(ByteOrder.nativeOrder());
        byte[] out = new byte[rowBytes * rows];
        int stride = pl.getRowStride();
        for (int y = 0; y < rows; y++) {
            b.position(y * stride);
            b.get(out, y * rowBytes, Math.min(rowBytes, b.remaining()));
        }
        return out;
    }

    /** YUV_420_888 (any strides) to NV21 for YuvImage. */
    static byte[] toNv21(Image img) {
        int w = img.getWidth(), h = img.getHeight();
        byte[] out = new byte[w * h * 3 / 2];
        Image.Plane[] p = img.getPlanes();
        ByteBuffer y = p[0].getBuffer(), u = p[1].getBuffer(), v = p[2].getBuffer();
        int ys = p[0].getRowStride(), yp = p[0].getPixelStride();
        int o = 0;
        for (int r = 0; r < h; r++) {
            if (yp == 1) { y.position(r * ys); y.get(out, o, w); o += w; }
            else for (int c = 0; c < w; c++) out[o++] = y.get(r * ys + c * yp);
        }
        int us = p[1].getRowStride(), up = p[1].getPixelStride(), vs = p[2].getRowStride(), vp = p[2].getPixelStride();
        for (int r = 0; r < h / 2; r++) for (int c = 0; c < w / 2; c++) {
            out[o++] = v.get(r * vs + c * vp);
            out[o++] = u.get(r * us + c * up);
        }
        return out;
    }

    private static float dist(float[] a, float[] b) {
        float dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static float angleDeg(float[] a, float[] b) {
        float d = Math.abs(a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]);
        return (float) Math.toDegrees(2 * Math.acos(Math.min(1f, d)));
    }
}
