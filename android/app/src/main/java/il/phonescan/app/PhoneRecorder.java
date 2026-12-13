package il.phonescan.app;

import android.content.Context;
import android.media.Image;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import com.google.ar.core.Camera;
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Frame;
import com.google.ar.core.RecordingConfig;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingState;
import com.google.ar.core.exceptions.NotYetAvailableException;
import com.google.ar.core.exceptions.RecordingFailedException;
import il.phonescan.core.PhoneScanSession;
import il.spacescan.core.RecordingNotice;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.UUID;
import kotlin.Pair;

/**
 * Android side of a phone-only scan. ARCore gives pose (every frame), raw depth + confidence (depth phones),
 * and records the whole session (camera video + AR tracks) to MP4 with its Recording API. PhoneAudio plays and
 * records the sweep train; PhoneSensors logs barometer / magnetometer / light. PhoneScanSession (plain Kotlin,
 * tested off-device) fuses depth, cuts sweeps and writes the same .sscan bundle as the add-on path.
 */
final class PhoneRecorder {
    static final String VIDEO = "media/video/arcore.mp4";
    /** Speaker-to-mic distance is model specific (~0.1-0.15 m on most phones); refined later per model. */
    static final double SPEAKER_MIC_M = 0.12;

    private final Context ctx;
    final File workDir;
    final PhoneScanSession scan;
    private final PhoneAudio audio;
    private final PhoneSensors sensors;
    final Keyframes keyframes;
    private long lastDepthTs = -1;
    private boolean videoRecording;

    PhoneRecorder(Context ctx, String depthName) throws IOException {
        this.ctx = ctx;
        workDir = new File(ctx.getFilesDir(), "scans/" + UUID.randomUUID());
        scan = new PhoneScanSession(workDir, Build.MANUFACTURER + " " + Build.MODEL + " (phone only)", depthName);
        scan.setBootNowNs(() -> SystemClock.elapsedRealtimeNanos());
        audio = new PhoneAudio(ctx, scan.getAudioDir(), scan::scanTime);
        sensors = new PhoneSensors(ctx, new File(scan.getFilesRoot(), "media/sensors/phone_sensors.jsonl"), scan::scanTime);
        keyframes = new Keyframes(scan.getFilesRoot(), scan::scanTime);
    }

    /** The recording notice must have been shown before this (CADABRA v6 privacy). */
    void start(Session session) {
        scan.scanTime(SystemClock.elapsedRealtimeNanos()); // scan time 0 = now
        audio.start();
        sensors.start();
        File video = new File(scan.getFilesRoot(), VIDEO);
        video.getParentFile().mkdirs();
        try {
            session.startRecording(new RecordingConfig(session).setMp4DatasetUri(Uri.fromFile(video)).setAutoStopOnPause(false));
            videoRecording = true;
        } catch (RecordingFailedException e) {
            videoRecording = false; // scan continues without video; the manifest will say so
        }
    }

    /** Call from the GL thread for every ARCore frame while recording. */
    void onFrame(Frame frame) {
        Camera cam = frame.getCamera();
        if (cam.getTrackingState() != TrackingState.TRACKING) return;
        com.google.ar.core.Pose p = cam.getPose();
        long ts = frame.getTimestamp();
        scan.onPose(ts, p.tx(), p.ty(), p.tz(), p.qx(), p.qy(), p.qz(), p.qw());
        keyframes.onFrame(frame);
        try (Image depth = frame.acquireRawDepthImage16Bits(); Image conf = frame.acquireRawDepthConfidenceImage()) {
            if (depth.getTimestamp() == lastDepthTs) return; // reprojected old depth, not a new measurement
            lastDepthTs = depth.getTimestamp();
            int w = depth.getWidth(), h = depth.getHeight();
            CameraIntrinsics ci = cam.getTextureIntrinsics();
            float[] fl = ci.getFocalLength(), pp = ci.getPrincipalPoint();
            int[] dim = ci.getImageDimensions();
            double sx = (double) w / dim[0], sy = (double) h / dim[1];
            Image.Plane dp = depth.getPlanes()[0], cp = conf.getPlanes()[0];
            ByteBuffer db = dp.getBuffer().order(ByteOrder.nativeOrder()), cb = cp.getBuffer();
            float[] m = new float[w * h], c = new float[w * h];
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int mm = db.getShort(y * dp.getRowStride() + x * dp.getPixelStride()) & 0xffff;
                m[y * w + x] = mm == 0 ? Float.NaN : mm / 1000f;
                c[y * w + x] = (cb.get(y * cp.getRowStride() + x * cp.getPixelStride()) & 0xff) / 255f;
            }
            scan.onDepth(ts, w, h, m, c, fl[0] * sx, fl[1] * sy, pp[0] * sx, pp[1] * sy);
        } catch (NotYetAvailableException ignored) {
            // depth starts a few frames after tracking
        }
    }

    void setVideoIntrinsics(Frame frame) {
        CameraIntrinsics ci = frame.getCamera().getImageIntrinsics();
        scan.setVideoIntrinsics(ci.getFocalLength()[0], ci.getFocalLength()[1], ci.getPrincipalPoint()[0],
                ci.getPrincipalPoint()[1], ci.getImageDimensions()[0], ci.getImageDimensions()[1]);
    }

    /** Seconds since the scan started. */
    double seconds() { return scan.scanTime(SystemClock.elapsedRealtimeNanos()); }

    /** Stops everything and writes the light bundle; the heavy files wait in workDir/files for the uploader. */
    PhoneScanSession.Result stop(Session session, RecordingNotice notice, boolean dataConsent, boolean occupantConsent) {
        if (videoRecording) {
            try { session.stopRecording(); } catch (RecordingFailedException ignored) { }
        }
        List<Double> starts = audio.stop();
        sensors.stop();
        keyframes.close();
        return scan.finish(new File(workDir, "bundle.sscan"), audio.info, audio.writer.getSegments(), starts,
                SPEAKER_MIC_M, videoRecording ? VIDEO : null, null /* author: stamped by the cloud from the account */,
                new Pair<>(dataConsent, occupantConsent), notice, new Pair<>(65.0, 50.0));
    }
}
