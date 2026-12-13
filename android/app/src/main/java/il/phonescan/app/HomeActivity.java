package il.phonescan.app;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import com.google.ar.core.examples.java.rawdepth.RawDepthActivity;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Home screen: start a new scan, and every scan kept on this phone (tap to open its 3D model). */
public final class HomeActivity extends AppCompatActivity {
    private LinearLayout list;
    private float dp;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundColor(Color.rgb(18, 20, 24));
        root.setPadding(px(20), px(36), px(20), px(16));

        TextView title = text("סריקת מרחב", 28, Color.WHITE);
        root.addView(title);
        root.addView(text("סורקים כל מקום, בפנים או בחוץ, ומקבלים מודל תלת-ממד צבעוני.", 15, Color.argb(190, 255, 255, 255)));

        Button scan = new Button(this);
        scan.setText("סריקה חדשה");
        scan.setTextSize(20);
        scan.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(30, 136, 229));
        bg.setCornerRadius(px(14));
        scan.setBackground(bg);
        scan.setOnClickListener(v -> startActivity(new Intent(this, RawDepthActivity.class)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(72));
        lp.topMargin = px(22);
        lp.bottomMargin = px(22);
        root.addView(scan, lp);

        root.addView(text("הסריקות שלי", 18, Color.WHITE));
        ScrollView sv = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        String ver = "";
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { }
        TextView settings = text("גרסה " + ver + " · הגדרות שרת (לא חובה)", 13, Color.argb(140, 255, 255, 255));
        settings.setGravity(Gravity.CENTER);
        settings.setPadding(0, px(10), 0, 0);
        settings.setOnClickListener(v -> askServer());
        root.addView(settings);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        if (ScanStore.hasServer(this)) new Thread(() -> {
            ScanStore.uploadPending(getApplicationContext());
            runOnUiThread(this::refresh);
        }, "upload").start();
    }

    private void refresh() {
        list.removeAllViews();
        List<ScanStore.Item> items = ScanStore.list(this);
        if (items.isEmpty()) {
            list.addView(text("עוד אין סריקות. לוחצים על \"סריקה חדשה\" ומכוונים את הטלפון סביב.", 15, Color.argb(160, 255, 255, 255)));
            return;
        }
        DateFormat df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        for (ScanStore.Item it : items) {
            JSONObject s = it.summary;
            JSONArray e = s.optJSONArray("extent_m");
            String size = e == null ? "" : String.format(Locale.ROOT, "%.1f × %.1f מ׳", e.optDouble(0), e.optDouble(1));
            String state = it.uploaded() ? "בענן" : ScanStore.hasServer(this) ? "ממתינה להעלאה" : "בטלפון";
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(px(14), px(12), px(14), px(12));
            GradientDrawable card = new GradientDrawable();
            card.setColor(Color.rgb(34, 38, 46));
            card.setCornerRadius(px(12));
            row.setBackground(card);
            row.addView(text(df.format(new Date(it.started())), 16, Color.WHITE));
            row.addView(text(String.format(Locale.ROOT, "%s · %d תמונות · %d:%02d · %s", size, s.optInt("photos"),
                    s.optLong("duration_s") / 60, s.optLong("duration_s") % 60, state), 13, Color.argb(180, 255, 255, 255)));
            row.setOnClickListener(v -> startActivity(new Intent(this, SummaryActivity.class).putExtra("dir", it.dir.getAbsolutePath())));
            row.setOnLongClickListener(v -> { confirmDelete(it); return true; });
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rp.topMargin = px(10);
            list.addView(row, rp);
        }
    }

    private void confirmDelete(ScanStore.Item it) {
        new AlertDialog.Builder(this).setTitle("למחוק את הסריקה?")
                .setMessage(it.uploaded() ? "הסריקה תימחק מהטלפון. העותק בענן נשאר." : "הסריקה לא הועלתה. מחיקה תמחק אותה לגמרי.")
                .setPositiveButton("מחיקה", (d, w) -> { ScanStore.deleteTree(it.dir); refresh(); })
                .setNegativeButton("ביטול", null).show();
    }

    private void askServer() {
        SharedPreferences p = ScanStore.prefs(this);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(px(18), px(8), px(18), 0);
        EditText url = new EditText(this);
        url.setHint("כתובת שרת https://...");
        url.setText(p.getString("url", ""));
        EditText tok = new EditText(this);
        tok.setHint("טוקן");
        tok.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        l.addView(url);
        l.addView(tok);
        new AlertDialog.Builder(this).setTitle("שרת להעלאה (לא חובה)")
                .setMessage("בלי שרת הסריקות נשמרות בטלפון, ואפשר לשלוח את קובץ המודל מכל סריקה.")
                .setView(l)
                .setPositiveButton("שמירה", (d, w) -> {
                    String u = url.getText().toString().trim(), t = tok.getText().toString().trim();
                    SharedPreferences.Editor ed = p.edit();
                    if (u.isEmpty()) ed.remove("url").remove("token");
                    else { ed.putString("url", u); if (!t.isEmpty()) ed.putString("token", t); }
                    ed.apply();
                })
                .setNegativeButton("ביטול", null).show();
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private int px(int v) { return (int) (v * dp); }
}
