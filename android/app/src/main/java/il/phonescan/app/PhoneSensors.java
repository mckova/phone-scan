package il.phonescan.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Whatever environment sensors the phone has, logged raw on the scan clock as JSON lines
 * (media/sensors/phone_sensors.jsonl): barometer (floor / level changes), magnetometer (heading),
 * ambient light, and the rare phones with ambient temperature / humidity sensors. Most phones have no
 * room temperature or humidity sensor (battery temperature is NOT room temperature and is not logged).
 */
final class PhoneSensors implements SensorEventListener {
    private static final int[] TYPES = {Sensor.TYPE_PRESSURE, Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_LIGHT,
            Sensor.TYPE_AMBIENT_TEMPERATURE, Sensor.TYPE_RELATIVE_HUMIDITY};
    private final SensorManager sm;
    private final PhoneAudio.ScanClock clock;
    private final BufferedWriter out;
    final List<String> present = new ArrayList<>();

    PhoneSensors(Context ctx, File file, PhoneAudio.ScanClock clock) throws IOException {
        sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        this.clock = clock;
        file.getParentFile().mkdirs();
        out = new BufferedWriter(new FileWriter(file));
        for (int t : TYPES) if (sm.getDefaultSensor(t) != null) present.add(name(t));
    }

    void start() {
        for (int t : TYPES) {
            Sensor s = sm.getDefaultSensor(t);
            if (s != null) sm.registerListener(this, s, t == Sensor.TYPE_MAGNETIC_FIELD ? 20_000 : 200_000);
        }
    }

    void stop() {
        sm.unregisterListener(this);
        synchronized (out) { try { out.close(); } catch (IOException ignored) { } }
    }

    @Override public void onSensorChanged(SensorEvent e) {
        StringBuilder v = new StringBuilder();
        for (int i = 0; i < e.values.length && i < 3; i++) v.append(i == 0 ? "" : ",").append(e.values[i]);
        // SensorEvent.timestamp is CLOCK_BOOTTIME ns on Android 7+ (same base as ARCore frames)
        String line = String.format(Locale.ROOT, "{\"t\": %.4f, \"type\": \"%s\", \"v\": [%s]}%n",
                clock.scanTime(e.timestamp), name(e.sensor.getType()), v);
        synchronized (out) { try { out.write(line); } catch (IOException ignored) { } }
    }

    @Override public void onAccuracyChanged(Sensor s, int accuracy) { }

    private static String name(int t) {
        switch (t) {
            case Sensor.TYPE_PRESSURE: return "pressure_hpa";
            case Sensor.TYPE_MAGNETIC_FIELD: return "magnetic_ut";
            case Sensor.TYPE_LIGHT: return "light_lux";
            case Sensor.TYPE_AMBIENT_TEMPERATURE: return "ambient_temp_c";
            case Sensor.TYPE_RELATIVE_HUMIDITY: return "humidity_pct";
            default: return "type_" + t;
        }
    }
}
