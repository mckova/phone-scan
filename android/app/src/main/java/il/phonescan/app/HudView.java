package il.phonescan.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * Overlay on the scan screen: a top-down mini map of everything scanned so far (phone in the middle, facing up),
 * ringed by the 36 directions around the phone (green = seen), and a big arrow toward the largest unseen gap.
 */
public final class HudView extends View {
    private final Paint cell = new Paint(), ring = new Paint(), arrow = new Paint(), me = new Paint(), bg = new Paint();
    private final Path arrowPath = new Path();
    private volatile float[] cells = new float[0];
    private volatile boolean[] bins = new boolean[36];
    private volatile float px, pz, yaw;
    private volatile float arrowDeg = Float.NaN;

    public HudView(Context c, AttributeSet a) {
        super(c, a);
        float dp = getResources().getDisplayMetrics().density;
        cell.setColor(Color.argb(230, 40, 210, 255));
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(6 * dp);
        me.setColor(Color.WHITE);
        bg.setColor(Color.argb(140, 0, 0, 0));
        arrow.setColor(Color.argb(235, 255, 200, 40));
        arrow.setAntiAlias(true);
        ring.setAntiAlias(true);
    }

    /** Any thread. [yawRad] = world bearing the phone faces (atan2(z, x)); [gapDeg] = arrow angle, NaN = none. */
    public void update(float[] cellCentres, boolean[] levelBins, float x, float z, float yawRad, float gapDeg) {
        cells = cellCentres; bins = levelBins; px = x; pz = z; yaw = yawRad; arrowDeg = gapDeg;
        postInvalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float dp = getResources().getDisplayMetrics().density;
        float r = 62 * dp, cx = getWidth() - r - 14 * dp, cy = r + 96 * dp;
        c.drawCircle(cx, cy, r, bg);
        // mini map: 5 m radius, forward = up
        float scale = (r - 8 * dp) / 5f, s = Math.max(1.5f, 0.1f * scale);
        float cy0 = (float) Math.cos(yaw), sy0 = (float) Math.sin(yaw);
        float[] k = cells;
        for (int i = 0; i + 1 < k.length; i += 2) {
            float dx = k[i] - px, dz = k[i + 1] - pz;
            // rotate so the facing direction points up: right = clockwise from forward (seen from above, y up)
            float fwd = dx * cy0 + dz * sy0, right = -dx * sy0 + dz * cy0;
            if (fwd * fwd + right * right > 25f) continue;
            c.drawRect(cx + right * scale - s / 2, cy - fwd * scale - s / 2, cx + right * scale + s / 2, cy - fwd * scale + s / 2, cell);
        }
        c.drawCircle(cx, cy, 4 * dp, me);
        // ring of directions around the phone
        boolean[] b = bins;
        RectF o = new RectF(cx - r, cy - r, cx + r, cy + r);
        float yawDeg = (float) Math.toDegrees(yaw);
        for (int i = 0; i < 36; i++) {
            ring.setColor(b[i] ? Color.rgb(60, 220, 120) : Color.argb(170, 255, 255, 255));
            float bearing = -180f + i * 10f;                 // world bearing of the bin start
            float rel = bearing - yawDeg;                    // clockwise from forward
            c.drawArc(o, -90f + rel + 1f, 8f, false, ring);  // canvas 0 deg = right, -90 = up
        }
        // guidance arrow
        float a = arrowDeg;
        if (!Float.isNaN(a)) {
            float ax = getWidth() / 2f, ay = getHeight() * 0.42f, L = 70 * dp;
            c.save();
            c.rotate(a, ax, ay);
            arrowPath.reset();
            arrowPath.moveTo(ax, ay - L);
            arrowPath.lineTo(ax + 0.55f * L, ay);
            arrowPath.lineTo(ax + 0.2f * L, ay);
            arrowPath.lineTo(ax + 0.2f * L, ay + 0.8f * L);
            arrowPath.lineTo(ax - 0.2f * L, ay + 0.8f * L);
            arrowPath.lineTo(ax - 0.2f * L, ay);
            arrowPath.lineTo(ax - 0.55f * L, ay);
            arrowPath.close();
            c.drawPath(arrowPath, arrow);
            c.restore();
        }
    }
}
