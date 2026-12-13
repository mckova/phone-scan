package il.phonescan.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.SystemClock;
import il.phonescan.core.DeviceSchedule;
import il.phonescan.core.PhoneAudioInfo;
import il.phonescan.core.PhoneSweepsKt;
import il.spacescan.core.AudioStreamWriter;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Phone speaker plays the add-on's sweep train (150 Hz-15 kHz, 0.5 s, every 2 s) while the phone mics record
 * the whole walk raw: UNPROCESSED source where the phone declares it (CDD 5.11: no AGC/NS/AEC, flat +/-10 dB
 * 100 Hz-7 kHz), else VOICE_RECOGNITION (the least processed fallback, labelled as such). Stereo where the phone
 * offers it. Everything is written by the shared AudioStreamWriter (int24 WAV segments, scan clock), and the
 * sweeps are cut from it after the scan (SweepCutter), so one recording serves both uses.
 *
 * Clock: record and play positions are mapped to CLOCK_BOOTTIME with getTimestamp, the same base as ARCore
 * frame timestamps on phones whose camera timestamp source is REALTIME (checked by the cloud's video sync).
 */
final class PhoneAudio {
    interface ScanClock { double scanTime(long bootNs); }

    private final int fs = DeviceSchedule.SAMPLE_RATE;
    private final File dir;
    private final ScanClock clock;
    private AudioRecord rec;
    private AudioTrack track;
    private Thread reader;
    private volatile boolean running;
    final AudioStreamWriter writer;
    final PhoneAudioInfo info;
    private final List<Double> sweepStarts = new ArrayList<>();
    private Double firstSweepScanT;

    PhoneAudio(Context ctx, File dir, ScanClock clock) {
        this.dir = dir;
        this.clock = clock;
        this.writer = new AudioStreamWriter(dir, 60, 0);
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        boolean unprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) != null;
        int source = unprocessed ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.VOICE_RECOGNITION;
        int channels = 2;
        rec = build(source, AudioFormat.CHANNEL_IN_STEREO);
        if (rec == null) { channels = 1; rec = build(source, AudioFormat.CHANNEL_IN_MONO); }
        if (rec == null) throw new IllegalStateException("no 48 kHz float microphone input on this phone");
        info = new PhoneAudioInfo(unprocessed ? "UNPROCESSED" : "VOICE_RECOGNITION", channels, fs, unprocessed,
                channels == 2 ? "builtin_stereo" : null);
    }

    @SuppressWarnings("MissingPermission") // RECORD_AUDIO is granted before the scan screen opens
    private AudioRecord build(int source, int mask) {
        try {
            int min = AudioRecord.getMinBufferSize(fs, mask, AudioFormat.ENCODING_PCM_FLOAT);
            if (min <= 0) return null;
            AudioRecord r = new AudioRecord(source, fs, mask, AudioFormat.ENCODING_PCM_FLOAT, Math.max(min, fs * 8));
            if (r.getState() != AudioRecord.STATE_INITIALIZED) { r.release(); return null; }
            return r;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Starts recording now; the sweep train starts after the room-noise period (10 s, as on the add-on). */
    void start() {
        running = true;
        rec.startRecording();
        reader = new Thread(this::readLoop, "phone-audio");
        reader.setPriority(Thread.MAX_PRIORITY);
        reader.start();
        new Thread(() -> {
            SystemClock.sleep((long) (DeviceSchedule.AMBIENT_S * 1000));
            if (running) startSweeps();
        }, "sweep-start").start();
    }

    private void startSweeps() {
        float[] period = PhoneSweepsKt.sweepPeriod(fs, 0.35f);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(fs).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(period.length * 4).build();
        track.write(period, 0, period.length, AudioTrack.WRITE_BLOCKING);
        track.setLoopPoints(0, period.length, -1); // loop until stop: one sweep every 2.000 s on the audio clock
        track.play();
    }

    private void readLoop() {
        int ch = info.getChannels();
        float[] buf = new float[960 * ch]; // 20 ms
        long first = 0;
        AudioTimestamp ts = new AudioTimestamp();
        while (running) {
            int n = rec.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
            if (n <= 0) continue;
            // boot-clock time of this chunk's first frame, from the most recent record timestamp
            long bootNs;
            if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                bootNs = ts.nanoTime + (first - ts.framePosition) * 1_000_000_000L / fs;
            } else {
                bootNs = SystemClock.elapsedRealtimeNanos() - (long) (n / ch) * 1_000_000_000L / fs;
            }
            writer.add(clock.scanTime(bootNs), PhoneSweepsKt.floatToInt24Chunk(bootNs, fs, ch, first, buf, n));
            first += n / ch;
            noteSweepStart();
        }
    }

    /** The first sweep's presentation time (AudioTrack timestamp, frame 0 of the loop); later sweeps follow every
     *  2 s exactly because the loop runs on the same audio clock. */
    private void noteSweepStart() {
        if (firstSweepScanT != null || track == null) return;
        AudioTimestamp t = new AudioTimestamp();
        if (!track.getTimestamp(t) || t.framePosition <= 0) return; // CLOCK_MONOTONIC
        long monoAtFrame0 = t.nanoTime - t.framePosition * 1_000_000_000L / fs;
        long bootMinusMono = SystemClock.elapsedRealtimeNanos() - System.nanoTime();
        firstSweepScanT = clock.scanTime(monoAtFrame0 + bootMinusMono);
    }

    /** Stops; returns the scan-clock start of every sweep that was played completely. */
    List<Double> stop() {
        running = false;
        double stopT = clock.scanTime(SystemClock.elapsedRealtimeNanos());
        if (track != null) { track.stop(); track.release(); }
        try { reader.join(1000); } catch (InterruptedException ignored) { }
        rec.stop(); rec.release();
        writer.close();
        sweepStarts.clear();
        if (firstSweepScanT != null) {
            for (double t = firstSweepScanT; t + DeviceSchedule.PERIOD_S <= stopT; t += DeviceSchedule.PERIOD_S) sweepStarts.add(t);
        }
        return sweepStarts;
    }

    File directory() { return dir; }
}
